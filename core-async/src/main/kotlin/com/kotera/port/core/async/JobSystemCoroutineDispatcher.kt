package com.kotera.port.core.async

import kotlinx.coroutines.CoroutineDispatcher
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * 会话代际的协程上下文元素：由 [EngineScope.launch] 挂到每个协程上，
 * [JobSystemCoroutineDispatcher.dispatch] 据此把恢复点登记进对应代际的可中断账本。
 *
 * 为什么不靠派发器上的可变字段 `bindGeneration`：`EngineScope` 只持 [CoroutineDispatcher]
 * 接口，绑代际就成了「每个 launch 调用点都得记得绑」的耦合泄漏 —— 实际从未被调用，
 * 代际恒 0，[JobSystem.interruptGeneration] 永远打不中（2026-12-06 自审实测：换会话收口
 * 等在 200 ms 宽限里空转）。代际随协程自己走，没有任何调用点需要记得。
 */
class SessionGeneration(val value: Long) : AbstractCoroutineContextElement(SessionGeneration) {
    companion object Key : CoroutineContext.Key<SessionGeneration>
}

/**
 * 把协程派发桥到唯一线程创建点 [JobSystem]（ASYNC-PLAN §5.1 线程账本）。
 *
 * ## 为什么需要它
 *
 * 铁律 I4/线程铁律：`EngineScope` 不许自己 `new Thread` / 用 `Executors`，协程的派发器必须由
 * 外部注入。生产装配用本类把协程恢复点投到 [JobSystem] 的 compute/low 池；测试可注入
 * 自己的派发器（例如 `runBlocking` 上下文或测试调度器）。
 *
 * ## 线程口径
 *
 * - 每个协程恢复点（`dispatch`）作为一个可中断任务提交；协程挂起时任务体返回，
 *   工作线程立刻归还池，**不长期占用**线程（与"每请求一线程"的旧做法本质不同）。
 * - 派发器不实现 `Delay`：`delay`/`withTimeout` 会回退到协程自带的 DefaultExecutor 线程，
 *   因此 core-async 主代码**禁止**在 EngineScope 内使用 `delay`/`withTimeout`；超时一律走
 *   [EngineClock] + [JobSystem] 的显式等待（虚拟时钟可测）。
 * - 代际取自协程上下文里的 [SessionGeneration]（缺省回落到构造参数），派发器本身不做
 *   代际判定——代际闸门在 [EngineScope.launch] 与端口桥。
 */
class JobSystemCoroutineDispatcher(
    private val jobs: JobSystem,
    private val priority: JobPriority = JobPriority.NORMAL,
    private val generation: Long = 0L,
) : CoroutineDispatcher() {

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        // 用可中断档：协程块阻塞在 socket 读 / Future.get 时，只有中断才能让它收口
        // （见 JobSystem.interruptGeneration 的契约）。存档 IO 与编译绝不走这一档。
        val generation = context[SessionGeneration]?.value ?: this.generation
        jobs.submitInterruptible(priority, generation) { block.run() }
    }
}
