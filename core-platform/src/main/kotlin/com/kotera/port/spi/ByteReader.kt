package com.kotera.port.spi

/**
 * 大端字节读取原语（CONTRACT-KMP-IOS-2 §2.5 E3）。
 *
 * 纯 Kotlin、固定**大端**，与 `java.io.DataInputStream` 的 `readInt` / `readLong` /
 * `readUnsignedShort` / `readUnsignedByte` / `readFully` / `readUTF` 逐字节等价
 * （[readUTF] 走 modified UTF-8，同 `DataInput.readUTF`）。
 *
 * 两种偏移读法：
 * - 相对顺序读：[position] 游标随 read* 前进（[readInt] 等）；
 * - 绝对偏移读：[readUnsignedByteAt] / [readIntAt] / [readLongAt] / [readBytesAt] 不移动游标，
 *   供 W4 替代 `ByteBuffer.get(index)` 随机访问（E4 迁移映射表）。
 *
 * 构造参数 [offset] 是初始游标（等价 `ByteBuffer.wrap(bytes, offset, len)` 的起点）。
 *
 * 实际调用面（W1-ext grep 自 save 四文件）：readInt / readLong / readUnsignedShort /
 * readUnsignedByte / readFully / readUTF。**未覆盖**（按契约不铺满全部宽度）：有符号
 * readByte/readShort、readBoolean/readChar/readFloat/readDouble、skipBytes、readLine；
 * W4 确有需要再补。
 *
 * 端序由 [order] 显式选择（CONTRACT-KMP-IOS-2 §2.5 E8）：缺省 [ByteOrder.BIG_ENDIAN]
 * 保住 E3 与 `DataInputStream` 对拍契约；[ByteOrder.LITTLE_ENDIAN] 对齐 loader 侧
 * `StmtOffsetSidecar` / `ErbcStream` / `MappedErbc` 实际读写的小端原语。
 */
class ByteReader(
    private val bytes: ByteArray,
    offset: Int = 0,
    private val order: ByteOrder = ByteOrder.BIG_ENDIAN,
    private val limit: Int = bytes.size,
) {
    init {
        require(offset in 0..limit && limit <= bytes.size) {
            "ByteReader 范围非法: offset=$offset limit=$limit size=${bytes.size}"
        }
    }

    var position: Int = offset
        private set

    val remaining: Int get() = limit - position

    fun readUnsignedByte(): Int {
        val value = readUnsignedByteAt(position)
        position += 1
        return value
    }

    fun readUnsignedShort(): Int {
        ensureRange(position, SHORT_BYTES)
        val value = if (order == ByteOrder.LITTLE_ENDIAN) {
            (bytes[position].toInt() and MASK_U8) or
                ((bytes[position + 1].toInt() and MASK_U8) shl SHIFT_8)
        } else {
            ((bytes[position].toInt() and MASK_U8) shl SHIFT_8) or
                (bytes[position + 1].toInt() and MASK_U8)
        }
        position += SHORT_BYTES
        return value
    }

    fun readInt(): Int {
        val value = readIntAt(position)
        position += INT_BYTES
        return value
    }

    fun readLong(): Long {
        val value = readLongAt(position)
        position += LONG_BYTES
        return value
    }

    fun readFully(dst: ByteArray, dstOffset: Int = 0, length: Int = dst.size - dstOffset) {
        val data = readBytesAt(position, length)
        data.copyInto(dst, dstOffset, 0, length)
        position += length
    }

    fun readUTF(): String {
        val length = readUnsignedShort()
        val raw = readBytesAt(position, length)
        position += length
        return decodeModifiedUtf8(raw)
    }

    fun readUnsignedByteAt(offset: Int): Int {
        ensureRange(offset, BYTE_BYTES)
        return bytes[offset].toInt() and MASK_U8
    }

    fun readIntAt(offset: Int): Int {
        ensureRange(offset, INT_BYTES)
        return if (order == ByteOrder.LITTLE_ENDIAN) {
            (bytes[offset].toInt() and MASK_U8) or
                ((bytes[offset + 1].toInt() and MASK_U8) shl SHIFT_8) or
                ((bytes[offset + 2].toInt() and MASK_U8) shl SHIFT_16) or
                ((bytes[offset + INT_BYTES - 1].toInt() and MASK_U8) shl SHIFT_24)
        } else {
            ((bytes[offset].toInt() and MASK_U8) shl SHIFT_24) or
                ((bytes[offset + 1].toInt() and MASK_U8) shl SHIFT_16) or
                ((bytes[offset + 2].toInt() and MASK_U8) shl SHIFT_8) or
                (bytes[offset + INT_BYTES - 1].toInt() and MASK_U8)
        }
    }

    fun readLongAt(offset: Int): Long {
        ensureRange(offset, LONG_BYTES)
        return if (order == ByteOrder.LITTLE_ENDIAN) {
            var value = 0L
            for (i in 0 until LONG_BYTES) {
                value = value or ((bytes[offset + i].toLong() and MASK_U8.toLong()) shl (i * SHIFT_8))
            }
            value
        } else {
            var value = 0L
            for (i in 0 until LONG_BYTES) {
                value = (value shl SHIFT_8) or (bytes[offset + i].toLong() and MASK_U8.toLong())
            }
            value
        }
    }

    fun readBytesAt(offset: Int, length: Int): ByteArray {
        ensureRange(offset, length)
        return bytes.copyOfRange(offset, offset + length)
    }

        private fun ensureRange(offset: Int, length: Int) {
        require(offset >= 0 && length >= 0 && offset + length <= limit) {
            "ByteReader 越界: offset=$offset length=$length size=$limit"
        }
    }

    private companion object {
        const val BYTE_BYTES = 1
        const val SHORT_BYTES = 2
        const val INT_BYTES = 4
        const val LONG_BYTES = 8
        const val SHIFT_8 = 8
        const val SHIFT_16 = 16
        const val SHIFT_24 = 24
    }
}



