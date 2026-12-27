package com.kotera.port.spi.jvm

import com.kotera.port.spi.FileWindowPort
import com.kotera.port.spi.PortIoException
import com.kotera.port.spi.PortIoKind
import com.kotera.port.spi.ReadWindow
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * [FileWindowPort] 的 JVM 实现（CONTRACT-KMP-IOS-2 §2.5 E8）。
 *
 * 构造时以只读方式打开 [path] 的 [FileChannel]；[read] 走 `FileChannel.read(ByteBuffer, position)`
 * 位置读（不移动通道游标），[mapWindow] 走 `FileChannel.map(READ_ONLY, offset, length)`。
 * 越界判定统一为 `offset < 0 || length < 0 || offset + length > size`，抛
 * [PortIoException]（[PortIoKind.OTHER]）；底层 [IOException] 同样 wrap 成 [PortIoException]。
 *
 * 本类额外实现 [AutoCloseable] 以关闭底层通道（JVM 侧资源生命周期，不进 common 接口）；
 * 窗口视图自身的关闭见 [JvmReadWindow]。
 */
class JvmFileWindowPort(private val path: Path) : FileWindowPort, AutoCloseable {

    private val channel: FileChannel = try {
        FileChannel.open(path, StandardOpenOption.READ)
    } catch (e: IOException) {
        throw PortIoException("打开文件失败: $path", PortIoKind.OTHER, e)
    }

    override fun read(offset: Long, length: Int): ByteArray {
        checkBounds(offset, length)
        val dst = ByteArray(length)
        var done = 0
        try {
            while (done < length) {
                val n = channel.read(ByteBuffer.wrap(dst, done, length - done), offset + done)
                if (n < 0) {
                    throw PortIoException(
                        "文件提前结束: offset=$offset length=$length",
                        PortIoKind.OTHER,
                    )
                }
                done += n
            }
        } catch (e: IOException) {
            throw PortIoException("窗口读取失败: offset=$offset length=$length", PortIoKind.OTHER, e)
        }
        return dst
    }

    override fun mapWindow(offset: Long, length: Int): ReadWindow {
        checkBounds(offset, length)
        return try {
            val buffer = channel.map(FileChannel.MapMode.READ_ONLY, offset, length.toLong())
            JvmReadWindow(buffer)
        } catch (e: IOException) {
            throw PortIoException("内存映射失败: offset=$offset length=$length", PortIoKind.OTHER, e)
        }
    }

    override fun close() {
        try {
            channel.close()
        } catch (e: IOException) {
            throw PortIoException("关闭文件通道失败: $path", PortIoKind.OTHER, e)
        }
    }

    private fun checkBounds(offset: Long, length: Int) {
        val fileSize = try {
            channel.size()
        } catch (e: IOException) {
            throw PortIoException("查询文件大小失败: $path", PortIoKind.OTHER, e)
        }
        if (offset < 0L || length < 0 || offset + length > fileSize) {
            throw PortIoException(
                "窗口越界: offset=$offset length=$length size=$fileSize",
                PortIoKind.OTHER,
            )
        }
    }

    /**
     * 只读映射窗口：[close] 仅置关闭标志（不强制 unmap，JVM 无标准 unmap API），
     * 关闭后 [get] 先判关闭抛 [IllegalStateException]，再判索引抛 [IndexOutOfBoundsException]。
     */
    private class JvmReadWindow(private val buffer: ByteBuffer) : ReadWindow {
        private var closed = false

        override val limit: Int = buffer.limit()

        override fun get(index: Int): Byte {
            // check 失败即抛 IllegalStateException（契约要求关闭后访问为 ISE），同时满足 detekt UseCheckOrError。
            check(!closed) { "ReadWindow 已关闭" }
            if (index < 0 || index >= buffer.limit()) {
                throw IndexOutOfBoundsException("index=$index limit=${buffer.limit()}")
            }
            return buffer.get(index)
        }

        override fun readInto(dst: ByteArray, dstOffset: Int, length: Int, srcOffset: Int) {
            check(!closed) { "ReadWindow 已关闭" }
            if (length < 0 || srcOffset < 0 || srcOffset.toLong() + length > buffer.limit().toLong()) {
                throw IndexOutOfBoundsException(
                    "srcOffset=$srcOffset length=$length limit=${buffer.limit()}",
                )
            }
            if (dstOffset < 0 || dstOffset.toLong() + length > dst.size.toLong()) {
                throw IndexOutOfBoundsException(
                    "dstOffset=$dstOffset length=$length dst.size=${dst.size}",
                )
            }
            // duplicate() 与原缓冲共享同一块映射内存、但持有独立 position；
            // 不改动 buffer 自身游标，也不分配字节数组（dst 由调用方持有）。
            // 经 java.nio.Buffer 调 position：直接在 ByteBuffer 上调会编出 Java 9 协变返回描述符
            // (I)Ljava/nio/ByteBuffer;，android.jar 编译面无此签名（AndroidApiCompatTest 闸）。
            val view = buffer.duplicate()
            (view as java.nio.Buffer).position(srcOffset)
            view.get(dst, dstOffset, length)
        }

        override fun close() {
            closed = true
        }
    }
}
