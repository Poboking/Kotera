package com.eratw.port.core.lineage.roster

import com.eratw.port.core.lineage.LineageEvents
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [RosterPool] 驻留生命周期判据（CONTRACT-HIMERA-W3 §2-L1.1）。
 *
 * 覆盖：判据① 400 子嗣热 60 / 冷 340 换入换出不丢字段；判据② 热槽无重复；
 * 判据④ 换出后事件被拒绝；另含 LRU 淘汰、访问计数、冷态超容策略与入池守卫。
 */
class RosterPoolLifecycleTest {

    private companion object {
        const val CHILDREN = 400
        const val HOT_CAP = 60
        const val COLD_CAP = 340
        const val LCG_ROUNDS_MAIN = 1200
        const val LCG_ROUNDS_UNIQUE = 3000
        const val UNKNOWN_ID = 999
        const val MAIN_SEED = 1234567L
        const val UNIQUE_SEED = 999L
    }

    @Test
    fun `判据1 400子嗣热60冷340 反复换入与超容淘汰后逐id逐字段不丢`() {
        val original = (1..CHILDREN).associateWith { rosterTestNode(it) }
        val pool = buildTestPool()
        original.values.forEach { pool.register(it) }
        assertEquals(CHILDREN, pool.size)
        assertEquals(0, pool.hotSize)
        assertEquals(CHILDREN, pool.coldSize)

        // 首轮注水 1..60：热 60 / 冷 340。
        for (id in 1..HOT_CAP) pool.swapIn(id)
        assertEquals(HOT_CAP, pool.hotSize)
        assertEquals(COLD_CAP, pool.coldSize)

        // 超容淘汰：61..120 逐个换入，LRU 把 1..60 挤到冷态。
        for (id in HOT_CAP + 1..HOT_CAP + HOT_CAP) pool.swapIn(id)
        assertEquals(HOT_CAP, pool.hotSize)
        assertEquals(COLD_CAP, pool.coldSize)
        assertEquals((HOT_CAP + 1..HOT_CAP + HOT_CAP).toSet(), pool.inspector.hotIds())
        assertTrue(pool.inspector.coldIds().containsAll((1..HOT_CAP).toSet()))
        assertTrue((HOT_CAP + 1..HOT_CAP + HOT_CAP).none { pool.inspector.isCold(it) })

        // 反复换入：确定性序列覆盖全部 400 id，含大量冷态回热与热槽淘汰。
        runLcgSwaps(pool, CHILDREN, LCG_ROUNDS_MAIN, MAIN_SEED)
        assertEquals(HOT_CAP, pool.hotSize)
        assertEquals(COLD_CAP, pool.coldSize)

        // 逐 id 逐字段比对。
        assertAllFieldsPreserved(original, pool)
        assertEquals(CHILDREN, pool.size)
        assertTrue(pool.stats.hotEvictions > 0, "超容淘汰应实际发生")
    }

    @Test
    fun `判据1b 小池反复 hydrate dehydrate 周期字段不丢`() {
        val original = (1..13).associateWith { rosterTestNode(it) }
        val pool = buildTestPool(capacityHot = 3, capacityCold = 20)
        original.values.forEach { pool.register(it) }

        repeat(5) { round ->
            for (id in 1..13) pool.hydrate(id)
            assertEquals(3, pool.hotSize, "第 $round 轮注水后热槽应满 3")
            for (id in 1..13) pool.dehydrate(id)
            assertEquals(0, pool.hotSize)
            assertEquals(13, pool.coldSize)
            assertAllFieldsPreserved(original, pool)
        }
        // 每轮 13 次 hydrate 都计访问；dehydrate 仅热→冷实际迁移计 3 次/轮。
        assertEquals(65L, pool.stats.swapInCount)
        assertEquals(15L, pool.stats.swapOutCount)
    }

    @Test
    fun `判据2 热槽逐项唯一 且热冷互斥不重复占槽`() {
        val pool = buildTestPool()
        (1..CHILDREN).forEach { pool.register(rosterTestNode(it)) }

        runLcgSwaps(pool, CHILDREN, LCG_ROUNDS_UNIQUE, UNIQUE_SEED)
        val hotList = pool.inspector.hotIds().toList()
        assertEquals(hotList.size, hotList.distinct().size, "同一 id 不得占两个热槽")
        assertTrue(pool.hotSize <= HOT_CAP)
        assertTrue(hotList.none { pool.inspector.isCold(it) }, "热冷不得同时占槽")
    }

