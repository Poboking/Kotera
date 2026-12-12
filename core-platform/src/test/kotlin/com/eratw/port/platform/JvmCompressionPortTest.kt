package com.eratw.port.platform

import com.eratw.port.platform.jvm.JvmCompressionPort
import org.junit.jupiter.api.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class JvmCompressionPortTest {

    private val compression = JvmCompressionPort()

    @Test
    fun `gzip roundtrip`() {
        val data = "hello world ".repeat(100).toByteArray()
        val compressed = compression.gzipDeflate(data)
        assertContentEquals(data, compression.gzipInflate(compressed))
    }

    @Test
    fun `zlib roundtrip`() {
        val data = "hello zlib ".repeat(100).toByteArray()
        val compressed = compression.zlibDeflate(data, 6)
        assertContentEquals(data, compression.zlibInflate(compressed))
    }

    @Test
    fun `crc32 已知向量按无符号 32 位返 Long`() {
        // CRC-32/ISO-HDLC 标准校验向量 "123456789" = 0xCBF43926
        assertEquals(0xCBF43926L, compression.crc32("123456789".toByteArray(), 0, 9))
        assertEquals(0x352441C2L, compression.crc32("abc".toByteArray(), 0, 3))
        // 偏移与长度口径
        assertEquals(0x352441C2L, compression.crc32("xabc".toByteArray(), 1, 3))
    }
}
