/** C 档：java.util.concurrent.CountDownLatch 与 TimeUnit（JVM 并发原语），commonMain 无等价，待并发端口化。 */
package com.kotera.port.core.async

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 会话级协程作用域（ASYNC-PLAN §3.2 / §4.3 `EngineScope`）。
 *
 * ## 结构
 *
 * - 根是 [SupervisorJob]：单个子协程失败不拖垮整局（AI 流式、资源解码、遥测互不连坐）。
 * - 派发器由外部注入（生产用 [JobSystemCoroutineDispatcher] 桥到唯一线程创建点 [JobSystem]）；
 *   本类**不**自己 `new Thread`、**不**用 `Executors`、**不**用 `GlobalScope`。
 * - 不做"对象销毁自动取消"：会话切换/关会话一律显式 [beginSession] / [cancelGracefully]，
 *   并带 generation 闸门（铁律 3：跨代结果丢弃）。
 *
 * ## grace 取消序列（先礼后兵，按「池归谁」分两档）
 *
 * 1. `root.cancel(reason)`：协作式取消全部子协程（挂起点立刻收到 CancellationException）；
 * 2. 给 [graceMs] 宽限：用 `invokeOnCompletion` + `CountDownLatch` 等根 job 完成（不新建线程，
 *    等待线程只是 park）；若注入了 [JobSystem]，同时等它的在飞任务归零；
 * 3. 宽限后仍未收口（典型：任务阻塞在不响应中断的 IO）：
 *    - **会话切换**（`force = false`）→ 只打断本代协程恢复点
 *      （[JobSystem.interruptGeneration]，不碰存档 IO / 编译），再给一段
 *      [INTERRUPT_GRACE_MS]；**不动线程池**，返回 false 只表示「有残留任务要自己跑到超时」；
 *    - **终态收口**（`force = true`，进程退出）→ [JobSystem.shutdownNow] 强杀整池。
 *
 * 协程取消是协作式的：本类无法强杀一个无视取消的阻塞协程，线程生命周期最终归 [JobSystem]
 * （全引擎唯一线程创建点）。`cancelGracefully` 在会话切换档成功后 [JobSystem] 池仍可复用，
 * 因此本作用域可经 [beginSession] 复用于下一次会话。**池只允许被终态档杀掉**：把它在换会话
 * 时强杀，`JobSystem.closed` 是不可逆的，整局剩余时间所有异步提交都会失败（2026-12-06 自审
 * 修：GameHost 换会话路径 ignore 返回值继续复用 scope，一次换会话就把异步层永久打死）。
 *
 * ## 时钟
 *
 * [clock] 可注入 [VirtualClock] 做确定性测试；它用于截止时刻/代际诊断。grace 等待本身是
 * 有界 park（协作式取消通常立即返回，graceMs 只是上限而非真实睡眠），不依赖虚拟时钟推进。
 *
 * 线程口径：[launch] 可从任意线程调用（内部 `scope.launch` 线程安全）；[cancelGracefully]
 * 设计为会话/VM 线程调用，阻塞至收口或超时；[beginSession] 与 [cancelGracefully] 互斥。
 */
