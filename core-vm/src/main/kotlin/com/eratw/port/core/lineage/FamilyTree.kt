package com.eratw.port.core.lineage

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException

/** 祖先深度越界（契约 L0.1 判据②：> 6 代 fail-closed）。 */
class LineageDepthException(message: String) : IllegalArgumentException(message)

/** 收养边会形成环（契约 L0.1 判据③）。 */
class LineageCycleException(message: String) : IllegalArgumentException(message)

/** 族谱 payload 形状错误（版本 / 截断 / 越界）。 */
class LineageFormatException(message: String) : Exception(message)

/**
 * 族谱 DAG（`CONTRACT-HIMERA-W3` §2-L0.1）。
 *
 * ## 结构
 *
 * 节点按**加入序**编成稠密下标（`id` 是业务身份，稀疏；下标只在本类内部用）。每个节点存
 * 一张**祖先位图**：`level 1..6` 各一段 `LongArray`，第 g 段第 i 位 = 「下标 i 是本节点的
 * 第 g 代祖先」。于是亲属判定的祖先类查询是 O(1) 位测试；姐妹 / 姨母 / 表姐妹按「双亲集合
 * 至多 4 位」的常数上界比较，整体仍是 O(1)（不随族谱规模增长）。
 *
 * ## 门禁
 *
 * - **代深上界 6**：加入或收养会让任一节点祖先距离 > 6 时抛 [LineageDepthException]，
 *   且**不留下半截状态**（先算后提交；收养失败回滚边并重算）。
 * - **环检测**：收养边若让「被收养者」成为「收养者」的祖先（即形成环）抛 [LineageCycleException]。
 * - 双亲必须在加入子节点**之前**已入谱（否则抛 [IllegalArgumentException]）——编码顺序据此
 *   可以「按加入序重建」。
 *
 * ## 生物 / 养亲
 *
 * [LineageNode.parentIds] 是生物双亲；养亲走 [adopt] 独立边。亲属判定两者都算双亲
 * （母 / 女 / 祖先），但 [KinshipType.SISTER_FULL] 只认**生物双亲集合完全相同且非空**。
 *
 * ## 线程
 *
 * 非线程安全（宿主单线程使用）；每次会话装配一份，不要跨线程共享。
 */
class FamilyTree {

    /** 稠密下标 → 业务 id。 */
    private val ids = ArrayList<Int>()

    /** 业务 id → 稠密下标。 */
    private val indexById = HashMap<Int, Int>()

    /** 稠密下标 → 节点快照（阶段可变时原位替换）。 */
    private val nodes = ArrayList<LineageNode>()

    /** 稠密下标 → 生物双亲下标。 */
    private val biologicalParents = ArrayList<IntArray>()

    /** 稠密下标 → 养亲下标。 */
    private val adoptiveParents = ArrayList<IntArray>()

    /** 稠密下标 → 子女下标（生物 + 养亲，按加入序）。 */
    private val children = ArrayList<MutableList<Int>>()

    /** 稠密下标 → 祖先位图（stride = [GENERATION_LIMIT] × [words]）。 */
    private val ancestry = ArrayList<LongArray>()

    /** 稠密下标 → 最远祖先距离（无祖先 = 0）。 */
    private val depths = ArrayList<Int>()

    /** 位图当前每段字数（按需倍增）。 */
    private var words = 1

    /** 已入谱节点数。 */
    val size: Int
        get() = nodes.size

    /**
     * 加入一个节点。
     *
     * @throws IllegalArgumentException id 重复 / 双亲未入谱 / 自身为双亲（后者在
     *   [LineageNode] 的 init 里已挡）。
     * @throws LineageDepthException 加入后祖先深度 > [GENERATION_LIMIT]，整笔不生效。
     */
    fun add(node: LineageNode): FamilyTree {
        require(!indexById.containsKey(node.id)) { "节点 id 重复：${node.id}" }
        val newIndex = nodes.size
        ensureCapacity(newIndex)

        val parentIdx = IntArray(node.parentIds.size) { i ->
            indexById[node.parentIds[i]]
                ?: throw IllegalArgumentException(
                    "节点 ${node.id} 的双亲 ${node.parentIds[i]} 尚未加入族谱（必须先加双亲）",
                )
        }

        // 先算后提交：深度越界时族谱保持原样。
        val mask = LongArray(GENERATION_LIMIT * words)
        var depth = 0
        for (p in parentIdx) {
            val first = levelBase(1)
            mask[first + (p ushr 6)] = mask[first + (p ushr 6)] or (1L shl (p and 63))
            for (level in 2..GENERATION_LIMIT) {
                val src = ancestry[p]
                val srcBase = levelBase(level - 1)
                val dstBase = levelBase(level)
                for (w in 0 until words) {
                    mask[dstBase + w] = mask[dstBase + w] or src[srcBase + w]
                }
            }
            depth = maxOf(depth, depths[p] + 1)
        }
        if (depth > GENERATION_LIMIT) {
            throw LineageDepthException(
                "节点 ${node.id} 的祖先深度 $depth 超过上界 $GENERATION_LIMIT（fail-closed）",
            )
        }

        nodes.add(node)
        ids.add(node.id)
        indexById[node.id] = newIndex
        biologicalParents.add(parentIdx)
        adoptiveParents.add(IntArray(0))
        children.add(ArrayList())
        ancestry.add(mask)
        depths.add(depth)
        for (p in parentIdx) children[p].add(newIndex)
        return this
    }

