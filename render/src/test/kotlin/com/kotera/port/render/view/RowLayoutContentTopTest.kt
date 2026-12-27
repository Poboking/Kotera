package com.kotera.port.render.view

import com.kotera.port.render.GlyphKey
import com.kotera.port.render.RunKind
import com.kotera.port.render.displaylist.DrawCmd
import com.kotera.port.render.glyph.CellMetrics
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * CAP-73b：非零 `contentTop` 下的行顶表一致性。
 *
 * 行表恒按窗口行数建行；`contentTop` 参与纯图行压缩预算（`available = contentBottom - contentTop`），
 * 但正文行底对齐到 `contentBottom`，行中点逆推必须互逆，`contentTop` 之上的余量不属于任何行。
 */
class RowLayoutContentTopTest {

    private val metrics = CellMetrics(requestedFontPixelSize = 18, requestedLineHeight = 18)
    private val lineHeight = metrics.lineHeight.toFloat()
    private val font = ScreenRows.DEFAULT_FONT

    private fun textCmd(row: Int): DrawCmd = DrawCmd(
        row = row,
        colStart = 0,
        colEnd = 1,
        fore = 0xE8E8E8,
        back = null,
        styleMask = 0,
        kind = RunKind.TEXT,
        glyphs = listOf(GlyphKey(font, 0, 'あ'.code)),
        graphic = null,
    )

    @Test
    fun nonZeroContentTop_rowsAnchorToBottom_andAboveTopReturnsMinusOne() {
        val plan = RowLayout.plan(
            cmds = (0 until 4).map { textCmd(it) },
            windowRows = 4,
            contentTop = 20f,
            contentBottom = 92f,
            lineHeightPx = lineHeight,
            minArtRowHeightPx = RowLayout.MIN_ART_ROW_HEIGHT_PX,
        )
        // 4 条正文行 × 18px = 72px，底对齐 ⇒ 首行顶 = 92 - 72 = 20，与 contentTop 重合。
        assertEquals(20f, plan.tops[0], 1e-6f)
        assertEquals(38f, plan.tops[1], 1e-6f)
        assertEquals(74f, plan.tops[3], 1e-6f)

        // contentTop 之上的余量不属于任何行；各行中点逆推行号互逆。
        assertEquals(-1, plan.rowIndex(10f))
        assertEquals(0, plan.rowIndex(plan.tops[0] + 9f))
        assertEquals(1, plan.rowIndex(plan.tops[1] + 9f))
        assertEquals(2, plan.rowIndex(plan.tops[2] + 9f))
        assertEquals(3, plan.rowIndex(plan.tops[3] + 9f))
    }
}
