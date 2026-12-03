package com.eratw.port.core.mech.check

import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * M7 判据②：10k 次频率拟合 p±2%（契约 §3-M7）。
 * SUCCESS + CRITICAL 是成功的全集，其频率必须拟合公式概率；另钉暴击为成功子集且在 p=0.6 时确实出现。
 */
class CheckFrequencyTest {
    @Test
    fun `p=0_6 时万次成功频率落在 0_6 正负 2 个百分点`() {
        val resolver = CheckResolver(DeterministicMechanicRng(SEED_MID))
        val outcomes = runSamples(resolver, attacker = MID_ATK, defender = ZERO_DEF)
        val successRate = successUnionRate(outcomes)
        assertTrue(
            kotlin.math.abs(successRate - MID_P) <= TOLERANCE,
            "p=$MID_P 实测成功率=$successRate 超出 ±$TOLERANCE",
        )
        assertTrue(outcomes.count { it == CheckOutcome.CRITICAL } > ZERO_COUNT, "p=0.6 应出现暴击")
    }

    @Test
    fun `保底 p=0_05 时万次频率落在保底带内`() {
        val resolver = CheckResolver(DeterministicMechanicRng(SEED_FLOOR))
        val outcomes = runSamples(resolver, attacker = ZERO_ATK, defender = HUGE_DEF)
        val successRate = successUnionRate(outcomes)
        assertTrue(
            kotlin.math.abs(successRate - CheckConfig.DEFAULT_FLOOR) <= TOLERANCE,
            "保底 p=${CheckConfig.DEFAULT_FLOOR} 实测=$successRate 超出 ±$TOLERANCE",
        )
    }

    @Test
    fun `封顶 p=0_95 时万次频率落在封顶带内`() {
        val resolver = CheckResolver(DeterministicMechanicRng(SEED_CEIL))
        val outcomes = runSamples(resolver, attacker = HUGE_ATK, defender = ZERO_DEF)
        val successRate = successUnionRate(outcomes)
        assertTrue(
            kotlin.math.abs(successRate - CheckConfig.DEFAULT_CEIL) <= TOLERANCE,
            "封顶 p=${CheckConfig.DEFAULT_CEIL} 实测=$successRate 超出 ±$TOLERANCE",
        )
    }

    private fun runSamples(resolver: CheckResolver, attacker: Int, defender: Int): List<CheckOutcome> =
        (0 until SAMPLE_COUNT).map { resolver.resolve(attacker, defender, KIND) }

    private fun successUnionRate(outcomes: List<CheckOutcome>): Double {
        val successes = outcomes.count { it == CheckOutcome.SUCCESS || it == CheckOutcome.CRITICAL }
        return successes.toDouble() / outcomes.size
    }

    private companion object {
        const val KIND = "test.frequency"
        const val SAMPLE_COUNT = 10_000
        const val TOLERANCE = 0.02
        const val ZERO_COUNT = 0
        const val ZERO_ATK = 0
        const val ZERO_DEF = 0
        const val MID_ATK = 10
        const val HUGE_ATK = 1_000
        const val HUGE_DEF = 1_000
        const val MID_P = 0.6
        const val SEED_MID = 42L
        const val SEED_FLOOR = 43L
        const val SEED_CEIL = 44L
    }
}
