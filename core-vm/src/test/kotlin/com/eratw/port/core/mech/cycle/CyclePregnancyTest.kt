package com.eratw.port.core.mech.cycle

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 判据④：妊娠日每日 +1、里程碑只抛一次/日、到日 isDue；附带 clearPregnancy 复位。
 */
class CyclePregnancyTest {

    @Test
    fun `milestones emit once per crossed day and due at pregnancy length`() {
        val (mechanic, ctx) = pregnantMechanic()

        for (day in TICK_START..DUE_DAY) {
            mechanic.onDayTick(ctx, day)
        }

        assertEquals(CycleConfig().pregnancy.milestoneDays, ctx.milestoneArgs())
        assertEquals(MILESTONE_COUNT, ctx.milestoneArgs().size)
        assertEquals(PREGNANCY_LENGTH, mechanic.pregnancyDay(CHARA))
        assertTrue(mechanic.isDue(CHARA, DUE_DAY))
    }

    @Test
    fun `same day repeated tick does not duplicate milestone or advance`() {
        val (mechanic, ctx) = pregnantMechanic()

        for (day in TICK_START..FIRST_MILESTONE_GLOBAL_DAY) {
            mechanic.onDayTick(ctx, day)
        }
        assertEquals(ONE_MILESTONE, ctx.milestoneArgs().size)
        assertEquals(FIRST_MILESTONE, ctx.milestoneArgs().single())
        val pregnancyBefore = mechanic.pregnancyDay(CHARA)

        mechanic.onDayTick(ctx, FIRST_MILESTONE_GLOBAL_DAY)
        mechanic.onDayTick(ctx, FIRST_MILESTONE_GLOBAL_DAY)

        assertEquals(ONE_MILESTONE, ctx.milestoneArgs().size)
        assertEquals(pregnancyBefore, mechanic.pregnancyDay(CHARA))
    }

    @Test
    fun `not due before pregnancy length`() {
        val (mechanic, ctx) = pregnantMechanic()

        for (day in TICK_START..PREGNANCY_LENGTH) {
            mechanic.onDayTick(ctx, day)
        }

        assertEquals(PREGNANCY_LENGTH - ONE_DAY, mechanic.pregnancyDay(CHARA))
        assertFalse(mechanic.isDue(CHARA, PREGNANCY_LENGTH))
    }

    @Test
    fun `clear pregnancy resets day and suppresses later milestone emits`() {
        val (mechanic, ctx) = pregnantMechanic()
        for (day in TICK_START..FIRST_MILESTONE_GLOBAL_DAY) {
            mechanic.onDayTick(ctx, day)
        }
        assertTrue(mechanic.pregnancyDay(CHARA) >= ONE_DAY)

        mechanic.clearPregnancy(CHARA)

        assertEquals(CycleCharaState.NOT_PREGNANT, mechanic.pregnancyDay(CHARA))
        assertFalse(mechanic.isDue(CHARA, DUE_DAY))
        val emitsAfterClear = ctx.milestoneArgs().size

        mechanic.onDayTick(ctx, DUE_DAY)
        assertEquals(emitsAfterClear, ctx.milestoneArgs().size)
    }

    private fun pregnantMechanic(): Pair<CycleMechanic, FakeMechanicContext> {
        val rng = FakeMechanicRng(fixedDouble = ALWAYS_BELOW_RATE)
        val ctx = FakeMechanicContext(rng = rng)
        val mechanic = CycleMechanic()
        mechanic.onSessionStart(ctx)
        mechanic.setAdult(CHARA, true)
        mechanic.phase(CHARA, ANCHOR_DAY)
        assertTrue(mechanic.conceive(CHARA, ANCHOR_DAY))
        return mechanic to ctx
    }

    private companion object {
        const val CHARA = 5
        const val ANCHOR_DAY = 1
        const val ONE_DAY = 1
        const val TICK_START = 2
        const val PREGNANCY_LENGTH = CycleConfig.DEFAULT_PREGNANCY_LENGTH
        const val DUE_DAY = PREGNANCY_LENGTH + ONE_DAY
        const val FIRST_MILESTONE = 30
        const val FIRST_MILESTONE_GLOBAL_DAY = FIRST_MILESTONE + ANCHOR_DAY
        const val MILESTONE_COUNT = 9
        const val ONE_MILESTONE = 1
        const val ALWAYS_BELOW_RATE = 0.0
    }
}
