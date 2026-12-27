package com.kotera.port.core.loader

import com.kotera.port.core.expr.IntLiteral
import com.kotera.port.core.expr.StrLiteral
import com.kotera.port.core.nativevm.NativeBootMetaBridge
import com.kotera.port.core.proc.FuncMeta
import com.kotera.port.core.vars.DimParseConfig
import com.kotera.port.core.vars.DimSpec
import com.kotera.port.spi.PortIoException
import com.kotera.port.spi.PortIoKind
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** WAVE-18 oom-meta-stream：流式字符源（跨 64 KiB 分块、CJK 跨块、签名尾段）语义逐位一致闸。 */
class BootMetaStreamTest {

    private fun bigMeta(): BootMetadata {
        // 非周期 3 字节 CJK（周期 15 字节）：避免跨块残余与下一块头部字节巧合相同而漏检。
        val huge = "帕琪咲夜美".repeat(18_000) // 90,000 字符 / 270,000 UTF-8 字节 > 4 个 64 KiB 分块
        return BootMetadata(
            labels = mapOf("KEY1" to mapOf("L1" to 0, "L2" to 5)),
            dataSections = mapOf(
                1 to listOf(
                    listOf(IntLiteral(7L, 1, 2), StrLiteral("表", 3, 4)),
                    listOf(StrLiteral("第二组", 5, 6)),
                ),
            ),
            globalDims = listOf(BootMetadata.RawDim("#DIM 全局, 10", "SRC/公共.ERB", 1)),
            privateDims = listOf(
                BootMetadata.PrivateDim(
                    "KEY1",
                    DimSpec(
                        name = "局部",
                        isStr = false,
                        dims = intArrayOf(2, 3),
                        isConst = false,
                        isGlobal = false,
                        isStatic = true,
                        isPrivate = true,
                        defaultsInt = longArrayOf(1, 2, 3, 4, 5, 6),
                    ),
                ),
            ),
            functions = listOf(
                FuncMeta(
                    index = 0,
                    key = "KEY1",
                    name = "函数一",
                    isEvent = true,
                    isMethod = true,
                    argIntCount = 1,
                    argStrCount = 2,
                    localSize = 10,
                    localsSize = 20,
                    floatLocalSize = 4,
                    returnsStr = false,
                    returnsFloat = false,
                    defIndex = 1,
                    position = "SRC/主.ERB:12",
                ),
            ),
            fileByKey = mapOf("KEY1" to "SRC/主.ERB"),
            dimParseConfig = DimParseConfig(
                macros = mapOf("BIG" to huge, "SMALL" to "值"),
                intConstants = mapOf("C" to 42L),
                strConstants = mapOf("S" to "字符串常量"),
            ),
            loadWarnings = listOf(BootMetadata.LoadWarning("SRC/主.ERB", 7, "告警")),
            paramDefaults = mapOf("KEY1" to listOf(IntLiteral(3L, 1, 1), StrLiteral("默认", 1, 2), null)),
            methodTypes = mapOf("KEY1" to BootMetadata.MethodType.INT),
        )
    }

    private fun readKotlin(path: Path): BootMetadata {
        val prev = NativeBootMetaBridge.forceKotlinForTest
        NativeBootMetaBridge.forceKotlinForTest = true
        try {
            return BootMetadata.read(path.toString())
        } finally {
            NativeBootMetaBridge.forceKotlinForTest = prev
        }
    }

    private fun withTempMeta(bytes: ByteArray, block: (Path) -> Unit) {
        val path = Files.createTempFile("kotera-meta-stream-", ".meta")
        try {
            Files.write(path, bytes)
            block(path)
        } finally {
            Files.deleteIfExists(path)
        }
    }

    private fun isThreeByteUtf8Lead(b: Byte): Boolean {
        val v = b.toInt() and 0xFF
        return v in 0xE0..0xEF
    }

    private fun assertSameModel(expected: BootMetadata, actual: BootMetadata) {
        assertEquals(expected.encodeText(), actual.encodeText(), "encodeText 必须逐字节一致")
        assertEquals(expected.labels, actual.labels)
        assertEquals(expected.dataSections, actual.dataSections)
        assertEquals(expected.globalDims, actual.globalDims)
        assertEquals(expected.functions, actual.functions)
        assertEquals(expected.fileByKey, actual.fileByKey)
        assertEquals(expected.dimParseConfig.macros, actual.dimParseConfig.macros)
        assertEquals(expected.dimParseConfig.intConstants, actual.dimParseConfig.intConstants)
        assertEquals(expected.dimParseConfig.strConstants, actual.dimParseConfig.strConstants)
        assertEquals(expected.loadWarnings, actual.loadWarnings)
        assertEquals(expected.paramDefaults, actual.paramDefaults)
        assertEquals(expected.methodTypes, actual.methodTypes)
        assertEquals(expected.engineTag, actual.engineTag)
        assertEquals(expected.programSha256, actual.programSha256)
        assertEquals(expected.privateDims.size, actual.privateDims.size)
        for (i in expected.privateDims.indices) {
            val e = expected.privateDims[i]
            val a = actual.privateDims[i]
            assertEquals(e.functionKey, a.functionKey)
            assertEquals(e.spec.name, a.spec.name)
            assertEquals(e.spec.dims.toList(), a.spec.dims.toList())
            assertEquals(e.spec.isStr, a.spec.isStr)
            assertEquals(e.spec.isConst, a.spec.isConst)
            assertEquals(e.spec.isGlobal, a.spec.isGlobal)
            assertEquals(e.spec.isPrivate, a.spec.isPrivate)
            assertEquals(e.spec.defaultsInt?.toList(), a.spec.defaultsInt?.toList())
            assertEquals(e.spec.defaultsStr, a.spec.defaultsStr)
        }
    }

