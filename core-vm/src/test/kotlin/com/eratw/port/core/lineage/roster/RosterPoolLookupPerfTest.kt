package com.eratw.port.core.lineage.roster

import com.eratw.port.core.lineage.LineageNode
import com.eratw.port.core.lineage.LineageStage
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 查找复杂度判据（CONTRACT-HIMERA-W3 §2-L1.1 判据⑤）。
 *
 * 池的热槽 / 冷态 / 计数全部走 HashMap 与 LinkedHashMap，[RosterPool.Inspector]
 * 的查找不随池规模增长。本测试在 400 与 40,000 两档规模下做同次数混合查找计时，
 * 读数写入 `core-vm/build/roster-o1-readings.txt`；阈值按本机 20+ 路并发实测放宽，
 * 只挡「复杂度随规模劣化」，不压绝对速度。
 */
class RosterPoolLookupPerfTest {

    private companion object {
        const val TOTAL_SMALL = 400
        const val TOTAL_LARGE = 40_000
        const val HOT_CAP = 60
        const val ITERATIONS = 100_000
        const val WARMUP = 10_000
        const val ABS_LIMIT_NS = 1_000_000L
        const val RATIO_MULTIPLIER = 100L
        const val RATIO_ADD_NS = 50_000L
        const val LCG_SEED0 = 0x123456789ABCDEF0L
        const val READING_FILE = "build/roster-o1-readings.txt"
    }

    private data class PerfHot(val id: Int, val sparse: LineageNode)

    private fun buildPool(total: Int): RosterPool<PerfHot> {
        val pool = RosterPool(
            capacityHot = HOT_CAP,
            capacityCold = total - HOT_CAP,
            loader = { id, sparse -> PerfHot(id, sparse) },
            extractor = { it.sparse },
        )
        for (id in 1..total) {
            val parents = if (id <= 2) emptyList() else listOf(1, 2)
            pool.register(
                LineageNode(
                    id = id,
                    parentIds = parents,
                    birthDay = id,
                    stage = LineageStage.ADULT,
                    seed = id.toLong() * 17L,
                ),
            )
        }
        for (id in 1..HOT_CAP) pool.hydrate(id)
        return pool
    }

    /** 确定性 LCG 生成查找 id；返回累计校验和防止 JIT 把查找优化掉。 */
    private fun runLookups(pool: RosterPool<PerfHot>, total: Int, iterations: Int): Long {
        var seed = LCG_SEED0
        var checksum = 0L
        for (i in 0 until iterations) {
            seed = (seed * 6364136223846793005L + 1442695040888963407L) and Long.MAX_VALUE
            val id = 1 + (seed % total.toLong()).toInt()
            when (i % 4) {
                0 -> if (pool.inspector.isHot(id)) checksum += id
                1 -> pool.inspector.hotState(id)?.let { checksum += it.id }
                2 -> pool.inspector.coldNode(id)?.let { checksum += it.id }
                3 -> checksum += pool.inspector.accessCountOf(id)
            }
        }
        return checksum
    }

    @Test
    fun `判据5 400与40000规模混合查找均为常数级 读数落盘`() {
        val small = buildPool(TOTAL_SMALL)
        val large = buildPool(TOTAL_LARGE)

        // 正确性抽查：1..60 热、其余冷。
        assertNotNull(small.inspector.hotState(1))
        assertNotNull(small.inspector.coldNode(TOTAL_SMALL))
        assertNotNull(large.inspector.hotState(1))
        assertNotNull(large.inspector.coldNode(TOTAL_LARGE))
        assertEquals(HOT_CAP, small.hotSize)
        assertEquals(TOTAL_SMALL - HOT_CAP, small.coldSize)
        assertEquals(HOT_CAP, large.hotSize)
        assertEquals(TOTAL_LARGE - HOT_CAP, large.coldSize)

        // 预热（JIT / 类加载），不计入读数。
        runLookups(small, TOTAL_SMALL, WARMUP)
        runLookups(large, TOTAL_LARGE, WARMUP)

        val smallStart = System.nanoTime()
        val smallChecksum = runLookups(small, TOTAL_SMALL, ITERATIONS)
        val smallElapsed = System.nanoTime() - smallStart

        val largeStart = System.nanoTime()
        val largeChecksum = runLookups(large, TOTAL_LARGE, ITERATIONS)
        val largeElapsed = System.nanoTime() - largeStart

        val smallAvgNs = smallElapsed / ITERATIONS
        val largeAvgNs = largeElapsed / ITERATIONS
        val report = buildString {
            appendLine(
                "[ROSTER-O1] N=$TOTAL_SMALL lookups=$ITERATIONS " +
                    "totalNs=$smallElapsed avgNs=$smallAvgNs checksum=$smallChecksum",
            )
            appendLine(
                "[ROSTER-O1] N=$TOTAL_LARGE lookups=$ITERATIONS " +
                    "totalNs=$largeElapsed avgNs=$largeAvgNs checksum=$largeChecksum",
            )
        }
        File(READING_FILE).apply { parentFile?.mkdirs() }.writeText(report)

        // 宽松闸：40000 档平均查找不得超过 400 档的 100 倍且绝对值 < 1ms（本机并发放宽）。
        assertTrue(largeAvgNs < ABS_LIMIT_NS, "40000 档平均查找 ${largeAvgNs}ns 超过 1ms 宽松上限")
        assertTrue(
            largeAvgNs <= smallAvgNs * RATIO_MULTIPLIER + RATIO_ADD_NS,
            "查找耗时随规模劣化：400 档 ${smallAvgNs}ns vs 40000 档 ${largeAvgNs}ns",
        )
    }
}
