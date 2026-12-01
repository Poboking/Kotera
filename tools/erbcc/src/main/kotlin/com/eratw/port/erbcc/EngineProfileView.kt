package com.eratw.port.erbcc

import com.eratw.port.core.compat.CapabilityEntry
import com.eratw.port.core.compat.CapabilityStatus
import com.eratw.port.core.compat.EngineCapabilities
import com.eratw.port.core.fn.BuiltinRegistry
import com.eratw.port.core.fn.Builtins
import com.eratw.port.core.fn.EngineSurface
import com.eratw.port.core.proc.EngineProfiles
import com.eratw.port.erbcc.compile.CompileFailure
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale

/**
 * erbcc 侧的目标引擎档位视图（B6 ENGC-3b）。
 *
 * 职责：把 `--engine-profile &lt;profile_id&gt;` 的值解析到 core-vm 权威档位表
 * [EngineProfiles.TARGETS]（profileId 唯一事实出处，erbcc 不抄档位表），并持有该档
 * **函数面**的可见性视图 [surface]（复用运行期同源的 [EngineSurface]：可见名 =
 * `functionsOf` ∪ PORT_EXTENSIONS 再与实际 registry 取交集，未实装名不枚举）。
 *
 * ## 命令面的接线缝（TODO(wiring)：需组长在 core-vm 侧解锁）
 *
 * scan 行首过滤与 `--engine-report` 的 unknownCommands 收集需要「目标档行首合法集」=
 * 目标档命令集 ∪ 函数集 ∪ PORT_EXTENSIONS ∪ 结构码（与 B4 审计同一口径，判据见契约
 * ENGCOMPAT §8.0.6）。名单唯一来源是生成物 `EngineProfileData`，但它是 core-vm 的
 * `internal object`（跨模块不可见，2026-11-12 探针编译实测：erbcc 引用即报
 * "it is internal in file"）。**已接线**（组长落 main@579240a3e）：[EngineProfiles.legalStatementNames]
 * 是 B6 公开门面（= `CompatCommandAudit.allowedNames` 唯一委托，运行期 B4 审计与编译期
 * erbcc 扫描同源），[statementAllowedNames] 直接消费它，不复制名单。
 */
class EngineProfileView private constructor(val target: EngineProfiles.Target) {

    /** 目标引擎家族（视图的构造参数，函数面按它查询）。 */
    val family get() = target.family

    /**
     * 函数面可见性（ENGC-3 语义，与运行期同源）：[EngineSurface.builtinVisible] 只认
     * 目标档声明且已实装的名字；被裁名走调用方的「未定义函数」既有路径。
     */
    val surface = EngineSurface(target.family)

    /**
     * 目标档**行首合法集**（大写口径）：命令集 ∪ 函数集 ∪ PORT_EXTENSIONS ∪
     * 结构码（`__NULL__` / `SET` / `METHOD`），单源 = [EngineProfiles.legalStatementNames]
     * （B6 公开门面，与 B4 运行期审计同一判据）。行首标识符不在此集 ⇒ 走既有
     * InvalidLine / 解析失败路径（I4），不新增报错文案。
     */
    val statementAllowedNames: Set<String> get() = EngineProfiles.legalStatementNames(target.family)

    companion object {

        /** 按 profileId 查权威档位表；未知 id 返回 null（调用方给支持表报错，退出码 2 档）。 */
        fun of(profileId: String): EngineProfileView? =
            EngineProfiles.target(profileId)?.let { EngineProfileView(it) }

        /**
         * 未知 profileId 的 stderr 工具面报错正文（不含 `错误: ` 前缀）：点名收到的值
         * 并列出支持表（三行 profileId / engine / version，与 [EngineProfiles.TARGETS]
         * 同序）。这是构建工具面文案，不是玩家 UI 文案，允许直排字面量。
         */
        fun unknownProfileMessage(profileId: String): String = buildString {
            append("未知的 --engine-profile 档位: '$profileId'（支持表:）")
            for (t in EngineProfiles.TARGETS) {
                append("\n  ").append(t.profileId).append("  （engine=").append(t.engine)
                    .append("  version=").append(t.version).append("）")
            }
        }
    }
}

