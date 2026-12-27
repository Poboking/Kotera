package com.kotera.port.core.mod

import com.kotera.port.core.code.CodeBuilder
import com.kotera.port.core.code.Opcode
import com.kotera.port.core.code.Program
import com.kotera.port.core.code.SlotAddr
import com.kotera.port.core.proc.FuncMeta
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Paths
import java.security.MessageDigest
import java.util.zip.Deflater
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * EMBED v2（`.erbm` 内嵌资源段）的段面测试矩阵（DESIGN-ERBM-RESOURCES §6 的 T1–T17）：
 *
 * - ErbResourceSectionTest：T1 roundtrip / T2 全过零 WARN / T3 v2 无段走磁盘通道 /
 *   T4 v1 全字段读回 / T5 v1 翻字节判 red / T6 段内改不重封摘要炸（反向证明④）/
 *   T7 体区破形（反向证明③）/ T8 域界；
 * - ErbResourceGateTest：T9 四类闸双侧 / T11 非法名两相位与串表破形 / T17 判据分工双负控；
 * - ErbResourceRuntimeTest：T10 取件后可删容器 / T12 常驻实测 / T14 槽散列 /
 *   T15 建桶 probe 实测 / T16 size 首趟缓存。
 *
 * 字节游标全部相对「无段 v2 容器」的 body 长度（段紧跟签名记录区之后）；夹具与
 * ErbModuleContainerTest 同源（CodeBuilder 真编译，载体字节只从 encode 来）。
 */

// ------------------------------------------------------------------
// 顶层夹具（不进测试类：detekt TooManyFunctions 只数类内函数）
// ------------------------------------------------------------------

private const val EMBED_PKG = "com.example.embed"
private const val DIGEST_BYTES = 32
private const val VERSION_VALUE_AT = 6
private const val R0_BYTES = 4
private const val TABLE_HEAD_BYTES = 8
private const val TABLE_OFFSET_ENTRY_BYTES = 4

/** R1 记录内字段偏移（相对记录头；reserved 8B = 36..43，[0]=method）。 */
private const val REC_NAME_ID_AT = 0
private const val REC_SHA16_AT = 4
private const val REC_ABS_OFF_AT = 20
private const val REC_LEN_AT = 28
private const val REC_METHOD_AT = 36
private const val REC_RESERVED1_AT = 37

/** R2 串表头内偏移。 */
private const val TABLE_COUNT_AT = 0
private const val TABLE_DATALEN_AT = 4

private const val NAME_A = "res/a.png"
private const val NAME_B = "res/b.dat"
private const val NAME_C = "图片/图标.png"
private const val RESOURCE_COUNT = 3
private const val SMALL_ENTRY_BYTES = 64
private const val DEFLATE_ENTRY_BYTES = 4096
private const val CJK_ENTRY_BYTES = 32
private const val ONE_MIB = 1024 * 1024
private const val SHA16_LEN = 16
private const val RESERVED_TAIL_LEN = 6

private fun reseal(body: ByteArray): ByteArray =
    body + MessageDigest.getInstance("SHA-256").digest(body)

private fun bodyOf(encoded: ByteArray): ByteArray =
    encoded.copyOfRange(0, encoded.size - DIGEST_BYTES)

private fun deterministicBytes(n: Int, seed: Int): ByteArray =
    ByteArray(n) { i -> ((i * 31 + seed * 17) and 0xFF).toByte() }

private fun zeroBaseProgram(): Program {
    val b = CodeBuilder()
    val entry = b.declareFunction("ENTRY", b.here(), arity = 0, slotCount = 1)
    b.emit(Opcode._RET, SlotAddr.NONE, 0, 0, 0)
    return b.build(entry)
}

private fun singleMeta(): List<FuncMeta> =
    listOf(FuncMeta(index = 0, key = "ENTRY", position = "MOD.ERB:1"))

private fun embedModule(resources: ErbResourceIndex? = null): ErbModuleContainer.ErbModule =
    ErbModuleContainer.ErbModule(
        packageId = EMBED_PKG,
        allowSuperCalls = true,
        program = zeroBaseProgram(),
        functions = singleMeta(),
        signatures = linkedMapOf("ENTRY" to "fp-entry"),
        resources = resources,
    )

private fun inputs3(): List<ErbResourceInput> = listOf(
    ErbResourceInput(NAME_A, deterministicBytes(SMALL_ENTRY_BYTES, 1)),
    ErbResourceInput(NAME_B, deterministicBytes(DEFLATE_ENTRY_BYTES, 2), deflate = true),
    ErbResourceInput(NAME_C, deterministicBytes(CJK_ENTRY_BYTES, 3)),
)

