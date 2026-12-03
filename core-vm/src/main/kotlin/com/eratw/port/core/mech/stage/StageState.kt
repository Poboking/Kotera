package com.eratw.port.core.mech.stage

/** 未指定独占伙伴的哨兵值（与 SPI 的运行期角色下标同一整数域，`-1` 不是合法角色）。 */
internal const val NO_PARTNER: Int = -1

/**
 * 单个角色的关系阶段可变状态（机制实例内状态，纯 JVM、无静态可变全局）。
 *
 * 状态只挂在 [StageMechanic] 持有的 [StageStore] 上；持久化由 [StageSaveSection] 负责，
 * 不写进 `core/save` 目录下的全局存档结构（CONTRACT-HIMERA-W2.md §0：机制段走侧车 `mech.bin`）。
 */
class StageState(
    val chara: Int,
) {
    var stage: RelationStage = RelationStage.STRANGER
    var affection: Int = 0
    var intimacy: Int = 0
    var eventCount: Int = 0
    var lastInteractionDay: Int = 0
    var cooldownUntilDay: Int = 0
    var exclusive: Boolean = false
    var exclusivePartner: Int = NO_PARTNER

    fun toSnapshot(): StageSnapshot = StageSnapshot(
        chara = chara,
        stage = stage,
        affection = affection,
        intimacy = intimacy,
        eventCount = eventCount,
        exclusive = exclusive,
        exclusivePartner = exclusivePartner,
        lastInteractionDay = lastInteractionDay,
        cooldownUntilDay = cooldownUntilDay,
    )
}
