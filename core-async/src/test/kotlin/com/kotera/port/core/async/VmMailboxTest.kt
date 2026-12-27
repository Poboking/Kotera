package com.kotera.port.core.async

import com.kotera.port.core.host.NoopConsoleSink
import com.kotera.port.core.host.async.VmApplyContext
import com.kotera.port.core.host.async.VmCommand
import com.kotera.port.core.vars.VariableStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * ASYNC-PLAN P0 验收闸之一：**投递顺序 = 入队顺序**。
 *
 * 这条不成立，金标哈希、存档回放、事件派发全部失去意义 —— 所以它是第一优先级的单测。
 */
class VmMailboxTest {

    private class TestContext(override val generation: Long) : VmApplyContext {
        override val console = NoopConsoleSink
        override val store = VariableStore()
    }

    private fun command(log: MutableList<Int>, value: Int) = VmCommand { log += value }

    @Test
    fun `应用顺序严格等于入队顺序`() {
        val mailbox = VmMailbox(capacity = 256)
        val applied = mutableListOf<Int>()
        repeat(100) { mailbox.post(command(applied, it), generation = 1L) }

        var total = 0
        // 单次 drain 有 MAX_PER_DRAIN=64 的上限：分帧排空，顺序必须跨帧连续。
        while (!mailbox.isEmpty()) {
            total += mailbox.drain(budgetMs = 10_000L, ctx = TestContext(1L))
        }

        assertEquals(100, total)
        assertEquals((0 until 100).toList(), applied)
        assertTrue(mailbox.isEmpty())
    }

    @Test
    fun `旧代际命令被丢弃且不打断后续命令`() {
        val mailbox = VmMailbox()
        val applied = mutableListOf<String>()
        mailbox.post(VmCommand { applied += "old" }, generation = 1L)
        mailbox.post(VmCommand { applied += "new-1" }, generation = 2L)
        mailbox.post(VmCommand { applied += "old-2" }, generation = 1L)
        mailbox.post(VmCommand { applied += "new-2" }, generation = 2L)

        val count = mailbox.drain(budgetMs = 10_000L, ctx = TestContext(2L))

        assertEquals(listOf("new-1", "new-2"), applied)
        assertEquals(2, count)
        assertEquals(2L, mailbox.droppedStale())
    }

    @Test
    fun `满即拒绝且不阻塞生产者`() {
        val mailbox = VmMailbox(capacity = 2)
        assertTrue(mailbox.post(command(mutableListOf(), 0), 1L))
        assertTrue(mailbox.post(command(mutableListOf(), 1), 1L))
        assertFalse(mailbox.post(command(mutableListOf(), 2), 1L))
        assertEquals(2, mailbox.size())
    }

    @Test
    fun `预算为零仍至少应用一条`() {
        val mailbox = VmMailbox()
        val applied = mutableListOf<Int>()
        repeat(5) { mailbox.post(command(applied, it), 1L) }

        val count = mailbox.drain(budgetMs = 0L, ctx = TestContext(1L))

        assertEquals(1, count)
        assertEquals(listOf(0), applied)
        assertEquals(4, mailbox.size())
    }
}
