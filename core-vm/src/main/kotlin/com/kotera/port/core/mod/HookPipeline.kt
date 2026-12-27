package com.kotera.port.core.mod

import com.kotera.port.core.diag.DiagnosticDomain
import com.kotera.port.core.diag.DiagnosticOutcome
import com.kotera.port.core.diag.RuntimeDiagnostics
import com.kotera.port.core.patch.DeclaredHook
import com.kotera.port.core.patch.HookPhase
import com.kotera.port.modapi.HookContext
import com.kotera.port.modapi.HookHandler
import com.kotera.port.modapi.HookRegistration
import com.kotera.port.modapi.HookResult
import com.kotera.port.modapi.ModCallArg
import com.kotera.port.modapi.ModValue
import com.kotera.port.modapi.Registration
import com.kotera.port.core.host.TextCase
import com.kotera.port.modapi.HookPhase as ModHookPhase

/**
 * 函数 Hook 执行引擎（§20.1，ABI-9 Candidate；纯 JVM，无静态可变全局）。
 *
 * ## 执行序
 *
 * ```
 * dispatch 目标（Override 胜者 ?: 原函数）
 *   ├── Prefix hooks（priority 升序 + 声明序）
 *   ├── 目标函数体（skipOriginal 时跳过）
 *   └── Postfix hooks（priority 升序 + 声明序）
 * ```
 *
 * 槽声明来自声明事务快照（[DeclaredHook]，链接序即声明序）；运行期 [bind] 只把处理器
 * 绑到已声明槽，未声明 = 拒绝（fail-closed，不在运行期改 dispatch 结构）。
 *
 * ## 结果协议
 *
 * - [HookResult.Continue]：继续；
 * - [HookResult.Replace]：立即以该值返回，跳过原函数与其余 hook（含 Postfix）；
 * - [HookResult.SkipOriginal]：跳过原函数体，Postfix 照常执行（Postfix 里无意义，按 Continue 处理）。
 *
 * ## 失败隔离（§18.4）
 *
 * 单个处理器抛异常 = 记入 [HookOutcome.failures]、跳过该处理器，原函数与其余处理器继续。
 * 原函数抛异常时：只跑声明了 `runOnFailure` 的 Postfix（其返回值被丢弃），随后原异常照常
 * 抛给调用方——引擎不吞原函数异常。
 *
 * ## 处理器失败后的槽撤销（§18.4 追加，`continueOnHandlerFailure=false`）
 *
 * 缺省 `continueOnHandlerFailure=true` = 与本节之外的历史行为逐位一致：处理器抛异常只记失败、
 * 继续跑后续处理器，槽保持绑定。声明 `false` 的槽**首次**处理器异常后撤销：记一条
 * `HANDLER_THREW_SLOT_RETIRED` 诊断（只记一次，不随每次派发重复），此后派发不再进入该槽。
 * 撤销是槽级状态：[isSlotRetired] 可查，不影响同包其它槽、不影响同目标另一相位，也不影响
 * 其它包；同一槽重新 [bind] 会解除撤销。它与 `runOnFailure` 是两根独立的轴（后者管被 hook 的
 * 函数抛错时本 hook 是否仍执行）。
 *
 * ## 修改权限
 *
 * 未声明 `mayMutateArgs` 的 hook 拿到实参副本（改不回流）；声明了的直接拿实参数组。
 * 未声明 `mayMutateReturn` 的 Postfix 对 `returnValue` 的修改被忽略（读取不受限）。
 *
 * ## 旁路
 *
 * 无声明槽或无已绑定处理器时，[dispatch] 直接调用原函数并原样返回（golden 零变化）。
 *
 * ## selector 展开（CONTRACT-HOOKGLOB1）
 *
 * 槽表仍在**装配期**定型：[of] 把展开全部委托给 [HookTargetExpansion]，本类只把展开行映射成
 * [HookSlot]，运行期派发仍是 O(1) 查表、**不做任何逐调用匹配**。含通配符的声明在展开后每个命中
 * 键各占一行槽，全部共享同一条声明的相位/优先级/声明序与权限位；[HookSlot.declaredTargetKey]
 * 保留原始声明串（精确键时与 [HookSlot.targetKey] 相等），供只读投影用 [declaredTargetKeyOf] 反查。
 */
