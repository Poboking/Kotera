package com.kotera.port.core.host.async

/**
 * 异步调用从工作线程回投给 VM 等待点的**三态事件**（ASYNC-A 第一期）。
 *
 * 线程归属：由 [AsyncDispatcher] 的实现（core-async 侧）在工作线程上经
 * [AsyncEventSink.onEvent] 投递；[AsyncWait] 在 VM 线程的等待循环里消费。
 * 事件只承载「要发生什么」，不直接碰 [com.kotera.port.core.host.ConsoleSink] /
 * [com.kotera.port.core.vars.VariableStore] —— 上屏与回写都由 VM 线程在等待点做。
 *
 * 顺序契约：同一调用的事件按投递顺序入队，[Chunk] 必在 [Done] / [Fail] 之前；
 * 实现方不得重排、不得在终态事件之后再投 [Chunk]。
 */
sealed interface AsyncEvent {

    /**
     * 一段流式增量（对应 [StreamSink.emit]）。
     *
     * @property text 增量文本（可能是任意分片边界，等待点负责追加到流式临时行）
     */
    data class Chunk(val text: String) : AsyncEvent

    /**
     * 调用正常完成。等待点收到后清空流式临时行、排空邮箱并退出等待。
     *
     * @property finalText 完成时的全文（诊断/回退用；null = 实现方不提供，正式结果仍由
     *   方法自己写回 [com.kotera.port.core.fn.NativeParam] 出参槽）
     */
    data class Done(val finalText: String? = null) : AsyncEvent

    /**
     * 调用失败 / 被取消 / 超时。
     *
     * @property cancelled true = 玩家取消或会话关闭（**不写诊断行**，回写空串后静默退出）；
     *   false = 真失败或超时（等待点写一行诊断，再回写空串）
     * @property reason 语言中立的原因码/异常类名（日志与测试断言用，不含凭据）
     * @property diagnostic 可直接上屏的一行诊断文本（null = 等待点用通用文案）
     */
    data class Fail(
        val cancelled: Boolean,
        val reason: String? = null,
        val diagnostic: String? = null,
    ) : AsyncEvent
}
