package com.eratw.port.core.mech.initiative

import com.eratw.port.core.mech.MechanicContext
import com.eratw.port.core.mech.MechanicRng
import com.eratw.port.core.mech.MechanicTier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * M4 initiative 定向单测（CONTRACT-HIMERA-W2 §3-M4 判据①–⑤）。
 *
 * 判据映射：
 * ① [activeCapNeverExceeded]：活跃槽上限默认 2，反复 pick / release 全程不突破。
 * ② [refusalPenaltyCapsAt30PercentAndWeightStaysPositive]：拒绝三次后权重仍 > 0，且惩罚封顶 −30%。
 * ③ [cooldownBlocksRepeatSelectionUntilExpiry] / [onTurnTickAdvancesCooldown]：冷却期内不重复选。
 * ④ [weightedSamplingFitsWeightTableOver10k]：10k 次抽样频率与权重表拟合（容差 3 个百分点）。
 * ⑤ [noneTierReturnsNullAndNeverCallsFactories]：NONE 档恒 null / 空单例，回调与工厂调用数钉死为 0。
 */
class InitiativeMechanicTest {

    // ------------------------------------------------------------------ 判据①

    @Test
    fun activeCapNeverExceeded() {
        val chars = (0 until SIX).map { CharaRef(it) }
        val mechanic = buildMechanic(
            rng = SeededRng(SEED_CAP),
            config = InitiativeConfig(maxActive = CAP_TWO, cooldownTurns = ZERO_TURNS),
            sources = InitiativeSources(
                candidateSource = { chars },
                desireOf = { AXIS_HIGH },
            ),
        )

        // 槽位满前恰好两次成功，第三次 null；活跃数全程 <= 2。
        val first = mechanic.pick(DAY_ZERO)
        val second = mechanic.pick(DAY_ZERO)
        assertTrue(first != null && second != null)
        assertEquals(CAP_TWO, mechanic.activeCount)
        assertNull(mechanic.pick(DAY_ZERO))
        assertEquals(CAP_TWO, mechanic.activeCount)

        // 释放全部槽位后，每轮累计活跃不超过上限。
        mechanic.release(first)
        mechanic.release(second)
        assertEquals(ZERO_INT, mechanic.activeCount)

        repeat(CAP_CYCLES) {
            val picked = mutableListOf<CharaRef>()
            repeat(PICKS_PER_CYCLE) {
                val chosen = mechanic.pick(DAY_ZERO)
                if (chosen != null) {
                    picked.add(chosen)
                    assertTrue(mechanic.activeCount <= CAP_TWO, "活跃槽突破上限：${mechanic.activeCount}")
                }
            }
            assertEquals(CAP_TWO, picked.size, "maxActive=2 时每轮应恰好选中 2 个，实际 ${picked.size}")
            picked.forEach { mechanic.release(it) }
            assertEquals(ZERO_INT, mechanic.activeCount)
        }
    }

    // ------------------------------------------------------------------ 判据②

    @Test
    fun refusalPenaltyCapsAt30PercentAndWeightStaysPositive() {
        val a = CharaRef(CHAR_A)
        val mechanic = buildMechanic(
            sources = InitiativeSources(candidateSource = { listOf(a) }),
            config = InitiativeConfig(
                baseWeight = BASE_ONE,
                refusalPenaltyStep = STEP_TEN_PERCENT,
                refusalPenaltyCapRatio = CAP_THIRTY_PERCENT,
            ),
        )

        assertEquals(BASE_ONE, mechanic.weightOf(a, DAY_ZERO), EPS)

        repeat(REFUSALS_TO_CAP) { mechanic.onRefused(a) }
        val afterThree = mechanic.weightOf(a, DAY_ZERO)
        assertTrue(afterThree > ZERO_WEIGHT, "拒绝三次后权重必须仍 > 0（不结仇），实际 $afterThree")
        assertEquals(AFTER_THREE_REFUSALS, afterThree, EPS, "三次拒绝应累计 −30%")

        // 继续拒绝不再降权（封顶），且权重绝不为负。
        repeat(EXTRA_REFUSALS) { mechanic.onRefused(a) }
        assertEquals(AFTER_THREE_REFUSALS, mechanic.weightOf(a, DAY_ZERO), EPS)
        assertTrue(mechanic.weightOf(a, DAY_ZERO) >= ZERO_WEIGHT)

        // 惩罚按原始权重百分比折算：base=2.0 时三次后 = 1.4。
        val mechanic2 = buildMechanic(
            sources = InitiativeSources(candidateSource = { listOf(a) }),
            config = InitiativeConfig(baseWeight = BASE_TWO, refusalPenaltyStep = STEP_TEN_PERCENT),
        )
        repeat(REFUSALS_TO_CAP) { mechanic2.onRefused(a) }
        assertEquals(BASE_TWO_AFTER_CAP, mechanic2.weightOf(a, DAY_ZERO), EPS)
    }

