/** C 档：依赖 core.screen 尚未上移 commonMain */
package com.kotera.port.render.frame

import com.kotera.port.core.screen.ScreenKey
import com.kotera.port.render.view.ConsoleScreen
import com.kotera.port.render.view.ScreenScene

/**
 * 交付给单个片段的一帧（HYBRID-UI-1 / W2）。
 *
 * 与整屏一帧的接管不同：这里只交**一个片段**的范围与它绑定的声明，接管方据此只画
 * 矩形内的内容。矩形是半角格坐标；像素换算由接管方用度量源自己算（不变量 §4.10）。
 *
 * @property epoch 帧世代（单调递增，接管方按它丢弃迟到帧）。
 * @property screenKey 本帧屏指纹；null 表示未识别屏（片段仍可交付，匹配精度由上层负责）。
 * @property fragment 本片段的快照（身份、半角格矩形、种类、标题、控件）。
 * @property visibleRowBase 可见行基址（视口行 → 快照行的换算参数）。
 * @property screen 本帧活屏（只读）。
 * @property scene 本帧场景（背景/立绘，只读）。
 * @property clockMs 动画时钟（毫秒）。
 */
data class FragmentFrame(
    val epoch: Long,
    val screenKey: ScreenKey?,
    val fragment: FragmentSnapshot,
    val visibleRowBase: Int,
    val screen: ConsoleScreen,
    val scene: ScreenScene,
    val clockMs: Long,
)

/** 片段绘制接管口：只画自己那一块矩形，画不出来就抛异常（由注册表摘除）。 */
fun interface FragmentSurface {
    /**
     * 交付一个片段帧。
     *
     * @param frame 片段帧。
     */
    fun present(frame: FragmentFrame)
}

/**
 * 注册表读数（诊断与测试用）。
 *
 * @property enabled 总开关当前值。
 * @property claimed 当前声明包数。
 * @property delivered 累计成功交付片段数。
 * @property failures 累计被摘除的「包 + 片段」次数。
 * @property conflicts 累计仲裁丢弃数（同身份冲突的败者数）。
 * @property timeouts 累计因超过片段超时阈值被摘除的片段数（不计入 [failures]）。
 */
data class FragmentSurfaceStats(
    val enabled: Boolean,
    val claimed: Int,
    val delivered: Long,
    val failures: Int,
    val conflicts: Int,
    val timeouts: Long = 0L,
)

/**
 * 单包读数（诊断与包级管控用）。
 *
 * 计数从该包最近一次声明起累计；[suspend] 与 [resume] 只切换参与状态，不清计数、不动墓碑。
 *
 * @property packageId 包标识。
 * @property suspended 该包当前是否处于暂停态。
 * @property claims 该包当前声明的片段数。
 * @property delivered 该包累计成功交付的片段数。
 * @property failures 该包累计因异常被摘除的片段数。
 * @property conflicts 该包在仲裁中丢失的片段数。
 * @property timeouts 该包累计因超时被摘除的片段数。
 */
data class PackageSurfaceStats(
    val packageId: String,
    val suspended: Boolean,
    val claims: Int,
    val delivered: Long,
    val failures: Int,
    val conflicts: Int,
    val timeouts: Long,
)

/**
 * 一次片段交付的结果。
 *
 * @property enabled 交付发生时总开关是否打开。
 * @property delivered 本次成功交付的片段数。
 * @property failures 本次因异常被摘除的片段数。
 * @property conflicts 本次被仲裁丢弃的声明数。
 * @property resolved 本次**实际生效**的声明（已排除失败、超时与被摘片段），供命中闸使用。
 * @property timeouts 本次因超时被摘除的片段数（既不进 [delivered] 也不进 [failures]）。
 */
data class FragmentDeliveryReport(
    val enabled: Boolean,
    val delivered: Int,
    val failures: Int,
    val conflicts: Int,
    val resolved: List<ResolvedFragmentClaim>,
    val timeouts: Int = 0,
)

/** 命中裁决结果。 */
sealed class HitResolution {
    /**
     * 该点被某片段拦下（所有权归它）。
     *
     * @property claim 拦下该点的生效声明。
     */
    data class Swallowed(val claim: ResolvedFragmentClaim) : HitResolution()

    /** 该点放行：继续走下一层或引擎按钮面。 */
    object Forward : HitResolution()
}

