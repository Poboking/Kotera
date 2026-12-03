package com.eratw.port.core.mech.desire

import com.eratw.port.core.mech.MechanicSaveSection
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

/**
 * 欲望机制的持久段（SPI [MechanicSaveSection]）。
 *
 * 容器（魔数 + 段表 + CRC32）由 M0 宿主侧车 `mech.bin` 负责，本类只负责段内字节的
 * 确定性编解码；不写 `SaveData` / `SaveFormat`（契约 §0：那会让全局条目对账漂移）。
 *
 * 段内布局（大端 DataOutput）：
 * ```
 * int magic = 0x44534531 ("DSE1")
 * int version = 1
 * int charaCount
 * 每角色：int chara; int[4] 四轴; boolean peak; long seq; int ledgerCount;
 *         每条：int axisOrdinal; int appliedDelta; long seq; int sourceByteLen; bytes sourceUtf8
 * ```
 * 读侧只接受 [FORMAT_VERSION]；未来升版须在 [decode] 兼容旧版（SPI 契约）。
 * 坏魔数 / 坏版本 / 截断流一律抛 [IOException]，由宿主的单机制 fail-closed 隔离兜底。
 */
internal class DesireSaveSection(
    private val axisState: DesireAxisState,
    private val ledger: DesireLedger,
) : MechanicSaveSection {

    override val sectionId: String = DesireMechanic.ID
    override val version: Int = FORMAT_VERSION

    override fun encode(): ByteArray {
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { d ->
            d.writeInt(MAGIC)
            d.writeInt(FORMAT_VERSION)
            val charas = (axisState.knownCharas() + ledger.knownCharas()).sorted()
            d.writeInt(charas.size)
            for (chara in charas) {
                d.writeInt(chara)
                val values = axisState.rawAxes(chara) ?: IntArray(DesireAxis.entries.size)
                for (axis in DesireAxis.entries) {
                    d.writeInt(values[axis.ordinal])
                }
                d.writeBoolean(axisState.rawPeak(chara))
                d.writeLong(ledger.seqOf(chara))
                val records = ledger.snapshot(chara)
                d.writeInt(records.size)
                for (entry in records) {
                    d.writeInt(entry.axis.ordinal)
                    d.writeInt(entry.appliedDelta)
                    d.writeLong(entry.seq)
                    val sourceBytes = entry.source.toByteArray(Charsets.UTF_8)
                    d.writeInt(sourceBytes.size)
                    d.write(sourceBytes)
                }
            }
        }
        return out.toByteArray()
    }

    override fun decode(bytes: ByteArray) {
        val input = DataInputStream(ByteArrayInputStream(bytes))
        val magic = input.readInt()
        if (magic != MAGIC) {
            throw IOException("desire 段魔数不符：$magic")
        }
        val version = input.readInt()
        if (version != FORMAT_VERSION) {
            throw IOException("desire 段版本不支持：$version（当前 $FORMAT_VERSION）")
        }
        axisState.clear()
        ledger.clear()
        val charaCount = input.readInt()
        repeat(charaCount) {
            val chara = input.readInt()
            val values = IntArray(DesireAxis.entries.size)
            for (i in values.indices) {
                values[i] = input.readInt()
            }
            val peak = input.readBoolean()
            val nextSeq = input.readLong()
            val recordCount = input.readInt()
            val records = ArrayList<DesireSourceEntry>(recordCount)
            repeat(recordCount) {
                val ordinal = input.readInt()
                val axis = DesireAxis.entries.getOrNull(ordinal)
                    ?: throw IOException("desire 段未知轴序号：$ordinal")
                val appliedDelta = input.readInt()
                val entrySeq = input.readLong()
                val sourceLen = input.readInt()
                val sourceBytes = ByteArray(sourceLen)
                input.readFully(sourceBytes)
                records.add(
                    DesireSourceEntry(
                        axis = axis,
                        appliedDelta = appliedDelta,
                        source = String(sourceBytes, Charsets.UTF_8),
                        seq = entrySeq,
                    ),
                )
            }
            axisState.load(chara, values, peak)
            ledger.load(chara, records, nextSeq)
        }
    }

    companion object {
        const val FORMAT_VERSION = 1
        private const val MAGIC = 0x44534531
    }
}
