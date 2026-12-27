package com.kotera.port.core.host.async

import com.kotera.port.core.fn.NativeMethod
import com.kotera.port.core.fn.NativeParam

/**
 * 异步本机方法：与 [com.kotera.port.core.fn.BlockingNativeMethod] 并列的第二种形态。
 *
 * ## 分工
 *
 * - `BlockingNativeMethod`：方法体自己阻塞（现状：AI 对话），语句层只负责点亮忙碌横带。
 * - `AsyncNativeMethod`：方法体是 `suspend fun`，由等待点在**工作线程**上跑协程，VM 线程
 *   在 `AsyncWait` 里泵事件 —— 同一个同步契约（语料下一句就能读返回值），但首字可上屏、
 *   可取消、可超时。
 *
 * `execute` 故意抛异常：异步方法**只能**经等待点调用，绕过它等于在 VM 线程上跑一个没有
 * 生命周期的协程，必须当场暴露而不是静默降级。
 *
 * `suspend` 是 Kotlin 语言特性（降级为 `Continuation`），不需要 `core-vm` 引入协程库。
 */
interface AsyncNativeMethod : NativeMethod {

    suspend fun run(args: Array<NativeParam>, ctx: AsyncCallContext)

    override fun execute(args: Array<NativeParam>) {
        throw UnsupportedOperationException(
            "AsyncNativeMethod 必须经 AsyncWait 调用（语句层分支），不允许直接 execute",
        )
    }

    /**
     * 单次调用超时（毫秒）：等待点据此设置截止时刻，超时按 Fail(cancelled=false) 收口。
     * 默认 30s 级；实现可按宿主配置覆盖（如 AI 对话的可配置超时）。
     */
    val defaultTimeoutMs: Long get() = DEFAULT_ASYNC_TIMEOUT_MS

    /**
     * 失败 / 取消 / 超时时由等待点**回写空串**的出参槽下标（同步契约：语料下一句照旧读到返回值）。
     *
     * 缺省 = 最后一个实参槽（CALLSHARP 出参通常在末位）；出参不在末位的方法必须显式覆盖
     * （如 AI Chat 的出参固定在 args[1]）。等待点只清这些槽，**绝不**清空输入实参槽，
     * 避免把语料复用的入参变量（如 prompt 变量）误写回空。
     */
    fun outParamIndices(args: Array<NativeParam>): IntArray =
        intArrayOf(args.lastIndex.coerceAtLeast(0))

    companion object {
        /** 异步 CALLSHARP 的缺省超时（30s 级，与 AI 对话网络往返量级匹配）。 */
        const val DEFAULT_ASYNC_TIMEOUT_MS: Long = 30_000L
    }
}

/**
 * 一次异步调用的上下文。
 *
 * @property token 取消令牌（会话关闭、超时、玩家取消都走它）
 * @property stream 流式文本出口（只画临时行）
 * @property deadlineMs 绝对截止时刻，口径 = **墙钟毫秒**（`System.currentTimeMillis()` 基准，
 *   由 [AsyncWait] 在派发时写入）；`Long.MAX_VALUE` = 不限。
 *
 *   时钟域只此一种：core-async 侧 `EngineClock`（`nanoTime` 基准）**不是**本字段的时间轴，
 *   拿两者直接比较会得到「永不超时」或「立刻超时」。方法体要限时请比较
 *   `System.currentTimeMillis()`，或用 token 上的取消（等待点的超时就落在 token 上）。
 */
interface AsyncCallContext {
    val token: CancellationToken
    val stream: StreamSink
    val deadlineMs: Long

    /** 诊断行（不含凭据；由宿主决定日志/上屏）。 */
    fun diagnostics(line: String)
}
