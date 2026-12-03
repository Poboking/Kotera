package com.eratw.port.core.mech.check

import com.eratw.port.core.mech.MechanicRng

/**
 * 测试用确定性 LCG 随机流（M7 check）。
 *
 * 生产代码的 [MechanicRng] 由宿主注入；测试侧手写线性同余发生器，不使用 `kotlin.random`，
 * 同 seed 两次构造逐次同值，用于频率拟合与可复现性断言。
 */
class DeterministicMechanicRng(seed: Long) : MechanicRng {
    private var state: Long = seed

    override fun nextInt(bound: Int): Int {
        // 对齐 MechanicRng 契约：bound <= 0 返回 0（不抛，便于公式防御）。
        if (bound <= 0) return 0
        advance()
        return floorMod(state, bound)
    }

    override fun nextDouble(): Double {
        advance()
        return (state ushr HIGH_SHIFT).toDouble() / DOUBLE_SCALE
    }

    private fun advance() {
        state = state * MULTIPLIER + INCREMENT
    }

    private fun floorMod(value: Long, bound: Int): Int {
        val remainder = value % bound
        return if (remainder < 0) (remainder + bound).toInt() else remainder.toInt()
    }

    private companion object {
        const val MULTIPLIER = 6364136223846793005L
        const val INCREMENT = 1442695040888963407L
        const val HIGH_SHIFT = 11
        const val DOUBLE_SCALE = 1L shl 53
    }
}

/** 固定掷点序列的测试 RNG：按调用顺序循环返回给定值，用于精确钉死结果映射。 */
class FixedMechanicRng(private val values: List<Double>) : MechanicRng {
    private var index: Int = 0

    override fun nextInt(bound: Int): Int = 0

    override fun nextDouble(): Double {
        val value = values[index % values.size]
        index++
        return value
    }
}
