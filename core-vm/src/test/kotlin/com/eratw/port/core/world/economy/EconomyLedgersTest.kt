package com.eratw.port.core.world.economy

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 三账账本测试（G2 economy 判据①收支可复算 + fail-closed 出账）。
 */
class EconomyLedgersTest {

    @Test
    fun 缺省三账为零且初始余额入账() {
        val ledgers = EconomyLedgers(mapOf(EconomyAccount.MONEY to 100L, EconomyAccount.MATERIAL to 5L))
        assertEquals(100L, ledgers.balance(EconomyAccount.MONEY))
        assertEquals(5L, ledgers.balance(EconomyAccount.MATERIAL))
        assertEquals(0L, ledgers.balance(EconomyAccount.REPUTATION))
        assertEquals(
            mapOf(
                EconomyAccount.MONEY to 100L,
                EconomyAccount.MATERIAL to 5L,
                EconomyAccount.REPUTATION to 0L,
            ),
            ledgers.snapshot(),
        )
    }

    @Test
    fun 入账出账后余额等于流水重放() {
        val ledgers = EconomyLedgers(mapOf(EconomyAccount.MONEY to 100L, EconomyAccount.MATERIAL to 5L))
        ledgers.add(EconomyAccount.MONEY, 50L, day = 1, reason = "test.income")
        assertTrue(ledgers.spend(EconomyAccount.MONEY, 30L, day = 2, reason = "test.spend"))
        ledgers.add(EconomyAccount.MATERIAL, 7L, day = 2, reason = "test.material")

        assertEquals(120L, ledgers.balance(EconomyAccount.MONEY))
        assertEquals(120L, ledgers.recomputeBalance(EconomyAccount.MONEY))
        assertEquals(12L, ledgers.balance(EconomyAccount.MATERIAL))
        assertEquals(12L, ledgers.recomputeBalance(EconomyAccount.MATERIAL))
        assertEquals(0L, ledgers.balance(EconomyAccount.REPUTATION))
        assertEquals(0L, ledgers.recomputeBalance(EconomyAccount.REPUTATION))
        assertEquals(3, ledgers.entries().size)
    }

    @Test
    fun 余额不足出账failClosed且不写流水() {
        val ledgers = EconomyLedgers(mapOf(EconomyAccount.MONEY to 10L))
        val ok = ledgers.spend(EconomyAccount.MONEY, 11L, day = 1, reason = "test.overdraw")
        assertFalse(ok)
        assertEquals(10L, ledgers.balance(EconomyAccount.MONEY))
        assertEquals(10L, ledgers.recomputeBalance(EconomyAccount.MONEY))
        assertTrue(ledgers.entries().isEmpty())
    }

    @Test
    fun 成功出账记负向流水() {
        val ledgers = EconomyLedgers(mapOf(EconomyAccount.REPUTATION to 8L))
        assertTrue(ledgers.spend(EconomyAccount.REPUTATION, 3L, day = 4, reason = "test.cost"))
        assertEquals(5L, ledgers.balance(EconomyAccount.REPUTATION))
        val entry = ledgers.entries().single()
        assertEquals(EconomyAccount.REPUTATION, entry.account)
        assertEquals(-3L, entry.delta)
        assertEquals(4, entry.day)
        assertEquals("test.cost", entry.reason)
    }

    @Test
    fun 非法参数一律拒绝() {
        assertFailsWith<IllegalArgumentException> {
            EconomyLedgers(mapOf(EconomyAccount.MONEY to -1L))
        }
        val ledgers = EconomyLedgers()
        assertFailsWith<IllegalArgumentException> {
            ledgers.add(EconomyAccount.MONEY, 0L, 1, "x")
        }
        assertFailsWith<IllegalArgumentException> {
            ledgers.add(EconomyAccount.MONEY, 1L, 1, "")
        }
        assertFailsWith<IllegalArgumentException> {
            ledgers.spend(EconomyAccount.MONEY, -1L, 1, "x")
        }
        assertFailsWith<IllegalArgumentException> {
            ledgers.spend(EconomyAccount.MONEY, 1L, 1, "")
        }
    }

    @Test
    fun 流水快照是防御性副本() {
        val ledgers = EconomyLedgers()
        ledgers.add(EconomyAccount.MONEY, 1L, 1, "x")
        val snapshot = ledgers.entries()
        assertEquals(1, snapshot.size)
        // 返回的是副本：调用方往列表里加元素不影响账本内部流水
        (snapshot as MutableList<EconomyEntry>).add(
            EconomyEntry(1, EconomyAccount.MONEY, 1L, "y"),
        )
        assertEquals(2, snapshot.size)
        assertEquals(1, ledgers.entries().size)
    }
}
