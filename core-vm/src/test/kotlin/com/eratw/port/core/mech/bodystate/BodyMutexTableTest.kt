package com.eratw.port.core.mech.bodystate

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * M6 判据①：互斥表逐对测试（契约 §3-M6）。
 * 表在 [BodyMutexTable] 写死；本测试枚举全部 10 个无序状态对，逐对钉死结论，
 * 并在状态机激活路径上验证 DRUNK↔BOUND 互斥、BOUND↔DAZED 可并存。
 */
class BodyMutexTableTest {
    @Test
    fun `互斥表逐对符合契约且对称`() {
        val expectedExclusive: Set<Set<BodyState>> = setOf(
            setOf(BodyState.DRUNK, BodyState.BOUND),
        )
        BodyState.entries.forEach { a ->
            BodyState.entries.forEach { b ->
                val actual = BodyMutexTable.areExclusive(a, b)
                val expected = a != b && setOf(a, b) in expectedExclusive
                assertEquals(expected, actual, "互斥结论不符：$a vs $b")
                assertEquals(actual, BodyMutexTable.areExclusive(b, a), "互斥表不对称：$a vs $b")
            }
        }
    }

    @Test
    fun `契约点名的互斥与并存对`() {
        assertTrue(BodyMutexTable.areExclusive(BodyState.DRUNK, BodyState.BOUND))
        assertTrue(BodyMutexTable.areExclusive(BodyState.BOUND, BodyState.DRUNK))
        assertFalse(BodyMutexTable.areExclusive(BodyState.BOUND, BodyState.DAZED))
        assertFalse(BodyMutexTable.areExclusive(BodyState.DAZED, BodyState.BOUND))
        assertFalse(BodyMutexTable.areExclusive(BodyState.DRUNK, BodyState.DRUNK))
    }

    @Test
    fun `conflictWith 返回首个冲突状态或 null`() {
        val active = setOf(BodyState.DRUNK, BodyState.DAZED)
        // conflictWith 返回「已激活集合中」与入参互斥的那个状态，即 DRUNK（不是入参 BOUND）。
        assertEquals(BodyState.DRUNK, BodyMutexTable.conflictWith(BodyState.BOUND, active))
        assertEquals(null, BodyMutexTable.conflictWith(BodyState.FATIGUE, active))
        assertEquals(null, BodyMutexTable.conflictWith(BodyState.BOUND, setOf(BodyState.DAZED)))
    }

    @Test
    fun `validateConsistency 对互斥存档 fail-closed 对并存放行`() {
        assertFailsWith<IllegalStateException> {
            BodyMutexTable.validateConsistency(listOf(BodyState.DRUNK, BodyState.BOUND))
        }
        BodyMutexTable.validateConsistency(listOf(BodyState.BOUND, BodyState.DAZED))
        BodyMutexTable.validateConsistency(listOf(BodyState.DRUNK, BodyState.FATIGUE, BodyState.DAZED))
    }

    @Test
    fun `状态机激活路径强制 DRUNK 与 BOUND 互斥`() {
        val machine = BodyStateMachine()
        machine.activate(BodyState.DRUNK, STRENGTH_HALF)
        assertFailsWith<IllegalStateException> {
            machine.activate(BodyState.BOUND, STRENGTH_HALF)
        }

        val reverse = BodyStateMachine()
        reverse.activate(BodyState.BOUND, STRENGTH_HALF)
        assertFailsWith<IllegalStateException> {
            reverse.activate(BodyState.DRUNK, STRENGTH_HALF)
        }
    }

    @Test
    fun `BOUND 与 DAZED 可并存且 DRUNK 与其余状态可并存`() {
        val machine = BodyStateMachine()
        machine.activate(BodyState.BOUND, STRENGTH_HALF)
        machine.activate(BodyState.DAZED, STRENGTH_HALF)
        assertTrue(machine.isActive(BodyState.BOUND))
        assertTrue(machine.isActive(BodyState.DAZED))

        val drunk = BodyStateMachine()
        drunk.activate(BodyState.DRUNK, STRENGTH_HALF)
        drunk.activate(BodyState.FATIGUE, STRENGTH_HALF)
        drunk.activate(BodyState.DAZED, STRENGTH_HALF)
        assertTrue(drunk.isActive(BodyState.FATIGUE))
        assertTrue(drunk.isActive(BodyState.DAZED))
    }

    @Test
    fun `衣物暴露与身体状态可并存`() {
        val machine = BodyStateMachine()
        machine.activate(BodyState.DRUNK, STRENGTH_HALF)
        machine.clothing.setLayer(ClothingLayer.TOP, true)
        assertTrue(machine.isActive(BodyState.DRUNK))
        assertTrue(machine.isActive(BodyState.EXPOSED_CLOTH))
    }

    private companion object {
        const val STRENGTH_HALF = 50
    }
}
