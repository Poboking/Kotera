package com.eratw.port.core.mech.initiative

import com.eratw.port.core.mech.Mechanic
import com.eratw.port.core.mech.MechanicContext
import com.eratw.port.core.mech.MechanicRng
import com.eratw.port.core.mech.MechanicTier

/**
 * 主动接近机制（HIMERA-W2 lane M4，CONTRACT-HIMERA-W2 §3-M4）。
 *
 * ## 职责
 *
 * 在全图角色池中按权重加权抽样出「主动接近」候选：
 *
 * ```
 * rawW = base + a·desire + b·frustration + c·jealousy − d·recentRejection
 *        + timeBonus + privacyBonus
 * effectiveW = rawW × (1 − refusalPenaltyFraction)   // 拒绝惩罚封顶 −30%
 * ```
 *
 * - 全图活跃上限 [InitiativeConfig.maxActive]（缺省 2）：[pick] 选中即占一个活跃槽，
 *   槽满时 [pick] 恒返回 null，上限永不突破（判据①）。
 * - 选中即进入冷却 [InitiativeConfig.cooldownTurns] 回合，冷却期内 [candidates] 不返回该角色
 *   （判据③）；冷却由 [onTurnTick] 逐回合推进，测试可直接调 [advanceCooldowns]。
 * - [onRefused] 记录拒绝反馈：释放活跃槽并叠加折减比例，三次到顶 30%，
 *   之后权重仍严格为正（判据②，不结仇）。
 * - 抽样只走注入的 [MechanicRng]（经 [InitiativeCandidatePool] / [InitiativeWeightSampler]），
 *   确定性、独立于游戏 RNG。
 *
 * ## 数据来源与边界
 *
 * 四轴（欲望 / 不满 / 嫉妒 / 近期拒绝）与时间 / 私密度加成全部经 [InitiativeSources]
 * 构造注入，本包**不 import M1 desire / M8 jealousy 等其他 lane 的包**（未合流）；
 * 候选全集经 [InitiativeSources.candidateSource] 按日注入。机制不直接拿
 * `VariableStore` / `CharacterTable`。
 *
 * ## 档位
 *
 * [MechanicTier.NONE] 为关态：[candidates] 返回空单例、[pick] / [onRefused] / [release] /
 * [advanceCooldowns] / [weightOf] 全部在触碰任何回调与状态之前短路，零分配、零回调
 * （判据⑤）。其余档位当前共用同一套公式（§3-M4 未规定档位系数缩放）；
 * 档位强度缩放留待 W2.5 装配按 [MechanicTier.weightScale] 接线。
 *
 * ## 持久化与装配
 *
 * 本波不实现 [saveSection]：活跃槽 / 冷却 / 拒绝惩罚均为会话内内存态，跨存档续算归
 * W2.5 的 M0 侧车 `mech.bin` 装配（见交付「需组长接线」）。[release] 是正向结算释放槽位的
 * 配套钩子（契约列出的三个 API 之外的最小补充），W2.5 装配时若命名不同可在宿主侧适配。
 */