private fun pack3(): ErbResourceIndex = ErbResourceSection.pack(EMBED_PKG, inputs3())

private fun encodedWithResources(): ByteArray =
    ErbModuleContainer.encode(embedModule(pack3()))

private fun encodedNoResources(): ByteArray = ErbModuleContainer.encode(embedModule())

/** 段起始偏移 = 无段容器 body 长度（段紧跟签名记录区之后）。 */
private fun sectionStartOf(encoded: ByteArray): Int = bodyOf(encoded).size

/** R1 第 rec 条记录的 fieldAt 字段在容器内的绝对偏移。 */
private fun recAt(sectionStart: Int, rec: Int, fieldAt: Int): Int =
    sectionStart + R0_BYTES + rec * ErbResourceSection.RECORD_BYTES + fieldAt

/** R2 串表头在容器内的绝对偏移（相对 TABLE_COUNT_AT / TABLE_DATALEN_AT 取字段）。 */
private fun tableAt(sectionStart: Int, count: Int): Int =
    sectionStart + R0_BYTES + count * ErbResourceSection.RECORD_BYTES

/** R3 资源体区起点（写侧布局：R0 + R1 + R2 之后）。 */
private fun r3At(sectionStart: Int, count: Int, names: List<String>): Int =
    tableAt(sectionStart, count) + TABLE_HEAD_BYTES + TABLE_OFFSET_ENTRY_BYTES * (count + 1) +
        names.sumOf { it.toByteArray(StandardCharsets.UTF_8).size }

/** 大端写 int 进 body（坏档夹具用）。 */
private fun putInt(body: ByteArray, at: Int, value: Int) {
    for (k in 0 until INT_BYTES) body[at + k] = (value ushr ((INT_BYTES - 1 - k) * BITS_PER_BYTE)).toByte()
}

private const val INT_BYTES = 4
private const val BITS_PER_BYTE = 8
private const val ABS_OFF_BYTES = 8

/** 手拼段的逐记录字段束（坏档夹具参数；布局与 ErbResourceSection.write 同序）。 */
private class CraftRecords(
    val stored: List<ByteArray>,
    val methods: List<Int>,
    val sha16s: List<ByteArray>,
    val crcs: List<Int>,
)

/** 手拼段的显式字段束（坏档夹具参数；布局与 ErbResourceSection.write 同序）。 */
private class CraftSpec(
    val names: List<String>,
    val nameIds: List<Int>,
    val records: CraftRecords,
    val absOffAllAtBodies: Boolean = false,
)

/** 手拼 v2 资源段容器：字段全显式（坏档夹具；布局与 ErbResourceSection.write 同序）。 */
private fun craftContainer(spec: CraftSpec): ByteArray {
    val base = bodyOf(encodedNoResources())
    val sectionStart = base.size
    val count = spec.names.size
    val encodedNames = spec.names.map { it.toByteArray(StandardCharsets.UTF_8) }
    val dataLen = encodedNames.sumOf { it.size }
    val r2Len = TABLE_HEAD_BYTES + TABLE_OFFSET_ENTRY_BYTES * (count + 1) + dataLen
    val bodiesStart = sectionStart + R0_BYTES + ErbResourceSection.RECORD_BYTES * count + r2Len
    val out = ByteArrayOutputStream()
    val dout = DataOutputStream(out)
    dout.writeInt(count)
    var cursor = 0
    for (i in 0 until count) {
        dout.writeInt(spec.nameIds[i])
        dout.write(spec.records.sha16s[i])
        val natural = bodiesStart.toLong() + cursor
        dout.writeLong(if (spec.absOffAllAtBodies) bodiesStart.toLong() else natural)
        dout.writeInt(spec.records.stored[i].size)
        dout.writeInt(spec.records.crcs[i])
        dout.writeByte(spec.records.methods[i])
        dout.writeByte(0) // reserved[1] = 0（手拼面不造保留位坏档；T8 用真容器字节位翻转钉）
        dout.write(ByteArray(RESERVED_TAIL_LEN))
        cursor += spec.records.stored[i].size
    }
    dout.writeInt(count)
    dout.writeInt(dataLen)
    var off = 0
    for (b in encodedNames) {
        dout.writeInt(off)
        off += b.size
    }
    dout.writeInt(off)
    for (b in encodedNames) dout.write(b)
    for (b in spec.records.stored) dout.write(b)
    dout.flush()
    return reseal(base + out.toByteArray())
}

