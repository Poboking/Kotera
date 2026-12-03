package com.eratw.port.core.lineage.kojo

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions
import java.lang.management.ManagementFactory

/**
 * L4.1 kojo-l3l4 定向用例（契约 HIMERA-W3 §2-L4.1 判据①-⑤）。
 *
 * 判据映射：
 * - ① [performance200EntriesTimes300QueriesReportsTiming]：200 条注册路由 × 300 查询 × 200 轮；
 * - ② L1→L4 逐级回退，每级一例（[l1HitShortCircuits] / [fallsBackToL2] / [fallsBackToL3] / [fallsBackToL4]）；
 * - ③ 掩码重叠取交集（[maskOverlapHits] / [maskDisjointMisses] / [zeroMaskEntryIsWildcard]）；
 * - ④ 空索引与全层未命中均返回空且不抛（[emptyIndexReturnsEmpty] / [enabledIndexNoMatchReturnsSharedEmpty]）；
 * - ⑤ 关态共享 EMPTY 恒等 + ThreadMXBean 实测零分配（[disabledReturnsSharedEmptyIdentity] /
 *   [disabledResolveZeroAllocationBytes]）。
 */
class KojoRouteIndexTest {

    @Test
    fun `判据② L1 命中即返回且不落 L2 L3 L4`() {
        val index = KojoRouteIndex.builder()
            .register(entry("l1", KojoRouteTier.L1, ARCH_1, MASK_A, StagePlace(STAGE_2, PLACE_3)))
            .register(entry("l2", KojoRouteTier.L2, ARCH_1, MASK_A, StagePlace(STAGE_2, PLACE_9)))
            .register(entry("l3", KojoRouteTier.L3, ARCH_1, MASK_A, StagePlace(STAGE_9, PLACE_9)))
            .register(entry("l4", KojoRouteTier.L4))
            .build()

        val result = index.resolve(RouteKey(ARCH_1, MASK_B, STAGE_2, PLACE_3))

        assertEquals(listOf(RouteId("l1")), result)
    }

    @Test
    fun `判据② L1 注册但无命中时逐级回退到 L2`() {
        val index = KojoRouteIndex.builder()
            // L1 地点不匹配（条目 place=9，查询 place=3），L1 层无命中。
            .register(entry("l1-bad-place", KojoRouteTier.L1, ARCH_1, MASK_A, StagePlace(STAGE_2, PLACE_9)))
            .register(entry("l2", KojoRouteTier.L2, ARCH_1, MASK_A, StagePlace(STAGE_2, PLACE_9)))
            .register(entry("l3", KojoRouteTier.L3, ARCH_1, MASK_A, StagePlace(STAGE_9, PLACE_9)))
            .register(entry("l4", KojoRouteTier.L4))
            .build()

        val result = index.resolve(RouteKey(ARCH_1, MASK_B, STAGE_2, PLACE_3))

        assertEquals(listOf(RouteId("l2")), result)
    }

    @Test
    fun `判据② L1 L2 均无命中时回退到 L3`() {
        val index = KojoRouteIndex.builder()
            // L1/L2 阶段不匹配（条目 stage=9，查询 stage=2），L3 只约束原型+掩码。
            .register(entry("l1-bad-stage", KojoRouteTier.L1, ARCH_1, MASK_A, StagePlace(STAGE_9, PLACE_3)))
            .register(entry("l2-bad-stage", KojoRouteTier.L2, ARCH_1, MASK_A, StagePlace(STAGE_9, PLACE_9)))
            .register(entry("l3", KojoRouteTier.L3, ARCH_1, MASK_A, StagePlace(STAGE_9, PLACE_9)))
            .register(entry("l4", KojoRouteTier.L4))
            .build()

        val result = index.resolve(RouteKey(ARCH_1, MASK_B, STAGE_2, PLACE_3))

        assertEquals(listOf(RouteId("l3")), result)
    }

    @Test
    fun `判据② L1 L2 L3 均无命中时回退到 L4 通用兜底`() {
        val index = KojoRouteIndex.builder()
            // 掩码与查询完全无交，L1-L3 全部不命中；L4 无条件兜底。
            .register(entry("l1", KojoRouteTier.L1, ARCH_1, MASK_A, StagePlace(STAGE_2, PLACE_3)))
            .register(entry("l2", KojoRouteTier.L2, ARCH_1, MASK_A, StagePlace(STAGE_2, PLACE_9)))
            .register(entry("l3", KojoRouteTier.L3, ARCH_1, MASK_A, StagePlace(STAGE_9, PLACE_9)))
            .register(entry("l4", KojoRouteTier.L4))
            .build()

        val result = index.resolve(RouteKey(ARCH_1, MASK_DISJOINT, STAGE_2, PLACE_3))

        assertEquals(listOf(RouteId("l4")), result)
    }

