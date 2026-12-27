package com.kotera.port.spi

/**
 * 大端字节写原语（CONTRACT-KMP-IOS-2 §2.5 E3）。
 *
 * 纯 Kotlin、固定**大端**，与 `java.io.DataOutputStream` 的 `writeByte` / `writeShort` /
 * `writeInt` / `writeLong` / `writeBytes` / `writeUTF` 逐字节等价（[writeUTF] 走 modified UTF-8，
 * 同 `DataOutput.writeUTF`）。
 *
 * 实际调用面（W1-ext grep 自 save 四文件）：writeInt / writeShort / writeByte / writeLong /
 * write(ByteArray) / writeUTF。**未覆盖**（按契约不铺满）：writeBoolean/writeChar/
 * writeFloat/writeDouble/writeBytes(ByteArray,Int,Int)；W4 确有需要再补。
 *
 * 端序由 [order] 显式选择（CONTRACT-KMP-IOS-2 §2.5 E8）：缺省 [ByteOrder.BIG_ENDIAN]
 * 保 E3 对拍契约；[ByteOrder.LITTLE_ENDIAN] 对齐 erbc 容器与 loader 侧小端原语。
 */
class ByteWriter(
    private val order: ByteOrder = ByteOrder.BIG_ENDIAN,
) {
    private var buf = ByteArray(INITIAL_CAPACITY)
    private var pos = 0

    val size: Int get() = pos

    fun writeByte(value: Int) {
        ensure(BYTE_BYTES)
        buf[pos++] = (value and MASK_U8).toByte()
    }

    fun writeShort(value: Int) {
        ensure(SHORT_BYTES)
        if (order == ByteOrder.LITTLE_ENDIAN) {
            buf[pos++] = (value and MASK_U8).toByte()
            buf[pos++] = ((value ushr SHIFT_8) and MASK_U8).toByte()
        } else {
            buf[pos++] = ((value ushr SHIFT_8) and MASK_U8).toByte()
            buf[pos++] = (value and MASK_U8).toByte()
        }
    }

    fun writeInt(value: Int) {
        ensure(INT_BYTES)
        if (order == ByteOrder.LITTLE_ENDIAN) {
            buf[pos++] = (value and MASK_U8).toByte()
            buf[pos++] = ((value ushr SHIFT_8) and MASK_U8).toByte()
            buf[pos++] = ((value ushr SHIFT_16) and MASK_U8).toByte()
            buf[pos++] = ((value ushr SHIFT_24) and MASK_U8).toByte()
        } else {
            buf[pos++] = ((value ushr SHIFT_24) and MASK_U8).toByte()
            buf[pos++] = ((value ushr SHIFT_16) and MASK_U8).toByte()
            buf[pos++] = ((value ushr SHIFT_8) and MASK_U8).toByte()
            buf[pos++] = (value and MASK_U8).toByte()
        }
    }

    fun writeLong(value: Long) {
        ensure(LONG_BYTES)
        if (order == ByteOrder.LITTLE_ENDIAN) {
            for (i in 0 until LONG_BYTES) {
                val shift = i * SHIFT_8
                buf[pos++] = ((value ushr shift) and MASK_U8.toLong()).toByte()
            }
        } else {
            for (i in 0 until LONG_BYTES) {
                val shift = (LONG_BYTES - 1 - i) * SHIFT_8
                buf[pos++] = ((value ushr shift) and MASK_U8.toLong()).toByte()
            }
        }
    }

    fun writeBytes(data: ByteArray) {
        ensure(data.size)
        data.copyInto(buf, pos)
        pos += data.size
    }

    fun writeUTF(text: String) {
        val encoded = encodeModifiedUtf8(text)
        require(encoded.size <= MAX_UTF_BYTES) { "writeUTF 编码超长: ${encoded.size} > $MAX_UTF_BYTES" }
        writeShort(encoded.size)
        writeBytes(encoded)
    }

    fun toByteArray(): ByteArray = buf.copyOf(pos)

    private fun ensure(extra: Int) {
        if (pos + extra > buf.size) {
            val newSize = maxOf(buf.size * GROW_FACTOR, pos + extra)
            buf = buf.copyOf(newSize)
        }
    }

    private companion object {
        const val INITIAL_CAPACITY = 64
        const val GROW_FACTOR = 2
        const val MAX_UTF_BYTES = 0xFFFF
        const val BYTE_BYTES = 1
        const val SHORT_BYTES = 2
        const val INT_BYTES = 4
        const val LONG_BYTES = 8
        const val MASK_U8 = 0xFF
        const val SHIFT_8 = 8
        const val SHIFT_16 = 16
        const val SHIFT_24 = 24
    }
}

/** 编码 DataOutput 风格 modified UTF-8（NUL→0xC0 0x80；代理项各占 3 字节，非标准 4 字节）。 */
private fun encodeModifiedUtf8(text: String): ByteArray {
    var length = 0
    for (c in text) {
        length += when {
            c.code == UTF8_NUL_CODE -> UTF8_NUL_BYTES
            c.code < UTF8_ONE_MAX -> UTF8_ONE_BYTES
            c.code < UTF8_TWO_MAX -> UTF8_TWO_BYTES
            else -> UTF8_THREE_BYTES
        }
    }
    val out = ByteArray(length)
    var i = 0
    for (c in text) {
        val code = c.code
        when {
            code == UTF8_NUL_CODE -> {
                out[i++] = UTF8_NUL_LEAD.toByte()
                out[i++] = UTF8_NUL_TAIL.toByte()
            }
            code < UTF8_ONE_MAX -> out[i++] = code.toByte()
            code < UTF8_TWO_MAX -> {
                out[i++] = (UTF8_TWO_LEAD or (code shr SHIFT_6)).toByte()
                out[i++] = (UTF8_CONT or (code and UTF8_MASK_6)).toByte()
            }
            else -> {
                out[i++] = (UTF8_THREE_LEAD or (code shr SHIFT_12)).toByte()
                out[i++] = (UTF8_CONT or ((code shr SHIFT_6) and UTF8_MASK_6)).toByte()
                out[i++] = (UTF8_CONT or (code and UTF8_MASK_6)).toByte()
            }
        }
    }
    return out
}

private const val UTF8_NUL_CODE = 0
private const val UTF8_ONE_MAX = 0x80
private const val UTF8_TWO_MAX = 0x800
private const val UTF8_NUL_BYTES = 2
private const val UTF8_ONE_BYTES = 1
private const val UTF8_TWO_BYTES = 2
private const val UTF8_THREE_BYTES = 3
private const val UTF8_NUL_LEAD = 0xC0
private const val UTF8_NUL_TAIL = 0x80
private const val UTF8_TWO_LEAD = 0xC0
private const val UTF8_THREE_LEAD = 0xE0
private const val UTF8_CONT = 0x80
private const val UTF8_MASK_6 = 0x3F
private const val SHIFT_6 = 6
private const val SHIFT_12 = 12
