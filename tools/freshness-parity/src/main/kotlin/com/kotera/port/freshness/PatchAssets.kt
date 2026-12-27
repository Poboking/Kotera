package com.kotera.port.freshness

import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest

/**
 * 语料内容补丁资产指纹（`devtools/corpus-patches` 整树）的计算单源
 * （CONTRACT-ERBCGATE1：五重验判据的指纹面同样收敛到 freshness-parity）。
 *
 * 口径与 devtools/erbc_freshness_probe.py 的 `corpus_patches_digest()` 与 buildSrc
 * ErbcFreshnessTest 的 FIXED_PATCHES_DIGEST 常量逐字节同源：递归全部文件，按相对
 * **仓库根**的路径（`\`→`/`）字典序，逐文件
 * `u32be(路径字节数) ‖ 路径 UTF-8 ‖ u32be(文件字节数) ‖ 文件字节` 喂 SHA-256。
 *
 * 目录缺席（裁剪树 / 第三方语料根）⇒ null：没有补丁面，调用方（kernel `judge` 的
 * `patchesDigest` 参数）按「判据不适用」处理，不得当成空树放行。
 *
 * 消费面：buildSrc `corpusPatchesDigest`（出包 CMP-66）与 vmdbg `ArtifactFreshnessGate`
 * 都委托本函数 —— 改口径必须三处同波（本函数 / probe.py / 固定夹具 pin）。
 */
fun patchAssetsDigest(repoRoot: File): Pair<String, Int>? {
    val base = File(repoRoot, PATCH_ASSETS_REL)
    if (!base.isDirectory) return null
    val root = repoRoot.absoluteFile.toPath().normalize()
    val files = base.walkTopDown()
        .filter { it.isFile }
        .map { f -> root.relativize(f.absoluteFile.toPath().normalize()).toString().replace('\\', '/') to f }
        .sortedBy { it.first }
        .toList()
    val sha = MessageDigest.getInstance("SHA-256")
    for ((rel, f) in files) {
        val relBytes = rel.toByteArray(Charsets.UTF_8)
        val body = f.readBytes()
        sha.update(ByteBuffer.allocate(FRAME_LEN_BYTES).putInt(relBytes.size).array())
        sha.update(relBytes)
        sha.update(ByteBuffer.allocate(FRAME_LEN_BYTES).putInt(body.size).array())
        sha.update(body)
    }
    return sha.digest().joinToString("") { "%02x".format(it.toInt() and BYTE_MASK) } to files.size
}

/** 补丁资产目录（相对仓库根；与 probe.py 的 PATCHES_REL 同值）。 */
private const val PATCH_ASSETS_REL = "devtools/corpus-patches"

/** 框架摘要的长度字段字节数（u32be）。 */
private const val FRAME_LEN_BYTES = 4

/** u8 掩码。 */
private const val BYTE_MASK = 0xff
