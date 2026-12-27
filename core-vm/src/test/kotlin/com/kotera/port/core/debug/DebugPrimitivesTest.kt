package com.kotera.port.core.debug

import com.kotera.port.core.code.Assembler
import com.kotera.port.core.code.Program
import com.kotera.port.core.expr.StrLiteral
import com.kotera.port.core.proc.FuncMeta
import com.kotera.port.core.proc.FunctionTable
import com.kotera.port.core.proc.ProcessRuntime
import com.kotera.port.core.stmt.Argument
import com.kotera.port.core.stmt.ExpressionArgument
import com.kotera.port.core.stmt.FunctionCode
import com.kotera.port.core.stmt.InstructionStmt
import com.kotera.port.core.stmt.PrintSpec
import com.kotera.port.core.stmt.PrintStmt
import com.kotera.port.core.stmt.Statement
import com.kotera.port.core.vars.DimSpec
import com.kotera.port.core.vars.VarWriteProbe
import com.kotera.port.core.vars.VariableStore
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * DEBUG-API v1 的六条原语（`statementProbe` 之外的通用调试面）：
 * 语句前闸 / 暂停握手 / 实时帧栈 / 局部变量分页 / trace 总线 / 能力位。
 *
 * 装置口径与 [com.kotera.port.core.proc.StatementProbeTest] 一致：合成小程序 + 真 sem 语句，
 * 不起会话、不读真语料；暂停类用例用「VM 线程 + 主线程 awaitPaused」的真并发跑。
 */
class DebugPrimitivesTest {

    private var vmThread: Thread? = null

    @AfterTest
    fun tearDown() {
        // 用例失败时不能让 VM 线程挂着把测试进程钉住：先解冻，再放弃 join。
        vmThread?.let { t ->
            if (t.isAlive) {
                t.interrupt()
                t.join(2_000)
            }
        }
    }

    private fun literalStr(s: String) = ExpressionArgument(StrLiteral(s))

    private fun printStmt(text: String = "hello"): PrintStmt =
        PrintStmt(PrintSpec.parse(FunctionCode.PRINTL)!!, literalStr(text), 1, FunctionCode.PRINTL.name)

    /** `PRINTL stmt#0; _HALT`：一条真实语句，pc = 0、line = 1、函数键 = MAIN。 */
    private fun helloProgram(stmt: Statement = printStmt()): Program = Assembler.assemble(
        """
        PRINTL stmt#0
        _HALT
        """.trimIndent(),
        statements = listOf(stmt),
    )

    private fun runtime(program: Program, store: VariableStore = VariableStore()): ProcessRuntime =
        // 根帧要有元数据才会真的进变量层（`onFunctionEnter` 对 meta == null 直接返回）——
        // 帧栈/局部变量这类用例必须给 MAIN 一条 FunctionTable 记录，否则读到的永远是空栈。
        ProcessRuntime(
            program,
            store,
            FunctionTable(listOf(FuncMeta(index = 0, key = "MAIN", name = "MAIN"))),
        )

    /** 在后台线程跑一局，返回线程（用例自己 await / resume）。 */
    private fun runAsync(rt: ProcessRuntime): Thread =
        thread(name = "debug-primitives-vm") { rt.execute() }.also { vmThread = it }

    // ------------------------------------------------------------------
    // 1. 语句前闸：停在目标语句**之前**，恢复后执行同一条、且只执行一次
    // ------------------------------------------------------------------

    @Test
    fun `语句前闸停在执行之前 恢复后同一条语句执行且仅一次`() {
        val store = VariableStore()
        val rt = runtime(helloProgram(), store)
        var probes = 0
        rt.beforeStatementProbe = BeforeStatementProbe { ctx ->
            probes++
            assertEquals(0, ctx.pc, "闸给的是目标语句的 marker pc")
            assertEquals(0, ctx.depth, "depth 0 = 最外层")
            assertEquals("main", ctx.function)
            assertEquals(1, ctx.line)
            true
        }

        val t = runAsync(rt)
        val paused = rt.awaitPaused(10_000)
        assertNotNull(paused, "装了探针且返回 true ⇒ 必须真的停住")

        // 停住时：语句**还没执行**（输出为空）——这就是「执行前」的定义。
        assertEquals(PauseReason.BREAKPOINT, paused.reason)
        assertEquals(0, paused.pc)
        assertEquals(1L, paused.generation, "首代 = 1")
        assertEquals("", rt.output.toString())

        rt.resume()
        t.join(10_000)
        assertEquals("hello\n", rt.output.toString(), "恢复后执行同一条语句")
        assertEquals(1, probes, "同一条语句不会二次过闸（暂停不重放、不重复计步）")
        assertTrue(!rt.pauseState().paused, "恢复后 paused 必须为 false")
    }

