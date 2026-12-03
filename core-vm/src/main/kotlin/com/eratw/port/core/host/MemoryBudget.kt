package com.eratw.port.core.host

/**
 * 统一内存账本（MEMBUDGET-1 / W1）：把「谁有多少额度」和「现在实际多少」收进**同一份口径**。
 *
 * ## 为什么要有它（现状）
 *
 * 在此之前有六个互不知情的上限：Java 像素驻留（`GraphicsPool.defaultPixelBudgetBytes`，
 * `max/4`）、代码缓存（`RUNTIME_NODE_ENTRY_BUDGET` / `RUNTIME_STMT_ENTRY_BUDGET` 折条数）、
 * native 工作表（`SpriteBitmapSource.SHEET_CACHE_BUDGET_BYTES*` 常数档）、降级位图、位图/帧缓存、
 * 以及保留线（[HeapReserve]）。各自都按自己的读数判停，**没有任何一处看得见另外五处**，
 * 也没有任何一处看得见整个进程。
 *
 * ## 本类在 W1 只做三件事
 *
 * 1. **分类**：四类额度——常驻（[BudgetClass.RESIDENT]）、可回收缓存（[BudgetClass.EVICTABLE]）、
 *    临时解码（[BudgetClass.SCRATCH]）、安全余量（[BudgetClass.RESERVE]）——各自一个数，不合并成
 *    一个总数（合并就会掩盖「谁挤谁」）。
 * 2. **统一压力指标**：[indexOf] 把 Java 堆填充率与**进程级 PSS 填充率**归一成 0..1 的同一根尺子，
 *    再由 [pressureOf] 分三档。**PSS 只作压力监测与安全门禁**，绝不参与「还能分配多少」的算术 ——
 *    它能说明「进程离被 lmkd 盯上还有多远」，不能说明「还能再要 37 MiB」（见 [spendableBytes] 的注）。
 * 3. **临时额度的记账**：[Ledger] 记 SCRATCH 在飞字节与峰值，供 W3 的申请门禁与 W5 的峰值预测用。
 *
 * ## W1 的纪律（主人裁定，2026-12-01）
 *
 * 本类**不出手**：不改任何上限、不改淘汰顺序、不改解码策略、不改失败行为。所有 `limits` 只是
 * 各 owner 现有上限的**镜像**（[limitsOf] 的入参由调用方从 owner 自己的 API 取，单源不复制常数），
 * 所有 `pressure` 目前只有读的人、没有执行的人。
 *
 * ## 线程与分配
 *
 * 纯函数部分无状态（[indexOf] / [pressureOf] / [limitsOf] / [describe] 都是入参出参）；
 * 有状态的只有 [Ledger]，它自带一把锁、只存 `Long` 计数，稳态零分配（`describe` 才拼串）。
 */
object MemoryBudget {

    /** 四类额度。金额一律**字节**；`0` = 该类未设上限（只记实际占用）。 */
    enum class BudgetClass {
        /** 常驻：装载基线、变量池、语句树常驻面。不可回收，只观测。 */
        RESIDENT,

        /** 可回收缓存：像素池、代码缓存、native 三张表、降级位图。逐出后可重建。 */
        EVICTABLE,

        /** 临时解码：`IntArray` / `Bitmap` 副本、CSV 行缓冲、降级 PNG 编码缓冲。用完即还。 */
        SCRATCH,

        /** 安全余量：ART 的 1% 死线之上、UI 帧临时分配。**谁都不许花**。 */
        RESERVE,
    }

    /**
     * 资源保护状态（**正交于** [BudgetClass]，不是第五类预算）。
     *
     * 主人口径（2026-12-01）：Pin 是资源**生命周期状态**，不是内存所有权类别。一张立绘原本属
     * [BudgetClass.EVICTABLE]，正在屏上时它仍然「可重建」——只是暂时不许淘汰。把它塞进
     * [BudgetClass.RESIDENT] 会造成两个后果：①同一张图在 Pin 与未 Pin 之间的账目要迁移，
     * 迁移点一多必漏；②PSS / 驻留统计里它会被当常驻重复计。
     *
     * 因此：**类别只回答「能不能回收」，本枚举只回答「此刻允不允许淘汰」**，两者分开记。
     */
    enum class Protection {
        /** 未受保护：可被预算驱动逐出。 */
        UNPINNED,

