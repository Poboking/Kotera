package com.kotera.port.core.frontend

import com.kotera.port.core.compat.EngineFamily
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 符号层 `#` 声明面**按档门控**（lane-17）：`#LOCALFSIZE`（→ floatLocalSize）与私有
 * `#DIM/#DIMS` 的保留名。
 *
 * 判据与 C# 锚单源在 [SymbolConfig.engineFamily] 的 KDoc；本类钉三档结论 +
 * 「不传 engineFamily（无 --engine-profile）= 门控前行为」的反向证明（I7）。
 */
class SymbolsEngineSharpGateTest {

    private fun scan(
        text: String,
        family: EngineFamily?,
        warnings: MutableList<LoadWarning> = mutableListOf(),
    ): List<RawLabel> = LabelTable.scanLabels(
        text,
        SymbolConfig(engineFamily = family),
        "GATE.ERB",
        warnings,
    )

    // ------------------------------------------------------------------
    // snake_4981：LOCALFSIZE 生效；LOCALF 保留名 ⇒ 私有 #DIM 不登记 + 告警
    // ------------------------------------------------------------------

    @Test
    fun `snake 档 LOCALFSIZE 生效且 DIM LOCALF 被拒`() {
        val warnings = mutableListOf<LoadWarning>()
        val label = scan("@F\n#LOCALFSIZE 4\n#DIM LOCALF, 4\n", EngineFamily.SNAKE_4981, warnings).single()
        assertEquals(4, label.floatLocalSize, "snake 的 #LOCALFSIZE 必须进 floatLocalSize")
        assertTrue(label.dimSpecs.isEmpty(), "snake 的 #DIM LOCALF 不许登记: ${label.dimSpecs}")
        assertTrue(warnings.any { "LOCALF" in it.message }, "必须留保留名告警: $warnings")
    }

    // ------------------------------------------------------------------
    // v24 / em：LOCALFSIZE 不解释；LOCALF 是自由名 ⇒ 私有 #DIM 登记
    // ------------------------------------------------------------------

    @Test
    fun `v24 与 em 档 LOCALFSIZE 不生效且 DIM LOCALF 按用户变量接受`() {
        for (family in listOf(EngineFamily.V24_1824, EngineFamily.EM_EE_1824_V22)) {
            val warnings = mutableListOf<LoadWarning>()
            val label = scan("@F\n#LOCALFSIZE 4\n#DIM LOCALF, 4\n", family, warnings).single()
            assertEquals(0, label.floatLocalSize, "$family: #LOCALFSIZE 不许生效")
            assertEquals(
                listOf("LOCALF"),
                label.dimSpecs.map { it.name },
                "$family: #DIM LOCALF 必须作为私有用户变量登记",
            )
            assertTrue(warnings.isEmpty(), "$family: 不许留告警: $warnings")
        }
    }

    @Test
    fun `v24 与 em 档 DIMS 复数形态同样按用户变量接受`() {
        for (family in listOf(EngineFamily.V24_1824, EngineFamily.EM_EE_1824_V22)) {
            val label = scan("@F\n#DIMS ARGF, 4\n", family).single()
            assertEquals("ARGF", label.dimSpecs.single().name, "$family 的声明名")
            assertTrue(label.dimSpecs.single().isStr, "$family 的 #DIMS 必须是字符串声明")
        }
    }

    // ------------------------------------------------------------------
    // I7 反向证明 + 既有口径不变
    // ------------------------------------------------------------------

    @Test
    fun `无档位时维持门控前行为`() {
        val warnings = mutableListOf<LoadWarning>()
        val label = LabelTable.scanLabels(
            "@F\n#LOCALFSIZE 4\n#DIM LOCALF, 4\n",
            file = "GATE.ERB",
            warnings = warnings,
        ).single()
        assertEquals(4, label.floatLocalSize, "无档位 #LOCALFSIZE 必须照旧生效")
        assertTrue(label.dimSpecs.isEmpty(), "无档位 #DIM LOCALF 必须照旧被拒")
        assertTrue(warnings.any { "LOCALF" in it.message }, "无档位必须留保留名告警: $warnings")
    }

    @Test
    fun `LOCALFSIZE 的既有非正与不可解口径不变`() {
        for (family in listOf(null, EngineFamily.SNAKE_4981)) {
            assertEquals(0, scan("@F\n#LOCALFSIZE 0\n", family).single().floatLocalSize, "$family: 0 不生效")
            assertEquals(
                0,
                scan("@F\n#LOCALFSIZE abc\n", family).single().floatLocalSize,
                "$family: 不可解不生效",
            )
        }
    }

    @Test
    fun `非门控面不受档位影响`() {
        for (family in listOf(null, EngineFamily.SNAKE_4981, EngineFamily.V24_1824)) {
            val label = scan("@F\n#DIM MYTMP, 4\n", family).single()
            assertEquals("MYTMP", label.dimSpecs.single().name, "$family 档")
        }
    }
}
