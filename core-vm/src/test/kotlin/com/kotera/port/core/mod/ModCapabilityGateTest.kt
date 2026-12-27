package com.kotera.port.core.mod

import com.kotera.port.core.entity.ComponentFieldSpec
import com.kotera.port.core.entity.ComponentFieldType
import com.kotera.port.core.entity.ComponentSchema
import com.kotera.port.core.entity.EntityArchetype
import com.kotera.port.core.entity.EntityKernel
import com.kotera.port.core.fn.NativeMethodRegistry
import com.kotera.port.core.patch.DeclarationRegistry
import com.kotera.port.core.patch.DeclarationSnapshot
import com.kotera.port.modapi.EraMod
import com.kotera.port.modapi.ModApi
import com.kotera.port.modapi.ModApiCapability
import com.kotera.port.modapi.ModContext
import com.kotera.port.modapi.ModManifest
import com.kotera.port.modapi.RuntimeScheduler
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

private fun capKernel(): EntityKernel = EntityKernel(
    schemas = listOf(
        ComponentSchema(
            packageId = "demo",
            name = "Stats",
            fields = listOf(ComponentFieldSpec("hp", ComponentFieldType.INT)),
        ),
    ),
    relationshipSchemas = emptyList(),
    archetypes = listOf(EntityArchetype("Child", listOf("Stats"))),
)

private fun capSnapshot(vararg packages: String): DeclarationSnapshot {
    val registry = DeclarationRegistry()
    for (pkg in packages) {
        registry.addPackage(
            ModDeclarationAdapter.toDescriptor(ModManifest(packageId = pkg)),
        )
    }
    return registry.freeze()
}

private class CapRuntime : RuntimeScheduler {
    override val isOnMainThread: Boolean get() = true

    override fun submit(action: () -> Unit) = action()
}

/** 记录生命周期 trace 的能力声明 mod；[requiredCapabilities] 是唯一被测声明面。 */
private class CapMod(
    private val trace: MutableList<String>,
    private val label: String,
    override val requiredCapabilities: Set<ModApiCapability> = emptySet(),
    override val apiVersion: Int = ModApi.VERSION,
) : EraMod {
    override fun onLoad(context: ModContext) {
        trace += "$label:onLoad"
    }

    override fun onEnable() {
        trace += "$label:onEnable"
    }

    override fun onDisable() {
        trace += "$label:onDisable"
    }

    override fun onUnload() {
        trace += "$label:onUnload"
    }
}

private fun capHost(logs: MutableList<String>, vararg packages: String): ModRuntimeHost =
    ModRuntimeHost(
        snapshot = capSnapshot(*packages),
        entityKernel = capKernel(),
        nativeMethods = NativeMethodRegistry(),
        logSink = { logs += it },
        runtime = CapRuntime(),
    )

/**
 * v23 能力位闸（[ModRuntimeHost.install] 装载期）：声明集与宿主**真实接线**集求差，差集非空
 * 只拒该 mod（active=false、storage 数据整段留下、同批其余 mod 照常装载），同批多缺失位按
 * [ModApiCapability] 声明序（稳定序）列出；未声明能力位的 mod 走同一路径但差集恒空 = 行为与
 * v22 逐位不变。
 *
 * 拒绝通道与版本闸同形（同一条 `[pkg][ERROR] 版本协商失败` 日志 + per-mod 围栏），故这里的
 * 断言同时钉住「能力闸没有另造一套失败面」。
 */
class ModCapabilityGateTest {

    @Test
    fun `未声明能力位时能力闸完全旁路`() {
        val logs = mutableListOf<String>()
        val trace = mutableListOf<String>()
        val host = capHost(logs, "modA")
        val states = host.install(listOf("modA" to CapMod(trace, "modA")))
        assertTrue(states.single().active)
        assertEquals(listOf("modA:onLoad", "modA:onEnable"), trace)
        assertFalse(logs.any { it.contains("版本协商失败") }, "未声明能力位不该产生任何闸门日志：$logs")
    }

