package com.eratw.port.core.mech.check

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * M7 判据③：同 seed 可复现（契约 §3-M7）。
 * 两个同 seed 的确定性 RNG 驱动的检定器，在相同调用序列下必须逐次同结果。
 */
class CheckSeedReproducibilityTest {
    @Test
    fun `同 seed 同调用序列逐次同结果`() {
        val first = CheckResolver(DeterministicMechanicRng(SEED))
        val second = CheckResolver(DeterministicMechanicRng(SEED))

        val firstSequence = (0 until CALL_COUNT).map { index ->
            first.resolve(
                attacker = index % ATK_MOD,
                defender = index % DEF_MOD,
                kind = KIND,
                modifiers = listOf(modifierFor(index)),
            )
        }
        val secondSequence = (0 until CALL_COUNT).map { index ->
            second.resolve(
                attacker = index % ATK_MOD,
                defender = index % DEF_MOD,
                kind = KIND,
                modifiers = listOf(modifierFor(index)),
            )
        }
        assertEquals(firstSequence, secondSequence)
    }

    @Test
    fun `同 seed 单次检定一致`() {
        val first = CheckResolver(DeterministicMechanicRng(SEED))
        val second = CheckResolver(DeterministicMechanicRng(SEED))
        assertEquals(
            first.resolve(ATK, DEF, KIND),
            second.resolve(ATK, DEF, KIND),
        )
    }

    private fun modifierFor(index: Int): Double =
        (index % MOD_VARIANTS - MOD_CENTER) * MOD_STEP

    private companion object {
        const val KIND = "test.seed"
        const val SEED = 12345L
        const val CALL_COUNT = 200
        const val ATK_MOD = 50
        const val DEF_MOD = 30
        const val ATK = 12
        const val DEF = 7
        const val MOD_VARIANTS = 5
        const val MOD_CENTER = 2
        const val MOD_STEP = 0.01
    }
}
