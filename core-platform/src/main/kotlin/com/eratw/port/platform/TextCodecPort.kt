package com.eratw.port.platform

/**
 * 文本字符集（CONTRACT-KMP-IOS-2 §2.2，§2.5 E6 增 [UTF8_BOM]）。
 *
 * [UTF8_BOM] 是**写侧 BOM 变体**：`encode` 恒前置 `EF BB BF`，`decodeStrict`/`decodeLenient`
 * 只认该编码自身的 BOM 前缀（有则跳过、无则按 UTF-8 处理，不报错不猜测）。
 * 它与「端口泛化嗅剥 BOM」无关——后者已按 §2.5 E7 删除，BOM 嗅探归探测链。
 */
enum class TextCharset { UTF8, UTF8_BOM, UTF16_LE, UTF16_BE, UTF32_LE, UTF32_BE, CP932 }

interface TextCodecPort {
    fun decodeStrict(bytes: ByteArray, offset: Int, charset: TextCharset): String?
    fun decodeLenient(bytes: ByteArray, offset: Int, charset: TextCharset): String?
    fun encode(text: String, charset: TextCharset): ByteArray
}
