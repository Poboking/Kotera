package com.kotera.port.core.debug

import com.kotera.port.spi.LockInterruptedException
import com.kotera.port.spi.LockPort
import com.kotera.port.spi.jvm.JvmLockPort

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
 * ## 恢复代数（resumeEpoch）与「请求 → 落停」的竞态
 *
 * 旧实现只在 [park] 入口清一个 `resumeRequested` 布尔位，于是一条**已被 [takePending]
 * 取走、还没走到 [park]** 的暂停请求会撞上「宿主在这两条指令之间 resume」的窗口：
 * resume 发生时 park 还没进锁，恢复位无人消费 ⇒ VM 到边界仍会落停，停在一条永远不会
 * 再来的 resume 上（DEBUG-API v1 P0-A）。
 *
 * 现在改成**单调递增的恢复代数** [resumeEpoch]：[request] 记下登记时的代数，[park] 拿到
 * 期望代数后先比一次 —— 代数已前进（宿主恢复过了）就按「已恢复」直接返回，不落停、
 * 不推代、不写快照。这同时覆盖「请求被取走后 resume」与「探针执行期间 resume」两条窗口。
 *
 * ## 与 250 ms 轮询的区别
 *
 * `awaitPaused` 等的是**条件变量**（`Condition.awaitNanos`），park 的那一刻 `signalAll`
 * 立即唤醒；没有轮询、没有固定的最坏延迟。超时返回 null（调用方自己决定重试）。
 */
