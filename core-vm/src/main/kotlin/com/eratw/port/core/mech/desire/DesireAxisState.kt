package com.eratw.port.core.mech.desire

/**
 * 四轴数值与峰值边沿状态（纯实例状态，无静态可变全局）。
 *
 * 每角色一个长度为 [DesireAxis.entries] 大小的 IntArray，取值恒在 0..1000；
 * [peakActive] 记录「不满高 + 欲情高」交叉态是否已抛过事件，用于边沿触发，
 * 避免持续高位时每次 add 都重复 emit。
 */
internal class DesireAxisState {
    private val axes = HashMap<Int, IntArray>()
    private val peakActive = HashSet<Int>()

    fun value(chara: Int, axis: DesireAxis): Int =
        axes[chara]?.get(axis.ordinal) ?: DesireConfig.AXIS_MIN

    /** 直接设置并钳制到 0..1000。 */
    fun setValue(chara: Int, axis: DesireAxis, raw: Int) {
        val arr = axes.getOrPut(chara) { IntArray(DesireAxis.entries.size) }
        arr[axis.ordinal] = raw.coerceIn(DesireConfig.AXIS_MIN, DesireConfig.AXIS_MAX)
    }

    /** 叠加增量并钳制，返回钳制后的新值。 */
    fun add(chara: Int, axis: DesireAxis, delta: Int): Int {
        val next = value(chara, axis) + delta
        setValue(chara, axis, next)
        return value(chara, axis)
    }

    fun isPeakActive(chara: Int): Boolean = peakActive.contains(chara)

    fun setPeakActive(chara: Int, active: Boolean) {
        if (active) {
            peakActive.add(chara)
        } else {
            peakActive.remove(chara)
        }
    }

    fun knownCharas(): Set<Int> = axes.keys.toSet()

    /** 持久化用：取该角色四轴原始数组拷贝（无记录返回 null）。 */
    fun rawAxes(chara: Int): IntArray? = axes[chara]?.copyOf()

    /** 持久化用：该角色峰值边沿标记。 */
    fun rawPeak(chara: Int): Boolean = peakActive.contains(chara)

    /** decode 装载：逐轴钳制，非法轴位由调用方先校验。 */
    fun load(chara: Int, values: IntArray, peak: Boolean) {
        val arr = IntArray(DesireAxis.entries.size)
        for (axis in DesireAxis.entries) {
            val v = values.getOrNull(axis.ordinal) ?: DesireConfig.AXIS_MIN
            arr[axis.ordinal] = v.coerceIn(DesireConfig.AXIS_MIN, DesireConfig.AXIS_MAX)
        }
        axes[chara] = arr
        if (peak) {
            peakActive.add(chara)
        } else {
            peakActive.remove(chara)
        }
    }

    fun clear() {
        axes.clear()
        peakActive.clear()
    }
}
