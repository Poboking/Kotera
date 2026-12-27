package com.kotera.port.core.async

import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * EngineScope 验收：grace 取消后协程收口、JobSystem 关停后无线程泄漏、作用域可复用于下一次会话；
 * 代际闸门与空闲读数。全部用 JobSystem + 虚拟时钟驱动，不做长睡眠。
 */
class EngineScopeTest {

    private fun waitUntil(timeoutMs: Long = 5_000L, condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(5)
        }
        error("waitUntil 超时（${timeoutMs}ms）")
    }

    private fun assertNoKoteraThreads(timeoutMs: Long = 2_000L) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            val alive = Thread.getAllStackTraces().keys.any { it.name.startsWith("kotera-") }
            if (!alive) return
            Thread.sleep(20)
        }
        val names = Thread.getAllStackTraces().keys.map { it.name }.filter { it.startsWith("kotera-") }
        assertTrue(names.isEmpty(), "JobSystem 关停后仍有 kotera 线程存活：$names")
    }

    @Test
    fun `grace 取消后协程收口 关停池后无存活线程 作用域可复用于下一会话`() {
        val jobs = JobSystem(computeThreads = 2)
        val scope = EngineScope.overJobSystem(jobs, clock = VirtualClock(), graceMs = 200L)
        try {
            scope.beginSession(1L)

            // 会话 1：一个挂起在永不完成 deferred 上的协程（模拟在飞等待点）。
            val suspended = CompletableDeferred<Unit>()
            val first = scope.launch(1L) { suspended.await() }
            assertTrue(first != null)
            waitUntil { jobs.activeTasks() == 0 } // 协程挂起后派发线程已归还池

            // grace 取消：根 job 取消 → 协程在挂起点协作退出 → 根完成。
            val cancelled = scope.cancelGracefully(reason = "会话结束", graceMs = 1_000L)
            assertTrue(cancelled, "grace 取消应在宽限内收口")
            assertTrue(first!!.isCancelled)

            // 作用域复用：开新会话并提交任务，仍能跑在同一 JobSystem 上。
            scope.beginSession(2L)
            assertEquals(2L, scope.currentGeneration)
            val secondRan = CountDownLatch(1)
            val second = scope.launch(2L) { secondRan.countDown() }
            assertTrue(second != null)
            assertTrue(secondRan.await(2, TimeUnit.SECONDS), "下一会话任务未执行")

            // 关停唯一线程创建点后，不应有 kotera-* 线程残留。
            assertTrue(jobs.shutdown(500L))
            assertNoKoteraThreads()
        } finally {
            scope.close()
            jobs.shutdown(200L)
        }
    }

    @Test
    fun `旧代际与已关闭作用域的 launch 不派发`() {
        val jobs = JobSystem(computeThreads = 1)
        val scope = EngineScope.overJobSystem(jobs, graceMs = 100L)
        try {
            scope.beginSession(1L)
            assertNull(scope.launch(generation = 99L) { })
            assertTrue(scope.launch(generation = 1L) { } != null)

            scope.close()
            assertNull(scope.launch(generation = 1L) { })
            val threw = try {
                scope.beginSession(2L)
                false
            } catch (expected: IllegalStateException) {
                true
            }
            assertTrue(threw, "close 后 beginSession 应抛 IllegalStateException")
        } finally {
            jobs.shutdown(200L)
        }
    }

    @Test
    fun `isIdle 随在飞任务翻转`() {
        val jobs = JobSystem(computeThreads = 1)
        val scope = EngineScope.overJobSystem(jobs, graceMs = 100L)
        try {
            scope.beginSession(1L)
            val block = CountDownLatch(1)
            val job = scope.launch(1L) { block.await() }
            assertTrue(job != null)
            waitUntil { !scope.isIdle }
            assertFalse(scope.isIdle)

            block.countDown()
            assertTrue(jobs.awaitIdle(2_000L))
            waitUntil { scope.isIdle }
            assertTrue(scope.isIdle)
        } finally {
            scope.close()
            jobs.shutdown(200L)
        }
    }

    @Test
    fun `虚拟时钟注入后截止时刻可读且单调`() {
        val jobs = JobSystem(computeThreads = 1)
        val clock = VirtualClock(startMs = 1_000L)
        val scope = EngineScope(clock = clock, dispatcher = JobSystemCoroutineDispatcher(jobs))
        try {
            assertEquals(1_000L, scope.nowMs())
            assertEquals(1_300L, scope.deadlineMs(300L))
            clock.advance(50L)
            assertEquals(1_050L, scope.nowMs())
            assertEquals(1_350L, scope.deadlineMs(300L))
        } finally {
            scope.close()
            jobs.shutdown(200L)
        }
    }
}
