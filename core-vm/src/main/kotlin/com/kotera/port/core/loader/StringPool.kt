package com.kotera.port.core.loader

/**
 * 可判等的字符串归一流：内容相等 ⇒ 同一实例，内容一字不改。
 *
 * 归一不是语义操作 —— C# 侧对字符串身份零依赖（`Argument.cs:5-9` 的
 * IsConst/ConstStr/ConstInt 全是按内容消费的普通字段，全仓无 `ReferenceEquals` /
 * `string.Intern` / `RuntimeHelpers.GetHashCode`），所以 `.erbc` 装载后再编码逐字节相同。
 *
 * 实例由**调用方持有**（无 object 单例、无静态可变状态）；装载单线程（ADR-001）。
 *
 * @param initialCapacity 起始桶数（向上取 2 的幂，至少 16）
 */
class StringPool(initialCapacity: Int = 1 shl 12) {

    /** 累计读数（装载期一次摊销，之后不再变）。 */
    class Snapshot(
        /** [intern] 调用次数。 */
        val requests: Long,
        /** 命中已有实例的次数（含传入的就是代表实例本身）。 */
        val hits: Long,
        /** 表内不同内容数（= 归一的代表实例数）。 */
        val distinct: Int,
        /** 被丢弃的重复实例的估算字节数（口径：40 B 头 + 2 B/字符）。 */
        val savedBytes: Long,
    ) {
        val misses: Long get() = requests - hits

        val hitRate: Double get() = if (requests == 0L) 0.0 else hits.toDouble() / requests

        override fun toString(): String =
            "StringPool(requests=$requests, hits=$hits, misses=$misses, distinct=$distinct, " +
                "hitRate=${(hitRate * 1000).toInt() / 10.0}%, saved=${savedBytes shr 10} KiB)"

        companion object {
            val EMPTY = Snapshot(0, 0, 0, 0)
        }
    }

    private var table: Array<String?> = arrayOfNulls<String>(poolCapacity(initialCapacity))
    private var mask: Int = table.size - 1
    private var size: Int = 0

    private var requests: Long = 0
    private var hits: Long = 0
    private var savedBytes: Long = 0

    /**
     * 运行期去重表上界（已武装后生效）；[Int.MAX_VALUE] = 未武装（装载趟按旧口径无界）。
     *
     * 为什么要有这一条：去重表把**每个不同内容的代表实例**钉在开放寻址表里，永不归还 ——
     * 装载趟去重的对象是语料固定面（几万条），运行期去重的对象是「玩到过的全部文本」，
     * 随游玩覆盖面无界增长（2026-11-14 桌面 soak512 实测 25 分钟爬到 ~1M 条 / 96 MiB `byte[]`），
     * 512 MiB 挡位上就是 OOM 缺口的主力之一。上界触发时**整表重置**：表里的代表实例
     * 只要还被语句/片持有就照常活着（归一不改变任何引用者持有的实例），丢掉的只是
     * 「跨代去重」这一层收益 —— 内容相等语义逐字不变。
     */
    private var runtimeDistinctBudget: Int = Int.MAX_VALUE

    /** 运行期武装标记（与预算数值解耦：允许武装成 Int.MAX_VALUE 但仍受堆压释放约束）。 */
    private var runtimeArmed: Boolean = false

    /**
     * 运行期扩容前的准入回调（入参 = 新表字节估算，返回 false = 不扩容、改为整表重置到小表）。
     * 由 `CodeCacheBudget` 接线接 `HeapReserve`；未武装或缺省 null 时不问、行为同改造前。
     */
    var canGrowAtRuntime: ((Long) -> Boolean)? = null

    /** 运行期整表重置次数（诊断/单测读数；装载趟不计）。 */
    var runtimeDistinctResets: Int = 0
        private set

    /** 表内不同内容数（重置后从 0 重新累计）。 */
    val distinct: Int get() = size

    /** 当前去重桶表槽占用估算字节（桶数 × 引用槽 8 B）。 */
    val tableBytes: Long get() = table.size.toLong() * SLOT_BYTES

    /**
     * 装载收尾武装：之后去重表条数一到 [maxDistinct] 就整表重置（闸在扩容前、
     * 用 >= 判等；旧口径的「超过才重置」会让表在预算边界先翻倍一次再立刻丢弃，
     * 与 `ArgInterner` 的 OOM-B3 同形）。
     * 只许在装载趟结束后调（`Program.armRuntimeCodeCacheBudgets`）；对未武装实例零影响。
     */
    fun armRuntimeDistinctBudget(maxDistinct: Int) {
        runtimeDistinctBudget = maxDistinct
        runtimeArmed = true
    }

