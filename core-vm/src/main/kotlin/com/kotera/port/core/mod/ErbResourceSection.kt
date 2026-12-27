package com.kotera.port.core.mod

import com.kotera.port.core.entity.DeterministicDeriver
import com.kotera.port.core.proc.defaultCompressionPort
import com.kotera.port.core.proc.defaultHashingPort
import com.kotera.port.spi.ByteReader
import com.kotera.port.spi.ByteWriter
import com.kotera.port.spi.CompressionPort

/**
 * `.erbm` 容器（ERTM1）version=2 的内嵌资源段：布局、装载索引与取件字节源。
 *
 * ## 段布局（外层大端，与容器其余字段同序）
 *
 * 资源段位于外层记录区：插在签名记录之后、32 字节尾摘要之前，即容器 =
 * [v1 记录区][资源段][尾摘要]。资源段计入尾摘要的覆盖范围（D2a），因此段内任一字节
 * 被改且不重封摘要 ⇒ 装载期摘要闸整包拒。段自身四块：
 *
 * - R0：u32 resourceCount（0 = 合法的「无资源段」形态，读侧返回 null 走磁盘通道）；
 * - R1：定长记录 × N（[RECORD_BYTES] = 44 字节每条；nameId(4) + sha16(16) + absOff(8) +
 *   bytes(4) + crc32(4) + reserved(8)，reserved[0]=method、[1..7] 恒零）；
 * - R2：名字串表（ErbcFormat STRING_TABLE 形态：u32 count + u32 dataLen +
 *   (count+1) 个 u32 偏移 + UTF-8 拼接；名字只在串表存一份，记录以 nameId 间接引用）；
 * - R3：资源体区（按记录序连续拼接；每条的容器内绝对偏移在 R1 里声明）。
 *
 * ## 校验分工（07:17 组长批复，写死不许混）
 *
 * - **crc32 = 落盘字节 · 装载期**：[read] 对每条容器落盘字节逐条算 CRC-32 与记录比对，
 *   红 ⇒ 索引本身坏 ⇒ **整包拒**（与 zip CRC-32 同算法，非自造）。它只堵「装载之后
 *   容器被改」之前的破形，不替代整容器 SHA-256。
 * - **contentSha256（截前 16 字节）= 解压明文 · 取件期**：[ErbResourceIndex.open] 一趟
 *   读（method=deflate 先 raw inflate）后对解压明文判 sha16，红 ⇒ **该条** open/size
 *   返回 null + 一次性 WARN，**包保留**不降级。同趟只跑这一道校验，不二次读。
 *
 * ## 预算与上限（与 v1 磁盘面同一对常量单源，互不放宽）
 *
 * 单条 4 MiB、包总量 16 MiB 复用 [ModResourceStore.MAX_RESOURCE_FILE_BYTES] /
 * [ModResourceStore.MAX_RESOURCE_TOTAL_BYTES]；条目闸 [MAX_ENTRIES] = 32768、索引区
 * 字节闸 [MAX_INDEX_BYTES] = 1441792（R1 + R2 合计）。四类闸在 encode（[pack] /
 * [validateForWrite]）与 decode（[read]）双侧同值。**不许借 v2 放宽 v1，也不许借
 * v1 放宽 v2**：v1 磁盘面维持「单条超限 WARN 跳过、累计超限整包禁用资源面」现行为。
 *
 * ## 取件字节源（D4 + 裁决 3「不持常驻句柄」）
 *
 * 装载期一次性把全部条目名/偏移/长度登记进 [ErbResourceIndex] 常驻平行数组；取件走
 * [ResourcePayloadSource]：内存容器片（decode 路径）或 [FilePayloadSource]（decodeFile
 * 之后 rebind，每次取件新开 FileChannel 按 position 前缀读读完即关）。禁 MappedByteBuffer
 * （映射存活钉住文件，锚 core-vm loader MappedErbc 的 KDoc 与类末 TODO(verify)），
 * 不做对象池（池本身即静态可变全局，铁律 4）。槽散列单源 = DeterministicDeriver 的
 * FNV-1a 64（UTF-8 字节基，公布向量已锁），写读同函数，装载建桶禁线性扫。
 *
 * 结构口径：对象只留四个入口，装载/打包子步分治进文件级私有对象（[ErbResourceSectionRead]
 * 与 [ErbResourceSectionPack]），索引运行期原语分治进 [ErbResourceIndexOps] —— 各容器
 * 函数数都在 detekt TooManyFunctions 阈值内。
 *
 * KDoc 纪律：正文不含块注释定界符字符对（会嵌套吞闭合符）；通配写法一律改述。
 */
internal object ErbResourceSection {

    /** 单条记录定长 = nameId(4) + sha16(16) + absOff(8) + bytes(4) + crc32(4) + reserved(8)。 */
    const val RECORD_BYTES: Int = 44

    /** 条目数闸（任务书 D7 的 4096 档由组长 2026-11-26 06:42 批复更新为本档）。 */
    const val MAX_ENTRIES: Int = 32_768

    /** 索引区字节闸（R1 + R2 合计）= RECORD_BYTES 乘 MAX_ENTRIES。 */
    const val MAX_INDEX_BYTES: Int = 1_441_792

