package com.eratw.port.core.lineage.roster

import com.eratw.port.core.lineage.LineageEventSink
import com.eratw.port.core.lineage.LineageNode

/**
 * 热态注水器：把冷态稀疏节点 [LineageNode] 装成引擎可当角色使用的完整运行期态 [H]。
 *
 * 池本身不认识引擎角色类型（core 纯 JVM、不依赖 CharacterTable）；装配层（后续波次）
 * 提供适配器，把热态对象接到真实角色表。loader 必须是纯函数式的驻留构造：同一稀疏节点
 * 多次 hydrate 得到等价的热态（运行期瞬态字段由装配层决定是否重建）。
 */
fun interface RosterHotLoader<H> {
    /** 按冷态稀疏节点构造热态运行期对象。 */
    fun load(id: Int, sparse: LineageNode): H
}

/**
 * 热态脱水器：从完整运行期态 [H] 抽出冷态稀疏字段（[LineageNode]）。
 *
 * 只允许保留 lineage 五字段（id / parentIds / birthDay / stage / seed）；HP、位置、
 * 旗标等运行期态不得写回冷态。返回节点的 id 必须与热槽 id 一致，否则池 fail-closed。
 */
fun interface RosterSparseExtractor<H> {
    /** 从热态对象抽取冷态稀疏节点。 */
    fun extract(hot: H): LineageNode
}

/**
 * 池的可观测计数（全部由 [RosterPool] 内部更新，外部只读）。
 */
class RosterPoolStats internal constructor() {
    /** 热槽 LRU 超容淘汰次数（热态被脱水进冷态）。 */
    var hotEvictions: Long = 0
        internal set

    /** 冷态超容淘汰次数（最旧冷条目被丢弃；持久化归 L7.2 侧车，池不负责存档）。 */
    var coldEvictions: Long = 0
        internal set

    /** swapIn / hydrate 换入次数（含已热刷新）。 */
    var swapInCount: Long = 0
        internal set

    /** swapOut / dehydrate 显式换出次数。 */
    var swapOutCount: Long = 0
        internal set

    /** 冷态 / 未知 id 上被拒绝的角色事件数（判据④）。 */
    var rejectedEvents: Long = 0
        internal set
}

/**
 * 家族子嗣驻留池（`CONTRACT-HIMERA-W3` §2-L1.1）：热态槽位 + 冷态稀疏驻留的换入换出管理。
 *
 * ## 职责边界
 *
 * 池**只做驻留管理**：热槽 LRU 淘汰、冷态稀疏保留、访问计数、事件驻留门控。
 * 不碰存档容器（`lineage.bin` 侧车归 L7.2），不直接依赖引擎角色表；热态类型 [H] 与
 * 注水 / 脱水逻辑由构造参数注入。
 *
 * ## 热态与冷态
 *
 * - **热态**：`H` 类型的完整运行期对象，可被引擎当角色使用；热槽数 ≤ [capacityHot]，
 *   超容时按 LRU（最久未访问）淘汰，淘汰前经 [RosterSparseExtractor] 脱水进冷态。
 * - **冷态**：L0.1 的 [LineageNode] 稀疏结构，字段清单见 [RosterSparseMemory] KDoc；
 *   冷态条目数 ≤ [capacityCold]，超容时按插入序淘汰最旧条目并累加
 *   [RosterPoolStats.coldEvictions]（丢弃的只是内存驻留，持久化由 L7.2 负责）。
 *
 * ## 换入换出
 *
 * - [hydrate] / [swapIn]：冷态 → 热态（已热则只刷新 LRU 与访问计数）；热槽满先 LRU 淘汰。
 * - [dehydrate] / [swapOut]：热态 → 冷态（已冷幂等 no-op；未登记 id 抛 [IllegalArgumentException]）。
 * - 每次换入累加访问计数（[Inspector.accessCountOf]），LRU 顺序由内部 LinkedHashSet 维护。
 *
 * ## 事件门控（判据④）
 *
 * 池实现 [LineageEventSink]：[emit] 仅在 chara 当前占热槽时转发给构造注入的下游 sink；
 * 冷态或未登记 id 的事件**被拒绝**（不转发、累加 [RosterPoolStats.rejectedEvents]），
 * 保证换出后的角色事件不指向冷态。重新 hydrate 后事件恢复转发。
 *
 * ## 线程
 *
 * 非线程安全（与 [com.eratw.port.core.lineage.FamilyTree] 一致，宿主单线程使用）。
 *
 * @param capacityHot 热槽上限（≥ 1）。
 * @param capacityCold 冷态条目上限（≥ 0；0 表示脱水即弃，不保留冷驻留）。
 * @param loader 冷态 → 热态注水器。
 * @param extractor 热态 → 冷态脱水器。
 * @param eventSink 事件下游（可选；null 时热态事件被接受但不转发）。
 */
