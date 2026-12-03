package com.eratw.port.core.mech.stage

/**
 * 关系阶段门控表（CONTRACT-HIMERA-W2.md §3-M3「`canUse(chara, comId)`（门控表，`comId` 集合参数化）」）。
 *
 * 语义是**限制表**：只登记「某个 `comId` 至少需要哪个阶段」，未登记的 `comId` 不限制。
 * - 表为空（关态）⇒ 任意阶段、任意 `comId` 全放行（判据②）。
 * - 已登记 `comId`：当前阶段序号 `>=` 要求序号才放行；STRANGER 永远过不了要求 FRIEND 的门。
 *
 * `comId` 是机制侧的命令/功能标识（如 `COMF460`），具体取值由 W2.5 装配与语料命令表对接，
 * 本包不硬编码任何语料命令名。
 */
class StageGateTable(
    private val requiredStage: Map<String, RelationStage> = emptyMap(),
) {
    /**
     * @param stage 角色当前阶段
     * @param comId 被门控的命令/功能标识
     * @return true = 可用；空表恒 true
     */
    fun allows(stage: RelationStage, comId: String): Boolean {
        val required = requiredStage[comId]
        // 空表（关态）或未登记 comId 均放行；短路保证 required 为 null 时不比较序号。
        return requiredStage.isEmpty() || required == null || stage.ordinal >= required.ordinal
    }

    /** 表内登记的受限 `comId` 集合（参数化面，供装配/测试核对）。 */
    val gatedComIds: Set<String> get() = requiredStage.keys

    companion object {
        /** 关态空表：全放行。 */
        val EMPTY: StageGateTable = StageGateTable(emptyMap())

        /** 按 `comId to 最低阶段` 成对构造。 */
        fun of(vararg rules: Pair<String, RelationStage>): StageGateTable =
            StageGateTable(rules.toMap())
    }
}
