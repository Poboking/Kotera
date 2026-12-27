/** C 档：java.util.concurrent 全套（ConcurrentHashMap、ExecutorService、Executors、Future、ThreadFactory、TimeUnit、atomic 包的 AtomicBoolean/Integer/Long、locks.ReentrantLock，均 JVM 并发原语），commonMain 无等价，待并发端口化。 */
package com.kotera.port.core.async

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** 任务档位：只有三档，档内 FIFO（不做数值优先级：没有 aging 会饿死，加 aging 要调参）。 */
enum class JobPriority {
    /** 玩家正在等的（AI 首个数据包、当前页面要用的资源）。 */
    FOREGROUND,

    /** 普通计算（解码、哈希、编译）。 */
    NORMAL,

    /** 只在不抢前台时跑（预取、缩略图、遥测）。 */
    IDLE,
}

/** 任务句柄：取消只作用于尚未开始的任务，不做强杀。 */
class JobHandle internal constructor(
    private val future: Future<*>,
    val generation: Long,
    private val settled: AtomicBoolean,
    private val onAbandon: () -> Unit,
) {
    val isDone: Boolean get() = future.isDone

    fun cancel() {
        // 只有"还没开始就被取消"才需要替它销账；已在跑的由任务体自己的 finally 销账。
        if (future.cancel(false) && settled.compareAndSet(false, true)) onAbandon()
    }
}

/**
 * 统一调度器（ASYNC-PLAN §2）：**全引擎唯一的线程创建点**。
 *
 * ## 账本（上限 3 + compute）
 *
 * | 池 | 线程数 | 用途 |
 * |---|---|---|
 * | compute | `min(4, cores-1)`（至少 1） | 解码、哈希、编译 |
 * | io | 1 | 文件读写、压缩、序列化字节 |
 * | low | 1（`MIN_PRIORITY`） | 预取、缩略图、遥测 |
 *
 * `timers` 不在这里：延迟任务归 [TimerQueue]，由帧泵驱动（虚拟时钟可测）。
 *
 * ## 为什么 `awaitIdle` 是核心 API
 *
 * 存档/读档前必须回答"还有没有在飞的任务"。没有这个读数，静默屏障（quiesce）就只能是
 * 一句口号；有了它，`quiesce = 拒绝新任务 + awaitIdle(grace)` 就是可断言的。
 */
class JobSystem(private val computeThreads: Int = defaultComputeThreads()) : AutoCloseable {

    private val compute: ExecutorService =
        Executors.newFixedThreadPool(computeThreads, namedFactory("kotera-compute", Thread.NORM_PRIORITY))
    private val io: ExecutorService =
        Executors.newSingleThreadExecutor(namedFactory("kotera-io", Thread.NORM_PRIORITY))
    private val low: ExecutorService =
        Executors.newSingleThreadExecutor(namedFactory("kotera-low", Thread.MIN_PRIORITY))

    private val active = AtomicInteger(0)
    private val idleLock = ReentrantLock()
    private val idleSignal = idleLock.newCondition()

    /** 可中断任务：按代际登记（`runId → future`），只在 [interruptGeneration] 与块收尾时动。 */
    private val interruptibleByGeneration = ConcurrentHashMap<Long, ConcurrentHashMap<Long, TrackedJob>>()

    private val nextRunId = AtomicLong(0L)

    @Volatile
    private var closed = false

    val computeThreadCount: Int get() = computeThreads

    /**
     * 池是否已关停（[shutdown] / [shutdownNow] / [close] 任一走过）。
     *
     * 关停是**终态**：之后 [submit] / [submitIo] 一律抛 `IllegalStateException`。持池方
     * （[EngineScope]）必须在复用前查这里，否则会话会「静默失去异步能力」—— 每次派发都被
     * 拒绝，只剩同步降级，且没有任何一处记账说明为什么。
     */
    val isClosed: Boolean get() = closed

