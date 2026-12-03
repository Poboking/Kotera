package com.eratw.port.core.mech.check

import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * M7 判据④：非法参数 fail-closed（契约 §3-M7）。
 * 负属性、空白 kind、非有限修正、非法配置（K/保底封顶/暴击阈值/基础概率）、
 * 越界 RNG 掷点一律抛异常，不静默钳制或吞掉。
 */
class CheckInvalidParamsTest {
    @Test
    fun `负攻防属性拒绝`() {
        val resolver = CheckResolver(DeterministicMechanicRng(SEED))
        assertFailsWith<IllegalArgumentException> { resolver.resolve(NEGATIVE_ATK, ZERO_DEF, KIND) }
        assertFailsWith<IllegalArgumentException> { resolver.resolve(ZERO_ATK, NEGATIVE_DEF, KIND) }
        assertFailsWith<IllegalArgumentException> { resolver.probability(NEGATIVE_ATK, ZERO_DEF, KIND) }
    }

    @Test
    fun `空白 kind 拒绝`() {
        val resolver = CheckResolver(DeterministicMechanicRng(SEED))
        assertFailsWith<IllegalArgumentException> { resolver.resolve(ZERO_ATK, ZERO_DEF, BLANK_KIND) }
    }

    @Test
    fun `非有限修正值拒绝`() {
        val resolver = CheckResolver(DeterministicMechanicRng(SEED))
        assertFailsWith<IllegalArgumentException> {
            resolver.resolve(ZERO_ATK, ZERO_DEF, KIND, listOf(Double.NaN))
        }
        assertFailsWith<IllegalArgumentException> {
            resolver.resolve(ZERO_ATK, ZERO_DEF, KIND, listOf(Double.POSITIVE_INFINITY))
        }
    }

    @Test
    fun `非法配置在构造期拒绝`() {
        assertFailsWith<IllegalArgumentException> { CheckConfig(k = CheckConfig.MIN_RATIO) }
        assertFailsWith<IllegalArgumentException> { CheckConfig(k = NEGATIVE_K) }
        assertFailsWith<IllegalArgumentException> { CheckConfig(defaultBase = NEGATIVE_RATIO) }
        assertFailsWith<IllegalArgumentException> { CheckConfig(defaultBase = OVER_ONE) }
        assertFailsWith<IllegalArgumentException> { CheckConfig(floor = HIGH_FLOOR, ceil = LOW_CEIL) }
        assertFailsWith<IllegalArgumentException> { CheckConfig(floor = NEGATIVE_RATIO) }
        assertFailsWith<IllegalArgumentException> { CheckConfig(ceil = OVER_ONE) }
        assertFailsWith<IllegalArgumentException> { CheckConfig(criticalThreshold = NEGATIVE_RATIO) }
        assertFailsWith<IllegalArgumentException> { CheckConfig(criticalThreshold = OVER_ONE) }
        assertFailsWith<IllegalArgumentException> {
            CheckConfig(baseByKind = mapOf(KIND to OVER_ONE))
        }
    }

    @Test
    fun `RNG 掷点越界拒绝`() {
        val tooHigh = CheckResolver(FixedMechanicRng(listOf(ONE_DOUBLE)))
        assertFailsWith<IllegalArgumentException> { tooHigh.resolve(ZERO_ATK, ZERO_DEF, KIND) }
        val tooLow = CheckResolver(FixedMechanicRng(listOf(NEGATIVE_DOUBLE)))
        assertFailsWith<IllegalArgumentException> { tooLow.resolve(ZERO_ATK, ZERO_DEF, KIND) }
    }

    private companion object {
        const val KIND = "test.invalid"
        const val BLANK_KIND = "   "
        const val SEED = 7L
        const val ZERO_ATK = 0
        const val ZERO_DEF = 0
        const val NEGATIVE_ATK = -1
        const val NEGATIVE_DEF = -1
        const val NEGATIVE_K = -1.0
        const val NEGATIVE_RATIO = -0.1
        const val OVER_ONE = 1.1
        const val HIGH_FLOOR = 0.20
        const val LOW_CEIL = 0.10
        const val ONE_DOUBLE = 1.0
        const val NEGATIVE_DOUBLE = -0.1
    }
}
