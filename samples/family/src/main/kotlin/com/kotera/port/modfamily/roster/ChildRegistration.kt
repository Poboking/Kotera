/**
 * C 档：依赖 jvmMain 生成代码
 * FamilyFacade（samples/family/src/generated/kotlin/com/kotera/port/modfamily/generated/Family.kt；generated 仅经
 * jvmMain srcDir 接入）；依赖同模块 jvmMain 兄弟
 * FamilyDeclarations（samples/family/src/jvmMain/kotlin/com/kotera/port/modfamily/FamilyDeclarations.kt）；
 * ChildRoster（samples/family/src/jvmMain/kotlin/com/kotera/port/modfamily/roster/ChildRoster.kt）
 */
package com.kotera.port.modfamily.roster

import com.kotera.port.modapi.EntityId
import com.kotera.port.modapi.RelationshipApi
import com.kotera.port.modapi.SettingsApi
import com.kotera.port.modapi.add
import com.kotera.port.modfamily.FamilyDeclarations
import com.kotera.port.modfamily.generated.FamilyFacade

/**
 * 登记一个孩子：建实体 → 写身份 → 挂父边 → 进名册。**建实体必须是第一步。**
 *
 * 依据 §23.2 硬约束 3 与 P2-1 的裁定：schema freeze 之后，`setStr` / `setInt` / `addRelation` 的失败模式
 * 只剩「实体不存在」，而实体就在上一行刚建出来 ⇒ **只要 create 成功，后续步骤结构上不会失败**，
 * 于是这笔多步写天然满足「提交阶段不可能失败」，不需要暂存、补偿或回滚机制。
 * `create` 自己是唯一会失败的（槽耗尽 / 世代耗尽退休），把它放最前面 = 失败时整笔什么都没发生。
 *
 * 标题写入受 per-mod 设置 [FamilyDeclarations.SHOW_TITLES_KEY] 控制（**每次调用现读**）：`false` 时
 * 写空串而不是跳过写入 —— 字段形状恒定，存档/读档两侧对同一孩子看到的值一致。设置读取放在
 * `create` 之前：设置面未装配时整笔连实体都不建，不留半个结构。
 *
 * 反向边由声明的 autoInverse 生成（`family.lineage`），业务不手写第二遍。
 */
internal class ChildRegistration(
    private val settings: SettingsApi,
    private val family: FamilyFacade,
    private val relationships: RelationshipApi,
    private val roster: ChildRoster,
) {

    /** @return 新孩子的稳定身份；调用方只该持久化这个，不该持久化 charIndex（§7 Mod 引用铁律）。 */
    fun adopt(title: String, father: EntityId?): EntityId {
        val showTitles = settings.bool(FamilyDeclarations.SHOW_TITLES_KEY)
        val child = family.create()
        child.title = if (showTitles) title else ""
        child.age = 0L
        if (father != null && !father.isNull) {
            child.father = father
            relationships.add(father, FamilyDeclarations.PARENT, child.id)
        }
        roster.add(child.id)
        return child.id
    }
}
