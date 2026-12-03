package com.eratw.port.core.lineage.growth

import com.eratw.port.core.lineage.LineageEvents
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 判据②：四里程碑只抛一次。
 *
 * - day 6→7→8 连续推进后 born / 抓周各一次；
 * - day 29→30→31 种族觉醒一次；
 * - day 43→44→45 撞见 / 成人礼各一次；
 * - 重放同一天（含回退目标日）不得重复抛。
 * 语义出处：`CONTRACT-HIMERA-W3` §2-L3.1（契约 §2，无 C# 锚）。
 */
class GrowthMilestoneOnceTest {

    @Test
    fun 抓周day7在6到8推进中只抛一次且born一次() {
        val sink = RecordingGrowthSink()
        val processor = GrowthProcessor(sink)
        processor.register(CHARA_A, BIRTH_DAY)

        processor.advanceTo(CHARA_A, DAY_SIX)
        processor.advanceTo(CHARA_A, DAY_SEVEN)
        processor.advanceTo(CHARA_A, DAY_EIGHT)

        assertEquals(ONE, sink.count(LineageEvents.BORN))
        assertEquals(ONE, sink.count(GrowthMilestone.ZHUAZHOU.eventId))
        assertEquals(listOf(DAY_SEVEN), sink.args(GrowthMilestone.ZHUAZHOU.eventId))

        // 重放同一天 / 回退目标日：幂等 no-op，不重复抛。
        processor.advanceTo(CHARA_A, DAY_EIGHT)
        processor.advanceTo(CHARA_A, DAY_SEVEN)
        processor.advanceTo(CHARA_A, DAY_SIX)
        assertEquals(ONE, sink.count(LineageEvents.BORN))
        assertEquals(ONE, sink.count(GrowthMilestone.ZHUAZHOU.eventId))
    }

    @Test
    fun 种族觉醒day30在29到31推进中只抛一次() {
        val sink = RecordingGrowthSink()
        val processor = GrowthProcessor(sink)
        processor.register(CHARA_B, BIRTH_DAY)

        processor.advanceTo(CHARA_B, DAY_TWENTY_NINE)
        processor.advanceTo(CHARA_B, DAY_THIRTY)
        processor.advanceTo(CHARA_B, DAY_THIRTY_ONE)

        assertEquals(ONE, sink.count(GrowthMilestone.RACE_AWAKENING.eventId))
        assertEquals(listOf(DAY_THIRTY), sink.args(GrowthMilestone.RACE_AWAKENING.eventId))
        // 跨档补齐时抓周也只在 day7 抛一次。
        assertEquals(ONE, sink.count(GrowthMilestone.ZHUAZHOU.eventId))

        processor.advanceTo(CHARA_B, DAY_THIRTY)
        processor.advanceTo(CHARA_B, DAY_THIRTY_ONE)
        assertEquals(ONE, sink.count(GrowthMilestone.RACE_AWAKENING.eventId))
    }

    @Test
    fun 撞见day44与成人礼day45在43到45推进中各抛一次() {
        val sink = RecordingGrowthSink()
        val processor = GrowthProcessor(sink)
        processor.register(CHARA_C, BIRTH_DAY)

        processor.advanceTo(CHARA_C, DAY_FORTY_THREE)
        processor.advanceTo(CHARA_C, DAY_FORTY_FOUR)
        assertEquals(ONE, sink.count(GrowthMilestone.ENCOUNTER.eventId))
        assertEquals(listOf(DAY_FORTY_FOUR), sink.args(GrowthMilestone.ENCOUNTER.eventId))
        assertEquals(ZERO, sink.count(GrowthMilestone.COMING_OF_AGE.eventId))

        processor.advanceTo(CHARA_C, DAY_FORTY_FIVE)
        assertEquals(ONE, sink.count(GrowthMilestone.COMING_OF_AGE.eventId))
        assertEquals(listOf(DAY_FORTY_FIVE), sink.args(GrowthMilestone.COMING_OF_AGE.eventId))

        processor.advanceTo(CHARA_C, DAY_FORTY_FIVE)
        processor.advanceTo(CHARA_C, DAY_FORTY_FOUR)
        assertEquals(ONE, sink.count(GrowthMilestone.ENCOUNTER.eventId))
        assertEquals(ONE, sink.count(GrowthMilestone.COMING_OF_AGE.eventId))
    }

    @Test
    fun 全程0到60四里程碑与born各一次且重放不重复() {
        val sink = RecordingGrowthSink()
        val processor = GrowthProcessor(sink)
        processor.register(CHARA_D, BIRTH_DAY)

        processor.advanceTo(CHARA_D, DAY_SIXTY)

        assertEquals(ONE, sink.count(LineageEvents.BORN))
        assertEquals(ONE, sink.count(GrowthMilestone.ZHUAZHOU.eventId))
        assertEquals(ONE, sink.count(GrowthMilestone.RACE_AWAKENING.eventId))
        assertEquals(ONE, sink.count(GrowthMilestone.ENCOUNTER.eventId))
        assertEquals(ONE, sink.count(GrowthMilestone.COMING_OF_AGE.eventId))
        assertEquals(listOf(DAY_SEVEN), sink.args(GrowthMilestone.ZHUAZHOU.eventId))
        assertEquals(listOf(DAY_THIRTY), sink.args(GrowthMilestone.RACE_AWAKENING.eventId))
        assertEquals(listOf(DAY_FORTY_FOUR), sink.args(GrowthMilestone.ENCOUNTER.eventId))
        assertEquals(listOf(DAY_FORTY_FIVE), sink.args(GrowthMilestone.COMING_OF_AGE.eventId))

        // 阶段跃迁事件：15 / 30 / 45 三次（婴儿起点不抛）。
        assertEquals(STAGE_TRANSITIONS, sink.count(LineageEvents.STAGE))

        processor.advanceTo(CHARA_D, DAY_SIXTY)
        processor.advanceTo(CHARA_D, DAY_FIFTY_NINE)
        assertEquals(ONE, sink.count(GrowthMilestone.COMING_OF_AGE.eventId))
        assertEquals(ONE, sink.count(LineageEvents.BORN))
    }

    private companion object {
        const val CHARA_A: Int = 1
        const val CHARA_B: Int = 2
        const val CHARA_C: Int = 3
        const val CHARA_D: Int = 4
        const val BIRTH_DAY: Int = 0
        const val DAY_SIX: Int = 6
        const val DAY_SEVEN: Int = 7
        const val DAY_EIGHT: Int = 8
        const val DAY_TWENTY_NINE: Int = 29
        const val DAY_THIRTY: Int = 30
        const val DAY_THIRTY_ONE: Int = 31
        const val DAY_FORTY_THREE: Int = 43
        const val DAY_FORTY_FOUR: Int = 44
        const val DAY_FORTY_FIVE: Int = 45
        const val DAY_FIFTY_NINE: Int = 59
        const val DAY_SIXTY: Int = 60
        const val ZERO: Int = 0
        const val ONE: Int = 1
        const val STAGE_TRANSITIONS: Int = 3
    }
}
