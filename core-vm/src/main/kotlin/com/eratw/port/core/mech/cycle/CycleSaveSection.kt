package com.eratw.port.core.mech.cycle

import com.eratw.port.core.mech.MechanicSaveSection
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * 周期机制持久段（M2 cycle），落宿主侧车 `mech.bin`（容器魔数 / 段表 / CRC 归 M0 宿主，本类只管段载荷）。
 *
 * 段载荷二进制格式（大端，版本 [SAVE_VERSION]）：
 * ```
 * int version
 * int charaCount
 * repeat charaCount:
 *   int charaId
 *   int cycleAnchorDay
 *   int pregnancyDay
 *   int conceptionDay
 *   byte adult (0/1)
 *   int conceptionCount
 *   int lastTickGameDay
 *   int emittedMilestoneCount
 *   repeat emittedMilestoneCount: int milestoneDay
 * ```
 *
 * 解码先在本地重建完整表再原子替换 [CycleState]，坏档抛异常由宿主 fail-closed 隔离，不吞旧档。
 */
class CycleSaveSection(
    private val state: CycleState,
) : MechanicSaveSection {

    override val sectionId: String = CycleMechanic.ID
    override val version: Int = SAVE_VERSION

    override fun encode(): ByteArray {
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { data ->
            data.writeInt(SAVE_VERSION)
            val ids = state.charaIds().sorted()
            data.writeInt(ids.size)
            for (charaId in ids) {
                val entry = state.find(charaId) ?: continue
                data.writeInt(charaId)
                data.writeInt(entry.cycleAnchorDay)
                data.writeInt(entry.pregnancyDay)
                data.writeInt(entry.conceptionDay)
                data.writeByte(if (entry.adult) ADULT_YES else ADULT_NO)
                data.writeInt(entry.conceptionCount)
                data.writeInt(entry.lastTickGameDay)
                val milestones = entry.emittedMilestones.sorted()
                data.writeInt(milestones.size)
                for (milestone in milestones) {
                    data.writeInt(milestone)
                }
            }
        }
        return out.toByteArray()
    }

    override fun decode(bytes: ByteArray) {
        val input = DataInputStream(ByteArrayInputStream(bytes))
        val decodedVersion = input.readInt()
        require(decodedVersion == SAVE_VERSION) {
            "mech.cycle 存档版本不支持：$decodedVersion（当前 $SAVE_VERSION）"
        }
        val charaCount = input.readInt()
        val rebuilt = LinkedHashMap<Int, CycleCharaState>()
        repeat(charaCount) {
            val charaId = input.readInt()
            val entry = CycleCharaState().apply {
                cycleAnchorDay = input.readInt()
                pregnancyDay = input.readInt()
                conceptionDay = input.readInt()
                adult = input.readByte().toInt() == ADULT_YES
                conceptionCount = input.readInt()
                lastTickGameDay = input.readInt()
            }
            val milestoneCount = input.readInt()
            repeat(milestoneCount) {
                entry.emittedMilestones.add(input.readInt())
            }
            rebuilt[charaId] = entry
        }
        state.replaceAll(rebuilt)
    }

    companion object {
        const val SAVE_VERSION = 1
        private const val ADULT_NO = 0
        private const val ADULT_YES = 1
    }
}
