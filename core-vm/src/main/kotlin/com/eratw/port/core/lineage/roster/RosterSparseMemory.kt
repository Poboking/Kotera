package com.eratw.port.core.lineage.roster

import com.eratw.port.core.lineage.LineageNode

/**
 * 冷态稀疏驻留的固定字节估算（`CONTRACT-HIMERA-W3` §2-L1.1 判据③）。
 *
 * ## 冷态保留哪些字段
 *
 * 冷态条目就是 L0.1 的不可变 [LineageNode]，只保留 lineage 稀疏字段：
 *
 * - `id`：角色稳定身份（Int，线格式 i32）；
 * - `parentIds`：生物双亲 id 列表（0..2 位，每位 Int）；
 * - `birthDay`：出生日（Int，游戏内天）；
 * - `stage`：阶段枚举（线格式 i8 ordinal；内存里是枚举引用，保守按 1 字节载荷计）；
 * - `seed`：确定性种子（Long，8 字节）。
 *
 * 热态运行期字段（HP、位置、状态旗标、关系投影、访问计数等）**不进冷态**：
 * 脱水时由 [RosterSparseExtractor] 只抽出上面五个字段，热态对象本身随槽位移除。
 *
 * ## 固定公式（逻辑估算，非 JVM 精确堆占用）
 *
 * 每条冷态记录的估算字节数：
 *
 * ```
 * entryBytes(n) = id 4 + birthDay 4 + stage 1 + seed 8
 *               + parentIds 4 × n（n = 双亲数，0..2）
 *               + 容器开销常数 48（LineageNode 实例、List 与底层数组、
 *                 HashMap 条目与 key 引用的保守固定合计）
 *               = 65 + 4n 字节
 * ```
 *
 * n ≤ 2 ⇒ 单条最坏 [MAX_COLD_ENTRY_BYTES] = 73 字节。
 * 400 子嗣热 60 / 冷 340 的稳态下，340 条冷态最坏（全部双亲 2 位）=
 * 340 × 73 = 24,820 字节（约 24.2 KiB），低于 [COLD_MEMORY_LIMIT_BYTES] = 64 KiB 上限。
 *
 * 这是**稀疏字段载荷 + 固定容器常数**的保守估算，用于池容量闸与判据③的可断言上限；
 * 精确 JVM 堆占用受对象对齐与 HashMap 桶数组影响，持久化线格式（含段头/CRC）归 L7.2
 * 侧车 `lineage.bin`，本对象不替代那一侧的字节账。
 */
object RosterSparseMemory {

    /** id 字段字节数（Int）。 */
    const val ID_BYTES: Int = 4

    /** birthDay 字段字节数（Int）。 */
    const val BIRTH_DAY_BYTES: Int = 4

    /** stage 字段载荷字节数（ordinal 线格式 i8；枚举引用的内存开销计入容器常数）。 */
    const val STAGE_BYTES: Int = 1

    /** seed 字段字节数（Long）。 */
    const val SEED_BYTES: Int = 8

    /** 每位双亲 id 的字节数（Int）。 */
    const val PARENT_ID_BYTES: Int = 4

    /** 容器与对象开销固定常数（LineageNode / List / HashMap 条目 / 引用的保守合计）。 */
    const val CONTAINER_OVERHEAD_BYTES: Int = 48

    /** 生物双亲上限（与 [LineageNode.MAX_BIOLOGICAL_PARENTS] 同源，此处独立常量避免跨包引用漂移）。 */
    const val MAX_PARENTS: Int = 2

    /** 单条冷态记录最坏估算字节数（n = 2）：65 + 4×2 = 73。 */
    const val MAX_COLD_ENTRY_BYTES: Int =
        ID_BYTES + BIRTH_DAY_BYTES + STAGE_BYTES + SEED_BYTES +
            PARENT_ID_BYTES * MAX_PARENTS + CONTAINER_OVERHEAD_BYTES

    /** 冷态驻留估算上限：64 KiB（340 条最坏 24,820 B 远低于此）。 */
    const val COLD_MEMORY_LIMIT_BYTES: Long = 64L * 1024L

    /** 单条冷态节点的固定公式估算字节数。 */
    fun entryBytes(node: LineageNode): Long {
        require(node.parentIds.size <= MAX_PARENTS) {
            "双亲数越界：${node.parentIds.size}（上限 $MAX_PARENTS）"
        }
        return ID_BYTES.toLong() + BIRTH_DAY_BYTES + STAGE_BYTES + SEED_BYTES +
            PARENT_ID_BYTES * node.parentIds.size + CONTAINER_OVERHEAD_BYTES
    }

    /** 一批冷态节点的估算总字节数。 */
    fun estimate(nodes: Collection<LineageNode>): Long = nodes.sumOf { entryBytes(it) }
}
