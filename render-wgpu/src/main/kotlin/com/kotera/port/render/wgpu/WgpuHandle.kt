package com.kotera.port.render.wgpu

import com.kotera.port.render.ir.PlatformLock
import com.kotera.port.render.ir.platformLock

/**
 * 原生句柄槽：把「裸指针的生命周期 + 互斥 + 失败收敛」从渲染调用里独立出来。
 *
 * 为什么单独一个类：这两件事与「提交一帧」的变化率完全不同 —— 句柄只在 attach/detach
 * 时变，调用却每帧都发生。混在 [WgpuRenderer] 里会让它既管调度又管锁，还顶到类的函数
 * 上限（detekt `TooManyFunctions`），最后被迫在无关的地方凑数。
 *
 * ## 互斥口径（R14：锁走跨端缝）
 *
 * [borrow] 在**同一把锁**内完成「读句柄 → 调用」，所以 [replace] / [clear] 不会插在两步之间
 * （原生句柄释放后任何在途调用都是 use-after-free）。锁来自 `:render-ir` 的
 * `platformLock()`（JVM = `ReentrantLock`，Apple = `NSCondition`），不再用 `synchronized`
 * —— 后者是 JVM-only，commonMain 里不存在。
 *
 * **不可重入纪律**：`borrow` 的 block 里不许再调本类的任何方法（Apple 侧 `NSCondition`
 * 嵌套取锁会死锁）。本仓唯一的反向用法 `WgpuDiagnostics.lastError` 是**先**求 fallback
 * 再 `borrow`，属顺序调用而非嵌套。
 *
 * ## 失败收敛
 *
 * 原生可能抛 `LinkageError`（`.so` 未随包 / ABI 不匹配）或 `RuntimeException`，两类都不该
 * 炸掉 UI —— [borrow] 一律收敛成 `fallback`，原因留进 [error]。
 */
internal class WgpuHandle {

    private val lock: PlatformLock = platformLock()

    private var raw: Long = 0L

    private var errorText: String = ""

    /** 会话是否已就绪。 */
    val isOpen: Boolean
        get() = lock.lock().let {
            try {
                raw != 0L
            } finally {
                lock.unlock()
            }
        }

    /** 最近一次失败原因（`create` 失败时无句柄，原因也挂在这里）。 */
    val error: String
        get() = lock.lock().let {
            try {
                errorText
            } finally {
                lock.unlock()
            }
        }

    /** 记一条失败原因（空串 = 清空）。 */
    fun noteError(msg: String) {
        lock.lock()
        try {
            errorText = msg
        } finally {
            lock.unlock()
        }
    }

    /** 换上新句柄，返回旧值（调用方负责释放）。 */
    fun replace(newHandle: Long): Long = lock.lock().let {
        try {
            val old = raw
            raw = newHandle
            old
        } finally {
            lock.unlock()
        }
    }

    /** 取出并清零当前句柄，返回旧值（调用方负责释放）；幂等。 */
    fun clear(): Long = replace(0L)

    /**
     * 在锁内用当前句柄执行 [block]；未就绪或原生抛异常时返回 [fallback]。
     */
    fun <T> borrow(fallback: T, what: String, block: (Long) -> T): T {
        lock.lock()
        return try {
            val h = raw
            if (h == 0L) {
                fallback
            } else {
                runCatching { block(h) }.getOrElse { e ->
                    errorText = "$what 失败：${e.message ?: "unknown"}"
                    fallback
                }
            }
        } finally {
            lock.unlock()
        }
    }
}
