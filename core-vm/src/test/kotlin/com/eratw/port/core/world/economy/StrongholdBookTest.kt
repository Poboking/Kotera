package com.eratw.port.core.world.economy

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * 据点日结测试（G2 economy 判据①表驱动可复算、③单据点 O(1) 不遍历角色）。
 *
 * 复杂度判据在代码结构上保证：[StrongholdBook.settleDay] 只遍历据点定义表，
 * 员工 / 关系加成由 [StrongholdBook.setBonus] 聚合注入，日结路径无角色集合访问。
 */
class StrongholdBookTest {

    private fun sampleBook(): StrongholdBook = StrongholdBook(
        listOf(
            StrongholdDef("farm", baseMoney = 1000L, baseMaterial = 200L, baseReputation = 10L),
            StrongholdDef("mine", baseMoney = 0L, baseMaterial = 500L, baseReputation = 0L),
        ),
    )

    @Test
    fun 产出公式基点乘法向下取整() {
        val book = sampleBook()
        // 1000 * 1200bp * 1000bp / 1e6 = 1200
        assertEquals(1200L, book.yieldOf(base = 1000L, staffBonusBp = 1200, relationBonusBp = 1000))
        // 无加成 = base
        assertEquals(1000L, book.yieldOf(base = 1000L, staffBonusBp = 1000, relationBonusBp = 1000))
        // 1000 * 1200 * 500 / 1e6 = 600
        assertEquals(600L, book.yieldOf(base = 1000L, staffBonusBp = 1200, relationBonusBp = 500))
        // 整除向下取整：1000*1001*1001 = 1_002_001_000 / 1e6 = 1002.001 → 1002
        assertEquals(1002L, book.yieldOf(base = 1000L, staffBonusBp = 1001, relationBonusBp = 1001))
        // 零因子产出 0
        assertEquals(0L, book.yieldOf(base = 1000L, staffBonusBp = 0, relationBonusBp = 1000))
        assertEquals(0L, book.yieldOf(base = 1000L, staffBonusBp = 1000, relationBonusBp = 0))
        assertEquals(0L, book.yieldOf(base = 0L, staffBonusBp = 1000, relationBonusBp = 1000))
    }

    @Test
    fun 日结按定义表顺序入账且报告同序() {
        val book = sampleBook()
        book.setBonus("farm", staffBonusBp = 1200, relationBonusBp = 1000)
        val ledgers = EconomyLedgers()

        val reports = book.settleDay(day = 3, ledgers)

        assertEquals(listOf("farm", "mine"), reports.map { it.strongholdId })
        // farm: money 1000*1.2*1.0=1200；material 200*1.2=240；reputation 10*1.2=12
        assertEquals(1200L, reports[0].money)
        assertEquals(240L, reports[0].material)
        assertEquals(12L, reports[0].reputation)
        // mine 默认 1000bp：money 0、material 500、reputation 0
        assertEquals(0L, reports[1].money)
        assertEquals(500L, reports[1].material)
        assertEquals(0L, reports[1].reputation)

        assertEquals(1200L, ledgers.balance(EconomyAccount.MONEY))
        assertEquals(240L + 500L, ledgers.balance(EconomyAccount.MATERIAL))
        assertEquals(12L, ledgers.balance(EconomyAccount.REPUTATION))
        // 流水可复算
        assertEquals(1200L, ledgers.recomputeBalance(EconomyAccount.MONEY))
        assertEquals(740L, ledgers.recomputeBalance(EconomyAccount.MATERIAL))
        assertEquals(12L, ledgers.recomputeBalance(EconomyAccount.REPUTATION))
        // 每条流水带日结日与据点取证标签
        assertTrue(ledgers.entries().all { it.day == 3 })
        assertTrue(ledgers.entries().any { it.reason == "stronghold.day.farm.money" })
    }

    @Test
    fun 加成因子变化按公式改变产出() {
        val book = sampleBook()
        val ledgers1 = EconomyLedgers()
        book.setBonus("farm", 1000, 1000)
        val base = book.settleDay(1, ledgers1).single { it.strongholdId == "farm" }
        assertEquals(1000L, base.money)

        val ledgers2 = EconomyLedgers()
        book.setBonus("farm", 2000, 2000)
        val boosted = book.settleDay(2, ledgers2).single { it.strongholdId == "farm" }
        // 2.0 * 2.0 = 4.0 倍
        assertEquals(4000L, boosted.money)
        assertEquals(800L, boosted.material)
        assertEquals(40L, boosted.reputation)
    }

    @Test
    fun 未知据点与非法加成failClosed() {
        val book = sampleBook()
        assertFailsWith<IllegalArgumentException> {
            book.setBonus("nowhere", 1000, 1000)
        }
        assertFailsWith<IllegalArgumentException> {
            book.setBonus("farm", -1, 1000)
        }
        assertFailsWith<IllegalArgumentException> {
            book.staffBonusBp("nowhere")
        }
    }

    @Test
    fun 重复据点id与负基础产出建树拒绝() {
        assertFailsWith<IllegalArgumentException> {
            StrongholdBook(
                listOf(
                    StrongholdDef("farm", 1L, 1L, 1L),
                    StrongholdDef("farm", 2L, 2L, 2L),
                ),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            StrongholdBook(listOf(StrongholdDef("farm", -1L, 0L, 0L)))
        }
        assertFailsWith<IllegalArgumentException> {
            StrongholdBook(listOf(StrongholdDef("", 1L, 1L, 1L)))
        }
    }

    @Test
    fun 缺省加成是一千基点() {
        val book = sampleBook()
        assertEquals(StrongholdBook.DEFAULT_BONUS_BP, book.staffBonusBp("farm"))
        assertEquals(StrongholdBook.DEFAULT_BONUS_BP, book.relationBonusBp("farm"))
    }
}
