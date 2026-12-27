package com.kotera.port.core.loader

/**
 * 严格 UTF-8 解码的**零临时对象**实现（装载期的热路径）。
 *
 * ## 为什么要自己写
 *
 * 上游两条装载路径都用 `ByteArray.decodeToString(0, len, throwOnInvalidSequence = true)`
 * 解串池条目。Kotlin 在 `throwOnInvalidSequence = true` 时**每次调用**都新建一个
 * `CharsetDecoder`（`Charsets.UTF_8.newDecoder()` + 两个 `onXxx(REPORT)`）再
 * `decode(ByteBuffer.wrap(...))`（一次 `ByteBuffer` + 一次 `CharBuffer`）。
 * 实测（JDK 17，16 字节样本，`ErbcStreamAllocProfileTest` 的同款计量）：
 * **249 B / 次**，其中真正的 `String` + 其紧凑字节数组只占 ~40 B。
 *
 * 全量产物装载要取 7,968,940 次串池条目（`[erbc-alloc]` 读数；备忘命中去重后仍有
 * 1,896,921 次真解码），仅这一项的 churn 就是 ~1.9 GiB —— 与「装载期总分配 2.7 GiB、
 * 语句池段占 67%」的实测完全对得上。
 *
 * ## 等价性怎么保证
 *
 * 热路径是手写的 UTF-8 结构校验（与 JVM `sun.nio.cs.UTF_8` 的 REPORT 口径逐条对齐：
 * 拒绝过长编码 0xC0/0xC1、拒绝代理项区间 0xD800..0xDFFF、拒绝 > U+10FFFF、
 * 拒绝 5/6 字节序列、拒绝截断的多字节序列），校验通过后走
 * `ByteArray.decodeToString` 的一次拷贝快路径（JVM 实现即
 * `String(byte[], off, len, UTF_8)`；值相同、实例不同 —— `String` 是值语义，
 * 装载链上没有任何一处按字符串身份取数）。
 *
 * 非法序列的处理：校验失败（冷路径，正常产物零次）直接抛 [StrictUtf8DecodeException]
 * （common 可用的 `IllegalArgumentException` 子类），不再委托平台严格解码器。旧实现冷路径
 * 走 `decodeToString(..., throwOnInvalidSequence = true)`，JVM 上抛 `CharacterCodingException`
 * 家族，迫使 jvmMain 调用方 import java.nio 类型；K1 归零把失败信号归一到 common 类型，
 * 严格性不变（坏字节仍失败，绝不降级成替换字符的宽松解码）。
 *
 * KMP 上移（kmp3-m1）：本文件只依赖 kotlin 标准库，已从 jvmMain 迁入 commonMain；
 * 上述 JVM 解码器行为由 stdlib 的 JVM actual 保证，common 侧不直接引用任何 JDK 类型。
 */
internal object StrictUtf8 {

    /**
     * 解码 `src[from, from + len)` 为 `String`。
     *
     * @throws StrictUtf8DecodeException 序列非法时抛出（common 失败信号；两条装载路径
     *   都在装载层包成 ErbcDecodeException 后漏给 ProgramLoader 的收口）。
     */
    fun decode(
        src: ByteArray,
        from: Int,
        len: Int,
    ): String {
        if (isWellFormed(src, from, len)) {
            // 快路径：stdlib 默认（throwOnInvalidSequence=false）在 JVM 上就是
            // String(src, from, from+len, UTF_8) 一次拷贝，与旧实现逐字相同。
            return src.decodeToString(from, from + len)
        }
        // 冷路径：isWellFormed 已判定字节非法（正常产物零次）。直接抛 common 失败信号，
        // 不再委托平台严格解码器（JVM 的 CharacterCodingException 家族），使 jvmMain 调用方
        // 无需 import java.nio.charset；严格性不变——坏字节仍然失败，不做宽松替换。
        throw StrictUtf8DecodeException("非法 UTF-8 序列（严格解码失败）")
    }

