package com.kotera.port.core.mod

import com.kotera.port.core.entity.EntityKernel
import com.kotera.port.core.fn.NativeMethodRegistry
import com.kotera.port.core.patch.DeclarationRegistry
import com.kotera.port.core.patch.DeclarationSnapshot
import com.kotera.port.modapi.EraMod
import com.kotera.port.modapi.ModApiCapability
import com.kotera.port.modapi.ModContext
import com.kotera.port.modapi.ModManifest
import com.kotera.port.modapi.RuntimeScheduler
import com.kotera.port.modapi.render.RenderDecl
import com.kotera.port.modapi.render.RenderRegistration
import com.kotera.port.modapi.render.RenderStatus
import com.kotera.port.render.api.FragmentClaimDecl
import com.kotera.port.render.api.FragmentRole
import com.kotera.port.render.api.ScreenMatch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val RENDER_PKG = "mod.renderopen"

/**
 * v25 渲染面宿主接线（RT2MANIFEST/9 / RT2SCREENS/1 的消费侧）：
 * - [ModHostWiring.renderSink] 为 null 时 RENDER 能力位缺席、`context.render` 是 fail-closed 桩；
 * - 注入 sink 后能力位入场、onLoad 内的声明转发到宿主并带正确 packageId；
 * - 卸载 / 安装失败回滚自动 [ModRenderSink.revokeAll]，且 context 退回 fail-closed。
 */
class ModRenderCapabilityWiringTest {

    private fun newSnapshot(): DeclarationSnapshot {
        val registry = DeclarationRegistry()
        registry.addPackage(ModDeclarationAdapter.toDescriptor(ModManifest(packageId = RENDER_PKG)))
        return registry.freeze()
    }

    private class FakeRuntime : RuntimeScheduler {
        override val isOnMainThread: Boolean get() = true
        override fun submit(action: () -> Unit) = action()
    }

    private fun newHost(): ModRuntimeHost = ModRuntimeHost(
        snapshot = newSnapshot(),
        entityKernel = EntityKernel(schemas = emptyList(), relationshipSchemas = emptyList(), archetypes = emptyList()),
        nativeMethods = NativeMethodRegistry(),
        logSink = {},
        runtime = FakeRuntime(),
    )

    private class FakeRenderSink : ModRenderSink {
        val declared = ArrayList<Pair<String, RenderDecl>>()
        val revoked = ArrayList<String>()

        override fun declare(packageId: String, decl: RenderDecl): RenderRegistration {
            declared += packageId to decl
            return RenderRegistration { }
        }

        override fun revokeAll(packageId: String): Int {
            revoked += packageId
            return declared.count { it.first == packageId }
        }

        override fun status(packageId: String): RenderStatus =
            RenderStatus(packageId, declaredScreens = declared.count { it.first == packageId })
    }

    private fun decl(): RenderDecl = RenderDecl(
        screenId = "hud.decor",
        match = ScreenMatch(function = "*"),
        claims = listOf(FragmentClaimDecl(role = FragmentRole.STATUS)),
    )

    @Test
    fun `未接渲染汇时能力位缺席且 declare 显式拒接`() {
        val host = newHost()
        assertFalse(ModApiCapability.RENDER in host.supportedCapabilities, "没注入 sink 不许谎报 RENDER")
        var failure: Throwable? = null
        val mod = object : EraMod {
            override fun onLoad(context: ModContext) {
                failure = runCatching { context.render.declare(decl()) }.exceptionOrNull()
            }

            override fun onEnable() = Unit
            override fun onDisable() = Unit
            override fun onUnload() = Unit
        }
        assertTrue(host.install(listOf(RENDER_PKG to mod)).single().active)
        val e = failure
        assertTrue(e is UnsupportedOperationException, "未接线时 declare 必须抛 UnsupportedOperationException：$e")
        assertTrue(e.message.orEmpty().contains(RENDER_PKG), "失败消息必须点名 packageId：${e.message}")
        host.shutdown()
    }

    @Test
    fun `注入渲染汇后能力位入场且声明按包名转发`() {
        val sink = FakeRenderSink()
        val host = newHost()
        host.configure(ModHostWiring(renderSink = sink))
        assertTrue(ModApiCapability.RENDER in host.supportedCapabilities)
        val mod = object : EraMod {
            override fun onLoad(context: ModContext) {
                context.render.declare(decl())
            }

            override fun onEnable() = Unit
            override fun onDisable() = Unit
            override fun onUnload() = Unit
        }
        assertTrue(host.install(listOf(RENDER_PKG to mod)).single().active)
        assertEquals(1, sink.declared.size, "onLoad 内的声明必须到达宿主渲染汇")
        assertEquals(RENDER_PKG, sink.declared.single().first, "包名必须由宿主注入，不吃作者传参")
        assertEquals(decl(), sink.declared.single().second)
        assertEquals(1, host.installedContexts.single().render.status().declaredScreens)
        host.shutdown()
    }

    @Test
    fun `卸载自动撤销本包声明并退回 fail-closed`() {
        val sink = FakeRenderSink()
        val host = newHost()
        host.configure(ModHostWiring(renderSink = sink))
        var context: ModContext? = null
        val mod = object : EraMod {
            override fun onLoad(live: ModContext) {
                context = live
                live.render.declare(decl())
            }

            override fun onEnable() = Unit
            override fun onDisable() = Unit
            override fun onUnload() = Unit
        }
        assertTrue(host.install(listOf(RENDER_PKG to mod)).single().active)
        host.shutdown()
        assertEquals(listOf(RENDER_PKG), sink.revoked, "卸载必须撤销本包全部屏声明")
        val after = context?.render?.status()
        assertEquals(0, after?.declaredScreens, "撤销后必须退回 fail-closed 全零读数")
        assertEquals(RENDER_PKG, after?.packageId)
    }

    @Test
    fun `install 失败回滚同样撤销渲染声明`() {
        val sink = FakeRenderSink()
        val host = newHost()
        host.configure(ModHostWiring(renderSink = sink))
        val mod = object : EraMod {
            override fun onLoad(context: ModContext) {
                context.render.declare(decl())
                error("onLoad 故意失败")
            }

            override fun onEnable() = Unit
            override fun onDisable() = Unit
            override fun onUnload() = Unit
        }
        val state = host.install(listOf(RENDER_PKG to mod)).single()
        assertFalse(state.active)
        assertEquals(listOf(RENDER_PKG), sink.revoked, "失败回滚必须撤销渲染声明")
        host.shutdown()
    }
}
