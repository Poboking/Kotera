package com.kotera.port.core.async

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 定时器必须能在**虚拟时间**下被驱动 —— 这是 D8（全引擎无虚拟时钟）的修复项。
 */
class TimerQueueTest {

    @Test
    fun `同一刻到期按入队序号稳定排序`() {
        val queue = TimerQueue()
        val order = mutableListOf<String>()
        queue.schedule(nowMs = 1_000L, delayMs = 10L, generation = 1L) { order += "a" }
        queue.schedule(nowMs = 1_000L, delayMs = 10L, generation = 1L) { order += "b" }
        queue.schedule(nowMs = 1_000L, delayMs = 30L, generation = 1L) { order += "c" }

        assertEquals(2, queue.drainDue(nowMs = 1_010L, max = 16))
        assertEquals(listOf("a", "b"), order)
        assertEquals(1, queue.size())

        assertEquals(1, queue.drainDue(nowMs = 1_030L, max = 16))
        assertEquals(listOf("a", "b", "c"), order)
        assertTrue(queue.isEmpty())
    }

    @Test
    fun `未到期的任务不执行`() {
        val queue = TimerQueue()
        var ran = false
        queue.schedule(nowMs = 0L, delayMs = 100L, generation = 1L) { ran = true }

        assertEquals(0, queue.drainDue(nowMs = 99L, max = 16))
        assertEquals(1, queue.size())
        assertEquals(false, ran)
    }

    @Test
    fun `每帧执行条数受上限约束`() {
        val queue = TimerQueue()
        var ran = 0
        repeat(5) { queue.schedule(nowMs = 0L, delayMs = 0L, generation = 1L) { ran++ } }

        assertEquals(2, queue.drainDue(nowMs = 0L, max = 2))
        assertEquals(2, ran)
        assertEquals(3, queue.size())
    }

    @Test
    fun `按代际取消丢弃整批延迟任务`() {
        val queue = TimerQueue()
        repeat(3) { queue.schedule(nowMs = 0L, delayMs = 50L, generation = 1L) { } }
        repeat(2) { queue.schedule(nowMs = 0L, delayMs = 50L, generation = 2L) { } }

        assertEquals(3, queue.cancelGeneration(1L))
        assertEquals(2, queue.size())
        assertEquals(0, queue.cancelGeneration(9L))
    }

    @Test
    fun `取消后堆序仍然正确`() {
        val queue = TimerQueue()
        queue.schedule(nowMs = 0L, delayMs = 10L, generation = 1L) { }
        queue.schedule(nowMs = 0L, delayMs = 30L, generation = 1L) { }
        queue.schedule(nowMs = 0L, delayMs = 20L, generation = 1L) { }
        queue.cancelGeneration(1L)
        var order = ""
        queue.schedule(nowMs = 0L, delayMs = 40L, generation = 2L) { order += "x" }
        queue.schedule(nowMs = 0L, delayMs = 5L, generation = 2L) { order += "y" }

        assertEquals(2, queue.drainDue(nowMs = 1_000L, max = 16))
        assertEquals("yx", order)
    }
}
