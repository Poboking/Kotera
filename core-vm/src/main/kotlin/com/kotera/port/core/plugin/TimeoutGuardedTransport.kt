package com.kotera.port.core.plugin

import com.kotera.port.spi.ExecutorPort
import com.kotera.port.spi.ExecutorRejectedException
import com.kotera.port.spi.LockInterruptedException
import com.kotera.port.spi.LockPort
import com.kotera.port.spi.jvm.JvmExecutorPort
import com.kotera.port.spi.jvm.JvmLockPort

/**
 * 给任意 [ChatTransport] 套一层**硬总超时**（core 侧 jvmMain，可单测）。
 *
 * ## 为什么光有 socket 超时不够
 *
 * `HttpURLConnection` 的 `connectTimeout` / `readTimeout` 都管不到**域名解析**：网络异常
 * （DNS 不返回、运营商黑洞、飞行模式切换瞬间）时那一步能阻塞几十秒到几分钟。
 * 语料的 `CALLSHARP Chat` 是**同步调用**，跑在 VM 线程上 —— 一旦卡住，整个游戏循环原地等，
 * 玩家侧就是「点了对话，整屏死住」。
 *
 * 协程的 `withTimeout` 也救不了：`runInterruptible` 只会置线程中断位，而阻塞中的 socket read
 * 不响应中断，它必须等 block 返回才抛取消 —— 等于没超时。
 *
 * 这里改用「不等它」：请求丢给 [executor]，当前线程在 [timeoutMs] 后**直接放弃等待**并返回
 * 可读错误码。被丢下的线程由 socket 读超时（30 s）或池的空闲回收收走，不再拖住调用方。
 *
 * ## 超时等待如何在端口上重建
 *
 * [ExecutorPort] 不暴露 `Future`（句柄不支持取消），故「带超时等结果」由 [lockPort] 的条件变量
 * + 结果槽重建：工作线程跑完把结果/异常写进 [ResultSlot] 并 `signalAll`，调用线程在条件上
 * `awaitNanos` 限时等待。超时后把槽置为 `abandoned`：迟到的结果在工作线程收尾时被**丢弃**
 * （不再写槽、不再 signal），在途 HTTP 仍由 socket 读超时与池回收自然结束，不泄漏线程。
 *
 * ## 线程归属（AGENTS §2 铁律 4）
 *
 * **本类不持有任何线程池**：[executor] 由宿主注入（app 侧 `NativePluginWiring` 建一次、
 * 随进程存活；单测里各建各的）。core 层没有静态可变全局 —— 池的生命周期归宿主。
 *
 * ## 并发语义
 *
 * 池拒绝时直接按 [AiChatFailure.BUSY] 失败，不排队：排队会让「超时」变成假的
 * （玩家等的是队列时间，不是网络时间）。
 *
 * @param delegate 真正发请求的传输实现
 * @param timeoutMs 整次调用上限（含 DNS / 握手 / 读体）
 * @param executor 承载阻塞调用的执行端口（**必须是异步池**，否则本类退化成直调）
 * @param lockPort 结果槽等待用的锁端口（默认 JVM 实现；单测可注入假实现）
 */