    /**
     * 加一条养亲边（幂等：已存在则原样返回）。
     *
     * @throws LineageCycleException 该边会成环。
     * @throws LineageDepthException 该边让子树深度越上界（边被回滚）。
     */
    fun adopt(childId: Int, parentId: Int): FamilyTree {
        val child = indexOrThrow(childId)
        val parent = indexOrThrow(parentId)
        require(child != parent) { "节点 $childId 不能收养自己" }
        if (biologicalParents[child].contains(parent) || adoptiveParents[child].contains(parent)) {
            return this
        }
        val totalParents = biologicalParents[child].size + adoptiveParents[child].size
        require(totalParents < MAX_TOTAL_PARENTS) {
            "节点 $childId 的双亲已达上限 $MAX_TOTAL_PARENTS（生物 + 养亲）"
        }
        if (isAncestor(child, parent)) {
            throw LineageCycleException("收养边 $parentId → $childId 会成环（$childId 已是 $parentId 的祖先）")
        }

        val previous = adoptiveParents[child]
        adoptiveParents[child] = previous + parent
        children[parent].add(child)
        try {
            recomputeSubtree(child)
        } catch (e: LineageDepthException) {
            // 回滚：恢复无该边的状态，子树位图重算回原样，再把失败如实抛出。
            adoptiveParents[child] = previous
            children[parent].remove(child)
            recomputeSubtree(child)
            throw e
        }
        return this
    }

    /** 节点快照；未入谱返回 null。 */
    fun node(id: Int): LineageNode? = indexById[id]?.let { nodes[it] }

    /** 是否已入谱。 */
    fun contains(id: Int): Boolean = indexById.containsKey(id)

    /** 全部节点（按加入序的快照）。 */
    fun allNodes(): List<LineageNode> = nodes.toList()

    /** 子女 id（生物 + 养亲，按加入序）。 */
    fun childrenOf(id: Int): List<Int> {
        val index = indexOrThrow(id)
        return children[index].map { ids[it] }
    }

    /** 最远祖先距离（根 / 无祖先 = 0）。 */
    fun depthOf(id: Int): Int = depths[indexOrThrow(id)]

    /** 换阶段（原位替换节点快照）；返回更新后的节点。 */
    fun updateStage(id: Int, stage: LineageStage): LineageNode {
        val index = indexOrThrow(id)
        val updated = nodes[index].copy(stage = stage)
        nodes[index] = updated
        return updated
    }

    /**
     * 亲属判定：**b 相对 a 是谁**。
     *
     * 优先级：母 → 女 → 全姐妹 → 异母姐妹 → 外祖母 → 姨母 → 表姐妹 → 无。
     * 反向关系里枚举没收录的（b 是 a 的侄女 / 孙女）返回 [KinshipType.NONE]，见 [KinshipType] 的 KDoc。
     *
     * @throws IllegalArgumentException 任一 id 未入谱。
     */
    fun kinship(a: Int, b: Int): KinshipType {
        val ia = indexOrThrow(a)
        val ib = indexOrThrow(b)
        if (ia == ib) return KinshipType.NONE
        if (hasParent(ia, ib)) return KinshipType.MOTHER
        if (hasParent(ib, ia)) return KinshipType.DAUGHTER
        if (sharesAnyParent(ia, ib)) {
            val pa = biologicalParents[ia].toSet()
            val pb = biologicalParents[ib].toSet()
            return if (pa.isNotEmpty() && pa == pb) KinshipType.SISTER_FULL else KinshipType.SISTER_HALF
        }
        if (hasAncestorAtLevel(ia, ib, 2)) return KinshipType.GRANDMOTHER
        if (isSiblingOfAnyParent(ia, ib)) return KinshipType.AUNT
        if (isCousin(ia, ib)) return KinshipType.COUSIN
        return KinshipType.NONE
    }

    /**
     * RELATION 建议值（**只出建议，不写 RELATION 本体**——写入归装配层）。
     *
     * 母女 200、全姐妹 150、异母姐妹按两位母亲相性 [motherCompat]（0..100）线性折算到 80..140；
     * 其余关系返回 null（本波不给建议）。
     */
    fun suggestRelation(a: Int, b: Int, motherCompat: Int = 100): Int? =
        RelationSuggestion.suggest(kinship(a, b), motherCompat)

