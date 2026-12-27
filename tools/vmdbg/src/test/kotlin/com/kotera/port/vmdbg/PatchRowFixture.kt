package com.kotera.port.vmdbg

import com.kotera.port.erbcc.compile.ErbcCompilerDigest
import com.kotera.port.freshness.patchAssetsDigest
import java.nio.file.Files
import java.nio.file.Path

/**
 * 测试装置的「补丁资产指纹行」追记助手（CONTRACT-ERBCGATE1 §3）。
 *
 * vmdbg 的新鲜度闸已换单源五重验（`ErbcFreshnessKernel.judge`，含补丁资产判据）；真实
 * 产线的 `corpus-patches-digest` 行由 `compileCorpus` 任务的 doLast 追记，
 * [com.kotera.port.erbcc.compile.ErbcArtifacts.write] 本身不写。合成装置（MiniCorpus /
 * ExploreTestCorpus / 各 Cmd* 私有夹具）若不一并追记，产物就会以「旧补丁资产产物」
 * （PATCHES_STALE）被判红 —— 与真实产物同形是装置的义务。
 *
 * 追记值 = 内核 `patchAssetsDigest` 对**当前仓库**（由产物目录上溯定位）的现算，
 * 与闸门在装配期的现算逐字节一致；仓库无 `devtools/corpus-patches` 时判据不适用（跳过）。
 */
internal fun appendPatchAssetsRow(outDir: Path) {
    val repo = ErbcCompilerDigest.locateRepoRoot(outDir) ?: return
    stampProductionCompilerDigest(outDir, repo)
    val digest = patchAssetsDigest(repo.toFile()) ?: return
    val manifest = outDir.resolve("erbc.v1").resolve("manifest.txt")
    Files.writeString(
        manifest,
        Files.readString(manifest, Charsets.UTF_8) + "corpus-patches-digest ${digest.first}\n",
        Charsets.UTF_8,
    )
}

/**
 * 合成装置模拟生产产物：Kotlin `ErbcArtifacts.write` 写的是旧口径（仅 Kotlin 源树）
 * 指纹，而生产新鲜度闸与 Rust `rustcompile` 按「Kotlin 源树 + Rust 前端 + 构建输入」
 * 的生产口径判。测试产物改写成生产指纹，避免把旧 Kotlin 编译链产物当生产产物。
 */
private fun stampProductionCompilerDigest(outDir: Path, repo: Path) {
    val production = ArtifactFreshnessGate.productionCompilerDigest(repo)
    val manifest = outDir.resolve("erbc.v1").resolve("manifest.txt")
    val stamped = Files.readAllLines(manifest, Charsets.UTF_8).map { line ->
        when {
            line.startsWith("compiler-digest ") -> "compiler-digest ${production.digest}"
            line.startsWith("compiler-sources ") -> "compiler-sources ${production.fileCount}"
            else -> line
        }
    }
    Files.write(manifest, stamped, Charsets.UTF_8)
}
