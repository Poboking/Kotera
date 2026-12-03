package com.eratw.port.core.mech.initiative

import com.eratw.port.core.mech.MechanicRng

/**
 * 一个参与加权抽样的候选及其当前有效权重。
 */
internal data class WeightedCandidate(
    val chara: CharaRef,
    val weight: Double,
)

/**
 * 主动接近机制专用的加权抽样原语（CONTRACT-HIMERA-W2 §3-M4「按权重加权抽样（只走 MechanicRng）」）。
 *
 * 语义：在 [entries] 上按 [WeightedCandidate.weight] 做轮盘赌抽样，随机数**只**取自
 * [MechanicRng.nextDouble]（`[0,1)`），不消耗游戏 RNG、不使用 `kotlin.random`。
 * 候选为空或权重总和 <= 0 时返回 null（不抛）。
 *
 * 浮点兜底：累积相减后若因精度未命中任何区间（理论上 `roll < total` 必命中），
 * 返回最后一个候选，保证「有正权重候选就必有结果」。
 */
internal object InitiativeWeightSampler {

    fun sample(entries: List<WeightedCandidate>, rng: MechanicRng): CharaRef? {
        val total = entries.sumOf { it.weight }
        if (entries.isEmpty() || total <= 0.0) return null

        var roll = rng.nextDouble() * total
        val hit = entries.firstOrNull { entry ->
            roll -= entry.weight
            roll < 0.0
        }
        return hit?.chara ?: entries.last().chara
    }
}
