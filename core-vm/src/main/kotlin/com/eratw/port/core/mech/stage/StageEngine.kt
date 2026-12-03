package com.eratw.port.core.mech.stage

/**
 * 关系阶段机的领域引擎：状态查询、门控、日界零互动衰减、互动事件喂入，
 * 迁移判定委托 [StageTransition]。本类不实现 SPI 接口，由 [StageMechanic] 壳层装配转发。
 */
internal class StageEngine(
    val store: StageStore,
    private val config: StageConfig,
    private val gateTable: StageGateTable,
    private val transition: StageTransition,
) {
    /** 最近一次日界的游戏日；直接 API 调用未带 day 时用它兜底。 */
    var currentDay: Int = 0

    fun stage(chara: Int): RelationStage = store.state(chara).stage

    fun snapshot(chara: Int): StageSnapshot = store.state(chara).toSnapshot()

    /** 门控：空表全放行；未登记 comId 不限制（见 [StageGateTable]）。 */
    fun canUse(chara: Int, comId: String): Boolean =
        gateTable.allows(store.state(chara).stage, comId)

    fun advance(chara: Int, reason: String, day: Int, partner: Int): StageAdvanceResult =
        transition.advance(chara, reason, day, partner)

    fun advanceTo(
        chara: Int,
        target: RelationStage,
        reason: String,
        day: Int,
        partner: Int,
    ): StageAdvanceResult = transition.advanceTo(chara, target, reason, day, partner)

    fun demote(chara: Int, reason: String, day: Int): StageDemoteResult =
        transition.demote(chara, reason, day)

    /**
     * 日界推进：长期零互动（距上次互动满 [StageConfig.idleDecayDays] 日）且阶段高于 STRANGER
     * 的角色降一阶；降阶后 [StageTransition] 会把互动计时刷新到当日，故每个衰减周期最多降一阶。
     */
    fun onDayTick(day: Int) {
        currentDay = day
        for (state in store.all()) {
            val idleDays = day - state.lastInteractionDay
            if (state.stage != RelationStage.STRANGER && idleDays >= config.idleDecayDays) {
                transition.demote(state.chara, StageEvents.REASON_IDLE_DECAY, day)
            }
        }
    }

    /** 宿主转发的角色事件：互动事件计入事件计数并刷新互动日。 */
    fun onCharaEvent(event: String, chara: Int, day: Int) {
        if (event == StageEvents.INTERACT) {
            store.recordEvent(chara, day)
        }
    }
}
