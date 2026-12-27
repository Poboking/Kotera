/**
 * C 档：引 mod-api jvmMain 的 ModLogger（mod-api/src/jvmMain/kotlin/com/kotera/port/modapi/ModContext.kt）；依赖 jvmMain
 * 生成代码 FamilyFacade（samples/family/src/generated/kotlin/com/kotera/port/modfamily/generated/Family.kt；generated 仅经
 * jvmMain srcDir 接入）
 */
package com.kotera.port.modfamily.growth

import com.kotera.port.modapi.EntityApi
import com.kotera.port.modapi.EntityId
import com.kotera.port.modapi.EntityState
import com.kotera.port.modapi.ModLogger
import com.kotera.port.modapi.RandomApi
import com.kotera.port.modfamily.generated.FamilyFacade

/**
 * 千分比掷骰的上界：`rng.nextInt(1000) < mortalityPermille` 即「本拍这名候选死亡」。
 * 用「[0,1000) 与千分比比较」而不是浮点概率，边界不抖动；上界与
 * [FamilyDeclarations.MORTALITY_PERMILLE_KEY] 的声明范围 0..1000 同源。
 */
private const val MORTALITY_ROLL_BOUND = 1000

/**
 * 日拍第二步：时间驱动死亡抽样（ADR-015 D6 的 C 级触发，设置项
 * [FamilyDeclarations.MORTALITY_PERMILLE_KEY]）。本类**只掷骰、不落地** —— 抽中的候选由 [DailyTick]
 * 逐个交给 [DeathMarker]（A1 写路径唯一），这里不重复标死。
 *
 * ## 零消耗契约（本片最重要的隐藏契约）
 *
 * `permille <= 0`（声明缺省 0 = 关闭）时**在收集候选之前**直接返回空表：不读实体、不抽数、不记日志。
 * 默认配置下日拍的随机流位置必须与接线前逐位一致 —— [RandomApi] 是各 mod 独立的派生流，但改默认配置的
 * 消耗序同样会破坏 rng mod 的确定性复现，故这里不允许「抽了不用」。
 *
 * ## 候选集合（不扫全表、不加存储字段）
 *
 * 从在册名册推导（调用方传 [ChildRoster.snapshot]），来源只有两处：
 * 1. 每名在册子嗣的 `father` 引用 —— 父实体存在且**当前 ACTIVE** 才是候选（已 RETIRED 的不抽，
 *    下一拍由 [DeathMarker.reconcile] 收口）；
 * 2. `father` 为空（[EntityId.NULL]）的在册成员本身 —— 名册里的当主/父辈，视为「名册中的父辈」。
 *    有父引用者只是子嗣，不是本拍候选（子嗣的死亡不产生继任义务）。
 *
 * 两处来源合并后经 [LinkedHashSet] 去重（同一父辈可能被多名子嗣引用，当主也可能同时是别人的父辈），
 * 再按 [EntityId.raw] 升序固定抽样顺序 ⇒ 同种子同结果、日志与写盘顺序稳定（测试可逐位断言）。
 *
 * ## 每候选恰好一次
 *
 * 每个候选都抽且只抽一次，与候选是否被抽中无关；候选表是抽样前拍下的快照，同拍后续候选的掷骰不受
 * 前面命中影响。实际是否真的发生转移由 [DeathMarker.mark] 裁决（幂等）。
 */
internal class Mortality(
    private val entities: EntityApi,
    private val family: FamilyFacade,
    private val rng: RandomApi,
    private val logger: ModLogger,
) {

    /**
     * @param permille 千分比 0..1000（生产快照已按声明范围夹取/回落，这里只做 `<= 0` 的关闭判定）。
     * @return 抽中的候选（按 raw 升序）；`permille <= 0` 或空候选集时为空表。
     */
    fun sample(permille: Int, children: List<EntityId>): List<EntityId> {
        if (permille <= 0) return emptyList()
        val doomed = mutableListOf<EntityId>()
        for (candidate in candidates(children)) {
            if (rng.nextInt(MORTALITY_ROLL_BOUND) < permille) doomed += candidate
        }
        return doomed
    }

    /** 标死聚合日志（一条，不在逐名标死时刷屏）。 */
    fun logMarked(count: Int) {
        logger.info("mod.family mortality 时间驱动标死 n=$count")
    }

    /**
     * [sample] 的候选推导：在册子嗣的父辈 ∪ `father` 为空的在册成员，按 [EntityId.raw] 升序去重。
     *
     * 只碰本 mod 自己的名册与这些实体的一次 `father` 读取，不扫 `CHARA_NUM` 全表、不遍历实体段
     * （父辈枚举面另有 [deceasedHeads] 的继任用途，那是死后发现，与这里的「活人抽样」不是一件事）。
     * 已 RETIRED / 已销毁的条目在收集阶段就过滤 ⇒ 不会被抽，也不占用随机流。
     */
    private fun candidates(children: List<EntityId>): List<EntityId> {
        val candidates = LinkedHashSet<EntityId>()
        for (child in children) {
            if (!entities.exists(child) || entities.stateOf(child) == EntityState.RETIRED) continue
            val father = family.of(child).father
            if (father.isNull) {
                candidates += child
            } else if (entities.exists(father) && entities.stateOf(father) != EntityState.RETIRED) {
                candidates += father
            }
        }
        return candidates.sortedBy { it.raw }
    }
}
