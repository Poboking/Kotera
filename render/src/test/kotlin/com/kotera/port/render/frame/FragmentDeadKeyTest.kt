package com.kotera.port.render.frame

import com.kotera.port.render.view.ConsoleScreen
import com.kotera.port.render.view.ScreenRows
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

/**
 * 墓碑键稳定性与有界淘汰的定向回归（HYBRID-REFACTOR-1 / P0-2）。
 *
 * 三条口径：
 * 1. 屏标识尾部的正文哈希变化后，同一片段仍命中墓碑（内容变了不等于片段换了）；
 * 2. 角色尾部的视口行号变化后同样命中墓碑（滚动不等于片段换了）；
 * 3. 墓碑表有 256 条硬上界，超限淘汰最早一条（最老片段获得一次重试机会），
 *    并且 [FragmentSurfaceRegistry.resetDead] 能把墓碑整表清空。
 */
class FragmentDeadKeyTest {

    private val screen = ConsoleScreen(clientWidth = 40, maxLog = 20, heightLines = 5).also {
        it.submit(listOf(ScreenRows.textLine("帧")))
    }

    /** 只会崩的接管口：记录被调用次数后抛错。 */
    private class Broken : FragmentSurface {
        var calls = 0

        override fun present(frame: FragmentFrame) {
            calls += 1
            error("画不出来")
        }
    }

    private fun fragment(screenKey: String, role: String): FragmentSnapshot = FragmentSnapshot(
        id = FragmentId(screenKey, role),
        rect = FragmentRect(0, 1, 0, 40),
        kind = FragmentKind.PANEL,
        title = role,
    )

    private fun claimOf(packageId: String, screenKey: String, role: String): LayerClaim = LayerClaim(
        packageId = packageId,
        fragmentId = FragmentId(screenKey, role),
        layer = LayerKind.PANEL,
    )

    private fun FragmentSurfaceRegistry.deliver(fragment: FragmentSnapshot): FragmentDeliveryReport =
        deliverAll(epoch = 1L, screenKey = null, fragments = listOf(fragment), screen = screen)

    @Test
    fun contentHashChangeKeepsTombstone() {
        val surface = Broken()
        val registry = FragmentSurfaceRegistry()
        registry.enabled = true
        registry.claim("pkg", surface, listOf(claimOf("pkg", "SHOW_USERCOM@1a2b#aa11", "PANEL@2")))

        val first = registry.deliver(fragment("SHOW_USERCOM@1a2b#aa11", "PANEL@2"))
        assertEquals(1, first.failures, "首次崩溃要摘除该片段")
        assertEquals(1, surface.calls)

        registry.updateClaims("pkg", surface, listOf(claimOf("pkg", "SHOW_USERCOM@1a2b#bb22", "PANEL@2")))
        val second = registry.deliver(fragment("SHOW_USERCOM@1a2b#bb22", "PANEL@2"))
        assertEquals(0, second.failures, "只有内容哈希变了，墓碑必须继续命中")
        assertEquals(0, second.delivered)
        assertEquals(1, surface.calls, "墓碑命中在候选阶段，不再调用 present")
    }

    @Test
    fun viewportRowSuffixChangeKeepsTombstone() {
        val surface = Broken()
        val registry = FragmentSurfaceRegistry()
        registry.enabled = true
        registry.claim("pkg", surface, listOf(claimOf("pkg", "SHOW_USERCOM@1a2b", "PANEL@2")))

        registry.deliver(fragment("SHOW_USERCOM@1a2b", "PANEL@2"))
        assertEquals(1, surface.calls)

        registry.updateClaims("pkg", surface, listOf(claimOf("pkg", "SHOW_USERCOM@1a2b", "PANEL@7")))
        val second = registry.deliver(fragment("SHOW_USERCOM@1a2b", "PANEL@7"))
        assertEquals(0, second.failures, "只有视口行后缀变了，墓碑必须继续命中")
        assertEquals(1, surface.calls, "滚动后不得让被摘片段复活")
    }

    @Test
    fun deadEntriesAreBoundedAt256AndEvictOldest() {
        val surfaces = ArrayList<Broken>()
        val registry = FragmentSurfaceRegistry()
        registry.enabled = true
        for (i in 0 until 300) {
            val surface = Broken()
            surfaces += surface
            registry.claim("pkg" + i, surface, listOf(claimOf("pkg" + i, "SCREEN", "R" + i)))
            registry.deliver(fragment("SCREEN", "R" + i))
        }
        assertEquals(300, surfaces.sumOf { it.calls }, "每个片段首次都要真的交付一次")

        registry.deliver(fragment("SCREEN", "R0"))
        assertEquals(2, surfaces[0].calls, "最老墓碑已被淘汰，允许重试")

        registry.deliver(fragment("SCREEN", "R299"))
        assertEquals(1, surfaces[299].calls, "新墓碑仍在表内，不重复交付")
    }

    @Test
    fun resetDeadRevivesEveryTombstonedFragment() {
        val surface = Broken()
        val registry = FragmentSurfaceRegistry()
        registry.enabled = true
        registry.claim("pkg", surface, listOf(claimOf("pkg", "SCREEN@k", "PANEL")))

        registry.deliver(fragment("SCREEN@k", "PANEL"))
        assertEquals(1, surface.calls)

        registry.resetDead()
        registry.deliver(fragment("SCREEN@k", "PANEL"))
        assertEquals(2, surface.calls, "resetDead 清空墓碑后片段重新交付（仍失败就再摘一次）")
        assertEquals(2, registry.stats().failures)
    }

    @Test
    fun errorMarksTombstoneRecordsFailureAndRethrows() {
        val oom = OutOfMemoryError("simulated")
        var calls = 0
        val surface = FragmentSurface {
            calls += 1
            throw oom
        }
        val registry = FragmentSurfaceRegistry()
        registry.enabled = true
        registry.claim("pkg", surface, listOf(claimOf("pkg", "SCREEN@k", "PANEL")))

        val thrown = assertFailsWith<OutOfMemoryError> {
            registry.deliver(fragment("SCREEN@k", "PANEL"))
        }
        assertSame(oom, thrown)
        assertEquals(1, registry.stats().failures)
        // 墓碑已落账，后续同片段不会再被调用
        val after = registry.deliver(fragment("SCREEN@k", "PANEL"))
        assertEquals(0, after.delivered)
        assertEquals(1, calls)
    }
}
