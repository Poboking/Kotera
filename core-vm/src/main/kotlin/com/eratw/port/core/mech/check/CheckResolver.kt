package com.eratw.port.core.mech.check

import com.eratw.port.core.mech.MechanicRng

/**
 * 通用对抗检定器（M7 check，`CONTRACT-HIMERA-W2.md` §3-M7）。
 *
 * 只提供原语：给定攻防属性、检定类型与修正，按公式算出成功率并经注入的 [MechanicRng]
 * 掷点，返回 [CheckOutcome]。随机流由宿主注入、每机制独立确定性，**不消耗游戏 RNG**；
 * 本类不实现装睡识破/调包/反杀/脱出等玩法，那些由上层机制基于结果决定。
 *
 * 结果判定（掷点 `r ∈ [0,1)`）：
 * - `r >= p` → [CheckOutcome.FAIL]；
 * - `r < p` 且 `r < criticalThreshold` → [CheckOutcome.CRITICAL]；
 * - 其余成功 → [CheckOutcome.SUCCESS]。
 * 因此 SUCCESS + CRITICAL 的总频率严格拟合 p，CRITICAL 是成功的子集。
 *
 * @param rng 本检定器独占的确定性随机流（同 seed 两台设备逐次同结果）。
 * @param config 公式参数与保底/封顶/暴击阈值。
 */
class CheckResolver(
    private val rng: MechanicRng,
    private val config: CheckConfig = CheckConfig(),
) {
    /** 执行一次检定；非法参数或随机流越界一律 fail-closed 抛异常。 */
    fun resolve(
        attacker: Int,
        defender: Int,
        kind: String,
        modifiers: List<Double> = emptyList(),
    ): CheckOutcome {
        val p = CheckFormula.probability(config, attacker, defender, kind, modifiers)
        val roll = rng.nextDouble()
        require(roll >= CheckConfig.MIN_RATIO && roll < CheckConfig.MAX_RATIO) {
            "MechanicRng.nextDouble 越界（契约区间 [0,1)）：$roll"
        }
        return when {
            roll >= p -> CheckOutcome.FAIL
            roll < config.criticalThreshold -> CheckOutcome.CRITICAL
            else -> CheckOutcome.SUCCESS
        }
    }

    /** 只算成功率（不掷点），供边界与频率测试直接断言公式。 */
    fun probability(
        attacker: Int,
        defender: Int,
        kind: String,
        modifiers: List<Double> = emptyList(),
    ): Double = CheckFormula.probability(config, attacker, defender, kind, modifiers)
}
