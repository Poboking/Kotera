package com.eratw.port.core.mech.bodystate

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * 单角色身体状态载荷编解码（M6 bodystate）。
 *
 * 载荷布局（大端 DataOutput）：
 * - int 版本号（当前 [PAYLOAD_VERSION]）；
 * - int 衣物层位掩码；
 * - 四个 int 身体状态强度，顺序 = [BodyStateMachine.BODILY_STATES]（DRUNK/FATIGUE/BOUND/DAZED）。
 *
 * 读侧严格 fail-closed：截断、坏版本、越界强度、非法掩码位、互斥冲突、尾部多余字节一律抛异常；
 * 先完整解析并校验到临时变量，全部通过后才经公开 API 写回机器（原子提交，失败不改本机）。
 */
internal object BodyStateCodec {
    /** 载荷版本；升版时必须在 [decode] 兼容旧版。 */
    const val PAYLOAD_VERSION = 1

    /** 编码单角色状态为字节载荷。 */
    fun encode(machine: BodyStateMachine): ByteArray = ByteArrayOutputStream().use { out ->
        DataOutputStream(out).use { data ->
            data.writeInt(PAYLOAD_VERSION)
            data.writeInt(machine.clothing.raw())
            BodyStateMachine.BODILY_STATES.forEach { state ->
                data.writeInt(machine.strength(state))
            }
        }
        out.toByteArray()
    }

    /** 从字节载荷读入机器；任何非法输入都抛异常且不修改 [machine] 现有状态。 */
    fun decode(machine: BodyStateMachine, bytes: ByteArray) {
        val input = DataInputStream(ByteArrayInputStream(bytes))
        val version = input.readInt()
        require(version == PAYLOAD_VERSION) {
            "不支持的身体状态载荷版本：$version（期望 $PAYLOAD_VERSION）"
        }

        val parsedMask = input.readInt()
        require(parsedMask and ClothingMask.VALID_LAYER_MASK == parsedMask) {
            "存档衣物掩码含非法位或为负：$parsedMask"
        }

        val parsedStrengths = LinkedHashMap<BodyState, Int>()
        BodyStateMachine.BODILY_STATES.forEach { state ->
            val value = input.readInt()
            require(value in 0..machine.maxStrength) {
                "存档身体状态强度越界：$state=$value（允许 0..${machine.maxStrength}）"
            }
            parsedStrengths[state] = value
        }
        require(input.available() == 0) { "身体状态载荷存在多余字节" }

        val active = parsedStrengths.entries
            .filter { it.value > 0 }
            .map { it.key }
            .toMutableList()
        if (parsedMask != 0) active.add(BodyState.EXPOSED_CLOTH)
        BodyMutexTable.validateConsistency(active)

        applyToMachine(machine, parsedMask, parsedStrengths)
    }

    /** 校验全部通过后经公开 API 原子写回：先清空，再按解析值激活/穿衣。 */
    private fun applyToMachine(
        machine: BodyStateMachine,
        parsedMask: Int,
        parsedStrengths: Map<BodyState, Int>,
    ) {
        BodyStateMachine.BODILY_STATES.forEach { machine.deactivate(it) }
        machine.deactivate(BodyState.EXPOSED_CLOTH)
        parsedStrengths.forEach { (state, value) ->
            if (value > 0) machine.activate(state, value)
        }
        machine.clothing.setRaw(parsedMask)
    }
}