    /**
     * 由持有方 `ArgInterner.armRuntimeBudget` 连带武装生命周期（不改 [runtimeDistinctBudget]
     * 条目数值）：使本池随持有方的 [releaseRuntimeTable] 一并归还表壳，即便条数预算仍是缺省
     * `Int.MAX_VALUE`（只受堆压与保留线约束）。
     */
    internal fun armRuntimeLifecycle() {
        runtimeArmed = true
    }

    /**
     * 堆压/统一预算释放：把去重表换回初始小表（代表串仍归原语句/表达式持有者所有，
     * 内容相等语义不变；只损失「跨代串去重」）。未武装（装载趟）零动作并返回 false。
     */
    fun releaseRuntimeTable(): Boolean {
        if (!runtimeArmed) return false
        resetTableForRuntime()
        return true
    }

    /** 返回与 [s] 内容相等的代表实例（可能就是 [s] 自己）。 */
    fun intern(s: String): String {
        requests++
        // 预算闸必须前于扩容、用 >=：串池与 ArgInterner 预算同为 1 shl 18，
        // 3/2 负载因子下翻倍点虽暂未与预算重合，但一旦重合，「先 grow 后判 >」就会
        // 先分一张注定被整表重置丢弃的大表，堆贴顶时那一发就是 OOM（OOM-B3 同源）。
        // 未武装时 budget=Int.MAX_VALUE，size 永远到不了，装载趟行为逐字不变。
        if (size >= runtimeDistinctBudget) resetTableForRuntime()
        if (size * LOAD_FACTOR_NUMERATOR >= table.size * LOAD_FACTOR_DENOMINATOR) {
            // 扩容也要过保留线（接入 canGrowAtRuntime 时）：不够就整表重置回小表复用，
            // 绝不为了多塞几条文本去分一张翻倍大数组（贴顶 OOM 的直接来源之一）。
            if (runtimeArmed && !allowTableGrow()) resetTableForRuntime() else grow()
        }
        var i = slotOf(s)
        while (true) {
            val cur = table[i]
            if (cur == null) {
                table[i] = s
                size++
                return s
            }
            if (cur === s || cur == s) {
                hits++
                if (cur !== s) savedBytes += ESTIMATED_STRING_BYTES + 2L * s.length
                return cur
            }
            i = (i + 1) and mask
        }
    }

    /** 运行期上界触发：整表重置（代表实例归引用者所有，表壳换成小容量新表）。 */
    private fun resetTableForRuntime() {
        table = arrayOfNulls(poolCapacity(INITIAL_TABLE_CAPACITY))
        mask = table.size - 1
        size = 0
        runtimeDistinctResets++
    }

    /** 当前读数快照（只读，可反复取）。 */
    fun snapshot(): Snapshot = Snapshot(requests, hits, size, savedBytes)

    private fun allowTableGrow(): Boolean {
        val hook = canGrowAtRuntime ?: return true
        return hook(table.size.toLong() * 2L * SLOT_BYTES)
    }

    private fun slotOf(s: String): Int {
        val h = s.hashCode()
        return (h xor (h ushr 16)) and mask
    }

    private fun grow() {
        val old = table
        table = arrayOfNulls<String>(old.size shl 1)
        mask = table.size - 1
        for (e in old) {
            if (e == null) continue
            var i = slotOf(e)
            while (table[i] != null) i = (i + 1) and mask
            table[i] = e
        }
    }

    private companion object {
        /**
         * 一个重复 String 被丢弃时释放的估算保留量：对象头 + 缓存哈希 + 字节数组头 ≈ 40 B，
         * 再按 2 B/字符 计正文（语料为日文，UTF-16 口径；拉丁串会高估）。粗估，不做精确测量。
         */
        const val ESTIMATED_STRING_BYTES = 40L

        /** 运行期整表重置后的新表容量（与构造缺省同值；重置不是扩容反向，只还驻留不还语义）。 */
        const val INITIAL_TABLE_CAPACITY = 1 shl 12

        /** 表槽引用字节估算（64 位压缩指针 4–8 B，取上界）。 */
        const val SLOT_BYTES: Long = 8L

        /** 开放寻址扩容负载因子 3/2（与运行期整表重置预算解耦的固有阈值）。 */
        const val LOAD_FACTOR_NUMERATOR: Int = 3
        const val LOAD_FACTOR_DENOMINATOR: Int = 2
    }
}

private fun poolCapacity(n: Int): Int {
    var c = 16
    while (c < n) c = c shl 1
    return c
}