class TimeoutGuardedTransport(
    private val delegate: ChatTransport,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    private val executor: ExecutorPort,
    private val lockPort: LockPort = JvmLockPort(),
) : ChatTransport {

    override fun complete(endpoint: String, apiKey: String, model: String, prompt: String): String {
        val slot = ResultSlot()
        val condition = lockPort.newCondition()
        try {
            executor.submit {
                val outcome = runCatching { delegate.complete(endpoint, apiKey, model, prompt) }
                lockPort.withLock {
                    // 调用方已超时放弃：迟到结果直接丢弃，不写槽、不唤醒。
                    if (!slot.abandoned) {
                        slot.done = true
                        slot.value = outcome.getOrNull()
                        slot.error = outcome.exceptionOrNull()
                        condition.signalAll()
                    }
                }
            }
        } catch (e: ExecutorRejectedException) {
            // 带上 cause：这属于「请求没发出去」的可诊断事实，不是网络失败。
            throw ChatTransportException(AiChatFailure.BUSY, "executor rejected", cause = e)
        }

        return lockPort.withLock {
            try {
                var remainingNanos = timeoutMs * NANOS_PER_MILLI
                while (!slot.done && remainingNanos > 0L) {
                    remainingNanos = condition.awaitNanos(remainingNanos)
                }
                when {
                    slot.done && slot.error == null -> slot.value!!
                    slot.done -> throw unwrapCause(slot.error!!)
                    else -> {
                        // 放弃等待：被丢下的线程靠 socket 读超时 / 池空闲回收自然收尾。
                        slot.abandoned = true
                        throw ChatTransportException(AiChatFailure.TIMEOUT, "timeoutMs=$timeoutMs")
                    }
                }
            } catch (e: LockInterruptedException) {
                // JvmLockCondition 已恢复线程中断标志；这里只把等待转成 CANCELLED。
                slot.abandoned = true
                throw ChatTransportException(AiChatFailure.CANCELLED, "interrupted", cause = e)
            }
        }
    }

    /**
     * 拆开工作线程捕获的 cause：委托抛的可控异常要**原样**透传（失败码不能被改写成
     * UNKNOWN），`Error` 直接抛（OOM 不该伪装成可重试的网络错误），其余收成 UNKNOWN 并保留
     * 原始 cause 与类型名。
     */
    private fun unwrapCause(cause: Throwable): ChatTransportException = when {
        cause is Error -> throw cause
        cause is ChatTransportException -> cause
        cause is InterruptedException -> {
            Thread.currentThread().interrupt()
            ChatTransportException(AiChatFailure.CANCELLED, "interrupted", cause = cause)
        }
        else -> ChatTransportException(
            AiChatFailure.UNKNOWN,
            cause::class.simpleName.orEmpty(),
            cause = cause,
        )
    }

    /** 工作线程 → 等待线程的结果槽；所有字段只在 [lockPort] 保护下读写。 */
    private class ResultSlot {
        var done: Boolean = false
        var value: String? = null
        var error: Throwable? = null
        /** 调用方已超时/中断放弃；工作线程收尾时据此丢弃迟到结果。 */
        var abandoned: Boolean = false
    }

    companion object {
        /**
         * 游戏内默认上限：连接 8 s + 读 30 s 之外再留 DNS/握手余量。
         * 再长玩家就会认定「游戏卡死了」，而不是「在等 AI」。
         */
        const val DEFAULT_TIMEOUT_MS = 60_000L

        private const val NANOS_PER_MILLI = 1_000_000L
    }
}

/**
 * 阻塞调用的守护线程池工厂（core 侧**工厂**，不是静态实例）。
 *
 * 现在委托 [JvmExecutorPort]（[ExecutorPort] 的 JVM 实现）：默认 8 个守护线程、低优先级，
 * 池生命周期仍归调用方（app `NativePluginWiring` 持有、随进程存活；单测各建各的）。
 * 端口底层用 `ScheduledThreadPoolExecutor` 的延迟队列（同时支持 `submit` 与 `schedule`），
 * 与旧 `SynchronousQueue` 固定上限形态的差异见 [JvmExecutorPort] KDoc。
 */
object ChatExecutors {
    /** 默认并发上限：同步语料下恒为 1，留 8 给「设置页测试 + 游戏内请求」这类交叉场景。 */
    const val DEFAULT_MAX_THREADS = 8

    /** 建一个命名、守护、低优先级的执行端口；调用方负责持有与关闭（daemon 线程随进程退出）。 */
    fun daemonPool(
        name: String,
        maxThreads: Int = DEFAULT_MAX_THREADS,
    ): ExecutorPort = JvmExecutorPort(corePoolSize = maxThreads, threadNamePrefix = name)
}
