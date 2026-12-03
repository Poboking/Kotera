package com.eratw.port.core.lineage.growth

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * 判据③：8 原型靶心向量逐条断言期望 argmax；含并列时的确定性取舍。
 * 语义出处：`CONTRACT-HIMERA-W3` §2-L3.1（契约公式 `score = 0.4×maternal + 0.6×(100-distance)`，无 C# 锚）。
 */
class ArchetypeConvergenceTest {

    @Test
    fun 八个靶心向量各自收敛到自身() {
        for (archetype in GrowthArchetype.entries) {
            val match = ArchetypeConvergence.converge(archetype.target, MATERNAL_ZERO)
            assertEquals(archetype, match.archetype, "靶心 ${archetype.id} 应收敛到自身")
            assertEquals(DISTANCE_ZERO, match.distance, EPS, "靶心距离应为 0")
            // maternal=0、distance=0 ⇒ score = 0.6×100 = 60。
            assertEquals(SCORE_TARGET_MATERNAL_ZERO, match.score, EPS)
        }
    }

    @Test
    fun 母系权重按04系数计入分数() {
        for (archetype in GrowthArchetype.entries) {
            val match = ArchetypeConvergence.converge(archetype.target, MATERNAL_FULL)
            assertEquals(archetype, match.archetype)
            // maternal=100、distance=0 ⇒ 0.4×100 + 0.6×100 = 100。
            assertEquals(SCORE_TARGET_MATERNAL_FULL, match.score, EPS)
        }
        val half = ArchetypeConvergence.converge(GrowthArchetype.WARRIOR.target, MATERNAL_HALF)
        assertEquals(SCORE_TARGET_MATERNAL_HALF, half.score, EPS)
    }

    @Test
    fun 并列时按声明序取最靠前原型() {
        // P 到 WARRIOR(96,18,12) 与 MAGE(18,96,12) 的均方根距离完全相等（关于 body=mind 对称）。
        val tiePoint = GrowthVector(TIE_BODY_MIND, TIE_BODY_MIND, TIE_CHARM)
        val warriorDistance = ArchetypeConvergence.distance(tiePoint, GrowthArchetype.WARRIOR)
        val mageDistance = ArchetypeConvergence.distance(tiePoint, GrowthArchetype.MAGE)
        assertEquals(warriorDistance, mageDistance, EPS)

        // 其余六原型不得更近（保证并列的两者就是 argmax）。
        for (candidate in GrowthArchetype.entries) {
            val distance = ArchetypeConvergence.distance(tiePoint, candidate)
            assertTrue(distance >= warriorDistance - EPS, "原型 ${candidate.id} 不应比并列对更近")
        }

        val first = ArchetypeConvergence.converge(tiePoint, MATERNAL_ZERO)
        val second = ArchetypeConvergence.converge(tiePoint, MATERNAL_ZERO)
        // 声明序 WARRIOR 在 MAGE 之前 ⇒ 并列确定性取 WARRIOR；重复调用结果一致。
        assertEquals(GrowthArchetype.WARRIOR, first.archetype)
        assertEquals(GrowthArchetype.WARRIOR, second.archetype)
        assertEquals(first.score, second.score, EPS)
    }

    @Test
    fun 母系权重越界failClosed() {
        assertFailsWith<IllegalArgumentException> {
            ArchetypeConvergence.converge(GrowthArchetype.WARRIOR.target, MATERNAL_NEGATIVE)
        }
        assertFailsWith<IllegalArgumentException> {
            ArchetypeConvergence.converge(GrowthArchetype.WARRIOR.target, MATERNAL_OVER_MAX)
        }
    }

    private companion object {
        const val MATERNAL_ZERO: Int = 0
        const val MATERNAL_HALF: Int = 50
        const val MATERNAL_FULL: Int = 100
        const val MATERNAL_NEGATIVE: Int = -1
        const val MATERNAL_OVER_MAX: Int = 101
        const val TIE_BODY_MIND: Int = 57
        const val TIE_CHARM: Int = 12
        const val DISTANCE_ZERO: Double = 0.0
        const val SCORE_TARGET_MATERNAL_ZERO: Double = 60.0
        const val SCORE_TARGET_MATERNAL_HALF: Double = 80.0
        const val SCORE_TARGET_MATERNAL_FULL: Double = 100.0
        const val EPS: Double = 1e-9
    }
}
