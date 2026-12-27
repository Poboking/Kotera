package com.kotera.port.erbcc

/**
 * `--engine-report-md` 的 Markdown 渲染器：把与 `--engine-report` **同一份** [EngineReport]
 * 内存模型渲染成人类可读的兼容性报告（JSON 给机器 / Markdown 给人，单点事实两个出口，
 * 不二次收集、不各算一遍计数）。
 *
 * ## 段序与空段口径
 *
 * 总览 → 不支持面（命令 / 函数 / 构造三组）→ 原生函数。空段写「（无）」而不是整节省略：
 * 「本档零缺口」与「渲染器漏了一段」必须可区分 —— 空报告用例（`EngineReportCompatSectionsTest`）
 * 把这条钉成机器事实。
 *
 * ## 取值为英文常量的理由
 *
 * 段内 status / category 直接输出 [EngineReportCategory] / [EngineReportNativeStatus] 的字面值
 * （command / function / construct、available / host / missing），与 JSON 的机器可读值逐字相同，
 * 报告与 JSON 可逐项对照，不必维护第二套中文映射表（I2 一个事实一个出处）。
 */
object EngineReportMarkdown {

    /** 不支持面按类别分组的固定段序；未知类别（前向兼容）按名字排序追加在尾。 */
    private val CATEGORY_ORDER = listOf(
        EngineReportCategory.COMMAND,
        EngineReportCategory.FUNCTION,
        EngineReportCategory.CONSTRUCT,
        EngineReportCategory.SYNTAX,
        EngineReportCategory.VARIABLE,
        EngineReportCategory.NATIVE,
    )

    /** [EngineReportNativeStatus] 的固定展示序；未知状态（前向兼容）追加在尾。 */
    private val STATUS_ORDER = listOf(
        EngineReportNativeStatus.AVAILABLE,
        EngineReportNativeStatus.HOST,
        EngineReportNativeStatus.MISSING,
    )

    /** 渲染整份报告；返回文本以单个换行结尾（可直接写盘，行尾风格 = \n，不随平台漂移）。 */
    fun render(report: EngineReport): String {
        val sb = StringBuilder()
        sb.append("# 引擎兼容性报告\n\n")
        sb.append("- 目标档：").append(code(report.profile))
            .append("（engine=").append(report.engine)
            .append("，version=").append(report.version).append("）\n")
        sb.append("- 语料：").append(code(report.corpusRoot.toString())).append("\n\n")
        appendReadings(sb, report)
        appendUnsupported(sb, report)
        appendNativeFunctions(sb, report.nativeFunctions)
        return sb.toString()
    }

    private fun appendReadings(sb: StringBuilder, report: EngineReport) {
        sb.append("## 编译读数\n\n")
        sb.append("| 读数 | 值 |\n| --- | --- |\n")
        sb.append("| 文件 | ").append(report.files).append(" |\n")
        sb.append("| 已编译 | ").append(report.compiled).append(" |\n")
        sb.append("| 解析失败切片 | ").append(report.parseFailures).append(" |\n")
        sb.append("| 不支持面条目 | ").append(report.unsupported.size).append(" |\n")
        sb.append("| 原生函数条目 | ").append(report.nativeFunctions.size).append(" |\n\n")
    }

    private fun appendUnsupported(sb: StringBuilder, report: EngineReport) {
        val byCategory = LinkedHashMap<String, MutableList<EngineReportUnsupported>>()
        for (row in report.unsupported) {
            byCategory.getOrPut(row.category) { ArrayList() }.add(row)
        }
        sb.append("## 不支持面（unsupported）\n\n")
        sb.append("命令 ").append(countOf(report, EngineReportCategory.COMMAND)).append(" 条 / ")
            .append("函数 ").append(countOf(report, EngineReportCategory.FUNCTION)).append(" 条 / ")
            .append("构造 ").append(countOf(report, EngineReportCategory.CONSTRUCT)).append(" 条。\n\n")
        for (category in CATEGORY_ORDER) {
            appendUnsupportedGroup(sb, category, byCategory.remove(category))
        }
        // 前向兼容：渲染器不认识的类别也照常出表（键名原样当小标题），不静默吞掉。
        for ((category, rows) in byCategory.entries.sortedBy { it.key }) {
            appendUnsupportedGroup(sb, category, rows)
        }
    }

