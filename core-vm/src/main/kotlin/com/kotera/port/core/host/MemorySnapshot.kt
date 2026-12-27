package com.kotera.port.core.host

/**
 * 六相位内存快照（MEMBUDGET-1 / W1 第二批）：把「哪一个时刻、多少内存、从哪来的」记成一行。
 *
 * ## 为什么单独一支而不并进 `RunWatch` 的轨迹行
 *
 * 轨迹行（`RunTrail.formatLine`）是**崩溃取证**的口径，只有 used/max/native 三列，且被
 * `RunTrailTest` 逐字钉住；快照要的是**分项**（PSS total/dalvik/native/other、我们的 native
 * 缓存驻留、SCRATCH 在飞）。把两类读数塞进同一行会让崩溃现场的轨迹变宽、变慢，也会让
 * 「轨迹格式」这一稳定契约随观测需求反复改。所以快照走自己的文件、自己的形状。
 *
 * ## 相位（主人 2026-12-01 指定六处）
 *
 * `boot`（启动）/ `scene.enter`（进场景）/ `decode.pre`·`decode.post`（大图解码前后）/
 * `scene.leave`（离场景）/ `day.settle`（日结算前后）/ `day.n`（连续多日趋势）。
 * 相位是**自由文本**，本类不校验词表 —— 校验放调用方，避免 core 依赖 app 的阶段命名。
 *
 * ## 口径纪律
 *
 * - 每个字段未知给 `-1`（写 `?`），**不写 0**；
 * - `pssCalibrated=false` 时 PSS 只报读数、不报填充率（分母未标定，见 [MemoryBudget.Reading]）；
 * - 分项（dalvik/native/other）是 PSS 的**组成部分**，不得与 total 相加当总量。
 *
 * @property phase 相位名（见类 KDoc，自由文本）
 * @property elapsedMs 距进程起点毫秒（单调钟，与心跳同基准）
 * @property pssCalibrated 进程级分母是否已真机标定（未标定 ⇒ 压力判定不采 PSS 分支）
 */
data class MemorySnapshot(
    val phase: String,
    val elapsedMs: Long,
    val heapUsed: Long = -1L,
    val heapMax: Long = -1L,
    val pssTotal: Long = -1L,
    val pssDalvik: Long = -1L,
    val pssNative: Long = -1L,
    val pssOther: Long = -1L,
    val pssCalibrated: Boolean = false,
    val nativeHeapAllocated: Long = -1L,
    val nativeCacheBytes: Long = -1L,
    val scratchInFlight: Long = -1L,
) {

    /**
     * 一行快照。形状（示例）：
     *
     * `snap t=18342ms phase=scene.enter heap=312/512MiB pss=690MiB(uncal) dv=437 nat=99 oth=154
     *  natHeap=121MiB natCache=64MiB scr=12MiB`
     *
     * 未知列整段消失（不写 `?MiB` 占位串，避免被读成 0）；`pss` 整列为 `-1` 时只写 `pss=?`。
     */
    fun format(): String = buildString(INITIAL_CAPACITY) {
        append("snap t=").append(elapsedMs).append("ms phase=").append(phase)
        append(" heap=").append(mibOrQ(heapUsed)).append('/').append(mibOrQ(heapMax)).append("MiB")
        append(" pss=")
        if (pssTotal < 0L) {
            append('?')
        } else {
            append(mibOrQ(pssTotal)).append("MiB")
            append(if (pssCalibrated) "" else "(uncal)")
            if (pssDalvik >= 0L || pssNative >= 0L || pssOther >= 0L) {
                append(" dv=").append(mibOrQ(pssDalvik))
                append(" nat=").append(mibOrQ(pssNative))
                append(" oth=").append(mibOrQ(pssOther))
            }
        }
        if (nativeHeapAllocated >= 0L) append(" natHeap=").append(mibOrQ(nativeHeapAllocated)).append("MiB")
        if (nativeCacheBytes >= 0L) append(" natCache=").append(mibOrQ(nativeCacheBytes)).append("MiB")
        if (scratchInFlight >= 0L) append(" scr=").append(mibOrQ(scratchInFlight)).append("MiB")
    }

    private fun mibOrQ(bytes: Long): String =
        if (bytes < 0L) "?" else (bytes / BYTES_PER_MIB).toString()

    private companion object {
        const val BYTES_PER_MIB = 1024L * 1024L

        /** 一行快照的初始容量（约 160 字符，一次分配到位，稳态不扩容）。 */
        const val INITIAL_CAPACITY = 160
    }
}

/**
 * 快照的滚动账（内存环形表 + 落盘节流 + 相邻重复去重）。
 *
 * ## 三条纪律
 *
 * 1. **采样不节流、落盘节流**：与 `RunWatch` 同口径。环路表不要钱，写盘要钱；
 * 2. **相邻重复去重**：同一相位、同一批读数在 [minIntervalMs] 内重复上报只算一次 ——
 *    回合边界每几十毫秒一发，不去重会把 512 行全灌成同一行，真要看趋势时反而读不出；
 *    `force=true` 无视去重（系统压力 / 冻结现场那几发必须留）；
 * 3. **锁内只碰表**：格式化与写盘都在锁外，避免 UI 线程钉一发时等 VM 线程的磁盘 IO
 *    （`TrailWriteGate` 的既有教训）。
 *
 * 本类**不做 IO**：`maybeAppend` 返回需要落盘的全文，调用方决定写不写、写到哪。
 */
class MemorySnapshotLog(
    private val maxLines: Int = DEFAULT_MAX_LINES,
    private val minIntervalMs: Long = DEFAULT_MIN_INTERVAL_MS,
) {

    init {
        require(maxLines > 0) { "maxLines 必须 > 0（实际 $maxLines）" }
        require(minIntervalMs >= 0L) { "minIntervalMs 不许为负（实际 $minIntervalMs）" }
    }

    private val lock = Any()
    private val lines = ArrayDeque<String>()
    private var lastAtMs = -1L
    private var lastLine = ""

    /**
     * 记一发。
     *
     * @return 需要落盘的全文（旧在前）；`null` = 被节流/去重掉，不落盘
     */
    fun maybeAppend(nowMs: Long, snapshot: MemorySnapshot, force: Boolean = false): List<String>? {
        val line = snapshot.format()
        synchronized(lock) {
            val throttled = !force && lastAtMs >= 0L && nowMs - lastAtMs < minIntervalMs && line == lastLine
            if (throttled) return null
            lastAtMs = nowMs
            lastLine = line
            lines.addLast(line)
            while (lines.size > maxLines) lines.removeFirst()
            return lines.toList()
        }
    }

    /** 当前环形表（旧在前）。诊断口用。 */
    fun lines(): List<String> = synchronized(lock) { lines.toList() }

    fun size(): Int = synchronized(lock) { lines.size }

    companion object {
        /** 512 行 ≈ 64 KB：足够覆盖「连续多日」的趋势，又不至于撑大应用私有目录。 */
        const val DEFAULT_MAX_LINES = 512

        /** 落盘最小间隔（毫秒）：与 `RunWatch` 的轨迹落盘同量级。 */
        const val DEFAULT_MIN_INTERVAL_MS = 1_000L
    }
}
