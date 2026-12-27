package com.kotera.port.desktop

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 桌面 DPI / 视口适配纯计算用例（2026-12-20 卡点 B 根因：Windows 175% 缩放下 AWT 窗口
 * 逻辑像素与 FrameIR/surface 设备像素分离；`2380×1350` 画布被系统按 1.75× 拉伸裁掉下半屏）。
 */
class DesktopDisplayScaleTest {

    @Test
    fun logical_window_dimension_uses_display_scale() {
        assertEquals(1360, logicalWindowDimension(2380, 1.75))
        assertEquals(771, logicalWindowDimension(1350, 1.75))
        assertEquals(2380, logicalWindowDimension(2380, 1.0))
        assertEquals(1, logicalWindowDimension(1, 100.0))
    }

    @Test
    fun screen_that_fits_physical_display_is_unchanged() {
        // 2560×1600@175% ⇒ 可用约 2518×1516 设备像素；默认 2400×1350 放得下。
        assertEquals(2400 to 1350, fitScreenSize(2400, 1350, 160, 2518, 1516))
    }

    @Test
    fun oversized_screen_is_clamped_to_available_canvas() {
        val (w, h) = fitScreenSize(2400, 1350, 160, 1400, 760)
        assertTrue(h <= 760, "画布高必须落进可用高度：h=$h")
        assertTrue(w < 2400, "超宽屏必须缩小逻辑宽：w=$w")
    }
}
