package com.kotera.port.core.stmt

import com.kotera.port.core.compat.EngineFamily
import com.kotera.port.core.lexer.LineKind
import com.kotera.port.core.lexer.LogicalLine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * 语句层 `#` 声明面**按档门控**（lane-17）：`#DIM/#DIMS/#DIMF` 的保留名 + `#LOCALFSIZE`。
 *
 * 判据与 C# 锚单源在 [LineParser] 构造参数 `engineFamily` 的 KDoc（本类不复制名单）；
 * 三条结论：
 *  - snake_4981：LOCALF/ARGF/RESULTF 是系统变量名 ⇒ 私有声明拒（`VariableDescriptor.cs:154/155/108`），
 *    `#LOCALFSIZE` 生效（`LogicalLineParser.cs:202-204` + `:257-266`）；
 *  - v24/em：三名在参考树全谱零命中 ⇒ 按私有用户变量声明**接受**（capability FREE），
 *    `#LOCALFSIZE` **不解释**（v24 `:198-199` → `:264-266` default；em `:194-195` → `:265-267`）；
 *  - 不传 `engineFamily`（无 `--engine-profile`）⇒ 与门控前逐字节同结论（I7 反向证明）。
 */
class LineParserEngineSharpGateTest {

    private fun parser(family: EngineFamily? = null) = LineParser(engineFamily = family)

    private fun sharp(family: EngineFamily?, text: String): SharpStmt =
        parser(family).parseLogicalLine(LogicalLine(LineKind.SHARP, "GATE.ERB", 0, text)) as SharpStmt

    // ------------------------------------------------------------------
    // snake_4981：LOCALF/ARGF/RESULTF 是保留名
    // ------------------------------------------------------------------

    @Test
    fun `snake 档 DIM LOCALF 按系统变量名拒绝`() {
        val e = assertFailsWith<StmtParseException> {
            sharp(EngineFamily.SNAKE_4981, "#DIM LOCALF, 4")
        }
        assertTrue(
            "变量名\"LOCALF\"为Emuera所使用的变量名" in e.message.orEmpty(),
            "实际: ${e.message}",
        )
    }

    @Test
    fun `snake 档 DIMS ARGF 与 DIMF RESULTF 同样拒绝`() {
        for (text in listOf("#DIMS ARGF, 4", "#DIMF RESULTF, 4")) {
            val e = assertFailsWith<StmtParseException> {
                sharp(EngineFamily.SNAKE_4981, text)
            }
            assertTrue("为Emuera所使用的变量名" in e.message.orEmpty(), "$text 实际: ${e.message}")
        }
    }

    // ------------------------------------------------------------------
    // v24 / em：三名是自由名（参考树全谱零命中）⇒ 私有用户变量声明接受
    // ------------------------------------------------------------------

    @Test
    fun `v24 与 em 档 DIM LOCALF 按用户变量声明接受`() {
        for (family in listOf(EngineFamily.V24_1824, EngineFamily.EM_EE_1824_V22)) {
            val st = sharp(family, "#DIM LOCALF, 4")
            assertEquals("LOCALF", st.name, "$family 的声明名")
            assertEquals(listOf(4L), st.values, "$family 的尺寸")
        }
    }

    @Test
    fun `v24 与 em 档 DIMS ARGF 与 DIMF RESULTF 同样接受`() {
        for (family in listOf(EngineFamily.V24_1824, EngineFamily.EM_EE_1824_V22)) {
            val dims = sharp(family, "#DIMS ARGF, 4")
            assertEquals("ARGF", dims.name, "$family 的 #DIMS 声明名")
            assertTrue(dims.isString, "$family 的 #DIMS 必须是字符串声明")
            val dimf = sharp(family, "#DIMF RESULTF, 4")
            assertEquals("RESULTF", dimf.name, "$family 的 #DIMF 声明名")
            assertEquals(listOf(4L), dimf.values, "$family 的 #DIMF 尺寸")
        }
    }

    // ------------------------------------------------------------------
    // #LOCALFSIZE：仅 snake 解释
    // ------------------------------------------------------------------

    @Test
    fun `snake 档 LOCALFSIZE 取值`() {
        assertEquals(listOf(4L), sharp(EngineFamily.SNAKE_4981, "#LOCALFSIZE 4").values)
    }

    @Test
    fun `v24 与 em 档 LOCALFSIZE 带参与无参都不解释`() {
        for (family in listOf(EngineFamily.V24_1824, EngineFamily.EM_EE_1824_V22)) {
            for (text in listOf("#LOCALFSIZE 4", "#LOCALFSIZE")) {
                val p = parser(family)
                val st = p.parseLogicalLine(
                    LogicalLine(LineKind.SHARP, "GATE.ERB", 0, text),
                ) as SharpStmt
                assertTrue(st.values.isEmpty(), "$family / $text 不许取值（实际 ${st.values}）")
                assertTrue(p.warnings.isEmpty(), "$family / $text 不许留告警（实际 ${p.warnings}）")
            }
        }
    }

    // ------------------------------------------------------------------
    // I7 反向证明：不传 engineFamily ⇒ 与门控前逐字节一致
    // ------------------------------------------------------------------

    @Test
    fun `无档位时维持门控前行为`() {
        val e = assertFailsWith<StmtParseException> { sharp(null, "#DIM LOCALF, 4") }
        assertTrue("变量名\"LOCALF\"为Emuera所使用的变量名" in e.message.orEmpty(), "实际: ${e.message}")
        assertEquals(listOf(4L), sharp(null, "#LOCALFSIZE 4").values)
    }

    @Test
    fun `snake 档与无档位在这两条面上结论一致`() {
        // snake 的 capability 与移植侧全局表同向（RESERVED / SUPPORTED）⇒ 两条构造路径等价。
        for (text in listOf("#DIM LOCALF, 4", "#LOCALFSIZE 4")) {
            val noFlag = runCatching {
                val p = parser(null)
                val st = p.parseLogicalLine(LogicalLine(LineKind.SHARP, "GATE.ERB", 0, text)) as SharpStmt
                Triple(st.name, st.values, p.warnings.map { it.message })
            }
            val snake = runCatching {
                val p = parser(EngineFamily.SNAKE_4981)
                val st = p.parseLogicalLine(LogicalLine(LineKind.SHARP, "GATE.ERB", 0, text)) as SharpStmt
                Triple(st.name, st.values, p.warnings.map { it.message })
            }
            assertEquals(noFlag.getOrElse { it.message }, snake.getOrElse { it.message }, text)
        }
    }

    @Test
    fun `非门控面不受档位影响`() {
        // 对照：普通私有名在任何档位下都按用户变量接受。
        for (family in listOf(null, EngineFamily.SNAKE_4981, EngineFamily.V24_1824)) {
            assertEquals("MYTMP", sharp(family, "#DIM MYTMP, 4").name, "$family 档")
        }
    }
}
