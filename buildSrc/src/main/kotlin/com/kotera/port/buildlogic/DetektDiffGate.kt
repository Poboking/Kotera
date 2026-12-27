package com.kotera.port.buildlogic

import java.io.File
import org.gradle.api.GradleException
import org.gradle.api.logging.Logger

/**
 * detekt 增量闸的入口：`gradlew detekt` 扫完后由根脚本的 `doLast` 调进来。
 *
 * 为什么不用 `baseline.xml`：那份 9,604 行墓碑是把违例**位置签名**冻死（规则:文件$类$源码片段），
 * 签名一漂移旧 ID 就失配，于是各 lane 只能继续往墓碑上追加，债越滚越大且谁也说不清哪些还活着。
 * 这里换成按 `git diff` 判：只有**本次改动触碰到的行**上的违例才判红，存量一律只登记进台账。
 *
 * 两种跑法：
 * - 日常（改动面扫描）：detekt 只分析本次 diff 触碰的源文件，闸门判 diff 行上的违例，有则抛错。
 * - 审计 `-PdetektFull=true`：全仓扫描，台账给出存量全貌，判红条数只打印不拦构建（审计跑不该红）。
 */

/** 报错时最多列出的违例条数、单条消息截断长度，以及台账里的 Top N 规则数与哈希预览长度。 */
private const val FAILURE_PREVIEW = 25
private const val MESSAGE_PREVIEW = 160
private const val TOP_RULE_COUNT = 10
private const val REPORT_MESSAGE_PREVIEW = 200
private const val BASE_HASH_PREVIEW = 12

/** 闸门输入：全部是可注入的数据，便于单测与反向证明。 */
data class DiffGateInput(
    val repoRoot: File,
    val reportXml: File,
    val reportTarget: File,
    val baseRef: String,
    val declarationSpan: Boolean,
    val logger: Logger,
    val gitPath: String? = null,
    val fullScan: Boolean = false,
)

/** 一次判定的全部读数，台账与控制台都从这里取，避免两边各算一遍走样。 */
internal data class GateFacts(
    val base: String,
    val changed: ChangedLines,
    val issues: List<DetektIssue>,
    val offenders: List<DetektIssue>,
    val fullScan: Boolean,
) {
    /** 存量 = 落不进本次改动面的违例（只登记不拦人）。 */
    val legacy: Int get() = issues.size - offenders.size
}

/**
 * 跑闸：[输入] 里的报告 → 违例清单 → 与改动面求交 → 落台账 → 判红。
 *
 * @return 判红条数（日常档 0 = 绿；有违例时抛 [GradleException] 让任务失败）。
 */
fun runDetektDiffGate(input: DiffGateInput): Int {
    if (!input.reportXml.isFile) {
        throw GradleException(
            "detekt diff gate: report not found at ${input.reportXml.absolutePath} " +
                "(scan did not run or XML report was disabled)",
        )
    }
    val gitExe = resolveGitExecutable(input.gitPath, input.logger)
    val repoRoot = gitToplevel(input.repoRoot, gitExe)
    val base = resolveBase(repoRoot, gitExe, input.baseRef, input.logger)
    val issues = parseDetektXml(input.reportXml.readText(Charsets.UTF_8), repoRoot)
    val facts = if (input.fullScan) {
        fullScanFacts(base, repoRoot, issues)
    } else {
        diffFacts(input, gitExe, repoRoot, base, issues)
    }
    writeGateReport(input, facts)
    input.logger.lifecycle(consoleLine(input.baseRef, facts))
    if (!facts.fullScan && facts.offenders.isNotEmpty()) {
        throw GradleException(failureText(facts, input.reportTarget))
    }
    return facts.offenders.size
}

/** 日常档：读 diff（含未跟踪新文件）→ 需要时并入整段声明 → 与违例求交。 */
private fun diffFacts(
    input: DiffGateInput,
    gitExe: String,
    repoRoot: File,
    base: String,
    issues: List<DetektIssue>,
): GateFacts {
    val raw = git(gitExe, repoRoot, "diff", "-U0", "--no-color", "--no-ext-diff", base)
    val changed = addUntracked(gitExe, repoRoot, parseDiffUnifiedZero(raw))
    val declarations = if (input.declarationSpan) withDeclarationSpans(changed, sourceReader(repoRoot)) else changed
    return GateFacts(base, changed, issues, selectOffenders(issues, declarations), fullScan = false)
}

