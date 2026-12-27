package com.kotera.port.spi.jvm

import com.kotera.port.spi.ByteSource
import com.kotera.port.spi.FileSink
import com.kotera.port.spi.FileStreamPort
import com.kotera.port.spi.PortIoException
import com.kotera.port.spi.PortIoKind
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/**
 * [FileStreamPort] 的 JVM 实现。
 *
 * 读走 `FileInputStream`、写走 `FileOutputStream`（`append` 决定 `FileMode.Create` 还是
 * `FileMode.Append`），[FileSink.sync] 走 `FileDescriptor.sync` —— 与原 `FileChannel.force(true)`
 * 同一条落盘语义，且不必为了流式读写持有通道对象。
 * 底层 [IOException] 一律 wrap 成 [PortIoException]，分类复用 [classifyIo]。
 */
class JvmFileStreamPort : FileStreamPort {

    override fun openRead(path: String): ByteSource {
        val raw = try {
            FileInputStream(path)
        } catch (e: FileNotFoundException) {
            // FileInputStream 抛的是 FileNotFoundException（IOException 子类），不是 Files 那套
            // NoSuchFileException；[classifyIo] 认不出来，故这两条流式口单独钉 MISSING。
            throw PortIoException("打开读取失败: $path", PortIoKind.MISSING, e)
        } catch (e: IOException) {
            throw PortIoException("打开读取失败: $path", classifyIo(e), e)
        }
        return JvmByteSource(raw, path)
    }

    override fun openWrite(path: String, append: Boolean): FileSink {
        val raw = try {
            FileOutputStream(path, append)
        } catch (e: FileNotFoundException) {
            // 父目录不存在也是这条（原版 FileMode.Create 同样在这时抛）；与 openRead 同钉 MISSING。
            throw PortIoException("打开写入失败: $path", PortIoKind.MISSING, e)
        } catch (e: IOException) {
            throw PortIoException("打开写入失败: $path", classifyIo(e), e)
        }
        return JvmFileSink(raw, path)
    }

    override fun isWritable(path: String): Boolean =
        runCatching { Files.isWritable(Path.of(path)) }.getOrDefault(false)
}

/**
 * [ByteSource] 的 JVM 实现：`FileInputStream.read` 直通，失败 wrap 成 [PortIoException]。
 *
 * [close] 幂等（`FileInputStream.close` 本身幂等）；关闭后再读由 JDK 抛 `IOException`，
 * 这里同样收敛成 [PortIoException]。
 */
private class JvmByteSource(
    private val raw: FileInputStream,
    private val path: String,
) : ByteSource {

    override fun read(target: ByteArray, offset: Int, length: Int): Int = try {
        raw.read(target, offset, length)
    } catch (e: IOException) {
        throw PortIoException("读取失败: $path", classifyIo(e), e)
    }

    override fun close() {
        runCatching { raw.close() }
    }
}

/**
 * [FileSink] 的 JVM 实现。
 *
 * [write] 失败 wrap 成 [PortIoException]（`save/SaveFileIo` 的流式三态判据靠这条区分
 * 「底层通道写失败」与「producer 自己抛异常」）；[sync] 走 `FileDescriptor.sync()`。
 */
private class JvmFileSink(
    private val raw: FileOutputStream,
    private val path: String,
) : FileSink {

    private var closed: Boolean = false

    override fun write(data: ByteArray, offset: Int, length: Int) {
        check(!closed) { "写入已关闭的文件汇: $path" }
        try {
            raw.write(data, offset, length)
        } catch (e: IOException) {
            throw PortIoException("写入失败: $path", classifyIo(e), e)
        }
    }

    override fun flush() {
        try {
            raw.flush()
        } catch (e: IOException) {
            throw PortIoException("刷缓冲失败: $path", classifyIo(e), e)
        }
    }

    override fun sync() {
        try {
            raw.flush()
            raw.fd.sync()
        } catch (e: IOException) {
            throw PortIoException("落盘失败: $path", classifyIo(e), e)
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { raw.close() }
    }
}