    @Test
    fun `声明未接线能力位时只拒该 mod 且不拖垮同批`() {
        val logs = mutableListOf<String>()
        val trace = mutableListOf<String>()
        val host = capHost(logs, "modA", "modB")
        val states = host.install(
            listOf(
                "modA" to CapMod(trace, "modA", setOf(ModApiCapability.DURABLE_STORY)),
                "modB" to CapMod(trace, "modB"),
            ),
        )
        val a = states.single { it.packageId == "modA" }
        val b = states.single { it.packageId == "modB" }
        assertFalse(a.active)
        val failure = assertIs<ModCapabilityMissingException>(a.failure)
        assertEquals(listOf(ModApiCapability.DURABLE_STORY), failure.missingCapabilities)
        assertEquals("modA", failure.packageId)
        assertTrue(b.active)
        assertEquals(listOf("modB:onLoad", "modB:onEnable"), trace)
        assertFalse(host.storage.isActive("modA"))
        assertTrue(host.storage.isActive("modB"))
        assertTrue(
            logs.any {
                it.contains("[modA][ERROR] 版本协商失败") &&
                    it.contains("ModCapabilityMissingException")
            },
            "能力闸必须复用版本闸那条失败通道：$logs",
        )
    }

    @Test
    fun `被拒 mod 的 storage 数据整段留下不破坏`() {
        val logs = mutableListOf<String>()
        val trace = mutableListOf<String>()
        val host = capHost(logs, "modA")
        host.storage.activate("modA")
        host.storage.apiFor("modA").put("k", "v")
        val states = host.install(
            listOf("modA" to CapMod(trace, "modA", setOf(ModApiCapability.AUDIO))),
        )
        assertFalse(states.single().active)
        assertFalse(host.storage.isActive("modA"))
        assertEquals(1, host.storage.sizeOf("modA"))
        // 被拒后段退回非激活：作者面读写当场 fail-closed（不许静默启用），但数据整段还在 ——
        // 重新 activate 就能读回原值，证明闸门只动了激活位、没碰数据。
        assertFailsWith<IllegalStateException> { host.storage.apiFor("modA").get("k") }
        host.storage.activate("modA")
        assertEquals("v", host.storage.apiFor("modA").get("k"))
        assertTrue(trace.isEmpty(), "被拒 mod 不进生命周期")
    }

    @Test
    fun `真实接线后同一声明放行`() {
        val logs = mutableListOf<String>()
        val trace = mutableListOf<String>()
        val host = capHost(logs, "modA")
        host.timing = ModTimingLedger()
        val states = host.install(
            listOf("modA" to CapMod(trace, "modA", setOf(ModApiCapability.TIMING))),
        )
        assertTrue(states.single().active)
        assertEquals(listOf("modA:onLoad", "modA:onEnable"), trace)
    }

    @Test
    fun `显式 wiring 覆盖支持集`() {
        val logs = mutableListOf<String>()
        val trace = mutableListOf<String>()
        val host = capHost(logs, "modA", "modB")
        host.configure(
            ModHostWiring(
                supportedCapabilities = setOf(ModApiCapability.CORE, ModApiCapability.DURABLE_STORY),
            ),
        )
        val states = host.install(
            listOf(
                "modA" to CapMod(trace, "modA", setOf(ModApiCapability.DURABLE_STORY)),
                "modB" to CapMod(trace, "modB", setOf(ModApiCapability.AUDIO)),
            ),
        )
        assertTrue(states.single { it.packageId == "modA" }.active)
        val b = states.single { it.packageId == "modB" }
        assertFalse(b.active)
        assertEquals(
            listOf(ModApiCapability.AUDIO),
            assertIs<ModCapabilityMissingException>(b.failure).missingCapabilities,
        )
    }

    @Test
    fun `多缺失位按枚举声明序稳定列出`() {
        val logs = mutableListOf<String>()
        val trace = mutableListOf<String>()
        val host = capHost(logs, "modA")
        val declared = linkedSetOf(
            ModApiCapability.TIMING,
            ModApiCapability.DURABLE_STORY,
            ModApiCapability.ROSTER,
        )
        val states = host.install(
            listOf("modA" to CapMod(trace, "modA", declared)),
        )
        assertEquals(
            listOf(
                ModApiCapability.ROSTER,
                ModApiCapability.DURABLE_STORY,
                ModApiCapability.TIMING,
            ),
            assertIs<ModCapabilityMissingException>(states.single().failure).missingCapabilities,
        )
    }

    @Test
    fun `版本闸先于能力闸`() {
        val logs = mutableListOf<String>()
        val trace = mutableListOf<String>()
        val host = capHost(logs, "modA")
        val states = host.install(
            listOf(
                "modA" to CapMod(
                    trace,
                    "modA",
                    setOf(ModApiCapability.AUDIO),
                    apiVersion = ModApi.VERSION + 1,
                ),
            ),
        )
        val failure = states.single().failure
        assertIs<ModApiVersionMismatchException>(failure)
        assertTrue(trace.isEmpty())
    }
}