    /**
     * 序列化成 payload（不含容器头：magic / 段表 / CRC 由侧车容器负责，归 L7.2）。
     *
     * 布局（大端，与 `DataOutputStream` 一致）：
     * ```
     * version         i32   当前 1
     * 节点数          i32
     * 每节点：
     *   id            i32
     *   生物双亲数     i32 + i32 × N
     *   养亲数         i32 + i32 × N
     *   出生日        i32
     *   阶段          i8    ordinal
     *   seed          i64
     * ```
     * 加入序保证「生物双亲先于子节点」，所以读侧可以单遍重建；养亲边在第二遍补。
     */
    fun encodePayload(): ByteArray {
        val buffer = ByteArrayOutputStream(PAYLOAD_HEADER_BYTES + nodes.size * PAYLOAD_NODE_BYTES)
        val out = DataOutputStream(buffer)
        out.writeInt(PAYLOAD_VERSION)
        out.writeInt(nodes.size)
        for (i in nodes.indices) {
            val node = nodes[i]
            out.writeInt(node.id)
            out.writeInt(biologicalParents[i].size)
            for (p in biologicalParents[i]) out.writeInt(ids[p])
            out.writeInt(adoptiveParents[i].size)
            for (p in adoptiveParents[i]) out.writeInt(ids[p])
            out.writeInt(node.birthDay)
            out.writeByte(node.stage.ordinal)
            out.writeLong(node.seed)
        }
        out.flush()
        return buffer.toByteArray()
    }

    /** 祖先位图的段数（= 契约的代深上界）。 */
    companion object {
        /** 代深上界：超过即 fail-closed（判据②）。 */
        const val GENERATION_LIMIT: Int = 6

        /** 双亲总上限（生物 + 养亲）。 */
        const val MAX_TOTAL_PARENTS: Int = 4

        /** payload 版本。 */
        const val PAYLOAD_VERSION: Int = 1

        /** 读侧节点数上限（挡住坏 payload 把内存打爆）。 */
        const val MAX_NODES: Int = 65536

        private const val PAYLOAD_HEADER_BYTES = 8
        private const val PAYLOAD_NODE_BYTES = 32

        /** 从 payload 重建族谱（与 [encodePayload] 互逆）。 */
        fun decodePayload(bytes: ByteArray): FamilyTree {
            val tree = FamilyTree()
            val input = DataInputStream(ByteArrayInputStream(bytes))
            try {
                val version = input.readInt()
                if (version != PAYLOAD_VERSION) {
                    throw LineageFormatException("族谱 payload 版本不认识：$version（当前 $PAYLOAD_VERSION）")
                }
                val count = input.readInt()
                if (count < 0 || count > MAX_NODES) {
                    throw LineageFormatException("族谱节点数越界：$count")
                }
                val adoptiveEdges = ArrayList<Pair<Int, Int>>(count)
                for (n in 0 until count) {
                    val id = input.readInt()
                    val bioCount = input.readInt()
                    if (bioCount < 0 || bioCount > LineageNode.MAX_BIOLOGICAL_PARENTS) {
                        throw LineageFormatException("节点 $id 的生物双亲数越界：$bioCount")
                    }
                    val bio = ArrayList<Int>(bioCount)
                    repeat(bioCount) { bio.add(input.readInt()) }
                    val adoptCount = input.readInt()
                    if (adoptCount < 0 || adoptCount > MAX_TOTAL_PARENTS) {
                        throw LineageFormatException("节点 $id 的养亲数越界：$adoptCount")
                    }
                    repeat(adoptCount) { adoptiveEdges.add(input.readInt() to id) }
                    val birthDay = input.readInt()
                    val stageOrdinal = input.readByte().toInt()
                    val seed = input.readLong()
                    val stage = LineageStage.entries.getOrNull(stageOrdinal)
                        ?: throw LineageFormatException("节点 $id 的阶段序号越界：$stageOrdinal")
                    tree.add(LineageNode(id, bio, birthDay, stage, seed))
                }
                val trailing = input.available()
                if (trailing != 0) throw LineageFormatException("族谱 payload 尾部多余 $trailing 字节")
                for ((parent, child) in adoptiveEdges) tree.adopt(child, parent)
            } catch (e: EOFException) {
                throw LineageFormatException("族谱 payload 截断：${e.message}")
            } catch (e: IOException) {
                throw LineageFormatException("族谱 payload 读取失败：${e.message}")
            }
            return tree
        }
    }

    // ------------------------------------------------------------------
    // 内部：位图与亲属判定
    // ------------------------------------------------------------------

