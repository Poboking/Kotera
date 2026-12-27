package com.kotera.port.core.code

import com.kotera.port.core.expr.IntLiteral
import com.kotera.port.core.expr.StrLiteral
import com.kotera.port.core.stmt.ArgValueType
import com.kotera.port.core.stmt.ExpressionsArgument
import com.kotera.port.core.stmt.FunctionCode
import com.kotera.port.core.stmt.InstructionStmt
import com.kotera.port.core.stmt.Statement
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * 扁平语句流（[FlatStatements]）对 `ExpressionsArgument` 两表不等长的口径回归（EA-C 追加项）。
 *
 * ## 为什么这条与 `ErbcWriter` 同口径
 * `ExpressionsArgument` 的类型表（上游 `ArgumentTypeArray`）与项表（`ArgumentArray`）本来就允许不等长：
 * spec: `Argument.cs:114-118` 原文「引数の型(ArgumentArrayよりもLengthが大きい可能性があるので
 * 見るのはArgumentArrayにすること」= 读面以项表为准；spec: `ArgumentBuilder.cs:69-73` 实参多于声明槽
 * 只发 level-1 告警并原样保留实参表。eraAWT 的 `INPUTMOUSEKEY` 裸参（terms=0 / types=[INT]，minArg=0，
 * spec: `ArgumentParser.cs:2277`）与多实参（terms=2 / types=1）正是合法输入。
 *
 * 旧实现按 `a.types.size` 计数并 `check(n == a.terms.size)` ⇒ 同一输入在这条路径抛
 * `IllegalStateException`。现在：计数 = 项表长度，第 i 槽类型取 `types.getOrNull(i)`
 * （-1 = 无声明类型，与读侧 `argValueType` 的 -1→null 对偶）。
 */
class FlatExpressionsArgumentEncodeTest {

    // ------------------------------------------------------------------
    // 夹具
    // ------------------------------------------------------------------

    private fun stmt(arg: ExpressionsArgument, line: Int, raw: String): Statement =
        InstructionStmt(FunctionCode.INPUTMOUSEKEY, arg, line, raw)

    /** 扁平化一条语句并从扁平流还原（真读面：`statementAt`）。 */
    private fun flatRoundTrip(statement: Statement): Pair<FlatStatements, ExpressionsArgument> {
        val flat = FlatStatements.encode(listOf(statement), emptyList())
        assertEquals(1, flat.count, "一条语句压扁后仍是一条")
        return flat to (flat.statementAt(0).args as ExpressionsArgument)
    }

    // ------------------------------------------------------------------
    // 1. 类型表比项表长：裸参（旧实现 check 崩）
    // ------------------------------------------------------------------

    @Test
    fun `裸参 INPUTMOUSEKEY 扁平化不崩且两表自洽`() {
        val (flat, got) = flatRoundTrip(
            stmt(ExpressionsArgument(listOf(ArgValueType.INT), emptyList()), 65, "INPUTMOUSEKEY"),
        )

        assertEquals(0, got.terms.size, "裸参项表必须仍是 0 项（不补占位表达式）")
        assertEquals(got.terms.size, got.types.size, "扁平流只有一个计数 ⇒ 读回两表必须等长")
        // 再压一遍逐槽相同：解码结果就是压扁器的固定点。
        val again = FlatStatements.encode(listOf(flat.statementAt(0)), emptyList())
        assertContentEquals(flat.stream, again.stream, "读回再压扁的 int 流必须逐槽相同")
    }

    // ------------------------------------------------------------------
    // 2. 项表比类型表长：多实参不截断、声明槽外为 null 类型
    // ------------------------------------------------------------------

    @Test
    fun `多实参 INPUTMOUSEKEY 扁平化按项表计数且不截断`() {
        val terms = listOf(IntLiteral(0L, 66, 1), IntLiteral(1L, 66, 1))
        val (flat, got) = flatRoundTrip(
            stmt(ExpressionsArgument(listOf(ArgValueType.INT), terms), 66, "INPUTMOUSEKEY 0, 1"),
        )

        assertEquals(2, got.terms.size, "上游原样保留实参表（ArgumentBuilder.cs:69-73）⇒ 不截断")
        assertEquals(got.terms.size, got.types.size, "扁平流只有一个计数 ⇒ 读回两表必须等长")
        assertEquals(terms, got.terms, "项表内容与顺序逐个保留")
        assertEquals(ArgValueType.INT, got.types[0], "第 1 槽有声明类型")
        assertNull(got.types[1], "声明槽之外的项按无类型落盘（-1 → null）")
        val again = FlatStatements.encode(listOf(flat.statementAt(0)), emptyList())
        assertContentEquals(flat.stream, again.stream, "读回再压扁的 int 流必须逐槽相同")
    }

    // ------------------------------------------------------------------
    // 3. 两表等长的既有合法输入：口径不变
    // ------------------------------------------------------------------

    @Test
    fun `两表等长的既有输入扁平化类型与项表原样往返`() {
        val types = listOf(ArgValueType.INT, ArgValueType.STR)
        val terms = listOf(IntLiteral(7L, 70, 3), StrLiteral("口上", 70, 3))
        val (flat, got) = flatRoundTrip(
            stmt(ExpressionsArgument(types, terms), 70, "INPUTMOUSEKEY 7, \"口上\""),
        )

        assertEquals(types, got.types, "等长输入的类型槽必须逐个原样往返")
        assertEquals(terms, got.terms)
        // 再压扁必须逐槽相同（含 heads/lines/strings 旁表），否则既有产物形态会漂。
        val again = FlatStatements.encode(listOf(flat.statementAt(0)), emptyList())
        assertContentEquals(flat.ops, again.ops)
        assertContentEquals(flat.heads, again.heads)
        assertContentEquals(flat.lines, again.lines)
        assertContentEquals(flat.stream, again.stream)
        assertContentEquals(flat.strings, again.strings)
    }
}
