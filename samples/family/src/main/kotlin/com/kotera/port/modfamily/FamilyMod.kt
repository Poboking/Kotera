/**
 * C 档：引 mod-api jvmMain 的 EraMod（mod-api/src/jvmMain/kotlin/com/kotera/port/modapi/EraMod.kt）；
 * ModContext（mod-api/src/jvmMain/kotlin/com/kotera/port/modapi/ModContext.kt）；依赖 jvmMain 生成代码
 * FamilyFacade（samples/family/src/generated/kotlin/com/kotera/port/modfamily/generated/Family.kt；generated 仅经
 * jvmMain srcDir 接入）；依赖同模块 jvmMain 兄弟
 * FamilyApi（samples/family/src/jvmMain/kotlin/com/kotera/port/modfamily/FamilyApi.kt）；
 * advanceOneDay（samples/family/src/jvmMain/kotlin/com/kotera/port/modfamily/FamilyDailyTick.kt）；
 * FamilyDeclarations（samples/family/src/jvmMain/kotlin/com/kotera/port/modfamily/FamilyDeclarations.kt）；
 * LineageApi（samples/family/src/jvmMain/kotlin/com/kotera/port/modfamily/LineageApi.kt）；DailyTick、
 * GrowthLedger（samples/family/src/jvmMain/kotlin/com/kotera/port/modfamily/growth/DailyTick.kt）；
 * DeathMarker（samples/family/src/jvmMain/kotlin/com/kotera/port/modfamily/growth/DeathMarking.kt）；
 * Mortality（samples/family/src/jvmMain/kotlin/com/kotera/port/modfamily/growth/Mortality.kt）；
 * ChildRegistration（samples/family/src/jvmMain/kotlin/com/kotera/port/modfamily/roster/ChildRegistration.kt）；
 * ChildRoster（samples/family/src/jvmMain/kotlin/com/kotera/port/modfamily/roster/ChildRoster.kt）；
 * chooseSuccessor（samples/family/src/jvmMain/kotlin/com/kotera/port/modfamily/succession/HeirSelection.kt）；
 * SuccessionView（samples/family/src/jvmMain/kotlin/com/kotera/port/modfamily/succession/RosterSnapshot.kt）；
 * runSuccessionSweep（samples/family/src/jvmMain/kotlin/com/kotera/port/modfamily/succession/SuccessionSweep.kt）
 */
package com.kotera.port.modfamily

import com.kotera.port.modapi.EntityId
import com.kotera.port.modapi.EraMod
import com.kotera.port.modapi.SuccessionBridge
import com.kotera.port.modapi.SuccessionCapable
import com.kotera.port.modapi.ModContext
import com.kotera.port.modapi.bind
import com.kotera.port.modapi.remove
import com.kotera.port.modfamily.generated.FamilyFacade
import com.kotera.port.modfamily.growth.DailyTick
import com.kotera.port.modfamily.growth.GrowthLedger
import com.kotera.port.modfamily.growth.DeathMarker
import com.kotera.port.modfamily.growth.Mortality
import com.kotera.port.modfamily.roster.ChildProjection
import com.kotera.port.modfamily.roster.ChildRegistration
import com.kotera.port.modfamily.roster.ChildRoster
import com.kotera.port.modfamily.succession.SuccessionView
import com.kotera.port.modfamily.succession.runSuccessionSweep

