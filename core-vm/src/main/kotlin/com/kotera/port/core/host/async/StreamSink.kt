package com.kotera.port.core.host.async

/**
 * 流式文本出口：只画**临时行**，不进行缓冲、不进快照、不动 `revision`（ASYNC-PLAN I3）。
 *
 * ## 三条约束
 *
 * 1. `emit` 可在任意线程调用，实现只允许把它塞进队列 —— **上屏必须由 VM 线程做**
 *    （`LineBufferConsoleSink` 的写侧单写者假设）。
 * 2. 分片不保证落在换行边界；实现侧负责折行（按列宽，复用既有临时行排版）。
 * 3. `finish` 之后不得再 `emit`；最终正式文本仍由语料 `PRINTFORM` 打印，临时行清空即可。
 */
interface StreamSink {

    /** 追加一段增量（实现可合并、可丢弃尾段，但不得改变顺序）。 */
    fun emit(chunk: String)

    /**
     * 收尾：清掉临时行。
     *
     * @param finalText 已完成时的全文（诊断/回退用；null = 取消或失败，不保留任何残留）
     */
    fun finish(finalText: String? = null)
}

/** 缺省：不显示（headless / 单测 / 关掉流式的档位）。 */
object NoopStreamSink : StreamSink {
    override fun emit(chunk: String) = Unit
    override fun finish(finalText: String?) = Unit
}
