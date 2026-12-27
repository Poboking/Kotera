package com.kotera.port.render.frame

import com.kotera.port.render.view.ConsoleScreen
import com.kotera.port.render.view.ScreenRows
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 片段交付超时熔断的定向回归（HYBRID-UI-1 / W3，R7 §4.9）。
 *
 * 计时点紧贴 present 前后，故整组用例用**假钟**驱动：`present` 自己推进时钟来模拟「慢但会返回」
 * 的接管方，全程不睡线程（R3 禁轮询/禁新线程，这里只验证同步计时口径）。
 *
 * 断言的三条硬口径：超时 = 只摘该包该片段（第二帧不再交付，且不会因为超时被反复重试）；
 * 超时不计入 failures、不进 resolved；恰好等于阈值、时钟回拨、阈值非正都不触发熔断。
 */
class FragmentSurfaceTimeoutTest {

    /** 假钟：present 内部推进，deliver 前后各读一次。 */
    private class FakeClock(var now: Long = 0L) {
        fun read(): Long = now

        fun advance(ms: Long) {
            now += ms
        }
    }

    private val screen = ConsoleScreen(clientWidth = 40, maxLog = 20, heightLines = 5).also {
        it.submit(listOf(ScreenRows.textLine("帧")))
    }

    private fun fragment(role: String, rowStart: Int = 0): FragmentSnapshot = FragmentSnapshot(
        id = FragmentId("SCREEN@k", role),
        rect = FragmentRect(rowStart, rowStart + 1, 0, 40),
        kind = FragmentKind.BUTTON_GROUP,
        title = role,
    )

    private fun claimOf(packageId: String, role: String, rowStart: Int = 0): LayerClaim = LayerClaim(
        packageId = packageId,
        fragmentId = FragmentId("SCREEN@k", role),
        layer = LayerKind.PANEL,
        order = rowStart,
    )

    /** 每个角色一次 present 的耗时（毫秒），未登记的角色按 0 处理。 */
    private class Costs(vararg pairs: Pair<String, Long>) {
        private val byRole = pairs.toMap()

        fun of(role: String): Long = byRole[role] ?: 0L
    }

    /** 记账式接管口：记录被交付的角色并推进假钟。 */
    private class Surface(private val clock: FakeClock, private val costs: Costs) : FragmentSurface {
        val presented = mutableListOf<String>()

        override fun present(frame: FragmentFrame) {
            val role = frame.fragment.id.role
            presented += role
            clock.advance(costs.of(role))
        }
    }

    private fun registry(clock: FakeClock, timeoutMs: Long = 800L): FragmentSurfaceRegistry =
        FragmentSurfaceRegistry(clockMs = clock::read, fragmentTimeoutMs = timeoutMs)

    private fun FragmentSurfaceRegistry.deliver(vararg fragments: FragmentSnapshot): FragmentDeliveryReport =
        deliverAll(epoch = 1L, screenKey = null, fragments = fragments.toList(), screen = screen)

    @Test
    fun slowFragmentIsEvictedAndTombstoned() {
        val clock = FakeClock()
        val surface = Surface(clock, Costs("slow" to 801L))
        val registry = registry(clock)
        registry.enabled = true
        registry.claim("pkg", surface, listOf(claimOf("pkg", "slow")))

        val first = registry.deliver(fragment("slow"))
        assertEquals(0, first.delivered, "超过阈值的片段不算交付")
        assertEquals(0, first.failures, "超时不是异常失败")
        assertEquals(1, first.timeouts, "超时要单列在 timeouts")
        assertTrue(first.resolved.isEmpty(), "超时片段不进 resolved（命中闸随之退回原版）")

        val second = registry.deliver(fragment("slow"))
        assertEquals(0, second.delivered, "墓碑生效：同一片段不再交付")
        assertEquals(0, second.timeouts, "墓碑命中在候选阶段，不重复计超时")
        assertEquals(1, surface.presented.size, "被摘除后不再调用 present")
    }

    @Test
    fun exactlyAtThresholdStaysHealthy() {
        val clock = FakeClock()
        val surface = Surface(clock, Costs("edge" to 800L))
        val registry = registry(clock)
        registry.enabled = true
        registry.claim("pkg", surface, listOf(claimOf("pkg", "edge")))

        val report = registry.deliver(fragment("edge"))
        assertEquals(1, report.delivered, "恰好等于阈值不超时（严格大于才熔断）")
        assertEquals(0, report.timeouts)
        assertEquals(1, report.resolved.size)
    }

    @Test
    fun timeoutDoesNotPolluteFailuresOrDelivered() {
        val clock = FakeClock()
        val surface = Surface(clock, Costs("slow" to 5000L))
        val registry = registry(clock)
        registry.enabled = true
        registry.claim("pkg", surface, listOf(claimOf("pkg", "slow")))
        registry.deliver(fragment("slow"))

        val stats = registry.stats()
        assertEquals(1L, stats.timeouts)
        assertEquals(0, stats.failures)
        assertEquals(0L, stats.delivered)
        assertEquals(true, stats.enabled)
    }

