package com.eratw.port.core.world.economy

/** 解锁节点种类：设施 / 配方 / 称号。 */
enum class UnlockNodeKind {
    FACILITY,
    RECIPE,
    TITLE,
}

/**
 * 解锁树节点。
 *
 * @param prerequisites 前置节点 id 集合（必须全部已解锁）
 * @param costs 解锁花费（三账之一或多个；空表 = 免费）
 */
data class UnlockNode(
    val id: String,
    val kind: UnlockNodeKind,
    val prerequisites: Set<String> = emptySet(),
    val costs: Map<EconomyAccount, Long> = emptyMap(),
) {
    init {
        require(id.isNotBlank()) { "解锁节点 id 不能为空" }
        require(prerequisites.none { it.isBlank() }) { "前置 id 不得为空串：$id" }
        require(costs.values.all { it >= 0L }) { "花费不得为负：$id" }
    }
}

/** 解锁尝试结果状态。 */
enum class UnlockStatus {
    /** 本次成功解锁并扣款。 */
    UNLOCKED,

    /** 节点此前已解锁：幂等返回，不重复扣款。 */
    ALREADY_UNLOCKED,

    /** 前置未全部解锁：拒绝且不扣款。 */
    PREREQUISITE_MISSING,

    /** 余额不足：拒绝且不扣款。 */
    INSUFFICIENT_RESOURCES,

    /** 节点 id 不存在：fail-closed。 */
    UNKNOWN_NODE,
}

/**
 * 解锁结果。
 *
 * @param missingPrerequisites 前置不满足时缺失的前置 id 集合
 * @param shortfall 余额不足时各账缺口（需要额 - 现有额）
 */
data class UnlockResult(
    val status: UnlockStatus,
    val nodeId: String,
    val missingPrerequisites: Set<String> = emptySet(),
    val shortfall: Map<EconomyAccount, Long> = emptyMap(),
)

/**
 * 解锁树（HIMERA-W2 G2 economy）。
 *
 * 建树期一次性完成拓扑校验：重复 id、未知前置、环依赖全部 fail-closed 抛异常，
 * 运行期 [unlock] 不再做图遍历，只做「已解锁 / 前置 / 余额」三道常数检查。
 *
 * 幂等：同一节点重复 [unlock] 第二次起返回 [UnlockStatus.ALREADY_UNLOCKED]，
 * 不重复扣款、不改变解锁集合。
 *
 * 纯 JVM、无静态可变状态。
 */
class UnlockTree(nodes: List<UnlockNode>) {
    private val nodesById: Map<String, UnlockNode>
    private val unlocked: MutableSet<String> = LinkedHashSet()
    private val topologicalOrder: List<String>

    init {
        val seen = HashSet<String>()
        nodes.forEach { node ->
            require(seen.add(node.id)) { "解锁节点 id 重复：${node.id}" }
        }
        nodesById = nodes.associateBy { it.id }
        // 建树期 fail-closed：未知前置直接拒，不把坏树留到运行期。
        nodes.forEach { node ->
            node.prerequisites.forEach { pre ->
                require(nodesById.containsKey(pre)) {
                    "节点 ${node.id} 引用了不存在的前置：$pre"
                }
            }
        }
        topologicalOrder = computeTopologicalOrder(nodes)
    }

    /** 取节点定义；不存在返回 null。 */
    fun node(id: String): UnlockNode? = nodesById[id]

    /** 节点是否已解锁。 */
    fun isUnlocked(id: String): Boolean = unlocked.contains(id)

    /** 已解锁节点 id 只读快照。 */
    fun unlockedIds(): Set<String> = unlocked.toSet()

    /** 建树期算好的拓扑序（前置恒在后继之前）。 */
    fun topologicalOrder(): List<String> = topologicalOrder

