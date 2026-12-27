package com.kotera.port.core.async

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * P0 验收闸之二：**cancel 后无残留 job**。
 *
 * 这个文件只验证账本本身（提交、等待空闲、关停、关停后拒绝），不验证业务语义。
 */
class JobSystemTest {

    @Test
    fun `所有任务跑完后 awaitIdle 返回真`() {
        val jobs = JobSystem(computeThreads = 2)
        val latch = CountDownLatch(8)
        try {
            repeat(8) {
                jobs.submit(JobPriority.NORMAL, generation = 1L) { latch.countDown() }
            }
            assertTrue(latch.await(5, TimeUnit.SECONDS), "任务未在 5s 内全部启动")
            assertTrue(jobs.awaitIdle(5_000L), "awaitIdle 超时")
            assertEquals(0, jobs.activeTasks())
        } finally {
            jobs.shutdown(200L)
        }
    }

    @Test
    fun `io 任务跑在专用单线程上`() {
        val jobs = JobSystem(computeThreads = 1)
        val names = mutableListOf<String>()
        try {
            repeat(3) {
                jobs.submitIo(generation = 1L) {
                    synchronized(names) { names += Thread.currentThread().name }
                }
            }
            assertTrue(jobs.awaitIdle(5_000L))
            assertEquals(listOf("kotera-io", "kotera-io", "kotera-io"), names)
        } finally {
            jobs.shutdown(200L)
        }
    }

    @Test
    fun `任务抛异常不污染账本`() {
        val jobs = JobSystem(computeThreads = 1)
        try {
            val handle = jobs.submit(JobPriority.NORMAL, generation = 1L) { error("boom") }
            // 先等 future 终态：active 归零发生在任务体 finally，比 FutureTask 落终态早一拍，
            // 直接 awaitIdle 后断言 isDone 会踩竞态（偶发假红）。
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (System.nanoTime() < deadline && !handle.isDone) Unit
            assertTrue(handle.isDone)
            assertTrue(jobs.awaitIdle(5_000L), "异常后 active 计数未归零")
        } finally {
            jobs.shutdown(200L)
        }
    }

    @Test
    fun `关停后拒绝新任务`() {
        val jobs = JobSystem(computeThreads = 1)
        jobs.shutdown(500L)
        assertFailsWith<IllegalStateException> {
            jobs.submit(JobPriority.NORMAL, generation = 1L) { }
        }
    }

    @Test
    fun `compute 线程数不超过四且至少一`() {
        val threads = JobSystem.defaultComputeThreads()
        assertTrue(threads in 1..4, "compute 线程数越界：$threads")
    }
}
