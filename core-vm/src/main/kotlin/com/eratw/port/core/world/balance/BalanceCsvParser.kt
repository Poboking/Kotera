package com.eratw.port.core.world.balance

import java.math.BigDecimal

/** CSV 解析失败（缺列、坏数字、行列数不符等），fail-closed。 */
class BalanceParseException(
    message: String,
    cause: Throwable? = null,
) : IllegalArgumentException(message, cause)

/**
 * 平衡曲线 CSV 解析器（HIMERA-W2 G6 balance）。
 *
 * 作者可直接编辑的文本格式，首行表头，必需列：
 * `stat,level,cap,growth,inflection,threshold`。
 *
 * - `stat`：素质 id（ABL / EXP / TALENT 等）；同一 stat 的多行按 level 组成一条曲线。
 * - `level`：等级（≥1，同 stat 内不重复）。
 * - `cap`：该素质上限（同一 stat 各行必须一致）。
 * - `growth`：增长系数（十进制，保留作者文本精度，如 1.15）。
 * - `inflection`：收益递减拐点（同一 stat 各行必须一致）。
 * - `threshold`：该 level 的累计阈值（随 level 单调不减）。
 *
 * 空行与以 `#` 开头的注释行忽略；列名大小写不敏感；多余表头列允许（前向兼容），
 * 但数据行列数必须与表头一致。缺必需列、数字不可解析、同 stat 参数跨行不一致一律抛
 * [BalanceParseException]（fail-closed）。负值与非单调由 [BalanceCurveTable.validate] 拒绝。
 */
object BalanceCsvParser {

    /** 必需列（顺序即文档顺序，缺失任一即 fail-closed）。 */
    val REQUIRED_COLUMNS: List<String> =
        listOf("stat", "level", "cap", "growth", "inflection", "threshold")

    private const val COMMENT_PREFIX: String = "#"

    /** 一条数据行；lineNo 为原文本行号（1 起），供报错定位。 */
    private data class RawRow(val lineNo: Int, val fields: List<String>)

    /** 同 stat 首行的固定参数（cap/growth/inflection 跨行必须一致）。 */
    private data class CurveParams(val cap: Long, val growth: BigDecimal, val inflection: Long)

    /** 解析 CSV 文本为曲线表；语法/缺列问题抛 [BalanceParseException]。 */
    fun parse(text: String): BalanceCurveTable {
        val (header, dataRows) = readRows(text.replace("\r\n", "\n").replace("\r", "\n"))
        val headerColumns = header
            ?: throw BalanceParseException("CSV 缺少表头行：必需列 $REQUIRED_COLUMNS")
        val columnIndex = requireColumns(headerColumns)
        val grouped = LinkedHashMap<String, MutableList<RawRow>>()
        dataRows.forEach { row ->
            val stat = requireRowStat(row, headerColumns, columnIndex)
            grouped.getOrPut(stat) { mutableListOf() }.add(row)
        }
        val curves = grouped.map { (stat, rows) -> buildCurve(stat, rows, columnIndex) }
            .associateBy { it.stat }
        return BalanceCurveTable(curves)
    }

    /** 拆分表头与数据行，忽略空行 / 注释行；列名归一为小写。 */
    private fun readRows(normalized: String): Pair<List<String>?, List<RawRow>> {
        var header: List<String>? = null
        val dataRows = mutableListOf<RawRow>()
        normalized.split("\n").forEachIndexed { index, rawLine ->
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith(COMMENT_PREFIX)) return@forEachIndexed
            val fields = line.split(",").map { it.trim() }
            if (header == null) {
                header = fields.map { it.lowercase() }
            } else {
                dataRows.add(RawRow(index + 1, fields))
            }
        }
        return header to dataRows
    }

    /** 必需列齐全，返回列名 → 下标映射。 */
    private fun requireColumns(headerColumns: List<String>): Map<String, Int> {
        val missing = REQUIRED_COLUMNS.filterNot { it in headerColumns }
        if (missing.isNotEmpty()) {
            throw BalanceParseException(
                "CSV 缺列（fail-closed）：$missing；实际表头=$headerColumns",
            )
        }
        return headerColumns.withIndex().associate { (i, name) -> name to i }
    }

    /** 行 shape 校验（列数一致、stat 非空），返回 stat。 */
    private fun requireRowStat(
        row: RawRow,
        headerColumns: List<String>,
        columnIndex: Map<String, Int>,
    ): String {
        if (row.fields.size != headerColumns.size) {
            throw BalanceParseException(
                "第 ${row.lineNo} 行列数 ${row.fields.size} 与表头列数 ${headerColumns.size} 不一致",
            )
        }
        val stat = row.fields[columnIndex.getValue("stat")]
        if (stat.isEmpty()) {
            throw BalanceParseException("第 ${row.lineNo} 行 stat 为空")
        }
        return stat
    }

    /** 一个 stat 的多行 → 一条曲线；固定参数跨行不一致即 fail-closed。 */
    private fun buildCurve(
        stat: String,
        rows: List<RawRow>,
        columnIndex: Map<String, Int>,
    ): StatCurve {
        var first: CurveParams? = null
        val points = rows.map { row ->
            fun column(name: String): String = row.fields[columnIndex.getValue(name)]
            val level = parseLong(row.lineNo, "level", column("level")).toInt()
            val current = CurveParams(
                cap = parseLong(row.lineNo, "cap", column("cap")),
                growth = parseBigDecimal(row.lineNo, "growth", column("growth")),
                inflection = parseLong(row.lineNo, "inflection", column("inflection")),
            )
            val threshold = parseLong(row.lineNo, "threshold", column("threshold"))
            if (first == null) {
                first = current
            } else {
                requireSameParams(stat, row, first!!, current)
            }
            CurvePoint(level, threshold)
        }.sortedBy { it.level }
        return StatCurve(
            stat = stat,
            cap = first!!.cap,
            growth = first!!.growth,
            inflection = first!!.inflection,
            points = points,
        )
    }

    /** 固定参数一致性：三条不符并成一条报错（单次 throw）。 */
    private fun requireSameParams(
        stat: String,
        row: RawRow,
        first: CurveParams,
        current: CurveParams,
    ) {
        val problems = mutableListOf<String>()
        if (first.cap != current.cap) {
            problems.add("cap 与首行不一致：${first.cap} vs ${current.cap}")
        }
        if (first.growth.compareTo(current.growth) != 0) {
            problems.add(
                "growth 与首行不一致：${first.growth.toPlainString()} vs ${current.growth.toPlainString()}",
            )
        }
        if (first.inflection != current.inflection) {
            problems.add("inflection 与首行不一致：${first.inflection} vs ${current.inflection}")
        }
        if (problems.isNotEmpty()) {
            throw BalanceParseException(
                "stat=$stat 第 ${row.lineNo} 行 " + problems.joinToString("；"),
            )
        }
    }

    private fun parseLong(lineNo: Int, column: String, raw: String): Long =
        raw.toLongOrNull()
            ?: throw BalanceParseException("第 $lineNo 行 $column 不是整数：$raw")

    private fun parseBigDecimal(lineNo: Int, column: String, raw: String): BigDecimal =
        try {
            BigDecimal(raw)
        } catch (e: NumberFormatException) {
            throw BalanceParseException("第 $lineNo 行 $column 不是十进制数：$raw", e)
        }
}
