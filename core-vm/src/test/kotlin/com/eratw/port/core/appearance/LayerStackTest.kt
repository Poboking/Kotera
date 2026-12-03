package com.eratw.port.core.appearance

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [LayerStack] 12 层 Z 域与绘制序测试（W3-L2.2 判据③的 Z 序基础面）。
 */
class LayerStackTest {

    @Test
    fun `固定 12 层 Z 0 到 11 且层名一一对应`() {
        assertEquals(LayerStack.MAX_Z + 1, LayerStack.LAYER_COUNT)
        assertEquals(LayerStack.MIN_Z, 0)
        assertEquals(LayerStack.MAX_Z, LayerStack.LAYER_NAMES.size - 1)
        for (z in LayerStack.MIN_Z..LayerStack.MAX_Z) {
            assertEquals(LayerStack.LAYER_NAMES[z], LayerStack.layerName(z))
        }
    }

    @Test
    fun `Z 合法性边界 0 与 11 合法 -1 与 12 非法`() {
        assertTrue(LayerStack.isValidZ(LayerStack.MIN_Z))
        assertTrue(LayerStack.isValidZ(LayerStack.MAX_Z))
        assertFalse(LayerStack.isValidZ(LayerStack.MIN_Z - 1))
        assertFalse(LayerStack.isValidZ(LayerStack.MAX_Z + 1))

        LayerStack.requireValidZ(LayerStack.MIN_Z)
        LayerStack.requireValidZ(LayerStack.MAX_Z)
        assertFailsWith<IllegalArgumentException> { LayerStack.requireValidZ(LayerStack.MIN_Z - 1) }
        assertFailsWith<IllegalArgumentException> { LayerStack.requireValidZ(LayerStack.MAX_Z + 1) }
    }

    @Test
    fun `绘制序按 Z 升序而非输入列表顺序`() {
        val parts = listOf(
            solidPart(LAYER_MID, TEST_W, TEST_H, HslTint.CHANNEL_MAX),
            solidPart(LayerStack.MIN_Z, TEST_W, TEST_H, HslTint.CHANNEL_MAX),
            solidPart(LayerStack.MAX_Z, TEST_W, TEST_H, HslTint.CHANNEL_MAX),
            solidPart(LAYER_LOW, TEST_W, TEST_H, HslTint.CHANNEL_MAX),
        )
        // 输入下标 0..3 的 Z = 5,0,11,2；升序后下标 = 1(Z0),3(Z2),0(Z5),2(Z11)
        assertEquals(listOf(INDEX_ONE, INDEX_THREE, INDEX_ZERO, INDEX_TWO), LayerStack.paintOrder(parts))
    }

    @Test
    fun `同 Z 稳定保持输入先后`() {
        val parts = listOf(
            solidPart(LAYER_MID, TEST_W, TEST_H, HslTint.CHANNEL_MAX) { name = "a" },
            solidPart(LAYER_MID, TEST_W, TEST_H, HslTint.CHANNEL_MAX) { name = "b" },
            solidPart(LAYER_MID, TEST_W, TEST_H, HslTint.CHANNEL_MAX) { name = "c" },
        )
        assertEquals(listOf(INDEX_ZERO, INDEX_ONE, INDEX_TWO), LayerStack.paintOrder(parts))
    }

    @Test
    fun `排序只认整数 Z 不认层名`() {
        // 名字字母序与 Z 相反：zzz-low 在低 Z，aaa-high 在高 Z；paintOrder 仍把低 Z 排前。
        val lowZ = solidPart(LayerStack.MIN_Z, TEST_W, TEST_H, HslTint.CHANNEL_MAX) { name = "zzz-low" }
        val highZ = solidPart(LayerStack.MAX_Z, TEST_W, TEST_H, HslTint.CHANNEL_MAX) { name = "aaa-high" }
        val order = LayerStack.paintOrder(listOf(highZ, lowZ))
        assertEquals(listOf(INDEX_ONE, INDEX_ZERO), order)
    }

    private companion object {
        const val TEST_W = 4
        const val TEST_H = 4
        const val LAYER_LOW = 2
        const val LAYER_MID = 5
        const val INDEX_ZERO = 0
        const val INDEX_ONE = 1
        const val INDEX_TWO = 2
        const val INDEX_THREE = 3
    }
}