class HookPipeline private constructor(
    private val slotsByTarget: Map<String, List<HookSlot>>,
    private val diagnostics: RuntimeDiagnostics? = null,
    maxDepth: Int = DEFAULT_HOOK_MAX_DEPTH,
    /**
     * 绑定期 selector 展开用的**同一 universe**（契约 S10）：[of] 在装配期把宿主目录按 S2 归一
     * （逐键 trim + 大写、空串剔除）并排成字典序后定格在这里，与 [HookTargetExpansion] 消费的
     * 是同一份输入的同一口径（防宿主那侧集合事后被原地改）。为 null = 根本没注入目录（与 S9 同
     * 一条边界）：此时 [bindSelector] 一律按「零命中」判，也只报 selector 声明缺失。
     */
    internal val selectorCatalog: List<String>? = null,
    /**
     * 声明了 `allowEmpty` 的 selector（S4/S10）：零命中绑定据此答 no-op [Registration] 而不是抛。
     * 只记**声明**（包 + 相位 + 归一 selector），不随展开结果增减——零命中声明在槽表里没有痕迹，
     * 这是 binder 唯一还需要知道的装配期知识。
     */
    internal val emptySelectorClaims: Set<SelectorClaim> = emptySet(),
) {
    private data class BindingKey(val targetKey: String, val phase: HookPhase, val packageId: String)

    /**
     * 派发深度守卫（缺省 [DEFAULT_HOOK_MAX_DEPTH] 层）：处理器里的 ERB 再次触发 hook 派发时，
     * 这里数层数。越界先记一条 [REASON_DEPTH_EXCEEDED] 诊断再抛 [DispatchDepthExceededException]，
     * 由 [dispatch] 抛给调用点（失败隔离不吞它，见 [handleHandlerFailure]）。
     *
     * 计数器挂在实例上（不是静态全局），ADR-003 单线程口径下无需加锁。
     */
    private val depthGuard = DispatchDepthGuard(maxDepth, "hook")

    /**
     * 会话级耗时账本（§18.5 诊断面扩展，RT2 P1 耗时归因）：装配侧装上后，每次处理器调用记一笔
     * `hook.<TARGETKEY>.PREFIX|POSTFIX`。为 null（缺省）时零开销直调 —— golden 与既有派发语义
     * 逐位不变。
     */
    internal var timingLedger: ModTimingLedger? = null

    /** [timingLedger] 的公开读写面（装配侧跨模块赋值；语义同 KDoc 上一条）。 */
    var timing: ModTimingLedger?
        get() = timingLedger
        set(value) {
            timingLedger = value
        }

    /**
     * 会话级单次耗时预算（§18.5 阈值诊断）：装配侧装上后，每次处理器调用按
     * `hook.<TARGETKEY>.PREFIX|POSTFIX` 计时，越 [ModHandlerBudget.thresholdNanos] 记一条诊断
     * 并计数；不中断、不改返回值。为 null（缺省）时零开销直调 —— 与既有派发逐位不变。
     */
    internal var handlerBudget: ModHandlerBudget? = null

    private val handlers = HashMap<BindingKey, HookHandler>()

    /** 已撤销的槽（`continueOnHandlerFailure=false` 的槽首次处理器异常后进入；重新 bind 移出）。 */
    private val retiredSlots = LinkedHashSet<BindingKey>()

    /**
     * 已撤销槽数（只读；见类 KDoc「处理器失败后的槽撤销」）。
     *
     * 用属性而非成员函数：本类成员函数数已抵 detekt TooManyFunctions 阈值（与
     * `EventRecordTable.knownEventKeysSnapshot` 的「不为读数新增函数」同一口径）；
     * 形状与台架镜像 `RecordingHooks.retiredSlotCount`（val）对齐。
     */
    val retiredSlotCount: Int get() = retiredSlots.size

    /**
     * 诊断只读：本包当前绑定数与已退槽数（`[0]` = 绑定，`[1]` = 退槽）。
     *
     * 合成一个函数返回两计数，是为了不把成员函数数推过 detekt `TooManyFunctions` 阈值；
     * 两遍小表遍历只累加，不构造快照、不改注册面。未知包返回 `[0, 0]`。
     */
    internal fun bindingCountsOf(packageId: String): IntArray {
        var bound = 0
        for (key in handlers.keys) {
            if (key.packageId == packageId) bound++
        }
        var retired = 0
        for (key in retiredSlots) {
            if (key.packageId == packageId) retired++
        }
        return intArrayOf(bound, retired)
    }

    /**
     * 某槽是否已被撤销（槽级只读查询）。撤销只影响本槽绑定：同包其它槽、同目标另一相位、
     * 其它包都不受影响；同一槽重新 [bind] 会解除撤销。
     */
    fun isSlotRetired(targetKey: String, phase: ModHookPhase, packageId: String): Boolean =
        BindingKey(canonical(targetKey), toEnginePhase(phase), packageId) in retiredSlots

    /**
     * 只读反查：该 [targetKey] 上 [packageId] 的 [phase] 槽**由哪条原声明展开而来**
     * （返回 [HookSlot.declaredTargetKey]；精确键声明 = 归一后的函数键，selector 声明 = 作者原文）。
     *
     * 用途 = 只读投影面（mod-api `HookApi.registrations` 的引擎侧单源，契约 S11 的
     * `declaredTargetKey` 字段）：展开后一个键一行，作者面需要能看出「这行槽来自哪条声明」。
     * 与 [slotsOf] 同源同归一（键 trim + 大写 ROOT），不建登记表、不改槽表。
     *
     * @return 原声明串；该键上没有这一「包 × 相位」的槽时返回 null（未声明 / 拼错键）
     */
    fun declaredTargetKeyOf(targetKey: String, phase: HookPhase, packageId: String): String? =
        slotsOf(targetKey).firstOrNull { it.phase == phase && it.packageId == packageId }?.declaredTargetKey

    /** 该函数键是否有声明的 hook 槽（大写归一）。 */
    fun hasHooks(targetKey: String): Boolean = slotsOf(targetKey).isNotEmpty()

    /** 该函数键的全部槽（确定性序：priority 升序 + 声明序）。 */
    fun slotsOf(targetKey: String): List<HookSlot> =
        slotsByTarget[canonical(targetKey)].orEmpty()

    /**
     * 只读投影：全部已声明槽的快照，序 = functionKey 字典序 → priority 升序 → 声明序
     * （mod-api `HookApi.registrations` 的引擎侧单源）。
     *
     * 单源投影：直接拍平 [slotsByTarget] 槽表再按全序重排，**不另建登记表**；每目标内本就是
     * priority 升序 + 声明序（[of] 的排序点），全序只是把「同一函数内」扩到跨函数键。
     * 声明了但未绑定处理器的槽同样在投影里（它占执行序位置，[bind] 不改槽表）。
     * 返回独立列表，改它不影响槽表与派发。
     */
    fun registrations(): List<HookRegistration> =
        slotsByTarget.values
            .flatten()
            .sortedWith(compareBy({ it.targetKey }, { it.priority }, { it.order }))
            .map { slot ->
                HookRegistration(
                    functionKey = slot.targetKey,
                    kind = toModPhase(slot.phase),
                    priority = slot.priority,
                    packageId = slot.packageId,
                    // S11：逐槽带原始声明串（精确键 == 归一函数键；selector 声明 = 作者原文）。
                    declaredTargetKey = slot.declaredTargetKey,
                )
            }

    /**
     * 把处理器绑定到已声明槽。同一槽重复绑定 = 拒绝。
     *
     * @throws IllegalArgumentException 槽未声明或重复绑定
     */
    fun bind(
        targetKey: String,
        phase: ModHookPhase,
        packageId: String,
        handler: HookHandler,
    ): Registration {
        val enginePhase = toEnginePhase(phase)
        val slot = slotsOf(targetKey).firstOrNull {
            it.phase == enginePhase && it.packageId == packageId
        } ?: run {
            recordHook(
                targetKey = canonical(targetKey),
                packageId = packageId,
                outcome = DiagnosticOutcome.REJECTED,
                reasonCode = "UNREGISTERED_SLOT",
                detailText = "phase=$phase",
            )
            throw IllegalArgumentException(
                "hook 槽未声明：${canonical(targetKey)}/$phase/$packageId（先经 Manifest 声明）",
            )
        }
        val key = BindingKey(slot.targetKey, enginePhase, packageId)
        require(key !in handlers) { "hook 处理器重复绑定：${slot.targetKey}/$phase/$packageId" }
        handlers[key] = handler
        // 重新绑定 = 该槽重新进入可用状态（撤销只影响上一次绑定，不跨注册残留）。
        retiredSlots.remove(key)
        return object : Registration {
            override fun unregister() {
                handlers.remove(key)
                // 解绑即撤销槽状态：退槽是「上一次绑定」的状态，注册注销后不得残留读数与派发旁路
                // （否则卸载收口后 retiredHooks 恒非零、isSlotRetired 对已注销槽说谎）。
                retiredSlots.remove(key)
            }
        }
    }

    /**
     * 执行一次带 hook 的调用。[original] 是 dispatch 解析出的目标函数体。
     *
     * 无槽/无绑定 = 直接调用 [original]（完全旁路）。任何处理器失败都被隔离进
     * [HookOutcome.failures]；原函数异常不被吞。
     *
     * `TooGenericExceptionCaught`：处理器是**第三方 mod 代码**，没有可枚举的异常类型；
     * `Exception` 已是「能安全降级成一条 HANDLER_THREW 诊断」的最窄类型（`Error` 不在此列，
     * 见 [handleHandlerFailure] 的 KDoc）。
     */
    @Suppress("TooGenericExceptionCaught")
    fun dispatch(
        targetKey: String,
        args: Array<ModCallArg>,
        declaredArity: Int? = null,
        original: () -> ModValue?,
    ): HookOutcome = depthGuard.enter(
        onExceeded = {
            diagnostics?.record(
                day = null,
                phase = null,
                domain = DiagnosticDomain.HOOK,
                packageId = null,
                key = targetKey,
                outcome = DiagnosticOutcome.FAILED,
                reasonCode = REASON_DEPTH_EXCEEDED,
                detail = { "depth=" + depthGuard.depth + " maxDepth=" + depthGuard.maxDepth },
            )
            throw depthGuard.exceeded()
        },
    ) {
        val arity = declaredArity ?: args.size
        val slots = slotsOf(targetKey)
        if (slots.isEmpty()) {
            return HookOutcome(original(), originalRan = true, replaced = false, failures = emptyList())
        }
        val bound = ArrayList<Pair<HookSlot, HookHandler>>(slots.size)
        for (slot in slots) {
            val key = BindingKey(slot.targetKey, slot.phase, slot.packageId)
            if (key in retiredSlots) continue
            val handler = handlers[key] ?: continue
            bound += slot to handler
        }
        if (bound.isEmpty()) {
            return HookOutcome(original(), originalRan = true, replaced = false, failures = emptyList())
        }

        val failures = ArrayList<HookFailure>()

        // ---- Prefix ----
        var skipOriginal = false
        for ((slot, handler) in bound) {
            if (slot.phase != HookPhase.PREFIX) continue
            val context = HookContext(
                packageId = slot.packageId,
                targetKey = slot.targetKey,
                phase = ModHookPhase.PREFIX,
                args = isolatedArgs(slot, args),
                declaredArity = arity,
                returnValue = null,
            )
            try {
                val result = invokeHandler(slot, handler, context, handlerBudget, timingLedger)
                recordHook(slot.targetKey, slot.packageId, DiagnosticOutcome.OK, "OK")
                when (result) {
                    HookResult.Continue -> Unit
                    is HookResult.Replace -> return HookOutcome(
                        returnValue = result.value,
                        originalRan = false,
                        replaced = true,
                        failures = failures,
                    )
                    HookResult.SkipOriginal -> skipOriginal = true
                }
            } catch (t: Exception) {
                handleHandlerFailure(slot, t, failures)
            }
        }

        // ---- 原函数 ----
        var returnValue: ModValue? = null
        var originalRan = false
        if (!skipOriginal) {
            try {
                returnValue = original()
                originalRan = true
            } catch (t: Exception) {
                runFailurePostfix(bound, args, failures, arity)
                throw t
            }
        }

        // ---- Postfix ----
        var current = returnValue
        var replaced = false
        for ((slot, handler) in bound) {
            if (slot.phase != HookPhase.POSTFIX) continue
            val context = HookContext(
                packageId = slot.packageId,
                targetKey = slot.targetKey,
                phase = ModHookPhase.POSTFIX,
                args = isolatedArgs(slot, args),
                declaredArity = arity,
                returnValue = current,
            )
            try {
                val result = invokeHandler(slot, handler, context, handlerBudget, timingLedger)
                recordHook(slot.targetKey, slot.packageId, DiagnosticOutcome.OK, "OK")
                when (result) {
                    HookResult.Continue -> if (slot.mayMutateReturn) current = context.returnValue
                    is HookResult.Replace -> {
                        current = result.value
                        replaced = true
                        break
                    }
                    HookResult.SkipOriginal -> Unit
                }
            } catch (t: Exception) {
                handleHandlerFailure(slot, t, failures)
            }
        }
        return HookOutcome(current, originalRan, replaced, failures)
    }

    /** 原函数抛错后补跑的失败后缀；口径与 [dispatch] 同一套（含 `Exception` 的收窄理由）。 */
    @Suppress("TooGenericExceptionCaught")
    private fun runFailurePostfix(
        bound: List<Pair<HookSlot, HookHandler>>,
        args: Array<ModCallArg>,
        failures: MutableList<HookFailure>,
        declaredArity: Int? = null,
    ) {
        val arity = declaredArity ?: args.size
        for ((slot, handler) in bound) {
            if (slot.phase != HookPhase.POSTFIX || !slot.runOnFailure) continue
            if (BindingKey(slot.targetKey, slot.phase, slot.packageId) in retiredSlots) continue
            val context = HookContext(
                packageId = slot.packageId,
                targetKey = slot.targetKey,
                phase = ModHookPhase.POSTFIX,
                args = isolatedArgs(slot, args),
                declaredArity = arity,
                returnValue = null,
            )
            try {
                invokeHandler(slot, handler, context, handlerBudget, timingLedger)
                recordHook(slot.targetKey, slot.packageId, DiagnosticOutcome.OK, "OK")
            } catch (t: Exception) {
                handleHandlerFailure(slot, t, failures)
            }
        }
    }

    /**
     * 处理器异常的统一收尾：记失败 + 记一条 `HANDLER_THREW` 诊断；声明
     * `continueOnHandlerFailure=false` 的槽在此撤销，撤销本身只记一条诊断（不随派发重复刷）。
     *
     * **只接 [Exception]**（四处 catch 同口径）：`OutOfMemoryError` / `StackOverflowError` /
     * `AssertionError` 这类 VM 级 Error 不能降级成「某个处理器抛异常」继续跑——此时状态可能
     * 已经损坏，继续执行只会把一次可诊断的崩溃变成不可解释的数据错乱。旧实现 catch
     * `Throwable` 与 [ModHandlerBudget]「异常原样抛」的 KDoc 直接矛盾，这里收窄到 Exception。
     */
    private fun handleHandlerFailure(
        slot: HookSlot,
        cause: Exception,
        failures: MutableList<HookFailure>,
    ) {
        // 深度越界不是「某个处理器坏了」，而是调用链本身失控：原样抛出、不进失败清单，
        // 也不撤销槽（槽没坏，坏的是递归）。记录已由 dispatch 的越界回调落过。
        if (cause is DispatchDepthExceededException) throw cause
        failures += HookFailure(slot.packageId, slot.targetKey, slot.phase, cause)
        recordHook(slot.targetKey, slot.packageId, DiagnosticOutcome.FAILED, "HANDLER_THREW", cause = cause)
        if (slot.continueOnHandlerFailure) return
        val key = BindingKey(slot.targetKey, slot.phase, slot.packageId)
        if (!retiredSlots.add(key)) return
        // 撤销即解绑：本次绑定作废，同槽重新 bind 因而能成功（新绑定 = 恢复可用）。
        handlers.remove(key)
        recordHook(
            targetKey = slot.targetKey,
            packageId = slot.packageId,
            outcome = DiagnosticOutcome.REJECTED,
            reasonCode = "HANDLER_THREW_SLOT_RETIRED",
            detailText = "处理器首次抛异常，槽已撤销（continueOnHandlerFailure=false，后续派发不再进入）",
        )
    }

    /** 写一条 HOOK 诊断；null diagnostics 直接旁路，不构造 detail。 */
    private fun recordHook(
        targetKey: String,
        packageId: String,
        outcome: DiagnosticOutcome,
        reasonCode: String,
        cause: Throwable? = null,
        detailText: String? = null,
    ) {
        val diagnostics = diagnostics ?: return
        val detail = detailText ?: cause?.let { exceptionName(it) }
        if (detail == null) {
            diagnostics.record(
                day = null,
                phase = null,
                domain = DiagnosticDomain.HOOK,
                packageId = packageId,
                key = targetKey,
                outcome = outcome,
                reasonCode = reasonCode,
            )
        } else {
            diagnostics.record(
                day = null,
                phase = null,
                domain = DiagnosticDomain.HOOK,
                packageId = packageId,
                key = targetKey,
                outcome = outcome,
                reasonCode = reasonCode,
                detail = { detail },
            )
        }
    }

    /**
     * 一条 hook 槽（确定性序：priority 升序 + 声明序）。
     *
     * [declaredTargetKey] = 该槽由**哪一条原声明**展开而来（契约 S11）：精确键声明时与 [targetKey]
     * 逐位相同，selector 声明时是作者写在 manifest 里的原文（大小写/空白未归一）。缺省值 = [targetKey]，
     * 因此构造点少给一个实参时行为与引入该字段前逐位一致；语义字段（相位/优先级/权限位）一个都没变。
     */
    data class HookSlot(
        val targetKey: String,
        val packageId: String,
        val phase: HookPhase,
        val priority: Int,
        val order: Int,
        val mayMutateArgs: Boolean,
        val mayMutateReturn: Boolean,
        val runOnFailure: Boolean,
        val continueOnHandlerFailure: Boolean,
        val declaredTargetKey: String = targetKey,
    )

    /** 一个处理器的失败记录（PackageId 归属，供降级报告）。 */
    class HookFailure(
        val packageId: String,
        val targetKey: String,
        val phase: HookPhase,
        val cause: Throwable,
    )

    /** 一次带 hook 调用的终局。 */
    class HookOutcome(
        val returnValue: ModValue?,
        val originalRan: Boolean,
        val replaced: Boolean,
        val failures: List<HookFailure>,
    )

    companion object {
        /** 缺省派发深度上界（32 层；正常 mod 嵌套个位数，触到它只会是自家调用链递归）。 */
        const val DEFAULT_HOOK_MAX_DEPTH: Int = DispatchDepthGuard.DEFAULT_MAX_DEPTH

        /** 深度越界诊断的原因码（与 [DispatchDepthGuard.REASON_DEPTH_EXCEEDED] 同源）。 */
        const val REASON_DEPTH_EXCEEDED: String = DispatchDepthGuard.REASON_DEPTH_EXCEEDED

        /**
         * 从声明事务快照的 hook 声明构建（链接序 = 声明序）。
         *
         * 槽表在**这里**（装配期）定型：精确键声明原样一行，含通配符（`*` / `?`）的 selector 声明
         * 按 [universe] 展开成每个命中键一行，全部委托 [HookTargetExpansion.expand]（不复制它的
         * 排序/分组/冲突判定）。返回的槽表键已按字典序、键内已按 `priority` 升序 → 声明序排好，
         * 本函数不再重排、不再丢 [HookSlot.declaredTargetKey]。
         *
         * **失败形态（S8/S9）**：展开期的 [HookDeclarationException] **原样上抛**，绝不 catch 成警告
         * 或空表——装配期失败 = 启动失败。selector 声明要求 [universe] 先就位：为 null 或空集时
         * selector 一律抛（fail-closed），精确键声明不消费 [universe]、行为与引入 selector 前逐位一致。
         *
         * @param maxDepth 派发深度上界（缺省 [DEFAULT_HOOK_MAX_DEPTH]；单测给小子即可验越界）
         * @param universe 可 hook 函数键目录（宿主 `knownFunctionKeys`：函数键 ∪ 事件键）；只在
         *   selector 展开时消费。**时序契约**：调用方必须在本函数求值前灌好它——selector 声明与
         *   目录缺席同时成立即抛，不存在「先建空槽表、后补展开」的路径
         * @throws HookDeclarationException selector 展开失败（缺目录 / 命中不足或超限 / 同包槽冲突）
         */
        fun of(
            declarations: List<DeclaredHook>,
            diagnostics: RuntimeDiagnostics? = null,
            maxDepth: Int = DEFAULT_HOOK_MAX_DEPTH,
            universe: Set<String>? = null,
        ): HookPipeline {
            // 空声明 = 零额外分配：不建展开累加器、不碰 universe（与引入 selector 前同一条旁路）。
            if (declarations.isEmpty()) return HookPipeline(emptyMap(), diagnostics, maxDepth)
            val expansion = HookTargetExpansion.expand(
                declarations = declarations,
                universe = universe,
                maxMatches = HookTargetExpansion.DEFAULT_MAX_MATCHES,
                diagnostics = diagnostics,
            )
            val grouped = LinkedHashMap<String, List<HookSlot>>(expansion.slotsByTarget.size)
            for ((targetKey, rows) in expansion.slotsByTarget) {
                grouped[targetKey] = rows.map { it.toHookSlot() }
            }
            return HookPipeline(
                slotsByTarget = grouped,
                diagnostics = diagnostics,
                maxDepth = maxDepth,
                selectorCatalog = selectorCatalogOf(universe),
                emptySelectorClaims = emptySelectorClaimsOf(declarations),
            )
        }

        private fun canonical(key: String): String = TextCase.upper(key.trim())

        internal fun toEnginePhase(phase: ModHookPhase): HookPhase = when (phase) {
            ModHookPhase.PREFIX -> HookPhase.PREFIX
            ModHookPhase.POSTFIX -> HookPhase.POSTFIX
        }

        /** [toEnginePhase] 的反向映射（[registrations] 投影槽相位回 mod-api 枚举）。 */
        private fun toModPhase(phase: HookPhase): ModHookPhase = when (phase) {
            HookPhase.PREFIX -> ModHookPhase.PREFIX
            HookPhase.POSTFIX -> ModHookPhase.POSTFIX
        }
    }
}