    @Test
    fun `判据4 换出后事件被拒绝 重新 hydrate 后恢复转发`() {
        val sink = RecordingSink()
        val pool = buildTestPool(capacityHot = 2, capacityCold = 10, sink = sink)
        pool.register(rosterTestNode(1))
        pool.register(rosterTestNode(2))
        pool.register(rosterTestNode(3))

        pool.hydrate(1)
        assertTrue(pool.emitIfHot(LineageEvents.STAGE, 1, 30))
        assertEquals(1, sink.events.size)
        assertEquals(Triple(LineageEvents.STAGE, 1, 30), sink.events.first())

        // 换出后冷态 id：显式 emit 与 emitIfHot 都不得转发。
        pool.dehydrate(1)
        assertFalse(pool.emitIfHot(LineageEvents.STAGE, 1, 31))
        pool.emit(LineageEvents.DIED, 1, 45)
        assertEquals(1, sink.events.size, "冷态 id 事件不得到达下游 sink")
        assertEquals(2L, pool.stats.rejectedEvents)

        // 未登记 id 同样拒绝。
        assertFalse(pool.emitIfHot(LineageEvents.BORN, UNKNOWN_ID, 0))
        assertEquals(3L, pool.stats.rejectedEvents)

        // 重新 hydrate 后事件恢复。
        pool.hydrate(1)
        assertTrue(pool.emitIfHot(LineageEvents.BORN, 1, 0))
        assertEquals(2, sink.events.size)
        assertEquals(LineageEvents.BORN, sink.events[1].first)
        assertEquals(1, sink.events[1].second)
    }

    @Test
    fun `LRU 淘汰最久未访问热槽 访问计数保留`() {
        val pool = buildTestPool(capacityHot = 2, capacityCold = 10)
        (1..5).forEach { pool.register(rosterTestNode(it)) }

        pool.swapIn(1)
        pool.swapIn(2)
        pool.swapIn(1) // 刷新 1 为最近使用
        pool.swapIn(3) // 热槽满：应淘汰最久未用的 2

        assertTrue(pool.inspector.isHot(1))
        assertTrue(pool.inspector.isHot(3))
        assertFalse(pool.inspector.isHot(2))
        assertTrue(pool.inspector.isCold(2))
        assertEquals(2L, pool.inspector.accessCountOf(1))
        assertEquals(1L, pool.inspector.accessCountOf(2), "被淘汰 id 的累计计数应保留")
        assertEquals(1L, pool.inspector.accessCountOf(3))
        assertEquals(1L, pool.stats.hotEvictions)
    }

    @Test
    fun `冷态超容按插入序淘汰最旧条目并计数`() {
        val pool = buildTestPool(capacityHot = 3, capacityCold = 2)
        (1..3).forEach { pool.register(rosterTestNode(it)) }

        pool.hydrate(1)
        pool.hydrate(2)
        pool.hydrate(3)
        pool.dehydrate(1) // 冷 [1]
        pool.dehydrate(2) // 冷 [1,2]
        pool.dehydrate(3) // 冷满：淘汰最旧的 1，冷 [2,3]

        assertFalse(pool.inspector.isCold(1))
        assertTrue(pool.inspector.isCold(2))
        assertTrue(pool.inspector.isCold(3))
        assertEquals(1L, pool.stats.coldEvictions)
        assertEquals(2, pool.coldSize)
    }

    @Test
    fun `入池守卫 重复登记与未知 id 均 fail-closed`() {
        val pool = buildTestPool()
        val node = rosterTestNode(1)
        pool.register(node)
        assertFailsWith<IllegalArgumentException> { pool.register(node) }
        assertFailsWith<IllegalArgumentException> { pool.hydrate(UNKNOWN_ID) }
        assertFailsWith<IllegalArgumentException> { pool.dehydrate(UNKNOWN_ID) }
        assertFailsWith<IllegalArgumentException> { buildTestPool(capacityHot = 0) }
        assertFailsWith<IllegalArgumentException> { buildTestPool(capacityCold = -1) }
    }

    @Test
    fun `已冷 id 重复 dehydrate 幂等不报错`() {
        val pool = buildTestPool(capacityHot = 1, capacityCold = 10)
        pool.register(rosterTestNode(1))
        pool.hydrate(1)
        pool.dehydrate(1)
        pool.dehydrate(1) // 已冷 no-op
        assertTrue(pool.inspector.isCold(1))
        assertEquals(1L, pool.stats.swapOutCount)
    }
}