/**
 * 帧呈现面：可见行基址、场景与动画时钟，供 deliverAll 收参。
 *
 * 打包这三个参数是为了把帧交付入口的参数表收敛到五个以内；它们都是「本帧怎么呈现」的旁路信息，
 * 与「交付哪些片段」的身份信息互不混淆。
 *
 * @property visibleRowBase 可见行基址（快照行 = 视口行 + 基址）。
 * @property scene 本帧场景（背景/立绘，只读）。
 * @property clockMs 动画时钟（毫秒）。
 */
data class FragmentFrameSpec(
    val visibleRowBase: Int = 0,
    val scene: ScreenScene = ScreenScene(),
    val clockMs: Long = 0L,
)

/**
 * 熔断默认阈值（毫秒）：一次 present 超过它即视为慢片段并摘除。
 *
 * 800 ms 取自 W2 真机帧间隔量级：正常接管方在几毫秒内返回，超过一个多帧间隔说明它在做
 * 阻塞 IO 或死等，留在交付链上只会持续拖慢主循环。
 *
 * 注意：默认参数引用本文件私有常量是允许的（默认实参在同类/同文件的合成构造里展开）。
 */
private const val DEFAULT_FRAGMENT_TIMEOUT_MS = 800L

/**
 * 墓碑硬上界（条）。
 *
 * [FragmentSurfaceRegistry] 的摘除记录是保序集合，超过本上界就淘汰最早的一条。256 与行位图
 * 缓存槽数同量级：一屏最多几十个片段，正常游玩远达不到；上界只兜住「每帧换屏且每屏都崩」
 * 这类极端输入，防止墓碑表无界增长。
 */
private const val MAX_DEAD_ENTRIES = 256

/**
 * 缺省毫秒时钟：`System.nanoTime()` 折毫秒。
 *
 * 不用 `System.currentTimeMillis()`：墙上时钟会被校时/时区改动回拨，回拨后 `elapsed` 变负，
 * 会导致健康片段被误判超时。纳秒单调递增，回拨时 [FragmentSurfaceRegistry.fragmentTimeoutMs]
 * 的「严格大于」判定自然不成立。
 */
private val MONOTONIC_MILLIS: () -> Long = { System.nanoTime() / NANOS_PER_MILLI }

/** 一毫秒的纳秒数（用于把单调纳秒折成毫秒）。 */
private const val NANOS_PER_MILLI = 1_000_000L

/**
 * 片段表面注册表（HYBRID-UI-1 / W2）：多包声明、确定性仲裁、死手开关与命中闸。
 *
 * 三条硬口径（对应判据 J1/J2/J3/J7）：
 * 1. **零成本旁路**：总开关 [enabled] 缺省 false，关态 [deliverAll] 第一行直接返回，
 *    不取锁、不遍历声明、不调任何 present（J7）；
 * 2. **只丢冲突片段**：仲裁键是 (layer, fragmentId)；败者只失去该片段，它的其余片段照常生效，
 *    跨包互不冲突的片段同帧全部交付（J1 / J3）；
 * 3. **分片死手开关**：present 抛异常只摘「该包 + 该片段」并计数，其他片段继续；
 *    被摘片段从 [FragmentDeliveryReport.resolved] 消失，命中闸自然退回原版（J2）；
 * 4. **慢片段熔断（R7 §4.9）**：present 同步返回但耗时超过 [fragmentTimeoutMs] 时同样按
 *    摘除处理，只记 [FragmentSurfaceStats.timeouts]，不污染 failures 也不进 resolved。
 *
 * 线程：声明与摘除在锁内，present 一律锁外调用（避免接管方在 present 里回调注册表死锁）。
 * [enabled] 是 volatile，允许 UI 线程随时开关。
 *
 * ## 熔断只治「慢但会返回」
 *
 * 计时是**纯同步**的：present 前后各取一次 [clockMs]，因此只能发现「已经返回、但太慢」的
 * 接管方。present 自己死循环不在这里处理 —— R3 禁止为它开线程或轮询，那是主循环看门狗
 * 的职责（崩溃屏/重开会话），本类不新增线程。
 *
 * @param clockMs 毫秒时钟；缺省 [MONOTONIC_MILLIS]（`System.nanoTime()` 折算，不受墙上
 *   时钟回拨影响）。与 [FragmentFrame.clockMs]（动画时钟）无关：那是交给接管方画动画用的
 *   帧内读数，本参数只给熔断计时器用。
 * @param fragmentTimeoutMs 片段交付超时（毫秒，缺省 [DEFAULT_FRAGMENT_TIMEOUT_MS]）；
 *   `<= 0` 关闭熔断。判定是严格大于：恰好等于阈值的片段算健康。
 */
