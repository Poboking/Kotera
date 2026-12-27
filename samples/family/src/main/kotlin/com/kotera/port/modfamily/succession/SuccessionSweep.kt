/**
 * C 档：依赖 jvmMain 生成代码 FamilyKeys（samples/family/src/generated/kotlin/com/kotera/port/modfamily/generated/Family.kt；
 * generated 仅经 jvmMain srcDir 接入）；依赖同模块 jvmMain 兄弟
 * FamilyDeclarations（samples/family/src/jvmMain/kotlin/com/kotera/port/modfamily/FamilyDeclarations.kt）；
 * lineageCandidates、
 * selectHeir（samples/family/src/jvmMain/kotlin/com/kotera/port/modfamily/succession/HeirSelection.kt）；
 * succeedPendingManualHeir（samples/family/src/jvmMain/kotlin/com/kotera/port/modfamily/succession/ManualHeir.kt）；
 * SuccessionView（samples/family/src/jvmMain/kotlin/com/kotera/port/modfamily/succession/RosterSnapshot.kt）
 */
package com.kotera.port.modfamily.succession

import com.kotera.port.modapi.EntityId
import com.kotera.port.modapi.EntityState
import com.kotera.port.modapi.query
import com.kotera.port.modfamily.FamilyDeclarations
import com.kotera.port.modfamily.generated.FamilyKeys

/**
 * 成长日拍末尾的继任清扫：把「直系子嗣的父引用已是 RETIRED」的家督位传给下一任。
 *
 * 真实调用点 = 引擎每游戏日跑的 `family.growth` 任务（DailyTick.step 的 advanceOneDay 末尾）——
 * 这是本载体唯一被引擎自动推进的相位，继任结算落在这里，而不是 markDeceased 当拍：
 * 死亡只记状态，与「日拍结算」分层（引擎没有实体状态变更事件，见 mod-api EventApi/HookApi 面）。
 *
 * 写回只用既有字段：
 * - 新家督 `title` 继承死者的 `title`（[FamilyDeclarations.SHOW_TITLES_KEY] 为 true 且死者标题非空；
 *   关掉称号时整条标题面不写，与 [FamilyMod.adoptChild] 的现读口径一致）；
 * - 其余直系子嗣的 `father` 改挂新家督 —— 结算后不再有在册子嗣按 `father` 指死者 = 原父引用清理；
 * - 新家督自己的 `father` 清成 [EntityId.NULL]（他已不在任何人的子嗣位上）。
 *
 * **刻意不动 PARENT/LINEAGE 关系边**：§7 裁定 RETIRED 保留关系与数据（族谱不断），关系边记血缘
 * 历史，`father` 字段记「现任家督引用」；继任是照护关系转移，只改后者。
 *
 * `manual` 模式整拍不自动改（人工继任）；无候选时零写入（不发明人选、不崩、不记噪音日志）。
 *
 * 死者发现面见 [deceasedHeads]：除「在册子嗣的 father 引用」外还枚举实体段里 RETIRED 的家族实体，
 * 所以**子嗣已全部退场/从未有在册子嗣**的死者也会被结算义务覆盖。
 */
internal fun runSuccessionSweep(view: SuccessionView) {
    // 先判「本拍有没有可结算的死者」：没有就零设置读取（普通成长拍不需要继任设置，也不该因此报错）。
    // deceasedHeads 会枚举出已结算完的历史死者（D1 的 RETIRED 永久有效），它们没有在册直系候选 ⇒
    // 不读设置、不做无写入的选举 —— 普通与已结算完的成长拍都保持零设置读取。
    val heads = deceasedHeads(view)
    val settleable = heads.filter { head ->
        lineageCandidates(view.children, head, view.entities, view.family).isNotEmpty()
    }
    if (settleable.isEmpty()) return
    val mode = view.settings.enumName(FamilyDeclarations.SUCCESSION_MODE_KEY)
    if (mode == FamilyDeclarations.SUCCESSION_MANUAL) {
        succeedPendingManualHeir(view, settleable)
        return
    }
    val showTitles = view.settings.bool(FamilyDeclarations.SHOW_TITLES_KEY)
    settleable.forEach { head -> view.settleSuccession(mode, showTitles, head) }
}

/**
 * 结算一支家族：选人 → 继承称号 → 清新家督原父引用 → 其余直系改挂 → 记一条 INFO。
 *
 * [chosen] 非空 = 手动继任（调用方已按该父的直系候选校验过），跳过 [chooseSuccessor] 的按模式选人；
 * auto 路（eldest/youngest）传缺省 null，行为与接线前逐位一致。
 */
internal fun SuccessionView.settleSuccession(
    mode: String,
    showTitles: Boolean,
    head: EntityId,
    chosen: EntityId? = null,
) {
    val successor = chosen ?: selectHeir(this, head, null) ?: return
    val inheritedTitle = family.of(head).title
    if (showTitles && inheritedTitle.isNotBlank()) {
        family.of(successor).title = inheritedTitle
    }
    family.of(successor).father = EntityId.NULL
    reparentActiveChildren(this, head, successor)
    logger.info("family: 家督继任 mode=$mode 前任=${head.raw} 继任=${successor.raw}")
}

/** 其余在册直系子嗣改挂新家督；已销毁/已退场的条目不写（不动死者的字段）。 */
private fun reparentActiveChildren(view: SuccessionView, head: EntityId, successor: EntityId) {
    view.children
        .filter { it != successor }
        .filter { view.entities.exists(it) }
        .filter { view.entities.stateOf(it) != EntityState.RETIRED }
        .filter { view.family.of(it).father == head }
        .forEach { view.family.of(it).father = successor }
}

/**
 * 本拍要结算继任的死者：合并两处**真实可枚举**来源，按 raw 升序去重，保证多支家族同拍结算时
 * 日志/写回顺序稳定（测试可断言）。
 *
 * 1. **在册子嗣的 `father` 引用**：引用的父实体存在且状态为 RETIRED；
 * 2. **实体段按本 mod 原型枚举**：`entities.query(FamilyKeys.archetype, RETIRED)` —— 覆盖「子嗣已全部被
 *    摘除 / 从未有在册子嗣」的死者。只看子嗣反查的旧口径永远发现不了这类死者（子嗣被 reconcile 摘掉后
 *    父引用面就空了），而 D1 的死亡状态是永久的、结算义务不该因子嗣退场而消失。
 *
 * 不扫全表 `CHARA_NUM`、不新增存储字段：`query` 是实体面的既有查询面（与引擎 `ENTITY_QUERY` 同口径），
 * 原型过滤保证只碰本 mod 自己的实体。复杂度 O(在册子嗣数 + 本 mod 原型实体数)，每项一次
 * `exists`/`stateOf`；`father` 已销毁（`exists == false`）不算 —— 那不是死亡，是悬空引用，本拍不据此选人。
 */
internal fun deceasedHeads(view: SuccessionView): List<EntityId> {
    val heads = LinkedHashSet<EntityId>()
    for (child in view.children) {
        val father = view.family.of(child).father
        if (father.isNull || !view.entities.exists(father)) continue
        if (view.entities.stateOf(father) == EntityState.RETIRED) heads += father
    }
    heads += view.entities.query(FamilyKeys.archetype, EntityState.RETIRED)
    return heads.sortedBy { it.raw }
}
