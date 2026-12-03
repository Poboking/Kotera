package com.eratw.port.core.world.danmaku

/**
 * 双打战斗专用确定性随机流（SplitMix64）。
 *
 * 纯 JVM 实现，不依赖 `kotlin.random`，也不消耗游戏主 RNG：同一种子的两场战斗必须逐回合同结果。
 * 状态只挂在实例上，禁止静态可变全局。
 */
internal class DanmakuRng(seed: Long) {
    private var state: Long = seed

    /** 返回 `[0, bound)` 的整数；`bound <= 0` 时返回 0（不抛，便于公式防御）。 */
    fun nextInt(bound: Int): Int {
        if (bound <= 0) return 0
        return (nextLong().toULong() % bound.toULong()).toInt()
    }

    /** 返回 `[0.0, 1.0)` 的双精度随机数。 */
    fun nextDouble(): Double = (nextLong().toULong() shr DOUBLE_SHIFT).toDouble() / DOUBLE_SCALE

    private fun nextLong(): Long {
        var z = state + GOLDEN
        state = z
        z = (z xor (z ushr MIX_SHIFT_1)) * MUL1
        z = (z xor (z ushr MIX_SHIFT_2)) * MUL2
        return z xor (z ushr MIX_SHIFT_3)
    }

    private companion object {
        // SplitMix64 常量按 64 位补码写成有符号 Long：Kotlin 不接受超出 Long.MAX_VALUE 的 `L` 字面量，
        // 这里用等价负值（比特位与 0x9E37…/0xBF58…/0x94D0… 完全一致），保证与标准算法逐位相同。
        const val GOLDEN = -0x61C8864680B583EBL
        const val MUL1 = -0x40A7B892E31B1A47L
        const val MUL2 = -0x6B2FB644ECCEBE15L
        const val DOUBLE_SHIFT = 11
        const val DOUBLE_SCALE = 9007199254740992.0
        const val MIX_SHIFT_1 = 30
        const val MIX_SHIFT_2 = 27
        const val MIX_SHIFT_3 = 31
    }
}