    /** 落盘形态：原样直存。 */
    const val METHOD_STORED: Int = 0

    /** 落盘形态：raw deflate（nowrap，无 zlib 头；解压失败即该条拒，不许回退 stored）。 */
    const val METHOD_DEFLATE: Int = 1

    /** 打包（写侧入口）：逐闸校验 + 派生落盘记录，产出可交给 [ErbModuleContainer.encode] 的常驻索引。 */
    fun pack(packageId: String, inputs: List<ErbResourceInput>): ErbResourceIndex {
        val count = inputs.size
        require(count in 1..MAX_ENTRIES) {
            ErbResourceSectionPack.gateMessage(GateKind.ENTRIES, count.toLong())
        }
        val seen = HashSet<String>(count * 2)
        for (input in inputs) {
            require(isValidResourceName(input.name)) {
                illegalResourceNameMessage(packageId, input.name)
            }
            require(seen.add(input.name)) { "资源段资源名重复 [${input.name}] —— 整包拒绝" }
            require(input.bytes.size <= ModResourceStore.MAX_RESOURCE_FILE_BYTES) {
                ErbResourceSectionPack.gateMessage(GateKind.PLAIN, input.bytes.size.toLong())
            }
        }
        val records = ArrayList<ErbResourceStored>(count)
        var totalStored = 0L
        for (input in inputs) {
            val stored = if (input.deflate) erbResourceDeflate(input.bytes) else input.bytes
            require(stored.size <= ModResourceStore.MAX_RESOURCE_FILE_BYTES) {
                ErbResourceSectionPack.gateMessage(GateKind.STORED, stored.size.toLong())
            }
            totalStored += stored.size
            require(totalStored <= ModResourceStore.MAX_RESOURCE_TOTAL_BYTES) {
                ErbResourceSectionPack.gateMessage(GateKind.TOTAL, totalStored)
            }
            records += ErbResourceStored(
                name = input.name,
                stored = stored,
                method = if (input.deflate) METHOD_DEFLATE else METHOD_STORED,
                sha16 = erbResourceSha16(input.bytes),
                plainSize = input.bytes.size,
            )
        }
        val names = records.map { it.name }.toTypedArray()
        val indexBytes = RECORD_BYTES * count + ErbResourceSectionPack.stringTableLength(names)
        require(indexBytes <= MAX_INDEX_BYTES) {
            ErbResourceSectionPack.gateMessage(GateKind.INDEX, indexBytes.toLong())
        }
        return ErbResourceSectionPack.buildIndex(names, records)
    }

    /** encode 期复核（四类闸双侧的第二侧；pack 已拦第一侧，此处防绕开 pack 的手造索引）。 */
    fun validateForWrite(entries: ErbResourceIndex) {
        val records = entries.records
        val count = records.names.size
        require(count in 1..MAX_ENTRIES) {
            ErbResourceSectionPack.gateMessage(GateKind.ENTRIES, count.toLong())
        }
        var totalStored = 0L
        for (i in 0 until count) {
            require(records.methods[i] == METHOD_STORED || records.methods[i] == METHOD_DEFLATE) {
                "资源段记录 method 非法（${records.methods[i]}，只收 0=stored 或 1=deflate）—— 整包拒绝"
            }
            require(records.bytes[i] <= ModResourceStore.MAX_RESOURCE_FILE_BYTES) {
                ErbResourceSectionPack.gateMessage(GateKind.STORED, records.bytes[i].toLong())
            }
            totalStored += records.bytes[i]
            require(totalStored <= ModResourceStore.MAX_RESOURCE_TOTAL_BYTES) {
                ErbResourceSectionPack.gateMessage(GateKind.TOTAL, totalStored)
            }
        }
        val indexBytes = RECORD_BYTES * count + ErbResourceSectionPack.stringTableLength(records.names)
        require(indexBytes <= MAX_INDEX_BYTES) {
            ErbResourceSectionPack.gateMessage(GateKind.INDEX, indexBytes.toLong())
        }
    }

    /**
     * 写资源段：R0 → R1 → R2 → R3 依序写进 [out]。[sectionStart] = 段在容器内的起始
     * 偏移（encode 在签名循环后按已写字节数传入）；每条 absOff 由本函数按
     * sectionStart + R0 + R1 + R2 的游标预计算，落进 R1 记录。
     */
    fun write(out: ByteWriter, entries: ErbResourceIndex, sectionStart: Int) {
        val records = entries.records
        val count = records.names.size
        val bodiesStart = sectionStart.toLong() + R0_BYTES + RECORD_BYTES.toLong() * count +
            ErbResourceSectionPack.stringTableLength(records.names)
        out.writeInt(count)
        var bodyCursor = bodiesStart
        for (i in 0 until count) {
            out.writeInt(i)
            out.writeBytes(records.sha16.copyOfRange(SHA16_BYTES * i, SHA16_BYTES * (i + 1)))
            out.writeLong(bodyCursor)
            out.writeInt(records.bytes[i])
            out.writeInt(records.crcs[i])
            out.writeByte(records.methods[i])
            out.writeBytes(RESERVED_ZERO_TAIL)
            bodyCursor += records.bytes[i]
        }
        ErbResourceSectionPack.writeStringTable(out, records.names)
        for (i in 0 until count) {
            val stored = entries.payload.read(records.absOff[i], 0, records.bytes[i])
                ?: error("资源段重写时落盘字节不可读：${records.names[i]}")
            out.writeBytes(stored)
        }
    }

