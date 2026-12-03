package com.eratw.port.core.mech.stage

import com.eratw.port.core.mech.MechanicSaveSection

/**
 * 关系阶段机的持久段（CONTRACT-HIMERA-W2.md §0：机制持久化走 [MechanicSaveSection]，
 * 容器落宿主侧车 `mech.bin`，不写进 `core/save` 目录下的全局存档结构）。
 *
 * 段 id 与 [StageMechanic.id] 同值（`mech.stage`）；编解码委托给 [StageStore]，
 * 宿主在装载时调 [decode]、存档时调 [encode]。
 */
class StageSaveSection(
    private val mechanic: StageMechanic,
) : MechanicSaveSection {
    override val sectionId: String = StageMechanic.ID

    override val version: Int = StageStore.PAYLOAD_VERSION

    override fun encode(): ByteArray = mechanic.store.encode()

    override fun decode(bytes: ByteArray) {
        mechanic.store.decode(bytes)
    }
}
