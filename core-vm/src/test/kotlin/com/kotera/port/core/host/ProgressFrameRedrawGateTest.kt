package com.kotera.port.core.host

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * B29 动态地图每拍上下抖动根因的回归锁：
 * 页中保活（[LineBufferConsoleSink.publishProgressFrame]）在 CLEARLINE 先删后印的冻结段里
 * 不得把画到一半的活表发出去，只允许整帧发布点上屏。
 */
class ProgressFrameRedrawGateTest {

    private class Rig {
        var nowMs: Long = 10_000L
        val sink: LineBufferConsoleSink = LineBufferConsoleSink(
            progressClockMs = { nowMs },
        )

        fun frameTexts(): List<String> =
            sink.frameSnapshot().map { line -> line.segments.joinToString("") { it.text } }

        fun drawFullMapPage(tag: Int) {
            for (r in 0 until MAP_ROWS) sink.printLine("map_${tag}_$r")
            for (i in 0 until BOTTOM_LINES) sink.printLine("bottom_${tag}_$i")
        }
    }

    @Test
    fun clearlineRedrawSegmentNeverPublishesHalfPageFrameAcrossTicks() {
        val rig = Rig()
        val sink = rig.sink
        // 初始整页：30 行地图 + 16 行底部介绍与按钮，与 cap_04 同构。
        rig.drawFullMapPage(tag = 0)
        sink.publishFrame()
        val publishedSizes = mutableListOf(sink.frameSnapshot().size)
        val publishedRevs = mutableListOf(sink.revision)

        for (tick in 1..4) {
            val revBeforeTick = sink.revision
            // qol_MAP $MAP_LOOP：REDRAW 0 关闸 → CLEARLINE 清掉上一页。
            sink.setRedraw(0)
            sink.deleteLine(MAP_ROWS + BOTTOM_LINES)
            assertTrue(sink.frameSnapshot().size >= MAP_ROWS + BOTTOM_LINES, "关闸后旧完整帧仍保留")

            // 地图行画完，随后物件データ式计算造成 200ms 静默（已超过 PROGRESS_QUIET_MS=150）。
            for (r in 0 until MAP_ROWS) sink.printLine("map_${tick}_$r")
            rig.nowMs += 200L
            // 此刻除了「本段删过行」之外，其余所有保活触发条件全部满足（静默够、有新可见写、闸关）。
            sink.publishProgressFrame()
            sink.publishProgressFrame()
            // 半页残帧绝不能外发：publishedLines 与 revision 都必须原封不动。
            assertEquals(revBeforeTick, sink.revision, "tick=$tick 重印中途 revision 不得被保活推进")
            assertFalse(
                rig.frameTexts().lastOrNull()?.startsWith("map_${tick}_") == true,
                "tick=$tick 不得发布缺底部 $BOTTOM_LINES 行的半页帧",
            )

            // 继续打印底部 16 行介绍与按钮，随后到 waitInput 让出整帧。
            for (i in 0 until BOTTOM_LINES) sink.printLine("bottom_${tick}_$i")
            sink.publishFrame()
            assertEquals(revBeforeTick + 1L, sink.revision, "tick=$tick 整页只应产生 1 次 revision 推进")
            val fullFrame = rig.frameTexts()
            assertEquals(MAP_ROWS + BOTTOM_LINES, fullFrame.size)
            assertEquals("bottom_${tick}_${BOTTOM_LINES - 1}", fullFrame.last())
            publishedSizes.add(fullFrame.size)
            publishedRevs.add(sink.revision)
            // TINPUTSNF 超时返回后关闸（StatementExecutor.waitInput 尾部 holdFrame）。
            sink.holdFrame()
        }

        assertTrue(publishedSizes.distinct().size == 1, "所有发布帧行数必须恒定，实际=$publishedSizes")
        assertTrue(publishedRevs.zipWithNext().all { (a, b) -> b - a == 1L }, "revision 必须每拍只 +1")
    }

