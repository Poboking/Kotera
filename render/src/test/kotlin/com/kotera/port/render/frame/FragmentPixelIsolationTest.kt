package com.kotera.port.render.frame

import com.kotera.port.core.host.DisplayDivBlock
import com.kotera.port.core.screen.ScreenKey
import com.kotera.port.core.screen.ScreenKeyBuilder
import com.kotera.port.core.screen.ScreenRow
import com.kotera.port.core.screen.ScreenRowControl
import com.kotera.port.render.RenderLine
import com.kotera.port.render.RunKind
import com.kotera.port.render.TextRun
import com.kotera.port.render.displaylist.InlineGraphic
import com.kotera.port.render.glyph.CellMetrics
import com.kotera.port.render.sprite.Raster
import com.kotera.port.render.view.ConsoleFrame
import com.kotera.port.render.view.ConsoleScreen
import com.kotera.port.render.view.ScreenComposer
import com.kotera.port.render.view.ScreenRows
import com.kotera.port.render.view.ScreenScene
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val CELL_COLS = 20
private const val VISIBLE_ROWS = 6
private const val PANEL_HEIGHT_LINES = 9
private const val TAKEOVER_ARGB = 0xFF00FF00.toInt()

/**
 * 像素级接管隔离与图元感知的定点验证（J4/J7 升级档）。
 *
 * 三件事：接管矩形内外逐像素零混合；含 InlineGraphic 与 DisplayDivBlock 的片段必须
 * 标记 hasGraphic，且默认面板避让策略不得覆写它的像素；关态（registry 未启用）下复杂
 * 多帧逐字节等价、零调用。
 */
class FragmentPixelIsolationTest {

    private val metrics = CellMetrics(requestedFontPixelSize = 25, requestedLineHeight = 25)
    private val scene = ScreenScene()

    private data class PixelBox(val left: Int, val right: Int, val top: Int, val bottom: Int)

    @Test
    fun takeoverRectanglesArePixelExactOnComplexFrame() {
        val screen = screen()
        screen.submit(
            listOf(
                ScreenRows.textLine("【像素】"),
                stepperLine(),
                ScreenRows.line(ScreenRows.button("[确定]", 7L), ScreenRows.pad(1), ScreenRows.button("[取消]", 8L)),
                ScreenRows.textLine("第一段正文"),
                graphicLine("第二段带图元"),
                divLine("第三段带覆盖块"),
            ),
        )
        val fragments = FragmentExtractor.extract(screen, keyOf(screen))
        assertTrue(fragments.size >= 3, "复杂帧必须拆出多个片段")
        assertTrue(fragments.any { it.hasGraphic }, "含图元与 div 的帧必须至少有一段标记 hasGraphic")

        val composer = composer()
        val rowCount = screen.visibleRows().size
        val original = compose(screen, composer)
        for (fragment in fragments) {
            assertTrue(fragment.rect.rowEnd <= rowCount, "片段行上界必须在可见窗口内")
            assertTrue(fragment.rect.colEnd <= CELL_COLS, "片段列上界必须在半角格宽内")
            val box = boxOf(fragment.rect, composer, rowCount)
            assertTrue(box.right <= original.width)
            assertTrue(box.bottom <= original.height)
            val shot = copyOf(original)
            shot.fillRect(box.left, box.top, box.right - box.left, box.bottom - box.top, TAKEOVER_ARGB)
            assertTakeoverExact(box, shot, fragment.id.role)
            assertNoBleed(box, original, shot, fragment.id.role)
        }
    }

