package com.kotera.port.core.mod

import com.kotera.port.core.code.Program
import com.kotera.port.core.patch.DeclarationSnapshot
import com.kotera.port.core.patch.ManifestCodec
import com.kotera.port.core.patch.ManifestSource
import com.kotera.port.core.proc.FuncMeta
import com.kotera.port.core.vars.DimSpec

/**
 * 口上包**热追加**（无感启用）的链接前半段：在既有运行中程序之后追加单个 `.erbm`
 * 模块，产出新的 [ModChainRuntimePlan]（program / FunctionTable / dispatch / catalog /
 * eventRegistry 五视图同源）。
 *
 * 语义依据（下列 C# 行号是 **1.824 已退役** 的原始锚点；4.981 对照按 `specs/verify-notes.md` 的在册判据）：
 * 原版 `EmueraConsole.ReloadErb` 在进程存活时把 ERB 重新装进既有
 * labelDic、完成后恢复控制台状态继续（`reference/emuera-cs/.../EmueraConsole.cs:2645-2694`、
 * `Process.cs:350-367`）；本类只复刻「重注册」的前半段，真正的运行期换视图由
 * [com.kotera.port.core.proc.ProcessRuntime.installHotViews] 在会话页边界完成。
 *
 * **安全子集（append-only）**：
 * - 只允许在 base 尾段追加，不替换/停用已活包（链接序只接受单模块追加）；
 * - 拒绝任何声明面（全局/私有变量、CSV、hook、相位/任务、组件/原型/关系等）——
 *   这些面在会话构造期已冻结，热加会改存档/容量语义；
 * - 拒绝扩展全局槽的程序；
 * - 任何链接异常原样收成 [Result.Rejected]，由宿主回退「下次启动生效」，
 *   绝不半挂载。
 *
 * TODO(verify)：原版 ReloadErb 对「正在执行的调用栈」的精确恢复（`saveCurrentState`
 * 的内部形状）尚未逐行核；本实现以「页边界无活跃执行」为等价安全点，卡点登记在
 * 交付消息。
 */
object ModHotAppender {

    /** 热追加的两种终局；[Rejected] 不改变任何运行期视图。 */
    sealed interface Result {
        /** 链接成功，可交给 [com.kotera.port.core.proc.ProcessRuntime.installHotViews]。 */
        data class Applied(val plan: ModChainRuntimePlan, val addedFunctions: Int) : Result

        /**
         * 安全子集或链接拒绝；[reason] 只进日志，不伪造成功。
         *
         * [safety] 是同一次判定产出的结构化原因（见 [HotSafety]），宿主可据此区分
         * 「可热更 / 需重启」，而不必解析 [reason] 文案。默认空集 = 判定方未细分原因
         * （如包装层把换视图失败收成拒绝）。
         */
        data class Rejected(
            val reason: String,
            val safety: HotSafety.NeedsRestart = HotSafety.NeedsRestart(emptySet()),
        ) : Result
    }

    /**
     * 热生效能力判定（[assess] 的返回值，也是 [Result.Rejected.safety] 的载荷）。
     *
     * 这是「这个包能不能不重开会话就生效」的**唯一类型化口径**：不解析日志文案、
     * 不随 UI 文案漂移。当前生产消费方是拒绝路径的留痕；设置页提示按其口径可选接入。
     */
    sealed interface HotSafety {
        /** 可热生效：链接成、无声明面、不改全局槽、确有新增函数。 */
        data object HotSafe : HotSafety

        /** 不能热生效，需冷启动重装；[reasons] 为命中的结构化原因（可多条）。 */
        data class NeedsRestart(val reasons: Set<HotSafetyReason>) : HotSafety
    }

    /** 不能热生效的结构化原因；一项对应一条既有安全子集规则。 */
    enum class HotSafetyReason {
        /** 装配/链接抛错（读盘、解码、链接器内部异常）。 */
        LINK_FAILED,

        /** 链接器旁路，没有可安装计划。 */
        LINKER_BYPASS,

        /** 空模块（没有可执行函数，链接器直接旁路）。 */
        EMPTY_MODULE,

        /** 声明了 requires / loadAfter，需插入现有模块中间，非尾部追加。 */
        DEPENDENCY_ORDER,

        /** 带声明面（CSV / 组件 / 钩子 / 相位任务等），会话期已冻结。 */
        DECLARATION_SURFACE,

        /** 带变量维度（全局或私有 #DIM）。 */
        VARIABLE_DIMS,

