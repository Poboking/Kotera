package com.kotera.port.core.proc

import com.kotera.port.core.code.Assembler
import com.kotera.port.core.code.Program
import com.kotera.port.core.code.StmtEnv
import com.kotera.port.core.code.VmConfig
import com.kotera.port.core.err.CodeEE
import com.kotera.port.core.expr.IntLiteral
import com.kotera.port.core.frontend.Symbols
import com.kotera.port.core.expr.StrLiteral
import com.kotera.port.core.fn.BuiltinHost
import com.kotera.port.core.stmt.ExpressionArgument
import com.kotera.port.core.stmt.Statement
import com.kotera.port.core.stmt.FunctionCode
import com.kotera.port.core.stmt.InstructionStmt
import com.kotera.port.core.vars.VariableStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * B24 重投链（4.981 蛇版 BEFORE_THROW / BEFORE_ERROR 事件钩子）执行相位单测。
 *
 * 语义权威 = `reference/emuera-skia-4.981/Emuera/Runtime/Script/Process.cs:365-459`
 * （DoScript catch 四段）、`Process.ScriptProc.cs:784-832`（THROW 钩子分派）、
 * `Process.State.cs:528-563`（BEFORE_* 帧结束重投）。1.824 `Process.cs:438-478` 是单段
 * 直接分派（无状态位 / 无 pending / 无重投）——按 4.981 形实现，代际差见
 * `.workbuddy/GAP-BTCHAIN1.md` §1 段数差表。落点 = `ProcessRuntime.kt` 事件重投区块。
 *
 * 对拍四格的语料面场景（`fixtures/pc-cmp/PC-CMP-02A-BT-WALK.ERB` 的桶序）在这里用
 * 手工汇编逐位对齐：NO 档 = DRIVER,PRI,PRI2,PL,N（PL 排他桶一次，B23 的 ORDER diff
 * 不在本波判据）、absent THROWN；YES 档 = 零派发、原异常照抛。
 */
class BeforeThrowChainTest {

    // ------------------------------------------------------------------
    // 夹具（ProcessRuntimeTest / CompatiCallConfigTest 同款装置）
    // ------------------------------------------------------------------

    private class Env(
        override val line: Int,
        override val functionKey: String = "MAIN",
    ) : StmtEnv {
        override val pc: Int = 12
        override val functionName: String = functionKey
    }

    /** `THROW PC-CMP-02A`（5 行 = pc-cmp 夹具的 THROW 行位）。 */
    private fun throwStmt(msg: String = "PC-CMP-02A", line: Int = 5): Statement =
        InstructionStmt(FunctionCode.THROW, ExpressionArgument(StrLiteral(msg)), line, "THROW $msg")

    /** `ASSERT 0`（`Process.cs:1790-1795` 同源文案）。 */
    private fun assertStmt(line: Int = 3): Statement =
        InstructionStmt(FunctionCode.ASSERT, ExpressionArgument(IntLiteral(0L)), line, "ASSERT 0")

    private fun runtime(
        program: Program,
        metas: List<FuncMeta>,
        overrides: Map<String, String> = emptyMap(),
        store: VariableStore = VariableStore(),
    ): ProcessRuntime {
        val host = object : BuiltinHost {
            override val configOverrides: Map<String, String> = overrides
        }
        return ProcessRuntime(program, store, FunctionTable(metas), VmConfig(), builtinHost = host)
    }

    /** 带语句池的装配（`THROW stmt#0` / `ASSERT stmt#0` 的 AST 供体）。 */
    private fun assemble(src: String, statements: List<Statement>): Program =
        Assembler.assemble(src.trimIndent(), emptyList(), statements)

    /** 事件成员的桶位/旗标说明（[meta] 的命名参数形状，避免长实参表）。 */
    private class MetaSpec(
        val key: String,
        val event: Boolean = false,
        val only: Boolean = false,
        val pri: Boolean = false,
        val later: Boolean = false,
        val single: Boolean = false,
    )

