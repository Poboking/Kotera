package com.eratw.port.core.mech.stage

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * 持久段往返（CONTRACT-HIMERA-W2.md §0：机制状态走 MechanicSaveSection / 侧车 mech.bin）：
 * 全字段往返、独占注册表重建、空态往返、decode 替换语义、坏版本与截断字节 fail-closed。
 */
class StageSaveSectionTest {

    @Test
    fun `存档段往返保留全部状态并重建独占登记`() {
        val mech = StageMechanic()
        feedTo(mech, TEST_CHARA_A, RelationStage.LOVER, partner = TEST_PARTNER_7)
        val bytes = mech.saveSection.encode()

        val reloaded = StageMechanic()
        reloaded.saveSection.decode(bytes)

        assertEquals(mech.snapshot(TEST_CHARA_A), reloaded.snapshot(TEST_CHARA_A))
        // 独占注册表语义：partner -> 持有该伙伴的角色下标；A 持有伙伴 7。
        assertEquals(TEST_CHARA_A, reloaded.store.partnerHolder(TEST_PARTNER_7))

        // 独占注册表已重建：B 升到 CRUSH 后抢同一伙伴 7 必须被拒。
        feedTo(reloaded, TEST_CHARA_B, RelationStage.CRUSH)
        val conflict = reloaded.advance(TEST_CHARA_B, "b-lover", day = TEST_FAR_DAY, partner = TEST_PARTNER_7)
        assertTrue(conflict is StageAdvanceResult.Blocked)
        assertEquals(StageBlockReason.EXCLUSIVE_CONFLICT, (conflict as StageAdvanceResult.Blocked).blockReason)
    }

    @Test
    fun `空存档段往返为 STRANGER 空态`() {
        val bytes = StageMechanic().saveSection.encode()
        val reloaded = StageMechanic()
        reloaded.saveSection.decode(bytes)
        assertEquals(RelationStage.STRANGER, reloaded.snapshot(TEST_CHARA_A).stage)
        assertEquals(0, reloaded.snapshot(TEST_CHARA_A).eventCount)
    }

    @Test
    fun `decode 以读档内容替换旧账而不是合并`() {
        val mech = StageMechanic()
        feedTo(mech, TEST_CHARA_A, RelationStage.FRIEND)
        assertEquals(RelationStage.FRIEND, mech.stage(TEST_CHARA_A))

        val emptyBytes = StageMechanic().saveSection.encode()
        mech.saveSection.decode(emptyBytes)
        assertEquals(RelationStage.STRANGER, mech.stage(TEST_CHARA_A))
    }

    @Test
    fun `不支持的段版本 fail-closed 抛异常`() {
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { it.writeInt(TEST_BAD_VERSION) }
        assertFailsWith<IllegalArgumentException> {
            StageMechanic().saveSection.decode(out.toByteArray())
        }
    }

    @Test
    fun `截断字节 fail-closed 抛 EOFException`() {
        assertFailsWith<java.io.EOFException> {
            StageMechanic().saveSection.decode(ByteArray(TEST_TRUNCATED_LEN))
        }
    }

    private companion object {
        const val TEST_BAD_VERSION: Int = 99
    }
}