        /** 受保护：在屏 / 正在使用，逐出会破坏当前显示语义。 */
        PINNED,
    }


    /** 压力三档（观测口径；W1 只是打标，不触发任何动作）。 */
    enum class Pressure { NORMAL, TIGHT, CRITICAL }

    /** `TIGHT` 下界：填充率到 88% 记为「开始紧」。取值理由见 [pressureOf]。 */
    const val TIGHT_INDEX: Double = 0.88

    /** `CRITICAL` 下界：填充率到 94% 记为「随时可能失败」。 */
    const val CRITICAL_INDEX: Double = 0.94

    /**
     * 临时解码额度的初值份额：`heap/4`（512 MiB 挡 = 128 MiB）。
     *
     * 只作 W1 的记账分母，**不是**门禁值：一张 6964×6191 的 sheet 解码峰值本身就 ≈164 MiB，
     * 一份「按份额卡死」的额度会把它永久判死。真正能不能给，要到 W3 用
     * `min(额度, 当前可花)` 两段判式决定，并被 [Pressure] 驱动逐出。
     */
    const val SCRATCH_SHARE_DIVISOR: Long = 4L

    /** 字节 → MiB 的除数（诊断文案用，只除不乘，不引入舍入偏差）。 */
    private const val BYTES_PER_MIB: Long = 1024L * 1024L

    /** 百分比换算的放大倍数（先乘后除，整数除法保住整数个百分点）。 */
    private const val PERCENT_SCALE: Long = 100L

    /**
     * 一份额度镜像。`resident` 通常给 0——常驻面没有「上限」这种东西，只有观测值。
     *
     * @param pixels Java 像素池上限（`GraphicsPool.defaultPixelBudgetBytes` 同源）
     * @param code 代码缓存上限（节点 + 语句 + 钉住三笔的折字节）
     * @param nativeCaches 我们自己的 native 缓存上限（三张工作表 + 降级 + 位图/帧）
     * @param scratch 临时解码额度
     * @param reserve 安全余量（[HeapReserve.reserveBytes]）
     */
    data class Limits(
        val pixels: Long,
        val code: Long,
        val nativeCaches: Long,
        val scratch: Long,
        val reserve: Long,
    ) {
        /** 可回收缓存合计（像素 + 代码 + native）。**这是额度，不是占用**，见 [Reading]。 */
        val evictableTotal: Long get() = pixels + code + nativeCaches

        /** 四类合计（常驻按 0 计，因为它没有上限）。 */
        val totalCap: Long get() = evictableTotal + scratch + reserve
    }

    /**
     * 一次读数。每个字段的**判性**写死在这里，禁止混用：
     *
     * - [heapUsed] / [heapMax]：`Runtime` 的 `total - free` 与 `max`，是 Java 堆的**真实占用/上限**；
     * - [pssBytes]：`Debug.MemoryInfo.totalPss`，是**进程级真实占用**（含 native、代码、共享页摊销），
     *   只能作压力分子；分项见 [dalvikPssBytes] / [nativePssBytes] / [otherPssBytes]；
     * - [processCeilingBytes]：进程级安全边界（**真机校准后的应用级软预算**，由宿主给），只作分母；
     * - [pssCalibrated]：这个分母是否已经被真机标定过。未标定时 PSS 分支**不参与压力判定** ——
     *   拿一个拍出来的分母算填充率只会制造「看起来在观测」的假读数（主人口径 2026-12-01）；
     * - [nativeCacheBytes]：我们自己管的 native 缓存**实际驻留**（`SpriteBitmapSource.cacheBytes()` 一族）。
     *
     * 未知一律给 `-1`（不是 0——0 是「确实为零」）。
     */
    data class Reading(
        val heapUsed: Long = -1L,
        val heapMax: Long = -1L,
        val pssBytes: Long = -1L,
        val processCeilingBytes: Long = -1L,
        val nativeCacheBytes: Long = -1L,
        val pssCalibrated: Boolean = false,
        val dalvikPssBytes: Long = -1L,
        val nativePssBytes: Long = -1L,
        val otherPssBytes: Long = -1L,
    ) {
        /**
         * PSS 分支这一刻是否有效：**已校准 + 两个数都在**。
         *
         * 未校准的 PSS 仍然照采（[pssBytes] 等字段保留原值），只是不算填充率。
         */
        val pssUsable: Boolean
            get() = pssCalibrated && pssBytes >= 0L && processCeilingBytes > 0L
    }


