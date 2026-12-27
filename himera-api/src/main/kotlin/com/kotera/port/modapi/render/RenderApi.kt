package com.kotera.port.modapi.render

/**
 * 声明式渲染面（v25；能力位 [com.kotera.port.modapi.ModApiCapability.RENDER]）。
 *
 * 作者不再需要拿到宿主绘制句柄：只需声明「哪一屏的哪个片段由本包接管」，并给出模板或
 * 自定义节点树；托管、仲裁、超时熔断与命中都由宿主既有片段管线负责。
 *
 * ## 主题（美化 mod 的包级意图）
 *
 * 主题**不是**玩家设置项，也不是 Kotlin API：它写在屏声明文件（RT2SCREENS 侧车）的**根级
 * `theme="<token>"` 属性里**，与根级 `takeover=` 同构，由打包工具落在 RT2SCREENS/2。
 * 词法是「小写字母/数字与 `.` `_` `-`，长度 1..32」；词法非法 = 按没声明处理（不拒载），
 * 词法合法但宿主不认识则该屏落经典档并在 `hybrid.skin` 日志点名 token —— 所以写错名字能被看见，
 * 不会被静默吞掉。声明了 theme 的包产物写 /2，没声明的仍逐字节等同 /1（v1 侧车出现 theme
 * 属性整包拒载，指名升级到 /2）。
 *
 * ## 会话语义
 *
 * - [declare] 整包覆盖式：同一 packageId 重复声明以最后一次为准（旧的 [RenderRegistration]
 *   随即失效，再 [RenderRegistration.revoke] 是 no-op）。
 * - [revokeAll] 撤销本包的全部声明，返回被撤销的屏数；卸载 / 回滚路径由宿主自动调用。
 * - [status] 给出本包当前声明面读数，供诊断与作者自查。
 *
 * ## 失败口径
 *
 * 声明结构非法（屏数超限、同屏声明重复、角色后缀越界等）当场抛
 * [IllegalArgumentException]（消息点名违规字段），不做静默截断；宿主未接线时整个属性是
 * fail-closed 桩（见 [com.kotera.port.modapi.ModContext.render]）。
 *
 * 只在 VM 线程调用；实现方不得在本接口里创建线程或阻塞等待。
 */
interface RenderApi {

    /**
     * 声明本包要接管的屏与片段（整包覆盖式）。
     *
     * @param decl 一个屏的完整声明（匹配条件 + 片段声明列表）。
     * @return 撤销本次声明的句柄；幂等。
     */
    fun declare(decl: RenderDecl): RenderRegistration

    /**
     * 撤销本包全部声明。
     *
     * @return 被撤销的屏声明数（没有声明时为 0）。
     */
    fun revokeAll(): Int

    /** 本包当前声明面读数（未声明时为全零读数）。 */
    fun status(): RenderStatus
}

/**
 * 一次 [RenderApi.declare] 的撤销句柄。
 *
 * [revoke] 幂等：重复调用、或在整包 [RenderApi.revokeAll] 之后调用都是 no-op。
 */
fun interface RenderRegistration {
    /** 撤销这次声明。 */
    fun revoke()
}

// 以下类型都定义在纯 JVM 的 :render-api（包 com.kotera.port.render.api），作者面在本包复出
// 同名入口，便于按 `com.kotera.port.modapi.render.*` 一处导入。typealias 不产生新类。
// 反向依赖被禁止：:render-api 只依赖 JDK，绝不 import 本模块。

/** 一个屏的渲染声明（见 [com.kotera.port.render.api.RenderDecl]）。 */
typealias RenderDecl = com.kotera.port.render.api.RenderDecl

/** 屏匹配条件（见 [com.kotera.port.render.api.ScreenMatch]）。 */
typealias ScreenMatch = com.kotera.port.render.api.ScreenMatch

/** 单条片段声明（见 [com.kotera.port.render.api.FragmentClaimDecl]）。 */
typealias FragmentClaimDecl = com.kotera.port.render.api.FragmentClaimDecl

/** 片段渲染内容：内置模板或自定义节点树（见 [com.kotera.port.render.api.RenderContent]）。 */
typealias RenderContent = com.kotera.port.render.api.RenderContent

/** 内置片段模板闭集（见 [com.kotera.port.render.api.RenderTemplate]）。 */
typealias RenderTemplate = com.kotera.port.render.api.RenderTemplate

/** 自定义渲染回调的入参（见 [com.kotera.port.render.api.RenderContext]）。 */
typealias RenderContext = com.kotera.port.render.api.RenderContext

/** 本包声明面读数（见 [com.kotera.port.render.api.RenderStatus]）。 */
typealias RenderStatus = com.kotera.port.render.api.RenderStatus

/** 渲染节点闭集（见 [com.kotera.port.render.api.RenderNode]）。 */
typealias RenderNode = com.kotera.port.render.api.RenderNode

/** 文本强调档位（见 [com.kotera.port.render.api.RenderEmphasis]）。 */
typealias RenderEmphasis = com.kotera.port.render.api.RenderEmphasis

/** 语义 token 档位（见 [com.kotera.port.render.api.RenderTokenSet]）。 */
typealias RenderTokenSet = com.kotera.port.render.api.RenderTokenSet

/** 片段角色闭集（见 [com.kotera.port.render.api.FragmentRole]）。 */
typealias FragmentRole = com.kotera.port.render.api.FragmentRole
