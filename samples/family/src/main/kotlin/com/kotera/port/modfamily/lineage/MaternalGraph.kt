package com.kotera.port.modfamily.lineage

/**
 * 父母分型血缘图（LINEAGE-S1）。
 *
 * 与 mod-family `FamilyGraph`（SDK 示例，父母不分型、String 键）刻意分道：本图
 * - 节点键 = [LineageKey]（实体身份 或 CSV 初祖母锚，两段数值空间不相交）；
 * - 每个孩子**至多一条 MOTHER 边 + 至多一条 FATHER 边**（母系链由此良构：每节点至多一个生母，
 *   祖母/姨甥判定走链即得，无需通用 LCA）；
 * - 亲缘分型 [KinshipKind] 首版覆盖蓝图 §4.1 伦理判定需要的四族：母女 / 同母姐妹 / 异母姐妹 /
 *   祖孙，加姨甥。
 *
 * 纯内存值对象：构建期全量校验（重复 id、自亲、环），构建后只读。所有集合按节点 raw 升序，
 * 同输入同顺序（可复现、可对拍）。
 *
 * S1 边界：父系直系与父系旁系亲缘枚举未开（[KinshipKind] KDoc）；边数据来自实体扫描
 * （[com.kotera.port.modfamily.LineageApi]），本类不做存在性核验 —— 悬空实体键照样成边，
 * 上层用 [EntityApi] 的存活语义把关。
 */
