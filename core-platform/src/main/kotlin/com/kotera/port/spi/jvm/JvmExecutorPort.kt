package com.kotera.port.spi.jvm

import com.kotera.port.spi.ExecutorPort
import com.kotera.port.spi.ExecutorRejectedException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * [ExecutorPort] 的 JVM 实现：[ScheduledThreadPoolExecutor]（`ThreadPoolExecutor` 子类，同时支持
 * `execute` 与 `schedule`）。
 *
 * 线程形态对齐 `core-vm` 的 `ChatExecutors.daemonPool`（`plugin/TimeoutGuardedTransport.kt`）：
 * 默认 8 个线程、daemon、优先级比 UI/VM 低一档（`NORM_PRIORITY - 1`）。差异：`schedule` 依赖
 * 延迟队列，故底层用 `ScheduledThreadPoolExecutor` 的 `DelayedWorkQueue`，无法逐字套用
 * `SynchronousQueue`（后者不支持延迟任务）；`submit` 的排队/拒绝语义与普通池一致。
 *
 * 池生命周期归调用方：[shutdown] 后 [submit] / [schedule] 抛 [ExecutorRejectedException]。
 */
class JvmExecutorPort(
    corePoolSize: Int = DEFAULT_POOL_SIZE,
    threadNamePrefix: String = "kotera-executor",
) : ExecutorPort {

    private val sequence = AtomicLong(0L)

    private val executor = ScheduledThreadPoolExecutor(corePoolSize, daemonFactory(threadNamePrefix)).apply {
        removeOnCancelPolicy = true
    }

    override fun submit(task: () -> Unit): Long {
        val handle = sequence.incrementAndGet()
        try {
            executor.execute(task)
        } catch (e: RejectedExecutionException) {
            throw ExecutorRejectedException("Executor 已关闭，任务被拒绝（handle=$handle）", e)
        }
        return handle
    }

    override fun schedule(delayMillis: Long, task: () -> Unit) {
        try {
            executor.schedule(task, delayMillis.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
        } catch (e: RejectedExecutionException) {
            throw ExecutorRejectedException("Executor 已关闭，延迟任务被拒绝", e)
        }
    }

    override fun shutdown() {
        executor.shutdown()
    }

    override fun awaitTermination(timeoutMillis: Long): Boolean =
        try {
            executor.awaitTermination(timeoutMillis, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }

    private companion object {
        const val DEFAULT_POOL_SIZE = 8

        fun daemonFactory(prefix: String): ThreadFactory {
            val threadSeq = AtomicLong(0L)
            return ThreadFactory { runnable ->
                Thread(runnable, "$prefix-${threadSeq.incrementAndGet()}").apply {
                    isDaemon = true
                    priority = Thread.NORM_PRIORITY - 1
                }
            }
        }
    }
}
