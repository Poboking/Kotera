package com.kotera.port.core.mod

import com.kotera.port.core.entity.ComponentFieldSpec
import com.kotera.port.core.entity.ComponentFieldType
import com.kotera.port.core.entity.ComponentSchema
import com.kotera.port.core.entity.EntityArchetype
import com.kotera.port.core.entity.EntityKernel
import com.kotera.port.core.entity.RelationshipSchema
import com.kotera.port.core.fn.NativeMethodRegistry
import com.kotera.port.core.patch.DeclarationRegistry
import com.kotera.port.core.patch.DeclarationSnapshot
import com.kotera.port.core.patch.HookPhase as CoreHookPhase
import com.kotera.port.modapi.EraMod
import com.kotera.port.modapi.HookDecl
import com.kotera.port.modapi.HookPhase as ModHookPhase
import com.kotera.port.modapi.ModContext
import com.kotera.port.modapi.ModManifest
import com.kotera.port.modapi.RuntimeScheduler
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * hook selector 的「装配时序」契约闸（CONTRACT-HOOKGLOB1 S2 / S9 / S11），只钉宿主装配面：
 *
 * - [ModRuntimeHost.hookPipeline] 是 lazy，**首取时刻**按 `universe = knownFunctionKeys` 展开
 *   selector 声明 ⇒ 必须先灌目录再首取，顺序反了（universe 空集）含 selector 的声明当场
 *   fail-closed 抛 [HookDeclarationException]（S9：不允许静默退化成「没有 hook」）；
 * - [ModContextImpl] 的同一条语义收在构造参 `hookUniverse`（属性初始化器 eager，事后灌缝来不及）：
 *   裸构造不传 = 装配外路径 fail-closed 抛；传了 = 正常展开；
 * - [ModRuntimeHost.install] 把宿主目录透传给 `ModContextImpl(hookUniverse = knownFunctionKeys)`，
 *   故 install 产出的 context 槽表与共享管线同源同序（回归护栏：app 侧真装配见
 *   `ModRuntimeAssemblySelectorTest`，本测试只覆盖 core-vm 层的接线）。
 *
 * 下划线边界：`M_KOJO_K1_*` 命中 `M_KOJO_K1_A`、不命中 `M_KOJO_K12_B`（literal 前缀剪枝）。
 */
class ModRuntimeHostSelectorUniverseTest {

    @Test
    fun `先灌目录再首取 共享管线 selector 展开成功 且逐键命中判对`() {
        val logs = mutableListOf<String>()
        val host = newHost(logs, PKG)

        host.knownFunctionKeys = CATALOG
        val pipeline = host.hookPipeline

        assertTrue(pipeline.hasHooks("M_KOJO_K1_A"), "selector 命中的键必须有槽")
        assertFalse(pipeline.hasHooks("M_KOJO_K12_B"), "下划线边界：K12_B 不在 M_KOJO_K1_* 的命中面")
        assertEquals(
            "M_KOJO_K1_*",
            pipeline.declaredTargetKeyOf("M_KOJO_K1_A", CoreHookPhase.PREFIX, PKG),
            "declaredTargetKey = 作者原声明串（S11 投影面）",
        )
        assertNull(pipeline.declaredTargetKeyOf("M_KOJO_K12_B", CoreHookPhase.PREFIX, PKG))

        val registration = pipeline.registrations().single()
        assertEquals("M_KOJO_K1_A", registration.functionKey)
        assertEquals(PKG, registration.packageId)
        assertEquals(ModHookPhase.PREFIX, registration.kind)
        assertEquals(
            "M_KOJO_K1_*",
            registration.declaredTargetKey,
            "registrations 投影也必须带作者原声明串（S11）",
        )
    }

    @Test
    fun `先首取后灌目录 universe 空集时按 S9 fail-closed 抛`() {
        val logs = mutableListOf<String>()
        val host = newHost(logs, PKG)

        val failure = assertThrows<HookDeclarationException> { host.hookPipeline }
        val message = failure.message.orEmpty()
        assertTrue(message.contains("hook selector 无法展开"), "文案须点明 selector 展开失败，实际：" + message)
        assertTrue(message.contains("（包 $PKG，"), "文案须点名包 id，实际：" + message)
        assertTrue(message.contains("M_KOJO_K1_*"), "文案须带作者原声明串，实际：" + message)
    }