    /**
     * UTF-8 结构校验（RFC 3629 的最短形式口径，与 Java `UTF_8` 解码器的 REPORT 一致）。
     *
     * 纯下标循环、零分配：调用方已经持有复用缓冲，这里不再碰堆。
     */
    fun isWellFormed(
        src: ByteArray,
        from: Int,
        len: Int,
    ): Boolean {
        var i = from
        val end = from + len
        while (i < end) {
            val b0 = src[i].toInt() and 0xFF
            if (b0 < 0x80) {
                i++
                continue
            }
            when (b0) {
                in 0xC2..0xDF -> {
                    if (i + 1 >= end) return false
                    if (!cont(src[i + 1])) return false
                    i += 2
                }

                0xE0 -> {
                    if (i + 2 >= end) return false
                    val b1 = src[i + 1].toInt() and 0xFF
                    if (b1 < 0xA0 || b1 > 0xBF) return false
                    if (!cont(src[i + 2])) return false
                    i += 3
                }

                in 0xE1..0xEC, 0xEE, 0xEF -> {
                    if (i + 2 >= end) return false
                    if (!cont(src[i + 1]) || !cont(src[i + 2])) return false
                    i += 3
                }

                0xED -> {
                    if (i + 2 >= end) return false
                    val b1 = src[i + 1].toInt() and 0xFF
                    // 0xED A0..BF 是代理项 U+D800..U+DFFF：UTF-8 不允许编码它们
                    if (b1 < 0x80 || b1 > 0x9F) return false
                    if (!cont(src[i + 2])) return false
                    i += 3
                }

                0xF0 -> {
                    if (i + 3 >= end) return false
                    val b1 = src[i + 1].toInt() and 0xFF
                    if (b1 < 0x90 || b1 > 0xBF) return false
                    if (!cont(src[i + 2]) || !cont(src[i + 3])) return false
                    i += 4
                }

                in 0xF1..0xF3 -> {
                    if (i + 3 >= end) return false
                    if (!cont(src[i + 1]) || !cont(src[i + 2]) || !cont(src[i + 3])) return false
                    i += 4
                }

                0xF4 -> {
                    if (i + 3 >= end) return false
                    val b1 = src[i + 1].toInt() and 0xFF
                    // > U+10FFFF
                    if (b1 < 0x80 || b1 > 0x8F) return false
                    if (!cont(src[i + 2]) || !cont(src[i + 3])) return false
                    i += 4
                }

                // 0x80..0xC1（孤立续字节 + 过长编码）、0xF5..0xFF（越界）一律非法
                else -> return false
            }
        }
        return true
    }

    /**
     * 首个非法 UTF-8 序列的**起始字节下标**（绝对偏移，`from..from+len` 内）；整段合法返回 -1。
     * 与 [isWellFormed] 同一套 RFC 3629 判定，供解码失败定位实际坏字节。
     */
    fun firstInvalidOffset(
        src: ByteArray,
        from: Int,
        len: Int,
    ): Int {
        var i = from
        val end = from + len
        while (i < end) {
            val b0 = src[i].toInt() and 0xFF
            if (b0 < 0x80) { i++; continue }
            when (b0) {
                in 0xC2..0xDF -> {
                    if (i + 1 >= end || !cont(src[i + 1])) return i
                    i += 2
                }
                0xE0 -> {
                    if (i + 2 >= end) return i
                    val b1 = src[i + 1].toInt() and 0xFF
                    if (b1 < 0xA0 || b1 > 0xBF || !cont(src[i + 2])) return i
                    i += 3
                }
                in 0xE1..0xEC, 0xEE, 0xEF -> {
                    if (i + 2 >= end || !cont(src[i + 1]) || !cont(src[i + 2])) return i
                    i += 3
                }
                0xED -> {
                    if (i + 2 >= end) return i
                    val b1 = src[i + 1].toInt() and 0xFF
                    if (b1 < 0x80 || b1 > 0x9F || !cont(src[i + 2])) return i
                    i += 3
                }
                0xF0 -> {
                    if (i + 3 >= end) return i
                    val b1 = src[i + 1].toInt() and 0xFF
                    if (b1 < 0x90 || b1 > 0xBF || !cont(src[i + 2]) || !cont(src[i + 3])) return i
                    i += 4
                }
                in 0xF1..0xF3 -> {
                    if (i + 3 >= end || !cont(src[i + 1]) || !cont(src[i + 2]) || !cont(src[i + 3])) return i
                    i += 4
                }
                0xF4 -> {
                    if (i + 3 >= end) return i
                    val b1 = src[i + 1].toInt() and 0xFF
                    if (b1 < 0x80 || b1 > 0x8F || !cont(src[i + 2]) || !cont(src[i + 3])) return i
                    i += 4
                }
                else -> return i
            }
        }
        return -1
    }

    private fun cont(b: Byte): Boolean {
        val v = b.toInt() and 0xFF
        return v in 0x80..0xBF
    }
}

/**
 * [StrictUtf8.decode] 的 common 失败信号：`IllegalArgumentException` 子类，不依赖任何 JDK 异常类型。
 *
 * 严格解码语义不变（坏字节即失败，不做替换字符宽松解码）；jvmMain 装载层 catch 后统一包成
 * ErbcDecodeException，与旧 `CharacterCodingException` 收口同一条装载异常路径。
 */
internal class StrictUtf8DecodeException(
    message: String,
    cause: Throwable? = null,
) : IllegalArgumentException(message, cause)
