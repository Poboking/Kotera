package com.kotera.port.spi.jvm

import com.kotera.port.spi.LockCondition
import com.kotera.port.spi.LockInterruptedException
import com.kotera.port.spi.LockPort
import java.util.concurrent.locks.Condition
import java.util.concurrent.locks.ReentrantLock

/**
 * [LockPort] 的 JVM 实现：内部一把 [ReentrantLock]（可重入），[newCondition] 产出绑定它的
 * [JvmLockCondition]。`withLock` 用显式 lock/try-finally 实现（不依赖 stdlib inline 扩展，
 * 与 common 接口的非 inline 签名保持同一套控制流）。
 */
class JvmLockPort : LockPort {

    private val lock = ReentrantLock()

    override fun lock() = lock.lock()

    override fun unlock() = lock.unlock()

    override fun <T> withLock(block: () -> T): T {
        lock.lock()
        try {
            return block()
        } finally {
            lock.unlock()
        }
    }

    override fun newCondition(): LockCondition = JvmLockCondition(lock.newCondition())
}

/**
 * [LockCondition] 的 JVM 实现，包一层 [Condition]。`await` 系列把受检 `InterruptedException`
 * 翻译成 common 的 [LockInterruptedException]，并先恢复线程中断标志（避免中断状态在跨端口时丢失）。
 */
internal class JvmLockCondition(
    private val condition: Condition,
) : LockCondition {

    override fun await() {
        try {
            condition.await()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw LockInterruptedException("锁条件等待被中断", e)
        }
    }

    override fun awaitNanos(timeoutNanos: Long): Long =
        try {
            condition.awaitNanos(timeoutNanos)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw LockInterruptedException("锁条件限时等待被中断", e)
        }

    override fun signalAll() = condition.signalAll()
}
