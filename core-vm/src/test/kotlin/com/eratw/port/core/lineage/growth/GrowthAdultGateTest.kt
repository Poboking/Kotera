package com.eratw.port.core.lineage.growth

import com.eratw.port.core.lineage.LineageStage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 判据④：成人礼事件之前 `adult = false`（供 M2/M5 成年前置）；day45 事件后 true。
 * 语义出处：`CONTRACT-HIMERA-W3` §2-L3.1（契约 §2，无 C# 锚）。
 */
class GrowthAdultGateTest {

    @Test
    fun day44仍未成年day45成人礼后成年() {
        val sink = RecordingGrowthSink()
        val processor = GrowthProcessor(sink)
        processor.register(CHARA, BIRTH_DAY)

        processor.advanceTo(CHARA, DAY_FORTY_THREE)
        assertFalse(processor.isAdult(CHARA), "day43 不应成年")

        processor.advanceTo(CHARA, DAY_FORTY_FOUR)
        // day44 已抛「撞见」，但成人礼未到：adult 必须仍为 false（反例构造点）。
        assertFalse(processor.isAdult(CHARA), "day44 成人礼之前 adult 必须为 false")
        assertEquals(LineageStage.MAIDEN, processor.stageOf(CHARA))
        assertEquals(ONE, sink.count(GrowthMilestone.ENCOUNTER.eventId))
        assertEquals(ZERO, sink.count(GrowthMilestone.COMING_OF_AGE.eventId))

        processor.advanceTo(CHARA, DAY_FORTY_FIVE)
        assertTrue(processor.isAdult(CHARA), "day45 成人礼事件后 adult 必须为 true")
        assertEquals(LineageStage.ADULT, processor.stageOf(CHARA))
        assertEquals(ONE, sink.count(GrowthMilestone.COMING_OF_AGE.eventId))
    }

    @Test
    fun 跳日推进到45也会补抛成人礼并置成年() {
        val sink = RecordingGrowthSink()
        val processor = GrowthProcessor(sink)
        processor.register(CHARA, BIRTH_DAY)

        // 从 day43 直接跳到 day46：循环补齐 day44/day45，成人礼不漏。
        processor.advanceTo(CHARA, DAY_FORTY_THREE)
        processor.advanceTo(CHARA, DAY_FORTY_SIX)

        assertTrue(processor.isAdult(CHARA))
        assertEquals(ONE, sink.count(GrowthMilestone.ENCOUNTER.eventId))
        assertEquals(ONE, sink.count(GrowthMilestone.COMING_OF_AGE.eventId))
    }

    private companion object {
        const val CHARA: Int = 1
        const val BIRTH_DAY: Int = 0
        const val DAY_FORTY_THREE: Int = 43
        const val DAY_FORTY_FOUR: Int = 44
        const val DAY_FORTY_FIVE: Int = 45
        const val DAY_FORTY_SIX: Int = 46
        const val ZERO: Int = 0
        const val ONE: Int = 1
    }
}