class FragmentSurfaceRegistry(
    private val clockMs: () -> Long = MONOTONIC_MILLIS,
    val fragmentTimeoutMs: Long = DEFAULT_FRAGMENT_TIMEOUT_MS,
) {

    /**
     * 总开关：缺省 false（关态零成本旁路，不调任何 present）。
     *
     * 关闭时**同时清空摘除记录**：重新打开是一次干净的重启，上一轮摘掉的片段不再背着墓碑
     * （与 [FragmentSurfaceRegistry.claim] 的复活口径一致）。打开不清墓碑，
     * [FragmentSurfaceRegistry.updateClaims] 也不清 —— 逐帧刷新不能悄悄复活死手。
     */
    var enabled: Boolean
        get() = enabledFlag
        set(value) {
            enabledFlag = value
            if (!value) synchronized(lock) { dead.clear() }
        }

    /** [enabled] 的 volatile 载体（自定义 setter 需要单独的后备字段）。 */
    @Volatile
    private var enabledFlag: Boolean = false

    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry>()
    private val dead = LinkedHashSet<DeadKey>()
    private val suspendedPackages = LinkedHashSet<String>()
    private var deliveredTotal = 0L
    private var failureTotal = 0
    private var conflictTotal = 0
    private var timeoutTotal = 0L

    /**
     * 声明某包接管若干片段（整包覆盖式声明：重复调用以最后一次为准）。
     *
     * 重新声明会清掉该包的摘除记录（给接管方一次修复后的复归机会）。
     *
     * @param packageId 包标识。
     * @param surface 绘制接管口。
     * @param claims 该包要接管的片段声明。
     * @return true = 新增声明；false = 覆盖了已有的同包声明。
     */
    fun claim(packageId: String, surface: FragmentSurface, claims: List<LayerClaim>): Boolean {
        require(packageId.isNotBlank()) { "packageId 不得为空" }
        synchronized(lock) {
            val replaced = entries.put(packageId, Entry(packageId, surface, claims.toList())) != null
            dead.removeAll { it.packageId == packageId }
            return !replaced
        }
    }

    /**
     * 每帧动态刷新某包的片段声明（**保留该包已摘除的死手记录**）。
     *
     * 与 [claim] 的唯一区别：不清理 [dead]。用于生产帧泵逐帧更新动态片段矩形/声明，
     * 防止上一帧因 present 抛异常被死手开关摘除的片段在下一帧被刷新动作意外复活。
     *
     * @param packageId 包标识。
     * @param surface 绘制接管口。
     * @param claims 本帧最新的片段声明。
     * @return true = 首次登记；false = 更新已有包声明。
     */
    fun updateClaims(packageId: String, surface: FragmentSurface, claims: List<LayerClaim>): Boolean {
        require(packageId.isNotBlank()) { "packageId 不得为空" }
        synchronized(lock) {
            val replaced = entries.put(packageId, Entry(packageId, surface, claims.toList())) != null
            return !replaced
        }
    }

    /**
     * 撤销某包的全部声明（同时清掉它的摘除记录）。
     *
     * @param packageId 包标识。
     * @return true = 确实撤销了一个在册声明。
     */
    fun release(packageId: String): Boolean = synchronized(lock) {
        val removed = entries.remove(packageId) != null
        dead.removeAll { it.packageId == packageId }
        suspendedPackages.remove(packageId)
        removed
    }

    /**
     * 清空全部墓碑（重新给所有被摘片段一次机会）。
     *
     * 与 [enabled] 关→开时的清空口径一致：只动摘除记录，不动声明表与累计读数（[stats] 仍保留历史）。
     */
    fun resetDead() {
        synchronized(lock) { dead.clear() }
    }

    /** 当前声明包数。 */
    fun claimCount(): Int = synchronized(lock) { entries.size }

    /** 当前全部声明（锁内快照，供诊断与命中闸重建）。暂停包不在其中：暂停期间不参与命中。 */
    fun activeClaims(): List<LayerClaim> = synchronized(lock) {
        entries.values.filter { it.packageId !in suspendedPackages }.flatMap { it.claims }
    }

    /** 当前在册包标识（按首次声明序的锁内快照，含暂停包）。 */
    fun registeredPackages(): List<String> = synchronized(lock) {
        entries.keys.toList()
    }

    /**
     * 单包读数；该包未在册时返回 null。
     *
     * @param packageId 包标识。
     */
    fun statsOf(packageId: String): PackageSurfaceStats? = synchronized(lock) {
        val entry = entries[packageId] ?: return null
        PackageSurfaceStats(
            packageId = packageId,
            suspended = packageId in suspendedPackages,
            claims = entry.claims.size,
            delivered = entry.delivered,
            failures = entry.failures,
            conflicts = entry.conflicts,
            timeouts = entry.timeouts,
        )
    }

    /**
     * 暂停某包：暂停期间它不参与交付、不参与命中，也不清墓碑、不改任何计数。
     *
     * @param packageId 包标识。
     * @return true = 该包在册且此前未暂停。
     */
    fun suspend(packageId: String): Boolean = synchronized(lock) {
        packageId in entries && suspendedPackages.add(packageId)
    }

    /**
     * 恢复某包参与交付与命中。
     *
     * @param packageId 包标识。
     * @return true = 该包此前处于暂停态，本次确实恢复。
     */
    fun resume(packageId: String): Boolean = synchronized(lock) {
        suspendedPackages.remove(packageId)
    }

    /** 该包是否处于暂停态（未在册的包恒为 false）。 */
    fun isSuspended(packageId: String): Boolean = synchronized(lock) {
        packageId in suspendedPackages
    }

    /** 累计读数。 */
    fun stats(): FragmentSurfaceStats = synchronized(lock) {
        FragmentSurfaceStats(
            enabled = enabled,
            claimed = entries.size,
            delivered = deliveredTotal,
            failures = failureTotal,
            conflicts = conflictTotal,
            timeouts = timeoutTotal,
        )
    }

    /**
     * 打开总开关并交付一帧的全部生效片段。
     *
     * 关态（[enabled] 为 false）直接返回 enabled=false 的空报告：不取锁、不遍历、不调 present。
     * 本方法只做编排：参数先收进交付上下文，归组与逐片段交付都在私有实现里完成。
     *
     * @param epoch 帧世代。
     * @param screenKey 本帧屏指纹（可为 null）。
     * @param fragments 本帧提取出的片段（身份 → 快照）。
     * @param screen 本帧活屏（只读）。
     * @param frame 本帧呈现面（可见行基址、场景与动画时钟，缺省为 0/空场景/零时钟）。
     * @return 本次交付报告；resolved 即本帧实际生效的声明。
     */
    fun deliverAll(
        epoch: Long,
        screenKey: ScreenKey?,
        fragments: List<FragmentSnapshot>,
        screen: ConsoleScreen,
        frame: FragmentFrameSpec = FragmentFrameSpec(),
    ): FragmentDeliveryReport {
        if (!enabled) return FragmentDeliveryReport(false, 0, 0, 0, emptyList())
        val snapshot = synchronized(lock) {
            Snapshot(entries.values.filter { it.packageId !in suspendedPackages }, dead.toSet())
        }
        val groups = groupCandidates(snapshot, fragments)
        var conflicts = 0
        val winners = mutableListOf<Candidate>()
        val losers = mutableListOf<Candidate>()
        for (group in groups.values) {
            conflicts += group.size - 1
            val winner = group.minWith(CLAIM_BEST_FIRST)
            winners += winner
            for (candidate in group) if (candidate !== winner) losers += candidate
        }
        synchronized(lock) {
            conflictTotal += conflicts
            for (loser in losers) loser.entry.conflicts += 1
        }
        val context = DeliveryContext(
            epoch = epoch,
            screenKey = screenKey,
            visibleRowBase = frame.visibleRowBase,
            screen = screen,
            scene = frame.scene,
            clockMs = frame.clockMs,
        )
        return deliver(context, winners, conflicts)
    }

    /**
     * 解剖命中闸：按 DECOR → PANEL → BASE 的覆盖序裁决。
     *
     * @param active 本帧生效声明（通常取 [FragmentDeliveryReport.resolved]）。
     * @param visibleRowBase 可见行基址（视口行换算用）。
     * @return 命中闸。
     */
    fun hitGate(active: List<ResolvedFragmentClaim>, visibleRowBase: Int = 0): FragmentHitGate =
        FragmentHitGate(active, visibleRowBase)

    /**
     * 锁外逐片段交付；异常或超时都只摘该包该片段。
     *
     * 计时点紧贴 present：调用前一行取 [FragmentSurfaceRegistry.clockMs]，返回后立刻算差值，
     * 不把 FragmentFrame 构造与 resolved 拼装算进片段耗时。判定是严格大于阈值
     * （`elapsed > fragmentTimeoutMs`），阈值 `<= 0` 时整段跳过（熔断关闭）；
     * 时钟回拨得到负数时同样不成立，健康片段不会被误杀。
     *
     * 超时片段**不算交付成功、也不算失败**：它已从 resolved 消失（命中闸随之退回原版），
     * 单列在 [FragmentDeliveryReport.timeouts] 与 [FragmentSurfaceStats.timeouts] 里。
     */
    private fun deliver(
        context: DeliveryContext,
        winners: List<Candidate>,
        conflicts: Int,
    ): FragmentDeliveryReport {
        val ordered = winners.sortedWith(DELIVERY_ORDER)
        val resolved = mutableListOf<ResolvedFragmentClaim>()
        var delivered = 0
        var failures = 0
        var timeouts = 0
        for (candidate in ordered) {
            val frame = FragmentFrame(
                epoch = context.epoch,
                screenKey = context.screenKey,
                fragment = candidate.fragment,
                visibleRowBase = context.visibleRowBase,
                screen = context.screen,
                scene = context.scene,
                clockMs = context.clockMs,
            )
            val startedAt = clockMs()
            val outcome = runCatching { candidate.entry.surface.present(frame) }
            val elapsed = clockMs() - startedAt
            val failure = outcome.exceptionOrNull()
            when {
                failure != null -> {
                    failures += 1
                    synchronized(lock) { candidate.entry.failures += 1 }
                    markDead(candidate)
                    // 审查 R2 继承：OOM/StackOverflow 等 Error 摘除墓碑并落账后原样上抛，
                    // 不把 JVM 致命崩溃伪装成「这一帧没画出来」。
                    if (failure is Error) {
                        synchronized(lock) {
                            deliveredTotal += delivered
                            failureTotal += failures
                            timeoutTotal += timeouts
                        }
                        throw failure
                    }
                }
                fragmentTimeoutMs > 0L && elapsed > fragmentTimeoutMs -> {
                    timeouts += 1
                    synchronized(lock) { candidate.entry.timeouts += 1 }
                    markDead(candidate)
                }
                else -> {
                    delivered += 1
                    synchronized(lock) { candidate.entry.delivered += 1 }
                    resolved += ResolvedFragmentClaim(candidate.claim, candidate.fragment)
                }
            }
        }
        synchronized(lock) {
            deliveredTotal += delivered
            failureTotal += failures
            timeoutTotal += timeouts
        }
        return FragmentDeliveryReport(
            enabled = true,
            delivered = delivered,
            failures = failures,
            conflicts = conflicts,
            resolved = resolved,
            timeouts = timeouts,
        )
    }

    /**
     * 摘除「该包 + 该片段」；包在 present 期间被撤销/替换时不动它。
     *
     * 键走 [deadKeyOf] 的稳定形态（剥内容哈希与视口行后缀）；写入后按 [MAX_DEAD_ENTRIES] 淘汰
     * 最早一条 —— 集合保序，迭代首项即最老墓碑。
     */
    private fun markDead(candidate: Candidate) {
        synchronized(lock) {
            if (entries[candidate.entry.packageId] !== candidate.entry) return
            dead += deadKeyOf(candidate.entry.packageId, candidate.claim.fragmentId)
            if (dead.size > MAX_DEAD_ENTRIES) {
                val oldest = dead.iterator()
                oldest.next()
                oldest.remove()
            }
        }
    }

    private companion object {
        /** 仲裁比较器：越小越优先。 */
        val CLAIM_BEST_FIRST: Comparator<Candidate> = compareByDescending<Candidate> {
            it.claim.matchPrecision
        }.thenByDescending {
            it.claim.priority
        }.thenBy {
            it.claim.order
        }.thenBy {
            it.entry.packageId
        }

        /** 交付序：BASE → PANEL → DECOR，同层按加载序与包名稳定排序。 */
        val DELIVERY_ORDER: Comparator<Candidate> = compareBy<Candidate> {
            when (it.claim.layer) {
                LayerKind.BASE -> 0
                LayerKind.PANEL -> 1
                LayerKind.DECOR -> 2
            }
        }.thenBy {
            it.claim.order
        }.thenBy {
            it.entry.packageId
        }.thenBy {
            it.fragment.id.role
        }
    }
}

