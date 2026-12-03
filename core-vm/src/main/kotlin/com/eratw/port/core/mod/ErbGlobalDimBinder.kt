package com.eratw.port.core.mod

import com.eratw.port.core.patch.DeclarationSnapshot
import com.eratw.port.core.vars.DimSpec

/**
 * 无前缀变量段（MOD-OWN-1 B）的装配期消费者：把 manifest `globalDims` 的声明真正
 * declare 进 VariableStore，使 ERB 侧按裸名（无前缀）读写。
 *
 * ## 为什么需要它（断链证据）
 *
 * core/save/FileSystemOps.kt:920-926 的 KDoc 原文承认：mod manifest 声明的 #DIM GLOBAL
 * 只落在 DeclarationRegistry（ModDeclarationAdapter → ModuleDescriptor → DeclarationSnapshot），
 * 今天没有任何生产消费者把它 declare 进 VariableStore，故 ERB 永远看不到作者声明的变量。
 * 本类就是补上这一截：只做搬运，不做第二套校验。
 *
 * ## 语义边界（为什么这里一行判定都不写）
 *
 *  1. 冲突已在声明期判死：空名、与内置变量命名空间冲突、Global 与 Global 跨包同名，
 *     一律由 DeclarationRegistry.kt:537-573 的 DeclarationConflict 在 freeze 前拦下；
 *     与系统变量重名、同名用户变量重复定义，由 VariableStore.declareUserVar 自己抛
 *     CodeEE（VariableStore.kt:2709 / :2736）。本类重复判即造第二权威。
 *  2. 冲突 fail-closed、不静默遮蔽：单条 spec 声明失败（典型：ERB 语料已自行 #DIM 了同名
 *     变量，或与系统变量撞名）时，本包整体拒载 —— 每条失败上屏一行 [pkg][ERROR][mod.erb]，
 *     随后 [bind] 抛 IllegalArgumentException 由 install 入账（active=false）。
 *     理由：半残声明（一部分变量生效、一部分落到别人名下）比拒载更坏；静默降级会让作者
 *     的裸名读写悄悄绑到 ERB 自己的同名变量上，正是「不许静默遮蔽」。别家 mod 不受影响
 *     （install 逐 mod try/catch）——这一点与 ERB 补丁链（GameSession.kt:1308-1327 逐条
 *     runCatching 继续）刻意不同：补丁链是宿主策略、本项是作者声明域，两类冲突判性不同。
 *  3. 不可撤销：VariableStore 没有 undeclare，用户变量与 ERB #DIM 同生命周期；
 *     因此重装同包必须幂等（已声明过的 key 跳过、不重复声明、不重复上屏）。
 *
 * ## 零运行期开销（红线）
 *
 * 只在 install 装配段被调用一次；无声明或未接线时宿主根本不构造本类（见 ModRuntimeHost
 * 的装配缝），执行期没有任何分支查这张表。一个会话一份，无静态可变全局。
 */
internal class ErbGlobalDimBinder(
    /** packageId 到声明序（归一名 到 规格）：由 DeclarationSnapshot.globalDims 按包分组得出。 */
    private val byPackage: Map<String, List<Pair<String, DimSpec>>>,
    private val logSink: (String) -> Unit,
) {
    /** 生产构造：声明表来自装载期冻结快照（插入序即装载序）。 */
    constructor(snapshot: DeclarationSnapshot, logSink: (String) -> Unit) : this(
        byPackage = snapshot.globalDims.entries.groupBy(
            keySelector = { it.value.packageId },
            valueTransform = { it.key to it.value.spec },
        ),
        logSink = logSink,
    )

    /** 已成功声明的（包 到 归一名集）：重装幂等，且不必回头再问 VariableStore。 */
    private val declared = HashMap<String, MutableSet<String>>()

    /** 本包有声明吗（装配侧判要不要进这条路用；无声明 = 纯布尔、零分配）。 */
    fun hasDeclarations(packageId: String): Boolean = !byPackage[packageId].isNullOrEmpty()

    /**
     * 声明 [packageId] 声明的全部全局变量，返回本次真正声明成功的条数。
     *
     * 调用点必须在 VM 起跑之前（VariableStore.kt:2698-2705 的执行期冻结不变式：声明晚于
     * 求值会让 VarRef 站点的 nameScoped 缓存读到错误作用域）。
     *
     * @param declare 目标注册面（生产 = { spec -> store.declareUserVar(spec) }）。
     * @return 本次真正声明成功的条数。
     * @throws IllegalArgumentException 本包有任何一条声明失败（全部条目都会先被尝试，
     *   逐条失败原因已上屏，最后一次性抛）；失败条目不记成已声明，下次 install 只重试它们。
     */
    fun bind(packageId: String, declare: (DimSpec) -> Unit): Int {
        val entries = byPackage[packageId] ?: return 0
        val done = declared.getOrPut(packageId) { LinkedHashSet() }
        val failed = ArrayList<String>()
        var count = 0
        for ((key, spec) in entries) {
            if (!done.add(key)) continue // 幂等：同包重装不重复声明、不重复上屏
            runCatching { declare(spec) }.fold(
                onSuccess = {
                    count++
                    logSink(
                        "[$packageId][mod.erb] global-dim declared name=" + spec.name +
                            " dims=" + spec.dims.toList() + " saved=" + spec.isSavedata,
                    )
                },
                onFailure = { t ->
                    // 不记成已声明：失败条目下次 install 再试（自愈），失败原因必须上屏。
                    done.remove(key)
                    failed += spec.name
                    logSink(
                        "[$packageId][ERROR][mod.erb] global-dim 声明失败 name=" + spec.name +
                            " cause=" + t.javaClass.simpleName + ":" + t.message,
                    )
                },
            )
        }
        require(failed.isEmpty()) {
            "[$packageId] global-dim 声明失败 " + failed.size + " 条：" + failed +
                "（本包装配 fail-closed；已声明 " + count + " 条不回滚，VariableStore 无 undeclare）"
        }
        return count
    }
}

/**
 * install 内 onLoad 之前调用的装配缝：把本包 manifest 声明的全局变量落进
 * [ModRuntimeHost.erbGlobalDimDeclarer] 指定的注册面（生产 = VariableStore.declareUserVar）。
 *
 * 未接线（注册面 null）、快照里没有任何 globalDims、或本包没声明时都直接返回 —— 关态不建表、
 * 不查表、零开销，与加本缝之前逐位等价。
 *
 * 文件级函数而非宿主成员：宿主类内函数数已抵 detekt TooManyFunctions 阈值（同
 * [adoptGameStateWrite] 等既有分流口径）。
 */
internal fun adoptErbGlobalDims(host: ModRuntimeHost, packageId: String) {
    val declarer = host.erbGlobalDimDeclarer
    val binder = host.erbGlobalDimBinder
    if (declarer != null && binder != null && binder.hasDeclarations(packageId)) {
        binder.bind(packageId, declarer)
    }
}
