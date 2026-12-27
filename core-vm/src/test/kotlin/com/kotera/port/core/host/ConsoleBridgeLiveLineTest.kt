package com.kotera.port.core.host

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * ASYNC-A 第二期：[ConsoleBridge] 必须把流式临时行（appendLiveLine/clearLiveLine）透传给
 * 背后真 sink，且流式叠加层**不**污染 frameSnapshot / revision / displayLines；
 * CLEARLINE（deleteLine）/ CLEAR_TEXTBOX（clearText）顺手清掉流式残影。
 *
 * 生产路径 `ctx.console` 即本桥接器（ProcessRuntime.consoleBridge），漏转发时异步分片
 * 永远到不了 LineBufferConsoleSink。
 */
class ConsoleBridgeLiveLineTest {

    private fun bridgeOver(sink: LineBufferConsoleSink?): ConsoleSink =
        ConsoleBridge(sink, null, StringBuilder(), Long.MAX_VALUE)

    @Test
    fun `appendLiveLine 经桥到真 sink 但不动帧版本与显示行 clear 后清空`() {
        val sink = LineBufferConsoleSink(clientWidth = 136, printCWidth = 25, maxLines = 900)
        val bridge = bridgeOver(sink)

        val beforeFrame = sink.frameSnapshot()
        val beforeRevision = sink.revision
        val beforeLines = sink.snapshot()

        bridge.appendLiveLine("流式分片")

        // 临时行读面可见：累积原文与折行表都有内容。
        assertEquals("流式分片", sink.liveLineText())
        assertTrue(sink.liveLineSnapshot().isNotEmpty(), "流式临时行折行表必须非空")

        // 纯显示叠加层：帧快照 / revision / 正式显示行三者逐字不变。
        assertEquals(beforeFrame, sink.frameSnapshot(), "appendLiveLine 不得改 frameSnapshot")
        assertEquals(beforeRevision, sink.revision, "appendLiveLine 不得推进 revision")
        assertEquals(beforeLines, sink.snapshot(), "appendLiveLine 不得进 displayLines")

        bridge.clearLiveLine()

        assertEquals("", sink.liveLineText())
        assertTrue(sink.liveLineSnapshot().isEmpty(), "clearLiveLine 后折行表必须清空")
        assertEquals(beforeFrame, sink.frameSnapshot(), "clearLiveLine 不得改 frameSnapshot")
        assertEquals(beforeRevision, sink.revision, "clearLiveLine 不得推进 revision")
        assertEquals(beforeLines, sink.snapshot(), "clearLiveLine 不得进 displayLines")
    }

    @Test
    fun `CLEARLINE 与 CLEAR_TEXTBOX 经桥顺手清掉流式临时行`() {
        val sink = LineBufferConsoleSink(clientWidth = 136, printCWidth = 25, maxLines = 900)
        val bridge = bridgeOver(sink)

        bridge.appendLiveLine("残影")
        assertEquals("残影", sink.liveLineText())
        bridge.deleteLine(1) // CLEARLINE
        assertEquals("", sink.liveLineText(), "CLEARLINE 必须清掉流式临时行，避免残影留屏")

        bridge.appendLiveLine("残影2")
        bridge.clearText() // CLEAR_TEXTBOX
        assertEquals("", sink.liveLineText(), "CLEAR_TEXTBOX 必须清掉流式临时行")
    }

    @Test
    fun `delegate 缺席时 live line 转发与清理静默 no-op 不抛`() {
        val bridge = bridgeOver(null)
        bridge.appendLiveLine("x")
        bridge.clearLiveLine()
        bridge.deleteLine(1)
        bridge.clearText()
    }
}