    // ------------------------------------------------------------------
    // 2. 暂停握手：请求 → 真停住 → reason 透传 → resume 清位
    // ------------------------------------------------------------------

    @Test
    fun `requestPause 的原因透传到 PauseState 且 resume 幂等`() {
        val rt = runtime(helloProgram())
        rt.requestPause(PauseReason.STEP)

        val t = runAsync(rt)
        val paused = rt.awaitPaused(10_000)
        assertNotNull(paused)
        assertEquals(PauseReason.STEP, paused.reason, "探针缺席时 reason 只可能来自 requestPause")
        assertEquals(1L, paused.generation)

        rt.resume()
        rt.resume() // 幂等：第二次不报错、不再推 generation
        t.join(10_000)
        assertEquals(1L, rt.pauseState().generation)
    }

    // ------------------------------------------------------------------
    // 2'. 冻结位的撤销窗口：前置条件为假 ⇒ 不落停、不推代（否则会停在一次
    //     永远不会再来的 resume 上：宿主已经解冻过了）
    // ------------------------------------------------------------------

    @Test
    fun `落停前置条件为假时按正常恢复返回且不推代`() {
        val ctl = DebugPauseController()
        assertTrue(ctl.park(PauseReason.HOST_REQUEST, 3, null) { false }, "撤销窗口 = 一次正常恢复")
        assertTrue(!ctl.isPaused, "没落停就不许发布 paused")
        assertEquals(PauseState.IDLE, ctl.pauseState(), "撤销窗口不写任何快照")
    }

    @Test
    fun `未暂停时 frames 为空 locals 给 E_NOT_PAUSED`() {
        val rt = runtime(helloProgram())
        assertEquals(PauseState.IDLE, rt.pauseState())
        assertTrue(rt.frames().isEmpty())
        assertEquals(DebugErrorCode.NOT_PAUSED, rt.locals(0, 0, 4).error)
        assertEquals(DebugErrorCode.NOT_PAUSED, rt.localElements(0, "LOCAL", 0, 4).error)

        rt.execute()
        assertEquals("hello\n", rt.output.toString(), "无调试钩子时既有语义零变化")
    }

    // ------------------------------------------------------------------
    // 3/5. 实时帧栈 + 局部变量分页（停住的那一刻读）
    // ------------------------------------------------------------------