/**
 * `--engine-profile` 参数的解析结果（CLI 面与测试面的共同判据）。
 *
 * [Absent] 是 I7 的关键形状：未给 flag = 零过滤，行为与产物必须和今天逐字节一致，
 * 不许有「缺省档过滤」。[Bad] 的正文来自 [EngineProfileView.unknownProfileMessage]，
 * CLI 层打 stderr 后走退出码 2（`err()` 同档）。
 */
internal sealed interface EngineProfileArg {

    /** 未给 flag：零过滤。 */
    data object Absent : EngineProfileArg

    /** 合法档位：持有视图。 */
    data class Present(val view: EngineProfileView) : EngineProfileArg

    /** 未知 profileId：正文含支持表，CLI 层按参数错误（退出码 2）处理。 */
    data class Bad(val message: String) : EngineProfileArg
}

/**
 * 解析 `--engine-profile` 的值：`null`（未给）→ [EngineProfileArg.Absent]；
 * 在 [EngineProfiles.TARGETS] 内 → [EngineProfileArg.Present]；否则
 * [EngineProfileArg.Bad]（正文含支持表）。
 *
 * internal 供测试源集逐字钉住三档映射与支持表文案；CLI 各命令的参数循环都经此单点。
 */
internal fun parseEngineProfileArg(raw: String?): EngineProfileArg = when (raw) {
    null -> EngineProfileArg.Absent
    else -> {
        val view = EngineProfileView.of(raw)
        if (view == null) EngineProfileArg.Bad(EngineProfileView.unknownProfileMessage(raw))
        else EngineProfileArg.Present(view)
    }
}

/**
 * `--engine-report` 的配对校验：报告只在 compile 且与 `--engine-profile` 同用时合法。
 * 返回 null = 校验通过；非 null = 参数错误正文（CLI 层走退出码 2）。
 */
internal fun engineReportArgError(reportGiven: Boolean, profileGiven: Boolean): String? =
    if (reportGiven && !profileGiven) {
        "--engine-report / --engine-report-md 需要配合 --engine-profile 使用" +
            "（报告描述的是某一目标档的缺口；不带档位时请去掉报告参数）"
    } else {
        null
    }

/** 报告里一条 unknown 命中：名字 + 相对路径（正斜杠口径）+ 行号。 */
class EngineReportRow(val name: String, val file: String, val line: Int)

/**
 * 报告 `unsupported` 段（不支持面）的行类别常量（机器可读，JSON 原样输出）。
 *
 * 三态各自对应一个**既有**数据面（不新增编译期收集点，见 [EngineReportCompat.unsupported]）：
 * - [COMMAND]：行首命令不在目标档行首合法集内（数据面 = [EngineReport.unknownCommands]）；
 * - [FUNCTION]：目标档函数视图里不可见且非用户函数的调用（数据面 = [EngineReport.unknownFunctions]）；
 * - [CONSTRUCT]：装载期构造不支持或解析/编译失败（数据面 = `CompileResult.failures`）。
 */
object EngineReportCategory {

    /** 行首命令缺失（目标档命令集不认该名字）。 */
    const val COMMAND = "command"

    /** 函数面缺失（目标档函数视图不认该名字，且它不是语料内用户函数）。 */
    const val FUNCTION = "function"

    /** 构造/解析类失败（含语料自身语法错误；[EngineReportUnsupported.detail] 带行号来源标注）。 */
    const val CONSTRUCT = "construct"

    /** 方言/语法扩展缺失（能力面 `syntax_extensions` 轴，MISSING/TODO；detail = 证据锚）。 */
    const val SYNTAX = "syntax"

    /** 原生函数缺失（能力面 `native_functions` 轴，MISSING/TODO；detail = 证据锚）。 */
    const val NATIVE = "native"