    /**
     * 读资源段（装载期）：R0 为 0 返回 null（无资源段，路由走磁盘通道）；其余逐闸
     * fail-closed（条数 / 单条 / 总量 / 索引区字节 / 域界 / 串表形状 / 体区布局 /
     * 逐条 CRC），任一违例整包拒。[container] 是整容器字节（CRC 与常驻内存片共用），
     * [bodyLen] = 容器除尾摘要外的长度，[sectionStart] = 段起始偏移。
     *
     * 段区域截断（R0/记录/串表在中途断流）也整包拒：EOF 一律转 [IllegalArgumentException]
     * 「资源段截断」，不让 EOFException 越过容器的 fail-closed 文案面。
     */
    fun read(inStream: ByteReader, container: ByteArray, bodyLen: Int, sectionStart: Int): ErbResourceIndex? =
        try {
            ErbResourceSectionRead.readSection(inStream, container, bodyLen, sectionStart)
        } catch (e: IllegalArgumentException) {
            // ByteReader 越界 = 段中部断流（等价旧 DataInputStream 的 EOFException）；
            // 其余 require 校验（条数/CRC/布局/串表）原样上抛，保留各自 fail-closed 文案。
            if (e.message?.startsWith("ByteReader 越界") == true) {
                throw IllegalArgumentException(".erbm 资源段截断（容器在段中部结束）—— 整包拒绝", e)
            }
            throw e
        }
}

/** 段闸文案的类别（唯一文案点在 ErbResourceSectionPack.gateMessage）。 */
internal enum class GateKind { ENTRIES, STORED, PLAIN, TOTAL, INDEX }

// ======================================================================
// 打包子步（文件级私有对象；全部 fail-closed 抛 IllegalArgumentException）
// ======================================================================

private object ErbResourceSectionPack {

    fun buildIndex(names: Array<String>, records: List<ErbResourceStored>): ErbResourceIndex {
        val count = records.size
        var flatSize = 0
        val lens = IntArray(count)
        for ((i, r) in records.withIndex()) {
            lens[i] = r.stored.size
            flatSize += r.stored.size
        }
        val flat = ByteArray(flatSize)
        val absOff = LongArray(count)
        val methods = IntArray(count)
        val crcs = IntArray(count)
        val sha16 = ByteArray(SHA16_BYTES * count)
        var cursor = 0
        for ((i, r) in records.withIndex()) {
            r.stored.copyInto(flat, cursor)
            absOff[i] = cursor.toLong()
            methods[i] = r.method
            crcs[i] = erbResourceCrc32(r.stored)
            r.sha16.copyInto(sha16, SHA16_BYTES * i)
            cursor += r.stored.size
        }
        return ErbResourceIndex(
            records = ErbResourceRecords(names, sha16, absOff, lens, methods, crcs),
            payload = BytesPayloadSource(flat),
        )
    }

    fun writeStringTable(out: ByteWriter, names: Array<String>) {
        val encoded = names.map { it.toByteArray(Charsets.UTF_8) }
        var dataLen = 0
        for (b in encoded) dataLen += b.size
        out.writeInt(names.size)
        out.writeInt(dataLen)
        var off = 0
        for (b in encoded) {
            out.writeInt(off)
            off += b.size
        }
        out.writeInt(off)
        for (b in encoded) out.writeBytes(b)
    }

    fun stringTableLength(names: Array<String>): Int {
        var dataLen = 0
        for (name in names) dataLen += name.toByteArray(Charsets.UTF_8).size
        return TABLE_HEADER_BYTES + TABLE_OFFSET_ENTRY_BYTES * (names.size + 1) + dataLen
    }

    /** 五类闸文案的唯一单点（encode 与 decode 两侧同串）。 */
    fun gateMessage(kind: GateKind, value: Long): String = when (kind) {
        GateKind.ENTRIES -> "资源段条数越界（$value，合法 1..${ErbResourceSection.MAX_ENTRIES}）—— 整包拒绝"
        GateKind.STORED ->
            "资源段单条超过上界 ${ModResourceStore.MAX_RESOURCE_FILE_BYTES} 字节（落盘 $value）—— 整包拒绝"
        GateKind.PLAIN ->
            "资源段单条超过上界 ${ModResourceStore.MAX_RESOURCE_FILE_BYTES} 字节（明文 $value）—— 整包拒绝"
        GateKind.TOTAL ->
            "资源段总量超过上界 ${ModResourceStore.MAX_RESOURCE_TOTAL_BYTES} 字节（实为 $value）—— 整包拒绝"
        GateKind.INDEX ->
            "资源段索引区超过上界 ${ErbResourceSection.MAX_INDEX_BYTES} 字节（实为 $value）—— 整包拒绝"
    }
}

// ======================================================================
// 装载子步（文件级私有对象；全部 fail-closed 抛 IllegalArgumentException）
// ======================================================================

private object ErbResourceSectionRead {

