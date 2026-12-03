package com.eratw.port.core.lineage.growth

import com.eratw.port.core.lineage.LineageStage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals

/**
 * 判据①：四阶段边界（14/15、29/30、44/45 六个点逐一断言），且 DEAD 不参与年龄映射。
 * 语义出处：`CONTRACT-HIMERA-W3` §2-L3.1（契约 §2，无 C# 锚）。
 */
class GrowthStageBoundaryTest {

    @Test
    fun 六边界点逐一映射到L01阶段枚举() {
        // 婴儿档 0-14
        assertEquals(LineageStage.INFANT, GrowthProcessor.stageFor(DAY_ZERO))
        assertEquals(LineageStage.INFANT, GrowthProcessor.stageFor(DAY_INFANT_MAX))
        // 幼女档 15-29
        assertEquals(LineageStage.JUVENILE, GrowthProcessor.stageFor(DAY_JUVENILE_MIN))
        assertEquals(LineageStage.JUVENILE, GrowthProcessor.stageFor(DAY_JUVENILE_MAX))
        // 少女档 30-44
        assertEquals(LineageStage.MAIDEN, GrowthProcessor.stageFor(DAY_MAIDEN_MIN))
        assertEquals(LineageStage.MAIDEN, GrowthProcessor.stageFor(DAY_MAIDEN_MAX))
        // 成年档 45+
        assertEquals(LineageStage.ADULT, GrowthProcessor.stageFor(DAY_ADULT_MIN))
        assertEquals(LineageStage.ADULT, GrowthProcessor.stageFor(DAY_ADULT_MIN + ONE))
        assertEquals(LineageStage.ADULT, GrowthProcessor.stageFor(DAY_SIXTY))
    }

    @Test
    fun 边界与枚举名义区间一致() {
        assertEquals(DAY_ZERO, LineageStage.INFANT.minAgeDay)
        assertEquals(DAY_INFANT_MAX, LineageStage.INFANT.maxAgeDay)
        assertEquals(DAY_JUVENILE_MIN, LineageStage.JUVENILE.minAgeDay)
        assertEquals(DAY_JUVENILE_MAX, LineageStage.JUVENILE.maxAgeDay)
        assertEquals(DAY_MAIDEN_MIN, LineageStage.MAIDEN.minAgeDay)
        assertEquals(DAY_MAIDEN_MAX, LineageStage.MAIDEN.maxAgeDay)
        assertEquals(DAY_ADULT_MIN, LineageStage.ADULT.minAgeDay)
    }

    @Test
    fun DEAD不参与年龄映射且stageFor永不返回DEAD() {
        val mappedAges = listOf(
            DAY_ZERO, DAY_INFANT_MAX, DAY_JUVENILE_MIN, DAY_JUVENILE_MAX,
            DAY_MAIDEN_MIN, DAY_MAIDEN_MAX, DAY_ADULT_MIN, DAY_SIXTY,
        )
        for (age in mappedAges) {
            assertNotEquals(LineageStage.DEAD, GrowthProcessor.stageFor(age))
        }
        // DEAD 没有年龄区间，coversAge 恒 false（含成年日）。
        assertFalse(LineageStage.DEAD.coversAge(DAY_ZERO))
        assertFalse(LineageStage.DEAD.coversAge(DAY_ADULT_MIN))
        assertFalse(LineageStage.DEAD.alive)
    }

    @Test
    fun 负年龄failClosed() {
        assertFailsWith<IllegalArgumentException> { GrowthProcessor.stageFor(NEGATIVE_ONE) }
    }

    private companion object {
        const val DAY_ZERO: Int = 0
        const val DAY_INFANT_MAX: Int = 14
        const val DAY_JUVENILE_MIN: Int = 15
        const val DAY_JUVENILE_MAX: Int = 29
        const val DAY_MAIDEN_MIN: Int = 30
        const val DAY_MAIDEN_MAX: Int = 44
        const val DAY_ADULT_MIN: Int = 45
        const val DAY_SIXTY: Int = 60
        const val NEGATIVE_ONE: Int = -1
        const val ONE: Int = 1
    }
}
