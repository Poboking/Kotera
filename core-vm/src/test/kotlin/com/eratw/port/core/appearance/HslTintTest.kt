package com.eratw.port.core.appearance

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [HslTint] 整数 HSL 着色与色相环绕测试（W3-L2.2 判据②与转换正确性）。
 */
class HslTintTest {

    @Test
    fun `色相环绕 0 与 360 等价且负值归一`() {
        assertEquals(HUE_ZERO, HslTint.wrapHue(HUE_ZERO))
        assertEquals(HUE_ZERO, HslTint.wrapHue(HUE_360))
        assertEquals(HUE_359, HslTint.wrapHue(HUE_NEG_ONE))
        assertEquals(HUE_ZERO, HslTint.wrapHue(HUE_720))
        assertEquals(HUE_ZERO, HslTint.wrapHue(HUE_NEG_360))
    }

    @Test
    fun `判据2 色相0与360在同一灰阶同一饱和度亮度下逐像素同`() {
        for (gray in GRAY_LEVELS) {
            for (sat in SAT_GRID) {
                for (light in LIGHT_GRID) {
                    val atZero = HslTint.tint(gray, HUE_ZERO, sat, light)
                    val at360 = HslTint.tint(gray, HUE_360, sat, light)
                    val atNeg360 = HslTint.tint(gray, HUE_NEG_360, sat, light)
                    assertEquals(atZero, at360, "gray=$gray sat=$sat light=$light：0 与 360 不等")
                    assertEquals(atZero, atNeg360, "gray=$gray sat=$sat light=$light：0 与 -360 不等")
                }
            }
        }
    }

    @Test
    fun `HSL 基准色锚点正确`() {
        assertEquals(RED_RGB, HslTint.hslToRgb(HUE_ZERO, SAT_FULL, LIGHT_HALF))
        assertEquals(GREEN_RGB, HslTint.hslToRgb(HUE_120, SAT_FULL, LIGHT_HALF))
        assertEquals(BLUE_RGB, HslTint.hslToRgb(HUE_240, SAT_FULL, LIGHT_HALF))
        assertEquals(YELLOW_RGB, HslTint.hslToRgb(HUE_60, SAT_FULL, LIGHT_HALF))
        assertEquals(MAGENTA_RGB, HslTint.hslToRgb(HUE_300, SAT_FULL, LIGHT_HALF))
        assertEquals(CYAN_RGB, HslTint.hslToRgb(HUE_180, SAT_FULL, LIGHT_HALF))
    }

    @Test
    fun `黑白灰与饱和度亮度钳制`() {
        assertEquals(BLACK_RGB, HslTint.hslToRgb(HUE_ZERO, SAT_FULL, LIGHT_ZERO))
        assertEquals(WHITE_RGB, HslTint.hslToRgb(HUE_ZERO, SAT_FULL, LIGHT_FULL))
        assertEquals(GRAY_MID_RGB, HslTint.hslToRgb(HUE_ZERO, SAT_ZERO, LIGHT_HALF))
        // 越界饱和度/亮度钳到端点，不抛异常
        assertEquals(BLACK_RGB, HslTint.hslToRgb(HUE_ZERO, SAT_OVER, LIGHT_ZERO))
        assertEquals(WHITE_RGB, HslTint.hslToRgb(HUE_ZERO, SAT_ZERO, LIGHT_OVER))
        assertEquals(BLACK_RGB, HslTint.hslToRgb(HUE_ZERO, SAT_ZERO, LIGHT_UNDER))
    }

    @Test
    fun `tint 的 alpha 取灰阶且 RGB 为 HSL 色`() {
        val transparent = HslTint.tint(GRAY_ZERO, HUE_ZERO, SAT_FULL, LIGHT_HALF)
        assertEquals(ALPHA_ZERO, (transparent ushr HslTint.ALPHA_SHIFT) and CHANNEL_MASK)

        val opaque = HslTint.tint(GRAY_FULL, HUE_ZERO, SAT_FULL, LIGHT_HALF)
        assertEquals(ALPHA_FULL, (opaque ushr HslTint.ALPHA_SHIFT) and CHANNEL_MASK)
        assertEquals(RED_RGB, opaque and RGB_MASK)

        val mid = HslTint.tint(GRAY_MID, HUE_ZERO, SAT_FULL, LIGHT_HALF)
        assertEquals(GRAY_MID, (mid ushr HslTint.ALPHA_SHIFT) and CHANNEL_MASK)
    }

    @Test
    fun `同参数两次着色逐位相同`() {
        val first = HslTint.tint(GRAY_MID, HUE_210, SAT_70, LIGHT_55)
        val second = HslTint.tint(GRAY_MID, HUE_210, SAT_70, LIGHT_55)
        assertEquals(first, second)
        assertTrue(first != 0)
    }

    private companion object {
        const val HUE_ZERO = 0
        const val HUE_60 = 60
        const val HUE_120 = 120
        const val HUE_180 = 180
        const val HUE_210 = 210
        const val HUE_240 = 240
        const val HUE_300 = 300
        const val HUE_359 = 359
        const val HUE_360 = 360
        const val HUE_720 = 720
        const val HUE_NEG_ONE = -1
        const val HUE_NEG_360 = -360

        const val SAT_ZERO = 0
        const val SAT_FULL = 100
        const val SAT_70 = 70
        const val SAT_OVER = 150
        const val LIGHT_ZERO = 0
        const val LIGHT_HALF = 50
        const val LIGHT_55 = 55
        const val LIGHT_FULL = 100
        const val LIGHT_OVER = 150
        const val LIGHT_UNDER = -10

        const val GRAY_ZERO = 0
        const val GRAY_MID = 128
        const val GRAY_FULL = 255
        val GRAY_LEVELS = intArrayOf(0, 1, 37, 128, 200, 255)
        val SAT_GRID = intArrayOf(0, 25, 50, 75, 100)
        val LIGHT_GRID = intArrayOf(0, 25, 50, 75, 100)

        const val ALPHA_ZERO = 0
        const val ALPHA_FULL = 255
        const val CHANNEL_MASK = 0xFF
        const val RGB_MASK = 0x00FFFFFF

        val RED_RGB = (HslTint.CHANNEL_MAX shl HslTint.RED_SHIFT)
        val GREEN_RGB = (HslTint.CHANNEL_MAX shl HslTint.GREEN_SHIFT)
        val BLUE_RGB = (HslTint.CHANNEL_MAX shl HslTint.BLUE_SHIFT)
        val YELLOW_RGB = RED_RGB or GREEN_RGB
        val MAGENTA_RGB = RED_RGB or BLUE_RGB
        val CYAN_RGB = GREEN_RGB or BLUE_RGB
        const val BLACK_RGB = 0
        val WHITE_RGB = RED_RGB or GREEN_RGB or BLUE_RGB
        const val GRAY_MID_CHANNEL = HslTint.CHANNEL_MAX * LIGHT_HALF / HslTint.PERCENT
        val GRAY_MID_RGB = (GRAY_MID_CHANNEL shl HslTint.RED_SHIFT) or
            (GRAY_MID_CHANNEL shl HslTint.GREEN_SHIFT) or
            GRAY_MID_CHANNEL
    }
}