/** 解码 DataInput 风格 modified UTF-8（NUL 编码为 0xC0 0x80；代理项各占 3 字节）。 */
private fun decodeModifiedUtf8(raw: ByteArray): String {
    val sb = StringBuilder(raw.size)
    var i = 0
    while (i < raw.size) {
        val b1 = raw[i].toInt() and MASK_U8
        when {
            b1 < UTF8_ONE_MAX -> {
                sb.append(b1.toChar())
                i += 1
            }
            b1 in UTF8_TWO_LEAD..UTF8_TWO_LEAD_MAX -> {
                val b2 = raw[i + 1].toInt() and MASK_U8
                val code = if (b1 == UTF8_NUL_LEAD && b2 == UTF8_NUL_TAIL) {
                    0
                } else {
                    ((b1 and UTF8_MASK_5) shl SHIFT_6) or (b2 and UTF8_MASK_6)
                }
                sb.append(code.toChar())
                i += UTF8_TWO_BYTES
            }
            b1 in UTF8_THREE_LEAD..UTF8_THREE_LEAD_MAX -> {
                val b2 = raw[i + 1].toInt() and MASK_U8
                val b3 = raw[i + 2].toInt() and MASK_U8
                val code = ((b1 and UTF8_MASK_4) shl SHIFT_12) or
                    ((b2 and UTF8_MASK_6) shl SHIFT_6) or
                    (b3 and UTF8_MASK_6)
                sb.append(code.toChar())
                i += UTF8_THREE_BYTES
            }
            else -> throw IllegalArgumentException("非法 modified-UTF8 首字节: 0x${b1.toString(RADIX_HEX)}")
        }
    }
    return sb.toString()
}

private const val MASK_U8 = 0xFF
private const val RADIX_HEX = 16
private const val SHIFT_6 = 6
private const val SHIFT_12 = 12
private const val UTF8_ONE_MAX = 0x80
private const val UTF8_TWO_LEAD = 0xC0
private const val UTF8_TWO_LEAD_MAX = 0xDF
private const val UTF8_THREE_LEAD = 0xE0
private const val UTF8_THREE_LEAD_MAX = 0xEF
private const val UTF8_NUL_LEAD = 0xC0
private const val UTF8_NUL_TAIL = 0x80
private const val UTF8_MASK_4 = 0x0F
private const val UTF8_MASK_5 = 0x1F
private const val UTF8_MASK_6 = 0x3F
private const val UTF8_TWO_BYTES = 2
private const val UTF8_THREE_BYTES = 3
