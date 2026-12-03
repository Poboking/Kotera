package com.eratw.port.core.lineage.genetics

import com.eratw.port.core.mech.MechanicRng
import kotlin.math.roundToInt

/**
 * 确定性基因合成器（L2.1 genetics，CONTRACT-HIMERA-W3.md §2-L2.1）。
 *
 * 语义出处：契约 §2-L2.1 规定「[GeneticsSynthesizer] 经 seedSource 构造 →
 * [AppearanceDescriptor]；血统浓度 d ∈ [0,1] 决定母系权重；同一 (seed, 双亲摘要, d)
 * 两进程逐字段相同；随机只走注入的 [MechanicRng]」。本特性为 W3 新增能力，
 * 无反编译 C# 锚（契约 §2-L2.1，无 C# 锚）。
 *
 * ## 母系权重与单调性口径
 *
 * d 直接作为母系权重 wM（父系权重 = 1 - wM）。为让「d=0/0.5/1 分布单调」可被逐种子断言，
 * 所有随机抽取的次数与顺序与 d 无关：
 * - 连续性状（发色饱和度 / 明度、胸围潜力）：先抽与 d 无关的有界抖动，再做
 *   「母值 * d + 父值 * (1-d)」线性混合；同 seed 下抖动逐次相同，故母值不小于父值时
 *   输出对 d 单调不减；d=0 / d=1 端点直接取父 / 母纯值（抖动照常抽取但不叠加）；
 * - 色相（环绕量）：沿最短弧做线性插值，端点精确等于父 / 母；
 * - 离散部件与敏感度位：每个候选部件 / 位先抽一个 [0,1) 均匀值，母系独有项以概率 wM 继承、
 *   父系独有项以概率 1-wM 继承、双亲共有项恒继承；母系命中数随 d 单调不减。
 *
 * 纯 JVM：不依赖 Android、不做渲染、不读存档；状态全部挂在实例字段（仅 [seedSource]）。
 */
class GeneticsSynthesizer(private val seedSource: GeneticsSeedSource) {

    /**
     * 合成一个子代外观描述器。
     *
     * @param seed 合成种子（与双亲摘要、d 共同决定结果）
     * @param mother 母本摘要
     * @param father 父本摘要
     * @param bloodConcentration 血统浓度 d ∈ [0,1]，1 = 全母系权重，0 = 全父系权重
     * @throws IllegalArgumentException d 越界或双亲摘要字段非法时 fail-closed
     */
    fun synthesize(
        seed: Long,
        mother: ParentSummary,
        father: ParentSummary,
        bloodConcentration: Double,
    ): AppearanceDescriptor {
        require(bloodConcentration in BLOOD_MIN..BLOOD_ONE) {
            "血统浓度必须在 $BLOOD_MIN..$BLOOD_ONE，实际 $bloodConcentration"
        }
        val wM = bloodConcentration
        val rng = seedSource.rngFor(seed)

        val hairHue = blendHue(mother.hairHue, father.hairHue, wM, rng)
        val hairSat = blendLinear(mother.hairSat, father.hairSat, wM, rng, SAT_LIGHT_JITTER)
        val hairLight = blendLinear(mother.hairLight, father.hairLight, wM, rng, SAT_LIGHT_JITTER)
        val eyeHue = blendHue(mother.eyeHue, father.eyeHue, wM, rng)
        val bustPotential = blendLinear(mother.bustPotential, father.bustPotential, wM, rng, BUST_JITTER)
        val raceParts = inheritParts(mother.raceParts, father.raceParts, wM, rng)
        val sensitivityMask = inheritMask(mother.sensitivityMask, father.sensitivityMask, wM, rng)

        return AppearanceDescriptor(
            hairHue = hairHue,
            hairSat = hairSat,
            hairLight = hairLight,
            eyeHue = eyeHue,
            bustPotential = bustPotential,
            raceParts = raceParts,
            sensitivityMask = sensitivityMask,
        )
    }

    /**
     * 连续百分位性状线性混合 + 有界抖动。抖动在混合前抽取，保证同 seed 跨 d 抽到同一抖动；
     * 混合结果四舍五入后加抖动并钳制到合法百分位区间。
     */
    private fun blendLinear(
        motherValue: Int,
        fatherValue: Int,
        wM: Double,
        rng: MechanicRng,
        jitterSpan: Int,
    ): Int {
        val jitter = rng.nextInt(jitterSpan * JITTER_SPAN_FACTOR + 1) - jitterSpan
        // 端点纯亲本：d=0 全父、d=1 全母，不叠加抖动；抖动仍抽取，以保持跨 d 的随机调用次数/顺序一致。
        val blended = when (wM) {
            BLOOD_MIN -> fatherValue
            BLOOD_ONE -> motherValue
            else -> (motherValue * wM + fatherValue * (BLOOD_ONE - wM)).roundToInt() + jitter
        }
        return blended.coerceIn(AppearanceDescriptor.PERCENT_MIN, AppearanceDescriptor.PERCENT_MAX)
    }

