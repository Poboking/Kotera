package com.eratw.port.core.lineage.kojo

/**
 * 子嗣路由位掩码倒排索引（契约 HIMERA-W3 §2-L4.1，新增能力，无 C# 锚）。
 *
 * 职责边界：只做「注册条目 → 索引 → 按键解析」，不读语料、不接 app、不做玩法判定。
 * 路由数据（L1-L4 各层条目）由调用方经构造器或 [Builder.register] 注入。
 *
 * 解析顺序固定 L1 → L4：某一层存在命中条目即返回该层全部命中 [RouteId]，
 * 不再下落；该层无命中才进入下一层；L4 为通用子嗣兜底。
 *
 * 索引构造后不可变：按原型分桶 + 种族掩码位倒排，查询走 HashMap 定位与
 * 位遍历，掩码宽度固定 32 位，单次解析为常数级候选筛选。
 *
 * 关态（[enabled] = false）下 [resolve] 直接返回共享空列表 [EMPTY]，
 * 不构造键副本、上下文或临时集合，保证零分配（契约判据⑤）。
 */
class KojoRouteIndex private constructor(
    private val enabled: Boolean,
    private val tiers: Array<TierIndex>,
) {
    /**
     * 以初始条目集合构造索引；[enabled] 默认开。
     */
    constructor(entries: Collection<KojoRouteEntry>, enabled: Boolean = true)
        : this(enabled, buildTiers(entries))

    /**
     * 按 L1 → L4 顺序解析 [key]，返回首个命中层的路由 id 列表；
     * 全部层无命中或索引关态时返回共享 [EMPTY]（不抛异常）。
     */
    fun resolve(key: RouteKey): List<RouteId> = when {
        !enabled -> EMPTY
        else -> resolveEnabled(key)
    }

    private fun resolveEnabled(key: RouteKey): List<RouteId> {
        for (ordinal in KojoRouteTier.entries.indices) {
            val tier = tiers[ordinal]
            if (tier.isEmpty) continue
            val matched = tier.match(key, ordinal)
            if (matched.isNotEmpty()) {
                val result = ArrayList<RouteId>(matched.size)
                for (entry in matched) result.add(entry.routeId)
                return result
            }
        }
        return EMPTY
    }

    /** 注册式构造器：调用方逐条 [register] 后 [build]。 */
    class Builder {
        private val entries = ArrayList<KojoRouteEntry>()
        private var enabled: Boolean = true

        fun register(entry: KojoRouteEntry): Builder {
            entries.add(entry)
            return this
        }

        fun enabled(enabled: Boolean): Builder {
            this.enabled = enabled
            return this
        }

        fun build(): KojoRouteIndex = KojoRouteIndex(entries, enabled)
    }

    /** 单层倒排结构：原型桶 + 掩码位倒排 + 掩码通配条目 + L4 兜底清单。 */
    private class TierIndex {
        private val byArchetype = HashMap<Int, MutableList<KojoRouteEntry>>()
        private val byMaskBit = HashMap<Int, MutableList<KojoRouteEntry>>()
        private val maskWildcard = ArrayList<KojoRouteEntry>()
        private val universal = ArrayList<KojoRouteEntry>()

        val isEmpty: Boolean
            get() = byArchetype.isEmpty() && maskWildcard.isEmpty() && universal.isEmpty()

        fun add(entry: KojoRouteEntry) {
            if (entry.tier == KojoRouteTier.L4) {
                universal.add(entry)
                return
            }
            byArchetype.getOrPut(entry.archetype) { ArrayList() }.add(entry)
            if (entry.racePartMask == KojoRouteEntry.MASK_WILDCARD) {
                maskWildcard.add(entry)
            } else {
                var bits = entry.racePartMask
                while (bits != 0) {
                    val bit = Integer.lowestOneBit(bits)
                    byMaskBit.getOrPut(bit) { ArrayList() }.add(entry)
                    bits = bits xor bit
                }
            }
        }

        fun match(key: RouteKey, ordinal: Int): List<KojoRouteEntry> {
            if (ordinal == KojoRouteTier.L4.ordinal) return universal
            val candidates = LinkedHashSet<KojoRouteEntry>()
            if (key.racePartMask == KojoRouteEntry.MASK_WILDCARD) {
                byArchetype[key.archetype]?.let { candidates.addAll(it) }
                byArchetype[KojoRouteEntry.WILDCARD]?.let { candidates.addAll(it) }
            } else {
                var bits = key.racePartMask
                while (bits != 0) {
                    val bit = Integer.lowestOneBit(bits)
                    byMaskBit[bit]?.let { candidates.addAll(it) }
                    bits = bits xor bit
                }
                candidates.addAll(maskWildcard)
            }
            val matched = ArrayList<KojoRouteEntry>()
            for (entry in candidates) {
                if (predicate(entry, key, ordinal)) matched.add(entry)
            }
            return matched
        }

        private fun predicate(entry: KojoRouteEntry, key: RouteKey, ordinal: Int): Boolean {
            // 阶段约束 L1/L2 生效、L3 起放宽；地点约束仅 L1 生效。
            val stageOk = ordinal > KojoRouteTier.L2.ordinal ||
                dimensionMatches(entry.stage, key.stage)
            val placeOk = ordinal != KojoRouteTier.L1.ordinal ||
                dimensionMatches(entry.place, key.place)
            return dimensionMatches(entry.archetype, key.archetype) &&
                maskMatches(entry.racePartMask, key.racePartMask) &&
                stageOk && placeOk
        }

        private fun dimensionMatches(entryValue: Int, keyValue: Int): Boolean =
            entryValue == KojoRouteEntry.WILDCARD || entryValue == keyValue

        private fun maskMatches(entryMask: Int, keyMask: Int): Boolean =
            keyMask == KojoRouteEntry.MASK_WILDCARD ||
                entryMask == KojoRouteEntry.MASK_WILDCARD ||
                (entryMask and keyMask) != KojoRouteEntry.MASK_WILDCARD
    }

    companion object {
        /** 共享空结果：关态与全层未命中都返回同一不可变单例，避免分配。 */
        val EMPTY: List<RouteId> = emptyList()

        fun builder(): Builder = Builder()

        private fun buildTiers(entries: Collection<KojoRouteEntry>): Array<TierIndex> {
            val tiers = Array(KojoRouteTier.entries.size) { TierIndex() }
            for (entry in entries) {
                require(entry.routeId.value.isNotEmpty()) { "路由 id 不能为空" }
                tiers[entry.tier.ordinal].add(entry)
            }
            return tiers
        }
    }
}
