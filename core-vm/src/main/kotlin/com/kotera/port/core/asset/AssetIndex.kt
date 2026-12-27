package com.kotera.port.core.asset

/**
 * 资产索引 = 「键 → 有序候选表」的**不可变快照**（`format=1`）。
 *
 * ## 语义
 *
 * - 每个键的候选表按 [AssetClaim] **降序**排列 ⇒ `claims(key).first()` 即胜者；
 * - 同键多条 claim 的其余条目是**败者**，由 [conflicts] 交给可观测面（不静默）；
 * - 空表 = 未命中（miss），不是错误；调用方给「可读失败」而不是抛异常。
 *
 * ## 为什么 MOD 不进落盘索引
 *
 * 索引是**盘上事实**的快照；mod 是**装载期事实**。把装载期事实写进盘上快照，必然出现
 * 「索引说有、mod 已删」的半生效态（ASSETOWN §0.3 点名最难排查的形态）。
 * 故 [AssetIndexCodec] 只持久化 `BUNDLED` / `PACK` / `USER` 三类；`MOD` 的 claim 在装配期现算。
 *
 * ## 不可变
 *
 * [plus] 返回新实例，不修改原表：索引是跨线程共享的读快照（VM 读字节与绘制读字节同源），
 * 可变表会让「同一帧两个通道看到不同胜者」。
 */
class AssetIndex private constructor(
    private val table: Map<AssetKey, List<AssetClaim>>,
) {

    val size: Int get() = table.size

    val isEmpty: Boolean get() = table.isEmpty()

    /** 全部键（按路径升序，供 lint / 诊断稳定输出）。 */
    fun keys(): List<AssetKey> = table.keys.sortedBy { it.path }

    /** 某键的候选表（降序，首条即胜者）；未命中返回空表。 */
    fun claims(key: AssetKey): List<AssetClaim> = table[key] ?: emptyList()

    /** 某键的胜者；未命中返回 `null`。 */
    fun winner(key: AssetKey): AssetClaim? = table[key]?.firstOrNull()

    /** 某键的败者（胜者之后的所有候选）；用于 `AssetConflict` 记账。 */
    fun conflicts(key: AssetKey): List<AssetClaim> = (table[key] ?: emptyList()).drop(1)

    /** 是否命中（有至少一条候选）。 */
    fun contains(key: AssetKey): Boolean = table.containsKey(key)

    /** 追加一条 claim，返回新索引（同键重新排序；同身份重复由 [of] 的校验拦）。 */
    fun plus(claim: AssetClaim): AssetIndex {
        val merged = ArrayList<AssetClaim>((table[claim.key]?.size ?: 0) + 1)
        merged.addAll(table[claim.key] ?: emptyList())
        merged.add(claim)
        merged.sortDescending()
        val next = LinkedHashMap<AssetKey, List<AssetClaim>>(table.size + 1)
        next.putAll(table)
        next[claim.key] = merged
        return AssetIndex(next)
    }

    override fun toString(): String = "AssetIndex(size=$size)"

    companion object {

        /** 线格式版本：改结构必须进位（老端认不出即拒，不猜）。 */
        const val FORMAT: Int = 1

        val EMPTY: AssetIndex = AssetIndex(emptyMap())

        /**
         * 由 claim 集合建索引。
         *
         * 同键同身份（origin + owner.kind + owner.id）出现两条 ⇒ 抛 [IllegalArgumentException]：
         * 重复声明是坏档，不能靠「后者覆盖前者」把数据问题藏起来。
         */
        fun of(claims: Iterable<AssetClaim>): AssetIndex {
            val list = claims.toList()
            if (list.isEmpty()) return EMPTY
            val grouped = LinkedHashMap<AssetKey, MutableList<AssetClaim>>()
            val seen = HashSet<String>()
            for (claim in list) {
                val id = claim.key.path + "\u0000" + claim.identity
                require(seen.add(id)) { "重复声明：key=${claim.key} origin=${claim.origin} owner=${claim.owner.id}" }
                grouped.getOrPut(claim.key) { ArrayList(2) }.add(claim)
            }
            val sorted = LinkedHashMap<AssetKey, List<AssetClaim>>(grouped.size)
            for (key in grouped.keys.sortedBy { it.path }) {
                sorted[key] = grouped.getValue(key).sortedDescending()
            }
            return AssetIndex(sorted)
        }

        /** 由单条 claim 建索引（测试与装配期逐条登记用）。 */
        fun single(claim: AssetClaim): AssetIndex = of(listOf(claim))
    }
}
