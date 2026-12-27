package com.kotera.port.render.jvm

import com.kotera.port.render.RenderLine
import com.kotera.port.render.glyph.CellMetrics
import com.kotera.port.render.view.ConsoleScreen
import com.kotera.port.render.view.ScreenRows
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * e2e-r2c-28.png 场景定点用例（RECON-DESK-HIT §6.A，契约 CONTRACT-DESK-W8-2 §2.4.2）。
 *
 * 夹具复现 28.png 那一页的 57 行排布：
 * - r=35 全角空格 + `[9999] 设定完毕`，auto 按钮值 9999；
 * - r=46 `[160] - 麟　初始剧本`，仅 `[160]` 是按钮；
 * - r=47 HTML 按钮 `└ 初始剧本`，值 10160；
 * - r=54 四个 PRINTBUTTON；r=55 过滤按钮；r=56 三个底部按钮。
 *
 * 版面口径（桌面实跑 `DesktopBootMain.CONSOLE_COLUMNS=199`，`ScreenLayout.fixedColumns(2400,160,199)`
 * 反推）：font=23、lineHeight=24、cellPixelWidth=11.96，画布 2380x1350，heightLines=56，
 * 绘制 57 行、命中 56 行；满屏且顶未夹 0 时 `hitRowBase - visibleRowBase = 1`（RECON §2 第 9 跳）。
 *
 * 坐标与证据稿差值：RECON §4.1 按 `floor(x/11.96)` 估列（92→7）；实际命中列走
 * [CellMetrics.pixelsToCells]（减 1 像素偏移 + 0.95 偏置，spec `StringMeasure.cs:65`），
 * 92 实到 col 8。本用例钉实际口径读数，证据稿的 (45,7) 在本注释留存，不与数学口径混写。
 * r=54 证据槽位值 8103（RECON §6.A）对应真实游戏里哪一个按钮，待 A/B 合流后真机复跑核对；
 * 本夹具把 8103 注册在 col 9 所在的按钮段上，钉住命中列与焦点行映射本身。
 */
class Desk28ScenarioTest {

    private val metrics = CellMetrics(23, 24)
    private val canvasH = 1350

    private fun fixtureScreen(): ConsoleScreen {
        val rows = ArrayList<RenderLine>(57)
        repeat(35) { rows += ScreenRows.textLine(" ") }
        rows += ScreenRows.line(ScreenRows.button("　[9999] 设定完毕", 9999L))
        repeat(10) { rows += ScreenRows.textLine(" ") }
        rows += ScreenRows.line(
            ScreenRows.button("[160]", 160L),
            ScreenRows.run(" - 麟　初始剧本"),
        )
        rows += ScreenRows.line(ScreenRows.button("└ 初始剧本", 10160L))
        repeat(6) { rows += ScreenRows.textLine(" ") }
        // 8103 真实映射（4.981 语料 `魔改内容/qol/qol_update.ERB:259-263`，
        // 剧本选择模式 `QOL_KOJO_PRINT_NAV("SELECTION", …)`）：
        // 跳转首页=8101 / 上一页=8102 / 下一页=8103 / 跳转尾页=8104；
        // 更新页 HTML 模式同文件 `:266-269` 的 8103 标签是 `［　＞　］`（title 下一页）。
        // 旧夹具把 8103 挂在第一段 `[跳转首页]` 上，与真实映射不符，现已按 ERB 顺序改正。
        rows += ScreenRows.line(
            ScreenRows.button("　　［跳转首页］　　", 8101L),
            ScreenRows.button("　　［上一页］　　", 8102L),
            ScreenRows.button("　　［下一页］　　", 8103L),
            ScreenRows.button("　　［跳转尾页］　　", 8104L),
        )
        rows += ScreenRows.line(ScreenRows.button("[过滤功能：关闭]", 1004L))
        rows += ScreenRows.line(
            ScreenRows.button("[全部初期]", 8111L),
            ScreenRows.button("[使用预设]", 8113L),
            ScreenRows.button("[返回]", 8115L),
        )
        return ConsoleScreen(clientWidth = 199, maxLog = 256, heightLines = 56).also { it.submitSnapshot(rows) }
    }

    /**
     * RECON §6.A 第一点：canvas (92,1109) → drawRow 46 / hitRow 45，落在 r=46 的文本格，
     * 按钮表无命中；焦点也必须为空（对应 28.png 复现第一步：无高亮、无内容变化）。
     */
    @Test
    fun point_at_row46_text_gap_is_blank_and_focus_null() {
        val screen = fixtureScreen()
        val pointing = assertNotNull(screen.hitPointingAt(92, 1109, metrics, canvasH))
        assertEquals(45, pointing.first, "drawRow=46 折命中口径应为 hitRow=45")
        assertEquals(8, pointing.second, "实测列 = pixelsToCells(92)；证据稿估 7，见类注释")
        assertNull(screen.click(pointing.first, pointing.second), "r=46 文本格不应命中任何按钮")
        assertNull(screen.focusedTarget(pointing), "空点击不应留下焦点按钮")
    }

    /**
     * RECON §6.A 第二点：canvas (101,834) 命中 r=35 的 9999；焦点目标经
     * `mapToSnapshotRow` 折回绘制口径，绘制行 == 35（命中行 34 + 偏移 1）。
     */
    @Test
    fun point_at_9999_button_focus_draw_row_is_35() {
        val screen = fixtureScreen()
        val pointing = assertNotNull(screen.hitPointingAt(101, 834, metrics, canvasH))
        assertEquals(34, pointing.first, "drawRow=35 折命中口径应为 hitRow=34")
        assertEquals("9999", screen.click(pointing.first, pointing.second))
        val focused = assertNotNull(screen.focusedTarget(pointing), "点中 9999 必须有焦点目标")
        assertEquals(35, focused.row, "焦点绘制行 = 命中行 + (hitRowBase - visibleRowBase)")
    }

    /**
     * RECON §6.A 第三点：canvas (100,1292) → drawRow 54 / hitRow 53（行纵门口径不变）。
     * 真实标签映射下 col 9 落在第一段 `［跳转首页］`（8101），8103 在第三段 `［下一页］`
     *（`qol_update.ERB:260-263`）；两处都钉住。
     */
    @Test
    fun point_at_row54_nav_button_registers_expected_value() {
        val screen = fixtureScreen()
        val pointing = assertNotNull(screen.hitPointingAt(100, 1292, metrics, canvasH))
        assertEquals(53, pointing.first, "drawRow=54 折命中口径应为 hitRow=53")
        assertEquals("8101", screen.click(pointing.first, pointing.second))
        val next = assertNotNull(screen.hitPointingAt(600, 1292, metrics, canvasH))
        assertEquals(53, next.first)
        assertEquals("8103", screen.click(next.first, next.second), "第三段导航按钮是真实 8103（下一页）")
    }
}
