package com.eratw.port.core.mech.stage

/**
 * 升阶/降阶被拒的结构化原因（判据③「独占冲突不静默」：拒绝必须带原因，禁止吞成无返回）。
 */
enum class StageBlockReason {
    /** 已在最高阶 [RelationStage.BONDED]，无阶可升。 */
    MAX_STAGE,

    /** 升阶冷却中（[StageState.cooldownUntilDay] 未到）。 */
    COOLDOWN,

    /** 双轴阈值或事件计数未达标；缺项见 [StageAdvanceResult.Blocked.missing]。 */
    THRESHOLD_NOT_MET,

    /** 独占冲突：伙伴已被其他角色独占，或当前角色已独占另一个伙伴。 */
    EXCLUSIVE_CONFLICT,

    /** 越级请求：一次只允许升一阶，目标阶不是当前阶的下一阶。 */
    SKIP_LEVEL,

    /** 目标阶与当前阶相同，无需迁移。 */
    ALREADY_AT_STAGE,

    /** 降阶已到地板 [RelationStage.STRANGER]，负值钳制，不再下探（判据④）。 */
    AT_FLOOR,
}

/**
 * 升阶结果。[ok] 为 true 当且仅当发生了实际升阶（[Advanced]）；
 * [Blocked] / [NoChange] 都是**结构化拒绝**，调用方必须读 [blockReason]，不得静默忽略。
 */
sealed class StageAdvanceResult {
    abstract val chara: Int
    abstract val from: RelationStage
    abstract val to: RelationStage
    abstract val reason: String

    /** 实际升阶成功。 */
    data class Advanced(
        override val chara: Int,
        override val from: RelationStage,
        override val to: RelationStage,
        override val reason: String,
    ) : StageAdvanceResult()

    /** 被拒（冷却/阈值/独占/越级/满阶）；[missing] 仅在 [StageBlockReason.THRESHOLD_NOT_MET] 时非空。 */
    data class Blocked(
        override val chara: Int,
        override val from: RelationStage,
        override val to: RelationStage,
        override val reason: String,
        val blockReason: StageBlockReason,
        val missing: List<StageAxis> = emptyList(),
    ) : StageAdvanceResult()

    /** 目标阶与当前阶相同（幂等无操作）。 */
    data class NoChange(
        override val chara: Int,
        override val from: RelationStage,
        override val to: RelationStage,
        override val reason: String,
        val blockReason: StageBlockReason,
    ) : StageAdvanceResult()

    val ok: Boolean get() = this is Advanced
}

/** 降阶结果；[Blocked] 仅在触底 [StageBlockReason.AT_FLOOR] 时出现（判据④）。 */
sealed class StageDemoteResult {
    abstract val chara: Int
    abstract val from: RelationStage
    abstract val to: RelationStage
    abstract val reason: String

    data class Demoted(
        override val chara: Int,
        override val from: RelationStage,
        override val to: RelationStage,
        override val reason: String,
    ) : StageDemoteResult()

    data class Blocked(
        override val chara: Int,
        override val from: RelationStage,
        override val to: RelationStage,
        override val reason: String,
        val blockReason: StageBlockReason,
    ) : StageDemoteResult()

    val ok: Boolean get() = this is Demoted
}

/**
 * 角色关系阶段只读快照（[StageMechanic.snapshot]）。
 *
 * @param exclusive 是否已进入独占关系（LOVER/BONDED）
 * @param exclusivePartner 独占伙伴角色下标；`-1` 表示独占标记已置但伙伴未由 W2.5 传入
 * @param lastInteractionDay 最近一次互动的游戏日（零互动衰减计时基准）
 * @param cooldownUntilDay 升阶冷却截止日；当前日小于它时升阶被拒
 */
data class StageSnapshot(
    val chara: Int,
    val stage: RelationStage,
    val affection: Int,
    val intimacy: Int,
    val eventCount: Int,
    val exclusive: Boolean,
    val exclusivePartner: Int,
    val lastInteractionDay: Int,
    val cooldownUntilDay: Int,
)
