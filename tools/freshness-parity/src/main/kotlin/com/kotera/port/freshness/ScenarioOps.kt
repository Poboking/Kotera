package com.kotera.port.freshness

import java.io.File

/**
 * `scenarios.tsv` 的 op 语义（TASKBOOK-ERBCGATE3 §3 的装置面；op 名即基线表的数据面，
 * 新增 op 必须两侧同波加）。
 *
 * 按作用面分四类：[manifestOps]（清单字段行）/ [corpusOps]（语料文件 + 补丁三件套）/
 * [repoOps]（版本单源、额外 .kt、补丁资产目录）/ [containerOps]（容器字节与删除）。
 * 入口 [applyScenarioOp] 只做前缀路由 —— 拆文件的原因：ScenarioFixtures.build 的
 * CyclomaticComplexMethod 与 ops 的 ThrowsCount 都压在阈值内（detekt 消法定稿）。
 *
 * 错误一律走 [error] / [require]（Kotlin 契约函数，detekt UseCheckOrError 口径）。
 */

/** op 入口：按前缀路由到四类作用面。 */
internal fun applyScenarioOp(op: String, parts: ScenarioParts) {
    when {
        op.startsWith("remove:") || op.startsWith("set:") -> manifestOps(op, parts.manifest)
        op.startsWith("corpus-") || op.startsWith("patch-") -> corpusOps(op, parts)
        op.startsWith("version-bump:") || op.startsWith("repo-kt:") || op.startsWith("patches-assets") ->
            repoOps(op, parts.repo)
        op.startsWith("fake-container") || op.startsWith("short-head") ||
            op.startsWith("artifact-") || op.startsWith("delete:") ->
            containerOps(op, parts)
        else -> error("未知 op：$op")
    }
}

/** manifest 行面 ops：`remove:<key>` / `set:<key>=<value>`。 */
private fun manifestOps(op: String, manifest: File) {
    when {
        op.startsWith("remove:") -> rewriteField(manifest, op.removePrefix("remove:"), null)
        else -> {
            val body = op.removePrefix("set:")
            val eq = body.indexOf('=')
            require(eq > 0) { "set op 缺 `=`：$op" }
            rewriteField(manifest, body.substring(0, eq), body.substring(eq + 1))
        }
    }
}

/** 语料面 ops：加 / 删 / 等长改 / 加长，以及补丁留痕三件套。 */
private fun corpusOps(op: String, parts: ScenarioParts) {
    val corpus = parts.corpus
    when {
        op.startsWith("corpus-extra:") -> {
            val rel = op.removePrefix("corpus-extra:")
            File(corpus, rel).apply { parentFile.mkdirs() }.writeText("corpus extra $rel\n")
        }
        op.startsWith("corpus-remove:") -> {
            val rel = op.removePrefix("corpus-remove:")
            check(File(corpus, rel).delete()) { "corpus-remove 落空：$rel" }
        }
        op.startsWith("corpus-edit:") -> {
            val f = File(corpus, op.removePrefix("corpus-edit:"))
            f.writeText(f.readText().dropLast(1) + "X")
        }
        op.startsWith("corpus-grow:") -> {
            val f = File(corpus, op.removePrefix("corpus-grow:"))
            f.writeText(f.readText() + "更长的尾巴\n")
        }
        op.startsWith("patch-single:") ->
            applyPatch(op.removePrefix("patch-single:"), parts, links = 1)
        else -> applyPatch(op.removePrefix("patch-chain:"), parts, links = 2)
    }
}

/** repo 面 ops：改版本单源 / 加 .kt / 落补丁资产目录。 */
private fun repoOps(op: String, repo: File) {
    when {
        op.startsWith("version-bump:") -> {
            File(repo, "core-vm/src/commonMain/kotlin/com/kotera/port/core/Version.kt")
                .writeText(versionSourceOf(op.removePrefix("version-bump:")))
        }
        op.startsWith("repo-kt:") -> {
            val name = op.removePrefix("repo-kt:")
            File(repo, "core-vm/src/commonMain/kotlin/com/kotera/port/core/$name.kt").apply {
                parentFile.mkdirs()
            }.writeText("package com.kotera.port.core\n\nobject $name\n")
        }
        else -> {
            File(repo, "devtools/corpus-patches/index.yaml").apply { parentFile.mkdirs() }
                .writeText(PATCHES_INDEX_TEXT)
            File(repo, "devtools/corpus-patches/CB-001.patch").writeText(PATCH_BODY_TEXT)
        }
    }
}

/** 容器面 ops：换/截容器并按需同步 artifact 行；`delete:` 删 erbc.v1 内的文件。 */
private fun containerOps(op: String, parts: ScenarioParts) {
    val program = File(parts.erbc, ERBC_PROGRAM_FILE_NAME)
    when {
        op.startsWith("delete:") -> {
            val target = when (op.removePrefix("delete:")) {
                "manifest" -> parts.manifest
                else -> program
            }
            check(target.delete()) { "delete 落空：$target" }
        }
        op.startsWith("fake-container") -> {
            // 合成 41B 假容器：bad magic + 合法 u16 版本 + 35B 载荷，artifact 行同步
            // （sha/字节数与假容器一致）⇒ 两侧的 size/sha 前置判全绿，直接暴露容器层。
            val fake = FAKE_MAGIC.toByteArray(Charsets.US_ASCII) +
                byteArrayOf(FAKE_VERSION_LSB.toByte(), FAKE_VERSION_MSB.toByte()) +
                ByteArray(FAKE_PAYLOAD_BYTES) { it.toByte() }
            program.writeBytes(fake)
            rewriteArtifactRow(parts.manifest, program)
        }
        op.startsWith("short-head") -> {
            program.writeBytes(ByteArray(SHORT_HEAD_BYTES) { it.toByte() })
            rewriteArtifactRow(parts.manifest, program)
        }
        op.startsWith("artifact-sha") -> {
            // 同长不同内容的载荷重写；artifact 行**不**同步 ⇒ sha 判红。
            val bytes = program.readBytes()
            for (i in PAYLOAD_FROM until bytes.size) bytes[i] = (bytes[i].toInt() xor PAYLOAD_XOR).toByte()
            program.writeBytes(bytes)
        }
        else -> {
            // artifact-size：磁盘不动，清单的字节数字段改成 999 ⇒ size 判红（buildSrc 同款手法）。
            val sha = sha256Of(program)
            rewriteField(
                parts.manifest,
                "artifact",
                "erbc.v1/${ERBC_PROGRAM_FILE_NAME} $ARTIFACT_SIZE_LIE $sha",
            )
        }
    }
}

