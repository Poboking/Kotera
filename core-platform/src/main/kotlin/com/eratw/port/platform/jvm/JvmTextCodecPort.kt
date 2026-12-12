package com.eratw.port.platform.jvm

import com.eratw.port.platform.TextCharset
import com.eratw.port.platform.TextCodecPort
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * [TextCodecPort] 的 JVM 实现（CONTRACT-KMP-IOS-2 §2.3，§2.5 E6/E7 修订）。
 *
 * - strict：坏字节抛 [CharacterCodingException] → 返回 null（对齐 .NET ExceptionFallback）；
 * - lenient：坏字节替换为 U+FFFD；
 * - CP932 走 JDK 的 windows-31j（MS932），覆盖游戏语料常用假名/汉字。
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

    override fun decodeStrict(bytes: ByteArray, offset: Int, charset: TextCharset): String? {
        require(offset in 0..bytes.size) { "offset 越界: $offset / ${bytes.size}" }
        val body = bytes.copyOfRange(offset, bytes.size)
        return when (charset) {
            TextCharset.UTF8_BOM -> decodeUtf8Bom(body, strict = true)
            else -> decode(body, charsetOf(charset), strict = true)
        }
    }

    override fun decodeLenient(bytes: ByteArray, offset: Int, charset: TextCharset): String? {
        require(offset in 0..bytes.size) { "offset 越界: $offset / ${bytes.size}" }
        val body = bytes.copyOfRange(offset, bytes.size)
        return when (charset) {
            TextCharset.UTF8_BOM -> decodeUtf8Bom(body, strict = false)
            else -> decode(body, charsetOf(charset), strict = false)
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
     * [TextCharset.UTF8_BOM] 单次转换：仅当 body 以 `EF BB BF` 开头时跳过这 3 字节，
     * 否则原样按 UTF-8 解码（不报错、不猜测其它 BOM）。
     */
    private fun decodeUtf8Bom(body: ByteArray, strict: Boolean): String? {
        val hasOwnBom = body.size >= UTF8_BOM_BYTES.size &&
            UTF8_BOM_BYTES.indices.all { index -> body[index] == UTF8_BOM_BYTES[index] }
        val payload = if (hasOwnBom) body.copyOfRange(UTF8_BOM_BYTES.size, body.size) else body
        return decode(payload, Charsets.UTF_8, strict)
    }

    private fun decode(body: ByteArray, charset: Charset, strict: Boolean): String? {
        val decoder = charset.newDecoder()
        if (strict) {
            decoder.onMalformedInput(CodingErrorAction.REPORT)
            decoder.onUnmappableCharacter(CodingErrorAction.REPORT)
        } else {
            decoder.onMalformedInput(CodingErrorAction.REPLACE)
            decoder.onUnmappableCharacter(CodingErrorAction.REPLACE)
        }
        return try {
            decoder.decode(ByteBuffer.wrap(body)).toString()
        } catch (ignored: CharacterCodingException) {
            null
        }
    }

    private fun charsetOf(charset: TextCharset): Charset = when (charset) {
        TextCharset.UTF8, TextCharset.UTF8_BOM -> Charsets.UTF_8
        TextCharset.UTF16_LE -> Charset.forName(UTF16_LE_NAME)
        TextCharset.UTF16_BE -> Charset.forName(UTF16_BE_NAME)
        TextCharset.UTF32_LE -> Charset.forName(UTF32_LE_NAME)
        TextCharset.UTF32_BE -> Charset.forName(UTF32_BE_NAME)
        TextCharset.CP932 -> Charset.forName(CP932_NAME)
    }

    private companion object {
        const val UTF16_LE_NAME = "UTF-16LE"
        const val UTF16_BE_NAME = "UTF-16BE"
        const val UTF32_LE_NAME = "UTF-32LE"
        const val UTF32_BE_NAME = "UTF-32BE"
        const val CP932_NAME = "windows-31j"

        /** UTF-8 BOM 三字节（由 U+FEFF 经 UTF-8 编码得到，避免手写魔数）。 */
        val UTF8_BOM_BYTES: ByteArray = "\uFEFF".toByteArray(Charsets.UTF_8)
    }
}
