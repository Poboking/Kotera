package com.eratw.port.core.mech.exposure

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 判据② 打断后状态一致 + 判据③ 场景结束全清零。
 * 打断 = endScene 后重开，或场景进行中重入 beginScene；结束 = endScene。
 */
class ExposureSceneLifecycleTest {

    @Test
    fun `打断后重开_旧暴露与caught标记不残留_首tick与新实例一致`() {
        val config = ExposureConfig(
            privacyScores = mapOf(PLACE to SCORE_HIGH),
            catchThreshold = CATCH_THRESHOLD_HIGH,
        )
        val interrupted = newMechanic(config = config, rng = FixedRng(ZERO))
        interrupted.beginScene(PLACE, listOf(ACTOR), listOf(WITNESS_A))
        interrupted.tick(ACTOR, INTENSITY, TICK_ID)
        interrupted.tick(ACTOR, INTENSITY, TICK_ID_2)
        assertTrue(interrupted.exposureOf(ACTOR) > ZERO)

        interrupted.endScene()

        assertEquals(ZERO, interrupted.exposureOf(ACTOR))
        assertFalse(interrupted.caught())
        assertEquals(emptyList<Int>(), interrupted.resolveWitnesses())
        assertNull(interrupted.lastCaughtRecord())

        // 重开同场景：首 tick 与全新实例逐值一致。
        interrupted.beginScene(PLACE, listOf(ACTOR), listOf(WITNESS_A))
        val restartedFirst = interrupted.tick(ACTOR, INTENSITY, TICK_ID)

        val fresh = newMechanic(config = config, rng = FixedRng(ZERO))
        fresh.beginScene(PLACE, listOf(ACTOR), listOf(WITNESS_A))
        val freshFirst = fresh.tick(ACTOR, INTENSITY, TICK_ID)

        assertEquals(freshFirst, restartedFirst)
        assertEquals(FIRST_TICK_FLOOR, restartedFirst)
    }

    @Test
    fun `场景进行中重入beginScene_旧场景状态清空`() {
        val m = newMechanic(rng = FixedRng(ZERO))
        m.beginScene(PLACE, listOf(ACTOR), listOf(WITNESS_A))
        m.tick(ACTOR, INTENSITY, TICK_ID)

        m.beginScene(PLACE_HIGH, listOf(WITNESS_B), listOf(WITNESS_C))

        assertEquals(ZERO, m.exposureOf(ACTOR))
        assertEquals(listOf(WITNESS_C), m.resolveWitnesses())
        assertFalse(m.caught())
        assertNull(m.lastCaughtRecord())
    }

    @Test
    fun `endScene_全部瞬时态清零_再tick抛异常_可重新begin`() {
        val ctx = RecordingContext()
        val m = newMechanic(
            config = ExposureConfig(privacyScores = mapOf(PLACE to SCORE_FULL)),
            ctx = ctx,
        )
        m.beginScene(PLACE, listOf(ACTOR), listOf(WITNESS_A, WITNESS_B))
        m.tick(ACTOR, INTENSITY, TICK_ID)
        m.tick(ACTOR, INTENSITY, TICK_ID_2)
        assertTrue(m.caught())
        assertEquals(ONE_INT, ctx.emits.size)

        m.endScene()

        assertEquals(ZERO, m.exposureOf(ACTOR))
        assertFalse(m.caught())
        assertEquals(emptyList<Int>(), m.resolveWitnesses())
        assertNull(m.lastCaughtRecord())
        assertFailsWith<IllegalStateException> { m.tick(ACTOR, INTENSITY, TICK_ID) }

        // 结束后可正常开新场景。
        m.beginScene(PLACE, listOf(ACTOR), emptyList())
        assertEquals(FIRST_TICK_FLOOR, m.tick(ACTOR, INTENSITY, TICK_ID))
    }
}
