package com.kotera.port.spi.jvm

import com.kotera.port.spi.ClockPort
import com.kotera.port.spi.PortIoException
import java.time.Instant
import java.time.ZoneId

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

    /**
     * 按该瞬间的系统默认时区规则取偏移（DST 感知）；`totalSeconds` 即 UTC+8=28800。
     * 每次现取 [ZoneId.systemDefault] 与 [Instant]，不缓存时区，避免装置改时区后读数陈旧。
     */
    override fun zoneOffsetSeconds(epochMillis: Long): Int =
        ZoneId.systemDefault().rules.getOffset(Instant.ofEpochMilli(epochMillis)).totalSeconds
}