/**
 * 家族 Mod 入口 —— 本仓**第一个真实的 [EraMod] 实现**（§23.2 F1 的受验体，K5 的起点）。
 *
 * ## 本类只做三件事
 *
 * 装配（[onLoad] 建各相位对象并接线）、生命周期转发（五回调）、公开取值面（[state] / [presentedChildren] /
 * [rosterGeneration] / [successionView] / [api]）。**业务分支一条都不留**：
 *
 * | 语义 | 落点 |
 * |---|---|
 * | 在册名册与写穿（[FamilyDeclarations.CHILD_IDS] 唯一写路径） | [ChildRoster] |
 * | 登记三步写（建实体 → 写身份 → 挂父边） | [ChildRegistration] |
 * | 登场/退场/世代校验 | [ChildProjection] |
 * | 日拍相位序（reconcile → 抽样 → 标死 → 长年龄 → 写计数 → 继任清扫） | [DailyTick] |
 * | 死亡千分比抽样（零随机数消耗契约） | [Mortality] |
 * | 标死唯一写路径（A1/A2/C 共用） | [DeathMarker] / [markDeceased] |
 * | 继任选择与结算 | [chooseSuccessor] / [SuccessionSweep] |
 *
 * ## 它存在的架构意义
 *
 * 审计的首要事实是「RT2 全链生产 0 可达」，其中一个具体形状是：EraMod 实现类在 src/main 内 **0 个** ——
 * 整台宿主从来没有被一个真实的 mod 驱动过。本类把这个 0 变成 1，并当场验证 §23.0 追加裁定 1：
 * **main 里只 import com.kotera.port.modapi 与本模块自己的包，一个 core 包都不许出现**。引擎内部进不来不是
 * 靠审查者盯，是靠 `samples/family/build.gradle.kts` 的依赖方向编译期拦着。
 *
 * ## 业务代码里看不到 .raw（P1-6 ② 的验收形状）
 *
 * 存一个父引用要走 `child.father = father`，位编码的包装/解包只发生在生成的视图内部 ⇒ mod 作者写的是
 * 类型，不是 Long；生成视图自身也走 `EntityApi.getRef/setRef`，整条 mod 侧链 0 个 `.raw`。
 *
 * ## 子嗣名单的持久真源
 *
 * 真源是 mod 存储键 [FamilyDeclarations.CHILD_IDS]；进程内写穿缓存由 [ChildRoster] 持有，读档时逐 id 经
 * 实体面 exists 校验（EntityStore 是身份权威源，幽灵 id 不进名册）。时序上不能只靠 [onLoad]：宿主保证
 * 侧车恢复发生在首轮 onLoad/onEnable **之后**、[onSaveLoaded] **之前**，故 onLoad 那一刻读到的存储可能是空。
 *
 * ## 生命周期纪律（§18.4）与实例状态
 *
 * [onLoad] 不得改实体结构；[onEnable] 才注册任务；[onDisable] / [onUnload] 的注册撤销交还给宿主
 * （生产宿主在 onDisable 之前经注册收集器批量撤销本包全部注册项；台架 `disable()` 只裸调 onDisable
 * 不代撤）。实例级可变状态只有 [enabled] 与装配引用；名册 / 投射快照 / 成长计数分居 [ChildRoster] /
 * [ChildProjection] / [DailyTick]（铁律 4 无静态可变全局）。[onUnload] 只清空名册与投射快照
 * （[ChildRoster.clear] / [ChildProjection.clear]）；成长计数不在此清——[onDisable] 已
 * [DailyTick.persistTicks] 落进 mod 存储，实例卸载后随对象回收，再次 [onLoad] / [onSaveLoaded]
 * 由 [DailyTick.reload] 从存储还原（宿主对同 packageId 重复装载硬失败，卸载后实例不重用）。
 *
 * clean 语义（§18.7）：本 mod 不复刻任何官方 bug；它只经 API 边界参与，不执行 ERB 操作码。
 *
 * 宿主未在 [onLoad] 前注入按包设置快照时，设置面照其口径整面抛 `UnsupportedOperationException`；
 * 本包**不做默认值兜底**：默认值属于声明/宿主快照，否则「没装配」会被伪装成「按缺省跑」。
 */
class FamilyMod : EraMod, SuccessionCapable {

    private lateinit var context: ModContext
    private lateinit var family: FamilyFacade
    private lateinit var rosterView: ChildRoster
    private lateinit var projection: ChildProjection
    private lateinit var registration: ChildRegistration
    private lateinit var tick: DailyTick
    private lateinit var marker: DeathMarker

    private var enabled = false
    /** 诊断与测试用：本 mod 看到的生命周期计数（不暴露引擎内部类型）。 */
    val state: FamilyModState
        get() = FamilyModState(enabled, tick.ticks, rosterView.size)

    /** 当前已登场的子嗣数（只数在册的投射，不含已退场者）。 */
    val presentedChildren: Int get() = projection.size