    private fun meta(program: Program, name: String, spec: MetaSpec): FuncMeta {
        val idx = program.functions.indexOfFirst { it.name.equals(name, ignoreCase = true) }
        assertTrue(idx >= 0, "函数 $name 不在程序中")
        return FuncMeta(
            index = idx,
            key = spec.key.uppercase(),
            name = name,
            isEvent = spec.event,
            isOnly = spec.only,
            isPri = spec.pri,
            isLater = spec.later,
            isSingle = spec.single,
            defIndex = idx,
        )
    }

    /** bt-walk 成员序：PRI, PRI2（桶 1）→ N（桶 2）；PL（#PRI #LATER）排他桶 1。 */
    private fun walkProgram(): Program = Assembler.assemble(
        """
        .func main slots=1
          _HALT

        .func btpri slots=2
          _PRINT_LITERAL "PRI", 1
          _RET

        .func btpri2 slots=2
          _PRINT_LITERAL "PRI2", 1
          _RET

        .func btpl slots=2
          _PRINT_LITERAL "PL", 1
          _RET

        .func btn slots=2
          _PRINT_LITERAL "N", 1
          _RET
        """,
    )

    private fun walkMetas(program: Program): List<FuncMeta> = listOf(
        meta(program, "BTPRI", MetaSpec("BEFORE_THROW", event = true, pri = true)),
        meta(program, "BTPRI2", MetaSpec("BEFORE_THROW", event = true, pri = true)),
        meta(program, "BTPL", MetaSpec("BEFORE_THROW", event = true, pri = true, later = true)),
        meta(program, "BTN", MetaSpec("BEFORE_THROW", event = true)),
    )

    private val yesSwitch = mapOf("DISABLE BEFORE_ERROR/THROW EVENTS" to "YES")

    // ------------------------------------------------------------------
    // THROW 侧（Process.ScriptProc.cs:784-832 + Process.State.cs:528-540）
    // ------------------------------------------------------------------

    @Test
    fun `NO档 THROW 派发 BEFORE_THROW 按桶序执行 完成后以 THROW 行重投`() {
        val program = walkProgram()
        val rt = runtime(program, walkMetas(program))
        val e = assertFailsWith<CodeEE> { rt.executeStatement(throwStmt(), Env(5)) }
        // 桶序（#PRI #LATER 并列加桶，B23 已落码 = PC 同形 PL 两次）；
        // absent PCMARK-BT-THROWN 形 = THROW 后续不执行。
        assertEquals("PRI\nPRI2\nPL\nN\nPL\n", rt.output.toString())
        // Process.State.cs:539 重投：消息 = 原始 THROW 消息、位置 = THROW 指令行（Env 的行）。
        assertEquals("PC-CMP-02A", e.message)
        assertEquals(5, e.line)
        assertEquals(12, e.pc)
    }

    @Test
    fun `NO档 ONLY 成员命中即终止整链 重投照常`() {
        val program = Assembler.assemble(
            """
            .func main slots=1
              _HALT

            .func btonly slots=2
              _PRINT_LITERAL "ONLY", 1
              _RET

            .func btpri slots=2
              _PRINT_LITERAL "PRI", 1
              _RET
            """,
        )
        val rt = runtime(
            program,
            listOf(
                meta(program, "BTONLY", MetaSpec("BEFORE_THROW", event = true, only = true)),
                meta(program, "BTPRI", MetaSpec("BEFORE_THROW", event = true, pri = true)),
            ),
        )
        val e = assertFailsWith<CodeEE> { rt.executeStatement(throwStmt("PC-CMP-02B"), Env(5)) }
        assertEquals("ONLY\n", rt.output.toString())
        assertEquals("PC-CMP-02B", e.message)
    }

    @Test
    fun `YES档 零派发 原异常照抛文案逐字同`() {
        val program = walkProgram()
        val rt = runtime(program, walkMetas(program), overrides = yesSwitch)
        val e = assertFailsWith<CodeEE> { rt.executeStatement(throwStmt(), Env(5)) }
        // Process.ScriptProc.cs:819 开关门 + :822-823 ClearPendingThrow + 直接抛：
        // BEFORE_* 成员零执行（bthook 保守形的 YES 档判据）。
        assertEquals("", rt.output.toString())
        assertEquals("PC-CMP-02A", e.message)
        // 位置章 = 语句层原语义（stampPosition），与重投链无关。
        assertEquals("MAIN", e.funcName)
    }

