package com.eratw.port.core.mech.cycle

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 判据②同 seed 同序列逐次同；判据⑤成年前置零可达；受孕概率表 = 相位 × 生育力系数。
 */
class CycleConceiveTest {

    @Test
    fun `before adult conceive always false and rng never called`() {
        val rng = FakeMechanicRng()
        val ctx = FakeMechanicContext(rng = rng)
        val mechanic = CycleMechanic()
        mechanic.onSessionStart(ctx)

        for (day in ONE_DAY..MINOR_DAYS) {
            assertFalse(mechanic.conceive(CHARA, day), "未成年第 $day 天不应受孕")
        }
        assertEquals(ZERO_COUNT, rng.doubleCalls, "未成年前置不得调用机制 RNG")
        assertEquals(CycleCharaState.NOT_PREGNANT, mechanic.pregnancyDay(CHARA))
        assertEquals(ZERO_COUNT, mechanic.conceptionCount(CHARA))
    }

    @Test
    fun `after adult conceive uses rng and records success`() {
        val rng = FakeMechanicRng(fixedDouble = ALWAYS_BELOW_RATE)
        val ctx = FakeMechanicContext(rng = rng)
        val mechanic = CycleMechanic()
        mechanic.onSessionStart(ctx)
        mechanic.setAdult(CHARA, true)
        mechanic.phase(CHARA, ANCHOR_DAY)

        assertTrue(mechanic.conceive(CHARA, OVULATION_DAY))
        assertEquals(ONE_CALL, rng.doubleCalls)
        assertEquals(ONE_CALL, mechanic.conceptionCount(CHARA))
        assertEquals(CycleCharaState.PREGNANCY_START_DAY, mechanic.pregnancyDay(CHARA))
    }

    @Test
    fun `probability follows phase base rate times fertility coefficient`() {
        // SAFE 基础率 0.02。
        assertTrue(conceiveAt(day = SAFE_DAY, rolled = SAFE_BELOW))
        assertFalse(conceiveAt(day = SAFE_DAY, rolled = SAFE_ABOVE))
        // RISKY 基础率 0.12（第 11 天，非排卵日）。
        assertTrue(conceiveAt(day = RISKY_DAY, rolled = RISKY_BELOW))
        assertFalse(conceiveAt(day = RISKY_DAY, rolled = RISKY_ABOVE))
        // OVULATION 基础率 0.30。
        assertTrue(conceiveAt(day = OVULATION_DAY, rolled = OVULATION_BELOW))
        assertFalse(conceiveAt(day = OVULATION_DAY, rolled = OVULATION_ABOVE))
    }

    @Test
    fun `fertility coefficient scales and clamps effective rate`() {
        // 系数 2.0：SAFE 0.02*2 = 0.04。
        val scaled = CycleConfig(fertilityCoefficient = COEFF_TWO)
        assertTrue(conceiveAt(config = scaled, day = SAFE_DAY, rolled = SAFE_SCALED_BELOW))
        assertFalse(conceiveAt(config = scaled, day = SAFE_DAY, rolled = SAFE_SCALED_ABOVE))
        // 系数极大时钳到 1.0：0.99 仍成功。
        val clamped = CycleConfig(fertilityCoefficient = COEFF_HUGE)
        assertTrue(conceiveAt(config = clamped, day = SAFE_DAY, rolled = CLAMP_ROLLED))
    }

    @Test
    fun `same seed produces identical phase and conception sequence`() {
        val first = runScript(SEED)
        val second = runScript(SEED)
        assertEquals(first.phases, second.phases)
        assertEquals(first.conceptions, second.conceptions)
    }

    @Test
    fun `conceive without session context fails closed`() {
        val mechanic = CycleMechanic()
        mechanic.setAdult(CHARA, true)
        assertFalse(mechanic.conceive(CHARA, OVULATION_DAY))
        assertEquals(ZERO_COUNT, mechanic.conceptionCount(CHARA))
    }

    private fun conceiveAt(
        config: CycleConfig = CycleConfig(),
        day: Int,
        rolled: Double,
    ): Boolean {
        val rng = FakeMechanicRng(fixedDouble = rolled)
        val ctx = FakeMechanicContext(rng = rng)
        val mechanic = CycleMechanic(config)
        mechanic.onSessionStart(ctx)
        mechanic.setAdult(CHARA, true)
        mechanic.phase(CHARA, ANCHOR_DAY)
        return mechanic.conceive(CHARA, day)
    }

    private fun runScript(seed: Long): ScriptResult {
        val rng = FakeMechanicRng(seed = seed)
        val ctx = FakeMechanicContext(rng = rng)
        val mechanic = CycleMechanic()
        mechanic.onSessionStart(ctx)
        mechanic.setAdult(CHARA, true)
        val phases = mutableListOf<CyclePhase>()
        val conceptions = mutableListOf<Boolean>()
        for (day in ONE_DAY..SCRIPT_DAYS) {
            phases.add(mechanic.phase(CHARA, day))
            conceptions.add(mechanic.conceive(CHARA, day))
        }
        return ScriptResult(phases, conceptions)
    }

    private data class ScriptResult(val phases: List<CyclePhase>, val conceptions: List<Boolean>)

    private companion object {
        const val CHARA = 3
        const val ANCHOR_DAY = 1
        const val MINOR_DAYS = 30
        const val SCRIPT_DAYS = 60
        const val SEED = 42L

        const val SAFE_DAY = 1
        const val RISKY_DAY = 11
        const val OVULATION_DAY = 14

        const val SAFE_BELOW = 0.01
        const val SAFE_ABOVE = 0.05
        const val RISKY_BELOW = 0.10
        const val RISKY_ABOVE = 0.15
        const val OVULATION_BELOW = 0.25
        const val OVULATION_ABOVE = 0.35

        const val COEFF_TWO = 2.0
        const val SAFE_SCALED_BELOW = 0.03
        const val SAFE_SCALED_ABOVE = 0.05
        const val COEFF_HUGE = 100.0
        const val CLAMP_ROLLED = 0.99

        const val ALWAYS_BELOW_RATE = 0.0
        const val ZERO_COUNT = 0
        const val ONE_CALL = 1
        const val ONE_DAY = 1
    }
}
