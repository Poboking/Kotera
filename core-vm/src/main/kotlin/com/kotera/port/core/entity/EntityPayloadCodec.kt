package com.kotera.port.core.entity

import com.kotera.port.spi.ByteReader
import com.kotera.port.spi.ByteWriter

/**
 * [EntitySnapshot] ↔ 二进制的纯函数编解码（M4-1；.rt2 容器的**实体段**载荷，
 * 容器组装/CRC/分片归 SaveService 与 [com.kotera.port.core.save.SidecarSaveBundle]）。
 *
 * ## 布局（**大端**，与 .rt2 容器/注册表快照同口径；u16 = 无符号 16 位，本格式名长 ≤ 0xFFFF）
 *
 * ```
 * u32  version                        恒 2；未知版本拒绝（前向兼容另立）
 * u32  slotCount;  × u32 slot, u16 generation, u16 pkgShortId, u8 state, u16 archetypeIdx
 * u16  archetypeCount; × u16 len, utf8
 * u16  fieldCount;  × u16 len, utf8, u8 type(0=INT/1=STR), u8 entityRef(0/1)
 *        u32 intCount;  × u32 slot, i64 value
 *        u32 strCount;  × u32 slot, u16 len, utf8
 * u16  relationKindCount; × u16 len, utf8
 * u32  edgeCount;   × u64 from, u16 kindIdx, u64 to, i64 value
 * ```
 *
 * **v2 变更（关系投影协议）**：边尾部加 i64 边值。原生 RELATION 格是 Long 值，
 * 退场回写要无损就必须把值带进实体段；v1 的「只有端点」载荷记不住 100→200。
 * ABI-6 尚未冻结、无已发布存档，故直接拒载 v1（不做双版本读取面）。
 *
 * fail-closed（解码期逐项判界，损坏 = 拒载而不是带病恢复）：
 * 尾部截断 / 名长越 u16 域实读越界 / archetypeIdx、kindIdx 越各自名表 / state 非法 /
 * entityRef 字段出现非良构 EntityId —— 任一命中抛 [IllegalArgumentException]。
 *
 * K1 迁移：字节原语走 common 的 [ByteWriter]/[ByteReader]（固定大端，与旧
 * `DataOutputStream`/`ByteBuffer` 逐字节同构），UTF-8 走 stdlib `encodeToByteArray`/
 * `decodeToString`；本文件依赖 jvmMain 的 [EntitySnapshot]/[EntityIdCodec]，故仍留 jvmMain。
 */
object EntityPayloadCodec {

    private const val VERSION: Int = 2

    private const val TYPE_INT: Byte = 0
    private const val TYPE_STR: Byte = 1

    /** ByteReader 越界异常消息前缀（core-platform 固定文案）；用于把定长字段截断包成存档口径。 */
    private const val BOUNDS_MARKER = "ByteReader 越界"

