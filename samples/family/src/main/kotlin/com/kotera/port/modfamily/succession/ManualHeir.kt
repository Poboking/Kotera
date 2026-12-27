/**
 * C 档：依赖同模块 jvmMain 兄弟
 * FamilyDeclarations（samples/family/src/jvmMain/kotlin/com/kotera/port/modfamily/FamilyDeclarations.kt）；
 * lineageCandidates（samples/family/src/jvmMain/kotlin/com/kotera/port/modfamily/succession/HeirSelection.kt）；
 * SuccessionView（samples/family/src/jvmMain/kotlin/com/kotera/port/modfamily/succession/RosterSnapshot.kt）
 */
package com.kotera.port.modfamily.succession

import com.kotera.port.modapi.EntityId
import com.kotera.port.modapi.get
import com.kotera.port.modapi.remove
import com.kotera.port.modfamily.FamilyDeclarations

/**
 * 手动继任的持久面：[FamilyDeclarations.MANUAL_HEIR] 的读写口径只此一份（[FamilyApi] 与日拍清扫共用）。
 */

/** 读 [FamilyDeclarations.MANUAL_HEIR] 并解析成 [EntityId]；缺键 / 空串 / 非十进制原文 ⇒ `null`。 */
internal fun pendingManualSuccessor(view: SuccessionView): EntityId? =
    view.storage.get(FamilyDeclarations.MANUAL_HEIR)?.trim()?.toLongOrNull()?.let(::EntityId)

/** 清掉显式指定（[FamilyApi.clearSuccessor] 与结算成功后的收口共用）。 */
internal fun clearPendingManualSuccessor(view: SuccessionView): Boolean =
    view.storage.remove(FamilyDeclarations.MANUAL_HEIR)

/**
 * `manual` 模式的日拍结算：**只有**存在显式指定、且该人确实是某位死者（[settleable] 里的家督位）的
 * 直系在册候选时，才按既有写回口径结算一支家族并清掉指定；否则整拍零写入。
 *
 * 为什么不是「一死就自动按指定人继任任何家族」：显式指定的是**一个人**，不是「所有家督位的通用
 * 继承者」；候选关系（`father` 指向死者）是唯一可信的归属判据，[lineageCandidates] 就是既有选择面
 * 用的同一份过滤，不另写第二条。
 *
 * 结算失败/该主人选已退场时**保留指定、不写盘**：让玩家/作者看到「指定还在但没生效」，
 * 比静默丢弃更可诊断（[FamilyApi] 的 KDoc 已写明脏值不抛）。
 */
internal fun succeedPendingManualHeir(
    view: SuccessionView,
    settleable: List<EntityId>,
) {
    val chosen = pendingManualSuccessor(view) ?: return
    for (head in settleable) {
        val isCandidate = lineageCandidates(view.children, head, view.entities, view.family)
            .any { it.id == chosen.raw.toString() }
        if (!isCandidate) continue
        val showTitles = view.settings.bool(FamilyDeclarations.SHOW_TITLES_KEY)
        view.settleSuccession(FamilyDeclarations.SUCCESSION_MANUAL, showTitles, head, chosen)
        clearPendingManualSuccessor(view)
        return
    }
}
