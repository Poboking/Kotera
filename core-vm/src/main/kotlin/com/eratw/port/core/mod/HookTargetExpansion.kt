package com.eratw.port.core.mod

import com.eratw.port.core.diag.DiagnosticDomain
import com.eratw.port.core.diag.DiagnosticOutcome
import com.eratw.port.core.diag.RuntimeDiagnostics
import com.eratw.port.core.patch.DeclaredHook
import com.eratw.port.core.patch.HookPhase
import java.util.TreeSet

/**
 * 装配期展开后的一行「声明 × 函数键」槽（HOOKGLOB1 波次 L4）。
 *
 * 纯数据、不可变：展开器产出它，装配侧（`HookPipeline.of`）据此组装自己的槽类型，运行期派发仍是
 * O(1) 查表，**不做任何逐调用匹配**。
 *
 * @param declaredTargetKey 槽所属声明的**原声明串**（作者写在 manifest 里的原文，大小写/空白未归一）。
 *   精确键声明退化为归一后的函数键（契约 S11：此时它与 [targetKey] 相等）。
 * @param targetKey 展开后的精确函数键（已 `trim().uppercase(Locale.ROOT)`），运行期查表键。
 * @param packageId 声明包 id（槽归属；跨包同键合法）。
 * @param phase 引擎相位（PREFIX / POSTFIX）。
 * @param priority 声明优先级（升序先执行）。
 * @param order 声明在 declarations 列表里的下标；**同一条声明的全部展开槽共享同一 order**
 *   （契约 S5：声明序，不按命中键拆序）。
 * @param mayMutateArgs 是否允许改实参（透传声明）。
 * @param mayMutateReturn 是否允许改返回值（透传声明）。
 * @param runOnFailure 被 hook 的函数抛错时本 hook 是否仍执行（透传声明）。
 * @param continueOnHandlerFailure 本槽处理器抛错后是否保持绑定（透传声明）。
 */
data class ExpandedHookSlot(
    val declaredTargetKey: String,
    val targetKey: String,
    val packageId: String,
    val phase: HookPhase,
    val priority: Int,
    val order: Int,
    val mayMutateArgs: Boolean,
    val mayMutateReturn: Boolean,
    val runOnFailure: Boolean,
    val continueOnHandlerFailure: Boolean,
)

/**
 * 一次声明期展开的结果（HOOKGLOB1 波次 L4）。
 *
 * @param byTarget 键 = 展开后的精确函数键（canonical），**按字典序排列**；值 = 该键下的槽行，已按
 *   `priority` 升序 → 声明序排好（装配侧直接消费，不再重排）。
 * @param expandedCount 实际产出的槽行总数（精确键 = 1；selector = 命中数）。零命中且 `allowEmpty`
 *   的声明**不建槽、不计入**本计数。
 * @param wildcardDeclarationCount 含通配符的声明条数（含零命中放行者），供装配期诊断面读数。
 */
class HookExpansion(
    byTarget: Map<String, List<ExpandedHookSlot>>,
    val expandedCount: Int,
    val wildcardDeclarationCount: Int,
) {
    /** 展开后的槽表：函数键（字典序）→ 槽行（priority 升序 → 声明序）。 */
    val slotsByTarget: Map<String, List<ExpandedHookSlot>> = byTarget
}

/**
 * 函数 hook 目标的声明期展开器（HOOKGLOB1 波次 L4；契约第 1、2 节的全部判据）。
 *
 * 输入 = 声明事务快照的 hook 声明（链接序即声明序）+ 宿主灌入的可 hook 函数键宇宙；输出 = 按精确
 * 函数键分组的槽行表。**纯函数**：无静态可变全局、不缓存跨调用状态、不读时钟/随机数、不碰 Android
 * API，线程安全（每次调用各持一个累加器）。
 *
 * 语义要点（逐条对应 CONTRACT-HOOKGLOB1 第 1 节）：
 * - 逐声明按声明序处理，`order` = 声明下标，同一声明的全部展开槽共享它（S5）。
 * - 目标键先 `normalizedTargetKey()` 归一，再交 [HookTargetSelector.validate] 判语法；含星号或问号
 *   才是 selector，其余字符全是字面量（S1，**不用正则**）。
 * - 精确键：行为与引入 selector 前**逐位一致** —— 不查 universe、不展开；`minMatches` /
 *   `allowEmpty` 只能是缺省值，否则装配期失败。
 * - selector：宇宙按 [HookTargetSelector.canonical] 归一去重后按字典序排，用
 *   [HookTargetSelector.literalPrefix] 做前缀剪枝（结果与全量扫描逐位相同），再按
 *   [HookTargetSelector.matches] 过滤；命中数必须落在 `minMatches`..`maxMatches` 闭区间内。
 * - 宇宙为 null **或空集**而声明含 selector ⇒ fail-closed 抛 [HookDeclarationException]
 *   （S9：装配期未注入目录时不许静默退化成「没有 hook」；精确键声明不受影响）。
 * - 命中 0 且 `minMatches = 0` 与 `allowEmpty` 同真 ⇒ 合法：不建槽，诊断面记一条
 *   [REASON_SELECTOR_EMPTY]（[DiagnosticOutcome.SKIPPED]）；`diagnostics` 为 null 时整条路径
 *   零分配（安全调用不求值实参，文案字符串也不构造）。
 * - 超 `maxMatches` 直接抛，**禁止静默截断**（S6）。
 * - 展开后 `(packageId, 函数键, 相位)` 唯一：同包两条不同声明撞同一槽即抛（S7），跨包同键同相位
 *   合法；同一条声明自身不可能重复（命中集已去重）。
 *
 * 失败文案统一 [HookDeclarationException]（S8），点名包 id / 原声明目标 / 相位 / 原因；零命中时附
 * 至多 [SUGGEST_LIMIT] 个「最长字面前缀相近」的候选键。
 */
