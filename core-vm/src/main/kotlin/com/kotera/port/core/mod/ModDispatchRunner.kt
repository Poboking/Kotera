package com.kotera.port.core.mod

import com.kotera.port.core.diag.DiagnosticDomain

/**
 * 派发深度越界（mod 处理器在自身调用链里重入同一条派发路径，层级超过上界）。
 *
 * 为什么要有这条闸：作者处理器里的 ERB 语句会再次触发 hook / 事件 / 决策 / 相位 / 作业派发，
 * 于是一条坏处理器可以递归到把 VM 线程的栈压穿（真机表现是崩溃且无上下文）。这里把「层数」
 * 变成显式上界，越界时抛本异常并带上域名与上界，调用点的既有失败隔离按普通异常处理。
 *
 * @param domain 越界的派发域（"hook" / "decision" / "phase" / "job"，与 [DispatchDepthGuard] 一致）
 * @param maxDepth 该域允许的最大同时层数
 */
class DispatchDepthExceededException(
    val domain: String,
    val maxDepth: Int,
) : IllegalStateException("mod 派发深度越界：domain=$domain maxDepth=$maxDepth（处理器在自身调用链里重入过深）")

/**
 * 派发深度守卫：数「当前同时有几层派发正在跑」，越界时交给调用点抛异常。
 *
 * 每个派发器持一个实例（不是进程级静态状态，ADR-003 单线程口径），[enter] 包住一次派发，
 * 退出（含抛异常）时一定归位，因此计数器不会因处理器抛错而漂移。
 *
 * 越界回调由调用点给（不同于本类直接抛）：调用点要在抛之前先记一条诊断，顺序必须是
 * 「先记录、后抛出」，所以把抛的决定留给调用点。
 *
 * @param maxDepth 允许的最大同时层数（默认 [DEFAULT_MAX_DEPTH]）
 * @param domainName 域名（只用于异常文案与诊断 reason，不参与判定）
 * @throws IllegalArgumentException `maxDepth <= 0`
 */
class DispatchDepthGuard(
    val maxDepth: Int = DEFAULT_MAX_DEPTH,
    private val domainName: String,
) {

    init {
        require(maxDepth > 0) { "派发深度上界必须为正（收到 $maxDepth）" }
    }

    /**
     * 当前同时在跑的派发层数（0 = 空闲）。
     *
     * `@PublishedApi`：公开的 [enter] 是 inline 函数，内联体要读写本字段，故不能是 private。
     */
    @PublishedApi
    internal var depth: Int = 0

    /**
     * 进一层派发跑 [block]，退出时归位；层数已达 [maxDepth] 时先调 [onExceeded]（该 lambda 必须抛）。
     *
     * @param onExceeded 越界处置（调用点在这里记诊断并抛出，通常直接抛
     *   [DispatchDepthExceededException]）
     * @param block 被守卫的派发体
     */
    inline fun <T> enter(onExceeded: () -> Nothing, block: () -> T): T {
        if (depth >= maxDepth) onExceeded()
        depth++
        try {
            return block()
        } finally {
            depth--
        }
    }

    /** 越界异常（按本实例的域名与上界构造），供调用点的越界回调直接用。 */
    fun exceeded(): DispatchDepthExceededException = DispatchDepthExceededException(domainName, maxDepth)

    companion object {
        /** 缺省上界：32 层（正常 mod 嵌套个位数，32 层只会是自家调用链的递归）。 */
        const val DEFAULT_MAX_DEPTH: Int = 32

        /** 深度越界诊断的原因码（各派发域共用一条，工具侧按它筛「递归失控」）。 */
        const val REASON_DEPTH_EXCEEDED: String = "DEPTH_EXCEEDED"
    }
}

/**
 * mod 处理器派发的**统一入口**：一次调用同时接上耗时预算与耗时账本，两者都为 null 时零开销。
 *
 * ## 为什么要收口
 *
 * 预算（[ModHandlerBudget]，答「这一次慢不慢」）与账本（[ModTimingLedger]，答「谁总共占了多少」）
 * 在 hook / 决策 / 相位 / 作业 / 事件五个派发点的嵌套层次必须一致：预算在外、账本在内，
 * 否则同一次调用在两条账上的口径会差出一次计时开销。这类「每个调用点都要记得摆对顺序」
 * 就是耦合泄漏，故统一收到本对象，调用点只给名字。
 *
 * ## 账本 scope 由域与操作名派生
 *
 * 预算按「域 + 操作名」记账，账本按 scope 累加；两者的前缀恒等于「域小写 + '.' + 操作名」
 * （`hook.targetKey.PHASE`、`decision.provider.ACTION`、`job.<jobId>` …）。scope 因此不由
 * 各调用点自己拼（拼歪了就是两条账对不上），统一在这里派生。
 */
object ModDispatchRunner {

    /** 两套账都没装 ⇒ null（调用点照旧零开销直调，且不为「空账」分配对象）。 */
    fun metrics(budget: ModHandlerBudget?, timing: ModTimingLedger?): DispatchMetrics? =
        if (budget == null && timing == null) null else DispatchMetrics(budget, timing)

    /**
     * 按需套上预算与账本跑 [block]。
     *
     * 两套账都为 null ⇒ 直接 `block()`，不取时钟、不拼键、不分配 lambda（无 mod 常态成本 = 零）。
     *
     * @param packageId 处理器归属包（两套账的键）
     * @param domain 诊断域（预算记录域，也是账本 scope 的前缀来源）
     * @param operation 预算操作名（domain 相关，见各调用点）
     * @param metrics 本次派发要挂的两套账；null = 都不装
     */
    fun <T> runMeasured(
        packageId: String,
        domain: DiagnosticDomain,
        operation: String,
        metrics: DispatchMetrics?,
        block: () -> T,
    ): T {
        val budget = metrics?.budget
        val timing = metrics?.timing
        return when {
            budget == null && timing == null -> block()
            // `timing` 在上一分支已证非空，但编译器不跨分支收窄；用 `?:` 兜底而不是 `!!`：
            // 万一将来 DispatchMetrics 的不变量被改动，这里退回「不记账直跑」而不是 NPE。
            budget == null -> {
                val ledger = timing ?: return block()
                ledger.measureValue(packageId, scopeOf(domain, operation), block)
            }
            else -> budget.run(packageId, domain, operation) {
                if (timing == null) block() else timing.measureValue(packageId, scopeOf(domain, operation), block)
            }
        }
    }

    /** 账本 scope = `域小写 + '.' + 操作名`（hook / decision / phase / job / event 五域同一口径）。 */
    private fun scopeOf(domain: DiagnosticDomain, operation: String): String =
        domain.name.lowercase() + "." + operation
}

/**
 * 一次派发要挂的两套账：耗时预算 + 耗时账本。
 *
 * 只为把两个可空参数收成一个（函数参数上界）。**无诊断时不建实例**：[ModDispatchRunner.metrics]
 * 在两者都为 null 时返回 null，调用点因此不为「空账」产生任何分配。
 */
class DispatchMetrics internal constructor(
    internal val budget: ModHandlerBudget?,
    internal val timing: ModTimingLedger?,
)