    /** 计算类任务：`FOREGROUND`/`NORMAL` 进 compute，`IDLE` 进 low。 */
    fun submit(priority: JobPriority, generation: Long, block: () -> Unit): JobHandle {
        check(!closed) { "JobSystem 已关闭，拒绝新任务" }
        val executor = if (priority == JobPriority.IDLE) low else compute
        return dispatch(executor, generation, block)
    }

    /**
     * 协程恢复点专用提交：与 [submit] 同一套记账，额外把该任务登记为**可中断**。
     *
     * 只有协程块会被 [interruptGeneration] 打断 —— 协程取消是协作式的，一个阻塞在
     * 不可中断 IO（socket 读、`Future.get`）里的恢复点不打断就永远收不了口，会把 compute
     * 车道占到自己超时为止。存档 IO（[submitIo]）与编译（[submit]）**绝不**登记，防止
     * 一次会话切换把半写的存档中断成静默失败。
     */
    fun submitInterruptible(priority: JobPriority, generation: Long, block: () -> Unit): JobHandle {
        check(!closed) { "JobSystem 已关闭，拒绝新任务" }
        val executor = if (priority == JobPriority.IDLE) low else compute
        return dispatch(executor, generation, block, interruptible = true)
    }

    /** IO 任务：单线程串行 —— 顺带从架构上消灭"两个存档同时写"。 */
    fun submitIo(generation: Long, block: () -> Unit): JobHandle {
        check(!closed) { "JobSystem 已关闭，拒绝新任务" }
        return dispatch(io, generation, block)
    }

    /**
     * 打断某一代际的**协程恢复点**（[submitInterruptible] 登记的那些），返回被取消的任务数。
     *
     * 语义与 [JobHandle.cancel] 互斥不重叠：这里只对「正在跑 / 排着队」的协程块做
     * `Future.cancel(true)`（发中断），**不**碰存档 IO、编译与别的代际。被中断的协程块由
     * `InterruptedException` / `ClosedByInterruptException` 收尾，协程以失败/取消结束，
     * 线程归还池；未开跑的块走与 [JobHandle.cancel] 同一套销账（否则 `active` 永不到 0，
     * [awaitIdle] 会把每次换会话都拖满宽限期）。
     */
    fun interruptGeneration(generation: Long): Int {
        val bucket = interruptibleByGeneration.remove(generation) ?: return 0
        var interrupted = 0
        for (tracked in bucket.values) {
            // false = 已经收尾（正常完成/先前被取消），账已由任务体 finally 或 JobHandle 销掉。
            if (!tracked.future.cancel(true)) continue
            interrupted++
            // 已在跑的块由任务体 finally 销账；没开跑的块要替它销账（与 JobHandle.cancel 同口径）。
            if (tracked.settle()) release()
        }
        return interrupted
    }

    /** 计数在**提交时**加、完成/放弃时减：`awaitIdle` 必须看得见"还在队列里"的任务。 */
    private fun dispatch(
        executor: ExecutorService,
        generation: Long,
        block: () -> Unit,
        interruptible: Boolean = false,
    ): JobHandle {
        active.incrementAndGet()
        val settled = AtomicBoolean(false)
        val runId = if (interruptible) nextRunId.incrementAndGet() else 0L
        val future = try {
            executor.submit {
                if (settled.compareAndSet(false, true)) {
                    try {
                        block()
                    } finally {
                        if (interruptible) untrack(generation, runId)
                        release()
                    }
                }
            }
        } catch (failure: Throwable) {
            release()
            throw failure
        }
        return JobHandle(future, generation, settled) {
            if (interruptible) untrack(generation, runId)
            release()
        }.also { handle ->
            if (interruptible) {
                track(generation, runId, future) { settled.compareAndSet(false, true) }
                // 提交与开跑赛跑：已经跑完/被取消的块别在账上留一条死记录。
                if (future.isDone) untrack(generation, runId)
            }
        }
    }

