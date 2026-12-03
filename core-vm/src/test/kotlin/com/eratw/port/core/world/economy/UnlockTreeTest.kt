package com.eratw.port.core.world.economy

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 解锁树测试（G2 economy 判据②前置不满足拒、④无环拓扑校验、幂等不重复扣款）。
 */
class UnlockTreeTest {

    private fun sampleTree(): UnlockTree = UnlockTree(
        listOf(
            UnlockNode("a", UnlockNodeKind.FACILITY, costs = mapOf(EconomyAccount.MONEY to 100L)),
            UnlockNode(
                "b",
                UnlockNodeKind.RECIPE,
                prerequisites = setOf("a"),
                costs = mapOf(EconomyAccount.MONEY to 50L, EconomyAccount.MATERIAL to 10L),
            ),
            UnlockNode(
                "c",
                UnlockNodeKind.TITLE,
                prerequisites = setOf("b"),
                costs = mapOf(EconomyAccount.REPUTATION to 5L),
            ),
        ),
    )

    private fun richLedgers(): EconomyLedgers = EconomyLedgers(
        mapOf(
            EconomyAccount.MONEY to 200L,
            EconomyAccount.MATERIAL to 20L,
            EconomyAccount.REPUTATION to 10L,
        ),
    )

    @Test
    fun 前置链逐级解锁并按花费扣款() {
        val tree = sampleTree()
        val ledgers = richLedgers()

        assertEquals(UnlockStatus.UNLOCKED, tree.unlock("a", ledgers).status)
        assertEquals(100L, ledgers.balance(EconomyAccount.MONEY))

        assertEquals(UnlockStatus.UNLOCKED, tree.unlock("b", ledgers).status)
        assertEquals(50L, ledgers.balance(EconomyAccount.MONEY))
        assertEquals(10L, ledgers.balance(EconomyAccount.MATERIAL))

        assertEquals(UnlockStatus.UNLOCKED, tree.unlock("c", ledgers).status)
        assertEquals(5L, ledgers.balance(EconomyAccount.REPUTATION))
        assertTrue(tree.isUnlocked("a"))
        assertTrue(tree.isUnlocked("b"))
        assertTrue(tree.isUnlocked("c"))
        assertEquals(setOf("a", "b", "c"), tree.unlockedIds())
    }

    @Test
    fun 重复解锁幂等不重复扣款() {
        val tree = sampleTree()
        val ledgers = richLedgers()
        tree.unlock("a", ledgers)
        val moneyAfterFirst = ledgers.balance(EconomyAccount.MONEY)

        val second = tree.unlock("a", ledgers)
        assertEquals(UnlockStatus.ALREADY_UNLOCKED, second.status)
        assertEquals(moneyAfterFirst, ledgers.balance(EconomyAccount.MONEY))
        assertEquals(1, tree.unlockedIds().size)
    }

    @Test
    fun 前置不满足拒绝且不扣款() {
        val tree = sampleTree()
        val ledgers = EconomyLedgers(mapOf(EconomyAccount.MONEY to 9999L))

        val result = tree.unlock("b", ledgers)
        assertEquals(UnlockStatus.PREREQUISITE_MISSING, result.status)
        assertEquals(setOf("a"), result.missingPrerequisites)
        assertEquals(9999L, ledgers.balance(EconomyAccount.MONEY))
        assertFalse(tree.isUnlocked("b"))
        assertTrue(tree.unlockedIds().isEmpty())
    }

    @Test
    fun 多前置缺失全部回报() {
        val tree = UnlockTree(
            listOf(
                UnlockNode("root", UnlockNodeKind.FACILITY),
                UnlockNode("child", UnlockNodeKind.RECIPE, prerequisites = setOf("a", "b")),
                UnlockNode("a", UnlockNodeKind.FACILITY),
                UnlockNode("b", UnlockNodeKind.FACILITY),
            ),
        )
        val result = tree.unlock("child", EconomyLedgers())
        assertEquals(UnlockStatus.PREREQUISITE_MISSING, result.status)
        assertEquals(setOf("a", "b"), result.missingPrerequisites)
    }