    fun readSection(
        inStream: ByteReader,
        container: ByteArray,
        bodyLen: Int,
        sectionStart: Int,
    ): ErbResourceIndex? {
        val count = inStream.readInt()
        if (count == 0) {
            require(inStream.position == bodyLen) {
                ".erbm 资源段声明 0 条但段内还有 ${bodyLen - inStream.position} 字节 —— 整包拒绝"
            }
            return null
        }
        require(count in 1..ErbResourceSection.MAX_ENTRIES) {
            ErbResourceSectionPack.gateMessage(GateKind.ENTRIES, count.toLong())
        }
        val records = readRecords(inStream, count, bodyLen)
        val table = readStringTable(inStream, count)
        val bodiesStart = sectionStart.toLong() + R0_BYTES +
            ErbResourceSection.RECORD_BYTES.toLong() * count + table.tableLength
        checkBodyLayout(records.absOff, records.bytes, bodyLen, bodiesStart)
        skipBodyBytes(inStream, bodyLen.toLong() - records.absOff[0])
        verifyStoredCrcs(container, records, table.names)
        // 索引按记录序携带名字（names[i] = 记录 i 的名字）：写侧恒等 nameId 下与串表序
        // 一致；手造重排 nameId 时重编码按记录序出表，不会把名字与资源体错配。
        return ErbResourceIndex(
            records = ErbResourceRecords(
                names = Array(count) { i -> table.names[records.nameIds[i]] },
                sha16 = records.sha16,
                absOff = records.absOff,
                bytes = records.bytes,
                methods = records.methods,
                crcs = records.crcs,
            ),
            payload = BytesPayloadSource(container),
        )
    }

    class ParsedRecords(
        val nameIds: IntArray,
        val sha16: ByteArray,
        val absOff: LongArray,
        val bytes: IntArray,
        val methods: IntArray,
        val crcs: IntArray,
    )

    class ParsedTable(val names: Array<String>, val tableLength: Int)

    fun readRecords(inStream: ByteReader, count: Int, bodyLen: Int): ParsedRecords {
        val nameIds = IntArray(count)
        val sha16 = ByteArray(SHA16_BYTES * count)
        val absOff = LongArray(count)
        val bytes = IntArray(count)
        val methods = IntArray(count)
        val crcs = IntArray(count)
        val seen = BooleanArray(count)
        val record = ByteArray(ErbResourceSection.RECORD_BYTES)
        var totalStored = 0L
        for (i in 0 until count) {
            inStream.readFully(record)
            val nameId = u32At(record, NAME_ID_FIELD_AT)
            require(nameId in 0 until count) {
                "资源段 nameId 越界（$nameId，合法 0..${count - 1}）—— 整包拒绝"
            }
            require(!seen[nameId]) { "资源段 nameId 重复（$nameId，一一映射破坏）—— 整包拒绝" }
            seen[nameId] = true
            nameIds[i] = nameId
            for (k in 0 until SHA16_BYTES) sha16[SHA16_BYTES * i + k] = record[SHA16_FIELD_AT + k]
            val off = i64At(record, ABS_OFF_FIELD_AT)
            val len = u32At(record, BYTES_FIELD_AT)
            val crc = u32At(record, CRC_FIELD_AT)
            val method = record[METHOD_FIELD_AT].toInt()
            require(method == ErbResourceSection.METHOD_STORED || method == ErbResourceSection.METHOD_DEFLATE) {
                "资源段记录 method 非法（$method，只收 0=stored 或 1=deflate）—— 整包拒绝"
            }
            for (k in RESERVED_TAIL_AT until ErbResourceSection.RECORD_BYTES) {
                require(record[k].toInt() == 0) {
                    "资源段记录保留位非零（条目 $i，偏移 $k）—— 整包拒绝"
                }
            }
            require(len <= ModResourceStore.MAX_RESOURCE_FILE_BYTES) {
                ErbResourceSectionPack.gateMessage(GateKind.STORED, len.toLong())
            }
            totalStored += len
            require(totalStored <= ModResourceStore.MAX_RESOURCE_TOTAL_BYTES) {
                ErbResourceSectionPack.gateMessage(GateKind.TOTAL, totalStored)
            }
            require(off >= 0 && off + len <= bodyLen.toLong()) {
                "资源段记录的容器偏移越界（条目 $i，absOff=$off，len=$len，bodyLen=$bodyLen）—— 整包拒绝"
            }
            absOff[i] = off
            bytes[i] = len
            methods[i] = method
            crcs[i] = crc
        }
        return ParsedRecords(nameIds, sha16, absOff, bytes, methods, crcs)
    }

