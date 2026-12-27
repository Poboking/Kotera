package com.kotera.port.render.frame

import com.kotera.port.core.screen.ScreenKeyBuilder
import com.kotera.port.render.glyph.CellMetrics
import com.kotera.port.render.sprite.Raster
import com.kotera.port.render.view.ConsoleScreen
import com.kotera.port.render.view.ScreenComposer
import com.kotera.port.render.view.ScreenRows
import com.kotera.port.render.view.ScreenScene
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

private const val RECT_COL_END = 20

/**
 * 混合渲染底座（HYBRID-UI-1 / W2）的判据 J1/J2/J3/J4/J5/J7。
 *
 * 本组只钉**片段契约**：多包同帧叠加、分片死手开关、四键仲裁、半角格矩形对齐、
 * 命中闸层序与总开关零成本旁路。像素级接管由后续波次（真绘制接管）负责，这里用
 * 「几何 + 栅格边界」把「矩形内没有原版与接管混合像素」钉死：片段矩形必须落在整格
 * 边界上，否则任何接管方都会在边界上叠出半格混色。
 */
class FragmentHybridContractTest {

    private val metrics = CellMetrics(requestedFontPixelSize = 25, requestedLineHeight = 25)

    private fun blankScreen(width: Int = 20, heightLines: Int = 6): ConsoleScreen =
        ConsoleScreen(clientWidth = width, maxLog = 100, heightLines = heightLines)

    private data class Rank(
        val priority: Int = 0,
        val order: Int = 0,
        val matchPrecision: Int = 0,
        val hitPolicy: HitPolicy = HitPolicy.SWALLOW,
    )

    private fun snapshot(
        role: String,
        rowStart: Int,
        rowEnd: Int,
        screenKey: String = "SK",
    ): FragmentSnapshot = FragmentSnapshot(
        id = FragmentId(screenKey, role),
        rect = FragmentRect(rowStart, rowEnd, 0, RECT_COL_END),
        kind = FragmentKind.TEXT_BLOCK,
        title = role,
    )

    private fun claim(
        packageId: String,
        fragment: FragmentSnapshot,
        layer: LayerKind = LayerKind.BASE,
        rank: Rank = Rank(),
    ): LayerClaim = LayerClaim(
        packageId = packageId,
        fragmentId = fragment.id,
        layer = layer,
        priority = rank.priority,
        order = rank.order,
        matchPrecision = rank.matchPrecision,
        hitPolicy = rank.hitPolicy,
    )

    private fun register(
        registry: FragmentSurfaceRegistry,
        calls: MutableMap<String, Int>,
        fragment: FragmentSnapshot,
        suffix: String,
        rank: Rank = Rank(),
    ) {
        val packageId = if (suffix.startsWith("pkg.")) suffix else "pkg." + suffix
        registry.claim(
            packageId,
            FragmentSurface { calls.merge(suffix, 1, Int::plus) },
            listOf(claim(packageId, fragment, rank = rank)),
        )
    }

    @Test
    fun j1MultiPackageSameFrameAllDelivered() {
        val registry = FragmentSurfaceRegistry()
        registry.enabled = true
        val header = snapshot("header@0", 0, 1)
        val buttons = snapshot("buttons@1", 1, 2)
        val seenA = ArrayList<FragmentFrame>()
        val seenB = ArrayList<FragmentFrame>()
        registry.claim("pkg.a", FragmentSurface { seenA += it }, listOf(claim("pkg.a", header)))
        registry.claim("pkg.b", FragmentSurface { seenB += it }, listOf(claim("pkg.b", buttons)))

        val report = registry.deliverAll(7L, null, listOf(header, buttons), blankScreen())

        assertTrue(report.enabled)
        assertEquals(2, report.delivered, "跨包互不冲突的片段必须同帧全部交付")
        assertEquals(0, report.conflicts)
        assertEquals(2, report.resolved.size)
        assertEquals(listOf("header@0"), seenA.map { it.fragment.id.role })
        assertEquals(listOf("buttons@1"), seenB.map { it.fragment.id.role })
        assertEquals(2L, registry.stats().delivered)
    }