class MaternalGraph private constructor(
    private val motherEdge: Map<Long, LineageKey>,
    private val fatherEdge: Map<Long, LineageKey>,
    private val childIndex: Map<Long, List<LineageKey>>,
    private val knownNodes: Set<Long>,
) {

    /**
     * 单个血统子嗣的图记录。
     *
     * @property id 子嗣节点键（实体；初祖母锚永不作为孩子出现）。
     * @property mother 生母节点键，**恒非空**：生母是原作 CSV 角色时传初祖母锚
     *   （[LineageKey.ofMatriarchCsv]），是血统子嗣实体时传实体键。
     * @property father 生父节点键；[LineageKey.NULL] = 父亲为 MASTER（玩家，缺省语义）。
     *   实体键只在父身份是扩展实体时出现；初祖母锚作为父亲非法（抛错）。
     */
    data class ChildRecord(
        val id: LineageKey,
        val mother: LineageKey,
        val father: LineageKey = LineageKey.NULL,
    )

    /** 某节点生母键；无母边（初祖母锚自身）返回 null。 */
    fun motherOf(child: LineageKey): LineageKey? {
        requireNode(child)
        return motherEdge[child.raw]
    }

    /** 某节点生父键；无父边（父亲 = MASTER 或初祖母锚）返回 null。 */
    fun fatherOf(child: LineageKey): LineageKey? {
        requireNode(child)
        return fatherEdge[child.raw]
    }

    /** 某家长的全部血统子女，按子女 raw 升序；无子女返回空表。 */
    fun childrenOf(parent: LineageKey): List<LineageKey> {
        requireNode(parent)
        return childIndex[parent.raw] ?: emptyList()
    }

    /**
     * 亲缘分型（语义见 [KinshipKind]）。任一节点不在图内抛 [IllegalArgumentException]
     * （纯库 fail-closed；mod 面的干净哨兵版在 [com.kotera.port.modfamily.LineageApi]）。
     */
    fun kinshipKind(a: LineageKey, b: LineageKey): KinshipKind {
        requireNode(a)
        requireNode(b)
        if (a == b) return KinshipKind.SELF
        val motherOfA = motherEdge[a.raw]
        val motherOfB = motherEdge[b.raw]
        // 判定序即语义：母系直系 → 同母姐妹 → 姨甥（母系血亲优先于缺省父口径）→ 同父异母。
        return directLine(a, b, motherOfA, motherOfB)
            ?: sameMotherSister(a, b, motherOfA, motherOfB)
            ?: auntOrNiece(motherOfA, motherOfB)
            ?: paternalHalfSister(a, b, motherOfA, motherOfB)
            ?: KinshipKind.UNRELATED
    }

    /** 母系直系：母（距离 1）与外祖母/外孙女（距离 2，经 MOTHER 边）。 */
    private fun directLine(
        a: LineageKey,
        b: LineageKey,
        motherOfA: LineageKey?,
        motherOfB: LineageKey?,
    ): KinshipKind? {
        val grandmotherOfA = motherOfA?.let { motherEdge[it.raw] }
        val grandmotherOfB = motherOfB?.let { motherEdge[it.raw] }
        return when {
            motherOfB == a -> KinshipKind.MOTHER
            motherOfA == b -> KinshipKind.DAUGHTER
            grandmotherOfB == a -> KinshipKind.GRANDMOTHER
            grandmotherOfA == b -> KinshipKind.GRANDDAUGHTER
            else -> null
        }
    }

    /** 同母姐妹（初祖母锚没有生母键，自然跳过）。 */
    private fun sameMotherSister(
        a: LineageKey,
        b: LineageKey,
        motherOfA: LineageKey?,
        motherOfB: LineageKey?,
    ): KinshipKind? {
        if (motherOfA == null || motherOfB == null || motherOfA != motherOfB) return null
        return if (fatherEdge[a.raw] == fatherEdge[b.raw]) {
            KinshipKind.FULL_SISTER
        } else {
            KinshipKind.HALF_SISTER_MATERNAL
        }
    }

    /** 姨甥：a 与 b 的生母同母（a 是 b 的姨母）；镜像得甥女。 */
    private fun auntOrNiece(motherOfA: LineageKey?, motherOfB: LineageKey?): KinshipKind? {
        val grandmotherOfA = motherOfA?.let { motherEdge[it.raw] }
        val grandmotherOfB = motherOfB?.let { motherEdge[it.raw] }
        return when {
            motherOfA != null && grandmotherOfB != null && motherOfA == grandmotherOfB ->
                KinshipKind.MATERNAL_AUNT
            motherOfB != null && grandmotherOfA != null && motherOfB == grandmotherOfA ->
                KinshipKind.MATERNAL_NIECE
            else -> null
        }
    }

    /** 同父异母姐妹：实体父相等，或双方都缺省（同为 MASTER 之女）。 */
    private fun paternalHalfSister(
        a: LineageKey,
        b: LineageKey,
        motherOfA: LineageKey?,
        motherOfB: LineageKey?,
    ): KinshipKind? {
        if (motherOfA == null || motherOfB == null) return null
        val fatherOfA = fatherEdge[a.raw]
        val fatherOfB = fatherEdge[b.raw]
        val sameFather = (fatherOfA != null && fatherOfA == fatherOfB) ||
            (fatherOfA == null && fatherOfB == null)
        return if (sameFather) KinshipKind.HALF_SISTER_PATERNAL else null
    }

    /** 节点是否在图内（实体子嗣、被引用的母/父键、初祖母锚都算）。 */
    fun contains(node: LineageKey): Boolean = node.raw in knownNodes

    private fun requireNode(node: LineageKey) {
        require(node.raw in knownNodes) { "血缘图不认识该节点：$node" }
    }

    companion object {

        /**
         * 由孩子记录集构图。构建期校验：
         * 重复 id、自亲（id == mother / id == father）、锚作父、母键为空、母系环，命中即抛
         * [IllegalArgumentException] / [MaternalCycleException]。
         */
        fun of(records: List<ChildRecord>): MaternalGraph {
            val ids = mutableSetOf<Long>()
            records.forEach { record ->
                require(!record.id.isNull) { "子嗣节点键不允许为空" }
                require(record.id.raw !in ids) { "重复的子嗣节点：${record.id}" }
                ids.add(record.id.raw)
                require(!record.mother.isNull) { "子嗣 ${record.id} 缺生母键（母系链是本图良构的前提）" }
                require(record.mother != record.id) { "自亲（自己作自己的生母）：${record.id}" }
                if (record.father != LineageKey.NULL) {
                    require(record.father != record.id) { "自亲（自己作自己的生父）：${record.id}" }
                    require(!record.father.isMatriarch) {
                        "初祖母锚不能作为父亲：child=${record.id} father=${record.father}"
                    }
                }
            }
            rejectMotherCycles(records)

            val motherEdge = HashMap<Long, LineageKey>(records.size)
            val fatherEdge = HashMap<Long, LineageKey>()
            val childrenByParent = HashMap<Long, MutableList<LineageKey>>()
            val nodes = HashSet<Long>(ids)
            records.forEach { record ->
                motherEdge[record.id.raw] = record.mother
                nodes.add(record.mother.raw)
                childrenByParent.getOrPut(record.mother.raw) { mutableListOf() }.add(record.id)
                if (record.father != LineageKey.NULL) {
                    fatherEdge[record.id.raw] = record.father
                    nodes.add(record.father.raw)
                    childrenByParent.getOrPut(record.father.raw) { mutableListOf() }.add(record.id)
                }
            }
            val childIndex = childrenByParent.mapValues { (_, children) ->
                children.sortedBy { it.raw }
            }
            return MaternalGraph(motherEdge, fatherEdge, childIndex, nodes)
        }

        /**
         * 母系环拒绝：每节点至多一个生母，母链是函数图 —— 逐节点上行，当次路径重现即环。
         * 数据来源是实体引用，只有存档损坏才可能造出环，fail-closed 不静默破图。
         */
        private fun rejectMotherCycles(records: List<ChildRecord>) {
            val motherById = records.associate { it.id.raw to it.mother }
            val safe = HashSet<Long>()
            records.forEach { record ->
                val path = LinkedHashSet<Long>()
                var current: Long? = record.id.raw
                while (current != null) {
                    if (current in safe) break
                    if (current in path) {
                        throw MaternalCycleException(path.map(::LineageKey) + LineageKey(current))
                    }
                    path.add(current)
                    current = motherById[current]?.raw
                }
                safe.addAll(path)
            }
        }
    }
}

/** 母系环异常：携当次上行的路径快照（含环闭合点）。 */
class MaternalCycleException(path: List<LineageKey>) :
    IllegalArgumentException("母系环：${path.joinToString(" -> ")}")