    @Test
    fun `暂停时可读实时帧栈与局部变量且大数组只给一页`() {
        val store = VariableStore()
        val rt = runtime(helloProgram(), store)
        var writeError: Throwable? = null
        rt.beforeStatementProbe = BeforeStatementProbe {
            // 在 VM 线程、帧内写入：LOCAL:0 = 42（模拟脚本已经跑过一段赋值）
            runCatching { store.writeInt("LOCAL", longArrayOf(0), 42L) }.onFailure { writeError = it }
            true
        }

        val t = runAsync(rt)
        assertNotNull(rt.awaitPaused(10_000))
        assertNull(writeError, "夹具写 LOCAL 失败：${writeError}")

        val frames = rt.frames()
        assertEquals(1, frames.size, "最外层只有 main 一帧")
        val top = frames.single()
        assertEquals(0, top.index, "index 0 = 最外层")
        assertEquals("main", top.function?.lowercase(), "函数名按 FunctionTable 元数据给出")
        assertEquals(0, top.pc, "当前挂起指令 = 待执行语句的 marker pc")
        assertEquals(1, top.line)
        assertEquals(-1, top.callSitePc, "最外层没有建帧调用点")

        val page = rt.locals(0, 0, 4)
        assertNull(page.error)
        assertTrue(page.total >= 4, "LOCAL/LOCALS/ARG/ARGS 四个内建槽总要列出，实际 ${page.total}")
        assertEquals(4, page.vars.size, "limit = 4 只给四条")
        assertEquals("LOCAL", page.vars[0].name)
        assertEquals(LocalKind.INT, page.vars[0].kind)
        assertEquals("LOCALS", page.vars[1].name)
        assertEquals(LocalKind.STR, page.vars[1].kind)
        assertTrue(page.vars[0].total >= 1)

        val elem = rt.localElements(0, "LOCAL", 0, 2)
        assertNull(elem.error)
        assertEquals(page.vars[0].total, elem.total)
        assertEquals(42L, elem.ints?.get(0), "元素页按需取值，不深拷贝整张数组")
        assertEquals(2, elem.ints?.size, "limit = 2")

        // 越界分页：limit 超硬上限 ⇒ 明确错误码，不静默截断
        assertEquals(DebugErrorCode.BAD_RANGE, rt.locals(0, 0, 1_000_000).error)
        assertEquals(DebugErrorCode.BAD_FRAME, rt.locals(9, 0, 1).error)
        assertEquals(DebugErrorCode.BAD_NAME, rt.localElements(0, "NOPE", 0, 1).error)

        rt.resume()
        t.join(10_000)
        assertEquals("hello\n", rt.output.toString())
    }

    // ------------------------------------------------------------------
    // 6. trace 总线：语句事件带 site/pc/function/depth/kind，turnId 在回合边界自增
    // ------------------------------------------------------------------

    @Test
    fun `trace 总线发出语句与回合事件且 seq 单调`() {
        val events = ArrayList<TraceEvent>()
        val rt = runtime(helloProgram())
        rt.traceSink = TraceSink { events.add(it) }

        rt.execute()

        val statements = events.filterIsInstance<StatementTrace>()
        assertEquals(1, statements.size, "一条真实语句一条事件（_HALT 不是 marker 语句）")
        val s = statements.single()
        assertEquals(TraceKind.STATEMENT, s.kind)
        assertEquals(0, s.pc)
        assertEquals(0, s.depth)
        assertEquals("main", s.function)
        assertEquals("MAIN", s.site?.function?.uppercase(), "site.function 用源码书写名")
        assertEquals(1, s.line)
        assertEquals("Normal", s.outcome)
        assertEquals(0L, s.turnId, "纯测试宿主 turnId 恒 0")

        assertEquals(1, events.filterIsInstance<TurnTrace>().size, "首个事件前补一条回合起始")
        assertTrue(events.zipWithNext().all { (a, b) -> a.seq < b.seq }, "seq 必须严格单调")
        assertTrue(events.all { it.turnId == 0L })
    }

    @Test
    fun `变量写 trace 与既有 writeProbe 串联`() {
        val store = VariableStore()
        val writes = ArrayList<TraceEvent>()
        val rt = runtime(helloProgram(), store)
        rt.traceSink = TraceSink { writes.add(it) }
        rt.beforeStatementProbe = BeforeStatementProbe {
            store.writeInt("LOCAL", longArrayOf(0), 42L)
            true
        }
        rt.attachVarWriteTrace()
        try {
            val t = runAsync(rt)
            assertNotNull(rt.awaitPaused(10_000))
            rt.resume()
            t.join(10_000)
        } finally {
            rt.detachVarWriteTrace()
        }
        val w = writes.filterIsInstance<VarWriteTrace>().single()
        assertEquals("LOCAL", w.name)
        assertEquals(0L, w.indices?.get(0))
        assertEquals("0", w.old, "写前旧值")
        assertEquals("42", w.new)
    }

    // ------------------------------------------------------------------
    // 6'. traceSink 自动接管变量写通道（T5）+ 标量下标为 null（T11）
    // ------------------------------------------------------------------