    // ------------------------------------------------------------------ 判据③

    @Test
    fun cooldownBlocksRepeatSelectionUntilExpiry() {
        val a = CharaRef(CHAR_A)
        val b = CharaRef(CHAR_B)
        val mechanic = buildMechanic(
            rng = ScriptedRng(doubleArrayOf(ZERO_DOUBLE)),
            config = InitiativeConfig(maxActive = CAP_TEN, cooldownTurns = COOLDOWN_THREE),
            sources = InitiativeSources(candidateSource = { listOf(a, b) }),
        )

        val first = mechanic.pick(DAY_ZERO)
        assertEquals(a, first)
        assertEquals(COOLDOWN_THREE, mechanic.cooldownRemainingOf(a))

        // 拒绝释放活跃槽，但冷却仍在；a 被冷却排除，b 可被选中。
        mechanic.onRefused(a)
        assertEquals(b, mechanic.pick(DAY_ZERO))
        mechanic.onRefused(b)

        // 冷却剩 1 回合时两人都不可选。
        mechanic.advanceCooldowns(COOLDOWN_TWO)
        assertEquals(COOLDOWN_ONE, mechanic.cooldownRemainingOf(a))
        assertEquals(COOLDOWN_ONE, mechanic.cooldownRemainingOf(b))
        assertNull(mechanic.pick(DAY_ZERO))

        // 再推进 1 回合冷却归零，a 重新可被选中（拒绝折减后权重仍为正）。
        mechanic.advanceCooldowns(COOLDOWN_ONE)
        assertEquals(ZERO_INT, mechanic.cooldownRemainingOf(a))
        assertEquals(a, mechanic.pick(DAY_ZERO))
    }

    @Test
    fun onTurnTickAdvancesCooldown() {
        val a = CharaRef(CHAR_A)
        val mechanic = buildMechanic(
            rng = ScriptedRng(doubleArrayOf(ZERO_DOUBLE)),
            config = InitiativeConfig(maxActive = CAP_TEN, cooldownTurns = COOLDOWN_THREE),
            sources = InitiativeSources(candidateSource = { listOf(a) }),
        )
        mechanic.pick(DAY_ZERO)
        assertEquals(COOLDOWN_THREE, mechanic.cooldownRemainingOf(a))

        mechanic.onTurnTick(FakeContext())
        assertEquals(COOLDOWN_TWO, mechanic.cooldownRemainingOf(a))
        mechanic.onTurnTick(FakeContext())
        mechanic.onTurnTick(FakeContext())
        assertEquals(ZERO_INT, mechanic.cooldownRemainingOf(a))
    }

    // ------------------------------------------------------------------ 判据④

    @Test
    fun weightedSamplingFitsWeightTableOver10k() {
        val chars = listOf(CharaRef(0), CharaRef(1), CharaRef(2), CharaRef(3))
        val table = doubleArrayOf(WEIGHT_ONE, WEIGHT_TWO, WEIGHT_THREE, WEIGHT_FOUR)
        val mechanic = InitiativeMechanic(
            rng = SeededRng(SEED_DISTRIBUTION),
            sources = InitiativeSources(
                candidateSource = { chars },
                bonuses = InitiativeBonusSource(
                    timeBonusOf = { chara, _ -> table[chara.index] },
                ),
            ),
            config = InitiativeConfig(baseWeight = ZERO_WEIGHT, maxActive = CAP_TEN, cooldownTurns = ZERO_TURNS),
        )

        val n = SAMPLE_COUNT
        val counts = IntArray(chars.size)
        repeat(n) {
            val chosen = mechanic.pick(DAY_ZERO) ?: error("权重全正且槽位充足，不应返回 null")
            counts[chosen.index]++
            mechanic.release(chosen)
        }

        val totalWeight = table.sum()
        for (i in chars.indices) {
            val expected = table[i] / totalWeight * n
            val observed = counts[i].toDouble()
            val deviation = kotlin.math.abs(observed - expected) / n
            assertTrue(
                deviation <= DISTRIBUTION_TOLERANCE,
                "chara=$i 观测频率=${observed / n} 期望=${table[i] / totalWeight} 偏差=$deviation 超容差 $DISTRIBUTION_TOLERANCE",
            )
        }
        assertEquals(n, counts.sum())
    }

