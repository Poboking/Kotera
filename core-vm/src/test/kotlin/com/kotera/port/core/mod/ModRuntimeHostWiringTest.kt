package com.kotera.port.core.mod

import com.kotera.port.core.diag.DiagnosticDomain
import com.kotera.port.core.diag.DiagnosticOutcome
import com.kotera.port.core.diag.RuntimeDiagnostics
import com.kotera.port.core.entity.ComponentFieldSpec
import com.kotera.port.core.entity.ComponentFieldType
import com.kotera.port.core.entity.ComponentSchema
import com.kotera.port.core.entity.EntityArchetype
import com.kotera.port.core.entity.EntityKernel
import com.kotera.port.core.entity.RelationshipSchema
import com.kotera.port.core.fn.NativeMethodRegistry
import com.kotera.port.core.patch.DeclarationRegistry
import com.kotera.port.core.patch.DeclarationSnapshot
import com.kotera.port.modapi.EntityId
import com.kotera.port.modapi.EraMod
import com.kotera.port.modapi.HookDecl
import com.kotera.port.modapi.HookPhase
import com.kotera.port.modapi.HookResult
import com.kotera.port.modapi.InteractionContext
import com.kotera.port.modapi.InteractionHookDecl
import com.kotera.port.modapi.InteractionPhase
import com.kotera.port.modapi.InteractionResult
import com.kotera.port.modapi.ModContext
import com.kotera.port.modapi.ModManifest
import com.kotera.port.modapi.RuntimeScheduler
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * ModRuntimeHost 装配收口（P0-4）：[ModHostWiring] 的语言必须在 onLoad 之前生效且运行期实时可切；
 * 诊断必须同时灌进两条共享管线（HookPipeline / InteractionPipeline），而非只挂个属性。
 */
class ModRuntimeHostWiringTest {

    private fun newKernel(): EntityKernel = EntityKernel(
        schemas = listOf(
            ComponentSchema(
                packageId = "demo",
                name = "Stats",
                fields = listOf(ComponentFieldSpec("hp", ComponentFieldType.INT)),
            ),
        ),
        relationshipSchemas = listOf(RelationshipSchema(name = "PARENT")),
        archetypes = listOf(EntityArchetype("Child", listOf("Stats"))),
    )

    private fun newSnapshot(): DeclarationSnapshot {
        val registry = DeclarationRegistry()
        registry.addPackage(
            ModDeclarationAdapter.toDescriptor(
                ModManifest(
                    packageId = PKG,
                    hooks = listOf(HookDecl("COM300", HookPhase.PREFIX)),
                    interactionHooks = listOf(InteractionHookDecl(InteractionPhase.PRE)),
                ),
            ),
        )
        return registry.freeze()
    }

    private class FakeRuntime : RuntimeScheduler {
        override val isOnMainThread: Boolean get() = true
        override fun submit(action: () -> Unit) = action()
    }

    private fun newHost(): ModRuntimeHost = ModRuntimeHost(
        snapshot = newSnapshot(),
        entityKernel = newKernel(),
        nativeMethods = NativeMethodRegistry(),
        logSink = {},
        runtime = FakeRuntime(),
    )

    @Test
    fun `configure 灌入的语言在 onLoad 与 onEnable 即可读且运行期实时可切`() {
        val host = newHost()
        host.configure(ModHostWiring(language = "ja"))
        val seen = mutableListOf<String>()
        val mod = object : EraMod {
            lateinit var context: ModContext

            override fun onLoad(context: ModContext) {
                this.context = context
                seen += context.strings.language()
            }

            override fun onEnable() {
                seen += context.strings.language()
            }

            override fun onDisable() = Unit
            override fun onUnload() = Unit
        }
        assertTrue(host.install(listOf(PKG to mod)).single().active)
        assertEquals(listOf("ja", "ja"), seen, "配置语言必须在 install 之前生效")
        host.language = "en"
        assertEquals("en", mod.context.strings.language(), "运行期切语言要实时读取")
        host.shutdown()
    }

    @Test
    fun `configure 灌入的诊断同时接通 hook 与 interaction 两条共享管线`() {
        val diagnostics = RuntimeDiagnostics()
        val host = newHost()
        host.configure(ModHostWiring(diagnostics = diagnostics))
        val mod = object : EraMod {
            override fun onLoad(context: ModContext) {
                context.hooks.register("COM300", HookPhase.PREFIX) { HookResult.Continue }
                context.interactions.registerHook(InteractionPhase.PRE) { InteractionResult.CONTINUE }
            }

            override fun onEnable() = Unit
            override fun onDisable() = Unit
            override fun onUnload() = Unit
        }
        assertTrue(host.install(listOf(PKG to mod)).single().active)
        host.hookPipeline.dispatch("COM300", emptyArray()) { null }
        host.interactionPipeline.run(
            InteractionContext("scene", EntityId(1L), emptyList(), null, emptyMap()),
        ) { null }
        val records = diagnostics.snapshot()
        assertTrue(
            records.any { it.domain == DiagnosticDomain.HOOK && it.outcome == DiagnosticOutcome.OK },
            "HookPipeline 必须拿到 configure 灌入的诊断",
        )
        assertTrue(
            records.any { it.domain == DiagnosticDomain.INTERACTION && it.outcome == DiagnosticOutcome.OK },
            "InteractionPipeline 必须拿到 configure 灌入的诊断",
        )
        host.shutdown()
    }

    private companion object {
        const val PKG = "wiring.mod"
    }
}
