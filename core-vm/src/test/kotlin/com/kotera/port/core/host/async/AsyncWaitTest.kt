package com.kotera.port.core.host.async

import com.kotera.port.core.fn.NativeParam
import com.kotera.port.core.host.ConsoleSink
import com.kotera.port.core.host.NoopConsoleSink
import com.kotera.port.core.vars.VariableStore
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [AsyncWait] 等待循环的纯 JVM 契约闸（ASYNC-A 第一期）。
 *
 * 用 [FakeDispatcher] 在工作线程跑 suspend 块、经 [AsyncEventSink] 回投三态事件；
 * [FakeConsoleSink] 记录 VM 线程上屏。覆盖任务要求的 ①③④⑤⑦：
 * ① 分片只由 VM 线程上屏且顺序不变；
 * ③ 取消 → 回写空串、Fail(cancelled=true)、无诊断行；
 * ④ 超时 → Fail(cancelled=false) + 诊断；
 * ⑤ 等待期邮箱被排空且应用顺序 = 入队顺序（每轮 ≤64、预算 2ms）；
 * ⑦ generation 过期后旧结果被丢弃。
 * （② 正式输出逐字节相同、⑥ 无 dispatcher 降级同步在 proc/AsyncCallSharpTest 经 ProcessRuntime 覆盖。）
 */
class AsyncWaitTest {

    /** 记录流式上屏/诊断的假控制台；其余接口方法委托 NoopConsoleSink。 */
    private class FakeConsoleSink : ConsoleSink by NoopConsoleSink {
        val liveChunks = mutableListOf<String>()
        val liveThreads = mutableListOf<String>()
        val errors = mutableListOf<String>()
        var clears = 0

        override fun appendLiveLine(text: String) {
            liveThreads.add(Thread.currentThread().name)
            liveChunks.add(text)
        }

        override fun clearLiveLine() {
            clears++
        }

        override fun printError(text: String) {
            errors.add(text)
        }
    }

    /** 测试用异步方法：body 在工作线程协程内执行，可写 args 出参。body 放末位以吃 trailing lambda。 */
    private class FakeAsyncMethod(
        private val timeoutMs: Long = 30_000L,
        private val outIndices: IntArray = intArrayOf(1),
        private val body: suspend (Array<NativeParam>, AsyncCallContext) -> Unit,
    ) : AsyncNativeMethod {
        override val defaultTimeoutMs: Long get() = timeoutMs
        override fun outParamIndices(args: Array<NativeParam>): IntArray = outIndices
        override suspend fun run(args: Array<NativeParam>, ctx: AsyncCallContext) = body(args, ctx)
    }

    /**
     * 假异步运行时：[dispatch] 在守护工作线程用 stdlib 驱动 block（不引 kotlinx.coroutines），
     * 正常返回投 Done、异常投 Fail；[pump] 按代际过滤并 FIFO 应用邮箱命令（每轮 ≤64）。
     */
    private class FakeDispatcher(initialGeneration: Long = 1L) : AsyncDispatcher {
        @Volatile
        private var generation: Long = initialGeneration

        val pumpCalls = AtomicInteger(0)
        val pumpBudgets = mutableListOf<Long>()
        val applied = mutableListOf<Int>()
        val droppedStale = AtomicInteger(0)
        var applyContext: VmApplyContext? = null

        private val mailbox = LinkedBlockingQueue<Pair<VmCommand, Long>>()

        override fun dispatch(
            generation: Long,
            deadlineMs: Long,
            token: CancellationToken,
            sink: AsyncEventSink,
            block: suspend (AsyncCallContext) -> Unit,
        ): Boolean {
            this.generation = generation
            val ctx = object : AsyncCallContext {
                override val token: CancellationToken = token
                override val stream: StreamSink = object : StreamSink {
                    override fun emit(chunk: String) = sink.onEvent(AsyncEvent.Chunk(chunk))
                    override fun finish(finalText: String?) = sink.onEvent(AsyncEvent.Done(finalText))
                }
                override val deadlineMs: Long = deadlineMs
                override fun diagnostics(line: String) = Unit
            }
            val worker = Thread {
                try {
                    SuspendSyncRunner.runBlocking { block(ctx) }
                    sink.onEvent(AsyncEvent.Done())
                } catch (e: AsyncCancelledException) {
                    sink.onEvent(AsyncEvent.Fail(cancelled = true, reason = e.reason))
                } catch (t: Throwable) {
                    sink.onEvent(
                        AsyncEvent.Fail(
                            cancelled = false,
                            reason = t::class.simpleName,
                            diagnostic = t.message,
                        ),
                    )
                }
            }
            worker.isDaemon = true
            worker.name = "fake-async-worker"
            worker.start()
            return true
        }

        override fun pump(budgetMs: Long): Int {
            pumpCalls.incrementAndGet()
            pumpBudgets.add(budgetMs)
            var n = 0
            while (n < MAX_PER_PUMP) {
                val (cmd, gen) = mailbox.poll() ?: break
                if (gen != generation) {
                    droppedStale.incrementAndGet()
                    continue
                }
                cmd.apply(applyContext ?: error("FakeDispatcher.applyContext 未设置"))
                n++
            }
            return n
        }

