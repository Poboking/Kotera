package com.eratw.port.core.lineage.growth

import com.eratw.port.core.lineage.LineageStage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException

/** growth 快照形状错误（版本 / 截断 / 越界）。 */
class GrowthFormatException(message: String) : Exception(message)

/**
 * growth 状态快照编解码（契约判据⑤：跨档续算必须经真实序列化往返）。
 *
 * 布局（大端，与 `DataOutputStream` 一致）；这是本路自定的 growth 段格式，
 * 后续 L7.2 `core/lineage/save` 路应把 [encode] / [decode] 的字节作为 `growth` 段
 * 嵌进 `HMRMECH1` 侧车容器（本路不碰 save 包，见交付「需组长接线」）：
 *
 * ```
 * version          i32   当前 1
 * 子嗣数            i32
 * 每子嗣：
 *   chara          i32
 *   birthDay       i32
 *   lastDay        i32
 *   body/mind/charm i32 × 3
 *   adult          i8    0/1
 *   bornEmitted    i8    0/1
 *   stageOrdinal   i8
 *   firedCount     i32
 *   firedDay       i32 × firedCount
 * ```
 *
 * 读侧 fail-closed：版本不符 / 截断 / 分量越界 / 阶段序号越界 / 数量越界均抛 [GrowthFormatException]。
 */
object GrowthPayload {

    /** 当前 payload 版本。 */
    const val PAYLOAD_VERSION: Int = 1

    /** 读侧子嗣数上限（挡住坏 payload 打爆内存）。 */
    const val MAX_STATES: Int = 65536

    /** 读侧单子嗣里程碑数上限（四里程碑，留余量到 64）。 */
    const val MAX_FIRED_PER_STATE: Int = 64

    private const val HEADER_BYTES: Int = 8
    private const val STATE_FIXED_BYTES: Int = 32

    /** 把全部子嗣状态序列化为 payload（按插入序）。 */
    fun encode(states: Collection<GrowthState>): ByteArray {
        val buffer = ByteArrayOutputStream(HEADER_BYTES + states.size * STATE_FIXED_BYTES)
        val out = DataOutputStream(buffer)
        out.writeInt(PAYLOAD_VERSION)
        out.writeInt(states.size)
        for (state in states) {
            out.writeInt(state.chara)
            out.writeInt(state.birthDay)
            out.writeInt(state.lastDay)
            out.writeInt(state.vector.body)
            out.writeInt(state.vector.mind)
            out.writeInt(state.vector.charm)
            out.writeByte(if (state.adult) FLAG_ON else FLAG_OFF)
            out.writeByte(if (state.bornEmitted) FLAG_ON else FLAG_OFF)
            out.writeByte(state.stage.ordinal)
            out.writeInt(state.firedMilestones.size)
            for (day in state.firedMilestones) out.writeInt(day)
        }
        out.flush()
        return buffer.toByteArray()
    }

    /** 从 payload 重建状态列表（不经过事件抛点；事件由 [GrowthProcessor] 恢复后不再重放）。 */
    fun decode(bytes: ByteArray): List<GrowthState> {
        val input = DataInputStream(ByteArrayInputStream(bytes))
        try {
            val version = input.readInt()
            if (version != PAYLOAD_VERSION) failFormat("growth payload 版本不认识：$version（当前 $PAYLOAD_VERSION）")
            val count = input.readInt()
            if (count < 0 || count > MAX_STATES) failFormat("growth 子嗣数越界：$count")
            val result = ArrayList<GrowthState>(count)
            repeat(count) { result.add(readState(input)) }
            if (input.available() != NO_TRAILING_BYTES) {
                failFormat("growth payload 尾部多余 ${input.available()} 字节")
            }
            return result
        } catch (e: EOFException) {
            failFormat("growth payload 截断：${e.message}")
        } catch (e: IOException) {
            failFormat("growth payload 读取失败：${e.message}")
        }
    }

    private fun readState(input: DataInputStream): GrowthState {
        val chara = input.readInt()
        val birthDay = input.readInt()
        val lastDay = input.readInt()
        val body = input.readInt()
        val mind = input.readInt()
        val charm = input.readInt()
        val adult = input.readByte().toInt() == FLAG_ON
        val bornEmitted = input.readByte().toInt() == FLAG_ON
        val stageOrdinal = input.readByte().toInt()
        val firedCount = input.readInt()
        if (firedCount < 0 || firedCount > MAX_FIRED_PER_STATE) {
            failFormat("子嗣 $chara 的里程碑数越界：$firedCount")
        }
        val fired = LinkedHashSet<Int>(firedCount)
        repeat(firedCount) { fired.add(input.readInt()) }
        val stage = LineageStage.entries.getOrNull(stageOrdinal)
            ?: failFormat("子嗣 $chara 的阶段序号越界：$stageOrdinal")
        if (body !in GrowthVector.MIN_COMPONENT..GrowthVector.MAX_COMPONENT ||
            mind !in GrowthVector.MIN_COMPONENT..GrowthVector.MAX_COMPONENT ||
            charm !in GrowthVector.MIN_COMPONENT..GrowthVector.MAX_COMPONENT
        ) {
            failFormat("子嗣 $chara 的向量分量越界：($body,$mind,$charm)")
        }
        return GrowthState(
            chara = chara,
            birthDay = birthDay,
            lastDay = lastDay,
            vector = GrowthVector(body, mind, charm),
            adult = adult,
            bornEmitted = bornEmitted,
            firedMilestones = fired,
            stage = stage,
        )
    }

    /** 统一 fail-closed 出口（显式 throw 收敛在这一个函数里，便于 detekt ThrowsCount）。 */
    private fun failFormat(message: String): Nothing = throw GrowthFormatException(message)

    private const val FLAG_OFF: Int = 0
    private const val FLAG_ON: Int = 1
    private const val NO_TRAILING_BYTES: Int = 0
}
