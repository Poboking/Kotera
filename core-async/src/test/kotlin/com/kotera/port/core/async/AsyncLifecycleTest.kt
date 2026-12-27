package com.kotera.port.core.async

import com.kotera.port.core.host.async.SessionCancellationToken
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 会话收口生命周期的三条底线（2026-12-06 自审）：
 *
 * 1. **换会话不许关池**：`cancelGracefully` 的会话档只打断本代协程恢复点，`JobSystem` 必须
 *    保持可用；否则 `JobSystem.closed` 不可逆，整局剩余时间的异步提交全失败。
 * 2. **终态档才杀池**，且杀完之后 `launch` 返回 `null`（契约是「未派发」而不是「抛给调用方」）。
 * 3. **令牌反向同步走监听**，不再拿 `low` 池（唯一 1 条线程）整段等待期轮询。
 */
class AsyncLifecycleTest {

    private fun waitUntil(timeoutMs: Long = 5_000L, condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(5)
        }
        error("waitUntil 超时（${timeoutMs}ms）")
    }

    @Test
    fun `换会话收口打断本代协程但不关池 作用域仍可复用`() {
        val jobs = JobSystem(computeThreads = 1)
        val scope = EngineScope.overJobSystem(jobs, clock = VirtualClock(), graceMs = 30L)
        try {
            scope.beginSession(1L)
            val entered = CountDownLatch(1)
            val gate = CountDownLatch(1) // 永不放开：只能靠中断收口
            val job = scope.launch(1L) {
                entered.countDown()
                gate.await()
            }
            assertNotNull(job)
            assertTrue(entered.await(2, TimeUnit.SECONDS), "协程未进入方法体")

            assertTrue(
                scope.cancelGracefully("换会话", graceMs = 30L),
                "打断本代协程恢复点后应在追加宽限内收口",
            )
            assertFalse(jobs.isClosed, "会话档 cancelGracefully 绝不许关池")
            assertTrue(jobs.awaitIdle(2_000L), "被中断的协程必须销账")

            scope.beginSession(2L)
            val ran = CountDownLatch(1)
            assertNotNull(scope.launch(2L) { ran.countDown() })
            assertTrue(ran.await(2, TimeUnit.SECONDS), "换会话后必须还能派发协程")
        } finally {
            scope.close()
            jobs.shutdown(200L)
        }
    }

    @Test
    fun `终态收口才杀池 杀完 launch 返回 null 而不抛`() {
        val jobs = JobSystem(computeThreads = 1)
        val scope = EngineScope.overJobSystem(jobs, clock = VirtualClock(), graceMs = 20L)
        try {
            scope.beginSession(1L)
            val entered = CountDownLatch(1)
            val gate = CountDownLatch(1)
            assertNotNull(
                scope.launch(1L) {
                    entered.countDown()
                    gate.await()
                },
            )
            // 必须等协程真进方法体：没开跑就被取消时池会自然收口，测不到「杀池」路径。
            assertTrue(entered.await(2, TimeUnit.SECONDS), "协程未进入方法体")

            assertFalse(
                scope.cancelGracefully("进程退出", graceMs = 20L, force = true),
                "终态档收不口返回 false",
            )
            assertTrue(jobs.isClosed, "终态档必须关池")

            // 契约：派发不可用 = 返回 null；AssetTable / AsyncWait 都只认 null。
            assertNull(scope.launch(1L) { }, "池关停后 launch 必须返回 null 而不是抛 IllegalStateException")
        } finally {
            scope.close()
            jobs.shutdown(200L)
        }
    }

    @Test
    fun `换代打断旧代阻塞恢复点 线程立刻归还 池不关`() {
        val jobs = JobSystem(computeThreads = 1)
        val scope = EngineScope.overJobSystem(jobs, clock = VirtualClock())
        try {
            scope.beginSession(1L)
            val entered = CountDownLatch(1)
            val gate = CountDownLatch(1) // 阻塞在不可协作取消的等待上：只有线程中断能收口
            val old = scope.launch(1L) {
                entered.countDown()
                gate.await()
            }
            assertNotNull(old)
            assertTrue(entered.await(2, TimeUnit.SECONDS))

            // 切场景 / 读档的路径：不 await 收口，直接打断旧代 + 换代。
            assertEquals(1, scope.interruptCurrentGeneration(), "旧代在跑的恢复点必须被打断")
            waitUntil { old.isCompleted }
            assertFalse(jobs.isClosed, "换代绝不许关池")

            // compute 只有 1 条线程：旧代没真归还时，新代这条会排在它后面（这才是可感知的迟到）。
            scope.beginSession(2L)
            val ran = CountDownLatch(1)
            assertNotNull(scope.launch(2L) { ran.countDown() })
            assertTrue(ran.await(2, TimeUnit.SECONDS), "新代恢复点必须立刻拿到车道")
        } finally {
            scope.close()
            jobs.shutdown(200L)
        }
    }

    @Test
    fun `令牌取消同步取消绑定协程 不占 low 车道`() {
        val jobs = JobSystem(computeThreads = 2)
        val scope = EngineScope.overJobSystem(jobs, clock = VirtualClock())
        try {
            scope.beginSession(1L)
            val token = SessionCancellationToken() // 生产令牌 = CancelNotifier（行为由下方 cancel 直接证明）
            val entered = CountDownLatch(1)
            val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
            val job = scope.launch(1L) {
                entered.countDown()
                gate.await()
            }
            assertNotNull(job)
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            AsyncNativeBridge.bindTokenJob(token, job)

            // 监听式反向同步：一次 cancel 当场取消协程（不经过任何轮询任务）。
            token.cancel("玩家取消")
            waitUntil { job.isCompleted }

            // low 池必须始终空闲：AI 等待期预取/缩略图不能被守望任务堵住。
            val idleRan = CountDownLatch(1)
            jobs.submit(JobPriority.IDLE, 1L) { idleRan.countDown() }
            assertTrue(idleRan.await(2, TimeUnit.SECONDS), "IDLE 车道在等待期必须可用")
        } finally {
            scope.close()
            jobs.shutdown(200L)
        }
    }
}
