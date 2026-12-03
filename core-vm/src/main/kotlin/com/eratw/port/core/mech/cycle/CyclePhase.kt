package com.eratw.port.core.mech.cycle

/**
 * 生理周期相位（M2 cycle，`CONTRACT-HIMERA-W2.md` §3-M2）。
 *
 * 相位由周期内位置（1..[CycleConfig.cycleLength]）与危险日区间、排卵日共同决定：
 * 排卵日优先级最高，其次危险区间，其余为安全期。相位只描述机制事实，不含任何成人文本。
 */
enum class CyclePhase {
    /** 安全期：受孕概率取 [CycleConfig.safeBaseRate] × 生育力系数。 */
    SAFE,

    /** 危险期：落在危险日区间内、且不是排卵日。 */
    RISKY,

    /** 排卵期：危险区间内的峰值日（[CycleConfig.ovulationDay]）。 */
    OVULATION,
}
