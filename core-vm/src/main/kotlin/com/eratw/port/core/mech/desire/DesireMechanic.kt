package com.eratw.port.core.mech.desire

import com.eratw.port.core.mech.Mechanic
import com.eratw.port.core.mech.MechanicContext
import com.eratw.port.core.mech.MechanicSaveSection
import com.eratw.port.core.mech.MechanicTier
import kotlin.math.roundToInt

/**
 * 欲望四轴机制（CONTRACT-HIMERA-W2.md §3-M1，lane M1 desire）。
 *
 * 四轴 [DesireAxis]：欲情 / 不满 / 依存 / 羞耻，内部 0..1000。
 *
 * ## 语义落点
 * - [add]：按档位 [MechanicTier.weightScale] 缩放增量 → 钳制到 0..1000 →
 *   来源标签进每角色环形账（最近 [DesireConfig.ledgerCapacity] 条）→ 评估交叉峰值。
 * - 日衰减：[applyDailyDecay] 对四轴按 [DesireConfig] 独立系数做乘法衰减（向下取整）；
 *   [onDayTick] 遍历本机制见过的全部角色。
 * - 交叉项：欲情与不满同时达到阈值时**边沿触发**一次 `mech.desire.peak`
 *   （emit 的 arg = 当前欲情值），只描述事实、不决定演出内容；持续高位不重复抛，
 *   回落跌破阈值后清除边沿标记，可再次触发。
 * - 持久化：走 SPI [MechanicSaveSection]（[saveSection]），不自建容器、不写 SaveData。
 *
 * ## 档位与装配
 * 档位经构造参数注入（SPI [Mechanic] 无 tier 字段，装配归 W2.5）。
 * [MechanicTier.NONE] 下不建任何状态、[saveSection] 为 null、所有回调与读写均 no-op、零 emit。
 *
 * ## 上下文
 * [add] 签名按契约不带 ctx；机制在 [onSessionStart] 保存宿主注入的 [MechanicContext]，
 * 峰值事件经它抛出。若会话开始前调用 [add]，状态照常更新但事件暂不抛（W2.5 装配保证先 start）。
 */
class DesireMechanic(
    private val tier: MechanicTier,
    private val config: DesireConfig = DesireConfig.DEFAULT,
) : Mechanic {

    override val id: String = ID
    override val displayKey: String = DISPLAY_KEY
    override val defaultTier: MechanicTier = MechanicTier.STANDARD

    private val active: Boolean = tier != MechanicTier.NONE
    private val axisState: DesireAxisState? = if (active) DesireAxisState() else null
    private val ledger: DesireLedger? = if (active) DesireLedger(config.ledgerCapacity) else null
    private var sessionCtx: MechanicContext? = null

    override val saveSection: MechanicSaveSection? =
        axisState?.let { state ->
            ledger?.let { book -> DesireSaveSection(state, book) }
        }

    override fun onSessionStart(ctx: MechanicContext) {
        if (!active) return
        sessionCtx = ctx
    }

    override fun onDayTick(ctx: MechanicContext, day: Int) {
        if (!active) return
        sessionCtx = ctx
        val state = axisState ?: return
        for (chara in state.knownCharas()) {
            applyDailyDecay(chara)
        }
    }

    override fun onTurnTick(ctx: MechanicContext) {
        if (active) sessionCtx = ctx
    }

    override fun onCharaEvent(ctx: MechanicContext, chara: Int, event: String) {
        if (active) sessionCtx = ctx
    }

    /** 读某角色某轴当前值（0..1000）；NONE 档恒 0。 */
    fun value(chara: Int, axis: DesireAxis): Int =
        axisState?.value(chara, axis) ?: DesireConfig.AXIS_MIN

    /**
     * 施加一次轴增量。
     *
     * @param delta 原始增量（正/负均可）；经档位系数缩放后钳制到 0..1000
     * @param source 来源标签，进环形账取证；机制不解释其语义
     */
    fun add(chara: Int, axis: DesireAxis, delta: Int, source: String) {
        val state = axisState ?: return
        val book = ledger ?: return
        val scaled = (delta.toDouble() * tier.weightScale).roundToInt()
        state.add(chara, axis, scaled)
        book.append(
            chara,
            DesireSourceEntry(
                axis = axis,
                appliedDelta = scaled,
                source = source,
                seq = book.nextSeq(chara),
            ),
        )
        evaluatePeak(chara)
    }

    /** 取某角色来源账快照（按追加顺序，最多 [DesireConfig.ledgerCapacity] 条）；NONE 档空表。 */
    fun ledger(chara: Int): List<DesireSourceEntry> =
        ledger?.snapshot(chara) ?: emptyList()

    /** 该角色当前是否处于交叉峰值态（已抛过事件的边沿标记）。 */
    fun peakActive(chara: Int): Boolean =
        axisState?.isPeakActive(chara) ?: false

    /**
     * 对单个角色执行一次日衰减（四轴独立系数，向下取整）。
     * 衰减只减不增；峰值态若因衰减跌破阈值则清除边沿标记，允许下次重新触发。
     */
    fun applyDailyDecay(chara: Int) {
        val state = axisState ?: return
        for (axis in DesireAxis.entries) {
            val current = state.value(chara, axis)
            if (current == DesireConfig.AXIS_MIN) continue
            val decayed = (current.toDouble() * (RATE_ONE - config.decayRate(axis))).toInt()
            state.setValue(chara, axis, decayed)
        }
        evaluatePeak(chara)
    }

    /** 评估交叉峰值：上升沿抛事件，回落清除标记；持续高位不重复抛。 */
    private fun evaluatePeak(chara: Int) {
        val state = axisState ?: return
        val desire = state.value(chara, DesireAxis.DESIRE)
        val frustration = state.value(chara, DesireAxis.FRUSTRATION)
        val crossed = desire >= config.peakDesireThreshold &&
            frustration >= config.peakFrustrationThreshold
        val wasActive = state.isPeakActive(chara)
        when {
            crossed && !wasActive -> {
                state.setPeakActive(chara, true)
                sessionCtx?.emit(EVENT_PEAK, chara, desire)
            }
            !crossed && wasActive -> state.setPeakActive(chara, false)
            else -> Unit
        }
    }

    companion object {
        /** 机制全局 id（与 SPI 段 id 同值）。 */
        const val ID = "mech.desire"

        /** 文案表键（三语由 W2.5 装配接入；本波不写玩家可见文案）。 */
        const val DISPLAY_KEY = "mech.desire.display"

        /** 交叉峰值事件 id（只描述事实，不决定演出）。 */
        const val EVENT_PEAK = "mech.desire.peak"

        private const val RATE_ONE = 1.0
    }
}
