package com.kotera.port.render.frame

import com.kotera.port.core.screen.ScreenKey
import com.kotera.port.core.screen.ScreenKeyBuilder
import com.kotera.port.core.screen.ScreenRow
import com.kotera.port.core.screen.ScreenRowControl
import com.kotera.port.render.RenderLine
import com.kotera.port.render.view.ConsoleScreen
import com.kotera.port.render.view.ScreenRows
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * CUSTOM_TERMINAL 真实帧的片段提取回归（HYBRID-UI-1 / W2，Lane A）。
 *
 * 夹具按语料 NEWGAME_CUSTOM.ERB 的 @CUSTOM_TERMINAL（:4 起）还原：三道 DRAWLINE（:20/:22/:57）、
 * CUSTOM_BASE_BUTTON（:305-385）的体力/気力步进行（含 BASE_BAR 的 28 格进度条与
 * ( 2000/ 2000) 读数）、满/底值退化态（:312-333 的 PRINT 单侧按钮）、以及 [2000]..[9999] 编辑行。
 * 断言的是「真实帧不该被吞成一块大 PANEL」「连续步进行逐行独立」「数值读数与控件极性可解析」。
 */
class FragmentExtractorCustomTerminalTest {

    /** 一步进行的完整还原：标签 + 28 格进度条（夹 HTML 片段，模拟 HTML_PRINT 真帧）+ 读数 + 按钮。 */
    private fun stepperRow(label: String, current: Int, max: Int, dec: Long?, inc: Long?): RenderLine {
        val runs = mutableListOf(
            ScreenRows.run("  " + label),
            ScreenRows.run("<span>" + "▅".repeat(28) + "</span>"),
            ScreenRows.run(" (" + current.toString().padStart(5) + "/" + max.toString().padStart(5) + ")"),
        )
        if (dec == null) runs += ScreenRows.run("[－]") else runs += ScreenRows.button("[－]", dec)
        if (inc == null) runs += ScreenRows.run("[＋]") else runs += ScreenRows.button("[＋]", inc)
        return ScreenRows.line(*runs.toTypedArray())
    }

    /** 一条编辑按钮行（整行一个按钮，标签原样保留）。 */
    private fun buttonRow(label: String, value: Long): RenderLine =
        ScreenRows.line(ScreenRows.button(label, value))

    /** 分隔线行（DRAWLINE）。 */
    private fun divider(): RenderLine = ScreenRows.textLine("─".repeat(68))

    /**
     * 按行文本建屏（clientWidth 120、40 行）。
     *
     * 宽度取 120 是为了让真帧那条近 100 格的步进条（28 格进度条 + 读数 + 两键）不折行：
     * 折行会把读数与按钮切到下一行，行形状判定就看不到步进行。
     */
    private fun screenOf(rows: List<RenderLine>): ConsoleScreen {
        val screen = ConsoleScreen(clientWidth = 120, maxLog = 200, heightLines = 40)
        screen.submit(rows)
        return screen
    }

