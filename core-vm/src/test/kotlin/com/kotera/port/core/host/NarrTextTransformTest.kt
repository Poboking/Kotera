package com.kotera.port.core.host

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 叙事文本叠层变换的引擎机制测试（NARR-1 批次 2a = CONTRACT-NARR1-FAMILY 批次 2 判据）。
 *
 * 钉四件事：① 关态（transform = null）输出与原版逐字节零漂移（golden 语义，机制不碰打印）；
 * ② 命中 = 译文上屏（译文带换行走同一套分段语义）；③ miss = `null` 放行原串；
 * ④ 空译文走引擎既有空串忽略语义 + 每条打印只变换一次。
 *
 * 行语义（引擎真实口径）：[LineBufferConsoleSink.print] 只追加 pending 段并置行尾标记，
 * **不自行断行**；断行发生在显式 [LineBufferConsoleSink.newLine] / printLine / 语句层
 * NewLine / 文本内 `\n`。本测试按语句层真实用法（每条语句 print + newLine）构造读数。
 */
class NarrTextTransformTest {

    private fun printedLines(console: LineBufferConsoleSink): List<String> =
        console.lines().map { console.textOf(it) }

    @Test
    fun `关态 transform 为 null 输出与原版逐字节一致`() {
        val console = LineBufferConsoleSink()
        console.print("她瞪着油锅里滋滋作响的跳蛋，脸颊烧得通红。")
        console.newLine()
        console.print("第二行原文")
        console.newLine()

        assertEquals(
            listOf("她瞪着油锅里滋滋作响的跳蛋，脸颊烧得通红。", "第二行原文"),
            printedLines(console),
            "关态零漂移：机制不得改变任何打印",
        )
    }

    @Test
    fun `命中 译文上屏 译文含换行走同一套分段语义`() {
        val console = LineBufferConsoleSink()
        console.narrTextTransform = NarrTextTransform { original ->
            when (original) {
                "单行原文" -> "单行译文"
                "多行原文A\n多行原文B" -> "多行译文甲\n多行译文乙"
                else -> null
            }
        }

        console.print("单行原文")
        console.newLine()
        console.print("多行原文A\n多行原文B")
        console.newLine()
        console.print("哨兵")
        console.newLine()

        assertEquals(
            listOf("单行译文", "多行译文甲", "多行译文乙", "哨兵"),
            printedLines(console),
            "译文整体替换后按既有换行分段语义入缓冲（译文内 `\\n` 与语句层 newLine 都照常断行）",
        )
    }

    @Test
    fun `miss 返回 null 放行原串 原文逐字上屏`() {
        val console = LineBufferConsoleSink()
        val seen = mutableListOf<String>()
        console.narrTextTransform = NarrTextTransform { seen += it; null }

        val original = "缓存没有的原文片段"
        console.print(original)
        console.newLine()
        console.print("哨兵")
        console.newLine()

        assertEquals(listOf(original, "哨兵"), seen, "变换器收到的是打印原文（已插值片段口径）")
        assertEquals(listOf(original, "哨兵"), printedLines(console), "miss = 原文原样放行")
    }

    @Test
    fun `空译文走引擎空串忽略语义`() {
        val console = LineBufferConsoleSink()
        console.narrTextTransform = NarrTextTransform { original ->
            if (original == "原文" || original == "原文二") "" else null
        }

        console.print("原文")
        console.newLine()
        console.print("原文二")
        console.newLine()
        console.print("哨兵")
        console.newLine()

        val lines = printedLines(console)
        assertTrue(lines.none { it.contains("原文") }, "空译文按空串忽略，不上屏")
        assertEquals(listOf("哨兵"), lines.filter { it.isNotBlank() }, "哨兵不受影响")
    }

    @Test
    fun `每条打印只变换一次`() {
        val console = LineBufferConsoleSink()
        val calls = mutableListOf<String>()
        console.narrTextTransform = NarrTextTransform { calls += it; "译文" }

        console.print("第一条")
        console.newLine()
        console.print("第二条")
        console.newLine()

        assertEquals(listOf("第一条", "第二条"), calls, "每个打印片段只求一次译文")
        assertEquals(listOf("译文", "译文"), printedLines(console))
    }
}