    @Test
    fun `大侧车跨多个 64KiB 分块且 CJK 跨块时 read 与 parse 逐字段一致`() {
        val meta = bigMeta()
        val text = meta.encodeText()
        val bytes = text.toByteArray(Charsets.UTF_8)
        assertTrue(bytes.size > 3 * 64 * 1024, "合成侧车应跨至少 3 个 64 KiB 分块，实际 ${bytes.size} B")
        var splitCjk = 0
        var boundary = 64 * 1024
        while (boundary < bytes.size) {
            if ((bytes[boundary].toInt() and 0xC0) == 0x80) splitCjk++
            boundary += 64 * 1024
        }
        assertTrue(splitCjk > 0, "合成侧车应含落在多字节字符内部的 64 KiB 分块边界")
        withTempMeta(bytes) { path ->
            val read = readKotlin(path)
            val parsed = BootMetadata.parse(text)
            assertSameModel(meta, read)
            assertSameModel(parsed, read)
        }
    }

    @Test
    fun `CRLF 换行与尾部 signatures 旁路块下 read 与写出文本一致`() {
        val meta = BootMetadata(
            labels = mapOf("KEY1" to mapOf("L1" to 3)),
            globalDims = listOf(BootMetadata.RawDim("#DIM X, 2", "A.ERB", 1)),
            fileByKey = mapOf("KEY1" to "A.ERB"),
            functions = listOf(FuncMeta(index = 0, key = "KEY1", name = "ENTRY", position = "A.ERB:1")),
        )
        val crlf = meta.encodeText().replace("\n", "\r\n")
        val withTail = crlf + "signatures 2\r\n" +
            "signature \"KEY1\" \"abc\"\r\n" +
            "signature \"KEY1\" \"def\"\r\n"
        withTempMeta(withTail.toByteArray(Charsets.UTF_8)) { path ->
            val read = readKotlin(path)
            assertSameModel(meta, read)
        }
        val lfWithTail = meta.encodeText() + "signatures 1\n" + "signature \"KEY1\" \"abc\"\n"
        withTempMeta(lfWithTail.toByteArray(Charsets.UTF_8)) { path ->
            assertSameModel(meta, readKotlin(path))
        }
    }

    @Test
    fun `非法 UTF-8 在后续分块与块尾截断均按 INVALID_ENCODING 拒绝`() {
        val meta = bigMeta()
        val bytes = meta.encodeText().toByteArray(Charsets.UTF_8)
        val mutated = bytes.copyOf().also { it[64 * 1024 + 17] = 0xFF.toByte() }
        withTempMeta(mutated) { path ->
            val ex = runCatching { readKotlin(path) }.exceptionOrNull()
            assertTrue(ex is BootMetaFormatException, "应为 BootMetaFormatException，实为 $ex")
            assertTrue(ex.message!!.contains("严格 UTF-8 解码失败"), "文案应含严格 UTF-8 解码失败: ${ex.message}")
            val cause = ex.cause
            assertTrue(cause is PortIoException && cause.kind == PortIoKind.INVALID_ENCODING, "cause 应为 INVALID_ENCODING: $cause")
        }
        // 在第二块截断于某个 3 字节 CJK 首字节之后（缺后续续字节），必须判坏而非静默丢弃。
        var cut = 64 * 1024
        while (cut < bytes.size && !isThreeByteUtf8Lead(bytes[cut])) cut++
        assertTrue(cut < bytes.size, "应能找到多字节字符的首字节位置")
        val truncated = bytes.copyOfRange(0, cut + 1)
        withTempMeta(truncated) { path ->
            val ex = runCatching { readKotlin(path) }.exceptionOrNull()
            assertNotNull(ex)
            assertTrue(ex is BootMetaFormatException, "应为 BootMetaFormatException，实为 $ex")
            assertTrue(ex.message!!.contains("严格 UTF-8 解码失败"), "文案应含严格 UTF-8 解码失败: ${ex.message}")
            val cause = ex.cause
            assertTrue(cause is PortIoException && cause.kind == PortIoKind.INVALID_ENCODING, "cause 应为 INVALID_ENCODING: $cause")
        }
    }

    @Test
    fun `空 labelset 共享同一空表实例且往返逐字节一致`() {
        val meta = BootMetadata(
            labels = mapOf("KEY1" to emptyMap(), "KEY2" to emptyMap(), "KEY3" to mapOf("L1" to 3)),
            functions = listOf(
                FuncMeta(index = 0, key = "KEY1", name = "F1", position = "A.ERB:1"),
                FuncMeta(index = 1, key = "KEY2", name = "F2", position = "A.ERB:2"),
                FuncMeta(index = 2, key = "KEY3", name = "F3", position = "A.ERB:3"),
            ),
        )
        val text = meta.encodeText()
        val parsed = BootMetadata.parse(text)
        assertEquals(meta.labels, parsed.labels)
        assertTrue(parsed.labels.getValue("KEY1").isEmpty())
        assertSame(parsed.labels.getValue("KEY1"), parsed.labels.getValue("KEY2"), "空 labelset 应共享同一空表")
        assertEquals(3, parsed.labels.getValue("KEY3")["L1"])
        assertEquals(text, parsed.encodeText())
        withTempMeta(text.toByteArray(Charsets.UTF_8)) { path ->
            val read = readKotlin(path)
            assertEquals(meta.labels, read.labels)
            assertTrue(read.labels.getValue("KEY1").isEmpty())
            assertSame(read.labels.getValue("KEY1"), read.labels.getValue("KEY2"), "read 路径同样共享空表")
            assertEquals(3, read.labels.getValue("KEY3")["L1"])
            assertEquals(text, read.encodeText())
        }
    }
}
