package com.eratw.port.platform.jvm

import com.eratw.port.platform.CompressionPort
import com.eratw.port.platform.PortIoException
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import java.util.zip.InflaterInputStream

/**
 * [CompressionPort] 的 JVM 实现（CONTRACT-KMP-IOS-2 §2.3）。
 *
 * gzip/zlib 走 JDK 标准流；[crc32] 返回 [Long] 并按无符号 32 位解释（[CRC32.getValue] 本就落在
 * `0..0xFFFFFFFF`），避免 Kotlin 无 unsigned 端口类型的互操作分歧。
 */
class JvmCompressionPort : CompressionPort {

    override fun gzipInflate(data: ByteArray): ByteArray =
        try {
            GZIPInputStream(ByteArrayInputStream(data)).use { it.readBytes() }
        } catch (e: IOException) {
            throw PortIoException("gzip 解压失败", e)
        }

    override fun gzipDeflate(data: ByteArray): ByteArray =
        try {
            ByteArrayOutputStream().use { out ->
                GZIPOutputStream(out).use { it.write(data) }
                out.toByteArray()
            }
        } catch (e: IOException) {
            throw PortIoException("gzip 压缩失败", e)
        }

    override fun zlibInflate(data: ByteArray): ByteArray =
        try {
            InflaterInputStream(ByteArrayInputStream(data)).use { it.readBytes() }
        } catch (e: IOException) {
            throw PortIoException("zlib 解压失败", e)
        }

    override fun zlibDeflate(data: ByteArray, level: Int): ByteArray =
        try {
            ByteArrayOutputStream().use { out ->
                DeflaterOutputStream(out, Deflater(level)).use { it.write(data) }
                out.toByteArray()
            }
        } catch (e: IOException) {
            throw PortIoException("zlib 压缩失败", e)
        }

    override fun crc32(data: ByteArray, offset: Int, length: Int): Long {
        val crc = CRC32()
        crc.update(data, offset, length)
        return crc.value
    }
}