    @Test
    fun j2FailedFragmentOnlyItselfIsRemovedAndOthersKeepFlowing() {
        val registry = FragmentSurfaceRegistry()
        registry.enabled = true
        val first = snapshot("text@0", 0, 1)
        val broken = snapshot("text@1", 1, 2)
        val last = snapshot("text@2", 2, 3)
        var callsA = 0
        var callsB = 0
        var callsC = 0
        registry.claim("pkg.a", FragmentSurface { callsA += 1 }, listOf(claim("pkg.a", first)))
        registry.claim("pkg.b", FragmentSurface {
            callsB += 1
            error("片段渲染器炸了")
        }, listOf(claim("pkg.b", broken)))
        registry.claim("pkg.c", FragmentSurface { callsC += 1 }, listOf(claim("pkg.c", last)))

        val report = registry.deliverAll(1L, null, listOf(first, broken, last), blankScreen())

        assertEquals(2, report.delivered)
        assertEquals(1, report.failures)
        assertEquals(listOf("pkg.a", "pkg.c"), report.resolved.map { it.claim.packageId }.sorted())
        assertTrue(report.resolved.none { it.claim.packageId == "pkg.b" }, "被摘片段必须从生效集消失")
        assertEquals(1, callsA)
        assertEquals(1, callsB)
        assertEquals(1, callsC)
        assertEquals(1, registry.stats().failures)

        val second = registry.deliverAll(2L, null, listOf(first, broken, last), blankScreen())
        assertEquals(2, second.delivered, "第二帧里健康片段继续")
        assertEquals(0, second.failures)
        assertEquals(1, callsB, "被摘的包 + 片段不许再被调用")
        assertEquals(2, callsA)
        assertEquals(2, callsC)
    }

    @Test
    fun j3FourKeyArbitrationDropsOnlyConflictingFragment() {
        val registry = FragmentSurfaceRegistry()
        registry.enabled = true
        val byPrecision = snapshot("panel@0", 0, 2)
        val byPriority = snapshot("panel@1", 2, 4)
        val byOrder = snapshot("panel@2", 4, 5)
        val byPackage = snapshot("panel@3", 5, 6)
        val calls = LinkedHashMap<String, Int>()

        register(registry, calls, byPrecision, "prec.low", Rank(priority = 99, matchPrecision = 1))
        register(registry, calls, byPrecision, "prec.high", Rank(order = 99, matchPrecision = 9))
        register(registry, calls, byPriority, "prio.low", Rank(priority = 1, matchPrecision = 5))
        register(registry, calls, byPriority, "prio.high", Rank(priority = 9, order = 99, matchPrecision = 5))
        register(registry, calls, byOrder, "order.late", Rank(order = 9, matchPrecision = 5))
        register(registry, calls, byOrder, "order.early", Rank(matchPrecision = 5))
        register(registry, calls, byPackage, "pkg.zzz", Rank(matchPrecision = 5))
        register(registry, calls, byPackage, "pkg.aaa", Rank(matchPrecision = 5))

        val report = registry.deliverAll(
            1L,
            null,
            listOf(byPrecision, byPriority, byOrder, byPackage),
            blankScreen(),
        )

        assertEquals(4, report.delivered, "四个身份各出且仅出一个胜者")
        assertEquals(4, report.conflicts, "每个身份各丢一个败者")
        assertEquals(
            setOf("prec.high", "prio.high", "order.early", "pkg.aaa"),
            calls.keys,
            "matchPrecision 降序 -> priority 降序 -> order 升序 -> packageId 字典序升序",
        )
        assertFalse(calls.containsKey("prec.low"), "败者只丢该片段，不参与交付")
        assertFalse(calls.containsKey("prio.low"))
        assertEquals(4, registry.stats().conflicts)
    }

