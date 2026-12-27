/** C 档：java.util.concurrent.ConcurrentHashMap 与 atomic.AtomicBoolean（JVM 并发原语），commonMain 无等价，待并发端口化。 */
package com.kotera.port.core.async

import com.kotera.port.core.host.async.AsyncCallContext
import com.kotera.port.core.host.async.AsyncCancelledException
import com.kotera.port.core.host.async.AsyncDispatcher
import com.kotera.port.core.host.async.AsyncEvent
import com.kotera.port.core.host.async.AsyncEventSink
import com.kotera.port.core.host.async.CancelNotifier
import com.kotera.port.core.host.async.CancellationToken
import com.kotera.port.core.host.async.StreamSink
import com.kotera.port.core.host.async.VmApplyContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * core-vm [AsyncDispatcher] 端口的 core-async 实现（ASYNC-A 第一期 / 本路线第 4 项）。
 *
 * ## 职责（照 core-vm 冻结签名适配，绝不改 core-vm）
 *
 * 1. [dispatch]：在 [EngineScope] 协程里跑 `block`（即 `AsyncNativeMethod.run` 的适配），
 *    构造同一个 [CancellationToken] 实例的 [AsyncCallContext]，把工作线程上的发生的事映射成
 *    [AsyncEvent] 经 [AsyncEventSink] 非阻塞回投：
 *    - `stream.emit` → [AsyncEvent.Chunk]（保序）；
 *    - `stream.finish` 或块正常返回 → [AsyncEvent.Done]（保证恰好一个终态事件）；
 *    - [AsyncCancelledException] / 协程 [CancellationException] → [AsyncEvent.Fail]（cancelled=true）；
 *    - 其它异常 → [AsyncEvent.Fail]（cancelled=false，reason=异常类名，diagnostic=message）。
 *    返回 `true`=已受理；`false`=scope 关停 / 代际过期 / 协程未派发，等待点据此降级同步。
 * 2. [pump]：VM 线程等待循环每轮调用，经 [VmMailbox.drain] 应用待处理 VmCommand（预算 2ms、
 *    单次 ≤64 条由 VmMailbox 保证）。[VmApplyContext] 由宿主经 [applyContextProvider] 提供
 *    （端口 `pump(budgetMs)` 不带 ctx，ctx 属 VM 会话状态，core-async 不自行构造）。
 * 3. [currentGeneration]：委托 [EngineScope.currentGeneration]（会话切换由宿主 beginSession 递增）。
 *
 * ## 取消双向同步
 *
 * - Job → token：复用 [AsyncNativeBridge.bindTokenJob]，Job 异常/取消结束时回写 token；
 * - token → Job：**推送优先**——令牌实现 [CancelNotifier]（生产唯一的
 *   `SessionCancellationToken` 就是）时由 [AsyncNativeBridge.bindTokenJob] 注册监听，
 *   取消即刻 `job.cancel`，零轮询；不实现通知的第三方令牌才进 [fallbackWatch]，
 *   由 [pump] 每轮开头顺带扫一遍（`AsyncWait.eventLoop` 每 16 ms 调一次 `pump`）。
 *
 * ## 为什么不再有「每调用一个守望线程」（B-2 根治）
 *
 * 旧实现给每次 dispatch 投一个 `JobPriority.IDLE` 守望任务：`while (!done) { check; Thread.sleep(16) }`。
 * `low` 池只有 **1** 个线程 ⇒ 每个在飞调用整段时长独占该线程，预取/缩略图/遥测全被排在后面、
 * 并发调用的取消相互串行。取消的权威来源始终是令牌本身，所以本类只在令牌**不能**推送时才需要
 * 兜底；而兜底扫描挂在等待点本来就在跑的 [pump] 上，不占任何调度资源。
 * （详见 `docs/CONTRACT-B2-DISPATCHER.md`。）
 *
 * ## 终态契约
 *
 * 受理（返回 true）即保证 [AsyncEventSink] 上**恰好一个**终态事件（Done 或 Fail）：
 * 方法体正常返回、方法体抛错、令牌/会话取消、派发前已取消、以及「协程在方法体执行前就结束」
 * （代际复核早退）五条路都收口，最后一条由 `job.invokeOnCompletion` 兜底。
 *
 * ## 线程口径（铁律 1/2/4）
 *
 * - [dispatch] 在 VM 线程调用，只做提交与注册，**不阻塞**；[pump] 只在 VM 线程；
 * - 工作线程绝不碰 VariableStore/控制台/事件派发，结果只经 VmCommand 进 [VmMailbox]，
 *   由 [pump] 在 VM 线程语句边界应用；
 * - 本类不自己 new Thread / 不用 Executors / 不用 GlobalScope、不用 `delay`；协程派发走
 *   [EngineScope] 注入的派发器，取消通知由令牌的 `cancel` 线程直接触发（不新建线程）。
 */