    fun readStringTable(inStream: ByteReader, count: Int): ParsedTable {
        val tableCount = inStream.readInt()
        require(tableCount == count) {
            "资源段串表条数（$tableCount）与记录数（$count）不符 —— 整包拒绝"
        }
        val dataLen = inStream.readInt()
        require(dataLen >= 0) { "资源段串表数据长度为负（$dataLen）—— 整包拒绝" }
        val tableLength = TABLE_HEADER_BYTES + TABLE_OFFSET_ENTRY_BYTES * (count + 1) + dataLen
        val indexBytes = ErbResourceSection.RECORD_BYTES.toLong() * count + tableLength
        require(indexBytes <= ErbResourceSection.MAX_INDEX_BYTES) {
            ErbResourceSectionPack.gateMessage(GateKind.INDEX, indexBytes)
        }
        val offsets = IntArray(count + 1)
        for (i in 0..count) offsets[i] = inStream.readInt()
        require(offsets[0] == 0) { "资源段串表首偏移应为 0 —— 整包拒绝" }
        require(offsets[count] == dataLen) {
            "资源段串表末偏移（${offsets[count]}）与数据长度（$dataLen）不符 —— 整包拒绝"
        }
        for (i in 1..count) {
            require(offsets[i] >= offsets[i - 1]) {
                "资源段串表偏移非单调（第 $i 项）—— 整包拒绝"
            }
        }
        val data = ByteArray(dataLen).also { inStream.readFully(it) }
        val names = Array(count) { i ->
            val from = offsets[i]
            val to = offsets[i + 1]
            try {
                data.decodeToString(from, to, throwOnInvalidSequence = true)
            } catch (_: IllegalArgumentException) {
                throw IllegalArgumentException("资源段串表不是合法 UTF-8（第 $i 项）—— 整包拒绝")
            }
        }
        val seen = HashSet<String>(count * 2)
        for (name in names) {
            require(isValidResourceName(name)) {
                "资源段串表含非法资源名 [$name] —— 整包拒绝"
            }
            require(seen.add(name)) { "资源段串表名重复 [$name] —— 整包拒绝" }
        }
        return ParsedTable(names, tableLength)
    }

    fun checkBodyLayout(absOff: LongArray, bytes: IntArray, bodyLen: Int, bodiesStart: Long) {
        require(absOff[0] == bodiesStart) {
            "资源体区起点与索引声明不符（声明 ${absOff[0]}，应为 $bodiesStart）—— 整包拒绝"
        }
        for (i in 1 until absOff.size) {
            require(absOff[i] == absOff[i - 1] + bytes[i - 1]) {
                "资源体区不连续（条目 $i）—— 整包拒绝"
            }
        }
        val last = absOff.size - 1
        require(absOff[last] + bytes[last] == bodyLen.toLong()) {
            "资源体区未止于容器记录区末尾 —— 整包拒绝"
        }
    }

    fun skipBodyBytes(inStream: ByteReader, total: Long) {
        var remaining = total
        val scratch = ByteArray(SCRATCH_BYTES)
        while (remaining > 0) {
            val chunk = minOf(remaining, SCRATCH_BYTES.toLong()).toInt()
            inStream.readFully(scratch, 0, chunk)
            remaining -= chunk
        }
    }

    fun verifyStoredCrcs(container: ByteArray, records: ParsedRecords, names: Array<String>) {
        for (i in records.absOff.indices) {
            val start = records.absOff[i].toInt()
            val stored = container.copyOfRange(start, start + records.bytes[i])
            require(erbResourceCrc32(stored) == records.crcs[i]) {
                "资源段条目 CRC-32 与落盘字节不符（${names[records.nameIds[i]]}）—— 整包拒绝"
            }
        }
    }

    private fun u32At(b: ByteArray, at: Int): Int {
        var v = 0
        for (i in 0 until INT_FIELD_BYTES) {
            v = (v shl BITS_PER_BYTE) or (b[at + i].toInt() and BYTE_MASK)
        }
        return v
    }

    private fun i64At(b: ByteArray, at: Int): Long {
        var v = 0L
        for (i in 0 until ABS_OFF_BYTES) {
            v = (v shl BITS_PER_BYTE) or (b[at + i].toLong() and BYTE_MASK.toLong())
        }
        return v
    }
}

// 段字段偏移（相对记录头 / 相对 R2 头）；与 ErbResourceSection.write 的写序一一对应。
private val RESERVED_ZERO_TAIL = ByteArray(RESERVED_BYTES - 1)
private const val SHA16_BYTES = 16
private const val SHA16_FIELD_AT = 4
private const val ABS_OFF_FIELD_AT = 20
private const val BYTES_FIELD_AT = 28
private const val CRC_FIELD_AT = 32
private const val METHOD_FIELD_AT = 36
private const val RESERVED_TAIL_AT = 37
private const val RESERVED_BYTES = 8
private const val ABS_OFF_BYTES = 8
private const val INT_FIELD_BYTES = 4
private const val NAME_ID_FIELD_AT = 0
private const val R0_BYTES = 4
private const val TABLE_HEADER_BYTES = 8
private const val TABLE_OFFSET_ENTRY_BYTES = 4
private const val SCRATCH_BYTES = 8192
private const val BYTE_MASK = 0xFF
private const val BITS_PER_BYTE = 8

// ======================================================================
// 打包中间形态与字节源
// ======================================================================

/**
 * 单条内嵌资源的**明文**输入（写侧 API）：[name] 过资源面同名闸，[bytes] 为解压后明文
 * （sha16 与单条闸都按它判），[deflate] = true 时写侧先 raw deflate 再落盘（取件期解回）。
 */
class ErbResourceInput(val name: String, val bytes: ByteArray, val deflate: Boolean = false)

/**
 * 打包派生出的单条落盘记录（pack 的中间形态，不落段本身；落盘序 = 44 字节记录布局）：
 * nameId(4) + contentSha256 前 16 字节（对**明文**）+ absOff(8) + bytes(4，落盘字节数) +
 * crc32(4，对**落盘字节**) + reserved(8，[0]=method、其余恒零）。
 */
