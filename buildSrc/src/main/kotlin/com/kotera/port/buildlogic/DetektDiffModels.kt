package com.kotera.port.buildlogic

/**
 * detekt 增量闸的判定模型：违例条目、改动行索引、增量选取。
 *
 * 数据面单独成文件，是为了让每个文件的函数数落在 detekt 自己的 `TooManyFunctions` 阈值内
 * （阈值 11）——闸门代码自己也得先过闸，否则它每天只会刷自己的红。
 */

/** detekt XML 里一条违例（只留闸门判定用得上的字段）。 */
internal data class DetektIssue(
    val rule: String,
    /** 相对 git 仓库根的路径，正斜杠。 */
    val path: String,
    val line: Int,
    val message: String,
)

/** git diff 的改动行索引：仓库相对路径 → 新文件行号区间（闭区间，1 起）。 */
internal class ChangedLines(val files: Map<String, List<IntRange>>) {

    fun touched(path: String, line: Int): Boolean = files[path]?.any { line in it } ?: false

    fun rangesOf(path: String): List<IntRange> = files[path].orEmpty()

    val fileCount: Int get() = files.size

    val lineCount: Int get() = files.values.sumOf { ranges -> ranges.sumOf { it.last - it.first + 1 } }

    fun isEmpty(): Boolean = files.isEmpty()

    /** 并进另一份索引（未跟踪新文件等），同名文件区间合并。 */
    fun merge(extra: Map<String, List<IntRange>>): ChangedLines {
        if (extra.isEmpty()) return this
        val merged = LinkedHashMap<String, MutableList<IntRange>>()
        for ((path, ranges) in files) merged.getOrPut(path) { mutableListOf() } += ranges
        for ((path, ranges) in extra) merged.getOrPut(path) { mutableListOf() } += ranges
        return ChangedLines(merged.mapValues { it.value.toList() })
    }
}

/** 整文件行区间（未跟踪的新文件用）。 */
internal fun wholeFileLines(lineCount: Int): List<IntRange> =
    if (lineCount <= 0) emptyList() else listOf(1..lineCount)

/** 只留落进改动行的违例；按 (rule, path, line) 去重（同规则同处只报一次）。 */
internal fun selectOffenders(issues: List<DetektIssue>, changed: ChangedLines): List<DetektIssue> =
    issues.filter { changed.touched(it.path, it.line) }
        .distinctBy { Triple(it.rule, it.path, it.line) }
        .sortedWith(compareBy({ it.path }, { it.line }, { it.rule }))