    /** 变量保留名缺口（能力面 `variable_reservations` 轴；契约词表只有 RESERVED/FREE，此处留统一出口）。 */
    const val VARIABLE = "variable"
}

/**
 * `unsupported` 段的一行：一条「目标档不支持」的命中。
 *
 * 与 [EngineReportRow] 的差异只在报告面：多了 [category]（见 [EngineReportCategory]）与
 * [detail]。[detail] 的语义按来源分三种：
 * - 语料命令/函数缺口：恒空串（定位看 `file:line`）；
 * - 构造/解析失败：给 [CompileFailure.lineSource]（行号来源标注），且 [name] = 失败正文
 *   （构造描述）—— 这三列合起来才能区分「引擎缺该构造」与「语料自己写错」；
 * - 能力面缺口（[EngineReportCategory.SYNTAX] / NATIVE 及能力面补的 command 行）：
 *   `file` 空串、`line` = [EngineReportCompat.NO_SOURCE_LINE]，[detail] = 证据锚原文
 *   （`reference/<tree>/<file>:<line>`，契约 SCHEMA-CONTRACT §2.1）。
 */
class EngineReportUnsupported(
    val name: String,
    val file: String,
    val line: Int,
    val category: String,
    val detail: String = "",
)

/**
 * 报告 `nativeFunctions` 段（原生函数需求）的状态常量。
 *
 * 定义口径（判定代码 = [EngineReportCompat.nativeFunctions]，证据面 = `Builtins.registry`）：
 * - [AVAILABLE]：Kotera 注册表**有真实现**，只是目标档声明里没有该名字 —— 补档声明即可用；
 * - [HOST]：Kotera 以**占位**注册（`BuiltinRegistry.registerUnimplemented`，属图像/音频/存档/
 *   网络等宿主能力面）：名字认得、实现待宿主通道提供，当前调用抛「函数尚未实现」；
 * - [MISSING]：注册表**完全没有**该名字 —— 既非 VM 内建也非宿主能力占位，需人工确认是
 *   他引擎原生函数还是语料自定义函数漏定义。
 */
object EngineReportNativeStatus {

    /** 移植已实装，仅目标档不声明。 */
    const val AVAILABLE = "available"

    /** 宿主能力面占位（尚未实现，等宿主通道）。 */
    const val HOST = "host"

    /** 移植与占位表都不认识的名字。 */
    const val MISSING = "missing"
}

/**
 * `nativeFunctions` 段的**判定依据**常量（机器可读；与 [EngineReportNativeStatus] 一一对应，
 * 让消费者不必从状态反推断依据）。
 */
object EngineReportNativeBasis {

    /** 注册表命中且非占位 = 有真实现。 */
    const val IMPLEMENTED = "registry-implemented"

    /** 注册表命中但仍是占位（`registerUnimplemented` 登记、真实现未覆盖）。 */
    const val PLACEHOLDER = "registry-placeholder"

    /** 注册表无此名。 */
    const val UNREGISTERED = "registry-unregistered"

    /** 能力面 `native_functions` 轴登记为 HOST（宿主通道提供）；anchor 透传为该条证据。 */
    const val CAPABILITY_HOST = "capability-host"
}

/**
 * `nativeFunctions` 段的一行：语料在目标档下调用、但目标档函数面不收的一个名字，
 * 按 Kotera 注册表现状定性（[status] / [basis] 见 [EngineReportNativeStatus] /
 * [EngineReportNativeBasis]）。
 *
 * [file] 沿用 [EngineReportRow] 的既有口径：编译期函数池统一编译、`FuncCall` 节点无源文件维度
 * ⇒ 恒空串（消费方按「名字 + 行号」使用）。
 */
class EngineReportNativeFunction(
    val name: String,
    val file: String,
    val line: Int,
    val status: String,
    val basis: String,
    /** 证据锚（能力面 `native_functions` 条目的 anchor 原文）；语料驱动行恒空串。 */
    val anchor: String = "",
)

