/** C 档：引 mod-api jvmMain 的 ActionApi（mod-api/src/jvmMain/kotlin/com/kotera/port/modapi/ActionApi.kt），commonMain 不可见。 */
package com.kotera.port.modtesting

import com.kotera.port.modapi.ActionApi
import com.kotera.port.modapi.CharacterReadApi
import com.kotera.port.modapi.EraCallApi
import com.kotera.port.modapi.FunctionApi
import com.kotera.port.modapi.RosterProjectionApi

/**
 * 台架 face 注入口（ModDX4-B6）：把三个 fail-closed 桩面（[TestActions] / [TestRoster] /
 * [TestFunctions]）按面**可选**换成调用方自备实现，经 [TestWorld.newContext] / `runMod`
 * 的可选参数传入。
 *
 * ## 用法与缺省
 *
 * 三个字段互不强制：只给 [actions] = 只换 actions，[roster] / [functions] 维持桩。
 * 缺省构造（全 null）或干脆不传 = 三面全部维持桩，台架行为与注入口引入前**逐位一致**——
 * 桩仍是缺省语义，本类型只开「作者自备」这条路，不推翻 fail-closed 设计（假绿理由见
 * [UnsupportedFaces] 顶部 KDoc）。
 *
 * 传入的 face 实现就是作者用例里的被测面本体：台架只做委托换装，不包录制层。
 * 注册入口返回的 `Registration` 原则上归调用方自管（生产的 `ModContextImpl.actions` 会把
 * Registration 收进宿主 per-mod 收集器供 `onDisable` 撤销，台架装配没有宿主收集器——这是注入口
 * 与生产装配的已知差异边界）。**例外：[functions] 面**的 register/override 回执由 `TestContext`
 * 的 functionsTracked 包装收编，`TestModSession.disable()` 先代撤后 `onDisable`，与生产同序
 * （F-M2-01）；其余注入面（如 [actions]）仍归调用方自管。
 *
 * ## 典型来源：core-vm 真实现
 *
 * actions 面的推荐实现 = core-vm `DecisionPipeline.of(...)` 建管线后取 `actionApi(packageId)`
 * 的包作用域 facade —— 与生产 `ModContextImpl.actions` 委托的是同一个真仲裁器：候选收集序 /
 * 约束短路 / 冷却 / 每日与每行动者限额 / 预留 / 优先级分层 + 加权抽取 / 淘汰报告全按生产语义跑
 * （示范见 mod-testing 测试源集的 `ModDx4BenchInjectTest`）。mod-testing 对 core-vm 走
 * `implementation` 不透传：作者的测试工程要复用真实现作注入面时需自行带上 `:core-vm` 依赖。
 */
class BenchFaces(
    /** 行动/事件统一仲裁面；缺省 null = 维持 [TestActions] 桩。 */
    val actions: ActionApi? = null,
    /** 角色槽投射面；缺省 null = 维持 [TestRoster] 桩。 */
    val roster: RosterProjectionApi? = null,
    /** ERB 可调函数面；缺省 null = 维持 [TestFunctions] 桩。 */
    val functions: FunctionApi? = null,
    /**
     * 角色只读面（v32 / REQ-1）；缺省 null = 维持 [TestCharacterRead] 内存表
     * （未预置即抛，不伪造读数）。要验 CSV 关键字解析本身请注入 core-vm 的
     * `StoreCharacterReadApi`（台架没有语料，解析不出 `CFLAG:好感度`）。
     */
    val characterRead: CharacterReadApi? = null,
    /**
     * Kotlin → ERB 调用面（v34 / REQ-4）；缺省 null = 维持 [TestEraCall] 内存表
     * （未预设的键抛 IAE）。要验真 VM 重入请注入 [ProcessRuntimeEraCall]（core-vm）。
     */
    val eraCall: EraCallApi? = null,
    /**
     * 受控写两面（v35 / REQ-2 + REQ-3）；缺省 null = 新建一个**零授权**的 [TestScopedWrite]
     * （未声明的键当场 IAE —— 台架的默认值必须是「最严格的合法口径」，否则用例会在无声明时也绿）。
     *
     * 要断言「写进去的值」就自己 new 一个传进来，用例持有账本引用（[TestScopedWrite.characterValue] /
     * [TestScopedWrite.arrayValue]）。台架不做转移边界排队与 CSV 关键字解析：要验时序或关键字
     * 请注入 `:core-vm` 的真实现（`StoreCharacterWriteApi` / `StoreArrayWriteApi`）。
     */
    val scopedWrite: TestScopedWrite? = null,
) {

    companion object {
        /**
         * 三面全换成内存实现（[InMemoryRoster] / [InMemoryActions] / [InMemoryFunctions]），
     * 角色只读面换成内存表 [TestCharacterRead]（v32；未预置即抛）。
         *
         * 只给「这条用例就要真跑注册/查询/调用」的场景；要验仲裁或投射真语义仍应注入 core-vm
         * 真实现。缺省构造 [BenchFaces] 的三面 fail-closed 桩**不受影响**（负控还在册上）。
         */
        fun inMemory(): BenchFaces = BenchFaces(
            actions = InMemoryActions(),
            roster = InMemoryRoster(),
            functions = InMemoryFunctions(),
            characterRead = TestCharacterRead(),
            eraCall = TestEraCall(),
            scopedWrite = TestScopedWrite(),
        )
    }
}
