package com.eratw.port.core.world.balance

import java.math.BigDecimal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * 曲线校验测试（G6 balance 判据①validate 拒负值 / 非单调）。
 */
class BalanceCurveTableValidationTest {

    private fun curve(
        stat: String = "ABL",
        cap: Long = 99L,
        growth: String = "1.0",
        inflection: Long = 40L,
        points: List<Pair<Int, Long>> = listOf(1 to 100L, 2 to 250L),
    ): StatCurve = StatCurve(
        stat = stat,
        cap = cap,
        growth = BigDecimal(growth),
        inflection = inflection,
        points = points.map { (level, threshold) -> CurvePoint(level, threshold) },
    )

    private fun table(vararg curves: StatCurve): BalanceCurveTable =
        BalanceCurveTable(curves.associateBy { it.stat })

    @Test
    fun 合法表零违例() {
        val violations = table(curve()).validate()
        assertTrue(violations.isEmpty(), "合法表不应有违例：$violations")
        table(curve()).requireValid()
    }

    @Test
    fun 空表判违例() {
        val violations = BalanceCurveTable(emptyMap()).validate()
        assertEquals(1, violations.size)
        assertEquals(null, violations.single().stat)
        assertFailsWith<IllegalArgumentException> { BalanceCurveTable(emptyMap()).requireValid() }
    }

    @Test
    fun 负cap拒绝() {
        val violations = table(curve(cap = -1L)).validate()
        assertTrue(violations.any { it.stat == "ABL" && it.message.contains("cap") })
    }

    @Test
    fun 零cap拒绝() {
        assertTrue(table(curve(cap = 0L)).validate().any { it.message.contains("cap 必须为正") })
    }

    @Test
    fun 非正growth拒绝() {
        val negative = table(curve(growth = "-0.5")).validate()
        assertTrue(negative.any { it.message.contains("growth") })
        val zero = table(curve(growth = "0")).validate()
        assertTrue(zero.any { it.message.contains("growth") })
    }

    @Test
    fun 负inflection拒绝() {
        val violations = table(curve(inflection = -1L)).validate()
        assertTrue(violations.any { it.message.contains("inflection 不得为负") })
    }

    @Test
    fun inflection超过cap拒绝() {
        val violations = table(curve(cap = 10L, inflection = 20L)).validate()
        assertTrue(violations.any { it.message.contains("inflection 不得大于 cap") })
    }

    @Test
    fun 负threshold拒绝() {
        val violations = table(curve(points = listOf(1 to -5L))).validate()
        assertTrue(violations.any { it.message.contains("threshold 不得为负") })
    }

    @Test
    fun threshold非单调递减拒绝() {
        val violations = table(curve(points = listOf(1 to 250L, 2 to 100L))).validate()
        assertTrue(violations.any { it.message.contains("非单调不减") })
    }

    @Test
    fun level重复拒绝() {
        val violations = table(curve(points = listOf(1 to 100L, 1 to 200L))).validate()
        assertTrue(violations.any { it.message.contains("level 重复") })
    }

    @Test
    fun level小于1拒绝() {
        val violations = table(curve(points = listOf(0 to 100L))).validate()
        assertTrue(violations.any { it.message.contains("level 必须 ≥ 1") })
    }

    @Test
    fun 多素质独立校验且带stat名() {
        val violations = table(
            curve(stat = "ABL"),
            curve(stat = "EXP", cap = -1L, growth = "1.1"),
        ).validate()
        assertEquals(1, violations.size)
        assertEquals("EXP", violations.single().stat)
    }

    @Test
    fun requireValid聚合全部违例文案() {
        // cap=10 为正但 inflection=999 越界，且 threshold=-1 为负
        val error = assertFailsWith<IllegalArgumentException> {
            table(curve(cap = 10L, inflection = 999L, points = listOf(1 to -1L))).requireValid()
        }
        val message = error.message!!
        assertTrue(message.contains("ABL"))
        assertTrue(message.contains("cap"))
        assertTrue(message.contains("inflection"))
        assertTrue(message.contains("threshold"))
    }
}
