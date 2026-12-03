package com.eratw.port.core.mech.stage

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 判据②：门控关态（空表）= 全放行；非空表按 comId 最低阶段拦截，未登记 comId 不限制。
 */
class StageGateTableTest {

    @Test
    fun `空表关态对任意阶段与 comId 全放行`() {
        val table = StageGateTable.EMPTY
        for (stage in RelationStage.entries) {
            assertTrue(table.allows(stage, "ANY_COM"))
            assertTrue(table.allows(stage, "COMF460"))
        }
        assertTrue(StageGateTable.of().allows(RelationStage.STRANGER, "X"))
    }

    @Test
    fun `已登记 comId 按最低阶段拦截`() {
        val table = StageGateTable.of("COMF460" to RelationStage.FRIEND)
        assertFalse(table.allows(RelationStage.STRANGER, "COMF460"))
        assertFalse(table.allows(RelationStage.ACQUAINTANCE, "COMF460"))
        assertTrue(table.allows(RelationStage.FRIEND, "COMF460"))
        assertTrue(table.allows(RelationStage.CRUSH, "COMF460"))
        assertTrue(table.allows(RelationStage.LOVER, "COMF460"))
        assertTrue(table.allows(RelationStage.BONDED, "COMF460"))
    }

    @Test
    fun `未登记 comId 不限制`() {
        val table = StageGateTable.of("COMF460" to RelationStage.FRIEND)
        assertTrue(table.allows(RelationStage.STRANGER, "OTHER_COM"))
        assertTrue(table.allows(RelationStage.STRANGER, "COMF999"))
    }

    @Test
    fun `mechanic canUse 接线门控表`() {
        val table = StageGateTable.of("COMF460" to RelationStage.FRIEND)
        val mech = StageMechanic(gateTable = table)
        assertFalse(mech.canUse(TEST_CHARA_A, "COMF460"))
        assertTrue(mech.canUse(TEST_CHARA_A, "OTHER_COM"))

        feedTo(mech, TEST_CHARA_A, RelationStage.FRIEND)
        assertTrue(mech.canUse(TEST_CHARA_A, "COMF460"))
    }
}
