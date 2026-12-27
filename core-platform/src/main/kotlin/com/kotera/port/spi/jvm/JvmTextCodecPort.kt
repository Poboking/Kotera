package com.kotera.port.spi.jvm

import com.kotera.port.spi.PortIoException
import com.kotera.port.spi.PortIoKind
import com.kotera.port.spi.TextCharset
import com.kotera.port.spi.TextCodecPort
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * [TextCodecPort] 的 JVM 实现（CONTRACT-KMP-IOS-2 §2.3，§2.5 E6/E7 修订）。
 *
 * - strict：坏字节抛 [CharacterCodingException] → 返回 null（对齐 .NET ExceptionFallback）；
 * - lenient：坏字节替换为 U+FFFD；
 * - CP932/CP949/CP936/CP950 走 JDK 对应码页，别名回退链见 [resolveCharset]
 *   （主名优先、不支持才退、候选全缺抛错，不静默回退 UTF-8）。
 *
 * ## BOM 语义（E6 与 E7 不冲突，务必区分）
 *
 * - **E6 [TextCharset.UTF8_BOM]**：BOM 是该编码**定义的一部分**——写侧恒前置 `EF BB BF`，
 *   读侧只认这一个编码自身的 BOM 前缀（有则跳过、无则按 UTF-8 处理，不报错不猜测）。
 *   这属于「给定编码 + 给定偏移」的单次转换。
 * - **E7 泛化嗅剥已删除**：本类**不再**对 `UTF8` / `UTF16_LE` / `UTF16_BE` / `UTF32_LE` /
 *   `UTF32_BE` 做「不管调哪个 charset 都自动剥前导 BOM」的处理。BOM 嗅探/剥除归探测链
 *   （`DetectedTextDecoder` 的 `EF BB BF` / `FF FE` / `FE FF` 分支），端口不重复判定
 *   （AGENTS 铁律 11：同一语义不许两处实现；K2 探测链进 common 时不会与端口打架）。
 *   因此 `UTF8` 解码带 BOM 的字节会得到前导 `\uFEFF`，这是预期行为，不是漏剥。
 *
 * 注意：JDK 的 `UTF-32LE/BE` 解码器自身会吞掉规范 BOM（`sun.nio.cs.UTF_32` 内置行为，
 * 实测 `FF FE 00 00` / `00 00 FE FF` 被跳过），这不是本端口的泛化剥除；若 K2 要求
 * UTF-32 BOM 也保留为 U+FEFF，归探测链 / 解码器层处理，不在本薄适配层补判定。
 *
 * [decodeStrict] / [decodeLenient] 严格从 [offset] 开始转换，端口不自行前后挪动偏移。
 */
class JvmTextCodecPort : TextCodecPort {

    override fun decodeStrict(bytes: ByteArray, offset: Int, length: Int, charset: TextCharset): String? {
        require(offset >= 0 && length >= 0 && offset + length <= bytes.size) {
            "decodeStrict 段越界: offset=$offset length=$length size=${bytes.size}"
        }
        return when (charset) {
            TextCharset.UTF8_BOM -> decodeUtf8BomAt(bytes, offset, length, strict = true)
            else -> decodeAt(bytes, offset, length, charsetOf(charset), strict = true)
        }
    }

    override fun decodeUtf8StrictInto(bytes: ByteArray, offset: Int, length: Int, out: CharArray): Int {
        require(offset >= 0 && length >= 0 && offset + length <= bytes.size) {
            "decodeUtf8StrictInto 段越界: offset=$offset length=$length size=${bytes.size}"
        }
        require(out.size >= length) {
            "decodeUtf8StrictInto 输出缓冲不足: out=${out.size} length=$length"
        }
        if (length == 0) return 0
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        val outBuf = CharBuffer.wrap(out, 0, length)
        val result = decoder.decode(ByteBuffer.wrap(bytes, offset, length), outBuf, true)
        if (result.isError) return -1
        if (decoder.flush(outBuf).isError) return -1
        return outBuf.position()
    }

    override fun decodeLenient(bytes: ByteArray, offset: Int, charset: TextCharset): String? {
        require(offset in 0..bytes.size) { "offset 越界: $offset / ${bytes.size}" }
        return when (charset) {
            TextCharset.UTF8_BOM -> decodeUtf8BomAt(bytes, offset, bytes.size - offset, strict = false)
            else -> decodeAt(bytes, offset, bytes.size - offset, charsetOf(charset), strict = false)
        }
    }

    override fun encodeOrThrow(text: String, charset: TextCharset): ByteArray {
        // 显式 REPORT 编码器：不依赖 Charset.encode 便捷方法的默认动作，孤立代理对 / 不可映射
        // 字符一律抛 CharacterCodingException，再转成 INVALID_ENCODING（与 decodeStrictOrThrow 对称）。
        val encoder = charsetOf(charset).newEncoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        val body = try {
            encoder.encode(CharBuffer.wrap(text))
        } catch (e: CharacterCodingException) {
            throw PortIoException("严格编码失败：$charset", PortIoKind.INVALID_ENCODING, e)
        }
        return if (charset == TextCharset.UTF8_BOM) {
            val out = ByteArray(body.remaining() + UTF8_BOM_BYTES.size)
            UTF8_BOM_BYTES.copyInto(out, destinationOffset = 0, startIndex = 0, endIndex = UTF8_BOM_BYTES.size)
            body.get(out, UTF8_BOM_BYTES.size, body.remaining())
            out
        } else {
            ByteArray(body.remaining()).also { body.get(it) }
        }
    }