    @Test
    fun 余额不足拒绝且不扣款并报缺口() {
        val tree = sampleTree()
        // 140 钱：a 花 100 后剩 40；b 需 50 钱 + 10 素材，素材为 0
        val ledgers = EconomyLedgers(
            mapOf(EconomyAccount.MONEY to 140L, EconomyAccount.MATERIAL to 0L),
        )
        assertEquals(UnlockStatus.UNLOCKED, tree.unlock("a", ledgers).status)
        assertEquals(40L, ledgers.balance(EconomyAccount.MONEY))

        val result = tree.unlock("b", ledgers)
        assertEquals(UnlockStatus.INSUFFICIENT_RESOURCES, result.status)
        // b 花费 50 钱 + 10 素材；当前 40/0 ⇒ 缺口 10/10
        assertEquals(10L, result.shortfall[EconomyAccount.MONEY])
        assertEquals(10L, result.shortfall[EconomyAccount.MATERIAL])
        // 拒绝路径不扣款：a 之后的 40 钱与 0 素材保持不变
        assertEquals(40L, ledgers.balance(EconomyAccount.MONEY))
        assertEquals(0L, ledgers.balance(EconomyAccount.MATERIAL))
        assertFalse(tree.isUnlocked("b"))
    }

    @Test
    fun 未知节点failClosed() {
        val tree = sampleTree()
        val result = tree.unlock("ghost", richLedgers())
        assertEquals(UnlockStatus.UNKNOWN_NODE, result.status)
        assertTrue(tree.unlockedIds().isEmpty())
    }

    @Test
    fun 环依赖建树期拒绝() {
        assertFailsWith<IllegalArgumentException> {
            UnlockTree(
                listOf(
                    UnlockNode("x", UnlockNodeKind.FACILITY, prerequisites = setOf("y")),
                    UnlockNode("y", UnlockNodeKind.FACILITY, prerequisites = setOf("x")),
                ),
            )
        }
    }

    @Test
    fun 自环建树期拒绝() {
        assertFailsWith<IllegalArgumentException> {
            UnlockTree(
                listOf(
                    UnlockNode("x", UnlockNodeKind.FACILITY, prerequisites = setOf("x")),
                ),
            )
        }
    }

    @Test
    fun 未知前置建树期拒绝() {
        assertFailsWith<IllegalArgumentException> {
            UnlockTree(
                listOf(
                    UnlockNode("x", UnlockNodeKind.FACILITY, prerequisites = setOf("missing")),
                ),
            )
        }
    }

    @Test
    fun 重复节点id建树期拒绝() {
        assertFailsWith<IllegalArgumentException> {
            UnlockTree(
                listOf(
                    UnlockNode("x", UnlockNodeKind.FACILITY),
                    UnlockNode("x", UnlockNodeKind.RECIPE),
                ),
            )
        }
    }

    @Test
    fun 拓扑序前置恒在后继之前() {
        val order = sampleTree().topologicalOrder()
        assertEquals(listOf("a", "b", "c"), order)
    }

    @Test
    fun canUnlock反映前置与余额() {
        val tree = sampleTree()
        val ledgers = richLedgers()
        // a 可解；b 前置未满足；c 更远
        assertTrue(tree.canUnlock("a", ledgers))
        assertFalse(tree.canUnlock("b", ledgers))
        assertFalse(tree.canUnlock("c", ledgers))
        assertFalse(tree.canUnlock("ghost", ledgers))

        tree.unlock("a", ledgers)
        assertTrue(tree.canUnlock("b", ledgers))
        // 已解锁节点 canUnlock = false（幂等由 unlock 表达）
        assertFalse(tree.canUnlock("a", ledgers))
    }

    @Test
    fun 免费节点零花费解锁() {
        val tree = UnlockTree(listOf(UnlockNode("free", UnlockNodeKind.TITLE)))
        val ledgers = EconomyLedgers()
        val result = tree.unlock("free", ledgers)
        assertEquals(UnlockStatus.UNLOCKED, result.status)
        assertEquals(0L, ledgers.snapshot().values.sum())
        assertTrue(tree.isUnlocked("free"))
    }

    @Test
    fun 解锁流水带游戏日() {
        val tree = sampleTree()
        val ledgers = richLedgers()
        tree.unlock("a", ledgers, day = 12)
        val entry = ledgers.entries().single()
        assertEquals(12, entry.day)
        assertEquals("unlock.a.MONEY", entry.reason)
        assertEquals(-100L, entry.delta)
    }
}
