package com.eratw.port.core.world.balance

import java.math.BigDecimal

/**
 * 单个素质（ABL / EXP / TALENT）的曲线定义。
 *
 * @param cap 上限（正整数）
 * @param growth 增长系数（正十进制，保留作者文本精度）
 * @param inflection 收益递减拐点（0..cap）
 * @param points 按 level 升序的阈值点（level → 累计阈值）
 */
data class StatCurve(
    val stat: String,
    val cap: Long,
    val growth: BigDecimal,
    val inflection: Long,
    val points: List<CurvePoint>,
)

/** 曲线阈值点：[level] 级对应的累计阈值 [threshold]。 */
data class CurvePoint(
    val level: Int,
    val threshold: Long,
)

/**
 * 校验违例。[stat] 为 null 表示表级问题（如整表为空）。
 */
data class BalanceViolation(
    val stat: String?,
    val message: String,
)

/**
 * 平衡曲线表（HIMERA-W2 G6 balance）。
 *
 * 表由 [BalanceCsvParser] 从作者可改的 CSV 文本解析；本类负责：
 * ① [validate] 拒负值 / 非单调 / 越界参数；② [diff] 出旧 vs 新的稳定差异报告。
 *
 * 纯 JVM、无静态可变状态。
 */
class BalanceCurveTable(
    val curves: Map<String, StatCurve>,
) {
    /**
     * 校验全部曲线，返回违例列表；空列表 = 合法。
     *
     * 检查项：cap/growth 为正、inflection 非负且不超过 cap、level 从 1 起且不重复、
     * threshold 非负且随 level 单调不减。
     */
    fun validate(): List<BalanceViolation> {
        val violations = mutableListOf<BalanceViolation>()
        if (curves.isEmpty()) {
            violations.add(BalanceViolation(null, "曲线表为空：至少需要一个素质行"))
        }
        curves.forEach { (stat, curve) ->
            if (curve.cap <= 0L) {
                violations.add(BalanceViolation(stat, "cap 必须为正，实际=${curve.cap}"))
            }
            if (curve.growth.signum() <= 0) {
                violations.add(
                    BalanceViolation(stat, "growth 必须为正，实际=${curve.growth.toPlainString()}"),
                )
            }
            if (curve.inflection < 0L) {
                violations.add(BalanceViolation(stat, "inflection 不得为负，实际=${curve.inflection}"))
            }
            if (curve.cap > 0L && curve.inflection > curve.cap) {
                violations.add(
                    BalanceViolation(stat, "inflection 不得大于 cap：${curve.inflection} > ${curve.cap}"),
                )
            }
            if (curve.points.isEmpty()) {
                violations.add(BalanceViolation(stat, "至少需要一个 level 阈值行"))
            }
            validatePoints(stat, curve.points, violations)
        }
        return violations
    }

    /** 逐点校验 level / threshold；拆出自 [validate] 以压低单函数圈复杂度。 */
    private fun validatePoints(
        stat: String,
        points: List<CurvePoint>,
        violations: MutableList<BalanceViolation>,
    ) {
        val levels = HashSet<Int>()
        var previousThreshold: Long? = null
        points.forEach { point ->
            if (point.level < 1) {
                violations.add(BalanceViolation(stat, "level 必须 ≥ 1，实际=${point.level}"))
            }
            if (!levels.add(point.level)) {
                violations.add(BalanceViolation(stat, "level 重复：${point.level}"))
            }
            if (point.threshold < 0L) {
                violations.add(
                    BalanceViolation(
                        stat,
                        "threshold 不得为负：level=${point.level} threshold=${point.threshold}",
                    ),
                )
            }
            val prev = previousThreshold
            if (prev != null && point.threshold < prev) {
                violations.add(
                    BalanceViolation(
                        stat,
                        "threshold 非单调不减：level=${point.level} $prev -> ${point.threshold}",
                    ),
                )
            }
            previousThreshold = point.threshold
        }
    }

    /** 校验失败直接抛异常（fail-closed）；合法时无返回。 */
    fun requireValid() {
        val violations = validate()
        if (violations.isNotEmpty()) {
            throw IllegalArgumentException(
                "平衡曲线表校验失败：\n" +
                    violations.joinToString("\n") { "[${it.stat ?: "table"}] ${it.message}" },
            )
        }
    }

    /**
     * 以本表为旧版，与 [current] 新版生成差异报告。
     * 报告格式固定、排序确定，同两份表任意次调用逐字相同。
     */
    fun diff(current: BalanceCurveTable): BalanceDiffReport = BalanceDiffReporter.diff(this, current)
}
