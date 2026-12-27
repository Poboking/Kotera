package com.kotera.port.buildlogic

import java.io.File
import org.gradle.api.GradleException
import org.gradle.api.logging.Logger

/**
 * git 进程面：找可执行文件、跑命令、算仓库根与 diff 基线。
 *
 * 找 git 为什么要一条解析链：本机（开发机 B）没装 Git for Windows，`git` 只以
 * DSH 会话内的 niubash 垫片存在（`%USERPROFILE%/.dsh/dsh-ops/shells/niubash-prepared/<hash>/winuxcmd/usr/bin/git.exe`），
 * Gradle daemon 的 PATH 解析不到它 ⇒ `ProcessBuilder("git")` 直接抛 IOException，闸门静默失效。
 * 顺序是「显式指定（-PdetektGit / GIT_EXECUTABLE）→ PATH → 常见安装位置 → 本机会话垫片」，
 * 全都不可用就硬报错点名，绝不静默放绿。
 */

internal const val GIT_VERSION_MARK = "git version"

/** 本机沙箱拒绝子进程时返回的退出码（kotlin daemon 起不来时报的也是它）。 */
private const val SANDBOX_DENIED_EXIT = 268435466

private const val SHIM_MARK = "niubash-prepared"

internal fun resolveGitExecutable(explicit: String?, logger: Logger): String {
    val tried = mutableListOf<String>()
    val found = gitCandidates(explicit).firstNotNullOfOrNull { probeGit(it, tried) }
        ?: throw GradleException(gitMissingMessage(tried))
    if (found.contains(SHIM_MARK)) {
        logger.warn("detekt diff gate: no system git, using DSH session shim $found")
    }
    return found
}

/** 试跑 `git --version`：能用返回该候选，不能用把原因记进 [tried] 并返回 null。 */
private fun probeGit(candidate: String, tried: MutableList<String>): String? {
    val attempt = runCatching {
        val process = ProcessBuilder(candidate, "--version").redirectErrorStream(true).start()
        val out = process.inputStream.bufferedReader(Charsets.UTF_8).readText()
        val code = process.waitFor()
        if (code == 0 && out.contains(GIT_VERSION_MARK)) null else "exit $code: ${firstLine(out)}"
    }
    val failure = attempt.getOrElse { "${it.javaClass.simpleName}: ${it.message}" }
    return failure?.let {
        tried += "$candidate -> $it"
        null
    } ?: candidate
}

private fun firstLine(text: String): String = text.trim().lineSequence().firstOrNull().orEmpty()

private fun gitMissingMessage(tried: List<String>): String {
    val denied = tried.any { it.contains("-> exit $SANDBOX_DENIED_EXIT") }
    val hint = if (denied) {
        "hint: git exists but spawning it was denied (exit $SANDBOX_DENIED_EXIT = 沙箱拦子进程). " +
            "Rerun with --no-daemon so git is spawned by the client JVM; " +
            "stale daemons started outside the current shell cannot spawn git."
    } else {
        "hint: pass -PdetektGit=<path-to-git.exe> or set GIT_EXECUTABLE"
    }
    return "detekt diff gate: cannot find a usable git executable.\n" +
        "tried: ${tried.joinToString("; ")}\n$hint"
}

/** 候选按优先级排好并去重（大小写不敏感，Windows 路径大小写不敏感）。 */
private fun gitCandidates(explicit: String?): List<String> {
    val raw = buildList {
        explicit?.let { add(it) }
        System.getenv("GIT_EXECUTABLE")?.let { add(it) }
        add("git")
        addAll(GIT_INSTALL_PATHS)
        addAll(shimGitCandidates())
    }
    val seen = LinkedHashSet<String>()
    return raw.map { it.trim().removeSurrounding("\"") }.filter { it.isNotEmpty() && seen.add(it.lowercase()) }
}

/**
 * 常见 Git for Windows 安装位置 + 本仓自带的便携 git。
 *
 * 2026-11-28：本机 开发机 B 没有装 Git for Windows，会话里只有 DSH 垫片里的 git
 * （路径带会话 hash，换会话就变）。已落一份 MinGit 到 `/nonexistent/work-root/git`（纯 ASCII、免安装、
 * 不写注册表），因此它排在最前，垫片只作兜底。
 */