/** zlib 头 deflate（对照 T17c：raw nowrap 解不开它，且不许回退 stored）。 */
private fun zlibDeflate(plain: ByteArray): ByteArray {
    val deflater = Deflater()
    deflater.setInput(plain)
    deflater.finish()
    val out = ByteArrayOutputStream()
    val buf = ByteArray(SCRATCH_LEN)
    while (!deflater.finished()) {
        val n = deflater.deflate(buf)
        out.write(buf, 0, n)
    }
    deflater.end()
    return out.toByteArray()
}

private const val SCRATCH_LEN = 8192

private fun assertGate(block: () -> Unit, mark: String) {
    val e = assertFailsWith<IllegalArgumentException>(block = block)
    assertTrue(e.message!!.contains(mark), "期望含「$mark」，实际: ${e.message}")
}

internal fun assertTrueNotNull(value: ErbResourceIndex?, message: String): ErbResourceIndex {
    assertTrue(value != null, message)
    return value!!
}

// ------------------------------------------------------------------
// T1–T8（段面与容器面）
// ------------------------------------------------------------------

class ErbResourceSectionTest {

    @Test
    fun `T1 v2往返三种资源open逐字节等于原字节`() {
        val encoded = ErbModuleContainer.encode(embedModule(pack3()))
        val decoded = ErbModuleContainer.decode(encoded)
        val index = assertTrueNotNull(decoded.resources, "v2 带段容器 decode 必须产出资源索引")
        assertEquals(listOf(NAME_A, NAME_B, NAME_C).sorted(), index.keys(), "keys 升序")
        for (input in inputs3()) {
            assertTrue(index.exists(input.name), "exists: ${input.name}")
            assertContentEquals(input.bytes, index.open(input.name), "open 逐字节：${input.name}")
        }
        assertEquals(SMALL_ENTRY_BYTES.toLong(), index.size(NAME_A), "stored size 直取记录")
        assertContentEquals(encoded, ErbModuleContainer.encode(decoded), "decode→encode 逐字节")
    }

