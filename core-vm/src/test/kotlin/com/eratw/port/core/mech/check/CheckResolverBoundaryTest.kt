package com.eratw.port.core.mech.check

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * M7 判据①：保底/封顶边界（契约 §3-M7）。
 * 公式 p = clamp(base + (atk-def)/K + mod, 0.05, 0.95)，并钉死掷点到三态的映射。
 */
class CheckResolverBoundaryTest {
    @Test
    fun `属性差把成功率压到保底零点零五`() {
        val resolver = CheckResolver(FixedMechanicRng(emptyList()))
        val p = resolver.probability(attacker = ZERO_ATK, defender = HUGE_DEF, kind = KIND)
        assertEquals(CheckConfig.DEFAULT_FLOOR, p)
    }

    @Test
    fun `属性差把成功率顶到封顶零点九五`() {
        val resolver = CheckResolver(FixedMechanicRng(emptyList()))
        val p = resolver.probability(attacker = HUGE_ATK, defender = ZERO_DEF, kind = KIND)
        assertEquals(CheckConfig.DEFAULT_CEIL, p)
    }

    @Test
    fun `修正值把成功率压到保底与顶到封顶`() {
        val resolver = CheckResolver(FixedMechanicRng(emptyList()))
        val floorP = resolver.probability(
            attacker = ZERO_ATK,
            defender = ZERO_DEF,
            kind = KIND,
            modifiers = listOf(NEGATIVE_MOD),
        )
        assertEquals(CheckConfig.DEFAULT_FLOOR, floorP)

        val ceilP = resolver.probability(
            attacker = ZERO_ATK,
            defender = ZERO_DEF,
            kind = KIND,
            modifiers = listOf(POSITIVE_MOD),
        )
        assertEquals(CheckConfig.DEFAULT_CEIL, ceilP)
    }

    @Test
    fun `自定义 K 与保底封顶生效`() {
        val config = CheckConfig(k = CUSTOM_K, floor = CUSTOM_FLOOR, ceil = CUSTOM_CEIL)
        val resolver = CheckResolver(FixedMechanicRng(emptyList()), config)
        assertEquals(CUSTOM_CEIL, resolver.probability(HUGE_ATK, ZERO_DEF, KIND))
        assertEquals(CUSTOM_FLOOR, resolver.probability(ZERO_ATK, HUGE_DEF, KIND))
    }

    @Test
    fun `掷点到 SUCCESS FAIL CRITICAL 的映射`() {
        // p = 0.5 + (10-0)/10 = 0.6
        val resolver = CheckResolver(
            FixedMechanicRng(
                listOf(ROLL_ZERO, ROLL_CRIT_EDGE, ROLL_CRIT_BOUNDARY, ROLL_SUCCESS, ROLL_FAIL_EDGE, ROLL_HIGH),
            ),
        )
        val params = CheckParams(attacker = TEN_ATK, defender = ZERO_DEF)
        assertEquals(CheckOutcome.CRITICAL, resolver.resolve(params.attacker, params.defender, KIND))
        assertEquals(CheckOutcome.CRITICAL, resolver.resolve(params.attacker, params.defender, KIND))
        assertEquals(CheckOutcome.SUCCESS, resolver.resolve(params.attacker, params.defender, KIND))
        assertEquals(CheckOutcome.SUCCESS, resolver.resolve(params.attacker, params.defender, KIND))
        assertEquals(CheckOutcome.FAIL, resolver.resolve(params.attacker, params.defender, KIND))
        assertEquals(CheckOutcome.FAIL, resolver.resolve(params.attacker, params.defender, KIND))
    }

    @Test
    fun `保底概率下临界掷点判 FAIL 而非 CRITICAL`() {
        // p 被压到 0.05；roll=0.05 不小于 p，判 FAIL
        val resolver = CheckResolver(FixedMechanicRng(listOf(ROLL_CRIT_BOUNDARY, ROLL_ZERO)))
        assertEquals(CheckOutcome.FAIL, resolver.resolve(ZERO_ATK, HUGE_DEF, KIND))
        assertEquals(CheckOutcome.CRITICAL, resolver.resolve(ZERO_ATK, HUGE_DEF, KIND))
    }

    private data class CheckParams(val attacker: Int, val defender: Int)

    private companion object {
        const val KIND = "test.boundary"
        const val ZERO_ATK = 0
        const val ZERO_DEF = 0
        const val HUGE_ATK = 1_000
        const val HUGE_DEF = 1_000
        const val TEN_ATK = 10
        const val NEGATIVE_MOD = -10.0
        const val POSITIVE_MOD = 10.0
        const val CUSTOM_K = 100.0
        const val CUSTOM_FLOOR = 0.10
        const val CUSTOM_CEIL = 0.90
        const val ROLL_ZERO = 0.0
        const val ROLL_CRIT_EDGE = 0.049
        const val ROLL_CRIT_BOUNDARY = 0.05
        const val ROLL_SUCCESS = 0.599
        const val ROLL_FAIL_EDGE = 0.6
        const val ROLL_HIGH = 0.999
    }
}
