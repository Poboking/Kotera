package com.eratw.port.core.lineage.growth

import com.eratw.port.core.lineage.LineageStage

/**
 * 成长三维向量 `(body, mind, charm)`（契约 §2-L3.1）。
 *
 * 三个分量均为 0..[MAX_COMPONENT] 的整数（日推进后钳制）；向量是不可变值对象，
 * 推进用 [plus] 产生新实例，状态机在 [GrowthState] 里原位替换。
 *
 * @property body 体魄。
 * @property mind 心智。
 * @property charm 魅力。
 */
data class GrowthVector(val body: Int, val mind: Int, val charm: Int) {

    /** 钳制到合法区间 0..[MAX_COMPONENT]。 */
    fun clamped(): GrowthVector = GrowthVector(
        body = body.coerceIn(MIN_COMPONENT, MAX_COMPONENT),
        mind = mind.coerceIn(MIN_COMPONENT, MAX_COMPONENT),
        charm = charm.coerceIn(MIN_COMPONENT, MAX_COMPONENT),
    )

    /** 分量相加后钳制（日推进入口）。 */
    fun plus(delta: GrowthVector): GrowthVector =
        GrowthVector(body + delta.body, mind + delta.mind, charm + delta.charm).clamped()

    companion object {
        /** 分量下界。 */
        const val MIN_COMPONENT: Int = 0

        /** 分量上界。 */
        const val MAX_COMPONENT: Int = 100

        /** 出生零向量。 */
        val ZERO: GrowthVector = GrowthVector(MIN_COMPONENT, MIN_COMPONENT, MIN_COMPONENT)
    }
}

/**
 * 各阶段的**每日增量表**（契约 §2-L3.1 只规定「三维向量日推进」，未给数值；
 * 本表是本路的缺省确定性口径，装配层可注入自定义配置，纯 JVM、无静态可变全局）。
 *
 * 缺省设计意图：婴儿期偏体魄、幼女期偏心智、少女期偏魅力、成年期三维均衡；
 * 增量在每个游戏日按当天所处阶段取一次，分量累加后钳制到 0..100。
 *
 * @property infant 婴儿档（0-14）每日增量。
 * @property juvenile 幼女档（15-29）每日增量。
 * @property maiden 少女档（30-44）每日增量。
 * @property adult 成年档（45+）每日增量。
 */
data class GrowthDailyConfig(
    val infant: GrowthVector,
    val juvenile: GrowthVector,
    val maiden: GrowthVector,
    val adult: GrowthVector,
) {

    /** 取某阶段的日增量；[LineageStage.DEAD] 不推进（返回零增量，正常流程不会走到）。 */
    fun deltaFor(stage: LineageStage): GrowthVector = when (stage) {
        LineageStage.INFANT -> infant
        LineageStage.JUVENILE -> juvenile
        LineageStage.MAIDEN -> maiden
        LineageStage.ADULT -> adult
        LineageStage.DEAD -> GrowthVector.ZERO
    }

    companion object {
        /**
         * 缺省增量表。
         *
         * 逐日累计锚点（出生向量 0，day 0 不 tick，day 1 起按年龄取档）：
         * day 30 = (44, 45, 31)，day 44 = (58, 59, 59)，day 60 = (74, 75, 75)。
         */
        val DEFAULT: GrowthDailyConfig = GrowthDailyConfig(
            infant = GrowthVector(body = 2, mind = 1, charm = 1),
            juvenile = GrowthVector(body = 1, mind = 2, charm = 1),
            maiden = GrowthVector(body = 1, mind = 1, charm = 2),
            adult = GrowthVector(body = 1, mind = 1, charm = 1),
        )
    }
}