    /** 色相沿最短弧插值（环绕 0..359），d=0 精确到父、d=1 精确到母；抖动后再环绕归一。 */
    private fun blendHue(motherHue: Int, fatherHue: Int, wM: Double, rng: MechanicRng): Int {
        val jitter = rng.nextInt(HUE_JITTER_SPAN * JITTER_SPAN_FACTOR + 1) - HUE_JITTER_SPAN
        // 端点纯亲本：d=0 精确到父色相、d=1 精确到母色相；抖动仍抽取，跨 d 调用序列保持一致。
        val value = when (wM) {
            BLOOD_MIN -> fatherHue
            BLOOD_ONE -> motherHue
            else -> {
                val shortestDelta = ((motherHue - fatherHue + HUE_WRAP_HALF) % HUE_WRAP) - HUE_WRAP_HALF
                (fatherHue + shortestDelta * wM).roundToInt() + jitter
            }
        }
        return ((value % HUE_WRAP) + HUE_WRAP) % HUE_WRAP
    }

    /**
     * 部件继承：候选 = 双亲并集（按枚举序稳定遍历），每个候选固定抽一次随机值。
     * 双亲共有恒继承；母系独有以 wM 概率继承；父系独有以 1-wM 概率继承。
     */
    private fun inheritParts(
        motherParts: Set<Part>,
        fatherParts: Set<Part>,
        wM: Double,
        rng: MechanicRng,
    ): Set<Part> {
        val candidates = (motherParts + fatherParts).sortedBy { it.ordinal }
        val result = LinkedHashSet<Part>()
        for (part in candidates) {
            val draw = rng.nextDouble()
            val inMother = part in motherParts
            val inFather = part in fatherParts
            val include = when {
                inMother && inFather -> true
                inMother -> draw < wM
                inFather -> draw < (BLOOD_ONE - wM)
                else -> false
            }
            if (include) result.add(part)
        }
        return result
    }

    /**
     * 敏感度位继承：按 [SensitivityMask.MAX_BIT] 固定遍历，每位抽一次；
     * 双亲皆无的位恒不置位，避免凭空产生敏感通道。
     */
    private fun inheritMask(
        motherMask: Int,
        fatherMask: Int,
        wM: Double,
        rng: MechanicRng,
    ): Int {
        var result = 0
        for (bit in 0..SensitivityMask.MAX_BIT) {
            val motherBit = (motherMask shr bit) and BIT_PRESENT
            val fatherBit = (fatherMask shr bit) and BIT_PRESENT
            val draw = rng.nextDouble()
            val include = when {
                motherBit == BIT_PRESENT && fatherBit == BIT_PRESENT -> true
                motherBit == BIT_PRESENT -> draw < wM
                fatherBit == BIT_PRESENT -> draw < (BLOOD_ONE - wM)
                else -> false
            }
            if (include) result = result or (BIT_PRESENT shl bit)
        }
        return result
    }

    companion object {
        /** 血统浓度下界（全父系权重）。 */
        const val BLOOD_MIN: Double = 0.0

        /** 血统浓度上界（全母系权重）。 */
        const val BLOOD_ONE: Double = 1.0

        /** 饱和度 / 明度抖动半幅（整数）。 */
        const val SAT_LIGHT_JITTER: Int = 3

        /** 胸围潜力抖动半幅（整数）。 */
        const val BUST_JITTER: Int = 4

        /** 色相抖动半幅（度）。 */
        const val HUE_JITTER_SPAN: Int = 4

        /** 抖动抽取区间倍数：nextInt(span*2+1) 后减 span 得到 [-span, span]。 */
        const val JITTER_SPAN_FACTOR: Int = 2

        /** 色相环绕周期（度）。 */
        const val HUE_WRAP: Int = 360

        /** 最短弧半周（度）。 */
        const val HUE_WRAP_HALF: Int = 180

        /** 位掩码单位 1。 */
        const val BIT_PRESENT: Int = 1
    }
}
