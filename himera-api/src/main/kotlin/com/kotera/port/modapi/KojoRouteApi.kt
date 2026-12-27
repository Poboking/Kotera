package com.kotera.port.modapi

/**
 * 口上路由能力面（FAMILY-READY M2 = CONTRACT-A2-KOJO-ROUTING 实现波，2026-11-29）。
 *
 * 四级回退语义（A2 契约 §1，语义真源不得偏离）：
 * ① 角色专属口上包（语料，`KOJO_NAME` 中缀派发）→ ② mod Kotlin carrier（本面）→
 * ③ 全局默认口上（语料空中缀框架函数）→ ④ 引擎静默（`TRYCALLFORM` miss no-op）。
 * 每一级都能显式让位：本面的 handler 返回 [KojoRouteDecision.Yield] 即「未接管，不消费本次
 * 派发」，引擎放行到下一级；返回 [KojoRouteDecision.TakeOver] 即「本 handler 已讲述，跳过
 * 原函数与其余 hook」（语义对齐 [HookResult.Replace]）。
 *
 * ## 与 hooks 的关系（不重造，不重叠）
 *
 * 挂点复用既有派发漏斗（`ProcessRuntime.doCall` → `FunctionHookWiring.dispatchCall`，函数
 * hook 的同一条缝）。区别在粒度：hooks 是**按函数键**的外层槽（装载期声明、链接期冻结），
 * 本面是**按角色 / 按键**的运行期路由表——作者不预先知道（也不该枚举）语料里某角色的全部
 * 口上函数键，角色级接管一次声明覆盖该角色的全部口上派发，判定 O(1) 查表（A2 判据 5）。
 * 执行序：路由查表在 hook 槽派发**之前**——路由是「谁来讲」的裁决面，hook 是「对已决定的
 * 讲述做什么」的加工面；路由让位后 hooks 与原函数照常走既有链。
 *
 * ## 键形状与角色号解析（引擎单源，作者不猜）
 *
 * 语料口上派发的函数键全部以 `M_KOJO` 开头、以 `_K<角色号>`（或 `_K<角色号>_<消息号>`）收尾
 * （语料锚 `KOJO_MESSAGE.ERB:17` 的 `TRYCALLFORM M_KOJO%KOJO_NAME%_…_K{NO:TARGET}` 模板族）。
 * 角色号解析 = 键内**最后一个** `_K<数字>` 段（后随 `_数字` 或串尾）——中缀（口上包名）里
 * 出现的 `_K16_5` 形段不会干扰：所有派发模板的角色段都在中缀之后。解析不出的键（无 `M_KOJO`
 * 前缀、无 `_K<数字>` 段）只有 [claimFunctionKey] 键级路由能命中，角色级不作用。
 *
 * ## fail-closed 闸
 *
 * - [claimCharacter]：角色号 < 0 拒；同一角色被重复接管（无论谁先）抛 [IllegalArgumentException]
 *   ——先到先得会静默遮蔽后来的讲述者（A2 判据 3「不静默遮蔽」口径）；
 * - [claimFunctionKey]：非 `M_KOJO` 前缀键拒（本面只管口上路由；钩别的函数去 hooks）；
 *   已知函数目录非空时键不在目录拒（拼错闸，与 [HookApi.register] 逐字同构）；
 *   同键重复接管抛 [IllegalArgumentException]。
 *
 * ## 实参与返回值
 *
 * [KojoRouteContext.args] 只读（改不回流；回写通道归后续波，本波不承诺）。接管返回的
 * [KojoRouteDecision.TakeOver.value] 经调用位返回通道投影（错配折零值，与 hooks 的
 * Replace 同口径；`null` = 无返回值 → 通道零值）。handler 抛异常 = 该 mod 降级：本次派发
 * 记 WARN 后按让位放行（§18.4 注册隔离同口径），原函数与其余 hook 继续。
 *
 * ## 让位路径开销（A2 判据 5）
 *
 * 无任何接管时（关态 / 所有 mod 都只让位），派发只做一次空表判断即放行；有接管时让位路径
 * = 一次 O(1) 查表 + 键内一次 `_K` 段扫描，禁全表扫。
 *
 * TODO(verify)：本面是移植侧 RT2 自建公开面，原版 Emuera 无 SDK 路由层可比；卡点 = 无官方
 * SDK 可比，只能以 A2 契约判据与真语料 E2E 纵向切片作依据。
 */
interface KojoRouteApi {

