package com.eratw.port.platform

import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/**
 * E3 ByteReader/ByteWriter 与 DataInputStream/DataOutputStream 双向逐字节对拍
 * （CONTRACT-KMP-IOS-2 §2.5 E3）。
 *
 * 覆盖 save 四文件实际用到的面：writeInt/writeLong/writeShort/writeByte/write(ByteArray)/
 * writeUTF（modified UTF-8），以及 readInt/readLong/readUnsignedShort/readUnsignedByte/
 * readFully/readUTF；另测 E4 所需的绝对偏移读与构造 offset。
 */
class ByteReaderWriterTest {

    private val sampleText = "テスト\u0000😀"

    @Test
    fun `ByteWriter 写出的字节可被 DataInputStream 读回`() {
        val writer = ByteWriter()
        writer.writeInt(0x12345678)
        writer.writeLong(0x1122334455667788L)
        writer.writeShort(0xABCD)
        writer.writeByte(0x7F)
        writer.writeBytes(byteArrayOf(1, 2, 3))
        writer.writeUTF(sampleText)

        val input = DataInputStream(ByteArrayInputStream(writer.toByteArray()))
        assertEquals(0x12345678, input.readInt())
        assertEquals(0x1122334455667788L, input.readLong())
        assertEquals(0xABCD, input.readUnsignedShort())
        assertEquals(0x7F, input.readUnsignedByte())
        val raw = ByteArray(3)
        input.readFully(raw)
        assertContentEquals(byteArrayOf(1, 2, 3), raw)
        assertEquals(sampleText, input.readUTF())
    }

    @Test
    fun `DataOutputStream 写出的字节可被 ByteReader 读回`() {
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use { out ->
            out.writeInt(0xDEADBEEF.toInt())
            out.writeLong(0x0102030405060708L)
            out.writeShort(0x1234)
            out.writeByte(0x55)
            out.write(byteArrayOf(9, 8, 7))
            out.writeUTF("abc\u0000日本語")
        }

        val reader = ByteReader(buffer.toByteArray())
        assertEquals(0xDEADBEEF.toInt(), reader.readInt())
        assertEquals(0x0102030405060708L, reader.readLong())
        assertEquals(0x1234, reader.readUnsignedShort())
        assertEquals(0x55, reader.readUnsignedByte())
        val raw = ByteArray(3)
        reader.readFully(raw)
        assertContentEquals(byteArrayOf(9, 8, 7), raw)
        assertEquals("abc\u0000日本語", reader.readUTF())
    }

    @Test
    fun `ByteWriter 与 DataOutputStream 同序列逐字节等价`() {
        val writer = ByteWriter()
        writer.writeInt(42)
        writer.writeLong(7L)
        writer.writeShort(3)
        writer.writeByte(1)
        writer.writeBytes(byteArrayOf(1, 2))
        writer.writeUTF("テスト")

        val reference = ByteArrayOutputStream()
        DataOutputStream(reference).use { out ->
            out.writeInt(42)
            out.writeLong(7L)
            out.writeShort(3)
            out.writeByte(1)
            out.write(byteArrayOf(1, 2))
            out.writeUTF("テスト")
        }

        assertContentEquals(reference.toByteArray(), writer.toByteArray())
    }

    @Test
    fun `绝对偏移读不移动游标且构造 offset 作为初始游标`() {
        val data = byteArrayOf(0, 0, 0, 42, 0x12, 0x34, 0xAA.toByte(), 0xBB.toByte())
        val reader = ByteReader(data)

        assertEquals(42, reader.readIntAt(0))
        assertContentEquals(byteArrayOf(0x12, 0x34), reader.readBytesAt(4, 2))
        assertEquals(0xAA, reader.readUnsignedByteAt(6))
        assertEquals(0, reader.position, "绝对偏移读不得移动相对游标")

        assertEquals(0, reader.readUnsignedByte(), "相对读从游标 0 开始")
        assertEquals(1, reader.position)

        val offsetReader = ByteReader(data, 4)
        assertEquals(0x1234, offsetReader.readUnsignedShort())
        assertEquals(6, offsetReader.position)
    }
}
