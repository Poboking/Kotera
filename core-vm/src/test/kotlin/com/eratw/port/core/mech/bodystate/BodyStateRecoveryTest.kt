package com.eratw.port.core.mech.bodystate

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * M6 判据②：每回合恢复曲线逐回合测试（契约 §3-M6）。
 * 缺省速率：DRUNK 10 / FATIGUE 6 / BOUND 0 / DAZED 18（强度点/回合），
 * EXPOSED_CLOTH 由衣物掩码驱动、不随回合恢复。
 */
class BodyStateRecoveryTest {
    @Test
    fun `DRUNK 按每回合 10 线性恢复到零并移除`() {
        val machine = BodyStateMachine()
        machine.activate(BodyState.DRUNK, FULL_STRENGTH)
        repeat(DRUNK_TURNS) { turn ->
            machine.tickTurn()
            val expected = FULL_STRENGTH - BodyStateConfig.RATE_DRUNK * (turn + ONE)
            assertEquals(expected, machine.strength(BodyState.DRUNK))
        }
        assertFalse(machine.isActive(BodyState.DRUNK))
    }

    @Test
    fun `FATIGUE 按每回合 6 恢复且最后一回合归零`() {
        val machine = BodyStateMachine()
        machine.activate(BodyState.FATIGUE, FULL_STRENGTH)
        repeat(FATIGUE_SIXTEEN_TURNS) { machine.tickTurn() }
        assertEquals(FATIGUE_REMAIN, machine.strength(BodyState.FATIGUE))
        machine.tickTurn()
        assertEquals(ZERO_STRENGTH, machine.strength(BodyState.FATIGUE))
        assertFalse(machine.isActive(BodyState.FATIGUE))
    }

    @Test
    fun `DAZED 按每回合 18 六回合消退`() {
        val machine = BodyStateMachine()
        machine.activate(BodyState.DAZED, FULL_STRENGTH)
        repeat(DAZED_TURNS) { turn ->
            machine.tickTurn()
            // 最后一回合会跌破 0，机器按契约归零并移除，故期望值同样按 0 钳制。
            val expected = maxOf(ZERO_STRENGTH, FULL_STRENGTH - BodyStateConfig.RATE_DAZED * (turn + ONE))
            assertEquals(expected, machine.strength(BodyState.DAZED))
        }
        assertFalse(machine.isActive(BodyState.DAZED))
    }

    @Test
    fun `BOUND 不随回合自然恢复`() {
        val machine = BodyStateMachine()
        machine.activate(BodyState.BOUND, FULL_STRENGTH)
        repeat(FIVE_TURNS) { machine.tickTurn() }
        assertEquals(FULL_STRENGTH, machine.strength(BodyState.BOUND))
        assertTrue(machine.isActive(BodyState.BOUND))
    }

    @Test
    fun `EXPOSED_CLOTH 不随回合恢复且衣物掩码保持`() {
        val machine = BodyStateMachine()
        machine.clothing.setLayer(ClothingLayer.TOP, true)
        machine.clothing.setLayer(ClothingLayer.SOCKS, true)
        val maskBefore = machine.clothing.raw()
        repeat(FIVE_TURNS) { machine.tickTurn() }
        assertEquals(maskBefore, machine.clothing.raw())
        assertEquals(FULL_STRENGTH, machine.strength(BodyState.EXPOSED_CLOTH))
    }

    @Test
    fun `strengthAfter 纯函数预览与逐回合推进一致`() {
        val machine = BodyStateMachine()
        machine.activate(BodyState.DRUNK, FULL_STRENGTH)
        assertEquals(
            FULL_STRENGTH - BodyStateConfig.RATE_DRUNK * THREE_TURNS,
            machine.strengthAfter(BodyState.DRUNK, THREE_TURNS),
        )
        assertEquals(ZERO_STRENGTH, machine.strengthAfter(BodyState.DRUNK, TEN_TURNS))
        // BOUND 与 DRUNK 互斥，不能挂在同一台机器上；用独立实例验证「rate=0 的状态预览不衰减」。
        val boundMachine = BodyStateMachine()
        boundMachine.activate(BodyState.BOUND, FULL_STRENGTH)
        assertEquals(FULL_STRENGTH, boundMachine.strengthAfter(BodyState.BOUND, FIVE_TURNS))
        machine.clothing.setLayer(ClothingLayer.BOTTOM, true)
        assertEquals(FULL_STRENGTH, machine.strengthAfter(BodyState.EXPOSED_CLOTH, FIVE_TURNS))
    }

    @Test
    fun `自定义恢复速率注入生效`() {
        val config = BodyStateConfig(
            recoveryPerTurn = mapOf(BodyState.DRUNK to FAST_RATE),
        )
        val machine = BodyStateMachine(config)
        machine.activate(BodyState.DRUNK, FULL_STRENGTH)
        repeat(FAST_TURNS) { turn ->
            machine.tickTurn()
            val expected = FULL_STRENGTH - FAST_RATE * (turn + ONE)
            assertEquals(expected, machine.strength(BodyState.DRUNK))
        }
        assertEquals(ZERO_STRENGTH, machine.strength(BodyState.DRUNK))
    }

    @Test
    fun `零回合 no-op 负回合拒绝`() {
        val machine = BodyStateMachine()
        machine.activate(BodyState.DRUNK, FULL_STRENGTH)
        machine.tickTurn(ZERO_TURNS)
        assertEquals(FULL_STRENGTH, machine.strength(BodyState.DRUNK))
        assertFailsWith<IllegalArgumentException> { machine.tickTurn(NEGATIVE_TURNS) }
        assertFailsWith<IllegalArgumentException> { machine.strengthAfter(BodyState.DRUNK, NEGATIVE_TURNS) }
    }

    private companion object {
        const val FULL_STRENGTH = 100
        const val ZERO_STRENGTH = 0
        const val ONE = 1
        const val FIVE_TURNS = 5
        const val THREE_TURNS = 3
        const val TEN_TURNS = 10
        const val DRUNK_TURNS = 10
        const val FATIGUE_SIXTEEN_TURNS = 16
        const val FATIGUE_REMAIN = 4
        const val DAZED_TURNS = 6
        const val ZERO_TURNS = 0
        const val NEGATIVE_TURNS = -1
        const val FAST_RATE = 25
        const val FAST_TURNS = 4
    }
}