/**
 * 命中闸：给定半角格点位与本帧生效声明，裁决「拦下」还是「放行」。
 *
 * 层序固定 **DECOR → PANEL → BASE**（上层先看）；同层内按四键优先级排序。某层命中但策略是
 * [HitPolicy.FORWARD] 时继续往下找（放行不是「整帧放行」，只是这一层不认这一笔）。
 *
 * @property active 生效声明。
 * @property visibleRowBase 可见行基址。
 */
class FragmentHitGate internal constructor(
    private val active: List<ResolvedFragmentClaim>,
    private val visibleRowBase: Int,
) {
    /**
     * 按**快照行**判定命中（视口行 → 快照行的换算收在本方法里，只减一次 [visibleRowBase]）。
     *
     * 调用方拿到的行号一律来自度量源 `pxToGridCell`（快照行 = 可见行基址 + 视口行），所以这里
     * 内部减一次再比片段矩形。让每个调用点自己先减，就是同一屏两套行号混用（P0-2）的来源。
     *
     * @param snapshotRow 快照行（0 基，与可见行快照同源）。
     * @param col 半角格列。
     * @return 拦下（带声明）或放行。
     */
    fun resolve(snapshotRow: Int, col: Int): HitResolution {
        val viewportRow = snapshotRow - visibleRowBase
        for (layer in LAYER_HIT_ORDER) {
            val candidates = active
                .filter { it.claim.layer == layer && it.fragment.rect.contains(viewportRow, col) }
                .sortedWith(CLAIM_BEST_FIRST)
            for (candidate in candidates) {
                if (candidate.claim.hitPolicy == HitPolicy.FORWARD) continue
                return HitResolution.Swallowed(candidate)
            }
        }
        return HitResolution.Forward
    }

    private companion object {
        /** 命中层序：装饰 → 面板 → 底图。 */
        val LAYER_HIT_ORDER = listOf(LayerKind.DECOR, LayerKind.PANEL, LayerKind.BASE)

        /** 同层内比较器：越小越优先。 */
        val CLAIM_BEST_FIRST: Comparator<ResolvedFragmentClaim> = compareByDescending<ResolvedFragmentClaim> {
            it.claim.matchPrecision
        }.thenByDescending {
            it.claim.priority
        }.thenBy {
            it.claim.order
        }.thenBy {
            it.claim.packageId
        }
    }
}