object HookTargetExpansion {

    /** 单条声明展开命中数上限（契约 S6；超出即装配期失败，禁止静默截断）。 */
    const val DEFAULT_MAX_MATCHES: Int = 4096

    /**
     * 零命中放行的诊断原因码（S4）。
     *
     * 不新造日志级别：诊断面只有 [DiagnosticOutcome] 四态，本事件用 [DiagnosticOutcome.SKIPPED] 表达
     * 「声明合法但本次不建槽」，判读一律按本原因码筛。
     */
    const val REASON_SELECTOR_EMPTY: String = "HOOK_SELECTOR_EMPTY"

    /**
     * 展开全部 hook 声明。
     *
     * @param declarations 声明序的 hook 声明（DeclarationSnapshot 里的 DeclaredHook）
     * @param universe 可 hook 函数键目录（宿主在 install 前灌入）；精确键声明不消费它
     * @param maxMatches 单条声明命中上限（缺省 [DEFAULT_MAX_MATCHES]）
     * @param diagnostics 装配期诊断面；null = 零开销旁路
     * @throws HookDeclarationException 声明非法 / 命中数越界 / 同包槽冲突 / 缺宇宙
     */
    fun expand(
        declarations: List<DeclaredHook>,
        universe: Set<String>?,
        maxMatches: Int = DEFAULT_MAX_MATCHES,
        diagnostics: RuntimeDiagnostics? = null,
    ): HookExpansion {
        require(maxMatches >= 1) { "hook selector 展开上限必须 >= 1（收到 $maxMatches）" }
        val sink = ExpansionSink(diagnostics)
        for ((order, declared) in declarations.withIndex()) {
            sink.append(declared, order, universe, maxMatches)
        }
        return sink.build()
    }
}

/** 零命中诊断里最多列出的候选键个数（S8「至多 3 个」）。 */
private const val SUGGEST_LIMIT: Int = 3

/**
 * 一次展开的累加器（每次 [HookTargetExpansion.expand] 各持一个，故无共享状态）。
 *
 * 槽表 `grouped` 是插入序，[build] 再按函数键字典序重排 + 每键按 (priority, 声明序) 定序，因此
 * 调用方无需二次排序。
 */
private class ExpansionSink(private val diagnostics: RuntimeDiagnostics?) {

    private val grouped = LinkedHashMap<String, MutableList<ExpandedHookSlot>>()

    /** 已占用的 (包, 展开键, 相位) → 首个占位声明的（原声明串, 声明序）。 */
    private val claimed = HashMap<SlotClaim, ClaimRef>()

    private var wildcardDeclarations = 0

    /** 处理一条声明（`order` = 它在声明列表里的下标）。 */
    fun append(declared: DeclaredHook, order: Int, universe: Set<String>?, maxMatches: Int) {
        val declaration = declared.declaration
        val key = declaration.normalizedTargetKey()
        try {
            HookTargetSelector.validate(key)
        } catch (invalid: IllegalArgumentException) {
            throw HookDeclarationException(
                "hook 目标键非法（包 ${declared.packageId}，相位 ${declaration.phase}，" +
                    "原声明 ${declaration.targetKey}）：${invalid.message}",
                invalid,
            )
        }
        if (HookTargetSelector.hasWildcard(key)) {
            wildcardDeclarations++
            appendSelector(declared, order, key, universe, maxMatches)
        } else {
            appendExact(declared, order, key)
        }
    }

    /** 精确键：原样一行，不查 universe；selector 专用字段必须是缺省（S1）。 */
    private fun appendExact(declared: DeclaredHook, order: Int, key: String) {
        val declaration = declared.declaration
        if (declaration.minMatches != 1 || declaration.allowEmpty) {
            throw HookDeclarationException(exactKeyMessage(declared, key))
        }
        emit(declared, order, declaredTargetKey = key, targetKey = key)
    }