    /** 经公开面读当前行排列世代；mod 只把它当缓存有效性凭据，不当业务时间。 */
    val rosterGeneration: Long get() = context.roster.rosterGeneration

    /**
     * 继任选择所需的只读状态快照，**内部接线面**：只给同包顶层扩展 [chooseSuccessor]、继任清扫与
     * [FamilyApi] 使用。选择不读写本类的可变状态、只由「设置 + 在册子嗣 + 实体面」组合出来。
     * `children` 复制一份，避免选择期间集合被改动。未 [onLoad] 前读它会抛
     * `UninitializedPropertyAccessException`，与本类其余方法一致。
     */
    internal val successionView: SuccessionView
        get() = SuccessionView(
            context.settings,
            rosterView.snapshot(),
            context.entities,
            family,
            context.logger,
            context.storage,
        )

    /** 内部接线面：[markDeceased] 扩展的唯一依赖（标死写路径不对外暴露）。 */
    internal val deathMarker: DeathMarker get() = marker

    /** 作者面（ADR-015 S3）：手动继任的候选查询 + 显式指定/取消。 */
    val api: FamilyApi
        get() = FamilyApi { successionView }

    /**
     * 壳层继任桥（ADR-015 S3 / 铁律 11）：设置页只经 [SuccessionBridge] 的七个纯 JVM 方法
     * 读值与下动作 —— 宿主不再需要认识作者面与声明常量（app 生产源集对业务包 0 import 的物理
     * 隔断靠这条窄契约成立）。七个方法落在文件级私有类 [FamilySuccessionBridge] 里，本类
     * 函数数不变（类函数阈值贴顶，见 detekt TooManyFunctions）。
     *
     * 两件依赖以取值函数注入：模式原文（设置面未装配 = null）与作者面视图（未 [onLoad] = null）。
     * 每次读值都现场取视图、不缓存候选 —— 与作者面「每次取新建」口径一致。
     * 安全边界：未 [onLoad] 或设置面未装配时一律返回 null / 空 / false（壳层探测先于业务装配，
     * 不能抛；设置面未注入时 `enumName` 自身抛 `UnsupportedOperationException`，这里按「无值」
     * 处理，壳层探测不该把装配期异常带到页边界）。
     */
    override val successionBridge: SuccessionBridge = FamilySuccessionBridge(
        modeReader = {
            if (!::context.isInitialized) {
                null
            } else {
                runCatching { context.settings.enumName(FamilyDeclarations.SUCCESSION_MODE_KEY) }
                    .getOrNull()
            }
        },
        apiReader = {
            val ready = ::context.isInitialized && ::rosterView.isInitialized && ::family.isInitialized
            if (ready) api else null
        },
    )

    /**
     * 作者面：血统登记（S1 并入）。只依赖实体 / 存储 / 随机三个窄接口，既不持载体也不读设置，
     * 与 [api] 同款「每次取新建」的无状态视图。
     */
    val lineage: LineageApi
        get() = LineageApi(context.entities, context.storage, context.rng)

    override fun onLoad(context: ModContext) {
        this.context = context
        this.family = FamilyFacade(context.entities)
        val roster = ChildRoster(context.entities, context.storage)
        rosterView = roster
        projection = ChildProjection(context.roster)
        registration = ChildRegistration(context.settings, family, context.relationships, roster)
        marker = DeathMarker(context.entities, roster, context.logger)
        tick = DailyTick(
            ledger = GrowthLedger(context.settings, family, context.storage),
            roster = roster,
            mortality = Mortality(context.entities, family, context.rng, context.logger),
            death = marker,
            afterTick = { runSuccessionSweep(successionView) },
        )
        // onLoad 只拿入口、不碰实体结构（§18.4）。计数与名单先按此刻的存储试还原：
        // 新会话/同世界重启时它已在；生产读档缝里侧车恢复晚于本轮 ⇒ 真正的还原点是 onSaveLoaded。
        tick.reload()
        roster.reload()
    }

