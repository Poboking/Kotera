package com.kotera.port.core.fn

import com.kotera.port.core.host.CellWidth
import com.kotera.port.core.host.FontDisplayWidth
import com.kotera.port.core.host.LineBufferConsoleSink
import com.kotera.port.core.host.PortChars
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * PRINTBUTTON → HTML_POPPRINTINGSTR / HTML_GETPRINTEDSTR 的行体回读回归。
 *
 * 判据（HtmlManager.cs:411-476 逐颗 `ConsoleButtonString` 开闭 `<button>`）：
 * - 相邻两颗按钮（`RowBuilder.put` 合并进同一 `Kind.BUTTON` 段）各自成标签，
 *   不得把第二颗的标签与值吞进第一颗；
 * - 按钮之间的 PLAIN 片段（`=`）留在按钮外；
 * - 非 HTML 段的列宽必须吃 `sink.fontWidth`（比例字体尺），与 `layoutRows` 排
 *   `Button.startCol` / `endCol` 同尺，否则列坐标漂移会把 `=` 包进按钮。
 */
class HtmlPrintedButtonTest {

    /**
     * 模拟真机 `FontWidthRuler.asDisplayWidth()` 的比例尺：`Ｖ` / `Ａ` 等全角拉丁字母
     * 在 Saitamaar 下只占 1 格（静态 CP932 表记 2 格），`★` 占 2 格，`:` / `I` 占 0 格。
     * 与静态表的差正是旧实现列坐标漂移的来源。
     */
    private val proportionalWidth = object : FontDisplayWidth {
        private val widths = mapOf(
            '【'.code to 1, '★'.code to 2, '】'.code to 1,
            '['.code to 1, ']'.code to 1,
            'Ｖ'.code to 1, 'Ａ'.code to 1, 'Ｓ'.code to 1, 'Ｍ'.code to 2,
            '='.code to 1,
            '侍'.code to 2, '奉'.code to 2,
        )

        override fun codePointCells(codePoint: Int, fontName: String): Int =
            widths[codePoint] ?: CellWidth.displayCodePoint(codePoint)

        override fun cells(text: String, fontName: String): Int {
            var total = 0
            var i = 0
            while (i < text.length) {
                val cp = PortChars.codePointAt(text, i)
                total += codePointCells(cp, fontName)
                i += PortChars.charCount(cp)
            }
            return total
        }
    }

    @Test
    fun adjacentButtonsAndPlainEqualsKeepOwnTagsUnderProportionalWidth() {
        val sink = LineBufferConsoleSink(clientWidth = 120, fontWidth = proportionalWidth)
        sink.setUseUserStyle(true)
        sink.setUseSetColorStyle(true)
        sink.printButton("【★】", 4001L)
        sink.printButton("[Ｖ]", 831L)
        sink.printPlain("=")
        sink.printButton("[Ａ]", 832L)
        sink.printPlain("=")
        sink.printButton("[ＳＭ]", 836L)
        val lines = sink.popDisplayingLines()
        assertEquals(1, lines.size)
        val line = consolePrintedLine(lines[0], "Saitamaar", fontWidth = proportionalWidth)

        val html = line.html
        val buttons = Regex("<button value='(\\d+)'>(.*?)</button>").findAll(html)
            .map { it.groupValues[1] to it.groupValues[2].replace(Regex("<[^>]+>"), "") }
            .toList()
        assertEquals(
            listOf("4001" to "【★】", "831" to "[Ｖ]", "832" to "[Ａ]", "836" to "[ＳＭ]"),
            buttons,
            "每颗按钮独立成标签且标签内不得混入 `=`：$html",
        )
        assertTrue(
            Regex("</button><font[^>]*>=</font><button value='832'>").containsMatchIn(html),
            "831 与 832 之间的 `=` 必须留在按钮外：$html",
        )
        assertTrue(
            Regex("</button><font[^>]*>=</font><button value='836'>").containsMatchIn(html),
            "832 与 836 之间的 `=` 必须留在按钮外：$html",
        )

        // 回读 HTML 再喂 HTML_PRINT：右侧栏选项的标签与值必须逐项正确。
        val filler = "<font face='黑体' color='#C0C0C0'>" + "=".repeat(60) + "</font>"
        sink.printHtml(html + filler, false)
        val options = sink.displayOptions()
        assertEquals(listOf("【★】", "[Ｖ]", "[Ａ]", "[ＳＭ]"), options.map { it.label })
        assertEquals(listOf("4001", "831", "832", "836"), options.map { it.submitValue })
    }
}
