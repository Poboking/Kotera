/** C 档：java.util.concurrent.ConcurrentHashMap（JVM 并发原语），commonMain 无等价，待并发端口化。 */
package com.kotera.port.core.async.resource

import com.kotera.port.core.async.EngineScope
import com.kotera.port.core.host.async.VmCommand
import com.kotera.port.core.host.async.VmCommandSink
import kotlinx.coroutines.CancellationException
import java.util.concurrent.ConcurrentHashMap

/**
 * 资源句柄表（ASYNC-PLAN §3.4 资源契约的 core-async 纯 JVM 实现）。
 *
 * ## 职责
 *
 * 1. **单飞**：同 [AssetKey] 并发 [load] 只发起一次解码，后续请求共享同一个 [AssetHandle]
 *    与 `terminal` deferred；
 * 2. **五态 + 引用计数**：QUEUED/LOADING/READY/FAILED/CANCELLED，[AssetHandle.acquire]/release，
 *    [AssetHandle.peek] 仅 READY 非 null；
 * 3. **三档优先级**：[LoadPriority.NEAR]/MID/FAR，[trimTo] 按 FAR→MID→NEAR 顺序回收无引用句柄；
 * 4. **DAG 依赖**：依赖先成（await 依赖 terminal）；成环在 [load] 时同步抛
 *    [AssetDependencyCycleException]，绝不死等；
 * 5. **暂存提交语义**：解码产物先 [AssetStaging.write]，再提交 + 挂载；失败/取消只
 *    [AssetStaging.discard] 暂存产物，**已挂载指针不动**。挂载的线程归属由端口声明：
 *    [AssetMountPort.mountsOffVmThread] 为 true（纯宿主容器）时在 compute 线程当场挂载，
 *    否则经 `VmCommand` 交给 VM 线程（见该类 KDoc 的「为什么需要这个口」）；
 * 6. **代际**：装载协程绑定 generation，会话切换取消旧协程；挂载命令带 generation，
 *    旧代际命令由 VmMailbox 丢弃（铁律 3）。
 *
 * ## 线程口径（铁律 1/2）
 *
 * - 解码/读源/暂存写：compute 线程（协程跑在 [EngineScope] 注入的 JobSystem 派发器）；
 * - commit/mount：compute 线程（端口声明 `mountsOffVmThread`）或 **VM 线程**（经
 *   [VmCommandSink]，顺序 = 入队序号）；unmount 恒走 VM 线程（回收要与绘制帧串行）；
 * - 表结构（handles/depEdges）用并发 Map + 短临界区锁，玩家路径（load 命中 READY）不加锁等待。
 *
 * core-async 纯 JVM：不引 `android.*`，Bitmap 创建等留给宿主 platform 层。
 */