    /**
     * 读档缝的还原点：此时存档的实体段与 mod 存储段都已就位（宿主保证侧车恢复晚于首轮
     * [onLoad] / [onEnable]、早于本回调），故 [onLoad] 读到的存储可能是空 —— **所有随存档走的实例状态
     * 都必须在这里重建**，不能只靠 [onLoad] 试还原一次。否则日拍会在下一拍把尚未还原的计数从 0 写回，
     * 覆盖存档真值（与生产 `adoptSeedFromSave` 的「从存档采纳」相反）。
     */
    override fun onSaveLoaded() {
        rosterView.reload()
        tick.reload()
    }

    /**
     * 新局：清血统世界种子 ⇒ 下一名子嗣登记时重派（基因种子随世界换代）。
     * 名册与成长计数不清：它们由存档生命周期负责，新局本就没有旧档。
     */
    override fun onNewGame() {
        context.storage.remove(FamilyDeclarations.WORLD_SEED)
    }

    override fun onEnable() {
        enabled = true
        context.jobs.bind(FamilyDeclarations.GROWTH) { advanceOneDay() }
    }

    override fun onDisable() {
        enabled = false
        // 注册项由宿主统一撤销；这里只把成长计数落进 mod 存储（禁用后数据必须还在，§18.6）。
        tick.persistTicks()
    }

    override fun onUnload() {
        rosterView.clear()
        projection.clear()
    }

    /** 登记一个孩子；见 [ChildRegistration.adopt]（建实体必须是第一步）。 */
    fun adoptChild(title: String, father: EntityId?): EntityId = registration.adopt(title, father)

    /** F2 登场：见 [ChildProjection.present]。返回瞬时 charIndex，禁止落存储/写存档/当业务主键。 */
    fun presentChild(child: EntityId): Int = projection.present(child)

    /** F2 用前换 CHARA：见 [ChildProjection.charIndexOf]（世代过期或未登场一律 -1）。 */
    fun charIndexOfPresentedChild(child: EntityId): Int = projection.charIndexOf(child)

    /** F2 退场：见 [ChildProjection.withdraw]。 */
    fun withdrawChild(child: EntityId): Boolean = projection.withdraw(child)

    /**
     * 内部接线面：日拍实体 [DailyTick]，成长拍 [advanceOneDay] 的唯一依赖。
     *
     * 成长拍本体是**同包扩展函数**（落点在类外）：载体类函数数已贴顶（detekt TooManyFunctions），
     * 而调用点与语义 0 变化 —— `mod.advanceOneDay()` 照旧，本包内连 import 都不需要。
     */
    internal val dailyTick: DailyTick get() = tick

}

/** [FamilyMod] 的可读状态快照（纯值，不含引擎类型）。 */
data class FamilyModState(
    val enabled: Boolean,
    val growthTicks: Long,
    val registeredChildren: Int,
)

/**
 * 壳层继任桥的生产实体（ADR-015 S3 / 铁律 11）：七个只读窄方法全落在这个文件级私有类里，
 * [FamilyMod] 自身函数数不涨（载体类函数阈值贴顶，见 detekt TooManyFunctions）。
 *
 * 两件依赖都以取值函数注入 —— 桥不认识 [FamilyMod] 的内部字段，也不在宿主探测期抛异常：
 * 模式原文取不到（设置面未装配）= null；作者面视图未装配 = null ⇒ 读值按「空」口径作答。
 */
private class FamilySuccessionBridge(
    private val modeReader: () -> String?,
    private val apiReader: () -> FamilyApi?,
) : SuccessionBridge {

    override fun successionMode(): String? = modeReader()

    override fun isManualSuccession(): Boolean =
        modeReader() == FamilyDeclarations.SUCCESSION_MANUAL

    override fun candidates(): List<EntityId> = apiReader()?.candidates().orEmpty()

    override fun displayNames(ids: Collection<EntityId>): Map<EntityId, String> =
        apiReader()?.displayNames(ids).orEmpty()

    override fun chooseSuccessor(successor: EntityId): Boolean =
        apiReader()?.chooseSuccessor(successor) == true

    override fun clearSuccessor(): Boolean = apiReader()?.clearSuccessor() == true

    override fun pendingSuccessor(): EntityId? = apiReader()?.pendingSuccessor()
}