    @Test
    fun graphicPanelsAreFlaggedAndAvoidedByDefaultStrategy() {
        val screen = screen(PANEL_HEIGHT_LINES)
        screen.submit(
            listOf(
                ScreenRows.textLine("────────"),
                ScreenRows.textLine("普通面板甲"),
                ScreenRows.textLine("────────"),
                ScreenRows.textLine("────────"),
                graphicLine("图元面板乙"),
                ScreenRows.textLine("────────"),
                ScreenRows.textLine("────────"),
                divLine("覆盖面板丙"),
                ScreenRows.textLine("────────"),
            ),
        )
        val extracted = FragmentExtractor.extractWithStats(screen, keyOf(screen))
        val panels = extracted.fragments.filter { it.kind == FragmentKind.PANEL }
        assertEquals(3, panels.size, "三段 div 分隔的面板各成一片")
        assertEquals(listOf(false, true, true), panels.map { it.hasGraphic })
        assertEquals(listOf("dtd", "dtd", "dtd"), panels.map { it.shapeSignature })
        assertEquals(2, extracted.stats.graphicRows, "一行 InlineGraphic + 一行 DisplayDivBlock")

        val composer = composer(PANEL_HEIGHT_LINES)
        val rowCount = screen.visibleRows().size
        val original = compose(screen, composer)
        val shot = copyOf(original)
        var skipped = 0
        for (fragment in extracted.fragments) {
            if (fragment.kind == FragmentKind.PANEL && fragment.hasGraphic) {
                skipped += 1
                continue
            }
            val box = boxOf(fragment.rect, composer, rowCount)
            shot.fillRect(box.left, box.top, box.right - box.left, box.bottom - box.top, TAKEOVER_ARGB)
        }
        assertEquals(2, skipped, "两张含图元/div 的面板按默认避让策略跳过")
        for (panel in panels.filter { it.hasGraphic }) {
            assertRectUnchanged(boxOf(panel.rect, composer, rowCount), original, shot)
        }
        val plainBox = boxOf(panels.first { !it.hasGraphic }.rect, composer, rowCount)
        val midX = (plainBox.left + plainBox.right - 1) / 2
        val midY = (plainBox.top + plainBox.bottom - 1) / 2
        assertEquals(TAKEOVER_ARGB, shot.pixelAt(midX, midY), "无图元面板默认被接管")
    }

    @Test
    fun disabledRegistryKeepsComplexFramesByteIdentical() {
        val registry = FragmentSurfaceRegistry()
        var calls = 0
        val screen = screen()
        val dirty = screen.submit(complexRows())
        val key = keyOf(screen)
        val fragments = FragmentExtractor.extract(screen, key)
        assertTrue(fragments.isNotEmpty())
        registry.claim("pkg.j7", FragmentSurface { calls += 1 }, fragments.map { claimOf(it) })

        val frame = ConsoleFrame(composer())
        val first = copyOf(frame.draw(screen, dirty, scene))
        val report = registry.deliverAll(1L, key, fragments, screen, FragmentFrameSpec(scene = scene, clockMs = 7L))
        val second = frame.draw(screen, dirty, scene)

        assertFalse(report.enabled, "缺省关态")
        assertEquals(0, report.delivered)
        assertEquals(0, calls, "关态不许调任何 present")
        assertEquals(0L, registry.stats().delivered)
        assertTrue(first.pixels.contentEquals(second.pixels), "关态：同屏两次重绘必须逐字节等价")

        val scrollDirty = screen.submit(List(8) { ScreenRows.textLine("滚动行 " + it) })
        val scrolled = copyOf(frame.draw(screen, scrollDirty, scene))
        val scrolledKey = keyOf(screen)
        val scrolledFragments = FragmentExtractor.extract(screen, scrolledKey)
        val scrollReport = registry.deliverAll(
            2L, scrolledKey, scrolledFragments, screen, FragmentFrameSpec(clockMs = 9L),
        )
        val afterScroll = frame.draw(screen, scrollDirty, scene)
        assertFalse(scrollReport.enabled)
        assertEquals(0, calls)
        assertTrue(scrolled.pixels.contentEquals(afterScroll.pixels), "关态滚屏帧必须逐字节等价")
    }

    @Test
    fun stableIdentitySurvivesRowShiftAndContentChange() {
        val base = listOf(
            ScreenRows.textLine("体力 2300/2300"),
            ScreenRows.textLine("気力 2000/2000"),
            ScreenRows.textLine("说明文字"),
        )
        val shifted = listOf(ScreenRows.textLine("前导行")) + base
        val changed = listOf(
            ScreenRows.textLine("体力 999/2300"),
            ScreenRows.textLine("気力 1/2000"),
            ScreenRows.textLine("说明文字"),
        )
        val expected = idsOf(extract(base))
        assertEquals(expected, idsOf(extract(changed)), "读数变化不得让角色身份漂移")
        assertTrue(expected.contains("status" to 0), "状态带身份 = 稳定类别 + instance 0")
        assertTrue(expected.none { it.first.contains("@") }, "角色不得再拼 @行号")

        // 正文不占注册表槽位，身份口径是「同角色按出现序编号」：上方多一行正文，只把 text 的
        // instance 挤后一号，状态带这类真槽位必须原地不动。
        val shiftedIds = idsOf(extract(shifted))
        assertEquals(
            expected.filterNot { it.first == "text" }.toSet(),
            shiftedIds.filterNot { it.first == "text" }.toSet(),
            "上方多一行不得让非正文角色漂移",
        )
        assertEquals(listOf("text" to 0, "status" to 0, "text" to 1), shiftedIds, "正文按出现顺序编号")
    }

