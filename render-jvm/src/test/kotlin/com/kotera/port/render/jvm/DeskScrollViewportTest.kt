package com.kotera.port.render.jvm

import com.kotera.port.render.scroll.Viewport
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * W8-2 Lane D：滚轮链路与滚动视口的桌面定点单测。
 *
 * 覆盖两层：
 *  1. [HostInput.wheel] 只做符号换算：AWT 正值（向用户/下滚）→ 正行（向下翻），
 *     负值 → 负行（向上回看），0 不产生回调；步长 = [HostInput.WHEEL_ROWS_PER_NOTCH]。
 *  2. [Viewport] 在内容**超过一屏**（`retainedLines > heightLines`）时的行窗口移动、
 *     上下边界夹取与 `offsetFromEnd` 语义；内容不足一屏时恒贴底、无可上翻余量。
 *
 * 语义锚点（C#）：滚轮步长 `MainWindow.cs:1262`、`ConfigData.cs:74`（默认 1 行）；
 * 上翻/下翻夹取 `MainWindow.cs:1276-1287`；贴底判定 `EmueraConsole.cs:1738`；
 * 绘制/命中行窗口 `EmueraConsole.cs:1805-1811` / `:2328-2331`。
 */
class DeskScrollViewportTest {

    private fun host(scrolls: ArrayList<Int>): HostInput = HostInput(
        framing = { Framing.fit(1000, 500, 900, 450) },
        tap = { _, _, _ -> },
        text = { },
        scroll = { rows -> scrolls.add(rows) },
    )

    @Test
    fun wheelPositiveIsDownAndNegativeIsUpWithPerNotchRows() {
        val scrolls = ArrayList<Int>()
        val input = host(scrolls)

        input.wheel(1)
        input.wheel(-1)
        input.wheel(0)

        assertEquals(
            listOf(HostInput.WHEEL_ROWS_PER_NOTCH, -HostInput.WHEEL_ROWS_PER_NOTCH),
            scrolls,
            "滚轮符号：向下翻为正、向上回看为负；0 不滚",
        )
        assertEquals(1, HostInput.WHEEL_ROWS_PER_NOTCH, "每格缺省 1 行（ConfigData.cs:74）")
    }

    @Test
    fun wheelMultiNotchKeepsPerNotchStepAndSign() {
        val scrolls = ArrayList<Int>()
        val input = host(scrolls)

        input.wheel(3)
        input.wheel(-2)

        assertEquals(listOf(1, -1), scrolls, "多格滚轮仍按每格一行入队，符号随方向")
    }

    @Test
    fun overOneScreenScrollUpMovesRowWindowByOneRow() {
        val vp = Viewport(heightLines = 56)
        vp.sync(retainedLines = 80)

        assertTrue(vp.atBottom, "贴底初始态")
        assertEquals(0, vp.offsetFromEnd)
        assertEquals(79, vp.bottomRingIndex())
        assertEquals(24, vp.topRingIndex(), "贴底时行窗口 = 24..79（56 行）")

        vp.scrollUp(1)

        assertEquals(1, vp.offsetFromEnd, "上翻一行：底部之下压 1 行")
        assertFalse(vp.atBottom)
        assertEquals(78, vp.bottomRingIndex(), "行窗口整体上移一行：底 79 → 78")
        assertEquals(23, vp.topRingIndex(), "行窗口整体上移一行：顶 24 → 23")
        assertEquals(23L..78L, vp.visibleRange(retainedLines = 80, firstIndex = 0L))
    }

    @Test
    fun overOneScreenScrollUpBeyondTopClampsToFirstScreen() {
        val vp = Viewport(heightLines = 56)
        vp.sync(retainedLines = 80)
        val maxOffset = 80 - 56

        assertEquals(maxOffset, vp.maxOffset)

        vp.scrollUp(30)

        assertEquals(maxOffset, vp.offsetFromEnd, "上翻过顶：偏移夹到 maxOffset（最早一屏）")
        assertEquals(0, vp.topRingIndex(), "顶行夹到保留区首行 0")
        assertEquals(55, vp.bottomRingIndex(), "底行 = heightLines - 1")
        assertEquals(0L..55L, vp.visibleRange(retainedLines = 80, firstIndex = 0L))
    }

    @Test
    fun scrollDownReturnsToBottomAndClampsThere() {
        val vp = Viewport(heightLines = 56)
        vp.sync(retainedLines = 80)
        vp.scrollUp(24)

        vp.scrollDown(1)
        assertEquals(23, vp.offsetFromEnd)

        vp.scrollDown(100)
        assertEquals(0, vp.offsetFromEnd, "贴底后继续下滚不会翻到最新行之下")
        assertTrue(vp.atBottom)
        assertEquals(79, vp.bottomRingIndex())
    }

    @Test
    fun underOneScreenHasNoScrollHeadroomAndStaysAtBottom() {
        val vp = Viewport(heightLines = 56)
        vp.sync(retainedLines = 40)

        assertEquals(0, vp.maxOffset, "内容不足一屏：无可上翻余量")

        vp.scrollUp(5)

        assertEquals(0, vp.offsetFromEnd, "上翻被夹回贴底")
        assertTrue(vp.atBottom)
        assertEquals(0, vp.topRingIndex(), "行窗口顶夹到 0")
        assertEquals(39, vp.bottomRingIndex())
    }

    @Test
    fun appendingRowsConservesOffsetFromEnd() {
        val vp = Viewport(heightLines = 56)
        vp.sync(retainedLines = 80)
        vp.scrollUp(10)
        assertEquals(10, vp.offsetFromEnd)

        vp.sync(retainedLines = 100)

        assertEquals(10, vp.offsetFromEnd, "追加新行时偏移守恒：视口底部与尾部距离不变")
        assertEquals(89, vp.bottomRingIndex())
        assertEquals(34, vp.topRingIndex())
    }

    @Test
    fun onWheelDeltaSignDrivesUpAndDown() {
        val vp = Viewport(heightLines = 56)
        vp.sync(retainedLines = 80)

        vp.onWheel(delta = 1)
        assertEquals(1, vp.offsetFromEnd, "delta > 0 向上滚（原版 Sign 口径）→ 上翻")

        vp.onWheel(delta = -1)
        assertEquals(0, vp.offsetFromEnd, "delta < 0 → 下翻回贴底")

        vp.onWheel(delta = 0)
        assertEquals(0, vp.offsetFromEnd, "delta 0 不移动")
    }
}
