package com.kotera.port.modapi

/**
 * ERB 可调函数能力面（RT2 Kotlin Mod SDK，era-arch-v61u.md §18.3，wrap `NativeMethodRegistry` /
 * `PluginMethods` 的 CALLSHARP 通道）。
 *
 * ERB 调 Kotlin 经注册过的函数：mod 经 [register] 把一个 [ModFunction] 绑到一个名字，
 * ERB 侧 `CALLSHARP "名字", 实参…` 即可调用（语句层把实参转成 [ModCallArg] 数组交给函数本体，
 * 再把**变量实参**位置上的值回写）。这是「双执行环境，一个 Runtime」的 ERB→Kotlin 半边
 * （§18.2）；Kotlin→ERB 半边经实体/事件/状态各 API。
 *
 * ## 注册相位与重名（2026-11-26 B3 起：新增 / 替换双闸）
 *
 * 注册在 mod [EraMod.onEnable] 期完成（K3 把注册接进生命周期）。两类意图各走各的闸，每类都有
 * 旧 Unit 口（二进制兼容）与 tracked 回执口：
 * - [register] = **新增**：名字已存在（宿主内建或先注册者）抛 [IllegalArgumentException]，
 *   复刻原版 `PluginManager` 的 `Dictionary.Add` 崩溃口径，不静默覆盖；
 * - [override] = **显式替换**：只认**已存在**的名字（宿主经 CALLSHARP 通道注册的本地方法，
 *   或先于本 mod 注册的名字），替换其调用本体；名字不存在抛 [IllegalArgumentException]。
 *   覆盖意图必须显式落笔（作者写 `override` 才生效），同名注册永远不会被静默顶掉。
 *
 * 装配序契约（B3）：mod 生命周期先于语料 CALLSHARP 装载趟裁决（生产装配序 =
 * 宿主注册终表 → mod attach → prefillSharpLinks），因此 override 在装载趟之前生效——
 * **常量名 CALLSHARP 行联结期就绑到覆盖后的本体**（与原版「插件 DLL 先于脚本联结」同相位模型）。
 * 名字按大写归一取键。
 *
 * ## 撤销与回滚（v22 起；v35 恢复二进制兼容双口）
 *
 * 带撤销回执的写口是 [registerTracked] / [overrideTracked]，返回 [Registration]，与本 SDK 的
 * events / hooks / interactions 同构：宿主经 ModContextImpl 的 registrationSink 统一收集，
 * mod 卸载 / 安装失败回滚 / shutdown 时自动撤销本次注册或回滚本次覆盖。作者不必手管撤销顺序，
 * 也不存在「注册了但卸载后仍能被 CALLSHARP 调到」的越权残项。
 *
 * ## 二进制兼容双口（v35，2026-12-10 修复 F-M-01）
 *
 * [register] / [override] 在 v22 曾把返回类型从 `Unit` 改成 [Registration]，这在 JVM/dex 描述符层
 * 是**破坏性变更**：按 v21 及更早编译的预编译 mod（dex/jar）调用点描述符是 `(...)V`，在新宿主上
 * 首次调用即 `NoSuchMethodError`，而装载闸只比整数 surface 版本、不会拦旧包。v35 起把这两个旧口
 * **恢复成返回 `Unit`** 并标 [Deprecated]（WARNING），其内部仍转调 tracked 口、回执照样进宿主
 * registrationSink——旧 dex 走 `(...)V` 描述符能解析，撤销语义不丢。新源码一律用
 * [registerTracked] / [overrideTracked] 拿回执。**禁止再把旧口的返回类型改成非 Unit**：
 * 改返回类型 = 改方法描述符，等于破坏已发布第三方 mod 的二进制兼容；要换返回类型必须新开方法名。
 *
 * clean 语义（§18.7）：出参回写机制是**契约**（原版 IPluginMethod.Execute 无返回值、结果全靠
 * 改实参槽），本 facade 保留这一干净机制但不复刻官方装载期怪癖；ADR-005 仍约束 ERB 语句面。
 */