internal class ErbResourceStored(
    val name: String,
    val stored: ByteArray,
    val method: Int,
    val sha16: ByteArray,
    val plainSize: Int,
)

/** 取件字节源抽象：从绝对偏移 [absOff] 加 [local] 处读 [len] 字节；不可读返回 null。 */
internal fun interface ResourcePayloadSource {

    /**
     * 不可读（越界 / IO / 截断）返回 null，由调用方按「该条不可用」fail-closed 处理，
     * 不炸宿主。
     */
    fun read(absOff: Long, local: Int, len: Int): ByteArray?
}

/** 内存容器片字节源（decode 路径）：容器整字节组的只读切片视图。 */
internal class BytesPayloadSource(private val bytes: ByteArray) : ResourcePayloadSource {

    override fun read(absOff: Long, local: Int, len: Int): ByteArray? {
        val start = absOff + local
        val ok = len >= 0 && absOff >= 0 && start >= 0 && start + len.toLong() <= bytes.size
        return if (ok) bytes.copyOfRange(start.toInt(), (start + len).toInt()) else null
    }
}

/**
 * 文件字节源（decodeFile rebind 后的取件路）：**每次取件新开 FileChannel**，按 position
 * 前缀读满 [len] 字节即关。不映射（映射存活钉住文件）、不持常驻句柄（裁决 3）、不做
 * 对象池（铁律 4）；并行取件互不加锁（共享通道需外部同步的问题被「每次新开」绕开）。
 *
 * K1-PD 过渡：FileSystemPort 暂无定位读（readBytes 整读）；FileWindowPort.read 虽同语义但
 * 按文件实例化且不进 PlatformPorts、无工厂。此处以 FQN java.nio 保留原 pread 行为（不占
 * `import java.*` 计数）。iOS 替代：FileHandle.seek(toFileOffset:) + read(upToCount:)，
 * 或给 FileSystemPort 增 readBytesAt(path, offset, len) 后切端口。
 */
internal class FilePayloadSource(private val file: String) : ResourcePayloadSource {

    override fun read(absOff: Long, local: Int, len: Int): ByteArray? = when {
        len < 0 || absOff < 0 -> null
        len == 0 -> ByteArray(0)
        else -> readFromFile(file, absOff + local, len)
    }
}

private fun readFromFile(file: String, from: Long, len: Int): ByteArray? = try {
    java.nio.channels.FileChannel.open(
        java.nio.file.Path.of(file),
        java.nio.file.StandardOpenOption.READ,
    ).use { channel -> drainAt(channel, from, len) }
} catch (_: java.io.IOException) {
    null
}

private fun drainAt(channel: java.nio.channels.FileChannel, from: Long, len: Int): ByteArray? {
    val buffer = java.nio.ByteBuffer.allocate(len)
    var position = from
    var complete = true
    while (complete && buffer.hasRemaining()) {
        val n = channel.read(buffer, position)
        if (n <= 0) complete = false else position += n
    }
    return if (complete) buffer.array() else null
}

/** FNV-1a 64 槽散列（单源 = DeterministicDeriver；mask 必须是 2 的幂减一）。 */
internal fun erbResourceSlot(name: String, mask: Int): Int =
    (DeterministicDeriver.fnv1a64(name) and mask.toLong()).toInt()

/** SHA-256 对**解压后明文**，截前 16 字节（取件期判据字段，D2 逐条）。 */
internal fun erbResourceSha16(plain: ByteArray): ByteArray =
    defaultHashingPort().sha256(plain).copyOf(SHA16_TRUNCATE_BYTES)

/** CRC-32 对**落盘（压缩后）字节**（与 zip 同算法，非自造；装载期判据字段）。 */
internal fun erbResourceCrc32(stored: ByteArray): Int =
    defaultCompressionPort().crc32(stored, 0, stored.size).toInt()

/** raw deflate（nowrap，无 zlib 头；默认压缩档），经 CompressionPort 流式会话编码。 */
internal fun erbResourceDeflate(plain: ByteArray): ByteArray {
    val out = ByteWriter()
    val session = defaultCompressionPort().openZlibEncoder(
        CompressionPort.DEFAULT_LEVEL,
        true,
    ) { data, offset, length -> out.writeBytes(data.copyOfRange(offset, offset + length)) }
    session.write(plain, 0, plain.size)
    session.finish()
    return out.toByteArray()
}

/**
 * raw inflate（nowrap）：输出超 [maxPlainBytes]、[DataFormatException]、输入未消费完即
 * 终结 ⇒ 返回 null（**不回退 stored**：zlib 头流在这里必然失败，该条按不可用处理）。
 */
internal fun erbResourceInflate(stored: ByteArray, maxPlainBytes: Int): ByteArray? {
    // K1-PD 端口缺口：CompressionPort 暂无 raw（nowrap）inflate 会话；暂以 FQN java.util.zip
    // 保留原行为（不占 import 计数）。iOS 替代：给 CompressionPort 增 rawInflate 会话，
    // 或用 Compression.framework / NSData 的 zlib raw 解压。
    val inflater = java.util.zip.Inflater(true)
    return try {
        inflateAll(inflater, stored, maxPlainBytes)
    } catch (_: java.util.zip.DataFormatException) {
        null
    } finally {
        inflater.end()
    }
}

