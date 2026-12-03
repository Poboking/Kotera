package com.eratw.port.core.lineage.growth

import com.eratw.port.core.lineage.LineageStage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 判据⑤：跨档续算。从 day30 快照经**真实序列化往返**读档，推进到 day60，
 * 逐日断言阶段 / 向量 / 里程碑计数，并与一条未中断的参照进程逐天比对。
 * 语义出处：`CONTRACT-HIMERA-W3` §2-L3.1（契约 §2，无 C# 锚）。
 */
class GrowthSaveContinuationTest {

    @Test
    fun day30快照序列化读档后续算到day60逐日一致() {
        val pair = buildRestoredAtDay30()
        assertDay30Snapshot(pair.restored)

        for (day in DAY_THIRTY_ONE..DAY_SIXTY) {
            pair.restored.advanceTo(CHARA, day)
            pair.reference.advanceTo(CHARA, day)
            assertContinuationDay(pair.restored, pair.reference, day)
        }

        assertFinalDay60(pair.restored, pair.sink)
        assertSecondRoundTrip(pair.restored)
    }

    private fun buildRestoredAtDay30(): RestoredPair {
        val original = GrowthProcessor(RecordingGrowthSink())
        original.register(CHARA, BIRTH_DAY)
        original.advanceTo(CHARA, DAY_THIRTY)
        val bytes = original.encodePayload()
        assertTrue(bytes.isNotEmpty(), "day30 快照字节不应为空")

        val restoredSink = RecordingGrowthSink()
        val restored = GrowthProcessor.decodePayload(bytes, restoredSink)

        val reference = GrowthProcessor(RecordingGrowthSink())
        reference.register(CHARA, BIRTH_DAY)
        reference.advanceTo(CHARA, DAY_THIRTY)
        return RestoredPair(restored, reference, restoredSink)
    }

    private fun assertDay30Snapshot(processor: GrowthProcessor) {
        val state = processor.stateOf(CHARA)
        assertEquals(DAY_THIRTY, state.lastDay)
        assertEquals(LineageStage.MAIDEN, state.stage)
        assertEquals(GrowthVector(VEC30_BODY, VEC30_MIND, VEC30_CHARM), state.vector)
        assertFalse(state.adult, "day30 尚未成人礼")
        assertEquals(setOf(DAY_SEVEN, DAY_THIRTY), state.firedMilestones)
    }

    private fun assertContinuationDay(restored: GrowthProcessor, reference: GrowthProcessor, day: Int) {
        val actual = restored.stateOf(CHARA)
        val expected = reference.stateOf(CHARA)
        assertEquals(expected, actual, "day$day 读档续算状态应与未中断参照逐字段一致")
        assertEquals(GrowthProcessor.stageFor(day), actual.stage, "day$day 阶段映射错误")
        assertEquals(expectedMilestoneCount(day), actual.firedMilestones.size, "day$day 里程碑计数错误")
        if (day == DAY_FORTY_FOUR) {
            assertEquals(GrowthVector(VEC44_BODY, VEC44_MIND, VEC44_CHARM), actual.vector)
        }
    }

    private fun assertFinalDay60(processor: GrowthProcessor, sink: RecordingGrowthSink) {
        val state = processor.stateOf(CHARA)
        assertEquals(DAY_SIXTY, state.lastDay)
        assertEquals(LineageStage.ADULT, state.stage)
        assertEquals(GrowthVector(VEC60_BODY, VEC60_MIND, VEC60_CHARM), state.vector)
        assertTrue(state.adult, "day60 应已成年")
        assertEquals(
            setOf(DAY_SEVEN, DAY_THIRTY, DAY_FORTY_FOUR, DAY_FORTY_FIVE),
            state.firedMilestones,
        )
        // 读档后不重放 day7/day30；只补抛 day44/day45 各一次。
        assertEquals(ZERO, sink.count(GrowthMilestone.ZHUAZHOU.eventId))
        assertEquals(ZERO, sink.count(GrowthMilestone.RACE_AWAKENING.eventId))
        assertEquals(ONE, sink.count(GrowthMilestone.ENCOUNTER.eventId))
        assertEquals(ONE, sink.count(GrowthMilestone.COMING_OF_AGE.eventId))
    }

    private fun assertSecondRoundTrip(processor: GrowthProcessor) {
        val bytes = processor.encodePayload()
        val decoded = GrowthProcessor.decodePayload(bytes, RecordingGrowthSink())
        assertEquals(processor.stateOf(CHARA), decoded.stateOf(CHARA), "day60 二次序列化往返应稳定")
    }

    private fun expectedMilestoneCount(day: Int): Int = when {
        day >= DAY_FORTY_FIVE -> MILESTONE_TOTAL
        day >= DAY_FORTY_FOUR -> MILESTONE_THREE
        day >= DAY_THIRTY -> MILESTONE_TWO
        day >= DAY_SEVEN -> MILESTONE_ONE
        else -> ZERO
    }

    private class RestoredPair(
        val restored: GrowthProcessor,
        val reference: GrowthProcessor,
        val sink: RecordingGrowthSink,
    )

    private companion object {
        const val CHARA: Int = 7
        const val BIRTH_DAY: Int = 0
        const val DAY_SEVEN: Int = 7
        const val DAY_THIRTY: Int = 30
        const val DAY_THIRTY_ONE: Int = 31
        const val DAY_FORTY_FOUR: Int = 44
        const val DAY_FORTY_FIVE: Int = 45
        const val DAY_SIXTY: Int = 60
        const val VEC30_BODY: Int = 44
        const val VEC30_MIND: Int = 45
        const val VEC30_CHARM: Int = 31
        const val VEC44_BODY: Int = 58
        const val VEC44_MIND: Int = 59
        const val VEC44_CHARM: Int = 59
        const val VEC60_BODY: Int = 74
        const val VEC60_MIND: Int = 75
        const val VEC60_CHARM: Int = 75
        const val ZERO: Int = 0
        const val ONE: Int = 1
        const val MILESTONE_ONE: Int = 1
        const val MILESTONE_TWO: Int = 2
        const val MILESTONE_THREE: Int = 3
        const val MILESTONE_TOTAL: Int = 4
    }
}