        /** 扩展了全局槽容量。 */
        GLOBAL_SLOTS,

        /** 扁平语句开关与当前会话不一致。 */
        FLAT_STATEMENTS,

        /** 模块没有新增可执行函数。 */
        NO_NEW_FUNCTIONS,
    }

    /**
     * 热追加输入面（参数分组，避开长参数表）。
     *
     * @param baseProgram 当前会话正在跑的程序（可能已是 base + 既有模块的链接产物）。
     * @param baseMetas 与 [baseProgram] 函数表逐下标对齐的元数据（生产取
     *   `ProcessRuntime.currentFunctionMetas()`）。
     * @param manifest 新包的 manifest（声明面在这里被 freeze 检查）。
     * @param module 新包的已编译零基线模块（`.erbm` 解码产物）。
     */
    data class HotAppendRequest(
        val baseProgram: Program,
        val baseMetas: List<FuncMeta>,
        val manifest: ManifestSource,
        val module: CompiledModule,
        val context: HotAppendContext = HotAppendContext(),
    )

    /**
     * 链接器上下文。
     *
     * @param baseSignatureOf base 函数键 → 签名摘要；模块导入 base 函数时用于签名校验。
     * @param builtinVariableNames 内建变量名集合（全局 `#DIM` 撞名检查）。
     */
    data class HotAppendContext(
        val baseSignatureOf: (String) -> String = { "" },
        val builtinVariableNames: Set<String> = emptySet(),
    )

    /** 把单个模块追加到 base 之后；拒绝时 [Result.Rejected] 不改变任何运行期视图。 */
    fun append(request: HotAppendRequest): Result {
        val chain = runCatching {
            ModChainAssembler.assemble(
                sources = listOf(request.manifest),
                compiledModules = listOf(request.module),
                base = request.baseProgram,
                baseMetas = request.baseMetas,
                builtinVariableNames = request.context.builtinVariableNames,
                baseSignatureOf = request.context.baseSignatureOf,
                // 热追加不接受声明面：空容量/空关键字下，带 CSV 注入的包会在 freeze
                // 相位 fail-closed；随后再查快照是否真的无声明，双保险。
                snapshot = null,
            )
        }.getOrElse { e ->
            return rejection(
                "链接失败：${e.message ?: e::class.simpleName}",
                HotSafetyReason.LINK_FAILED,
            )
        }
        val plan = if (chain.byPassed) null else ModChainRuntimePlan.of(chain)
        val firstRejection = structuralRejection(chain, plan, request.manifest)
            ?: programRejection(plan, request.baseProgram)
        return firstRejection ?: plan?.let {
            Result.Applied(it, it.program.functions.size - request.baseProgram.functions.size)
        } ?: rejection("链接器旁路", HotSafetyReason.LINKER_BYPASS)
    }

    /**
     * 只判「能否热生效」，不改任何运行期视图；与 [append] 共用同一套判据（单一真源）。
     *
     * 代价与 [append] 相同（走一次完整链接），因为安全子集必须基于真实链接产物判定；
     * 宿主若要「先判后装」可调用本方法，但要接受两次链接成本。
     */
    fun assess(request: HotAppendRequest): HotSafety = when (val result = append(request)) {
        is Result.Applied -> HotSafety.HotSafe
        is Result.Rejected -> result.safety
    }

    /** 构造带结构化原因的拒绝。 */
    private fun rejection(reason: String, cause: HotSafetyReason): Result.Rejected =
        Result.Rejected(reason, HotSafety.NeedsRestart(setOf(cause)))