    @Test
    fun `NO档 无 BEFORE_THROW 定义时原异常照抛`() {
        val program = Assembler.assemble(
            """
            .func main slots=1
              _HALT
            """,
        )
        val rt = runtime(program, emptyList())
        val e = assertFailsWith<CodeEE> { rt.executeStatement(throwStmt(), Env(5)) }
        assertEquals("", rt.output.toString())
        assertEquals("PC-CMP-02A", e.message)
    }

    @Test
    fun `NO档 非事件同名 BEFORE_THROW 走 CalleventToNonEventFunc`() {
        val program = Assembler.assemble(
            """
            .func main slots=1
              _HALT

            .func btplain slots=2
              _PRINT_LITERAL "PLAIN", 1
              _RET
            """,
        )
        // @BEFORE_THROW 声明成普通函数（isEvent=false）＝ CallEventFunction 的
        // GetEventLabels 空 + GetNonEventLabel 命中（CalledFunction.cs:143-149）。
        val rt = runtime(program, listOf(meta(program, "BTPLAIN", MetaSpec("BEFORE_THROW"))))
        val e = assertFailsWith<CodeEE> { rt.executeStatement(throwStmt(), Env(5)) }
        // CalleventToNonEventFunc 当场抛（含文件:行号），PL 成员不执行、不静默跳过。
        assertTrue(
            e.message!!.contains("BEFORE_THROW"),
            "文案应点名事件名: ${e.message}",
        )
        assertEquals("", rt.output.toString())
    }

    @Test
    fun `BEFORE_THROW 帧内 THROW 打印后继续 完成后重投外层消息`() {
        // 语句池 0 = 成员体内的内层 THROW（ScriptProc.cs:808-812 打印后 break）。
        val program = assemble(
            """
            .func main slots=1
              _HALT

            .func btin slots=2
              _PRINT_LITERAL "A", 1
              THROW stmt#0
              _PRINT_LITERAL "B", 1
              _RET
            """,
            listOf(throwStmt("INNER", 3)),
        )
        val rt = runtime(
            program,
            listOf(meta(program, "BTIN", MetaSpec("BEFORE_THROW", event = true))),
        )
        val e = assertFailsWith<CodeEE> { rt.executeStatement(throwStmt(), Env(5)) }
        // 内层 THROW 打印（原版 console.PrintSingleLine 同位）、不重投不终止成员；
        // 成员 RETURN 正常走完后外层 pending 重投（外层消息，非 INNER）。
        assertEquals("A\nINNER\nB\n", rt.output.toString())
        assertEquals("PC-CMP-02A", e.message)
    }

    // ------------------------------------------------------------------
    // 顶层 catch（Process.cs:365-459 四段；begin 流程端到端）
    // ------------------------------------------------------------------

    @Test
    fun `名单分类 BEFORE_THROW 与 BEFORE_ERROR 是事件名`() {
        // 装载期分类面（skia IdentifierDictionary.cs:68-69 的 IsEventLabelName）：本文件其余
        // 用例用手工 FuncMeta 绕过 Symbols，此用例钉名单本身——退 9 名（反向证明组 3）时
        // 两断言同红。1.824 全树无此两名（有意偏离按 4.981 取，见 EVENT_LABEL_NAMES KDoc）。
        assertTrue(Symbols.isEventLabelName("BEFORE_THROW"))
        assertTrue(Symbols.isEventLabelName("BEFORE_ERROR"))
        assertTrue(!Symbols.isEventLabelName("NOT_AN_EVENT_LABEL"))
    }