class RosterPool<H : Any>(
    capacityHot: Int,
    capacityCold: Int,
    private val loader: RosterHotLoader<H>,
    private val extractor: RosterSparseExtractor<H>,
    private val eventSink: LineageEventSink? = null,
) : LineageEventSink {

    init {
        require(capacityHot >= 1) { "热态容量必须 ≥ 1（实际 $capacityHot）" }
        require(capacityCold >= 0) { "冷态容量不能为负（实际 $capacityCold）" }
    }

    private val hotCapacity: Int = capacityHot
    private val coldCapacity: Int = capacityCold

    /** 热槽 id → 热态对象（HashMap 保证 O(1) 查找，不参与 LRU 顺序）。 */
    private val hotStates = HashMap<Int, H>()

    /** 热槽 LRU 顺序：尾部 = 最近访问；淘汰取头部。 */
    private val hotLru = LinkedHashSet<Int>()

    /** 冷态 id → 稀疏节点（插入序；冷态超容取头部淘汰）。 */
    private val coldNodes = LinkedHashMap<Int, LineageNode>()

    /** 全部已登记 id 的累计换入访问计数（热 / 冷都保留）。 */
    private val accessCounts = HashMap<Int, Long>()

    /** 池统计计数。 */
    val stats: RosterPoolStats = RosterPoolStats()

    /** 只读查询面（不改动 LRU 顺序与计数）。 */
    val inspector: Inspector = Inspector()

    /** 当前热槽数。 */
    val hotSize: Int
        get() = hotStates.size

    /** 当前冷态条目数。 */
    val coldSize: Int
        get() = coldNodes.size

    /** 已登记驻留总数（热 + 冷；冷态超容淘汰后可能小于登记数）。 */
    val size: Int
        get() = hotStates.size + coldNodes.size

    /**
     * 登记一个新角色为冷态驻留（入池入口）。
     *
     * @throws IllegalArgumentException id 已在热槽或冷态中（禁止重复登记）。
     */
    fun register(node: LineageNode): RosterPool<H> {
        require(!hotStates.containsKey(node.id) && !coldNodes.containsKey(node.id)) {
            "角色 id=${node.id} 已在池中，禁止重复登记"
        }
        coldNodes[node.id] = node
        accessCounts[node.id] = 0L
        return this
    }

    /**
     * 注水：把 id 换入热槽。
     *
     * 已热：刷新 LRU 与访问计数并返回现有热态；冷态：先从冷表移除，热槽满则 LRU 淘汰
     * 最久未访问热槽（脱水进冷态），再经 [loader] 构造热态入槽。
     *
     * @throws IllegalArgumentException id 未登记（既不在热槽也不在冷态）。
     */
    fun hydrate(id: Int): H = bringIn(id)

    /**
     * 显式换入（引擎访问入口）；语义与 [hydrate] 完全一致，同样记 LRU 与访问计数。
     */
    fun swapIn(id: Int): H = bringIn(id)

    /**
     * 脱水：把 id 从热槽换出到冷态。
     *
     * 已冷：幂等 no-op；未登记：抛 [IllegalArgumentException]。热态脱水经 [extractor]
     * 抽稀疏字段，冷态满则按插入序淘汰最旧冷条目。
     */
    fun dehydrate(id: Int) {
        val state = hotStates.remove(id)
        if (state == null) {
            if (coldNodes.containsKey(id)) return
            throw IllegalArgumentException("角色 id=$id 未登记在池，无法 dehydrate")
        }
        hotLru.remove(id)
        val sparse = extractor.extract(state)
        require(sparse.id == id) { "脱水器返回 id=${sparse.id} 与热槽 id=$id 不一致（fail-closed）" }
        storeCold(sparse)
        stats.swapOutCount++
    }

    /**
     * 显式换出；语义与 [dehydrate] 完全一致。
     */
    fun swapOut(id: Int) {
        dehydrate(id)
    }

    /**
     * 事件出口（[LineageEventSink] 实现）：仅热态 id 转发下游，冷态 / 未知 id 拒绝并计数。
     */
    override fun emit(eventId: String, chara: Int, arg: Int) {
        emitIfHot(eventId, chara, arg)
    }

    /**
     * 事件门控：chara 当前占热槽则转发给下游 sink 并返回 true；否则拒绝（不转发、
     * 累加 [RosterPoolStats.rejectedEvents]）并返回 false。
     */
    fun emitIfHot(eventId: String, chara: Int, arg: Int): Boolean {
        if (hotStates.containsKey(chara)) {
            eventSink?.emit(eventId, chara, arg)
            return true
        }
        stats.rejectedEvents++
        return false
    }

    // ------------------------------------------------------------------
    // 内部：换入 / 淘汰 / 冷态存储
    // ------------------------------------------------------------------

    private fun bringIn(id: Int): H {
        val existing = hotStates[id]
        if (existing != null) {
            hotLru.remove(id)
            hotLru.add(id)
            accessCounts[id] = (accessCounts[id] ?: 0L) + 1L
            stats.swapInCount++
            return existing
        }
        val sparse = coldNodes.remove(id)
            ?: throw IllegalArgumentException("角色 id=$id 未登记在池（既不在热槽也不在冷态），无法 hydrate")
        if (hotStates.size >= hotCapacity) {
            evictHotLru()
        }
        val hot = loader.load(id, sparse)
        hotStates[id] = hot
        hotLru.add(id)
        accessCounts[id] = (accessCounts[id] ?: 0L) + 1L
        stats.swapInCount++
        return hot
    }

    private fun evictHotLru() {
        val eldest = hotLru.firstOrNull() ?: return
        hotLru.remove(eldest)
        val state = hotStates.remove(eldest) ?: return
        val sparse = extractor.extract(state)
        require(sparse.id == eldest) {
            "脱水器返回 id=${sparse.id} 与被淘汰热槽 id=$eldest 不一致（fail-closed）"
        }
        storeCold(sparse)
        stats.hotEvictions++
    }

    private fun storeCold(node: LineageNode) {
        if (coldCapacity == 0) {
            stats.coldEvictions++
            return
        }
        if (coldNodes.size >= coldCapacity) {
            val eldest = coldNodes.entries.first().key
            coldNodes.remove(eldest)
            stats.coldEvictions++
        }
        coldNodes[node.id] = node
    }

    /**
     * 只读查询面：所有方法均为 HashMap / LinkedHashMap O(1) 查找，不触碰 LRU 顺序。
     */
    inner class Inspector {
        /** id 当前是否占热槽。 */
        fun isHot(id: Int): Boolean = hotStates.containsKey(id)

        /** id 当前是否在冷态表。 */
        fun isCold(id: Int): Boolean = coldNodes.containsKey(id)

        /** 取热态对象；非热态返回 null（不刷新 LRU）。 */
        fun hotState(id: Int): H? = hotStates[id]

        /** 取冷态稀疏节点；非冷态返回 null。 */
        fun coldNode(id: Int): LineageNode? = coldNodes[id]

        /** 当前全部热槽 id 快照（逐项唯一）。 */
        fun hotIds(): Set<Int> = hotStates.keys.toSet()

        /** 当前全部冷态 id 快照。 */
        fun coldIds(): Set<Int> = coldNodes.keys.toSet()

        /** 累计换入访问计数（未登记 id 返回 0）。 */
        fun accessCountOf(id: Int): Long = accessCounts[id] ?: 0L

        /** 当前冷态稀疏驻留的固定公式字节估算（判据③）。 */
        fun estimatedColdBytes(): Long = RosterSparseMemory.estimate(coldNodes.values)
    }
}
