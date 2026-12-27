package com.kotera.port.core.code

import com.kotera.port.core.expr.IntLiteral
import com.kotera.port.core.expr.StrLiteral
import com.kotera.port.core.stmt.ArgValueType
import com.kotera.port.core.stmt.ExpressionsArgument
import com.kotera.port.core.stmt.FunctionCode
import com.kotera.port.core.stmt.InstructionStmt
import com.kotera.port.core.stmt.PrintSpec
import com.kotera.port.core.stmt.PrintStmt
import com.kotera.port.core.stmt.Statement
import com.kotera.port.core.stmt.VoidArgument
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `ExpressionsArgument` 两表长度不等时的落盘面回归（EA-C）。
 *
 * ## 为什么这是**合法输入**而不是坏数据
 * 上游 `ExpressionsArgument` 的类型表（`ArgumentTypeArray`）与项表（`ArgumentArray`）本来就允许不等长：
 * - `Argument.cs:114-118` 类头原文「引数の型(ArgumentArrayよりもLengthが大きい可能性があるので
 *   見るのはArgumentArrayにすること)」= 类型表可以比项表长，读面以项表为准；
 * - `ArgumentBuilder.cs:69-73` 实参多于声明槽时只发 level-1「参数过多」告警（types 只用于截断后的
 *   类型检查），实参列表原样保留 ⇒ 类型表可以比项表**短**；
 * - `Expressions_ArgumentBuilder.CreateArgument`（spec: `ArgumentParser.cs:2561-2567`）直接
 *   `new ExpressionsArgument(argumentTypeArray, terms)`，构造器不校验长度（`ExpressionsArgument.cs:109-113`）。
 *
 * 实际触发方：eraAWT 的 `INPUTMOUSEKEY` 裸参（terms=0 / types=[INT]，minArg=0 故合法，
 * spec: `ArgumentParser.cs:2277`；执行侧显式判 `ArgumentArray.Count > 0`，
 * spec: `Instraction.Child.cs:2283-2296`）与多实参（terms=2 / types=1）。
 *
 * ## 守的三条
 * 1. 落盘不再抛 `ErbcEncodeException`（旧实现在 `writeArgument` 的 EXPRESSIONS 分支直接崩）；
 * 2. 项表**不截断**（C# 保留原实参表）；
 * 3. 读回自洽：线格式只有一个计数（`specs/erbc-format.md` 段 3 的 `ArgTag.EXPRESSIONS`），
 *    故读回的 `types.size == terms.size`，声明槽之外的项类型为 null。
 *
 * 另加一条诊断用例：语句级落盘失败必须带「语句名 / 行号 / 原文 / 参数形态」坐标，
 * 而不是只给一句形态错（11.7 万条语句的产物里裸形态错等于没有坐标）。
 */
class ErbcExpressionsArgumentEncodeTest {

    // ------------------------------------------------------------------
    // 夹具
    // ------------------------------------------------------------------

    /** 造一个最小可编码程序：一条 `stmt` 语句 + 一条 `_HALT`。 */
    private fun programWith(stmt: Statement): Program {
        val b = CodeBuilder()
        b.declareFunction("main", 0, 0, 1)
        b.emit(Opcode.INPUTMOUSEKEY, b.statement(stmt), 0, SlotAddr.NONE, stmt.line)
        b.emit(Opcode._HALT, 0, 0, 0, stmt.line)
        return b.build(0)
    }

    private fun decodeSingle(bytes: ByteArray): ExpressionsArgument {
        val after = ErbcReader.decode(bytes)
        assertEquals(1, after.statementCount)
        return after.statement(0).args as ExpressionsArgument
    }

    // ------------------------------------------------------------------
    // 1. 类型表比项表长：裸参 INPUTMOUSEKEY（eraAWT 真语料形态）
    // ------------------------------------------------------------------

    @Test
    fun `裸参 INPUTMOUSEKEY 类型表 1 项表 0 落盘不崩且读回自洽`() {
        val stmt = InstructionStmt(
            FunctionCode.INPUTMOUSEKEY,
            ExpressionsArgument(listOf(ArgValueType.INT), emptyList()),
            65,
            "INPUTMOUSEKEY",
        )
        val before = programWith(stmt)

        val bytes = ErbcWriter.encode(before)
        val got = decodeSingle(bytes)

        assertEquals(0, got.terms.size, "裸参的项表必须仍是 0 项（不补占位表达式）")
        assertEquals(got.terms.size, got.types.size, "线格式只有一个计数 ⇒ 读回两表必须等长")
        // 再编码逐字节相同：解码结果本身就是编码器的固定点。
        assertContentEquals(bytes, ErbcWriter.encode(ErbcReader.decode(bytes)), "读回再编码必须逐字节相同")
    }