/**
 * 补丁留痕三件套（links=1 单笔 / 2 链式）：语料落病灶版、manifest 的 source 行登记
 * 链尾修后版、末尾追加 `corpus-patch` 留痕行。
 */
private fun applyPatch(spec: String, parts: ScenarioParts, links: Int) {
    val chunks = spec.split(':')
    val rel = chunks.last()
    val ids = chunks.dropLast(1)
    require(ids.size == links) { "patch op 的 id 数与 links 不符：$spec" }
    val bad = PATCH_BAD_TEXT.toByteArray()
    val mids = Array(links - 1) { i -> "$PATCH_MID_TEXT$i".toByteArray() }
    val fixed = PATCH_FIXED_TEXT.toByteArray()
    File(parts.corpus, rel).apply { parentFile.mkdirs() }.writeBytes(bad)

    val shas = mutableListOf(bad)
    mids.forEach { shas += it }
    shas += fixed
    val traces = mutableListOf<String>()
    for (i in ids.indices) {
        traces += "corpus-patch ${ids[i]} $rel ${shaOfBytesOf(shas[i])} ${shaOfBytesOf(shas[i + 1])}"
    }
    val fixedSha = shaOfBytesOf(fixed)
    val declared = collectManifestMeta(parts.manifest.readLines()).field("source-files")?.toIntOrNull()
        ?: error("夹具 manifest 缺 source-files 行")
    rewriteField(parts.manifest, "source-files", (declared + 1).toString())
    parts.manifest.appendText("source $rel ${fixed.size} $fixedSha\n")
    parts.manifest.appendText(traces.joinToString("\n", postfix = "\n"))
}

/** 覆写/删除一个清单字段行（[value] 为 null 时整行删除）。 */
internal fun rewriteField(manifest: File, key: String, value: String?) {
    val kept = manifest.readText().lineSequence().filterNot { it.startsWith("$key ") }.toList()
    val next = if (value == null) kept else kept + "$key $value"
    manifest.writeText(next.joinToString("\n", postfix = "\n"))
}

/** 把 artifact 行的 `<bytes> <sha>` 段同步为 [program] 的现值（其余行不动）。 */
internal fun rewriteArtifactRow(manifest: File, program: File) {
    val sha = sha256Of(program)
    val next = manifest.readText().lineSequence().joinToString("\n", postfix = "\n") { line ->
        if (line.startsWith("artifact ")) {
            "artifact erbc.v1/${ERBC_PROGRAM_FILE_NAME} ${program.length()} $sha"
        } else {
            line
        }
    }
    manifest.writeText(next)
}

/** Version.kt 源文（与 ScenarioFixtures 的 versionSource 同形；version-bump op 用）。 */
private fun versionSourceOf(version: String): String =
    "package com.kotera.port.core\n\nobject Version {\n    const val VERSION: String = \"$version\"\n}\n"

/** 字节数组 SHA-256（补丁三件套的留痕 sha）。 */
private fun shaOfBytesOf(bytes: ByteArray): String =
    java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and BYTE_MASK) }

/** u8 掩码。 */
private const val BYTE_MASK = 0xff

/** 假容器 magic（S-BADMAGIC：与 `ERBC` 不同的四字节）。 */
private const val FAKE_MAGIC = "XRAY"

/** 假容器的 u16 版本低字节。 */
private const val FAKE_VERSION_LSB = 2

/** 假容器的 u16 版本高字节。 */
private const val FAKE_VERSION_MSB = 0

/** 假容器载荷字节数（4 + 2 + 35 = 41，TASKBOOK §2 的「合成 41B 假容器」）。 */
private const val FAKE_PAYLOAD_BYTES = 35

/** short-head 夹具的字节数（读不出 6 字节头）。 */
private const val SHORT_HEAD_BYTES = 2

/** artifact-size 夹具谎报的字节数。 */
private const val ARTIFACT_SIZE_LIE = 999

/** artifact-sha 夹具的载荷改写起点（头 + 段表之后：10 + 7×4 = 38，落在尾部空闲区）。 */
private const val PAYLOAD_FROM = 38

/** artifact-sha 夹具的载荷异或掩码（等长改内容）。 */
private const val PAYLOAD_XOR = 0x5a

/** 补丁资产夹具的 index.yaml 内容。 */
private const val PATCHES_INDEX_TEXT = "patches:\n"

/** 补丁资产夹具的补丁正文。 */
private const val PATCH_BODY_TEXT = "diff\n"

/** 病灶版内容（patch-single / patch-chain 的磁盘版）。 */
private const val PATCH_BAD_TEXT = "病灶版内容\n"

/** 链式中间环内容。 */
private const val PATCH_MID_TEXT = "第一笔修后\n"

/** 链尾修后版内容。 */
private const val PATCH_FIXED_TEXT = "修后版内容更长\n"