private val GIT_INSTALL_PATHS: List<String> = listOfNotNull(
    "/nonexistent/work-root\\git\\cmd\\git.exe",
    "C:\\Program Files\\Git\\cmd\\git.exe",
    "C:\\Program Files (x86)\\Git\\cmd\\git.exe",
    "C:\\ProgramData\\chocolatey\\bin\\git.exe",
    "C:\\Git\\cmd\\git.exe",
    "C:\\Program Files\\TortoiseGit\\bin\\git.exe",
    System.getenv("LOCALAPPDATA")?.let { "$it\\Programs\\Git\\cmd\\git.exe" },
)

/** DSH 会话垫片里的 git，按会话目录修改时间从新到旧。 */
private fun shimGitCandidates(): List<String> {
    val home = System.getenv("USERPROFILE") ?: System.getenv("HOME") ?: return emptyList()
    val sessions = File(home, ".dsh/dsh-ops/shells/niubash-prepared").listFiles()?.filter { it.isDirectory }
    return sessions.orEmpty()
        .map { File(it, "winuxcmd/usr/bin/git.exe") }
        .filter { it.isFile }
        .sortedByDescending { it.lastModified() }
        .map { it.absolutePath }
}

internal fun git(gitExe: String, root: File, vararg args: String): String {
    val command = listOf(gitExe, "-c", "core.quotepath=false") + args
    val process = runCatching { ProcessBuilder(command).directory(root).redirectErrorStream(false).start() }
        .getOrElse { throw GradleException("detekt diff gate: cannot start git ($gitExe): ${it.message}") }
    // Windows 匿名管道缓冲区仅 4 KB：若 git 同时写大段 stderr（如 CRLF/rename 提示）与 stdout，
    // 先读 stdout 再读 stderr 会双向死锁；并发抽干 stderr 后再 waitFor 可彻底避免阻塞。
    val stderrBuf = StringBuilder()
    val stderrThread = Thread({
        runCatching { stderrBuf.append(process.errorStream.bufferedReader(Charsets.UTF_8).readText()) }
    }, "detekt-git-stderr").apply {
        isDaemon = true
        start()
    }
    val stdout = process.inputStream.bufferedReader(Charsets.UTF_8).readText()
    stderrThread.join()
    val code = process.waitFor()
    if (code != 0) {
        val err = stderrBuf.toString().trim()
        throw GradleException("detekt diff gate: git ${args.joinToString(" ")} exited $code\n$err")
    }
    return stdout
}

/** git 仓库根（detekt 报的是绝对路径、git 的路径相对仓库根，两边要按同一个根对齐）。 */
internal fun gitToplevel(dir: File, gitExe: String): File {
    val top = runCatching { git(gitExe, dir, "rev-parse", "--show-toplevel").trim() }.getOrDefault("")
    return if (top.isEmpty()) dir else File(top)
}

/** 解析 diff 基线：[baseRef] 与 HEAD 的 merge-base；解析不到就依次退 origin/main、main、HEAD 并告警。 */
internal fun resolveBase(repoRoot: File, gitExe: String, baseRef: String, logger: Logger): String {
    val candidates = listOf(baseRef, "origin/main", "main", "HEAD").distinct()
    val failures = mutableListOf<String>()
    for (candidate in candidates) {
        val probe = runCatching { git(gitExe, repoRoot, "rev-parse", "--verify", "$candidate^{commit}").trim() }
        val resolved = probe.getOrNull().orEmpty()
        if (resolved.isEmpty()) {
            failures += "$candidate: " + firstLine(probe.exceptionOrNull()?.message.orEmpty())
            continue
        }
        val mergeBase = runCatching { git(gitExe, repoRoot, "merge-base", "HEAD", resolved).trim() }.getOrDefault("")
        if (candidate != baseRef) {
            logger.warn("detekt diff gate: base '$baseRef' not found, falling back to '$candidate'")
        }
        return mergeBase.ifEmpty { resolved }
    }
    throw GradleException(
        "detekt diff gate: cannot resolve diff base (tried ${candidates.joinToString(", ")}).\n" +
            failures.joinToString("\n") + "\n" +
            "hint: pass -PdetektDiffBase=<ref>, or run inside a git worktree",
    )
}
