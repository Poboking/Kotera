package com.eratw.port.core.mech.bodystate

import com.eratw.port.core.mech.Mechanic
import com.eratw.port.core.mech.MechanicContext
import com.eratw.port.core.mech.MechanicSaveSection
import com.eratw.port.core.mech.MechanicTier
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * M6 bodystate 机制本体（`CONTRACT-HIMERA-W2.md` §3-M6）。
 *
 * 持有按角色下标的 [BodyStateMachine] 账本；W2 只提供机制与持久段，装配（进回合节拍、
 * 落 `mech.bin` 侧车、进 `MechanicCatalog`）归 W2.5，本路不碰 host 包。
 *
 * 持久化走 [BodyStateSaveSection]（实现 [MechanicSaveSection]）：段载荷 = 版本 + 角色数 +
 * 每角色（下标 + 载荷长度 + 载荷），外层 `mech.bin` 段框架由 M0 host 负责。
 */
class BodyStateMechanic(
    private val config: BodyStateConfig = BodyStateConfig(),
) : Mechanic {
    override val id: String = ID
    override val displayKey: String = DISPLAY_KEY
    override val defaultTier: MechanicTier = MechanicTier.STANDARD
    override val saveSection: MechanicSaveSection = BodyStateSaveSection(this)

    private val machines = LinkedHashMap<Int, BodyStateMachine>()

    /** 取（或惰性创建）某角色的身体状态机；负下标 fail-closed。 */
    fun machine(chara: Int): BodyStateMachine {
        require(chara >= 0) { "角色下标不能为负：$chara" }
        return machines.getOrPut(chara) { BodyStateMachine(config) }
    }

    /** 当前有状态账本的角色下标只读快照。 */
    fun charaIds(): Set<Int> = LinkedHashSet(machines.keys)

    /** 回合边界：所有角色推进 1 回合恢复曲线（本机制不消耗随机流）。 */
    override fun onTurnTick(ctx: MechanicContext) {
        machines.values.forEach { it.tickTurn(BodyStateMachine.DEFAULT_TURN_STEPS) }
    }

    /** 编码全部角色状态为机制段载荷（角色下标升序，保证字节确定性）。 */
    internal fun encodeAll(): ByteArray = ByteArrayOutputStream().use { out ->
        DataOutputStream(out).use { data ->
            data.writeInt(SECTION_VERSION)
            data.writeInt(machines.size)
            machines.toSortedMap().forEach { (chara, machine) ->
                data.writeInt(chara)
                val payload = BodyStateCodec.encode(machine)
                data.writeInt(payload.size)
                data.write(payload)
            }
        }
        out.toByteArray()
    }

    /**
     * 读入全部角色状态；坏版本、负角色下标、重复下标、负长度、截断或尾部多余字节一律抛异常，
     * 且先解析到临时表，全部成功后才替换本机账本（原子提交）。
     */
    internal fun decodeAll(bytes: ByteArray) {
        val input = DataInputStream(ByteArrayInputStream(bytes))
        val version = input.readInt()
        require(version == SECTION_VERSION) {
            "不支持的 bodystate 机制段版本：$version（期望 $SECTION_VERSION）"
        }
        val count = input.readInt()
        require(count >= 0) { "bodystate 角色数为负：$count" }

        val parsed = LinkedHashMap<Int, BodyStateMachine>()
        repeat(count) {
            val chara = input.readInt()
            require(chara >= 0) { "bodystate 存档角色下标为负：$chara" }
            require(chara !in parsed) { "bodystate 存档角色下标重复：$chara" }
            val length = input.readInt()
            require(length >= 0) { "bodystate 角色载荷长度为负：$length" }
            val payload = ByteArray(length)
            input.readFully(payload)
            val machine = BodyStateMachine(config)
            BodyStateCodec.decode(machine, payload)
            parsed[chara] = machine
        }
        require(input.available() == 0) { "bodystate 机制段存在多余字节" }

        machines.clear()
        machines.putAll(parsed)
    }

    companion object {
        /** 机制全局唯一 id（与 [MechanicSaveSection.sectionId] 同值）。 */
        const val ID = "mech.bodystate"

        /** 文案表键（三语由 W2.5 装配侧补；本路不写玩家可见字面量）。 */
        const val DISPLAY_KEY = "mech.bodystate.display"

        /** 机制段版本；升版必须在 [decodeAll] 兼容旧版。 */
        const val SECTION_VERSION = 1
    }
}

/**
 * bodystate 持久段：容器落侧车 `mech.bin`（M0 host 负责魔数/段表/CRC），
 * 本类只负责段 id、版本与载荷编解码。
 */
class BodyStateSaveSection(
    private val mechanic: BodyStateMechanic,
) : MechanicSaveSection {
    override val sectionId: String = BodyStateMechanic.ID
    override val version: Int = BodyStateMechanic.SECTION_VERSION
    override fun encode(): ByteArray = mechanic.encodeAll()
    override fun decode(bytes: ByteArray) = mechanic.decodeAll(bytes)
}
