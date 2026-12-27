/**
 * C 档：依赖同模块 jvmMain 兄弟
 * FamilyDeclarations（samples/family/src/jvmMain/kotlin/com/kotera/port/modfamily/FamilyDeclarations.kt）
 */
package com.kotera.port.modfamily.roster

import com.kotera.port.modapi.EntityApi
import com.kotera.port.modapi.EntityId
import com.kotera.port.modapi.StorageApi
import com.kotera.port.modapi.get
import com.kotera.port.modapi.put
import com.kotera.port.modfamily.FamilyDeclarations

/**
 * 在册子嗣名册 —— mod 存储键 [FamilyDeclarations.CHILD_IDS] 的**唯一写穿点**。
 *
 * 名册的真源永远是存储键（逗号分隔的 [EntityId.raw]，按登记序）；本类持有的 `ids` 只是进程内写穿缓存：
 * 登记/摘除时同步落存储，读档时由 [reload] 重建。重建逐 id 经 [EntityApi.exists] 校验 ——
 * **EntityStore 是身份的权威源**，存储里残留的幽灵 id（实体已不存在）不进缓存，不会长出不存在的年龄、
 * 也不会被选成继任者；坏片段（非十进制）直接跳过，读档不该被一条脏数据整面弄崩。
 *
 * 为什么写穿只此一处：此前登记/退场/标死/reconcile 四个调用点各记一次「记得写穿」（铁律 11 的耦合泄漏）。
 * 收敛后只有 [add] / [remove] / [removeAll] 三条写路径，各自带写穿，新增调用点自动获得正确行为。
 */
internal class ChildRoster(private val entities: EntityApi, private val storage: StorageApi) {

    private val ids = mutableListOf<EntityId>()

    /** 在册条数（与 [FamilyModState.registeredChildren] 同口径）。 */
    val size: Int get() = ids.size

    /** 名册副本：给选择/抽样/继任结算这类「遍历期间可能改动名册」的相位用。 */
    fun snapshot(): List<EntityId> = ids.toList()

    /** 仅实体仍存在的在册成员：成长拍逐名推进年龄时的遍历面。 */
    fun live(): List<EntityId> = ids.filter { entities.exists(it) }

    /** 从存储重建（[FamilyMod.onLoad] 与 [FamilyMod.onSaveLoaded] 共用同一口径）。 */
    fun reload() {
        ids.clear()
        ids += persisted()
    }

    /** 登记一名子嗣并立即写穿。 */
    fun add(id: EntityId) {
        ids += id
        persist()
    }

    /** 摘除一名子嗣；真的摘掉了才写穿（幂等调用零写盘）。 */
    fun remove(id: EntityId): Boolean {
        if (!ids.remove(id)) return false
        persist()
        return true
    }

    /** 批量摘除（日拍 reconcile 用）；返回实际摘除条数，0 条时**零写盘**（普通成长拍不加额外 IO）。 */
    fun removeAll(retired: Set<EntityId>): Int {
        val before = ids.size
        ids.removeAll(retired)
        val removed = before - ids.size
        if (removed > 0) persist()
        return removed
    }

    /** 卸载时清缓存；**不写穿**（存储里的名册必须留到下次读档）。 */
    fun clear() {
        ids.clear()
    }

    private fun persist() {
        storage.put(FamilyDeclarations.CHILD_IDS, ids.joinToString(",") { it.raw.toString() })
    }

    private fun persisted(): List<EntityId> {
        val payload = storage.get(FamilyDeclarations.CHILD_IDS) ?: return emptyList()
        val raws = LinkedHashSet<Long>()
        for (part in payload.split(',')) {
            val raw = part.trim().toLongOrNull() ?: continue
            raws += raw
        }
        return raws.map(::EntityId).filter { entities.exists(it) }
    }
}
