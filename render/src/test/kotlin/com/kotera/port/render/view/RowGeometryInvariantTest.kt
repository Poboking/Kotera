package com.kotera.port.render.view

import com.kotera.port.render.GlyphKey
import com.kotera.port.render.RunKind
import com.kotera.port.render.displaylist.DrawCmd
import com.kotera.port.render.displaylist.InlineGraphic
import com.kotera.port.render.glyph.CellMetrics
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [RowLayout.plan] 的行表不变量（CONTRACT-DESK-W8-2 §2.6.1，Lane E）。
 *
 * 钉住当前 main 已有实现的几何口径，供 B 收单行表后回归：
 *
 * - 行顶连续：`tops[i+1] == tops[i] + heights[i]`；
 * - 底对齐：`tops[0] == contentBottom - sum(heights)`；
 * - 行下标即窗口行号：`rowIndex(tops[i] + heights[i]/2) == i`；
 * - 空行（零命令行）仍占整行高，不被挤出表；
 * - `windowRows <= 0` 给出空表；
 * - 压缩只落在可压纯图行（图不高于一行、非合并竖带首行），文本行与不可压图行保持整行高。
 */
class RowGeometryInvariantTest {

    private val metrics = CellMetrics(requestedFontPixelSize = 18, requestedLineHeight = 18)
    private val lineHeight = metrics.lineHeight.toFloat()
    private val minArtRowHeight = 6f

    private fun textCmd(row: Int): DrawCmd = DrawCmd(
        row = row,
        colStart = 0,
        colEnd = 2,
        fore = 0xC0C0C0,
        back = null,
        styleMask = 0,
        kind = RunKind.TEXT,
        glyphs = listOf(GlyphKey("黑体", 0, 'あ'.code)),
    )

    private fun imageCmd(row: Int, heightPx: Int, rowSpan: Int = 0): DrawCmd = DrawCmd(
        row = row,
        colStart = 0,
        colEnd = 5,
        fore = 0xC0C0C0,
        back = null,
        styleMask = 0,
        kind = RunKind.IMAGE,
        glyphs = emptyList(),
        graphic = InlineGraphic.Image(
            resource = "img",
            widthPx = 40,
            heightPx = heightPx,
            yOffsetPx = 0,
            widthCells = 5,
            rowSpan = rowSpan,
        ),
    )

    private fun plan(cmds: List<DrawCmd>, windowRows: Int, contentBottom: Float) =
        RowLayout.plan(
            cmds = cmds,
            windowRows = windowRows,
            contentTop = 0f,
            contentBottom = contentBottom,
            lineHeightPx = lineHeight,
            minArtRowHeightPx = minArtRowHeight,
        )

    @Test
    fun row_index_points_at_row_mid_band() {
        val plan = plan(List(5) { textCmd(it) }, 5, contentBottom = 90f)
        for (i in 0 until plan.tops.size) {
            val mid = plan.tops[i] + plan.heights[i] / 2f
            assertEquals(i, plan.rowIndex(mid), "中点 y=$mid 应落在第 $i 行")
        }
    }

    @Test
    fun tops_are_contiguous_and_aligned_to_bottom() {
        val cmds = listOf(textCmd(0), imageCmd(1, heightPx = 10), textCmd(2), textCmd(3), textCmd(4))
        val plan = plan(cmds, 5, contentBottom = 60f)

        val total = plan.heights.sum()
        assertEquals(60f - total, plan.tops[0], "首行顶必须贴在 contentBottom - 总高")
        for (i in 0 until plan.tops.size - 1) {
            assertEquals(plan.tops[i] + plan.heights[i], plan.tops[i + 1], "相邻行顶必须连续")
        }
    }

    @Test
    fun empty_rows_keep_full_line_height() {
        // 只有第 1 行一条命令，其余四行零命令 —— 旧按命令极值建行的实现会把它们挤出去。
        val plan = plan(listOf(textCmd(1)), 5, contentBottom = 90f)
        for (i in 0 until 5) {
            assertEquals(lineHeight, plan.heights[i], "零命令行也必须占一个行高")
            assertFalse(plan.artOnly[i], "零命令行不是纯图行")
        }
    }

    @Test
    fun non_positive_window_rows_yield_empty_plan() {
        val plan = plan(emptyList(), 0, contentBottom = 90f)
        assertTrue(plan.tops.isEmpty() && plan.heights.isEmpty() && plan.artOnly.isEmpty())
    }

    @Test
    fun art_only_rows_compress_while_text_rows_keep_line_height() {
        val cmds = listOf(
            textCmd(0),
            imageCmd(1, heightPx = 10), // 可压纯图行：图不高于一行、非合并竖带
            imageCmd(2, heightPx = 40), // 高于一行：不参与压缩
            imageCmd(3, heightPx = 10, rowSpan = 2), // 合并竖带首行：不参与压缩
            textCmd(4),
        )
        // 可用高 60 小于整屏 5×18，可压行的剩余空间被压到下限 6px。
        val plan = plan(cmds, 5, contentBottom = 60f)

        assertTrue(plan.artOnly[1] && plan.artOnly[2] && plan.artOnly[3])
        assertFalse(plan.artOnly[0] || plan.artOnly[4])

        assertEquals(lineHeight, plan.heights[0], "文本行保持整行高")
        assertEquals(lineHeight, plan.heights[4], "文本行保持整行高")
        assertEquals(lineHeight, plan.heights[2], "高于一行的图不压行高")
        assertEquals(lineHeight, plan.heights[3], "合并竖带首行不压行高")

        assertEquals(minArtRowHeight, plan.heights[1], "可压纯图行被压到下限")
        assertTrue(plan.heights[1] < lineHeight)
    }
}
