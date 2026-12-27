package com.kotera.port.modfamily.lineage

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * 基因种子纯函数派生（LINEAGE-S1）：确定性、输入敏感性、序内区分度。
 * 不锁具体数值（算法实现可换），只锁「同输入逐位复现 + 任一输入变化即变」的契约面。
 */
class GeneticSeedTest {

    @Test
    fun sameInputsReproduceBitIdentically() {
        val first = GeneticSeed.deriveChildSeed(
            worldSeed = 42L,
            motherRaw = 101L,
            fatherRaw = 0L,
            globalBirthOrder = 1L,
        )
        val second = GeneticSeed.deriveChildSeed(
            worldSeed = 42L,
            motherRaw = 101L,
            fatherRaw = 0L,
            globalBirthOrder = 1L,
        )
        assertEquals(first, second)
    }

    @Test
    fun anyInputChangeChangesSeed() {
        val base = GeneticSeed.deriveChildSeed(42L, 101L, 0L, 1L)
        assertNotEquals(base, GeneticSeed.deriveChildSeed(43L, 101L, 0L, 1L), "worldSeed 变")
        assertNotEquals(base, GeneticSeed.deriveChildSeed(42L, 102L, 0L, 1L), "motherRaw 变")
        assertNotEquals(base, GeneticSeed.deriveChildSeed(42L, 101L, 7L, 1L), "fatherRaw 变")
        assertNotEquals(base, GeneticSeed.deriveChildSeed(42L, 101L, 0L, 2L), "globalBirthOrder 变")
    }

    @Test
    fun motherAndFatherAreDistinguishedFields() {
        assertNotEquals(
            GeneticSeed.deriveChildSeed(42L, 101L, 202L, 1L),
            GeneticSeed.deriveChildSeed(42L, 202L, 101L, 1L),
            "母/父字段换位必须变种子（域分隔面）",
        )
    }

    @Test
    fun matriarchAnchorSpaceIsDistinctFromEntitySpace() {
        val anchor300 = GeneticSeed.deriveChildSeed(42L, -300L, 0L, 1L)
        val anchor17 = GeneticSeed.deriveChildSeed(42L, -17L, 0L, 1L)
        val entity101 = GeneticSeed.deriveChildSeed(42L, 101L, 0L, 1L)
        assertNotEquals(anchor300, anchor17, "不同初祖母锚种子分离")
        assertNotEquals(anchor300, entity101, "锚空间（负）与实体空间（正）种子分离")
    }

    @Test
    fun birthOrderSweepHasNoCollisionInSample() {
        val seeds = (1L..1000L).map { GeneticSeed.deriveChildSeed(42L, 101L, 0L, it) }
        assertEquals(1000, seeds.toSet().size, "同母同父连生千名，出生序一娃一种子")
    }

    @Test
    fun seedsSpreadAcrossSignBits() {
        val seeds = (1L..64L).map { GeneticSeed.deriveChildSeed(it * 7L, 101L, 0L, it) }
        assertTrue(seeds.any { it < 0 } && seeds.any { it > 0 }, "种子应布满全 Long 域（雪崩面抽查）")
    }
}