/** 审计档：每个有违例的文件整文件算「改动面」，于是全部违例都进台账。 */
private fun fullScanFacts(base: String, repoRoot: File, issues: List<DetektIssue>): GateFacts {
    val scanned = LinkedHashMap<String, List<IntRange>>()
    for (path in issues.map { it.path }.distinct()) {
        val lines = File(repoRoot, path).takeIf { it.isFile }?.readLines(Charsets.UTF_8)?.size ?: 0
        scanned[path] = wholeFileLines(lines)
    }
    return GateFacts(base, ChangedLines(scanned), issues, issues, fullScan = true)
}

private fun sourceReader(repoRoot: File): (String) -> List<String> = { path ->
    File(repoRoot, path).takeIf { it.isFile }?.readLines(Charsets.UTF_8).orEmpty()
}

/** 控制台结论行一律 ASCII：本机 Gradle 按平台编码（GBK）写日志，中文会成乱码。 */
private fun consoleLine(baseRef: String, facts: GateFacts): String {
    val scope = if (facts.fullScan) "full-repo audit" else "diff scan"
    return "detekt diff gate [$scope]: base $baseRef -> ${facts.base.take(BASE_HASH_PREVIEW)}; " +
        "scanned ${facts.changed.fileCount} files / ${facts.changed.lineCount} lines; " +
        "findings ${facts.issues.size} (legacy ${facts.legacy} ignored); increment red ${facts.offenders.size}"
}

private fun failureText(facts: GateFacts, target: File): String {
    val detail = facts.offenders.take(FAILURE_PREVIEW).joinToString("\n") {
        "  - ${it.path}:${it.line}  ${it.rule}  ${it.message.take(MESSAGE_PREVIEW)}"
    }
    val more = if (facts.offenders.size > FAILURE_PREVIEW) {
        "\n  ... ${facts.offenders.size - FAILURE_PREVIEW} more, see ${target.absolutePath}"
    } else {
        ""
    }
    return "detekt diff gate: ${facts.offenders.size} violation(s) on lines touched by this diff " +
        "(legacy ${facts.legacy} ignored)\n$detail$more"
}

/** 落 Markdown 台账（中文）：基线、改动面、存量分布、本次增量红名单。 */
private fun writeGateReport(input: DiffGateInput, facts: GateFacts) {
    val scope = if (facts.fullScan) "全仓存量审计" else "本次改动面"
    val counts = facts.issues.groupingBy { it.rule }.eachCount()
    val topRules = counts.entries.sortedByDescending { it.value }.take(TOP_RULE_COUNT)
    val text = buildString {
        appendLine("# detekt 增量闸台账")
        appendLine()
        appendLine("- 基线：`${input.baseRef}` → merge-base `${facts.base}`")
        appendLine("- 扫描模式：$scope")
        appendLine("- 扫描面：${facts.changed.fileCount} 文件 / ${facts.changed.lineCount} 行（含未跟踪新文件整文件）")
        appendLine("- 扫描面违例：${facts.issues.size} 条（存量 ${facts.legacy} 条只登记不拦人）")
        appendLine("- 本次增量判红：**${facts.offenders.size}** 条")
        appendLine("- 判定口径：违例报告行落在 diff 的新文件行上才拦；声明级规则报告在声明行，只改函数体不触发（已知盲区，`-PdetektDiffDeclarationSpan=true` 可收窄）")
        appendLine()
        appendLine("## 存量债务分布（Top 10 规则）")
        appendLine()
        appendLine("| 规则 | 条数 |")
        appendLine("|---|---|")
        for ((rule, count) in topRules) appendLine("| $rule | $count |")
        appendLine()
        appendLine("## 本次增量违例")
        appendLine()
        if (facts.offenders.isEmpty()) {
            appendLine("无。")
        } else {
            appendLine("| 位置 | 规则 | 说明 |")
            appendLine("|---|---|---|")
            for (issue in facts.offenders) {
                val message = issue.message.replace("|", "\\|").take(REPORT_MESSAGE_PREVIEW)
                appendLine("| ${issue.path}:${issue.line} | ${issue.rule} | $message |")
            }
        }
    }
    input.reportTarget.parentFile?.mkdirs()
    input.reportTarget.writeText(text, Charsets.UTF_8)
}
