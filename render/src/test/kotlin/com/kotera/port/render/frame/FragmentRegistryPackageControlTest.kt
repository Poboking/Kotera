package com.kotera.port.render.frame

import com.kotera.port.render.view.ConsoleScreen
import com.kotera.port.render.view.ScreenRows
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 注册表包级管控（W4A）：单包读数、在册清单与暂停/恢复。
 *
 * 钉住三条口径：暂停包不参与交付也不参与命中；暂停与恢复都不清墓碑、不改失败计数；
 * 单包读数只记本包自己的账（冲突记在败者包上，超时记在超时包上）。
 */
class FragmentRegistryPackageControlTest {

    private val screen = ConsoleScreen(clientWidth = 40, maxLog = 20, heightLines = 5).also {
        it.submit(listOf(ScreenRows.textLine("包控")))
    }

    private fun fragment(role: String): FragmentSnapshot = FragmentSnapshot(
        id = FragmentId("SCREEN@k", role),
        rect = FragmentRect(0, 1, 0, 40),
        kind = FragmentKind.TEXT_BLOCK,
        title = role,
    )

    private fun claimOf(packageId: String, role: String): LayerClaim = LayerClaim(
        packageId = packageId,
        fragmentId = FragmentId("SCREEN@k", role),
        layer = LayerKind.PANEL,
    )

    private fun FragmentSurfaceRegistry.deliver(vararg roles: String): FragmentDeliveryReport =
        deliverAll(epoch = 1L, screenKey = null, fragments = roles.map(::fragment), screen = screen)

    @Test
    fun statsOfUnregisteredPackageIsNullAndRegistryListsPackages() {
        val registry = FragmentSurfaceRegistry()
        assertNull(registry.statsOf("pkg.missing"))
        registry.claim("pkg.b", FragmentSurface {}, listOf(claimOf("pkg.b", "b")))
        registry.claim("pkg.a", FragmentSurface {}, listOf(claimOf("pkg.a", "a")))

        assertEquals(listOf("pkg.b", "pkg.a"), registry.registeredPackages(), "按首次声明序")
        val stats = registry.statsOf("pkg.a")!!
        assertEquals("pkg.a", stats.packageId)
        assertEquals(1, stats.claims)
        assertFalse(stats.suspended)
        assertEquals(0L, stats.delivered)
    }

    @Test
    fun suspendedPackageIsNotDeliveredAndCountsStayFrozen() {
        val registry = FragmentSurfaceRegistry()
        registry.enabled = true
        var calls = 0
        registry.claim("pkg.a", FragmentSurface { calls += 1 }, listOf(claimOf("pkg.a", "a")))
        assertTrue(registry.suspend("pkg.a"))
        assertTrue(registry.isSuspended("pkg.a"))

        val paused = registry.deliver("a")
        assertEquals(0, paused.delivered)
        assertTrue(paused.resolved.isEmpty(), "暂停包不参与命中")
        assertEquals(0, calls)
        assertEquals(0, registry.statsOf("pkg.a")!!.failures, "暂停不改失败计数")
        assertEquals(0L, registry.stats().delivered)

        assertTrue(registry.resume("pkg.a"))
        assertFalse(registry.isSuspended("pkg.a"))
        assertEquals(1, registry.deliver("a").delivered)
        assertEquals(1, calls)
        assertEquals(1L, registry.statsOf("pkg.a")!!.delivered)
    }

    @Test
    fun suspensionDoesNotWashTombstones() {
        val registry = FragmentSurfaceRegistry()
        registry.enabled = true
        var brokenCalls = 0
        var healthyCalls = 0
        registry.claim("pkg.a", FragmentSurface {
            brokenCalls += 1
            error("片段渲染器炸了")
        }, listOf(claimOf("pkg.a", "broken")))
        registry.claim("pkg.b", FragmentSurface { healthyCalls += 1 }, listOf(claimOf("pkg.b", "healthy")))

        val first = registry.deliver("broken", "healthy")
        assertEquals(1, first.failures)
        assertEquals(1, registry.statsOf("pkg.a")!!.failures)

        registry.suspend("pkg.a")
        registry.suspend("pkg.b")
        val paused = registry.deliver("broken", "healthy")
        assertEquals(0, paused.delivered)
        assertEquals(0, paused.failures, "暂停期间不重试、不新增失败")
        assertEquals(1, brokenCalls, "暂停态不洗墓碑，也不重新调用")
        assertEquals(1, healthyCalls)

        registry.resume("pkg.b")
        val resumed = registry.deliver("broken", "healthy")
        assertEquals(1, resumed.delivered, "健康包恢复后继续交付")
        assertEquals(2, healthyCalls)
        assertEquals(1, brokenCalls, "墓碑仍在：坏片段不复活")
        assertEquals(1, registry.statsOf("pkg.a")!!.failures)
    }

    @Test
    fun conflictsCountOnLosingPackageOnly() {
        val registry = FragmentSurfaceRegistry()
        registry.enabled = true
        registry.claim("pkg.a", FragmentSurface {}, listOf(claimOf("pkg.a", "dup")))
        registry.claim("pkg.b", FragmentSurface {}, listOf(claimOf("pkg.b", "dup")))

        val report = registry.deliver("dup")
        assertEquals(1, report.conflicts, "同身份只留一个胜者")
        assertEquals(1L, registry.statsOf("pkg.a")!!.delivered)
        assertEquals(0L, registry.statsOf("pkg.b")!!.delivered)
        assertEquals(1, registry.statsOf("pkg.b")!!.conflicts, "冲突记在败者包上")
        assertEquals(0, registry.statsOf("pkg.a")!!.conflicts)
    }

    @Test
    fun timeoutCountsOnOwningPackage() {
        var now = 0L
        val registry = FragmentSurfaceRegistry(clockMs = { now }, fragmentTimeoutMs = 10L)
        registry.enabled = true
        registry.claim("pkg.slow", FragmentSurface { now += 11L }, listOf(claimOf("pkg.slow", "slow")))

        val report = registry.deliver("slow")
        assertEquals(1, report.timeouts)
        val stats = registry.statsOf("pkg.slow")!!
        assertEquals(1L, stats.timeouts)
        assertEquals(0, stats.failures)
        assertEquals(0L, stats.delivered)
    }

    @Test
    fun suspendRequiresRegisteredPackageAndReleaseClearsIt() {
        val registry = FragmentSurfaceRegistry()
        assertFalse(registry.suspend("pkg.missing"))
        registry.claim("pkg.a", FragmentSurface {}, listOf(claimOf("pkg.a", "a")))
        assertTrue(registry.suspend("pkg.a"))
        assertFalse(registry.suspend("pkg.a"), "重复暂停不再视为变化")

        registry.release("pkg.a")
        assertFalse(registry.isSuspended("pkg.a"), "撤销后暂停标记随之清除")
        assertFalse(registry.resume("pkg.a"))
        assertNull(registry.statsOf("pkg.a"))
    }

    @Test
    fun suspendedPackageLeavesActiveClaims() {
        val registry = FragmentSurfaceRegistry()
        registry.claim("pkg.a", FragmentSurface {}, listOf(claimOf("pkg.a", "a")))
        assertEquals(1, registry.activeClaims().size)

        registry.suspend("pkg.a")
        assertTrue(registry.activeClaims().isEmpty(), "暂停包不参与命中")

        registry.resume("pkg.a")
        assertEquals(1, registry.activeClaims().size)
    }
}
