package com.eratw.port.core.mech.cycle

/**
 * 周期机制参数（全部可注入；缺省值是 W2 机制占位口径，不是游戏数值定论）。
 *
 * 缺省口径（测试钉死，改动需同步改 `CyclePhaseTest` / `CycleConceiveTest`）：
 * - 周期长度 [CycleWindow.cycleLength] 天；危险日区间第 [CycleWindow.riskyStartDay]..
 *   [CycleWindow.riskyEndDay] 天（含端点）；排卵日 [CycleWindow.ovulationDay] 落在危险区间内作为峰值。
 * - 相位基础受孕率：SAFE [PhaseRates.safe] / RISKY [PhaseRates.risky] / OVULATION [PhaseRates.ovulation]，
 *   再统一乘 [fertilityCoefficient]，结果钳到 0..1。
 * - 妊娠长度 [PregnancyConfig.lengthDays] 天；里程碑 [PregnancyConfig.milestoneDays]（月度近似，仅用于机制事件）。
 *
 * 这些是机制层可注入参数；真实语料数值校准与 W3 家族直建归后续波次。本路只写机制，不写任何成人文本。
 *
 * @property window 周期日历窗口（长度 / 危险区间 / 排卵日）。
 * @property fertilityCoefficient 生育力系数，乘在相位基础率上，非负。
 * @property rates 相位基础受孕率表（相位 × 生育力系数的「相位」侧）。
 * @property pregnancy 妊娠长度与里程碑。
 */
class CycleConfig(
    val window: CycleWindow = CycleWindow(),
    val fertilityCoefficient: Double = DEFAULT_FERTILITY_COEFFICIENT,
    val rates: PhaseRates = PhaseRates(),
    val pregnancy: PregnancyConfig = PregnancyConfig(),
) {
    init {
        require(window.cycleLength > ZERO) { "cycleLength 必须为正：${window.cycleLength}" }
        require(window.riskyStartDay in ONE..window.cycleLength) {
            "riskyStartDay 越界：${window.riskyStartDay}（周期 ${window.cycleLength}）"
        }
        require(window.riskyEndDay in window.riskyStartDay..window.cycleLength) {
            "riskyEndDay 越界：${window.riskyEndDay}"
        }
        require(window.ovulationDay in window.riskyStartDay..window.riskyEndDay) {
            "ovulationDay 必须落在危险区间内：${window.ovulationDay}"
        }
        require(fertilityCoefficient >= RATE_FLOOR) { "fertilityCoefficient 不能为负：$fertilityCoefficient" }
        require(rates.safe in RATE_FLOOR..RATE_CEIL) { "safe 基础率越界：${rates.safe}" }
        require(rates.risky in RATE_FLOOR..RATE_CEIL) { "risky 基础率越界：${rates.risky}" }
        require(rates.ovulation in RATE_FLOOR..RATE_CEIL) { "ovulation 基础率越界：${rates.ovulation}" }
        require(pregnancy.lengthDays > ZERO) { "pregnancyLengthDays 必须为正：${pregnancy.lengthDays}" }
        require(pregnancy.milestoneDays.isNotEmpty()) { "milestoneDays 不能为空" }
        require(
            pregnancy.milestoneDays.zipWithNext().all { (prev, next) -> prev < next },
        ) { "milestoneDays 必须严格递增：${pregnancy.milestoneDays}" }
        require(pregnancy.milestoneDays.all { it in ONE until pregnancy.lengthDays }) {
            "里程碑必须落在 1..lengthDays-1：${pregnancy.milestoneDays} / ${pregnancy.lengthDays}"
        }
    }

    /** 危险区间天数（含排卵日）。 */
    fun riskyWindowLength(): Int = window.riskyEndDay - window.riskyStartDay + ONE

    /** 某相位在一个周期内占的天数；三者之和恒等于 [CycleWindow.cycleLength]。 */
    fun phaseDayCount(phase: CyclePhase): Int = when (phase) {
        CyclePhase.SAFE -> window.cycleLength - riskyWindowLength()
        CyclePhase.RISKY -> riskyWindowLength() - ONE
        CyclePhase.OVULATION -> ONE
    }

    /** 相位 × 生育力系数后的实际受孕率，钳到 0..1。 */
    fun effectiveRate(phase: CyclePhase): Double {
        val base = when (phase) {
            CyclePhase.SAFE -> rates.safe
            CyclePhase.RISKY -> rates.risky
            CyclePhase.OVULATION -> rates.ovulation
        }
        return (base * fertilityCoefficient).coerceIn(RATE_FLOOR, RATE_CEIL)
    }

    /** 周期日历窗口：长度与危险日区间（均为周期内 1-based 位置）。 */
    data class CycleWindow(
        val cycleLength: Int = DEFAULT_CYCLE_LENGTH,
        val riskyStartDay: Int = DEFAULT_RISKY_START,
        val riskyEndDay: Int = DEFAULT_RISKY_END,
        val ovulationDay: Int = DEFAULT_OVULATION_DAY,
    )

    /** 相位基础受孕率表；实际率 = 基础率 × 生育力系数。 */
    data class PhaseRates(
        val safe: Double = DEFAULT_SAFE_RATE,
        val risky: Double = DEFAULT_RISKY_RATE,
        val ovulation: Double = DEFAULT_OVULATION_RATE,
    )

    /** 妊娠参数：总天数与里程碑日（里程碑仅用于机制事件，不决定玩法文本）。 */
    data class PregnancyConfig(
        val lengthDays: Int = DEFAULT_PREGNANCY_LENGTH,
        val milestoneDays: List<Int> = DEFAULT_MILESTONES,
    )

    companion object {
        const val DEFAULT_CYCLE_LENGTH = 28
        const val DEFAULT_RISKY_START = 10
        const val DEFAULT_RISKY_END = 17
        const val DEFAULT_OVULATION_DAY = 14
        const val DEFAULT_FERTILITY_COEFFICIENT = 1.0
        const val DEFAULT_SAFE_RATE = 0.02
        const val DEFAULT_RISKY_RATE = 0.12
        const val DEFAULT_OVULATION_RATE = 0.30
        const val DEFAULT_PREGNANCY_LENGTH = 280

        /** 月度近似里程碑（天）；仅用于机制事件，不决定任何玩法文本。 */
        val DEFAULT_MILESTONES: List<Int> = listOf(30, 60, 90, 120, 150, 180, 210, 240, 270)

        const val RATE_FLOOR = 0.0
        const val RATE_CEIL = 1.0
        private const val ZERO = 0
        private const val ONE = 1
    }
}
