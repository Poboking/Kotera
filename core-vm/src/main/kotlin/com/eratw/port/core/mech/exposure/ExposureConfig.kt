package com.eratw.port.core.mech.exposure

/**
 * M5 暴露机制的参数表与调参（CONTRACT-HIMERA-W2.md §3-M5）。
 *
 * 私密度按场所 id 注入：[privacyScores] 给 0..100 的场所分，未登记场所走 [defaultPrivacy]。
 * 本类只承载可注入参数与入参校验，不含场景状态机；状态机见 [ExposureMechanic]。
 *
 * 纯 JVM 数据类：无 Android API、无静态可变全局。
 */
data class ExposureConfig(
    /** 场所 id → 私密度分（0..100）；缺表场所取 [defaultPrivacy]。 */
    val privacyScores: Map<String, Int> = emptyMap(),
    /** 未在 [privacyScores] 登记的场所默认私密度（0..100，默认 0 = 公共场所，隐私因子为 0）。 */
    val defaultPrivacy: Int = DEFAULT_PRIVACY,
    /** 每 tick 环境噪声幅度：noise = rng.nextDouble() * [noiseScale]。 */
    val noiseScale: Double = DEFAULT_NOISE_SCALE,
    /** 累计暴露触发阈值：累计值 ≥ [catchThreshold] 即 caught。 */
    val catchThreshold: Double = DEFAULT_CATCH_THRESHOLD,
    /** 触发后保留比例：契约「清零 50%」= 扣除一半、保留 [catchRetainRatio]（默认 0.5）。 */
    val catchRetainRatio: Double = DEFAULT_CATCH_RETAIN_RATIO,
    /** 单次 ΔE 下限：公式 clamp(..., min = [minDelta])，默认 5。 */
    val minDelta: Double = DEFAULT_MIN_DELTA,
) {
    init {
        require(privacyScores.values.all { it in PRIVACY_MIN..PRIVACY_MAX }) {
            "私密度分必须在 $PRIVACY_MIN..$PRIVACY_MAX：$privacyScores"
        }
        require(defaultPrivacy in PRIVACY_MIN..PRIVACY_MAX) {
            "defaultPrivacy 必须在 $PRIVACY_MIN..$PRIVACY_MAX：$defaultPrivacy"
        }
        require(noiseScale >= ZERO) { "noiseScale 不能为负：$noiseScale" }
        require(catchThreshold > ZERO) { "catchThreshold 必须为正：$catchThreshold" }
        require(catchRetainRatio in ZERO..ONE) { "catchRetainRatio 必须在 0..1：$catchRetainRatio" }
        require(minDelta >= ZERO) { "minDelta 不能为负：$minDelta" }
    }

    companion object {
        const val PRIVACY_MIN = 0
        const val PRIVACY_MAX = 100
        const val PRIVACY_SCALE = 100.0
        const val DEFAULT_PRIVACY = 0
        const val DEFAULT_NOISE_SCALE = 5.0
        const val DEFAULT_CATCH_THRESHOLD = 100.0
        const val DEFAULT_CATCH_RETAIN_RATIO = 0.5
        const val DEFAULT_MIN_DELTA = 5.0

        private const val ZERO = 0.0
        private const val ONE = 1.0
    }
}
