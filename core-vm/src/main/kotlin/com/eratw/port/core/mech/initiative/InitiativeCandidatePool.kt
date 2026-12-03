package com.eratw.port.core.mech.initiative

import com.eratw.port.core.mech.MechanicRng

/**
 * 主动接近机制的候选池筛选与加权抽样协作者（CONTRACT-HIMERA-W2 §3-M4）。
 *
 * 职责收敛：当日候选来源去重、剔除已活跃 / 冷却中 / 有效权重 <= 0 的角色，再做轮盘赌抽样。
 * 本类**不持有**拒绝惩罚、活跃槽、冷却等机制状态——这些状态留在 [InitiativeMechanic]，
 * 权重经 [weightOf] 回调注入，避免筛选逻辑与机制状态散落在同一类（高内聚低耦合）。
 *
 * 抽样随机数只取自注入的 [MechanicRng]，不使用 `kotlin.random`、不消耗游戏 RNG。
 */
internal class InitiativeCandidatePool(
    private val sources: InitiativeSources,
    private val rng: MechanicRng,
) {

    /** 当日可参与抽样的候选角色（已去重、已剔除活跃 / 冷却 / 零权重）。 */
    fun candidates(
        day: Int,
        activeSlots: Set<CharaRef>,
        cooldownRemaining: Map<CharaRef, Int>,
        weightOf: (CharaRef, Int) -> Double,
    ): List<CharaRef> = eligible(day, activeSlots, cooldownRemaining, weightOf).map { it.chara }

    /** 加权抽样一个候选；无合格候选时返回 null（不抛）。 */
    fun select(
        day: Int,
        activeSlots: Set<CharaRef>,
        cooldownRemaining: Map<CharaRef, Int>,
        weightOf: (CharaRef, Int) -> Double,
    ): CharaRef? {
        val entries = eligible(day, activeSlots, cooldownRemaining, weightOf)
        return if (entries.isEmpty()) null else InitiativeWeightSampler.sample(entries, rng)
    }

    private fun eligible(
        day: Int,
        activeSlots: Set<CharaRef>,
        cooldownRemaining: Map<CharaRef, Int>,
        weightOf: (CharaRef, Int) -> Double,
    ): List<WeightedCandidate> {
        val source = sources.candidateSource(day)
        val seen = HashSet<CharaRef>(source.size)
        val entries = ArrayList<WeightedCandidate>(source.size)
        for (chara in source) {
            if (isEligible(chara, seen, activeSlots, cooldownRemaining)) {
                val weight = weightOf(chara, day)
                if (weight > 0.0) {
                    entries.add(WeightedCandidate(chara, weight))
                }
            }
        }
        return entries
    }

    /**
     * 候选资格：来源去重（[seen] 标记）、未占活跃槽、不在冷却中。
     * 表达式体无跳转语句，去重标记在短路前完成，重复来源只计一次。
     */
    private fun isEligible(
        chara: CharaRef,
        seen: HashSet<CharaRef>,
        activeSlots: Set<CharaRef>,
        cooldownRemaining: Map<CharaRef, Int>,
    ): Boolean =
        seen.add(chara) &&
            chara !in activeSlots &&
            (cooldownRemaining[chara] ?: 0) <= 0
}
