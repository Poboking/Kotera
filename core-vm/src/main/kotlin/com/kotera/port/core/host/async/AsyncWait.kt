package com.kotera.port.core.host.async

import com.kotera.port.core.fn.NativeParam
import com.kotera.port.core.host.ConsoleSink
import com.kotera.port.spi.LockCondition
import com.kotera.port.spi.LockInterruptedException
import com.kotera.port.spi.LockPort
import com.kotera.port.spi.jvm.JvmLockPort
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine

/**
 * 一次异步 CALLSHARP 等待的终态（供语句层决定后续；回写已在等待点内完成）。
 */
sealed interface AsyncWaitOutcome {
    /** 正常完成（Done 事件或同步降级跑完）。 */
    object Completed : AsyncWaitOutcome

    /**
     * 失败 / 取消 / 超时。
     * @property cancelled true=玩家取消或会话关闭（无诊断行）；false=失败或超时（已写诊断）
     * @property reason 语言中立原因码（日志/测试用）
     */
    data class Failed(val cancelled: Boolean, val reason: String?) : AsyncWaitOutcome
}

/**
 * VM 线程上的异步等待点（ASYNC-A 第一期，设计稿 §3.3）。
 *
 * ## 线程模型（架构铁律 1/2）
 *
 * - 本对象的 [run] **只在 VM 线程**被 [com.kotera.port.core.sem.StatementExecutor.callSharpRows]
 *   调用；它内部是一个**阻塞等待循环**（解释器不做协程化、永不挂起），返回后语句层照常
 *   pc+1 续跑 —— flat 通道与对象树通道共用 callSharpRows，两条通道同时覆盖。
 * - 工作线程只经 [AsyncDispatcher.dispatch] 的 `block` 跑方法体，事件经 [AsyncEventSink]
 *   入队；**绝不**直接碰控制台 / VariableStore。Chunk 由本循环在 VM 线程调
 *   [ConsoleSink.appendLiveLine] 上屏，顺序 = 入队顺序。
 * - 实参是**按值快照**交给工作线程的（[NativeParam.copy]），出参回写在 `Done` 到达后由
 *   本循环按 [AsyncNativeMethod.outParamIndices] 合并回语句层实参：出参槽跨线程只有
 *   「VM 线程写 → 工作线程读」一次方向，超时/取消与写回的窗口不再有同字段双向竞争。
 *
 * ## 循环节奏（每轮）
 *
 * 1. 先泵一次邮箱：[AsyncDispatcher.pump]（预算 [PUMP_BUDGET_MS] ms、≤64 条），保证等待期
 *    别的 VmCommand 不被饿死；
 * 2. 更新 VM 心跳标记（[heartbeat]，宿主可选接线）；
 * 3. `poll([POLL_MS] ms)` 取事件：
 *    - [AsyncEvent.Chunk] → appendLiveLine（仅 VM 线程写屏）；
 *    - [AsyncEvent.Done] → clearLiveLine + 再泵一次邮箱排空后退出；
 *    - [AsyncEvent.Fail] → clearLiveLine + 回写空串 + 非取消时一行诊断后退出；
 * 4. 无事件：先查 token（玩家取消/会话关闭 → Fail(cancelled=true)，**不写诊断**），
 *    再查截止时刻（超时 → 取消 token 但报 Fail(cancelled=false) + 一行诊断）。
 *
 * ## 降级
 *
 * - [AsyncDispatcher.dispatch] 返回 false（无运行时 / 已关闭 / 背压）：
 *   - 缺省 [NoopAsyncDispatcher]（根本没装运行时）→ 静默走 [runSyncFallback]，
 *     行为等价于今日 BlockingNativeMethod（不额外打诊断，保金标/既有输出逐字节不变）；
 *   - 装了真实运行时却被拒（dispatch=false）→ 打一行降级诊断后同步执行。
 * - 同步降级用 stdlib `startCoroutine` 驱动 suspend 块到完成（**不引入 kotlinx.coroutines**）；
 *   降级路径要求方法体不真挂起（AI Chat 走阻塞 transport，在 VM 线程原地跑完，与旧行为一致）。
 *
 * ## 代际
 *
 * 派发时取 [AsyncDispatcher.currentGeneration] 传入；旧代际结果由 core-async 邮箱丢弃，
 * 本等待点不直接持有邮箱。
 */
