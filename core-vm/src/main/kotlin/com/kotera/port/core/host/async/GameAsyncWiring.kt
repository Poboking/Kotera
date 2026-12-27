package com.kotera.port.core.host.async

import com.kotera.port.core.host.RuntimeAux
import kotlin.concurrent.Volatile

/**
 * core-vm 异步运行时的**宿主装配门面**（ASYNC-A 第二期）：把「安装/卸下 dispatcher」与
 * 「会话代际递增」收敛成一个可公开调用的入口，供 app / 测试 / C 路照抄。
 *
 * ## 为什么是 object 单例 + aux 槽两层
 *
 * - 语句层 [com.kotera.port.core.sem.StatementExecutor] 的 CALLSHARP 异步分支**只**从
 *   `ctx.variables.aux` 的 [ASYNC_DISPATCHER_SLOT] 读 dispatcher（[asyncDispatcher]），
 *   不接受构造参数注入（铁律：不许把 dispatcher 传进语句层、不改解释器语义）。
 * - 本门面负责把宿主给的 [AsyncDispatcher] 写进**当前会话 VM 的 aux 槽**（[install]），
 *   语句层读取路径零改动；同时在 core-vm 侧维护一份会话代际计数器 [generation]。
 *
 * ## 代际口径（重要：core-vm 不认识 core-async）
 *
 * 依赖方向是 core-async -> core-vm，本文件**不能**引用 core-async 的 `EngineScope`。
 * 因此 [bumpGeneration] 只递增 core-vm 侧计数器并返回新值；宿主（app/C 路）必须把同一个
 * 返回值同步给 core-async 会话作用域（如 `engineScope.beginSession(gen)`），使 B 路
 * `CoreAsyncDispatcher.currentGeneration()`（委托 EngineScope）与本门面一致。
 * 语句层派发时取 aux 槽 dispatcher 的 [AsyncDispatcher.currentGeneration]；为保证它恒等于
 * 本门面代际，[install] 装入的是 [GenerationBoundDispatcher] 包装器——其 currentGeneration
 * 直接读本计数器，dispatch/pump 原样委托真实实现。
 *
 * ## 线程归属
 *
 * - [install] / [uninstall] 写 [RuntimeAux] 槽表，而 [RuntimeAux] 非线程安全（VM 单线程）：
 *   必须在**会话装配期（VM 启动前）**或 **VM 线程**调用；禁止在 VM 运行中从 UI 线程并发装拆。
 * - [bumpGeneration] / [currentGeneration] 走内置锁计数器，任意线程可读可递增；但语义上应在
 *   两次 CALLSHARP 之间的会话切换点（读档 / 切场景 / 换会话）调用，避免与在途异步调用竞争。
 *
 * ## 生命周期
 *
 * 新会话（新 ProcessRuntime / VariableStore / RuntimeAux）→ [install]；会话销毁 / 换会话 →
 * [uninstall]（摘门面引用与 aux 槽；`RuntimeAux.clear()` 整体回收也幂等）。
 * 读档 / 切场景但不重建 VM → [bumpGeneration]（旧代际在途结果由 core-async VmMailbox 丢弃）。
 */
object GameAsyncWiring {

    /** 最近一次绑定的会话 aux；单参 [install] 便捷重载用它定位槽表。 */
    @Volatile
    private var boundAux: RuntimeAux? = null

    /** core-vm 侧会话代际；[GenerationBoundDispatcher] 与 [currentGeneration] 共读它。 */
    private val generation = GenerationCounter()

    /**
     * 绑定当前会话 VM 的 aux（不装 dispatcher）。通常由 [install] 内部完成；宿主若想先用
     * 单参 [install]，可在 ProcessRuntime 装配后先调本方法。
     */
    fun bind(aux: RuntimeAux) {
        boundAux = aux
    }

    /**
     * 主装配入口：把 [dispatcher] 包成代际绑定包装器装进 [aux] 的异步槽，并绑定为当前会话。
     * 重复安装（同 aux）先摘旧槽再装新包装器，支持换会话 / 换实现（[RuntimeAux.slot] 同名同型
     * 不会覆盖已存在槽，故这里显式 remove 后再装）。
     * 必须在 VM 启动前或 VM 线程调用（见类 KDoc 线程口径）。
     */
    fun install(aux: RuntimeAux, dispatcher: AsyncDispatcher) {
        aux.slots.remove(ASYNC_DISPATCHER_SLOT)
        installAsyncDispatcher(aux, GenerationBoundDispatcher(dispatcher, generation))
        boundAux = aux
        generation.reset()
    }

    /**
     * 便捷重载：装到最近一次 [bind] / [install] 绑定的 aux。
     * 尚未绑定任何 aux 时抛 [IllegalStateException]（编程错误，不静默装到空处）。
     */
    fun install(dispatcher: AsyncDispatcher) {
        val aux = boundAux
            ?: error("GameAsyncWiring 尚未绑定 RuntimeAux：请先 install(aux, dispatcher) 或 bind(aux)")
        install(aux, dispatcher)
    }

    /**
     * 卸下当前会话的 dispatcher：从绑定 aux 摘除异步槽、清门面引用与代际。幂等。
     * aux 整体 [RuntimeAux.clear] 也会回收槽，二者不冲突。必须在 VM 线程或会话销毁期调用。
     */
    fun uninstall() {
        boundAux?.slots?.remove(ASYNC_DISPATCHER_SLOT)
        boundAux = null
        generation.reset()
    }

    /**
     * 会话代际递增（读档 / 切场景 / 换会话时由宿主调用），返回递增后的新代际。
     * 线程安全（[GenerationCounter] 内置锁）；宿主须把返回值同步给 core-async 会话作用域（见类 KDoc）。
     * [reason] 仅用于诊断日志，不参与逻辑。
     */
    fun bumpGeneration(reason: String): Long = generation.incrementAndGet()

    /** 当前 core-vm 侧会话代际（未安装时恒 0）。 */
    fun currentGeneration(): Long = generation.get()

    /**
     * 会话代际计数器：替代 `java.util.concurrent.atomic.AtomicLong`，自增/读/清零均加内置锁，
     * 保持「任意线程可读可递增」的原线程安全口径（代际只在会话切换点低频读写）。
     */
    private class GenerationCounter {
        private var value: Long = 0L

        @Synchronized
        fun incrementAndGet(): Long = ++value

        @Synchronized
        fun get(): Long = value

        @Synchronized
        fun reset() {
            value = 0L
        }
    }

    /**
     * 代际绑定包装器：dispatch/pump 委托真实实现，[currentGeneration] 恒读门面计数器，
     * 使语句层经 aux 槽读到的代际与 [bumpGeneration] 严格一致；不改变派发参数与泵语义。
     */
    private class GenerationBoundDispatcher(
        private val delegate: AsyncDispatcher,
        private val generation: GenerationCounter,
    ) : AsyncDispatcher {
        override fun dispatch(
            generation: Long,
            deadlineMs: Long,
            token: CancellationToken,
            sink: AsyncEventSink,
            block: suspend (AsyncCallContext) -> Unit,
        ): Boolean = delegate.dispatch(generation, deadlineMs, token, sink, block)

        override fun pump(budgetMs: Long): Int = delegate.pump(budgetMs)

        override fun currentGeneration(): Long = generation.get()
    }
}
