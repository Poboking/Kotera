package com.kotera.port.core.mod

import com.kotera.port.core.code.CodeBuilder
import com.kotera.port.core.code.Opcode
import com.kotera.port.core.code.Program
import com.kotera.port.core.code.SlotAddr
import com.kotera.port.core.patch.ManifestCodec
import com.kotera.port.core.patch.ManifestSource
import com.kotera.port.core.patch.ModuleDescriptor
import com.kotera.port.core.proc.FuncMeta
import com.kotera.port.core.proc.FunctionTable
import com.kotera.port.core.proc.ProcessRuntime
import com.kotera.port.core.vars.DimSpec
import com.kotera.port.core.vars.VariableStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 口上包热追加（无感启用）的核心判据：
 * - 单模块 append 只扩尾段（base 函数下标逐位不变）；
 * - 五视图同源（program / FunctionTable / dispatch / eventRegistry 长度与键一致）；
 * - 运行中会话换视图后旧函数仍在、新函数可查；
 * - 声明面非空（私有维度）一律拒绝，不产出可安装计划。
 */
class ModHotAppenderTest {

    private fun compileBase(): Program {
        val b = CodeBuilder()
        val entry = b.declareFunction("ENTRY", b.here(), arity = 0, slotCount = 2)
        b.emit(Opcode._RET, SlotAddr.NONE, 0, 0, 0)
        b.declareFunction("BASEFN", b.here(), arity = 0, slotCount = 1)
        b.emit(Opcode._RET, SlotAddr.NONE, 0, 0, 1)
        return b.build(entry)
    }

    private val baseMetas = listOf(
        FuncMeta(index = 0, key = "ENTRY"),
        FuncMeta(index = 1, key = "BASEFN"),
    )

    private fun compileModule(fnKey: String): Program {
        val b = CodeBuilder()
        b.declareFunction(fnKey, b.here(), arity = 0, slotCount = 1)
        b.emit(Opcode._RET, SlotAddr.NONE, 0, 0, 0)
        return b.build(0)
    }

    private fun module(
        packageId: String = "mod.hot",
        fnKey: String = "ANEW",
        descriptor: ModuleDescriptor = ModuleDescriptor(packageId = packageId),
    ): Pair<ManifestSource, CompiledModule> {
        val source = ManifestSource("$packageId.manifest", ManifestCodec.encode(descriptor))
        val metas = listOf(FuncMeta(index = 0, key = fnKey))
        return source to CompiledModule(packageId, compileModule(fnKey), metas)
    }

    @Test
    fun `单模块热追加只扩尾段且五视图同源`() {
        val (source, compiled) = module()
        val result = ModHotAppender.append(
            ModHotAppender.HotAppendRequest(compileBase(), baseMetas, source, compiled),
        )
        if (result is ModHotAppender.Result.Rejected) error(result.reason)
        val applied = assertIs<ModHotAppender.Result.Applied>(result)
        assertEquals(1, applied.addedFunctions)
        assertEquals(3, applied.plan.program.functions.size)
        assertEquals(3, applied.plan.functionTable.all().size)
        assertEquals("ENTRY", applied.plan.functionTable.all()[0].key)
        assertEquals("BASEFN", applied.plan.functionTable.all()[1].key)
        assertEquals("ANEW", applied.plan.functionTable.all()[2].key)
        assertNull(applied.plan.functionDispatch, "无覆盖模块不产出 dispatch 覆盖表")
        assertNotNull(applied.plan.eventRegistry)
    }

    @Test
    fun `连续热追加两包尾段累计且 base 下标不变`() {
        val base = compileBase()
        val (sourceA, moduleA) = module("mod.a", "ANEW")
        val first = ModHotAppender.append(
            ModHotAppender.HotAppendRequest(base, baseMetas, sourceA, moduleA),
        ) as? ModHotAppender.Result.Applied ?: error("第一个包应可热追加")
        val (sourceB, moduleB) = module("mod.b", "BNEW")
        val second = ModHotAppender.append(
            ModHotAppender.HotAppendRequest(
                first.plan.program,
                first.plan.functionTable.all(),
                sourceB,
                moduleB,
            ),
        )
        val applied = assertIs<ModHotAppender.Result.Applied>(second)
        val keys = applied.plan.functionTable.all().map { it.key }
        assertEquals(listOf("ENTRY", "BASEFN", "ANEW", "BNEW"), keys)
        assertEquals(1, applied.addedFunctions)
    }

