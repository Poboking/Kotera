package com.eratw.port.core.mech.stage

import com.eratw.port.core.mech.Mechanic
import com.eratw.port.core.mech.MechanicContext
import com.eratw.port.core.mech.MechanicSaveSection
import com.eratw.port.core.mech.MechanicTier

/**
 * 关系阶段机制（CONTRACT-HIMERA-W2.md §3-M3，lane M3 stage）。
 *
 * 六阶 [RelationStage]：STRANGER / ACQUAINTANCE / FRIEND / CRUSH / LOVER / BONDED；
 * 升阶 = 双轴阈值（好感/亲密）+ 事件计数 + 冷却，降阶 = 长期零互动衰减，独占标记见
 * [StageConfig.exclusiveStages] 与 [StageAdvanceResult.Blocked] 的 [StageBlockReason.EXCLUSIVE_CONFLICT]。
 *
 * 本类是 SPI 壳层：只做装配与转发，领域语义在 [StageEngine] / [StageTransition] / [StageStore]。
 * 纯 JVM、无 Android API、无 `kotlin.random`、无静态可变全局；状态全部挂在实例的 [store] 上。
 * 持久化走 [saveSection]（宿主侧车 `mech.bin`），不碰 `core/save` 目录下的全局存档结构。
 *
 * 注意：`advance(chara, reason)` 两参形式的 `day` 取最近一次 `onDayTick` 的游戏日（未回调过为 0）；
 * 需要显式指定日（测试/非日界调用）用带 `day` 的重载参数。`partner` 缺省 `-1` 表示伙伴未指定，
 * 此时独占冲突检测跳过（无法判定与谁冲突）；W2.5 装配应传入真实伙伴角色下标。
 */
class StageMechanic(
    val config: StageConfig = StageConfig(),
    gateTable: StageGateTable = StageGateTable.EMPTY,
) : Mechanic {
    /** 状态账本（测试与 [StageSaveSection] 共用；生产装配经 [saveSection] 持久化）。 */
    internal val store: StageStore = StageStore()

    private val transition: StageTransition = StageTransition(store, config) { eventId, chara, arg ->
        context?.emit(eventId, chara, arg)
    }

    private val engine: StageEngine = StageEngine(store, config, gateTable, transition)

    private var context: MechanicContext? = null

    override val id: String = ID
    override val displayKey: String = DISPLAY_KEY
    override val defaultTier: MechanicTier = MechanicTier.STANDARD
    override val saveSection: MechanicSaveSection = StageSaveSection(this)

    override fun onSessionStart(ctx: MechanicContext) {
        context = ctx
        engine.currentDay = ctx.day
    }

    override fun onDayTick(ctx: MechanicContext, day: Int) {
        context = ctx
        engine.onDayTick(day)
    }

    override fun onCharaEvent(ctx: MechanicContext, chara: Int, event: String) {
        context = ctx
        engine.onCharaEvent(event, chara, ctx.day)
    }

    /** 取角色当前阶段；从未出现的角色返回 [RelationStage.STRANGER]。 */
    fun stage(chara: Int): RelationStage = engine.stage(chara)

    /**
     * 门控查询：[StageGateTable] 空表（关态）全放行；已登记 comId 需当前阶段达到最低阶。
     * 未登记的 comId 不限制。
     */
    fun canUse(chara: Int, comId: String): Boolean = engine.canUse(chara, comId)

    /**
     * 升一阶（契约 API）。[reason] 为审计标签（如事件 id），进结果但不持久化。
     * [day] 缺省取最近日界；[partner] 为独占伙伴下标，`-1` = 未指定。
     */
    fun advance(
        chara: Int,
        reason: String,
        day: Int = DAY_USE_CURRENT,
        partner: Int = NO_PARTNER,
    ): StageAdvanceResult {
        val effectiveDay = if (day == DAY_USE_CURRENT) engine.currentDay else day
        return engine.advance(chara, reason, effectiveDay, partner)
    }

    /** 显式目标阶升阶；越级（非紧邻下一阶）返回 [StageBlockReason.SKIP_LEVEL]。 */
    fun advanceTo(
        chara: Int,
        target: RelationStage,
        reason: String,
        day: Int = DAY_USE_CURRENT,
        partner: Int = NO_PARTNER,
    ): StageAdvanceResult {
        val effectiveDay = if (day == DAY_USE_CURRENT) engine.currentDay else day
        return engine.advanceTo(chara, target, reason, effectiveDay, partner)
    }

    /** 降一阶（契约 API）；触底 [RelationStage.STRANGER] 返回 [StageBlockReason.AT_FLOOR]，不出现负阶。 */
    fun demote(chara: Int, reason: String, day: Int = DAY_USE_CURRENT): StageDemoteResult {
        val effectiveDay = if (day == DAY_USE_CURRENT) engine.currentDay else day
        return engine.demote(chara, reason, effectiveDay)
    }

    /** 只读快照（契约 API）。 */
    fun snapshot(chara: Int): StageSnapshot = engine.snapshot(chara)

    companion object {
        /** 机制全局唯一 id（与 [StageSaveSection.sectionId] 同值）。 */
        const val ID: String = "mech.stage"

        /** 文案表键（三语条目归 W2.5/UI 接线，本路文件面不含 app 文案表）。 */
        const val DISPLAY_KEY: String = "mech.stage.display"

        /** `day` 缺省哨兵：用引擎最近日界，避免与合法游戏日 0 冲突。 */
        const val DAY_USE_CURRENT: Int = Int.MIN_VALUE
    }
}
