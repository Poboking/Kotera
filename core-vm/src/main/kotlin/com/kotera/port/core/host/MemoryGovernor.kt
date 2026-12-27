package com.kotera.port.core.host

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 进程级内存预算装配点（MEMBUDGET-1 接线，2026-12-18）：**唯一持有** [MemoryBudget.Ledger]
 * 实例的地方，四条解码路径的 `DecodeGate.acquire/settle` 全部向这里取账本与 cap。
 *
 * ## 为什么是进程级单例
 *
 * 契约 §3.1 要求四条路径（native 工作表 / Java 像素 / CSV 父图 / 降级位图）共用**同一本账**，
 * 否则各判各的会回到「六个上限互不知情」的老局面。账本不挂在 `GraphicsBuffer` /
 * `GraphicsPool` / `SpritePool` 的实例字段上（L3 StateHash 按字段名反射混入 `aux:gfx` 簇，
 * 加字段就要重落链常量），也不放 `store.aux`（多 VM / 测试会话要跨 store 共享同一本账）。
 *
 * `Ledger.enabled` 默认 `false`（只记账、永不拒），武装由宿主在验收后显式打开 —— 未武装时
 * 四条路径的行为与接线前逐字相同（`request` 必发票据）。
 *
 * ## 逐出回调
 *
 * `DecodeGate.acquire` 在额度不足时按 `shed` 回调逐出。本类只保留一个**进程级**逐出入口
 * （[registerShedHook]），由宿主（app 的 MemoryGovernor）注入「逐出不带护栏的在屏外缓冲」；
 * 未注入时逐出返回 0（拿不到额度 ⇒ 按失败语义抛 [ImageLoadFailure]，不静默降级）。
 *
 * ## 三源 hooks（契约 §3.2：在屏 gid / 宽限期 / 解码在飞）
 *
 * - [noteGuardedGid]：宿主 `SpriteEvictScratch` 护单表的增删镜像（gid 级）。
 * - [noteDeferredRecycleDelta]：`DeferredRecycle` 宽限期队列里的字节数（native 侧，未真正释放）。
 * - [noteDecodeInFlight]：`DecodeQueue.inFlight` 的资源名集合（解码在飞）。
 *
 * 三源都是**观测/记账**面：逐出判据（Pin）仍由宿主在 `shed` 钩子里用护单表裁决，本类不替
 * 宿主做淘汰决策；hooks 只把三源读数汇到 [describe] 与 [pinnedSourceBytes] 供报告与测试读取。
 */
object MemoryGovernor {

    /** 进程唯一账本（测试用 [resetForTest] 复位，生产只初始化一次）。 */
    val ledger: MemoryBudget.Ledger = MemoryBudget.Ledger()

    /** 逐出钩子：入参 wanted 字节，返回实际释放字节（<= 0 = 逐不出更多）。 */
    @Volatile
    private var shedHook: ((Long) -> Long)? = null

    /** 注册/注销进程级逐出钩子（宿主 MemoryGovernor 注入）。 */
    fun registerShedHook(hook: ((Long) -> Long)?) {
        shedHook = hook
    }

    /** `DecodeGate.acquire` 的 shed 参数入口；未注册钩子时恒 0。 */
    fun shed(wanted: Long): Long {
        if (wanted <= 0L) return 0L
        return shedHook?.invoke(wanted) ?: 0L
    }

    /** 当前堆上限派生的四类额度（W2 唯一供给点，不缓存：堆读数每读现取）。 */
    fun caps(heapMax: Long = Runtime.getRuntime().maxMemory()): MemoryBudget.Caps =
        MemoryBudget.capsFor(heapMax)

    /** Java 像素档 cap（`heapMax / 4`；堆上限不可知 = `Long.MAX_VALUE`）。 */
    fun pixelCapBytes(heapMax: Long = Runtime.getRuntime().maxMemory()): Long =
        caps(heapMax).pixelsBytes

    /** 临时编码缓冲档 cap（`heapMax / 4`；堆上限不可知 = 0 = 未设）。 */
    fun scratchCapBytes(heapMax: Long = Runtime.getRuntime().maxMemory()): Long =
        caps(heapMax).scratchBytes

    /** native 缓存档 cap（192 MiB / 384 MiB 放开档）。 */
    fun nativeCacheCapBytes(heapMax: Long = Runtime.getRuntime().maxMemory()): Long =
        caps(heapMax).nativeCacheBytes

    /** 代码缓存档 cap（`codeCacheBytes` 未接时 = 0）。 */
    fun codeCacheCapBytes(heapMax: Long = Runtime.getRuntime().maxMemory()): Long =
        caps(heapMax).codeCacheBytes

