/**
 * C 档：依赖 jvmMain 生成代码
 * FamilyFacade（samples/family/src/generated/kotlin/com/kotera/port/modfamily/generated/Family.kt；generated 仅经
 * jvmMain srcDir 接入）；依赖同模块 jvmMain 兄弟
 * FamilyDeclarations（samples/family/src/jvmMain/kotlin/com/kotera/port/modfamily/FamilyDeclarations.kt）；
 * FamilyMod（samples/family/src/jvmMain/kotlin/com/kotera/port/modfamily/FamilyMod.kt）；
 * SuccessionView（samples/family/src/jvmMain/kotlin/com/kotera/port/modfamily/succession/RosterSnapshot.kt）
 */
package com.kotera.port.modfamily.succession

import com.kotera.port.modapi.EntityApi
import com.kotera.port.modapi.EntityId
import com.kotera.port.modapi.EntityState
import com.kotera.port.modfamily.FamilyDeclarations
import com.kotera.port.modfamily.FamilyMod
import com.kotera.port.modfamily.generated.FamilyFacade
import com.kotera.port.modfamily.lineage.SuccessionCandidate
import com.kotera.port.modfamily.lineage.SuccessionRule
import com.kotera.port.modfamily.lineage.succession

/**
 * 继任选择：从 [father] 的直系在册子嗣（或 [father] 为 null 时的全体在册子嗣）里，按 per-mod 设置
 * [FamilyDeclarations.SUCCESSION_MODE_KEY] 选出一名继任者。既有**真实自动调用点**（引擎每日跑的
 * `family.growth` 任务末尾的继任清扫，见 [DailyTick.step]），也供作者/上层在别的继任业务里显式调用；
 * 本函数自身只选人、不写状态 —— 需要落地时由调用方写回 `father` / `title`（自动路的写回口径见
 * [settleSuccession] 的 KDoc）。
 *
 * 规则（每次调用现读设置，不在 `onLoad` 缓存）：
 * - [FamilyDeclarations.SUCCESSION_ELDEST]：年龄最大者（缺省）；
 * - [FamilyDeclarations.SUCCESSION_YOUNGEST]：年龄最小者；
 * - [FamilyDeclarations.SUCCESSION_MANUAL]：不自动选，原样返回 [incumbent]（人工继任 = 不改现状）；
 * - 其它值（坏配置）：回落声明默认 `eldest`，不抛 —— **生产面**设置面已把坏持久化值解析成声明默认，
 *   这里是第二道防线（测试替身等不校验候选的装配面也能安全跑）。
 *
 * 候选池排除两类在册项：实体已不存在、实体状态已是 RETIRED（已退场者不继承家督位）。
 *
 * 排序语义不重造：直接复用 lineage 包的纯函数 [succession]（长幼维度的消歧、tie-break 与
 * `SuccessionTest` 钉的既有口径完全一致）。本载体的实体没有「世代」字段可读（生成视图只有
 * age/title/father），单家族候选同世代 ⇒ 世代差恒 0，长幼用年龄映射成 birthOrder。
 *
 * 读取设置在选人之前：设置面未注入时整次调用抛 `UnsupportedOperationException`（真宿主）/
 * `IllegalArgumentException`（测试替身），不留半个结果。
 *
 * @param father 只在该父代的直系子嗣里选；null 或 [EntityId.NULL] 表示全体在册子嗣。
 * @param incumbent 现任继任者；只在 `manual` 模式下作为返回值（其余模式忽略）。
 * @return 选中的继任者；没有候选（或无现任的 `manual`）时 null。
 */
fun FamilyMod.chooseSuccessor(father: EntityId? = null, incumbent: EntityId? = null): EntityId? =
    selectHeir(successionView, father, incumbent)

/** [chooseSuccessor] 的实现体（[FamilyApi] 的手动指定校验也走同一份候选口径）。 */
internal fun selectHeir(view: SuccessionView, father: EntityId?, incumbent: EntityId?): EntityId? {
    val mode = view.settings.enumName(FamilyDeclarations.SUCCESSION_MODE_KEY)
    val manual = mode == FamilyDeclarations.SUCCESSION_MANUAL
    // manual 不选人（原样返回现任），因此也不必枚举候选：省掉一次全名册扫描与实体查询。
    val candidates = if (manual) emptyList() else lineageCandidates(view.children, father, view.entities, view.family)
    val chosen = if (manual) null else succession(candidates, successionRuleFor(mode)).firstOrNull()
    return chosen?.let { EntityId(it.id.toLong()) } ?: incumbent.takeIf { manual }
}

/**
 * 在册子嗣 → lineage 候选：[father] 非空时只留其直系子嗣，悬空实体与**已退场（RETIRED）实体**跳过。
 *
 * 退场过滤的必要性：死亡走 [markDeceased] 时会把死者从在册表摘掉，但同拍/外部装配面仍可能给出
 * 「在册但已 RETIRED」的候选（台架直接 `setState`、存档恢复顺序等）；已退场者不得继承家督位，
 * 否则会选出一个再也发动不了的角色。
 *
 * `id` 用 [EntityId.raw] 的十进制原文（[SuccessionCandidate.id] 只做稳定身份与 tie-break，不参与业务
 * 语义）；年龄越大 birthOrder 越小（lineage 口径：越小越年长）。年龄映射用
 * `Long.MAX_VALUE - age` 而不是取负，避免 age 取到极值时溢出。
 */
internal fun lineageCandidates(
    children: List<EntityId>,
    father: EntityId?,
    entities: EntityApi,
    family: FamilyFacade,
): List<SuccessionCandidate> {
    val fatherFilter = father?.takeUnless { it.isNull }
    return children.mapNotNull { child ->
        if (!entities.exists(child)) return@mapNotNull null
        if (entities.stateOf(child) == EntityState.RETIRED) return@mapNotNull null
        val view = family.of(child)
        if (fatherFilter != null && view.father != fatherFilter) return@mapNotNull null
        SuccessionCandidate(
            id = child.raw.toString(),
            generationDifference = 0,
            birthOrder = Long.MAX_VALUE - view.age.coerceAtLeast(0L),
        )
    }
}

/** 设置原文 → lineage 规则；未知值回落声明默认 `eldest`，不抛（坏配置不该让继任直接崩掉）。 */
private fun successionRuleFor(mode: String): SuccessionRule =
    if (mode == FamilyDeclarations.SUCCESSION_YOUNGEST) SuccessionRule.YOUNGEST_FIRST else SuccessionRule.ELDEST_FIRST
