package com.eratw.port.core.plugin

import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * 给任意 [ChatTransport] 套一层**硬总超时**（core 侧纯 JVM，可单测）。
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
 * @param executor 承载阻塞调用的线程池（**必须是异步池**，否则本类退化成直调）
 */
class TimeoutGuardedTransport(
    private val delegate: ChatTransport,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    private val executor: Executor,
) : ChatTransport {

    override fun complete(endpoint: String, apiKey: String, model: String, prompt: String): String {
        val task = Callable { delegate.complete(endpoint, apiKey, model, prompt) }
        val future = submit(task)
        return try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            // 放弃等待：被丢下的线程靠 socket 读超时 / 池空闲回收自然收尾。
            future.cancel(true)
            throw ChatTransportException(AiChatFailure.TIMEOUT, "timeoutMs=$timeoutMs", cause = e)
        } catch (e: InterruptedException) {
            future.cancel(true)
            Thread.currentThread().interrupt()
            throw ChatTransportException(AiChatFailure.CANCELLED, "interrupted", cause = e)
        } catch (e: java.util.concurrent.CancellationException) {
            throw ChatTransportException(AiChatFailure.CANCELLED, "future cancelled", cause = e)
        } catch (e: ExecutionException) {
            throw unwrapExecution(e)
        }
    }

    private fun submit(task: Callable<String>): Future<String> {
        val future = FutureTask(task)
        try {
            executor.execute(future)
        } catch (e: RejectedExecutionException) {
            // 带上 cause：这属于「请求没发出去」的可诊断事实，不是网络失败。
            throw ChatTransportException(AiChatFailure.BUSY, "executor rejected", cause = e)
        }
        return future
    }

    /**
     * 拆开 [ExecutionException] 的 cause：委托抛的可控异常要**原样**透传（失败码不能被改写成
     * UNKNOWN），`Error` 直接抛（OOM 不该伪装成可重试的网络错误），其余收成 UNKNOWN 并保留
     * 原始 cause 与类型名。
     */
    private fun unwrapExecution(wrapper: ExecutionException): ChatTransportException {
        val cause = wrapper.cause
        return when {
            cause == null -> ChatTransportException(AiChatFailure.UNKNOWN, "no cause", cause = wrapper)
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
    }

    companion object {
        /**
         * 游戏内默认上限：连接 8 s + 读 30 s 之外再留 DNS/握手余量。
         * 再长玩家就会认定「游戏卡死了」，而不是「在等 AI」。
         */
        const val DEFAULT_TIMEOUT_MS = 60_000L
    }
}

/**
 * 阻塞调用的守护线程池工厂（core 侧**工厂**，不是静态实例）。
 *
 * 用 `SynchronousQueue` + 固定上限：每个请求独占一个线程、不排队。上限存在的意义只是
 * 防止「语料被改坏后疯狂并发」把设备打爆 —— 正常路径（同步 CALLSHARP）并发恒为 1。
 */
object ChatExecutors {
    /** 默认并发上限：同步语料下恒为 1，留 8 给「设置页测试 + 游戏内请求」这类交叉场景。 */
    const val DEFAULT_MAX_THREADS = 8

    /** 空闲线程回收时间（秒）：被超时放弃的僵尸线程最多占这么久。 */
    private const val KEEP_ALIVE_SECONDS = 60L

    /** 建一个命名、守护、低优先级的池；调用方负责持有与关闭（daemon 线程随进程退出）。 */
    fun daemonPool(
        name: String,
        maxThreads: Int = DEFAULT_MAX_THREADS,
    ): ExecutorService = ThreadPoolExecutor(
        0,
        maxThreads,
        KEEP_ALIVE_SECONDS,
        TimeUnit.SECONDS,
        SynchronousQueue(),
    ) { runnable ->
        Thread(runnable, name).apply {
            isDaemon = true
            // 比 UI / VM 线程低一档：网络等待不该跟游戏循环抢 CPU。
            priority = Thread.NORM_PRIORITY - 1
        }
    }
}