        override fun currentGeneration(): Long = generation

        fun post(cmd: VmCommand, gen: Long) {
            mailbox.offer(cmd to gen)
        }

        fun bumpGeneration() {
            generation++
        }

        companion object {
            const val MAX_PER_PUMP = 64
        }
    }

    private fun argsWithOut(): Array<NativeParam> = arrayOf(
        NativeParam(isString = true, strValue = "prompt"),
        NativeParam(isString = true, strValue = "旧值"),
    )

    private fun runWait(
        method: AsyncNativeMethod,
        args: Array<NativeParam>,
        console: FakeConsoleSink,
        dispatcher: AsyncDispatcher,
        timeoutMs: Long = 5_000L,
        registry: AsyncCancelRegistry? = null,
    ): AsyncWaitOutcome = AsyncWait.run(
        method = method,
        args = args,
        console = console,
        dispatcher = dispatcher,
        generation = dispatcher.currentGeneration(),
        timeoutMs = timeoutMs,
        cancelRegistry = registry,
        heartbeat = null,
        diagnostic = { console.printError(it) },
    )

    @Test
    fun `① 分片只由 VM 线程上屏且顺序不变 完成后清空`() {
        val console = FakeConsoleSink()
        val dispatcher = FakeDispatcher()
        val method = FakeAsyncMethod { _, ctx ->
            ctx.stream.emit("甲")
            ctx.stream.emit("乙")
            ctx.stream.emit("丙")
        }
        val args = argsWithOut()

        val outcome = runWait(method, args, console, dispatcher)

        assertEquals(AsyncWaitOutcome.Completed, outcome)
        assertEquals(listOf("甲", "乙", "丙"), console.liveChunks, "分片顺序必须等于 emit 顺序")
        val vmThread = Thread.currentThread().name
        assertTrue(
            console.liveThreads.all { it == vmThread },
            "Chunk 上屏只能发生在 VM 线程（测试主线程），实际：${console.liveThreads}",
        )
        assertTrue(console.clears >= 1, "Done 后必须 clearLiveLine（含 finally 兜底）")
        assertTrue(console.errors.isEmpty(), "成功路径不得写诊断行")
    }

    @Test
    fun `③ 玩家取消 回写空串 Fail cancelled 且无诊断行`() {
        val console = FakeConsoleSink()
        val registry = AsyncCancelRegistry()
        val started = CountDownLatch(1)
        val dispatcher = FakeDispatcher()
        val method = FakeAsyncMethod { _, ctx ->
            started.countDown()
            // 模拟不可中断的阻塞工作：轮询令牌，取消后抛 AsyncCancelledException。
            while (!ctx.token.isCancelled) Thread.sleep(10)
            ctx.token.throwIfCancelled()
        }
        val args = argsWithOut()

        val cancelThread = Thread {
            started.await()
            Thread.sleep(50)
            registry.cancelActive("玩家取消")
        }.apply { isDaemon = true; start() }

        val outcome = runWait(method, args, console, dispatcher, registry = registry)

        assertTrue(outcome is AsyncWaitOutcome.Failed)
        assertTrue((outcome as AsyncWaitOutcome.Failed).cancelled, "取消必须报 cancelled=true")
        assertEquals("", args[1].strValue, "取消后出参回写空串")
        assertTrue(console.errors.isEmpty(), "取消是正常收口，不得写诊断行：${console.errors}")
        assertTrue(console.clears >= 1, "取消后必须清掉流式临时行")
        cancelThread.join(1_000)
    }

    @Test
    fun `④ 超时 Fail 非取消 写诊断并回写空串`() {
        val console = FakeConsoleSink()
        val dispatcher = FakeDispatcher()
        // 工作线程永不完成，等待点靠截止时刻收口。
        val method = FakeAsyncMethod { _, _ -> Thread.sleep(30_000) }
        val args = argsWithOut()

        val start = System.nanoTime()
        val outcome = runWait(method, args, console, dispatcher, timeoutMs = 60L)
        val elapsedMs = (System.nanoTime() - start) / 1_000_000L

        assertTrue(outcome is AsyncWaitOutcome.Failed)
        assertFalse((outcome as AsyncWaitOutcome.Failed).cancelled, "超时报 cancelled=false")
        assertEquals("", args[1].strValue, "超时后出参回写空串")
        assertTrue(console.errors.any { it.contains("超时") }, "超时必须有一行诊断：${console.errors}")
        assertTrue(elapsedMs < 3_000, "超时必须在截止时刻附近返回，实测 ${elapsedMs}ms")
    }

