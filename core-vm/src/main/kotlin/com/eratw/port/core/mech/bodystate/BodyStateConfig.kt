package com.eratw.port.core.mech.bodystate

/**
 * 身体状态机配置（M6 bodystate）。
 *
 * 恢复曲线为线性逐回合衰减：`strength_t = max(0, strength_0 - rate * t)`，
 * 速率单位 = 强度点/回合。默认值是 W2 原语档的保守缺省，W3 装配时可按档位
 * （`MechanicTier.weightScale`）或语料数值注入覆盖；本类不读档位、不读语料。
 *
 * @property maxStrength 单状态强度上限（含），激活与读档都不得越界。
 * @property recoveryPerTurn 四个可恢复身体状态的每回合衰减速率；未列出的状态速率按 0 处理。
 */
data class BodyStateConfig(
    val maxStrength: Int = DEFAULT_MAX_STRENGTH,
    val recoveryPerTurn: Map<BodyState, Int> = DEFAULT_RECOVERY,
) {
    init {
        require(maxStrength in MIN_STRENGTH_RANGE..MAX_STRENGTH_LIMIT) {
            "maxStrength 越界：$maxStrength（允许 $MIN_STRENGTH_RANGE..$MAX_STRENGTH_LIMIT）"
        }
        require(recoveryPerTurn.values.all { it >= 0 }) {
            "恢复速率不允许为负：$recoveryPerTurn"
        }
    }

    companion object {
        /** 缺省强度上限（0..100 量纲）。 */
        const val DEFAULT_MAX_STRENGTH = 100

        /** 强度上限的硬顶，防止配置注入荒谬值。 */
        const val MAX_STRENGTH_LIMIT = 1_000

        /** 强度下限（激活时 0 视为非法，需走 deactivate）。 */
        const val MIN_STRENGTH_RANGE = 1

        /** DRUNK 每回合衰减强度点（约 10 回合醒酒）。 */
        const val RATE_DRUNK = 10

        /** FATIGUE 每回合衰减强度点（约 17 回合缓过来）。 */
        const val RATE_FATIGUE = 6

        /** BOUND 每回合衰减强度点：束缚不会自行松开，必须上层解除。 */
        const val RATE_BOUND = 0

        /** DAZED 每回合衰减强度点（约 6 回合消退）。 */
        const val RATE_DAZED = 18

        /**
         * 缺省恢复速率表（强度点/回合）。
         * EXPOSED_CLOTH 由衣物掩码驱动，不进恢复表（速率恒 0）。
         */
        val DEFAULT_RECOVERY: Map<BodyState, Int> = mapOf(
            BodyState.DRUNK to RATE_DRUNK,
            BodyState.FATIGUE to RATE_FATIGUE,
            BodyState.BOUND to RATE_BOUND,
            BodyState.DAZED to RATE_DAZED,
        )
    }
}