    private fun appendUnsupportedGroup(
        sb: StringBuilder,
        category: String,
        rows: List<EngineReportUnsupported>?,
    ) {
        sb.append("### ").append(categoryTitle(category)).append("：").append(rows?.size ?: 0).append(" 条\n\n")
        if (rows.isNullOrEmpty()) {
            sb.append("（无）\n\n")
            return
        }
        // 末列统一「证据 / 行号来源」：构造类给行号来源（区分「引擎缺该构造」与「语料自己写错」），
        // 能力面行给证据锚（reference/<tree>/<file>:<line>），纯语料命令/函数行留空。
        sb.append("| 名字 | 位置 | 证据 / 行号来源 |\n| --- | --- | --- |\n")
        for (row in rows) {
            sb.append("| ").append(cell(row.name)).append(" | ").append(location(row.file, row.line))
                .append(" | ").append(cell(row.detail).ifEmpty { "—" }).append(" |\n")
        }
        sb.append("\n")
    }

    private fun appendNativeFunctions(sb: StringBuilder, rows: List<EngineReportNativeFunction>) {
        sb.append("## 原生函数（nativeFunctions）：").append(rows.size).append(" 条\n\n")
        if (rows.isEmpty()) {
            sb.append("（无）\n")
            return
        }
        sb.append("| 名字 | 状态 | 判定依据 | 位置 | 证据 |\n| --- | --- | --- | --- | --- |\n")
        for (row in rows) {
            sb.append("| ").append(cell(row.name)).append(" | ").append(row.status)
                .append(" | ").append(row.basis)
                .append(" | ").append(location(row.file, row.line))
                .append(" | ").append(cell(row.anchor).ifEmpty { "—" }).append(" |\n")
        }
        sb.append("\n状态分布：")
        val order = STATUS_ORDER + rows.map { it.status }.distinct().filter { it !in STATUS_ORDER }.sorted()
        sb.append(order.joinToString(" / ") { status -> status + " " + rows.count { it.status == status } })
        sb.append("。\n")
    }

    private fun countOf(report: EngineReport, category: String): Int =
        report.unsupported.count { it.category == category }

    /** 类别 → 小标题；未知类别原样显示键名（前向兼容，不 throw）。 */
    private fun categoryTitle(category: String): String = when (category) {
        EngineReportCategory.COMMAND -> "命令（command）"
        EngineReportCategory.FUNCTION -> "函数面（function）"
        EngineReportCategory.CONSTRUCT -> "构造/解析（construct）"
        EngineReportCategory.SYNTAX -> "方言/语法（syntax）"
        EngineReportCategory.VARIABLE -> "变量保留（variable）"
        EngineReportCategory.NATIVE -> "原生函数（native）"
        else -> category
    }

    /** 「文件:行」口径；函数缺口无源文件维度（空串）时退化成「行 N」，负行号如实写「无源行」。 */
    private fun location(file: String, line: Int): String = when {
        line < 0 -> "（无源行）"
        file.isEmpty() -> "行 " + line
        else -> cell(file) + ":" + line
    }

    /**
     * Markdown 表格单元转义：竖线会截断列、换行会截断行。
     *
     * 失败正文（构造类的 name/detail）是语料原文派生，可能含这两个字符 —— 不转义会让表结构
     * 被语料内容破坏（报告本身不能因为「被报告的内容」而坏掉）。
     */
    private fun cell(text: String): String = text
        .replace("|", "\\|")
        .replace("\r", " ")
        .replace("\n", " ")

    /** 行内代码片段；内容里的反引号替换成单引号（不追求可逆，只求不破坏行内 code span）。 */
    private fun code(text: String): String = "`" + text.replace("`", "'") + "`"
}
