package com.kotera.port.render.ir

/**
 * 纯 Kotlin 自管字节缓冲（KMP 可移植：不依赖 JDK 流式 IO 类型）。
 *
 * 替代 JDK 的 `ByteArrayOutputStream`：内部 `ByteArray` + 已写位置 [size]，
 * 容量按 8 字节对齐增长；[write] 只写低 8 位（与旧缓冲的 `write(Int)` 同口径），
 * [appendTo] 把本缓冲的有效字节追加到目标缓冲，[toByteArray] 返回有效字节的副本。
 *
 * 本类只做顺序写，不做随机读；小端整数写入口径见 [le16]/[le32]/[le64]。
 */
internal class ByteBuf(initialCapacity: Int = DEFAULT_CAPACITY, exactCapacity: Boolean = false) {

    private var bytes: ByteArray = ByteArray(
        if (exactCapacity) {
            initialCapacity.coerceAtLeast(0)
        } else {
            alignTo8(initialCapacity.coerceAtLeast(DEFAULT_CAPACITY))
        },
    )
    private var written: Int = 0

    /** 已写入的有效字节数。 */
    val size: Int get() = written

    /** 写入一个字节（取 [v] 的低 8 位）。 */
    fun write(v: Int) {
        ensureCapacity(written + 1)
        bytes[written++] = v.toByte()
    }

    /** 写入整段字节数组。 */
    fun write(data: ByteArray) {
        write(data, 0, data.size)
    }

    /** 写入 [data] 的 `[offset, offset + length)` 区间。 */
    fun write(data: ByteArray, offset: Int, length: Int) {
        require(offset >= 0 && length >= 0 && offset + length <= data.size) {
            "写入区间越界：offset=$offset length=$length data.size=${data.size}"
        }
        if (length == 0) return
        ensureCapacity(written + length)
        data.copyInto(bytes, written, offset, offset + length)
        written += length
    }

    /** 把本缓冲的有效字节追加到 [target]（等价旧 `ByteArrayOutputStream.writeTo`）。 */
    fun appendTo(target: ByteBuf) {
        target.write(bytes, 0, written)
    }

    /** 返回有效字节的副本（等价旧 `toByteArray`）。 */
    fun toByteArray(): ByteArray = bytes.copyOf(written)

    /**
     * 交出有效字节：缓冲容量恰好等于有效长度时**直接返回底层数组**（零拷贝），否则照旧拷贝截断。
     *
     * 调用后本缓冲不得再写入（帧编码的 `encode()` 是最后一个动作，builder 随即弃用）。
     * 配合 `exactCapacity = true` 构造，可省掉整帧一次全量复制（大帧 = 数十 MB）。
     */
    fun releaseArray(): ByteArray = if (written == bytes.size) bytes else bytes.copyOf(written)

    private fun ensureCapacity(minCapacity: Int) {
        if (minCapacity <= bytes.size) return
        var newCapacity = maxOf(bytes.size * GROW_FACTOR, minCapacity)
        newCapacity = alignTo8(newCapacity)
        bytes = bytes.copyOf(newCapacity)
    }

    private companion object {
        const val DEFAULT_CAPACITY = 32
        const val GROW_FACTOR = 2
        const val ALIGN_BYTES = 8
        const val ALIGN_MASK = ALIGN_BYTES - 1

        fun alignTo8(capacity: Int): Int = (capacity + ALIGN_MASK) and ALIGN_MASK.inv()
    }
}

/** 小端写 u16。 */
internal fun ByteBuf.le16(v: Int) {
    write(v and BYTE_MASK)
    write((v ushr SHIFT_8) and BYTE_MASK)
}

/** 小端写 u32。 */
internal fun ByteBuf.le32(v: Int) {
    write(v and BYTE_MASK)
    write((v ushr SHIFT_8) and BYTE_MASK)
    write((v ushr SHIFT_16) and BYTE_MASK)
    write((v ushr SHIFT_24) and BYTE_MASK)
}

/** 小端写 u64。 */
internal fun ByteBuf.le64(v: Long) {
    for (i in 0 until LONG_BYTES) {
        write(((v ushr (i * SHIFT_8)) and BYTE_MASK.toLong()).toInt())
    }
}

private const val BYTE_MASK = 0xFF
private const val SHIFT_8 = 8
private const val SHIFT_16 = 16
private const val SHIFT_24 = 24
private const val LONG_BYTES = 8