    /** selector：取宇宙 → 命中校验（S3/S6）→ 空展开放行（S4）或逐键建槽（S7）。 */
    private fun appendSelector(
        declared: DeclaredHook,
        order: Int,
        selector: String,
        universe: Set<String>?,
        maxMatches: Int,
    ) {
        val catalog = requireUniverse(declared, selector, universe)
        val hits = collectMatches(selector, catalog)
        requireHitBounds(declared, selector, hits.size, catalog, maxMatches)
        if (hits.isEmpty()) {
            recordEmpty(declared, selector)
            return
        }
        for (hit in hits) {
            emit(declared, order, declaredTargetKey = declared.declaration.targetKey, targetKey = hit)
        }
    }

    /** S9 fail-closed：含 selector 但宇宙未注入（null 或空集）⇒ 装配期失败。 */
    private fun requireUniverse(
        declared: DeclaredHook,
        selector: String,
        universe: Set<String>?,
    ): List<String> {
        if (universe == null || universe.isEmpty()) {
            throw HookDeclarationException(missingUniverseMessage(declared, selector))
        }
        return normalizedCatalog(universe)
    }

    /** 宇宙归一去重 + 字典序（S2/S5）；全空白键归一后为空串，剔除。 */
    private fun normalizedCatalog(universe: Set<String>): List<String> {
        val sorted = TreeSet<String>()
        for (raw in universe) {
            val key = HookTargetSelector.canonical(raw)
            if (key.isNotEmpty()) sorted += key
        }
        return sorted.toList()
    }

    /**
     * 命中集：字面前缀剪枝（selector 前缀对不上必然不匹配，故与全量扫描逐位相同）+ 整键匹配。
     * [catalog] 已字典序，故结果天然按字典序（S5）。
     */
    private fun collectMatches(selector: String, catalog: List<String>): List<String> {
        val prefix = HookTargetSelector.literalPrefix(selector)
        return catalog.filter { it.startsWith(prefix) && HookTargetSelector.matches(selector, it) }
    }

    /** S3（命中不足，附候选）与 S6（命中超限，禁止截断）两闸。 */
    private fun requireHitBounds(
        declared: DeclaredHook,
        selector: String,
        hitCount: Int,
        catalog: List<String>,
        maxMatches: Int,
    ) {
        val minMatches = declared.declaration.minMatches
        if (hitCount < minMatches) {
            throw HookDeclarationException(shortfallMessage(declared, selector, hitCount, catalog))
        }
        if (hitCount > maxMatches) {
            throw HookDeclarationException(
                overflowMessage(declared, selector, hitCount, maxMatches),
            )
        }
    }

    /** S4：零命中但 allowEmpty ⇒ 不建槽，只在诊断面留一条，不计入 expandedCount。 */
    private fun recordEmpty(declared: DeclaredHook, selector: String) {
        val sink = diagnostics ?: return
        sink.record(
            day = null,
            phase = null,
            domain = DiagnosticDomain.HOOK,
            packageId = declared.packageId,
            key = selector,
            outcome = DiagnosticOutcome.SKIPPED,
            reasonCode = HookTargetExpansion.REASON_SELECTOR_EMPTY,
            detail = { emptyMessage(declared, selector) },
        )
    }

    /** 建一行槽并做 S7 冲突判定（(包, 展开键, 相位) 唯一）。 */
    private fun emit(
        declared: DeclaredHook,
        order: Int,
        declaredTargetKey: String,
        targetKey: String,
    ) {
        val declaration = declared.declaration
        val claim = SlotClaim(declared.packageId, targetKey, declaration.phase)
        val previous = claimed.putIfAbsent(claim, ClaimRef(declaredTargetKey, order))
        if (previous != null) {
            throw HookDeclarationException(
                conflictMessage(declared, order, targetKey, previous.declaredTargetKey, previous.order),
            )
        }
        grouped.getOrPut(targetKey) { ArrayList() } += ExpandedHookSlot(
            declaredTargetKey = declaredTargetKey,
            targetKey = targetKey,
            packageId = declared.packageId,
            phase = declaration.phase,
            priority = declaration.priority,
            order = order,
            mayMutateArgs = declaration.mayMutateArgs,
            mayMutateReturn = declaration.mayMutateReturn,
            runOnFailure = declaration.runOnFailure,
            continueOnHandlerFailure = declaration.continueOnHandlerFailure,
        )
    }

    /** 键字典序、每键 (priority 升序, 声明序)。 */
    fun build(): HookExpansion {
        val ordered = LinkedHashMap<String, List<ExpandedHookSlot>>()
        for (targetKey in grouped.keys.sorted()) {
            ordered[targetKey] = grouped.getValue(targetKey).sortedWith(SLOT_ORDER)
        }
        return HookExpansion(
            byTarget = ordered,
            expandedCount = ordered.values.sumOf { it.size },
            wildcardDeclarationCount = wildcardDeclarations,
        )
    }