    @Test
    fun pureAppendLongSegmentStillGetsProgressKeepAliveAndThrottle() {
        val rig = Rig()
        val sink = rig.sink
        sink.printLine("page_header")
        sink.publishFrame()
        sink.holdFrame()

        for (i in 0 until 10) sink.printLine("progress_$i")
        rig.nowMs += PROGRESS_QUIET_EXTRA_MS
        val revBefore = sink.revision
        sink.publishProgressFrame()
        assertEquals(revBefore + 1L, sink.revision, "纯追加长段仍应正常页中保活")
        val snap = rig.frameTexts()
        assertEquals(11, snap.size)
        assertEquals("progress_9", snap.last())

        // 保活不打开帧闸：随后继续打印新行，发布帧不会跟着实时变。
        sink.printLine("progress_10")
        assertEquals("progress_9", rig.frameTexts().last())

        // 节流仍生效：距上次保活不足 PROGRESS_MIN_INTERVAL_MS 时不发。
        rig.nowMs += LineBufferConsoleSink.PROGRESS_QUIET_MS + 50L
        val revAfterFirst = sink.revision
        sink.publishProgressFrame()
        assertEquals(revAfterFirst, sink.revision, "500ms 节流判据仍生效")

        // 超过最小间隔但距最新可见写不足静默期也不发；静默期满才发。
        rig.nowMs += LineBufferConsoleSink.PROGRESS_MIN_INTERVAL_MS
        sink.printLine("progress_11")
        sink.publishProgressFrame()
        assertEquals(revAfterFirst, sink.revision, "静默期判据仍生效")
        rig.nowMs += LineBufferConsoleSink.PROGRESS_QUIET_MS
        sink.publishProgressFrame()
        assertEquals(revAfterFirst + 1L, sink.revision)
        assertEquals("progress_11", rig.frameTexts().last())
    }

    @Test
    fun nextSegmentAfterFullFramePublishClearsClearlineGuard() {
        val rig = Rig()
        val sink = rig.sink
        sink.printLine("old_0")
        sink.printLine("old_1")
        sink.publishFrame()
        sink.holdFrame()

        // 第一段：CLEARLINE 重印 → 保活被拦；随后 publishFrame 发整帧并清标记。
        sink.deleteLine(2)
        for (i in 0 until 5) sink.printLine("seg1_$i")
        rig.nowMs += 1_000L
        sink.publishProgressFrame()
        assertEquals(2, sink.frameSnapshot().size, "首段 CLEARLINE 重印中途保活被拦")
        sink.printLine("seg1_tail")
        sink.publishFrame()
        assertEquals(6, sink.frameSnapshot().size)
        sink.holdFrame()

        // 第二段：无新 CLEARLINE、纯追加 → 保活恢复可用，不被上一段标记永久锁死。
        for (i in 0 until 4) sink.printLine("seg2_progress_$i")
        rig.nowMs += LineBufferConsoleSink.PROGRESS_QUIET_MS + 50L
        val revBefore = sink.revision
        sink.publishProgressFrame()
        assertEquals(revBefore + 1L, sink.revision, "整帧发布后新段的纯追加保活必须恢复")
        assertEquals(10, sink.frameSnapshot().size)
    }

    @Test
    fun unclosedLineContinuationMergeDoesNotArmClearlineGuard() {
        val rig = Rig()
        val sink = rig.sink
        sink.printLine("base")
        sink.publishFrame()
        sink.holdFrame()

        // 未结行跨 print 续写内部走 deleteRowsLocked(1) 合并尾排，但不是公开 deleteLine(CLEARLINE)。
        sink.print("part_a", false)
        sink.print("_part_b", false)
        sink.printLine("_part_c")
        rig.nowMs += LineBufferConsoleSink.PROGRESS_QUIET_MS + 50L
        val revBefore = sink.revision
        sink.publishProgressFrame()
        assertEquals(revBefore + 1L, sink.revision, "内部尾行续接合并不应误判为 CLEARLINE 重印")
        assertEquals("part_a_part_b_part_c", rig.frameTexts().last())
    }

    private companion object {
        const val MAP_ROWS = 30
        const val BOTTOM_LINES = 16
        const val PROGRESS_QUIET_EXTRA_MS = 300L
    }
}