    @Test
    fun exceptionStillCountsAsFailureNotTimeout() {
        val clock = FakeClock()
        val surface = FragmentSurface { throw IllegalStateException("画不出来") }
        val registry = registry(clock)
        registry.enabled = true
        registry.claim("pkg", surface, listOf(claimOf("pkg", "boom")))

        val report = registry.deliver(fragment("boom"))
        assertEquals(0, report.delivered)
        assertEquals(1, report.failures)
        assertEquals(0, report.timeouts)
        assertEquals(1, registry.stats().failures)
        assertEquals(0L, registry.stats().timeouts)
    }

    @Test
    fun healthySiblingInSamePackageIsUnaffected() {
        val clock = FakeClock()
        val surface = Surface(clock, Costs("slow" to 900L, "fast" to 1L))
        val registry = registry(clock)
        registry.enabled = true
        val claims = listOf(claimOf("pkg", "slow", 0), claimOf("pkg", "fast", 1))
        registry.claim("pkg", surface, claims)

        val first = registry.deliver(fragment("slow", 0), fragment("fast", 1))
        assertEquals(1, first.delivered, "同包健康片段照常交付")
        assertEquals(1, first.timeouts)
        assertEquals(listOf("fast"), first.resolved.map { it.fragment.id.role })

        val second = registry.deliver(fragment("slow", 0), fragment("fast", 1))
        assertEquals(1, second.delivered, "只摘死的那一片，健康片段每帧照常")
        assertEquals(0, second.timeouts)
        assertEquals(listOf("slow", "fast", "fast"), surface.presented)
    }

    @Test
    fun sumOverThresholdButEachUnderDoesNotTrip() {
        val clock = FakeClock()
        val surface = Surface(clock, Costs("a" to 500L, "b" to 500L))
        val registry = registry(clock)
        registry.enabled = true
        registry.claim("pkg", surface, listOf(claimOf("pkg", "a", 0), claimOf("pkg", "b", 1)))

        val report = registry.deliver(fragment("a", 0), fragment("b", 1))
        assertEquals(2, report.delivered, "计时按片段各算各的，不按同帧总和")
        assertEquals(0, report.timeouts)
        assertEquals(1000L, clock.read(), "假钟总推进 = 两片段耗时之和")
    }

    @Test
    fun nonPositiveThresholdDisablesTheFuse() {
        for (timeout in listOf(0L, -1L)) {
            val clock = FakeClock()
            val surface = Surface(clock, Costs("slow" to 10_000L))
            val registry = registry(clock, timeoutMs = timeout)
            registry.enabled = true
            registry.claim("pkg", surface, listOf(claimOf("pkg", "slow")))

            val report = registry.deliver(fragment("slow"))
            assertEquals(1, report.delivered, "阈值 <= 0 时熔断关闭：timeout=$timeout")
            assertEquals(0, report.timeouts)
        }
    }

    @Test
    fun clockRewindDoesNotKillHealthyFragment() {
        val clock = FakeClock(now = 10_000L)
        val surface = FragmentSurface { clock.advance(-5_000L) }
        val registry = registry(clock)
        registry.enabled = true
        registry.claim("pkg", surface, listOf(claimOf("pkg", "rewind")))

        val report = registry.deliver(fragment("rewind"))
        assertEquals(1, report.delivered, "时钟回拨得到负数，严格大于自然不成立")
        assertEquals(0, report.timeouts)
    }

    @Test
    fun claimRevivesTombstonedFragment() {
        val clock = FakeClock()
        val presented = mutableListOf<String>()
        // 第一次交付故意慢（被摘），复活后变快：证明 claim() 清墓碑后允许复归。
        val surface = FragmentSurface { frame ->
            presented += frame.fragment.id.role
            clock.advance(if (presented.size == 1) 801L else 0L)
        }
        val registry = registry(clock)
        registry.enabled = true
        registry.claim("pkg", surface, listOf(claimOf("pkg", "slow")))
        registry.deliver(fragment("slow"))

        // 修复后重新声明同一包：这是接管方唯一的复活入口。
        registry.claim("pkg", surface, listOf(claimOf("pkg", "slow")))
        val revived = registry.deliver(fragment("slow"))
        assertEquals(1, revived.delivered, "claim() 清墓碑后允许复归")
        assertEquals(2, presented.size)
    }

    @Test
    fun disablingThenEnablingClearsTombstones() {
        val clock = FakeClock()
        val presented = mutableListOf<String>()
        val surface = FragmentSurface { frame ->
            presented += frame.fragment.id.role
            clock.advance(if (presented.size == 1) 801L else 0L)
        }
        val registry = registry(clock)
        registry.enabled = true
        registry.claim("pkg", surface, listOf(claimOf("pkg", "slow")))
        registry.deliver(fragment("slow"))

        registry.enabled = false
        registry.enabled = true
        val revived = registry.deliver(fragment("slow"))
        assertEquals(1, revived.delivered, "关→开是一次干净重启，墓碑清空")
        assertEquals(2, presented.size)
    }

    @Test
    fun updateClaimsKeepsTombstone() {
        val clock = FakeClock()
        val surface = Surface(clock, Costs("slow" to 801L))
        val registry = registry(clock)
        registry.enabled = true
        registry.claim("pkg", surface, listOf(claimOf("pkg", "slow")))
        registry.deliver(fragment("slow"))

        registry.updateClaims("pkg", surface, listOf(claimOf("pkg", "slow")))
        val stillDead = registry.deliver(fragment("slow"))
        assertEquals(0, stillDead.delivered, "逐帧刷新声明不能悄悄复活死手")
        assertEquals(1, surface.presented.size)
    }
}
