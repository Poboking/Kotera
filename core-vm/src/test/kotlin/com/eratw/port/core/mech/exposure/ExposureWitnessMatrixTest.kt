package com.eratw.port.core.mech.exposure

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 判据①：目击者组合矩阵（0 / 1 / 2 / 多人）+ 清醒谓词实时性。
 * 目击者 = 同场候选中「清醒且非参与者」，清醒判定走注入谓词。
 */
class ExposureWitnessMatrixTest {

    @Test
    fun `零候选_名单为空且catch载荷目击者数为零`() {
        val ctx = RecordingContext()
        val m = newMechanic(
            config = ExposureConfig(
                privacyScores = mapOf(PLACE_HIGH to SCORE_FULL),
                catchThreshold = CATCH_THRESHOLD,
            ),
            ctx = ctx,
        )
        m.beginScene(PLACE_HIGH, listOf(ACTOR), emptyList())
        assertEquals(emptyList<Int>(), m.resolveWitnesses())

        m.tick(ACTOR, INTENSITY, TICK_ID)
        m.tick(ACTOR, INTENSITY, TICK_ID_2)

        assertTrue(m.caught())
        val record = m.lastCaughtRecord()!!
        assertEquals(emptyList<Int>(), record.witnesses)
        assertEquals(ONE_INT, ctx.emits.size)
        assertEquals(ExposureMechanic.EVENT_CAUGHT, ctx.emits[ZERO_INT].eventId)
        assertEquals(ACTOR, ctx.emits[ZERO_INT].chara)
        assertEquals(ZERO_INT, ctx.emits[ZERO_INT].arg)
    }

    @Test
    fun `一名清醒旁观者_名单为该角色`() {
        val m = newMechanic()
        m.beginScene(PLACE, listOf(ACTOR), listOf(WITNESS_A))
        assertEquals(listOf(WITNESS_A), m.resolveWitnesses())
    }

    @Test
    fun `两名清醒旁观者_按下标升序`() {
        val m = newMechanic()
        m.beginScene(PLACE, listOf(ACTOR), listOf(WITNESS_B, WITNESS_A))
        assertEquals(listOf(WITNESS_A, WITNESS_B), m.resolveWitnesses())
    }

    @Test
    fun `多人_过滤睡眠者与参与者`() {
        val awake = setOf(WITNESS_A, WITNESS_B, WITNESS_E)
        val m = newMechanic(awake = { it in awake })
        // WITNESS_B 同时是参与者，即使清醒也必须排除；WITNESS_C/D 睡眠；WITNESS_A/E 有效。
        m.beginScene(
            PLACE,
            participants = listOf(ACTOR, WITNESS_B),
            witnesses = listOf(WITNESS_A, WITNESS_B, WITNESS_C, WITNESS_D, WITNESS_E),
        )
        assertEquals(listOf(WITNESS_A, WITNESS_E), m.resolveWitnesses())
    }

    @Test
    fun `清醒谓词实时生效_场景中入睡即时剔除`() {
        val awake = mutableSetOf(WITNESS_A, WITNESS_B, WITNESS_C)
        val m = newMechanic(awake = { it in awake })
        m.beginScene(PLACE, listOf(ACTOR), listOf(WITNESS_A, WITNESS_B, WITNESS_C))
        assertEquals(listOf(WITNESS_A, WITNESS_B, WITNESS_C), m.resolveWitnesses())

        awake.remove(WITNESS_B)
        assertEquals(listOf(WITNESS_A, WITNESS_C), m.resolveWitnesses())
    }
}