/**
 * 把一个处理器按 selector 原文绑到它展开出的**全部**槽（CONTRACT-HOOKGLOB1 S10）。
 *
 * 展开用的是装配期同一 universe（本类构造时定格的那份目录）与同一个 L1 匹配器
 * （[HookTargetSelector.matches]），因此绑定期命中集与装配期槽表**逐键相同**——不引入第二套
 * glob、不重新编译选择器、不逐调用匹配。
 *
 * ## 绑定语义（S10 逐条）
 *
 * - 展开非空 ⇒ 逐键 [HookPipeline.bind]；返回的 [Registration.unregister] 撤销**全部**展开键的
 *   绑定（幂等）；
 * - 任一展开键在本包本相位没有**由该 selector 声明出**的槽 ⇒ 整次失败（IAE，附首个缺失键），
 *   **不做部分绑定**：先整轮校验再动手，中途 bind 抛错则把本次已绑的全部撤销后原样上抛（原子性）；
 * - 展开 0 命中 + 该 selector 声明过 `allowEmpty` ⇒ 返回 no-op [Registration]（幂等空操作）；
 * - 展开 0 命中 + 未声明 `allowEmpty` ⇒ IAE，文案点名 selector / 相位 / 包与「Manifest.hooks
 *   未声明该 selector」，并给 ≤3 个相近候选（口径同装配期 S8）。
 *
 * 落成文件级扩展而非成员函数：本类成员函数数已抵 detekt `TooManyFunctions` 阈值（见类 KDoc 与
 * [HookPipeline.retiredSlotCount]），再加成员即红；扩展只读 `internal` 的装配期知识，不改槽表结构。
 */
