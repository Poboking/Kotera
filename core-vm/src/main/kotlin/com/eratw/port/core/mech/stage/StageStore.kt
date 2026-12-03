package com.eratw.port.core.mech.stage

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * 阶段机的内存账本：角色下标 -> [StageState]，外加独占伙伴注册表（伙伴下标 -> 独占角色）。
 *
 * 独占注册表是**全局**的：同一伙伴不能同时被两个角色独占（判据③）。注册表只在
 * 进入独占阶段且伙伴已知时登记，降阶离开独占阶段时释放。
 */
class StageStore {
    private val states: MutableMap<Int, StageState> = LinkedHashMap()
    private val partnerHolders: MutableMap<Int, Int> = HashMap()

    /** 取角色状态；从未出现过的角色惰性建一个 STRANGER 空态（查询不报错）。 */
    fun state(chara: Int): StageState = states.getOrPut(chara) { StageState(chara) }

    /** 全部已建状态（日界衰减遍历用）。 */
    fun all(): Collection<StageState> = states.values

    /** 伙伴当前的独占角色；未被独占返回 null。 */
    fun partnerHolder(partner: Int): Int? = partnerHolders[partner]

    fun holdPartner(partner: Int, chara: Int) {
        partnerHolders[partner] = chara
    }

    fun releasePartner(partner: Int) {
        partnerHolders.remove(partner)
    }

    fun clear() {
        states.clear()
        partnerHolders.clear()
    }

    /** 累加一条数值轴并钳制到 `[0, maxAxis]`（负值增量同样钳制，不允许负轴）。 */
    fun addAxis(chara: Int, axis: StageAxis, delta: Int, maxAxis: Int) {
        val state = state(chara)
        val current = if (axis == StageAxis.AFFECTION) state.affection else state.intimacy
        val updated = clampAxis(current + delta, AXIS_FLOOR, maxAxis)
        if (axis == StageAxis.AFFECTION) {
            state.affection = updated
        } else {
            state.intimacy = updated
        }
    }

    /** 记一次互动事件：事件计数 +1，并刷新最近互动日（零互动衰减计时基准）。 */
    fun recordEvent(chara: Int, day: Int) {
        val state = state(chara)
        state.eventCount += 1
        state.lastInteractionDay = day
    }

    /**
     * 序列化为机制私有段载荷（版本号 + 角色数 + 逐角色定长字段）。
     * 容器魔数与段表由宿主侧车 `mech.bin` 负责（M0），本载荷不含容器头。
     */
    fun encode(): ByteArray {
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { data ->
            data.writeInt(PAYLOAD_VERSION)
            data.writeInt(states.size)
            for (state in states.values) {
                data.writeInt(state.chara)
                data.writeInt(state.stage.ordinal)
                data.writeInt(state.affection)
                data.writeInt(state.intimacy)
                data.writeInt(state.eventCount)
                data.writeInt(state.lastInteractionDay)
                data.writeInt(state.cooldownUntilDay)
                data.writeBoolean(state.exclusive)
                data.writeInt(state.exclusivePartner)
            }
        }
        return out.toByteArray()
    }

    /**
     * 读回 [encode] 的载荷；先清空旧账再重建（读档即替换，不与旧档合并）。
     * 版本高于本实现、阶段序号越界均 fail-closed 抛 [IllegalArgumentException]，不静默吞档。
     */
    fun decode(bytes: ByteArray) {
        val input = DataInputStream(ByteArrayInputStream(bytes))
        val version = input.readInt()
        require(version == PAYLOAD_VERSION) {
            "mech.stage 存档段版本不支持：读到 $version，本实现支持 $PAYLOAD_VERSION"
        }
        val count = input.readInt()
        clear()
        repeat(count) {
            val chara = input.readInt()
            val stageOrdinal = input.readInt()
            require(stageOrdinal in RelationStage.entries.indices) {
                "mech.stage 存档段非法阶段序号：$stageOrdinal（角色 $chara）"
            }
            val state = StageState(chara).apply {
                stage = RelationStage.entries[stageOrdinal]
                affection = input.readInt()
                intimacy = input.readInt()
                eventCount = input.readInt()
                lastInteractionDay = input.readInt()
                cooldownUntilDay = input.readInt()
                exclusive = input.readBoolean()
                exclusivePartner = input.readInt()
            }
            states[chara] = state
            if (state.exclusive && state.exclusivePartner != NO_PARTNER) {
                partnerHolders[state.exclusivePartner] = chara
            }
        }
    }

    companion object {
        /** 段载荷版本；升版时在 [decode] 兼容旧版。 */
        const val PAYLOAD_VERSION: Int = 1

        private const val AXIS_FLOOR: Int = 0
    }
}

/** 整数钳制到闭区间 `[min, max]`。 */
internal fun clampAxis(value: Int, min: Int, max: Int): Int = when {
    value < min -> min
    value > max -> max
    else -> value
}