    /** 结构面：旁路、链接序依赖、声明快照、变量维度。 */
    private fun structuralRejection(
        chain: AssembledChain,
        plan: ModChainRuntimePlan?,
        manifest: ManifestSource,
    ): Result.Rejected? {
        val snapshot = chain.snapshot
        val declarationRejection = if (snapshot != null && !snapshot.isDeclarationFree()) {
            rejection(
                "包带声明面（${snapshot.declarationFaces()}），不能热启用",
                HotSafetyReason.DECLARATION_SURFACE,
            )
        } else {
            null
        }
        // 热追加只接受尾部追加：requires/loadAfter 需要 insert 到现有模块中间，
        // 单模块链接器无法保证声明序，故一律回退下次启动。
        val descriptor = runCatching { ManifestCodec.decode(manifest.bytes) }.getOrNull()
        val orderRejection = if (descriptor != null &&
            (descriptor.requires.isNotEmpty() || descriptor.loadAfter.isNotEmpty())
        ) {
            rejection(
                "包声明了依赖/链接序，不能热启用（只允许尾部追加）",
                HotSafetyReason.DEPENDENCY_ORDER,
            )
        } else {
            null
        }
        return listOfNotNull(
            if (chain.byPassed) {
                rejection("空模块（链接器旁路）", HotSafetyReason.EMPTY_MODULE)
            } else {
                null
            },
            orderRejection,
            declarationRejection,
            if (plan == null) rejection("链接器旁路", HotSafetyReason.LINKER_BYPASS) else null,
            if (plan != null && (plan.privateDims.isNotEmpty() || plan.globalDims.isNotEmpty())) {
                rejection("包声明了变量维度，不能热启用", HotSafetyReason.VARIABLE_DIMS)
            } else null,
        ).firstOrNull()
    }

    /** 程序面：全局槽、扁平语句开关、新增函数数。 */
    private fun programRejection(
        plan: ModChainRuntimePlan?,
        baseProgram: Program,
    ): Result.Rejected? {
        if (plan == null) return null
        return listOfNotNull(
            if (plan.program.globalSlots != baseProgram.globalSlots) {
                rejection("包扩展了全局槽，不能热启用", HotSafetyReason.GLOBAL_SLOTS)
            } else null,
            if (plan.program.flatStatementsEnabled != baseProgram.flatStatementsEnabled) {
                rejection("扁平语句开关与当前会话不一致", HotSafetyReason.FLAT_STATEMENTS)
            } else null,
            if (plan.program.functions.size <= baseProgram.functions.size) {
                rejection("模块没有新增可执行函数", HotSafetyReason.NO_NEW_FUNCTIONS)
            } else null,
        ).firstOrNull()
    }

    /**
     * 诊断用：列出非空的声明面名字（生产日志只读，不参与判定）。
     *
     * 注意「包名下挂着空表」是 freeze 的正常产物（每个包都会留 key），只有内层真的
     * 有声明才算声明面。
     */
    private fun DeclarationSnapshot.declarationFaces(): String {
        val faces = linkedMapOf(
            "globalDims" to globalDims.isNotEmpty(),
            "privateDims" to privateDims.hasAnyDim(),
            "declaredCsvKeywords" to declaredCsvKeywords.values.any { it.isNotEmpty() },
            "effectiveCsvKeywords" to effectiveCsvKeywords.values.any { it.isNotEmpty() },
            "csvValueCells" to csvValueCells.isNotEmpty(),
            "componentSchemas" to componentSchemas.isNotEmpty(),
            "entityArchetypes" to entityArchetypes.isNotEmpty(),
            "relationshipSchemas" to relationshipSchemas.isNotEmpty(),
            "hookDeclarations" to hookDeclarations.isNotEmpty(),
            "interactionHookDeclarations" to interactionHookDeclarations.isNotEmpty(),
            "phaseDeclarations" to phaseDeclarations.isNotEmpty(),
            "jobDeclarations" to jobDeclarations.isNotEmpty(),
            "jobTemplateDeclarations" to jobTemplateDeclarations.isNotEmpty(),
            "entityRefDeclarations" to entityRefDeclarations.values.any { it.isNotEmpty() },
        )
        return faces.filterValues { it }.keys.joinToString(",")
    }

    /** 私有维度只有内层真的列了至少一个 `#DIM` 才算声明。 */
    private fun Map<String, Map<String, List<DimSpec>>>.hasAnyDim(): Boolean =
        values.any { byFunction -> byFunction.values.any { it.isNotEmpty() } }

    private fun DeclarationSnapshot.isDeclarationFree(): Boolean =
        globalDims.isEmpty() &&
            !privateDims.hasAnyDim() &&
            declaredCsvKeywords.values.none { it.isNotEmpty() } &&
            effectiveCsvKeywords.values.none { it.isNotEmpty() } &&
            csvValueCells.isEmpty() &&
            componentSchemas.isEmpty() &&
            entityArchetypes.isEmpty() &&
            relationshipSchemas.isEmpty() &&
            hookDeclarations.isEmpty() &&
            interactionHookDeclarations.isEmpty() &&
            phaseDeclarations.isEmpty() &&
            jobDeclarations.isEmpty() &&
            jobTemplateDeclarations.isEmpty() &&
            entityRefDeclarations.values.none { it.isNotEmpty() }
}
