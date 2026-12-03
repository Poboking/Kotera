package com.eratw.port.core.world.danmaku

/**
 * 合体技触发条件的纯规则判定（无随机、无状态，便于逐条单测）。
 *
 * 条件顺序即失败原因的累积顺序：开关 → 人数 → 能量 → 契合 → 冷却 → 目标。
 * 全部满足才返回 eligible；任一不满足都在 [DanmakuComboEvaluation.failedConditions] 里逐条列出，
 * 调用方（战斗引擎 / 未来 W2.5 装配）可据此决定是否提示或拒绝。
 */
object DanmakuComboRules {

    /**
     * 判定某阵营在 [round] 回合能否释放合体技。
     *
     * @param state 阵营瞬时状态（存活人数 / 能量 / 契合度 / 上次释放回合）。
     * @param enemyAlive 敌方是否仍有存活目标。
     * @param round 当前回合号（从 1 开始）。
     * @param config 战斗参数。
     */
    fun evaluate(
        state: DanmakuComboState,
        enemyAlive: Boolean,
        round: Int,
        config: DanmakuBattleConfig,
    ): DanmakuComboEvaluation {
        val failed = buildList {
            if (!config.comboEnabled) add(DanmakuComboCondition.DISABLED)
            if (state.aliveCount < config.comboMinParticipants) add(DanmakuComboCondition.MIN_PARTICIPANTS)
            if (state.energy < config.comboEnergyRequired) add(DanmakuComboCondition.ENERGY)
            if (state.synergy < config.comboSynergyRequired) add(DanmakuComboCondition.SYNERGY)
            val last = state.lastTriggerRound
            if (last != null && round - last < config.comboCooldownRounds) {
                add(DanmakuComboCondition.COOLDOWN)
            }
            if (!enemyAlive) add(DanmakuComboCondition.TARGET_AVAILABLE)
        }
        return DanmakuComboEvaluation(eligible = failed.isEmpty(), failedConditions = failed)
    }
}
