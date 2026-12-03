package com.eratw.port.core.mech.bodystate

import java.util.Collections
import java.util.EnumSet

/**
 * 衣物层位掩码（M6 bodystate）。
 *
 * 位定义见 [ClothingLayer]：某位置 1 表示该层处于「暴露/被脱去」状态。
 * 本类只负责掩码的置位/清位/查询与位合法性校验；与身体状态的互斥判定由
 * [BodyStateMachine] 经构造注入的 [mutexGuard] 回调在落值前完成（领域语义收敛在状态机层）。
 *
 * @param mutexGuard 落值前的互斥校验回调，入参为候选掩码；抛异常即拒绝写入。
 */
class ClothingMask(
    private val mutexGuard: (Int) -> Unit,
) {
    private var bits: Int = 0

    /** 置位/清位单个衣物层；候选掩码先过位合法性与互斥校验，再落值。 */
    fun setLayer(layer: ClothingLayer, exposed: Boolean) {
        val candidate = if (exposed) {
            bits or layer.bit
        } else {
            bits and layer.bit.inv()
        }
        setRaw(candidate)
    }

    /** 直接写入原始掩码；含未知位、负数（高位为 1）或互斥冲突一律拒绝，不静默忽略。 */
    fun setRaw(rawMask: Int) {
        require(rawMask and VALID_LAYER_MASK == rawMask) {
            "非法衣物层位掩码（含未知位或负数）：$rawMask"
        }
        mutexGuard(rawMask)
        bits = rawMask
    }

    /** 掩码原始值（Int 为值类型，外部无法借返回值改内部）。 */
    fun raw(): Int = bits

    /** 当前置位的衣物层只读集合；外部增删会抛 UnsupportedOperationException。 */
    fun layers(): Set<ClothingLayer> {
        val result = EnumSet.noneOf(ClothingLayer::class.java)
        ClothingLayer.entries.forEach { layer ->
            if (bits and layer.bit != 0) result.add(layer)
        }
        return Collections.unmodifiableSet(result)
    }

    /** 清空全部衣物层（全部穿衣）。 */
    fun clear() {
        setRaw(0)
    }

    /** 掩码是否为空（无暴露层）。 */
    fun isEmpty(): Boolean = bits == 0

    companion object {
        /** 全部合法衣物层位的或集，用于掩码位校验。 */
        val VALID_LAYER_MASK: Int = ClothingLayer.entries.fold(0) { acc, layer -> acc or layer.bit }
    }
}
