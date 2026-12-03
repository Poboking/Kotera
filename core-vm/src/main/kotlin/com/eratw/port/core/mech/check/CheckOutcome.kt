package com.eratw.port.core.mech.check

/**
 * 通用对抗检定结果（M7 check，`CONTRACT-HIMERA-W2.md` §3-M7）。
 *
 * 只描述检定原语的三态结果；装睡识破、调包、反杀、脱出等玩法判定由上层机制基于本结果实现，
 * 本包不实现任何玩法。
 */
enum class CheckOutcome {
    /** 成功：掷点落在成功区间且未达暴击阈值。 */
    SUCCESS,

    /** 失败：掷点不小于成功概率。 */
    FAIL,

    /** 暴击：成功且掷点低于暴击阈值（成功的子集）。 */
    CRITICAL,
    ;
}
