package com.kotera.port.desktop

import com.kotera.port.render.jvm.Framing
import com.kotera.port.render.jvm.HostInput
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test

/**
 * W8-2 Lane A 输入链定点用例（契约 §2.2.4）。
 *
 * - `POINTER_UP` 逆变换后交 `onPointerUp`；`mouseExited` 经 `exitPointer` 交 `onPointerExit`；
 * - 客户区外的抬起不回调（与 move 同一越界口径）；
 * - TEXT 增补字符（代理对）经 keyChar 不解体；
 * - 窗口档补一条 `POINTER_UP` 经 C ABI 回到回调的端到端用例（无桌面时跳过）。
 */
class DeskInputChainTest {

    private fun framing1x1(): Framing = Framing.fit(64, 32, 64, 32)

    @Test
    fun pointer_release_reaches_pointer_up_callback_with_canvas_coords() {
        val ups = ArrayList<Pair<Int, Int>>()
        val inp = HostInput(
            framing = ::framing1x1,
            tap = { _, _, _ -> },
            text = {},
            pointer = { _, _ -> },
            pointerUp = { x, y -> ups.add(x to y) },
        )

        inp.pointerRelease(20, 10)
        assertEquals(listOf(20 to 10), ups, "POINTER_UP 必须逆变换到画布坐标并交 onPointerUp")
    }

    @Test
    fun exit_pointer_reaches_pointer_exit_callback() {
        var exits = 0
        val inp = HostInput(
            framing = ::framing1x1,
            tap = { _, _, _ -> },
            text = {},
            pointer = { _, _ -> },
            pointerExit = { exits++ },
        )

        inp.exitPointer()
        assertEquals(1, exits, "exitPointer 必须交 onPointerExit")
    }

    @Test
    fun exit_pointer_without_callback_is_a_safe_noop() {
        // 窗口档回调缺省即空操作（`callbacks.onPointerExit ?: {}`）：退出事件不得抛异常。
        val inp = HostInput(
            framing = ::framing1x1,
            tap = { _, _, _ -> },
            text = {},
            pointer = { _, _ -> },
        )
        inp.exitPointer()
    }

    @Test
    fun pointer_release_outside_client_does_not_fire_up() {
        val ups = ArrayList<Pair<Int, Int>>()
        val inp = HostInput(
            framing = { Framing.fit(64, 32, 32, 16) },
            tap = { _, _, _ -> },
            text = {},
            pointer = { _, _ -> },
            pointerUp = { x, y -> ups.add(x to y) },
        )

        inp.pointerRelease(-5, -5)
        assertTrue(ups.isEmpty(), "客户区外的抬起不得回调 onPointerUp")
    }

    @Test
    fun text_event_preserves_surrogate_pair() {
        val texts = ArrayList<String>()
        val inp = HostInput(
            framing = ::framing1x1,
            tap = { _, _, _ -> },
            text = { texts.add(it) },
            pointer = { _, _ -> },
        )

        // 增补字符（代理对）拆成两个 surrogate 事件先后到达，缓冲按 UTF-16 成对保留；
        // Enter 才把整行提交，断言提交串里两个 surrogate 仍是成对的原字符。
        val pair = "𠀀"
        for (ch in pair) inp.keyChar(ch)
        inp.keyChar('\n')
        assertEquals(pair, texts.single(), "代理对经 keyChar 不得解体")
    }

    @Test
    fun window_pointer_up_reaches_callback() {
        val enabled = System.getProperty("kotera.window.test") ?: System.getenv("KOTERA_WINDOW_TEST")
        assumeTrue(enabled == "1", "无桌面/未显式开启窗口用例")
        val ups = ArrayList<Pair<Int, Int>>()
        DesktopWgpuWindow(
            64,
            32,
            "kotera-input-chain-up",
            callbacks = DesktopInputCallbacks(
                onTap = { _, _, _ -> },
                onPointer = { _, _ -> },
                onPointerUp = { x, y -> ups.add(x to y) },
                onText = {},
            ),
        ).use { win ->
            val (sw, sh) = win.surfaceSizeForTest()
            val f = Framing.fit(sw, sh, 64, 32)
            val wx = (f.offsetX + 20.5f * f.scale).toInt()
            val wy = (f.offsetY + 10.5f * f.scale).toInt()
            win.dispatchTestEvent(KoteraInputEvent.pointer(KoteraInputKind.POINTER_UP, wx.toFloat(), wy.toFloat()))
            // 非 100% 显示缩放下逻辑窗口像素是整数，期望值按同一 Framing 反解（画布坐标仍是整数）。
            val expected = f.toCanvas(wx.toFloat(), wy.toFloat())!!
            assertEquals(expected.intX to expected.intY, ups.last(), "窗口档 POINTER_UP 必须回到 onPointerUp")
        }
    }
}