class CoreAsyncDispatcher(
    private val scope: EngineScope,
    private val mailbox: VmMailbox,
    private val applyContextProvider: () -> VmApplyContext?,
    private val diagnosticsSink: ((String) -> Unit)? = null,
) : AsyncDispatcher {

    @Volatile
    private var closed: Boolean = false

    /**
     * 不能推送取消的令牌 → 其 Job。由 [pump] 扫描收口；Job 结束即移除（`invokeOnCompletion`），
     * 不随调用数增长。
     */
    private val fallbackWatch = ConcurrentHashMap<Job, CancellationToken>()

    override fun dispatch(
        generation: Long,
        deadlineMs: Long,
        token: CancellationToken,
        sink: AsyncEventSink,
        block: suspend (AsyncCallContext) -> Unit,
    ): Boolean {
        if (closed || !scope.isCurrentGeneration(generation)) return false
        if (token.isCancelled) {
            // 派发前已取消：协程可能**根本不启动**（cancel-before-start 不跑方法体），
            // 那样终态事件就永远发不出来。这里在调用线程直接补一个终态，让「恰好一个终态」
            // 不依赖「协程至少跑一次」这个假设。返回 true（已受理）以免调用方误降级同步。
            sink.onEvent(AsyncEvent.Fail(cancelled = true, reason = token.reason ?: "派发前已取消"))
            return true
        }

        val terminalSent = AtomicBoolean(false)

        val stream = object : StreamSink {
            override fun emit(chunk: String) {
                // 工作线程调用：只入队（AsyncWait 用 LinkedBlockingQueue.offer），非阻塞。
                sink.onEvent(AsyncEvent.Chunk(chunk))
            }

            override fun finish(finalText: String?) {
                if (terminalSent.compareAndSet(false, true)) {
                    sink.onEvent(AsyncEvent.Done(finalText))
                }
            }
        }

        val ctx = object : AsyncCallContext {
            override val token: CancellationToken = token
            override val stream: StreamSink = stream
            override val deadlineMs: Long = deadlineMs
            override fun diagnostics(line: String) {
                diagnosticsSink?.invoke(line)
            }
        }

        val job = scope.launch(generation) {
            try {
                block(ctx)
                // 方法体未显式 finish 时，正常返回也要补一个 Done，保证等待点必收到终态。
                if (terminalSent.compareAndSet(false, true)) {
                    sink.onEvent(AsyncEvent.Done(null))
                }
            } catch (cancelled: AsyncCancelledException) {
                if (terminalSent.compareAndSet(false, true)) {
                    sink.onEvent(
                        AsyncEvent.Fail(
                            cancelled = true,
                            reason = cancelled.javaClass.simpleName,
                            diagnostic = cancelled.message,
                        ),
                    )
                }
            } catch (cancellation: CancellationException) {
                // 由 token/scope 取消导致的协程取消：按玩家/会话取消静默收口（不写诊断）。
                if (terminalSent.compareAndSet(false, true)) {
                    sink.onEvent(
                        AsyncEvent.Fail(
                            cancelled = true,
                            reason = cancellation.javaClass.simpleName,
                            diagnostic = cancellation.message,
                        ),
                    )
                }
            } catch (failure: Throwable) {
                if (terminalSent.compareAndSet(false, true)) {
                    sink.onEvent(
                        AsyncEvent.Fail(
                            cancelled = false,
                            reason = failure.javaClass.simpleName,
                            diagnostic = failure.message,
                        ),
                    )
                }
            }
        } ?: return false

        // Job → token（异常/取消结束回写）；令牌能当场回调（CancelNotifier）时反向同步
        // 也在这里一次装好（TokenJobLink 内注册、Job 结束自动注销），零轮询零线程。
        // 派发前已取消的令牌在上面的早退分支就返回了，不会走到这里。
        AsyncNativeBridge.bindTokenJob(token, job)

        // 终态兜底：协程可能在方法体执行前就**正常结束**（EngineScope 的代际复核
        // `return@launch`）—— 那条路径不进上面的 try，也不会触发 Job→token 回写
        // （cause == null），等待点会一直空转到截止时刻（AI 调用默认几十秒）。
        // 「恰好一个终态事件」是本类对等待点的契约，不能依赖调用方另有兜底。
        // 返回的句柄不持有：它随 job 完成自动失效，dispose 只解绑、不影响语义。
        job.invokeOnCompletion { cause ->
            if (terminalSent.compareAndSet(false, true)) {
                sink.onEvent(
                    AsyncEvent.Fail(
                        cancelled = cause is CancellationException,
                        reason = cause?.javaClass?.simpleName ?: "generation",
                        diagnostic = cause?.message ?: "协程在方法体执行前结束（会话换代或派发被撤回）",
                    ),
                )
            }
        }

        // token → Job：能推送的令牌已在 bindTokenJob 里装好监听（零轮询、取消即时），
        // 这里只给「没有监听口」的第三方令牌登记兜底扫描。
        bindFallbackWatch(token, job)

        // 入口扫一次：收掉上一代积压的兜底项（注册前已取消的令牌已在上面早退）。
        sweepFallbackWatch()
        return true
    }

    /** 兜底登记（仅令牌不支持 [CancelNotifier] 时）：Job 结束即摘除，不随调用数增长。 */
    private fun bindFallbackWatch(token: CancellationToken, job: Job) {
        if (token is CancelNotifier) return
        fallbackWatch[job] = token
        job.invokeOnCompletion { fallbackWatch.remove(job) }
    }

    /** 兜底扫描：只在存在「不支持推送」的令牌时有工作，且由已在跑的等待循环顺带驱动。 */
    private fun sweepFallbackWatch() {
        if (fallbackWatch.isEmpty()) return
        for (entry in fallbackWatch.entries) {
            val job = entry.key
            if (job.isCompleted) {
                fallbackWatch.remove(job)
                continue
            }
            val token = entry.value
            if (token.isCancelled) {
                job.cancel(CancellationException("CoreAsyncDispatcher: ${token.reason ?: "token 取消"}"))
            }
        }
    }

    override fun pump(budgetMs: Long): Int {
        // 反向取消兜底放在应用上下文判定之前：没有 VM 应用面也要让取消生效。
        sweepFallbackWatch()
        // 端口 pump 不带 VmApplyContext：由宿主在会话期提供当前 VM 应用面；未提供则不应用。
        val ctx = applyContextProvider() ?: return 0
        return mailbox.drain(budgetMs, ctx)
    }

    override fun currentGeneration(): Long = scope.currentGeneration

    /** 终态关闭：之后 dispatch 恒 false（不关闭 scope/mailbox，生命周期归宿主门面）。 */
    fun close() {
        closed = true
        fallbackWatch.clear()
    }
}