    @Test
    fun `NO档 普通错误派发 BEFORE_ERROR 完成后重投原异常 且不二次派发`() {
        val program = assemble(
            """
            .func main slots=1
              _HALT

            .func st slots=2
              ASSERT stmt#0
              _RET

            .func errh slots=2
              _PRINT_LITERAL "ERRH", 1
              _RET
            """,
            listOf(assertStmt()),
        )
        val rt = runtime(
            program,
            listOf(
                meta(program, "ST", MetaSpec("SYSTEM_TITLE")),
                meta(program, "ERRH", MetaSpec("BEFORE_ERROR", event = true)),
            ),
        )
        val e = assertFailsWith<CodeEE> { rt.beginStep(BeginType.TITLE) }
        // Process.cs:441-455 派发 BEFORE_ERROR → State.cs:558-562 重投原异常 →
        // catch 段 1（:386-403）收口。
        assertEquals("ASSERT的参数为0", e.message)
        assertEquals("ERRH\n", rt.output.toString())
    }

    @Test
    fun `YES档 普通错误原异常穿出零派发`() {
        val program = assemble(
            """
            .func main slots=1
              _HALT

            .func st slots=2
              ASSERT stmt#0
              _RET

            .func errh slots=2
              _PRINT_LITERAL "ERRH", 1
              _RET
            """,
            listOf(assertStmt()),
        )
        val rt = runtime(
            program,
            listOf(
                meta(program, "ST", MetaSpec("SYSTEM_TITLE")),
                meta(program, "ERRH", MetaSpec("BEFORE_ERROR", event = true)),
            ),
            overrides = yesSwitch,
        )
        val e = assertFailsWith<CodeEE> { rt.beginStep(BeginType.TITLE) }
        assertEquals("ASSERT的参数为0", e.message)
        assertEquals("", rt.output.toString())
    }

    @Test
    fun `段4解析抛错后 位面不残留 后续 THROW 仍原样抛出`() {
        val program = assemble(
            """
            .func main slots=1
              _HALT

            .func st slots=2
              ASSERT stmt#0
              _RET

            .func errh slots=2
              _PRINT_LITERAL "ERRH", 1
              _RET
            """,
            listOf(assertStmt()),
        )
        // @BEFORE_ERROR 声明成普通函数 ⇒ 段 4 的 `CallEventFunction` 当场抛
        // CalleventToNonEventFunc（CalledFunction.cs:143-149），从 DoScript catch 面穿出。
        // 原版 state 随下一次 BeginTitle 重建、三位随之丢弃；端口 ProcessRuntime 跨局复用，
        // 必须自己复位 —— 不复位时 inBeforeError 永久为 true，之后整局的 THROW 都会被
        // throwCommandHook 当「BEFORE_* 帧内 THROW」打印后吞掉。
        val rt = runtime(
            program,
            listOf(
                meta(program, "ST", MetaSpec("SYSTEM_TITLE")),
                meta(program, "ERRH", MetaSpec("BEFORE_ERROR")),
            ),
        )
        val first = assertFailsWith<CodeEE> { rt.beginStep(BeginType.TITLE) }
        assertTrue(first.message!!.contains("BEFORE_ERROR"), "文案应点名事件名：${first.message}")
        val after = assertFailsWith<CodeEE> { rt.executeStatement(throwStmt("AFTER"), Env(5)) }
        assertEquals("AFTER", after.message, "泄漏时 THROW 会被打印后吞掉，这里根本抛不出来")
        assertEquals("", rt.output.toString(), "泄漏时这里会多出一行 AFTER")
    }

    @Test
    fun `BEFORE_ERROR 帧内 THROW 打印后继续 重投仍是原错误`() {
        val program = assemble(
            """
            .func main slots=1
              _HALT

            .func st slots=2
              ASSERT stmt#0
              _RET

            .func errh slots=2
              _PRINT_LITERAL "ERRH-A", 1
              THROW stmt#1
              _PRINT_LITERAL "ERRH-B", 1
              _RET
            """,
            listOf(assertStmt(), throwStmt("INNER", 3)),
        )
        val rt = runtime(
            program,
            listOf(
                meta(program, "ST", MetaSpec("SYSTEM_TITLE")),
                meta(program, "ERRH", MetaSpec("BEFORE_ERROR", event = true)),
            ),
        )
        val e = assertFailsWith<CodeEE> { rt.beginStep(BeginType.TITLE) }
        // ScriptProc.cs:813-816（BEFORE_ERROR 帧内 THROW 打印 break）→ 成员跑完 →
        // State.cs:558-562 重投原异常（断言的参数为0），非 INNER。
        assertEquals("ERRH-A\nINNER\nERRH-B\n", rt.output.toString())
        assertEquals("ASSERT的参数为0", e.message)
    }

