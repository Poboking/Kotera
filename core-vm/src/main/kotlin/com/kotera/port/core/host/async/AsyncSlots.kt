package com.kotera.port.core.host.async

import com.kotera.port.core.host.RuntimeAux
import kotlin.concurrent.Volatile

/**
 * [AsyncDispatcher] 在每 VM 一份的 [RuntimeAux] 上的装配槽名（与 `sharpMethods` /
 * `sharpLink` 同纪律：槽名以能力家族前缀命名，全小写）。
 *
 * 槽**只在宿主显式安装真实运行时时创建**；未安装时 [asyncDispatcher] 只读不建，返回
 * [NoopAsyncDispatcher]，因此 headless / 金标 / 既有测试的 aux 槽表与 L3 StateHash 零变化。
 */
const val ASYNC_DISPATCHER_SLOT: String = "asyncDispatcher"

/**
 * 取当前 VM 的异步运行时；未安装时返回 [NoopAsyncDispatcher]（**不建槽**）。
 * 语句层 [com.kotera.port.core.sem.StatementExecutor] 的 CALLSHARP 异步分支每调用读一次。
 */
fun asyncDispatcher(aux: RuntimeAux): AsyncDispatcher =
    aux.peek<AsyncDispatcher>(ASYNC_DISPATCHER_SLOT) ?: NoopAsyncDispatcher

/**
 * 宿主装配点（core-async 接线 / app GameHost）：把真实 [AsyncDispatcher] 装进 VM 的 aux。
 * 重复安装按 [RuntimeAux.slot] 语义要求同类型（覆盖需先 clear 或用同实例）。
 */
fun installAsyncDispatcher(aux: RuntimeAux, dispatcher: AsyncDispatcher) {
    aux.slot(ASYNC_DISPATCHER_SLOT) { dispatcher }
}

/**
 * 玩家取消注册表槽名：等待点在异步调用窗内把当前 [CancellationToken] 登记进来，
 * 渲染层横带点击（app/render-canvas 路）经 [AsyncCancelRegistry.cancelActive] 触发取消。
 */
const val ASYNC_CANCEL_REGISTRY_SLOT: String = "asyncCancelRegistry"

/** 取（首次访问即建）本 VM 的玩家取消注册表。仅在真实异步派发路径调用，避免无意义建槽。 */
fun asyncCancelRegistry(aux: RuntimeAux): AsyncCancelRegistry =
    aux.slot(ASYNC_CANCEL_REGISTRY_SLOT) { AsyncCancelRegistry() }

/**
 * 等待点活动令牌的**每 VM 注册表**（纯 core-vm 侧机制，不认识 core-async）。
 *
 * ## 为什么需要它
 *
 * [com.kotera.port.core.host.BusyIndicator] 是不可变 data class + `@Volatile` 单字段发布，
 * **不能**塞令牌（否则变成有状态对象、破坏渲染层纯显示契约）。横带点击的取消入口因此落在
 * 这个独立注册表：等待点在调用窗内 [register] 当前令牌，UI 点击横带时宿主侧调用
 * [cancelActive] → `token.cancel("玩家取消")`；等待循环下一轮（≤16ms）检测到取消，
 * 按 Fail(cancelled=true) 静默收口（回写空串、不写诊断行）。
 *
 * 线程：[register]/[cancelActive] 可来自不同线程（VM 线程写、UI 线程点），单字段 @Volatile，
 * 不引入重锁；同一时刻只允许一个活动异步调用（CALLSHARP 同步语句，VM 线程串行）。
 */
class AsyncCancelRegistry {

    @Volatile
    private var active: CancellationToken? = null

    /**
     * 登记当前调用的令牌；返回的 [AutoCloseable] 必须在等待退出时 close（finally），
     * 仅当活动令牌仍是本令牌时才摘除，避免误删后一个调用的登记。
     */
    fun register(token: CancellationToken): AutoCloseable {
        active = token
        return AutoCloseable { if (active === token) active = null }
    }

    /**
     * 玩家点击横带的取消入口：取消当前活动令牌。
     * @return true=有活动调用并已发取消；false=当前没有等待中的异步调用（点击落空，忽略）
     */
    fun cancelActive(reason: String = "玩家取消"): Boolean {
        val token = active ?: return false
        token.cancel(reason)
        return true
    }

    /** 当前活动令牌（诊断/测试用；无活动调用为 null）。 */
    fun activeToken(): CancellationToken? = active
}
