package com.kotera.port.core.async

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class EngineClockTest {

    @Test
    fun `虚拟时钟只向前且同步推进帧号`() {
        val clock = VirtualClock(startMs = 500L)
        assertEquals(500L, clock.nowMs())
        assertEquals(0L, clock.frameIndex)

        clock.advance(16L)
        clock.advance(16L)

        assertEquals(532L, clock.nowMs())
        assertEquals(532L * 1_000_000L, clock.nowNanos())
        assertEquals(2L, clock.frameIndex)
    }

    @Test
    fun `生产时钟随时间单调不减且帧号由 tick 推进`() {
        val clock = SystemEngineClock()
        val first = clock.nowNanos()
        val second = clock.nowNanos()
        assertTrue(second >= first, "单调时钟倒退：$first -> $second")

        clock.tick()
        clock.tick()
        assertEquals(2L, clock.frameIndex)
    }

    @Test
    fun `虚拟时钟拒绝倒流`() {
        val clock = VirtualClock()
        var rejected = false
        try {
            clock.advance(-1L)
        } catch (expected: IllegalArgumentException) {
            rejected = true
        }
        assertTrue(rejected, "负增量应被拒绝")
    }
}
