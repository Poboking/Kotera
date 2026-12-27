package com.kotera.port.core.async

import com.kotera.port.core.fn.NativeParam
import com.kotera.port.core.host.async.AsyncCallContext
import com.kotera.port.core.host.async.AsyncNativeMethod
import com.kotera.port.core.host.async.CancellationToken
import com.kotera.port.core.host.async.NoopStreamSink
import com.kotera.port.core.host.async.SessionCancellationToken
import com.kotera.port.core.host.async.StreamSink
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * suspend 端口桥验收：Job.invokeOnCompletion → token.cancel；token 已取消 → 立刻 job.cancel；
 * 派发不可用（关停/旧代际/预取消）返回 false。
 */
class AsyncNativeBridgeTest {

    private fun waitUntil(timeoutMs: Long = 5_000L, condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(5)
        }
        error("waitUntil 超时（${timeoutMs}ms）")
    }

    private class FakeMethod(
        private val body: suspend (Array<NativeParam>, AsyncCallContext) -> Unit = { _, _ -> },
    ) : AsyncNativeMethod {
        override suspend fun run(args: Array<NativeParam>, ctx: AsyncCallContext) = body(args, ctx)
    }

    private class FakeCtx(
        override val token: CancellationToken = SessionCancellationToken(),
        override val stream: StreamSink = NoopStreamSink,
        override val deadlineMs: Long = Long.MAX_VALUE,
    ) : AsyncCallContext {
        override fun diagnostics(line: String) = Unit
    }

    private fun newScope(jobs: JobSystem): EngineScope =
        EngineScope.overJobSystem(jobs, clock = VirtualClock(), graceMs = 200L).also { it.beginSession(1L) }

    @Test
    fun `协程异常结束时 Job 到 token 回写取消原因`() {
        val jobs = JobSystem(computeThreads = 1)
        val scope = newScope(jobs)
        try {
            val token = SessionCancellationToken()
            val ctx = FakeCtx(token = token)
            val method = FakeMethod { _, _ -> error("boom") }

            val job = AsyncNativeBridge.dispatchJob(scope, 1L, method, emptyArray(), ctx)
            assertNotNull(job)
            // 异常结束的 invokeOnCompletion 回写可能在 job.isCompleted 翻 true 之后才执行，
            // 这里直接等 token 被回写取消（而非只等 job 完成），消除完成回调竞态。
            waitUntil { token.isCancelled }

            assertTrue(token.isCancelled, "异常结束应回写 token 取消")
            assertTrue(token.reason?.contains("boom") == true, "原因应包含异常信息：${token.reason}")
        } finally {
            scope.close()
            jobs.shutdown(200L)
        }
    }

    @Test
    fun `正常完成不取消 token`() {
        val jobs = JobSystem(computeThreads = 1)
        val scope = newScope(jobs)
        try {
            val token = SessionCancellationToken()
            val ctx = FakeCtx(token = token)
            val job = AsyncNativeBridge.dispatchJob(scope, 1L, FakeMethod { _, _ -> }, emptyArray(), ctx)
            assertNotNull(job)
            waitUntil { job!!.isCompleted }
            assertFalse(token.isCancelled, "正常完成不应把 token 标记为取消")
        } finally {
            scope.close()
            jobs.shutdown(200L)
        }
    }

    @Test
    fun `派发前 token 已取消则不派发并返回 false`() {
        val jobs = JobSystem(computeThreads = 1)
        val scope = newScope(jobs)
        try {
            val token = SessionCancellationToken().also { it.cancel("玩家取消") }
            val ctx = FakeCtx(token = token)
            val dispatched = AsyncNativeBridge.dispatch(scope, 1L, FakeMethod(), emptyArray(), ctx)
            assertFalse(dispatched)
            assertNull(AsyncNativeBridge.dispatchJob(scope, 1L, FakeMethod(), emptyArray(), ctx))
        } finally {
            scope.close()
            jobs.shutdown(200L)
        }
    }

    @Test
    fun `运行期 token 取消经 poll 立刻取消协程 Job`() {
        val jobs = JobSystem(computeThreads = 1)
        val scope = newScope(jobs)
        try {
            val token = SessionCancellationToken()
            val gate = CompletableDeferred<Unit>()
            val job = scope.launch(1L) { gate.await() }!!
            val link = AsyncNativeBridge.bindTokenJob(token, job)
            waitUntil { job.isActive }

            token.cancel("超时")
            waitUntil { link.poll(); job.isCompleted }
            assertTrue(job.isCancelled, "token 取消后 Job 应被取消")
        } finally {
            scope.close()
            jobs.shutdown(200L)
        }
    }

    @Test
    fun `外部取消 Job 时反向回写 token`() {
        val jobs = JobSystem(computeThreads = 1)
        val scope = newScope(jobs)
        try {
            val token = SessionCancellationToken()
            val gate = CompletableDeferred<Unit>()
            val job = scope.launch(1L) { gate.await() }!!
            AsyncNativeBridge.bindTokenJob(token, job)
            waitUntil { job.isActive }

            job.cancel("会话关闭")
            waitUntil { token.isCancelled }
            assertTrue(token.reason?.contains("取消") == true)
        } finally {
            scope.close()
            jobs.shutdown(200L)
        }
    }

    @Test
    fun `scope 关停或代际过期时派发返回 false`() {
        val jobs = JobSystem(computeThreads = 1)
        val scope = newScope(jobs)
        try {
            val ctx = FakeCtx()
            scope.close()
            assertFalse(AsyncNativeBridge.dispatch(scope, 1L, FakeMethod(), emptyArray(), ctx))

            val jobs2 = JobSystem(computeThreads = 1)
            val scope2 = newScope(jobs2)
            try {
                assertFalse(AsyncNativeBridge.dispatch(scope2, generation = 99L, FakeMethod(), emptyArray(), ctx))
                assertTrue(AsyncNativeBridge.dispatch(scope2, generation = 1L, FakeMethod(), emptyArray(), ctx))
            } finally {
                scope2.close()
                jobs2.shutdown(200L)
            }
        } finally {
            jobs.shutdown(200L)
        }
    }

    @Test
    fun `同代际连续派发均成功 协程跑完后任务账本归零`() {
        val jobs = JobSystem(computeThreads = 1)
        val scope = newScope(jobs)
        try {
            val ctx = FakeCtx()
            assertTrue(AsyncNativeBridge.dispatch(scope, 1L, FakeMethod(), emptyArray(), ctx))
            assertTrue(AsyncNativeBridge.dispatch(scope, 1L, FakeMethod(), emptyArray(), ctx))
            assertTrue(jobs.awaitIdle(2_000L))
        } finally {
            scope.close()
            jobs.shutdown(200L)
        }
    }
}
