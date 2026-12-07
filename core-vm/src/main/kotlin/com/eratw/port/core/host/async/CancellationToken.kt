package com.eratw.port.core.host.async

/**
 * 取消令牌：引擎内部**唯一**的取消面。
 *
 * ## 为什么不是 `Job`
 *
 * `core-vm` 不许依赖 `kotlinx.coroutines`（ASYNC-PLAN I4，与 AGENTS「core main 纯 JVM」同源）。
 * 协程侧由 `core-async` 适配（`Job.invokeOnCompletion { token.cancel(...) }`），端口只留
 * 「一个布尔 + 一个动作」，实现可换（协程、裸线程、装置里的假令牌）。
 *
 * ## 线程口径
 *
 * `cancel` 可来自任意线程（关会话、存档屏障、超时线程、UI 取消按钮）；`isCancelled` 必须
 * 立刻可见 —— 单字段 `@Volatile`，等待点每 4~16 ms 读一次，不引入重锁。
 */
interface CancellationToken {

    val isCancelled: Boolean

    /** 取消原因（诊断面；未取消为 null）。 */
    val reason: String?

    fun cancel(reason: String)

    /** 等待点每轮开头调用；已取消即抛 [AsyncCancelledException]，由等待点统一收口。 */
    fun throwIfCancelled()
}

/**
 * 令牌的可选能力：取消时**同步**通知监听者（协程适配用；端口最小面仍只有
 * `isCancelled` / `cancel` / `throwIfCancelled`）。
 *
 * 为什么要有它：协程侧的 `token → Job` 反向同步如果只能**轮询** `isCancelled`，就必须
 * 常驻一个线程整段等待期地跑（唯一线程创建点 `JobSystem` 的 low 池只有 1 条线程，
 * 一次 AI 等待就会把预取/缩略图整条车道占死）。令牌能在 `cancel()` 当场回调，
 * 反向同步就是一次函数调用，零线程、零轮询、取消延迟 = 0。
 *
 * 契约：
 * - `onCancel` 可在任意线程调用；注册时若已取消，**立即**在当前线程回调一次；
 * - 监听器必须**幂等**（注册与 `cancel` 并发的窗口里最多被调两次，实现方尽力压到一次）；
 * - 监听器抛错不得反向影响 `cancel()`（实现方兜住），取消语义优先；
 * - 返回的句柄 `close()` 幂等，**只注销监听、不取消令牌**。持有方（协程桥）必须在协程结束时
 *   注销：否则长会话的令牌上会按调用次数累积闭包（每个闭包还钉着一个已完成的 `Job`）。
 */
interface CancelNotifier {

    fun onCancel(listener: () -> Unit): AutoCloseable
}

/** 永不取消：headless、单测、非会话期（没有会话就没有可取消的东西）。 */
object NeverCancelled : CancellationToken {
    override val isCancelled: Boolean get() = false
    override val reason: String? get() = null
    override fun cancel(reason: String) = Unit
    override fun throwIfCancelled() = Unit
}

/**
 * 一局一个的会话令牌。
 *
 * 只在第一次 `cancel` 时记录原因（后续取消不改写，保证诊断稳定）；重复取消无副作用。
 * 「第一次」用 `synchronized` 判，不用 `if (cancelled)` 双检：并发取消时后者会把前者的
 * 诊断原因覆盖掉（`@Volatile` 只保证可见性，不保证「先到者胜」）。
 *
 * 实现 [CancelNotifier]：生产上唯一的令牌就是它，推送让异步调用**不必**再被一个睡眠线程盯着。
 */
class SessionCancellationToken : CancellationToken, CancelNotifier {

    @Volatile
    private var cancelled: Boolean = false

    @Volatile
    private var cancelReason: String? = null

    /** 取消监听者；`CopyOnWriteArrayList` 让 `cancel` 迭代不加锁、注册不阻塞取消。 */
    private val cancelListeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

    override val isCancelled: Boolean get() = cancelled

    override val reason: String? get() = cancelReason

    override fun cancel(reason: String) {
        val first = synchronized(this) {
            if (cancelled) {
                false
            } else {
                cancelReason = reason
                cancelled = true
                true
            }
        }
        if (!first) return
        // 先置位再回调：监听者看到的 isCancelled 必须已是 true。
        // 回调即消费（snapshot + clear）：句柄的 close() 幂等，之后注销是空操作。
        val snapshot = cancelListeners.toList()
        cancelListeners.clear()
        for (listener in snapshot) {
            runCatching { listener() }
        }
    }

    override fun onCancel(listener: () -> Unit): AutoCloseable {
        cancelListeners += listener
        // 注册与取消并发：本线程补一次。用 `remove` 当闸门 —— 若 `cancel` 已经消费掉这一枚
        // （snapshot 里已含它），remove 返回 false，绝不重复回调。
        if (cancelled && cancelListeners.remove(listener)) {
            runCatching { listener() }
        }
        return AutoCloseable { cancelListeners.remove(listener) }
    }

    override fun throwIfCancelled() {
        if (cancelled) throw AsyncCancelledException(cancelReason ?: "会话已关闭")
    }
}

/** 取消不是错误：等待点用它区分「被撤销」与「真失败」，前者不写诊断行、不重试。 */
class AsyncCancelledException(val reason: String) : RuntimeException("异步调用已取消：$reason")