    @Test
    fun j4ExtractedRectanglesAreCellAlignedAndLeaveNoMixedPixels() {
        val console = ConsoleScreen(clientWidth = 20, maxLog = 100, heightLines = 6)
        console.submit(
            listOf(
                ScreenRows.textLine("【菜单】"),
                ScreenRows.line(
                    ScreenRows.pad(1),
                    ScreenRows.button("[－]", -1L),
                    ScreenRows.pad(1),
                    ScreenRows.button("[＋]", 1L),
                ),
                ScreenRows.textLine("AAAAAAAA"),
                ScreenRows.textLine("BBBBBBBB"),
            ),
        )
        val key = ScreenKeyBuilder.buildTexts("J4", console.snapshotText())
        val fragments = FragmentExtractor.extract(console, key)
        assertTrue(fragments.size >= 2, "菜单屏至少要拆出标题与按钮/正文片段")
        val rowCount = console.visibleRows().size
        val composer = ScreenComposer(clientWidthCells = 20, heightLines = 6, metrics = metrics)
        val scene = ScreenScene()
        val original = composer.compose(console.list.render(), rowCount, scene)
        val takeover = 0xFF00FF00.toInt()

        for (fragment in fragments) {
            assertCellAligned(fragment, original, rowCount, composer, takeover)
        }
    }

    /** 断言片段矩形整格落在画布上，且矩形外一格没有任何接管色渗漏（J4 逐像素口径）。 */
    private fun assertCellAligned(
        fragment: FragmentSnapshot,
        original: Raster,
        rowCount: Int,
        composer: ScreenComposer,
        takeover: Int,
    ) {
        val rect = fragment.rect
        assertFalse(rect.isEmpty, "提取器不得产出空矩形")
        assertTrue(rect.rowEnd <= rowCount, "行上界必须在可见行窗口内：rect 与 rowCount")
        assertTrue(rect.colEnd <= RECT_COL_END, "列上界必须在半角格宽内")
        val left = metrics.cellsToPixels(rect.colStart)
        val right = metrics.cellsToPixels(rect.colEnd)
        val top = composer.rowTopPx(rect.rowStart, rowCount)
        val bottom = composer.rowTopPx(rect.rowEnd, rowCount)
        assertTrue(left in 0 until right, "像素左沿必须非空")
        assertTrue(right <= original.width, "像素右沿不得越出画布")
        assertTrue(top in 0 until bottom, "像素上沿必须非空")
        assertTrue(bottom <= original.height, "像素下沿不得越出画布")

        val shot = Raster(original.width, original.height)
        original.pixels.copyInto(shot.pixels)
        shot.fillRect(left, top, right - left, bottom - top, takeover)

        val midX = (left + right - 1) / 2
        val midY = (top + bottom - 1) / 2
        val boundary = listOf(
            left to top,
            right - 1 to top,
            left to bottom - 1,
            right - 1 to bottom - 1,
            midX to top,
            midX to bottom - 1,
            left to midY,
            right - 1 to midY,
        )
        for ((x, y) in boundary) {
            assertEquals(takeover, shot.pixelAt(x, y), "边界 8 点必须整格落在矩形内")
            assertEquals(255, shot.pixelAt(x, y) ushr 24, "边界点不得是混合/半透明像素")
        }
        assertEquals(takeover, shot.pixelAt(midX, midY), "矩形中心必须整体属于接管方")

        if (left > 0) {
            assertEquals(original.pixelAt(left - 1, midY), shot.pixelAt(left - 1, midY), "左沿外一格不得渗色")
        }
        if (right < original.width) {
            assertEquals(original.pixelAt(right, midY), shot.pixelAt(right, midY), "右沿外一格不得渗色")
        }
        if (top > 0) {
            assertEquals(original.pixelAt(midX, top - 1), shot.pixelAt(midX, top - 1), "上沿外一格不得渗色")
        }
        if (bottom < original.height) {
            assertEquals(original.pixelAt(midX, bottom), shot.pixelAt(midX, bottom), "下沿外一格不得渗色")
        }
    }

