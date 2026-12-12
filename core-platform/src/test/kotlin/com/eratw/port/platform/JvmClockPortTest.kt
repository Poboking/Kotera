package com.eratw.port.platform

import com.eratw.port.platform.jvm.JvmClockPort
import org.junit.jupiter.api.Test
import kotlin.test.assertTrue

class JvmClockPortTest {

    private val clock = JvmClockPort()

    @Test
    fun `nowNanos 单调不减`() {
        val first = clock.nowNanos()
        clock.sleepMillis(20)
        val second = clock.nowNanos()
        assertTrue(second >= first, "nanoTime 必须单调：$first -> $second")
    }

    @Test
    fun `nowMillis 为正且 sleep 后前进`() {
        val first = clock.nowMillis()
        clock.sleepMillis(20)
        val second = clock.nowMillis()
        assertTrue(second >= first)
        assertTrue(first > 0L)
    }
}
