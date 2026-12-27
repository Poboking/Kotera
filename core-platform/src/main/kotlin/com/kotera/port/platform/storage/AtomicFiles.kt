/**
 * C 档：java.io/java.nio.file 原子文件移动（Files/StandardCopyOption），JVM 专属。
 *
 * 模块归属 = `:core-platform/jvmMain`（CONTRACT-PLATFORM-SPLIT-A §3.2）：它是 `FileSystemPort`
 * 原子写语义的唯一实现（[com.kotera.port.spi.jvm.JvmFileSystemPort] 的换名腿与
 * `com.kotera.port.spi.io.AtomicFile` 的换名腿都调这里），不再住在 `:mod-runtime`。
 */
package com.kotera.port.platform.storage

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.Charset
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * 「同目录临时件 → 原子换名」的**唯一实现**（落盘原语的单一真源）。
 *
 * 为什么必须只有一份：本仓历史上同一条语义被抄了六处（`ModArtifactTransaction.moveIntoPlace`、
 * `ModCodeStore.moveAtomically`、`ModSettingsStore.moveAtomically`、`ModTrustStore.moveAtomically`、
 * `ModCodeIdentity.moveReplacing`、`market/MarketAtomicMove`），各抄一份的后果是**退让档不一样**：
 * 有的只在 `AtomicMoveNotSupportedException` 时回退、回退时漏了 `REPLACE_EXISTING`，于是
 * 「目标已存在 + 文件系统不支持原子换名」这一组合直接抛 `FileAlreadyExistsException`，
 * 被外层 `runCatching` 吞成「落盘失败」；另一处又把 `ATOMIC_MOVE` 与 `REPLACE_EXISTING`
 * 同时传给 `Files.move`，而 JDK 明确「指定 ATOMIC_MOVE 时其余选项被忽略」，于是 KDoc 承诺的
 * 「原子就位」在不支持原子换名的盘上变成实现相关的静默降级。
 *
 * 三级退让（顺序即强度，每一级都自己成立、不靠上一级的残留状态）：
 *
 * 1. `File.renameTo`：同卷最便宜的一跳。POSIX 的 `rename(2)` 会原子替换已存在目标；
 *    Windows 的 `MoveFile` 不覆盖已存在目标，失败即进第二级。
 * 2. `Files.move(ATOMIC_MOVE)`：**只带这一个选项**。目标已存在时部分实现抛
 *    [FileAlreadyExistsException]（Windows），文件系统不支持原子换名时抛
 *    [AtomicMoveNotSupportedException]（部分虚机盘 / FUSE 外部数据根）—— 两者都只是
 *    「这一级不适用」，不是失败。
 * 3. `Files.move(REPLACE_EXISTING)`：跨平台覆盖落位的兜底。同目录替换在 POSIX/NTFS 的
 *    rename 语义下本身即原子；在不支持原子换名的盘上这是唯一能成功的一级，代价是中途
 *    掉电会留下「目标已存在但内容可能半新半旧」的窗口 —— 这一点如实记在这里，而不是
 *    用「已原子」的措辞盖住。**要「必须原子」的调用方**（媒体树整目录提交这类，
 *    见 `ModImportMediaAssets`）不能指望本对象兜底，须自己在不支持时拒绝并给明确失败面。
 *
 * 调用方纪律：**临时件必须已经写完并 `fsync`**（[writeBytes] 代劳）。本对象只管换名，
 * 不管内容 —— 内容完整性是写侧的事，「看不见半截文件」是换名侧的事。
 */
object AtomicFiles {

    /** 临时件后缀：只在本目录里出现，任何按包名/扩展名扫描的清单都不该收它。 */
    private const val TEMP_SUFFIX = ".tmp"

    /** `File.createTempFile` 要求前缀至少三个字符。 */
    private const val TEMP_PREFIX_MIN = 3

    /**
     * 把 [source] 换名成 [target]（覆盖已存在目标），三级退让见类 KDoc。
     *
     * 成功返回后 [source] 不存在、[target] 是 [source] 的完整内容。失败抛 [IOException]
     * （磁盘满 / 只读 / 目标被占用），由调用方折成自己的失败面 —— 本对象不吞真错误。
     */
    fun moveIntoPlace(source: File, target: File) {
        if (source.renameTo(target)) return
        val atomicUnusable = try {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
            false
        } catch (_: AtomicMoveNotSupportedException) {
            true
        } catch (_: FileAlreadyExistsException) {
            true
        }
        if (atomicUnusable) {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    /**
     * 原子写整份文本：同目录临时件 + `fsync` + [moveIntoPlace]。
     *
     * 语义 =「盘上要么是上一份完整内容、要么是这一份完整内容」，不存在「写了一半的正文」。
     * `.uploaded` 索引、设置侧车、清单这类「小而关键的整份覆盖写」一律走这里。
     *
     * @return false = 写不成（目录建不出 / 只读 / 磁盘满）。**目标文件保持原样**，
     *   调用方按自己的降级口径处理（索引写不成顶多多发一次，不能因此关掉整条通道）。
     */
    fun writeText(target: File, text: String, charset: Charset = Charsets.UTF_8): Boolean =
        writeBytes(target, text.toByteArray(charset))

    /** [writeText] 的字节版。同上：失败返回 false 且目标文件原样。 */
    fun writeBytes(target: File, bytes: ByteArray): Boolean {
        val absolute = target.absoluteFile
        val directory = absolute.parentFile
        val writable = directory != null &&
            (directory.isDirectory || directory.mkdirs() || directory.isDirectory)
        val temp = if (writable) {
            val prefix = absolute.name.padEnd(TEMP_PREFIX_MIN, '_') + "."
            runCatching { File.createTempFile(prefix, TEMP_SUFFIX, directory) }.getOrNull()
        } else {
            null
        }
        var moved = false
        val ok = temp != null && try {
            FileOutputStream(temp).use { out ->
                out.write(bytes)
                out.flush()
                out.fd.sync()
            }
            moveIntoPlace(temp, absolute)
            moved = true
            true
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        }
        if (temp != null && !moved) runCatching { temp.delete() }
        return ok
    }
}