/**
 * 注册表内部实现类型与工具（文件级私有，不外泄）。
 *
 * 归组与候选构造落在文件级私有函数里，让注册表类只保留对外职责（声明、读数、交付、摘除），
 * 类内函数数因此收敛到阈值以内；类型本身仍是本文件独占的实现细节。
 */

/**
 * 一个在册声明包（包标识 + 接管口 + 该包的片段声明 + 该包的累计读数）。
 *
 * 计数可变且只在注册表锁内更新；声明被替换时随旧 Entry 一起丢弃（读数从新声明重新累计）。
 */
private class Entry(
    val packageId: String,
    val surface: FragmentSurface,
    val claims: List<LayerClaim>,
) {
    var delivered: Long = 0L
    var failures: Int = 0
    var conflicts: Int = 0
    var timeouts: Long = 0L
}

/**
 * 已摘除的「包 + 稳定片段身份」键（只失去该片段，包内其余片段继续）。
 *
 * 字段都是**剥离易变后缀**后的形态（见 [deadKeyOf]）：同一次崩溃或超时在正文、视口位置变化后
 * 仍命中同一条墓碑，不会因为内容指纹变了就「复活」。
 *
 * @property packageId 声明方包标识。
 * @property screenKey 剥掉内容指纹后缀后的屏标识（结构口径的 stableId）。
 * @property role 稳定片段角色；兼容剥掉历史的视口行后缀。
 * @property instance 同角色实例号。
 */
