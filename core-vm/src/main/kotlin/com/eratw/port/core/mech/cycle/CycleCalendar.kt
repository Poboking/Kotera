package com.eratw.port.core.mech.cycle

/**
 * 周期日历的纯函数度量源（M2 cycle）。
 *
 * 相位只由「周期锚点日 + 全局游戏日」推导，不依赖任何可变状态：读档后锚点从存档段恢复，
 * 同一 `(anchorDay, day)` 永远得到同一相位，这是判据③「读档续算相位不错位」的基础。
 */
internal object CycleCalendar {

    /**
     * 全局日 [day] 落在周期内的位置（1..[CycleConfig.CycleWindow.cycleLength]）。
     *
     * @param anchorDay 周期第 1 天对应的全局游戏日；未初始化时由调用方惰性置为首个查询日。
     */
    fun positionOf(cycleLength: Int, anchorDay: Int, day: Int): Int {
        val elapsed = day - anchorDay
        val modulo = ((elapsed % cycleLength) + cycleLength) % cycleLength
        return modulo + POSITION_ONE
    }

    /** 按 [config] 的危险区间 / 排卵日把周期位置映射成相位；排卵日优先于危险区间。 */
    fun phaseAt(config: CycleConfig, anchorDay: Int, day: Int): CyclePhase {
        val window = config.window
        val position = positionOf(window.cycleLength, anchorDay, day)
        return when {
            position == window.ovulationDay -> CyclePhase.OVULATION
            position in window.riskyStartDay..window.riskyEndDay -> CyclePhase.RISKY
            else -> CyclePhase.SAFE
        }
    }

    private const val POSITION_ONE = 1
}