class AssetTable(
    private val scope: EngineScope,
    private val sink: VmCommandSink,
    private val source: AssetSource,
    private val staging: AssetStaging,
    private val mountPort: AssetMountPort,
    private val sizeEstimator: (AssetHandle<*>) -> Long = { 0L },
    /**
     * 失败句柄的重投冷却（毫秒）：FAILED 槽在冷却期内被 [load] 命中时**不重投**、直接复用。
     *
     * 为什么落在表里而不是各调用点：渲染侧 `frameOf` 每帧每张可见图都会问一次，预取/宿主
     * 直调也是同一个入口。0 或负 = 关闭冷却（测试可显式关掉以断言「重投」语义）。
     */
    private val retryCooldownMs: Long = DEFAULT_RETRY_COOLDOWN_MS,
    /** 表内统一的单调毫秒读数（只用于冷却判定，不参与语义）；测试可注入假时钟。 */
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private val handles = ConcurrentHashMap<String, AssetHandle<*>>()
    private val depEdges = ConcurrentHashMap<String, List<String>>()
    private val tableLock = Any()

    /**
     * 装载（或复用）一个资源句柄。
     *
     * @param dependencies 依赖键列表：依赖必须先 READY，本键才开始解码；成环抛异常。
     * @param forceRetry 显式重试：忽略 [retryCooldownMs] 的失败冷却，立即重建槽位重投。冷却只该拦
     *   「绘制期每帧轮询」这类无意图的高频重请；场景重建 / 热装后重画 / 玩家点重试是**有意图**的
     *   一次性请求，被冷却拖住等于把「失败可重试」契约改成「2 s 内不可重试」。意图属于装载入口，
     *   故由本方法表达，调用方（[AssetTableImageProvider.request]）不得自己 cancel-then-load 绕闸。
     * @param decoder 解码函数（compute 线程，suspend）。
     * @return 已 acquire 一次引用的句柄；调用方用完必须 [AssetHandle.release]。
     * @throws AssetDependencyCycleException 依赖图成环（同步报错，不死等）。
     */
    @Suppress("UNCHECKED_CAST")
    fun <T : Any> load(
        key: AssetKey,
        priority: LoadPriority = LoadPriority.NEAR,
        generation: Long = scope.currentGeneration,
        dependencies: List<AssetKey> = emptyList(),
        decoder: AssetDecoder<T>,
        forceRetry: Boolean = false,
    ): AssetHandle<T> {
        val depIds = dependencies.map { it.keyId }
        synchronized(tableLock) {
            findCycle(key.keyId, depIds)?.let { cycle -> throw AssetDependencyCycleException(cycle) }
            val existing = handles[key.keyId]
            if (existing != null) {
                return when (existing.state) {
                    // 单飞：READY 直接复用；QUEUED/LOADING 共享在飞装载，都只 acquire 不重复解码。
                    AssetState.READY, AssetState.QUEUED, AssetState.LOADING ->
                        existing.acquire() as AssetHandle<T>
                    // 失败/取消：槽位已释放，允许重新请求 —— 但冷却期内复用旧句柄（见 [retryCooldownMs]），
                    // 显式重试（[forceRetry]）不受冷却约束。
                    AssetState.FAILED, AssetState.CANCELLED ->
                        if (!forceRetry && coolingDown(existing, generation)) {
                            existing.acquire() as AssetHandle<T>
                        } else {
                            handles.remove(key.keyId)
                            depEdges.remove(key.keyId)
                            createAndLaunch(key, priority, generation, depIds, decoder)
                        }
                }
            }
            return createAndLaunch(key, priority, generation, depIds, decoder)
        }
    }

    /** 预取：不持有调用方引用（load 后立即 release），句柄留在表中供 trimTo 回收。 */
    fun <T : Any> prefetch(
        keys: List<AssetKey>,
        priority: LoadPriority,
        generation: Long = scope.currentGeneration,
        decoder: AssetDecoder<T>,
    ) {
        keys.forEach { key ->
            if (!handles.containsKey(key.keyId)) {
                load(key, priority, generation, emptyList(), decoder).release()
            }
        }
    }

    /**
     * 取消在飞装载并释放槽位。
     *
     * @return true = 找到并取消了非 READY 句柄；false = 不存在或已 READY（已挂载不取消）。
     * 取消后 [get] 返回 null，同键可立即重新 [load]。
     */
    fun cancel(key: AssetKey): Boolean {
        val handle = handles[key.keyId] ?: return false
        if (handle.state == AssetState.READY) return false
        handle.loaderJob?.cancel(CancellationException("AssetTable.cancel"))
        // 终态 CAS 互斥：与在飞 mount 线程的 markReady/markFailed 竞争，先到者胜。
        val cancelled = handle.markCancelled("外部取消")
        if (cancelled) {
            handle.stagingToken?.let { runCatching { staging.discard(key, it) } }
        }
        // 摘槽：本次 CAS 取消成功，或竞争终态为 FAILED/CANCELLED（释放槽位允许同键重请）。
        // READY（mount 竞争胜出）绝不摘表——已挂载句柄由 evict/换代清理，摘表会让挂载成孤儿。
        //
        // 摘表必须按**身份**删除（A-2）：并发 load 可能已在 tableLock 内把 FAILED/CANCELLED 旧槽
        // 删掉并重建为新句柄 H2（冷却过期路径），单参 remove(key) 会误删 H2——H2 随后 mount 后
        // 身份校验失败被回滚（合法重载被误判取消），极端时序下 H2 已 READY 且挂载则成孤儿。
        // 仅当槽内仍是本句柄时才摘表并清依赖边；槽已被 H2 替换时本次取消只作用于旧句柄，
        // 不得动新槽，返回 false（调用方按当前槽状态重新判定）。
        return when (handle.state) {
            AssetState.READY -> false
            else -> {
                if (handles.remove(key.keyId, handle)) {
                    depEdges.remove(key.keyId)
                    true
                } else {
                    false
                }
            }
        }
    }

    /**
     * 内存压力回收：回收**引用计数为 0** 且不在 QUEUED/LOADING 的句柄，按 FAR→MID→NEAR 顺序，
     * 累计估算字节不超过 [maxBytes]（[maxBytes] <= 0 表示全部回收无引用句柄）。
     *
     * READY 句柄回收时经 VmCommand 调 [AssetMountPort.unmount]（VM 线程改资源表）。
     * @return 实际回收句柄数。
     */
    fun trimTo(maxBytes: Long): Int {
        val candidates = handles.values.filter { h ->
            h.count == 0 && h.state != AssetState.LOADING && h.state != AssetState.QUEUED
        }
        // 回收顺序：远档 FAR → 中档 MID → 近档 NEAR（同档按 keyId 稳定，避免抖动）。
        val ordered = candidates.sortedWith(
            compareByDescending<AssetHandle<*>>({ it.priority.ordinal })
                .thenBy { it.key.keyId },
        )
        var totalBytes = candidates.sumOf { sizeEstimator(it).coerceAtLeast(0L) }
        var evicted = 0
        for (handle in ordered) {
            // maxBytes<=0：全部无引用句柄回收；否则总量仍超预算时按远→近回收。
            if (maxBytes <= 0L || totalBytes > maxBytes) {
                val size = sizeEstimator(handle).coerceAtLeast(0L)
                // evict 可能因卸载命令投递失败（邮箱满）而放弃：此时句柄仍在表、值未清，
                // 不计入回收数、不扣减预算，下一轮 trimTo 可重试（A-4）。
                if (evict(handle)) {
                    totalBytes -= size
                    evicted++
                }
            } else {
                break
            }
        }
        return evicted
    }

    /** 降档：把已登记句柄调到 [priority]（如 NEAR→FAR），之后 trimTo 优先回收。 */
    fun downgrade(key: AssetKey, priority: LoadPriority): Boolean {
        val handle = handles[key.keyId] ?: return false
        handle.priority = priority
        return true
    }

    fun get(key: AssetKey): AssetHandle<*>? = handles[key.keyId]

    /**
     * 失败冷却判定（见 [retryCooldownMs]）。
     *
     * 三条不冷却的情形：
     * - 冷却关（`retryCooldownMs <= 0`）或句柄从未记过失败时刻 ⇒ 老语义：立刻重投；
     * - **句柄属于旧代际** ⇒ 不冷却：换代会话后旧句柄的失败理由一律作废（资源根、解码器、
     *   目标池都换了一茬），复用旧句柄只会让新会话拿到一个上一代的 CANCELLED/FAILED 槽；
     * - 时钟回绕/负差（`elapsed < 0`）按「冷却已过」处理，宁可重投也不永久钉死一个坏键。
     */
    private fun coolingDown(handle: AssetHandle<*>, generation: Long): Boolean {
        if (retryCooldownMs <= 0L) return false
        if (handle.generation != generation) return false
        val failedAt = handle.failedAtMs
        if (failedAt <= 0L) return false
        val elapsed = nowMs() - failedAt
        return elapsed in 0 until retryCooldownMs
    }

    fun size(): Int = handles.size

    /**
     * Android onTrimMemory 语义的纯 JVM 映射（宿主把系统 level 透传进来）。
     * UI 隐藏及以上档位直接回收全部无引用句柄；低档位由宿主按需调 [trimTo]。
     */
    fun onTrimMemory(level: Int): Int = when {
        level >= TRIM_MEMORY_UI_HIDDEN -> trimTo(0L)
        else -> 0
    }

    private fun <T : Any> createAndLaunch(
        key: AssetKey,
        priority: LoadPriority,
        generation: Long,
        depIds: List<String>,
        decoder: AssetDecoder<T>,
    ): AssetHandle<T> {
        val handle = AssetHandle<T>(key, generation, priority, clockMs = nowMs)
        handles[key.keyId] = handle
        depEdges[key.keyId] = depIds
        val job = scope.launch(generation) { runLoad(handle, depIds, decoder) }
        if (job == null) {
            // scope 关停/代际过期：不派发，立即失败并移除槽位。
            handles.remove(key.keyId)
            depEdges.remove(key.keyId)
            handle.markFailed("EngineScope 不可用（已关闭或代际过期），未派发")
        } else {
            handle.loaderJob = job
        }
        return handle.acquire()
    }

    private suspend fun <T : Any> runLoad(
        handle: AssetHandle<T>,
        depIds: List<String>,
        decoder: AssetDecoder<T>,
    ) {
        val key = handle.key
        try {
            if (!handle.transition(AssetState.QUEUED, AssetState.LOADING)) return

            // 1. DAG 依赖先成：任一依赖失败/取消/缺失，本键失败，不进入解码。
            for (depId in depIds) {
                val dep = handles[depId]
                if (dep == null) {
                    handle.markFailed("依赖未注册：$depId")
                    return
                }
                val ok = dep.terminal.await()
                if (!ok) {
                    handle.markFailed("依赖未就绪：$depId（${dep.state}）")
                    return
                }
            }

            // 2. compute 线程读源 + 解码（协程跑在 EngineScope 注入的 JobSystem 派发器）。
            val bytes = source.read(key)
            val decoded = decoder.decode(bytes)

            // 3. 先写暂存区；此时正式挂载指针尚未改动。
            val token = staging.write(key, decoded)
            handle.stagingToken = token

            // 4a. 目标声明「离 VM 线程挂载安全」（纯宿主容器，例如位图池）⇒ 当场提交 + 挂载。
            //     为什么要有这一支（2026-12-06 审计 A-2）：VM 线程只在**执行语句**时泵邮箱，
            //     而 eraTW 绝大多数时间停在输入等待；取图请求却来自绘制期。若位图挂载只能等
            //     VM 泵，「解码完成」与「画面可见」之间就隔了一次玩家按键。判定权在端口
            //     （`mountsOffVmThread`），本表只照办，不自己猜目标能不能离线程。
            if (mountPort.mountsOffVmThread) {
                val committed = try {
                    staging.commit(key, token)
                } catch (_: Throwable) {
                    false
                }
                if (committed && mountPort.mount(key, decoded, handle.generation)) {
                    // mount 阻塞期间 cancel/换代可能已把句柄摘表并置 CANCELLED：必须「代际仍当前
                    // && 句柄仍在表中 && markReady CAS 成功」才保留挂载；否则立即按身份撤销刚挂入的
                    // 这份（F-L-01）。代际复核不能省：port 自己的 TOCTOU 闭合只覆盖 target.mount
                    // 执行期间（PlatformAssetMountPort.mount  mount 返回后即放行），mount 返回后到
                    // 本复核之间换代，旧代句柄若仍在表（未跟踪 key 的分支 b）也不得 markReady 落地（A-1）。
                    if (
                        scope.currentGeneration == handle.generation &&
                        handles[key.keyId] === handle &&
                        handle.markReady(decoded)
                    ) {
                        // 保留挂载。
                    } else {
                        rollbackMountAfterLostRace(key, handle, decoded, token, scope.currentGeneration)
                    }
                } else {
                    runCatching { staging.discard(key, token) }
                    handle.markFailed("提交或挂载失败：${key.keyId}")
                }
                return
            }

            // 4b. 其余目标（改 VM 数据面）：封成 VmCommand，由 VM 线程在语句边界应用（铁律 1/2）。
            val posted = sink.post(VmCommand { ctx ->
                val committed = try {
                    staging.commit(key, token)
                } catch (_: Throwable) {
                    false
                }
                if (committed && mountPort.mount(key, decoded, ctx.generation)) {
                    // 4b 命令体在 VM 线程执行，换代 bump 也在 VM 线程，本体内不会交错；代际复核保留
                    // 是为了与 4a 同一套「代际仍当前 + 表内身份 + markReady CAS」收口（A-1）。
                    if (
                        ctx.generation == scope.currentGeneration &&
                        handles[key.keyId] === handle &&
                        handle.markReady(decoded)
                    ) {
                        // 保留挂载。
                    } else {
                        rollbackMountAfterLostRace(key, handle, decoded, token, ctx.generation)
                    }
                } else {
                    runCatching { staging.discard(key, token) }
                    handle.markFailed("提交或挂载失败：${key.keyId}")
                }
            }, handle.generation)

            if (!posted) {
                // 邮箱关闭/背压：丢弃暂存，正式指针不动。
                runCatching { staging.discard(key, token) }
                handle.markFailed("VmCommandSink 拒绝（关闭/背压）：${key.keyId}")
                return
            }

            // 等 VM 线程命令体完成 terminal（READY/FAILED）；旧代际命令被丢弃时由 scope 取消兜底。
            handle.terminal.await()
        } catch (cancelled: CancellationException) {
            // 取消：只丢暂存产物；若已 READY（挂载完成）则正式指针保持不动。
            if (handle.state != AssetState.READY) {
                handle.stagingToken?.let { runCatching { staging.discard(key, it) } }
                handle.markCancelled("加载被取消")
            }
            throw cancelled
        } catch (failure: Throwable) {
            handle.stagingToken?.let { runCatching { staging.discard(key, it) } }
            handle.markFailed("装载异常：${failure.javaClass.simpleName}: ${failure.message ?: ""}")
        }
    }

    /**
     * mount 成功但挂载后复核失败（句柄已被 cancel/换代摘表，代际已变，或 markReady CAS 输给
     * 终态竞争）的同步回滚：按挂载身份撤销刚挂入的这一份（[mountPort.unmount] 带 expected，
     * 身份池对不匹配的旧值 no-op，不会误删同键新值），再丢暂存，最后 CAS 收口为 CANCELLED——
     * 不覆盖先到的 FAILED/CANCELLED。
     *
     * [generation] 是**清理执行代**（4a 传 `scope.currentGeneration`、4b 传 `ctx.generation`），
     * 不是句柄的装载代：补偿卸载是清理而非结果落地，与 [evict] 用当代投递同一口径。端口层对
     * 带 `expected` 身份的补偿调用豁免代际闸（见 `PlatformAssetMountPort.unmount`），即使清理代
     * 与端口当前代因装配时序短暂不一致，精确身份撤销也不会被闸挡回而留下挂载孤儿（A-1）。
     */
    private fun <T : Any> rollbackMountAfterLostRace(
        key: AssetKey,
        handle: AssetHandle<T>,
        mountedValue: T,
        token: String,
        generation: Long,
    ) {
        runCatching { mountPort.unmount(key, generation, mountedValue) }
        runCatching { staging.discard(key, token) }
        handle.markCancelled("挂载后复核失败：句柄已被取消/摘除，撤销挂载")
    }

    /**
     * 回收单个句柄。
     *
     * @return true = 已完成摘表/清值（[trimTo] 计入回收数）；false = 本次未提交：
     *   并发重复驱逐的身份 CAS 败者（A-3），或 READY 卸载命令投递失败（邮箱满/关闭，A-4）——
     *   后者句柄与值原样保留，等下一次 [trimTo] 重试，绝不「已摘表清值但卸载命令丢失」。
     */
    private fun evict(handle: AssetHandle<*>): Boolean {
        val key = handle.key
        val wasReady = handle.state == AssetState.READY
        // 卸载身份：必须在 clearValue 前、句柄仍 READY 时捕获；READY 的 peek() 必非 null。
        // 旧 unmount 命令晚到时 target 只在身份匹配时回收，不会误删同键已替换的新挂载（F-L-02）。
        val expected = if (wasReady) handle.peek() else null
        if (wasReady) {
            // 卸载同样走 VmCommand：VM 线程在语句边界改资源表。
            //
            // 代际取**提交这一刻的当代**，不是句柄自己的代际：卸载是**清理**，不是「结果落地」。
            // 用句柄代际会让「换代瞬间的 trimTo」永远送不到挂载池——`VmMailbox.drain` 拿
            // `envelope.generation != ctx.generation` 一律丢弃，于是 `SceneAssets.onGenerationChanged`
            // 的 `trimTo(0)` 把句柄清空了、挂载池里的 Bitmap 却一个都没卸（强引用 + 从不 recycle，
            // 每换一次场景就多留一批再也不会被同键覆盖的图，长游玩下就是 native 内存单增）。
            //
            // A-4：**先投递、post 成功后才提交摘表**。邮箱满（ring.offer=false）时卸载命令未入队，
            // 句柄仍在表、value 未清，下一轮 trimTo 可重试；旧实现先摘表清值再忽略 post 返回值，
            // 邮箱满时卸载永久丢失且无句柄可再 evict，池内位图强引用永不 recycle。
            val posted = sink.post(
                VmCommand { ctx -> mountPort.unmount(key, ctx.generation, expected) },
                scope.currentGeneration,
            )
            if (!posted) return false
        }
        // A-3：身份 CAS 摘表。并发重复驱逐（trimTo 快照后两个 evict 同一句柄）或同键重建时，
        // 只有槽内仍是本句柄的驱逐者继续；败者直接返回，杜绝「先 clearValue 导致后到者
        // peek()=null、再投 null 身份 unmount」经 IdentityMountPool 的 null 兜底回收同键新值。
        if (!handles.remove(key.keyId, handle)) return false
        depEdges.remove(key.keyId)
        handle.clearValue()
        // 仅未提交（FAILED/CANCELLED/在途）的暂存产物需要丢弃；READY 已 commit，
        // 其暂存令牌指向的产物可能已被 rename 为正式文件，绝不能在这里误删。
        if (!wasReady) {
            handle.stagingToken?.let { runCatching { staging.discard(key, it) } }
        }
        return true
    }

    /**
     * DFS 环检测：在既有依赖边 [depEdges] 上叠加本次候选边 `startId -> candidateDeps`。
     * @return 检测到的环路径（首尾重复）；无环返回 null。
     */
    private fun findCycle(startId: String, candidateDeps: List<String>): List<String>? {
        val adj = HashMap<String, List<String>>()
        depEdges.forEach { (k, v) -> adj[k] = v }
        adj[startId] = candidateDeps

        val color = HashMap<String, Int>() // 0=未访问 1=在栈中 2=已完成
        val stack = ArrayDeque<String>()

        fun dfs(node: String): List<String>? {
            color[node] = 1
            stack.addLast(node)
            for (dep in adj[node].orEmpty()) {
                when (color[dep] ?: 0) {
                    1 -> {
                        val idx = stack.indexOf(dep)
                        return if (idx >= 0) {
                            stack.subList(idx, stack.size).toList() + dep
                        } else {
                            listOf(dep, node, dep)
                        }
                    }
                    0 -> dfs(dep)?.let { return it }
                }
            }
            stack.removeLast()
            color[node] = 2
            return null
        }
        return dfs(startId)
    }

    companion object {
        // 与 Android ComponentCallbacks2 同名常量的纯 JVM 映射（core-async 不引 android.*）。
        const val TRIM_MEMORY_RUNNING_LOW: Int = 10
        const val TRIM_MEMORY_UI_HIDDEN: Int = 20
        const val TRIM_MEMORY_BACKGROUND: Int = 40
        const val TRIM_MEMORY_MODERATE: Int = 60
        const val TRIM_MEMORY_COMPLETE: Int = 80

        /**
         * 失败句柄的缺省重投冷却（毫秒）。
         *
         * 5 s 的来历：渲染侧 `frameOf` 每帧问一次（60 fps ⇒ 每 16 ms 一次），冷却前该键
         * 每帧都会删槽重投一个注定失败的装载（读盘 + 解码 + 异常 + 诊断行）。5 s 内只重试
         * 一次，既不再刷屏，也让「资源晚到（首启解包中、玩家刚导入资源包）」能在几秒内自愈。
         */
        const val DEFAULT_RETRY_COOLDOWN_MS: Long = 5_000L
    }
}
