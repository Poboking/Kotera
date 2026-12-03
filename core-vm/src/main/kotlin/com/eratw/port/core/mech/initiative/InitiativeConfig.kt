package com.eratw.port.core.mech.initiative

/**
 * 主动接近机制的参数化配置（CONTRACT-HIMERA-W2 §3-M4）。
 *
 * 原始权重公式（未计机制内拒绝惩罚）：
 *
 * ```
 * rawW = baseWeight
 *      + desireCoeff * desire
 *      + frustrationCoeff * frustration
 *      + jealousyCoeff * jealousy
 *      - rejectionCoeff * recentRejection
 *      + timeBonus
 *      + privacyBonus
 * ```
 *
 * 最终权重：`effectiveW = rawW * (1 - refusalPenaltyFraction)`，其中拒绝惩罚比例由
 * [refusalPenaltyCapRatio] 封顶（缺省 0.30 = 最多 −30% 权重）；随后按 [minWeight] 做阈值钳制，
 * 低于阈值（含负值）一律视为 0，不参与加权抽样。
 *
 * ## 缺省值与标定依据
 *
 * W2 只写机制、无真实语料锚点，以下缺省是机制层设计起点（W2.5 真实语料 E2E 后可调）：
 *
 * - 四轴取数回调入参约定为非负数值：欲望 / 不满 / 嫉妒内部口径 0..1000（M1 / M8 未合流，
 *   本层只认 Double 数值，不 import 其包），`recentRejection` 为近期拒绝计数或强度。
 *   系数按「轴满值时贡献约 2~4 个权重单位」标定：欲望 0.004、不满 0.003、嫉妒 0.002、
 *   近期拒绝 0.005（拒绝项为减项）。
 * - [baseWeight] 缺省 1.0：四轴全 0 时候选仍有正权重，保证「拒绝三次后权重仍 > 0」
 *   （判据②，不结仇）。
 * - [maxActive] 缺省 2：全图同时处于「已选中、待结算」状态的角色数上限，[InitiativeMechanic.pick]
 *   在槽位满时返回 null，上限永不突破（判据①）。
 * - [cooldownTurns] 缺省 3：选中后该角色进入冷却的回合数（口径同
 *   [com.eratw.port.core.mech.MechanicContext.turn]，由 [InitiativeMechanic.onTurnTick] 推进）。
 * - [refusalPenaltyStep] 缺省 0.10：每次 [InitiativeMechanic.onRefused] 叠加 10% 权重折减，
 *   三次到达 [refusalPenaltyCapRatio] = 0.30 封顶，之后拒绝不再继续降权。
 * - [minWeight] 缺省 0.0：权重下限阈值；有效权重小于该值即不参与抽样。
 *
 * ## 合法性
 *
 * 所有系数与阈值必须非负；[maxActive] >= 1、[cooldownTurns] >= 0、
 * [refusalPenaltyCapRatio] 落在 [0,1]、[refusalPenaltyStep] 落在 [0, cap]。
 * 非法配置在构造时 fail-closed 抛 [IllegalArgumentException]，不静默退化为怪行为。
 */
data class InitiativeConfig(
    /** 基础权重，四轴与加成全为 0 时的保底正权重；必须 >= 0。 */
    val baseWeight: Double = 1.0,

    /** 欲望轴系数（乘 desire 取值）；必须 >= 0。 */
    val desireCoeff: Double = 0.004,

    /** 不满轴系数（乘 frustration 取值）；必须 >= 0。 */
    val frustrationCoeff: Double = 0.003,

    /** 嫉妒轴系数（乘 jealousy 取值）；必须 >= 0。 */
    val jealousyCoeff: Double = 0.002,

    /** 近期拒绝系数（乘 recentRejection 取值，公式中为减项）；必须 >= 0。 */
    val rejectionCoeff: Double = 0.005,

    /** 全图活跃上限：同时待结算的选中角色数；必须 >= 1。 */
    val maxActive: Int = 2,

    /** 选中后冷却回合数；必须 >= 0，0 表示选中即不冷却。 */
    val cooldownTurns: Int = 3,

    /** 单次拒绝叠加的权重折减比例；必须在 [0, refusalPenaltyCapRatio]。 */
    val refusalPenaltyStep: Double = 0.10,

    /** 拒绝惩罚比例封顶（最多 −30% 权重）；必须在 [0,1]。 */
    val refusalPenaltyCapRatio: Double = 0.30,

    /** 有效权重阈值：低于该值（含负值）不参与抽样；必须 >= 0。 */
    val minWeight: Double = 0.0,
) {
    init {
        require(baseWeight >= 0.0) { "baseWeight 必须 >= 0，实际 $baseWeight" }
        require(desireCoeff >= 0.0) { "desireCoeff 必须 >= 0，实际 $desireCoeff" }
        require(frustrationCoeff >= 0.0) { "frustrationCoeff 必须 >= 0，实际 $frustrationCoeff" }
        require(jealousyCoeff >= 0.0) { "jealousyCoeff 必须 >= 0，实际 $jealousyCoeff" }
        require(rejectionCoeff >= 0.0) { "rejectionCoeff 必须 >= 0，实际 $rejectionCoeff" }
        require(maxActive >= 1) { "maxActive 必须 >= 1，实际 $maxActive" }
        require(cooldownTurns >= 0) { "cooldownTurns 必须 >= 0，实际 $cooldownTurns" }
        require(minWeight >= 0.0) { "minWeight 必须 >= 0，实际 $minWeight" }
        require(refusalPenaltyCapRatio in 0.0..1.0) {
            "refusalPenaltyCapRatio 必须在 [0,1]，实际 $refusalPenaltyCapRatio"
        }
        require(refusalPenaltyStep >= 0.0) {
            "refusalPenaltyStep 必须 >= 0，实际 $refusalPenaltyStep"
        }
        require(refusalPenaltyStep <= refusalPenaltyCapRatio) {
            "refusalPenaltyStep($refusalPenaltyStep) 不得超过 cap($refusalPenaltyCapRatio)"
        }
    }

    companion object {
        /** 缺省配置实例。 */
        val DEFAULT: InitiativeConfig = InitiativeConfig()
    }
}
