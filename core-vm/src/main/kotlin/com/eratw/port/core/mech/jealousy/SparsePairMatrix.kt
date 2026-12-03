package com.eratw.port.core.mech.jealousy

import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * 一对角色之间的稀疏有向数值表（M8 jealousy 的占有度 / 察觉度共用）。
 *
 * 只存非零条目，键由 `(a shl 32) or b` 合成，因此反向 (b, a) 与 (a, b) 互不影响。
 * 数值钳在 `0..MAX_VALUE`，归零即删条目，保证 [size] 恒等于「非零条目数」。
 *
 * 本类只管存储与段内编解码，不含阈值/节流语义；阈值上升沿与导演节流在
 * [JealousyMechanic] 侧处理。所有下标在 [key] 统一做非负与自环校验。
 */
internal class SparsePairMatrix {

    private val values = HashMap<Long, Int>()

    /** 非零条目数（稀疏性断言与存档计数用）。 */
    val size: Int get() = values.size

    /** 读 (a, b) 的值；未写过返回 0。会校验下标。 */
    fun get(a: Int, b: Int): Int = values[key(a, b)] ?: 0

    /** 增量写入（amount ≥ 0），钳到 `0..MAX_VALUE`；归零删条目。 */
    fun add(a: Int, b: Int, amount: Int) {
        require(amount >= 0) { "增量不能为负：$amount" }
        val k = key(a, b)
        val next = ((values[k] ?: 0) + amount).coerceAtMost(MAX_VALUE)
        if (next == 0) values.remove(k) else values[k] = next
    }

    /** 直接置值（value ≥ 0）；0 表示删条目。 */
    fun set(a: Int, b: Int, value: Int) {
        require(value >= 0) { "值不能为负：$value" }
        val k = key(a, b)
        val next = value.coerceAtMost(MAX_VALUE)
        if (next == 0) values.remove(k) else values[k] = next
    }

    /** 衰减（amount ≥ 0），钳到 0；归零删条目。 */
    fun decay(a: Int, b: Int, amount: Int) {
        require(amount >= 0) { "衰减量不能为负：$amount" }
        val k = key(a, b)
        val next = ((values[k] ?: 0) - amount).coerceAtLeast(0)
        if (next == 0) values.remove(k) else values[k] = next
    }

    /** 段内编码：先写条目数，再逐条写 a / b / v；只允许正值条目。 */
    fun encodeTo(out: DataOutputStream) {
        out.writeInt(values.size)
        for ((k, v) in values) {
            require(v > 0) { "存档矩阵只允许非零条目：key=$k" }
            out.writeInt((k shr KEY_HIGH_SHIFT).toInt())
            out.writeInt(k.toInt())
            out.writeInt(v)
        }
    }

    /** 用另一张表整体替换本表内容（读档覆盖旧态用）。 */
    fun copyFrom(other: SparsePairMatrix) {
        values.clear()
        values.putAll(other.values)
    }

    companion object {
        /** 数值上限（与 M1 四轴同尺度 0..1000）。 */
        const val MAX_VALUE: Int = 1000

        /** 单矩阵条目数防呆上限（坏段分配保护；正常规模远小于此）。 */
        const val MAX_ENTRIES: Int = 1_000_000

        private const val KEY_HIGH_SHIFT: Int = 32
        private const val KEY_LOW_MASK: Long = 0xFFFFFFFFL

        /** 段内解码：读条目数并逐条校验（下标合法、非自环、正值、无重复）。 */
        fun decodeFrom(input: DataInputStream, name: String): SparsePairMatrix {
            val count = input.readInt()
            require(count in 0..MAX_ENTRIES) { "$name 条目数非法：$count" }
            val result = SparsePairMatrix()
            repeat(count) {
                val a = input.readInt()
                val b = input.readInt()
                val v = input.readInt()
                require(a >= 0 && b >= 0 && a != b) { "$name 非法 pair：a=$a b=$b" }
                require(v > 0) { "$name 存档值必须为正：$v" }
                val k = key(a, b)
                require(!result.values.containsKey(k)) { "$name 重复条目：a=$a b=$b" }
                result.values[k] = v
            }
            return result
        }

        /** 合成稀疏表键，并校验下标非负、拒绝自环。 */
        fun key(a: Int, b: Int): Long {
            require(a >= 0 && b >= 0) { "角色下标必须非负：a=$a b=$b" }
            require(a != b) { "拒绝自环：a=$a" }
            return (a.toLong() shl KEY_HIGH_SHIFT) or (b.toLong() and KEY_LOW_MASK)
        }
    }
}