private data class DeadKey(
    val packageId: String,
    val screenKey: String,
    val role: String,
    val instance: Int,
)

/** 视口行后缀：`@` 加数字，例如 `STATUS@3`。 */
private val ROLE_VIEWPORT_SUFFIX = Regex("@\\d+$")

/** 内容哈希分隔符：片段身份把正文哈希附在屏标识尾部，形如 `SHOW_USERCOM@1a2b#9f3c`。 */
private const val CONTENT_HASH_MARK = '#'

/**
 * 墓碑键：把片段身份里的**易变后缀**剥掉再比较。
 *
 * 屏标识尾部可能追加内容指纹（核心层 [com.kotera.port.core.screen.ScreenKey.contentId] 的
 * `#` 后缀：正文一改就变）；角色尾部在 W3B 之前会追加视口行号（`STATUS@3`，**现在不再生产**，
 * 但外部包与历史墓碑仍可能带着它）。二者都不属于「这是哪个片段」的身份；拿原样身份做墓碑键，
 * 同一处崩溃会在下一帧复活，死手开关形同虚设。instance 是稳定区分号，原样保留。
 *
 * 生产口径：片段身份前缀用 [com.kotera.port.core.screen.ScreenKey.stableId]（只由结构决定），
 * 所以正常路径上屏标识本来就不带 `#`；剥除是给「按内容版本作用域」的外部声明与历史墓碑兜底。
 *
 * @param packageId 声明方包标识。
 * @param id 片段身份。
 * @return 稳定墓碑键。
 */
