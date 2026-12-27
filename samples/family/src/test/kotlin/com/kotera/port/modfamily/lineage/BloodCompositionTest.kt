package com.kotera.port.modfamily.lineage

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * 血统组成 permille 编码（LINEAGE-S1）：初代形态、编码往返、合法性闸、母系继承拷贝语义。
 */
class BloodCompositionTest {

    @Test
    fun firstGenerationIsSingleFullKey() {
        assertEquals(mapOf("csv:300" to 1000L), BloodComposition.firstGeneration(300))
    }

    @Test
    fun encodeDecodeRoundTripNormalizesToKeyAscending() {
        val encoded = BloodComposition.encode(
            linkedMapOf("csv:401" to 400L, "csv:17" to 600L),
        )
        assertEquals("csv:17=600;csv:401=400", encoded, "键升序，与构造顺序无关")
        assertEquals(
            mapOf("csv:17" to 600L, "csv:401" to 400L),
            BloodComposition.decode(encoded),
        )
    }

    @Test
    fun decodeToleratesWhitespaceAroundEntries() {
        assertEquals(
            mapOf("csv:300" to 1000L),
            BloodComposition.decode(" csv:300 = 1000 "),
        )
    }

    @Test
    fun decodeEmptyIsCleanSentinel() {
        assertEquals(emptyMap(), BloodComposition.decode(""))
        assertEquals(emptyMap(), BloodComposition.decode("   "))
    }

    @Test
    fun encodeRejectsEmptyAndBadTotals() {
        assertFailsWith<IllegalArgumentException> { BloodComposition.encode(emptyMap()) }
        assertFailsWith<IllegalArgumentException> {
            BloodComposition.encode(mapOf("csv:300" to 400L))
        }
        assertFailsWith<IllegalArgumentException> {
            BloodComposition.encode(mapOf("csv:300" to 600L, "csv:17" to 600L))
        }
    }

    @Test
    fun encodeRejectsOutOfRangePermille() {
        assertFailsWith<IllegalArgumentException> {
            BloodComposition.encode(mapOf("csv:300" to 0L))
        }
        assertFailsWith<IllegalArgumentException> {
            BloodComposition.encode(mapOf("csv:300" to 1001L))
        }
    }

    @Test
    fun encodeRejectsNonCsvKeys() {
        assertFailsWith<IllegalArgumentException> {
            BloodComposition.encode(mapOf("race:vampire" to 1000L))
        }
        assertFailsWith<IllegalArgumentException> {
            BloodComposition.encode(mapOf("csv:0" to 1000L))
        }
        assertFailsWith<IllegalArgumentException> {
            BloodComposition.encode(mapOf("csv:1000" to 1000L))
        }
        assertFailsWith<IllegalArgumentException> {
            BloodComposition.encode(mapOf("csv:abc" to 1000L))
        }
    }

    @Test
    fun decodeRejectsMalformedEntries() {
        assertFailsWith<IllegalArgumentException> { BloodComposition.decode("csv:300") }
        assertFailsWith<IllegalArgumentException> { BloodComposition.decode("csv:300=999;csv:300=1") }
        assertFailsWith<IllegalArgumentException> { BloodComposition.decode("csv:300=x") }
        assertFailsWith<IllegalArgumentException> { BloodComposition.decode("csv:300=1001") }
    }

    @Test
    fun inheritMatrilinealIsIndependentCopy() {
        val mother = BloodComposition.firstGeneration(300)
        val child = BloodComposition.inheritMatrilineal(mother)
        assertEquals(mother, child, "母系继承 = 生母组成原样")
        child["csv:17"] = 1L
        assertTrue("csv:17" !in mother, "子嗣侧改动不回写生母（防御性拷贝）")
    }
}
