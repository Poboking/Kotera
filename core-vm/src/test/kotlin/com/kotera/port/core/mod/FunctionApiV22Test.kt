package com.kotera.port.core.mod

import com.kotera.port.core.entity.ComponentFieldSpec
import com.kotera.port.core.entity.ComponentFieldType
import com.kotera.port.core.entity.ComponentSchema
import com.kotera.port.core.entity.EntityArchetype
import com.kotera.port.core.entity.EntityKernel
import com.kotera.port.core.entity.RelationshipSchema
import com.kotera.port.core.fn.NativeMethod
import com.kotera.port.core.fn.NativeMethodRegistry
import com.kotera.port.core.fn.NativeParam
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
import kotlin.test.assertTrue

/**
 * FunctionApi v22 真反注册与覆盖回滚（P0-2）：Registration 撤销、链式覆盖逐层回滚、
 * 安装失败回滚撤走 onLoad 注册、重装不报重名、shutdown 恢复宿主实现。
 */
class FunctionApiV22Test {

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
        for (pkg in packages) {
            registry.addPackage(ModDeclarationAdapter.toDescriptor(ModManifest(packageId = pkg)))
        }
        return registry.freeze()
    }

    private class FakeRuntime : RuntimeScheduler {
        override val isOnMainThread: Boolean get() = true
        override fun submit(action: () -> Unit) = action()
    }

    private fun newHost(registry: NativeMethodRegistry, vararg packages: String): ModRuntimeHost =
        ModRuntimeHost(
            snapshot = newSnapshot(*packages),
            entityKernel = newKernel(),
            nativeMethods = registry,
            logSink = {},
            runtime = FakeRuntime(),
        )

    /** 宿主既有实现：把 STR 参数写成 host。 */
    private fun hostChat(): NativeMethod = NativeMethod { args -> args[0].strValue = "host" }

    private fun read(registry: NativeMethodRegistry, name: String): String {
        val arg = NativeParam(isString = true)
        registry.find(name)!!.execute(arrayOf(arg))
        return arg.strValue
    }

    @Test
    fun `register 返回的 Registration 撤销后函数消失且二次撤销幂等`() {
        val registry = NativeMethodRegistry()
        val api = NativeFunctionApi(registry)
        val registration = api.registerTracked("my_fn") { args -> args[0].intValue = 7L }
        assertTrue(registry.has("MY_FN"))
        val arg = NativeParam()
        registry.find("MY_FN")!!.execute(arrayOf(arg))
        assertEquals(7L, arg.intValue)
        registration.unregister()
        assertFalse(registry.has("MY_FN"))
        registration.unregister()
        assertFalse(registry.has("MY_FN"))
    }

    @Test
    fun `override 撤销恢复宿主实现并清掉覆盖留痕`() {
        val registry = NativeMethodRegistry()
        registry.register("CHAT", hostChat())
        val api = NativeFunctionApi(registry)
        val registration = api.overrideTracked("chat") { args -> args[0].strValue = "mod" }
        assertEquals("mod", read(registry, "CHAT"))
        assertEquals(listOf("CHAT"), registry.overriddenNames())
        registration.unregister()
        assertEquals("host", read(registry, "CHAT"))
        assertTrue(registry.overriddenNames().isEmpty())
    }

    @Test
    fun `链式覆盖逐层回滚且过期撤销不误删他人实现`() {
        val registry = NativeMethodRegistry()
        registry.register("CHAT", hostChat())
        val api = NativeFunctionApi(registry)
        val first = ModFunction { args -> args[0].strValue = "first" }
        val second = ModFunction { args -> args[0].strValue = "second" }
        val firstRegistration = api.overrideTracked("CHAT", first)
        val secondRegistration = api.overrideTracked("CHAT", second)
        assertEquals("second", read(registry, "CHAT"))
        firstRegistration.unregister()
        assertEquals("second", read(registry, "CHAT"), "过期 Registration 不得删掉后一层覆盖")
        assertTrue(registry.isOverridden("CHAT"))
        secondRegistration.unregister()
        assertEquals("first", read(registry, "CHAT"), "回滚到上一层实现")
        assertTrue(registry.isOverridden("CHAT"), "上一层仍是覆盖态，留痕不清理")
        firstRegistration.unregister()
        assertEquals("host", read(registry, "CHAT"))
        assertTrue(registry.overriddenNames().isEmpty())
    }

    @Test
    fun `安装失败回滚撤走 onLoad 注册的函数且重装同名不报重名`() {
        val registry = NativeMethodRegistry()
        val host = newHost(registry, "bad.mod")
        val failAfterRegister = object : EraMod {
            override fun onLoad(context: ModContext) {
                context.functions.register("MY_FN") { args -> args[0].intValue = 1L }
            }

            override fun onEnable() {
                error("故意在 onEnable 抛异常")
            }

            override fun onDisable() = Unit
            override fun onUnload() = Unit
        }
        val failed = host.install(listOf("bad.mod" to failAfterRegister))
        assertFalse(failed.single().active)
        assertFalse(registry.has("MY_FN"), "安装失败回滚必须撤回 onLoad 注册的函数")

        val reinstall = object : EraMod {
            override fun onLoad(context: ModContext) {
                context.functions.register("MY_FN") { args -> args[0].intValue = 2L }
            }

            override fun onEnable() = Unit
            override fun onDisable() = Unit
            override fun onUnload() = Unit
        }
        val reinstalled = host.install(listOf("bad.mod" to reinstall))
        assertTrue(reinstalled.single().active)
        assertTrue(registry.has("MY_FN"), "失败回滚后重装同名 Mod 不应撞重名")
        host.shutdown()
    }

    @Test
    fun `shutdown 撤销注册函数并把被覆盖的宿主实现恢复原样`() {
        val registry = NativeMethodRegistry()
        registry.register("CHAT", hostChat())
        val host = newHost(registry, "fn.mod")
        val mod = object : EraMod {
            override fun onLoad(context: ModContext) {
                context.functions.register("MY_FN") { args -> args[0].intValue = 5L }
                context.functions.override("CHAT") { args -> args[0].strValue = "mod" }
            }

            override fun onEnable() = Unit
            override fun onDisable() = Unit
            override fun onUnload() = Unit
        }
        assertTrue(host.install(listOf("fn.mod" to mod)).single().active)
        assertEquals("mod", read(registry, "CHAT"))
        host.shutdown()
        assertFalse(registry.has("MY_FN"), "onDisable / shutdown 必须撤销注册的函数")
        assertEquals("host", read(registry, "CHAT"), "覆盖回滚到宿主实现")
        assertTrue(registry.overriddenNames().isEmpty())
    }
}