object AsyncWait {

    /** 事件队列 poll 超时（毫秒）：取消/超时检测的最坏延迟。 */
    const val POLL_MS: Long = 16L

    /** 毫秒 → 纳秒（单调截止兜底闸用）。 */
    private const val NANOS_PER_MS: Long = 1_000_000L

    /** 每轮邮箱泵预算（毫秒）；单次条数上限由实现侧保证 ≤64（MAX_PER_DRAIN）。 */
    const val PUMP_BUDGET_MS: Long = 2L

    /** 超时诊断文案前缀（语言中立；app 侧玩家文案另由错误码表负责）。 */
    const val TIMEOUT_DIAGNOSTIC_PREFIX: String = "异步调用超时"

    /**
     * 执行一次异步等待。
     *
     * @param method 异步本机方法（提供超时与出参槽声明）
     * @param args 已转换的实参槽（失败/取消/超时时按 [AsyncNativeMethod.outParamIndices] 清空）
     * @param console VM 线程控制台（流式临时行 + 诊断行）
     * @param dispatcher 异步运行时端口（缺省 Noop = 同步降级）
     * @param generation 会话代际（通常 = dispatcher.currentGeneration()）
     * @param timeoutMs 本次超时（毫秒）；≤0 时用方法默认值
     * @param cancelRegistry 玩家取消注册表（横带点击入口）；null = 不注册
     * @param heartbeat 每轮心跳回调（VM 线程，参数 = 当前墙钟毫秒）；null = 不接
     * @param diagnostic 非取消失败/超时时的一行诊断出口（语句层接 console.printError）
     */
    fun run(
        method: AsyncNativeMethod,
        args: Array<NativeParam>,
        console: ConsoleSink,
        dispatcher: AsyncDispatcher,
        generation: Long,
        timeoutMs: Long,
        cancelRegistry: AsyncCancelRegistry?,
        heartbeat: ((Long) -> Unit)?,
        diagnostic: (String) -> Unit,
    ): AsyncWaitOutcome {
        val effectiveTimeout = if (timeoutMs > 0L) timeoutMs else method.defaultTimeoutMs
        val token = SessionCancellationToken()
        // 事件邮箱：本地 ArrayDeque + LockPort 条件等待（KMP-IOS-3 §7.1），随本次 run 同寿命；
        // 工作线程经 sink 入队并 signalAll，VM 线程在 eventLoop 里限时等待。
        val lockPort: LockPort = JvmLockPort()
        val condition = lockPort.newCondition()
        val events = ArrayDeque<AsyncEvent>()
        val sink = AsyncEventSink { event ->
            lockPort.withLock {
                events.addLast(event)
                condition.signalAll()
            }
        }
        // 墙钟截止：派发器契约里的 deadlineMs 就是墙钟（[EngineScope.deadlineMs] 同源）。
        val deadlineMs = System.currentTimeMillis() + effectiveTimeout.coerceAtLeast(1L)
        // 单调截止：只作本循环的**兜底闸**。墙钟会被 NTP/用户改表往回拨，往回拨期间
        // `now >= deadlineMs` 永远不成立；万一同时刻事件也不来（派发器不保证终态、
        // 传输层没有自己的超时），VM 线程就会在这条循环里永久空转 → 整局冻死。
        val monotonicDeadlineNanos = System.nanoTime() + effectiveTimeout.coerceAtLeast(1L) * NANOS_PER_MS
        val outIndices = method.outParamIndices(args)
        // 工作线程只拿快照：出参回写在 Done 到达后由本（VM）线程合并，见 [workerArgs] 注释。
        val workerArgs = Array(args.size) { args[it].copy() }

        val registration = cancelRegistry?.register(token)
        try {
            val accepted = try {
                dispatcher.dispatch(generation, deadlineMs, token, sink) { ctx ->
                    method.run(workerArgs, ctx)
                }
            } catch (t: Throwable) {
                // 运行时实现自身抛错（装配 bug）：不当成语料异常，降级同步兜底。
                false
            }

            if (!accepted) {
                // 没装运行时 = 静默等价旧阻塞路径；装了却被拒 = 显式降级并留诊断。
                if (dispatcher !== NoopAsyncDispatcher) {
                    diagnostic("异步运行时不可用，已降级为同步执行")
                }
                // 降级在 VM 线程原地跑，直接吃真实参数组（无跨线程写问题）。
                return runSyncFallback(method, args, effectiveTimeout, diagnostic)
            }

            return eventLoop(
                method = method,
                args = args,
                workerArgs = workerArgs,
                outIndices = outIndices,
                console = console,
                dispatcher = dispatcher,
                token = token,
                lockPort = lockPort,
                condition = condition,
                events = events,
                deadlineMs = deadlineMs,
                monotonicDeadlineNanos = monotonicDeadlineNanos,
                timeoutMs = effectiveTimeout,
                heartbeat = heartbeat,
                diagnostic = diagnostic,
            )
        } finally {
            registration?.close()
            // 兜底：任何退出路径（含异常）都不留流式残留。
            console.clearLiveLine()
        }
    }

