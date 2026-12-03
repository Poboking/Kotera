package com.eratw.port.core.lineage.growth

import com.eratw.port.core.lineage.LineageStage

/**
 * 单个子嗣的成长运行期状态（实例状态，挂在 [GrowthProcessor] 内，禁止静态可变全局）。
 *
 * 字段全部可序列化进 growth 快照（见 [GrowthPayload]）：读档续算必须恢复
 * `lastDay` / [vector] / [adult] / 已触发里程碑集合，否则会重复抛事件或丢向量。
 *
 * @property chara 子嗣运行期 id（与 L0.1 `LineageNode.id` 同一身份空间，装配层负责映射）。
 * @property birthDay 出生游戏日（非负）。
 * @property lastDay 已推进到的最后一个游戏日；`advanceTo` 只处理 `lastDay+1..targetDay`。
 * @property vector 当前三维向量。
 * @property adult 是否已行成人礼（day 45 里程碑触发后置真；之前恒 false，供 M2/M5 前置）。
 * @property bornEmitted 出生事件是否已抛（幂等标记，重放不重复抛）。
 * @property firedMilestones 已抛里程碑的年龄日集合（[GrowthMilestone.day]）。
 * @property stage 当前阶段快照（与 [GrowthStageRules.stageFor] 同步）。
 */
data class GrowthState(
    val chara: Int,
    var birthDay: Int,
    var lastDay: Int,
    var vector: GrowthVector,
    var adult: Boolean,
    var bornEmitted: Boolean,
    val firedMilestones: MutableSet<Int>,
    var stage: LineageStage,
) {
    init {
        require(chara > 0) { "子嗣 id 必须为正数（实际 $chara）" }
        require(birthDay >= 0) { "出生日不能为负（实际 $birthDay）" }
        require(lastDay >= birthDay) { "最后推进日 $lastDay 不能早于出生日 $birthDay" }
    }

    /** 某里程碑日是否已触发。 */
    fun hasFired(milestoneDay: Int): Boolean = milestoneDay in firedMilestones
}