/**
 * 报告扩展段（JSON schema 1 内的**只增不改**扩展，形状契约见 `docs/compat-report.md`）的装配逻辑。
 *
 * 两个段都是既有数据面的**二次投影**，本对象不新增任何编译期收集点、不碰产物字节：
 * - [unsupported]：命令缺口 ← [EngineReport.unknownCommands]；函数缺口 ←
 *   [EngineReport.unknownFunctions]；构造缺口 ← 既有 `CompileResult.failures`；
 *   能力面缺口 ← 目标档 `EngineCapabilities` 四轴（commands / syntax_extensions /
 *   variable_reservations / native_functions；MISSING/TODO 才算缺口 —— 变量轴的
 *   RESERVED/FREE **不是缺口**，按契约 §5 不进报告，但统一出口留 `variable` 类别）；
 * - [nativeFunctions]：能力面 `native_functions` 的 HOST 条目先出（带 anchor 证据），
 *   其余函数缺口逐名查 `Builtins.registry` 定性（真实现 / 占位 / 不认识）。
 *
 * 为什么不直接在 [EngineReport.writeJson] 里就地推导：定性要查注册表与能力面（core-vm 事实），
 * 写成独立单点才能被定向单测逐态钉住，JSON 写出端只负责形状。
 */
object EngineReportCompat {

    /** 能力面无源位置的口径：这些行来自引擎事实/证据锚，不指向语料某一行。 */
    const val NO_SOURCE_LINE = -1

    /** 能力面里算「缺口」的状态（契约 §5：MISSING/TODO ⇒ 缺失类；FREE/RESERVED 不是错误）。 */
    private val CAPABILITY_MISSING = setOf(CapabilityStatus.MISSING, CapabilityStatus.TODO)

    /**
     * 把既有数据面拍平成 `unsupported` 段。
     *
     * 段序 = 命令（语料）→ 函数（语料）→ 构造（语料）→ 能力面四轴（commands → syntax_extensions
     * → variable_reservations → native_functions，轴内按名字排序），保证报告确定性。
     *
     * 构造行的行号取 [CompileFailure.displayLine]（1 基展示口径；失败无源行时原样保留负值，
     * 不伪造行号）。同一 `文件:行` 已有命令缺口行时不再重复出构造行（行首命令被拒会派生一条
     * 解析失败，两行会让缺口计数翻倍）；其余条目逐条保留、不截断（与既有 unknown 数组
     * 「计数以数组实际条数」同口径）。
     *
     * 能力面行：`file` = 空串、`line` = [NO_SOURCE_LINE]（无源位置，`detail` = 证据锚原文）。
     * 同一名字若语料侧已报缺口（命令轴对命令行、native 轴对函数行），能力面只作背景事实、
     * 不重复出条目 —— 报告行以「语料里的定位」为准，避免缺口计数翻倍。
     *
     * @param capabilities 目标档能力面（缺省空 = 不追加任何能力面行；旧的纯语料装配行为不变）
     */
    fun unsupported(
        unknownCommands: List<EngineReportRow>,
        unknownFunctions: List<EngineReportRow>,
        failures: List<CompileFailure>,
        capabilities: EngineCapabilities = EngineCapabilities(),
    ): List<EngineReportUnsupported> {
        val rows = ArrayList<EngineReportUnsupported>(
            unknownCommands.size + unknownFunctions.size + failures.size +
                capabilities.commands.size + capabilities.syntaxExtensions.size +
                capabilities.nativeFunctions.size,
        )
        // 命令缺口行的 (file,line)：行首命令被拒本身会派生一条解析/编译失败，构造行会给同一
        // 位置再记一笔、把「缺口数」翻倍；同位置只留语义更准的命令行，构造类只补命令面没有的。
        val commandLocations = HashSet<String>()
        for (row in unknownCommands) {
            rows.add(EngineReportUnsupported(row.name, row.file, row.line, EngineReportCategory.COMMAND))
            if (row.file.isNotEmpty()) commandLocations.add(reportLocation(row.file, row.line))
        }
        val coveredCommands = rows.asSequence()
            .filter { it.category == EngineReportCategory.COMMAND }
            .mapTo(HashSet()) { it.name.uppercase(Locale.ROOT) }
        for (row in unknownFunctions) {
            rows.add(EngineReportUnsupported(row.name, row.file, row.line, EngineReportCategory.FUNCTION))
        }
        for (failure in failures) {
            if (reportLocation(failure.file, failure.displayLine) in commandLocations) continue
            rows.add(
                EngineReportUnsupported(
                    name = failure.message,
                    file = failure.file,
                    line = failure.displayLine,
                    category = EngineReportCategory.CONSTRUCT,
                    detail = failure.lineSource,
                ),
            )
        }
        val coveredFunctions = rows.asSequence()
            .filter { it.category == EngineReportCategory.FUNCTION }
            .mapTo(HashSet()) { it.name.uppercase(Locale.ROOT) }
        appendCapabilityRows(rows, capabilities.commands, EngineReportCategory.COMMAND, coveredCommands)
        appendCapabilityRows(rows, capabilities.syntaxExtensions, EngineReportCategory.SYNTAX, emptySet())
        appendCapabilityRows(rows, capabilities.variableReservations, EngineReportCategory.VARIABLE, emptySet())
        appendCapabilityRows(rows, capabilities.nativeFunctions, EngineReportCategory.NATIVE, coveredFunctions)
        return rows
    }

