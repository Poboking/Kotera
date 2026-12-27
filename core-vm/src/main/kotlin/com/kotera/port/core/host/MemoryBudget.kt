package com.kotera.port.core.host

import kotlin.concurrent.Volatile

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
     * @param nativePixels `OffHeapPixels` 像素住所上限（`GraphicsPool.defaultNativePixelBudgetBytes`
     *   同源）；`0` = 未接（此时诊断行写 `natpx0`，不装成「已设上限」）
     * @param scratch 临时解码额度
     * @param reserve 安全余量（[HeapReserve.reserveBytes]）
     */
    data class Limits(
        val pixels: Long,
        val code: Long,
        val nativeCaches: Long,
        val scratch: Long,
        val reserve: Long,
        val nativePixels: Long = 0L,
    ) {
        /**
         * 可回收缓存合计（像素 + 代码 + native 缓存 + native 像素住所）。**这是额度，不是占用**，
         * 见 [Reading]。
         *
         * native 像素住所算进来，是因为它和另外三项一样「逐出后可重建」——
         * 像素搬回 Java 堆（一次 memcpy）或直接 dispose 都能回收它，代价只差在「要不要重算」
         * （见 `GraphicsBuffer.nativePixelBytes` 的 KDoc）。漏记它会让 census 少报一整档
         * native 额度，正是「账本看不见 GPU 之外那半边」的老毛病。
         */
        val evictableTotal: Long get() = pixels + code + nativeCaches + nativePixels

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
     * native **像素住所**额度的封顶（Byte）：384 MiB，与 [NATIVE_CACHE_GENEROUS_BYTES] 同一档。
     *
     * 两者同值不是巧合，是一条**进程级**约束：native 侧已经不是「越多越好」的世界 ——
     * `libc` 的 `malloc` 失败（`ByteBuffer.allocateDirect` 抛的 `OutOfMemoryError`）在
     * Android 上直接杀进程，比 Java 堆 OOM 更难救（Java OOM 还有自救链，见 `MemoryGovernor`）。
     * 所以像素住所只许占到「放开档位图缓存」这一档的体量，两档相加就是我们对进程 native
     * 预算的自认上限；真正的进程门禁（PSS 填充率）在 [Reading.pssUsable] 那一套里，
     * 本常数不替它拍板（[spendableBytes] 的 KDoc 说明为什么 PSS 不能当可分配池）。
     */
    const val NATIVE_PIXEL_CAP_CEILING: Long = NATIVE_CACHE_GENEROUS_BYTES

    /**
     * native **像素住所**额度的分母（`heapMax ÷ 2`）：`OffHeapPixels` 把画过的合成图整幅搬进
     * direct buffer 之后，那一批像素的常驻地。
     *
     * 为什么是 ÷2 而不是与 Java 像素档同一条 ÷4：两者量的不是同一件事。Java 像素档
     * （[PIXEL_CAP_DIVISOR]）是「**常驻**多少像素」的上限，需要给装载基线、瞬时拷贝留 3/4；
     * native 像素档是「Java 已付不出那份像素之后，把**同一批**像素挪到另一侧」的上限 ——
     * 它必须装得下「Java 侧刚被迫让出来的那一批」，否则保不住的那几张就要回到
     * dispose + 摘名（映姫 514 张 270×270 = 149 MiB、Sprite 名只有一个创建闸，
     * 摘一个名字整批重算；见 `OffHeapPixels` 的 KDoc）。÷2 在 512 MiB 挡给 256 MiB，
     * 装得下那批 149 MiB 还留一半；在 1 GiB 挡给 384 MiB（见 [NATIVE_PIXEL_CAP_CEILING] 的封顶）。
     *
     * 不随 [MemoryTier] 放开档变：放开档抬的是**位图缓存**（[NATIVE_CACHE_GENEROUS_BYTES]），
     * 那不是像素住所。
     */
    const val NATIVE_PIXEL_CAP_DIVISOR: Long = 2L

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
        /** `OffHeapPixels` 像素住所额度；`Long.MAX_VALUE` = 堆上限不可知（档不生效）。 */
        val nativePixelsBytes: Long = 0L,
    ) {
        /** 换成 [Limits]（账本读法）。 */
        fun toLimits(): Limits = Limits(
            pixels = pixelsBytes,
            code = codeCacheBytes,
            nativeCaches = nativeCacheBytes,
            scratch = scratchBytes,
            reserve = reserveBytes,
            nativePixels = nativePixelsBytes,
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
     * 第四条（native 像素住所，2026-12-08 起）= `min(heapMax ÷ 2, NATIVE_PIXEL_CAP_CEILING)`，
     * 取法与理由见 [NATIVE_PIXEL_CAP_DIVISOR] / [NATIVE_PIXEL_CAP_CEILING] 的 KDoc。
     *
     * 堆上限不可知（`<= 0` 或 `Long.MAX_VALUE`）时像素返回 `Long.MAX_VALUE` = 「预算档不生效」
     * （与 `GraphicsPool.defaultPixelBudgetBytes` 的回落逐字一致：绝不拿拍出来的绝对值截桌面装置），
     * native 像素住所按同一条口径回落，其余三项按「未设」返回 0。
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
            nativePixelsBytes = if (unknown) {
                Long.MAX_VALUE
            } else {
                (heapMax / NATIVE_PIXEL_CAP_DIVISOR).coerceAtMost(NATIVE_PIXEL_CAP_CEILING)
            },
        )
    }

    /** 各 owner 的现有上限取出来拼成镜像；`heapMax <= 0` 时派生的两项按「未设」返回 0。 */
    fun limitsOf(
        heapMax: Long,
        pixels: Long,
        code: Long,
        nativeCaches: Long,
        overrides: Overrides = Overrides(),
        nativePixels: Long = 0L,
    ): Limits = Limits(
        pixels = pixels,
        code = code,
        nativeCaches = nativeCaches,
        scratch = overrides.scratch
            ?: if (heapMax > 0L) heapMax / SCRATCH_SHARE_DIVISOR else 0L,
        reserve = overrides.reserve
            ?: if (heapMax > 0L) HeapReserve.reserveBytes(heapMax) else 0L,
        nativePixels = nativePixels,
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

    // =========================================================================
    // 跨域总账（W3）：native 一侧的**一个总数** + 由进程 PSS 驱动的**一个水位**
    // =========================================================================

    /**
     * native 侧的自认上限（字节）= 我们自己的 native 缓存（[Caps.nativeCacheBytes]）+
     * native 像素住所（[Caps.nativePixelsBytes]）。
     *
     * 为什么需要「一个总数」而不是继续各报各的：两个数是**同一个稀缺资源的两份划分**。
     * Android 不暴露进程 native 上限，`ByteBuffer.allocateDirect` 交不出来时抛
     * `OutOfMemoryError` 直接杀进程（没有 Java OOM 那种自救链），所以对这个进程唯一有意义的
     * 约束是「两边加起来多少」，不是「各自多少」。这条总数是 [nativeScaleFor] 缩放的对象，
     * 也是报告里该被看见的那个数（`describe` 的 `nat` / `natpx` 两项相加）。
     *
     * 任一分量为「档不生效」（`Long.MAX_VALUE`）⇒ 总数也是 `Long.MAX_VALUE`（不装成有上限）。
     */
    fun nativeTotalBytes(caps: Caps): Long = when {
        caps.nativeCacheBytes == Long.MAX_VALUE || caps.nativePixelsBytes == Long.MAX_VALUE -> Long.MAX_VALUE
        caps.nativeCacheBytes < 0L || caps.nativePixelsBytes < 0L -> 0L
        else -> caps.nativeCacheBytes + caps.nativePixelsBytes
    }

    /**
     * 进程 PSS 填充率（0..1）；读不到或未标定返回 `-1`（**不参与**判档）。
     *
     * 与 [indexOf] 里 PSS 那一支逐字同口径（[Reading.pssUsable]），这里单独开一个口是因为
     * W3 的缩放**只许吃 PSS**，见 [nativeScaleFor] 的「为什么 Java 堆不进来」。
     */
    fun pssFillOf(reading: Reading): Double =
        if (reading.pssUsable) reading.pssBytes.toDouble() / reading.processCeilingBytes.toDouble() else -1.0

    /**
     * W3 水位 → native 侧额度的缩比（per-mille，[NATIVE_SCALE_FULL] = 不缩）。
     *
     * 分档（闭区间下沿）：`>= 0.94` → 250；`>= 0.88` → 400；`>= 0.80` → 600；其余 → 1000。
     * 两条下界不是新拍的尺子：0.80 是像素档的主动回收线（`RunWatch.RELEASE_AT_PERCENT`），
     * 0.88 与 0.94 就是本类的 [TIGHT_INDEX] / [CRITICAL_INDEX]。
     *
     * ## 为什么 Java 堆填充率不进来（这条是整笔 W3 的关键判据）
     *
     * 两种资源的「紧」要求的**动作方向相反**：
     * - **Java 堆紧** ⇒ 该把像素**搬去** native（这正是 0.2.488 那次真机闪退的解法，
     *   映姫 514 张预合成图、11.8 s 重算）。此时缩 native 额度等于把唯一的降级出口堵死，
     *   下一张图只能 dispose + 摘名 ⇒ 整批重算 ⇒ 堆更快贴顶。方向反了就会制造新的崩溃。
     * - **进程 PSS 紧** ⇒ lmkd 已经在盘算这个进程，**两侧都得让**（native 缓存逐出、
     *   像素住所拒单），因为这次是「整块的量」超了，不是「放在哪一侧」的问题。
     *
     * 所以缩放只由 [pssFillOf] 驱动；PSS 不可用（未标定 / 读不到）时恒 [NATIVE_SCALE_FULL]
     * = 本机制不生效，行为与 W3 之前逐字相同 —— 不拿拍出来的分母制造「看起来在治理」的假动作。
     */
    fun nativeScaleFor(pssFill: Double): Int = when {
        pssFill < 0.0 -> NATIVE_SCALE_FULL
        pssFill >= CRITICAL_INDEX -> NATIVE_SCALE_CRITICAL
        pssFill >= TIGHT_INDEX -> NATIVE_SCALE_TIGHT
        pssFill >= NATIVE_SCALE_LOOSER_FLOOR -> NATIVE_SCALE_LEAN
        else -> NATIVE_SCALE_FULL
    }

    /** 缩比满分：per-mille 的 1000（= 按静态上限原样给）。 */
    const val NATIVE_SCALE_FULL: Int = 1000

    /** 缩比最低档下沿（0.80）：与像素档主动回收线同一读数（`RunWatch.RELEASE_AT_PERCENT`）。 */
    const val NATIVE_SCALE_LOOSER_FLOOR: Double = 0.80

    /** 缩比档 `pssFill >= 0.80`：给静态上限的 60%（省四成，仍容得下映姫那种整批工作表）。 */
    const val NATIVE_SCALE_LEAN: Int = 600

    /** 缩比档：PSS 填充率到 [TIGHT_INDEX]（0.88）时给 40%。 */
    const val NATIVE_SCALE_TIGHT: Int = 400

    /** 缩比档：PSS 填充率到 [CRITICAL_INDEX]（0.94）时给 25%，此时像素住所已基本停止接纳新搬运。 */
    const val NATIVE_SCALE_CRITICAL: Int = 250

    /**
     * 一行诊断文案（census / 轨迹用）。`-1` 的字段写 `?`，不写 0，避免把「没读到」读成「零占用」。
     *
     * 形状（示例）：`heap 480/512 (94%) · pss 690/768 (90%) · crit · cap px128 code67 nat384
     * natpx256 scr128 rsv32`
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
            "code${mib(limits.code)} nat${mib(limits.nativeCaches)} natpx${mib(limits.nativePixels)} " +
            "scr${mib(limits.scratch)} rsv${mib(limits.reserve)} · nat-live $nativeLabel"
    }

    private fun mib(bytes: Long): String = if (bytes < 0L) "?" else (bytes / BYTES_PER_MIB).toString()

    private fun percent(part: Long, whole: Long): String =
        if (whole <= 0L) "?" else ((part * PERCENT_SCALE) / whole).toString()

    /**
     * 一笔临时额度票据（W3）。[bytes] 是本笔独占的 SCRATCH 字节，[serial] 只用于诊断去重。
     *
     * 票据由 [Ledger.request] 发放、由 [Ledger.release] 或 [Ledger.transfer] 结清；两者都**幂等**
     * （[settled] 一经置位就不再动账），这样 `try/finally` 与成功转交两条路同时走也不会双还。
     *
     * 线程口径：本对象在发放它的那把 [Ledger] 锁内改 [settled]，调用方只读取，不自己改状态。
     */
    class Grant internal constructor(
        val bytes: Long,
        val serial: Long,
    ) {
        internal var settled: Boolean = false
    }

    /**
     * 临时解码额度账本（W1 只记账；W3 起兼作**跨线程门禁 + 原子转交**）。
     *
     * 单锁内的 `Long` 计数：`inFlight` 是当前在飞的临时字节，`peak` 是历史最高水位。
     * [request] 拿 `inFlight + bytes <= cap` 做“还能不能给”的唯一判定 —— 解码 worker 与
     * VM 线程共用同一把锁，这是防超卖的唯一入口（契约 §2.2）。[transfer] 在**同一临界区**
     * 完成“票据出账 + 最终资源入 EVICTABLE 账”，堵住契约 §3.1.1 的无账窗口。
     *
     * W1 的 [enter] / [exit] / [noteDenial] 全部保留：前者是老调用面的免票记账（不改变语义），
     * 后两者现在记的是真实拒单而非占位。
     *
     * 锁内不回调、不分配（稳态零分配口径与 [SpriteEvictScratch] 同族）。
     */
    class Ledger {

        private val lock = Any()
        private var inFlight = 0L
        private var peak = 0L
        private var enters = 0L
        private var denials = 0L
        private var serial = 0L
        private var evictableBytes = 0L
        private var transferred = 0L
        private var shedCredit = 0L
        private var shedCredits = 0L

        /**
         * 门禁是否**已武装**（W3-b，接线前置安全条件）：默认 `false` = 只记账、永不拒。
         *
         * 为什么默认关：`GraphicsBuffer` / `GraphicsPool` / `SpriteBitmapSource` 都是 L3
         * `StateHash` 按字段名反射混入 `aux:gfx` 簇的对象（`GraphicsBuffer.kt:2093` 的硬纪律：
         * 给它们加字段就要重落一次链常量，那是组长的活）。所以「把 `Ledger` 注入到四条解码路径」
         * 在本波内**无法在不加字段的前提下完成** —— 而门禁一旦提前生效、宿主又还没配 `cap`，
         * 每次 `request` 都会因 `cap <= 0` 被拒 ⇒ 全部解码失败，游戏当场废掉。
         *
         * 于是把「武装」与「接线」拆开：接线方注入 `Ledger` 后必须显式 `enabled = true` 才生效；
         * 未武装时 [request] 仍记账（`inFlight` / `peak` / `enters` 照常更新，W5 观测要吃这些数），
         * 但**永不拒单**、`denials` 恒 0 —— 运行期行为与改造前逐字相同。
         *
         * 线程口径：宿主要在 bootstrap 完成后写一次（单写者），读侧在 [request] 的锁内。
         */
        @Volatile
        var enabled: Boolean = false

        /**
         * 申请一笔临时额度。拿得到返回票据，拿不到返回 null 并记一次拒单。
         *
         * 判式写成 `bytes <= cap - inFlight` 而非 `inFlight + bytes <= cap`，避免超大额度加法溢出；
         * [cap] 是当前可花 SCRATCH 额度（由宿主按堆况动态给），`<= 0` 表示此刻无额度。
         * 未武装（[enabled] = false）时跳过这条判式：只记账、不拒。
         *
         * [bytes] 为 0 时发一张免票成功的零额票据（不占额度、[release] / [transfer] 均为空操作），
         * 免得调用方为“不需要临时缓冲”的解码再分一条分支。
         */
        fun request(bytes: Long, cap: Long): Grant? {
            if (bytes < 0L) return null
            return synchronized(lock) {
                if (bytes == 0L) {
                    Grant(0L, ++serial)
                } else if (!enabled || admitsLocked(bytes, cap)) {
                    if (enabled) consumeShedCreditLocked(bytes, cap)
                    inFlight += bytes
                    enters++
                    serial++
                    if (inFlight > peak) peak = inFlight
                    Grant(bytes, serial)
                } else {
                    denials++
                    null
                }
            }
        }

        /**
         * 判式本体：`inFlight + bytes <= cap + shedCredit`（armed 时唯一放行口）。
         *
         * 去溢写法：先算有效上限（cap 与余量之和，饱和到 Long.MAX_VALUE），再判
         * `bytes <= headroom` 与 `inFlight <= headroom - bytes`；`cap <= 0` 且无余量 ⇒ 拒。
         */
        private fun admitsLocked(bytes: Long, cap: Long): Boolean {
            val baseCap = if (cap > 0L) cap else 0L
            val headroom = if (shedCredit > Long.MAX_VALUE - baseCap) Long.MAX_VALUE else baseCap + shedCredit
            return headroom > 0L && bytes <= headroom && inFlight <= headroom - bytes
        }

        /**
         * 放款成功时核销 shed 余量：只核销「超出无抵免余量的那一截」（短缺口），
         * 无抵免也装得下的放款不动余量。
         */
        private fun consumeShedCreditLocked(bytes: Long, cap: Long) {
            if (shedCredit <= 0L) return
            val baseCap = if (cap > 0L) cap else 0L
            val plainRoom = if (baseCap > inFlight) baseCap - inFlight else 0L
            val short = if (bytes > plainRoom) bytes - plainRoom else 0L
            if (short > 0L) {
                shedCredit = if (shedCredit > short) shedCredit - short else 0L
            }
        }

        /**
         * 把回收器（shed）**实际释放**的 [freedBytes] 回写到账本，让 armed 后的重申请
         * 按新余量放行（不再拿旧的 inFlight / cap 保守误拒）。
         *
         * 同一临界区里分两段记：
         * 1. 先下调 `inFlight`（最多减到 0）：已逐出的常驻字节与在飞额度共用同一份预算，
         *    释放出的那一截先抵在飞账；
         * 2. 超出在飞的部分进一次性容量余量 `shedCredit`，抬高下一次准入的有效上限
         *    （`cap + shedCredit`），由 [request] 放款时按短缺口核销，不会永久抬高配置上限。
         *
         * 只认正数：`<= 0` 忽略并返回 0（不抛、不改账）。返回值恒为入参 `freedBytes`
         * （饱和计数由内部字段承载），供调用方诊断留痕。
         */
        fun creditShed(freedBytes: Long): Long {
            if (freedBytes <= 0L) return 0L
            return synchronized(lock) {
                val offInFlight = if (freedBytes < inFlight) freedBytes else inFlight
                inFlight -= offInFlight
                val rest = freedBytes - offInFlight
                if (rest > 0L) {
                    shedCredit = if (shedCredit > Long.MAX_VALUE - rest) Long.MAX_VALUE else shedCredit + rest
                }
                shedCredits++
                freedBytes
            }
        }

        /** 归还一笔票据（幂等；重复归还或零额票据不改账）。 */
        fun release(grant: Grant) {
            if (grant.bytes <= 0L || grant.settled) return
            synchronized(lock) {
                if (grant.settled) return@synchronized
                grant.settled = true
                inFlight -= grant.bytes
                if (inFlight < 0L) inFlight = 0L
            }
        }

        /**
         * 原子转交：同一锁内“票据出账 + 最终资源入 EVICTABLE 账”（契约 §3.1.1）。
         *
         * [finalBytes] 是解码产物最终驻留的字节数，可与票据额度不同（中间副本会归还）；
         * 负数钳到 0。转交后票据即结清，再 [release] 不会重复出账。
         */
        fun transfer(grant: Grant, finalBytes: Long) {
            if (grant.settled) return
            synchronized(lock) {
                if (grant.settled) return@synchronized
                grant.settled = true
                if (grant.bytes > 0L) {
                    inFlight -= grant.bytes
                    if (inFlight < 0L) inFlight = 0L
                }
                if (finalBytes > 0L) evictableBytes += finalBytes
                transferred++
            }
        }

        /** 登记一笔临时占用（W1 免票记账口径，保留；W3 的门禁走 [request]）。 */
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

        /** 记一次「申请被拒」（W1 只留位恒 0；W3 由 [request] 真实拒单时自增）。 */
        fun noteDenial() {
            synchronized(lock) { denials++ }
        }

        fun inFlightBytes(): Long = synchronized(lock) { inFlight }

        fun peakBytes(): Long = synchronized(lock) { peak }

        fun enterCount(): Long = synchronized(lock) { enters }

        fun denialCount(): Long = synchronized(lock) { denials }

        /** 已转交入 EVICTABLE 账的驻留字节（本波只记账，不参与淘汰判据）。 */
        fun evictableBytes(): Long = synchronized(lock) { evictableBytes }

        /** 原子转交次数（W3 出口的“成功解码”计数）。 */
        fun transferredCount(): Long = synchronized(lock) { transferred }

        /** 尚未核销的 shed 回写余量（字节；见 [creditShed]）。 */
        fun shedCreditBytes(): Long = synchronized(lock) { shedCredit }

        /** shed 回写累计次数（诊断用；见 [creditShed]）。 */
        fun shedCreditCount(): Long = synchronized(lock) { shedCredits }

        /**
         * 定向单测复位：计数清零、[enabled] 归 false。生产不调用（进程级账本由
         * [MemoryGovernor] 持有，只有测试需要干净的起点）。
         */
        fun resetForTest() {
            synchronized(lock) {
                inFlight = 0L
                peak = 0L
                enters = 0L
                denials = 0L
                serial = 0L
                evictableBytes = 0L
                transferred = 0L
                shedCredit = 0L
                shedCredits = 0L
                enabled = false
            }
        }

        /** 记账行：`scr in=12 peak=64 enters=7 denials=0 evict=96 xfer=7`（MiB）。 */
        fun describe(): String = synchronized(lock) {
            val inMib = inFlight / BYTES_PER_MIB
            val peakMib = peak / BYTES_PER_MIB
            val evictMib = evictableBytes / BYTES_PER_MIB
            "scr in=$inMib peak=$peakMib enters=$enters denials=$denials evict=$evictMib xfer=$transferred"
        }
    }
}
