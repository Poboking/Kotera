package com.kotera.port.erbcc

import com.kotera.port.core.lexer.LineKind
import com.kotera.port.core.lexer.LogicalLine
import com.kotera.port.core.stmt.LineParser
import com.kotera.port.core.stmt.StmtParseException
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

/**
 * 宽松档（`dump-stmt` / `dump-args` / `dump-expr` 的 [LooseResolver]）的 `CASE … TO` 判型。
 *
 * 判据是**折叠后的 eraType**，不是声明的 `OperandType`：
 * `FunctionMethodTerm.GetEraType()`（spec: FunctionMethodTerm.cs:44-56）在 `CanReturnFloat`
 * 方法上，任一实参是浮点就整体返 Float；`reduceCaseExpression` 的 `TO` 支拿两端
 * `GetEraType()` 相比（spec: ExpressionParser.cs:382-398）⇒ `POWER(2, 0.5) TO 1` 是
 * Float 对 Integer，原版报 `DoesNotMatchTo`。
 *
 * 曾经漏判：`LooseResolver.canReturnFloat` 多写了一道
 * `BuiltinSymbols.function(name) == null` 的空守卫（`CanReturnFloat` 名单里只有 POWER/ROUND，
 * 两者都在内建表里）⇒ 宽松档永不晋升，这两行被当合法放过。Rust 侧 `LooseTables::can_return_float`
 * 曾逐字对齐这条错误口径，现已同批移除（两侧同时改才不会把 A 面对拍打散）。
 */
class LooseResolverCaseToTest {

    private fun caseArgs(text: String) =
        LineParser(resolver = LooseResolver())
            .parseLogicalLine(LogicalLine(LineKind.CODE, "loose-case.erb", 10, "CASE $text"))

    @Test
    fun `CanReturnFloat 方法带浮点实参时 CASE TO 判型不匹配`() {
        // POWER(2, 0.5) 折叠后是 Float，1 是 Integer ⇒ DoesNotMatchTo。
        assertFailsWith<StmtParseException> { caseArgs("POWER(2,0.5) TO 1") }
        // 反向摆放同样不匹配（判据是对称比较，不是单侧提升）。
        assertFailsWith<StmtParseException> { caseArgs("1 TO POWER(2,0.5)") }
        // ROUND 同在 CanReturnFloat 名单（BuiltinSymbols.kt:935）。
        assertFailsWith<StmtParseException> { caseArgs("ROUND(1.5) TO 1") }
    }

    @Test
    fun `实参全整型时不晋升，两端仍同型`() {
        // POWER(2, 3) 没有浮点实参 ⇒ 保持 Integer，与 8 同型 ⇒ 合法。
        assertNotNull(caseArgs("POWER(2,3) TO 8"))
        // 两端都晋升成 Float ⇒ 也合法。
        assertNotNull(caseArgs("POWER(2,0.5) TO 1.0"))
    }
}
