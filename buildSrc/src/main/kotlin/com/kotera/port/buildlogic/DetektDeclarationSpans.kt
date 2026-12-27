package com.kotera.port.buildlogic

/**
 * 声明跨度：把「被改动行所在的整个声明」并进判定索引。
 *
 * 解决的是本闸的已知盲区：`LongMethod` / `TooManyFunctions` 这类规则报告在**声明行**，
 * 而人改的是函数体 —— 声明行没动，改动行就与报告行不重合，闸门看不见。
 * 打开 `-PdetektDiffDeclarationSpan=true` 后，按改动行向上找最近的声明行、再往下数配对收尾行，
 * 把整段并入；代价是连带该函数里既有的声明级债一起判红，所以默认关。
 *
 * 只认 `fun` / `class` / `object` / `interface` / `constructor`：函数体里的局部 `val` 不是声明锚点，
 * 认它会把「改了一行局部变量」误扩成整段，得不偿失（声明级规则本来就只报在类/函数声明行）。
 */

/** 声明行前缀（含注解与修饰符链），只覆盖类/函数/次构造这类真声明。 */
private val DECLARATION_PREFIX = Regex(
    "^(?:@\\w+(?:\\([^)]*\\))?\\s+)*" +
        "(?:(?:public|private|protected|internal|override|open|abstract|sealed|final|data|enum|annotation|" +
        "inner|value|inline|suspend|operator|infix|tailrec|external|companion)\\s+)*" +
        "(fun|class|object|interface|constructor)\\b",
)

/**
 * 严格档：把「被改动行所在声明」的整段行号并进索引，专治「只改函数体、声明行没动」的盲区。
 *
 * 数不干净（字符串 / 注释 / 文件截断）就退回原区间，最坏结果只是维持保守档的盲区，
 * 绝不凭猜造出假红。
 */
internal fun withDeclarationSpans(changed: ChangedLines, sourceOf: (String) -> List<String>): ChangedLines {
    val extra = LinkedHashMap<String, List<IntRange>>()
    for ((path, ranges) in changed.files) {
        val lines = sourceOf(path)
        val spans = if (lines.isEmpty()) emptyList() else ranges.mapNotNull { declarationSpanOf(lines, it.first) }
        if (spans.isNotEmpty()) extra[path] = spans
    }
    return changed.merge(extra)
}

/**
 * 从 [anchorLine]（1 起）向上找最近的、且确实包住这么一行的声明，返回整个声明的行区间。
 *
 * 「确实包住」靠数花括号确认：声明行往下数到深度归零的位置必须不早于锚点，
 * 否则这个声明跟锚点无关（典型是属性初始化里的对象表达式），继续往上找。
 */
internal fun declarationSpanOf(lines: List<String>, anchorLine: Int): IntRange? {
    val anchor = (anchorLine.coerceAtLeast(1) - 1).coerceAtMost(lines.size - 1)
    var index = anchor
    while (index >= 0) {
        val last = if (isDeclarationLine(lines[index])) closingIndex(lines, index) else null
        if (last != null && last >= anchor) return (index + 1)..(last + 1)
        index--
    }
    return null
}

/** 从声明行往下数花括号，返回深度归零的那一行（0 起）；数不平返回 null。 */
private fun closingIndex(lines: List<String>, start: Int): Int? {
    var depth = 0
    var opened = false
    for (i in start until lines.size) {
        val (open, close) = braceDelta(lines[i])
        if (open > close) opened = true
        depth += open - close
        if (opened && depth <= 0) return i
    }
    return null
}

private fun isDeclarationLine(line: String): Boolean = DECLARATION_PREFIX.containsMatchIn(line.trimStart())
