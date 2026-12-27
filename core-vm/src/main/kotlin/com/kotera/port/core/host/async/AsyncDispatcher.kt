package com.kotera.port.core.host.async

/**
 * 异步运行时端口（ASYNC-A 第一期）：core-vm 等待点只认这个接口，**不认识** core-async。
 *
 * ## 三件事（签名冻结，core-async 侧 B 路照此实现，勿中途改名）
 *
 * 1. **派发** [dispatch]：把 `block`（[AsyncNativeMethod.run] 的适配）丢到工作线程执行；
 *    实现方负责构造 [AsyncCallContext]（token / stream / deadline / diagnostics），
 *    并把工作线程上的发生的事映射成 [AsyncEvent] 经 [sink] 回投：
 *    - `ctx.stream.emit(chunk)` → [AsyncEvent.Chunk]（保序、可合并但不得乱序）；
 *    - `block` 正常返回 → [AsyncEvent.Done]；
 *    - `block` 抛 [AsyncCancelledException] → [AsyncEvent.Fail]（cancelled=true）；
 *    - 其它异常 → [AsyncEvent.Fail]（cancelled=false，reason/diagnostic 不含凭据）。
 *    返回 `true` = 已受理（事件随后经 sink 回调）；`false` = 无运行时 / 已关闭 / 背压拒绝，
 *    等待点据此**降级为 VM 线程同步执行**（行为等价于今日 BlockingNativeMethod）。
 * 2. **泵** [pump]：VM 线程在等待循环每轮开头调用，排空结果邮箱（core-async 的 VmMailbox），
 *    预算 [budgetMs] 毫秒、单次最多 64 条（MAX_PER_DRAIN），返回实际应用条数。
 *    应用只允许发生在 VM 线程（等待点本身就在 VM 线程），顺序 = 入队顺序。
 * 3. **代际** [currentGeneration]：当前会话代际；会话关闭 / 读档 / 切场景后由宿主递增，
 *    旧代际结果由实现侧邮箱丢弃，等待点派发时把当前代际传给 [dispatch]。
 *
 * ## 线程与依赖方向
 *
 * - 实现方（core-async）依赖 core-vm（`api(project(":core-vm"))`）；core-vm 永不反向引用
 *   core-async 的任何类型（源码闸硬要求）。
 * - [dispatch] 可在 VM 线程调用（只做入队/提交，**不得阻塞**）；[pump] 只在 VM 线程调用；
 *   [currentGeneration] 任意线程可读（实现方用 @Volatile/Atomic）。
 * - 工作线程**绝不**碰 VariableStore / 控制台 / 事件派发；结果只能封装成 VmCommand 投进
 *   VmCommandSink，由 [pump] 在 VM 线程应用（架构铁律 1）。
 *
 * ## deadlineMs 口径
 *
 * core-vm 等待点按 `System.currentTimeMillis()` 墙钟算出的**绝对截止毫秒**传入；
 * 等待点自身也用同一墙钟做超时判定并取消 [token]。core-async 实现若以 EngineClock 为基准，
 * 可在 dispatch 内换算，但其工作线程取消必须响应传入的 [token]（协作式取消）。
 */
interface AsyncDispatcher {

    /**
     * 派发一次异步调用。
     *
     * @param generation 派发时的会话代际（旧代际结果由实现侧丢弃）
     * @param deadlineMs 绝对截止墙钟毫秒（见类 KDoc）；`Long.MAX_VALUE` = 不限
     * @param token 等待点持有的取消令牌（超时 / 玩家取消 / 会话关闭都 cancel 它）；
     *   实现方必须把同一个实例放进 [AsyncCallContext.token]
     * @param sink 事件回投口（实现方在工作线程调用，必须非阻塞）
     * @param block 方法体适配：`suspend (AsyncCallContext) -> Unit`，在工作线程协程内执行
     * @return true=已受理；false=未受理（等待点降级同步）
     */
    fun dispatch(
        generation: Long,
        deadlineMs: Long,
        token: CancellationToken,
        sink: AsyncEventSink,
        block: suspend (AsyncCallContext) -> Unit,
    ): Boolean

    /**
     * VM 线程每轮调用：排空邮箱 / 应用待处理 VmCommand。
     *
     * @param budgetMs 本轮泵预算（毫秒），等待点固定传 2ms
     * @return 实际应用的命令条数（实现方必须 ≤ 64）
     */
    fun pump(budgetMs: Long): Int

    /** 当前会话代际（关闭 / 读档 / 切场景后递增）。 */
    fun currentGeneration(): Long
}

/**
 * 缺省异步运行时：表示「没有异步运行时」。
 *
 * [dispatch] 恒返回 false ⇒ 等待点降级为 VM 线程同步执行（经 stdlib 协程驱动跑 suspend 块，
 * 方法体不得真挂起）；[pump] 恒 0；代际恒 0。headless / 单测 / 未接 core-async 的装配用它。
 */
object NoopAsyncDispatcher : AsyncDispatcher {
    override fun dispatch(
        generation: Long,
        deadlineMs: Long,
        token: CancellationToken,
        sink: AsyncEventSink,
        block: suspend (AsyncCallContext) -> Unit,
    ): Boolean = false

    override fun pump(budgetMs: Long): Int = 0

    override fun currentGeneration(): Long = 0L
}
