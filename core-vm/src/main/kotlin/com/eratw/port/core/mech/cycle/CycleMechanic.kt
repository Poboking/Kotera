package com.eratw.port.core.mech.cycle

import com.eratw.port.core.mech.Mechanic
import com.eratw.port.core.mech.MechanicContext
import com.eratw.port.core.mech.MechanicSaveSection
import com.eratw.port.core.mech.MechanicTier

/**
 * 生理周期机制（M2 cycle，`CONTRACT-HIMERA-W2.md` §3-M2）。
 *
 * 职责边界：本类是 SPI 适配器 / 装配转发，领域语义收敛在 [CycleCalendar]（相位度量）、
 * [CyclePregnancy]（妊娠推进）、[CycleState]（状态表）与 [CycleSaveSection]（持久化）。
 *
 * 关键纪律：
 * - 受孕随机只走 [MechanicContext.rng]（每机制独立确定性流），**不消耗游戏 RNG**；
 * - 内容红线：[setAdult] 置 true 之前 [conceive] 恒 false，且在触碰 RNG / 任何计数之前短路，
 *   未成年分支零可达；本机制不写任何成人文本，[displayKey] 只是文案键（三语表归 W2.5 装配）；
 * - 妊娠到日只由 [isDue] 查询，生产事件由调度侧（W2.5）抛；[clearPregnancy] 供生产后复位。
 *
 * 宿主（M0，未合流）在会话装配完成后调 [onSessionStart]，日边界调 [onDayTick]；
 * 读档时宿主先把 [saveSection] 的字节 decode 进 [CycleState]，再调 [onSessionStart]。
 */
class CycleMechanic(
    private val config: CycleConfig = CycleConfig(),
) : Mechanic {

    override val id: String = ID
    override val displayKey: String = DISPLAY_KEY
    override val defaultTier: MechanicTier = MechanicTier.STANDARD

    private val state: CycleState = CycleState()
    override val saveSection: MechanicSaveSection = CycleSaveSection(state)

    private var ctx: MechanicContext? = null

    override fun onSessionStart(ctx: MechanicContext) {
        this.ctx = ctx
    }

    override fun onDayTick(ctx: MechanicContext, day: Int) {
        this.ctx = ctx
        for ((chara, entry) in state.entries()) {
            CyclePregnancy.advance(ctx, chara, entry, config, day)
        }
    }

    override fun onCharaEvent(ctx: MechanicContext, chara: Int, event: String) {
        this.ctx = ctx
        if (event == EVENT_SET_ADULT) {
            setAdult(chara, true)
        }
    }

    /** 查角色在全局日 [day] 的周期相位；首次查询惰性建立周期锚点。 */
    fun phase(chara: Int, day: Int): CyclePhase {
        val entry = state.anchor(chara, day)
        return CycleCalendar.phaseAt(config, entry.cycleAnchorDay, day)
    }

    /**
     * 受孕结算：成年前置 + 相位概率表（相位基础率 × 生育力系数），随机只走机制 RNG。
     *
     * 未成年或无会话上下文时 fail-closed 返回 false，且不调用 RNG、不写受孕计数。
     * 已妊娠时再次成功受孕不重置妊娠日（妊娠推进由日 tick 负责），只累加成功计数。
     */
    fun conceive(chara: Int, day: Int): Boolean {
        // 成年前置最先短路：未成年（或从未 setAdult）在触碰 RNG / 计数 / 锚点之前返回 false，零副作用。
        val entry = state.find(chara)
        val context = ctx
        if (entry == null || !entry.adult || context == null) return false

        val anchored = state.anchor(chara, day)
        val phase = CycleCalendar.phaseAt(config, anchored.cycleAnchorDay, day)
        val rate = config.effectiveRate(phase)
        val rolled = context.rng.nextDouble()
        val success = rolled < rate
        if (success) {
            anchored.conceptionCount += ONE_CALL
            if (!anchored.isPregnant) {
                anchored.pregnancyDay = CycleCharaState.PREGNANCY_START_DAY
                anchored.conceptionDay = day
            }
        }
        return success
    }

    /** 当前妊娠日；未妊娠返回 [CycleCharaState.NOT_PREGNANT]（-1）。 */
    fun pregnancyDay(chara: Int): Int =
        state.find(chara)?.pregnancyDay ?: CycleCharaState.NOT_PREGNANT

    /** 到日判定：妊娠中且全局日 [day] 距受孕日达到配置长度；生产事件由调度侧抛。 */
    fun isDue(chara: Int, day: Int): Boolean {
        val entry = state.find(chara) ?: return false
        return CyclePregnancy.isDue(entry, config, day)
    }

    /** 成年前置开关；缺省 false（未成年），只有显式置 true 后受孕分支才可达。 */
    fun setAdult(chara: Int, adult: Boolean) {
        state.get(chara).adult = adult
    }

    /** 受孕成功次数（未成年前置之前恒为 0）。 */
    fun conceptionCount(chara: Int): Int = state.find(chara)?.conceptionCount ?: ZERO_COUNT

    /** 调度侧处理完生产后调用，清空妊娠态与里程碑去重集合（W3 家族直建接线）。 */
    fun clearPregnancy(chara: Int) {
        val entry = state.find(chara) ?: return
        CyclePregnancy.clear(entry)
    }

    companion object {
        const val ID = "mech.cycle"
        const val DISPLAY_KEY = "mech.cycle.display"

        /** 妊娠跨里程碑事件；arg = 里程碑妊娠日（Int）。 */
        const val EVENT_MILESTONE = "mech.cycle.milestone"

        /** 角色成年前置事件名（宿主可经 [onCharaEvent] 触发，等价于 [setAdult]）。 */
        const val EVENT_SET_ADULT = "mech.cycle.setAdult"

        private const val ONE_CALL = 1
        private const val ZERO_COUNT = 0
    }
}
