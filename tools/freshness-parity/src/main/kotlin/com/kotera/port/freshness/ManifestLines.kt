package com.kotera.port.freshness

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * manifest 行 / 补丁链 / 容器头的字面解析助手（detekt TooManyFunctions 口径下的分文件：
 * 判定语义与文案仍在 ErbcFreshnessKernel，本文件只做「行 → 结构」与「文件 → 字节」的
 * 机械动作，全部 internal 供 kernel 同模块调用）。
 *
 * 右切口径（[splitHashLine] / [parsePatchTrace]）是判据面：驱动这两处改法必须与
 * buildSrc / erbcc 两侧同波，并由 FreshnessKernelNailTest 的文案钉子兜底。
 */

/**
 * manifest 的 `artifact` / `source` 行值类型（右切结果）。[bytes] / [sha] 为 null =
 * 行结构坏（调用方按坏行丢弃，与 buildSrc 的 mapNotNull 同形）。
 * 公开可见的原因：kernel 的 `collectSources` 是公开成员，返回类型不能收窄到 internal。
 */
class HashLine(
    val rel: String,
    val bytes: Long?,
    val sha: String?,
)

/**
 * 右切一行 `<相对路径> <字节数> <sha256>`；结构坏（缺空格 / 字节数不是数）返回 null。
 * 与 erbcc `ArtifactFreshness.entry` 逐字同口径。
 *
 * 行形路径里可能有空格（kotera 语料里 `DLC/DLC FUNCTION.ERB`、
 * `MOVEMENTS/自由行動/FREE_ACT_19 抱卵.ERB` 都是），所以必须**从右往左**切：末段是摘要、
 * 倒数第二段是字节数，其余整段是路径。旧实现 `split(' ', limit = 4)` 是从**左**切，
 * `p[1]` 只拿到路径的第一个词（`DLC/DLC`），`p[2]` 拿到 `FUNCTION.ERB` 而不是字节数
 * ⇒ 该条被当成坏行。更糟的是这种「截断后的路径」会大量重复，`declaredSet` 去重后从
 * 3971 塌成 1738，报出来的错是「清单 1738 / 磁盘 3971 → 语料改过但没重编」，
 * **把真因指向语料**，实际语料一个字都没动（2026-10-26 出 release 包时实测）。
 */
internal fun splitHashLine(rest: String): HashLine? {
    val shaSep = rest.lastIndexOf(' ')
    val sizeSep = if (shaSep > 0) rest.lastIndexOf(' ', shaSep - 1) else -1
    val rel = if (sizeSep > 0) rest.substring(0, sizeSep) else ""
    val bytes = if (sizeSep > 0) rest.substring(sizeSep + 1, shaSep).toLongOrNull() else null
    val sha = if (shaSep > 0) rest.substring(shaSep + 1) else ""
    return when {
        shaSep <= 0 || sizeSep <= 0 -> null
        bytes == null || rel.isEmpty() || sha.isEmpty() -> null
        else -> HashLine(rel, bytes, sha)
    }
}

/**
 * 解析编译期补丁的留痕行（CorpusPatches 经 compileCorpus doLast 追加）：
 * `corpus-patch <id> <相对路径> <坏版sha> <修后sha>`。路径可能含空格 → 与 source 行
 * 同一个右切法：末段=修后sha、倒数第二段=坏版sha、首段=id，其余整段是路径。
 */
internal fun parsePatchTrace(rest: String): CorpusPatchTrace? {
    val fixedSep = rest.lastIndexOf(' ')
    val badSep = if (fixedSep > 0) rest.lastIndexOf(' ', fixedSep - 1) else -1
    val idSep = rest.indexOf(' ')
    val valid = idSep > 0 && badSep > 0 && idSep < badSep
    return if (valid) {
        CorpusPatchTrace(
            id = rest.substring(0, idSep),
            rel = rest.substring(idSep + 1, badSep),
            badSha = rest.substring(badSep + 1, fixedSep),
            fixedSha = rest.substring(fixedSep + 1),
        )
    } else {
        null
    }
}

/** 清单里的全部补丁留痕行。 */
internal fun corpusPatchesOf(lines: List<String>): List<CorpusPatchTrace> =
    lines.filter { it.startsWith("corpus-patch ") }
        .mapNotNull { line -> parsePatchTrace(line.removePrefix("corpus-patch ")) }