    /**
     * 把函数缺口定性成 `nativeFunctions` 段。
     *
     * 两路来源，能力面优先（它带锚）：
     * 1. 能力面 `native_functions` 的 HOST 条目（宿主通道提供）⇒ status=host、basis=capability-host、
     *    anchor 原文透传；
     * 2. 其余函数缺口逐名查 `Builtins.registry`：真实现 ⇒ available、占位 ⇒ host、无此名 ⇒ missing
     *    （单源 = 注册表；参数可注入只为让定向单测不依赖全局注册表的偶然内容）。
     *
     * 能力面已覆盖的名字不再重复出语料行（同一函数只报一次，带证据的那条优先）。
     * 判定顺序不能换：先 `get` 命中再 `isPlaceholder`（占位也是注册表命中），否则占位会被
     * 误判成 [EngineReportNativeStatus.MISSING]，「宿主能力待接」与「移植根本不认识」就混了。
     */
    fun nativeFunctions(
        unknownFunctions: List<EngineReportRow>,
        registry: BuiltinRegistry = Builtins.registry,
        capabilities: EngineCapabilities = EngineCapabilities(),
    ): List<EngineReportNativeFunction> {
        val rows = ArrayList<EngineReportNativeFunction>(unknownFunctions.size + capabilities.nativeFunctions.size)
        val covered = HashSet<String>()
        for ((name, entry) in capabilities.nativeFunctions.entries.sortedBy { it.key }) {
            if (entry.status != CapabilityStatus.HOST) continue
            val key = name.uppercase(Locale.ROOT)
            rows.add(
                EngineReportNativeFunction(
                    name = key,
                    file = "",
                    line = NO_SOURCE_LINE,
                    status = EngineReportNativeStatus.HOST,
                    basis = EngineReportNativeBasis.CAPABILITY_HOST,
                    anchor = entry.anchor.orEmpty(),
                ),
            )
            covered.add(key)
        }
        for (row in unknownFunctions) {
            val name = row.name.uppercase(Locale.ROOT)
            if (name in covered) continue
            val method = registry[name]
            val (status, basis) = when {
                method == null ->
                    EngineReportNativeStatus.MISSING to EngineReportNativeBasis.UNREGISTERED
                registry.isPlaceholder(method.name) ->
                    EngineReportNativeStatus.HOST to EngineReportNativeBasis.PLACEHOLDER
                else ->
                    EngineReportNativeStatus.AVAILABLE to EngineReportNativeBasis.IMPLEMENTED
            }
            rows.add(EngineReportNativeFunction(name, row.file, row.line, status, basis))
        }
        return rows
    }