    @Test
    fun weightedSampleUsesCumulativeBounds() {
        val chars = listOf(CharaRef(0), CharaRef(1), CharaRef(2))
        val mechanic = buildMechanic(
            rng = ScriptedRng(doubleArrayOf(ZERO_DOUBLE, HALF_DOUBLE, NEAR_ONE)),
            config = InitiativeConfig(baseWeight = ZERO_WEIGHT, maxActive = CAP_TEN, cooldownTurns = ZERO_TURNS),
            sources = InitiativeSources(
                candidateSource = { chars },
                bonuses = InitiativeBonusSource(timeBonusOf = { _, _ -> WEIGHT_ONE }),
            ),
        )

        assertEquals(CharaRef(0), mechanic.pick(DAY_ZERO))
        mechanic.release(CharaRef(0))
        assertEquals(CharaRef(1), mechanic.pick(DAY_ZERO))
        mechanic.release(CharaRef(1))
        assertEquals(CharaRef(2), mechanic.pick(DAY_ZERO))
    }

    // ------------------------------------------------------------------ 判据⑤

    @Test
    fun noneTierReturnsNullAndNeverCallsFactories() {
        var sourceCalls = ZERO_INT
        var desireCalls = ZERO_INT
        var frustrationCalls = ZERO_INT
        var jealousyCalls = ZERO_INT
        var rejectionCalls = ZERO_INT
        var timeCalls = ZERO_INT
        var privacyCalls = ZERO_INT

        val mechanic = InitiativeMechanic(
            rng = SeededRng(SEED_NONE),
            sources = InitiativeSources(
                candidateSource = {
                    sourceCalls++
                    listOf(CharaRef(CHAR_A))
                },
                desireOf = {
                    desireCalls++
                    AXIS_HIGH
                },
                frustrationOf = {
                    frustrationCalls++
                    AXIS_HIGH
                },
                jealousyOf = {
                    jealousyCalls++
                    AXIS_HIGH
                },
                recentRejectionOf = {
                    rejectionCalls++
                    AXIS_HIGH
                },
                bonuses = InitiativeBonusSource(
                    timeBonusOf = { _, _ ->
                        timeCalls++
                        AXIS_HIGH
                    },
                    privacyBonusOf = { _, _ ->
                        privacyCalls++
                        AXIS_HIGH
                    },
                ),
            ),
            tier = MechanicTier.NONE,
        )

        assertNull(mechanic.pick(DAY_ZERO))
        assertSame(emptyList<CharaRef>(), mechanic.candidates(DAY_ZERO))
        assertEquals(ZERO_WEIGHT, mechanic.weightOf(CharaRef(CHAR_A), DAY_ZERO), EPS)
        mechanic.onRefused(CharaRef(CHAR_A))
        mechanic.release(CharaRef(CHAR_A))
        mechanic.advanceCooldowns(COOLDOWN_THREE)
        mechanic.onTurnTick(FakeContext())

        assertEquals(ZERO_INT, sourceCalls)
        assertEquals(ZERO_INT, desireCalls)
        assertEquals(ZERO_INT, frustrationCalls)
        assertEquals(ZERO_INT, jealousyCalls)
        assertEquals(ZERO_INT, rejectionCalls)
        assertEquals(ZERO_INT, timeCalls)
        assertEquals(ZERO_INT, privacyCalls)
        assertEquals(ZERO_INT, mechanic.activeCount)
    }

    // ------------------------------------------------------------------ 边界与确定性