interface FunctionApi {
    /**
     * 注册一个可被 ERB CALLSHARP 调用的函数（**新增**）。[name] 已存在抛 [IllegalArgumentException]。
     *
     * **二进制兼容旧口（v35 恢复，勿改返回类型）**：dex 侧描述符必须是
     * `(Ljava/lang/String;Lcom/kotera/port/modapi/ModFunction;)V`——按 v21 及更早编译的预编译 mod
     * 调用点是 `(...)V`，若把返回类型改成 [Registration]（描述符变成 `(...)LRegistration;`），
     * 旧 mod 在调用点会 `NoSuchMethodError`。本口返回 `Unit`，内部转调 [registerTracked]，
     * 回执仍由宿主收集进 registrationSink，撤销语义不丢。新源码请直接用 [registerTracked]。
     */
    @Deprecated(
        "二进制兼容保留：dex 描述符必须是 (…)V，改返回类型会让旧预编译 mod 在调用点 NoSuchMethodError；" +
            "新代码用 registerTracked。",
        level = DeprecationLevel.WARNING,
    )
    fun register(name: String, function: ModFunction)

    /**
     * 显式替换一个**已存在**的 CALLSHARP 可调函数（B3：mod 覆盖宿主内建/先注册者的唯一合法通道）。
     * [name] 不存在抛 [IllegalArgumentException]（fail-closed 对称：拼错的名字在替换口当场红，
     * 不静默变新增）。替换自下一个调用起生效；生产装配下常量名 CALLSHARP 行的装载趟联结
     * 晚于 mod 注册，联结绑到的就是替换后的本体。
     *
     * **二进制兼容旧口（v35 恢复，勿改返回类型）**：描述符必须是 `(...)V`，理由同 [register]；
     * 本口内部转调 [overrideTracked]，回执仍进宿主 registrationSink。新源码请用 [overrideTracked]。
     */
    @Deprecated(
        "二进制兼容保留：dex 描述符必须是 (…)V，改返回类型会让旧预编译 mod 在调用点 NoSuchMethodError；" +
            "新代码用 overrideTracked。",
        level = DeprecationLevel.WARNING,
    )
    fun override(name: String, function: ModFunction)

    /**
     * 注册一个可被 ERB CALLSHARP 调用的函数（**新增**），并返回撤销回执。
     * [name] 已存在抛 [IllegalArgumentException]。
     *
     * 返回的 [Registration] 供宿主在 mod 卸载 / 安装失败回滚 / shutdown 时撤销本次注册
     * （unregister() 幂等，只在槽仍指向本函数时移除，防误删后续覆盖者）。
     */
    fun registerTracked(name: String, function: ModFunction): Registration

    /**
     * 显式替换一个**已存在**的 CALLSHARP 可调函数（B3），并返回撤销回执。
     * [name] 不存在抛 [IllegalArgumentException]。
     *
     * 返回的 [Registration] 在 unregister() 时把槽**回滚**为本次覆盖前的实现（宿主内建或先
     * 注册者）；覆盖前该名字未被覆盖过时同时清除「已覆盖」留痕。幂等。
     */
    fun overrideTracked(name: String, function: ModFunction): Registration

    /** 是否已注册（名字按大写归一）。 */
    fun has(name: String): Boolean
}

/**
 * 一个可被 ERB 调用的 Kotlin 函数（clean 语义的 `IPluginMethod` 等价物）。
 *
 * 无返回值——结果通过改 [ModCallArg] 的 [ModCallArg.intValue]/[ModCallArg.strValue] 带回
 * （出参回写，与引擎 CALLSHARP 语句层口径一致）。用哪一侧值由接收方按 [ModCallArg.isString] 判。
 */
fun interface ModFunction {
    fun call(args: Array<ModCallArg>)
}

/**
 * 单个实参槽（mod 侧干净形态，wrap 引擎 `NativeParam`）。
 *
 * [intValue]/[ModCallArg.strValue] 是 `var`：函数本体改它们把结果带回语句层（出参回写）。
 * [isString] 是转换期的来源类型，决定接收方读哪一侧。适配器负责把 mod 改后的值回写进引擎
 * 的 `NativeParam` 数组（mod 不持有引擎对象，§18.2 铁边界）。
 */
class ModCallArg(
    val isString: Boolean = false,
    var intValue: Long = 0L,
    var strValue: String = "",
)