    @Test
    fun `运行中会话换视图后旧函数仍在且新函数可查`() {
        val (source, compiled) = module()
        val base = compileBase()
        val runtime = ProcessRuntime(
            program = base,
            store = VariableStore(),
            functionTable = FunctionTable(baseMetas),
        )
        val appended = ModHotAppender.append(
            ModHotAppender.HotAppendRequest(base, baseMetas, source, compiled),
        )
        if (appended is ModHotAppender.Result.Rejected) error(appended.reason)
        val applied = assertIs<ModHotAppender.Result.Applied>(appended)
        runtime.installHotViews(
            views = ProcessRuntime.LinkedViews.of(applied.plan),
            change = ProcessRuntime.HotViewChange.Append,
        )
        assertEquals(3, runtime.program.functions.size)
        assertEquals(3, runtime.currentFunctionMetas().size)
        assertEquals("BASEFN", runtime.currentFunctionMetas()[1].key)
        assertEquals("ANEW", runtime.currentFunctionMetas()[2].key)
        assertNull(runtime.functionDispatch)
    }

    @Test
    fun `带私有维度声明的包拒绝热启用`() {
        val descriptor = ModuleDescriptor(
            packageId = "mod.hot",
            privateDims = mapOf("ANEW" to listOf(DimSpec("V", isStr = false, dims = intArrayOf(2)))),
        )
        val (source, compiled) = module(descriptor = descriptor)
        val result = ModHotAppender.append(
            ModHotAppender.HotAppendRequest(compileBase(), baseMetas, source, compiled),
        )
        assertIs<ModHotAppender.Result.Rejected>(result)
    }

    @Test
    fun `声明链接序的包拒绝热启用`() {
        val descriptor = ModuleDescriptor(
            packageId = "mod.order",
            loadAfter = listOf("mod.other"),
        )
        val (source, compiled) = module(packageId = "mod.order", descriptor = descriptor)
        val result = ModHotAppender.append(
            ModHotAppender.HotAppendRequest(compileBase(), baseMetas, source, compiled),
        )
        assertIs<ModHotAppender.Result.Rejected>(result)
    }

    @Test
    fun `空模块不产出可安装计划`() {
        val descriptor = ModuleDescriptor(packageId = "mod.empty")
        val source = ManifestSource("mod.empty.manifest", ManifestCodec.encode(descriptor))
        val compiled = CompiledModule("mod.empty", compileBase(), emptyList())
        val result = ModHotAppender.append(
            ModHotAppender.HotAppendRequest(compileBase(), baseMetas, source, compiled),
        )
        assertIs<ModHotAppender.Result.Rejected>(result)
    }

    @Test
    fun `能力判定与追加判据同源`() {
        val (okSource, okModule) = module()
        assertIs<ModHotAppender.HotSafety.HotSafe>(
            ModHotAppender.assess(
                ModHotAppender.HotAppendRequest(compileBase(), baseMetas, okSource, okModule),
            ),
        )
        val descriptor = ModuleDescriptor(
            packageId = "mod.hot",
            privateDims = mapOf("ANEW" to listOf(DimSpec("V", isStr = false, dims = intArrayOf(2)))),
        )
        val (badSource, badModule) = module(descriptor = descriptor)
        val safety = ModHotAppender.assess(
            ModHotAppender.HotAppendRequest(compileBase(), baseMetas, badSource, badModule),
        )
        val needsRestart = assertIs<ModHotAppender.HotSafety.NeedsRestart>(safety)
        assertTrue(
            ModHotAppender.HotSafetyReason.VARIABLE_DIMS in needsRestart.reasons ||
                ModHotAppender.HotSafetyReason.DECLARATION_SURFACE in needsRestart.reasons,
            "私有维度包必须命中变量维度或声明面原因",
        )
    }

    @Test
    fun `拒绝结果携带结构化原因`() {
        val descriptor = ModuleDescriptor(
            packageId = "mod.order",
            loadAfter = listOf("mod.other"),
        )
        val (source, compiled) = module(packageId = "mod.order", descriptor = descriptor)
        val result = ModHotAppender.append(
            ModHotAppender.HotAppendRequest(compileBase(), baseMetas, source, compiled),
        )
        val rejected = assertIs<ModHotAppender.Result.Rejected>(result)
        assertTrue(ModHotAppender.HotSafetyReason.DEPENDENCY_ORDER in rejected.safety.reasons)
    }
}