    /** VM 线程事件循环；见类 KDoc「循环节奏」。 */
    private fun eventLoop(
        method: AsyncNativeMethod,
        args: Array<NativeParam>,
        workerArgs: Array<NativeParam>,
        outIndices: IntArray,
        console: ConsoleSink,
        dispatcher: AsyncDispatcher,
        token: SessionCancellationToken,
        lockPort: LockPort,
        condition: LockCondition,
        events: ArrayDeque<AsyncEvent>,
        deadlineMs: Long,
        monotonicDeadlineNanos: Long,
        timeoutMs: Long,
        heartbeat: ((Long) -> Unit)?,
        diagnostic: (String) -> Unit,
    ): AsyncWaitOutcome {
        while (true) {
            // 1) 先泵邮箱：等待期别的 VmCommand 结果不被饿死（预算 2ms，≤64 条由实现保证）。
            dispatcher.pump(PUMP_BUDGET_MS)
            // 2) VM 心跳标记（宿主可选接 StallSentinel / 看门狗）。
            heartbeat?.invoke(System.currentTimeMillis())

            // 3) 取事件（最多等 16ms，保证取消/超时及时响应）。
            val event = try {
                lockPort.withLock {
                    if (events.isEmpty()) {
                        condition.awaitNanos(POLL_MS * NANOS_PER_MS)
                    }
                    events.removeFirstOrNull()
                }
            } catch (ie: LockInterruptedException) {
                // VM 线程被中断（装配/关停信号）：恢复中断标志并按取消静默收口，绝不把异常抛给语料。
                Thread.currentThread().interrupt()
                console.clearLiveLine()
                blankOutParams(args, outIndices)
                return AsyncWaitOutcome.Failed(cancelled = true, reason = "interrupted")
            }
            if (event != null) {
                when (event) {
                    is AsyncEvent.Chunk -> console.appendLiveLine(event.text)

                    is AsyncEvent.Done -> {
                        // 工作线程已退出（Done 只在方法体返回/显式 finish 时投递），快照是终值；
                        // 出参槽合并只在 VM 线程发生，语句层随后读到的一定是本次调用的结果。
                        mergeOutParams(args, workerArgs, outIndices)
                        console.clearLiveLine()
                        dispatcher.pump(PUMP_BUDGET_MS) // 排空邮箱后退出
                        return AsyncWaitOutcome.Completed
                    }

                    is AsyncEvent.Fail -> {
                        console.clearLiveLine()
                        blankOutParams(args, outIndices)
                        if (!event.cancelled) {
                            diagnostic(event.diagnostic ?: event.reason ?: "异步调用失败")
                        }
                        return AsyncWaitOutcome.Failed(event.cancelled, event.reason)
                    }
                }
            }

            // 4) 无事件：先取消（玩家/会话），再超时。
            if (token.isCancelled) {
                console.clearLiveLine()
                blankOutParams(args, outIndices)
                // 取消是正常收口：不写诊断行（任务硬要求）。
                return AsyncWaitOutcome.Failed(cancelled = true, reason = token.reason)
            }
            if (System.currentTimeMillis() >= deadlineMs || System.nanoTime() >= monotonicDeadlineNanos) {
                token.cancel("超时")
                console.clearLiveLine()
                blankOutParams(args, outIndices)
                diagnostic("$TIMEOUT_DIAGNOSTIC_PREFIX（${timeoutMs}ms）")
                return AsyncWaitOutcome.Failed(cancelled = false, reason = "timeout")
            }
        }
    }