private fun inflateAll(inflater: java.util.zip.Inflater, stored: ByteArray, maxPlainBytes: Int): ByteArray? {
    inflater.setInput(stored)
    val out = ByteWriter()
    val buf = ByteArray(SCRATCH_BYTES)
    var failed = false
    while (!failed && !inflater.finished()) {
        val n = inflater.inflate(buf)
        failed = (n == 0 && (inflater.needsInput() || inflater.needsDictionary())) ||
            out.size + n > maxPlainBytes
        if (!failed && n > 0) out.writeBytes(buf.copyOfRange(0, n))
    }
    return if (failed) null else out.toByteArray()
}

private const val SHA16_TRUNCATE_BYTES = 16
private const val EMPTY_SLOT = -1
private const val SIZE_UNKNOWN = -1
private const val SIZE_BROKEN = -2

// ======================================================================
// 常驻索引
// ======================================================================

/** 常驻平行数组束（装载期一次性建、不淘汰，D3）：索引元数据的唯一持有形态。 */
internal class ErbResourceRecords(
    val names: Array<String>,
    val sha16: ByteArray,
    val absOff: LongArray,
    val bytes: IntArray,
    val methods: IntArray,
    val crcs: IntArray,
)

/**
 * 常驻资源索引：平行数组 + 开放寻址桶。
 *
 * - 桶数 = 不小于条目数两倍的最小 2 的幂（负载因子上限 0.5）；槽散列 [erbResourceSlot]
 *   单源、写读同函数；线性探测、空槽终止；装载建桶无 indexOf 式线性扫（T15 钉）。
 * - `keys()` 升序缓存；`size()` 对 stored 直取记录字节数（不读容器），对 deflate 首趟
 *   解压后把逻辑长度缓存进 sizeCache，**第二次 size 不重解压**（T16 钉）。
 * - `open()` 一趟读：payload 读落盘字节 → method=deflate 先 raw inflate → 对解压明文判
 *   sha16；红/坏 ⇒ 该条返回 null + 一次性 WARN（[warnSink] 缺省空函，宿主 attach 时接
 *   日志面），**包保留**不降级。
 * - 线程口径与其余 mod 面一致（只在 VM 线程调用）；本类不做线程安全承诺，无静态可变
 *   全局（全部状态挂实例）。运行期原语分治在 [ErbResourceIndexOps]。
 */
class ErbResourceIndex internal constructor(
    internal val records: ErbResourceRecords,
    internal var payload: ResourcePayloadSource,
) {

    /** 一次性 WARN 的落痕口（缺省空函；ModResourceStore.attach 时接宿主日志面）。 */
    internal var warnSink: (String) -> Unit = {}

    internal val bucketCount: Int = ErbResourceIndexOps.resourceBucketCount(records.names.size)

    internal val bucketMask: Int = bucketCount - 1

    internal val buckets: IntArray = ErbResourceIndexOps.buildResourceBuckets(records.names, bucketMask)

    internal val sizeCache: IntArray = IntArray(records.names.size) { i ->
        if (records.methods[i] == ErbResourceSection.METHOD_STORED) records.bytes[i] else SIZE_UNKNOWN
    }

    internal val warned = HashSet<String>()

    private val sortedKeys: List<String> by lazy { records.names.sorted() }

    /** 取件期 inflate 实跑计数（测试诊断口：T16 钉「第二次 size 不重解压」）。 */
    internal var inflateCountForTest: Int = 0
        internal set

    val count: Int get() = records.names.size

    /** 全部资源名（升序，缓存）。 */
    fun keys(): List<String> = sortedKeys

    /** 名字是否在索引内（非法名与缺失一样返回 false；API 面先过名字闸再进来）。 */
    fun exists(name: String): Boolean = ErbResourceIndexOps.lookup(this, name) != null

    /**
     * 逻辑长度：stored 直取记录字节数（不读容器、不做 sha 判）；deflate 首趟解压后
     * 缓存（解压失败或明文 sha 红 ⇒ null + 一次性 WARN，并记坏不再重解）。
     */
    fun size(name: String): Long? =
        ErbResourceIndexOps.lookup(this, name)?.let { ErbResourceIndexOps.sizeOfEntry(this, it) }

    /**
     * 取件：一趟读 → inflate → 明文 sha16 判；红/坏 ⇒ null + 一次性 WARN，包保留。
     * 成功时顺手把逻辑长度缓存进 sizeCache（「首趟（取件或首判）缓存」口径）。
     */
    fun open(name: String): ByteArray? =
        ErbResourceIndexOps.lookup(this, name)?.let { ErbResourceIndexOps.openOfEntry(this, it) }

    /** 把取件字节源从内存容器片切到文件 pread（decodeFile 装配链专用）。 */
    internal fun rebindFile(file: String) {
        payload = FilePayloadSource(file)
    }

    /** 落盘字节原样重出（重编码保真 / roundtrip 逐字节对比用）。 */
    internal fun storedEntries(): List<ByteArray> =
        (0 until count).map { i ->
            payload.read(records.absOff[i], 0, records.bytes[i])
                ?: error("资源段落盘字节不可读：${records.names[i]}")
        }

    internal fun slotOfForTest(name: String): Int = erbResourceSlot(name, bucketMask)

    internal fun probeStepsForTest(name: String): Int = ErbResourceIndexOps.probeSteps(this, name)
}