    /**
     * 不扣款的可解锁判定：节点存在、未解锁、前置齐、余额够。
     * 已解锁节点返回 false（幂等语义由 [unlock] 的 ALREADY_UNLOCKED 表达）。
     */
    fun canUnlock(id: String, ledgers: EconomyLedgers): Boolean {
        val node = nodesById[id]
        return node != null &&
            !unlocked.contains(id) &&
            node.prerequisites.all { it in unlocked } &&
            node.costs.all { (account, cost) -> ledgers.balance(account) >= cost }
    }

    /**
     * 尝试解锁节点。
     *
     * 顺序：未知节点 → 已解锁（幂等）→ 前置缺失 → 余额不足 → 扣款并标记。
     * 任一拒绝路径都不写账本、不改解锁集合。
     *
     * @param day 解锁发生的游戏日（仅进流水取证标签，缺省 0）
     */
    fun unlock(id: String, ledgers: EconomyLedgers, day: Int = 0): UnlockResult {
        val node = nodesById[id]
        return when {
            node == null -> UnlockResult(UnlockStatus.UNKNOWN_NODE, id)
            unlocked.contains(id) -> UnlockResult(UnlockStatus.ALREADY_UNLOCKED, id)
            else -> rejectionFor(node, ledgers, id) ?: commitUnlock(node, ledgers, day, id)
        }
    }

    /** 前置 / 余额两道预检；都通过返回 null，交给 [commitUnlock] 扣款。 */
    private fun rejectionFor(node: UnlockNode, ledgers: EconomyLedgers, id: String): UnlockResult? {
        val missing = node.prerequisites.filterNot { it in unlocked }.toSet()
        val shortfall = node.costs.entries.mapNotNull { (account, cost) ->
            val balance = ledgers.balance(account)
            if (balance < cost) account to (cost - balance) else null
        }.toMap()
        return when {
            missing.isNotEmpty() ->
                UnlockResult(UnlockStatus.PREREQUISITE_MISSING, id, missingPrerequisites = missing)
            shortfall.isNotEmpty() ->
                UnlockResult(UnlockStatus.INSUFFICIENT_RESOURCES, id, shortfall = shortfall)
            else -> null
        }
    }

    /** 前置与余额都已预检；逐账扣款（spend 仍 fail-closed，预检通过时理论上不会失败）。 */
    private fun commitUnlock(
        node: UnlockNode,
        ledgers: EconomyLedgers,
        day: Int,
        id: String,
    ): UnlockResult {
        node.costs.forEach { (account, cost) ->
            if (cost > 0L) {
                val ok = ledgers.spend(account, cost, day, "unlock.${node.id}.${account.name}")
                check(ok) { "预检通过却扣款失败：$id $account" }
            }
        }
        unlocked.add(id)
        return UnlockResult(UnlockStatus.UNLOCKED, id)
    }

    /**
     * Kahn 拓扑排序：入度 = 前置数，前置出队后递减后继入度。
     * 处理完仍有节点未出队 ⇒ 存在环，建树期直接抛异常（解锁不卡死判据）。
     */
    private fun computeTopologicalOrder(nodes: List<UnlockNode>): List<String> {
        val indegree = HashMap<String, Int>()
        val dependents = HashMap<String, MutableList<String>>()
        nodes.forEach { node ->
            indegree[node.id] = node.prerequisites.size
            node.prerequisites.forEach { pre ->
                dependents.getOrPut(pre) { mutableListOf() }.add(node.id)
            }
        }
        val queue = ArrayDeque<String>()
        nodes.forEach { if (indegree[it.id] == 0) queue.addLast(it.id) }
        val order = mutableListOf<String>()
        while (queue.isNotEmpty()) {
            val id = queue.removeFirst()
            order.add(id)
            dependents[id]?.forEach { child ->
                val remaining = (indegree[child] ?: 0) - 1
                indegree[child] = remaining
                if (remaining == 0) queue.addLast(child)
            }
        }
        if (order.size != nodes.size) {
            val cyclic = nodes.map { it.id }.filterNot { it in order }.sorted()
            throw IllegalArgumentException("解锁树存在环，无法拓扑排序：$cyclic")
        }
        return order
    }
}