    @Test
    fun emptyOrZeroWeightPoolReturnsNull() {
        val empty = buildMechanic(sources = InitiativeSources(candidateSource = { emptyList() }))
        assertNull(empty.pick(DAY_ZERO))
        assertTrue(empty.candidates(DAY_ZERO).isEmpty())

        val zeroWeight = buildMechanic(
            sources = InitiativeSources(candidateSource = { listOf(CharaRef(CHAR_A)) }),
            config = InitiativeConfig(baseWeight = ZERO_WEIGHT),
        )
        assertNull(zeroWeight.pick(DAY_ZERO))
        assertTrue(zeroWeight.candidates(DAY_ZERO).isEmpty())

        // 近期拒绝项把原始权重打到负值时钳为 0，不参与抽样。
        val rejected = buildMechanic(
            sources = InitiativeSources(
                candidateSource = { listOf(CharaRef(CHAR_A)) },
                recentRejectionOf = { REJECTION_HUGE },
            ),
            config = InitiativeConfig(baseWeight = BASE_ONE, rejectionCoeff = REJECTION_COEFF),
        )
        assertEquals(ZERO_WEIGHT, rejected.weightOf(CharaRef(CHAR_A), DAY_ZERO), EPS)
        assertNull(rejected.pick(DAY_ZERO))
    }

    @Test
    fun sameSeedProducesSameSequence() {
        val chars = (0 until FOUR).map { CharaRef(it) }
        fun build() = buildMechanic(
            rng = SeededRng(SEED_DETERMINISM),
            config = InitiativeConfig(baseWeight = ZERO_WEIGHT, maxActive = CAP_TEN, cooldownTurns = ZERO_TURNS),
            sources = InitiativeSources(
                candidateSource = { chars },
                bonuses = InitiativeBonusSource(
                    timeBonusOf = { chara, _ -> listOf(WEIGHT_ONE, WEIGHT_TWO, WEIGHT_THREE, WEIGHT_FOUR)[chara.index] },
                ),
            ),
        )

        // 同 seed 两实例各自连续抽样并释放，序列必须逐次一致。
        val a = build()
        val b = build()
        val seqA = (1..SEQUENCE_LENGTH).map {
            a.pick(DAY_ZERO)?.also { a.release(it) }
        }
        val seqB = (1..SEQUENCE_LENGTH).map {
            b.pick(DAY_ZERO)?.also { b.release(it) }
        }
        assertEquals(seqA, seqB)
    }

    @Test
    fun candidatesPassesDayToBonusCallbacks() {
        var seenDay = DAY_NEGATIVE_ONE
        val mechanic = buildMechanic(
            sources = InitiativeSources(
                candidateSource = { listOf(CharaRef(CHAR_A)) },
                bonuses = InitiativeBonusSource(
                    timeBonusOf = { _, day ->
                        seenDay = day
                        WEIGHT_ONE
                    },
                ),
            ),
        )
        mechanic.candidates(DAY_FORTY_TWO)
        assertEquals(DAY_FORTY_TWO, seenDay)
    }

    @Test
    fun invalidConfigRejectedFailClosed() {
        assertFailsWith<IllegalArgumentException> { InitiativeConfig(maxActive = ZERO_INT) }
        assertFailsWith<IllegalArgumentException> { InitiativeConfig(desireCoeff = NEGATIVE_ONE_DOUBLE) }
        assertFailsWith<IllegalArgumentException> { InitiativeConfig(cooldownTurns = NEGATIVE_ONE_INT) }
        assertFailsWith<IllegalArgumentException> { InitiativeConfig(refusalPenaltyCapRatio = CAP_OVER_ONE) }
        assertFailsWith<IllegalArgumentException> {
            InitiativeConfig(refusalPenaltyStep = STEP_HALF, refusalPenaltyCapRatio = CAP_TWENTY_PERCENT)
        }
    }

    // ------------------------------------------------------------------ 测试装置

    private fun buildMechanic(
        rng: MechanicRng = SeededRng(SEED_DEFAULT),
        config: InitiativeConfig = InitiativeConfig(),
        tier: MechanicTier = MechanicTier.STANDARD,
        sources: InitiativeSources = InitiativeSources(
            candidateSource = { DEFAULT_CANDIDATES },
        ),
    ): InitiativeMechanic = InitiativeMechanic(rng, sources, config, tier)

