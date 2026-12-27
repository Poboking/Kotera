package com.kotera.port.spi.jvm

import com.kotera.port.spi.ByteSink
import com.kotera.port.spi.CompressionPort
import com.kotera.port.spi.Crc32Session
import com.kotera.port.spi.DeflateSession
import com.kotera.port.spi.GzipPrefix
import com.kotera.port.spi.PortIoException
import com.kotera.port.spi.PortIoKind
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.CRC32
import java.util.zip.DataFormatException
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

/**
 * [CompressionPort] 的 JVM 实现（CONTRACT-KMP-IOS-2 §2.3）。
 *
 * gzip/zlib 走 JDK 标准流；[crc32] 返回 [Long] 并按无符号 32 位解释（[CRC32.getValue] 本就落在
 * `0..0xFFFFFFFF`），避免 Kotlin 无 unsigned 端口类型的互操作分歧。
 *
 * K1-P4 流式扩展的字节口径必须与被替换的旧调用点逐字节一致：raw deflate 一律
 * `Deflater(level, true)`、64 KiB 输出缓冲、**不中途 flush**（输出只取决于输入字节序列），
 * gzip 壳尾 CRC32 + ISIZE 小端；有界 inflate 的预分配 / 2× 扩容 / 炸弹闸与旧实现同序。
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

    override fun zlibInflateExact(data: ByteArray, expected: Int): ByteArray {
        val out = ByteArray(expected)
        val inflater = Inflater()
        try {
            inflater.setInput(data)
            val filled = fillExact(inflater, out, expected)
            if (filled != expected) {
                throw PortIoException("PNG IDAT 解压数据不足：期望 $expected 字节，实际 $filled")
            }
            // 已填满 expected：再泵一次探测是否还有多余输出。恰好结束时这次返回 0 且 finished；
            // 若返回 >0 说明实际解压结果超过 expected（调用方给的像素字节数偏小），必须报错。
            probeNoOverflow(inflater, expected, filled)
            return out
        } finally {
            inflater.end()
        }
    }

    private fun fillExact(inflater: Inflater, out: ByteArray, expected: Int): Int {
        var off = 0
        while (off < expected) {
            val n = inflateOrThrow(inflater, out, off, expected - off)
            if (n == 0) {
                if (inflater.finished() || inflater.needsInput() || inflater.needsDictionary()) break
                throw PortIoException("PNG IDAT zlib 解压停滞（无进展且未结束）")
            }
            off += n
        }
        return off
    }

    private fun probeNoOverflow(inflater: Inflater, expected: Int, filled: Int) {
        val probe = ByteArray(ONE_BYTE)
        while (true) {
            val extra = inflateOrThrow(inflater, probe, 0, ONE_BYTE)
            if (extra > 0) {
                throw PortIoException("PNG IDAT 解压超过期望 $expected 字节（实际更多）")
            }
            if (inflater.finished()) return
            probeIncomplete(inflater, expected, filled)
        }
    }

    private fun probeIncomplete(inflater: Inflater, expected: Int, filled: Int): Nothing =
        if (inflater.needsInput() || inflater.needsDictionary()) {
            throw PortIoException("PNG IDAT 解压数据不足：期望 $expected 字节，实际 $filled")
        } else {
            throw PortIoException("PNG IDAT zlib 解压停滞（收尾探测无进展）")
        }

    private fun inflateOrThrow(inflater: Inflater, out: ByteArray, off: Int, len: Int): Int =
        try {
            inflater.inflate(out, off, len)
        } catch (e: DataFormatException) {
            throw PortIoException("PNG IDAT zlib 解压失败：${e.message}", e)
        }

    override fun gzipInflateBounded(
        data: ByteArray,
        offset: Int,
        maxBytes: Long,
        initialCapacity: Int,
    ): ByteArray {
        try {
            GZIPInputStream(ByteArrayInputStream(data, offset, data.size - offset)).use { ins ->
                return readBoundedGzip(ins, maxBytes, initialCapacity, data.size - offset)
            }
        } catch (e: PortIoException) {
            throw e
        } catch (e: IOException) {
            throw PortIoException("GZip 解压失败：${e.message}", e)
        }
    }

    private fun readBoundedGzip(
        ins: GZIPInputStream,
        maxBytes: Long,
        initialCapacity: Int,
        compressedSize: Int,
    ): ByteArray {
        var out = ByteArray(initialCapacity.coerceAtLeast(MIN_INITIAL_CAPACITY))
        val buf = ByteArray(DEFLATE_BUFFER_BYTES)
        var total = 0L
        while (true) {
            val n = ins.read(buf)
            if (n < 0) break
            if (total + n > maxBytes) {
                throw PortIoException(
                    "GZip 解压后超过上限 $maxBytes 字节（压缩体 $compressedSize 字节，疑似解压炸弹）",
                    PortIoKind.OTHER,
                )
            }
            if (total + n > out.size) {
                val grown = maxOf(out.size.toLong() * GROWTH_FACTOR, total + n).coerceAtMost(maxBytes)
                out = out.copyOf(grown.toInt())
            }
            System.arraycopy(buf, 0, out, total.toInt(), n)
            total += n
        }
        return if (total == out.size.toLong()) out else out.copyOf(total.toInt())
    }

    override fun gzipInflatePrefix(data: ByteArray, offset: Int, maxOutputBytes: Int): GzipPrefix {
        require(maxOutputBytes >= 0) { "maxOutputBytes 不能为负: $maxOutputBytes" }
        if (maxOutputBytes == 0) return GzipPrefix(ByteArray(0), reachedLimit = true)
        val headerEnd = gzipHeaderEnd(data, offset)
        val inflater = Inflater(true)
        try {
            inflater.setInput(data, headerEnd, data.size - headerEnd)
            val out = ByteArray(maxOutputBytes)
            var total = 0
            while (total < maxOutputBytes && !inflater.finished()) {
                val n = try {
                    inflater.inflate(out, total, maxOutputBytes - total)
                } catch (e: DataFormatException) {
                    throw PortIoException("GZip 头解压失败：${e.message}", e)
                }
                if (n > 0) {
                    total += n
                    continue
                }
                if (inflater.needsDictionary()) {
                    throw PortIoException("GZip 头解压失败：需要预置字典", null)
                }
                if (inflater.needsInput()) {
                    // raw deflate 未到流尾就耗尽输入：截断流按损坏处理（与旧 GZIPInputStream EOF 口径一致）。
                    throw PortIoException("GZip 头解压失败：压缩流提前结束", null)
                }
            }
            return GzipPrefix(out.copyOf(total), total >= maxOutputBytes)
        } finally {
            inflater.end()
        }
    }

    /**
     * 跳过 gzip 成员头（RFC 1952：10 字节固定头 + FEXTRA/FNAME/FCOMMENT/FHCRC），
     * 返回 raw deflate 起点。只解前缀，不要求 deflate 尾与 CRC/ISIZE 完整。
     */
    private fun gzipHeaderEnd(data: ByteArray, offset: Int): Int {
        fun bad(msg: String): Nothing = throw PortIoException("GZip 头解压失败：$msg", null)
        if (offset < 0 || data.size - offset < 10) bad("gzip 头不足 10 字节")
        if (data[offset] != 0x1f.toByte() || data[offset + 1] != 0x8b.toByte() || data[offset + 2] != 0x08.toByte()) {
            bad("gzip 魔数或压缩方法不符")
        }
        val flags = data[offset + 3].toInt() and 0xFF
        if (flags and 0xE0 != 0) bad("保留标志位非零: 0x${flags.toString(16)}")
        var p = offset + 10
        if (flags and 0x04 != 0) { // FEXTRA
            if (p + 2 > data.size) bad("FEXTRA 长度缺失")
            val xlen = (data[p].toInt() and 0xFF) or ((data[p + 1].toInt() and 0xFF) shl 8)
            p += 2 + xlen
            if (p > data.size) bad("FEXTRA 越界")
        }
        if (flags and 0x08 != 0) { // FNAME
            while (p < data.size && data[p].toInt() != 0) p++
            if (p >= data.size) bad("FNAME 未终止")
            p++
        }
        if (flags and 0x10 != 0) { // FCOMMENT
            while (p < data.size && data[p].toInt() != 0) p++
            if (p >= data.size) bad("FCOMMENT 未终止")
            p++
        }
        if (flags and 0x02 != 0) { // FHCRC
            p += 2
            if (p > data.size) bad("FHCRC 越界")
        }
        if (p > data.size) bad("gzip 头越界")
        return p
    }

    override fun gzipDeflateWithHeader(body: ByteArray, header: ByteArray, level: Int): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(header)
        val def = Deflater(level, true)
        try {
            def.setInput(body)
            def.finish()
            val buf = ByteArray(DEFLATE_BUFFER_BYTES)
            while (!def.finished()) {
                val n = def.deflate(buf)
                if (n > 0) out.write(buf, 0, n)
            }
        } finally {
            def.end()
        }
        val crc = CRC32().apply { update(body) }.value
        writeU32Le(out, crc)
        writeU32Le(out, body.size.toLong() and U32_MASK)
        return out.toByteArray()
    }

    override fun openGzipEncoder(header: ByteArray, level: Int, sink: ByteSink): DeflateSession =
        JvmGzipEncoder(header, level, sink)

    override fun openZlibEncoder(level: Int, nowrap: Boolean, sink: ByteSink): DeflateSession =
        JvmZlibEncoder(level, nowrap, sink)

    override fun inflateRawBounded(data: ByteArray, maxOutputBytes: Int): ByteArray? {
        val inflater = Inflater(true)
        return try {
            inflater.setInput(data)
            val out = ByteArrayOutputStream()
            val buf = ByteArray(RAW_INFLATE_SCRATCH)
            var failed = false
            while (!failed && !inflater.finished()) {
                val n = inflater.inflate(buf)
                failed = (n == 0 && (inflater.needsInput() || inflater.needsDictionary())) ||
                    out.size().toLong() + n > maxOutputBytes
                if (!failed && n > 0) out.write(buf, 0, n)
            }
            if (failed) null else out.toByteArray()
        } catch (_: DataFormatException) {
            null
        } finally {
            inflater.end()
        }
    }

    override fun openCrc32(): Crc32Session = JvmCrc32Session()

    private class JvmGzipEncoder(
        header: ByteArray,
        level: Int,
        private val sink: ByteSink,
    ) : DeflateSession {
        private val def = Deflater(level, true)
        private val crc = CRC32()
        private val buf = ByteArray(DEFLATE_BUFFER_BYTES)
        private var size = 0L
        private var ended = false

        init {
            sink.write(header, 0, header.size)
        }

        override fun write(data: ByteArray, offset: Int, length: Int) {
            if (length <= 0) return
            crc.update(data, offset, length)
            size += length
            def.setInput(data, offset, length)
            drain()
        }

        private fun drain() {
            while (!def.needsInput()) {
                val n = def.deflate(buf)
                if (n <= 0) break
                sink.write(buf, 0, n)
            }
        }

        override fun finish() {
            if (ended) return
            ended = true
            def.finish()
            while (!def.finished()) {
                val n = def.deflate(buf)
                if (n > 0) sink.write(buf, 0, n)
            }
            writeU32Le(sink, crc.value)
            writeU32Le(sink, size and U32_MASK)
            def.end()
        }

        override fun abort() {
            if (ended) return
            ended = true
            def.end()
        }
    }

    private class JvmZlibEncoder(
        level: Int,
        nowrap: Boolean,
        private val sink: ByteSink,
    ) : DeflateSession {
        private val def = Deflater(level, nowrap)
        private val buf = ByteArray(DEFLATE_BUFFER_BYTES)
        private var ended = false

        override fun write(data: ByteArray, offset: Int, length: Int) {
            if (length <= 0) return
            def.setInput(data, offset, length)
            drain()
        }

        private fun drain() {
            while (!def.needsInput()) {
                val n = def.deflate(buf)
                if (n <= 0) break
                sink.write(buf, 0, n)
            }
        }

        override fun finish() {
            if (ended) return
            ended = true
            def.finish()
            while (!def.finished()) {
                val n = def.deflate(buf)
                if (n > 0) sink.write(buf, 0, n)
            }
            def.end()
        }

        override fun abort() {
            if (ended) return
            ended = true
            def.end()
        }
    }

    private class JvmCrc32Session : Crc32Session {
        private val crc = CRC32()
        override fun update(data: ByteArray, offset: Int, length: Int) = crc.update(data, offset, length)
        override val value: Long get() = crc.value
    }

    private companion object {
        /** raw inflate 的 8 KiB 输出缓冲（与被替换的 erbResourceInflate 同口径）。 */
        private const val RAW_INFLATE_SCRATCH = 8192
        const val DEFLATE_BUFFER_BYTES = 1 shl 16
        const val MIN_INITIAL_CAPACITY = 64
        const val GROWTH_FACTOR = 2L
        const val ONE_BYTE = 1
        const val U32_BYTE_COUNT = 4
        const val BITS_PER_BYTE = 8
        const val BYTE_MASK = 0xFFL
        const val U32_MASK = 0xFFFF_FFFFL

        fun writeU32Le(out: ByteArrayOutputStream, value: Long) {
            writeU32Le(ByteSink { b, o, l -> out.write(b, o, l) }, value)
        }

        fun writeU32Le(sink: ByteSink, value: Long) {
            val b = ByteArray(U32_BYTE_COUNT)
            for (i in 0 until U32_BYTE_COUNT) {
                b[i] = ((value ushr (BITS_PER_BYTE * i)) and BYTE_MASK).toByte()
            }
            sink.write(b, 0, U32_BYTE_COUNT)
        }
    }
}
