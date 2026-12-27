package com.kotera.port.render.jvm

import com.kotera.port.render.HitTarget
import com.kotera.port.render.RenderLine
import com.kotera.port.render.adapter.DivOverlayFrame
import com.kotera.port.render.adapter.DivOverlayPlanner
import com.kotera.port.render.glyph.CellMetrics
import com.kotera.port.render.view.ConsoleScreen
import com.kotera.port.render.view.ScreenRows
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 桌面点击**中心回写**的定点用例（S4 §2 P4-5 5d；W8-2 P0-4 目标回写）。
 *
 * 被钉的语义有两条，都不在这层发明：
 *
 * 1. 回写点 = 按钮**中心**像素，与 Android `GameHost.updatePointerToOption`
 *    （`GameHost.kt:3344` → `CanvasConsoleView.buttonCenterClientForValue`，`CanvasConsoleView.kt:1954`）
 *    同一口径：div 子行按钮优先，文本行按钮次之；
 * 2. 写回点必须**自己点得中**那个按钮（中心落在命中矩形/命中带内）—— 这是「中心」而非
 *    「大致位置」的判据，也是玩家点按钮边缘后 MOUSEX()/MOUSEY() 不再偏半个按钮的前提
 *    （QOL_USERCOM.ERB:260-261 把弹窗锚在鼠标位置）。
 *
 * 同值多按钮时，装配层回写以**被点中的目标**为准（[buttonCenterOfTarget]）；按值找 last 的
 * 旧口径 [buttonCenterOf] 仅保留给既有调用方，新命中链不再走它。
 */
class OptionPointerTest {

    private val metrics = CellMetrics.DEFAULT
    private val widthCells = 40
    private val heightLines = 10
    private val canvasH = metrics.lineHeight * heightLines

    /** 与 `ScreenComposer.rowTopPx` 同式（底对齐：末行贴画布底）。 */
    private fun rowTopPx(row: Int, rowCount: Int): Int = canvasH - (rowCount - row) * metrics.lineHeight

    private fun screenWith(rows: List<RenderLine>): ConsoleScreen =
        ConsoleScreen(clientWidth = widthCells, maxLog = 256, heightLines = heightLines).also {
            it.submitSnapshot(rows)
        }

    /** 旧口径：按值找 last 一条（保留给既有调用方；新命中链用 [centerOfTarget]）。 */
    private fun ConsoleScreen.centerOf(value: String): Pair<Int, Int>? =
        buttonCenterOf(value, metrics.cellPixelWidth, ::rowTopPx, canvasH)

    /** 新口径：按被点中的 [target] 自身行带 + 列区间中点回写。 */
    private fun ConsoleScreen.centerOfTarget(target: HitTarget): Pair<Int, Int>? =
        buttonCenterOfTarget(target, metrics.cellPixelWidth, ::rowTopPx, canvasH)

    @Test
    fun text_button_center_is_mid_of_its_cell_span_and_row_band() {
        val screen = screenWith(
            listOf(
                ScreenRows.textLine("見出し"),
                ScreenRows.line(ScreenRows.pad(4), ScreenRows.button("[1] 開始", 1L)),
                ScreenRows.line(ScreenRows.pad(2), ScreenRows.button("終了", "exit")),
            ),
        )
        val target = screen.buttons.all().single { it.value == 1L }
        val center = assertNotNull(screen.centerOfTarget(target), "屏上有值 1 的按钮却没找到中心")

        // 列：区间中点 × 半角格宽；行：该行带的中点（行顶 + 行底的一半）。
        val expectX = ((target.colStart + target.colEnd) / 2f * metrics.cellPixelWidth).toInt()
        val expectY = rowTopPx(target.row + (screen.hitRowBase - screen.visibleRowBase), screen.visibleRows().size) +
            metrics.lineHeight / 2
        assertEquals(expectX, center.first, "中心 x 不是格区间中点")
        assertEquals(expectY, center.second, "中心 y 不在行带中点")

        // 中心必须自己点得中这个按钮（真判据：不是「大致位置」）。
        val hitRow = target.row
        val col = metrics.pixelsToCells(center.first)
        assertTrue(col in target.colStart until target.colEnd, "中心列 $col 不在按钮格区间内")
        assertEquals(1L, screen.hit(hitRow, col)?.value, "中心点没命中该按钮")
    }

