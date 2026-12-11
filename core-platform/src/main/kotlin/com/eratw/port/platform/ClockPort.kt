package com.eratw.port.platform

interface ClockPort {
    fun nowMillis(): Long
    fun nowNanos(): Long
    fun sleepMillis(ms: Long)
}