    /**
     * 编码（[snapshot] → 大端字节）。
     *
     * **不许按估算预分配定长缓冲**（2026-11-20 真机判例）：本方法原先用
     * `estimateSize` 的结果直接 `ByteBuffer.allocate`，而该估算对每个字段少算 8 字节
     * （[writeName] 的 u16 长度前缀 2 + 类型 1 + entityRef 1 + 计数 4），字段数一多就
     * 越过预分配 ⇒ `BufferOverflowException`（message 为 null，屏上只会显示成一句
     * 莫名其妙的「存档失败原因: stage=capture+encode BufferOverflowException:null」）。
     * 只在两三个字段的小内核上测不出：64 字节余量把这段欠账盖住了。
     *
     * 正确形态是**可增长写口**：[ByteWriter] 内部倍增扩容，正确性不依赖初始容量。
     */
    fun encode(snapshot: EntitySnapshot): ByteArray {
        val buf = ByteWriter()
        buf.writeInt(VERSION)
        buf.writeInt(snapshot.slots.size)
        for (s in snapshot.slots) {
            buf.writeInt(s.slot)
            buf.writeShort(s.generation)
            buf.writeShort(s.pkgShortId)
            buf.writeByte(s.state)
            buf.writeShort(s.archetypeIdx)
        }
        writeNameTable(buf, snapshot.archetypes)
        buf.writeShort(snapshot.fields.size)
        for (f in snapshot.fields) {
            writeName(buf, f.name)
            buf.writeByte((if (f.type == ComponentFieldType.INT) TYPE_INT else TYPE_STR).toInt())
            buf.writeByte(if (f.isEntityRef) 1 else 0)
            buf.writeInt(f.intValues.size)
            for (p in f.intValues) {
                buf.writeInt(p.slot)
                buf.writeLong(p.value)
            }
            buf.writeInt(f.strValues.size)
            for (p in f.strValues) {
                buf.writeInt(p.slot)
                writeName(buf, p.value)
            }
        }
        writeNameTable(buf, snapshot.relationKinds)
        buf.writeInt(snapshot.edges.size)
        for (e in snapshot.edges) {
            buf.writeLong(e.from)
            buf.writeShort(e.kindIdx)
            buf.writeLong(e.to)
            buf.writeLong(e.value)
        }
        return buf.toByteArray()
    }

    /** 解码（字节 → [snapshot]）；判据见类 KDoc。截断统一包成 [IllegalArgumentException]。 */
    fun decode(bytes: ByteArray): EntitySnapshot {
        val snapshot = try {
            readSnapshot(bytes)
        } catch (e: IllegalArgumentException) {
            // ByteReader 定长字段越界 = 实体段截断；语义校验（版本/计数非法等）原样上抛。
            if (e.message?.startsWith(BOUNDS_MARKER) == true) {
                throw IllegalArgumentException("实体段截断：剩余字节不足（共 ${bytes.size} 字节）", e)
            }
            throw e
        }
        validate(snapshot)
        return snapshot
    }

    private fun readSnapshot(bytes: ByteArray): EntitySnapshot {
        val buf = ByteReader(bytes)
        val version = buf.readInt()
        require(version == VERSION) { "实体段版本不支持: $version（本读取面只认 $VERSION）" }
        val slotCount = buf.readInt()
        val slots = ArrayList<EntitySnapshot.SlotSnapshot>(slotCount)
        repeat(slotCount) {
            val slot = buf.readInt()
            val gen = buf.readUnsignedShort()
            val pkg = buf.readUnsignedShort()
            val state = buf.readUnsignedByte()
            val archIdx = buf.readUnsignedShort()
            slots += EntitySnapshot.SlotSnapshot(slot, gen, pkg, state, archIdx)
        }
        val archetypes = readNameTable(buf, "原型")
        val fieldCount = buf.readUnsignedShort()
        val fields = ArrayList<EntitySnapshot.FieldSnapshot>(fieldCount)
        repeat(fieldCount) {
            val name = readName(buf, "字段")
            val type = when (buf.readUnsignedByte()) {
                TYPE_INT.toInt() -> ComponentFieldType.INT
                TYPE_STR.toInt() -> ComponentFieldType.STR
                else -> throw IllegalArgumentException("实体段字段 $name 的类型字节非法")
            }
            val isRef = when (buf.readUnsignedByte()) {
                0 -> false
                1 -> true
                else -> throw IllegalArgumentException("实体段字段 $name 的 entityRef 字节非法")
            }
            val intCount = buf.readInt()
            require(intCount >= 0) { "实体段字段 $name 的 int 值数为负" }
            val ints = ArrayList<EntitySnapshot.IntLongPair>(intCount)
            repeat(intCount) { ints += EntitySnapshot.IntLongPair(buf.readInt(), buf.readLong()) }
            val strCount = buf.readInt()
            require(strCount >= 0) { "实体段字段 $name 的 str 值数为负" }
            val strs = ArrayList<EntitySnapshot.IntStringPair>(strCount)
            repeat(strCount) { strs += EntitySnapshot.IntStringPair(buf.readInt(), readName(buf, "字段 $name 的值")) }
            fields += EntitySnapshot.FieldSnapshot(name, type, isRef, ints, strs)
        }
        val kinds = readNameTable(buf, "关系类型")
        val edgeCount = buf.readInt()
        require(edgeCount >= 0) { "实体段边数为负" }
        val edges = ArrayList<EntitySnapshot.EdgeSnapshot>(edgeCount)
        repeat(edgeCount) {
            val from = buf.readLong()
            val kindIdx = buf.readUnsignedShort()
            val to = buf.readLong()
            val value = buf.readLong()
            edges += EntitySnapshot.EdgeSnapshot(from, kindIdx, to, value)
        }
        require(buf.remaining == 0) {
            "实体段尾部有 ${buf.remaining} 字节残留（格式不符）"
        }
        return EntitySnapshot(slots, archetypes, fields, kinds, edges)
    }

