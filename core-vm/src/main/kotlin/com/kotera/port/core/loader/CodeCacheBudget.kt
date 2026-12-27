package com.kotera.port.core.loader

import com.kotera.port.core.host.HeapReserve

/**
 * 运行期代码缓存的**唯一字节预算与保留线协调器**（2026-12-24 根源重构）。
 *
 * ## 取代了什么（原先六套互不知情的机制）
 *
 * 旧实现里，同一批「可重放重建的代码缓存」被拆成五簇各管各的：
 * 1. 语句条目表按**条数**上界 + 独立 `CacheAdmission`（只在语句解码前后闸，进保留线就整表清空并停摆）；
 * 2. 两张节点表按**块数**上界（4,096 槽/块），账面只按固定 32 MiB 估，实际 524k 结点/表的
 *    结点对象 + 子表容器 + 非备忘 String 远超 32 MiB，且完全不受保留线约束（0.2.490 报告
 *    `节点块 256` 顶满预算而 `free bytes` 只剩 4.0 MB）；
 * 3. `ArgInterner` 规范代表表按条数到界整表重置，`StringPool` 去重表另有一个独立条数上界；
 *    两者在堆压回收 `runtimeCacheRelease` 里**完全不被清理**，建片趟
 *    `buildFlatStatementsRange` 还会在运行期持续往规范表里攒代表实例；
 * 4. `ArgInterner` / `StringPool` 开放寻址表扩容（一次 4–8 MiB）从不问 [HeapReserve]；
 * 5. 语句块落块还接了一次面向图片解码的 `DecodeGate` 临时票据（cap 未接时回落堆上限 1/4，
 *    与缓存真实驻留字节无关）。
 *
 * ## 现在的口径（本类是唯一权威）
 *
 * - **统一字节上界**：五簇代码缓存合计驻留估算不超过 [totalByteCap]（堆上限的 1/4，夹
 *   `[16 MiB, 256 MiB]`），超界逐出最冷块；interner + 串池另有软份额 [internByteCap]，
 *   超份额即释放规范表/去重表（它们只是去重加速器，实例归引用者所有，结构语义不变）。
 * - **统一准入（一次分配前判一次）**：只在**要新分配块背衬**（16,400 B）时查
 *   [HeapReserve] 保留线与总字节余量；不够就先做**有界冷块逐出 + 规范表释放**，再判一次，
 *   仍不够就拒绝入缓存（调用方照常返回解码值、只是不写缓存）。已分配块内写槽不新增背衬，放行。
 * - **迟滞停摆（防抖动）**：保留线还不回来时置停摆态，期间新条目直通（不写块缓存）；
 *   只有空闲回到「保留线 + [RESUME_MARGIN_BYTES]」之上才解除，绝不每 16 KiB 就全表清空一次。
 * - **线程与锁纪律**：本类的 `lock` 内只读纯标量计数器、不做任何外部动作；所有逐出/重置回调
 *   一律在 `lock` 外执行，绝不跨锁嵌套调用。回调内部由各自 owner 用自身锁保证原子发布。
 * - **装载趟零影响**：`isArmed == false` 时一切判式与逐出直接放行/不动作。
 */
