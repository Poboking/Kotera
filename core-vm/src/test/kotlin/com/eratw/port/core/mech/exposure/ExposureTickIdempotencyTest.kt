package com.eratw.port.core.mech.exposure

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 判据④：同一 tick 重复调用幂等。
 * 去重键优先显式 tickId，否则用 MechanicContext.turn（同回合同 actor 同 intensity）。
 */
class ExposureTickIdempotencyTest {

    @Test
    fun `同一tickId重复调用幂等_不重复累计不重复emit`() {
        val ctx = RecordingContext()
        val m = newMechanic(
            config = ExposureConfig(privacyScores = mapOf(PLACE to SCORE_FULL)),
            ctx = ctx,
        )
        m.beginScene(PLACE, listOf(ACTOR), listOf(WITNESS_A))

        val first = m.tick(ACTOR, INTENSITY, TICK_ID)
        val repeated = m.tick(ACTOR, INTENSITY, TICK_ID)
        assertEquals(first, repeated)
        assertEquals(FIRST_TICK_FLOOR, m.exposureOf(ACTOR))
        assertEquals(ZERO_INT, ctx.emits.size)

        // 第二个 tick 越阈 catch；重复同一 tickId 不二次 emit。
        m.tick(ACTOR, INTENSITY, TICK_ID_2)
        assertEquals(CATCH_RETAINED, m.exposureOf(ACTOR))
        assertEquals(ONE_INT, ctx.emits.size)
        val afterRepeat = m.tick(ACTOR, INTENSITY, TICK_ID_2)
        assertEquals(CATCH_RETAINED, afterRepeat)
        assertEquals(ONE_INT, ctx.emits.size)
    }

    @Test
    fun `无tickId时按ctx_turn去重_同回合重复tick幂等`() {
        val ctx = RecordingContext()
        val m = newMechanic(ctx = ctx)
        m.beginScene(PLACE, listOf(ACTOR), emptyList())

        ctx.turn = TURN_SEVEN
        val first = m.tick(ACTOR, INTENSITY)
        val repeated = m.tick(ACTOR, INTENSITY)
        assertEquals(first, repeated)
        assertEquals(FIRST_TICK_FLOOR, m.exposureOf(ACTOR))

        ctx.turn = TURN_EIGHT
        val nextTurn = m.tick(ACTOR, INTENSITY)
        assertEquals(SECOND_TICK_GROWTH_DEFAULT, nextTurn)
    }
}
