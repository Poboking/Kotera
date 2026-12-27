package com.kotera.port.buildlogic

import java.io.File
import org.gradle.api.logging.Logger

/**
 * 改动面落成文件清单：未跟踪的新源文件整文件算改动，供闸门判定与 detekt 扫描面共用。
 *
 * 「扫描面 = 改动面」这一条是本闸能日常跑的前提：全仓一遍在本机要 5–6 分钟，且去掉 baseline
 * 后 9,600 条存量违例会整屏刷到控制台（detekt 把每条 finding 打到标准输出，插件不提供 quiet）。
 * 只扫改动文件既快（秒级）又不刷屏，判据仍是「只对 diff 报红」；要全仓存量读数时显式
 * `-PdetektFull=true`（那是审计跑）。
 */

/** 未跟踪的新 Kotlin/Java 源文件整文件算改动：lane 还没 commit 时新增的文件必须进判定。 */
internal fun addUntracked(gitExe: String, repoRoot: File, base: ChangedLines): ChangedLines {
    val listing = git(gitExe, repoRoot, "ls-files", "--others", "--exclude-standard")
    val extra = LinkedHashMap<String, List<IntRange>>()
    for (raw in listing.lineSequence()) {
        val path = raw.trim().removeSurrounding("\"")
        if (!isScanTarget(path)) continue
        val file = File(repoRoot, path)
        val ranges = if (file.isFile) wholeFileLines(file.readLines(Charsets.UTF_8).size) else emptyList()
        if (ranges.isNotEmpty()) extra[path] = ranges
    }
    return base.merge(extra)
}

/**
 * 本次 diff 触碰到的源文件清单（含未跟踪新文件），交给 detekt 当扫描面。
 *
 * 刻意排除 `.kts`：detekt 扫描面历来只覆盖各模块的 `src` 源集，把 `build.gradle.kts`
 * 拉进分析只会引入与源码规则无关的噪声。
 */
fun collectChangedSourceFiles(repoRoot: File, baseRef: String, gitPath: String?, logger: Logger): List<File> {
    val gitExe = resolveGitExecutable(gitPath, logger)
    val root = gitToplevel(repoRoot, gitExe)
    val base = resolveBase(root, gitExe, baseRef, logger)
    val tracked = git(gitExe, root, "diff", "--name-only", "--no-color", "--no-ext-diff", base)
    val untracked = git(gitExe, root, "ls-files", "--others", "--exclude-standard")
    val paths = LinkedHashSet<String>()
    for (line in (tracked + "\n" + untracked).lineSequence()) {
        val path = line.trim().removeSurrounding("\"")
        if (isScanTarget(path)) paths += path
    }
    return paths.mapNotNull { File(root, it).takeIf(File::isFile) }.sortedBy { it.path }
}

/** 只认 Kotlin/Java 源文件（`.kts` 构建脚本不在 detekt 扫描面里）。 */
private fun isScanTarget(path: String): Boolean = path.endsWith(".kt") || path.endsWith(".java")