    override fun encode(text: String, charset: TextCharset): ByteArray {
        if (charset == TextCharset.UTF8_BOM) {
            val body = Charsets.UTF_8.encode(text)
            val out = ByteArray(body.remaining() + UTF8_BOM_BYTES.size)
            UTF8_BOM_BYTES.copyInto(out, destinationOffset = 0, startIndex = 0, endIndex = UTF8_BOM_BYTES.size)
            body.get(out, UTF8_BOM_BYTES.size, body.remaining())
            return out
        }
        val encoded = charsetOf(charset).encode(text)
        val out = ByteArray(encoded.remaining())
        encoded.get(out)
        return out
    }

    /**
     * [TextCharset.UTF8_BOM] 单次转换：仅当字节段以 `EF BB BF` 开头时跳过这 3 字节，
     * 否则原样按 UTF-8 解码（不报错、不猜测其它 BOM）。
     */
    private fun decodeUtf8BomAt(bytes: ByteArray, offset: Int, length: Int, strict: Boolean): String? {
        val hasOwnBom = length >= UTF8_BOM_BYTES.size &&
            UTF8_BOM_BYTES.indices.all { index -> bytes[offset + index] == UTF8_BOM_BYTES[index] }
        val start = if (hasOwnBom) offset + UTF8_BOM_BYTES.size else offset
        val size = if (hasOwnBom) length - UTF8_BOM_BYTES.size else length
        return decodeAt(bytes, start, size, Charsets.UTF_8, strict)
    }

    /** 直接消费字节段（不 copyOfRange 整段）；严格/替换口径与旧 body 版本一致。 */
    private fun decodeAt(bytes: ByteArray, offset: Int, length: Int, charset: Charset, strict: Boolean): String? {
        val decoder = charset.newDecoder()
        if (strict) {
            decoder.onMalformedInput(CodingErrorAction.REPORT)
            decoder.onUnmappableCharacter(CodingErrorAction.REPORT)
        } else {
            decoder.onMalformedInput(CodingErrorAction.REPLACE)
            decoder.onUnmappableCharacter(CodingErrorAction.REPLACE)
        }
        return try {
            decoder.decode(ByteBuffer.wrap(bytes, offset, length)).toString()
        } catch (ignored: CharacterCodingException) {
            null
        }
    }

    /**
     * 每个枚举只解析一次（[lazy] 默认同步，端口单例下线程安全）；不在构造期 eager 解析，
     * 避免裁剪版 Android 缺某个 CJK 码页时连 UTF-8 路径也被拖垮。
     */
    private val charsetCache: Map<TextCharset, Lazy<Charset>> =
        TextCharset.entries.associateWith { enum -> lazy { resolveCharset(enum) } }

    private fun charsetOf(charset: TextCharset): Charset = charsetCache.getValue(charset).value

    /**
     * 枚举 → JDK 字符集。CJK 码页按「主名优先、不支持才退」的别名链解析，与旧
     * `LangCodec.firstSupportedCharset(primary, fallback)` 同语义；候选全不可用时抛
     * [IllegalArgumentException]，**不静默回退 UTF-8**（否则字节宽会悄悄算错）。
     */
    private fun resolveCharset(charset: TextCharset): Charset {
        val names = when (charset) {
            TextCharset.UTF8, TextCharset.UTF8_BOM -> listOf("UTF-8")
            TextCharset.UTF16_LE -> listOf(UTF16_LE_NAME)
            TextCharset.UTF16_BE -> listOf(UTF16_BE_NAME)
            TextCharset.UTF32_LE -> listOf(UTF32_LE_NAME)
            TextCharset.UTF32_BE -> listOf(UTF32_BE_NAME)
            TextCharset.CP932 -> listOf(CP932_PRIMARY, CP932_FALLBACK_MS932, CP932_FALLBACK_CP932)
            TextCharset.CP949 -> listOf(CP949_PRIMARY, CP949_FALLBACK)
            TextCharset.CP936 -> listOf(CP936_PRIMARY, CP936_FALLBACK)
            TextCharset.CP950 -> listOf(CP950_PRIMARY, CP950_FALLBACK)
        }
        val resolved = names.firstOrNull { Charset.isSupported(it) }
            ?: throw IllegalArgumentException("无可用字符集：$charset（候选名 $names）")
        return Charset.forName(resolved)
    }

    private companion object {
        const val UTF16_LE_NAME = "UTF-16LE"
        const val UTF16_BE_NAME = "UTF-16BE"
        const val UTF32_LE_NAME = "UTF-32LE"
        const val UTF32_BE_NAME = "UTF-32BE"

        // CP932：windows-31j（MS932 实测同值，覆盖 NEC/IBM 表外扩充）优先，再退 Windows 风格别名。
        const val CP932_PRIMARY = "windows-31j"
        const val CP932_FALLBACK_MS932 = "MS932"
        const val CP932_FALLBACK_CP932 = "Cp932"

        // CP949：x-windows-949 为规范名，Cp949 为 Windows 风格别名。
        const val CP949_PRIMARY = "x-windows-949"
        const val CP949_FALLBACK = "Cp949"

        // CP936：GBK 与 Cp936/windows-936 实测同值。
        const val CP936_PRIMARY = "GBK"
        const val CP936_FALLBACK = "Cp936"

        // CP950：Big5 为 CP950 超集（旧实现主名 Cp950、退 Big5；本轮按集成口径主名 Big5）。
        const val CP950_PRIMARY = "Big5"
        const val CP950_FALLBACK = "Cp950"

        /** UTF-8 BOM 三字节（由 U+FEFF 经 UTF-8 编码得到，避免手写魔数）。 */
        val UTF8_BOM_BYTES: ByteArray = "\uFEFF".toByteArray(Charsets.UTF_8)
    }
}