    @Test
    fun `BEFORE_ERROR 帧内新错 报原错误且不再派发`() {
        val program = assemble(
            """
            .func main slots=1
              _HALT

            .func st slots=2
              ASSERT stmt#0
              _RET

            .func errh slots=2
              _PRINT_LITERAL "ERRH-A", 1
              ASSERT stmt#0
              _PRINT_LITERAL "ERRH-B", 1
              _RET
            """,
            listOf(assertStmt()),
        )
        val rt = runtime(
            program,
            listOf(
                meta(program, "ST", MetaSpec("SYSTEM_TITLE")),
                meta(program, "ERRH", MetaSpec("BEFORE_ERROR", event = true)),
            ),
        )
        val e = assertFailsWith<CodeEE> { rt.beginStep(BeginType.TITLE) }
        // Process.cs:386-403（段 1）：BEFORE_ERROR 体内新错 → 报新错本身
        //（handleException(ec, PendingErrorCurrentLine)），帧栈作废；ERRH-B 不执行、不二次派发。
        assertEquals("ASSERT的参数为0", e.message)
        assertEquals("ERRH-A\n", rt.output.toString())
    }

    @Test
    fun `BEFORE_THROW 帧内新错 报原始 THROW 消息`() {
        // 段 3 分派在顶层 catch（scriptCatchGuarded），走 begin 流程端到端。
        val program = assemble(
            """
            .func main slots=1
              _HALT

            .func st slots=2
              THROW stmt#0
              _PRINT_LITERAL "ST-AFTER", 1
              _RET

            .func btin slots=2
              _PRINT_LITERAL "BT-A", 1
              ASSERT stmt#1
              _PRINT_LITERAL "BT-B", 1
              _RET
            """,
            listOf(throwStmt(), assertStmt()),
        )
        val rt = runtime(
            program,
            listOf(
                meta(program, "ST", MetaSpec("SYSTEM_TITLE")),
                meta(program, "BTIN", MetaSpec("BEFORE_THROW", event = true)),
            ),
        )
        // Process.cs:422-439（段 3）：THROW 派发期间成员体新错 → 报 pendingThrowMessage
        //（原始 THROW 消息），不叠 BEFORE_ERROR；ST-AFTER 不执行（THROW 帧已穿出）。
        val e = assertFailsWith<CodeEE> { rt.beginStep(BeginType.TITLE) }
        assertEquals("BT-A\n", rt.output.toString())
        assertEquals("PC-CMP-02A", e.message)
    }

    @Test
    fun `NO档 THROW 重投后 skipBeforeError 掐断 BEFORE_ERROR 二次派发`() {
        // THROW 有钩子（BEFORE_THROW 在）→ 重投；同一会话 BEFERE_ERROR 也在册：
        // 重投异常必须走段 2（skipBeforeError），不得再派发 BEFORE_ERROR。
        val program = Assembler.assemble(
            """
            .func main slots=1
              _HALT

            .func btpri slots=2
              _PRINT_LITERAL "PRI", 1
              _RET

            .func errh slots=2
              _PRINT_LITERAL "ERRH", 1
              _RET
            """,
        )
        val rt = runtime(
            program,
            listOf(
                meta(program, "BTPRI", MetaSpec("BEFORE_THROW", event = true, pri = true)),
                meta(program, "ERRH", MetaSpec("BEFORE_ERROR", event = true)),
            ),
        )
        val e = assertFailsWith<CodeEE> { rt.executeStatement(throwStmt(), Env(5)) }
        assertEquals("PRI\n", rt.output.toString(), "BEFORE_ERROR 不得被重投链二次派发")
        assertEquals("PC-CMP-02A", e.message)
    }
}