    /**
     * 显式覆盖两项派生额度（W2 联动后才需要）。缺省 `null` = 按份额从 `heapMax` 派生。
     *
     * @param scratch 临时解码额度，缺省 `heapMax / SCRATCH_SHARE_DIVISOR`
     * @param reserve 安全余量，缺省 [HeapReserve.reserveBytes]
     */
    data class Overrides(val scratch: Long? = null, val reserve: Long? = null)

    /**
     * Java 像素池额度的分母（`heapMax ÷ 4`）。**唯一一份**：`GraphicsPool` 的预算档从这里取，
     * 不再自己写一遍算式（W2 等价替换）。
     *
     * 为什么不随 [MemoryTier] 放开档抬分母：这一档量的是 `IntArray` 像素（Dalvik 堆），
     * 放开档「位图改道 native」的前提对它不成立 —— 逐条理由见
     * `GraphicsPool.defaultPixelBudgetBytes` 的 KDoc（2026-11-04 端点报告 004311 的形状）。
     */
    const val PIXEL_CAP_DIVISOR: Long = 4L

    /** 工作表缓存的保守档（Byte）：192 MiB。取值理由见 `SpriteBitmapSource.SHEET_CACHE_BUDGET_BYTES`。 */
    const val NATIVE_CACHE_CONSERVATIVE_BYTES: Long = 192L * 1024L * 1024L

    /** 工作表缓存的放开档（Byte）：384 MiB。**基线**，不是可压缩额度的承诺（主人 2026-12-01）。 */
    const val NATIVE_CACHE_GENEROUS_BYTES: Long = 384L * 1024L * 1024L

    /**
     * 四类额度的**单一供给**（W2）：所有 owner 从这里取数，不各写一份算式。
     *
     * 只给「初值逐值等价」用 —— 本波的产出必须是「换成统一供给以后，每个数都与改造前逐字相同」。
     * 任何一项数值变化都不属于 W2（那是 W3 的联动，且要先有真机读数）。
     *
     * @param codeCacheBytes 代码缓存额度（账本口径，字节）：条目硬顶由 loader 持有，
     *   这里只收由它折算出来的字节额；`0` = 未接（不编数）
     */
    data class Caps(
        val pixelsBytes: Long,
        val codeCacheBytes: Long,
        val nativeCacheBytes: Long,
        val scratchBytes: Long,
        val reserveBytes: Long,
    ) {
        /** 换成 [Limits]（账本读法）。 */
        fun toLimits(): Limits = Limits(
            pixels = pixelsBytes,
            code = codeCacheBytes,
            nativeCaches = nativeCacheBytes,
            scratch = scratchBytes,
            reserve = reserveBytes,
        )
    }

    /**
     * 从堆上限派生四类额度（**W2 唯一供给点**）。
     *
     * 与改造前逐值等价的三条：
     * - 像素 = `heapMax ÷ 4`（[PIXEL_CAP_DIVISOR]，不随放开档变）；
     * - native = 放开档 384 MiB / 其余 192 MiB（判式仍是 [MemoryTier.isGenerous]，不在本类重写）；
     * - 临时 = `heapMax ÷ 4`、余量 = [HeapReserve.reserveBytes]。
     *
     * 堆上限不可知（`<= 0` 或 `Long.MAX_VALUE`）时像素返回 `Long.MAX_VALUE` = 「预算档不生效」
     * （与 `GraphicsPool.defaultPixelBudgetBytes` 的回落逐字一致：绝不拿拍出来的绝对值截桌面装置），
     * 其余三项按「未设」返回 0。
     */
    fun capsFor(heapMax: Long, codeCacheBytes: Long = 0L): Caps {
        val unknown = heapMax <= 0L || heapMax == Long.MAX_VALUE
        return Caps(
            pixelsBytes = if (unknown) Long.MAX_VALUE else heapMax / PIXEL_CAP_DIVISOR,
            codeCacheBytes = codeCacheBytes.coerceAtLeast(0L),
            nativeCacheBytes = if (MemoryTier.isGenerous(heapMax)) {
                NATIVE_CACHE_GENEROUS_BYTES
            } else {
                NATIVE_CACHE_CONSERVATIVE_BYTES
            },
            scratchBytes = if (unknown) 0L else heapMax / SCRATCH_SHARE_DIVISOR,
            reserveBytes = if (unknown) 0L else HeapReserve.reserveBytes(heapMax),
        )
    }