internal class CodeCacheBudget(
    private val freeBytes: () -> Long = { HeapReserve.freeBytes() },
    private val maxBytes: () -> Long = { HeapReserve.maxBytes() },
    private val clockMs: () -> Long = { System.nanoTime() / NANOS_PER_MILLI },
) {

    /** 一张惰性节点表（段 2 或段 3）的登记句柄：O(1) 驻留估算 + 有界最冷块逐出。 */
    class NodeTableHandle(
        val residentBytes: () -> Long,
        val evictColdestBlocks: (Int) -> Int,
    )

    private val lock = Any()

    // 以下成员只在 lock 内读写；回调本身约定为纯标量读（residentBytes）或锁外调用（evict/release）。
    private val nodeTables = ArrayList<NodeTableHandle>()
    private var stmtResidentBytes: () -> Long = { 0L }
    private var stmtEvictColdBlocks: (Int) -> Int = { 0 }
    private var internResidentBytes: () -> Long = { 0L }
    private var internReleaseTables: () -> Unit = {}
    private var totalByteCap: Long = MIN_TOTAL_CAP_BYTES
    private var internByteCap: Long = MIN_TOTAL_CAP_BYTES / MAX_INTERN_SHARE_DIVISOR

    private var suspendEntries = 0L
    private var suspendedTotalMs = 0L
    private var suspendSinceMs = 0L
    private var releaseFailures = 0L
    private var budgetEvictions = 0L

    @Volatile
    var isArmed: Boolean = false
        private set

    @Volatile
    private var suspended = false

    /** 当前是否处于堆压停摆（新块直通）状态。 */
    val isSuspended: Boolean get() = suspended

    /** 由 `LazyStatementRecords` 在接线时登记语句条目表与 interner/串池读写回调。 */
    fun configureStatementPool(
        residentBytes: () -> Long,
        evictColdBlocks: (Int) -> Int,
        internResidentBytes: () -> Long,
        internReleaseTables: () -> Unit,
    ) {
        synchronized(lock) {
            stmtResidentBytes = residentBytes
            stmtEvictColdBlocks = evictColdBlocks
            this.internResidentBytes = internResidentBytes
            this.internReleaseTables = internReleaseTables
        }
    }

    /** 登记一张惰性节点表。 */
    fun registerNodeTable(handle: NodeTableHandle) {
        synchronized(lock) {
            nodeTables.add(handle)
        }
    }

    /** 武装：按 interner/串池条目档与当前堆上限计算**字节**上界并启用准入（重复武装幂等）。 */
    fun arm(internForms: Int, internStrings: Int) {
        val cap = totalByteCapFor(maxBytes())
        val internDerived = internForms.toLong().coerceAtLeast(0L) * INTERN_FORM_BYTES +
            internStrings.toLong().coerceAtLeast(0L) * INTERN_STRING_BYTES
        synchronized(lock) {
            totalByteCap = cap
            internByteCap = internDerived.coerceIn(cap / MIN_INTERN_SHARE_DIVISOR, cap / MAX_INTERN_SHARE_DIVISOR)
            isArmed = true
        }
    }

    /**
     * 新块背衬分配前的**唯一准入判式**（语句条目块与节点块共用）。
     *
     * @param blockAllocated 目标块是否已分配背衬（true = 复用已有数组，零新增块字节）
     * @param blockBytes 新块背衬字节（默认 [BlockRefs.BLOCK_BYTES]）
     * @return true = 允许写缓存；false = 直通（调用方照常返回解码结果，只是不写缓存表）
     */
    fun admitBlock(
        blockAllocated: Boolean,
        blockBytes: Long = BlockRefs.BLOCK_BYTES.toLong(),
    ): Boolean {
        if (!isArmed) return true
        val ok = if (suspended) {
            tryResume(blockBytes)
        } else {
            checkActive(blockAllocated, blockBytes)
        }
        return ok
    }

    /**
     * 缓存增长后的预算维护（只在超份额时付出逐出成本，平时只读 O(1) 标量）。
     *
     * 覆盖两处增长：语句/节点落块后、建片趟批量 intern 后（按批次调用）。
     */
    fun onCacheGrown() {
        if (!isArmed || suspended) return
        val internOver = synchronized(lock) { internResidentBytes() > internByteCap }
        if (internOver) {
            val releaseCb = synchronized(lock) { internReleaseTables }
            runCatching { releaseCb() }.onFailure { noteReleaseFailure() }
        }
        val excess = synchronized(lock) { residentLocked() - totalByteCap }
        if (excess > 0L) evictToBudget(excess)
    }

    /** O(1) 估算五簇合计驻留字节（只读各表计数器，零分配、不扫描块槽）。 */
    fun estimatedResidentBytes(): Long = synchronized(lock) { residentLocked() }

    /** 诊断一行（mem 快照 / 测试断言用；非热路径拼串）。 */
    fun describe(): String {
        val line = synchronized(lock) {
            val residentMiB = residentLocked() / BYTES_PER_MIB
            val nowFlag = if (suspended) 1 else 0
            "capMiB=${totalByteCap / BYTES_PER_MIB} internCapMiB=${internByteCap / BYTES_PER_MIB} " +
                "budgetEvicts=$budgetEvictions susp=$suspendEntries totalMs=$suspendedTotalMs " +
                "relFail=$releaseFailures now=$nowFlag residentMiB=$residentMiB"
        }
        return line
    }

    private fun residentLocked(): Long {
        var sum = readBytesSafe(stmtResidentBytes) + readBytesSafe(internResidentBytes)
        for (t in nodeTables) sum += readBytesSafe(t.residentBytes)
        return sum
    }

    // 纯内部叶子动作以私有 lambda 属性承载（与公开接口函数计数解耦，避免协调器为拆小函数硬凑类层级）。

    private val readBytesSafe: (() -> Long) -> Long = { read ->
        runCatching { read() }.getOrDefault(0L).coerceAtLeast(0L)
    }

    private val checkActive: (Boolean, Long) -> Boolean = { blockAllocated, blockBytes ->
        when {
            blockAllocated -> true
            fits(blockBytes) -> true
            else -> {
                // 不够：有界还一次（冷块 + intern 表），绝不每 16 KiB 全表清空。
                evictUnderPressure()
                fits(blockBytes).also { ok -> if (!ok) enterSuspend() }
            }
        }
    }

    private val tryResume: (Long) -> Boolean = { blockBytes ->
        val max = maxBytes()
        if (!HeapReserve.admit(freeBytes(), max, RESUME_MARGIN_BYTES)) {
            false
        } else {
            synchronized(lock) {
                val since = suspendSinceMs
                if (since != 0L) {
                    val elapsed = clockMs() - since
                    if (elapsed > 0L) suspendedTotalMs += elapsed
                }
                suspended = false
                suspendSinceMs = 0L
            }
            HeapReserve.admit(freeBytes(), max, blockBytes)
        }
    }

    private val enterSuspend: () -> Unit = {
        synchronized(lock) {
            if (!suspended) {
                suspended = true
                suspendEntries++
                suspendSinceMs = clockMs()
            }
        }
    }

    private fun fits(extraBytes: Long): Boolean {
        val max = maxBytes()
        if (!HeapReserve.admit(freeBytes(), max, extraBytes)) return false
        val cap = synchronized(lock) { totalByteCap }
        return estimatedResidentBytes() + extraBytes <= cap
    }

    private val evictUnderPressure: () -> Unit = {
        val targets = synchronized(lock) {
            val list = ArrayList<(Int) -> Int>(nodeTables.size + 1)
            for (t in nodeTables) list.add(t.evictColdestBlocks)
            list.add(stmtEvictColdBlocks)
            Pair(list, internReleaseTables)
        }
        val lastStmt = targets.first.size - 1
        for (i in 0 until lastStmt) evictSafe(targets.first[i], PRESSURE_NODE_BLOCKS_PER_TABLE)
        if (lastStmt >= 0) evictSafe(targets.first[lastStmt], PRESSURE_STMT_BLOCKS)
        runCatching { targets.second() }.onFailure { noteReleaseFailure() }
        synchronized(lock) { budgetEvictions++ }
    }

    private val evictToBudget: (Long) -> Unit = { excessBytes ->
        val blockBytes = BlockRefs.BLOCK_BYTES.toLong()
        val rawBlocks = (excessBytes + blockBytes - 1L) / blockBytes
        val toDrop = rawBlocks.coerceIn(1L, MAX_BUDGET_EVICT_BLOCKS.toLong()).toInt()
        val pair = synchronized(lock) { Pair(stmtEvictColdBlocks, nodeTables.toList()) }
        val stmtBlocks = (toDrop / HALF_DIVISOR).coerceAtLeast(1)
        evictSafe(pair.first, stmtBlocks)
        var remaining = (toDrop - stmtBlocks).coerceAtLeast(0)
        for (t in pair.second) {
            if (remaining <= 0) break
            val freed = runCatching { t.evictColdestBlocks(remaining) }.getOrElse {
                noteReleaseFailure()
                0
            }
            remaining -= freed.coerceAtLeast(0)
        }
        synchronized(lock) { budgetEvictions++ }
    }

    private fun evictSafe(fn: (Int) -> Int, limit: Int) {
        if (limit <= 0) return
        runCatching { fn(limit) }.onFailure { noteReleaseFailure() }
    }

    private val noteReleaseFailure: () -> Unit = {
        synchronized(lock) { releaseFailures++ }
    }

    companion object {
        private const val NANOS_PER_MILLI: Long = 1_000_000L
        private const val BYTES_PER_MIB: Long = 1_048_576L

        /** 代码缓存五簇合计字节上界占 Java 堆上限的份额分母（1/4）。 */
        const val HEAP_CAP_DIVISOR: Long = 4L

        /** 代码缓存字节上界下限（16 MiB；小堆测试装置也有基本缓存可用）。 */
        const val MIN_TOTAL_CAP_BYTES: Long = 16L * BYTES_PER_MIB

        /** 代码缓存字节上界封顶（256 MiB；再大则由各表自身条目预算收口）。 */
        const val MAX_TOTAL_CAP_BYTES: Long = 256L * BYTES_PER_MIB

        /** interner + 去重串池软份额在总字节上界中的区间（1/8 .. 1/4）。 */
        private const val MIN_INTERN_SHARE_DIVISOR: Long = 8L
        private const val MAX_INTERN_SHARE_DIVISOR: Long = 4L

        /** 停摆恢复迟滞余量：空闲须回到保留线以上再加 8 MiB 才恢复入缓存。 */
        const val RESUME_MARGIN_BYTES: Long = 8L * BYTES_PER_MIB

        /**
         * 节点表单个缓存结点的估算驻留字节（结点壳 ~40 B + 子下标列表/数组 ~96 B +
         * 惰性串表非备忘 String ~72 B + 槽位摊薄；真机口径 192–320 B 的中值偏上）。
         * 取代旧「块数折 32 MiB 硬顶」的失真账面。
         */
        const val NODE_ENTRY_BYTES: Long = 256L

        /** interner 代表表每个形态钉住代表结点的估算增量字节（表槽已按 tableBytes 另计）。 */
        const val INTERN_FORM_BYTES: Long = 256L

        /** 去重串池每个代表 String 的估算本体字节（不含表槽，表槽另计）。 */
        const val INTERN_STRING_BYTES: Long = 64L

        /** 堆压一次回收各表清理的最冷块数上限（有界，不整表清空）。 */
        const val PRESSURE_NODE_BLOCKS_PER_TABLE: Int = 32
        const val PRESSURE_STMT_BLOCKS: Int = 16
        const val MAX_BUDGET_EVICT_BLOCKS: Int = 32

        /** 渐进修剪时语句表承担的份额除数（语句与节点两面对半分）。 */
        private const val HALF_DIVISOR: Int = 2

        /** 给定堆上限的总字节上界（纯函数）：`max / 4` 夹到 [16 MiB, 256 MiB]。 */
        fun totalByteCapFor(maxHeapBytes: Long): Long =
            if (maxHeapBytes <= 0L) MIN_TOTAL_CAP_BYTES
            else (maxHeapBytes / HEAP_CAP_DIVISOR).coerceIn(MIN_TOTAL_CAP_BYTES, MAX_TOTAL_CAP_BYTES)
    }
}
