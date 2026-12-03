package com.eratw.port.core.mech.initiative

/**
 * 主动接近机制的取数回调集合（CONTRACT-HIMERA-W2 §3-M4：四轴数值通过构造注入的取数回调）。
 *
 * 机制不 import M1 desire / M8 jealousy 等其他 lane 的包（未合流），所有外部数值都经本集合注入：
 *
 * - [candidateSource]：当日候选角色全集（宿主按日提供，机制不自行枚举角色表）。
 * - [desireOf] / [frustrationOf] / [jealousyOf]：欲望 / 不满 / 嫉妒三轴取值（非负数值，
 *   口径由宿主侧决定，本层只做线性加权）。
 * - [recentRejectionOf]：近期拒绝强度 / 计数（公式中为减项）。
 * - [bonuses]：时间加成与私密度加成（公式末两项，按角色与日取值）。
 *
 * 回调在机制每次计算权重时调用；NONE 档下机制在触碰本集合之前短路，不会调用任何回调。
 */
data class InitiativeSources(
    val candidateSource: (day: Int) -> Collection<CharaRef>,
    val desireOf: (CharaRef) -> Double = { ZERO_VALUE },
    val frustrationOf: (CharaRef) -> Double = { ZERO_VALUE },
    val jealousyOf: (CharaRef) -> Double = { ZERO_VALUE },
    val recentRejectionOf: (CharaRef) -> Double = { ZERO_VALUE },
    val bonuses: InitiativeBonusSource = InitiativeBonusSource(),
)

/**
 * 时间加成与私密度加成回调（权重公式末两项）；缺省恒 0。
 */
data class InitiativeBonusSource(
    val timeBonusOf: (CharaRef, day: Int) -> Double = { _, _ -> ZERO_VALUE },
    val privacyBonusOf: (CharaRef, day: Int) -> Double = { _, _ -> ZERO_VALUE },
)

/** 回调缺省零值（顶层常量，避免默认 lambda 内出现魔法数字）。 */
private const val ZERO_VALUE = 0.0
