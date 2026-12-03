package com.eratw.port.core.appearance

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * [PaperdollComposer] 合成核测试（W3-L2.2 判据①③、缓存键三元组、ARGB row-major、越界裁剪）。
 */
class PaperdollComposerTest {

    @Test
    fun `判据1 同输入两次合成逐像素相同`() {
        val descriptor = AppearanceDescriptor(hue = HUE_200, saturation = SAT_80, lightness = LIGHT_60)
        val parts = listOf(
            solidPart(LAYER_ZERO, TEST_W, TEST_H, GRAY_FULL) { tint = RED_TINT; name = "a" },
            solidPart(LAYER_ONE, TEST_W, TEST_H, GRAY_HALF) { tint = BLUE_TINT; name = "b" },
        )
        val size = PaperdollSize(TEST_W, TEST_H)

        val firstComposer = PaperdollComposer()
        val first = firstComposer.compose(descriptor, parts, size)
        val secondComposer = PaperdollComposer()
        val second = secondComposer.compose(descriptor, parts, size)

        assertEquals(size.pixelCount, first.size)
        assertTrue(first.contentEquals(second), "两个独立合成器同输入必须逐像素相同")

        val repeat = firstComposer.compose(descriptor, parts, size)
        assertTrue(first.contentEquals(repeat), "同一合成器重复合成必须逐像素相同")
        assertEquals(1, firstComposer.cacheHits)
        assertEquals(1, firstComposer.cacheMisses)
        assertSame(first, repeat, "缓存命中应返回同一数组引用")
    }

    @Test
    fun `判据3 调换两个重叠部件的 Z 必产生像素差异且顶层色生效`() {
        val size = PaperdollSize(TEST_W, TEST_H)
        val descriptor = AppearanceDescriptor()
        val red = solidPart(LAYER_ZERO, TEST_W, TEST_H, GRAY_FULL) { tint = RED_TINT; name = "zzz-red" }
        val blue = solidPart(LAYER_ONE, TEST_W, TEST_H, GRAY_FULL) { tint = BLUE_TINT; name = "aaa-blue" }

        // 场景 A：红 Z=0、蓝 Z=1 ⇒ 蓝在顶（尽管名字 aaa 字母序在前，证明不按名字排序）
        val topBlue = PaperdollComposer().compose(descriptor, listOf(red, blue), size)
        // 场景 B：交换 Z ⇒ 红在顶
        val redSwapped = red.copy(layer = LAYER_ONE)
        val blueSwapped = blue.copy(layer = LAYER_ZERO)
        val topRed = PaperdollComposer().compose(descriptor, listOf(redSwapped, blueSwapped), size)

        assertNotEquals(topBlue, topRed)
        val diffCount = countDifferences(topBlue, topRed)
        assertEquals(size.pixelCount, diffCount, "两块满幅不透明部件交换 Z 后应整幅差异，实际=$diffCount")
        val center = CENTER_Y * TEST_W + CENTER_X
        assertEquals(BLUE_OPAQUE, topBlue[center], "Z 高的蓝应盖在中心")
        assertEquals(RED_OPAQUE, topRed[center], "交换 Z 后红应盖在中心")
    }

    @Test
    fun `固定 Z 时调换输入列表顺序不改变结果`() {
        val size = PaperdollSize(TEST_W, TEST_H)
        val descriptor = AppearanceDescriptor()
        val red = solidPart(LAYER_ZERO, TEST_W, TEST_H, GRAY_FULL) { tint = RED_TINT; name = "red" }
        val blue = solidPart(LAYER_ONE, TEST_W, TEST_H, GRAY_FULL) { tint = BLUE_TINT; name = "blue" }

        val orderOne = PaperdollComposer().compose(descriptor, listOf(red, blue), size)
        val orderTwo = PaperdollComposer().compose(descriptor, listOf(blue, red), size)
        assertTrue(orderOne.contentEquals(orderTwo), "Z 不变时输入列表顺序不应影响合成（Z 才是权威）")
    }

    @Test
    fun `缓存键等于 descriptor hash 加 parts 内容加 size`() {
        val descriptor = AppearanceDescriptor(hue = HUE_200, saturation = SAT_80, lightness = LIGHT_60)
        val sizeSmall = PaperdollSize(SMALL_W, SMALL_H)
        val sizeBig = PaperdollSize(BIG_W, BIG_H)
        val part = solidPart(LAYER_ZERO, SMALL_W, SMALL_H, GRAY_FULL)
        val composer = PaperdollComposer()

        val first = composer.compose(descriptor, listOf(part), sizeSmall)
        assertEquals(1, composer.cacheMisses)
        // 同内容但不同数组实例 ⇒ 命中（parts 走内容相等）
        val partCopy = solidPart(LAYER_ZERO, SMALL_W, SMALL_H, GRAY_FULL)
        val cached = composer.compose(descriptor, listOf(partCopy), sizeSmall)
        assertEquals(1, composer.cacheHits)
        assertSame(first, cached)

        // descriptor hash 变 ⇒ 未命中且像素不同
        val descriptorOther = descriptor.copy(hue = HUE_210)
        val otherHue = composer.compose(descriptorOther, listOf(part), sizeSmall)
        assertEquals(2, composer.cacheMisses)
        assertNotEquals(first, otherHue)

        // size 变 ⇒ 未命中且数组长度不同
        val bigger = composer.compose(descriptor, listOf(part), sizeBig)
        assertEquals(3, composer.cacheMisses)
        assertEquals(sizeBig.pixelCount, bigger.size)

        // parts 像素内容变 ⇒ 未命中
        val partDifferentGray = solidPart(LAYER_ZERO, SMALL_W, SMALL_H, GRAY_HALF)
        composer.compose(descriptor, listOf(partDifferentGray), sizeSmall)
        assertEquals(4, composer.cacheMisses)

        // parts 列表顺序变 ⇒ 键不同（顺序敏感）⇒ 未命中
        val secondPart = solidPart(LAYER_ONE, SMALL_W, SMALL_H, GRAY_FULL)
        composer.compose(descriptor, listOf(part, secondPart), sizeSmall)
        assertEquals(5, composer.cacheMisses)
        composer.compose(descriptor, listOf(secondPart, part), sizeSmall)
        assertEquals(6, composer.cacheMisses)
    }

