package com.kotera.port.render.frame

import com.kotera.port.core.screen.ScreenKey
import com.kotera.port.core.screen.ScreenKeyBuilder
import com.kotera.port.core.screen.ScreenRow
import com.kotera.port.core.screen.ScreenRowControl
import com.kotera.port.render.RenderLine
import com.kotera.port.render.TextRun
import com.kotera.port.render.view.ConsoleScreen
import com.kotera.port.render.view.ScreenRows
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 主循环真帧的片段提取回归（HYBRID-UI-1 / W3，Lane A）。
 *
 * 夹具按 RECON-HYBRID-W3-RUNTIME-SCREENS.md 采到的 120 格真帧还原：
 * - SHOP 可见尾部：`所持金` 行、四条读数条（体力/気力 各一行，TSP 与精力同一行）、主菜单/系统菜单
 *   两个按钮区，末行「售罄」是非状态文案；
 * - SHOW_USERCOM：整行 `*` 分隔线、日期天气带、time-stop 读数、`体( 2300)气( 2000)…` 紧凑迷你条、
 *   以及 120 格窄屏把一排按钮折成两行（要按 rowInFragment 区分）；
 * - CUSTOM_TERMINAL：带按钮的 `□ 能力 □` 分区头（G5）与四个被正文隔开的单按钮行（不是连续五行）。
 *
 * 断言的是「状态带整盘提取而不是只认末行」「按钮组能带上最近标题当 section」「折行按钮的片段内行号」
 * 与「带控件的区块头不被标题形状吞掉」。
 */
class FragmentExtractorMainLoopTest {

    /** 按行建屏（120 格宽，与真机横屏一致）。 */
    private fun screenOf(rows: List<RenderLine>): ConsoleScreen {
        val screen = ConsoleScreen(clientWidth = 120, maxLog = 400, heightLines = 40)
        screen.submit(rows)
        return screen
    }