    private fun levelBase(level1Based: Int): Int = (level1Based - 1) * words

    private fun ensureCapacity(index: Int) {
        val needed = (index ushr 6) + 1
        if (needed <= words) return
        var newWords = words
        while (newWords < needed) newWords = newWords shl 1
        for (i in ancestry.indices) {
            val old = ancestry[i]
            val grown = LongArray(GENERATION_LIMIT * newWords)
            for (level in 0 until GENERATION_LIMIT) {
                System.arraycopy(old, level * words, grown, level * newWords, words)
            }
            ancestry[i] = grown
        }
        words = newWords
    }

    private fun recomputeSubtree(start: Int) {
        val stack = ArrayDeque<Int>()
        stack.addLast(start)
        while (stack.isNotEmpty()) {
            val index = stack.removeLast()
            val mask = LongArray(GENERATION_LIMIT * words)
            var depth = 0
            for (p in allParents(index)) {
                val first = levelBase(1)
                mask[first + (p ushr 6)] = mask[first + (p ushr 6)] or (1L shl (p and 63))
                for (level in 2..GENERATION_LIMIT) {
                    val src = ancestry[p]
                    val srcBase = levelBase(level - 1)
                    val dstBase = levelBase(level)
                    for (w in 0 until words) {
                        mask[dstBase + w] = mask[dstBase + w] or src[srcBase + w]
                    }
                }
                depth = maxOf(depth, depths[p] + 1)
            }
            if (depth > GENERATION_LIMIT) {
                throw LineageDepthException(
                    "节点 ${ids[index]} 的祖先深度 $depth 超过上界 $GENERATION_LIMIT（fail-closed）",
                )
            }
            ancestry[index] = mask
            depths[index] = depth
            for (child in children[index]) stack.addLast(child)
        }
    }

    private fun allParents(index: Int): IntArray {
        val bio = biologicalParents[index]
        val adopt = adoptiveParents[index]
        if (adopt.isEmpty()) return bio
        return bio + adopt
    }

    private fun hasParent(child: Int, parent: Int): Boolean =
        biologicalParents[child].contains(parent) || adoptiveParents[child].contains(parent)

    private fun sharesAnyParent(a: Int, b: Int): Boolean {
        for (p in allParents(a)) {
            if (hasParent(b, p)) return true
        }
        return false
    }

    private fun hasAncestorAtLevel(node: Int, candidate: Int, level: Int): Boolean {
        val base = levelBase(level)
        val word = ancestry[node][base + (candidate ushr 6)]
        return ((word ushr (candidate and 63)) and 1L) == 1L
    }

    private fun isAncestor(ancestor: Int, of: Int): Boolean {
        for (level in 1..GENERATION_LIMIT) {
            if (hasAncestorAtLevel(of, ancestor, level)) return true
        }
        return false
    }

    private fun isSiblingOfAnyParent(node: Int, candidate: Int): Boolean {
        for (p in allParents(node)) {
            if (p != candidate && sharesAnyParent(p, candidate)) return true
        }
        return false
    }

    private fun isCousin(a: Int, b: Int): Boolean {
        for (pa in allParents(a)) {
            for (pb in allParents(b)) {
                if (pa != pb && sharesAnyParent(pa, pb)) return true
            }
        }
        return false
    }

    private fun indexOrThrow(id: Int): Int =
        indexById[id] ?: throw IllegalArgumentException("节点 $id 不在族谱里")
}

/**
 * RELATION 派生规则（契约 L0.1：只出建议值，写入归装配层）。
 *
 * 数值口径：母女 200 / 全姐妹 150 / 异母姐妹 80..140（按两位母亲相性线性折算）。
 * 这些是**建议**，装配层可以按本地设定覆盖——本类不读也不写 `RELATION` 变量本体。
 */
object RelationSuggestion {
    /** 母女建议值。 */
    const val MOTHER_DAUGHTER: Int = 200

    /** 全姐妹建议值。 */
    const val SISTER_FULL: Int = 150

    /** 异母姐妹下界（相性 0）。 */
    const val SISTER_HALF_MIN: Int = 80

    /** 异母姐妹上界（相性 100）。 */
    const val SISTER_HALF_MAX: Int = 140

    /** 按亲属类型与母亲相性给建议值；本波不覆盖的关系返回 null。 */
    fun suggest(type: KinshipType, motherCompat: Int): Int? = when (type) {
        KinshipType.MOTHER, KinshipType.DAUGHTER -> MOTHER_DAUGHTER
        KinshipType.SISTER_FULL -> SISTER_FULL
        KinshipType.SISTER_HALF -> {
            val compat = motherCompat.coerceIn(0, 100)
            SISTER_HALF_MIN + (SISTER_HALF_MAX - SISTER_HALF_MIN) * compat / 100
        }
        else -> null
    }
}