/** 索引运行期原语（size/open 的取件解析、开放寻址查找与建桶；文件级私有对象）。 */
private object ErbResourceIndexOps {

    fun sizeOfEntry(index: ErbResourceIndex, i: Int): Long? {
        val cached = index.sizeCache[i]
        if (cached >= 0) return cached.toLong()
        val resolved = if (cached == SIZE_BROKEN) BROKEN_RESULT else plainOf(index, i)
        return when (val plain = resolved.plain) {
            null -> {
                if (cached != SIZE_BROKEN) index.sizeCache[i] = SIZE_BROKEN
                warnOnce(index, resolved.failMessage.orEmpty() + WARN_FALL_SUFFIX + index.records.names[i])
                null
            }
            else -> {
                index.sizeCache[i] = plain.size
                plain.size.toLong()
            }
        }
    }

    fun openOfEntry(index: ErbResourceIndex, i: Int): ByteArray? {
        val resolved = plainOf(index, i)
        val plain = resolved.plain
        if (plain == null) {
            warnOnce(index, resolved.failMessage.orEmpty() + WARN_FALL_SUFFIX + index.records.names[i])
            return null
        }
        index.sizeCache[i] = plain.size
        return plain
    }

    fun lookup(index: ErbResourceIndex, name: String): Int? {
        var slot = erbResourceSlot(name, index.bucketMask)
        var found: Int? = null
        var steps = 0
        while (found == null && steps <= index.bucketCount) {
            val entry = index.buckets[slot]
            if (entry == EMPTY_SLOT) return null
            if (index.records.names[entry] == name) {
                found = entry
            } else {
                slot = (slot + 1) and index.bucketMask
                steps += 1
            }
        }
        return found
    }

    fun probeSteps(index: ErbResourceIndex, name: String): Int {
        var slot = erbResourceSlot(name, index.bucketMask)
        var steps = 1
        while (steps <= index.bucketCount) {
            val entry = index.buckets[slot]
            if (entry == EMPTY_SLOT || index.records.names[entry] == name) return steps
            slot = (slot + 1) and index.bucketMask
            steps += 1
        }
        return steps
    }

    fun plainOf(index: ErbResourceIndex, i: Int): PlainResult {
        val records = index.records
        val stored = index.payload.read(records.absOff[i], 0, records.bytes[i])
        val plain = when {
            stored == null -> null
            records.methods[i] == ErbResourceSection.METHOD_DEFLATE -> {
                index.inflateCountForTest += 1
                erbResourceInflate(stored, ModResourceStore.MAX_RESOURCE_FILE_BYTES.toInt())
            }
            else -> stored
        }
        val digestOk = plain != null && erbResourceSha16(plain).contentEquals(
            records.sha16.copyOfRange(SHA16_BYTES * i, SHA16_BYTES * i + SHA16_BYTES),
        )
        return when {
            plain == null -> PlainResult(null, if (stored == null) READ_FAIL_PREFIX else INFLATE_FAIL_PREFIX)
            !digestOk -> PlainResult(null, SHA_FAIL_PREFIX)
            else -> PlainResult(plain, null)
        }
    }

    fun warnOnce(index: ErbResourceIndex, message: String) {
        if (index.warned.add(message)) index.warnSink(message)
    }

    /** 桶数 = 不小于条目数两倍（负载因子上限 0.5）的最小 2 的幂；条目数 1 起桶。 */
    fun resourceBucketCount(entries: Int): Int {
        var buckets = MIN_BUCKET_COUNT
        while (buckets < entries * BUCKET_LOAD_NUMERATOR) buckets = buckets shl 1
        return buckets
    }

    /** 开放寻址建桶：线性探测、空槽终止；禁 indexOf 式线性扫（T15 结构钉）。 */
    fun buildResourceBuckets(names: Array<String>, mask: Int): IntArray {
        val buckets = IntArray(mask + 1) { EMPTY_SLOT }
        for (i in names.indices) {
            var slot = erbResourceSlot(names[i], mask)
            while (buckets[slot] != EMPTY_SLOT) slot = (slot + 1) and mask
            buckets[slot] = i
        }
        return buckets
    }
}

private class PlainResult(val plain: ByteArray?, val failMessage: String?)

private val BROKEN_RESULT = PlainResult(null, "")

private const val MIN_BUCKET_COUNT = 2
private const val BUCKET_LOAD_NUMERATOR = 2
private const val READ_FAIL_PREFIX = "内嵌资源落盘字节不可读（IO 异常或区段越界），该条按不可用处理"
private const val INFLATE_FAIL_PREFIX = "内嵌资源解压失败（非 raw deflate 流或流损坏），该条按不可用处理"
private const val SHA_FAIL_PREFIX = "内嵌资源明文 SHA-256 校验不符（容器被改或摘要损坏），该条按不可用处理"
private const val WARN_FALL_SUFFIX = "："