    // ------------------------------------------------------------------
    // 2. 项表比类型表长：多实参（装载期 level-1 TooManyArg 告警，但实参保留）
    // ------------------------------------------------------------------

    @Test
    fun `多实参 INPUTMOUSEKEY 项表不截断且读回自洽`() {
        val terms = listOf(IntLiteral(0L, 66, 1), IntLiteral(1L, 66, 1))
        val stmt = InstructionStmt(
            FunctionCode.INPUTMOUSEKEY,
            ExpressionsArgument(listOf(ArgValueType.INT), terms),
            66,
            "INPUTMOUSEKEY 0, 1",
        )
        val before = programWith(stmt)

        val bytes = ErbcWriter.encode(before)
        val got = decodeSingle(bytes)

        assertEquals(2, got.terms.size, "C# 原样保留实参表（ArgumentBuilder.cs:69-73）⇒ 项表不许截断")
        assertEquals(got.terms.size, got.types.size, "线格式只有一个计数 ⇒ 读回两表必须等长")
        assertEquals(terms, got.terms, "项表内容与位置必须逐个保留")
        assertEquals(ArgValueType.INT, got.types[0], "第 1 槽有声明类型")
        assertNull(got.types[1], "声明槽之外的项没有类型可写 ⇒ TYPE_NULL")
        assertContentEquals(bytes, ErbcWriter.encode(ErbcReader.decode(bytes)), "读回再编码必须逐字节相同")
    }

    // ------------------------------------------------------------------
    // 3. 两表等长的既有合法输入：类型与项表都原样往返（不改旧字节口径）
    // ------------------------------------------------------------------

    @Test
    fun `两表等长的既有输入类型与项表原样往返`() {
        val types = listOf(ArgValueType.INT, ArgValueType.STR)
        val terms = listOf(IntLiteral(7L, 70, 3), StrLiteral("口上", 70, 3))
        val stmt = InstructionStmt(
            FunctionCode.INPUTMOUSEKEY,
            ExpressionsArgument(types, terms),
            70,
            "INPUTMOUSEKEY 7, \"口上\"",
        )
        val before = programWith(stmt)

        val bytes = ErbcWriter.encode(before)
        val got = decodeSingle(bytes)

        assertEquals(types, got.types, "等长输入的类型槽必须逐个原样往返（不许补 null / 丢槽）")
        assertEquals(terms, got.terms)
        assertContentEquals(bytes, ErbcWriter.encode(ErbcReader.decode(bytes)))
        // 确定性：同一 Program 编两次逐字节相同（追加序不参与迭代乱序）。
        assertContentEquals(bytes, ErbcWriter.encode(before))
    }

    // ------------------------------------------------------------------
    // 4. 语句级落盘失败的诊断坐标
    // ------------------------------------------------------------------

    @Test
    fun `语句级编码失败带语句名行号原文与参数形态`() {
        val spec = PrintSpec.parse(FunctionCode.PRINTL)!!
        val stmt = PrintStmt(spec, VoidArgument(), 7, "PRINTL")
        // 人为造「PrintSpec.name 与 code.name 不一致」这个 v1 无法表达的构造（ErbcWriter.printSpec 的硬闸）。
        stmt.print = spec.copy(name = "PRINTL_X")

        val e = assertFailsWith<ErbcEncodeException> { ErbcWriter.encode(programWith(stmt)) }

        val msg = e.message ?: ""
        assertTrue(msg.contains("PrintSpec.name"), msg)
        assertTrue(msg.contains("语句 PRINTL"), "诊断必须点名语句：$msg")
        assertTrue(msg.contains("行 7"), "诊断必须带行号：$msg")
        assertTrue(msg.contains("原文「PRINTL」"), "诊断必须带原文：$msg")
        assertTrue(msg.contains("参数形态 VOID"), "诊断必须带参数形态：$msg")
    }
}
