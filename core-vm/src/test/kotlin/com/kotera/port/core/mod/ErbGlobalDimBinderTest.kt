package com.kotera.port.core.mod

import com.kotera.port.core.patch.DeclarationRegistry
import com.kotera.port.core.vars.DimSpec
import com.kotera.port.modapi.DimType
import com.kotera.port.modapi.GlobalDimDecl
import com.kotera.port.modapi.ModManifest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 无前缀变量段的装配期消费者（MOD-OWN-1 B）：声明序 / 幂等 / 单条失败不打断 / 未声明 no-op /
 * 快照到 DimSpec 的翻译口径。
 */
class ErbGlobalDimBinderTest {

    private fun spec(name: String, vararg dims: Int): DimSpec =
        DimSpec(name = name, isStr = false, dims = dims, isGlobal = true, isSavedata = true)

    private val logs = ArrayList<String>()

    private fun newBinder(vararg groups: Pair<String, List<Pair<String, DimSpec>>>): ErbGlobalDimBinder =
        ErbGlobalDimBinder(groups.toMap()) { line -> logs += line }

    @Test
    fun `按声明序逐条声明并上屏且不碰别包`() {
        val binder = newBinder(
            "mod.a" to listOf("A_STATE" to spec("A_STATE", 3), "A_FLAG" to spec("A_FLAG")),
            "mod.b" to listOf("B_STATE" to spec("B_STATE")),
        )
        val declared = ArrayList<String>()
        assertEquals(2, binder.bind("mod.a") { declared += it.name })
        assertEquals(listOf("A_STATE", "A_FLAG"), declared)
        assertEquals(2, logs.count { it.contains("global-dim declared name=") })
        assertTrue(logs.all { it.startsWith("[mod.a]") })
        assertTrue(binder.hasDeclarations("mod.a"))
        assertTrue(binder.hasDeclarations("mod.b")) // 有声明只说明「表里有」，不代表已声明
        assertFalse(binder.hasDeclarations("mod.zzz"))
        assertFalse(declared.contains("B_STATE")) // 未 bind 的包一条都不碰
    }

    @Test
    fun `重装幂等 同包第二次 bind 不再声明也不再上屏`() {
        val binder = newBinder("mod.a" to listOf("A_STATE" to spec("A_STATE")))
        val declared = ArrayList<String>()
        assertEquals(1, binder.bind("mod.a") { declared += it.name })
        assertEquals(0, binder.bind("mod.a") { declared += it.name })
        assertEquals(listOf("A_STATE"), declared)
        assertEquals(1, logs.size)
    }

    @Test
    fun `任一条失败整包 fail-closed 且失败条目下次重试`() {
        val binder = newBinder(
            "mod.a" to listOf("A_BAD" to spec("A_BAD"), "A_OK" to spec("A_OK")),
        )
        val seen = ArrayList<String>()
        val declare: (DimSpec) -> Unit = {
            seen += it.name
            if (it.name == "A_BAD") error("boom")
        }
        val failure = assertFailsWith<IllegalArgumentException> { binder.bind("mod.a", declare) }
        assertTrue(failure.message!!.contains("A_BAD"))
        assertTrue(failure.message!!.contains("fail-closed"))
        // 全部条目都被尝试过（失败的不打断其余），失败原因上屏
        assertEquals(listOf("A_BAD", "A_OK"), seen)
        assertTrue(logs.any { it.contains("[ERROR][mod.erb]") && it.contains("A_BAD") && it.contains("boom") })
        // 失败不记成已声明：下次 install 只重试失败那条（自愈），已成功的不再声明
        assertFailsWith<IllegalArgumentException> { binder.bind("mod.a", declare) }
        assertEquals(listOf("A_BAD", "A_OK", "A_BAD"), seen)
    }

    @Test
    fun `未声明的包 bind 是纯 no-op`() {
        val binder = newBinder("mod.a" to listOf("A_STATE" to spec("A_STATE")))
        var calls = 0
        assertEquals(0, binder.bind("mod.zzz") { calls++ })
        assertEquals(0, calls)
        assertTrue(logs.isEmpty())
    }

    @Test
    fun `装载期快照到 DimSpec 的翻译口径 Global 且按 isSaved 落盘`() {
        val snapshot = DeclarationRegistry()
            .addPackage(
                ModDeclarationAdapter.toDescriptor(
                    ModManifest(
                        packageId = "mod.erb",
                        globalDims = listOf(
                            GlobalDimDecl("MOD_STATE", DimType.INT, dims = listOf(3)),
                            GlobalDimDecl("MOD_LABEL", DimType.STR, isSaved = false),
                        ),
                    ),
                ),
            )
            .freeze()
        val binder = ErbGlobalDimBinder(snapshot) { line -> logs += line }
        assertTrue(binder.hasDeclarations("mod.erb"))
        val declared = ArrayList<DimSpec>()
        assertEquals(2, binder.bind("mod.erb") { declared += it })
        assertEquals("MOD_STATE", declared[0].name)
        assertTrue(declared[0].isGlobal)
        assertTrue(declared[0].isSavedata)
        assertEquals(3, declared[0].dims.single())
        assertTrue(declared[1].isStr)
        assertFalse(declared[1].isSavedata)
    }
}