    /** S7 的槽身份：同包 + 同展开键 + 同相位。 */
    private data class SlotClaim(
        val packageId: String,
        val targetKey: String,
        val phase: HookPhase,
    )

    /** 已占位声明的取证信息（诊断文案要列两条原声明键与声明序）。 */
    private data class ClaimRef(val declaredTargetKey: String, val order: Int)

    private companion object {
        /** 每键内定序：priority 升序 → 声明序（与 HookPipeline.of 既有排序口径同源）。 */
        val SLOT_ORDER: Comparator<ExpandedHookSlot> =
            compareBy({ it.priority }, { it.order })
    }
}

/** 精确键误用 selector 专用字段（S1：无通配 = 精确键，行为逐位不变）。 */
private fun exactKeyMessage(declared: DeclaredHook, key: String): String {
    val d = declared.declaration
    return "hook 声明非法（包 ${declared.packageId}，相位 ${d.phase}，原声明 ${d.targetKey}）：" +
        "目标 $key 是精确键（不含星号与问号），不支持 minMatches/allowEmpty" +
        "（实际 minMatches=${d.minMatches}、allowEmpty=${d.allowEmpty}）。" +
        "精确键须与引入 selector 前逐位一致；请去掉这两个字段（走缺省 minMatches=1、allowEmpty=false），" +
        "或把目标改成含通配符的 selector。"
}

/** selector 声明但宇宙未注入（S9 fail-closed）。 */
private fun missingUniverseMessage(declared: DeclaredHook, selector: String): String {
    val d = declared.declaration
    return "hook selector 无法展开（包 ${declared.packageId}，相位 ${d.phase}，原声明 ${d.targetKey}）：" +
        "目标 $selector 含通配符，但装配期未注入可 hook 函数键宇宙（universe 为 null 或空集）。" +
        "selector 必须在 install 之前按函数键目录展开，不允许静默退化成「没有 hook」（S9 fail-closed）；" +
        "请先灌函数键目录、再 install。"
}

/** 命中数不足 minMatches（S3），附至多 SUGGEST_LIMIT 个相近候选。 */
private fun shortfallMessage(
    declared: DeclaredHook,
    selector: String,
    hitCount: Int,
    catalog: Collection<String>,
): String {
    val d = declared.declaration
    val suggestions = HookTargetSelector.suggest(selector, catalog, SUGGEST_LIMIT)
    val hint = if (suggestions.isEmpty()) "universe 中没有任何相近键" else suggestions.joinToString(", ")
    return "hook selector 命中不足（包 ${declared.packageId}，相位 ${d.phase}，原声明 ${d.targetKey}）：" +
        "minMatches=${d.minMatches}，实际命中 $hitCount 个键；" +
        "候选（最长字面前缀相近的前 $SUGGEST_LIMIT 个）：$hint。" +
        "请检查拼写、确认目标函数在可 hook 目录里，或收窄选取范围、显式下调 minMatches。"
}

/** 命中数超上限（S6），报实际数，禁止截断。 */
private fun overflowMessage(
    declared: DeclaredHook,
    selector: String,
    hitCount: Int,
    maxMatches: Int,
): String {
    val d = declared.declaration
    return "hook selector 命中超限（包 ${declared.packageId}，相位 ${d.phase}，原声明 ${d.targetKey}）：" +
        "目标 $selector 命中 $hitCount 个键，超过单条声明上限 $maxMatches（禁止静默截断，S6）。" +
        "请收窄 selector 或拆成多条声明。"
}

/** 同包同展开键同相位的两条声明冲突（S7）。 */
private fun conflictMessage(
    declared: DeclaredHook,
    order: Int,
    targetKey: String,
    previousKey: String,
    previousOrder: Int,
): String {
    val d = declared.declaration
    return "hook 槽冲突（包 ${declared.packageId}，相位 ${d.phase}，展开键 $targetKey）：" +
        "声明 #$previousOrder「$previousKey」与声明 #$order「${d.targetKey}」展开到同一包、同一函数键、" +
        "同一相位。同包内展开后的（函数键, 相位）必须唯一（跨包同键仍合法）；请合并或收窄其中一条声明。"
}

/** 零命中放行的诊断细节（S4，只在诊断开启时构造）。 */
private fun emptyMessage(declared: DeclaredHook, selector: String): String {
    val d = declared.declaration
    return "selector 零命中但 allowEmpty=true（包 ${declared.packageId}，相位 ${d.phase}，" +
        "原声明 ${d.targetKey}，归一后 $selector）：不建槽，不计入 expandedCount。"
}
