package com.eratw.port.core.mech.cycle

import com.eratw.port.core.mech.MechanicContext
import com.eratw.port.core.mech.MechanicRng

/** 测试用事件记录（[FakeMechanicContext.emit] 的一条落账）。 */
data class FakeEmission(val eventId: String, val chara: Int, val arg: Int)

/**
 * 测试用确定性机制 RNG（M2 cycle）。
 *
 * 两条用法：
 * - 传 [fixedDouble]：每次 [nextDouble] 恒定返回该值，用于把受孕概率钉成成功 / 失败；
 * - 不传：跑固定种子 LCG，同 seed 两次实例逐次同值，用于判据②复现。
 *
 * 同时记录调用次数，供判据⑤断言「未成年前置时 RNG 调用计数为 0」。
 */
class FakeMechanicRng(
    seed: Long = DEFAULT_SEED,
    private val fixedDouble: Double? = null,
) : MechanicRng {
    private var state: Long = seed

    var doubleCalls: Int = 0
        private set

    var intCalls: Int = 0
        private set

    override fun nextInt(bound: Int): Int {
        intCalls += ONE_CALL
        state = lcg(state)
        return (state % bound).toInt()
    }

    override fun nextDouble(): Double {
        doubleCalls += ONE_CALL
        if (fixedDouble != null) return fixedDouble
        state = lcg(state)
        return (state ushr SHIFT_BITS).toDouble() / DOUBLE_DENOMINATOR
    }

    private fun lcg(value: Long): Long = value * MULTIPLIER + INCREMENT

    companion object {
        const val DEFAULT_SEED = 123456789L
        private const val ONE_CALL = 1
        private const val SHIFT_BITS = 11
        private const val DOUBLE_DENOMINATOR = 9007199254740992.0 // 2^53
        private const val MULTIPLIER = 6364136223846793005L
        private const val INCREMENT = 1442695040888963407L
    }
}

/**
 * 测试用机制上下文：记录 [emit] 事件，提供内存整数 KV 与注入 RNG。
 * 周期机制本身不读 writeInt/readInt（状态走存档段），这里仅满足 SPI 面。
 */
class FakeMechanicContext(
    override var day: Int = 0,
    override var turn: Long = 0L,
    override val rng: MechanicRng = FakeMechanicRng(),
) : MechanicContext {
    val emissions: MutableList<FakeEmission> = mutableListOf()
    private val ints: MutableMap<String, Int> = mutableMapOf()

    override fun readInt(chara: Int, key: String): Int = ints[keyOf(chara, key)] ?: ZERO_VALUE

    override fun writeInt(chara: Int, key: String, value: Int) {
        ints[keyOf(chara, key)] = value
    }

    override fun emit(eventId: String, chara: Int, arg: Int) {
        emissions.add(FakeEmission(eventId, chara, arg))
    }

    /** 仅取周期里程碑事件的 arg（妊娠日），按抛出顺序。 */
    fun milestoneArgs(): List<Int> =
        emissions.filter { it.eventId == CycleMechanic.EVENT_MILESTONE }.map { it.arg }

    private fun keyOf(chara: Int, key: String): String = "$chara:$key"

    companion object {
        private const val ZERO_VALUE = 0
    }
}