    private fun track(generation: Long, runId: Long, future: Future<*>, settle: () -> Boolean) {
        interruptibleByGeneration
            .computeIfAbsent(generation) { ConcurrentHashMap() }[runId] = TrackedJob(future, settle)
    }

    private fun untrack(generation: Long, runId: Long) {
        val bucket = interruptibleByGeneration[generation] ?: return
        bucket.remove(runId)
        if (bucket.isEmpty()) interruptibleByGeneration.remove(generation, bucket)
    }

    private class TrackedJob(val future: Future<*>, val settle: () -> Boolean)

    /** 等到没有在飞任务；超时返回 false（调用方据此决定是否放弃存档）。 */
    fun awaitIdle(timeoutMs: Long): Boolean = idleLock.withLock {
        var remaining = TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(0L))
        while (active.get() != 0) {
            if (remaining <= 0L) return false
            remaining = idleSignal.awaitNanos(remaining)
        }
        true
    }

    fun activeTasks(): Int = active.get()

    /** 优雅关停：拒绝新任务 → 等 [graceMs] → 超时强杀。 */
    fun shutdown(graceMs: Long): Boolean {
        closed = true
        compute.shutdown()
        io.shutdown()
        low.shutdown()
        val deadline = System.nanoTime() + graceMs.coerceAtLeast(0L) * 1_000_000L
        val computeOk = awaitTermination(compute, deadline)
        val ioOk = awaitTermination(io, deadline)
        val lowOk = awaitTermination(low, deadline)
        if (!computeOk || !ioOk || !lowOk) {
            compute.shutdownNow()
            io.shutdownNow()
            low.shutdownNow()
        }
        return computeOk && ioOk && lowOk
    }

    /**
     * 强制收口：立即中断三个池里的阻塞任务并等待终止（EngineScope grace 超时后的最后手段）。
     *
     * 与 [shutdown] 的区别：[shutdown] 先 `shutdown()` 给任务协作退出的宽限，超时才 `shutdownNow`；
     * 本方法直接 `shutdownNow()`。返回 true = 三个池均已终止（无线程泄漏）。
     * 调用方必须清楚：被中断的任务若不响应中断，`awaitTermination` 仍可能超时，此时返回 false，
     * 调用方应在汇报中记录「被不可中断任务阻塞」，而不是假装已收口。
     */
    fun shutdownNow(): Boolean {
        closed = true
        compute.shutdownNow()
        io.shutdownNow()
        low.shutdownNow()
        val deadline = System.nanoTime() + DEFAULT_GRACE_MS * 1_000_000L
        return awaitTermination(compute, deadline) &&
            awaitTermination(io, deadline) &&
            awaitTermination(low, deadline)
    }

    override fun close() {
        shutdown(DEFAULT_GRACE_MS)
    }

    /** 销账：归零时唤醒所有 `awaitIdle` 等待者。 */
    private fun release() {
        if (active.decrementAndGet() == 0) {
            idleLock.withLock { idleSignal.signalAll() }
        }
    }

    private fun awaitTermination(executor: ExecutorService, deadlineNanos: Long): Boolean {
        var remaining = deadlineNanos - System.nanoTime()
        while (remaining > 0L) {
            if (executor.awaitTermination(remaining, TimeUnit.NANOSECONDS)) return true
            remaining = deadlineNanos - System.nanoTime()
        }
        return executor.isTerminated
    }

    companion object {
        const val DEFAULT_GRACE_MS: Long = 200L

        /** ARM big.LITTLE 上别超过 4：热节流比并行收益更疼。 */
        fun defaultComputeThreads(): Int =
            (Runtime.getRuntime().availableProcessors() - 1).coerceIn(1, 4)

        private fun namedFactory(name: String, priority: Int): ThreadFactory = ThreadFactory { runnable ->
            Thread(runnable, name).apply {
                isDaemon = true
                this.priority = priority
            }
        }
    }
}