    @Test
    fun `输出为 row-major ARGB 且透明像素为零`() {
        val size = PaperdollSize(CANVAS_W, CANVAS_H)
        val descriptor = AppearanceDescriptor()
        val gray = intArrayOf(GRAY_FULL, GRAY_ZERO, GRAY_ZERO, GRAY_FULL)
        val part = PaperdollPart(
            layer = LAYER_ZERO,
            width = CANVAS_W,
            height = CANVAS_H,
            gray = gray,
            tint = RED_TINT,
        )
        val result = PaperdollComposer().compose(descriptor, listOf(part), size)

        assertEquals(CANVAS_W * CANVAS_H, result.size)
        assertEquals(RED_OPAQUE, result[INDEX_TOP_LEFT])
        assertEquals(TRANSPARENT, result[INDEX_TOP_RIGHT])
        assertEquals(TRANSPARENT, result[INDEX_BOTTOM_LEFT])
        assertEquals(RED_OPAQUE, result[INDEX_BOTTOM_RIGHT])
    }

    @Test
    fun `越界部件像素被裁剪不抛异常`() {
        val size = PaperdollSize(CANVAS_W, CANVAS_H)
        val descriptor = AppearanceDescriptor()
        val part = solidPart(LAYER_ZERO, CANVAS_W, CANVAS_H, GRAY_FULL) {
            tint = RED_TINT
            offsetX = OFFSET_NEG_ONE
            offsetY = OFFSET_NEG_ONE
        }
        val result = PaperdollComposer().compose(descriptor, listOf(part), size)
        // 仅部件右下角 (1,1) 落到画布 (0,0)
        assertEquals(RED_OPAQUE, result[INDEX_TOP_LEFT])
        assertEquals(TRANSPARENT, result[INDEX_TOP_RIGHT])
        assertEquals(TRANSPARENT, result[INDEX_BOTTOM_LEFT])
        assertEquals(TRANSPARENT, result[INDEX_BOTTOM_RIGHT])
    }

    @Test
    fun `全局 alpha 与部件灰阶相乘`() {
        val size = PaperdollSize(CANVAS_W, CANVAS_H)
        val descriptor = AppearanceDescriptor(alpha = GLOBAL_ALPHA)
        val part = solidPart(LAYER_ZERO, CANVAS_W, CANVAS_H, GRAY_FULL) { tint = RED_TINT }
        val result = PaperdollComposer().compose(descriptor, listOf(part), size)
        val pixel = result[INDEX_TOP_LEFT]
        assertEquals(GLOBAL_ALPHA, (pixel ushr HslTint.ALPHA_SHIFT) and CHANNEL_MASK)
        assertEquals(RED_RGB, pixel and RGB_MASK)
    }

    @Test
    fun `空部件列表返回全零透明画布`() {
        val size = PaperdollSize(SMALL_W, SMALL_H)
        val result = PaperdollComposer().compose(AppearanceDescriptor(), emptyList(), size)
        assertEquals(size.pixelCount, result.size)
        assertTrue(result.all { it == TRANSPARENT })
    }

    private fun countDifferences(a: IntArray, b: IntArray): Int {
        var count = 0
        for (index in a.indices) {
            if (a[index] != b[index]) count++
        }
        return count
    }

    private companion object {
        const val TEST_W = 40
        const val TEST_H = 40
        const val CENTER_X = 20
        const val CENTER_Y = 20
        const val SMALL_W = 8
        const val SMALL_H = 8
        const val BIG_W = 16
        const val BIG_H = 16
        const val CANVAS_W = 2
        const val CANVAS_H = 2
        const val INDEX_TOP_LEFT = 0
        const val INDEX_TOP_RIGHT = 1
        const val INDEX_BOTTOM_LEFT = 2
        const val INDEX_BOTTOM_RIGHT = 3
        const val OFFSET_NEG_ONE = -1

        const val LAYER_ZERO = 0
        const val LAYER_ONE = 1
        const val GRAY_ZERO = 0
        const val GRAY_FULL = 255
        const val GRAY_HALF = 128
        const val GLOBAL_ALPHA = 128

        const val HUE_200 = 200
        const val HUE_210 = 210
        const val SAT_80 = 80
        const val LIGHT_60 = 60
        const val SAT_FULL = 100
        const val LIGHT_HALF = 50

        const val CHANNEL_MASK = 0xFF
        const val RGB_MASK = 0x00FFFFFF
        const val TRANSPARENT = 0

        val RED_TINT = PartTint(HUE_RED, SAT_FULL, LIGHT_HALF)
        val BLUE_TINT = PartTint(HUE_BLUE, SAT_FULL, LIGHT_HALF)
        const val HUE_RED = 0
        const val HUE_BLUE = 240

        val RED_RGB = (HslTint.CHANNEL_MAX shl HslTint.RED_SHIFT)
        val BLUE_RGB = (HslTint.CHANNEL_MAX shl HslTint.BLUE_SHIFT)
        val RED_OPAQUE = (HslTint.CHANNEL_MAX shl HslTint.ALPHA_SHIFT) or RED_RGB
        val BLUE_OPAQUE = (HslTint.CHANNEL_MAX shl HslTint.ALPHA_SHIFT) or BLUE_RGB
    }
}