    /**
     * 接管一个角色的全部口上派发（级别 ② 的角色级形态）。
     *
     * @throws IllegalArgumentException [charaNo] < 0；该角色已被接管（任何归属包）
     */
    fun claimCharacter(charaNo: Int, handler: KojoRouteHandler): Registration

    /**
     * 接管单个口上函数键（级别 ② 的键级形态，比角色级更具体；同键同派发键级优先于角色级）。
     *
     * @throws IllegalArgumentException 键非 `M_KOJO` 前缀；已知函数目录非空且键不在目录
     *   （附最接近候选）；该键已被接管（任何归属包）
     */
    fun claimFunctionKey(functionKey: String, handler: KojoRouteHandler): Registration

    /**
     * 只读投影：当前会话全部路由接管的快照，按「角色号升序（键级排最后）→ 键字典序」稳定
     * 排序 —— 四级可观测的作者自查面（A2 判据 1），与引擎路由表同源不二记。返回独立列表，
     * 调用方随便增删都不影响引擎。
     *
     * 缺省实现显式 fail-closed 抛 [UnsupportedOperationException]：**UOE = 宿主未接线**
     * （与 [HookApi.registrations] 缺省同口径），生产 face 与台架面覆写本方法。
     */
    fun routes(): List<KojoRouteRegistration> =
        throw UnsupportedOperationException(
            "kojoRoute.routes() 未接线：当前 KojoRouteApi 实现没有路由表可投影" +
                "（台架镜像 / 旧装配路径）；UOE = 宿主未接线，不是没接管",
        )

    /**
     * 只读查询：当前会话**可接管函数键**集合的快照（字典序稳定排序），与 [HookApi.knownFunctionKeys]
     * 同源同灌缝（链接期符号目录）。键级接管的拼错闸用的就是这一份集合。
     *
     * 缺省实现显式 fail-closed 抛 [UnsupportedOperationException]（与 [routes] 缺省同口径）。
     */
    fun knownFunctionKeys(): Set<String> =
        throw UnsupportedOperationException(
            "kojoRoute.knownFunctionKeys() 未接线：当前 KojoRouteApi 实现没有可接管函数目录；不猜函数面",
        )
}

/** 一条已生效路由接管的只读投影（[KojoRouteApi.routes] 的元素）。 */
data class KojoRouteRegistration(
    /** 接管形态。 */
    val kind: KojoRouteKind,
    /** [KojoRouteKind.CHARACTER] 形态的角色号；键级形态为 null。 */
    val charaNo: Int?,
    /** [KojoRouteKind.FUNCTION_KEY] 形态的函数键（大写归一）；角色级形态为 null。 */
    val functionKey: String?,
    /** 接管归属包。 */
    val packageId: String,
)

/** 路由接管的形态（角色级 / 键级）。 */
enum class KojoRouteKind { CHARACTER, FUNCTION_KEY }

/**
 * 口上派发的路由回调上下文（只读）。[args] 数组内容按契约只读——改它不回流到原函数，
 * 也不影响引擎状态；要改实参去 hooks（声明 mayMutateArgs）。
 */
class KojoRouteContext(
    /** 本次派发的完整函数键（大写归一，如 `M_KOJO_色情特化_MESSAGE_COM_K16_413`）。 */
    val functionKey: String,
    /** 从键解析出的角色号；键无 `_K<数字>` 段时为 null（键级路由才可能命中这类键）。 */
    val charaNo: Int?,
    /** 实参槽（整数桶在前、字符串桶在后，与 hooks 的 [ModCallArg] 同形同序）。只读。 */
    val args: Array<ModCallArg>,
    /** 接管归属包（= [EraMod] 的 packageId，即注册本 handler 的 mod）。 */
    val packageId: String,
)

/** 路由裁决：接管（讲述已发生，跳过原函数链）或让位（放行到下一级）。 */
sealed interface KojoRouteDecision {

    /** 未接管：引擎放行——① 语料口上函数 → ③ 全局默认框架 → ④ 静默，hooks 照常走。 */
    data object Yield : KojoRouteDecision

    /**
     * 接管：跳过原函数与其余 hook（含 Postfix），以 [value] 作本次调用返回值
     * （`null` = 无返回值，调用位按返回通道折零值，与 [HookResult.Replace] 同口径）。
     */
    data class TakeOver(val value: ModValue?) : KojoRouteDecision
}

/** 口上路由处理器（[KojoRouteApi.claimCharacter] / [claimFunctionKey] 的回调本体）。 */
fun interface KojoRouteHandler {
    fun onKojoDispatch(context: KojoRouteContext): KojoRouteDecision
}
