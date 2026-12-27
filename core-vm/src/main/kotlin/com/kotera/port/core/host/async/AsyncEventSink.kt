package com.kotera.port.core.host.async

/**
 * 异步事件出口：[AsyncDispatcher.dispatch] 的实现方把工作线程上发生的事经此回投。
 *
 * 实现方（core-async）**必须**保证 [onEvent] 非阻塞（只入队），工作线程永不等待 VM；
 * 消费侧 [AsyncWait] 在 VM 线程按入队顺序 poll。函数式接口便于测试用 lambda 构造。
 */
fun interface AsyncEventSink {
    fun onEvent(event: AsyncEvent)
}