    @Test
    fun `只设 traceSink 自动串上变量写且清空后恢复原探针`() {
        val store = VariableStore()
        val original = object : VarWriteProbe {
            override fun watches(name: String): Boolean = false
        }
        store.writeProbe = original
        val events = ArrayList<TraceEvent>()
        val rt = runtime(helloProgram(), store)
        rt.traceSink = TraceSink { events.add(it) }
        try {
            rt.beforeStatementProbe = BeforeStatementProbe {
                store.writeInt("LOCAL", longArrayOf(0), 42L)
                true
            }
            val t = runAsync(rt)
            assertNotNull(rt.awaitPaused(10_000))
            rt.resume()
            t.join(10_000)
        } finally {
            rt.traceSink = null
        }
        assertSame(original, store.writeProbe, "清空 sink 必须把宿主原来的 writeProbe 原样换回")
        assertEquals(
            1,
            events.filterIsInstance<VarWriteTrace>().size,
            "只设 sink 就要收到变量写事件，且低级入口不会二次包装形成重复事件",
        )
    }

    @Test
    fun `标量写事件的 indices 为 null 而不是空数组`() {
        val store = VariableStore()
        store.declareUserVar(DimSpec("SCAL_TEST", isStr = false, dims = intArrayOf()))
        val events = ArrayList<TraceEvent>()
        val rt = runtime(helloProgram(), store)
        rt.traceSink = TraceSink { events.add(it) }
        try {
            rt.beforeStatementProbe = BeforeStatementProbe {
                store.writeInt("SCAL_TEST", longArrayOf(), 3L) // 0 维用户变量 = 标量
                true
            }
            val t = runAsync(rt)
            assertNotNull(rt.awaitPaused(10_000))
            rt.resume()
            t.join(10_000)
        } finally {
            rt.traceSink = null
        }
        val w = events.filterIsInstance<VarWriteTrace>().single()
        assertEquals("SCAL_TEST", w.name)
        assertNull(w.indices, "标量（空下标）按契约给 null，不拿空数组冒充零维")
    }

    // ------------------------------------------------------------------
    // 3'. 实时帧栈的返回形态（T7）
    // ------------------------------------------------------------------

    @Test
    fun `frames 返回不可修改快照且非暂停态为空`() {
        val rt = runtime(helloProgram())
        rt.requestPause(PauseReason.STEP)
        val t = runAsync(rt)
        assertNotNull(rt.awaitPaused(10_000))
        val frames = rt.frames()
        assertEquals(1, frames.size)
        assertFailsWith<UnsupportedOperationException> {
            @Suppress("UNCHECKED_CAST")
            (frames as MutableList<FrameView>).add(frames.single())
        }
        rt.resume()
        t.join(10_000)
        assertTrue(rt.frames().isEmpty(), "非暂停态必须返回空表")
    }

    // ------------------------------------------------------------------
    // 7. 能力位 / 错误快照
    // ------------------------------------------------------------------

    @Test
    fun `能力位声明 v1 全部可用`() {
        val caps = runtime(helloProgram()).debugCapabilities()
        assertEquals(DEBUG_API_VERSION, caps.apiVersion)
        assertTrue(caps.beforeStatement && caps.pauseAck && caps.liveFrames && caps.locals && caps.trace)
        assertTrue(caps.sourceMap)
    }

    @Test
    fun `错误快照统一形状且只带位置不带变量值`() {
        val rt = runtime(
            Assembler.assemble(
                """
                PRINTL stmt#0
                THROW stmt#1
                _HALT
                """.trimIndent(),
                statements = listOf(
                    printStmt(),
                    com.kotera.port.core.stmt.InstructionStmt(FunctionCode.THROW, literalStr("boom"), 1, "THROW"),
                ),
            ),
        )
        val error = runCatching { rt.execute() }.exceptionOrNull()
        assertNotNull(error)
        val snapshot = rt.errorSnapshot(error)
        assertEquals(ErrorCode.CODE_EE, snapshot.code)
        assertEquals("boom", snapshot.message)
        assertEquals("main", snapshot.site?.function?.lowercase())
        assertEquals(2, snapshot.site?.line)
        assertTrue(snapshot.frames.isNotEmpty(), "帧链来自异常离栈镜像")
        assertEquals(0, snapshot.frames.first().index, "快照帧序与实时帧栈一致：最外层在前")
        assertTrue(snapshot.frames.none { it.function == null && it.pc < 0 })
    }
}