    /**
     * 同步降级：在 VM 线程用 stdlib 协程驱动 suspend 块到完成（不引入 kotlinx.coroutines）。
     * 方法体内部已自行收口失败（AI Chat 走 errorSink + 回写空串），这里只兜未捕获异常，
     * 绝不把异常抛给语料（架构铁律 2）。
     */
    private fun runSyncFallback(
        method: AsyncNativeMethod,
        args: Array<NativeParam>,
        timeoutMs: Long,
        diagnostic: (String) -> Unit,
    ): AsyncWaitOutcome {
        val ctx = SyncAsyncCallContext(timeoutMs)
        val outIndices = method.outParamIndices(args)
        return try {
            SuspendSyncRunner.runBlocking { method.run(args, ctx) }
            AsyncWaitOutcome.Completed
        } catch (e: AsyncCancelledException) {
            blankOutParams(args, outIndices)
            AsyncWaitOutcome.Failed(cancelled = true, reason = e.reason)
        } catch (t: Throwable) {
            blankOutParams(args, outIndices)
            diagnostic("异步调用同步降级执行失败：${t::class.simpleName ?: "Throwable"}: ${t.message.orEmpty()}")
            AsyncWaitOutcome.Failed(cancelled = false, reason = t::class.simpleName)
        }
    }

    /** 按方法声明的出参槽清空字符串值（只清 isString 槽，绝不碰输入实参）。 */
    private fun blankOutParams(args: Array<NativeParam>, outIndices: IntArray) {
        for (index in outIndices) {
            if (index in args.indices && args[index].isString) args[index].strValue = ""
        }
    }

    /**
     * 把工作线程快照里的出参槽合并回真实实参（**只在 VM 线程**、`Done` 到达时调用）。
     *
     * 只搬 [outIndices] 指向的槽：入参槽是语句层刚写进去的求值结果，方法体对它们的改动
     * 原版本就不可见（原版 `PluginMethodParameter` 也是按出参位回写），保持逐位等价。
     * 非字符串槽按 `isString` 决定搬哪一个值域，与 [blankOutParams] 同口径。
     */
    private fun mergeOutParams(
        args: Array<NativeParam>,
        workerArgs: Array<NativeParam>,
        outIndices: IntArray,
    ) {
        for (index in outIndices) {
            if (index !in args.indices) continue
            val from = workerArgs.getOrNull(index) ?: continue
            val to = args[index]
            if (from.isString) to.strValue = from.strValue else to.intValue = from.intValue
        }
    }
}

/** 同步降级用的 [AsyncCallContext]：永不取消、空流、不限时（VM 线程原地跑完）。 */
private class SyncAsyncCallContext(override val deadlineMs: Long) : AsyncCallContext {
    override val token: CancellationToken = NeverCancelled
    override val stream: StreamSink = NoopStreamSink
    override fun diagnostics(line: String) = Unit
}

/**
 * 纯 stdlib 的「同步驱动 suspend 块」小工具（core-vm main 源集禁止 kotlinx.coroutines，
 * 但 `kotlin.coroutines` 是 kotlin-stdlib 自带的语言降级 API，允许使用）。
 *
 * 仅用于无异步运行时时的降级：块必须**不真挂起**（方法体走阻塞 transport，无 suspend 调用），
 * 否则 [startCoroutine] 返回后拿不到结果，这里显式抛错暴露装配问题，而不是静默卡死。
 */
internal object SuspendSyncRunner {
    fun runBlocking(block: suspend () -> Unit) {
        var outcome: Result<Unit>? = null
        block.startCoroutine(object : Continuation<Unit> {
            override val context: CoroutineContext = EmptyCoroutineContext
            override fun resumeWith(result: Result<Unit>) {
                outcome = result
            }
        })
        val result = outcome
            ?: throw IllegalStateException("suspend 块在同步降级中挂起：降级路径只允许不挂起的方法体")
        result.getOrThrow()
    }
}
