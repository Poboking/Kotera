package com.kotera.port.vmdbg

import com.kotera.port.core.Version
import com.kotera.port.erbcc.compile.ErbcCompilerDigest
import com.kotera.port.freshness.FreshExpectation
import com.kotera.port.freshness.judge
import com.kotera.port.freshness.patchAssetsDigest
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/**
 * 产物新鲜度闸（CONTRACT-DBG-TOOLING §4 / CONTRACT-ERBCGATE1 §3「改为调用同一判据」）。
 *
 * **判据单源 = freshness-parity 的 `judge`**（与 buildSrc `verifyErbcFreshness`、erbcc
 * `ArtifactFreshness` 同一份五重验：清单格式、版本、build-mode、编译器指纹、补丁资产指纹、
 * 容器头、产物自证、语料文件集与逐文件摘要）。本闸只负责算「调用方侧指纹」并把结论翻译成
 * [CliError]：
 * - 编译器指纹 = [productionCompilerDigest]（与 Rust `production_compiler_digest`、
 *   `erbc_freshness_probe.py`、`buildSrc` 生产指纹同口径：Kotlin 三棵树 + Rust
 *   `tools/erbcc-rs/src/**/*.rs` 与三件构建输入）；
 * - 补丁资产指纹 = freshness-parity `patchAssetsDigest`（buildSrc 的同名函数已委托它，
 *   两条消费面共用一份实现）；
 * - 期望版本 = 编译进本二进制的 [Version.VERSION]（vmdbg 每次由当前树构建；若二进制陈旧
 *   而源码树已前进，会先以 VERSION_STALE 红 —— 属于「该重装 vmdbg」的预期告警）。
 *
 * ## 跳过口子纪律（CONTRACT-ERBCGATE1 §3：「跳过口子留 WARN 痕、不得静默判绿」）
 *
 * - 能定位到源码树 → 必跑五重验；任何不符直接 [CliError]（err 流、退出码 1），文案带
 *   重编命令与豁免开关；
 * - 定位不到源码树（产物目录/工作目录/class 位置向上都没有 MARKER，且未给
 *   `--source-root`）→ 判读工具不硬拒，但**stderr 打 WARN**（判据未执行的知情留痕；
 *   要强判请显式 `--source-root`）；
 * - `--no-digest-check` → **知情跳过**：stderr 打 WARN（产物可能陈旧、结论可能作废），
 *   照旧执行后续装载。读数留痕的通道就是这条 stderr 行 —— 静默判绿是明确禁止的形态。
 *
 * ## 成本与输出通道
 *
 * 五重验含语料文件集与逐文件 sha（官方全量语料 ~4300 文件是分钟级成本）；判读只需指纹面时
 * 显式 `--no-digest-check`（WARN 留痕）。全过程**不打 stdout**：多个子命令的 stdout 是行
 * 协议（status=/message=...），混入一行就会破坏下游解析（VmdbgCliTest 实测踩过）；WARN 走
 * stderr，错误走 CliError（err 因果链）。
 */
internal object ArtifactFreshnessGate {

    /** 重编命令（错误信息指路用；与 buildSrc / erbcc 闸同一句口径）。 */
    private const val RECOMPILE_HINT = "./gradlew :tools:erbcc:compileCorpus"

    /** 知情跳过开关（沿用既有 CLI 用法与文案）。 */
    private const val SKIP_FLAG = "--no-digest-check"

    /** WARN 前缀（stderr 通道；stdout 行协议不受影响）。 */
    private const val WARN_PREFIX = "WARN: 产物新鲜度闸"

    data class CompilerDigest(val digest: String, val fileCount: Int)

    /**
     * 生产编译器指纹：与 Rust `production_compiler_digest` 和 `erbc_freshness_probe.py`
     * 逐字节同口径。Kotlin 三棵树递归 `.kt`，Rust 前端 `tools/erbcc-rs/src` 递归 `.rs`，
     * 再加 `Cargo.toml` / `Cargo.lock` / `rust-toolchain.toml` 三件构建输入；所有相对路径
     * 统一 `/` 后全局字典序，逐文件喂 `u32be(路径长度) ‖ 路径 ‖ u32be(内容长度) ‖ 内容`。
     */
    fun productionCompilerDigest(repoRoot: Path): CompilerDigest {
        val root = repoRoot.toAbsolutePath().normalize()
        val pairs = ArrayList<Pair<String, Path>>()
        for (relRoot in ErbcCompilerDigest.SOURCE_ROOTS_REL) {
            val base = root.resolve(relRoot)
            check(Files.isDirectory(base)) {
                "编译器源码树不存在：$base（compiler-digest 没有判据；repoRoot=$root）"
            }
            Files.walk(base).use { stream ->
                stream.iterator().asSequence()
                    .filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".kt") }
                    .forEach { p ->
                        pairs.add(root.relativize(p).toString().replace('\\', '/') to p)
                    }
            }
        }
        val rustSrc = root.resolve("tools/erbcc-rs/src")
        check(Files.isDirectory(rustSrc)) {
            "Rust 编译器源码树不存在：$rustSrc（生产 compiler-digest 没有判据）"
        }
        var rustCount = 0
        Files.walk(rustSrc).use { stream ->
            stream.iterator().asSequence()
                .filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".rs") }
                .forEach { p ->
                    pairs.add(root.relativize(p).toString().replace('\\', '/') to p)
                    rustCount++
                }
        }
        check(rustCount > 0) {
            "Rust 编译器源码树里没有 .rs 文件：$rustSrc（生产 compiler-digest 没有判据）"
        }
        for (rel in RUST_BUILD_INPUTS) {
            val p = root.resolve(rel)
            check(Files.isRegularFile(p)) {
                "Rust 编译器构建输入缺失：$p（生产 compiler-digest 没有判据）"
            }
            pairs.add(rel to p)
        }
        check(pairs.isNotEmpty()) { "编译器源码树里没有文件：$root（compiler-digest 没有判据）" }
        pairs.sortBy { it.first }
        val sha = MessageDigest.getInstance("SHA-256")
        for ((rel, path) in pairs) {
            val relBytes = rel.toByteArray(Charsets.UTF_8)
            val bytes = Files.readAllBytes(path)
            sha.update(ByteBuffer.allocate(4).putInt(relBytes.size).array())
            sha.update(relBytes)
            sha.update(ByteBuffer.allocate(4).putInt(bytes.size).array())
            sha.update(bytes)
        }
        val hex = sha.digest().joinToString("") { "%02x".format(it) }
        return CompilerDigest(hex, pairs.size)
    }

    fun check(erbcDir: Path, a: Args) {
        val repoRoot = repoRootOrWarn(erbcDir, a) ?: return
        val current = try {
            productionCompilerDigest(repoRoot)
        } catch (e: Exception) {
            throw CliError("compiler-digest 无法重算（${e.message}）→ 不能证明产物出自当前编译器：$RECOMPILE_HINT", e)
        }
        val expectation = FreshExpectation(Version.VERSION, current.digest, current.fileCount)
        val first = judge(erbcDir.toFile(), null, expectation, patchAssetsDigest(repoRoot.toFile())).first
            ?: return
        throw CliError("${first.detail} → $RECOMPILE_HINT（重编后再跑；对拍旧产物请显式 $SKIP_FLAG）")
    }

    /**
     * 定位源码树；跳过开关 / 定位不到两种「知情跳过」都以 WARN 留痕并返回 null
     * （读数可追，静默判绿是禁止形态）。
     */
    private fun repoRootOrWarn(erbcDir: Path, a: Args): Path? {
        if (a.flag(SKIP_FLAG)) {
            warn("$SKIP_FLAG 显式跳过五重验（知情跳过）：产物可能陈旧于当前编译器/语料，结论可能作废")
            return null
        }
        val located = a.value("--source-root")?.let { Path.of(it).toAbsolutePath().normalize() }
            ?: ErbcCompilerDigest.locateRepoRoot(erbcDir)
        if (located == null) {
            warn(
                "找不到编译器源码树（从 $erbcDir / 工作目录 / 本类 class 位置往上都没有 " +
                    ErbcCompilerDigest.MARKER_REL + "）→ 五重验未执行（判读工具不硬拒；强判请 --source-root）",
            )
        }
        return located
    }

    /** WARN 留痕（stderr；不污染 stdout 行协议）。 */
    private fun warn(message: String) {
        System.err.println("$WARN_PREFIX: $message")
    }

    private val RUST_BUILD_INPUTS = listOf(
        "tools/erbcc-rs/Cargo.toml",
        "tools/erbcc-rs/Cargo.lock",
        "tools/erbcc-rs/rust-toolchain.toml",
    )
}
