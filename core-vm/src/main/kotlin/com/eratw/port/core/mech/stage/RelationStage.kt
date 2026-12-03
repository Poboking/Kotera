package com.eratw.port.core.mech.stage

/**
 * 关系阶段六阶（CONTRACT-HIMERA-W2.md §3-M3）。
 *
 * 恋慕 / 亲密不另立阶段：恋慕归并到 [CRUSH]、亲密归并到 [LOVER]，本机制不引入新语料语义。
 * 序号即阶位，门控比较与存档序列化都以 [ordinal] 为准；**只允许逐级迁移**，越级由
 * [StageMechanic.advanceTo] 显式拒绝（见 [StageBlockReason.SKIP_LEVEL]）。
 */
enum class RelationStage {
    /** 陌生：初始阶，降阶钳制的地板。 */
    STRANGER,

    /** 相识。 */
    ACQUAINTANCE,

    /** 朋友。 */
    FRIEND,

    /** 恋慕（含原语料的恋慕情绪，不另开阶段）。 */
    CRUSH,

    /** 恋人（含亲密关系，不另开阶段）。 */
    LOVER,

    /** 绑定 / 最深关系。 */
    BONDED,
    ;

    /** 升一阶；已在 [BONDED] 时返回 null。 */
    fun next(): RelationStage? = entries.getOrNull(ordinal + 1)

    /** 降一阶；已在 [STRANGER] 时返回 null（降阶钳制地板）。 */
    fun previous(): RelationStage? = entries.getOrNull(ordinal - 1)
}
