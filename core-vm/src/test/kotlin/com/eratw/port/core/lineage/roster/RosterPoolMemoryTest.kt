package com.eratw.port.core.lineage.roster

import com.eratw.port.core.lineage.LineageNode
import com.eratw.port.core.lineage.LineageStage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 冷态稀疏内存估算判据（CONTRACT-HIMERA-W3 §2-L1.1 判据③）。
 *
 * 固定公式见 [RosterSparseMemory] KDoc：每条冷态 = 65 + 4n 字节（n=双亲数），
 * n≤2 单条 ≤73 B；340 条最坏 24,820 B < 64 KiB 上限。
 */
class RosterPoolMemoryTest {

    private companion object {
        const val COLD_ENTRIES = 340
        const val CHILDREN = 400
        const val HOT_CAP = 60
        const val WORST_CASE_BYTES = 24_820L
        const val WORST_CASE_BASE_ID = 1000
        const val MEM_SEED_MULTIPLIER = 131L
        const val LCG_ROUNDS = 500
        const val LCG_SEED0 = 42L
    }

    private fun node(id: Int, parents: List<Int>): LineageNode = LineageNode(
        id = id,
        parentIds = parents,
        birthDay = id * 3,
        stage = LineageStage.ADULT,
        seed = id.toLong() * MEM_SEED_MULTIPLIER,
    )

    @Test
    fun `固定公式 双亲数 0 1 2 分别为 65 69 73 字节`() {
        assertEquals(65L, RosterSparseMemory.entryBytes(node(1, emptyList())))
        assertEquals(69L, RosterSparseMemory.entryBytes(node(2, listOf(1))))
        assertEquals(73L, RosterSparseMemory.entryBytes(node(3, listOf(1, 2))))
        assertEquals(73, RosterSparseMemory.MAX_COLD_ENTRY_BYTES)
    }

    @Test
    fun `340 条冷态最坏估算低于 64KiB 上限`() {
        val worstCase = (1..COLD_ENTRIES).map { node(WORST_CASE_BASE_ID + it, listOf(1, 2)) }
        val estimated = RosterSparseMemory.estimate(worstCase)
        assertEquals(COLD_ENTRIES.toLong() * 73L, estimated)
        assertEquals(WORST_CASE_BYTES, estimated)
        assertTrue(estimated < RosterSparseMemory.COLD_MEMORY_LIMIT_BYTES)
        assertEquals(64L * 1024L, RosterSparseMemory.COLD_MEMORY_LIMIT_BYTES)
    }

    @Test
    fun `400子嗣热60冷340 稳态池冷态估算等于稀疏节点之和且不随热态字段膨胀`() {
        val pool = buildTestPool(capacityHot = HOT_CAP, capacityCold = COLD_ENTRIES)
        pool.register(rosterTestNode(1))
        pool.register(rosterTestNode(2))
        for (id in 3..CHILDREN) pool.register(rosterTestNode(id))

        // 注水 1..60：热 60，冷 61..400 共 340 条。
        for (id in 1..HOT_CAP) pool.hydrate(id)
        assertEquals(HOT_CAP, pool.hotSize)
        assertEquals(COLD_ENTRIES, pool.coldSize)

        val expectedColdBytes = (HOT_CAP + 1..CHILDREN).sumOf { id ->
            RosterSparseMemory.entryBytes(rosterTestNode(id))
        }
        assertEquals(expectedColdBytes, pool.inspector.estimatedColdBytes())
        // 冷态全部是双亲 2 位的节点 ⇒ 340 × 73 = 24,820 B。
        assertEquals(WORST_CASE_BYTES, pool.inspector.estimatedColdBytes())
        assertTrue(pool.inspector.estimatedColdBytes() < RosterSparseMemory.COLD_MEMORY_LIMIT_BYTES)

        // 反复换入换出后冷态成员会变（根节点可能回冷），所以不能钉死 24,820 这个最坏值；
        // 真正的不变量是「估算 = 当前冷态稀疏节点之和」且不超过最坏上限、不随热态字段膨胀。
        runLcgSwaps(pool, CHILDREN, LCG_ROUNDS, LCG_SEED0)
        assertEquals(COLD_ENTRIES, pool.coldSize)
        val expectedAfterSwaps = pool.inspector.coldIds().sumOf { id ->
            RosterSparseMemory.entryBytes(pool.inspector.coldNode(id)!!)
        }
        assertEquals(expectedAfterSwaps, pool.inspector.estimatedColdBytes())
        assertTrue(pool.inspector.estimatedColdBytes() <= WORST_CASE_BYTES)
    }
}