    @Test
    fun extractionStatsCountUnrecognizedRows() {
        val screen = screen()
        screen.submit(
            listOf(
                ScreenRows.textLine("【统计】"),
                ScreenRows.textLine("────────"),
                ScreenRows.textLine("正文行"),
                ScreenRows.textLine(" "),
            ),
        )
        val stats = FragmentExtractor.extractWithStats(screen, keyOf(screen)).stats
        assertEquals(stats.totalRows, stats.recognizedRows + stats.unrecognizedRows)
        assertEquals(stats.totalRows, stats.shapeSignature.length)
        assertEquals(0, stats.graphicRows)

        val plain = screen()
        plain.submit(listOf(ScreenRows.textLine("────────"), ScreenRows.textLine("────────")))
        val plainStats = FragmentExtractor.extractWithStats(plain, keyOf(plain)).stats
        assertEquals(2, plainStats.totalRows)
        assertEquals(2, plainStats.unrecognizedRows, "不足面板行数的分隔线保持未识别")
    }

    @Test
    fun customStatusMarkersExtendExtractionVocabulary() {
        val screen = screen()
        screen.submit(listOf(ScreenRows.textLine("気合 30"), ScreenRows.textLine("说明文字")))
        val key = keyOf(screen)
        val plain = FragmentExtractor.extractWithStats(screen, key)
        assertEquals(0, plain.fragments.count { it.kind == FragmentKind.STATUS_BAR })
        val extended = FragmentExtractor.extractWithStats(screen, key, extraStatusMarkers = setOf("気合"))
        assertEquals(1, extended.fragments.count { it.kind == FragmentKind.STATUS_BAR }, "第三方词表经 extraMarkers 生效")
    }

    private fun screen(heightLines: Int = VISIBLE_ROWS): ConsoleScreen =
        ConsoleScreen(clientWidth = CELL_COLS, maxLog = 100, heightLines = heightLines)

    private fun composer(heightLines: Int = VISIBLE_ROWS): ScreenComposer =
        ScreenComposer(clientWidthCells = CELL_COLS, heightLines = heightLines, metrics = metrics)

    private fun compose(screen: ConsoleScreen, composer: ScreenComposer): Raster =
        composer.compose(screen.list.render(), screen.visibleRows().size, scene)

    /**
     * 与生产侧同款的结构指纹：按钮命中表按快照行折进 [ScreenRow] 再建键。
     *
     * 不能只喂文本（buildTexts）：步进/按钮形状要靠控件才判得出来，只喂文本会把可交互行
     * 当成正文，提取面就退化了。
     */
    private fun keyOf(screen: ConsoleScreen): ScreenKey {
        val texts = screen.snapshotText()
        val controls = Array(texts.size) { mutableListOf<ScreenRowControl>() }
        val offset = screen.hitRowBase - screen.visibleRowBase
        for (target in screen.buttons.all()) {
            val row = target.row + offset
            if (row in texts.indices) {
                controls[row] += ScreenRowControl(
                    label = target.label.orEmpty(),
                    submitValue = target.value.toString(),
                    colStart = target.colStart,
                    colEnd = target.colEnd,
                )
            }
        }
        return ScreenKeyBuilder.build(
            "PIXEL",
            texts.mapIndexed { index, text -> ScreenRow(text, controls[index]) },
        )
    }

    private fun complexRows(): List<RenderLine> = listOf(
        ScreenRows.textLine("【混合】"),
        stepperLine(),
        ScreenRows.line(ScreenRows.button("[确定]", 7L)),
        ScreenRows.textLine("正文甲"),
        graphicLine("正文乙"),
        divLine("正文丙"),
    )

    private fun stepperLine(): RenderLine = ScreenRows.line(
        ScreenRows.pad(1),
        ScreenRows.button("[－]", -1L),
        ScreenRows.pad(1),
        ScreenRows.button("[＋]", 1L),
    )

    private fun graphicLine(text: String): RenderLine = ScreenRows.line(
        TextRun(
            text = text,
            fore = ScreenRows.DEFAULT_FORE,
            back = null,
            styleMask = 0,
            fontName = ScreenRows.DEFAULT_FONT,
            kind = RunKind.IMAGE,
            graphic = InlineGraphic.Rect(
                xOffsetPx = 0,
                yOffsetPx = 0,
                widthPx = 25,
                heightPx = 25,
                colorArgb = 0xFF3366CC.toInt(),
                widthCells = 1,
            ),
        ),
    )

