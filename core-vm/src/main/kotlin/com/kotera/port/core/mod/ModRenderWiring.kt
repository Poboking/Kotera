package com.kotera.port.core.mod

import com.kotera.port.modapi.render.RenderApi
import com.kotera.port.modapi.render.RenderDecl
import com.kotera.port.modapi.render.RenderRegistration
import com.kotera.port.modapi.render.RenderStatus

/**
 * 未接线渲染面的 fail-closed 桩（[ModContextImpl.render] 的缺省目标）。
 *
 * 与 `ModContext.ui` 同风格：不给静默 no-op 兜底 —— [declare] 显式抛
 * [UnsupportedOperationException] 并点名 packageId，让作者当场看出「本宿主没接渲染汇」，
 * 而不是以为声明生效了只是没画出来。
 *
 * [revokeAll] / [status] 保持可用并返回真实语义（从未声明过 ⇒ 撤 0 屏、读数全零）：
 * 这两个是幂等收口与自查面，抛异常会让 `onUnload` 的清理路径无故变红。
 */
internal class FailClosedRenderApi(private val packageId: String) : RenderApi {

    override fun declare(decl: RenderDecl): RenderRegistration {
        throw UnsupportedOperationException(
            "本包未接线声明式渲染面（packageId=$packageId）：宿主没有注入 ModRenderSink，" +
                "context.render 是 fail-closed 桩。请检查装配是否漏了 ModHostWiring.renderSink。",
        )
    }

    override fun revokeAll(): Int = 0

    override fun status(): RenderStatus = RenderStatus(packageId)
}

/**
 * 可重绑的渲染面（每个 [ModContextImpl] 恒持一份）。
 *
 * 目标在 install / 撤销两个相位之间切换（[FailClosedRenderApi] ↔ [BoundRenderApi]），
 * 对作者面是稳定引用：作者在 onLoad 里抓到的 `context.render` 不必重新取，卸载回滚后
 * 自动退回 fail-closed。
 */
internal class RebindableRenderApi(initial: RenderApi) : RenderApi {

    var target: RenderApi = initial

    override fun declare(decl: RenderDecl): RenderRegistration = target.declare(decl)

    override fun revokeAll(): Int = target.revokeAll()

    override fun status(): RenderStatus = target.status()
}

/**
 * 已接线的渲染面：把作者面的三方法转发到宿主 [ModRenderSink]，包名由宿主按当前 context
 * 注入（作者无法冒用其它包的声明）。
 */
internal class BoundRenderApi(
    private val packageId: String,
    private val sink: ModRenderSink,
) : RenderApi {

    override fun declare(decl: RenderDecl): RenderRegistration = sink.declare(packageId, decl)

    override fun revokeAll(): Int = sink.revokeAll(packageId)

    override fun status(): RenderStatus = sink.status(packageId)
}

/**
 * 装配侧把 [api] 绑到本 context 的渲染面（internal：对 mod 透明，不进 mod-api ABI）。
 *
 * 放同包扩展而非 [ModContextImpl] 成员函数：本类成员函数数已抵 detekt
 * `TooManyFunctions` 阈值，装配细节收在本文件。
 */
internal fun ModContextImpl.applyRender(api: RenderApi) {
    renderApi.target = api
}
