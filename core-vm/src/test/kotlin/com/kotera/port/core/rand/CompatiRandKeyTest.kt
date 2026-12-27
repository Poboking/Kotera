package com.kotera.port.core.rand

import com.kotera.port.core.expr.OperandType
import com.kotera.port.core.expr.ParserConfig
import com.kotera.port.core.lexer.LineKind
import com.kotera.port.core.lexer.LogicalLine
import com.kotera.port.core.stmt.LineParser
import com.kotera.port.core.stmt.Statement
import com.kotera.port.core.stmt.StmtParseException
import com.kotera.port.core.stmt.SymbolTable
import com.kotera.port.core.vars.RandProvider
import com.kotera.port.core.vars.VarConfig
import com.kotera.port.core.vars.VariableStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * `Config.CompatiRAND` 的两态分叉（SAVE-09b）。
 *
 * 开关在两处消费，**两处都要**跟着它走：
 *   1. 取值面：`VariableData.cs:3154` 的三元式选 `RandToken` 还是 `CompatiRandToken`
 *      （4.981 12.2.0 起 `RandToken.GetIntValue`（`VariableToken.cs:1422-1435`）= n≤0 钳制
 *      返回 0 + 首次告警、否则 `GetNextRand(n)`；1.824 `VariableData.cs:845-853` 的
 *      「n≤0 抛 CodeEE」是旧口径，钳制落点见 ClampWarnings；`CompatiRandToken`
 *      `VariableToken.cs:1443-1451` = `n==0 → 0`、`n<0 → -n`、`GetNextRand(32768) % n`）。
 *      移植侧等价物 = `VarConfig.compatiRand` → `VariableStore.random`，本类用
 *      **同一颗种子**的两态对拍钉住「走了哪条通道」。
 *   2. 解析面：`VariableParser.cs:160-170` —— 关时 `RAND` 省略下标报 `OmittedRandArg`、
 *      `RAND:0` 报 `RandArgIsZero`；开时两者合法（eramaker 口径）。移植侧 = `ParserConfig.compatiRAND`。
 *
 * 绝对值真值（SFMT 序列、`Long.MIN_VALUE` 边界、RANDDATA 游标）由 `RngParityAuditTest` §8 钉，
 * 本类只管「同一个键的两种取值各走哪条路」。
 * 语料现值 `emuera.config:52` = NO ⇒ 与出厂缺省（`ConfigData.cs:98`）一致，基准读数不变。
 */
class CompatiRandKeyTest {

    /** 两态探针：32768 上界（Compati 通道的固定上界）返回 5，其余上界返回 7。 */
    private fun probe() = RandProvider { bound -> if (bound == 32768L) 5L else 7L }

    private fun store(compatiRand: Boolean, rng: RandProvider): VariableStore =
        VariableStore(config = VarConfig(compatiRand = compatiRand), randProvider = rng)

    private fun rand(s: VariableStore, n: Long): Long = s.readInt("RAND", longArrayOf(n))

    @Test
    fun `开：RAND 走 GetNextRand32768 再取模`() {
        val s = store(compatiRand = true, rng = probe())
        assertEquals(2L, rand(s, 3L), "5 % 3")
        assertEquals(0L, rand(s, 0L), "n==0 直接返回 0（不取数）")
        assertEquals(2L, rand(s, -3L), "n<0 取绝对值后 5 % 3")
    }

    @Test
    fun `关：RAND 直接按上界取数`() {
        val s = store(compatiRand = false, rng = probe())
        assertEquals(7L, rand(s, 3L), "通道上界是 n 本身（stub 只在 32768 上返回 5）")
        assertEquals(7L, rand(s, 1000L))
        // spec: 4.981 12.2.0 `VariableToken.cs:1413-1436` —— 非 Compati 通道 n<=0 已由
        // 1.824 的 `VariableData.cs:846-850` 抛 CodeEE 改成钳制返回 0（首次告警一次）。
        // 移植侧 76a360ec0 落钳制时改了 RandArgMessageTest，漏订本类这两行 ⇒ main 上的
        // 存量基线红（lane rand0 2026-11-14 实跑复现）。文案与留痕归 ClampWarningsTest，
        // 本类只钉「n<=0 在关-通道走钳制、不再抛」这一个分岔点。
        assertEquals(0L, rand(s, 0L), "n==0 钳制返回 0（不再抛 CodeEE）")
        assertEquals(0L, rand(s, -5L), "n<0 同样钳制返回 0")
    }

    @Test
    fun `开：真 SFMT 上与 GetNextRand32768 取模一致`() {
        // 与 RngParityAuditTest 同口径：同一颗种子并行跑一个 Sfmt19937 当镜像，
        // 只有走 32768 通道才会逐次对齐（走 64 位通道时上界是 n，镜像取的是 32768）。
        val seed = 20261017L
        val s = store(compatiRand = true, rng = Sfmt19937(seed))
        val mirror = Sfmt19937(seed)
        for (n in listOf(3L, 7L, 1000L)) {
            assertEquals(mirror.next(32768L) % n, rand(s, n), "RAND($n)")
        }
    }

    private fun parser(compatiRAND: Boolean): LineParser = LineParser(
        SymbolTable().declareVariable("A", OperandType.INT, 1),
        ParserConfig(compatiRAND = compatiRAND),
    )

    private fun parse(text: String, compatiRAND: Boolean): Statement? =
        parser(compatiRAND).parseLogicalLine(LogicalLine(LineKind.CODE, "TEST.ERB", 10, text))

    @Test
    fun `关：解析期 RAND 省略下标与 RAND 0 都报错`() {
        val omitted = assertFailsWith<StmtParseException> { parse("A = RAND", compatiRAND = false) }
        assertTrue(omitted.message!!.contains("RAND省略了一个参数"), omitted.message)
        val zero = assertFailsWith<StmtParseException> { parse("A = RAND:0", compatiRAND = false) }
        assertTrue(zero.message!!.contains("RAND有一个参数为0"), zero.message)
    }

    @Test
    fun `开：解析期 RAND 省略下标与 RAND 0 都合法`() {
        // 省略下标 → 补 `:0`（VariableParser.cs:160-166 的 ZeroTerm 分支），不报错。
        assertIs<com.kotera.port.core.stmt.AssignStmt>(parse("A = RAND", compatiRAND = true))
        assertIs<com.kotera.port.core.stmt.AssignStmt>(parse("A = RAND:0", compatiRAND = true))
    }
}
