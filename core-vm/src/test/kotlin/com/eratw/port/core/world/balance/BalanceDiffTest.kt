package com.eratw.port.core.world.balance

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 差异报告测试（G6 balance 判据②格式稳定、旧 vs 新方向正确）。
 */
class BalanceDiffTest {

    private val oldCsv: String = """
        stat,level,cap,growth,inflection,threshold
        ABL,1,99,1.0,40,100
        ABL,2,99,1.0,40,250
        EXP,1,9999,1.15,5000,0
    """.trimIndent()

    private val newCsv: String = """
        stat,level,cap,growth,inflection,threshold
        ABL,1,100,1.0,45,100
        ABL,2,100,1.0,45,320
        ABL,3,100,1.0,45,500
        TALENT,1,100,0.9,60,50
    """.trimIndent()

    @Test
    fun 相同表差异为空且报告固定文案() {
        val table = BalanceCsvParser.parse(oldCsv)
        val report = table.diff(table)
        assertTrue(report.isEmpty)
        assertEquals("BALANCE DIFF v1\n(no changes)\n", report.reportText())
    }

    @Test
    fun 旧vs新方向与逐行格式() {
        val old = BalanceCsvParser.parse(oldCsv)
        val current = BalanceCsvParser.parse(newCsv)
        val report = old.diff(current)

        assertFalse(report.isEmpty)
        val text = report.reportText()
        val lines = text.lines()
        assertEquals("BALANCE DIFF v1", lines.first())

        // EXP 旧有新无 → REMOVED；TALENT 新有旧无 → ADDED
        assertTrue(lines.contains("[REMOVED] stat=EXP"))
        assertTrue(lines.contains("[ADDED] stat=TALENT"))

        // ABL 参数变化：cap 99→100、inflection 40→45；growth 不变不出行
        assertTrue(lines.contains("[CHANGED] stat=ABL field=cap old=99 new=100"))
        assertTrue(lines.contains("[CHANGED] stat=ABL field=inflection old=40 new=45"))
        assertFalse(lines.any { it.contains("field=growth") })

        // 阈值点：level2 250→320；level3 新增；level1 未变不出行
        assertTrue(lines.contains("[CHANGED_POINT] stat=ABL level=2 old=250 new=320"))
        assertTrue(lines.contains("[ADDED_POINT] stat=ABL level=3 new=500"))
        assertFalse(lines.any { it.contains("level=1") && it.contains("POINT") })

        // 报告集合面
        assertEquals(setOf("ABL", "EXP"), report.oldStats)
        assertEquals(setOf("ABL", "TALENT"), report.newStats)
    }

    @Test
    fun 阈值点删除行格式() {
        val old = BalanceCsvParser.parse(
            """
            stat,level,cap,growth,inflection,threshold
            ABL,1,99,1.0,40,100
            ABL,2,99,1.0,40,250
            """.trimIndent(),
        )
        val current = BalanceCsvParser.parse(
            """
            stat,level,cap,growth,inflection,threshold
            ABL,1,99,1.0,40,100
            """.trimIndent(),
        )
        val report = old.diff(current)
        assertTrue(report.lines.contains("[REMOVED_POINT] stat=ABL level=2 old=250"))
    }

    @Test
    fun growth变化按十进制原文报告() {
        val old = BalanceCsvParser.parse(
            """
            stat,level,cap,growth,inflection,threshold
            ABL,1,99,1.0,40,100
            """.trimIndent(),
        )
        val current = BalanceCsvParser.parse(
            """
            stat,level,cap,growth,inflection,threshold
            ABL,1,99,1.25,40,100
            """.trimIndent(),
        )
        val line = old.diff(current).lines.single { it.contains("field=growth") }
        assertEquals("[CHANGED] stat=ABL field=growth old=1.0 new=1.25", line)
    }

    @Test
    fun 报告格式与CSV行序无关且重复调用逐字相同() {
        val oldShuffled = """
            stat,level,cap,growth,inflection,threshold
            EXP,1,9999,1.15,5000,0
            ABL,2,99,1.0,40,250
            ABL,1,99,1.0,40,100
        """.trimIndent()
        val newShuffled = """
            stat,level,cap,growth,inflection,threshold
            TALENT,1,100,0.9,60,50
            ABL,3,100,1.0,45,500
            ABL,2,100,1.0,45,320
            ABL,1,100,1.0,45,100
        """.trimIndent()

        val oldA = BalanceCsvParser.parse(oldCsv)
        val oldB = BalanceCsvParser.parse(oldShuffled)
        val newA = BalanceCsvParser.parse(newCsv)
        val newB = BalanceCsvParser.parse(newShuffled)

        val text1 = oldA.diff(newA).reportText()
        val text2 = oldB.diff(newB).reportText()
        val text3 = oldA.diff(newA).reportText()
        assertEquals(text1, text2)
        assertEquals(text1, text3)
    }

    @Test
    fun 行序确定性_统计与级别排序() {
        val old = BalanceCsvParser.parse(
            """
            stat,level,cap,growth,inflection,threshold
            ZETA,1,10,1.0,5,10
            ALPHA,1,10,1.0,5,10
            ALPHA,2,10,1.0,5,20
            """.trimIndent(),
        )
        val current = BalanceCsvParser.parse(
            """
            stat,level,cap,growth,inflection,threshold
            ALPHA,1,11,1.0,5,110
            ALPHA,2,11,1.0,5,20
            ZETA,1,10,1.0,5,11
            """.trimIndent(),
        )
        val lines = old.diff(current).lines
        // 公共 stat 按字典序：ALPHA 块在 ZETA 之前；ALPHA 内 cap 行先于 point 行
        val alphaCapIndex = lines.indexOfFirst { it.contains("stat=ALPHA field=cap") }
        val alphaPointIndex = lines.indexOfFirst { it.contains("stat=ALPHA level=1") }
        val zetaPointIndex = lines.indexOfFirst { it.contains("stat=ZETA") }
        assertTrue(alphaCapIndex in 0..alphaPointIndex)
        assertTrue(alphaPointIndex < zetaPointIndex)
    }
}
