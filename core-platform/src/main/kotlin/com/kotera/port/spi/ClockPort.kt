package com.kotera.port.spi

interface ClockPort {
    fun nowMillis(): Long
    fun nowNanos(): Long
    fun sleepMillis(ms: Long)

    /**
     * 该瞬间在本地时区的偏移秒数（UTC+8 = 28800；UTC = 0）。
     *
     * 偏移必须按 [epochMillis] 当时的时区规则给出**真值**（含夏令时），实现禁止恒返 0 兜底：
     * JVM 侧用 `ZoneId.rules.getOffset(Instant)`，iOS 侧未来用
     * `NSTimeZone.localTimeZone.secondsFromGMTForDate`。民用时间换算（年月日时分秒）在
     * core-vm 的 `PortTime` 里纯 Kotlin 完成，本口只补「本地偏移」这一平台能力。
     */
    fun zoneOffsetSeconds(epochMillis: Long): Int
}
