package com.eratw.port.core.lineage.growth

import kotlin.math.sqrt

/**
 * 八原型收敛（契约 §2-L3.1：`score = 0.4 × maternal + 0.6 × (100 - distance)`，8 原型取最大）。
 *
 * 本路是新能力，契约未给原型名单与距离定义，以下为 lane 内确定性口径（无 C# 锚）：
 *
 * - 每个原型有一个三维**靶心向量** [GrowthArchetype.target]；
 * - `distance` = 子向量到靶心的**均方根距离** `sqrt(ΣΔ² / 3)`，分量域 0..100 故距离也落在 0..100，
 *   于是 `100 - distance` 非负且量纲与 [maternal] 一致；
 * - [maternal] 是该子嗣的母系浓度 / 母系权重（0..100），对同一子向量的 8 个候选是同一个常数，
 *   因此它只影响分数绝对值、不改变 argmax；
 * - 并列时按 [GrowthArchetype.entries] 声明序取**最靠前**者（严格大于才替换），保证确定性。
 *
 * 原型 id 用稳定小写串，供 L4.1 `kojo` 路由位掩码与存档使用；改名只改显示名、不改 id。
 */
enum class GrowthArchetype(val id: String, val target: GrowthVector) {
    /** 战士：高体魄。 */
    WARRIOR("warrior", GrowthVector(body = 96, mind = 18, charm = 12)),

    /** 法师：高心智。 */
    MAGE("mage", GrowthVector(body = 18, mind = 96, charm = 12)),

    /** 舞姬：高魅力。 */
    DANCER("dancer", GrowthVector(body = 24, mind = 26, charm = 96)),

    /** 骑士：体魄心智双高、魅力中上。 */
    KNIGHT("knight", GrowthVector(body = 88, mind = 72, charm = 70)),

    /** 贤者：心智魅力双高。 */
    SAGE("sage", GrowthVector(body = 30, mind = 88, charm = 84)),

    /** 斗姬：体魄魅力双高。 */
    AMAZON("amazon", GrowthVector(body = 84, mind = 30, charm = 78)),

    /** 游侠：三维均衡偏体魄心智。 */
    RANGER("ranger", GrowthVector(body = 72, mind = 74, charm = 70)),

    /** 偶像：魅力突出、心智中上。 */
    IDOL("idol", GrowthVector(body = 40, mind = 52, charm = 92)),
    ;

    /** 靶心分量是否合法（0..100）；枚举初始化时自检。 */
    init {
        require(target.body in GrowthVector.MIN_COMPONENT..GrowthVector.MAX_COMPONENT) {
            "原型 $id 靶心 body 越界：${target.body}"
        }
        require(target.mind in GrowthVector.MIN_COMPONENT..GrowthVector.MAX_COMPONENT) {
            "原型 $id 靶心 mind 越界：${target.mind}"
        }
        require(target.charm in GrowthVector.MIN_COMPONENT..GrowthVector.MAX_COMPONENT) {
            "原型 $id 靶心 charm 越界：${target.charm}"
        }
    }
}

/**
 * 一次原型收敛结果。
 *
 * @property archetype 取最大分的原型（并列时为声明序最靠前）。
 * @property score 收敛分 `0.4 × maternal + 0.6 × (100 - distance)`。
 * @property distance 子向量到命中原型靶心的均方根距离（0..100）。
 */
data class ArchetypeMatch(
    val archetype: GrowthArchetype,
    val score: Double,
    val distance: Double,
)

/**
 * 八原型收敛器（无状态对象；纯函数，可在多线程外安全共享）。
 */
object ArchetypeConvergence {

    /** 母系权重系数（契约公式 0.4）。 */
    const val MATERNAL_WEIGHT: Double = 0.4

    /** 距离权重系数（契约公式 0.6）。 */
    const val DISTANCE_WEIGHT: Double = 0.6

    /** 距离满分基准（`100 - distance` 的 100）。 */
    const val DISTANCE_BASE: Double = 100.0

    /** 分量维数（三维向量）。 */
    const val DIMENSIONS: Int = 3

    /**
     * 计算 [vector] 到某原型靶心的均方根距离（0..100）。
     */
    fun distance(vector: GrowthVector, archetype: GrowthArchetype): Double {
        val db = vector.body - archetype.target.body
        val dm = vector.mind - archetype.target.mind
        val dc = vector.charm - archetype.target.charm
        val sumSquares = db * db + dm * dm + dc * dc
        return sqrt(sumSquares.toDouble() / DIMENSIONS)
    }

    /**
     * 收敛：遍历 8 原型取分数最大者；并列保留声明序最靠前的候选。
     *
     * @param vector 子嗣当前三维向量。
     * @param maternal 母系浓度 / 权重（0..100，越界 fail-closed）。
     */
    fun converge(vector: GrowthVector, maternal: Int): ArchetypeMatch {
        require(maternal in GrowthVector.MIN_COMPONENT..GrowthVector.MAX_COMPONENT) {
            "母系权重必须在 0..100（实际 $maternal）"
        }
        var best: GrowthArchetype = GrowthArchetype.entries.first()
        var bestDistance = distance(vector, best)
        var bestScore = score(maternal, bestDistance)
        for (candidate in GrowthArchetype.entries.drop(1)) {
            val candidateDistance = distance(vector, candidate)
            val candidateScore = score(maternal, candidateDistance)
            // 严格大于才替换：相等时保留先遍历到的（声明序 = 确定性并列取舍）。
            if (candidateScore > bestScore) {
                best = candidate
                bestDistance = candidateDistance
                bestScore = candidateScore
            }
        }
        return ArchetypeMatch(best, bestScore, bestDistance)
    }

    /** 契约分数公式。 */
    private fun score(maternal: Int, distance: Double): Double =
        MATERNAL_WEIGHT * maternal + DISTANCE_WEIGHT * (DISTANCE_BASE - distance)
}