fun HookPipeline.bindSelector(
    selector: String,
    phase: ModHookPhase,
    packageId: String,
    handler: HookHandler,
): Registration {
    HookTargetSelector.validate(selector)
    val canonicalSelector = HookTargetSelector.canonical(selector)
    val hits = selectorHits(canonicalSelector, selectorCatalog.orEmpty())
    if (hits.isEmpty()) {
        val enginePhase = HookPipeline.toEnginePhase(phase)
        if (SelectorClaim(packageId, enginePhase, canonicalSelector) in emptySelectorClaims) {
            return object : Registration {
                override fun unregister() = Unit
            }
        }
        throw IllegalArgumentException(selectorUnboundMessage(selector, phase, packageId, selectorCatalog))
    }
    requireSelectorSlots(this, selector, phase, packageId, hits)
    val bound = ArrayList<Registration>(hits.size)
    try {
        for (key in hits) bound += bind(key, phase, packageId, handler)
    } catch (failure: IllegalArgumentException) {
        // [bind] 的失败面只有 IAE（槽缺失 / 重复绑定）；只回滚这一档，Error 与其它异常不在此兜底。
        for (i in bound.indices.reversed()) bound[i].unregister()
        throw failure
    }
    return object : Registration {
        override fun unregister() {
            for (registration in bound) registration.unregister()
        }
    }
}

