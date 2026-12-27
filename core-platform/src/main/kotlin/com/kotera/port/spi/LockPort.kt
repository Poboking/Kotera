package com.kotera.port.spi

/**
 * 跨线程互斥与条件等待端口（CONTRACT-KMP-IOS-3 §7.1 锁面）。
 *
 * 收编 core-vm 里的 `java.util.concurrent.locks.ReentrantLock` 与 `Condition`：common 契约
 * 只暴露 Kotlin 类型，JVM 实现见 [com.kotera.port.spi.jvm.JvmLockPort]，iOS 侧未来映射
 * `NSLock` + `NSCondition`（或 `DispatchSemaphore`）。
 *
 * ## 用法
 * - 短临界区优先用 [withLock]（函数式，退出自动释放，不依赖手工配对）。
 * - 临界区要跨「条件等待 / 提前 return」等手工控制流时可用 [lock] / [unlock]，调用方必须
 *   try/finally 配对；[newCondition] 产出的 [LockCondition] 必须在持锁时调用 await/signalAll。
 *
 * ## 中断
 * [LockCondition.await] / [LockCondition.awaitNanos] 在 JVM 上响应线程中断：实现恢复中断标志
 * 并抛 [LockInterruptedException]。common 层没有受检 `InterruptedException`，调用方按领域
 * 语义捕获（例如输入队列把中断收敛为「宿主正在销毁」）。
 *
 * ## 高阶函数约束
 * [withLock] 刻意声明为**非 inline**（端口签名零 inline）。Old MM / Kotlin/Native 上若 lambda
 * 逃逸有额外约束，TODO(verify)：在 macos-14 CI 的 `compileKotlinIosSimulatorArm64` 上验证带
 * 非局部 return 的调用点；当前 core-vm 消费点要么 `return lockPort.withLock { ... }`，要么在
 * lambda 内用局部返回，不依赖 inline 的非局部返回。
 */
interface LockPort {

    /** 拿锁执行 [block]，结束（含异常）后释放；JVM 实现为可重入锁。 */
    fun <T> withLock(block: () -> T): T

    /** 手动加锁；必须与 [unlock] 在同一线程 try/finally 配对。优先用 [withLock]。 */
    fun lock()

    /** 手动解锁；仅允许持锁线程调用，否则抛 IllegalMonitorStateException（JVM 口径）。 */
    fun unlock()

    /**
     * 新建一个绑定到本锁的条件变量。条件对象与锁成对使用：await 会原子释放锁并等待，
     * 被唤醒后重新拿锁再返回；signalAll 必须在持锁时调用。
     */
    fun newCondition(): LockCondition
}

/**
 * 平台中立的条件变量句柄（**不是** `java.util.concurrent.locks.Condition`，后者不得出现在
 * common）。所有等待 / 唤醒方法都要求调用方持有创建它的 [LockPort] 锁。
 */
interface LockCondition {

    /** 无限等待直到被 [signalAll] 唤醒或线程中断；中断抛 [LockInterruptedException]。 */
    fun await()

    /**
     * 最多等待 [timeoutNanos] 纳秒；返回剩余纳秒（超时可能为 0 或负，JVM 口径同
     * `Condition.awaitNanos`）。被 [signalAll] 提前唤醒时返回正值。
     */
    fun awaitNanos(timeoutNanos: Long): Long

    /** 唤醒该条件上所有等待线程；调用方必须持锁。 */
    fun signalAll()
}

/** 条件等待被中断（common 非受检异常）；JVM 实现已恢复线程中断标志。 */
class LockInterruptedException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)
