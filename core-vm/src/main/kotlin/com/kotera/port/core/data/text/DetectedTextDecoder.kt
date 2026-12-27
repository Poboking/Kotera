package com.kotera.port.core.data.text

import com.kotera.port.core.proc.defaultTextCodecPort
import com.kotera.port.spi.TextCharset
import com.kotera.port.spi.TextCodecPort

/**
 * `EncodingHandler.DetectEncoding`（`EncodingHandler.cs:15-41`）的字节版解码移植，
 * 供 **不能碰 `java.nio.file`** 的 Android 宿主（minSdk 21）复用。
 *
 * 口径（与 `CsvLoader` 的私有分支逐条同源，`specs/verify-notes.md` §4.1）：
 * 1. 前 3 字节 `EF BB BF` → 跳过 BOM 严格 UTF-8（`:23-26`，`UTF8BOMEncoding` 带
 *    `throwOnInvalidBytes: true`）；
 * 2. 否则按 `StreamReader` 缺省 BOM 嗅探顺序 UTF-32LE / UTF-16LE / UTF-32BE / UTF-16BE
 *    宽松解码（这些编码无异常回退，坏字节替换，`:27`）；
 * 3. 否则整文件严格 UTF-8（`:33-35`）；
 * 4. 失败 → 严格 CP932（`:37-40`，`GetEncoding(932)` + ExceptionFallback，`:67-71`）；
 * 5. 仍失败 → null（原版 `File.ReadAllLines` 抛异常 → 上游跳过文件）。
 */
object DetectedTextDecoder {

    private const val UTF8_BOM_LENGTH = 3
    private const val UTF16_BOM_LENGTH = 2
    private const val UTF32_BOM_LENGTH = 4
    private const val BYTE_MASK = 0xFF
    private const val ZERO_BYTE = 0
    private const val BOM_UTF8_0 = 0xEF
    private const val BOM_UTF8_1 = 0xBB
    private const val BOM_UTF8_2 = 0xBF
    private const val BOM_UTF16LE_0 = 0xFF
    private const val BOM_UTF16LE_1 = 0xFE
    private const val BOM_UTF16BE_0 = 0xFE
    private const val BOM_UTF16BE_1 = 0xFF
    private const val BOM_FOURTH_INDEX = 3

    /** BOM 嗅探结果：[matched]=true 表示命中 BOM（此时 [text] 可能为 null，如 UTF-8 BOM 后坏字节）。 */
    private class BomMatch(val matched: Boolean, val text: String?)

    /**
     * 按 BOM 嗅探 + 严格 UTF-8 / CP932 回退解码；字符集转换一律经 [textCodec]，
     * BOM 判定本身留在本探测链（端口不做泛化剥 BOM，见 JvmTextCodecPort KDoc）。
     */
    fun decode(raw: ByteArray, textCodec: TextCodecPort = defaultTextCodecPort()): String? {
        val bom = decodeByBom(raw, textCodec)
        if (bom.matched) return bom.text
        val strictUtf8 = textCodec.decodeStrict(raw, 0, raw.size, TextCharset.UTF8)
        return strictUtf8 ?: textCodec.decodeStrict(raw, 0, raw.size, TextCharset.CP932)
    }

    private fun decodeByBom(raw: ByteArray, textCodec: TextCodecPort): BomMatch = when {
        isUtf8Bom(raw) ->
            BomMatch(true, textCodec.decodeStrict(raw, UTF8_BOM_LENGTH, raw.size - UTF8_BOM_LENGTH, TextCharset.UTF8))
        isUtf32LeBom(raw) ->
            BomMatch(true, textCodec.decodeLenient(raw, UTF32_BOM_LENGTH, TextCharset.UTF32_LE))
        isUtf16LeBom(raw) ->
            BomMatch(true, textCodec.decodeLenient(raw, UTF16_BOM_LENGTH, TextCharset.UTF16_LE))
        isUtf32BeBom(raw) ->
            BomMatch(true, textCodec.decodeLenient(raw, UTF32_BOM_LENGTH, TextCharset.UTF32_BE))
        isUtf16BeBom(raw) ->
            BomMatch(true, textCodec.decodeLenient(raw, UTF16_BOM_LENGTH, TextCharset.UTF16_BE))
        else -> BomMatch(false, null)
    }

    private fun isUtf8Bom(raw: ByteArray): Boolean =
        raw.size >= UTF8_BOM_LENGTH &&
            byteAt(raw, 0) == BOM_UTF8_0 && byteAt(raw, 1) == BOM_UTF8_1 && byteAt(raw, 2) == BOM_UTF8_2

    private fun isUtf32LeBom(raw: ByteArray): Boolean =
        raw.size >= UTF32_BOM_LENGTH &&
            byteAt(raw, 0) == BOM_UTF16LE_0 && byteAt(raw, 1) == BOM_UTF16LE_1 &&
            byteAt(raw, 2) == ZERO_BYTE && byteAt(raw, BOM_FOURTH_INDEX) == ZERO_BYTE

    private fun isUtf16LeBom(raw: ByteArray): Boolean =
        raw.size >= UTF16_BOM_LENGTH &&
            byteAt(raw, 0) == BOM_UTF16LE_0 && byteAt(raw, 1) == BOM_UTF16LE_1

    private fun isUtf32BeBom(raw: ByteArray): Boolean =
        raw.size >= UTF32_BOM_LENGTH &&
            byteAt(raw, 0) == ZERO_BYTE && byteAt(raw, 1) == ZERO_BYTE &&
            byteAt(raw, 2) == BOM_UTF16BE_0 && byteAt(raw, BOM_FOURTH_INDEX) == BOM_UTF16BE_1

    private fun isUtf16BeBom(raw: ByteArray): Boolean =
        raw.size >= UTF16_BOM_LENGTH &&
            byteAt(raw, 0) == BOM_UTF16BE_0 && byteAt(raw, 1) == BOM_UTF16BE_1

    private fun byteAt(raw: ByteArray, index: Int): Int = raw[index].toInt() and BYTE_MASK
}