    /** 语义校验（下标越界/状态非法/entity-ref 非良构；编解码两侧共用的出口闸）。 */
    private fun validate(s: EntitySnapshot) {
        for (slot in s.slots) {
            // state=0 = 空槽（generation 随快照走，见 EntitySnapshot 稀疏口径）；活槽三态校验。
            require(slot.state == 0 || EntityLifecycle.isValid(slot.state)) {
                "实体段槽 ${slot.slot} 的状态非法: ${slot.state}"
            }
            if (slot.state != 0) {
                require(slot.archetypeIdx in s.archetypes.indices) {
                    "实体段槽 ${slot.slot} 的原型下标 ${slot.archetypeIdx} 越界（共 ${s.archetypes.size}）"
                }
            }
            require(slot.generation in 0..EntityIdCodec.MAX_GENERATION) {
                "实体段槽 ${slot.slot} 的 generation 越域: ${slot.generation}"
            }
            require(slot.pkgShortId in 1..EntityIdCodec.MAX_PKG_SHORT_ID) {
                "实体段槽 ${slot.slot} 的 pkgShortId 越域: ${slot.pkgShortId}"
            }
        }
        for (e in s.edges) {
            require(e.kindIdx in s.relationKinds.indices) {
                "实体段边的类型下标 ${e.kindIdx} 越界（共 ${s.relationKinds.size}）"
            }
            require(EntityIdCodec.isWellFormed(e.from) && EntityIdCodec.isWellFormed(e.to)) {
                "实体段边端点不是良构 EntityId（from=${e.from.toString(16)} to=${e.to.toString(16)}）"
            }
        }
        for (f in s.fields) {
            if (f.isEntityRef && f.type == ComponentFieldType.INT) {
                for (p in f.intValues) {
                    require(EntityIdCodec.isWellFormed(p.value)) {
                        "实体段 entity-ref 字段 ${f.name} 的值不是良构 EntityId：${p.value.toString(16)}"
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // 名表
    // ------------------------------------------------------------------

    private fun writeNameTable(buf: ByteWriter, names: List<String>) {
        require(names.size <= 0xFFFF) { "名表超 u16 容量: ${names.size}" }
        buf.writeShort(names.size)
        for (n in names) writeName(buf, n)
    }

    private fun writeName(buf: ByteWriter, name: String) {
        val bytes = name.encodeToByteArray()
        require(bytes.size <= 0xFFFF) { "名字超 u16 容量（${bytes.size} 字节）: $name" }
        buf.writeShort(bytes.size)
        buf.writeBytes(bytes)
    }

    private fun readNameTable(buf: ByteReader, what: String): List<String> {
        val count = buf.readUnsignedShort()
        val out = ArrayList<String>(count)
        repeat(count) { out += readName(buf, what) }
        return out
    }

    private fun readName(buf: ByteReader, what: String): String {
        val len = buf.readUnsignedShort()
        require(buf.remaining >= len) {
            "$what 名长 $len 越出剩余字节（${buf.remaining}）——实体段截断"
        }
        val bytes = ByteArray(len)
        buf.readFully(bytes)
        return bytes.decodeToString()
    }
}
