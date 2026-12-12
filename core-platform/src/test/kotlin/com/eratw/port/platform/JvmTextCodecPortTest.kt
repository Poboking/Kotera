package com.eratw.port.platform

import com.eratw.port.platform.jvm.JvmTextCodecPort
import org.junit.jupiter.api.Test
import java.nio.charset.Charset
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JvmTextCodecPortTest {

    private val codec = JvmTextCodecPort()
    private val text = "テスト"

    @Test
    fun `CP932 往返`() {
        val encoded = codec.encode(text, TextCharset.CP932)
        assertEquals(text, codec.decodeStrict(encoded, 0, TextCharset.CP932))
    }

    @Test
    fun `UTF8 带 BOM 严格解码保留前导 U+FEFF（端口不再泛化剥 BOM）`() {
        val bytes = "\uFEFF".toByteArray(Charsets.UTF_8) + text.toByteArray(Charsets.UTF_8)
        val decoded = codec.decodeStrict(bytes, 0, TextCharset.UTF8)
        assertEquals("\uFEFF$text", decoded)
    }

    @Test
    fun `UTF8_BOM 带 BOM 严格解码剥除自身 BOM`() {
        val bytes = codec.encode(text, TextCharset.UTF8_BOM)
        val decoded = codec.decodeStrict(bytes, 0, TextCharset.UTF8_BOM)
        assertEquals(text, decoded)
        assertFalse(decoded!!.startsWith("\uFEFF"))
    }

    @Test
    fun `UTF8_BOM 不带 BOM 的字节按 UTF-8 原样解码`() {
        val plain = text.toByteArray(Charsets.UTF_8)
        assertEquals(text, codec.decodeStrict(plain, 0, TextCharset.UTF8_BOM))
    }

    @Test
    fun `UTF16 与 UTF32 带 BOM 从 offset 原样转换（端口不做泛化剥除）`() {
        // E7：端口不做通用 BOM 嗅剥，字节原样交给 JDK 解码器，期望值按 JDK 解码器实际行为算清：
        // - UTF-16LE/BE 的 JDK 解码器保留前导 U+FEFF（BOM 字节参与解码）；
        // - UTF-32LE/BE 的 JDK 显式端序解码器（sun.nio.cs.UTF_32）自身会吞掉规范 BOM，
        //   这是 JDK charset 解码器行为，不是本端口的泛化剥除（端口内无任何 stripBom）。
        val cases = listOf(
            Triple(TextCharset.UTF16_LE, "UTF-16LE", "\uFEFF$text"),
            Triple(TextCharset.UTF16_BE, "UTF-16BE", "\uFEFF$text"),
            Triple(TextCharset.UTF32_LE, "UTF-32LE", text),
            Triple(TextCharset.UTF32_BE, "UTF-32BE", text),
        )
        for ((charset, jvmName, expected) in cases) {
            val jvmCharset = Charset.forName(jvmName)
            val bytes = "\uFEFF".toByteArray(jvmCharset) + text.toByteArray(jvmCharset)
            val decoded = codec.decodeStrict(bytes, 0, charset)
            assertEquals(expected, decoded, "$charset 应从 offset 原样转换，端口不得自行剥 BOM")
        }
    }

    @Test
    fun `UTF8_BOM 写侧前置 EF BB BF 而 UTF8 不前置`() {
        val bomEncoded = codec.encode(text, TextCharset.UTF8_BOM)
        assertEquals(0xEF, bomEncoded[0].toInt() and 0xFF)
        assertEquals(0xBB, bomEncoded[1].toInt() and 0xFF)
        assertEquals(0xBF, bomEncoded[2].toInt() and 0xFF)

        val plain = codec.encode(text, TextCharset.UTF8)
        assertFalse(
            plain[0].toInt() and 0xFF == 0xEF &&
                plain[1].toInt() and 0xFF == 0xBB &&
                plain[2].toInt() and 0xFF == 0xBF,
            "UTF8 编码不得带 BOM",
        )
    }

    @Test
    fun `decode 从给定 offset 开始且不自行挪动`() {
        val encoded = codec.encode(text, TextCharset.UTF8)
        val prefixed = byteArrayOf(0xAA.toByte()) + encoded
        assertEquals(text, codec.decodeStrict(prefixed, 1, TextCharset.UTF8))
    }

    @Test
    fun `坏字节 strict 返回 null`() {
        assertNull(codec.decodeStrict(byteArrayOf(0xFF.toByte(), 0xFE.toByte()), 0, TextCharset.UTF8))
        assertNull(codec.decodeStrict(byteArrayOf(0xFF.toByte()), 0, TextCharset.CP932))
    }

    @Test
    fun `坏字节 lenient 替换为 U+FFFD`() {
        val decoded = codec.decodeLenient(byteArrayOf(0xFF.toByte(), 0xFE.toByte()), 0, TextCharset.UTF8)
        assertNotNull(decoded)
        assertTrue(decoded.contains('\uFFFD'))
    }

    @Test
    fun `全部字符集 encode-decode 往返`() {
        for (charset in TextCharset.entries) {
            val encoded = codec.encode(text, charset)
            assertEquals(text, codec.decodeStrict(encoded, 0, charset), "字符集 $charset 往返")
        }
    }
}
