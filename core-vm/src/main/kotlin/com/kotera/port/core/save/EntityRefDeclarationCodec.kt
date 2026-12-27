package com.kotera.port.core.save

import com.kotera.port.core.host.TextCase
import com.kotera.port.core.patch.DeclaredEntityRef
import com.kotera.port.core.patch.EntityRefScope
import com.kotera.port.core.proc.defaultTextCodecPort
import com.kotera.port.spi.ByteReader
import com.kotera.port.spi.ByteWriter
import com.kotera.port.spi.PortIoException
import com.kotera.port.spi.TextCharset
import com.kotera.port.spi.TextCodecPort

/** sidecar v3 的固定声明段：ERF3 + 版本 + 数量 + 有序（包、canonical 键、scope）。 */
object EntityRefDeclarationCodec {
    const val MAGIC: Int = 0x45524633
    const val VERSION: Int = 1
    const val MAX_BYTES: Int = 8 * 1024 * 1024
    const val MAX_ENTRIES: Int = 1 shl 20
    private const val MAX_NAME_BYTES: Int = 1024
    private const val MAX_KEY_BYTES: Int = 512

    /** ByteReader.checkRange 越界异常消息固定前缀；用于把读取截断与 require 校验失败区分开。 */
    private const val BYTE_READER_UNDERFLOW_PREFIX = "ByteReader 越界"

    fun encode(
        declarations: Collection<DeclaredEntityRef>,
        textCodec: TextCodecPort = defaultTextCodecPort(),
    ): ByteArray {
        require(declarations.size <= MAX_ENTRIES) { "entity-ref 声明数超容量：${declarations.size}" }
        val ordered = declarations.sortedWith(compareBy({ it.packageId }, { it.key }, { it.scope.ordinal }))
        val out = ByteWriter()
        out.writeInt(MAGIC)
        out.writeShort(VERSION)
        out.writeInt(ordered.size)
        var previous: DeclaredEntityRef? = null
        for (declaration in ordered) {
            validate(declaration)
            require(previous == null || compare(previous, declaration) < 0) { "entity-ref 声明重复或未严格排序" }
            previous = declaration
            writeText(out, declaration.packageId, MAX_NAME_BYTES, "packageId", textCodec)
            writeText(out, declaration.key, MAX_KEY_BYTES, "canonical key", textCodec)
            out.writeByte(declaration.scope.ordinal)
        }
        val bytes = out.toByteArray()
        require(bytes.size <= MAX_BYTES) { "entity-ref 声明段超容量：${bytes.size}" }
        return bytes
    }

    fun decode(
        bytes: ByteArray,
        textCodec: TextCodecPort = defaultTextCodecPort(),
    ): List<DeclaredEntityRef> = try {
        decodeValidated(bytes, textCodec)
    } catch (e: IllegalArgumentException) {
        // ByteReader 越界（读取截断）与 require 校验失败同为 IAE；只把读取越界翻成「被截断」，
        // 魔数 / 版本 / 排序 / 容量等校验失败保留原文案原样上抛。
        if (e.message?.startsWith(BYTE_READER_UNDERFLOW_PREFIX) == true) {
            throw IllegalArgumentException("entity-ref 声明段被截断", e)
        }
        throw e
    }

    private fun decodeValidated(bytes: ByteArray, textCodec: TextCodecPort): List<DeclaredEntityRef> {
        require(bytes.size in 10..MAX_BYTES) { "entity-ref 声明段长度越界：${bytes.size}" }
        val input = ByteReader(bytes)
        require(input.readInt() == MAGIC) { "entity-ref 声明段魔数不符" }
        require(input.readUnsignedShort() == VERSION) { "entity-ref 声明段版本不支持" }
        val count = input.readInt()
        require(count in 0..MAX_ENTRIES) { "entity-ref 声明数越界：$count" }
        val result = ArrayList<DeclaredEntityRef>(count)
        var previous: DeclaredEntityRef? = null
        repeat(count) {
            val packageId = readText(input, MAX_NAME_BYTES, "packageId", textCodec)
            val key = readText(input, MAX_KEY_BYTES, "canonical key", textCodec)
            val code = input.readUnsignedByte()
            require(code < EntityRefScope.entries.size) { "entity-ref scope 编码非法：$code" }
            val declaration = DeclaredEntityRef(packageId, key, EntityRefScope.entries[code])
            validate(declaration)
            require(previous == null || compare(previous, declaration) < 0) {
                "entity-ref 声明重复或排序错误：$packageId/$key"
            }
            previous = declaration
            result += declaration
        }
        require(input.remaining == 0) { "entity-ref 声明段尾部多余字节" }
        return result
    }

    private fun validate(declaration: DeclaredEntityRef) {
        require(declaration.packageId.isNotEmpty()) { "entity-ref packageId 为空" }
        require(declaration.key.isNotEmpty() && declaration.key == TextCase.upper(declaration.key)) {
            "entity-ref key 不是 canonical 形：${declaration.key}"
        }
        require(declaration.key.trim() == declaration.key) { "entity-ref key 含首尾空白：${declaration.key}" }
    }

    private fun compare(a: DeclaredEntityRef, b: DeclaredEntityRef): Int {
        val pkg = a.packageId.compareTo(b.packageId)
        if (pkg != 0) return pkg
        val key = a.key.compareTo(b.key)
        return if (key != 0) key else a.scope.ordinal.compareTo(b.scope.ordinal)
    }

    private fun writeText(out: ByteWriter, text: String, cap: Int, what: String, textCodec: TextCodecPort) {
        val bytes = strictEncode(text, what, textCodec)
        require(bytes.size <= cap) { "$what 超容量：${bytes.size}" }
        out.writeInt(bytes.size)
        out.writeBytes(bytes)
    }

    private fun readText(input: ByteReader, cap: Int, what: String, textCodec: TextCodecPort): String {
        val length = input.readInt()
        require(length in 1..cap) { "$what 长度越界：$length" }
        require(length <= input.remaining) { "$what 长度超出剩余字节：$length" }
        val bytes = ByteArray(length)
        input.readFully(bytes)
        return strictDecode(bytes, what, textCodec)
    }

    private fun strictEncode(text: String, what: String, textCodec: TextCodecPort): ByteArray =
        try {
            textCodec.encodeOrThrow(text, TextCharset.UTF8)
        } catch (e: PortIoException) {
            throw IllegalArgumentException("$what 不是合法 UTF-8 文本", e)
        }

    private fun strictDecode(bytes: ByteArray, what: String, textCodec: TextCodecPort): String =
        try {
            textCodec.decodeStrictOrThrow(bytes, 0, bytes.size, TextCharset.UTF8)
        } catch (e: PortIoException) {
            throw IllegalArgumentException("$what 不是合法 UTF-8", e)
        }
}
