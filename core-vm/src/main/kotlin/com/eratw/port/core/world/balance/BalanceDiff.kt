package com.eratw.port.core.world.balance

/**
 * 平衡曲线差异报告（G6 balance）。
 *
 * [lines] 为固定格式的逐行差异（已按稳定键排序）；[reportText] 输出带表头的完整文本。
 * 同两份表任意次 diff 必须逐字相同——评审与快照测试据此钉死格式稳定性。
 */
data class BalanceDiffReport(
    val oldStats: Set<String>,
    val newStats: Set<String>,
    val lines: List<String>,
) {
    /** 无任何差异。 */
    val isEmpty: Boolean get() = lines.isEmpty()

    /** 稳定文本格式：首行固定表头，无差异时第二行固定 `(no changes)`。 */
    fun reportText(): String = buildString {
        appendLine(HEADER)
        if (lines.isEmpty()) {
            appendLine(NO_CHANGES)
        } else {
            lines.forEach { appendLine(it) }
        }
    }

    companion object {
        const val HEADER: String = "BALANCE DIFF v1"
        const val NO_CHANGES: String = "(no changes)"
    }
}

/**
 * 差异报告生成器：旧表 [old] vs 新表 [current]。
 *
 * 行格式（字段顺序固定，stat / level 均按字典序与数值序排序，与 CSV 行序无关）：
 * - `[REMOVED] stat=<id>`：旧有新无；
 * - `[ADDED] stat=<id>`：新有旧无；
 * - `[CHANGED] stat=<id> field=cap|growth|inflection old=<旧> new=<新>`：参数变化；
 * - `[ADDED_POINT]` / `[REMOVED_POINT]` / `[CHANGED_POINT]`：阈值点增删改。
 */
object BalanceDiffReporter {

    fun diff(old: BalanceCurveTable, current: BalanceCurveTable): BalanceDiffReport {
        val oldStats = old.curves.keys
        val newStats = current.curves.keys
        val lines = mutableListOf<String>()

        oldStats.filterNot { it in newStats }.sorted().forEach { stat ->
            lines.add("[REMOVED] stat=$stat")
        }
        newStats.filterNot { it in oldStats }.sorted().forEach { stat ->
            lines.add("[ADDED] stat=$stat")
        }

        oldStats.filter { it in newStats }.sorted().forEach { stat ->
            val oldCurve = old.curves[stat]!!
            val newCurve = current.curves[stat]!!

            if (oldCurve.cap != newCurve.cap) {
                lines.add("[CHANGED] stat=$stat field=cap old=${oldCurve.cap} new=${newCurve.cap}")
            }
            if (oldCurve.growth.compareTo(newCurve.growth) != 0) {
                lines.add(
                    "[CHANGED] stat=$stat field=growth " +
                        "old=${oldCurve.growth.toPlainString()} new=${newCurve.growth.toPlainString()}",
                )
            }
            if (oldCurve.inflection != newCurve.inflection) {
                lines.add(
                    "[CHANGED] stat=$stat field=inflection " +
                        "old=${oldCurve.inflection} new=${newCurve.inflection}",
                )
            }

            appendPointDiff(lines, stat, oldCurve, newCurve)
        }

        return BalanceDiffReport(oldStats, newStats, lines)
    }

    /** 逐 level 的阈值点增删改；拆出自 [diff] 以压低单函数圈复杂度。 */
    private fun appendPointDiff(
        lines: MutableList<String>,
        stat: String,
        oldCurve: StatCurve,
        newCurve: StatCurve,
    ) {
        val oldByLevel = oldCurve.points.associateBy { it.level }
        val newByLevel = newCurve.points.associateBy { it.level }
        (oldByLevel.keys + newByLevel.keys).sorted().forEach { level ->
            val oldPoint = oldByLevel[level]
            val newPoint = newByLevel[level]
            when {
                oldPoint == null && newPoint != null ->
                    lines.add("[ADDED_POINT] stat=$stat level=$level new=${newPoint.threshold}")
                newPoint == null && oldPoint != null ->
                    lines.add("[REMOVED_POINT] stat=$stat level=$level old=${oldPoint.threshold}")
                oldPoint != null && newPoint != null && oldPoint.threshold != newPoint.threshold ->
                    lines.add(
                        "[CHANGED_POINT] stat=$stat level=$level " +
                            "old=${oldPoint.threshold} new=${newPoint.threshold}",
                    )
            }
        }
    }
}
