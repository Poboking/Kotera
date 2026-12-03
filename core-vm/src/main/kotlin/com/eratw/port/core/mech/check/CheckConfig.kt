package com.eratw.port.core.mech.check

/**
 * 检定器配置（M7 check）。
 *
 * 公式（契约 §3-M7）：`p = clamp(base + (atk - def) / K + mod, floor, ceil)`。
 *
 * 单位约定（W2 原语口径，W3 装配侧据此接语料数值）：
 * - [defaultBase] / [baseByKind]：基础成功率，概率量纲 `[0,1]`；
 * - [k]：属性差分母（`(atk-def)/K`），必须为正；
 * - [modifiers]（在 [CheckResolver.resolve] 入参）：概率增量（百分点，如 `0.1` = +10%），直接相加；
 * - [floor] / [ceil]：成功率保底/封顶，缺省 `0.05` / `0.95`；
 * - [criticalThreshold]：暴击阈值，掷点低于它且成功时判 [CheckOutcome.CRITICAL]。
 *
 * @property baseByKind 按检定类型键（如 `sleep.detect`）覆盖基础成功率；未配置的键用 [defaultBase]。
 */
data class CheckConfig(
    val defaultBase: Double = DEFAULT_BASE,
    val baseByKind: Map<String, Double> = emptyMap(),
    val k: Double = DEFAULT_K,
    val floor: Double = DEFAULT_FLOOR,
    val ceil: Double = DEFAULT_CEIL,
    val criticalThreshold: Double = DEFAULT_CRITICAL_THRESHOLD,
) {
    init {
        require(defaultBase in MIN_RATIO..MAX_RATIO) {
            "defaultBase 越界：$defaultBase（允许 $MIN_RATIO..$MAX_RATIO）"
        }
        require(baseByKind.values.all { it in MIN_RATIO..MAX_RATIO }) {
            "baseByKind 存在越界基础概率：$baseByKind"
        }
        require(k > MIN_RATIO) { "属性差分母 K 必须为正：$k" }
        require(floor in MIN_RATIO..MAX_RATIO && ceil in MIN_RATIO..MAX_RATIO && floor <= ceil) {
            "保底/封顶配置非法：floor=$floor ceil=$ceil（需在 $MIN_RATIO..$MAX_RATIO 且 floor<=ceil）"
        }
        require(criticalThreshold in MIN_RATIO..MAX_RATIO) {
            "暴击阈值越界：$criticalThreshold（允许 $MIN_RATIO..$MAX_RATIO）"
        }
    }

    companion object {
        /** 缺省基础成功率 0.5。 */
        const val DEFAULT_BASE = 0.5

        /**
         * 缺省属性差分母 K=100。
         *
         * 与 0..100 量纲的属性相配：满级 100 点差才把成功率推满 ±1.0，故 `0.05/0.95` 保底封顶
         * 在属性差约 ±45 处才触达，中间留出足够宽的概率带；取 10 会让 ±5 点差即饱和，检定退化成
         * 「一边倒」。（该值与 `CheckResolverBoundaryTest` / `CheckFrequencyTest` 的 p=0.6 口径同源。）
         */
        const val DEFAULT_K = 100.0

        /** 缺省成功率保底 5%。 */
        const val DEFAULT_FLOOR = 0.05

        /** 缺省成功率封顶 95%。 */
        const val DEFAULT_CEIL = 0.95

        /** 缺省暴击阈值 5%。 */
        const val DEFAULT_CRITICAL_THRESHOLD = 0.05

        /** 概率量纲下界。 */
        const val MIN_RATIO = 0.0

        /** 概率量纲上界。 */
        const val MAX_RATIO = 1.0
    }
}
