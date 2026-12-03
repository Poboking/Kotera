package com.eratw.port.core.lineage.kojo

/**
 * 路由查询键（契约 HIMERA-W3 §2-L4.1，新增能力，无 C# 锚）。
 *
 * 四个维度全部用 Int 承载，保证索引与查询走原始类型、关态路径零分配：
 * - [archetype] 原型 id；
 * - [racePartMask] 种族部件位掩码，查询侧 0 表示不约束种族位；
 * - [stage] 成长阶段 id；
 * - [place] 地点 id。
 *
 * 键由调用方在查询时构造；本包不读语料、不接 app。
 */
data class RouteKey(
    val archetype: Int,
    val racePartMask: Int,
    val stage: Int,
    val place: Int,
)

/**
 * 路由结果 id。值类包裹字符串，避免结果列表外再引入一层身份对象。
 */
@JvmInline
value class RouteId(val value: String)

/**
 * 路由回退层级，ordinal 即 L1 → L4 的回退顺序（契约 §2-L4.1）。
 *
 * - [L1] 精确层：原型 + 种族位掩码相交 + 阶段 + 地点全约束；
 * - [L2] 阶段层：原型 + 掩码相交 + 阶段，地点放宽；
 * - [L3] 原型种族层：原型 + 掩码相交，阶段与地点放宽（契约表注「原型+种族位掩码」）；
 * - [L4] 通用子嗣兜底：无条件命中，仅当 L1-L3 均无命中时返回。
 */
enum class KojoRouteTier { L1, L2, L3, L4 }

/**
 * 一条注册路由条目。条目侧字段用 [WILDCARD]（-1）表示该维度不约束；
 * [racePartMask] 为 0 同样表示种族位通配（与查询侧 0 语义一致），非 0 时
 * 与查询键掩码按位与非零才算命中（掩码重叠取交集，契约判据③）。
 *
 * L4 条目忽略全部匹配维度，作为通用兜底无条件命中。
 */
data class KojoRouteEntry(
    val routeId: RouteId,
    val tier: KojoRouteTier,
    val archetype: Int = WILDCARD,
    val racePartMask: Int = MASK_WILDCARD,
    val stage: Int = WILDCARD,
    val place: Int = WILDCARD,
) {
    companion object {
        /** 条目侧通配值：该维度不参与匹配。 */
        const val WILDCARD: Int = -1

        /** 种族掩码通配值：不要求任何种族位。 */
        const val MASK_WILDCARD: Int = 0
    }
}
