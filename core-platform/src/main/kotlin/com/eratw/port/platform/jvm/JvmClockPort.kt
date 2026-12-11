package com.eratw.port.platform.jvm

import com.eratw.port.platform.ClockPort
import com.eratw.port.platform.PortIoException

/**
 * [ClockPort] 的 JVM 实现。[nowNanos] 走 [System.nanoTime]（单调时钟口径，不是 epoch 纳秒）；
 * [nowMillis] 走 [System.currentTimeMillis]（墙钟）。
 */
class JvmClockPort : ClockPort {

    override fun nowMillis(): Long = System.currentTimeMillis()

    override fun nowNanos(): Long = System.nanoTime()

    override fun sleepMillis(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw PortIoException("sleep 被中断: ${ms}ms", e)
        }
    }
}