/** 一条 `allowEmpty` 的 selector 声明身份（绑定期零命中放行的唯一判据，S4/S10）。 */
internal data class SelectorClaim(
    val packageId: String,
    val phase: HookPhase,
    val selector: String,
)

/** selector 命中集：字面前缀剪枝 + 整键匹配，口径与 [HookTargetExpansion] 的候选收集逐位一致。 */
private fun selectorHits(selector: String, catalog: List<String>): List<String> {
    val prefix = HookTargetSelector.literalPrefix(selector)
    return catalog.filter { it.startsWith(prefix) && HookTargetSelector.matches(selector, it) }
}

/**
 * 逐展开键认领槽：必须存在 (包, 键, 相位) 槽 —— 判据只看**槽三键**（S7 保证同包同键同相位唯一），
 * 不看该槽由哪条声明产出。契约 S10 只要求「展开键有槽」，槽可能由精确键声明、也可能由本 selector
 * 声明；两者都合法可绑（同包同键同相位的槽语义相同）。
 *
 * 先整轮校验再动手：[bind] 中途抛错（例如与既有注册重复绑定）时由 [bindSelector] 的调用点做回滚，
 * 本函数只负责把「首轮就不该过」的场景在改任何状态前拒掉，并让文案点名首个缺失键。
 */
