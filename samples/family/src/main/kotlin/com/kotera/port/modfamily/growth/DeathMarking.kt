/**
 * C 档：引 mod-api jvmMain 的 ModLogger（mod-api/src/jvmMain/kotlin/com/kotera/port/modapi/ModContext.kt）；依赖同模块 jvmMain
 * 兄弟 FamilyMod（samples/family/src/jvmMain/kotlin/com/kotera/port/modfamily/FamilyMod.kt）；
 * ChildRoster（samples/family/src/jvmMain/kotlin/com/kotera/port/modfamily/roster/ChildRoster.kt）
 */
package com.kotera.port.modfamily.growth

import com.kotera.port.modapi.EntityApi
import com.kotera.port.modapi.EntityId
import com.kotera.port.modapi.EntityState
import com.kotera.port.modapi.ModLogger
import com.kotera.port.modfamily.FamilyMod
import com.kotera.port.modfamily.roster.ChildRoster

/**
 * 死亡写路径（ADR-015 D1–D7）—— **A1（载体直接标死）/ A2（ERB `ENTITY_SET_STATE(id, 3)`）/ C（日拍
 * 抽样）三级触发的唯一落地点**，也是日拍 reconcile 步的执行体。后两者只负责触发：标 state / 摘名册 /
 * 写穿都回到这里，不允许另写一条标死链。
 *
 * - **D1**：死亡 ≡ 实体 `state = RETIRED`，不新增状态位、不建墓碑、不加存档字段。
 * - **D4/D5**：不删实体、不 unproject 角色行、不碰 `rosterGeneration`；PARENT/LINEAGE 关系边不断
 *   （断边只属于 `ENTITY_DESTROY` 的级联，**禁止**拿 `destroy` 当死亡用）。
 * - **D2**：实体段 state 与 mod 存储的名册是两份独立权威，这里显式对齐两者：先标 state，名册里若有就摘掉并写穿。
 * - **D7**：只记状态；家督继承在死亡后的下一日拍结算，不在本类里做。
 */
internal class DeathMarker(
    private val entities: EntityApi,
    private val roster: ChildRoster,
    private val logger: ModLogger,
) {

    /**
     * 标死一名实体（幂等）。
     *
     * - 实体已不存在或已是 RETIRED 时直接返回 `false`，不写 state、不写盘（零副作用），重复调用不会把
     *   已摘掉的名册再写一遍。
     * - 不在名册但实体存在且 ACTIVE（例如直接 `entities.create` 出来的父辈）：照常标 RETIRED 并返回
     *   `true`，名册无变化就不写盘 —— 这是既有行为（`FamilyRosterPersistenceTest` 的
     *   `retiredFatherKeepsChildEnumerableAndGrowing` 依赖它）。
     *
     * @return `true` = 本次真的发生了 ACTIVE/INACTIVE → RETIRED 的转移；`false` = 目标不存在或已 RETIRED。
     */
    fun mark(child: EntityId): Boolean {
        if (!entities.exists(child) || entities.stateOf(child) == EntityState.RETIRED) return false
        entities.setState(child, EntityState.RETIRED)
        roster.remove(child)
        return true
    }

    /**
     * 日拍第一步：把「实体段已是 RETIRED、名册里还留着」的子嗣摘掉，并把结果写穿一次
     * [FamilyDeclarations.CHILD_IDS]（ADR-015 D2/D7 的跨权威对齐步）。
     *
     * ## 为什么必须有这一步
     *
     * 死亡的第二条触发是 ERB 直调 `ENTITY_SET_STATE(id, 3)`（`core-vm` 的 `ENTITY_SET_STATE` 只改实体段
     * state，**不碰**本 mod 存储的名册）；实体段 state 与名册是两份独立权威（D2）。没有这一步，已标死的
     * 子嗣会随名册继续长年龄，读档后还会随 [FamilyDeclarations.CHILD_IDS] 退回在册。
     *
     * ## 口径
     *
     * - 判据 = 在册 + 实体真存在 + `stateOf == RETIRED`。实体已不存在（被销毁的悬空 id）**不动**：那不是
     *   死亡而是幽灵条目，交给读档路径的 `exists` 过滤（D3：旧档无 RETIRED 记录即活着）。
     * - 不删实体、不断 PARENT/LINEAGE 边、不碰 `rosterGeneration`（D4/D5）；只改名册这一份权威。
     * - **幂等**：本拍无摘除 ⇒ 不写盘、不记日志（普通成长拍零额外开销）；有摘除才写穿一次并记一条 INFO。
     * - 遍历对象是名册快照，复杂度 O(在册子嗣数)，每项一次 `exists` + 一次 `stateOf`。
     *
     * @return 本拍摘除的条数（0 = 名册与实体段本就一致）。
     */
    fun reconcile(): Int {
        val retired = roster.snapshot().filter { entities.exists(it) && entities.stateOf(it) == EntityState.RETIRED }
        if (retired.isEmpty()) return 0
        roster.removeAll(retired.toSet())
        logger.info("mod.family reconcile 摘除已标死子嗣 n=${retired.size}")
        return retired.size
    }
}

/**
 * 死亡：改状态不删实体。§7 的 RETIRED = 身份有效、退出常规轮询、**关系与数据都留着** ⇒ 族谱不断，
 * 引擎零增量（不激活 `cascadeOnDestroy`、不建墓碑机制，见 §22.7 第 20 条）。
 * 名单的移出同步写穿到 [FamilyDeclarations.CHILD_IDS]，否则读档后死者会随存档退回在册。
 *
 * 本函数是 A1 的入口，也是 A2 与 C 落地时的唯一写路径（语义细节见 [DeathMarker]）。
 *
 * @return `true` = 本次真的发生了 ACTIVE/INACTIVE → RETIRED 的转移；`false` = 目标不存在或已 RETIRED。
 */
fun FamilyMod.markDeceased(child: EntityId): Boolean = deathMarker.mark(child)