    /** 按活屏的按钮命中表重建屏指纹（与生产帧同口径）。 */
    private fun screenKeyOf(screen: ConsoleScreen, functionKey: String): ScreenKey {
        val texts = screen.snapshotText()
        val offset = screen.hitRowBase - screen.visibleRowBase
        val controls = Array(texts.size) { mutableListOf<ScreenRowControl>() }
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
            functionKey,
            texts.mapIndexed { index, text -> ScreenRow(text, controls[index]) },
        )
    }

    private fun extractAll(rows: List<RenderLine>, functionKey: String): List<FragmentSnapshot> {
        val screen = screenOf(rows)
        return FragmentExtractor.extract(screen, screenKeyOf(screen, functionKey))
    }

    /** 一条读数条：标签 + 28 格进度条 + ( current/max )，没有按钮（SHOP 真帧就是这样）。 */
    private fun gaugeLine(label: String, current: Int, max: Int): RenderLine = ScreenRows.line(
        ScreenRows.run("  $label"),
        ScreenRows.run("▅".repeat(28)),
        ScreenRows.run(" ( " + current.toString().padStart(4) + "/ " + max.toString().padStart(4) + ")"),
    )

    private fun divider(): RenderLine = ScreenRows.textLine("─".repeat(120))

    /** 一行按钮（标签 + 提交值成对给出；120 格窄屏下的一折行）。 */
    private fun rowOfButtons(vararg entries: Pair<String, Long>): RenderLine {
        val runs = mutableListOf<TextRun>()
        entries.forEachIndexed { index, (label, value) ->
            if (index > 0) runs += ScreenRows.run("  ")
            runs += ScreenRows.button(label, value)
        }
        return ScreenRows.line(*runs.toTypedArray())
    }

    /** SHOP 可见尾部：状态盘 → 主菜单 → 系统菜单 → 分隔线 → 售罄。 */
    private fun shopRows(): List<RenderLine> = listOf(
        ScreenRows.textLine("第1日(一)　所持金:￥99,999"),
        ScreenRows.textLine(""),
        gaugeLine("体力", 2300, 2300),
        gaugeLine("気力", 2000, 2000),
        ScreenRows.line(
            ScreenRows.run("TSP"),
            ScreenRows.run("▅".repeat(20)),
            ScreenRows.run(" (  100/  100) "),
            ScreenRows.run("精力"),
            ScreenRows.run("▅".repeat(20)),
            ScreenRows.run(" ( 1000/ 1000)"),
        ),
        ScreenRows.textLine(""),
        ScreenRows.textLine("[自宅位置]：博丽神社 - 你的仓库"),
        ScreenRows.textLine("[起床时间]：7时00分·[日历]"),
        ScreenRows.textLine(""),
        ScreenRows.textLine("　温馨提示：今日天气不错"),
        ScreenRows.textLine(""),
        ScreenRows.textLine("【主菜单】"),
        ScreenRows.line(ScreenRows.button("[移动]", 11L), ScreenRows.run("  "), ScreenRows.button("[会话]", 12L)),
        ScreenRows.line(ScreenRows.button("[购物]", 13L), ScreenRows.run("  "), ScreenRows.button("[休息]", 14L)),
        ScreenRows.textLine(""),
        ScreenRows.textLine("【系统菜单】"),
        ScreenRows.line(ScreenRows.button("[存档]", 21L), ScreenRows.run("  "), ScreenRows.button("[读档]", 22L)),
        ScreenRows.line(ScreenRows.button("[设定]", 23L)),
        divider(),
        ScreenRows.textLine("售罄"),
    )

    @Test
    fun shopGaugePanelIsExtractedAsOneStatusBand() {
        val fragments = extractAll(shopRows(), "SHOP")
        val status = fragments.filter { it.kind == FragmentKind.STATUS_BAR }
        assertEquals(2, status.size, "状态盘一行一条读数、中间有空白：必须整盘归并，而不是只认末行")

        val main = status.single { listOfNotNull(it.gauge).size + it.extraGauges.size == 4 }
        assertEquals("status", main.id.role, "角色只留稳定类别名，不得再拼视口行号")
        assertEquals(setOf(0, 1), status.map { it.id.instance }.toSet(), "同屏两条状态带按出现序编号")
        val gauges = listOfNotNull(main.gauge) + main.extraGauges
        assertEquals(4, gauges.size, "体力/気力/TSP/精力 四条数字读数都在同一条状态带上")
        assertEquals(
            listOf("体力", "気力", "TSP", "精力"),
            gauges.map { it.label },
        )
        assertEquals(listOf(2300, 2000, 100, 1000), gauges.map { it.current })
        assertEquals(listOf(2300, 2000, 100, 1000), gauges.map { it.max })
        assertTrue(main.fullText.startsWith("第1日"), "状态带从所持金/日期行开始")
        assertEquals(FragmentKind.STATUS_BAR, main.kind)
        assertTrue(main.controls.isEmpty(), "SHOP 读数条没有可点控件")
    }

    @Test
    fun shopButtonGroupsCarryTheirSection() {
        val fragments = extractAll(shopRows(), "SHOP")
        val sections = fragments.filter { it.kind == FragmentKind.BUTTON_GROUP }.map { it.section }
        assertTrue(sections.contains("主菜单"), "主菜单按钮组的 section 应是最近标题的归一化文本：$sections")
        assertTrue(sections.contains("系统菜单"), "系统菜单按钮组的 section 同理：$sections")
        assertTrue(sections.filter { it.isNotEmpty() }.all { it == "主菜单" || it == "系统菜单" }, "无标题的按钮组 section 应为空")
    }

    @Test
    fun shopSoldOutLineIsNotMistakenForStatus() {
        val fragments = extractAll(shopRows(), "SHOP")
        assertTrue(
            fragments.none { it.kind == FragmentKind.STATUS_BAR && it.fullText.contains("售罄") },
            "售罄是正文，不是状态读数",
        )
        val soldOut = fragments.single { it.fullText == "售罄" }
        assertEquals(FragmentKind.TEXT_BLOCK, soldOut.kind)
        assertTrue(soldOut.gauge == null && soldOut.extraGauges.isEmpty())
    }

    /** SHOW_USERCOM 可见尾部：`*` 分隔线 → 状态带 → 指令按钮区 → 落地行。 */
    private fun commandRows(): List<RenderLine> = listOf(
        ScreenRows.textLine("*".repeat(120)),
        ScreenRows.textLine("春之月 1日(一)元旦7时00分  晴  气温 5℃"),
        ScreenRows.textLine("( 100/ 100) [时间停止可] [催眠发动不可]"),
        ScreenRows.textLine("你的仓库  清洁度:最高"),
        ScreenRows.line(ScreenRows.button("[－]", 31L), ScreenRows.run(" "), ScreenRows.button("[Status]", 32L)),
        ScreenRows.textLine(""),
        ScreenRows.textLine("你  体( 2300)气( 2000)酒( 0)精( 1000)"),
        ScreenRows.textLine(""),
        ScreenRows.line(
            ScreenRows.button("[1]", 41L),
            ScreenRows.run(" "),
            ScreenRows.button("[2]", 42L),
            ScreenRows.run(" "),
            ScreenRows.button("[3]", 43L),
            ScreenRows.run(" "),
            ScreenRows.button("[4]", 44L),
        ),
        ScreenRows.line(
            ScreenRows.button("[5]", 45L),
            ScreenRows.run(" "),
            ScreenRows.button("[6]", 46L),
            ScreenRows.run(" "),
            ScreenRows.button("[7]", 47L),
            ScreenRows.run(" "),
            ScreenRows.button("[8]", 48L),
        ),
        ScreenRows.textLine("＜上回指令:＞"),
    )

    @Test
    fun commandScreenStarBannerIsDividerNotText() {
        val fragments = extractAll(commandRows(), "SHOW_USERCOM")
        assertTrue(
            fragments.none { fragment ->
                val text = fragment.fullText.trim()
                text.isNotEmpty() && text.all { it == '*' }
            },
            "整行 * 在 G12 之后是分隔线，不许落进任何片段正文",
        )
    }

    @Test
    fun commandScreenCompactReadoutsBecomeOneStatusBand() {
        val fragments = extractAll(commandRows(), "SHOW_USERCOM")
        val main = fragments.single {
            it.kind == FragmentKind.STATUS_BAR && listOfNotNull(it.gauge).size + it.extraGauges.size == 4
        }
        assertEquals("status", main.id.role)
        assertEquals(1, main.id.instance, "第二条状态带（紧凑读数行）按出现序拿 instance 1")
        val gauges = listOfNotNull(main.gauge) + main.extraGauges
        assertEquals(
            listOf("体", "气", "酒", "精"),
            gauges.map { it.label },
            "869 行是四个紧凑迷你条，要逐条解析成读数而不是当正文丢掉",
        )
        assertEquals(listOf(2300, 2000, 0, 1000), gauges.map { it.current })
        assertNotNull(main.gauge)
    }

    @Test
    fun foldedButtonRowsKeepTheirRowInFragment() {
        val fragments = extractAll(commandRows(), "SHOW_USERCOM")
        val folded = fragments.single { it.kind == FragmentKind.BUTTON_GROUP && it.controls.size == 8 }
        assertEquals((41L..48L).map { it.toString() }, folded.controls.map { it.submitValue })
        assertEquals(
            listOf(0, 0, 0, 0, 1, 1, 1, 1),
            folded.controls.map { it.rowInFragment },
            "两折行合成一组后，rowInFragment 要指回各自在片段内的行",
        )
    }

    /** CUSTOM_TERMINAL 能力区：带按钮的分区头 + 四个被正文隔开的单按钮行。 */
    private fun terminalRows(): List<RenderLine> = listOf(
        divider(),
        ScreenRows.line(
            ScreenRows.run("  □ 能力 □  "),
            ScreenRows.button("[162]", 162L),
        ),
        ScreenRows.textLine("  体力 2300/ 2300"),
        ScreenRows.textLine("□ 性技 □"),
        rowOfButtons("[2000] 能力编辑" to 2000L),
        ScreenRows.textLine("□ 素质 □"),
        rowOfButtons("[3000] 素质编辑" to 3000L),
        ScreenRows.textLine("□ 特殊 □"),
        rowOfButtons("[4000] 经验编辑" to 4000L),
        ScreenRows.textLine("  说明：改动会立即生效"),
        rowOfButtons("[9999] 设定完毕" to 9999L),
    )

    @Test
    fun headerWithButtonsIsNotSwallowedByHeaderShape() {
        val fragments = extractAll(terminalRows(), "CUSTOM_TERMINAL")
        val abil = fragments.single { it.controls.any { control -> control.submitValue == "162" } }
        assertEquals(FragmentKind.BUTTON_GROUP, abil.kind, "带 162 按钮的 `□ 能力 □` 行是按钮行，不是标题")
        assertTrue(abil.fullText.contains("□ 能力 □"), "区块头文字要留在片段正文/标题里：${abil.fullText}")
    }

    @Test
    fun separatedSingleButtonRowsStaySeparateGroups() {
        val fragments = extractAll(terminalRows(), "CUSTOM_TERMINAL")
        val singles = fragments.filter { it.kind == FragmentKind.BUTTON_GROUP && it.controls.size == 1 }
        assertEquals(
            listOf("162", "2000", "3000", "4000", "9999"),
            singles.flatMap { fragment -> fragment.controls.map { it.submitValue } },
            "四个编辑入口被正文隔开，各自是独立单按钮组（真帧不是连续五行）",
        )
    }
}
