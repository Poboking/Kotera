package com.kotera.port.core.mod

import com.kotera.port.core.entity.ComponentSchema
import com.kotera.port.core.entity.EntityArchetype
import com.kotera.port.core.entity.EntityKernel
import com.kotera.port.core.entity.PackageShortIdRegistry
import com.kotera.port.core.entity.RealCharaSlotProjector
import com.kotera.port.core.vars.CharacterTemplate
import com.kotera.port.core.vars.VariableStore
import com.kotera.port.modapi.MilestoneHandler
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 实体里程碑遍历器测试（FAMILY-READY M5 实体里程碑波）。
 *
 * 钉五件事：① 无注册 handler = 零成本旁路（连角色枚举都不发生）；② 有注册时对每个已投射
 * 实体按注册序派发（entity/charaNo/day 如实透传）；③ 单 handler 异常隔离（WARN + 其余
 * handler/实体照常）；④ unregister / evictPackage 撤销语义；⑤ 角色未投射 = 该角色不进遍历。
 */
class MilestoneRegistryTest {

    private class Fixture(rows: Int = 2) {
        val kernel = EntityKernel(
            listOf(ComponentSchema("m5.pkg", "NativeChara", emptyList())),
            emptyList(),
            listOf(EntityArchetype("PERSON", listOf("NativeChara"))),
        )
        val store = VariableStore()
        val projector = RealCharaSlotProjector(store, kernel)

        val pkgs = PackageShortIdRegistry()
        val pkgId: Int = pkgs.allocate("m5.pkg")

        init {
            store.charaSlotProjector = projector
            store.writeInt("MASTER", longArrayOf(0), -1L)
            // 先投射（project 分配角色行并绑定实体）——行号从 0 起，sweep 枚举 0..count-1 命中。
            repeat(rows) { projector.project(kernel.create(pkgId, "PERSON")) }
            repeat(rows) { i ->
                val no = (i + 1).toLong()
                store.registerTemplate(CharacterTemplate(no = no, name = "角色$no", csvNo = no))
                store.addCharacter(no)
            }
        }
    }

    @Test
    fun `无注册 handler 零成本旁路`() {
        val registry = MilestoneRegistry()
        val fixture = Fixture()
        assertEquals(0, registry.sweep(fixture.store, day = 5))
        assertTrue(!registry.hasHandlers)
    }

    @Test
    fun `有注册时逐实体派发 上下文如实透传`() {
        val registry = MilestoneRegistry()
        val fixture = Fixture(rows = 2)
        val seen = mutableListOf<String>()
        registry.register("m5.mod") { context -> seen += "${context.charaNo}@${context.day}" }

        val dispatched = registry.sweep(fixture.store, day = 5)

        assertEquals(2, dispatched, "2 个已投射实体 × 1 handler")
        assertEquals(listOf("0@5", "1@5"), seen)
    }

    @Test
    fun `单 handler 异常隔离 其余照常`() {
        val registry = MilestoneRegistry()
        val fixture = Fixture(rows = 2)
        val logs = mutableListOf<String>()
        registry.logSink = { logs += it }
        val seen = mutableListOf<Int>()
        registry.register("m5.bad") { error("milestone-boom") }
        registry.register("m5.good") { context -> seen += context.charaNo }

        val dispatched = registry.sweep(fixture.store, day = 7)

        assertEquals(4, dispatched, "2 实体 × 2 handler 都派发（坏的隔离、好的照常）")
        assertEquals(listOf(0, 1), seen)
        assertEquals(2, logs.size, "每个实体一次隔离 WARN")
        assertTrue(logs.all { it.contains("m5.bad") && it.contains("milestone-boom") })
    }

    @Test
    fun `unregister 与 evictPackage 撤销语义`() {
        val registry = MilestoneRegistry()
        val fixture = Fixture(rows = 1)
        val seen = mutableListOf<String>()
        val handler = MilestoneHandler { seen += "kept" }
        val reg = registry.register("m5.a", handler)
        registry.register("m5.b") { seen += "b" }

        registry.sweep(fixture.store, day = 1)
        assertEquals(listOf("kept", "b"), seen)

        reg.unregister()
        seen.clear()
        registry.sweep(fixture.store, day = 2)
        assertEquals(listOf("b"), seen, "逐项撤销只摘自己的注册")

        registry.evictPackage("m5.b")
        seen.clear()
        assertTrue(!registry.hasHandlers, "按包清场后无注册")
        assertEquals(0, registry.sweep(fixture.store, day = 3))
    }

    @Test
    fun `未投射角色不进遍历`() {
        val registry = MilestoneRegistry()
        val fixture = Fixture(rows = 2)
        // 摘掉投射器：遍历器拿不到实体身份 ⇒ 零派发（不发明身份，M5 诚实口径）。
        fixture.store.charaSlotProjector = null
        registry.register("m5.mod") { error("不该被调到") }
        assertEquals(0, registry.sweep(fixture.store, day = 1))
    }
}
