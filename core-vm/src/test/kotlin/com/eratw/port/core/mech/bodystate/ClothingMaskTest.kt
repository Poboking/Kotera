package com.eratw.port.core.mech.bodystate

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * M6 判据③：衣物层位掩码置位/清位/查询（契约 §3-M6）。
 * 掩码对外只暴露只读视图（Int 值副本 + 不可变 Set），不暴露可变内部。
 */
class ClothingMaskTest {
    @Test
    fun `置位与查询单层`() {
        val machine = BodyStateMachine()
        machine.clothing.setLayer(ClothingLayer.TOP, true)
        assertEquals(ClothingLayer.TOP.bit, machine.clothing.raw())
        assertTrue(machine.clothing.layers().contains(ClothingLayer.TOP))
        assertTrue(machine.isActive(BodyState.EXPOSED_CLOTH))
        assertEquals(DEFAULT_MAX, machine.strength(BodyState.EXPOSED_CLOTH))
    }

    @Test
    fun `多层置位与单层清位`() {
        val machine = BodyStateMachine()
        machine.clothing.setLayer(ClothingLayer.TOP, true)
        machine.clothing.setLayer(ClothingLayer.BOTTOM, true)
        machine.clothing.setLayer(ClothingLayer.UNDERWEAR, true)
        val expectedMask = ClothingLayer.TOP.bit or ClothingLayer.BOTTOM.bit or ClothingLayer.UNDERWEAR.bit
        assertEquals(expectedMask, machine.clothing.raw())
        assertEquals(THREE_LAYERS, machine.clothing.layers().size)

        machine.clothing.setLayer(ClothingLayer.TOP, false)
        assertEquals(ClothingLayer.BOTTOM.bit or ClothingLayer.UNDERWEAR.bit, machine.clothing.raw())
        assertFalse(machine.clothing.layers().contains(ClothingLayer.TOP))
        assertTrue(machine.clothing.layers().contains(ClothingLayer.BOTTOM))
    }

    @Test
    fun `原始掩码整写与全层查询`() {
        val machine = BodyStateMachine()
        machine.clothing.setRaw(ClothingMask.VALID_LAYER_MASK)
        assertEquals(ClothingMask.VALID_LAYER_MASK, machine.clothing.raw())
        assertEquals(ClothingLayer.entries.size, machine.clothing.layers().size)
        ClothingLayer.entries.forEach { layer ->
            assertTrue(machine.clothing.layers().contains(layer))
        }
    }

    @Test
    fun `未知位与负数掩码拒绝`() {
        val machine = BodyStateMachine()
        assertFailsWith<IllegalArgumentException> { machine.clothing.setRaw(UNKNOWN_BIT) }
        assertFailsWith<IllegalArgumentException> { machine.clothing.setRaw(NEGATIVE_MASK) }
        assertEquals(0, machine.clothing.raw())
    }

    @Test
    fun `只读集合外部修改抛异常`() {
        val machine = BodyStateMachine()
        machine.clothing.setLayer(ClothingLayer.SOCKS, true)
        val view = machine.clothing.layers()
        assertFailsWith<UnsupportedOperationException> {
            (view as MutableSet<ClothingLayer>).add(ClothingLayer.TOP)
        }
    }

    @Test
    fun `deactivate EXPOSED_CLOTH 清空掩码并解除暴露状态`() {
        val machine = BodyStateMachine()
        machine.clothing.setLayer(ClothingLayer.TOP, true)
        machine.clothing.setLayer(ClothingLayer.SOCKS, true)
        machine.deactivate(BodyState.EXPOSED_CLOTH)
        assertEquals(0, machine.clothing.raw())
        assertTrue(machine.clothing.layers().isEmpty())
        assertFalse(machine.isActive(BodyState.EXPOSED_CLOTH))
    }

    @Test
    fun `对未置位层执行清位是幂等 no-op`() {
        val machine = BodyStateMachine()
        machine.clothing.setLayer(ClothingLayer.TOP, false)
        assertEquals(0, machine.clothing.raw())
    }

    private companion object {
        const val DEFAULT_MAX = 100
        const val THREE_LAYERS = 3
        const val UNKNOWN_BIT = 1 shl 5
        const val NEGATIVE_MASK = -1
    }
}
