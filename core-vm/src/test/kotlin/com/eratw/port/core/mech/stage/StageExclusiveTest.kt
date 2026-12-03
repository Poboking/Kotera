package com.eratw.port.core.mech.stage

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 判据③：独占冲突不静默——他人抢占同一伙伴、已独占者改投他人都返回结构化
 * [StageBlockReason.EXCLUSIVE_CONFLICT] 且状态不变；降阶离开独占阶段后释放登记。
 */
class StageExclusiveTest {

    @Test
    fun `独占冲突：他人抢占同一伙伴与改投他人均被结构化拒绝`() {
        val mech = StageMechanic()
        feedTo(mech, TEST_CHARA_A, RelationStage.LOVER, partner = TEST_PARTNER_7)
        assertEquals(RelationStage.LOVER, mech.stage(TEST_CHARA_A))
        assertTrue(mech.snapshot(TEST_CHARA_A).exclusive)
        assertEquals(TEST_PARTNER_7, mech.snapshot(TEST_CHARA_A).exclusivePartner)

        // B 升到 CRUSH（非独占阶），下一步 LOVER 与 A 抢同一伙伴 7。
        feedAxes(mech, TEST_CHARA_B)
        var day = TEST_START_DAY
        repeat(TEST_REPEAT_THREE) {
            val up = mech.advance(TEST_CHARA_B, "b-up", day = day, partner = TEST_PARTNER_7)
            assertTrue(up.ok, "B 前置升阶应成功：$up")
            day += TEST_DAY_STEP
        }
        assertEquals(RelationStage.CRUSH, mech.stage(TEST_CHARA_B))

        val conflict = mech.advance(TEST_CHARA_B, "b-lover", day = day, partner = TEST_PARTNER_7)
        assertTrue(conflict is StageAdvanceResult.Blocked)
        assertEquals(StageBlockReason.EXCLUSIVE_CONFLICT, (conflict as StageAdvanceResult.Blocked).blockReason)
        assertEquals(RelationStage.CRUSH, mech.stage(TEST_CHARA_B))

        // A 已独占 7，改投伙伴 8 同样被拒（不允许静默换伴）。
        val switch = mech.advanceTo(
            TEST_CHARA_A, RelationStage.BONDED, "switch",
            day = TEST_FAR_DAY, partner = TEST_PARTNER_8,
        )
        assertTrue(switch is StageAdvanceResult.Blocked)
        assertEquals(StageBlockReason.EXCLUSIVE_CONFLICT, (switch as StageAdvanceResult.Blocked).blockReason)
        assertEquals(RelationStage.LOVER, mech.stage(TEST_CHARA_A))

        // 同一伙伴 7 继续升 BONDED 放行。
        val same = mech.advanceTo(
            TEST_CHARA_A, RelationStage.BONDED, "same",
            day = TEST_FAR_DAY + 1, partner = TEST_PARTNER_7,
        )
        assertTrue(same.ok)
        assertEquals(RelationStage.BONDED, mech.stage(TEST_CHARA_A))
    }

    @Test
    fun `降阶离开独占阶段后释放伙伴，他人可接管`() {
        val mech = StageMechanic()
        feedTo(mech, TEST_CHARA_A, RelationStage.LOVER, partner = TEST_PARTNER_7)

        val demoted = mech.demote(TEST_CHARA_A, "break", day = TEST_FAR_DAY)
        assertTrue(demoted.ok)
        assertEquals(RelationStage.CRUSH, mech.stage(TEST_CHARA_A))
        assertFalse(mech.snapshot(TEST_CHARA_A).exclusive)
        assertEquals(NO_PARTNER, mech.snapshot(TEST_CHARA_A).exclusivePartner)

        val b = feedTo(mech, TEST_CHARA_B, RelationStage.LOVER, partner = TEST_PARTNER_7)
        assertEquals(RelationStage.LOVER, mech.stage(TEST_CHARA_B))
        assertEquals(TEST_PARTNER_7, mech.snapshot(TEST_CHARA_B).exclusivePartner)
        assertTrue(b > 0)
    }
}