    /** 固定种子的确定性 LCG 随机流（测试专用，不使用 kotlin.random）。 */
    private class SeededRng(seed: Long) : MechanicRng {
        private var state: Long = seed

        override fun nextInt(bound: Int): Int {
            require(bound > ZERO_INT)
            return (nextDouble() * bound).toInt()
        }

        override fun nextDouble(): Double {
            state = state * LCG_MULTIPLIER + LCG_INCREMENT
            val bits = (state ushr LCG_SHIFT).toDouble() / (ONE_LONG shl LCG_BITS).toDouble()
            return bits
        }
    }

    /** 按脚本依次返回 [values] 的随机流，用于钉死抽样边界。 */
    private class ScriptedRng(private val values: DoubleArray) : MechanicRng {
        private var index = ZERO_INT

        override fun nextInt(bound: Int): Int = ZERO_INT

        override fun nextDouble(): Double {
            val value = values[index % values.size]
            index++
            return value
        }
    }

    private class FakeContext(
        override val day: Int = DAY_ZERO,
        override val turn: Long = TURN_ZERO,
        override val rng: MechanicRng = SeededRng(SEED_DEFAULT),
    ) : MechanicContext {
        override fun readInt(chara: Int, key: String): Int = ZERO_INT
        override fun writeInt(chara: Int, key: String, value: Int) = Unit
        override fun emit(eventId: String, chara: Int, arg: Int) = Unit
    }

    private companion object {
        const val DAY_ZERO = 0
        const val DAY_FORTY_TWO = 42
        const val DAY_NEGATIVE_ONE = -1
        const val TURN_ZERO = 0L
        const val CHAR_A = 0
        const val CHAR_B = 1
        const val ZERO_INT = 0
        const val SIX = 6
        const val FOUR = 4
        const val CAP_TWO = 2
        const val CAP_TEN = 10
        const val CAP_CYCLES = 20
        const val PICKS_PER_CYCLE = 10
        const val ZERO_TURNS = 0
        const val COOLDOWN_THREE = 3
        const val COOLDOWN_TWO = 2
        const val COOLDOWN_ONE = 1
        const val REFUSALS_TO_CAP = 3
        const val EXTRA_REFUSALS = 5
        const val SEQUENCE_LENGTH = 50
        const val SAMPLE_COUNT = 10_000

        const val ZERO_WEIGHT = 0.0
        const val ZERO_DOUBLE = 0.0
        const val BASE_ONE = 1.0
        const val BASE_TWO = 2.0
        const val BASE_TWO_AFTER_CAP = 1.4
        const val AFTER_THREE_REFUSALS = 0.70
        const val STEP_TEN_PERCENT = 0.10
        const val CAP_THIRTY_PERCENT = 0.30
        const val CAP_TWENTY_PERCENT = 0.20
        const val STEP_HALF = 0.5
        const val CAP_OVER_ONE = 1.5
        const val NEGATIVE_ONE_DOUBLE = -1.0
        const val NEGATIVE_ONE_INT = -1
        const val AXIS_HIGH = 100.0
        const val REJECTION_HUGE = 1_000.0
        const val REJECTION_COEFF = 0.005
        const val WEIGHT_ONE = 1.0
        const val WEIGHT_TWO = 2.0
        const val WEIGHT_THREE = 3.0
        const val WEIGHT_FOUR = 4.0
        const val HALF_DOUBLE = 0.5
        const val NEAR_ONE = 0.9999999999
        const val DISTRIBUTION_TOLERANCE = 0.03
        const val EPS = 1e-9

        const val SEED_DEFAULT = 20261201L
        const val SEED_CAP = 11L
        const val SEED_DISTRIBUTION = 20261201L
        const val SEED_NONE = 1L
        const val SEED_DETERMINISM = 777L

        const val LCG_MULTIPLIER = 6364136223846793005L
        const val LCG_INCREMENT = 1442695040888963407L
        const val LCG_SHIFT = 11
        const val LCG_BITS = 53
        const val ONE_LONG = 1L

        val DEFAULT_CANDIDATES: List<CharaRef> = listOf(CharaRef(CHAR_A))
    }
}
