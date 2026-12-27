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
import com.kotera.port.core.vars.DimSpec
import com.kotera.port.modapi.DimType
import com.kotera.port.modapi.EraMod
import com.kotera.port.modapi.GlobalDimDecl
import com.kotera.port.modapi.ModContext
import com.kotera.port.modapi.ModManifest
import com.kotera.port.modapi.RuntimeScheduler
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 宿主接线（MOD-OWN-1 B）：manifest 的 globalDims 在 onLoad 之前落进声明的注册面；
 * 未接线时零行为差（关态不建表、不查表）；任一条声明失败 ⇒ 本包 fail-closed 拒载、别家不受影响。
 */
class ErbSurfaceHostTest {

    private companion object {
        const val PKG = "mod.erb"
    }

    private class FakeRuntime : RuntimeScheduler {
        override val isOnMainThread: Boolean get() = true

        override fun submit(action: () -> Unit) {
            action()
        }
    }

    private class TraceMod(private val trace: MutableList<String>) : EraMod {
        override fun onLoad(context: ModContext) {
            trace += "onLoad"
        }

        override fun onEnable() {
            trace += "onEnable"
        }

        override fun onDisable() {
            trace += "onDisable"
        }

        override fun onUnload() {
            trace += "onUnload"
        }
    }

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

    private fun newSnapshot(vararg dims: GlobalDimDecl): DeclarationSnapshot =
        DeclarationRegistry()
            .addPackage(ModDeclarationAdapter.toDescriptor(ModManifest(packageId = PKG, globalDims = dims.toList())))
            .freeze()

    private fun newHost(snapshot: DeclarationSnapshot, logs: MutableList<String>) = ModRuntimeHost(
        snapshot = snapshot,
        entityKernel = newKernel(),
        nativeMethods = NativeMethodRegistry(),
        logSink = { logs += it },
        runtime = FakeRuntime(),
    )

    @Test
    fun `声明落在 onLoad 之前且上屏`() {
        val logs = ArrayList<String>()
        val trace = ArrayList<String>()
        val declared = ArrayList<DimSpec>()
        val host = newHost(newSnapshot(GlobalDimDecl("MOD_STATE", DimType.INT, dims = listOf(3))), logs)
        host.erbGlobalDimDeclarer = { spec ->
            trace += "declare:" + spec.name
            declared += spec
        }

        val report = host.install(listOf(PKG to TraceMod(trace)))

        assertTrue(report.single().active)
        assertEquals(listOf("declare:MOD_STATE", "onLoad", "onEnable"), trace)
        assertEquals(3, declared.single().dims.single())
        assertTrue(declared.single().isGlobal)
        assertTrue(logs.any { it == "[$PKG][mod.erb] global-dim declared name=MOD_STATE dims=[3] saved=true" })
    }

    @Test
    fun `未接线时零行为差 不建表不查表不上屏`() {
        val logs = ArrayList<String>()
        val trace = ArrayList<String>()
        val host = newHost(newSnapshot(GlobalDimDecl("MOD_STATE")), logs)

        val report = host.install(listOf(PKG to TraceMod(trace)))

        assertTrue(report.single().active)
        assertEquals(listOf("onLoad", "onEnable"), trace)
        assertNull(host.erbGlobalDimBinder)
        assertTrue(logs.none { it.contains("mod.erb") })
    }

    @Test
    fun `声明失败整包 fail-closed 拒载 不静默遮蔽`() {
        val logs = ArrayList<String>()
        val trace = ArrayList<String>()
        val host = newHost(newSnapshot(GlobalDimDecl("MOD_STATE")), logs)
        host.erbGlobalDimDeclarer = { throw IllegalStateException("坏声明") }

        val report = host.install(listOf(PKG to TraceMod(trace)))

        assertFalse(report.single().active)
        assertTrue(report.single().failure is IllegalArgumentException)
        assertEquals(emptyList(), trace) // onLoad / onEnable 都不该跑
        assertTrue(logs.any { it.contains("[$PKG][ERROR][mod.erb]") && it.contains("坏声明") })
    }
}
