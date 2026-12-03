package com.eratw.port.core.mech.stage

/**
 * 升阶判定的三条计数轴（CONTRACT-HIMERA-W2.md §3-M3「双轴阈值 + 事件计数」）。
 *
 * - [AFFECTION]：好感轴（内部 0..[StageConfig.maxAxis]）。
 * - [INTIMACY]：亲密轴（内部 0..[StageConfig.maxAxis]）；恋慕/亲密的**阶段归并**在
 *   [RelationStage] 枚举层完成，这里只是两条数值轴，不代表新语料阶段。
 * - [EVENT_COUNT]：互动事件计数（累计，不设上限）。
 */
enum class StageAxis {
    AFFECTION,
    INTIMACY,
    EVENT_COUNT,
}

/**
 * 关系阶段机的全部可调参数（W2 机制缺省调参，**不是语料权威数值**；W2.5 装配可注入覆盖）。
 *
 * 缺省值（机制占位口径，后续由策划/语料对拍校准，TODO(verify)）：
 * - 好感阈值（升入该阶所需）：ACQUAINTANCE 50 / FRIEND 200 / CRUSH 450 / LOVER 700 / BONDED 900。
 * - 亲密阈值：ACQUAINTANCE 20 / FRIEND 120 / CRUSH 320 / LOVER 560 / BONDED 800。
 * - 事件计数阈值：ACQUAINTANCE 1 / FRIEND 3 / CRUSH 6 / LOVER 10 / BONDED 15。
 * - 升阶冷却 [advanceCooldownDays] = 3 游戏日；升阶成功后 [StageState.cooldownUntilDay] 置为
 *   `day + 3`，冷却期内再调 [StageMechanic.advance] 被拒（[StageBlockReason.COOLDOWN]）。
 * - 长期零互动衰减 [idleDecayDays] = 14 游戏日：距上次互动满 14 日且阶段高于 STRANGER 时，
 *   每个日界降一阶并重置互动计时（再满 14 日才会再降，不会一日连降多级）。
 * - 数值轴上限 [maxAxis] = 1000（与 M1 desire 内部量级一致，本包不依赖 M1）。
 * - 独占阶段 [exclusiveStages] = { LOVER, BONDED }：进入这两阶时登记独占伙伴，
 *   冲突由 [StageMechanic.advance] 的结构化结果拒绝（[StageBlockReason.EXCLUSIVE_CONFLICT]）。
 *
 * 阈值表只登记「升入某阶」的门槛；STRANGER 是初始阶，没有升入门槛。
 */
data class StageConfig(
    val affectionThresholds: Map<RelationStage, Int> = DEFAULT_AFFECTION_THRESHOLDS,
    val intimacyThresholds: Map<RelationStage, Int> = DEFAULT_INTIMACY_THRESHOLDS,
    val eventCountThresholds: Map<RelationStage, Int> = DEFAULT_EVENT_THRESHOLDS,
    val advanceCooldownDays: Int = DEFAULT_ADVANCE_COOLDOWN_DAYS,
    val idleDecayDays: Int = DEFAULT_IDLE_DECAY_DAYS,
    val maxAxis: Int = DEFAULT_MAX_AXIS,
    val exclusiveStages: Set<RelationStage> = DEFAULT_EXCLUSIVE_STAGES,
) {
    /** 升入 [target] 所需好感；未登记（如 STRANGER）按 0 处理。 */
    fun affectionThreshold(target: RelationStage): Int = affectionThresholds[target] ?: ZERO

    /** 升入 [target] 所需亲密；未登记按 0 处理。 */
    fun intimacyThreshold(target: RelationStage): Int = intimacyThresholds[target] ?: ZERO

    /** 升入 [target] 所需累计事件数；未登记按 0 处理。 */
    fun eventThreshold(target: RelationStage): Int = eventCountThresholds[target] ?: ZERO

    companion object {
        const val ZERO: Int = 0
        const val DEFAULT_MAX_AXIS: Int = 1000
        const val DEFAULT_ADVANCE_COOLDOWN_DAYS: Int = 3
        const val DEFAULT_IDLE_DECAY_DAYS: Int = 14

        val DEFAULT_AFFECTION_THRESHOLDS: Map<RelationStage, Int> = mapOf(
            RelationStage.ACQUAINTANCE to 50,
            RelationStage.FRIEND to 200,
            RelationStage.CRUSH to 450,
            RelationStage.LOVER to 700,
            RelationStage.BONDED to 900,
        )

        val DEFAULT_INTIMACY_THRESHOLDS: Map<RelationStage, Int> = mapOf(
            RelationStage.ACQUAINTANCE to 20,
            RelationStage.FRIEND to 120,
            RelationStage.CRUSH to 320,
            RelationStage.LOVER to 560,
            RelationStage.BONDED to 800,
        )

        val DEFAULT_EVENT_THRESHOLDS: Map<RelationStage, Int> = mapOf(
            RelationStage.ACQUAINTANCE to 1,
            RelationStage.FRIEND to 3,
            RelationStage.CRUSH to 6,
            RelationStage.LOVER to 10,
            RelationStage.BONDED to 15,
        )

        val DEFAULT_EXCLUSIVE_STAGES: Set<RelationStage> = setOf(
            RelationStage.LOVER,
            RelationStage.BONDED,
        )
    }
}
