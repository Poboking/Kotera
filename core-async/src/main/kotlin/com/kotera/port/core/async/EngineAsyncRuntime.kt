package com.kotera.port.core.async

import com.kotera.port.core.host.async.SessionCancellationToken
import com.kotera.port.core.host.async.VmApplyContext

/**
 * 异步运行时门面：把时钟、调度、邮箱、定时器收在一个对象里，宿主只认识它。
 *
 * ## 一帧做什么（顺序是有讲究的）
 *
 * 1. 推进帧号（节流、心跳、`每 N 帧让一次`都读它）；
 * 2. 执行到期定时器（它们通常只是 `mailbox.post`，所以要在排空之前）；
 * 3. 按预算排空邮箱 —— **结果应用只发生在这一步**（ASYNC-PLAN I2）。
 *
 * ## 静默屏障
 *
 * `quiesce` = 置 [isAccepting]=false（**诊断/状态位，不拦截提交**）+ 丢弃本代定时器 +
 * `awaitIdle(grace)`（判据只看在飞任务，理由见 [quiesce] 的 KDoc：屏障期内没人能排空邮箱，
 * 把它当条件就是永久拒档）。「不再有新结果落地」实际由定时器丢弃、在飞任务归零与调用方在
 * 静默期停止提交共同保证；[isAccepting] 只供诊断读数（如 AsyncDiagnostics），不是强制提交闸。
 * 存档前必须先过这道闸，否则会存下"半条对话"。`resume` 在存档完成后重新放行。
 */
class EngineAsyncRuntime(
    val clock: EngineClock = SystemEngineClock(),
    val jobs: JobSystem = JobSystem(),
    val mailbox: VmMailbox = VmMailbox(),
    val timers: TimerQueue = TimerQueue(),
) : AutoCloseable {

    @Volatile
    private var accepting: Boolean = true

    fun openSession(generation: Long): EngineSession = EngineSession(generation, SessionCancellationToken())

    /** 帧泵唯一入口；返回本帧实际应用的命令数。 */
    fun pumpFrame(budgetMs: Long = FRAME_BUDGET_MS, ctx: VmApplyContext): Int {
        (clock as? SystemEngineClock)?.tick()
        timers.drainDue(clock.nowMs(), MAX_TIMERS_PER_FRAME)
        return mailbox.drain(budgetMs, ctx)
    }

    /**
     * 运行时是否处于可接受新任务的状态位（[quiesce] 置 false、[resume]/[close] 复位）。
     *
     * 这是**诊断/状态读数**：本类没有统一提交入口，[jobs]、[mailbox]、[timers] 均为公开口，
     * 该标志不拦截任何 submit/schedule；静默期「拒新」由 [quiesce] 的定时器丢弃 +
     * [JobSystem.awaitIdle] + 调用方停止提交共同保证。若要强制拒新，需在统一提交口加闸（待立项）。
     */
    val isAccepting: Boolean get() = accepting

    /**
     * 见 KDoc「静默屏障」；返回 false = 宽限期内仍有在飞任务，调用方必须放弃本次存档。
     *
     * ## 通过判据只有一条：没有在飞任务
     *
     * 旧写法是 `mailbox.isEmpty() && jobs.awaitIdle(grace)`，两个问题：
     * 1. `&&` 短路 —— 检查那一刻邮箱恰好还有一条命令，就直接判 false，宽限期一毫秒都不等；
     * 2. 更要命的是**邮箱在屏障期内根本不会被排空**：应用命令的泵（`pumpFrame`）与
     *    `AsyncWait` 都跑在 VM 线程，而 quiesce 的调用方就是 VM 线程。于是「邮箱非空」在
     *    屏障期内恒真 ⇒ 把邮箱空当条件，等于「只要有一次解码挂载命令在排队，存档就永远被拒」。
     *
     * 真正需要保证的是「不会再有新结果落地」：`accepting=false` 仅置诊断状态位（本类无统一提交口，
     * 不拦截 jobs/mailbox/timers 提交）+ 丢掉本代定时器 + 等在飞任务归零，并由调用方在静默期停止提交，
     * 此后不会再产生新命令。已排队的命令是**屏障前**的产物，它改的是挂载池 /
     * 渲染面，不进存档正文；让它在静默解除后的下一帧应用，与「存档前后各一帧」等价。
     * 能顺手泵的宿主（比如带 [drain] 的接线）在宽限期内把队列排空即可，判据不依赖它。
     *
     * @param drain 可选：宽限期内排空邮箱（宿主传入自己的泵；null = 不泵）。返回值不参与判据。
     */
    fun quiesce(
        generation: Long,
        graceMs: Long = QUIESCE_GRACE_MS,
        drain: (() -> Int)? = null,
    ): Boolean {
        accepting = false
        timers.cancelGeneration(generation)
        val deadline = clock.nowMs() + graceMs.coerceAtLeast(0L)
        while (true) {
            drain?.let { pump -> runCatching { pump() } }
            val remaining = (deadline - clock.nowMs()).coerceAtLeast(0L)
            if (jobs.awaitIdle(remaining)) return true
            if (clock.nowMs() >= deadline) return false
            try {
                Thread.sleep(QUIESCE_STEP_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
    }

    fun resume() {
        accepting = true
    }

    /** 诊断：给 Heartbeat / 崩溃报告用的一行读数。 */
    fun describe(): String =
        "mailbox=${mailbox.size()} active=${jobs.activeTasks()} timers=${timers.size()} " +
            "stale=${mailbox.droppedStale()} accepting=$accepting"

    override fun close() {
        accepting = false
        jobs.shutdown(QUIESCE_GRACE_MS)
    }

    companion object {
        /** 每帧最多 2 ms 处理结果：再多就会把渲染和输入挤掉。 */
        const val FRAME_BUDGET_MS: Long = 2L

        /** 一帧最多执行 16 个定时器（防一次性风暴）。 */
        const val MAX_TIMERS_PER_FRAME: Int = 16

        /** 关会话 / 存档前的宽限期。 */
        const val QUIESCE_GRACE_MS: Long = 200L

        /** [quiesce] 轮询步长：只为让「任务收尾 → 最后一条命令投递」的窗口闭合，不做忙等。 */
        private const val QUIESCE_STEP_MS: Long = 2L
    }
}

/**
 * 一局一个的异步会话。
 *
 * `close()` 只做一件事：取消令牌 —— 之后所有等待点、所有在飞协程都会在下一次检查点退出。
 * 真正的 join 由 [EngineAsyncRuntime.quiesce] 或 [EngineAsyncRuntime.close] 负责。
 */
class EngineSession(
    val generation: Long,
    val token: SessionCancellationToken,
) {
    @Volatile
    private var closed: Boolean = false

    val isClosed: Boolean get() = closed

    fun close(reason: String = "会话关闭") {
        if (closed) return
        closed = true
        token.cancel(reason)
    }
}
