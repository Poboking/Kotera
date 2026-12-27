package com.kotera.port.core.async

import com.kotera.port.core.fn.NativeParam
import com.kotera.port.core.host.async.AsyncCallContext
import com.kotera.port.core.host.async.AsyncNativeMethod
import com.kotera.port.core.host.async.CancelNotifier
import com.kotera.port.core.host.async.CancellationToken
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel

/**
 * `AsyncNativeMethod`（suspend 块）↔ [CancellationToken] 双向桥（ASYNC-PLAN §3.3 等待点协议）。
 *
 * ## 双向同步
 *
 * 1. **Job → token**：协程 Job 因异常/取消结束时，`Job.invokeOnCompletion` 把原因写回 token
 *    （正常完成 cause=null 不取消 token，成功收尾走 StreamSink.finish），VM 线程等待点轮询到
 *    token 取消即收口，不会干等。
 * 2. **token → Job**：绑定时若 token 已取消，**立刻** `job.cancel`（不跑方法体）；运行期 token
 *    被取消（会话关闭/超时/玩家取消）时，令牌实现 [CancelNotifier]（生产
 *    `SessionCancellationToken` 就是）则**当场回调**取消，零延迟零线程；只有不认识监听口的
 *    第三方令牌才退回等待点每轮 [TokenJobLink.poll] 的轮询。
 *
 *    端口 [CancellationToken] 刻意不提供监听注册（core-vm 零协程依赖），[CancelNotifier] 是
 *    令牌实现的**可选能力**，不是端口契约的一部分。
 *
 * ## 派发不可用降级
 *
 * 系统已关停（[EngineScope] close）、代际过期（generation 与当前会话不符）、或令牌在派发前
 * 已取消时，[dispatch] 返回 `false`，调用方（AsyncWait 等待点）必须降级为同步路径或直接走
 * 取消分支，**不得丢调用**。
 *
 * 线程口径：本对象只在宿主服务侧（core-async）使用；core-vm 不依赖协程，也不认识本类。
 * 桥本身不创建线程：协程跑在注入 [EngineScope] 的派发器上（生产为 JobSystem 适配）。
 */
object AsyncNativeBridge {

    /**
     * 尝试派发一次异步原生方法调用。
     *
     * @return `true` = 已派发（协程在跑，结果经 [AsyncCallContext.stream] / VmCommand 回 VM）；
     *         `false` = 未派发（scope 关停 / 代际过期 / 令牌已取消），调用方降级。
     */
    fun dispatch(
        scope: EngineScope,
        generation: Long,
        method: AsyncNativeMethod,
        args: Array<NativeParam>,
        ctx: AsyncCallContext,
    ): Boolean = dispatchJob(scope, generation, method, args, ctx) != null

    /**
     * 同 [dispatch]，但返回协程 [Job] 供高级调用方（测试/宿主）观察取消；未派发返回 `null`。
     */
    fun dispatchJob(
        scope: EngineScope,
        generation: Long,
        method: AsyncNativeMethod,
        args: Array<NativeParam>,
        ctx: AsyncCallContext,
    ): Job? {
        // 派发前闸门：关停 / 旧代际 / 已取消令牌都不启动协程。
        if (!scope.isCurrentGeneration(generation)) return null
        if (ctx.token.isCancelled) return null

        val job = scope.launch(generation) {
            method.run(args, ctx)
        } ?: return null

        bindTokenJob(ctx.token, job)
        return job
    }

    /**
     * 把 [token] 与 [job] 双向绑定。返回的 [TokenJobLink] 供等待点轮询反向取消。
     * 重复绑定同一对对象是允许的（各自独立的 invokeOnCompletion 句柄，job 完成后自动释放）。
     */
    fun bindTokenJob(token: CancellationToken, job: Job): TokenJobLink = TokenJobLink(token, job)
}

/**
 * token ↔ Job 桥接句柄。
 *
 * @property poll 等待点每轮调用：token 已取消且 job 仍活跃时立刻取消 job；返回 job 是否已结束。
 * @property dispose 释放 Job 完成回调与令牌监听（一般无需手动调，job 完成后两者都自动释放）。
 */
class TokenJobLink internal constructor(
    private val token: CancellationToken,
    private val job: Job,
) {
    private val completionHandle = job.invokeOnCompletion { cause ->
        // Job → token：仅在非正常结束且 token 尚未取消时回写，避免覆盖外部取消原因。
        if (cause != null && !token.isCancelled) {
            token.cancel(describeCause(cause))
        }
    }

    /**
     * 取消监听句柄。**必须**在 job 结束时注销：会话令牌活一局，每次异步调用都往上挂一个
     * 捕获了 `Job` 的闭包，不注销就会随调用次数线性累积（长会话里是真实泄漏）。
     */
    @Volatile
    private var cancelHandle: AutoCloseable? = null

    init {
        // token → Job：绑定时令牌已取消，立刻取消协程，不进入方法体。
        if (token.isCancelled) {
            job.cancel("派发时令牌已取消：${token.reason ?: "外部取消"}")
        } else if (token is CancelNotifier) {
            // 令牌能当场回调（生产 = SessionCancellationToken）：反向同步是零延迟函数调用，
            // 不再需要等待点轮询，也不需要一条常驻守望线程（low 池只有 1 条线程）。
            cancelHandle = token.onCancel {
                if (job.isActive) job.cancel("令牌取消：${token.reason ?: "外部取消"}")
            }
            // 注销时机挂在 job 完成上，而不是指望调用方记得 dispose：
            // CoreAsyncDispatcher 只 bindTokenJob(...) 不持有句柄。
            job.invokeOnCompletion { releaseCancelListener() }
        }
    }

    /**
     * 反向同步轮询。
     *
     * @return `true` = job 已结束（正常/取消/异常）；`false` = 仍在运行。
     */
    fun poll(): Boolean {
        if (token.isCancelled && job.isActive) {
            job.cancel("令牌取消：${token.reason ?: "外部取消"}")
        }
        return job.isCompleted
    }

    fun dispose() {
        completionHandle.dispose()
        releaseCancelListener()
    }

    /** 幂等注销令牌监听（job 完成回调与 [dispose] 可能都走到这里）。 */
    private fun releaseCancelListener() {
        val handle = cancelHandle ?: return
        cancelHandle = null
        runCatching { handle.close() }
    }

    private fun describeCause(cause: Throwable): String = when (cause) {
        is CancellationException -> "协程被取消：${cause.message ?: "外部取消"}"
        else -> "协程异常结束：${cause.javaClass.simpleName}${cause.message?.let { ": $it" } ?: ""}"
    }
}