    private fun divLine(text: String): RenderLine = RenderLine(
        runs = listOf(ScreenRows.run(text)),
        isLogicalLine = true,
        isLineEnd = true,
        divBlocks = listOf(divOverlayBlock()),
    )

    private fun divOverlayBlock(): DisplayDivBlock = DisplayDivBlock(
        altHeadTag = "<div>",
        anchorCol = 0,
        anchorPointXPx = 0,
        xOffsetPx = 0,
        divXOffsetPx = 0,
        pointYPx = 0,
        yOffsetPx = 0,
        widthPx = 50,
        heightPx = 25,
        subDivisionWidthPx = 0,
        depth = 0,
        backgroundColor = 0x003366,
        margin = emptyList(),
        padding = emptyList(),
        border = emptyList(),
        radius = emptyList(),
        borderColors = emptyList(),
        isRelative = true,
        isEscaped = true,
        children = emptyList(),
    )

    private fun extract(rows: List<RenderLine>): List<FragmentSnapshot> {
        val screen = screen()
        screen.submit(rows)
        return FragmentExtractor.extract(screen, keyOf(screen))
    }

    private fun idsOf(fragments: List<FragmentSnapshot>): List<Pair<String, Int>> =
        fragments.map { it.id.role to it.id.instance }

    private fun claimOf(fragment: FragmentSnapshot): LayerClaim = LayerClaim(
        packageId = "pkg.j7",
        fragmentId = fragment.id,
        layer = LayerKind.BASE,
    )

    private fun boxOf(rect: FragmentRect, composer: ScreenComposer, rowCount: Int): PixelBox = PixelBox(
        left = metrics.cellsToPixels(rect.colStart),
        right = metrics.cellsToPixels(rect.colEnd),
        top = composer.rowTopPx(rect.rowStart, rowCount),
        bottom = composer.rowTopPx(rect.rowEnd, rowCount),
    )

    private fun copyOf(raster: Raster): Raster {
        val copy = Raster(raster.width, raster.height)
        raster.pixels.copyInto(copy.pixels)
        return copy
    }

    private fun assertTakeoverExact(box: PixelBox, shot: Raster, role: String) {
        assertTrue(box.left in 0 until box.right, role + " 像素左沿必须非空")
        assertTrue(box.top in 0 until box.bottom, role + " 像素上沿必须非空")
        val midX = (box.left + box.right - 1) / 2
        val midY = (box.top + box.bottom - 1) / 2
        val points = listOf(
            box.left to box.top,
            box.right - 1 to box.top,
            box.left to box.bottom - 1,
            box.right - 1 to box.bottom - 1,
            midX to box.top,
            midX to box.bottom - 1,
            box.left to midY,
            box.right - 1 to midY,
            midX to midY,
        )
        for ((x, y) in points) {
            assertEquals(TAKEOVER_ARGB, shot.pixelAt(x, y), role + " 接管矩形内不得混色 (" + x + "," + y + ")")
            assertEquals(255, shot.pixelAt(x, y) ushr 24, role + " 接管像素必须不透明")
        }
    }

    private fun assertNoBleed(box: PixelBox, original: Raster, shot: Raster, role: String) {
        val midX = (box.left + box.right - 1) / 2
        val midY = (box.top + box.bottom - 1) / 2
        if (box.left > 0) {
            assertEquals(original.pixelAt(box.left - 1, midY), shot.pixelAt(box.left - 1, midY), role + " 左沿外一格渗色")
        }
        if (box.right < original.width) {
            assertEquals(original.pixelAt(box.right, midY), shot.pixelAt(box.right, midY), role + " 右沿外一格渗色")
        }
        if (box.top > 0) {
            assertEquals(original.pixelAt(midX, box.top - 1), shot.pixelAt(midX, box.top - 1), role + " 上沿外一格渗色")
        }
        if (box.bottom < original.height) {
            assertEquals(original.pixelAt(midX, box.bottom), shot.pixelAt(midX, box.bottom), role + " 下沿外一格渗色")
        }
    }

    private fun assertRectUnchanged(box: PixelBox, original: Raster, shot: Raster) {
        for (y in box.top until box.bottom) {
            for (x in box.left until box.right) {
                assertEquals(original.pixelAt(x, y), shot.pixelAt(x, y), "含图元面板默认避让：(" + x + "," + y + ") 不得被覆写")
            }
        }
    }
}
