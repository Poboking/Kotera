package com.kotera.port.spi

/**
 * 文本字符集（CONTRACT-KMP-IOS-2 §2.2，§2.5 E6 增 [UTF8_BOM]）。
 *
 * [UTF8_BOM] 是**写侧 BOM 变体**：`encode` 恒前置 `EF BB BF`，`decodeStrict`/`decodeLenient`
 * 只认该编码自身的 BOM 前缀（有则跳过、无则按 UTF-8 处理，不报错不猜测）。
 * 它与「端口泛化嗅剥 BOM」无关——后者已按 §2.5 E7 删除，BOM 嗅探归探测链。
 */
/**
 * 文本字符集。CP932/CP949/CP936/CP950 为界面语言码页（STRLEN 字节宽一族，见 core-vm
 * `LangCodec`）；JVM 侧的别名回退链由 `JvmTextCodecPort` 统一解析，common 侧只认枚举符号。
 */
enum class TextCharset { UTF8, UTF8_BOM, UTF16_LE, UTF16_BE, UTF32_LE, UTF32_BE, CP932, CP949, CP936, CP950 }

interface TextCodecPort {
    /**
     * 严格解码 `bytes[offset..bytes.size)`（旧整组重载，P1 才迁到段版本）。
     *
     * 默认委托 [decodeStrict] 的段重载，长度取 `bytes.size - offset`；实现方只需覆写段版本。
     */
    fun decodeStrict(bytes: ByteArray, offset: Int, charset: TextCharset): String? =
        decodeStrict(bytes, offset, bytes.size - offset, charset)

    /**
     * 严格解码字节段 `bytes[offset, offset + length)`（CONTRACT-KMP-IOS-2 §2.5 E8）。
     *
     * 坏字节返回 `null`（对齐 .NET `DecoderFallback.ExceptionFallback`），**不许抛**；
     * 段越界（`offset < 0` / `length < 0` / `offset + length > bytes.size`）属契约违背，
     * 由实现抛 `IllegalArgumentException`。
     */
    fun decodeStrict(bytes: ByteArray, offset: Int, length: Int, charset: TextCharset): String?

    /**
     * 严格 UTF-8 解码字节段 `bytes[offset, offset + length)` 直接写入调用方缓冲 `out`（additive）。
     *
     * 设计给流式解码热路径复用输出缓冲：写入 `out[0, n)` 并返回字符数 n；坏字节返回 `-1`
     * （不抛，口径同 [decodeStrict] 返回 null）。UTF-8 最坏 1 字节 → 1 字符（4 字节代理对
     * → 2 字符），故调用方须保证 `out.size >= length`；段越界由实现抛 `IllegalArgumentException`。
     * 失败时 `out` 内容未定义。
     *
     * 默认实现委托 [decodeStrict] 再拷贝字符；JVM 侧覆写为零中间 String 的直接解码。
     */
    fun decodeUtf8StrictInto(bytes: ByteArray, offset: Int, length: Int, out: CharArray): Int {
        require(offset >= 0 && length >= 0 && offset + length <= bytes.size) {
            "decodeUtf8StrictInto 段越界: offset=$offset length=$length size=${bytes.size}"
        }
        require(out.size >= length) {
            "decodeUtf8StrictInto 输出缓冲不足: out=${out.size} length=$length"
        }
        val decoded = decodeStrict(bytes, offset, length, TextCharset.UTF8) ?: return -1
        decoded.toCharArray(out, 0, 0, decoded.length)
        return decoded.length
    }

    fun decodeLenient(bytes: ByteArray, offset: Int, charset: TextCharset): String?
    fun encode(text: String, charset: TextCharset): ByteArray

    /**
     * 严格解码字节段 `bytes[offset, offset + length)`；坏字节抛 [PortIoException]
     * （kind = [PortIoKind.INVALID_ENCODING]），**不返回 null**。
     *
     * 默认实现委托 [decodeStrict]（其返回 null 即坏字节）；段越界仍由 [decodeStrict]
     * 的契约抛 `IllegalArgumentException`。需要保留底层解码异常 cause 的 JVM 实现可覆写。
     */
    fun decodeStrictOrThrow(bytes: ByteArray, offset: Int, length: Int, charset: TextCharset): String {
        val decoded = decodeStrict(bytes, offset, length, charset)
        if (decoded == null) {
            throw PortIoException(
                "严格解码失败：$charset @$offset+$length",
                PortIoKind.INVALID_ENCODING,
            )
        }
        return decoded
    }

    /** 严格解码 `bytes[offset..bytes.size)`（旧整组重载，默认委托段版本）。 */
    fun decodeStrictOrThrow(bytes: ByteArray, offset: Int, charset: TextCharset): String =
        decodeStrictOrThrow(bytes, offset, bytes.size - offset, charset)

    /**
     * 严格编码文本；遇到不可映射字符或孤立代理对抛 [PortIoException]
     * （kind = [PortIoKind.INVALID_ENCODING]）。返回字节与 [encode] 同字符集口径。
     */
    fun encodeOrThrow(text: String, charset: TextCharset): ByteArray
}