    @Test
    fun `⑤ 等待期邮箱被排空 应用顺序等于入队顺序 每轮预算2ms且不超64`() {
        val console = FakeConsoleSink()
        val store = VariableStore()
        val dispatcher = FakeDispatcher()
        dispatcher.applyContext = object : VmApplyContext {
            override val console: ConsoleSink = console
            override val store: VariableStore = store
            override val generation: Long = 1L
        }
        // 工作线程保持等待，让等待循环跑若干轮泵。
        val method = FakeAsyncMethod { _, _ -> Thread.sleep(300) }
        val args = argsWithOut()

        // 预投 100 条命令（超过单轮 64 上限），全部当前代际。
        repeat(100) { i ->
            dispatcher.post(VmCommand { dispatcher.applied.add(i) }, 1L)
        }

        val outcome = runWait(method, args, console, dispatcher, timeoutMs = 1_000L)

        assertEquals(AsyncWaitOutcome.Completed, outcome)
        assertEquals((0 until 100).toList(), dispatcher.applied, "应用顺序必须严格等于入队顺序")
        assertTrue(dispatcher.pumpCalls.get() > 0, "等待循环必须调用 pump")
        assertTrue(dispatcher.pumpBudgets.all { it == AsyncWait.PUMP_BUDGET_MS }, "每轮泵预算固定 2ms")
    }

    @Test
    fun `⑦ generation 过期后旧结果被邮箱丢弃`() {
        val console = FakeConsoleSink()
        val store = VariableStore()
        val dispatcher = FakeDispatcher(initialGeneration = 1L)
        dispatcher.applyContext = object : VmApplyContext {
            override val console: ConsoleSink = console
            override val store: VariableStore = store
            override val generation: Long = 1L
        }

        // 代际 0 的旧命令：当前代际 1，直接丢弃。
        dispatcher.post(VmCommand { dispatcher.applied.add(0) }, 0L)
        // 当代命令：应用。
        dispatcher.post(VmCommand { dispatcher.applied.add(1) }, 1L)
        val firstPump = dispatcher.pump(2L)
        assertEquals(1, firstPump, "只有当代命令被应用")
        assertEquals(listOf(1), dispatcher.applied)
        assertEquals(1, dispatcher.droppedStale.get(), "旧代际命令计为丢弃")

        // 会话切代际到 2：此前代际 1 的命令现在也过期。
        dispatcher.bumpGeneration()
        dispatcher.post(VmCommand { dispatcher.applied.add(2) }, 1L)
        val secondPump = dispatcher.pump(2L)
        assertEquals(0, secondPump, "切代际后旧命令不得应用")
        assertEquals(listOf(1), dispatcher.applied, "过期命令不得改变应用顺序/结果")
        assertEquals(2, dispatcher.droppedStale.get())
    }

    @Test
    fun `⑧ 完成时出参由 VM 线程合并 body 结果可见`() {
        val console = FakeConsoleSink()
        val dispatcher = FakeDispatcher()
        val mergeThreads = mutableListOf<String>()
        val method = FakeAsyncMethod { args, _ ->
            args[1].strValue = "新值"
            mergeThreads.add(Thread.currentThread().name)
        }
        val args = argsWithOut()

        val outcome = runWait(method, args, console, dispatcher)

        assertEquals(AsyncWaitOutcome.Completed, outcome)
        assertEquals(listOf("fake-async-worker"), mergeThreads, "方法体只能跑在工作线程")
        assertEquals("新值", args[1].strValue, "Done 到达后出参必须已合并回真实实参")
    }

    @Test
    fun `⑨ 方法体对入参槽的写入不回灌调用方`() {
        val console = FakeConsoleSink()
        val dispatcher = FakeDispatcher()
        // 工作线程拿的是实参快照：写非出参槽（槽 0 = 入参）只能改快照，不能改调用方那组。
        val method = FakeAsyncMethod { args, _ ->
            args[0].strValue = "被污染"
            args[1].strValue = "出参"
        }
        val args = argsWithOut()

        val outcome = runWait(method, args, console, dispatcher)

        assertEquals(AsyncWaitOutcome.Completed, outcome)
        assertEquals("prompt", args[0].strValue, "入参槽不得被工作线程改写（快照隔离）")
        assertEquals("出参", args[1].strValue)
    }

    @Test
    fun `⑩ 超时后迟到的 worker 写入不得覆盖已清空的出参`() {
        val console = FakeConsoleSink()
        val dispatcher = FakeDispatcher()
        val lateWrite = CountDownLatch(1)
        val method = FakeAsyncMethod { args, _ ->
            Thread.sleep(300)
            args[1].strValue = "迟到结果"
            lateWrite.countDown()
        }
        val args = argsWithOut()

        val outcome = runWait(method, args, console, dispatcher, timeoutMs = 60L)

        assertTrue(outcome is AsyncWaitOutcome.Failed, "60ms 未完成应报超时")
        assertEquals("", args[1].strValue, "超时后出参必须清空")
        assertTrue(lateWrite.await(2, java.util.concurrent.TimeUnit.SECONDS), "迟到写入应已发生")
        Thread.sleep(50)
        assertEquals("", args[1].strValue, "迟到写入只能落到快照，不得复活已清空的出参")
    }
}