class EngineScope(
    val clock: EngineClock = SystemEngineClock(),
    private val dispatcher: CoroutineDispatcher,
    private val jobs: JobSystem? = null,
    private val graceMs: Long = DEFAULT_GRACE_MS,
) : AutoCloseable {

    private val stateLock = Any()

    @Volatile
    private var generation: Long = 0L

    @Volatile
    private var root: Job = SupervisorJob()

    @Volatile
    private var scope: CoroutineScope = CoroutineScope(root + dispatcher)

    @Volatile
    private var closed: Boolean = false

    /** 当前会话代际（beginSession 后更新）。 */
    val currentGeneration: Long get() = generation

    /** 注入的时钟当前毫秒（截止/诊断统一读它，禁止直接读墙钟）。 */
    fun nowMs(): Long = clock.nowMs()

    /**
     * 截止时刻：相对 [clock] 的绝对毫秒；[timeoutMs] 为负按 0 处理。
     *
     * **只给引擎内部定时器用**（与 [clock] 同轴，单调、开机基准）。`AsyncCallContext.deadlineMs`
     * 是**墙钟**基准的另一条轴（`System.currentTimeMillis()`，由 core-vm `AsyncWait` 写），
     * 两者不可互相比较 —— 也不要拿本方法的值去填那个字段。
     */
    fun deadlineMs(timeoutMs: Long): Long = clock.nowMs() + timeoutMs.coerceAtLeast(0L)

    fun isCurrentGeneration(generation: Long): Boolean =
        !closed && generation == this.generation

    /**
     * 开启新会话：取消旧根 job（若有）并重建 [SupervisorJob] 与作用域，绑定新代际。
     *
     * 用于 `cancelGracefully` 成功后复用同一 EngineScope 进入下一局；已 [close] 后调用抛
     * [IllegalStateException]（close 是终态，复用请新建实例）。
     *
     * 注入的 [JobSystem] 已被 [cancelGracefully] 超时强杀（[JobSystem.shutdownNow]）时同样抛：
     * 池已关闭、无法再派发，若允许继续 beginSession，宿主会在之后每笔异步调用上静默降级
     * （每次 dispatch 都抛/拒绝），且现场没有任何「异步已死」的可见痕迹。fail-closed 让
     * 宿主按「运行时不可用」处理，比静默降级可查。
     */
    fun beginSession(generation: Long): Long = synchronized(stateLock) {
        check(!closed) { "EngineScope 已 close，不能再 beginSession" }
        check(jobs == null || !jobs.isClosed) {
            "JobSystem 已被强制收口（cancelGracefully 超时），EngineScope 不能复用：请新建运行时"
        }
        root.cancel(CancellationException("beginSession($generation)"))
        root = SupervisorJob()
        scope = CoroutineScope(root + dispatcher)
        this.generation = generation
        generation
    }

    /**
     * 提交一个会话协程。
     *
     * @param generation 代际；缺省用当前会话代际。显式传旧代际、作用域已关闭、或派发器
     *                   已不可用（[JobSystem] 关停）时返回 `null`（不派发，调用方据此
     *                   降级同步/丢弃）。**本函数不抛**：`null` 是「没派发」的唯一表示，
     *                   派发失败绝不能变成调用方（UI 取图、语句层）的异常。
     * @return 协程 [Job]；`null` = 未派发。
     */
    fun launch(
        generation: Long = this.generation,
        block: suspend CoroutineScope.() -> Unit,
    ): Job? {
        if (closed || generation != this.generation) return null
        // 线程创建点已关停（换会话强杀过 / 进程收口）时直接不派发：submit 会抛
        // IllegalStateException，而它的契约是「返回 null」而不是「抛给调用方」。
        if (jobs?.isClosed == true) return null
        val gen = generation
        // LAZY + 手动 start：dispatch 抛错时协程还没被挂到 root 上跑，能就地 cancel 掉，
        // 不会在 root.children 里留一个永不完成的活动子协程（那会让每次 cancelGracefully
        // 都白等满宽限期）。
        val job = scope.launch(SessionGeneration(gen), start = CoroutineStart.LAZY) {
            // 恢复点复核：会话切换后旧协程即使没被及时取消，也不再执行方法体。
            if (gen != this@EngineScope.generation) return@launch
            block()
        }
        return try {
            job.start()
            job
        } catch (_: Throwable) {
            // 派发器在 start 里抛（池已关 / 拒绝执行）：按「未派发」收口。
            job.cancel(CancellationException("EngineScope.launch: 派发器不可用"))
            null
        }
    }

    /**
     * 收口当前会话。两种模式，区别是**池归谁管**：
     *
     * - `force = false`（缺省，会话切换）：cancel 根 job → 等 [graceMs]；收不口时只
     *   **打断这一代的协程恢复点**（[JobSystem.interruptGeneration]，不碰存档 IO / 编译）
     *   再给 [INTERRUPT_GRACE_MS]。**绝不动线程池** —— 本作用域是可复用的（[beginSession]），
     *   而池归宿主的 [EngineAsyncRuntime] 所有，一次换会话把它强杀等于把整局剩余时间的
     *   异步能力永久打死（`JobSystem.closed` 是终态，后续 submit 全抛）。
     * - `force = true`（终态，进程退出 / 关会话后不再复用）：宽限后仍未收口就
     *   [JobSystem.shutdownNow] 强杀（唯一允许杀池的路径），返回 false。
     *
     * @return true = 根 job 已完成且（若注入 JobSystem）在飞任务归零；false = 宽限（含中断
     *         追加的宽限）后仍有不响应取消的任务。`force = false` 时返回 false **不代表**
     *         池已关：残留任务会自己跑到超时，调用方可继续装配下一会话。
     */
    fun cancelGracefully(
        reason: String = "会话关闭",
        graceMs: Long = this.graceMs,
        force: Boolean = false,
    ): Boolean {
        val target = synchronized(stateLock) {
            if (closed) return true
            root.cancel(CancellationException(reason))
            // 记下本次要收口的代际：中断只打这一代，不误伤下一次会话已提交的任务。
            generation to root
        }
        return if (force) cancelForTermination(target, graceMs) else cancelForSessionSwitch(target, graceMs)
    }

    /** 会话档：cancel → 宽限 → 只打断本代协程恢复点 → 追加宽限；**不动线程池**。 */
    private fun cancelForSessionSwitch(target: Pair<Long, Job>, graceMs: Long): Boolean {
        val (generation, job) = target
        val deadlineNanos = System.nanoTime() + graceMs.coerceAtLeast(0L) * NANOS_PER_MS
        if (awaitCompletion(job, deadlineNanos) && jobsSettled(deadlineNanos)) return true
        // 阻塞在 socket / Future.get 里的恢复点不打断就永远收不了口，会把 compute 车道占到自己
        // 超时为止；但绝不碰存档 IO / 编译（它们没登记为可中断）。
        jobs?.interruptGeneration(generation)
        val tailNanos = System.nanoTime() + INTERRUPT_GRACE_MS * NANOS_PER_MS
        return awaitCompletion(job, tailNanos) && jobsSettled(tailNanos)
    }

    /** 终态档：宽限后仍收不口就 `shutdownNow` 强杀整池（唯一允许杀池的路径）。 */
    private fun cancelForTermination(target: Pair<Long, Job>, graceMs: Long): Boolean {
        val deadlineNanos = System.nanoTime() + graceMs.coerceAtLeast(0L) * NANOS_PER_MS
        if (awaitCompletion(target.second, deadlineNanos) && jobsSettled(deadlineNanos)) return true
        jobs?.shutdownNow()
        return false
    }

    private fun jobsSettled(deadlineNanos: Long): Boolean =
        jobs == null || jobs.awaitIdle(remainingMs(deadlineNanos))

    /**
     * 打断**当前代际**正在跑的协程恢复点（发线程中断，不关池、不等收口），返回打断数。
     *
     * 用于「立刻换代、但不走 grace 收口」的路径 —— [beginSession] 的调用方（切场景 / 读档）：
     * 旧代协程若正阻塞在 socket / `Future.get`，只 cancel 根 job 是协作式的，工作线程要占到
     * 传输层超时为止，新代的解码/取图全排在它后面。此处与 [cancelGracefully] 会话档共用
     * [JobSystem.interruptGeneration] 的同一本账（只碰登记过的协程块，不碰存档 IO / 编译）。
     */
    fun interruptCurrentGeneration(): Int = jobs?.interruptGeneration(generation) ?: 0

    /**
     * 是否空闲：根 job 无活跃子协程，且注入的 [JobSystem] 无在飞任务。
     * 注意：根 job 已取消但子协程尚未走完取消流程时，这里仍可能短暂为 false。
     */
    val isIdle: Boolean
        get() {
            val rootBusy = root.children.any { it.isActive }
            val jobsBusy = jobs?.activeTasks()?.let { it > 0 } ?: false
            return !rootBusy && !jobsBusy
        }

    /**
     * 终态关闭：取消根 job 但**不**阻塞等待（线程池生命周期归 [JobSystem]，由
     * [EngineAsyncRuntime.close] / 宿主负责 shutdown）。需要优雅等待请用 [cancelGracefully]。
     */
    override fun close() {
        synchronized(stateLock) {
            if (closed) return
            closed = true
            root.cancel(CancellationException("EngineScope.close"))
        }
    }

    private fun awaitCompletion(job: Job, deadlineNanos: Long): Boolean {
        if (job.isCompleted) return true
        val latch = CountDownLatch(1)
        val handle = job.invokeOnCompletion { latch.countDown() }
        try {
            val remainingMs = TimeUnit.NANOSECONDS.toMillis(
                (deadlineNanos - System.nanoTime()).coerceAtLeast(0L),
            )
            val signalled = latch.await(remainingMs, TimeUnit.MILLISECONDS)
            return signalled && job.isCompleted
        } finally {
            handle.dispose()
        }
    }

    private fun remainingMs(deadlineNanos: Long): Long =
        TimeUnit.NANOSECONDS.toMillis((deadlineNanos - System.nanoTime()).coerceAtLeast(0L))

    companion object {
        const val DEFAULT_GRACE_MS: Long = 200L

        /** 会话切换时，打断本代协程恢复点之后追加的收口宽限（中断是异步的）。 */
        const val INTERRUPT_GRACE_MS: Long = 200L

        private const val NANOS_PER_MS: Long = 1_000_000L

        /** 生产装配：用 [JobSystem] 适配出协程派发器，EngineScope 不直接碰线程。 */
        fun overJobSystem(
            jobs: JobSystem,
            clock: EngineClock = SystemEngineClock(),
            priority: JobPriority = JobPriority.NORMAL,
            graceMs: Long = DEFAULT_GRACE_MS,
        ): EngineScope = EngineScope(
            clock = clock,
            dispatcher = JobSystemCoroutineDispatcher(jobs, priority),
            jobs = jobs,
            graceMs = graceMs,
        )
    }
}
