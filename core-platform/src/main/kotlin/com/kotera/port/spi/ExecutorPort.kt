package com.kotera.port.spi

/**
 * 线程池执行端口（CONTRACT-KMP-IOS-3 §7.1 执行器面）。
 *
 * 收编 core-vm 里的 `java.util.concurrent.ThreadPoolExecutor` / `ScheduledExecutorService`
 * （首批消费：`plugin/TimeoutGuardedTransport`、`host/PngPayloadStore` 的队列/池面，由后续
 * lane 接线；本 lane 只落端口、JVM 实现与装配）。common 契约只暴露 Kotlin 类型，JVM 实现见
 * [com.kotera.port.spi.jvm.JvmExecutorPort]，iOS 侧未来映射 `NSOperationQueue` / `DispatchQueue`。
 *
 * 签名零 suspend / Flow / inline / reified / value class：[submit] 只负责排队并返回不透明句柄，
 * 不暴露 `Future`（JVM 类型不得进 common）；句柄不支持取消，仅作排队标识。
 */
interface ExecutorPort {

    /**
     * 排队执行 [task]，返回进程内单调递增的不透明句柄（语义 = 只管排队，不代表已执行）。
     * 池已关闭（[shutdown] 之后）时抛 [ExecutorRejectedException]。
     */
    fun submit(task: () -> Unit): Long

    /**
     * 延迟 [delayMillis] 毫秒后执行 [task]（延迟期间不占用执行线程）。
     * 池已关闭时抛 [ExecutorRejectedException]。
     */
    fun schedule(delayMillis: Long, task: () -> Unit)

    /** 优雅关闭：不再接受新任务，已排队任务继续执行完；幂等。 */
    fun shutdown()

    /**
     * 阻塞等待池终止，最多 [timeoutMillis] 毫秒；全部任务结束返回 true，超时仍有任务返回 false。
     * 不强制中断运行中任务（强制关闭不在本口暴露）。
     */
    fun awaitTermination(timeoutMillis: Long): Boolean
}

/** 执行器已关闭、任务被拒绝（common 非受检异常）。 */
class ExecutorRejectedException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)