    /** 各 owner 的现有上限取出来拼成镜像；`heapMax <= 0` 时派生的两项按「未设」返回 0。 */
    fun limitsOf(
        heapMax: Long,
        pixels: Long,
        code: Long,
        nativeCaches: Long,
        overrides: Overrides = Overrides(),
    ): Limits = Limits(
        pixels = pixels,
        code = code,
        nativeCaches = nativeCaches,
        scratch = overrides.scratch
            ?: if (heapMax > 0L) heapMax / SCRATCH_SHARE_DIVISOR else 0L,
        reserve = overrides.reserve
            ?: if (heapMax > 0L) HeapReserve.reserveBytes(heapMax) else 0L,
    )


    /**
     * 统一压力指标（0..1 + 越界可 >1）：`max(Java 堆填充率, PSS 填充率)`。
     *
     * 为什么取 max 而不是加权或相减：两者是**两种不同的边界**——Java 堆填充率说「ART 快没地方
     * 分配了」，PSS 填充率说「lmkd 快盯上这个进程了」。任一条越线都该记成同一个「紧」，
     * 取 max 是唯一不引入伪精度（也没有可标定的权重）的归一法。
     *
     * 为什么不相减成「剩余可分配」：PSS 包含共享页、代码段、驱动/图形驱动的匿名页，它既不是
     * 我们独占的、也不是连续可用的；拿它当池子会得出「还剩 37 MiB 可要」这种不可兑现的数。
     *
     * 读数缺失（`-1` 或分母 `<= 0`）或 **PSS 尚未校准**的那一项**不参与**取 max；两项都不参与 ⇒
     * 返回 0（未知按不紧处理，与既有「读不到不写假读数」一致）。
     *
     * 口径提醒（主人 2026-12-01）：**不要**把「Java 余量 / PSS 余量 / native 余量」直接相比 ——
     * 三者是不同的内存边界，这里只把「填充率」这一种可解释的尺子归一；PSS 是进程门禁，不是
     * 可分配的剩余池（见 [spendableBytes]）。native 分项已含在 PSS 里，**不得再加一遍**。
     */
    fun indexOf(reading: Reading): Double {
        val heap = if (reading.heapUsed >= 0L && reading.heapMax > 0L) {
            reading.heapUsed.toDouble() / reading.heapMax.toDouble()
        } else {
            -1.0
        }
        val pss = if (reading.pssUsable) {
            reading.pssBytes.toDouble() / reading.processCeilingBytes.toDouble()
        } else {
            -1.0
        }
        return when {
            heap < 0.0 && pss < 0.0 -> 0.0
            pss < 0.0 -> heap
            heap < 0.0 -> pss
            else -> if (heap > pss) heap else pss
        }
    }

    /** 指标 → 三档。边界取闭区间下沿：[TIGHT_INDEX] 起记 TIGHT，[CRITICAL_INDEX] 起记 CRITICAL。 */
    fun pressureOf(index: Double): Pressure = when {
        index >= CRITICAL_INDEX -> Pressure.CRITICAL
        index >= TIGHT_INDEX -> Pressure.TIGHT
        else -> Pressure.NORMAL
    }

    /**
     * 这一笔「还能不能给」的可花额度（**只由 Java 堆决定**）。
     *
     * PSS 不进来：它管的是「进程还能不能活着」（[pressureOf]），不是「还能分配多少」。
     * 把两者混成一个减法，就会在 native 高、Java 空的时候误判 Java 也没钱（或反之）。
     */
    fun spendableBytes(heapUsed: Long, heapMax: Long): Long {
        val headroom = heapMax - heapUsed
        return if (heapMax <= 0L || headroom <= 0L) 0L else HeapReserve.spendableBytes(headroom, heapMax)
    }

