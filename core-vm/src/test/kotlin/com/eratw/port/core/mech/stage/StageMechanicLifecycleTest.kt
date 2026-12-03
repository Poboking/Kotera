package com.eratw.port.core.mech.stage

import com.eratw.port.core.mech.MechanicTier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull

/**
 * 机制壳层与生命周期：初始空态、互动事件喂入、未知角色快照、SPI 身份/持久段、同输入确定性。
 */
class StageMechanicLifecycleTest {

    @Test
    fun `初始快照为 STRANGER 且字段归零`() {
        val mech = StageMechanic()
        val snap = mech.snapshot(TEST_CHARA_A)
        assertEquals(RelationStage.STRANGER, snap.stage)
        assertEquals(0, snap.affection)
        assertEquals(0, snap.intimacy)
        assertEquals(0, snap.eventCount)
        assertEquals(0, snap.lastInteractionDay)
        assertEquals(0, snap.cooldownUntilDay)
        assertFalse(snap.exclusive)
        assertEquals(NO_PARTNER, snap.exclusivePartner)
    }

    @Test
    fun `互动事件经 onCharaEvent 计入事件计数`() {
        val mech = StageMechanic()
        val ctx = FakeStageContext()
        mech.onSessionStart(ctx)
        mech.onCharaEvent(ctx, TEST_CHARA_A, StageEvents.INTERACT)
        mech.onCharaEvent(ctx, TEST_CHARA_A, StageEvents.INTERACT)
        assertEquals(2, mech.snapshot(TEST_CHARA_A).eventCount)
    }

    @Test
    fun `snapshot 未知角色返回默认 STRANGER`() {
        val mech = StageMechanic()
        assertEquals(RelationStage.STRANGER, mech.snapshot(TEST_CHARA_C).stage)
    }

    @Test
    fun `SPI 身份与持久段`() {
        val mech = StageMechanic()
        assertEquals("mech.stage", mech.id)
        assertEquals("mech.stage.display", mech.displayKey)
        assertEquals(MechanicTier.STANDARD, mech.defaultTier)
        val section = mech.saveSection
        assertNotNull(section)
        assertEquals("mech.stage", section!!.sectionId)
        assertEquals(StageStore.PAYLOAD_VERSION, section.version)
    }

    @Test
    fun `同输入两实例快照一致（无 RNG 依赖，确定性）`() {
        val first = StageMechanic()
        val second = StageMechanic()
        listOf(first, second).forEach { mech ->
            feedTo(mech, TEST_CHARA_A, RelationStage.CRUSH)
            mech.demote(TEST_CHARA_A, "d", day = TEST_FAR_DAY)
        }
        assertEquals(first.snapshot(TEST_CHARA_A), second.snapshot(TEST_CHARA_A))
    }
}
