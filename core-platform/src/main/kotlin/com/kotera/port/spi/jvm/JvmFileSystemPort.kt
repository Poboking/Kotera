package com.kotera.port.spi.jvm

import com.kotera.port.platform.storage.AtomicFiles
import com.kotera.port.spi.FileSystemPort
import com.kotera.port.spi.PortIoException
import com.kotera.port.spi.PortIoKind
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AccessDeniedException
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

    // 探针方法（exists/isFile/isDirectory/size/list）对齐 java.io.File 口径：非法路径
    // （Windows 上尾随空格/点等 InvalidPathException）按「不存在」处理，不向调用方抛。
    override fun exists(path: String): Boolean =
        runCatching { Files.exists(Path.of(path)) }.getOrDefault(false)

    override fun isFile(path: String): Boolean =
        runCatching { Files.isRegularFile(Path.of(path)) }.getOrDefault(false)

    override fun isDirectory(path: String): Boolean =
        runCatching { Files.isDirectory(Path.of(path)) }.getOrDefault(false)

    override fun size(path: String): Long {
        val target = runCatching { Path.of(path) }.getOrNull() ?: return MISSING_SIZE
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
        val dir = runCatching { Path.of(path) }.getOrNull() ?: return emptyList()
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
                val parent = current.parent
                if (parent == null) {
                    // 找不到任何存在的祖先目录：旧实现返 0 会被 SaveTransactionIo 读成「盘满」，
                    // 把「路径不存在」误报成「无可用空间」（CONTRACT-KMP-IOS-2 §8.2 已裁改抛 MISSING）。
                    throw PortIoException(
                        "可用空间查询失败：路径无任何存在的祖先目录: $path",
                        PortIoKind.MISSING,
                    )
                }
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

    override fun normalize(path: String): String =
        Path.of(path).toAbsolutePath().normalize().toString()

    override fun resolve(base: String, child: String): String? {
        val root = Path.of(base).toAbsolutePath().normalize()
        val rel = child.replace('\\', '/')
        val p = if (rel.isEmpty()) null else runCatching { Path.of(rel) }.getOrNull()
        val abs = p?.let { if (it.isAbsolute) it.normalize() else root.resolve(it).normalize() }
        // 组件级 startsWith：避免 "/game" 前缀误匹配 "/game2"。
        return abs?.takeIf { it.startsWith(root) }?.toString()
    }

    override fun isValidPath(path: String): Boolean {
        val rel = path.replace('\\', '/')
        if (rel.isEmpty()) return false
        return runCatching { Path.of(rel) }.isSuccess
    }

    override fun parent(path: String): String? = Path.of(path).parent?.toString()

    override fun baseName(path: String): String =
        runCatching { Path.of(path).fileName?.toString() }.getOrNull() ?: path

    override fun listFiles(dir: String): List<String> {
        val d = Path.of(dir)
        if (!Files.isDirectory(d)) return emptyList()
        return try {
            Files.list(d).use { stream ->
                stream.filter { Files.isRegularFile(it) }.map { it.toString() }.sorted().toList()
            }
        } catch (e: IOException) {
            throw PortIoException("列目录失败: $dir", classifyIo(e), e)
        } catch (e: java.io.UncheckedIOException) {
            val cause: IOException = e.cause ?: IOException(e)
            throw PortIoException("列目录失败: $dir", classifyIo(cause), cause)
        }
    }

    override fun walkFiles(dir: String): List<String> {
        val d = Path.of(dir)
        if (!Files.isDirectory(d)) return emptyList()
        return try {
            Files.walk(d).use { stream ->
                stream.filter { Files.isRegularFile(it) }.map { it.toString() }.sorted().toList()
            }
        } catch (e: IOException) {
            throw PortIoException("递归列目录失败: $dir", classifyIo(e), e)
        } catch (e: java.io.UncheckedIOException) {
            val cause: IOException = e.cause ?: IOException(e)
            throw PortIoException("递归列目录失败: $dir", classifyIo(cause), cause)
        }
    }

    override fun appendBytes(path: String, bytes: ByteArray) {
        val target = Path.of(path)
        try {
            Files.write(target, bytes, StandardOpenOption.CREATE, StandardOpenOption.APPEND)
        } catch (e: IOException) {
            throw PortIoException("追加写入失败: $path", classifyIo(e), e)
        }
    }

    override fun readBytesAt(path: String, offset: Long, length: Int): ByteArray? {
        if (offset < 0 || length < 0) return null
        if (length == 0) return ByteArray(0)
        return try {
            FileChannel.open(Path.of(path), StandardOpenOption.READ).use { channel ->
                val buf = ByteBuffer.allocate(length)
                var position = offset
                while (buf.hasRemaining()) {
                    val read = channel.read(buf, position)
                    if (read <= 0) return null
                    position += read
                }
                buf.array()
            }
        } catch (_: IOException) {
            null
        }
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

    /**
     * 原子换名腿 = [AtomicFiles.moveIntoPlace]（同目录临时件 → 原子换名的**唯一实现**）：
     * `renameTo` → `Files.move(ATOMIC_MOVE)` → `Files.move(REPLACE_EXISTING)` 三级退让只有那一份，
     * 端口不再自带第二套（CONTRACT-PLATFORM-SPLIT-A §3.2「AtomicFiles 归 FileSystemPort 原子语义」）。
     * 换名失败抛 [IOException]，由 [writeBytes] 外层折成 [PortIoException]。
     */
    private fun moveAtomically(temp: Path, target: Path) {
        AtomicFiles.moveIntoPlace(temp.toFile(), target.toFile())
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
        const val TEMP_PREFIX = ".kotera-tmp-"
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