    /** 能力面一轴 → 缺口行（只收 MISSING/TODO；已由语料侧覆盖的名字跳过；轴内按名字排序）。 */
    private fun appendCapabilityRows(
        rows: MutableList<EngineReportUnsupported>,
        axis: Map<String, CapabilityEntry>,
        category: String,
        covered: Set<String>,
    ) {
        for ((name, entry) in axis.entries.sortedBy { it.key }) {
            val key = name.uppercase(Locale.ROOT)
            if (entry.status in CAPABILITY_MISSING && key !in covered) {
                rows.add(
                    EngineReportUnsupported(
                        name = key,
                        file = "",
                        line = NO_SOURCE_LINE,
                        category = category,
                        detail = entry.anchor.orEmpty(),
                    ),
                )
            }
        }
    }

    /** 行定位键（正斜杠归一，与 JSON 输出同一口径）；同一位置的去重判定只认这一份。 */
    private fun reportLocation(file: String, line: Int): String = file.replace('\\', '/') + ":" + line
}

/**
 * `--engine-report` 的 JSON 报告（形状契约见 ENGCOMPAT §8.0.3 与 `docs/compat-report.md`；
 * 旧字段名与顺序不许改，扩展只许**只增不改**——老消费者忽略未知键即不受影响）：
 *
 * ```
 * {"schema":1,"profile":"v24_1824","engine":"v24","version":"1824+v24","corpus":"<绝对路径>",
 *  "counts":{"files":N,"compiled":N,"parseFailures":N,"unknownCommands":N,"unknownFunctions":N,
 *            "unsupported":N,"nativeFunctions":N},
 *  "unknownCommands":[{"name":"SETBGIMAGE","file":"<相对路径>","line":120}],
 *  "unknownFunctions":[...],
 *  "unsupported":[{"name":"SETBGIMAGE","file":"<相对路径>","line":121,"category":"command","detail":""},
 *                 {"name":"STOPBGM","file":"","line":-1,"category":"command","detail":"reference/…:430"}],
 *  "nativeFunctions":[{"name":"SQL_CONNECT","file":"","line":8,"status":"available",
 *                      "basis":"registry-implemented","anchor":""}]}
 * ```
 *
 * 语义：即使 compile 最终按 strict 模式解析失败退出非零，报告也要完整写出已收集的
 * 全部 unknown 命中（先写报告、后取退出码）；unknown 数组的计数以数组实际条数为准。
 *
 * 扩展段（[unsupported] / [nativeFunctions]）回答「这个语料/档位缺哪些构造、哪些命令、
 * 哪些原生函数」：段由 [EngineReportCompat] 从既有数据面二次投影，缺省空表 ——
 * 缺省装配（不带扩展段）时报告的旧字段与旧顺序逐字节不变，新段渲染为空数组。
 * 老字段 [unknownCommands] / [unknownFunctions] 原样保留（只做「段内更细的定性」，
 * 不取代它们；防止旧渲染器掉字段）。
 */
