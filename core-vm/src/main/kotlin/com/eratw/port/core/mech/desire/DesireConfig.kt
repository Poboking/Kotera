package com.eratw.port.core.mech.desire

/**
 * 欲望机制配置（构造注入；W2.5 装配时可由设置面板或档位覆盖）。
 *
 * ## 缺省值（W2 新增机制的设计默认，非上游 C# 移植语义）
 *
 * 日衰减率（每日对每轴独立做 `current * (1 - rate)` 后向下取整，衰减只减不增）：
 * - 欲情 [desireDecayRate] = 0.12（每日回落约 12%）；
 * - 不满 [frustrationDecayRate] = 0.10；
 * - 依存 [dependenceDecayRate] = 0.05（依赖消退最慢）；
 * - 羞耻 [shameDecayRate] = 0.08。
 *
 * 交叉峰值阈值：欲情与不满同时达到 [peakDesireThreshold] / [peakFrustrationThreshold]
 * （缺省均 700）时，沿上升沿抛一次 `mech.desire.peak`；事件只描述事实，不决定演出内容。
 * 来源环形账容量 [ledgerCapacity] = 16（契约 §3-M1：只留最近 16 条）。
 *
 * ## 档位缩放口径
 *
 * `MechanicTier.weightScale`（LIGHT 0.45 / STANDARD 1.0 / INTENSE 1.6）只缩放
 * [DesireMechanic.add] 的强度增量；日衰减率是恢复系数、峰值阈值是触发门槛，均不随档位缩放。
 * `MechanicTier.NONE` 下 [DesireMechanic] 整体短路：不建状态、不写账、不发事件、持久段为 null。
 *
 * 注：本机制为 HIMERA-W2 新增，无反编译 C# 语义锚点；上述数值是 W2 设计默认，
 * 待 W2.5 真实语料 E2E 校准（见交付 TODO(verify)）。
 */
data class DesireConfig(
    val desireDecayRate: Double = DEFAULT_DESIRE_DECAY_RATE,
    val frustrationDecayRate: Double = DEFAULT_FRUSTRATION_DECAY_RATE,
    val dependenceDecayRate: Double = DEFAULT_DEPENDENCE_DECAY_RATE,
    val shameDecayRate: Double = DEFAULT_SHAME_DECAY_RATE,
    val peakDesireThreshold: Int = DEFAULT_PEAK_THRESHOLD,
    val peakFrustrationThreshold: Int = DEFAULT_PEAK_THRESHOLD,
    val ledgerCapacity: Int = DEFAULT_LEDGER_CAPACITY,
) {
    init {
        require(desireDecayRate in RATE_MIN..RATE_MAX) {
            "desireDecayRate 必须在 0..1：$desireDecayRate"
        }
        require(frustrationDecayRate in RATE_MIN..RATE_MAX) {
            "frustrationDecayRate 必须在 0..1：$frustrationDecayRate"
        }
        require(dependenceDecayRate in RATE_MIN..RATE_MAX) {
            "dependenceDecayRate 必须在 0..1：$dependenceDecayRate"
        }
        require(shameDecayRate in RATE_MIN..RATE_MAX) {
            "shameDecayRate 必须在 0..1：$shameDecayRate"
        }
        require(peakDesireThreshold in AXIS_MIN..AXIS_MAX) {
            "peakDesireThreshold 必须在 0..1000：$peakDesireThreshold"
        }
        require(peakFrustrationThreshold in AXIS_MIN..AXIS_MAX) {
            "peakFrustrationThreshold 必须在 0..1000：$peakFrustrationThreshold"
        }
        require(ledgerCapacity >= CAPACITY_MIN) {
            "ledgerCapacity 必须 >= 1：$ledgerCapacity"
        }
    }

    /** 取指定轴的日衰减率（四轴独立系数）。 */
    fun decayRate(axis: DesireAxis): Double = when (axis) {
        DesireAxis.DESIRE -> desireDecayRate
        DesireAxis.FRUSTRATION -> frustrationDecayRate
        DesireAxis.DEPENDENCE -> dependenceDecayRate
        DesireAxis.SHAME -> shameDecayRate
    }

    companion object {
        const val AXIS_MIN = 0
        const val AXIS_MAX = 1000
        const val RATE_MIN = 0.0
        const val RATE_MAX = 1.0
        const val CAPACITY_MIN = 1

        const val DEFAULT_DESIRE_DECAY_RATE = 0.12
        const val DEFAULT_FRUSTRATION_DECAY_RATE = 0.10
        const val DEFAULT_DEPENDENCE_DECAY_RATE = 0.05
        const val DEFAULT_SHAME_DECAY_RATE = 0.08
        const val DEFAULT_PEAK_THRESHOLD = 700
        const val DEFAULT_LEDGER_CAPACITY = 16

        /** 缺省配置实例。 */
        val DEFAULT: DesireConfig = DesireConfig()
    }
}
