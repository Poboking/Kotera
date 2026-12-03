package com.eratw.port.core.mech.stage

/**
 * 阶段机抛出的机制事件 id（只描述事实，不决定演出；经 [com.eratw.port.core.mech.MechanicContext.emit] 上报）。
 * 事件 id 是机制内部键，不是玩家可见文案；三语文案归 W2.5 装配与文案表（AGENTS §6）。
 */
object StageEvents {
    /** 升阶成功；arg = 新阶 [RelationStage.ordinal]。 */
    const val ADVANCED: String = "mech.stage.advanced"

    /** 降阶成功（含零互动衰减）；arg = 新阶 [RelationStage.ordinal]。 */
    const val DEMOTED: String = "mech.stage.demoted"

    /** 一次互动事件（[com.eratw.port.core.mech.Mechanic.onCharaEvent] 的事件名）。 */
    const val INTERACT: String = "mech.stage.interact"

    /** 零互动衰减降阶的审计原因标签（进结果 reason，不进文案表）。 */
    const val REASON_IDLE_DECAY: String = "idle-decay"
}