    @Test
    fun `T2 正常包逐条校验全过keys_size_exists一致零WARN`() {
        val warns = mutableListOf<String>()
        val root = Files.createTempDirectory("embed-t2").toFile()
        try {
            val store = ModResourceStore(rt2Dir = root, logSink = { warns += it })
            store.attachEmbeddedResources(ErbModuleContainer.decode(encodedWithResources()))
            val api = store.apiFor(EMBED_PKG)
            for (name in listOf(NAME_A, NAME_B, NAME_C)) {
                assertTrue(api.exists(name), "exists: $name")
                assertTrue(api.size(name) != null, "size: $name")
                assertContentEquals(
                    inputs3().first { it.name == name }.bytes,
                    api.open(name),
                    "open: $name",
                )
            }
            assertEquals(RESOURCE_COUNT, api.keys().size)
            assertNull(api.open("res/missing.png"), "缺条目 = null（取件期，不是装载期错误）")
            assertFalse(api.exists("res/missing.png"))
            assertTrue(warns.isEmpty(), "正常包零 WARN，实际：$warns")
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `T3 v2无段decode成_资源面走assets通道`() {
        val root = Files.createTempDirectory("embed-t3").toFile()
        try {
            val decoded = ErbModuleContainer.decode(encodedNoResources())
            assertNull(decoded.resources, "v2 无段 decode 资源索引必须为 null")
            val store = ModResourceStore(rt2Dir = root)
            store.attachEmbeddedResources(decoded)
            val assetFile =
                java.io.File(root, EMBED_PKG + ModResourceStore.ASSET_DIR_SUFFIX + "/disk.txt")
            assetFile.parentFile?.mkdirs()
            assetFile.writeText("from-disk")
            val api = store.apiFor(EMBED_PKG)
            assertEquals(listOf("disk.txt"), api.keys(), "磁盘通道照常生效")
            assertEquals("from-disk", api.open("disk.txt")?.let { String(it) })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `T4 v1容器全字段读回_资源面为null`() {
        // 手拼 v1 头：v2 encode 的版本字节翻回 1 + 重封（读侧收 {1,2}，v1 = 现行为）。
        val body = bodyOf(encodedNoResources())
        body[VERSION_VALUE_AT] = 1
        val decoded = ErbModuleContainer.decode(reseal(body))
        assertEquals(EMBED_PKG, decoded.packageId)
        assertTrue(decoded.allowSuperCalls)
        assertEquals(1, decoded.functions.size)
        assertEquals("ENTRY", decoded.functions[0].key)
        assertNull(decoded.resources, "v1 容器不解析资源段")
    }

    @Test
    fun `T5 v1容器翻一字节不重封_摘要判red整包拒`() {
        val body = bodyOf(encodedNoResources())
        body[VERSION_VALUE_AT] = 1
        val mid = body.size / 2
        body[mid] = (body[mid] + 1).toByte()
        val e = assertFailsWith<IllegalArgumentException> { ErbModuleContainer.decode(body) }
        assertTrue(e.message!!.contains("SHA-256"), "原样文案: ${e.message}")
    }

    @Test
    fun `T6 v2段内翻sha16字节不重封_尾摘要必炸`() {
        // 反向证明④：翻记录 sha16 字段（CRC 与布局都管不到的位置）不重封 ⇒ 只有尾摘要
        // 能拦；若 D2a 覆盖漏改（摘要不含段），此例将静默装载。
        val start = sectionStartOf(encodedNoResources())
        val body = bodyOf(encodedWithResources())
        val at = recAt(start, 0, REC_SHA16_AT)
        body[at] = (body[at] + 1).toByte()
        val e = assertFailsWith<IllegalArgumentException> { ErbModuleContainer.decode(body) }
        assertTrue(e.message!!.contains("SHA-256"), "原样文案: ${e.message}")
    }

    @Test
    fun `T7 资源体区破形_整包拒`() {
        val start = sectionStartOf(encodedNoResources())
        // 记录 1 的 absOff 低位字节 +1 ⇒ 与「连续拼接」布局不符（stride 破形闸）。
        val body = bodyOf(encodedWithResources())
        val offAt = recAt(start, 1, REC_ABS_OFF_AT) + ABS_OFF_BYTES - 1
        body[offAt] = (body[offAt] + 1).toByte()
        val e1 = assertFailsWith<IllegalArgumentException> { ErbModuleContainer.decode(reseal(body)) }
        assertTrue(e1.message!!.contains("资源体区"), "原样文案: ${e1.message}")
        // 末条落盘字节数改小 ⇒ 不再止于 bodyLen（布局闸拦，先于 CRC）。
        val body2 = bodyOf(encodedWithResources())
        putInt(body2, recAt(start, 2, REC_LEN_AT), CJK_ENTRY_BYTES - 1)
        val e2 = assertFailsWith<IllegalArgumentException> { ErbModuleContainer.decode(reseal(body2)) }
        assertTrue(e2.message!!.contains("资源体区"), "原样文案: ${e2.message}")
    }

    @Test
    fun `T8 域界_nameId越界_reserved非零_method越界_整包拒`() {
        val start = sectionStartOf(encodedNoResources())
        val nameIdBad = bodyOf(encodedWithResources())
        putInt(nameIdBad, recAt(start, 0, REC_NAME_ID_AT), RESOURCE_COUNT)
        val e1 = assertFailsWith<IllegalArgumentException> { ErbModuleContainer.decode(reseal(nameIdBad)) }
        assertTrue(e1.message!!.contains("nameId 越界"), "原样文案: ${e1.message}")

        val reservedBad = bodyOf(encodedWithResources())
        reservedBad[recAt(start, 0, REC_RESERVED1_AT)] = 1
        val e2 = assertFailsWith<IllegalArgumentException> { ErbModuleContainer.decode(reseal(reservedBad)) }
        assertTrue(e2.message!!.contains("保留位非零"), "原样文案: ${e2.message}")

        val methodBad = bodyOf(encodedWithResources())
        methodBad[recAt(start, 0, REC_METHOD_AT)] = 2
        val e3 = assertFailsWith<IllegalArgumentException> { ErbModuleContainer.decode(reseal(methodBad)) }
        assertTrue(e3.message!!.contains("method 非法"), "原样文案: ${e3.message}")
    }

    @Test
    fun `截断包_段在中部断流_装载期整包拒不静默`() {
        // 坏包五形态「截断包」：v2 声明带段但段区域只有残缺字节（此处 2 字节 < R0 的 4 字节）。
        val truncated = bodyOf(encodedNoResources()) + byteArrayOf(0, 0)
        val e = assertFailsWith<IllegalArgumentException> { ErbModuleContainer.decode(reseal(truncated)) }
        assertTrue(e.message!!.contains("资源段截断"), "原样文案: ${e.message}")
    }
}

// ------------------------------------------------------------------
// T9 / T11 / T17（四类闸双侧、非法名两相位、判据分工双负控）
// ------------------------------------------------------------------

class ErbResourceGateTest {

    private fun longNames(count: Int, length: Int): List<String> =
        (0 until count).map { "res/" + "n".repeat(length - NAME_PADDING) + it.toString().padStart(PAD_WIDTH, '0') }

    @Test
    fun `T9 encode侧四类闸_条数_索引区_单条_总量`() {
        val tooMany = (0 until ErbResourceSection.MAX_ENTRIES + 1).map {
            ErbResourceInput("res/e$it", byteArrayOf(1))
        }
        assertGate({ ErbResourceSection.pack(EMBED_PKG, tooMany) }, "条数越界")

        val fatNames = longNames(GATE_NAME_COUNT, GATE_NAME_LENGTH).map {
            ErbResourceInput(it, byteArrayOf(1))
        }
        assertGate({ ErbResourceSection.pack(EMBED_PKG, fatNames) }, "索引区超过上界")

        assertGate(
            {
                ErbResourceSection.pack(
                    EMBED_PKG,
                    listOf(ErbResourceInput("res/big", deterministicBytes(ONE_MIB * 4 + 1, 9))),
                )
            },
            "单条超过上界",
        )

        val fatTotal = (0 until TOTAL_ENCODE_COUNT).map {
            ErbResourceInput("res/t$it", deterministicBytes(ONE_MIB, it))
        }
        assertGate({ ErbResourceSection.pack(EMBED_PKG, fatTotal) }, "总量超过上界")
    }

    @Test
    fun `T9 decode侧四类闸_条数_索引区_单条_总量`() {
        val encoded = encodedWithResources()
        val start = sectionStartOf(encodedNoResources())

        val countBad = bodyOf(encoded)
        putInt(countBad, start, ErbResourceSection.MAX_ENTRIES + 1)
        assertGate({ ErbModuleContainer.decode(reseal(countBad)) }, "条数越界")

        val indexBad = bodyOf(encoded)
        putInt(indexBad, tableAt(start, RESOURCE_COUNT) + TABLE_DATALEN_AT, INDEX_OVER_BYTES)
        assertGate({ ErbModuleContainer.decode(reseal(indexBad)) }, "索引区超过上界")

        val entryBad = bodyOf(encoded)
        putInt(entryBad, recAt(start, 0, REC_LEN_AT), ONE_MIB * 4 + 1)
        assertGate({ ErbModuleContainer.decode(reseal(entryBad)) }, "单条超过上界")

        // 总量闸：5 条记录全部指向同一体区起点、各声明 4 MiB（累计 20 MiB 越闸，先于布局闸）。
        val body = deterministicBytes(ONE_MIB * 4, 5)
        val fiveNames = (0 until TOTAL_OVER_COUNT).map { "res/f$it" }
        val fat = craftContainer(
            CraftSpec(
                names = fiveNames,
                nameIds = fiveNames.indices.toList(),
                records = CraftRecords(
                    stored = (0 until TOTAL_OVER_COUNT).map { body },
                    methods = (0 until TOTAL_OVER_COUNT).map { ErbResourceSection.METHOD_STORED },
                    sha16s = (0 until TOTAL_OVER_COUNT).map { ByteArray(SHA16_LEN) },
                    crcs = (0 until TOTAL_OVER_COUNT).map { 0 },
                ),
                absOffAllAtBodies = true,
            ),
        )
        assertGate({ ErbModuleContainer.decode(fat) }, "总量超过上界")
    }

    @Test
    fun `T11 encode相位非法名整包拒`() {
        assertGate(
            { ErbResourceSection.pack(EMBED_PKG, listOf(ErbResourceInput("res/a\\b", byteArrayOf(1)))) },
            "资源名非法",
        )
        assertGate(
            { ErbResourceSection.pack(EMBED_PKG, listOf(ErbResourceInput("a/../b", byteArrayOf(1)))) },
            "资源名非法",
        )
        assertGate(
            {
                ErbResourceSection.pack(
                    EMBED_PKG,
                    listOf(
                        ErbResourceInput("res/dup", byteArrayOf(1)),
                        ErbResourceInput("res/dup", byteArrayOf(2)),
                    ),
                )
            },
            "资源名重复",
        )
    }

    @Test
    fun `T11 decode相位非法名与串表破形整包拒`() {
        val start = sectionStartOf(encodedNoResources())
        val tableDataAt = tableAt(start, RESOURCE_COUNT) + TABLE_HEAD_BYTES +
            TABLE_OFFSET_ENTRY_BYTES * (RESOURCE_COUNT + 1)

        // 串表第 0 项原文 "res/a.png"（9 字节）→ 等长换成含 .. 段的非法名。
        val illegal = bodyOf(encodedWithResources())
        "a/../bcd1".toByteArray(StandardCharsets.UTF_8).copyInto(illegal, tableDataAt)
        assertGate({ ErbModuleContainer.decode(reseal(illegal)) }, "非法资源名")

        // 串表第 1 项换成与第 0 项相同 ⇒ 名重复。
        val dup = bodyOf(encodedWithResources())
        NAME_A.toByteArray(StandardCharsets.UTF_8).copyInto(dup, tableDataAt + NAME_A_BYTES)
        assertGate({ ErbModuleContainer.decode(reseal(dup)) }, "串表名重复")

        // 串表条数与记录数不符。
        val countBad = bodyOf(encodedWithResources())
        putInt(countBad, tableAt(start, RESOURCE_COUNT) + TABLE_COUNT_AT, RESOURCE_COUNT - 1)
        assertGate({ ErbModuleContainer.decode(reseal(countBad)) }, "串表条数")

        // nameId 一一映射破坏（两条记录同指 0）。
        val dupId = bodyOf(encodedWithResources())
        putInt(dupId, recAt(start, 1, REC_NAME_ID_AT), 0)
        assertGate({ ErbModuleContainer.decode(reseal(dupId)) }, "nameId 重复")
    }

    @Test
    fun `T17a 翻R3落盘字节并重封_装载期CRC整包拒`() {
        val start = sectionStartOf(encodedNoResources())
        val names = listOf(NAME_A, NAME_B, NAME_C)
        val body = bodyOf(encodedWithResources())
        val at = r3At(start, RESOURCE_COUNT, names)
        body[at] = (body[at] + 1).toByte()
        val e = assertFailsWith<IllegalArgumentException> { ErbModuleContainer.decode(reseal(body)) }
        assertTrue(e.message!!.contains("CRC-32"), "原样文案: ${e.message}")
    }

    @Test
    fun `T17b 手造sha16破并重封_decode放行_取件期该条null加一次性WARN包保留`() {
        // 明文与落盘同字节（stored），sha16 置全零、crc 写真值并重封摘要 ⇒ 装载全过；
        // 只有取件期的明文 sha16 判据能拦（07:17 分工的第二半）。
        val raw = deterministicBytes(SMALL_ENTRY_BYTES, 1)
        val crafted = craftContainer(
            CraftSpec(
                names = listOf(NAME_A),
                nameIds = listOf(0),
                records = CraftRecords(
                    stored = listOf(raw),
                    methods = listOf(ErbResourceSection.METHOD_STORED),
                    sha16s = listOf(ByteArray(SHA16_LEN)),
                    crcs = listOf(erbResourceCrc32(raw)),
                ),
            ),
        )
        val decoded = ErbModuleContainer.decode(crafted)
        val warns = mutableListOf<String>()
        val root = Files.createTempDirectory("embed-t17b").toFile()
        try {
            val store = ModResourceStore(rt2Dir = root, logSink = { warns += it })
            store.attachEmbeddedResources(decoded)
            val api = store.apiFor(EMBED_PKG)
            assertTrue(api.exists(NAME_A), "包保留：索引仍在")
            assertTrue(api.open(NAME_A) == null, "sha16 红 ⇒ open null")
            assertEquals(1, warns.size, "一次性 WARN，实际 ${warns.size} 条：$warns")
            assertTrue(warns[0].contains("SHA-256"), "原样文案: ${warns[0]}")
            assertTrue(api.open(NAME_A) == null, "第二次仍 null")
            assertEquals(1, warns.size, "WARN 不重复")
            // stored 的 size 直取记录字节数（元数据，不做明文判；与 open 的差异如实钉住）。
            assertEquals(raw.size.toLong(), api.size(NAME_A), "size = 记录字节数")
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `T17c zlib头deflate流_该条拒不回退stored`() {
        val zlib = zlibDeflate(deterministicBytes(SMALL_ENTRY_BYTES, 1))
        val crafted = craftContainer(
            CraftSpec(
                names = listOf(NAME_A),
                nameIds = listOf(0),
                records = CraftRecords(
                    stored = listOf(zlib),
                    methods = listOf(ErbResourceSection.METHOD_DEFLATE),
                    sha16s = listOf(ByteArray(SHA16_LEN)),
                    crcs = listOf(erbResourceCrc32(zlib)),
                ),
            ),
        )
        val decoded = ErbModuleContainer.decode(crafted)
        val index = assertTrueNotNull(decoded.resources, "手拼段必须产出索引")
        val warns = mutableListOf<String>()
        index.warnSink = { warns += it }
        assertNull(index.open(NAME_A), "raw inflate 解不开 zlib 头 ⇒ null")
        assertTrue(warns.single().contains("解压失败"), "原样文案: ${warns.single()}")
        assertNull(index.open(NAME_A), "重试仍 null（不回退 stored）")
    }
}

private const val NAME_PADDING = 8
private const val GATE_NAME_COUNT = 1000
private const val GATE_NAME_LENGTH = 1400
private const val TOTAL_OVER_COUNT = 5
private const val TOTAL_ENCODE_COUNT = 17
private const val INDEX_OVER_BYTES = 1_441_733
private const val NAME_A_BYTES = 9
private const val PAD_WIDTH = 3
private const val FAKE_ENTRY_BYTES = 1024
private const val NANOS_PER_MS = 1_000_000
private const val NANOS_PER_US = 1_000

// ------------------------------------------------------------------
// T10 / T12 / T14 / T15 / T16（句柄生命周期、常驻实测、槽散列钉例）
// ------------------------------------------------------------------

class ErbResourceRuntimeTest {

    @Test
    fun `T10 取件后可删容器_开关闭环2000次`() {
        val file = java.io.File.createTempFile("embed-container", ".erbm")
        try {
            file.writeBytes(encodedWithResources())
            val decoded = ErbModuleContainer.decodeFile(file)
            val index = assertTrueNotNull(decoded.resources, "decodeFile 必须带索引")
            val names = listOf(NAME_A, NAME_B, NAME_C)
            repeat(OPEN_LOOPS) { i ->
                assertTrue(index.open(names[i % names.size]) != null, "第 $i 次取件")
            }
            assertTrue(file.delete(), "取件后容器必须可删（句柄不累积，Windows 判据）")
        } finally {
            Files.deleteIfExists(file.toPath())
        }
    }

    @Test
    fun `T12 常驻实测_32768条索引净增堆每条目字节数`() {
        val count = ErbResourceSection.MAX_ENTRIES
        val names = syntheticNames(count)
        val per = retainedPerEntry(count, names)
        writeEvidence(count, names[0].length, per)
        assertTrue(per < RESIDENT_CEILING, "常驻实测 $per B/条，超参照上界（形态1 参照 103.5 + 桶 8）")
    }

    private fun retainedPerEntry(count: Int, names: List<String>): Double {
        val runtime = Runtime.getRuntime()
        gcSettle()
        val before = runtime.totalMemory() - runtime.freeMemory()
        val hold = ArrayList<Any>(HEAP_COPIES)
        repeat(HEAP_COPIES) {
            hold += syntheticIndex(count, names)
        }
        gcSettle()
        val after = runtime.totalMemory() - runtime.freeMemory()
        val net = (after - before).coerceAtLeast(0L)
        hold.clear()
        return net.toDouble() / HEAP_COPIES / count
    }

    /** 堆沉降（分配净增堆测量前的清场；形态与取证装置 heapUsed 同款，走 repeat 闭包）。 */
    private fun gcSettle() {
        repeat(GC_ROUNDS) {
            System.gc()
            Thread.sleep(GC_PAUSE_MS)
        }
    }

    private fun writeEvidence(count: Int, nameLength: Int, perEntryBytes: Double) {
        val lines = listOf(
            "=== EMBED v2 常驻索引实测（ErbResourceRuntimeTest T12）===",
            "条目数=$count 名长=$nameLength 形态=平行数组+开放寻址桶（$HEAP_COPIES 副本净增堆均值）",
            "每条目≈$perEntryBytes 字节（闸值口径：条目闸 $count、索引区闸 ${ErbResourceSection.MAX_INDEX_BYTES}）",
            "上限保护 = 装载期四类闸（条数/索引区/单条/总量）整包拒；常驻不淘汰（D3）",
        )
        val text = lines.joinToString("\n") + "\n"
        val evidenceDir = Paths.get(System.getProperty("user.dir"), "build", "evidence")
        val primary = evidenceDir.resolve("embed-resident.txt")
        Files.createDirectories(primary.parent)
        Files.write(primary, text.toByteArray(Charsets.UTF_8))
        val mirrorDir = evidenceDir.resolve("../../../himera-api/build/evidence").normalize()
        val mirror = mirrorDir.resolve("embed-resident.txt")
        Files.createDirectories(mirror.parent)
        Files.write(mirror, text.toByteArray(Charsets.UTF_8))
        println("T12 取数：$perEntryBytes B/条 → $primary")
    }

    @Test
    fun `T14 槽号两次独立装载逐一相同`() {
        val first = pack3()
        val second = pack3()
        for (name in listOf(NAME_A, NAME_B, NAME_C)) {
            assertEquals(first.slotOfForTest(name), second.slotOfForTest(name), "槽散列无进程态：$name")
        }
        val decodedA = ErbModuleContainer.decode(encodedWithResources())
        val decodedB = ErbModuleContainer.decode(encodedWithResources())
        for (name in listOf(NAME_A, NAME_B, NAME_C)) {
            assertEquals(
                decodedA.resources!!.slotOfForTest(name),
                decodedB.resources!!.slotOfForTest(name),
            )
        }
    }

    @Test
    fun `T15 装载建桶无线性扫_32768条平均probe实测`() {
        val count = ErbResourceSection.MAX_ENTRIES
        val index = syntheticIndex(count, syntheticNames(count))
        var total = 0L
        var max = 0
        for (name in index.keys()) {
            val steps = index.probeStepsForTest(name)
            total += steps
            if (steps > max) max = steps
        }
        val avg = total.toDouble() / count
        println("T15 probe 实测：条目=$count 平均 probe=$avg 最差=$max（负载因子 0.5 的理论均值约 1.5）")
        assertTrue(avg < PROBE_AVG_CEILING, "平均 probe $avg 必须 ≪ 线性扫的 O(N)/2 数量级")
        assertTrue(max < PROBE_MAX_CEILING, "最差 probe $max 不得出现长游程")
        assertEquals(count, index.keys().size, "keys 全量")
    }

    @Test
    fun `T16 size首趟缓存_千次连调不重解压`() {
        val packed = ErbResourceSection.pack(
            EMBED_PKG,
            listOf(ErbResourceInput(NAME_B, deterministicBytes(DEFLATE_ENTRY_BYTES, 2), deflate = true)),
        )
        val index = ErbModuleContainer.decode(ErbModuleContainer.encode(embedModule(packed))).resources!!
        assertEquals(0, index.inflateCountForTest, "构造不 inflate")
        assertEquals(DEFLATE_ENTRY_BYTES.toLong(), index.size(NAME_B), "deflate 逻辑长度 = 明文长度")
        assertEquals(1, index.inflateCountForTest, "首趟一次解压")
        val t0 = System.nanoTime()
        repeat(SIZE_CALLS) { assertEquals(DEFLATE_ENTRY_BYTES.toLong(), index.size(NAME_B)) }
        val cachedMs = (System.nanoTime() - t0) / NANOS_PER_MS
        assertEquals(1, index.inflateCountForTest, "连调零重解压")
        val t1 = System.nanoTime()
        index.open(NAME_B)
        val openUs = (System.nanoTime() - t1) / NANOS_PER_US
        println("T16 读数：$SIZE_CALLS 次 size 连调 $cachedMs ms vs 单次 open（读+inflate+sha）$openUs µs")
    }
}

private const val OPEN_LOOPS = 2_000
private const val HEAP_COPIES = 8
private const val GC_ROUNDS = 3
private const val GC_PAUSE_MS = 60L
private const val RESIDENT_CEILING = 300.0
private const val PROBE_AVG_CEILING = 8.0
private const val PROBE_MAX_CEILING = 64
private const val SIZE_CALLS = 999

/** 合成索引（T12/T15 夹具；internal 构造器同模块可直达，绕开 pack 的段字节闸）。 */
private fun syntheticIndex(count: Int, names: List<String>): ErbResourceIndex = ErbResourceIndex(
    records = ErbResourceRecords(
        names = names.toTypedArray(),
        sha16 = ByteArray(SHA16_LEN * count),
        absOff = LongArray(count),
        bytes = IntArray(count) { FAKE_ENTRY_BYTES },
        methods = IntArray(count) { ErbResourceSection.METHOD_STORED },
        crcs = IntArray(count) { 0 },
    ),
    payload = BytesPayloadSource(ByteArray(0)),
)

/** 40 字符档合成名（与取证装置同款口径：宿主 image 目录名长分布的中位档）。 */
private fun syntheticNames(count: Int): List<String> {
    val prefix = "era/mod/res/img_"
    val suffix = ".png"
    val width = NAME_LENGTH_TOTAL - prefix.length - suffix.length
    return (0 until count).map { prefix + it.toString().padStart(width, 'z') + suffix }
}

private const val NAME_LENGTH_TOTAL = 40
