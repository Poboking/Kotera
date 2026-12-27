package com.kotera.port.core.mod

import com.kotera.port.modapi.render.RenderDecl
import com.kotera.port.modapi.render.RenderRegistration
import com.kotera.port.modapi.render.RenderStatus

/**
 * 宿主侧声明式渲染汇（v25 渲染开放面的唯一注入缝）。
 *
 * 实现方 = 持有片段管线与屏声明装载器的宿主装配层（壳层 / 渲染层），core-vm 只做接线：
 * 装配侧经 [ModHostWiring.renderSink] 注入，[ModRuntimeHost] 在 install 前把它包成
 * [BoundRenderApi] 下发到每个 context 的 `render`，卸载 / 回滚 / 重装替换时自动
 * [revokeAll] 本包声明。
 *
 * ## 边界
 *
 * - [packageId] 一律由宿主按当前 context 传入，实现方**不得**信任作者面传入的包名。
 * - 只在 VM 线程调用；实现方不得在本接口里创建线程或阻塞等待（渲染预算归调用方）。
 * - 未注入（null）= 本宿主没有渲染面：`context.render` 保持 fail-closed 桩，
 *   能力位 RENDER 也不会计入 `supportedCapabilities`。
 */
interface ModRenderSink {

    /**
     * 以 [packageId] 的名义采纳一条屏声明（整包覆盖式语义由实现方定义）。
     *
     * @return 撤销本次声明的句柄（幂等）。
     */
    fun declare(packageId: String, decl: RenderDecl): RenderRegistration

    /**
     * 撤销 [packageId] 的全部屏声明。
     *
     * @return 被撤销的屏数；无声明时为 0。
     */
    fun revokeAll(packageId: String): Int

    /** [packageId] 当前声明面读数（未声明时为全零读数）。 */
    fun status(packageId: String): RenderStatus
}
