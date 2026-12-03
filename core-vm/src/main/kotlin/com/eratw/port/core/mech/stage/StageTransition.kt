package com.eratw.port.core.mech.stage

/**
 * 关系阶段迁移矩阵（CONTRACT-HIMERA-W2.md §3-M3 判据①③④）：
 * 升阶（双轴阈值 + 事件计数 + 冷却 + 独占冲突）、显式越级拒绝、降阶（触底钳制）。
 *
 * 本类只拥有「迁移判定与状态改写」这一段领域语义；状态账本在 [StageStore]，
 * 配置在 [StageConfig]，事件经构造注入的 `emit` 回调发出（壳层负责接到 MechanicContext）。
 */
internal class StageTransition(
    private val store: StageStore,
    private val config: StageConfig,
    private val emit: (eventId: String, chara: Int, arg: Int) -> Unit,
) {
    /**
     * 尝试升一阶（目标 = 当前阶的下一阶）。
     * 冷却中 / 阈值不足 / 独占冲突 / 已满阶均返回结构化 [StageAdvanceResult.Blocked]，不改状态。
     */
    fun advance(chara: Int, reason: String, day: Int, partner: Int): StageAdvanceResult {
        val state = store.state(chara)
        val target = state.stage.next()
        val check = checkAdvance(state, target, day, partner)
        return if (check.blockReason == null && target != null) {
            doAdvance(state, target, day, partner, reason)
        } else {
            StageAdvanceResult.Blocked(
                chara = chara,
                from = state.stage,
                to = target ?: state.stage,
                reason = reason,
                blockReason = check.blockReason ?: StageBlockReason.MAX_STAGE,
                missing = check.missing,
            )
        }
    }

    /**
     * 显式指定目标阶的升阶请求。目标不是当前阶的**紧邻下一阶**时一律 [StageBlockReason.SKIP_LEVEL]
     * 拒绝（越级不静默跳级）；目标等于当前阶返回 [StageAdvanceResult.NoChange]。
     * 降阶方向请走 [demote]。
     */
    fun advanceTo(
        chara: Int,
        target: RelationStage,
        reason: String,
        day: Int,
        partner: Int,
    ): StageAdvanceResult {
        val state = store.state(chara)
        return when {
            target == state.stage ->
                StageAdvanceResult.NoChange(chara, state.stage, target, reason, StageBlockReason.ALREADY_AT_STAGE)
            target.ordinal != state.stage.ordinal + 1 ->
                StageAdvanceResult.Blocked(chara, state.stage, target, reason, StageBlockReason.SKIP_LEVEL)
            else -> advance(chara, reason, day, partner)
        }
    }

    /**
     * 降一阶。已在 [RelationStage.STRANGER] 时返回 [StageDemoteResult.Blocked]（[StageBlockReason.AT_FLOOR]），
     * 阶位序号永不出现负值（判据④）。离开独占阶段时释放伙伴登记。
     */
    fun demote(chara: Int, reason: String, day: Int): StageDemoteResult {
        val state = store.state(chara)
        val target = state.stage.previous()
        return if (target == null) {
            StageDemoteResult.Blocked(chara, state.stage, state.stage, reason, StageBlockReason.AT_FLOOR)
        } else {
            doDemote(state, target, day, reason)
        }
    }

    private data class AdvanceCheck(
        val blockReason: StageBlockReason?,
        val missing: List<StageAxis> = emptyList(),
    )

    private fun checkAdvance(
        state: StageState,
        target: RelationStage?,
        day: Int,
        partner: Int,
    ): AdvanceCheck = when {
        target == null -> AdvanceCheck(StageBlockReason.MAX_STAGE)
        day < state.cooldownUntilDay -> AdvanceCheck(StageBlockReason.COOLDOWN)
        target in config.exclusiveStages && partner != NO_PARTNER && partnerConflict(state, partner) ->
            AdvanceCheck(StageBlockReason.EXCLUSIVE_CONFLICT)
        else -> {
            val missing = buildMissing(state, target)
            if (missing.isEmpty()) AdvanceCheck(null) else AdvanceCheck(StageBlockReason.THRESHOLD_NOT_MET, missing)
        }
    }

    private fun buildMissing(state: StageState, target: RelationStage): List<StageAxis> = listOfNotNull(
        if (state.affection < config.affectionThreshold(target)) StageAxis.AFFECTION else null,
        if (state.intimacy < config.intimacyThreshold(target)) StageAxis.INTIMACY else null,
        if (state.eventCount < config.eventThreshold(target)) StageAxis.EVENT_COUNT else null,
    )

    /** 独占冲突：伙伴已被别的角色持有，或本角色已独占另一个伙伴（判据③）。 */
    private fun partnerConflict(state: StageState, partner: Int): Boolean {
        val holder = store.partnerHolder(partner)
        if (holder != null && holder != state.chara) return true
        return state.exclusivePartner != NO_PARTNER && state.exclusivePartner != partner
    }

    private fun doAdvance(
        state: StageState,
        target: RelationStage,
        day: Int,
        partner: Int,
        reason: String,
    ): StageAdvanceResult {
        val from = state.stage
        state.stage = target
        state.cooldownUntilDay = day + config.advanceCooldownDays
        state.lastInteractionDay = day
        if (target in config.exclusiveStages) {
            state.exclusive = true
            if (partner != NO_PARTNER) {
                state.exclusivePartner = partner
                store.holdPartner(partner, state.chara)
            }
        }
        emit(StageEvents.ADVANCED, state.chara, target.ordinal)
        return StageAdvanceResult.Advanced(state.chara, from, target, reason)
    }

    private fun doDemote(state: StageState, target: RelationStage, day: Int, reason: String): StageDemoteResult {
        val from = state.stage
        if (state.stage in config.exclusiveStages) {
            if (state.exclusivePartner != NO_PARTNER) {
                store.releasePartner(state.exclusivePartner)
            }
            state.exclusive = false
            state.exclusivePartner = NO_PARTNER
        }
        state.stage = target
        state.lastInteractionDay = day
        emit(StageEvents.DEMOTED, state.chara, target.ordinal)
        return StageDemoteResult.Demoted(state.chara, from, target, reason)
    }
}