    @Test
    fun `判据③ 掩码有交才命中 同层多条只返回相交条目`() {
        val index = KojoRouteIndex.builder()
            .register(entry("overlap", KojoRouteTier.L3, ARCH_1, MASK_A))
            .register(entry("disjoint", KojoRouteTier.L3, ARCH_1, MASK_DISJOINT))
            .build()

        val result = index.resolve(RouteKey(ARCH_1, MASK_B, STAGE_9, PLACE_9))

        assertEquals(listOf(RouteId("overlap")), result)
    }

    @Test
    fun `判据③ 掩码无交不命中 无兜底时返回空`() {
        val index = KojoRouteIndex.builder()
            .register(entry("only-disjoint", KojoRouteTier.L3, ARCH_1, MASK_A))
            .build()

        val result = index.resolve(RouteKey(ARCH_1, MASK_DISJOINT, STAGE_9, PLACE_9))

        assertTrue(result.isEmpty())
    }

    @Test
    fun `判据③ 条目掩码为 0 时种族位通配 任意查询掩码都命中`() {
        val index = KojoRouteIndex.builder()
            .register(entry("any-race", KojoRouteTier.L3, ARCH_1, KojoRouteEntry.MASK_WILDCARD))
            .build()

        val result = index.resolve(RouteKey(ARCH_1, MASK_DISJOINT, STAGE_9, PLACE_9))

        assertEquals(listOf(RouteId("any-race")), result)
    }

    @Test
    fun `同一层多条命中全部返回且保持注册顺序`() {
        val index = KojoRouteIndex.builder()
            .register(entry("a", KojoRouteTier.L3, ARCH_1, MASK_A))
            .register(entry("b", KojoRouteTier.L3, ARCH_1, MASK_A))
            .build()

        val result = index.resolve(RouteKey(ARCH_1, MASK_B, STAGE_9, PLACE_9))

        assertEquals(listOf(RouteId("a"), RouteId("b")), result)
    }

    @Test
    fun `判据④ 空索引返回空结果且不抛`() {
        val index = KojoRouteIndex(emptyList())

        val result = index.resolve(RouteKey(ARCH_1, MASK_B, STAGE_2, PLACE_3))

        assertTrue(result.isEmpty())
        assertSame(KojoRouteIndex.EMPTY, result)
    }

    @Test
    fun `判据④ 开态索引全部层未命中也返回共享 EMPTY`() {
        val index = KojoRouteIndex.builder()
            .register(entry("l3", KojoRouteTier.L3, ARCH_1, MASK_A))
            .build()

        val result = index.resolve(RouteKey(ARCH_2, MASK_DISJOINT, STAGE_9, PLACE_9))

        assertSame(KojoRouteIndex.EMPTY, result)
    }

    @Test
    fun `判据⑤ 关态返回共享 EMPTY 恒等 不返回已注册路由`() {
        val index = KojoRouteIndex.builder()
            .enabled(false)
            .register(entry("l1", KojoRouteTier.L1, ARCH_1, MASK_A, StagePlace(STAGE_2, PLACE_3)))
            .register(entry("l4", KojoRouteTier.L4))
            .build()

        val result = index.resolve(RouteKey(ARCH_1, MASK_B, STAGE_2, PLACE_3))

        assertSame(KojoRouteIndex.EMPTY, result)
    }

    @Test
    fun `判据⑤ 关态 resolve 零分配 ThreadMXBean 前后差值为零`() {
        val index = KojoRouteIndex.builder()
            .enabled(false)
            .register(entry("l1", KojoRouteTier.L1, ARCH_1, MASK_A, StagePlace(STAGE_2, PLACE_3)))
            .build()
        val key = RouteKey(ARCH_1, MASK_B, STAGE_2, PLACE_3)

        val bean = ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean
        if (bean == null || !bean.isThreadAllocatedMemorySupported) {
            Assumptions.assumeTrue(false, "当前 JVM 不支持线程分配计数，字节口径跳过；恒等口径见关态恒等用例")
            return
        }
        bean.isThreadAllocatedMemoryEnabled = true
        val tid = Thread.currentThread().id

        // 先预热，避开 JIT/类初始化在测量段内分配。
        repeat(WARMUP_CALLS) { index.resolve(key) }

        val before = bean.getThreadAllocatedBytes(tid)
        repeat(MEASURE_CALLS) { index.resolve(key) }
        val after = bean.getThreadAllocatedBytes(tid)
        val delta = after - before

        println("KOJO_ALLOC disabled resolve calls=$MEASURE_CALLS allocatedBytes=$delta")
        assertEquals(0L, delta, "关态 resolve 必须零分配，实测 $delta 字节")
    }