    /**
     * 一行诊断文案（census / 轨迹用）。`-1` 的字段写 `?`，不写 0，避免把「没读到」读成「零占用」。
     *
     * 形状（示例）：`heap 480/512 (94%) · pss 690/768 (90%) · crit · cap px128 code67 nat384 scr128 rsv32`
     */
    fun describe(limits: Limits, reading: Reading, nativeLabel: String = "-"): String {
        val index = indexOf(reading)
        val heapText = if (reading.heapUsed >= 0L && reading.heapMax > 0L) {
            "${mib(reading.heapUsed)}/${mib(reading.heapMax)} (${percent(reading.heapUsed, reading.heapMax)}%)"
        } else {
            "?/?"
        }
        val pssText = if (reading.pssBytes >= 0L) {
            val parts = buildString {
                append(mib(reading.pssBytes))
                if (reading.processCeilingBytes > 0L) append("/${mib(reading.processCeilingBytes)}")
                if (reading.pssCalibrated) {
                    append(" (${percent(reading.pssBytes, reading.processCeilingBytes)}%)")
                } else {
                    append(" (uncal)")
                }
                if (reading.dalvikPssBytes >= 0L || reading.nativePssBytes >= 0L) {
                    append(" dv=${mib(reading.dalvikPssBytes)}")
                    append(" nat=${mib(reading.nativePssBytes)}")
                    append(" oth=${mib(reading.otherPssBytes)}")
                }
            }
            parts
        } else {
            "?/?"
        }
        val band = when (pressureOf(index)) {
            Pressure.NORMAL -> "ok"
            Pressure.TIGHT -> "tight"
            Pressure.CRITICAL -> "crit"
        }
        return "heap $heapText · pss $pssText · $band · cap px${mib(limits.pixels)} " +
            "code${mib(limits.code)} nat${mib(limits.nativeCaches)} scr${mib(limits.scratch)} " +
            "rsv${mib(limits.reserve)} · nat-live $nativeLabel"
    }

    private fun mib(bytes: Long): String = if (bytes < 0L) "?" else (bytes / BYTES_PER_MIB).toString()

    private fun percent(part: Long, whole: Long): String =
        if (whole <= 0L) "?" else ((part * PERCENT_SCALE) / whole).toString()

    /**
     * 临时解码额度的记账面（W1 只有记账，没有门禁）。
     *
     * 单锁内的 `Long` 计数：`inFlight` 是当前在飞的临时字节，`peak` 是历史最高水位。
     * W3 的申请门禁会拿 `inFlight + request <= scratchCap` 判；W5 的峰值预测吃 [peak]。
     *
     * 线程口径：解码 worker 与 VM 线程都会进，所以必须同锁；锁内不回调、不分配。
     */
    class Ledger {

        private val lock = Any()
        private var inFlight = 0L
        private var peak = 0L
        private var enters = 0L
        private var denials = 0L

        /** 登记一笔临时占用（进入解码）。 */
        fun enter(bytes: Long) {
            if (bytes <= 0L) return
            synchronized(lock) {
                inFlight += bytes
                enters++
                if (inFlight > peak) peak = inFlight
            }
        }

        /** 归还一笔（离开解码，必须与 [enter] 成对；多还会被钳到 0，不抛）。 */
        fun exit(bytes: Long) {
            if (bytes <= 0L) return
            synchronized(lock) {
                inFlight -= bytes
                if (inFlight < 0L) inFlight = 0L
            }
        }

        /** 记一次「申请被拒」（W3 才有真的拒；W1 只留位，恒 0）。 */
        fun noteDenial() {
            synchronized(lock) { denials++ }
        }

        fun inFlightBytes(): Long = synchronized(lock) { inFlight }

        fun peakBytes(): Long = synchronized(lock) { peak }

        fun enterCount(): Long = synchronized(lock) { enters }

        fun denialCount(): Long = synchronized(lock) { denials }

        /** 记账行：`scr in=12 peak=64 enters=7 denials=0`（MiB）。 */
        fun describe(): String = synchronized(lock) {
            val inMib = inFlight / BYTES_PER_MIB
            val peakMib = peak / BYTES_PER_MIB
            "scr in=$inMib peak=$peakMib enters=$enters denials=$denials"
        }
    }
}