class InitiativeMechanic(
    private val rng: MechanicRng,
    private val sources: InitiativeSources,
    private val config: InitiativeConfig = InitiativeConfig.DEFAULT,
    private val tier: MechanicTier = MechanicTier.STANDARD,
) : Mechanic {

    override val id: String = ID

    override val displayKey: String = DISPLAY_KEY

    override val defaultTier: MechanicTier = MechanicTier.STANDARD

    /** 已选中、待结算的活跃角色（有序，便于测试与取证）；槽位上限 = [InitiativeConfig.maxActive]。 */
    private val activeSlots: LinkedHashSet<CharaRef> = LinkedHashSet()

    /** 冷却剩余回合数；缺席或 <= 0 表示不在冷却。 */
    private val cooldownRemaining: LinkedHashMap<CharaRef, Int> = LinkedHashMap()

    /** 每个角色累计的拒绝折减比例（0..cap）；缺席视为 0。 */
    private val refusalPenalty: LinkedHashMap<CharaRef, Double> = LinkedHashMap()

    /** 候选筛选 + 加权抽样协作者（无状态，活跃 / 冷却 / 惩罚状态仍留在本类）。 */
    private val candidatePool: InitiativeCandidatePool = InitiativeCandidatePool(sources, rng)

    /** 当前活跃槽占用数（测试与宿主取证用）。 */
    internal val activeCount: Int
        get() = activeSlots.size

    /** 某角色当前冷却剩余回合数（测试用；不在冷却返回 0）。 */
    internal fun cooldownRemainingOf(chara: CharaRef): Int = cooldownRemaining[chara] ?: 0

    /**
     * 当日可参与抽样的候选：来自 [InitiativeSources.candidateSource]，剔除已活跃、冷却中、
     * 有效权重 <= 0 的角色，并对来源列表去重（宿主来源重复时不重复计权）。
     *
     * NONE 档返回 [emptyList] 单例，不调用任何取数回调（零分配）。
     */
    fun candidates(day: Int): List<CharaRef> {
        if (tier == MechanicTier.NONE) return emptyList()
        return candidatePool.candidates(day, activeSlots, cooldownRemaining, ::weightOf)
    }

    /**
     * 按权重加权抽样一个主动接近候选；无候选 / 权重总和 <= 0 / 活跃槽满时返回 null。
     *
     * 选中后：占用一个活跃槽，并按 [InitiativeConfig.cooldownTurns] 进入冷却。
     * NONE 档恒返回 null，且不调用 [InitiativeSources.candidateSource] 与任何轴回调（判据⑤）。
     */
    fun pick(day: Int): CharaRef? {
        if (tier == MechanicTier.NONE || activeSlots.size >= config.maxActive) return null
        val chosen = candidatePool.select(day, activeSlots, cooldownRemaining, ::weightOf)
        if (chosen == null) return null

        activeSlots.add(chosen)
        if (config.cooldownTurns > 0) {
            cooldownRemaining[chosen] = config.cooldownTurns
        }
        return chosen
    }

    /**
     * 拒绝反馈：释放该角色的活跃槽，并叠加拒绝惩罚比例（每次 [InitiativeConfig.refusalPenaltyStep]，
     * 累计封顶 [InitiativeConfig.refusalPenaltyCapRatio]，缺省最多 −30% 权重）。
     *
     * 惩罚作用于 [weightOf] 的乘法折减；封顶后继续拒绝不再降权，保证权重不会被打到 0 以下
     * （判据②「不结仇」）。NONE 档 no-op。
     */
    fun onRefused(chara: CharaRef) {
        if (tier == MechanicTier.NONE) return
        activeSlots.remove(chara)
        if (config.refusalPenaltyStep <= 0.0 || config.refusalPenaltyCapRatio <= 0.0) return

        val current = refusalPenalty[chara] ?: 0.0
        val next = minOf(config.refusalPenaltyCapRatio, current + config.refusalPenaltyStep)
        if (next > current) {
            refusalPenalty[chara] = next
        }
    }

    /**
     * 正向结算钩子：释放该角色的活跃槽（拒绝走 [onRefused]，正向接受 / 互动完成走本方法）。
     *
     * 契约 §3-M4 列出的 API 为 candidates / pick / onRefused；本方法是让活跃槽可回收的最小补充，
     * W2.5 装配时若宿主已有等价结算口可替换。NONE 档 no-op。
     */
    fun release(chara: CharaRef) {
        if (tier == MechanicTier.NONE) return
        activeSlots.remove(chara)
    }

    /**
     * 推进冷却回合数：所有冷却中的角色剩余回合减 [turns]，归零即移出冷却表。
     * [turns] 必须 >= 0；NONE 档 no-op。
     */
    fun advanceCooldowns(turns: Int) {
        if (tier == MechanicTier.NONE || turns <= 0) return
        val iterator = cooldownRemaining.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val remaining = entry.value - turns
            if (remaining <= 0) {
                iterator.remove()
            } else {
                entry.setValue(remaining)
            }
        }
    }

    /**
     * 计算某角色在 [day] 的有效权重（公式见类 KDoc）。
     *
     * 先算原始权重，再乘拒绝折减系数，最后按 [InitiativeConfig.minWeight] 阈值钳制；
     * 有效权重低于阈值（含负值）返回 0.0。NONE 档恒 0.0 且不调用回调。
     */
    fun weightOf(chara: CharaRef, day: Int): Double {
        if (tier == MechanicTier.NONE) return 0.0

        val raw = config.baseWeight +
            config.desireCoeff * sources.desireOf(chara) +
            config.frustrationCoeff * sources.frustrationOf(chara) +
            config.jealousyCoeff * sources.jealousyOf(chara) -
            config.rejectionCoeff * sources.recentRejectionOf(chara) +
            sources.bonuses.timeBonusOf(chara, day) +
            sources.bonuses.privacyBonusOf(chara, day)

        val penaltyFraction = refusalPenalty[chara] ?: 0.0
        val effective = raw * (PENALTY_BASE - penaltyFraction)
        return if (effective < config.minWeight) 0.0 else effective
    }

    /**
     * 回合边界：冷却逐回合推进 1（口径同 [MechanicContext.turn]）。
     */
    override fun onTurnTick(ctx: MechanicContext) {
        advanceCooldowns(TURN_STEP)
    }

    companion object {
        /** 机制全局唯一 id（小写点分，与 [Mechanic.id] 约定一致）。 */
        const val ID: String = "mech.initiative"

        /** 文案表键（三语条目归 W2.5 设置页装配，本波只给键，不内联玩家可见字面量）。 */
        const val DISPLAY_KEY: String = "mech.initiative.display"

        /** 拒绝折减基数：原始权重乘 (1 - 惩罚比例)。 */
        private const val PENALTY_BASE = 1.0

        /** onTurnTick 每次推进的回合数。 */
        private const val TURN_STEP = 1
    }
}
