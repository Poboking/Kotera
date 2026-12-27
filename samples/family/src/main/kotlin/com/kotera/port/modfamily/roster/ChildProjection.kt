package com.kotera.port.modfamily.roster

import com.kotera.port.modapi.EntityId
import com.kotera.port.modapi.RosterProjectionApi

/**
 * 子嗣登场/退场的投射面（F2）：经 [RosterProjectionApi] 上下原版角色行，**只把世代快照留在内存**。
 *
 * 调用序列严格按 §7：先读 `rosterGeneration` 快照世代，再 `project`；成功时只把世代连同 [EntityId]
 * 留在内存，返回给调用方的 charIndex 是瞬时行号，落存储、写存档、当业务主键一律禁止。原版对应
 * `ADDVOIDCHARA` 的伪角色尾部追加。
 *
 * 世代快照是自检凭据而不是行号：行排列/删除随时令 charIndex 失效，[charIndexOf] 用前经
 * `charIndexOfChecked` 现换当前行号，世代过期（行排列/删除过）或未登场一律 -1，调用方须重新投射。
 *
 * TODO(verify)：登场/退场是移植侧 RT2 自建业务调用点，原版 ERB 无同名函数可比；
 * 卡点 = 无官方 SDK 可比，只能以 §23.2 F2 调用场景与真引擎纵向切片作依据。
 */
internal class ChildProjection(private val roster: RosterProjectionApi) {

    private val presented = mutableMapOf<EntityId, Long>()

    /** 已登场条数（只数在册的投射，不含已退场者）。 */
    val size: Int get() = presented.size

    /** 为已建好的孩子申请一个原版角色行。@return 瞬时 charIndex；实体不存在 / 包短 ID 未注册时 -1。 */
    fun present(child: EntityId): Int {
        val generation = roster.rosterGeneration
        val row = roster.project(child)
        if (row >= 0) presented[child] = generation else presented.remove(child)
        return row
    }

    /** 拿登场时快照的世代现换当前行号；未登场或世代过期返回 -1。 */
    fun charIndexOf(child: EntityId): Int {
        val generation = presented[child] ?: return -1
        return roster.charIndexOfChecked(child, generation)
    }

    /** 退场：脱水并撤回角色行；成功即丢弃世代快照。 */
    fun withdraw(child: EntityId): Boolean {
        val withdrawn = roster.unproject(child)
        if (withdrawn) presented.remove(child)
        return withdrawn
    }

    /** 卸载时清快照；**不 unproject**（角色行归宿主撤销，卸载不是退场）。 */
    fun clear() {
        presented.clear()
    }
}
