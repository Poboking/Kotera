package com.kotera.port.core.host

/**
 * 解码门禁（MEMBUDGET-1 / W3）：把「估峰值 → 申请 → 逐出 → 解码 → 转交」五步收进**一个入口**。
 *
 * ## 为什么必须单点
 *
 * 契约 §3.1：解码是内存峰值的唯一来源，四条路径（native 工作表 / Java 像素 / CSV 父图 / 降级位图）
 * 若各自判「能不能解」，就回到 W1 之前「六个上限互不知情」的老局面。本类只做协议编排，
 * **不碰具体解码器**（那是 platform 的 `BitmapFactory` / 桌面的 PNG 解码），也不碰在屏判定
 * （宿主用 [SpriteEvictScratch] 的护单表给候选）。纯 JVM，可在 core-vm 定向单测里完整反证。
 *
 * ## 五步与失败语义
 *
 * 1. [estimatePeak]：`4·w·h·K`，K 默认 [DEFAULT_COPY_FACTOR] = 2.0（契约 §3.1.1：一张 122 MiB
 *    工作表在解码期可能同时存在 Java IntArray 与 native Bitmap 两份，K=1.0 不是安全默认）。
 * 2. `request`：向 [MemoryBudget.Ledger] 申请 SCRATCH 票据；拿不到按压力档逐出后重申请，最多
 *    [MAX_SHED_ROUNDS] 轮。
 * 3. 逐出护栏：候选过 [SpriteEvictScratch] 护单表（在屏 gid / CBG / 宽限期已在册），Pin 的不逐。
 * 4. 解码：`try/finally` 保证票据必还；解码期间压力升档只记录不重入逐出（避免互锁）。
 * 5. 失败即失败：抛 [ImageLoadFailure]，**绝不返回同尺寸透明图**（§3.1 / §3.3）。
 *
 * ## 本波落点（诚实边界）
 *
 * 本类交付的是**可验证核心**：票据门禁 + 五步协议 + 原子转交 + 失败可见性。
 * 四条真实解码路径的接线在 platform（Android `BitmapFactory`）/ app 宿主，属跨模块且需真机读数，
 * 契约 §4 列为后续波次；未接线前本类不改任何运行期解码行为（W1 纪律：不出手）。
 */
object DecodeGate {

    /**
     * 解码期同时存活的像素副本系数。K=2.0 = Java IntArray + native Bitmap 各一份；
     * 契约 §3.1.1 要求 K 至少 2，禁止用 1.0 论证大图安全。
     */
    const val DEFAULT_COPY_FACTOR: Double = 2.0

    /** 逐出后重申请的最大轮数（契约 §3.1 第 2 步）。 */
    const val MAX_SHED_ROUNDS: Int = 2

    /** 每像素字节数（ARGB_8888）。 */
    private const val BYTES_PER_PIXEL: Long = 4L

    /**
     * 估峰值：`4·w·h·K`，向上取整到字节。
     *
     * 尺寸用 `Long` 承接（`w*h` 在 6964×6191 级 sheet 上会超 `Int`），[copies] 下限钳到 1.0 ——
     * 调用方故意传更小值属于绕过契约，这里直接按 1.0 算并在返回值上体现，不做静默抬升。
     */
    fun estimatePeak(width: Int, height: Int, copies: Double = DEFAULT_COPY_FACTOR): Long {
        if (width <= 0 || height <= 0) return 0L
        val k = if (copies < 1.0) 1.0 else copies
        val pixels = width.toLong() * height.toLong()
        val exact = pixels.toDouble() * BYTES_PER_PIXEL.toDouble() * k
        val floored = exact.toLong()
        return if (floored.toDouble() < exact) floored + 1L else floored
    }

    /**
     * 一次解码申请的结果：拿到票据才能进解码；拿不到带诊断抛 [ImageLoadFailure]。
     *
     * @param resource 资源标识（文件名 / gid），只用于诊断，不参与判据
     * @param peak 本次估峰值
     * @param cap 当前 SCRATCH 额度（宿主按堆况传入，`<= 0` = 无额度）
     * @param ledger 账本，与归还/转交共用同一实例
     * @param shed 逐出回调：入参是本轮想要的字节数，返回**实际释放**字节数；
     *   宿主在此内用 [SpriteEvictScratch] 护单表跳过在屏资源。返回 `<= 0` 表示逐不出更多。
     *   返回的正字节会经 [MemoryBudget.Ledger.creditShed] 回写账本，重申请才按新余量放行。
     */
    fun acquire(
        ledger: MemoryBudget.Ledger,
        resource: String,
        peak: Long,
        cap: Long,
        shed: (wanted: Long) -> Long,
    ): MemoryBudget.Grant {
        val grant = ledger.request(peak, cap)
        if (grant != null) return grant

        // 用 while 而非 for/repeat：循环在「逐不出更多」时要提前收手，而 repeat 的 lambda 里
        // 不能用 break；用 for 又要多一个从不被读的计数器（detekt 会判未使用变量）。
        var released = 0L
        var rounds = 0
        while (rounds < MAX_SHED_ROUNDS) {
            val freed = shed(peak - released)
            if (freed <= 0L) break
            released += freed
            // 逐出实际释放的正字节回写账本（先抵扣 inFlight、余量抬升有效 cap）：
            // 不回写的话重申请还拿旧 inFlight/cap 判，逐完照拒 = 保守误拒（MEMBUDGET W5 接线点）。
            ledger.creditShed(freed)
            val retry = ledger.request(peak, cap)
            if (retry != null) return retry
            rounds++
        }
        throw ImageLoadFailure(
            reason = "SCRATCH_QUOTA",
            resource = resource,
            peak = peak,
            available = cap,
            shedBytes = released,
        )
    }

    /**
     * 结清一笔票据：解码成功走 [transfer]（同锁内出账 + 入 EVICTABLE），失败走 [release]。
     *
     * 两个出口都幂等，调用方可以把本函数放进 `finally` 而不必担心与成功路径双还。
     * [finalBytes] 是最终驻留字节（可与 [grant] 的额度不同，中间副本已归还）。
     */
    fun settle(
        ledger: MemoryBudget.Ledger,
        grant: MemoryBudget.Grant,
        success: Boolean,
        finalBytes: Long = 0L,
    ) {
        if (success) ledger.transfer(grant, finalBytes) else ledger.release(grant)
    }
}

/**
 * 解码失败（MEMBUDGET-1 / W3）：带足诊断字段的**可抛出**失败，取代静默透明图。
 *
 * 契约 §3.1 第 5 步 / §3.3：移植侧新增的失败兜底一律抛本异常，由上层决定重试 / 降级 / 上屏角标；
 * 原版语义的 `BASELINE_BLANK` 透明图**不**抛（那是合法结果），与此类无关。
 *
 * 字段只描述事实，不拼文案 —— 文案与轻量角标是 W4（错误可见性）的职责。
 */
class ImageLoadFailure(
    val reason: String,
    val resource: String,
    val peak: Long,
    val available: Long,
    val shedBytes: Long = 0L,
) : RuntimeException(
    "image load failed: reason=$reason resource=$resource " +
        "peak=$peak available=$available shed=$shedBytes",
)
