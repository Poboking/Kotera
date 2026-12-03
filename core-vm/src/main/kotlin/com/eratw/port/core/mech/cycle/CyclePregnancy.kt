package com.eratw.port.core.mech.cycle

import com.eratw.port.core.mech.MechanicContext

/**
 * 妊娠日推进状态机（M2 cycle）。
 *
 * 每日 tick 让妊娠日 +1；跨入配置的里程碑日时抛一次 `mech.cycle.milestone`（arg = 妊娠日）。
 * 同一全局游戏日重复 tick 幂等（[CycleCharaState.lastTickGameDay] 守卫），里程碑集合持久化去重，
 * 因此「每个里程碑只抛一次 / 每日至多一次推进」。到日判定 [isDue] 只查询，生产事件由调度侧（W2.5）抛。
 */
internal object CyclePregnancy {

    /**
     * 推进单个角色的妊娠日。
     *
     * @param day 本次 tick 的全局游戏日；与上次相同则直接返回（重复回调幂等）。
     */
    fun advance(
        ctx: MechanicContext,
        chara: Int,
        state: CycleCharaState,
        config: CycleConfig,
        day: Int,
    ) {
        if (!state.isPregnant) return
        if (state.lastTickGameDay == day) return
        state.lastTickGameDay = day

        state.pregnancyDay += ONE_DAY
        val reached = state.pregnancyDay
        if (reached in config.pregnancy.milestoneDays && state.emittedMilestones.add(reached)) {
            ctx.emit(CycleMechanic.EVENT_MILESTONE, chara, reached)
        }
    }

    /**
     * 到日判定：妊娠中且全局日 [day] 距受孕日达到 [CycleConfig.PregnancyConfig.lengthDays]。
     *
     * 正常流程受孕日在受孕时写入；若旧档缺受孕日（[CycleCharaState.UNSET_DAY]），回退用 tick 计数兜底。
     */
    fun isDue(state: CycleCharaState, config: CycleConfig, day: Int): Boolean {
        if (!state.isPregnant) return false
        val lengthDays = config.pregnancy.lengthDays
        return if (state.conceptionDay == CycleCharaState.UNSET_DAY) {
            state.pregnancyDay >= lengthDays
        } else {
            day - state.conceptionDay >= lengthDays
        }
    }

    /** 调度侧处理完生产后调用，清空妊娠态与里程碑去重集合（W3 家族直建接线）。 */
    fun clear(state: CycleCharaState) {
        state.pregnancyDay = CycleCharaState.NOT_PREGNANT
        state.conceptionDay = CycleCharaState.UNSET_DAY
        state.emittedMilestones.clear()
    }

    private const val ONE_DAY = 1
}