    /**
     * 语句块缓存门禁用的 cap：代码缓存档未接（0）时回落临时档（`heapMax / 4`）。
     *
     * 语句块缓存的常驻上界由 `StatementBlockLru` 的条目预算自持（loader 侧），这里只是
     * 门禁的在飞峰值票池 —— 不能因为 `codeCacheBytes` 还是 0 就让全部语句物化被拒。
     */
    fun statementBlockCapBytes(heapMax: Long = Runtime.getRuntime().maxMemory()): Long {
        val code = codeCacheCapBytes(heapMax)
        return if (code > 0L) code else scratchCapBytes(heapMax)
    }

    // ------------------------------------------------------------------ 三源 hooks

    private val deferredRecycleBytes = AtomicLong(0L)
    private val decodeInFlight = ConcurrentHashMap.newKeySet<String>()
    private val guardedGids = ConcurrentHashMap.newKeySet<Int>()
    private val demoteRefusals = AtomicLong(0L)

    /** 最近一次预算闸里降级申请被门禁拒绝的诊断（只留最近一笔；无则 null）。 */
    @Volatile
    private var lastDemoteRefusal: ImageLoadFailure? = null

    /**
     * 预算闸（[GraphicsPool] 的降级循环）里 [GraphicsBuffer.demotePixelsToPng] 的
     * [ImageLoadFailure] 收口：按「这张退不了」记一笔并继续试下一张候选，不让票据门禁的
     * RuntimeException 穿出池锁 / VM 线程（不静默：计数 + 最近诊断可查）。
     */
    fun noteDemoteRefusal(failure: ImageLoadFailure) {
        demoteRefusals.incrementAndGet()
        lastDemoteRefusal = failure
    }

    /** 预算闸累计拒掉的降级次数（诊断/测试用）。 */
    fun demoteRefusalCount(): Long = demoteRefusals.get()

    /** 最近一次被拒的降级诊断（无则 null）。 */
    fun lastDemoteRefusal(): ImageLoadFailure? = lastDemoteRefusal

    /** 宽限期队列字节变化（`DeferredRecycle` 入队 +weight、出队/回收 -weight）。 */
    fun noteDeferredRecycleDelta(deltaBytes: Long) {
        if (deltaBytes == 0L) return
        deferredRecycleBytes.addAndGet(deltaBytes)
    }

    /** 当前宽限期队列里的位图字节数（native 侧，未真正释放）。 */
    fun deferredRecycleBytes(): Long = deferredRecycleBytes.get()

    /** 解码在飞资源名增删（`DecodeQueue` 的 Enqueue / complete / close）。 */
    fun noteDecodeInFlight(resource: String, inFlight: Boolean) {
        if (inFlight) decodeInFlight.add(resource) else decodeInFlight.remove(resource)
    }

    /** 当前解码在飞的资源名快照（诊断/测试用）。 */
    fun decodeInFlightResources(): Set<String> = decodeInFlight.toSet()

    /** 护单表 gid 增删（`SpriteEvictScratch` 的 addGuard / clear）。 */
    fun noteGuardedGid(gid: Int, guarded: Boolean) {
        if (guarded) guardedGids.add(gid) else guardedGids.remove(gid)
    }

    /** 当前护栏 gid 快照（诊断/测试用）。 */
    fun guardedGids(): Set<Int> = guardedGids.toSet()

    /** 该 gid 是否在护单表里（逐出钩子可读；不在 = 可逐出候选）。 */
    fun isGuarded(gid: Int): Boolean = guardedGids.contains(gid)

    /** 三源合计的「已占但不可逐」字节（宽限期 native 字节；在飞/护栏只给条数）。 */
    fun pinnedSourceBytes(): Long = deferredRecycleBytes.get()

    /** 一行诊断：账本行 + 三源读数。 */
    fun describe(): String {
        val code = codeCacheCapBytes()
        val caps = caps()
        return ledger.describe() +
            " caps[pix=${caps.pixelsBytes} scr=${caps.scratchBytes} nat=${caps.nativeCacheBytes}" +
            " code=$code]" +
            " hooks[recycleBytes=${deferredRecycleBytes.get()} inflight=${decodeInFlight.size}" +
            " guards=${guardedGids.size}]"
    }

    /** 定向单测复位（账本计数清零 + 三源清空 + 注销钩子）；生产不调用。 */
    fun resetForTest() {
        ledger.resetForTest()
        deferredRecycleBytes.set(0L)
        decodeInFlight.clear()
        guardedGids.clear()
        demoteRefusals.set(0L)
        lastDemoteRefusal = null
        shedHook = null
    }
}
