package com.kotera.port.core.mod

import com.kotera.port.core.entity.ComponentFieldSpec
import com.kotera.port.core.entity.ComponentFieldType
import com.kotera.port.core.entity.ComponentSchema
import com.kotera.port.core.entity.EntityArchetype
import com.kotera.port.core.entity.EntityKernel
import com.kotera.port.core.entity.RelationshipSchema
import com.kotera.port.core.fn.NativeMethodRegistry
import com.kotera.port.core.fn.NativeParam
import com.kotera.port.core.fn.NativeMethod
import com.kotera.port.core.patch.DeclarationRegistry
import com.kotera.port.core.patch.DeclarationSnapshot
import com.kotera.port.modapi.EraMod
import com.kotera.port.modapi.ModContext
import com.kotera.port.modapi.ModFunction
import com.kotera.port.modapi.ModManifest
import com.kotera.port.modapi.RuntimeScheduler
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 命令面一致性闸（MOD-OWN-1 B）：mod 在 onLoad 注册的 CALLSHARP 名落在终表（ERB 装载趟
 * prefillSharpLinks 就是查这张表）；同名 fail-closed 不静默覆盖；override 只能替换已存在的名字。
 *
 * 本测试不断言新机制 —— 命令面本来就已全链通（PluginMethods.kt:313-317 的装配序），本闸防的是
 * 未来有人把「装配期注册」写成「装载趟之后注册」或引入第二张表导致 ERB 侧静默失效。
 */
class ErbSurfaceCommandFaceTest {

    private companion object {
        const val PKG_A = "mod.cmd.a"
        const val PKG_B = "mod.cmd.b"
    }

    private class FakeRuntime : RuntimeScheduler {
        override val isOnMainThread: Boolean get() = true

        override fun submit(action: () -> Unit) {
            action()
        }
    }

    private class CommandMod(
        private val name: String,
        private val delta: Long,
        private val useOverride: Boolean = false,
    ) : EraMod {
        var lifecycleCalls: Int = 0
            private set

        override fun onLoad(context: ModContext) {
            val body = ModFunction { args -> args.forEach { it.intValue += delta } }
            if (useOverride) context.functions.override(name, body) else context.functions.register(name, body)
        }

        override fun onEnable() {
            lifecycleCalls++
        }

        override fun onDisable() {
            lifecycleCalls++
        }

        override fun onUnload() {
            lifecycleCalls++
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

    private fun newSnapshot(vararg packages: String): DeclarationSnapshot {
        val registry = DeclarationRegistry()
        for (pkg in packages) registry.addPackage(ModDeclarationAdapter.toDescriptor(ModManifest(packageId = pkg)))
        return registry.freeze()
    }

    private fun newHost(snapshot: DeclarationSnapshot, methods: NativeMethodRegistry, logs: MutableList<String>) =
        ModRuntimeHost(
            snapshot = snapshot,
            entityKernel = newKernel(),
            nativeMethods = methods,
            logSink = { logs += it },
            runtime = FakeRuntime(),
        )

    @Test
    fun `onLoad 注册的命令进终表 且实参回写`() {
        val logs = ArrayList<String>()
        val methods = NativeMethodRegistry()
        val host = newHost(newSnapshot(PKG_A), methods, logs)

        val report = host.install(listOf(PKG_A to CommandMod("MODCMD_BUMP", delta = 1)))

        assertTrue(report.single().active)
        assertTrue(methods.has("MODCMD_BUMP"))
        val args = arrayOf(NativeParam(intValue = 41))
        assertNotNull(methods.find("MODCMD_BUMP")).execute(args)
        assertEquals(42L, args.single().intValue)
    }

    @Test
    fun `两包同名 fail-closed 先装者不被覆盖`() {
        val logs = ArrayList<String>()
        val methods = NativeMethodRegistry()
        val host = newHost(newSnapshot(PKG_A, PKG_B), methods, logs)

        val report = host.install(
            listOf(
                PKG_A to CommandMod("MODCMD_DUP", delta = 1),
                PKG_B to CommandMod("MODCMD_DUP", delta = 100),
            ),
        )

        assertEquals(listOf(true, false), report.map { it.active })
        assertTrue(report[1].failure is IllegalArgumentException)
        val args = arrayOf(NativeParam(intValue = 0))
        assertNotNull(methods.find("MODCMD_DUP")).execute(args)
        assertEquals(1L, args.single().intValue)
    }

    @Test
    fun `override 只能替换已存在的名字 拼错当场红`() {
        val logs = ArrayList<String>()
        val methods = NativeMethodRegistry()
        methods.register("HOSTCMD", NativeMethod { args -> args.forEach { it.intValue = 7L } })
        val host = newHost(newSnapshot(PKG_A), methods, logs)

        val report = host.install(listOf(PKG_A to CommandMod("HOSTCMD", delta = 2, useOverride = true)))

        assertTrue(report.single().active)
        val args = arrayOf(NativeParam(intValue = 1))
        assertNotNull(methods.find("HOSTCMD")).execute(args)
        assertEquals(3L, args.single().intValue)
        // 拼错名字的 override 在注册口当场红、不静默新增
        val badHost = newHost(newSnapshot(PKG_B), NativeMethodRegistry(), ArrayList())
        val bad = badHost.install(listOf(PKG_B to CommandMod("NOPE", delta = 1, useOverride = true)))
        assertFalse(bad.single().active)
        assertTrue(bad.single().failure is IllegalArgumentException)
    }
}
