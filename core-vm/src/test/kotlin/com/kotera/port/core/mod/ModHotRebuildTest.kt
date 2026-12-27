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
import com.kotera.port.core.vars.VariableStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * 口上包热摘除（无感卸载）的核心判据：
 * - 从「base + 盘上剩余模块」重建后换视图，函数表允许回缩、base 下标逐位不变；
 * - 摘到空（plan = null）回 base 视图且五视图同源；
 * - 无活跃帧时尾段守卫放行（有帧的拒绝路径由 [ProcessRuntime.hasActiveFramesAtOrAbove]
 *   与 GameSession 的接线测试覆盖，真机帧现场不在这里造）；
 * - 全局槽变化 / 元数据长度不一致一律拒绝，不半挂载。
 */
class ModHotRebuildTest {

    private fun compileBase(): Program {
        val b = CodeBuilder()
        val entry = b.declareFunction("ENTRY", b.here(), arity = 0, slotCount = 2)
        b.emit(Opcode._RET, SlotAddr.NONE, 0, 0, 0)
        b.declareFunction("BASEFN", b.here(), arity = 0, slotCount = 1)
        b.emit(Opcode._RET, SlotAddr.NONE, 0, 0, 1)
        return b.build(entry)
    }

    /** 同 base，但多占一个全局槽（制造 globalSlots 不一致的重建产物）。 */
    private fun compileBaseWithGlobalSlot(): Program {
        val b = CodeBuilder()
        val entry = b.declareFunction("ENTRY", b.here(), arity = 0, slotCount = 2)
        b.emit(Opcode._RET, SlotAddr.NONE, 0, 0, 0)
        b.declareFunction("BASEFN", b.here(), arity = 0, slotCount = 1)
        b.emit(Opcode._RET, SlotAddr.NONE, 0, 0, 1)
        b.noteGlobalSlot(0)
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

    private fun module(packageId: String, fnKey: String): Pair<ManifestSource, CompiledModule> {
        val source = ManifestSource(
            "$packageId.manifest",
            ManifestCodec.encode(ModuleDescriptor(packageId = packageId)),
        )
        val metas = listOf(FuncMeta(index = 0, key = fnKey))
        return source to CompiledModule(packageId, compileModule(fnKey), metas)
    }

    /** 生产口径的重建链接：base + 盘上**剩余**模块（测试里直接给剩余清单）。 */
    private fun link(
        base: Program,
        baseMetas: List<FuncMeta>,
        vararg modules: Pair<ManifestSource, CompiledModule>,
    ): ModChainRuntimePlan = ModChainRuntimePlan.of(
        ModChainAssembler.assemble(
            sources = modules.map { it.first },
            compiledModules = modules.map { it.second },
            base = base,
            baseMetas = baseMetas,
            snapshot = null,
        ),
    ) ?: error("链接器旁路：测试模块应有新增函数")

    private fun runtimeWith(base: Program): ProcessRuntime = ProcessRuntime(
        program = base,
        store = VariableStore(),
        functionTable = FunctionTable(baseMetas),
    )

    @Test
    fun `重建摘掉尾包后函数表回缩且 base 下标不变`() {
        val base = compileBase()
        val runtime = runtimeWith(base)
        val (sourceA, moduleA) = module("mod.a", "ANEW")
        val (sourceB, moduleB) = module("mod.b", "BNEW")
        val installed = link(base, baseMetas, sourceA to moduleA, sourceB to moduleB)
        runtime.installHotViews(
            views = ProcessRuntime.LinkedViews.of(installed),
            change = ProcessRuntime.HotViewChange.Append,
        )
        assertEquals(
            listOf("ENTRY", "BASEFN", "ANEW", "BNEW"),
            runtime.currentFunctionMetas().map { it.key },
        )

        // 摘掉 B：从 base + 剩余 A 重建（不基于当前程序截尾），换视图允许回缩。
        val remaining = link(base, baseMetas, sourceA to moduleA)
        runtime.installHotViews(
            views = ProcessRuntime.LinkedViews.of(remaining),
            change = ProcessRuntime.HotViewChange.Rebuild(2),
        )
        assertEquals(
            listOf("ENTRY", "BASEFN", "ANEW"),
            runtime.currentFunctionMetas().map { it.key },
        )
        assertEquals("BASEFN", runtime.currentFunctionMetas()[1].key)
        assertNull(runtime.functionDispatch)
    }

    @Test
    fun `摘到空回 base 视图且视图同源`() {
        val base = compileBase()
        val runtime = runtimeWith(base)
        val (sourceA, moduleA) = module("mod.a", "ANEW")
        val installed = link(base, baseMetas, sourceA to moduleA)
        runtime.installHotViews(
            views = ProcessRuntime.LinkedViews.of(installed),
            change = ProcessRuntime.HotViewChange.Append,
        )
        runtime.installHotViews(
            views = ProcessRuntime.LinkedViews(
                program = base,
                functionTable = FunctionTable(baseMetas),
                dispatch = null,
                catalog = null,
                eventRegistry = null,
            ),
            change = ProcessRuntime.HotViewChange.Rebuild(2),
        )
        assertEquals(2, runtime.program.functions.size)
        assertEquals(2, runtime.currentFunctionMetas().size)
        assertEquals("ENTRY", runtime.currentFunctionMetas()[0].key)
        assertEquals("BASEFN", runtime.currentFunctionMetas()[1].key)
    }

    @Test
    fun `无活跃帧时尾段守卫放行`() {
        val runtime = runtimeWith(compileBase())
        assertFalse(runtime.hasActiveFramesAtOrAbove(2), "静止会话没有活跃帧，热摘除应放行")
    }

    @Test
    fun `全局槽变化的重建被拒绝`() {
        val base = compileBase()
        val runtime = runtimeWith(base)
        val changed = compileBaseWithGlobalSlot()
        val thrown = runCatching {
            runtime.installHotViews(
                views = ProcessRuntime.LinkedViews(
                    program = changed,
                    functionTable = FunctionTable(baseMetas),
                    dispatch = null,
                    catalog = null,
                    eventRegistry = null,
                ),
                change = ProcessRuntime.HotViewChange.Rebuild(2),
            )
        }
        assertTrue(thrown.isFailure, "全局槽变化必须 fail-closed")
        assertEquals(2, runtime.program.functions.size)
    }

    @Test
    fun `热换装按代次发布且派生屏蔽位图随快照重生`() {
        val base = compileBase()
        val runtime = ProcessRuntime(
            program = base,
            store = VariableStore(),
            functionTable = FunctionTable(baseMetas),
            disabledFunctions = setOf("BNEW"),
        )
        assertEquals(0, runtime.engineGeneration)
        assertTrue(runtime.stubbedFunctionNames.isEmpty())

        val (sourceA, moduleA) = module("mod.a", "ANEW")
        val (sourceB, moduleB) = module("mod.b", "BNEW")
        val installed = link(base, baseMetas, sourceA to moduleA, sourceB to moduleB)
        runtime.installHotViews(
            views = ProcessRuntime.LinkedViews.of(installed),
            change = ProcessRuntime.HotViewChange.Append,
        )
        assertEquals(1, runtime.engineGeneration)
        assertEquals(listOf("BNEW"), runtime.stubbedFunctionNames)

        val published = runtime.program
        val rejected = runCatching {
            runtime.installHotViews(
                views = ProcessRuntime.LinkedViews(
                    program = compileBaseWithGlobalSlot(),
                    functionTable = FunctionTable(baseMetas),
                    dispatch = null,
                    catalog = null,
                    eventRegistry = null,
                ),
                change = ProcessRuntime.HotViewChange.Rebuild(2),
            )
        }
        assertTrue(rejected.isFailure, "全局槽变化必须 fail-closed")
        assertSame(published, runtime.program, "失败换装不得发布新快照")
        assertEquals(1, runtime.engineGeneration)
        assertEquals(listOf("BNEW"), runtime.stubbedFunctionNames)
    }

    @Test
    fun `元数据长度不一致的重建被拒绝`() {
        val base = compileBase()
        val runtime = runtimeWith(base)
        val thrown = runCatching {
            runtime.installHotViews(
                views = ProcessRuntime.LinkedViews(
                    program = base,
                    functionTable = FunctionTable(baseMetas.take(1)),
                    dispatch = null,
                    catalog = null,
                    eventRegistry = null,
                ),
                change = ProcessRuntime.HotViewChange.Rebuild(2),
            )
        }
        assertTrue(thrown.isFailure, "元数据与程序不同长必须 fail-closed")
        assertEquals(2, runtime.program.functions.size)
    }
}
