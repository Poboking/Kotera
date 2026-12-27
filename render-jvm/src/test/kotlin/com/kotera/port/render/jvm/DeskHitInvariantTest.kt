package com.kotera.port.render.jvm

import com.kotera.port.render.RenderLine
import com.kotera.port.render.glyph.CellMetrics
import com.kotera.port.render.view.ConsoleScreen
import com.kotera.port.render.view.ScreenComposer
import com.kotera.port.render.view.ScreenRows
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 桌面命中链的**几何不变量**（CONTRACT-DESK-W8-2 §2.6.1，Lane E）。
 *
 * 只钉当前 main 已有公共 API 的互逆关系，不钉 A/B 可能改掉的内部细节：
 *
 * 1. [hitPointingAt] ↔ [ScreenComposer.rowTopPx] 在等距、无压缩行下两端互逆：
 *    满屏 57 行绘制 / 56 行命中；行顶与行底减一两个端点反解回同一绘制行；
 * 2. [ConsoleScreen.visibleRows] 按 `hitRowBase - visibleRowBase` 偏移后与 [ConsoleScreen.hitRows]
 *    逐实例同一（不是结构相等，是同一个 `DisplayRow` 对象）；
 * 3. [ConsoleScreen.focusedTarget] 经 [ConsoleScreen.mapToSnapshotRow] 换算后的绘制行
 *    = 命中行 + (`hitRowBase - visibleRowBase`)；
 * 4. [ConsoleScreen.buttonCenterOf] 的回写点落在该按钮自己的行带与列区间内，中心点真点得中。
 *
 * 坐标系口径见 `ConsoleScreen` 类文档「取行窗口：绘制与命中的起行公式恒等」：
 * 绘制窗口比命中窗口多一排被画布裁掉的溢出行，偏移只可能是 0 或 1。
 */
class DeskHitInvariantTest {

    private val metrics = CellMetrics(requestedFontPixelSize = 18, requestedLineHeight = 18)

    /** 命中口径行数；绘制口径 = 命中 + [com.kotera.port.render.adapter.ConsoleAdapter.DRAW_EXTRA_ABOVE]。 */
    private val heightLines = 56

    /** 画布高：与 `ScreenComposer` 缺省口径一致（`heightLines * lineHeight`）。 */
    private val canvasH = metrics.lineHeight * heightLines

    private val composer = ScreenComposer(
        clientWidthCells = 40,
        heightLines = heightLines,
        metrics = metrics,
        canvasHeightPx = canvasH,
    )

    private fun screenWith(rows: List<RenderLine>): ConsoleScreen =
        ConsoleScreen(clientWidth = 40, maxLog = 256, heightLines = heightLines).also {
            it.submitSnapshot(rows)
        }

    /** 单行空白夹具；空串会被折行器丢弃，占位空格按 `ConsoleScreen` KDoc 口径保留一行。 */
    private fun filler(count: Int): List<RenderLine> =
        List(count) { ScreenRows.textLine(" ") }

    @Test
    fun rowTopPx_and_hitPointingAt_are_inverse_on_uncompressed_rows() {
        val screen = screenWith(filler(57))
        val rowCount = screen.visibleRows().size
        val offset = screen.hitRowBase - screen.visibleRowBase

        assertEquals(57, rowCount, "绘制窗口应为 57 行（命中窗口 + 一排裁掉的溢出行）")
        assertEquals(56, screen.hitRows().size, "命中窗口应为 56 行")

        for (r in 0 until rowCount) {
            val top = composer.rowTopPx(r, rowCount)
            // 溢出行整排在画布外：hitPointingAt 按越界返回 null，不参与反解断言。
            if (top < 0) continue
            val bottom = if (r + 1 < rowCount) composer.rowTopPx(r + 1, rowCount) else canvasH
            for (y in intArrayOf(top, bottom - 1)) {
                val pointing = assertNotNull(screen.hitPointingAt(1, y, metrics, canvasH))
                val drawRow = pointing.first + offset
                assertEquals(r, drawRow, "y=$y 反解出的绘制行不是 $r")
            }
        }
    }

    @Test
    fun visible_rows_and_hit_rows_are_instance_identical_after_offset() {
        val screen = screenWith(filler(57))
        val offset = screen.hitRowBase - screen.visibleRowBase
        val visible = screen.visibleRows()
        val hit = screen.hitRows()

        assertEquals(visible.size - offset, hit.size)
        visible.drop(offset).forEachIndexed { i, row ->
            assertTrue(row === hit[i], "绘制行 $i 与命中行不是同一实例（两套窗口分叉）")
        }
    }

    @Test
    fun focused_target_row_uses_snapshot_offset_back() {
        val rows = filler(57).toMutableList()
        rows[30] = ScreenRows.line(ScreenRows.button("[9999] 設定完了", 9999L))
        val screen = screenWith(rows)
        val rowCount = screen.visibleRows().size
        val offset = screen.hitRowBase - screen.visibleRowBase

        val top = composer.rowTopPx(30, rowCount)
        val pointing = assertNotNull(
            screen.hitPointingAt(1, top + metrics.lineHeight / 2, metrics, canvasH),
        )
        val target = assertNotNull(screen.hit(pointing.first, pointing.second), "指针下应命中按钮")
        val mapped = assertNotNull(screen.mapToSnapshotRow(target))

        assertEquals(30, mapped.row, "focusedTarget 绘制行应回到被点中的绘制行")
        assertEquals(target.row + offset, mapped.row)
    }

    @Test
    fun button_center_writeback_point_hits_its_own_button() {
        val rows = filler(57).toMutableList()
        rows[30] = ScreenRows.line(ScreenRows.button("[1] 開始", 1L))
        val screen = screenWith(rows)
        val target = screen.buttons.all().single { it.value == 1L }

        val center = assertNotNull(
            screen.buttonCenterOf("1", metrics.cellPixelWidth, composer::rowTopPx, canvasH),
            "屏上有值 1 的按钮却没找到中心",
        )

        val rowCount = screen.visibleRows().size
        val drawRow = target.row + (screen.hitRowBase - screen.visibleRowBase)
        val top = composer.rowTopPx(drawRow, rowCount)
        val bottom = if (drawRow + 1 < rowCount) composer.rowTopPx(drawRow + 1, rowCount) else canvasH
        assertTrue(center.second in top until bottom, "中心 y=${center.second} 不在行带 [$top, $bottom)")

        val col = metrics.pixelsToCells(center.first)
        assertTrue(col in target.colStart until target.colEnd, "中心列 $col 不在按钮区间")
        assertEquals(1L, screen.hit(target.row, col)?.value, "中心点没命中该按钮")
    }
}
