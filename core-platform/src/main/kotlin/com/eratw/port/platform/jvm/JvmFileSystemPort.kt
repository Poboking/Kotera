package com.eratw.port.platform.jvm

import com.eratw.port.platform.FileSystemPort
import com.eratw.port.platform.PortIoException
import com.eratw.port.platform.PortIoKind
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

/**
 * [FileSystemPort] 的 JVM 实现（CONTRACT-KMP-IOS-2 §2.3，§2.5 E1 增错误分类）。
 *
 * 所有 [IOException] 一律 wrap 成 [PortIoException]，并按底层异常类型映射 [PortIoKind]：
 * `NoSuchFileException`→[PortIoKind.MISSING]、`AccessDeniedException`→[PortIoKind.DENIED]、
 * `FileAlreadyExistsException`→[PortIoKind.EXISTS]、其余→[PortIoKind.OTHER]。
 * 端口签名里不出现任何 java.io 类型。
 * 原子写 = 同目录临时文件 → fsync → 原子改名；失败清理临时文件，目标文件要么未动、要么整体替换，
 * 不会留下半截内容。`atomic = false` 直写，对齐 `File.WriteAllBytes`。
 */
// 14 个 override 由冻结接口决定 + 3 个私有 helper
@Suppress("TooManyFunctions")
class JvmFileSystemPort : FileSystemPort {

    override fun exists(path: String): Boolean = Files.exists(Path.of(path))

    override fun isFile(path: String): Boolean = Files.isRegularFile(Path.of(path))

    override fun isDirectory(path: String): Boolean = Files.isDirectory(Path.of(path))

    override fun size(path: String): Long {
        val target = Path.of(path)
        if (!Files.exists(target)) return MISSING_SIZE
        return try {
            Files.size(target)
        } catch (e: IOException) {
            throw PortIoException("size 失败: $path", classifyIo(e), e)
        }
    }

    override fun readBytes(path: String): ByteArray =
        try {
            Files.readAllBytes(Path.of(path))
        } catch (e: IOException) {
            throw PortIoException("读取失败: $path", classifyIo(e), e)
        }

    override fun writeBytes(path: String, bytes: ByteArray, atomic: Boolean) {
        val target = Path.of(path)
        try {
            if (atomic) {
                writeAtomic(target, bytes)
            } else {
                writeDirect(target, bytes)
            }
        } catch (e: IOException) {
            throw PortIoException("写入失败: $path", classifyIo(e), e)
        }
    }

    override fun list(path: String): List<String> {
        val dir = Path.of(path)
        if (!Files.isDirectory(dir)) return emptyList()
        return try {
            Files.list(dir).use { stream ->
                stream.map { it.fileName.toString() }.sorted().toList()
            }
        } catch (e: IOException) {
            throw PortIoException("列目录失败: $path", classifyIo(e), e)
        }
    }

    override fun delete(path: String): Boolean =
        try {
            Files.deleteIfExists(Path.of(path))
        } catch (e: IOException) {
            throw PortIoException("删除失败: $path", classifyIo(e), e)
        }

    override fun move(from: String, to: String, replace: Boolean) {
        val source = Path.of(from)
        val target = Path.of(to)
        try {
            if (replace) {
                Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
            } else {
                Files.move(source, target)
            }
        } catch (e: IOException) {
            throw PortIoException("移动失败: $from -> $to", classifyIo(e), e)
        }
    }

    override fun copy(from: String, to: String) {
        try {
            Files.copy(Path.of(from), Path.of(to), StandardCopyOption.REPLACE_EXISTING)
        } catch (e: IOException) {
            throw PortIoException("复制失败: $from -> $to", classifyIo(e), e)
        }
    }

    override fun createDirectories(path: String) {
        try {
            Files.createDirectories(Path.of(path))
        } catch (e: IOException) {
            throw PortIoException("创建目录失败: $path", classifyIo(e), e)
        }
    }

    override fun availableBytes(path: String): Long {
        var current = Path.of(path)
        try {
            while (!Files.exists(current)) {
                val parent = current.parent ?: return NO_SPACE_FALLBACK
                current = parent
            }
            return Files.getFileStore(current).usableSpace
        } catch (e: IOException) {
            throw PortIoException("查询可用空间失败: $path", classifyIo(e), e)
        }
    }

    override fun fsync(path: String) {
        val target = Path.of(path)
        if (!Files.exists(target)) return // 目标不存在静默返回（§2.3 best-effort）
        try {
            FileOutputStream(target.toFile(), true).use { stream ->
                stream.channel.force(true)
            }
        } catch (e: IOException) {
            throw PortIoException("fsync 失败: $path", classifyIo(e), e)
        }
    }

    override fun tempFile(dir: String, prefix: String): String =
        try {
            Files.createTempFile(Path.of(dir), prefix, TEMP_SUFFIX).toString()
        } catch (e: IOException) {
            throw PortIoException("创建临时文件失败: dir=$dir prefix=$prefix", classifyIo(e), e)
        }

    private fun writeAtomic(target: Path, bytes: ByteArray) {
        val parent = target.parent ?: target.toAbsolutePath().parent
        val temp = Files.createTempFile(parent, TEMP_PREFIX, TEMP_SUFFIX)
        try {
            Files.write(temp, bytes, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)
            fsync(temp.toString())
            moveAtomically(temp, target)
        } finally {
            // move 成功后 temp 已不存在，deleteIfExists 为 no-op；失败时清理残留，不留半截临时文件。
            Files.deleteIfExists(temp)
        }
    }

    private fun moveAtomically(temp: Path, target: Path) {
        try {
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (ignored: AtomicMoveNotSupportedException) {
            // 同目录 rename 通常支持原子移动；个别文件系统不支持时退化为普通替换移动。
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun writeDirect(target: Path, bytes: ByteArray) {
        Files.write(
            target,
            bytes,
            StandardOpenOption.CREATE,
            StandardOpenOption.TRUNCATE_EXISTING,
            StandardOpenOption.WRITE,
        )
    }

    private companion object {
        const val MISSING_SIZE = -1L
        const val NO_SPACE_FALLBACK = 0L
        const val TEMP_PREFIX = ".eratw-tmp-"
        const val TEMP_SUFFIX = ".tmp"
    }
}

/**
 * 把底层 [IOException] 映射为端口错误分类（CONTRACT-KMP-IOS-2 §2.5 E1）。
 *
 * 三个具体子类互为兄弟（均继承 `FileSystemException`），分支顺序无重叠；
 * 其余 IOException（含未细分的 FileSystemException）一律 [PortIoKind.OTHER]。
 * 抽成顶层 internal 以便单测用真实异常类型直接断言映射，不必依赖跨平台不稳定的权限造数。
 */
internal fun classifyIo(e: IOException): PortIoKind = when (e) {
    is NoSuchFileException -> PortIoKind.MISSING
    is AccessDeniedException -> PortIoKind.DENIED
    is FileAlreadyExistsException -> PortIoKind.EXISTS
    else -> PortIoKind.OTHER
}
