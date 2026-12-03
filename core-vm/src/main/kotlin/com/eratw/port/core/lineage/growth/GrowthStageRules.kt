package com.eratw.port.core.lineage.growth

import com.eratw.port.core.lineage.LineageStage

/**
 * 成长阶段与四里程碑规则（`CONTRACT-HIMERA-W3` §2-L3.1）。
 *
 * 本路是**新能力**：契约只规定四段年龄区间与四个里程碑日，未给反编译 C# 锚点
 * （eraTW 原版没有「家族子嗣 60 天成长」这一独立机制），故阶段边界与里程碑日严格照契约，
 * 日增量 / 原型距离等数值由本路在 [GrowthDailyConfig] 与 [GrowthArchetype] 内定义并在 KDoc 注明。
 *
 * 阶段枚举复用 L0.1 的 [LineageStage]，本文件**不另造第二套阶段枚举**；[LineageStage.DEAD]
 * 是终态，不参与年龄映射（[stageFor] 永远不会返回 DEAD）。
 */
object GrowthStageRules {

    /** 婴儿档下界（含）。 */
    const val INFANT_MIN_DAY: Int = 0

    /** 婴儿档上界（含）：0-14 天。 */
    const val INFANT_MAX_DAY: Int = 14

    /** 幼女档下界（含）：15-29 天。 */
    const val JUVENILE_MIN_DAY: Int = 15

    /** 幼女档上界（含）。 */
    const val JUVENILE_MAX_DAY: Int = 29

    /** 少女档下界（含）：30-44 天。 */
    const val MAIDEN_MIN_DAY: Int = 30

    /** 少女档上界（含）。 */
    const val MAIDEN_MAX_DAY: Int = 44

    /** 成年档下界（含）：45 天起。 */
    const val ADULT_MIN_DAY: Int = 45

    /** 抓周里程碑：出生后第 7 天（婴儿档内）。 */
    const val ZHUAZHOU_DAY: Int = 7

    /** 种族觉醒里程碑：第 30 天（少女档起点）。 */
    const val RACE_AWAKENING_DAY: Int = 30

    /** 撞见里程碑：第 44 天（少女档最后一天）。 */
    const val ENCOUNTER_DAY: Int = 44

    /** 成人礼里程碑：第 45 天（成年档起点，触发后 [GrowthState.adult] 置真）。 */
    const val COMING_OF_AGE_DAY: Int = 45

    /**
     * 按年龄天数映射阶段（契约判据①）。
     *
     * 边界闭区间与 [LineageStage] 枚举名义区间一致：14→INFANT、15→JUVENILE、
     * 29→JUVENILE、30→MAIDEN、44→MAIDEN、45→ADULT。
     *
     * @throws IllegalArgumentException 年龄为负（非法输入 fail-closed，不静默夹到 0）。
     */
    fun stageFor(ageDays: Int): LineageStage {
        require(ageDays >= INFANT_MIN_DAY) { "年龄天数不能为负（实际 $ageDays）" }
        return when {
            ageDays <= INFANT_MAX_DAY -> LineageStage.INFANT
            ageDays <= JUVENILE_MAX_DAY -> LineageStage.JUVENILE
            ageDays <= MAIDEN_MAX_DAY -> LineageStage.MAIDEN
            else -> LineageStage.ADULT
        }
    }

    /** 该年龄当天是否落在某个里程碑日；无则 null。 */
    fun milestoneAt(ageDays: Int): GrowthMilestone? =
        GrowthMilestone.entries.firstOrNull { it.day == ageDays }
}

/**
 * 四里程碑定义（契约 §2-L3.1）。
 *
 * 每个里程碑对应一个独立事件 id，经 L0.1 的 `LineageEventSink.emit(eventId, chara, arg)` 抛出；
 * `arg` 统一为触发时的年龄天数。事件只描述事实，演出 / 文案归装配层与后续波次。
 *
 * @property day 触发年龄日（含当天，日推进循环逐日命中）。
 * @property eventId 走 [com.eratw.port.core.lineage.LineageEventSink] 的事件名。
 */
enum class GrowthMilestone(val day: Int, val eventId: String) {
    /** 抓周（day 7）。 */
    ZHUAZHOU(GrowthStageRules.ZHUAZHOU_DAY, "lineage.growth.zhuazhou"),

    /** 种族觉醒（day 30）。 */
    RACE_AWAKENING(GrowthStageRules.RACE_AWAKENING_DAY, "lineage.growth.race_awakening"),

    /** 撞见（day 44）。 */
    ENCOUNTER(GrowthStageRules.ENCOUNTER_DAY, "lineage.growth.encounter"),

    /** 成人礼（day 45）；触发即成年，供 M2/M5 等成年前置机制读取。 */
    COMING_OF_AGE(GrowthStageRules.COMING_OF_AGE_DAY, "lineage.growth.coming_of_age"),
    ;
}