private fun requireSelectorSlots(
    pipeline: HookPipeline,
    selector: String,
    phase: ModHookPhase,
    packageId: String,
    hits: List<String>,
) {
    val enginePhase = HookPipeline.toEnginePhase(phase)
    for (key in hits) {
        val hasSlot = pipeline.slotsOf(key).any { it.phase == enginePhase && it.packageId == packageId }
        if (!hasSlot) throw IllegalArgumentException(selectorSlotMessage(selector, phase, packageId, key))
    }
}

/**
 * 装配期把 universe 归一 + 字典序定格成绑定期目录（S2/S5）：只要有目录就定一份快照（防宿主侧
 * 集合事后被原地改，绑定期命中集必须与装配期槽表逐键同源）；null = 未注入目录。
 */
private fun selectorCatalogOf(universe: Set<String>?): List<String>? {
    if (universe == null) return null
    val catalog = sortedSetOf<String>()
    for (raw in universe) {
        val key = HookTargetSelector.canonical(raw)
        if (key.isNotEmpty()) catalog += key
    }
    return catalog.toList()
}

/** 声明了 `allowEmpty` 的 selector 身份集（S4）：零命中声明在槽表里无痕迹，绑定期靠它放行。 */
private fun emptySelectorClaimsOf(declarations: List<DeclaredHook>): Set<SelectorClaim> =
    declarations.mapNotNullTo(LinkedHashSet<SelectorClaim>()) { declared ->
        val key = declared.declaration.normalizedTargetKey()
        if (declared.declaration.allowEmpty && HookTargetSelector.hasWildcard(key)) {
            SelectorClaim(declared.packageId, declared.declaration.phase, key)
        } else {
            null
        }
    }