    @Test
    fun j5HitGateUsesDecorPanelBaseOrderAndHonoursForward() {
        val decor = snapshot("decor@0", 0, 2)
        val panel = snapshot("panel@0", 0, 2)
        val base = snapshot("base@0", 0, 2)
        val decorClaim = ResolvedFragmentClaim(claim("pkg.decor", decor, LayerKind.DECOR), decor)
        val panelClaim = ResolvedFragmentClaim(claim("pkg.panel", panel, LayerKind.PANEL), panel)
        val baseClaim = ResolvedFragmentClaim(claim("pkg.base", base, LayerKind.BASE), base)
        val gate = FragmentSurfaceRegistry().hitGate(listOf(baseClaim, panelClaim, decorClaim), visibleRowBase = 3)

        val swallowed = assertIs<HitResolution.Swallowed>(gate.resolve(3, 0))
        assertEquals("pkg.decor", swallowed.claim.claim.packageId, "DECOR 层最上，必须拦下")
        assertIs<HitResolution.Forward>(gate.resolve(0, 0), "快照行小于可见行基址，必须放行")
        assertIs<HitResolution.Forward>(gate.resolve(9, 0), "矩形外必须放行")

        val forwardDecor = ResolvedFragmentClaim(
            claim("pkg.decor", decor, LayerKind.DECOR, Rank(hitPolicy = HitPolicy.FORWARD)),
            decor,
        )
        val forwarded = assertIs<HitResolution.Swallowed>(
            FragmentSurfaceRegistry().hitGate(
                listOf(baseClaim, panelClaim, forwardDecor),
                visibleRowBase = 3,
            ).resolve(3, 0),
        )
        assertEquals("pkg.panel", forwarded.claim.claim.packageId, "DECOR 放行后由 PANEL 接管")

        val allForward = FragmentSurfaceRegistry().hitGate(
            listOf(
                baseClaim.copy(claim = baseClaim.claim.copy(hitPolicy = HitPolicy.FORWARD)),
                panelClaim.copy(claim = panelClaim.claim.copy(hitPolicy = HitPolicy.FORWARD)),
                forwardDecor,
            ),
            visibleRowBase = 3,
        ).resolve(3, 0)
        assertIs<HitResolution.Forward>(allForward, "三层全部放行才轮到引擎按钮面")
    }

    @Test
    fun j7DisabledRegistryCallsNothingAndKeepsPixelsIdentical() {
        val registry = FragmentSurfaceRegistry()
        var calls = 0
        val fragment = snapshot("text@0", 0, 1)
        registry.claim("pkg.a", FragmentSurface { calls += 1 }, listOf(claim("pkg.a", fragment)))

        val console = blankScreen(heightLines = 4)
        console.submit(listOf(ScreenRows.textLine("AAAA"), ScreenRows.textLine("BBBB")))
        val composer = ScreenComposer(clientWidthCells = 20, heightLines = 4, metrics = metrics)
        val scene = ScreenScene()
        val rowCount = console.visibleRows().size
        val before = composer.compose(console.list.render(), rowCount, scene)

        val report = registry.deliverAll(
            1L, null, listOf(fragment), console, FragmentFrameSpec(scene = scene, clockMs = 5L),
        )

        val after = composer.compose(console.list.render(), rowCount, scene)
        assertFalse(report.enabled, "缺省关态")
        assertEquals(0, report.delivered)
        assertEquals(0, calls, "关态不许调任何 present（J7 零成本旁路）")
        assertEquals(0L, registry.stats().delivered)
        assertTrue(before.pixels.contentEquals(after.pixels), "关态交付不得改动任何像素")
    }

    @Test
    fun updateClaimsPreservesDeadFragmentsAcrossFrames() {
        val registry = FragmentSurfaceRegistry()
        registry.enabled = true
        val healthy = snapshot("stepper.気力", 0, 1)
        val broken = snapshot("stepper.体力", 1, 2)
        var brokenCalls = 0
        var healthyCalls = 0
        val surface = FragmentSurface { frame ->
            if (frame.fragment.id == broken.id) {
                brokenCalls += 1
                error("体力渲染器异常")
            }
            healthyCalls += 1
        }
        val claims = listOf(claim("pkg.ct", healthy), claim("pkg.ct", broken))
        registry.claim("pkg.ct", surface, claims)

        val first = registry.deliverAll(1L, null, listOf(healthy, broken), blankScreen())
        assertEquals(1, first.delivered)
        assertEquals(1, first.failures)
        assertEquals(1, brokenCalls)
        assertEquals(1, healthyCalls)

        // 下一帧用 updateClaims 刷新声明：已摘除的 broken 必须保持摘除，不再复活调用 present。
        registry.updateClaims("pkg.ct", surface, claims)
        val second = registry.deliverAll(2L, null, listOf(healthy, broken), blankScreen())
        assertEquals(1, second.delivered)
        assertEquals(0, second.failures)
        assertEquals(1, brokenCalls)
        assertEquals(2, healthyCalls)
    }
}
