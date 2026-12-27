package com.kotera.port.core.save

import com.kotera.port.core.proc.defaultFileSystemPort
import com.kotera.port.spi.FileSystemPort
import com.kotera.port.spi.PortIoException
import com.kotera.port.core.host.typeSimpleName

/**
 * [SaveTransactionIo] 的生产实现（RT2 C 车，era-arch §8 :208「生产 NIO 实现与调用点」）：
 * 全部路径相对 [root] 解析，根 = 游戏根（与 `RootedSaveFileIo` 同一根，应用私有目录，
 * **不走 SAF** —— `GameStorage.kt:39/:47-48`）。
 *
 * 语义逐条对齐端口契约：
 * - [read] 不存在 / 读失败返回 null（journal / 三候选对账都靠 null 判「不在」）；
 * - [write] 失败即抛（fail-closed），写完 `force(true)` 才返回 —— journal 与 .bak 的
 *   持久性是恢复判定可成立的前提，折成布尔会把半截事务糊过去；
 * - [rename] 同目录换名（.part → 目标），目标已存在则替换；
 * - [delete] 幂等；
 * - [availableBytes] = 根所在卷的可用字节（空间预算门，`SaveTransaction.execute` 第 1 步）；
 *   探测不到时返回 [SaveTransactionIo.AVAILABLE_UNKNOWN] 而不是抛，理由见该方法。
 *
 * 防越界：相对路径一律经 [FileSystemPort.resolve] 归一后必须仍落在根内（`..` 逃逸当场抛）——
 * 成员路径虽都由 core 自己拼（`config.normalPath` 直拼），端口仍按既有
 * `SaveImport.commit` 的「根内约束」纪律自证。
 *
 * 本类只做事务语义与装配，磁盘 IO 全部走 [FileSystemPort]（CONTRACT-KMP-IOS-3 K1-P3）；
 * 桌面 JVM 后端 = JvmFileSystemPort。Android 后端的 availableBytes 必须走 statvfs/usableSpace
 * 且不得返 0（见 [availableBytes] 与 [SaveTransactionIo] 契约里的 Android getFileStore 桩说明），
 * 属 Android FileSystemPort 实现 lane，不在本路。
 */
class NioSaveTransactionIo(
    private val root: String,
    private val files: FileSystemPort = defaultFileSystemPort(),
) : SaveTransactionIo {

    /**
     * 过渡重载：清单外的 [FileSystemOps]（:441/:526/:966/:1099）仍传
     * `SidecarSaveWiring.transactionRoot`（java.nio.file.Path）。待 save 接线簇
     * （SidecarSaveWiring/GlobalSidecarSaveWiring）迁 String 后，本重载与 FQN 一并删除。
     */
    constructor(root: java.nio.file.Path) : this(root.toString(), defaultFileSystemPort())

    private val base: String = files.normalize(root)

    private fun resolve(path: String): String {
        val resolved = files.resolve(base, path)
        if (resolved == null || resolved == base || !resolved.startsWith(base)) {
            error("事务路径越出存档根: $path")
        }
        return resolved
    }

    override fun read(path: String): ByteArray? = try {
        val target = resolve(path)
        if (files.isFile(target)) files.readBytes(target) else null
    } catch (_: PortIoException) {
        null
    } catch (_: IllegalArgumentException) {
        // 非法路径（InvalidPathException 等）按「读不到」处理，与旧实现 catch(Exception) 同形。
        null
    } catch (_: IllegalStateException) {
        // 越界 check 抛出的 error：journal/三候选对账靠 null 判「不在」。
        null
    }

    override fun write(path: String, bytes: ByteArray) {
        val target = resolve(path)
        files.parent(target)?.let { files.createDirectories(it) }
        // 直写（非原子临时改名）对齐原 FileChannel CREATE/TRUNCATE + force：调用方写的是
        // .part，提交步再 rename；原子替换由 rename 承担，这里不重复造临时文件。
        files.writeBytes(target, bytes, atomic = false)
        files.fsync(target)
    }

    override fun fsync(path: String) {
        val target = resolve(path)
        if (!files.isFile(target)) return
        files.fsync(target)
    }

    override fun rename(from: String, to: String) {
        files.move(resolve(from), resolve(to), replace = true)
    }

    override fun delete(path: String) {
        files.delete(resolve(path))
    }

    /**
     * 根所在卷的可用字节；探测不到时返回 [SaveTransactionIo.AVAILABLE_UNKNOWN]。
     *
     * 口径与 [SaveTransactionIo.availableBytes] 契约一致：**不许返 0、不许让异常冒泡**。
     * 端口 [FileSystemPort.availableBytes] 在 JVM 后端走 `Files.getFileStore`（桌面可用）；
     * 其抛 [PortIoException]（无存在祖先 / IO 错）或底层 SecurityException（Android libcore
     * 桩）时，一律折成哨兵并留痕；读数 <= 0（老 ROM / FUSE statvfs 报 0）同样视同探测失败，
     * 避免被空间预算门误读成盘满。真盘满由 write/rename 带路径抛错、SaveTransaction 第 3 步
     * fail-closed 收口。只吞这两类已知形态，其余异常按端口违约冒泡。
     */
    override fun availableBytes(): Long {
        val unknown = SaveTransactionIo.AVAILABLE_UNKNOWN
        // 留痕的 path 位按 SaveDiagnostics 的约定给相对口径：端口这一层拿不到相对路径，
        // 就用固定 token，绝不把游戏根绝对路径塞进会随错误报告出网的缓冲。
        val label = "<transactionRoot>"
        return try {
            val free = files.availableBytes(base)
            if (free > 0L) {
                free
            } else {
                SaveDiagnostics.note("SAVETX", label, "空间探测读数=$free（视同探测失败）")
                unknown
            }
        } catch (t: PortIoException) {
            SaveDiagnostics.note("SAVETX", label, "空间探测抛 ${t.typeSimpleName()}: ${t.message}")
            unknown
        } catch (t: SecurityException) {
            // 权限被削 / Android 的 getFileStore 一类安全异常：视同读不到，不否决存档。
            SaveDiagnostics.note("SAVETX", label, "空间探测抛 ${t.typeSimpleName()}: ${t.message}")
            unknown
        }
    }
}