    /**
     * 按活屏的按钮命中表重建屏指纹（生产帧同口径：带控件的行才会被判成步进/按钮行）。
     *
     * 只喂文本的 buildTexts 会把每一行都判成正文，提取器复用指纹时就看不到步进行与按钮行，
     * 所以夹具必须像生产侧一样把控件一起交给 [ScreenKeyBuilder.build]。
     */
    private fun screenKeyOf(screen: ConsoleScreen): ScreenKey {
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
            "CUSTOM_TERMINAL",
            texts.mapIndexed { index, text -> ScreenRow(text, controls[index]) },
        )
    }

    /** 真实 CUSTOM_TERMINAL 帧：三道分隔线夹住名字按钮、体力/気力步进行与五条编辑按钮行。 */
    private fun customTerminalRows(): List<RenderLine> = listOf(
        divider(),
        ScreenRows.line(
            ScreenRows.run("  "),
            ScreenRows.button("[新規作成]", 1L),
            ScreenRows.run("  "),
            ScreenRows.button("[キャンセル]", 2L),
        ),
        divider(),
        stepperRow("体力", 2000, 2000, 1000L, 1001L),
        stepperRow("気力", 2000, 2000, 1002L, 1003L),
        buttonRow("　[2000] 能力编辑", 2000L),
        buttonRow("　[3000] 素质编辑", 3000L),
        buttonRow("　[4000] 经验编辑", 4000L),
        buttonRow("　[5000] 设置周目继承", 5000L),
        buttonRow("　[9999] 设定完毕", 9999L),
        divider(),
    )

    @Test
    fun realCustomTerminalFrameSplitsSteppersInsteadOfOnePanel() {
        val screen = screenOf(customTerminalRows())
        val fragments = FragmentExtractor.extract(screen, screenKeyOf(screen))

        assertTrue(fragments.none { it.kind == FragmentKind.PANEL }, "真实帧不许被吞成一块大 PANEL")

        val steppers = fragments.filter { it.kind == FragmentKind.STEPPER }
        assertEquals(2, steppers.size, "体力行与気力行必须各自成片")

        val hp = steppers[0]
        assertEquals("stepper.体力", hp.id.role)
        assertEquals(FragmentGauge("体力", 2000, 2000), hp.gauge)
        assertNotNull(hp.gauge)
        assertEquals(1, hp.rect.rowEnd - hp.rect.rowStart, "步进行的矩形只覆盖本行")
        assertEquals(listOf("dec", "inc"), hp.controls.map { it.role })
        assertEquals(listOf("1000", "1001"), hp.controls.map { it.submitValue })
        assertTrue(hp.fullText.endsWith("( 2000/ 2000)[－][＋]"), "未截断正文要保住尾部读数")
        assertTrue(hp.title.length <= 48, "标题按 48 字截断")
        assertTrue(hp.fullText.length > hp.title.length, "标题确实比正文短（真帧这一行超过 48 字）")

        val mp = steppers[1]
        assertEquals("stepper.気力", mp.id.role)
        assertEquals(FragmentGauge("気力", 2000, 2000), mp.gauge)
        assertEquals(listOf("dec", "inc"), mp.controls.map { it.role })
        assertEquals(listOf("1002", "1003"), mp.controls.map { it.submitValue })
    }

    @Test
    fun editButtonsStayOneButtonGroupWithFullLabels() {
        val screen = screenOf(customTerminalRows())
        val fragments = FragmentExtractor.extract(screen, screenKeyOf(screen))

        val groups = fragments.filter { it.kind == FragmentKind.BUTTON_GROUP }
        val edit = groups.maxByOrNull { it.controls.size }
        assertNotNull(edit, "五条编辑按钮行必须折成一组")
        assertEquals(5, edit.controls.size)
        assertEquals(listOf("2000", "3000", "4000", "5000", "9999"), edit.controls.map { it.submitValue })
        assertEquals("　[2000] 能力编辑", edit.controls.first().label)
        assertEquals("　[9999] 设定完毕", edit.controls.last().label)
        assertTrue(edit.controls.all { it.role.isEmpty() }, "按钮组控件不带极性")
    }

    @Test
    fun longInfoRegionIsNotSwallowedButShortInfoCardIs() {
        val longRows = listOf(divider()) +
            (1..14).map { ScreenRows.textLine("  情报 " + it) } +
            listOf(divider())
        val longScreen = screenOf(longRows)
        val longFragments = FragmentExtractor.extract(longScreen, screenKeyOf(longScreen))
        assertTrue(longFragments.none { it.kind == FragmentKind.PANEL }, "超过十二行的信息区不许整体吞并")

        val cardRows = listOf(divider()) +
            listOf(ScreenRows.textLine("  说明一"), ScreenRows.textLine("  说明二")) +
            listOf(divider())
        val cardScreen = screenOf(cardRows)
        val cardFragments = FragmentExtractor.extract(cardScreen, screenKeyOf(cardScreen))
        val panels = cardFragments.filter { it.kind == FragmentKind.PANEL }
        assertEquals(1, panels.size, "纯信息短卡片仍整体成片")
    }

    @Test
    fun saturatedStepperKeepsOnlyTheLiveDirection() {
        val topRows = listOf(
            divider(),
            stepperRow("体力", 2500, 2500, 1000L, null),
            divider(),
        )
        val topScreen = screenOf(topRows)
        val topped = FragmentExtractor.extract(topScreen, screenKeyOf(topScreen))
            .single { it.kind == FragmentKind.STEPPER }
        assertEquals(FragmentGauge("体力", 2500, 2500), topped.gauge)
        assertEquals(1, topped.controls.size, "满值时 [＋] 已退化成文本，只剩减")
        assertEquals("dec", topped.controls.single().role)

        val bottomRows = listOf(
            divider(),
            stepperRow("体力", 1000, 1000, null, 1001L),
            divider(),
        )
        val bottomScreen = screenOf(bottomRows)
        val floored = FragmentExtractor.extract(bottomScreen, screenKeyOf(bottomScreen))
            .single { it.kind == FragmentKind.STEPPER }
        assertEquals(FragmentGauge("体力", 1000, 1000), floored.gauge)
        assertEquals(1, floored.controls.size, "底值时 [－] 已退化成文本，只剩加")
        assertEquals("inc", floored.controls.single().role)
    }
}
