package com.kotera.port.core.mod

import com.kotera.port.core.vars.VariableStore

/**
 * 在场者帧读取器（M4；纯 JVM、无静态可变全局）。
 *
 * 一次 [read] = 一次快照：读 TARGET → 读锚点位置 → 扫角色表找同位置者 → 收关系槽 → 拼 metadata。
 * 全程只经 [WitnessStoreReader]，不持 store、不写任何变量；任何读数失败只降级为 null，
 * 绝不抛给调用方（witness 是旁路读数，不许把主流程带死）。
 *
 * 关态（[WitnessLayout.DISABLED] 或 `positionSlot == null`）= 零调用、恒 null。
 */
class WitnessFrameReader(
    private val reader: WitnessStoreReader,
    val layout: WitnessLayout,
) {
    /** 本读取器是否可能产帧（关态时宿主可据此整段旁路，连 reader 都不建）。 */
    val enabled: Boolean get() = layout.enabled

    /** 读一帧；锚点无效 / 位置读不到 = null（不产半截帧、不抛）。 */
    fun read(): WitnessFrame? {
        val slot = layout.positionSlot ?: return null
        return readAnchor(slot)?.let { anchor -> buildFrame(anchor, slot) }
    }

    private fun readAnchor(slot: Long): WitnessAnchor? {
        val count = reader.charaCount()?.takeIf { it > 0 }
        return count?.let { n ->
            reader.readInt(layout.targetVar, longArrayOf(layout.scalarIndex))
                ?.takeIf { no -> no in 0L until n.toLong() }
                ?.let { no ->
                    reader.readInt(layout.cflagVar, longArrayOf(no, slot))
                        ?.let { position -> WitnessAnchor(no, position, n) }
                }
        }
    }

    /** 在场者 = 与锚点同位置且不是锚点自身的角色行（按角色号升序，超限截断并置 truncated）。 */
    private fun buildFrame(anchor: WitnessAnchor, slot: Long): WitnessFrame {
        val slotOrder = layout.relationSlots.entries.toList()
        val present = (0 until anchor.charaCount)
            .map { it.toLong() }
            .filter { charaNo -> charaNo != anchor.charaNo }
            .filter { charaNo -> reader.readInt(layout.cflagVar, longArrayOf(charaNo, slot)) == anchor.position }
        val kept = present.take(layout.maxMembers)
        val members = kept.map { charaNo -> WitnessMember(charaNo, readRelations(charaNo, slotOrder)) }
        return WitnessFrame(
            anchor = anchor.charaNo,
            targetPosition = anchor.position,
            day = reader.readInt(layout.dayVar, longArrayOf(layout.scalarIndex)),
            time = reader.readInt(layout.timeVar, longArrayOf(layout.scalarIndex)),
            members = members,
            relations = renderRelations(members, slotOrder),
            truncated = present.size > kept.size,
        )
    }

    private fun readRelations(charaNo: Long, slotOrder: List<Map.Entry<String, Long>>): Map<String, Long> {
        val out = LinkedHashMap<String, Long>(slotOrder.size)
        for ((name, slot) in slotOrder) {
            reader.readInt(layout.cflagVar, longArrayOf(charaNo, slot))?.let { out[name] = it }
        }
        return out
    }

    /**
     * 关系键：每槽一键，值 = 该槽有读数的成员「角色号:值」升序逗号连。
     * 未灌过的格子读数是 0（CFLAG 缺省 0）也照搬 —— 0 的含义归宿主语料 / Mod（引擎不解释）；
     * 键集由布局决定，数据全空也出键（值为空串仅当整槽一格都读不到）。
     */
    private fun renderRelations(
        members: List<WitnessMember>,
        slotOrder: List<Map.Entry<String, Long>>,
    ): Map<String, String> {
        val out = LinkedHashMap<String, String>(slotOrder.size)
        for ((name, _) in slotOrder) {
            out["${layout.relationKeyPrefix}.$name"] = members
                .mapNotNull { member -> member.relations[name]?.let { value -> "${member.charaNo}:$value" } }
                .joinToString(",")
        }
        return out
    }

    companion object {
        /** 便捷构造：从会话 store 直接建读取器（生产实现走 [WitnessStoreReader.of]）。 */
        fun of(store: VariableStore, layout: WitnessLayout): WitnessFrameReader =
            WitnessFrameReader(WitnessStoreReader.of(store), layout)
    }
}
