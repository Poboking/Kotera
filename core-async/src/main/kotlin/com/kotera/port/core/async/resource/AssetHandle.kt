/** C 档：java.util.concurrent.atomic.AtomicInteger 与 AtomicReference（JVM 并发原语），commonMain 无等价，待并发端口化。 */
package com.kotera.port.core.async.resource

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * 资源句柄（ASYNC-PLAN §3.4）：一个 [AssetKey] 对应一个句柄，承载五态、引用计数、单飞等待点。
 *
 * ## 引用计数
 *
 * - [acquire]：计数 +1，返回自身（调用方持有一份引用，用完必须 [release]）。
 * - [release]：计数 -1（下限 0）；计数归零后句柄成为 trimTo 的可回收候选（不立即销毁，
 *   以便同键短时间内重复请求命中缓存）。
 *
 * ## 读取
 *
 * [peek] **仅在 [AssetState.READY] 时返回非 null**；QUEUED/LOADING/FAILED/CANCELLED 一律 null，
 * 调用方不得在未就绪时拿到半成品。
 *
 * ## 单飞
 *
 * [terminal] 是同键并发请求共享的 [CompletableDeferred]：首个请求发起装载，后续请求直接拿到
 * 同一个句柄并 await 同一个 deferred，解码只发生一次。READY 时 complete(true)，
 * FAILED/CANCELLED 时 complete(false)。
 *
 * 线程口径：状态/计数用原子量；[value] 由 VM 线程挂载命令写入、compute 线程只读引用，
 * 发布经 [terminal] 的 happens-before 保证可见性。
 */
class AssetHandle<T> internal constructor(
    val key: AssetKey,
    val generation: Long,
    @Volatile var priority: LoadPriority,
    /** 进入终态时记时刻用的单调毫秒读数（[AssetTable] 注入同一只时钟，测试可注入假时钟）。 */
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private val stateRef = AtomicReference(AssetState.QUEUED)
    private val refCount = AtomicInteger(0)

    @Volatile
    private var value: T? = null

    /** 失败/取消原因（诊断面；未终态为 null）。 */
    @Volatile
    var error: String? = null
        internal set

    /** 暂存令牌：解码完成后写入，提交/回滚时使用。 */
    @Volatile
    internal var stagingToken: String? = null

    /** 装载协程 Job：cancel(key) 时用于协作式取消。 */
    @Volatile
    internal var loaderJob: Job? = null

    /** 单飞等待点：true=READY；false=FAILED/CANCELLED。 */
    internal val terminal: CompletableDeferred<Boolean> = CompletableDeferred()

    /**
     * 进入 FAILED/CANCELLED 的时刻（提供方时钟毫秒；未终态为 0）。
     *
     * 供 [AssetTable.load] 的失败冷却判定：渲染侧每帧都会问一次「这张图好了没」，失败句柄若
     * 每帧被删掉重投，就是 60 fps 的解码/读盘重试风暴（资源缺失、解码器不支持时尤为明显）。
     * 写入顺序在 [markFailed]/[markCancelled] 里是「先时刻、后状态」，读侧看到终态即看得到时刻。
     */
    @Volatile
    internal var failedAtMs: Long = 0L

    val state: AssetState get() = stateRef.get()

    /** 当前引用计数（诊断/trim 判定用）。 */
    val count: Int get() = refCount.get()

    val isReady: Boolean get() = stateRef.get() == AssetState.READY

    /** 引用 +1；返回自身便于链式 `table.load(...).acquire()`（load 本身已 acquire 一次）。 */
    fun acquire(): AssetHandle<T> {
        refCount.incrementAndGet()
        return this
    }

    /** 引用 -1（下限 0）；返回归还后的计数。 */
    fun release(): Int = refCount.updateAndGet { (it - 1).coerceAtLeast(0) }

    /** 仅 READY 返回解码产物；其余状态返回 null。 */
    fun peek(): T? = if (stateRef.get() == AssetState.READY) value else null

    internal fun transition(expected: AssetState, to: AssetState): Boolean =
        stateRef.compareAndSet(expected, to)

    internal fun transitionAny(vararg expected: AssetState, to: AssetState): Boolean {
        val current = stateRef.get()
        if (current in expected) {
            return stateRef.compareAndSet(current, to)
        }
        return false
    }

    /**
     * LOADING/QUEUED → READY 的 CAS 终态迁移。
     *
     * 必须 CAS：mount 线程在离线程挂载成功后才调本方法，而 `cancel()` 可能在 mount 阻塞期间
     * 已把句柄摘表并置 CANCELLED。非 CAS 的 `set(READY)` 会让取消后的句柄仍落 READY，
     * 且句柄已不在表里 ⇒ 永不 evict/unmount，挂载位图成孤儿（F-L-01）。
     *
     * @return true=本次调用赢得 READY；false=终态已被 cancel/fail/重复 ready 抢占，
     *   调用方必须撤销刚做的挂载（unmount + discard），不得保留。
     */
    internal fun markReady(decoded: T): Boolean {
        if (!transitionAny(AssetState.LOADING, AssetState.QUEUED, to = AssetState.READY)) return false
        value = decoded
        error = null
        terminal.complete(true)
        return true
    }

    /** QUEUED/LOADING → FAILED 的 CAS；终态互斥，先到者胜。@return 是否本次赢得迁移。 */
    internal fun markFailed(reason: String): Boolean {
        if (!transitionAny(AssetState.QUEUED, AssetState.LOADING, to = AssetState.FAILED)) return false
        error = reason
        failedAtMs = clockMs().coerceAtLeast(1L)
        terminal.complete(false)
        return true
    }

    /** QUEUED/LOADING → CANCELLED 的 CAS；终态互斥，先到者胜。@return 是否本次赢得迁移。 */
    internal fun markCancelled(reason: String): Boolean {
        if (!transitionAny(AssetState.QUEUED, AssetState.LOADING, to = AssetState.CANCELLED)) return false
        error = reason
        failedAtMs = clockMs().coerceAtLeast(1L)
        terminal.complete(false)
        return true
    }

    /** trimTo 回收时清空产物引用（句柄对象本身从表中移除）。 */
    internal fun clearValue() {
        value = null
    }
}
