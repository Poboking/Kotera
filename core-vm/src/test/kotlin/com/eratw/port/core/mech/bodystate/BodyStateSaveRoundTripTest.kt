package com.eratw.port.core.mech.bodystate

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * M6 判据④：存档往返（契约 §3-M6）。
 * 机制段经 [BodyStateSaveSection] 编解码；多角色、衣物掩码、全部身体状态强度都要逐值还原，
 * 且读档是整体替换（不是增量合并），空态往返为空。
 */
class BodyStateSaveRoundTripTest {
    @Test
    fun `多角色多状态经 saveSection 往返逐值还原`() {
        val mechanic = BodyStateMechanic()
        val first = mechanic.machine(CHARA_ZERO)
        // DRUNK 与 BOUND 互斥，不能同时挂在一个角色上；BOUND 放到第二角色，四态仍全覆盖。
        first.activate(BodyState.DRUNK, DRUNK_VALUE)
        first.activate(BodyState.FATIGUE, FATIGUE_VALUE)
        first.activate(BodyState.DAZED, DAZED_VALUE)
        first.clothing.setLayer(ClothingLayer.TOP, true)
        first.clothing.setLayer(ClothingLayer.SOCKS, true)

        val second = mechanic.machine(CHARA_ONE)
        second.activate(BodyState.BOUND, BOUND_VALUE)
        second.activate(BodyState.DAZED, DAZED_ONE_VALUE)

        val bytes = mechanic.saveSection.encode()
        assertTrue(bytes.isNotEmpty())

        val restored = BodyStateMechanic()
        restored.saveSection.decode(bytes)

        assertEquals(setOf(CHARA_ZERO, CHARA_ONE), restored.charaIds())
        assertMachineEquals(first, restored.machine(CHARA_ZERO))
        assertMachineEquals(second, restored.machine(CHARA_ONE))
    }

    @Test
    fun `读档整体替换旧账本而非增量合并`() {
        val mechanic = BodyStateMechanic()
        mechanic.machine(CHARA_TWO).activate(BodyState.DRUNK, DRUNK_VALUE)
        val bytes = BodyStateMechanic().also { fresh ->
            fresh.machine(CHARA_ZERO).activate(BodyState.BOUND, BOUND_VALUE)
        }.saveSection.encode()

        mechanic.saveSection.decode(bytes)
        assertEquals(setOf(CHARA_ZERO), mechanic.charaIds())
        assertEquals(BOUND_VALUE, mechanic.machine(CHARA_ZERO).strength(BodyState.BOUND))
    }

    @Test
    fun `空机制段往返为空态`() {
        val bytes = BodyStateMechanic().saveSection.encode()
        val restored = BodyStateMechanic()
        restored.saveSection.decode(bytes)
        assertTrue(restored.charaIds().isEmpty())
    }

    @Test
    fun `单角色载荷经 BodyStateCodec 直接往返`() {
        val machine = BodyStateMachine()
        machine.activate(BodyState.FATIGUE, FATIGUE_VALUE)
        machine.clothing.setLayer(ClothingLayer.UNDERWEAR, true)
        val payload = BodyStateCodec.encode(machine)

        val decoded = BodyStateMachine()
        BodyStateCodec.decode(decoded, payload)
        assertMachineEquals(machine, decoded)
    }

    @Test
    fun `同一状态两次编码字节确定`() {
        val machine = BodyStateMachine()
        machine.activate(BodyState.DRUNK, DRUNK_VALUE)
        machine.clothing.setLayer(ClothingLayer.BOTTOM, true)
        val first = BodyStateCodec.encode(machine)
        val second = BodyStateCodec.encode(machine)
        assertTrue(first.contentEquals(second))
    }

    private fun assertMachineEquals(expected: BodyStateMachine, actual: BodyStateMachine) {
        BodyState.entries.forEach { state ->
            assertEquals(expected.strength(state), actual.strength(state), "状态强度不一致：$state")
        }
        assertEquals(expected.clothing.raw(), actual.clothing.raw(), "衣物掩码不一致")
        assertEquals(expected.activeStates(), actual.activeStates(), "激活状态集合不一致")
    }

    private companion object {
        const val CHARA_ZERO = 0
        const val CHARA_ONE = 1
        const val CHARA_TWO = 2
        const val DRUNK_VALUE = 73
        const val FATIGUE_VALUE = 40
        const val BOUND_VALUE = 100
        const val DAZED_VALUE = 12
        const val DAZED_ONE_VALUE = 55
    }
}
