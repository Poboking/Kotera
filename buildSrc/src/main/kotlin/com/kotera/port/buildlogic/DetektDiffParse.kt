package com.kotera.port.buildlogic

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.gradle.api.GradleException
import org.w3c.dom.Document
import org.w3c.dom.Element

/**
 * 两个读入面：`git diff -U0` 文本 → 改动行索引；detekt XML → 违例清单。
 *
 * 两处解析都按「宁可炸也不静默绿」写：diff 读不懂只是少判几行（保守，见闸门口径），
 * XML 读不懂则直接抛，因为报告坏了等于闸门失明。
 */

/**
 * 解析 `git diff -U0` 输出，取「新文件行号」区间。
 *
 * 只看 `+++ b/<path>` 与 `@@ -a,b +c,d @@`：`d == 0` 是纯删除 hunk（新文件侧没有行）、
 * `+++ /dev/null` 是删文件，都跳过。路径按 `core.quotepath=false` 口径读，
 * 万一仍带引号就剥掉首尾引号。
 */
internal fun parseDiffUnifiedZero(raw: String): ChangedLines {
    val out = LinkedHashMap<String, MutableList<IntRange>>()
    var current: String? = null
    for (line in raw.lineSequence()) {
        when {
            line.startsWith("+++ ") -> current = diffTargetPath(line)
            line.startsWith("@@ ") -> {
                val file = current
                val range = diffHunkRange(line)
                if (file != null && range != null) out.getOrPut(file) { mutableListOf() } += range
            }
        }
    }
    return ChangedLines(out.mapValues { it.value.toList() })
}

/** `+++ b/path/to/File.kt` → `path/to/File.kt`；`+++ /dev/null`（删文件）→ null。 */
private fun diffTargetPath(line: String): String? {
    val target = line.removePrefix("+++ ").trim()
    return if (target == "/dev/null") null else target.removePrefix("b/").removeSurrounding("\"")
}

/** `@@ -a,b +c,d @@` 的 `+c,d` → 新文件侧区间；`d == 0`（纯删除）或读不懂 → null。 */
private fun diffHunkRange(line: String): IntRange? {
    val plus = line.substringAfter('+', "").substringBefore(" @@").trim()
    val start = plus.substringBefore(',').toIntOrNull()
    val count = plus.substringAfter(',', "1").toIntOrNull()
    return if (start == null || count == null || count <= 0) null else start..(start + count - 1)
}

/**
 * 解析 detekt XML 报告。[repoRoot] 用来把绝对路径换成仓库相对路径（正斜杠、前缀大小写不敏感）。
 * 非法 XML 一律抛 [GradleException]：闸门宁可炸，也不许静默绿。
 */
internal fun parseDetektXml(raw: String, repoRoot: File): List<DetektIssue> {
    val root = repoRoot.absolutePath.replace('\\', '/').trimEnd('/')
    val files = parseXmlDocument(raw).getElementsByTagName("file")
    return (0 until files.length)
        .mapNotNull { files.item(it) as? Element }
        .flatMap { issuesOfFile(it, root) }
}

private fun parseXmlDocument(raw: String): Document {
    val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = false }
    val parsed = runCatching { factory.newDocumentBuilder().parse(raw.byteInputStream(Charsets.UTF_8)) }
    return parsed.getOrElse { throw xmlFailure(it) }
}

private fun xmlFailure(cause: Throwable): GradleException =
    GradleException("detekt diff gate: report is not valid XML (${cause.message})", cause)

/** detekt XML 里一个 `<file>` 节点下的全部 `<error>`。 */
private fun issuesOfFile(file: Element, repoRoot: String): List<DetektIssue> {
    val path = relativePath(file.getAttribute("name").replace('\\', '/'), repoRoot)
    val errors = file.getElementsByTagName("error")
    return (0 until errors.length).mapNotNull { errors.item(it) as? Element }.mapNotNull { issueOf(it, path) }
}

private fun issueOf(error: Element, path: String): DetektIssue? {
    val line = error.getAttribute("line").toIntOrNull() ?: return null
    return DetektIssue(
        rule = error.getAttribute("source").substringAfterLast('.'),
        path = path,
        line = line,
        message = error.getAttribute("message"),
    )
}

/** 绝对路径按仓库根前缀（大小写不敏感）相对化，其余原样保留。 */
private fun relativePath(absolute: String, repoRoot: String): String =
    if (absolute.startsWith(repoRoot, ignoreCase = true)) {
        absolute.substring(repoRoot.length).trimStart('/')
    } else {
        absolute
    }