    @Test
    fun duplicate_value_writes_back_clicked_target_not_last() {
        // 同值多段（折行/重复 PRINTBUTTON）：命中链回写被点中的那一条，不再取 last 一条。
        val screen = screenWith(
            listOf(
                ScreenRows.line(ScreenRows.button("[0] 上", 0L)),
                ScreenRows.textLine("中段"),
                ScreenRows.line(ScreenRows.pad(3), ScreenRows.button("[0] 下", 0L)),
            ),
        )
        val all = screen.buttons.all().filter { it.value == 0L }
        assertEquals(2, all.size, "本用例要两段同值按钮")
        val first = all.first()
        val firstCenter = assertNotNull(screen.centerOfTarget(first))
        val lastCenter = assertNotNull(screen.centerOfTarget(all.last()))

        val expectY = rowTopPx(first.row + (screen.hitRowBase - screen.visibleRowBase), screen.visibleRows().size) +
            metrics.lineHeight / 2
        assertEquals(expectY, firstCenter.second, "被点中的按钮中心必须落在其行带中点")
        assertNotEquals(lastCenter.second, firstCenter.second, "同值多按钮不得回写 last 一条的行带")
    }

    @Test
    fun unknown_value_keeps_the_pointer_untouched() {
        val screen = screenWith(listOf(ScreenRows.line(ScreenRows.button("[1] 開始", 1L))))
        assertNull(screen.centerOf("不存在的值"), "屏上没有同值按钮时必须返回 null（现场保留）")
    }

    @Test
    fun div_child_button_wins_over_text_button_with_same_value() {
        val screen = screenWith(
            listOf(
                ScreenRows.line(ScreenRows.pad(1), ScreenRows.button("[7] 正文", 7L)),
                ScreenRows.textLine(" "),
            ),
        )
        val block = DivOverlayPlanner.Block(
            depth = -1, // 正文之上（inFrontOfText）
            borderRectPx = DivOverlayPlanner.Rect(20, 40, 120, 60),
            backgroundArgb = 0xFF102030.toInt(),
            borderWidthsPx = listOf(0, 0, 0, 0),
            borderColorArgb = listOf(0),
            contentBoxPx = DivOverlayPlanner.Rect(20, 40, 120, 60),
            radiusPx = emptyList(),
            children = listOf(
                DivOverlayPlanner.ChildRow(
                    html = "<div>",
                    xPx = 20,
                    yPx = 40,
                    subDivisionWidthPx = 120,
                    runs = listOf(ScreenRows.button("[7] 弹窗", 7L)),
                    cmds = emptyList(),
                    alignOffsetCells = 0,
                ),
            ),
            isRelative = false,
        )
        screen.updateDivOverlay(DivOverlayFrame(emptyList(), listOf(block)), metrics, canvasH)
        val div = screen.divTargets().singleOrNull { it.value.toString() == "7" }
        assertNotNull(div, "div 子行按钮没进命中表（本用例前提）")

        val center = assertNotNull(screen.centerOf("7"), "同值情况下应返回 div 按钮中心")
        // 返回点落在 div 命中矩形里，且确实是那条 div 命中（优先级判据，不重述公式）。
        assertEquals(div, screen.divHitAt(center.first, center.second), "同值时没优先回写 div 按钮中心")
        assertTrue(
            center.first in div.xPx.toInt()..(div.xPx + div.widthPx).toInt() &&
                center.second in div.yPx.toInt()..(div.yPx + div.heightPx).toInt(),
            "回写点 $center 不在 div 命中矩形内",
        )
    }
}
