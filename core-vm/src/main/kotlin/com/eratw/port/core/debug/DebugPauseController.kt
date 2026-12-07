package com.eratw.port.core.debug

import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/**
 * 暂停状态机（DEBUG-API v1 第 2 项的落地件）：**只做一件事** —— 把「VM 真的停在语句
 * 边界」这件事变成可观察、可等待、可确认的状态。
 *
 * ## 为什么独立成一个对象
 *
 * `ProcessRuntime` 已经有 `backgroundPausedFlag` + `awaitResume()` 那套「切后台冻结」的
 * 闸，但那是**单向**的：宿主写、VM 读，宿主永远不知道 VM 到没到边界。调试器要的是
 * 双向握手（请求 → 真停住 → 带 generation 的确认 → 恢复 → 清位），而且还要支持
 * 「探针在边界上决定停」这条完全不同的触发源。把这段并发语义收敛在这里，
 * `ProcessRuntime` 只负责「在哪个 pc 上停、现场的 site 怎么算」。
 *
 * ## 线程模型
 *
 * - [park] 只在 **VM 线程**调用（阻塞到 [resume] 或被中断）。
 * - [request] / [resume] / [pauseState] / [awaitPaused] 任意线程可调。
 * - 快照 [snapshot] 是 @Volatile 的不可变对象：读者永远看到某一代完整的
 *   `(paused, reason, pc, site, generation)`，不会读到撕裂的组合。
 *
 * ## 与 250 ms 轮询的区别
 *
 * `awaitPaused` 等的是**条件变量**（`Condition.awaitNanos`），park 的那一刻 `signalAll`
 * 立即唤醒；没有轮询、没有固定的最坏延迟。超时返回 null（调用方自己决定重试）。
 */
internal class DebugPauseController {

    private val lock = ReentrantLock()

    /** 状态变化（park / resume）的广播条件：`awaitPaused` 等它，`park` 也等它。 */
    private val changed = lock.newCondition()

    /** 已受理的恢复请求（`park` 入口清位，避免上一轮的恢复穿透到下一次 park）。 */
    private var resumeRequested = false

    /** 真正 parked 的代数：每次 park +1（1 起），宿主用它丢过期事件。 */
    private var generation = 0L

    @Volatile
    private var snapshot: PauseState = PauseState.IDLE

    /** 宿主请求的「下一个语句边界停住」原因；null = 没有待办请求。 */
    @Volatile
    private var pending: PauseReason? = null

    fun pauseState(): PauseState = snapshot

    val isPaused: Boolean get() = snapshot.paused

    /**
     * 登记一次「下个语句边界停住」的请求（reason = null 撤销）。
     *
     * 与 `setBackgroundPaused(true)` 的区别：那条是**冻结/解冻**的持久位（切后台用），
     * 本条是**一次性**的停住请求（调试器暂停键 / 单步），被 park 消费一次即失效。
     */
    fun request(reason: PauseReason?) {
        pending = reason
    }

    fun hasPending(): Boolean = pending != null

    /** VM 线程消费一次待办请求（取走即清）。 */
    fun takePending(): PauseReason? {
        val p = pending
        if (p != null) pending = null
        return p
    }

    /**
     * VM 线程：在语句边界停住，直到 [resume]（或中断）。
     *
     * [stillWanted] 是**落停前置条件**，在持锁后、发布 `paused` 前求值一次：冻结位那条路
     * （`parkAtStatementBoundary`）用它把「宿主刚好在这两条指令之间解冻」的窗口关掉 ——
     * 否则会 park 在一条永远不会再来的 resume 上（宿主已经 resume 过了）。返回 false
     * （宿主已撤销）就当作一次正常恢复，不落停、不推代。
     *
     * @return true = 正常恢复（含被 [stillWanted] 撤销）；false = 等待期间线程被中断
     *         （调用方按「宿主正在关闭」处理）
     */
    fun park(
        reason: PauseReason,
        pc: Int,
        site: SourceSite?,
        stillWanted: (() -> Boolean)? = null,
    ): Boolean {
        lock.lock()
        var resumed = true
        var published = false
        try {
            // 清上一轮的恢复位：`resume` 之后宿主可能马上又点「暂停」，那一代的位不许穿透。
            resumeRequested = false
            if (stillWanted == null || stillWanted()) {
                markPaused(reason, pc, site)
                published = true
                while (!resumeRequested && !Thread.currentThread().isInterrupted) changed.await()
                resumed = !Thread.currentThread().isInterrupted
            }
        } catch (_: InterruptedException) {
            // 恢复中断位再返回：VM 侧看到它就走「宿主正在关闭」那条出口。
            Thread.currentThread().interrupt()
            resumed = false
        } finally {
            if (published) markResumed(pc, site)
            lock.unlock()
        }
        return resumed
    }

    /** 发布「已停住」并推进一代（调用方持有 [lock]）。 */
    private fun markPaused(reason: PauseReason, pc: Int, site: SourceSite?) {
        generation += 1
        snapshot = PauseState(paused = true, reason = reason, pc = pc, site = site, generation = generation)
        changed.signalAll()
    }

    /** 发布「没停」的收尾快照：pc/site 留着当现场线索，reason 清空（调用方持有 [lock]）。 */
    private fun markResumed(pc: Int, site: SourceSite?) {
        snapshot = PauseState(paused = false, reason = null, pc = pc, site = site, generation = generation)
        changed.signalAll()
    }

    /** 受理恢复（`resume` / `setBackgroundPaused(false)` 都走这里，幂等）。 */
    fun resume() {
        lock.lock()
        try {
            resumeRequested = true
            changed.signalAll()
        } finally {
            lock.unlock()
        }
    }

    /**
     * 阻塞到**真正 parked** 或超时；超时返回 null。
     *
     * `timeoutMs <= 0` 时只做一次快照读（用作「现在停着吗」的同步查询）。
     */
    fun awaitPaused(timeoutMs: Long): PauseState? {
        if (timeoutMs <= 0L) return snapshot.takeIf { it.paused }
        lock.lock()
        var result: PauseState? = null
        try {
            result = awaitPausedLocked(TimeUnit.MILLISECONDS.toNanos(timeoutMs))
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            result = snapshot.takeIf { it.paused }
        } finally {
            lock.unlock()
        }
        return result
    }

    /** [awaitPaused] 的真等待（调用方持有 [lock]；超时返回 null）。 */
    private fun awaitPausedLocked(nanos: Long): PauseState? {
        var remaining = nanos
        var current = snapshot
        while (!current.paused) {
            if (remaining <= 0L) return null
            remaining = changed.awaitNanos(remaining)
            current = snapshot
        }
        return current
    }

}