internal class DebugPauseController(
    /** 暂停状态机锁端口（KMP-IOS-3 §7.1）；默认 JVM 实现，生产装配由 ProcessRuntime 注入。 */
    private val lock: LockPort = JvmLockPort(),
) {

    /**
     * 一次「下个语句边界停住」的待办请求（不可变）：[reason] 是停住原因，[epoch] 是登记
     * 那一刻的 [resumeEpoch] —— 到 [park] 时若代数已前进，说明宿主已恢复，请求作废。
     */
    internal class PendingPause(val reason: PauseReason, val epoch: Long)

    /** 状态变化（park / resume）的广播条件：`awaitPaused` 等它，`park` 也等它。 */
    private val changed = lock.newCondition()

    /** 恢复代数：每次 [resume] +1；[park] 用它识别「请求/断点登记后已被恢复」的过期落停。 */
    @Volatile
    private var resumeEpoch: Long = 0L

    /**
     * 解冻代数：每次 [release] +1；只用来唤醒**已经落停**的 [park]。
     *
     * 与 [resumeEpoch] 分开是刻意的：生命周期解冻（`setBackgroundPaused(false)`）只放行
     * 当前停住的那一次，**不撤销**尚未消费的调试请求；显式 [resume] 才清请求并让后续
     * 标记为过期的落停作废。
     */
    @Volatile
    private var releaseEpoch: Long = 0L

    /** 真正 parked 的代数：每次 park +1（1 起），宿主用它丢过期事件。 */
    private var generation = 0L

    @Volatile
    private var snapshot: PauseState = PauseState.IDLE

    /**
     * 宿主请求的「下一个语句边界停住」原因；null = 没有待办请求。
     *
     * 与状态机其余字段同由 [lock] 保护（KMP-IOS-3 §7.1）：调试请求是低频槽，[park] 在条件
     * 等待期间会释放锁，宿主 [request] 不会被阻塞；底层 ReentrantLock 可重入，即使持锁的
     * [stillWanted] 回调重入 [request] / [takePending] 也不会自死。
     */
    private var pending: PendingPause? = null

    fun pauseState(): PauseState = snapshot

    val isPaused: Boolean get() = snapshot.paused

    /** 当前恢复代数（语句前闸在跑探针之前取一次，作为断点 park 的期望代数）。 */
    fun currentEpoch(): Long = resumeEpoch

    /**
     * 登记一次「下个语句边界停住」的请求（reason = null 撤销）。
     *
     * 与 `setBackgroundPaused(true)` 的区别：那条是**冻结/解冻**的持久位（切后台用），
     * 本条是**一次性**的停住请求（调试器暂停键 / 单步），被 park 消费一次即失效。
     */
    fun request(reason: PauseReason?) {
        lock.withLock { pending = reason?.let { PendingPause(it, resumeEpoch) } }
    }

    fun hasPending(): Boolean = lock.withLock { pending != null }

    /** VM 线程消费一次待办请求（取走即清）；返回值带登记时的恢复代数。 */
    fun takePending(): PendingPause? = lock.withLock {
        val current = pending
        pending = null
        current
    }

    /**
     * VM 线程：在语句边界停住，直到 [resume]（或中断）。
     *
     * [expectedEpoch] 非 null 时先比一次恢复代数：若不等于当前 [resumeEpoch]，说明宿主在
     * 「请求/断点登记」与「走到这里」之间已经恢复过 —— 直接按正常恢复返回，不落停、不推代、
     * 不写快照（这就是 P0-A 竞态的关闭点）。
     *
     * [stillWanted] 是**落停前置条件**，在持锁后、发布 `paused` 前求值一次：冻结位那条路
     * （`parkAtStatementBoundary`）用它把「宿主刚好在这两条指令之间解冻」的窗口关掉 ——
     * 否则会 park 在一条永远不会再来的 resume 上（宿主已经 resume 过了）。返回 false
     * （宿主已撤销）就当作一次正常恢复，不落停、不推代。**必须是最后一个参数**，让既有
     * 尾部 lambda 调用 `park(reason, pc, site) { flag }` 继续编译。
     *
     * @return true = 正常恢复（含被 [expectedEpoch] 判过期、被 [stillWanted] 撤销）；
     *         false = 等待期间线程被中断（调用方按「宿主正在关闭」处理）
     */
    fun park(
        reason: PauseReason,
        pc: Int,
        site: SourceSite?,
        expectedEpoch: Long? = null,
        stillWanted: (() -> Boolean)? = null,
    ): Boolean {
        lock.lock()
        var resumed = true
        var published = false
        try {
            // 过期落停：登记之后宿主已恢复（代数前进）⇒ 不落停、不推代、不写快照。
            if (expectedEpoch != null && expectedEpoch != resumeEpoch) return true
            if (stillWanted == null || stillWanted()) {
                val parkEpoch = resumeEpoch
                val parkRelease = releaseEpoch
                publishSnapshot(paused = true, reason = reason, pc = pc, site = site)
                published = true
                while (resumeEpoch == parkEpoch && releaseEpoch == parkRelease &&
                    !Thread.currentThread().isInterrupted
                ) {
                    changed.await()
                }
                resumed = !Thread.currentThread().isInterrupted
            }
        } catch (_: LockInterruptedException) {
            // 恢复中断位再返回：VM 侧看到它就走「宿主正在关闭」那条出口。
            Thread.currentThread().interrupt()
            resumed = false
        } finally {
            if (published) publishSnapshot(paused = false, reason = null, pc = pc, site = site)
            lock.unlock()
        }
        return resumed
    }

    /**
     * 发布暂停态快照并广播（调用方持有 [lock]）。[paused] = true 时推进一代（落停）；
     * false 是收尾快照：pc/site 留作现场线索、reason 清空，代数不变。
     */
    private fun publishSnapshot(paused: Boolean, reason: PauseReason?, pc: Int, site: SourceSite?) {
        if (paused) generation += 1
        snapshot = PauseState(paused = paused, reason = reason, pc = pc, site = site, generation = generation)
        changed.signalAll()
    }

    /**
     * 生命周期解冻（`setBackgroundPaused(false)` 走这里）：**只唤醒已落停的 [park]**，
     * 不撤销尚未消费的待办请求，也不推进恢复代数。
     *
     * 为什么与 [resume] 分开：会话暂停（切后台）解除时，宿主刚登记的调试暂停/单步不该被
     * 顺手撤销 —— 解冻只针对「已经停住的那一次」。真正取消请求要显式调 [resume]。
     */
    fun release() {
        lock.lock()
        try {
            releaseEpoch += 1
            changed.signalAll()
        } finally {
            lock.unlock()
        }
    }

    /**
     * 受理恢复（显式 `resume` 走这里，幂等）。
     *
     * 推进 [resumeEpoch] 并清掉尚未消费的待办请求：这样既唤醒正在 [park] 的等待，也让
     * 「请求已登记但还没走到 park」的那一代请求在到达边界时判为过期（见 [park]）。
     */
    fun resume() {
        lock.lock()
        try {
            resumeEpoch += 1
            pending = null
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
            // 限时等待：循环条件同时兜住「超时剩余 ≤ 0」与「已停住」，退出后按快照取值。
            var remaining = timeoutMs * NANOS_PER_MILLIS
            var current = snapshot
            while (!current.paused && remaining > 0L) {
                remaining = changed.awaitNanos(remaining)
                current = snapshot
            }
            result = current.takeIf { it.paused }
        } catch (_: LockInterruptedException) {
            Thread.currentThread().interrupt()
            result = snapshot.takeIf { it.paused }
        } finally {
            lock.unlock()
        }
        return result
    }

    private companion object {
        /** 毫秒到纳秒的换算常量（common 无 TimeUnit，提为命名常量避免魔法数）。 */
        const val NANOS_PER_MILLIS = 1_000_000L
    }

}