    @Test
    fun `裸构造 ModContextImpl 不传 hookUniverse 含 selector 时 fail-closed 抛`() {
        val failure = assertThrows<HookDeclarationException> { newUnassembledContext() }
        assertTrue(
            failure.message.orEmpty().contains("hook selector 无法展开"),
            "装配外裸构造必须是 S9 fail-closed，实际：" + failure.message,
        )
    }

    @Test
    fun `构造传 hookUniverse 时 ModContextImpl 槽表按目录展开`() {
        val context = newUnassembledContext(hookUniverse = CATALOG)

        assertTrue(context.hookPipeline.hasHooks("M_KOJO_K1_A"))
        assertFalse(context.hookPipeline.hasHooks("M_KOJO_K12_B"))
        assertEquals(
            "M_KOJO_K1_*",
            context.hookPipeline.declaredTargetKeyOf("M_KOJO_K1_A", CoreHookPhase.PREFIX, PKG),
        )
    }

    @Test
    fun `install 透传宿主目录 context 槽表与共享管线同源`() {
        val logs = mutableListOf<String>()
        val host = newHost(logs, PKG)
        host.knownFunctionKeys = CATALOG

        host.install(listOf(PKG to NoopMod(PKG)))

        val context = host.installedContexts.single()
        assertTrue(context.hookPipeline.hasHooks("M_KOJO_K1_A"), "install 必须把宿主目录透传给 ModContextImpl")
        assertFalse(context.hookPipeline.hasHooks("M_KOJO_K12_B"))
        assertEquals(context.hookPipeline.slotsOf("M_KOJO_K1_A"), host.hookPipeline.slotsOf("M_KOJO_K1_A"))
    }

    // ---- 夹具（照 ModDx4HookCatalogTest 同形，未走 app 装配）----

    private fun newKernel(): EntityKernel = EntityKernel(
        schemas = listOf(
            ComponentSchema(
                packageId = PKG,
                name = "Stats",
                fields = listOf(ComponentFieldSpec("hp", ComponentFieldType.INT)),
            ),
        ),
        relationshipSchemas = listOf(RelationshipSchema(name = "PARENT")),
        archetypes = listOf(EntityArchetype("Child", listOf("Stats"))),
    )

    /** 快照声明 hook selector `M_KOJO_K1_*`/PREFIX（S1：含通配符 ⇒ 装配期需 universe 展开）。 */
    private fun newSnapshot(vararg packages: String): DeclarationSnapshot {
        val registry = DeclarationRegistry()
        for (pkg in packages) {
            registry.addPackage(
                ModDeclarationAdapter.toDescriptor(
                    ModManifest(
                        packageId = pkg,
                        hooks = listOf(HookDecl("M_KOJO_K1_*", ModHookPhase.PREFIX)),
                    ),
                ),
            )
        }
        return registry.freeze()
    }

    private class FakeRuntime : RuntimeScheduler {
        override val isOnMainThread: Boolean get() = true

        override fun submit(action: () -> Unit) {
            action()
        }
    }

    private class NoopMod(private val label: String) : EraMod {
        override fun onLoad(context: ModContext) = Unit
        override fun onEnable() = Unit
        override fun onDisable() = Unit
        override fun onUnload() = Unit
        override fun toString(): String = label
    }

    private fun newUnassembledContext(
        packageId: String = PKG,
        hookUniverse: Set<String>? = null,
    ): ModContextImpl = ModContextImpl(
        packageId = packageId,
        snapshot = newSnapshot(packageId),
        entityKernel = newKernel(),
        pkgShortId = 1,
        nativeMethods = NativeMethodRegistry(),
        logSink = {},
        runtime = FakeRuntime(),
        hookUniverse = hookUniverse,
    )

    private fun newHost(logs: MutableList<String>, vararg packages: String): ModRuntimeHost = ModRuntimeHost(
        snapshot = newSnapshot(*packages),
        entityKernel = newKernel(),
        nativeMethods = NativeMethodRegistry(),
        logSink = { logs += it },
        runtime = FakeRuntime(),
    )

    private companion object {
        private const val PKG = "hookmod"

        /** 链接产物目录的可 hook 函数键（含下划线边界的诱饵键 K12_B）。 */
        private val CATALOG = setOf("M_KOJO_K1_A", "M_KOJO_K12_B")
    }
}
