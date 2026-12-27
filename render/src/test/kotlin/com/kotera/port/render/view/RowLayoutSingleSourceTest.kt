package com.kotera.port.render.view

import com.kotera.port.render.GlyphKey
import com.kotera.port.render.RunKind
import com.kotera.port.render.displaylist.DrawCmd
import com.kotera.port.render.displaylist.InlineGraphic
import com.kotera.port.render.glyph.CellMetrics
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * 行表单源不变量（CONTRACT-DESK-W8-2 §2.3 #7）。
 *
 * 钉三件事：
 * 1. 行顶连续、底对齐（`tops[i+1] == tops[i] + heights[i]`、`tops[0] == contentBottom - sum(heights)`）；
 * 2. [RowLayout.Plan.rowIndex] 在每行中点与行号互逆；
 * 3. 无压缩屏与旧等距公式逐值相同；有纯图行压缩时，文本行顶、内联图行顶、div 行顶
 *    全部取同一份 plan（不再由内联图路径另算第二份行高）。
 */
class RowLayoutSingleSourceTest {

    private val metrics = CellMetrics(requestedFontPixelSize = 18, requestedLineHeight = 18)
    private val lineHeight = metrics.lineHeight.toFloat()
    private val font = ScreenRows.DEFAULT_FONT

    private fun textCmd(row: Int, col: Int = 0): DrawCmd = DrawCmd(
        row = row,
        colStart = col,
        colEnd = col + 1,
        fore = 0xE8E8E8,
        back = null,
        styleMask = 0,
        kind = RunKind.TEXT,
        glyphs = listOf(GlyphKey(font, 0, 'あ'.code)),
        graphic = null,
    )

    private fun imageCmd(row: Int, heightPx: Int = 16): DrawCmd = DrawCmd(
        row = row,
        colStart = 0,
        colEnd = 5,
        fore = 0xC0C0C0,
        back = null,
        styleMask = 0,
        kind = RunKind.TEXT,
        glyphs = emptyList(),
        graphic = InlineGraphic.Image(
            resource = "TW_title",
            widthPx = 40,
            heightPx = heightPx,
            yOffsetPx = 0,
            widthCells = 5,
            buttonResource = null,
            mappingResource = null,
            altText = null,
        ),
    )

    /** 2 条文本行 + 4 条纯图行，共 72px：纯图行被等分压缩到 9px。 */
    private fun mixedCommands(): List<DrawCmd> =
        listOf(textCmd(0), textCmd(1), imageCmd(2), imageCmd(3), imageCmd(4), imageCmd(5))

    @Test
    fun tops_are_continuous_and_bottom_anchored() {
        val plan = RowLayout.plan(
            cmds = mixedCommands(),
            windowRows = 6,
            contentTop = 0f,
            contentBottom = 72f,
            lineHeightPx = lineHeight,
            minArtRowHeightPx = RowLayout.MIN_ART_ROW_HEIGHT_PX,
        )
        var total = 0f
        for (h in plan.heights) total += h
        assertEquals(72f - total, plan.tops[0], 1e-6f)
        for (i in 1 until plan.tops.size) {
            assertEquals(plan.tops[i - 1] + plan.heights[i - 1], plan.tops[i], 1e-6f)
        }
    }

    @Test
    fun row_index_inverts_tops_at_row_midpoint() {
        val plan = RowLayout.plan(
            cmds = mixedCommands(),
            windowRows = 6,
            contentTop = 0f,
            contentBottom = 72f,
            lineHeightPx = lineHeight,
            minArtRowHeightPx = RowLayout.MIN_ART_ROW_HEIGHT_PX,
        )
        for (i in plan.tops.indices) {
            val mid = plan.tops[i] + plan.heights[i] / 2f
            assertEquals(i, plan.rowIndex(mid), "第 $i 行中点必须逆推回第 $i 行")
            // 行顶之上 1px 不属于本行；行底之下 1px 不属于本行。
            assertFalse(plan.rowIndex(plan.tops[i] - 1f) == i)
        }
    }

    @Test
    fun uncompressed_plan_matches_equidistant_formula_value_by_value() {
        val commands = (0 until 4).map { textCmd(it) }
        val plan = RowLayout.plan(
            cmds = commands,
            windowRows = 4,
            contentTop = 0f,
            contentBottom = 72f,
            lineHeightPx = lineHeight,
            minArtRowHeightPx = RowLayout.MIN_ART_ROW_HEIGHT_PX,
        )
        for (row in 0 until 4) {
            val equidistantTop = 72f - (4 - row) * lineHeight
            assertEquals(equidistantTop, plan.tops[row], 1e-6f, "第 $row 行顶")
            assertEquals(lineHeight, plan.heights[row], 1e-6f, "第 $row 行行高")
            assertFalse(plan.artOnly[row])
        }
    }

    @Test
    fun compressed_art_rows_share_one_plan_with_text_image_and_div() {
        val plan = RowLayout.plan(
            cmds = mixedCommands(),
            windowRows = 6,
            contentTop = 0f,
            contentBottom = 72f,
            lineHeightPx = lineHeight,
            minArtRowHeightPx = RowLayout.MIN_ART_ROW_HEIGHT_PX,
        )
        // 文本行保持整行高；纯图行被等分压缩到 9px（(72 - 2*18) / 4）。
        for (row in 0..1) {
            assertEquals(lineHeight, plan.heights[row], 1e-6f)
            assertFalse(plan.artOnly[row])
        }
        for (row in 2..5) {
            assertEquals(9f, plan.heights[row], 1e-6f)
            assertTrue(plan.artOnly[row])
        }
        // 文本行顶、内联图行顶、div 行顶都从同一份 plan 取：安全访问器回的就是同一行表。
        assertEquals(plan.tops[0], plan.topOf(0))
        assertEquals(plan.tops[2], plan.topOf(2))
        assertEquals(plan.heights[2], plan.heightOf(2))
        assertEquals(plan.artOnly[2], plan.artOnlyOf(2))
        // 压缩行的行顶与旧等距公式已经分叉：内联图若另算一份就会落到错误的行带。
        val equidistantArtTop = 72f - (6 - 2) * lineHeight
        assertNotEquals(equidistantArtTop, plan.tops[2], 1e-6f)
    }
}
