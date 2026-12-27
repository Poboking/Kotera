package com.kotera.port.core.async

import com.kotera.port.core.host.NoopConsoleSink
import com.kotera.port.core.host.async.AsyncCancelledException
import com.kotera.port.core.host.async.AsyncEvent
import com.kotera.port.core.host.async.AsyncEventSink
import com.kotera.port.core.host.async.CancellationToken
import com.kotera.port.core.host.async.SessionCancellationToken
import com.kotera.port.core.host.async.VmApplyContext
import com.kotera.port.core.host.async.VmCommand
import com.kotera.port.core.vars.VariableStore
import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * CoreAsyncDispatcher 验收：三态事件映射、pump 经 VmMailbox 应用命令、token 取消静默 Fail、
 * 关停/旧代际拒绝派发。
 */
class CoreAsyncDispatcherTest {

    private class TestContext(override val generation: Long) : VmApplyContext {
        override val console = NoopConsoleSink
        override val store = VariableStore()
    }

    private fun waitUntil(timeoutMs: Long = 5_000L, condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(5)
        }
        error("waitUntil 超时（${timeoutMs}ms）")
    }

    @Test
    fun `正常块回投 Chunk 与 Done 且 pump 应用邮箱命令`() {
        val jobs = JobSystem(computeThreads = 2)
        val scope = EngineScope.overJobSystem(jobs, clock = VirtualClock())
        val mailbox = VmMailbox()
        val events = CopyOnWriteArrayList<AsyncEvent>()
        val sink = AsyncEventSink { events += it }
        val dispatcher = CoreAsyncDispatcher(scope, mailbox, { TestContext(1L) })
        try {
            scope.beginSession(1L)

            val accepted = dispatcher.dispatch(1L, Long.MAX_VALUE, SessionCancellationToken(), sink) { ctx ->
                ctx.stream.emit("hello")
                ctx.stream.finish("full")
            }
            assertTrue(accepted)
            waitUntil { events.any { it is AsyncEvent.Done } }

            assertTrue(events[0] is AsyncEvent.Chunk)
            assertEquals("hello", (events[0] as AsyncEvent.Chunk).text)
            val done = events.filterIsInstance<AsyncEvent.Done>().single()
            assertEquals("full", done.finalText)
            assertEquals(1L, dispatcher.currentGeneration())

            val applied = mutableListOf<Int>()
            mailbox.post(VmCommand { applied += 42 }, 1L)
            val pumped = dispatcher.pump(10L)
            assertEquals(1, pumped)
            assertEquals(listOf(42), applied)
        } finally {
            dispatcher.close()
            scope.close()
            jobs.shutdown(200L)
        }
    }

    @Test
    fun `块抛异常回投 Fail cancelled=false`() {
        val jobs = JobSystem(computeThreads = 1)
        val scope = EngineScope.overJobSystem(jobs, clock = VirtualClock())
        val mailbox = VmMailbox()
        val events = CopyOnWriteArrayList<AsyncEvent>()
        val dispatcher = CoreAsyncDispatcher(scope, mailbox, { TestContext(1L) })
        try {
            scope.beginSession(1L)
            val accepted = dispatcher.dispatch(1L, Long.MAX_VALUE, SessionCancellationToken(), AsyncEventSink { events += it }) {
                error("boom")
            }
            assertTrue(accepted)
            waitUntil { events.any { it is AsyncEvent.Fail } }
            val fail = events.filterIsInstance<AsyncEvent.Fail>().single()
            assertFalse(fail.cancelled)
            assertTrue(fail.reason?.contains("IllegalStateException") == true)
        } finally {
            dispatcher.close()
            scope.close()
            jobs.shutdown(200L)
        }
    }

    @Test
    fun `token 取消经推送取消协程并回投 Fail cancelled=true`() {
        val jobs = JobSystem(computeThreads = 1)
        val scope = EngineScope.overJobSystem(jobs, clock = VirtualClock())
        val mailbox = VmMailbox()
        val events = CopyOnWriteArrayList<AsyncEvent>()
        val dispatcher = CoreAsyncDispatcher(scope, mailbox, { TestContext(1L) })
        try {
            scope.beginSession(1L)
            val token = SessionCancellationToken()
            val entered = CountDownLatch(1)
            val gate = CompletableDeferred<Unit>()

            val accepted = dispatcher.dispatch(1L, Long.MAX_VALUE, token, AsyncEventSink { events += it }) {
                entered.countDown()
                gate.await()
            }
            assertTrue(accepted)
            assertTrue(entered.await(2, TimeUnit.SECONDS))

            token.cancel("玩家取消")
            waitUntil { events.any { it is AsyncEvent.Fail } }
            val fail = events.filterIsInstance<AsyncEvent.Fail>().single()
            assertTrue(fail.cancelled, "取消应映射为 cancelled=true")
        } finally {
            dispatcher.close()
            scope.close()
            jobs.shutdown(200L)
        }
    }

    /**
     * B-2 回归①：**IDLE 池不得被取消守望占住**。
     *
     * 旧实现给每次 dispatch 投一个 IDLE 守望任务（`while (!done) Thread.sleep(16)`），`low` 池只有
     * 一个线程 ⇒ 这条 `idleRan` 必须等异步调用结束才可能触发，本断言在旧码上超时。
     */
    @Test
    fun `推送令牌取消即时生效 且不占 IDLE 池`() {
        val jobs = JobSystem(computeThreads = 2)
        val scope = EngineScope.overJobSystem(jobs, clock = VirtualClock())
        val mailbox = VmMailbox()
        val events = CopyOnWriteArrayList<AsyncEvent>()
        val dispatcher = CoreAsyncDispatcher(scope, mailbox, { TestContext(1L) })
        try {
            scope.beginSession(1L)
            val token = SessionCancellationToken()
            val entered = CountDownLatch(1)
            val gate = CompletableDeferred<Unit>()
            assertTrue(
                dispatcher.dispatch(1L, Long.MAX_VALUE, token, AsyncEventSink { events += it }) {
                    entered.countDown()
                    gate.await()
                },
            )
            assertTrue(entered.await(2, TimeUnit.SECONDS))

            val idleRan = CountDownLatch(1)
            jobs.submit(JobPriority.IDLE, 1L) { idleRan.countDown() }
            assertTrue(idleRan.await(2, TimeUnit.SECONDS), "低优先级池被取消守望占住了")

            token.cancel("玩家取消")
            waitUntil(2_000L) { events.any { it is AsyncEvent.Fail } }
            assertTrue(events.filterIsInstance<AsyncEvent.Fail>().single().cancelled)
        } finally {
            dispatcher.close()
            scope.close()
            jobs.shutdown(200L)
        }
    }

    /**
     * B-2 回归②：**不能推送的令牌**由 `pump()` 内扫描收口（等待点本来就在泵），同样不占 IDLE 池。
     *
     * 旧实现里这条也靠守望线程；新实现改成「等待循环顺带扫」，因此本测试必须显式泵才算推进 ——
     * 这正是 `CancellationToken` 既有契约「等待点每 4~16 ms 读一次」的等价物，不是放宽。
     */
    @Test
    fun `不支持推送的令牌由泵内扫描收口 且不占 IDLE 池`() {
        val jobs = JobSystem(computeThreads = 2)
        val scope = EngineScope.overJobSystem(jobs, clock = VirtualClock())
        val mailbox = VmMailbox()
        val events = CopyOnWriteArrayList<AsyncEvent>()
        val dispatcher = CoreAsyncDispatcher(scope, mailbox, { TestContext(1L) })
        try {
            scope.beginSession(1L)
            val token = BooleanOnlyToken()
            val entered = CountDownLatch(1)
            val gate = CompletableDeferred<Unit>()
            assertTrue(
                dispatcher.dispatch(1L, Long.MAX_VALUE, token, AsyncEventSink { events += it }) {
                    entered.countDown()
                    gate.await()
                },
            )
            assertTrue(entered.await(2, TimeUnit.SECONDS))

            val idleRan = CountDownLatch(1)
            jobs.submit(JobPriority.IDLE, 1L) { idleRan.countDown() }
            assertTrue(idleRan.await(2, TimeUnit.SECONDS), "低优先级池被兜底守望占住了")

            token.cancel("外部取消")
            waitUntil(2_000L) {
                dispatcher.pump(1L)
                events.any { it is AsyncEvent.Fail }
            }
            assertTrue(events.filterIsInstance<AsyncEvent.Fail>().single().cancelled)
        } finally {
            dispatcher.close()
            scope.close()
            jobs.shutdown(200L)
        }
    }

    /** 派发前已取消：终态事件必须在**不依赖协程启动**的前提下发出（cancel-before-start 不跑方法体）。 */
    @Test
    fun `派发前已取消的令牌 直接回投 Fail 且不跑方法体`() {
        val jobs = JobSystem(computeThreads = 1)
        val scope = EngineScope.overJobSystem(jobs, clock = VirtualClock())
        val mailbox = VmMailbox()
        val events = CopyOnWriteArrayList<AsyncEvent>()
        val dispatcher = CoreAsyncDispatcher(scope, mailbox, { TestContext(1L) })
        val ran = AtomicBoolean(false)
        try {
            scope.beginSession(1L)
            val token = SessionCancellationToken()
            token.cancel("派发前取消")
            assertTrue(
                dispatcher.dispatch(1L, Long.MAX_VALUE, token, AsyncEventSink { events += it }) {
                    ran.set(true)
                },
                "已取消令牌仍算「已受理」，否则调用方会误降级为同步执行",
            )
            val fail = events.filterIsInstance<AsyncEvent.Fail>().single()
            assertTrue(fail.cancelled)
            assertFalse(ran.get(), "方法体不得启动")
        } finally {
            dispatcher.close()
            scope.close()
            jobs.shutdown(200L)
        }
    }

    /** 只实现布尔面（不实现 `CancelNotifier`）的令牌：走兜底扫描路径。 */
    private class BooleanOnlyToken : CancellationToken {
        @Volatile
        private var cancelled = false

        @Volatile
        private var why: String? = null

        override val isCancelled: Boolean get() = cancelled

        override val reason: String? get() = why

        override fun cancel(reason: String) {
            if (cancelled) return
            why = reason
            cancelled = true
        }

        override fun throwIfCancelled() {
            if (cancelled) throw AsyncCancelledException(why ?: "取消")
        }
    }

    @Test
    fun `scope 关停或代际过期时 dispatch 返回 false`() {
        val jobs = JobSystem(computeThreads = 1)
        val scope = EngineScope.overJobSystem(jobs, clock = VirtualClock())
        val mailbox = VmMailbox()
        val dispatcher = CoreAsyncDispatcher(scope, mailbox, { TestContext(1L) })
        try {
            scope.beginSession(1L)
            val sink = AsyncEventSink { }
            assertTrue(dispatcher.dispatch(1L, Long.MAX_VALUE, SessionCancellationToken(), sink) { })

            scope.beginSession(2L)
            assertFalse(dispatcher.dispatch(1L, Long.MAX_VALUE, SessionCancellationToken(), sink) { }, "旧代际应拒绝")

            dispatcher.close()
            assertFalse(dispatcher.dispatch(2L, Long.MAX_VALUE, SessionCancellationToken(), sink) { }, "关闭后应拒绝")
        } finally {
            scope.close()
            jobs.shutdown(200L)
        }
    }
}
