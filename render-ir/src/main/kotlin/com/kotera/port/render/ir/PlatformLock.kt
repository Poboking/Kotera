package com.kotera.port.render.ir

import kotlin.time.TimeSource
import java.util.concurrent.locks.ReentrantLock
/**
 * 互斥 + 条件等待的**跨端缝**（`expect`）：commonMain 只描述语义，平台给实现。
 *
 * ## 为什么需要它（而不是直接用 `ReentrantLock` / `synchronized`）
 *
 * 帧泵、命令池、原生句柄槽这三处的正确性全建立在「一次只让一个人读改写」上；而
 * Kotlin common 里**没有**任何互斥原语 —— `synchronized` 与 `ReentrantLock` 都是 JVM-only，
 * iOS klib 编译当场炸。把「锁 + 条件」抽成这一个小缝，三处共享同一份并发语义，
 * 平台上各写一次（JVM = `ReentrantLock`/`Condition`，Apple = `NSCondition`），
 * 调用点一行不改。
 *
 * ## 口径（两端必须一致）
 *
 * - **不可重入**：同一线程嵌套 [lock] 是未定义行为（JVM 的 `ReentrantLock` 恰好能撑住，
 *   Apple 的 `NSCondition` 不能 —— 若允许嵌套，JVM 全绿而真机死锁，是最难查的一类分叉）。
 *   故调用方纪律 = **临界区里不再取同一把锁**，本仓三处调用点都满足。
 * - [PlatformLock.awaitNanos] **只在持锁时调用**；返回 `false` = 本线程被中断
 *   （调用方应退出等待循环），`true` = 被唤醒或到时（回循环重判）。
 *   **不许**在未持锁时调用。
 * - [PlatformLock.signalAll] 只在持锁时调用（与 JVM `Condition` 同一纪律；Apple 侧
 *   `broadcast` 无此要求，但两端按同一口径写，避免「JVM 上对、真机上错」）。
 * - 不跨线程传递锁对象（它没有身份语义，只有互斥语义）。
 */
interface PlatformLock {

    /** 取锁。 */
    fun lock()

    /** 放锁。 */
    fun unlock()

    /**
     * 持锁等待唤醒。返回 `false` = **本线程被中断**（调用方应退出等待循环）；
     * `true` = 被 signal 或到了超时（两者对调用方同义：回循环重新判定状态）。
     */
    fun awaitNanos(timeoutNanos: Long): Boolean

    /** 持锁唤醒全部等待者。 */
    fun signalAll()
}

/**
 * 造一把平台锁。
 *
 * 为什么是 `expect fun` 而不是 `expect class`：`expect class` 在 Kotlin 2.4 仍是 Beta
 * （编译期给 `-Xexpect-actual-classes` 警告），而 `expect fun` 是稳定面；实现类留在各自
 * 平台源集当私有类，公共面只暴露接口 —— 方案更小，也不需要给全仓编译参数加注解。
 */
fun platformLock(): PlatformLock = JvmPlatformLock()

/** 泵线程句柄：只有「等它退」与「催它退」两件事。 */
interface PumpWorker {

    /** 等线程退出，最多 [timeoutMillis]；超时返回后线程可能仍在跑（调用方自行记账）。 */
    fun join(timeoutMillis: Long)

    /** 请求中断（JVM = `interrupt()`；Apple 无中断语义，靠运行标志位退出）。 */
    fun interrupt()
}

/**
 * 起一条**守护**工作线程（帧泵）。线程体是 [body]，名字只用于诊断。
 *
 * 「守护」是硬要求：泵线程不许把进程吊在退出路径上（Android 上表现为 `onDestroy` 后
 * 进程不回收）。JVM = `isDaemon = true`；Apple = `NSThread` 本来就不阻塞进程退出。
 */
fun startDaemonPump(name: String, body: () -> Unit): PumpWorker { val thread = Thread(body, name).apply { isDaemon = true; start() }; return object : PumpWorker { override fun join(timeoutMillis: Long) { thread.join(timeoutMillis) }; override fun interrupt() { thread.interrupt() } } }

/**
 * 单调时钟（ns），泵的编码耗时与等待超时都按它算。
 *
 * 用 `kotlin.time.TimeSource.Monotonic` 而不是 `System.nanoTime()`：后者是 JVM-only，
 * 且本仓 `devtools/check_common_purity.py` 的判据三把 `System.nanoTime` 列为 commonMain 违例。
 * 语义等价（都是单调、不受墙钟调整影响），精度在同量级。
 */
fun monotonicNanos(): Long = MONOTONIC_ORIGIN.elapsedNow().inWholeNanoseconds

/** 进程级单调原点：只在类初始化时取一次，之后所有读数都是「相对它」的差。 */
private val MONOTONIC_ORIGIN: TimeSource.Monotonic.ValueTimeMark = TimeSource.Monotonic.markNow()


private class JvmPlatformLock : PlatformLock {

    private val lock = ReentrantLock()
    private val condition = lock.newCondition()

    override fun lock() {
        lock.lock()
    }

    override fun unlock() {
        lock.unlock()
    }

    override fun awaitNanos(timeoutNanos: Long): Boolean = try {
        condition.awaitNanos(timeoutNanos)
        true
    } catch (e: InterruptedException) {
        false
    }

    override fun signalAll() {
        condition.signalAll()
    }
}