/**
 * 零命中且未声明 `allowEmpty` 的拒绝消息（S10）：点名 selector 原文 / 相位 / 包 + 声明缺失提示
 * + ≤3 个相近候选。 [catalog] 为 null = 本管线没有任何 selector 目录（声明也没有），只报声明缺失。
 */
private fun selectorUnboundMessage(
    selector: String,
    phase: ModHookPhase,
    packageId: String,
    catalog: List<String>?,
): String {
    val hint = if (catalog == null) {
        ""
    } else {
        val nearest = HookTargetSelector.suggest(selector, catalog)
        if (nearest.isEmpty()) "" else "；最接近的候选：" + nearest.joinToString(", ")
    }
    return "hook selector 未绑定：\"$selector\"（来自 $packageId，相位 $phase）：" +
        "Manifest.hooks 未声明该 selector（同一 universe 下展开命中 0 个键；" +
        "零命中要合法须声明 allowEmpty=true，否则先按 S3 声明它）$hint"
}

/** 某个展开键在本包本相位没有声明槽（S10「不做部分绑定」的首个缺失键文案）。 */
private fun selectorSlotMessage(
    selector: String,
    phase: ModHookPhase,
    packageId: String,
    key: String,
): String =
    "hook 槽未声明：$key/$phase/$packageId（selector \"$selector\" 的展开键在本包该相位" +
        "没有由它声明出的槽；先经 Manifest 声明该 selector）"