/**
 * 同一 target 多笔补丁串成链（CB-006 → CB-008 就是同一份 ERB 上先后两笔）：
 * 磁盘=链头 bad、清单=链尾 fixed，中间按「本环 bad == 上一环 fixed」逐环相接。
 * 单笔时退化成原来的单跳判据；断链、双头、终点对不上都落回大小与 sha 判红。
 * 每环只取未用过的留痕，traces 有限 ⇒ 即使留痕成环也不会死循环。
 * 返回（链，链尾游标 sha）。
 */
internal fun walkPatchChain(
    traces: List<CorpusPatchTrace>,
    startSha: String,
): Pair<List<CorpusPatchTrace>, String> {
    var cursor = startSha
    val chain = ArrayList<CorpusPatchTrace>()
    while (true) {
        val next = traces.firstOrNull { t ->
            chain.none { it === t } && t.badSha.equals(cursor, ignoreCase = true)
        } ?: break
        chain.add(next)
        cursor = next.fixedSha
    }
    return chain to cursor
}

/**
 * 读容器 6 字节头：读不出（截断/IO）记 [FreshCode.CONTAINER_INVALID] 并返回 null。
 * 只捕 [IOException]（EOFException 是其子类）；其他形态异常按 buildSrc 同形上抛 ——
 * 这是 TASKBOOK §0 在册的已知缺口（见交付 TODO(verify)）。
 */
internal fun readHead(program: File, issues: MutableList<FreshIssue>): ByteArray? {
    val head = ByteArray(ERBC_HEADER_BYTES)
    return try {
        RandomAccessFile(program, "r").use { it.readFully(head) }
        head
    } catch (e: IOException) {
        issues += FreshIssue(
            FreshCode.CONTAINER_INVALID,
            "program.erbc 读不出 $ERBC_HEADER_BYTES 字节头（${e::class.simpleName}: ${e.message}）：$program",
        )
        null
    }
}

/**
 * 读清单行。[erbcDir] 下没有 `manifest.txt` 时返回 null（调用方报
 * [FreshCode.MANIFEST_MISSING]）；文件在而读失败时把 IOException 原样抛出
 * （与 buildSrc 同形：读不了清单不是五重验能归类的形态，让调用方拿到真实 IO 异常）。
 */
fun readManifestLines(erbcDir: File): List<String>? {
    val manifest = File(erbcDir, "manifest.txt")
    return if (manifest.isFile) manifest.readLines() else null
}

/**
 * 语料文件集实现：`.erb`/`.erh`（大小写不敏感）、排除 `GOLDEN_` 前缀
 * （golden 采集文件不进对账），相对路径 `\`→`/` 后排序。
 */
internal fun corpusSourcesOf(corpus: File): List<String> =
    corpus.walkTopDown()
        .filter { it.isFile }
        .filter { it.name.endsWith(".erb", ignoreCase = true) || it.name.endsWith(".erh", ignoreCase = true) }
        .filter { !it.name.startsWith("GOLDEN_", ignoreCase = true) }
        .map { it.toRelativeString(corpus).replace('\\', '/') }
        .sorted()
        .toList()

/** 往 [issues] 追加一条结论并返回 null（表达式形的拒绝助手；[T] 由调用处返回类型推断）。 */
internal fun <T> rejectInto(issues: MutableList<FreshIssue>, code: FreshCode, detail: String): T? {
    issues += FreshIssue(code, detail)
    return null
}

/** 版本串/容器 magic 可能带控制字符；报错文案里把不可见字符转义，免得日志里看不见差异。 */
internal fun String.escape(): String = buildString {
    for (c in this@escape) {
        if (c.code in ESCAPE_ASCII_MIN..ESCAPE_ASCII_MAX) append(c) else append("\\u%04x".format(c.code))
    }
}

/** 容器头总字节数（magic 4 + u16 版本）。 */
internal const val ERBC_HEADER_BYTES = 6

/** [escape] 的可打印 ASCII 下界。 */
private const val ESCAPE_ASCII_MIN = 32

/** [escape] 的可打印 ASCII 上界。 */
private const val ESCAPE_ASCII_MAX = 126
