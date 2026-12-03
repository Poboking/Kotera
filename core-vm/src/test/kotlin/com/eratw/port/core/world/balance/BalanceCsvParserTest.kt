package com.eratw.port.core.world.balance

import java.math.BigDecimal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * CSV 解析测试（G6 balance 判据①表解析、③缺列 fail-closed）。
 */
class BalanceCsvParserTest {

    private val validCsv: String = """
        # 平衡曲线表（作者可改）
        stat,level,cap,growth,inflection,threshold
        ABL,1,99,1.0,40,100
        ABL,2,99,1.0,40,250
        EXP,1,9999,1.15,5000,0
        TALENT,1,100,0.9,60,50
    """.trimIndent()

    @Test
    fun 解析合法CSV并保留精度与排序() {
        val table = BalanceCsvParser.parse(validCsv)
        assertEquals(setOf("ABL", "EXP", "TALENT"), table.curves.keys)

        val abl = table.curves.getValue("ABL")
        assertEquals(99L, abl.cap)
        assertEquals(BigDecimal("1.0"), abl.growth)
        assertEquals(40L, abl.inflection)
        assertEquals(listOf(1, 2), abl.points.map { it.level })
        assertEquals(listOf(100L, 250L), abl.points.map { it.threshold })

        val exp = table.curves.getValue("EXP")
        assertEquals(9999L, exp.cap)
        assertEquals(BigDecimal("1.15"), exp.growth)
        assertEquals(5000L, exp.inflection)
        assertEquals(listOf(0L), exp.points.map { it.threshold })

        val talent = table.curves.getValue("TALENT")
        assertEquals(100L, talent.cap)
        assertEquals(BigDecimal("0.9"), talent.growth)
        assertEquals(60L, talent.inflection)
    }

    @Test
    fun 注释空行与CRLF被忽略() {
        val crlf = validCsv.replace("\n", "\r\n")
        val table = BalanceCsvParser.parse(crlf)
        assertEquals(3, table.curves.size)
    }

    @Test
    fun 数据行乱序时按level排序() {
        val shuffled = """
            stat,level,cap,growth,inflection,threshold
            ABL,2,99,1.0,40,250
            ABL,1,99,1.0,40,100
        """.trimIndent()
        val table = BalanceCsvParser.parse(shuffled)
        assertEquals(listOf(1, 2), table.curves.getValue("ABL").points.map { it.level })
    }

    @Test
    fun 缺必需列failClosed() {
        val missingThreshold = """
            stat,level,cap,growth,inflection
            ABL,1,99,1.0,40
        """.trimIndent()
        val error = assertFailsWith<BalanceParseException> {
            BalanceCsvParser.parse(missingThreshold)
        }
        assertTrue(error.message!!.contains("缺列"))
        assertTrue(error.message!!.contains("threshold"))

        val missingStat = """
            level,cap,growth,inflection,threshold
            1,99,1.0,40,100
        """.trimIndent()
        assertFailsWith<BalanceParseException> { BalanceCsvParser.parse(missingStat) }
    }

    @Test
    fun 只有注释没有表头failClosed() {
        assertFailsWith<BalanceParseException> {
            BalanceCsvParser.parse("# 只有注释\n# 没有表头\n")
        }
    }

    @Test
    fun 坏数字带行号拒绝() {
        val badLevel = """
            stat,level,cap,growth,inflection,threshold
            ABL,x,99,1.0,40,100
        """.trimIndent()
        val error = assertFailsWith<BalanceParseException> {
            BalanceCsvParser.parse(badLevel)
        }
        assertTrue(error.message!!.contains("第 2 行"))
        assertTrue(error.message!!.contains("level"))

        val badGrowth = """
            stat,level,cap,growth,inflection,threshold
            ABL,1,99,abc,40,100
        """.trimIndent()
        assertFailsWith<BalanceParseException> { BalanceCsvParser.parse(badGrowth) }
    }

    @Test
    fun 行列数与表头不符failClosed() {
        val wrongWidth = """
            stat,level,cap,growth,inflection,threshold
            ABL,1,99,1.0,40
        """.trimIndent()
        val error = assertFailsWith<BalanceParseException> {
            BalanceCsvParser.parse(wrongWidth)
        }
        assertTrue(error.message!!.contains("列数"))
    }

    @Test
    fun 空stat拒绝() {
        val emptyStat = """
            stat,level,cap,growth,inflection,threshold
            ,1,99,1.0,40,100
        """.trimIndent()
        assertFailsWith<BalanceParseException> { BalanceCsvParser.parse(emptyStat) }
    }

    @Test
    fun 同stat跨行参数不一致failClosed() {
        val inconsistentCap = """
            stat,level,cap,growth,inflection,threshold
            ABL,1,99,1.0,40,100
            ABL,2,100,1.0,40,250
        """.trimIndent()
        val error = assertFailsWith<BalanceParseException> {
            BalanceCsvParser.parse(inconsistentCap)
        }
        assertTrue(error.message!!.contains("cap 与首行不一致"))

        val inconsistentGrowth = """
            stat,level,cap,growth,inflection,threshold
            ABL,1,99,1.0,40,100
            ABL,2,99,1.2,40,250
        """.trimIndent()
        assertFailsWith<BalanceParseException> { BalanceCsvParser.parse(inconsistentGrowth) }

        val inconsistentInflection = """
            stat,level,cap,growth,inflection,threshold
            ABL,1,99,1.0,40,100
            ABL,2,99,1.0,50,250
        """.trimIndent()
        assertFailsWith<BalanceParseException> { BalanceCsvParser.parse(inconsistentInflection) }
    }

    @Test
    fun 多余表头列允许前向兼容() {
        val extraColumn = """
            stat,level,cap,growth,inflection,threshold,note
            ABL,1,99,1.0,40,100,作者备注
        """.trimIndent()
        val table = BalanceCsvParser.parse(extraColumn)
        assertEquals(1, table.curves.size)
    }
}