/** 失败归因只记异常类名（空名回退全限定名），不拼栈。 */
private fun exceptionName(t: Throwable): String =
    t::class.simpleName.orEmpty().ifEmpty { t::class.qualifiedName.orEmpty() }

/**
 * 展开行 → 本类槽行的唯一映射点（契约 S11：`declaredTargetKey` 逐行带过来）。
 *
 * 逐字段一对一，**不加任何判定、不重排**：分组与键内序已由 [HookTargetExpansion] 定好
 * （键字典序、每键 `priority` 升序 → 声明序），本函数只换类型。
 */
private fun ExpandedHookSlot.toHookSlot(): HookPipeline.HookSlot = HookPipeline.HookSlot(
    targetKey = targetKey,
    packageId = packageId,
    phase = phase,
    priority = priority,
    order = order,
    mayMutateArgs = mayMutateArgs,
    mayMutateReturn = mayMutateReturn,
    runOnFailure = runOnFailure,
    continueOnHandlerFailure = continueOnHandlerFailure,
    declaredTargetKey = declaredTargetKey,
)

/** 未授权 `mayMutateArgs` 时逐槽克隆实参，避免处理器改到调用方数组。 */
private fun isolatedArgs(slot: HookPipeline.HookSlot, args: Array<ModCallArg>): Array<ModCallArg> =
    if (slot.mayMutateArgs) {
        args
    } else {
        Array(args.size) { i ->
            val a = args[i]
            ModCallArg(isString = a.isString, intValue = a.intValue, strValue = a.strValue)
        }
    }

/**
 * 调一次处理器：预算在外、账本在内统一走 [ModDispatchRunner.runMeasured]。
 *
 * 两套键与接入前逐字节相同：预算操作名 `targetKey.PHASE`，账本 scope 由
 * [ModDispatchRunner] 按域与操作名派生为 `hook.TARGETKEY.PHASE`（报表按它们筛，顺序不可动）。
 * 两者都未装时零开销直调。
 *
 * 异常照原样抛出（由调用点的既有失败隔离接住），耗时在 finally 里照记 —— 抛错的处理器
 * 一样消耗时间，不该从归因里消失。
 */
private fun invokeHandler(
    slot: HookPipeline.HookSlot,
    handler: HookHandler,
    context: HookContext,
    budget: ModHandlerBudget?,
    timing: ModTimingLedger?,
): HookResult = ModDispatchRunner.runMeasured(
    packageId = slot.packageId,
    domain = DiagnosticDomain.HOOK,
    operation = slot.targetKey + "." + slot.phase.name,
    metrics = ModDispatchRunner.metrics(budget, timing),
) { handler.onHook(context) }
