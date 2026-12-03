package com.eratw.port.core.mech.exposure

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 暴露值公式与 caught 结算：
 * ΔE = clamp(noise + nowEx·25/(1+selfControl)·privacyFactor − stealth, min=5)；
 * 累计 ≥ 阈值 emit caught 并清零 50%（保留一半）。
 */
class ExposureFormulaTest {

    @Test
    fun `首tick_nowEx为零_触底minDelta等于5`() {
        val m = newMechanic(rng = FixedRng(ZERO))
        m.beginScene(PLACE, listOf(ACTOR), emptyList())
        val after = m.tick(ACTOR, INTENSITY, TICK_ID)
        assertEquals(FIRST_TICK_FLOOR, after)
        assertEquals(FIRST_TICK_FLOOR, m.exposureOf(ACTOR))
    }

    @Test
    fun `隐私因子与25系数_自控制分母_强度缩放_逐tick可复算`() {
        val config = ExposureConfig(
            privacyScores = mapOf(PLACE to SCORE_HIGH),
            catchThreshold = CATCH_THRESHOLD_HIGH,
        )

        // selfControl=0、intensity=1：tick2 growth = 5*25*0.8 = 100，累计 5+100 = 105。
        val m0 = newMechanic(config = config, rng = FixedRng(ZERO))
        m0.beginScene(PLACE, listOf(ACTOR), emptyList())
        m0.tick(ACTOR, INTENSITY, TICK_ID)
        assertEquals(SECOND_TICK_GROWTH, m0.tick(ACTOR, INTENSITY, TICK_ID_2))

        // selfControl=1：分母 2，growth=50，累计 55。
        val m1 = newMechanic(config = config, statsOf = { ActorStats(selfControl = ONE) }, rng = FixedRng(ZERO))
        m1.beginScene(PLACE, listOf(ACTOR), emptyList())
        m1.tick(ACTOR, INTENSITY, TICK_ID)
        assertEquals(SELF_CONTROL_TICK2, m1.tick(ACTOR, INTENSITY, TICK_ID_2))

        // intensity=0.5：增长项减半，累计 55。
        val m2 = newMechanic(config = config, rng = FixedRng(ZERO))
        m2.beginScene(PLACE, listOf(ACTOR), emptyList())
        m2.tick(ACTOR, INTENSITY, TICK_ID)
        assertEquals(HALF_INTENSITY_TICK2, m2.tick(ACTOR, HALF_INTENSITY, TICK_ID_2))
    }

    @Test
    fun `stealth扣减为负时仍触底minDelta`() {
        val m = newMechanic(statsOf = { ActorStats(stealth = STEALTH_HIGH) }, rng = FixedRng(ZERO))
        m.beginScene(PLACE, listOf(ACTOR), emptyList())
        assertEquals(FIRST_TICK_FLOOR, m.tick(ACTOR, INTENSITY, TICK_ID))
    }

    @Test
    fun `累计达阈值_发事件带目击者_暴露清零一半_可再次触发`() {
        val ctx = RecordingContext()
        val config = ExposureConfig(
            privacyScores = mapOf(PLACE to SCORE_FULL),
            catchThreshold = CATCH_THRESHOLD,
        )
        val m = newMechanic(config = config, ctx = ctx)
        m.beginScene(PLACE, listOf(ACTOR), listOf(WITNESS_A, WITNESS_B))

        m.tick(ACTOR, INTENSITY, TICK_ID) // 5
        val afterCatch = m.tick(ACTOR, INTENSITY, TICK_ID_2) // 130 -> 65

        assertTrue(m.caught())
        assertEquals(CATCH_RETAINED, afterCatch)
        assertEquals(CATCH_RETAINED, m.exposureOf(ACTOR))

        val record = m.lastCaughtRecord()!!
        assertEquals(ACTOR, record.chara)
        assertEquals(listOf(WITNESS_A, WITNESS_B), record.witnesses)
        assertEquals(CATCH_BEFORE, record.exposureBeforeCatch)
        assertEquals(CATCH_RETAINED, record.exposureAfterCatch)

        assertEquals(ONE_INT, ctx.emits.size)
        assertEquals(ExposureMechanic.EVENT_CAUGHT, ctx.emits[ZERO_INT].eventId)
        assertEquals(ACTOR, ctx.emits[ZERO_INT].chara)
        assertEquals(TWO_INT, ctx.emits[ZERO_INT].arg)

        // 第三次 tick 再次越阈：65 + 65*25 = 1690，再清零一半 = 845。
        val third = m.tick(ACTOR, INTENSITY, TICK_ID_3)
        assertEquals(SECOND_CATCH_RETAINED, third)
        assertEquals(TWO_INT, ctx.emits.size)
    }
}
