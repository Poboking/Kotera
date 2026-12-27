/**
 * C 档：依赖 jvmMain 生成代码
 * FamilyFacade（samples/family/src/generated/kotlin/com/kotera/port/modfamily/generated/Family.kt；generated 仅经
 * jvmMain srcDir 接入）；依赖同模块 jvmMain 兄弟
 * FamilyDeclarations（samples/family/src/jvmMain/kotlin/com/kotera/port/modfamily/FamilyDeclarations.kt）；
 * DeathMarker（samples/family/src/jvmMain/kotlin/com/kotera/port/modfamily/growth/DeathMarking.kt）；
 * Mortality（samples/family/src/jvmMain/kotlin/com/kotera/port/modfamily/growth/Mortality.kt）；
 * ChildRoster（samples/family/src/jvmMain/kotlin/com/kotera/port/modfamily/roster/ChildRoster.kt）
 */
package com.kotera.port.modfamily.growth

import com.kotera.port.modapi.EntityId
import com.kotera.port.modapi.SettingsApi
import com.kotera.port.modapi.StorageApi
import com.kotera.port.modapi.get
import com.kotera.port.modapi.put
import com.kotera.port.modfamily.FamilyDeclarations
import com.kotera.port.modfamily.generated.FamilyFacade
import com.kotera.port.modfamily.roster.ChildRoster

/**
 * 成长推进的**规则与计数**：每拍现读的设置（`growthPerDay` / 死亡率千分比）、长年龄写路径，
 * 以及随存档走的成长拍数（[FamilyDeclarations.GROWTH_TICKS]）。
 *
 * 单独成类是因为它是「成长规则」这一变化理由的唯一落点：设置键改口径、年龄映射换语义、计数
 * 换存储键，都只动本类，不动日拍相位序（[DailyTick.step]）。设置面拒读时（整面未装配）在这里
 * 原样抛出 —— 本类不做默认值兜底（缺省属于声明/宿主快照）。
 */
internal class GrowthLedger(
    private val settings: SettingsApi,
    private val family: FamilyFacade,
    private val storage: StorageApi,
) {

    /** 已推进的成长拍数（随存档走，见 [reload] / [persist]）。 */
    var ticks: Long = 0L
        private set

    /** 本拍成长增量：每拍现读，中途改设置下一拍立即生效（不在 onLoad 缓存）。 */
    fun daysPerTick(): Long = settings.int(FamilyDeclarations.GROWTH_PER_DAY_KEY)

    /** 本拍死亡千分比；`<= 0` 由调用方判定为整拍零随机数消耗。 */
    fun mortalityPermille(): Int = settings.int(FamilyDeclarations.MORTALITY_PERMILLE_KEY).toInt()

    /** 在一名在册子嗣上推进 [days] 天（写路径只有这一处）。 */
    fun grow(child: EntityId, days: Long) {
        val view = family.of(child)
        view.age = view.age + days
    }

    /** 读档缝的还原点之一：计数直接由 [FamilyDeclarations.GROWTH_TICKS] 采纳，与名册同一口径。 */
    fun reload() {
        ticks = storage.get(FamilyDeclarations.GROWTH_TICKS)?.toLongOrNull() ?: 0L
    }

    /** 推进一拍计数（日拍末尾写盘前调用）。 */
    fun advanceTick() {
        ticks += 1L
    }

    /** 把成长计数落进 mod 存储（日拍末尾与 [FamilyMod.onDisable] 共用）。 */
    fun persist() {
        storage.put(FamilyDeclarations.GROWTH_TICKS, ticks.toString())
    }
}

/**
 * 成长日拍（引擎每游戏日跑的 `family.growth` 任务，[FamilyDeclarations.GROWTH] 声明 `everyDays = 1L`，
 * 由 FamilyMod.onEnable 绑定到 [step]）—— 家族系统**唯一被引擎自动推进的相位**。
 *
 * ## 相位序（ADR-015 D7，顺序是语义不是风格）
 *
 * 1. **读成长增量**（[GrowthLedger.daysPerTick]）—— 放在任何状态改动之前：设置面整面未装配时首读即抛，
 *    整拍不改任何状态；
 * 2. **reconcile**（[DeathMarker.reconcile]）—— 把「实体段已 RETIRED、名册还留着」的子嗣先摘掉；
 * 3. **读死亡千分比 → 抽样**（[Mortality.sample]）—— `<= 0` 时整拍零随机数消耗、零日志；
 * 4. **标死**（[DeathMarker.mark]）—— 抽中者只经唯一写路径落地；
 * 5. **成长**（每名在册子嗣 +growthPerDay 天，走 [GrowthLedger.grow]）；
 * 6. **写计数**（[FamilyDeclarations.GROWTH_TICKS] 落存储，存读档要对得上）；
 * 7. **继任清扫**（`runSuccessionSweep`，由 [afterTick] 注入）。
 *
 * 本类**只编排相位、不含规则**：设置怎么读、年龄怎么加、计数存哪，全在 [GrowthLedger]；抽谁死、
 * 怎么标死，全在 [Mortality] / [DeathMarker]。改任一规则都不该碰这个文件。
 *
 * reconcile 必须排在成长**之前**：否则死者会在被摘除前多涨一天（「已死却在涨年龄」的中间态）。
 * 抽样固定在 reconcile **之后**、成长**之前**：本拍刚被 ERB 标死的名册成员不进抽样集合，本拍被抽中的
 * 死者不再涨年龄。
 *
 * 继任清扫挂在日拍末尾而不是死亡当拍：引擎没有实体状态变更事件（见 mod-api EventApi/HookApi 面），
 * 且「死亡只记状态、下一拍结算」本身就是要保持的分层。
 */
internal class DailyTick(
    private val ledger: GrowthLedger,
    private val roster: ChildRoster,
    private val mortality: Mortality,
    private val death: DeathMarker,
    private val afterTick: () -> Unit,
) {

    /** 已推进的成长拍数（[GrowthLedger] 持有，这里只转发给载体与测试读数）。 */
    val ticks: Long get() = ledger.ticks

    /** 读档缝的还原点：见 [GrowthLedger.reload]。 */
    fun reload() = ledger.reload()

    /** 把成长计数落进 mod 存储（禁用与日拍末尾共用）。 */
    fun persistTicks() = ledger.persist()

    /** 推进一拍；相位序见类 KDoc（本函数只编排，不含分支语义）。 */
    fun step() {
        val growthPerDay = ledger.daysPerTick()
        death.reconcile()
        val doomed = mortality.sample(ledger.mortalityPermille(), roster.snapshot())
        var deceased = 0
        for (candidate in doomed) {
            if (death.mark(candidate)) deceased += 1
        }
        if (deceased > 0) mortality.logMarked(deceased)
        ledger.advanceTick()
        for (child in roster.live()) {
            ledger.grow(child, growthPerDay)
        }
        ledger.persist()
        afterTick()
    }
}