private fun deadKeyOf(packageId: String, id: FragmentId): DeadKey {
    val hashAt = id.screenKey.indexOf(CONTENT_HASH_MARK)
    val screenKey = if (hashAt >= 0) id.screenKey.substring(0, hashAt) else id.screenKey
    return DeadKey(packageId, screenKey, ROLE_VIEWPORT_SUFFIX.replace(id.role, ""), id.instance)
}

/** 一帧交付的锁内快照（声明表 + 摘除记录）。 */
private data class Snapshot(
    val entries: List<Entry>,
    val dead: Set<DeadKey>,
)

/** 一个「声明 × 本帧片段」候选（仲裁与交付的最小单位）。 */
private data class Candidate(
    val entry: Entry,
    val claim: LayerClaim,
    val fragment: FragmentSnapshot,
)

/**
 * 一帧片段交付的参数包。
 *
 * @property epoch 帧世代。
 * @property screenKey 本帧屏指纹（可为 null）。
 * @property visibleRowBase 可见行基址。
 * @property screen 本帧活屏（只读）。
 * @property scene 本帧场景（只读）。
 * @property clockMs 动画时钟（毫秒）。
 */
private data class DeliveryContext(
    val epoch: Long,
    val screenKey: ScreenKey?,
    val visibleRowBase: Int,
    val screen: ConsoleScreen,
    val scene: ScreenScene,
    val clockMs: Long,
)

/** 按帧片段表把在册声明归组；同 (layer, fragmentId) 即冲突组。 */
private fun groupCandidates(
    snapshot: Snapshot,
    fragments: List<FragmentSnapshot>,
): Map<Pair<LayerKind, FragmentId>, List<Candidate>> {
    val byId = fragments.associateBy { it.id }
    val groups = LinkedHashMap<Pair<LayerKind, FragmentId>, MutableList<Candidate>>()
    for (entry in snapshot.entries) {
        for (claim in entry.claims) {
            val candidate = candidateOf(entry, claim, byId, snapshot.dead) ?: continue
            groups.getOrPut(claim.layer to claim.fragmentId) { mutableListOf() } += candidate
        }
    }
    return groups
}

/** 单条声明的候选：已摘除或本帧没有对应片段时返回 null。 */
private fun candidateOf(
    entry: Entry,
    claim: LayerClaim,
    byId: Map<FragmentId, FragmentSnapshot>,
    dead: Set<DeadKey>,
): Candidate? = byId[claim.fragmentId]
    ?.takeUnless { deadKeyOf(entry.packageId, claim.fragmentId) in dead }
    ?.let { fragment -> Candidate(entry, claim, fragment) }