class EngineReport(
    val profile: String,
    val engine: String,
    val version: String,
    val corpusRoot: Path,
    val files: Int,
    val compiled: Int,
    val parseFailures: Int,
    val unknownCommands: List<EngineReportRow>,
    val unknownFunctions: List<EngineReportRow>,
    /** 不支持面（构造/命令/函数）细表；缺省空表 = 旧调用点行为不变。 */
    val unsupported: List<EngineReportUnsupported> = emptyList(),
    /** 原生函数需求细表（按 Kotera 注册表现状定性）；缺省空表 = 旧调用点行为不变。 */
    val nativeFunctions: List<EngineReportNativeFunction> = emptyList(),
) {

    /** 写出 JSON（UTF-8，紧凑两空格缩进的形状与 §8.0.3 示例一致的字段序）。 */
    fun writeJson(path: Path) {
        val sb = StringBuilder()
        sb.append("{\n")
        sb.append("  \"schema\": 1,\n")
        sb.append("  \"profile\": ").append(quote(profile)).append(",\n")
        sb.append("  \"engine\": ").append(quote(engine)).append(",\n")
        sb.append("  \"version\": ").append(quote(version)).append(",\n")
        sb.append("  \"corpus\": ").append(quote(corpusRoot.toString())).append(",\n")
        // 旧五项（files…unknownFunctions）保持原字段名与原顺序；扩展计数只追加在尾，
        // 老消费者按键取值不受影响（只增不改，见 docs/compat-report.md）。
        sb.append("  \"counts\": {\"files\": $files, \"compiled\": $compiled, ")
            .append("\"parseFailures\": $parseFailures, ")
            .append("\"unknownCommands\": ${unknownCommands.size}, ")
            .append("\"unknownFunctions\": ${unknownFunctions.size}, ")
            .append("\"unsupported\": ${unsupported.size}, ")
            .append("\"nativeFunctions\": ${nativeFunctions.size}},\n")
        sb.append("  \"unknownCommands\": [")
        appendRows(sb, unknownCommands)
        sb.append("],\n")
        sb.append("  \"unknownFunctions\": [")
        appendRows(sb, unknownFunctions)
        sb.append("],\n")
        // 扩展段（v1.1 只增不改）：恒存在、空表写 [] —— 消费者不必区分「缺字段」与「零缺口」。
        sb.append("  \"unsupported\": [")
        appendUnsupportedRows(sb, unsupported)
        sb.append("],\n")
        sb.append("  \"nativeFunctions\": [")
        appendNativeFunctionRows(sb, nativeFunctions)
        sb.append("]\n")
        sb.append("}\n")
        path.parent?.let { Files.createDirectories(it) }
        Files.writeString(path, sb.toString())
    }

    private fun appendRows(sb: StringBuilder, rows: List<EngineReportRow>) {
        rows.forEachIndexed { i, r ->
            if (i > 0) sb.append(",")
            sb.append("\n    {\"name\": ").append(quote(r.name))
                .append(", \"file\": ").append(quote(r.file.replace('\\', '/')))
                .append(", \"line\": ").append(r.line).append("}")
        }
        if (rows.isNotEmpty()) sb.append("\n  ")
    }

    /** `unsupported` 段：name/file/line 与旧行同形，尾部追加 category + detail（形状见 docs/compat-report.md）。 */
    private fun appendUnsupportedRows(sb: StringBuilder, rows: List<EngineReportUnsupported>) {
        rows.forEachIndexed { i, r ->
            if (i > 0) sb.append(",")
            sb.append("\n    {\"name\": ").append(quote(r.name))
                .append(", \"file\": ").append(quote(r.file.replace('\\', '/')))
                .append(", \"line\": ").append(r.line)
                .append(", \"category\": ").append(quote(r.category))
                .append(", \"detail\": ").append(quote(r.detail)).append("}")
        }
        if (rows.isNotEmpty()) sb.append("\n  ")
    }

    /** `nativeFunctions` 段：name/file/line 与旧行同形，尾部追加 status + basis。 */
    private fun appendNativeFunctionRows(sb: StringBuilder, rows: List<EngineReportNativeFunction>) {
        rows.forEachIndexed { i, r ->
            if (i > 0) sb.append(",")
            sb.append("\n    {\"name\": ").append(quote(r.name))
                .append(", \"file\": ").append(quote(r.file.replace('\\', '/')))
                .append(", \"line\": ").append(r.line)
                .append(", \"status\": ").append(quote(r.status))
                .append(", \"basis\": ").append(quote(r.basis))
                .append(", \"anchor\": ").append(quote(r.anchor)).append("}")
        }
        if (rows.isNotEmpty()) sb.append("\n  ")
    }

    /** JSON 字符串转义（与 Main.kt 的 CLI 报告转义同一形状：引号/反斜杠/控制字符）。 */
    private fun quote(s: String): String {
        val sb = StringBuilder("\"")
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (c < ' ') sb.append("\\u%04x".format(c.code)) else sb.append(c)
            }
        }
        sb.append("\"")
        return sb.toString()
    }
}
