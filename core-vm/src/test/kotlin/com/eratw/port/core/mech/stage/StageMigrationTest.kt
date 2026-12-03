package com.eratw.port.core.mech.stage

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 判据①迁移矩阵（正 / 负 / 越级 / 冷却中）与判据④降阶钳制、零互动衰减。
 */
class StageMigrationTest {

    @Test
    fun `正迁移：六阶逐级升满且每次只升一阶`() {
        val mech = StageMechanic()
        feedTo(mech, TEST_CHARA_A, RelationStage.BONDED)
        assertEquals(RelationStage.BONDED, mech.stage(TEST_CHARA_A))

        val step = StageMechanic()
        feedAxes(step, TEST_CHARA_A)
        val expected = listOf(
            RelationStage.ACQUAINTANCE,
            RelationStage.FRIEND,
            RelationStage.CRUSH,
            RelationStage.LOVER,
            RelationStage.BONDED,
        )
        val reached = mutableListOf<RelationStage>()
        var day = TEST_START_DAY
        repeat(expected.size) {
            val result = step.advance(TEST_CHARA_A, "up", day = day)
            assertTrue(result.ok, "第 ${it + 1} 次升阶应成功：$result")
            reached.add(step.stage(TEST_CHARA_A))
            day += TEST_DAY_STEP
        }
        assertEquals(expected, reached)
    }

    @Test
    fun `负迁移：逐级降阶`() {
        val mech = StageMechanic()
        feedTo(mech, TEST_CHARA_A, RelationStage.LOVER)
        assertEquals(RelationStage.LOVER, mech.stage(TEST_CHARA_A))

        val first = mech.demote(TEST_CHARA_A, "break", day = TEST_FAR_DAY)
        assertTrue(first.ok)
        assertEquals(RelationStage.CRUSH, mech.stage(TEST_CHARA_A))

        val second = mech.demote(TEST_CHARA_A, "break", day = TEST_FAR_DAY + 1)
        assertTrue(second.ok)
        assertEquals(RelationStage.FRIEND, mech.stage(TEST_CHARA_A))
    }

    @Test
    fun `越级请求被拒且不跳级，富余阈值也只升一阶`() {
        val mech = StageMechanic()
        feedAxes(mech, TEST_CHARA_A)

        val skip = mech.advanceTo(TEST_CHARA_A, RelationStage.FRIEND, "skip", day = TEST_START_DAY)
        assertTrue(skip is StageAdvanceResult.Blocked)
        assertEquals(StageBlockReason.SKIP_LEVEL, (skip as StageAdvanceResult.Blocked).blockReason)
        assertEquals(RelationStage.STRANGER, mech.stage(TEST_CHARA_A))

        val one = mech.advance(TEST_CHARA_A, "one", day = TEST_START_DAY)
        assertTrue(one.ok)
        assertEquals(RelationStage.ACQUAINTANCE, mech.stage(TEST_CHARA_A))
    }

    @Test
    fun `冷却中升阶被拒，冷却结束后放行`() {
        val mech = StageMechanic()
        feedAxes(mech, TEST_CHARA_A)

        val first = mech.advance(TEST_CHARA_A, "d1", day = TEST_START_DAY)
        assertTrue(first.ok)
        assertEquals(RelationStage.ACQUAINTANCE, mech.stage(TEST_CHARA_A))

        val blocked = mech.advance(TEST_CHARA_A, "d2", day = TEST_START_DAY + 1)
        assertTrue(blocked is StageAdvanceResult.Blocked)
        assertEquals(StageBlockReason.COOLDOWN, (blocked as StageAdvanceResult.Blocked).blockReason)
        assertEquals(RelationStage.ACQUAINTANCE, mech.stage(TEST_CHARA_A))

        val allowedDay = TEST_START_DAY + mech.config.advanceCooldownDays
        val allowed = mech.advance(TEST_CHARA_A, "d3", day = allowedDay)
        assertTrue(allowed.ok)
        assertEquals(RelationStage.FRIEND, mech.stage(TEST_CHARA_A))
    }

    @Test
    fun `阈值不足拒绝并列出缺失轴`() {
        val mech = StageMechanic()
        val result = mech.advance(TEST_CHARA_A, "no-feed", day = TEST_START_DAY)
        assertTrue(result is StageAdvanceResult.Blocked)
        val blocked = result as StageAdvanceResult.Blocked
        assertEquals(StageBlockReason.THRESHOLD_NOT_MET, blocked.blockReason)
        assertTrue(blocked.missing.contains(StageAxis.AFFECTION))
        assertTrue(blocked.missing.contains(StageAxis.INTIMACY))
        assertTrue(blocked.missing.contains(StageAxis.EVENT_COUNT))
        assertEquals(RelationStage.STRANGER, mech.stage(TEST_CHARA_A))
    }

    @Test
    fun `降阶钳制在 STRANGER 不越界`() {
        val mech = StageMechanic()
        repeat(TEST_REPEAT_THREE) {
            val result = mech.demote(TEST_CHARA_A, "floor", day = TEST_FAR_DAY)
            assertTrue(result is StageDemoteResult.Blocked)
            assertEquals(StageBlockReason.AT_FLOOR, (result as StageDemoteResult.Blocked).blockReason)
        }
        assertEquals(RelationStage.STRANGER, mech.stage(TEST_CHARA_A))
        assertEquals(0, mech.snapshot(TEST_CHARA_A).stage.ordinal)
    }

    @Test
    fun `长期零互动衰减：到点降一阶，触底后不再降`() {
        val mech = StageMechanic()
        val finalDay = feedTo(mech, TEST_CHARA_A, RelationStage.FRIEND)
        val ctx = FakeStageContext(day = finalDay)
        mech.onSessionStart(ctx)

        val decayDay1 = finalDay + mech.config.idleDecayDays
        mech.onDayTick(ctx, decayDay1)
        assertEquals(RelationStage.ACQUAINTANCE, mech.stage(TEST_CHARA_A))

        val decayDay2 = decayDay1 + mech.config.idleDecayDays
        mech.onDayTick(ctx, decayDay2)
        assertEquals(RelationStage.STRANGER, mech.stage(TEST_CHARA_A))

        mech.onDayTick(ctx, decayDay2 + TEST_FAR_DAY)
        assertEquals(RelationStage.STRANGER, mech.stage(TEST_CHARA_A))

        assertTrue(ctx.emitted.any { it.first == StageEvents.DEMOTED })
    }

    @Test
    fun `advanceTo 负向目标被拒，降阶走 demote`() {
        val mech = StageMechanic()
        feedTo(mech, TEST_CHARA_A, RelationStage.FRIEND)
        val result = mech.advanceTo(TEST_CHARA_A, RelationStage.STRANGER, "down", day = TEST_FAR_DAY)
        assertTrue(result is StageAdvanceResult.Blocked)
        assertEquals(StageBlockReason.SKIP_LEVEL, (result as StageAdvanceResult.Blocked).blockReason)
        assertEquals(RelationStage.FRIEND, mech.stage(TEST_CHARA_A))
    }
}