    @Test
    fun `判据① 200 条路由乘 300 查询 60000 次 resolve 报总耗时与单次上限`() {
        val index = buildPerfIndex()
        val keys = Array(QUERY_COUNT) { deterministicKey(it) }

        // 预热后再计时，避免类加载/JIT 计入。
        repeat(WARMUP_CALLS) { index.resolve(keys[it % QUERY_COUNT]) }

        var maxCallNs = 0L
        var sink = 0L
        val startNs = System.nanoTime()
        repeat(CHILDREN) {
            repeat(QUERY_COUNT) { q ->
                val callStart = System.nanoTime()
                val result = index.resolve(keys[q])
                val callNs = System.nanoTime() - callStart
                if (callNs > maxCallNs) maxCallNs = callNs
                sink += result.size
            }
        }
        val totalNs = System.nanoTime() - startNs
        val calls = CHILDREN * QUERY_COUNT

        println(
            "KOJO_PERF calls=$calls totalMs=${totalNs / NANOS_PER_MILLI} " +
                "avgUs=${totalNs.toDouble() / calls / NANOS_PER_MICRO} " +
                "maxCallUs=${maxCallNs / NANOS_PER_MICRO} sink=$sink",
        )

        // 不压硬阈值：仅用极宽松病理上限抓 O(n²) 级退化；真实读数以 stdout/XML 为准。
        assertTrue(
            totalNs < LOOSE_CEILING_NS,
            "60000 次 resolve 超过宽松病理上限 120s，实际 ${totalNs / NANOS_PER_MILLI}ms",
        )
    }

    private fun buildPerfIndex(): KojoRouteIndex {
        val builder = KojoRouteIndex.builder()
        repeat(ENTRY_COUNT) { i ->
            val tier = KojoRouteTier.entries[i % KojoRouteTier.entries.size]
            builder.register(
                entry(
                    id = "route-$i",
                    tier = tier,
                    archetype = i % ARCHETYPE_COUNT,
                    racePartMask = 1 shl (i % RACE_BIT_COUNT),
                    stagePlace = StagePlace(i % STAGE_COUNT, i % PLACE_COUNT),
                ),
            )
        }
        return builder.build()
    }

    private fun deterministicKey(seed: Int): RouteKey {
        var x = seed.toLong() * LCG_MULTIPLIER + LCG_INCREMENT
        val archetype = ((x ushr BITS_PER_INT).toInt() and MASK_ARCHETYPE)
        x = x * LCG_MULTIPLIER + LCG_INCREMENT
        val racePartMask = ((x ushr BITS_PER_INT).toInt() and MASK_RACE)
        x = x * LCG_MULTIPLIER + LCG_INCREMENT
        val stage = ((x ushr BITS_PER_INT).toInt() and MASK_STAGE)
        x = x * LCG_MULTIPLIER + LCG_INCREMENT
        val place = ((x ushr BITS_PER_INT).toInt() and MASK_PLACE)
        return RouteKey(archetype, racePartMask, stage, place)
    }

    /** 阶段 + 地点成对传入，使 entry 参数数压到 5（detekt 增量闸阈值）。 */
    private data class StagePlace(
        val stage: Int = KojoRouteEntry.WILDCARD,
        val place: Int = KojoRouteEntry.WILDCARD,
    )

    private fun entry(
        id: String,
        tier: KojoRouteTier,
        archetype: Int = KojoRouteEntry.WILDCARD,
        racePartMask: Int = KojoRouteEntry.MASK_WILDCARD,
        stagePlace: StagePlace = StagePlace(),
    ): KojoRouteEntry = KojoRouteEntry(
        RouteId(id), tier, archetype, racePartMask, stagePlace.stage, stagePlace.place,
    )

    private companion object {
        const val ARCH_1 = 1
        const val ARCH_2 = 2
        const val MASK_A = 0b0011
        const val MASK_B = 0b0101
        // bit3：与 MASK_A(bit0/1)、MASK_B(bit0/2) 均无交，用于判据③无交反例。
        const val MASK_DISJOINT = 0b1000
        const val STAGE_2 = 2
        const val STAGE_9 = 9
        const val PLACE_3 = 3
        const val PLACE_9 = 9

        const val ENTRY_COUNT = 200
        const val QUERY_COUNT = 300
        const val CHILDREN = 200
        const val WARMUP_CALLS = 2_000
        const val MEASURE_CALLS = 100_000
        const val LOOSE_CEILING_NS = 120_000_000_000L

        const val ARCHETYPE_COUNT = 8
        const val RACE_BIT_COUNT = 12
        const val STAGE_COUNT = 5
        const val PLACE_COUNT = 6

        const val BITS_PER_INT = 32
        const val NANOS_PER_MILLI = 1_000_000.0
        const val NANOS_PER_MICRO = 1_000.0
        const val LCG_MULTIPLIER = 6364136223846793005L
        const val LCG_INCREMENT = 1442695040888963407L
        const val MASK_ARCHETYPE = 0x7
        const val MASK_RACE = 0xFFF
        const val MASK_STAGE = 0x7
        const val MASK_PLACE = 0x7
    }
}
