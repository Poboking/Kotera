package com.eratw.port.core.mech.cycle

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * 判据①：万次模拟相位分布与理论表卡方通过；附带相位映射与参数化注入校验。
 */
class CyclePhaseTest {

    @Test
    fun `default window day counts sum to cycle length`() {
        val config = CycleConfig()
        val total = CyclePhase.values().sumOf { config.phaseDayCount(it) }
        assertEquals(config.window.cycleLength, total)
        assertEquals(SAFE_DAYS, config.phaseDayCount(CyclePhase.SAFE))
        assertEquals(RISKY_DAYS, config.phaseDayCount(CyclePhase.RISKY))
        assertEquals(OVULATION_DAYS, config.phaseDayCount(CyclePhase.OVULATION))
    }

    @Test
    fun `phase mapping across a cycle with anchor at day one`() {
        val mechanic = CycleMechanic()
        mechanic.phase(CHARA, ANCHOR_DAY) // 惰性锚点 = 第 1 天

        assertEquals(CyclePhase.SAFE, mechanic.phase(CHARA, DAY_ONE))
        assertEquals(CyclePhase.SAFE, mechanic.phase(CHARA, DAY_NINE))
        assertEquals(CyclePhase.RISKY, mechanic.phase(CHARA, DAY_TEN))
        assertEquals(CyclePhase.RISKY, mechanic.phase(CHARA, DAY_THIRTEEN))
        assertEquals(CyclePhase.OVULATION, mechanic.phase(CHARA, DAY_FOURTEEN))
        assertEquals(CyclePhase.RISKY, mechanic.phase(CHARA, DAY_FIFTEEN))
        assertEquals(CyclePhase.RISKY, mechanic.phase(CHARA, DAY_SEVENTEEN))
        assertEquals(CyclePhase.SAFE, mechanic.phase(CHARA, DAY_EIGHTEEN))
        assertEquals(CyclePhase.SAFE, mechanic.phase(CHARA, DAY_TWENTY_EIGHT))
        // 周期回绕：第 29 天 = 下一周期第 1 天。
        assertEquals(CyclePhase.SAFE, mechanic.phase(CHARA, DAY_TWENTY_NINE))
    }

    @Test
    fun `ten thousand day phase distribution fits theoretical table chi square`() {
        val config = CycleConfig()
        val mechanic = CycleMechanic(config)
        mechanic.phase(CHARA, ANCHOR_DAY)

        val observed = mutableMapOf<CyclePhase, Int>()
        for (day in ANCHOR_DAY..SIMULATION_DAYS) {
            val phase = mechanic.phase(CHARA, day)
            observed[phase] = (observed[phase] ?: ZERO_COUNT) + ONE_COUNT
        }

        var chiSquare = 0.0
        for (phase in CyclePhase.values()) {
            val expected = SIMULATION_DAYS.toDouble() *
                config.phaseDayCount(phase) / config.window.cycleLength
            val actual = (observed[phase] ?: ZERO_COUNT).toDouble()
            chiSquare += (actual - expected) * (actual - expected) / expected
        }
        assertTrue(
            chiSquare < CHI_SQUARE_CRITICAL_DF2_P01,
            "卡方=$chiSquare 超过 df=2、α=0.01 临界值 $CHI_SQUARE_CRITICAL_DF2_P01",
        )
    }

    @Test
    fun `custom cycle config drives window and ovulation precedence`() {
        val config = CycleConfig(
            window = CycleConfig.CycleWindow(
                cycleLength = CUSTOM_CYCLE_LENGTH,
                riskyStartDay = CUSTOM_RISKY_START,
                riskyEndDay = CUSTOM_RISKY_END,
                ovulationDay = CUSTOM_OVULATION_DAY,
            ),
        )
        val mechanic = CycleMechanic(config)
        mechanic.phase(CHARA, ANCHOR_DAY)

        assertEquals(CyclePhase.SAFE, mechanic.phase(CHARA, CUSTOM_RISKY_START - ONE_DAY))
        assertEquals(CyclePhase.RISKY, mechanic.phase(CHARA, CUSTOM_RISKY_START))
        assertEquals(CyclePhase.OVULATION, mechanic.phase(CHARA, CUSTOM_OVULATION_DAY))
        assertEquals(CyclePhase.RISKY, mechanic.phase(CHARA, CUSTOM_RISKY_END))
        assertEquals(CyclePhase.SAFE, mechanic.phase(CHARA, CUSTOM_RISKY_END + ONE_DAY))
    }

    @Test
    fun `invalid config fails fast`() {
        assertFailsWith<IllegalArgumentException> {
            CycleConfig(window = CycleConfig.CycleWindow(ovulationDay = OUTSIDE_WINDOW_DAY))
        }
        assertFailsWith<IllegalArgumentException> {
            CycleConfig(window = CycleConfig.CycleWindow(cycleLength = ZERO_LENGTH))
        }
        assertFailsWith<IllegalArgumentException> {
            CycleConfig(pregnancy = CycleConfig.PregnancyConfig(milestoneDays = listOf(NO_MILESTONE)))
        }
    }

    private companion object {
        const val CHARA = 7
        const val ANCHOR_DAY = 1
        const val DAY_ONE = 1
        const val DAY_NINE = 9
        const val DAY_TEN = 10
        const val DAY_THIRTEEN = 13
        const val DAY_FOURTEEN = 14
        const val DAY_FIFTEEN = 15
        const val DAY_SEVENTEEN = 17
        const val DAY_EIGHTEEN = 18
        const val DAY_TWENTY_EIGHT = 28
        const val DAY_TWENTY_NINE = 29

        const val SAFE_DAYS = 20
        const val RISKY_DAYS = 7
        const val OVULATION_DAYS = 1

        const val SIMULATION_DAYS = 10_000
        // df=2、显著性 0.01 的卡方临界值 9.21034；确定性日历实测接近 0，阈值只用于拦截映射漂移。
        const val CHI_SQUARE_CRITICAL_DF2_P01 = 9.21034

        const val CUSTOM_CYCLE_LENGTH = 30
        const val CUSTOM_RISKY_START = 8
        const val CUSTOM_RISKY_END = 12
        const val CUSTOM_OVULATION_DAY = 10

        const val OUTSIDE_WINDOW_DAY = 1
        const val ZERO_LENGTH = 0
        const val NO_MILESTONE = 0
        const val ONE_DAY = 1
        const val ZERO_COUNT = 0
        const val ONE_COUNT = 1
    }
}
