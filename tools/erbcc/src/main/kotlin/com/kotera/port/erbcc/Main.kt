// FROZEN (K10 / M7, 2026-12-19): Kotlin erbcc 编译器只保留为旧链对照与应急参照；
// 生产默认编译入口是 devtools/rustcc_entry.py -> tools/erbcc-rs（Rust 前端）。
// 不再新增功能或修补语义；旧 Kotlin 链退役/删除属 K11。
package com.kotera.port.erbcc

import com.kotera.port.core.compat.NativePluginData
import com.kotera.port.core.lexer.CharStream
import com.kotera.port.core.policy.ErbDisablePlan
import com.kotera.port.core.policy.ErbPatchPolicy
import com.kotera.port.core.policy.NativePluginAssembly
import com.kotera.port.erbcc.audit.Finding
import com.kotera.port.erbcc.audit.FindingKind
import com.kotera.port.erbcc.audit.ReachabilityAudit
import com.kotera.port.erbcc.audit.ReachabilityExpect
import com.kotera.port.erbcc.audit.ReachabilityReport
import com.kotera.port.erbcc.audit.SymbolLinkAudit
import com.kotera.port.erbcc.compile.ArtifactFreshness
import com.kotera.port.erbcc.compile.CorpusCompile
import com.kotera.port.erbcc.compile.ErbcArtifacts
import com.kotera.port.erbcc.compile.ErbModuleCompiler
import com.kotera.port.erbcc.compile.ErhLoadAudit
import com.kotera.port.erbcc.compile.decodeRenameDic
import com.erbcc.bridge.droppedByUnresolvableDim
import com.kotera.port.core.lexer.ErbLexer
import com.kotera.port.core.lexer.LexEndWith
import com.kotera.port.core.lexer.LexAnalyzeFlag
import com.kotera.port.core.lexer.LexError
import com.kotera.port.core.lexer.LexWarning
import com.kotera.port.core.lexer.LineKind
import com.kotera.port.core.lexer.LogicalLineReader
import com.kotera.port.core.lexer.OperatorCode
import com.kotera.port.core.lexer.Token
import com.kotera.port.core.proc.EngineProfiles
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import kotlin.io.path.Path
import kotlin.io.path.isRegularFile
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.system.exitProcess

// erbcc —— EraBasic 编译器 CLI
// M1 阶段：scan 子命令 —— 全量语料词法扫描与异常报告
//
// 扫描模型对齐原版装载期两级结构：
//   1. EraStreamReader.ReadEnabledLine（逻辑行/预处理/置換名替换）→ LogicalLineReader
//   2. LogicalLineParser.ParseLine 第一级分派（LogicalLineParser.cs:385-570）：
//      行首标识符命中 funcDic（指令/方法）→ 指令行，参数延后到语句层（M2）；
//      否则走赋值两段式 Analyse(Operator, None) + ReadAssignmentOperator。
//      该路径上抛出的 CodeEE 在原版同样是装载期错误（ParseLine 捕获后记为 InvalidLine）。
//
// 编译输入判定（定稿，spec: ErbLoader.cs:256、Process.cs:801-870，见 specs/loader.md 附录 C）：
//   erbcc 编译输入 = 全量目录扫描的全部 .ERB（ERH 另走 ERH 规约），与 lazyloadingfiles.dat 完全解耦。
//   索引只决定「急切装载 vs 运行期懒装载」：索引内文件被 ErbLoader.cs:256 的
//   !LazyLoadingFiles.Contains() 排除在急切装载之外，但懒文件按 lazyloading.dat 的
//   函数名→文件表在运行期取回并完整解析（Process.cs:711）。因此全量编译的判定不变。
//   scan 默认策略为 all；index/union/engine 三策略仅作报告对比数据保留。

/**
 * `--help` / 无参数 / 参数错误路径共用的用法正文（单一份，不许两处各写一套）。
 *
 * 目标档名单**不写死在这段字符串里**：`--engine-profile` 那段从
 * [EngineProfiles.TARGETS] 运行时渲染（CONTRACT-ENGCPL E1 的 erbcc 面）——
 * 加一家引擎/一档只改 `specs/engine-profiles.input.yaml` 再重生成，本文件一个字都不用动；
 * `EngineProfileArgsTest` 的「每个 profileId 都出现在 help 正文里」用例把这条钉成机器事实。
 */
private val USAGE_TEXT: String = """erbcc - EraBasic 编译器 (kotera-android)

用法:
  erbcc scan --corpus <ERB目录> [--use-index <lazyloadingfiles.dat>] [--rename <_Rename.csv>] [--out <报告目录>]
  erbcc symbols --corpus <ERB目录> [--json <输出文件>]
  erbcc compile --corpus <ERB目录> --out <产物目录> [--limit <N>] [--mode strict|compat] [--allow-parse-failures <容错清单>] [--require-fold] [--foreign-corpus] [--native-plugins <id[,id...]>]
  erbcc check --corpus <ERB目录> [--out <产物目录>]
  erbcc audit --corpus <ERB目录> [--game-root <游戏根>] [--out <TSV文件>] [--limit <N>] [--strict] [--allow <白名单>]
  erbcc audit --corpus <ERB目录> [--game-root <游戏根>] --roundtrip [--artifact-dir <产物目录>] [--limit <N>]
  erbcc dump-builtins [--out <tsv>]     # 内建函数语义表（Rust 腿读表，替代手抄）
  erbcc dump-opcodes [--out <tsv>]      # 指令/语句表：opcode 编号 + 别名 + kind 段
  erbcc dump-fold [--out <tsv>]         # 常量折叠探针（输入 → 折叠结果，非「可折名单」）
  erbcc dump-tokens <语料根> [--limit N] [--out <tsv>]  # 词法面夹具：逻辑行 + 逐行 token（P2-1 对拍面）
  erbcc dump-funcodes [--out <tsv>]      # FunctionCode 全枚举 + BY_NAME（语句名→语句码真源）
  erbcc dump-stmt <语料根> [--limit N] [--out <tsv>]  # 语句分派夹具：类名/语句码/参数形态（P2-2a 对拍面）
  erbcc dump-expr <语料根> [--limit N] [--out <tsv>]  # 表达式层夹具：参数原文→表达式列表（P2-2b/c 对拍面）
  erbcc dump-args <语料根> [--limit N] [--out <tsv>]  # 参数层夹具 B1：单表达式/常量族的形态与常量身份
  erbcc --help
  erbcc --version

--engine-profile <profile_id>（scan/compile/check/audit 通用，目标引擎档位过滤）:
  profile_id ∈ EngineProfiles.TARGETS（${EngineProfiles.TARGETS.joinToString(" / ") { it.profileId }}）；
  未知 id 退出码 2 并列出支持表。不带此 flag = 零过滤：行为与产物和不带时逐字节一致。
  check 无过滤面（新鲜度检查不消费档位），仅做参数校验与解析。

symbols 选项（@标签符号表，规约见 specs/loader.md 附录 D）:
  --corpus          游戏数据根（ERB 语料所在目录）
  --json            追加写出机器可读的符号表摘要
  --collator-check  比较器自检：ja-JP Collator 与序数比较各跑一遍，对比重名胜者与事件执行序
  --ordinal         改用序数文件名排序（默认 ja-JP Collator，见 ADR-006）

compile 选项（全量语料 → .erbc 产物 + 确定性 manifest，规约见 specs/erbc-format.md）:
  --corpus      游戏数据根（ERB 语料所在目录）
  --out         产物输出目录（默认 tools/erbcc/erbc-out/；落成 <out>/erbc.v1/{program.erbc,program.meta,manifest.txt}）
  --limit       只编译前 N 个文件（调试用；manifest 会注明，正式产物必须全量）
  --mode        strict | compat（缺省 strict）
                strict：任何解析失败都拒落盘（出包默认，防编译器回归被吞）。
                compat：配合 --allow-parse-failures 使用，清单内失败切片降级为 THROW 空体桩
                （运行到该函数时抛原版 Lang.Error.CalledFailedFunc 文案，等价原版
                「该函数不可用」，而不是静默返回默认值）；manifest 追加 degraded-slices 段随包留痕。
  --allow-parse-failures <清单>
                容错档清单（每行 `相对路径:行号`，`#` 开头为注释）。仅 --mode compat 接受。
                清单外的任何失败、或清单项未命中（源已修好/行号漂移）一律退出码 1。
  --require-fold  正式产物口径：要求常量关键字解析期折叠的数据面完整（CSV/系统名表/ERD 表）。
                数据面缺失时折叠会静默归零、产物退回运行期按名查表，故这里直接退出码 1。
                gradle :tools:erbcc:compileCorpus 恒带此开关，手工调试可不带。
  --foreign-corpus
                声明本语料根是第三方游戏（= gradle `-PkoteraForeignCorpus=1` 同一身份）。
                ERD 一项随之按官方口径放宽：没有用户 ERD 表不是错误（ErhLoader.cs:274-283），
                只对 eraTW 语料保留「ERD 表必须非空」的打包判据。
  --native-plugins <id[,id...]>
                本次启用的 NativePlugin id 逗号表（账本 = specs/native-plugins.input.yaml 的 enabled）。
                缺省 = 账本 `enabled: true` 集合（NativePluginData.ENABLED_IDS，与 app / 出包脚本
                同一个单源）；显式 none/off/0/false = 不启用任何插件（仅回归对拍）；未知 id 退出码 2。
                启用插件的 constOverrides 在两处常量折叠面生效（中和语料里烧死的 API key 等
                敏感字面值，不改磁盘字节），宿主按同一集合注册适配器。
  --erb-disable <清单>
                **待适配档**追加规则（行式，`/` 结尾 = 目录前缀，# 注释）：现在不编译、
                将来可能重新适配的**非插件**补丁（specs/erb-disable.list）。插件的禁载
                不在这里写：账本里 `enabled: false` 的插件，其 erbPathPrefixes 由生成器派生进
                NativePluginData.DERIVED_ERB_DISABLE_RULES，恒生效、不可被本参数覆盖或绕过；
                清单规则若命中已启用插件拥有的路径，退出码 2（防「启用却被另一处禁掉」）。
  --erb-disable-permanent <清单>
                **永久档**规则（specs/erb-disable-permanent.list）：以后都不打算适配的脚本。
                与 --erb-disable 语法、判定、留痕完全相同，区别只在来源语义；构建期
                gradle compileCorpus 与出包链默认强制传入，无需也不能靠运行期开关绕过。
                两档规则 ∪ 账本派生表合并成 ErbDisablePlan 后一次判定，不复制判定逻辑。
                命中规则的 `.ERB` 脚本整体排除（.ERH 与标签保留，见 core ErbPatchPolicy KDoc），
                manifest 落 disabled-erb 段留痕。
  --engine-report <json 路径>
                输出目标档缺口报告（形状契约见 ENGCOMPAT §8.0.3；必须与 --engine-profile
                同用，否则退出码 2）。即使 compile 按 strict 模式解析失败退出非零，
                报告也完整写出已收集的全部 unknown 命中（先写报告、后取退出码）。
                报告 v1.1 起追加 unsupported（构造/命令/函数缺口）与 nativeFunctions
                （缺失/宿主/可用）两段，旧字段名与顺序不变。
  --engine-report-md <md 路径>
                把同一份报告渲染成 Markdown（人类可读；段与取值口径见扩展段契约）。
                必须与 --engine-profile 同用；可与 --engine-report 同给或单独给，
                缺省不落盘（旧命令行行为零变化）。
  退出码        0 = 成功并落盘；1 = 编译/构建失败（stderr 逐条给 文件:行号，不落盘）；2 = 参数错误
  侧车          program.meta 是装载期元数据（函数元数据 / #DIM / 标签 / 数据节 / 宏表），
                与 program.erbc 成对分发；装载侧用 ProgramLoader + BootMetadata.read 一起读。

check 选项（产物新鲜度：清单登记的源文件摘要 × 磁盘现状，见 ArtifactFreshness）:
  --corpus      语料根（与编译时同一路径；清单里的相对路径相对它）
  --out         产物目录（`compile --out` 传的那个；缺省 tools/erbcc/erbc-out）
  退出码        0 = 容器/侧车/源文件全对齐；1 = 有新鲜度问题（逐条 stderr，含「改源未重编」）；2 = 参数错误

audit 选项（装载期符号链接审计：解析期使用点 × 运行期真实命名空间）:
  --corpus      语料根（通常 <gameRoot>/ERB）
  --game-root   游戏根（含 CSV/ 与 emuera.config；缺省 = corpus 的父目录）
  --out         未绑定符号 TSV（缺省 tools/erbcc/symbol-audit/unresolved-symbols.tsv）
  --limit       只切片前 N 个文件（调试用）
  --strict      有硬差异时退出码 1（未绑定变量/关键字/#DIM 注册失败等；动态关键字下标不计）
  --allow       白名单 TSV（每行 `<kind>\t<name>` 或 `<kind>\t<functionKey>\t<name>`；# 开头为注释）；不是合法 UTF-8 ⇒ 退出码 2 拒绝（不做有损解码，且在落任何产物之前挡下）；文件不存在不是错误 —— 打一行提示后按空白名单处理
  --reachability 追加可达性/可移植性报告（缺省关；审计的 stdout/退出码/TSV 与不带本开关时逐字节相同）：根 = 事件名（IdentifierDictionary.cs:72-89）∪ 系统名（:91-135），BFS 给可达集与深度；静态不可判定的调用落成 dynamic-call 行（报告是下界）；可达函数上的 CLIENTWIDTH/CLIENTHEIGHT/GETFONT/GGETFONT*/GDRAWTEXT 按 persist/display/unknown 分级
  --reach-out    可达性报告 TSV（缺省 = --out 同目录的 reachability.tsv；仅 --reachability 时生效）
  --reach-expect 可达性读数对拍基线（仅 --reachability 时生效，与 --reach-write-expect 互斥）：基线是纯 ASCII key=value（version=1 + roots/reachable/dynamicCalls/portability/persist 五项计数 + 全表 TSV 的 tsvSha256）；六项全等 ⇒ 追加一行「reachability 基线一致」；任一漂移 ⇒ stderr 逐字段一行「reachability 基线不一致：<field> 期望 <a> 实际 <b>」并退出码 1；基线文件坏（非文件/缺字段/未知或重复字段/version 不认识/tsvSha256 不是 64 位小写十六进制）⇒ 退出码 2
  --reach-write-expect 把当前读数写成该基线文件（父目录不存在则创建；仅 --reachability 时生效），stdout 追加「reachability 基线已写入：<绝对路径>」
  退出码        0 = 审计完成且（--strict 时）无硬差异；1 = 编译失败或 --strict 下有硬差异、或可达性读数与基线有漂移；2 = 参数错误（含 `--allow` 白名单不是合法 UTF-8 的拒绝档，以及两个基线开关缺 --reachability 或互斥同给）

audit --roundtrip（CMP-79：落盘后再装载对账，审计口径改走 .erbc + program.meta 真装载链）:
  --roundtrip      编译 → 落盘 → ProgramLoader + BootMetadata.read 重建会话 → 与内存产物对账；
                   绿的判据 = 侧车模型逐字段 + runtimeGlobals/privateVars/systemVars 三读数 +
                   使用点名字集合哈希 + 容器语句/指令条数全部相等
  --artifact-dir   产物落盘目录（缺省临时目录：绿了自删、红了保留路径供复现）
  --out            对账明细 TSV（缺省 tools/erbcc/symbol-audit/roundtrip.tsv）
  退出码           0 = 对账全绿；1 = 任一项不等（或编译失败，不落盘）

scan 选项:
  --corpus      游戏数据根（ERB 语料所在目录，索引路径相对此目录）
  --use-index   lazyloadingfiles.dat 装载索引（提供 index/union 策略）
  --rename      _Rename.csv 置換名辞書（默认自动探测 <corpus>/../CSV/_Rename.csv）
  --out         报告输出目录（默认 tools/erbcc/scan-report/）

文件集策略（一次运行内全部执行并对比）:
  all    磁盘上全部 *.erb/*.erh
  index  仅 lazyloadingfiles.dat 索引内文件
  union  磁盘与索引的并集
"""

internal fun usageText(): String = USAGE_TEXT

/** 子命令 → 处理器。返回值即进程退出码（`scan`/`symbols` 的处理器不返回码，这里补 0）。 */
private val COMMANDS: Map<String, (List<String>) -> Int> = mapOf(
    "scan" to { a -> cmdScan(a); 0 },
    "symbols" to { a -> cmdSymbols(a); 0 },
    "compile" to ::cmdCompile,
    "compile-module" to ::cmdCompileModule,
    "check" to ::cmdCheck,
    "audit" to ::cmdAudit,
    "dump-builtins" to ::cmdDumpBuiltins,
    "dump-opcodes" to ::cmdDumpOpcodes,
    "dump-fold" to ::cmdDumpFold,
    "dump-tokens" to DumpTokens::run,
    "dump-funcodes" to DumpFuncodes::run,
    "dump-stmt" to DumpStmt::run,
    "dump-expr" to DumpExpr::run,
    "dump-args" to DumpArgs::run,
)

fun main(args: Array<String>) {
    exitProcess(dispatch(args))
}

private fun dispatch(args: Array<String>): Int = when {
    args.isEmpty() || args[0] == "--help" -> {
        println(usageText())
        0
    }
    args[0] == "--version" -> {
        println("erbcc ${com.kotera.port.core.Version.VERSION}")
        0
    }
    else -> COMMANDS[args[0]]?.invoke(args.drop(1)) ?: run {
        System.err.println("错误: 无法识别的参数: ${args.joinToString(" ")}")
        System.err.println("使用 --help 查看用法。")
        2
    }
}

// ---------------------------------------------------------------------------
// scan 子命令
// ---------------------------------------------------------------------------

/**
 * scan 子命令。
 *
 * internal（同 [cmdCompile] 先例）：合法参数路径不触发 [err] 的进程退出，测试源集
 * 直接调它对拍报告产物；参数错误路径仍走 [err]（会带测试 JVM 一起退出，测试不进）。
 */
internal fun cmdScan(args: List<String>) {
    var corpus: Path? = null
    var index: Path? = null
    var rename: Path? = null
    var out = Path("tools/erbcc/scan-report")
    var engineProfile: String? = null
    var i = 0
    while (i < args.size) {
        when (args[i]) {
            "--corpus" -> corpus = Path(args.getOrNull(++i) ?: err("--corpus 需要参数"))
            "--use-index" -> index = Path(args.getOrNull(++i) ?: err("--use-index 需要参数"))
            "--rename" -> rename = Path(args.getOrNull(++i) ?: err("--rename 需要参数"))
            "--out" -> out = Path(args.getOrNull(++i) ?: err("--out 需要参数"))
            "--engine-profile" -> engineProfile = args.getOrNull(++i) ?: err("--engine-profile 需要参数")
            else -> err("无法识别的 scan 参数: ${args[i]}")
        }
        i++
    }
    val profileArg = parseEngineProfileArg(engineProfile)
    if (profileArg is EngineProfileArg.Bad) err(profileArg.message)
    val profile = (profileArg as? EngineProfileArg.Present)?.view
    val corpusDir = corpus ?: err("缺少 --corpus 参数")
    if (!Files.isDirectory(corpusDir)) err("corpus 不是目录: $corpusDir")
    if (index != null && !index.isRegularFile()) err("use-index 不是文件: $index")
    if (rename == null) {
        val guess = corpusDir.toAbsolutePath().normalize().parent?.resolve("CSV/_Rename.csv")
        if (guess != null && guess.isRegularFile()) rename = guess
    }
    val renameDic = rename?.let { loadRenameDic(it) } ?: emptyMap()
    if (rename != null) System.err.println("置換名辞書: ${rename!!.fileName}（${renameDic.size} 项）")

    val report = ScanRunner(corpusDir, index, renameDic, profile).run()
    writeReports(report, out)
    printSummary(report)
}

private fun err(msg: String): Nothing {
    System.err.println("错误: $msg")
    exitProcess(2)
}

/**
 * 行式 ERB 禁载清单解析（两档清单共用的唯一读点）。
 *
 * 语法见 `specs/erb-disable.list` 头注：每行一条相对 ERB 根的路径规则，
 * `#` 与空行是注释；`/` 结尾 = 目录前缀，否则 = 精确文件路径。两档语法、校验、
 * 判定完全相同，只有来源语义不同，故共用一个解析器；[label] 仅用于报错定位。
 *
 * 规则校验与账本侧同口径（[NativePluginData] 的 `erbPathPrefixes` 也走同样的三条）：
 * 必须是相对 ERB 根、`/` 分隔、不含 `..`。旧的 `ErbPatchPolicy.Entry` 在构造期 require
 * 这三条，拆掉 Entry 后如果不补回来，`/abs/path` 或 `../x` 会被 [ErbPatchPolicy.normalize]
 * 悄悄折成相对路径——匹配不到只是不生效，最难查。
 */
private fun parseErbDisableRules(path: Path, label: String = "--erb-disable"): List<String> {
    if (!Files.isRegularFile(path)) err("$label 清单不是文件：$path")
    val rules = Files.readAllLines(path)
        .map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("#") }
    for (raw in rules) {
        if (raw.startsWith("/") || raw.startsWith("./")) {
            err("$label 规则必须是相对 ERB 根（去掉前导 '/' 或 './'）：$raw")
        }
        if (raw.contains('\\')) err("$label 规则用 '/' 分隔，不许反斜杠：$raw")
        if (raw.split('/').any { it == ".." }) err("$label 规则不许含 '..'：$raw")
    }
    System.err.println("[$label] 清单 $path：${rules.size} 条规则")
    return rules
}

/**
 * 两档禁载清单都不得覆盖**已启用插件**拥有的路径（编译器侧的账本互斥闸）。
 *
 * 失效模式：账本 `enabled: true`，但某张手写清单把它的目录禁掉 ⇒ 脚本编成空体、
 * 适配器照常注册、manifest 两段并存，玩家侧表现为「插件没生效」而编译/装载全绿。
 * 这里在落盘前直接退出码 2，与 `devtools/test_native_plugins.py` 的账本互斥闸同源；
 * 出包前的 `preflight_native_plugins` 还会在产物面再核一次。待适配档与永久档都过这道闸，
 * [label] 仅用于报错定位是哪一档冲突。
 */
private fun rejectEnabledPluginConflicts(
    rules: List<String>,
    enabledPrefixes: List<String>,
    file: Path,
    label: String = "--erb-disable",
) {
    if (enabledPrefixes.isEmpty()) return
    for (raw in rules) {
        val rule = ErbPatchPolicy.normalize(raw)
        val ruleIsDir = rule.endsWith("/")
        val hit = enabledPrefixes.firstOrNull { owned ->
            val p = ErbPatchPolicy.normalize(owned)
            val ownedIsDir = p.endsWith("/")
            when {
                // 精确文件规则落在插件目录里 / 就是插件拥有的文件。
                !ruleIsDir -> if (ownedIsDir) rule.startsWith(p, ignoreCase = true) else rule.equals(p, ignoreCase = true)
                // 目录规则覆盖插件目录，或把插件目录的上级目录一把禁掉。
                ownedIsDir -> rule.startsWith(p, ignoreCase = true) || p.startsWith(rule, ignoreCase = true)
                // 目录规则覆盖插件拥有的精确文件。
                else -> p.startsWith(rule, ignoreCase = true)
            }
        }
        if (hit != null) {
            err(
                "$label 清单 $file 的规则「$raw」命中已启用插件拥有的路径「$hit」。" +
                    "插件的启停只由账本 specs/native-plugins.input.yaml 的 enabled 决定，" +
                    "该清单只写非插件补丁；要禁这个插件请把账本改成 enabled: false 后重新生成。",
            )
        }
    }
}

// ---------------------------------------------------------------------------
// symbols 子命令：@标签符号表（specs/loader.md 附录 D）
// ---------------------------------------------------------------------------

private fun cmdSymbols(args: List<String>) {
    var corpus: Path? = null
    var jsonOut: Path? = null
    var collatorCheck = false
    var config = SymbolConfig()
    var i = 0
    while (i < args.size) {
        when (args[i]) {
            "--corpus" -> corpus = Path(args.getOrNull(++i) ?: err("--corpus 需要参数"))
            "--json" -> jsonOut = Path(args.getOrNull(++i) ?: err("--json 需要参数"))
            "--collator-check" -> collatorCheck = true
            "--ordinal" -> config = config.copy(collator = CollatorOption.ORDINAL)
            else -> err("无法识别的 symbols 参数: ${args[i]}")
        }
        i++
    }
    val corpusDir = corpus ?: err("缺少 --corpus 参数")
    if (!Files.isDirectory(corpusDir)) err("corpus 不是目录: $corpusDir")

    // `#DIM CONST` 求值留在本模块（core 侧 `build` 的注入点无缺省值，ADR-010）；
    // 本函数后文另有一个同名局部 `sizeConsts`，故此处用显式 lambda 而非 `::sizeConsts`。
    val table = LabelTable.build(
        corpusDir.toString(),
        config,
        sizeConsts = { m, d -> com.erbcc.bridge.sizeConsts(m, d) },
    )
    val st = table.stats()
    println("=== 符号表 ===")
    println("配置: IgnoreCase=${table.config.ignoreCase} SortFilenames=${table.config.sortFilenames} " +
        "DebugMode=${table.config.debugMode} Collator=${table.config.collator} " +
        "宏 ${table.config.macros.size} 个（含展开体） ERH #DIM CONST 声明 ${table.erhDimConsts.size} 条")

    // 尺寸常量收集前后对比：同一批函数体 #DIM 声明里「因尺寸不可求值而丢弃」的条数
    // （口径见 com.erbcc.bridge.droppedByUnresolvableDim；收集前 = 空常量表）
    val sizeConsts = com.erbcc.bridge.sizeConsts(table)
    var dropBefore = 0
    var dropAfter = 0
    val droppedNow = ArrayList<String>()
    for (key in table.nameKeys) {
        for (d in table.defsOf(key)) {
            for (s in d.dimSpecs) {
                if (s.droppedByUnresolvableDim(emptyMap())) dropBefore++
                if (s.droppedByUnresolvableDim(sizeConsts)) {
                    dropAfter++
                    if (droppedNow.size < 20) droppedNow.add("${d.file}:${d.lineNo} #DIM ${s.name} ${s.dims}")
                }
            }
        }
    }
    println("尺寸可解常量 ${sizeConsts.size} 个  不可求值丢弃声明: 收集前 $dropBefore → 收集后 $dropAfter")
    if (droppedNow.isNotEmpty()) {
        println("  仍不可求值（前 ${droppedNow.size} 条）:")
        droppedNow.forEach { println("    $it") }
    }

    println("定义 ${st.totalDefs}  唯一名 ${st.uniqueNames}  重名 ${st.duplicateNames}" +
        "（非事件 ${st.nonEventDuplicates} / 事件 ${st.eventDuplicates}）  被遮蔽 ${st.shadowedDefs}  方法 ${st.methodDefs}")

    val dups = table.duplicateGroups()
    if (dups.isNotEmpty()) {
        println()
        println("=== 重名组 ===")
        for (g in dups) {
            println("[${if (g.isEvent) "事件" else "非事件"}] @${g.key}  ${g.defs.size} 处")
            val order = if (g.isEvent) table.eventCallOrder(g.key) else listOf(g.winner)
            order.forEachIndexed { k, d ->
                val flags = buildString {
                    if (d.isMethod) append("#FUNCTION ")
                    if (d.isOnly) append("#ONLY ")
                    if (d.isPri) append("#PRI ")
                    if (d.isLater) append("#LATER ")
                    if (d.isSingle) append("#SINGLE ")
                }
                println("  ${k + 1}. ${d.file}:${d.lineNo} (fileIndex=${d.fileIndex}) $flags")
            }
            if (!g.isEvent) println("  生效: ${g.winner.file}:${g.winner.lineNo}")
        }
    }

    if (collatorCheck) {
        // spec: Config.cs:681 culture 排序的近似性自检（ADR-006）
        val c = LabelTable.collatorCheck(
            corpusDir.toString(),
            config,
            sizeConsts = { m, d -> com.erbcc.bridge.sizeConsts(m, d) },
        )
        println()
        println("=== 比较器自检（ja-JP Collator vs ORDINAL）===")
        println("文件数 ${c.files}  绝对位置位移 ${c.shiftedFiles}（含被动位移，仅供观察）")
        c.firstDivergence?.let { println("  首个位置差异: ${corpusDir.toAbsolutePath().normalize().relativize(Path(it))}") }
        println("重名定义文件 ${c.duplicateDefFiles.size} 个，两两相对次序翻转 ${c.duplicateDefInversions} / ${c.duplicateDefPairs} 对")
        println("重名组 ${c.duplicateGroups}  定义集合/次序翻转 ${c.winnerFlips.size}  事件执行序翻转 ${c.eventOrderFlips.size}")
        if (c.winnerFlips.isNotEmpty()) println("  翻转组(定义): ${c.winnerFlips.joinToString()}")
        if (c.eventOrderFlips.isNotEmpty()) println("  翻转组(事件序): ${c.eventOrderFlips.joinToString()}")
        println("结论: ${if (c.passed) "PASS（两比较器对本语料的重名解析结论一致）" else "FAIL（需人工核对上面的翻转组）"}")
    }

    if (jsonOut != null) {
        val sb = StringBuilder()
        sb.append("{\n  \"stats\": {\"totalDefs\": ${st.totalDefs}, \"uniqueNames\": ${st.uniqueNames}, ")
        sb.append("\"duplicateNames\": ${st.duplicateNames}, \"nonEventDuplicates\": ${st.nonEventDuplicates}, ")
        sb.append("\"eventDuplicates\": ${st.eventDuplicates}, \"shadowedDefs\": ${st.shadowedDefs}, ")
        sb.append("\"methodDefs\": ${st.methodDefs}, \"collator\": \"${table.config.collator}\"},\n  \"duplicates\": [\n")
        dups.forEachIndexed { gi, g ->
            sb.append("    {\"key\": ${jstr(g.key)}, \"isEvent\": ${g.isEvent}, \"count\": ${g.defs.size}, \"defs\": [")
            g.defs.forEachIndexed { di, d ->
                if (di > 0) sb.append(", ")
                sb.append("{\"file\": ${jstr(d.file)}, \"line\": ${d.lineNo}, \"fileIndex\": ${d.fileIndex}")
                sb.append(", \"argCount\": ${d.argCount}, \"argIntCount\": ${d.argIntCount}, \"argStrCount\": ${d.argStrCount}, \"localSize\": ${d.localSize}, \"localsSize\": ${d.localsSize}")
                if (d.dimSpecs.isNotEmpty()) {
                    sb.append(", \"dimSpecs\": [")
                    d.dimSpecs.forEachIndexed { si, s ->
                        if (si > 0) sb.append(", ")
                        sb.append("{\"name\": ${jstr(s.name)}, \"isStr\": ${s.isStr}, \"dims\": [")
                        s.dims.forEachIndexed { di2, dim ->
                            if (di2 > 0) sb.append(", ")
                            sb.append(jstr(dim))
                        }
                        sb.append("], \"keywords\": [")
                        s.keywords.forEachIndexed { ki, k ->
                            if (ki > 0) sb.append(", ")
                            sb.append("\"$k\"")
                        }
                        sb.append("]")
                        // `DimSpec` 已下沉到 :core-vm，跨模块的 public val 不能再被智能转换，改用 `?.let`
                        s.initializer?.let { sb.append(", \"initializer\": ${jstr(it)}") }
                        sb.append("}")
                    }
                    sb.append("]")
                }
                if (d.isMethod) sb.append(", \"method\": true")
                if (d.isOnly) sb.append(", \"only\": true")
                if (d.isPri) sb.append(", \"pri\": true")
                if (d.isLater) sb.append(", \"later\": true")
                if (d.isSingle) sb.append(", \"single\": true")
                sb.append("}")
            }
            sb.append("]}")
            sb.append(if (gi == dups.size - 1) "\n" else ",\n")
        }
        sb.append("  ]\n}\n")
        Files.createDirectories(jsonOut.parent ?: Path("."))
        Files.writeString(jsonOut, sb.toString())
        println("\n符号表摘要: ${jsonOut.toAbsolutePath()}")
    }
}

// ---------------------------------------------------------------------------
// compile 子命令：全量语料 → .erbc 产物 + 确定性 manifest（specs/erbc-format.md）
// ---------------------------------------------------------------------------

/**
 * 全量编译并落盘。返回进程退出码：0 成功；1 编译失败（不落盘，stderr 逐条
 * `文件:行号`）；参数错误走 [err]（退出码 2）。
 *
 * internal（而非 private）仅供本模块测试源集直接验证退出码契约；CLI 入口仍只有 [main]。
 */
internal fun cmdCompile(args: List<String>): Int {
    var corpus: Path? = null
    var out = Path("tools/erbcc/erbc-out")
    var limit: Int? = null
    /**
     * 显式容错档：存在**预期内**的解析失败切片时仍落盘（失败切片按空体桩随包）。
     *
     * 必须带「预期失败清单」（每行 `相对路径:行号`，`#` 开头为注释）：
     * - 清单外的任何失败 → 退出码 1 —— 防未来编译器/语料回归被容错档吞掉；
     * - 清单项未命中（源已修好或行号漂移）→ 也退出码 1 —— 防清单过期后防护失效；
     *   未命中还要按 [listedSourceMissing] 分两桶报（源文件不在语料根 ≠ 行号漂移）。
     * - 清单为空（0 条在册）且编译 0 失败 → 退出码 0 照旧落盘：兼容档此时**没有容错任何东西**，
     *   产物与严格档逐字节一致、manifest 不写 degraded-slices 段，读数也必须照实说
     *   （不许报「N 条降级切片随包」）。这不是放行口子：清单一旦有项没命中仍是退 1，
     *   而「语料里有失败但清单没登记」走的是上一条「清单外」分支。
     *   为什么不干脆让空清单退 1：那样兼容档通道就再也出不了包（本路要解的正是这个），
     *   而重登清单的取证口是**严格档**（它自己会把全量失败逐条打到 stderr），不依赖空清单能跑。
     *
     * 只有「随包第三方口上不许改源」时才该用它；正式产物应把这些源文件修到 0 条。
     */
    var allowList: Path? = null
    var mode = "strict"
    /** 正式产物口径：常量关键字折叠的数据面必须完整（缺则拒落盘，见 [CorpusCompile.compile]）。 */
    var requireFold = false
    var foreignCorpus = false
    var engineProfile: String? = null
    var engineReport: Path? = null
    /** Markdown 渲染落点（可选；与 [engineReport] 同一份内存报告的另一个人读出口）。 */
    var engineReportMd: Path? = null
    /** 本次启用的 NativePlugin id 逗号表；缺省 = 账本 `enabled: true` 的集合
     *  （[NativePluginData.ENABLED_IDS]，与 app / 出包脚本同一个单源）。
     *  显式传 none/off/0/false = 不启用任何插件（仅回归对拍用）；未知 id 退出码 2。 */
    var nativePluginsRaw: String? = NativePluginData.ENABLED_IDS.joinToString(",")
    /** **待适配档**追加清单（specs/erb-disable.list）；插件的禁载由账本派生，不能在此覆盖。 */
    var erbDisableFile: Path? = null
    /** **永久档**清单（specs/erb-disable-permanent.list）；构建/出包默认强制传入。 */
    var erbDisablePermanentFile: Path? = null
    var i = 0
    while (i < args.size) {
        when (args[i]) {
            "--native-plugins" -> nativePluginsRaw = args.getOrNull(++i) ?: err("--native-plugins 需要参数")
            "--erb-disable" -> erbDisableFile = Path(args.getOrNull(++i) ?: err("--erb-disable 需要参数"))
            "--erb-disable-permanent" -> erbDisablePermanentFile =
                Path(args.getOrNull(++i) ?: err("--erb-disable-permanent 需要参数"))
            "--corpus" -> corpus = Path(args.getOrNull(++i) ?: err("--corpus 需要参数"))
            "--out" -> out = Path(args.getOrNull(++i) ?: err("--out 需要参数"))
            "--limit" -> limit = (args.getOrNull(++i) ?: err("--limit 需要参数"))
                .toIntOrNull()?.takeIf { it > 0 } ?: err("--limit 需要正整数")
            "--mode" -> mode = (args.getOrNull(++i) ?: err("--mode 需要 strict|compat")).trim().lowercase()
            "--allow-parse-failures" -> allowList = Path(
                args.getOrNull(++i) ?: err("--allow-parse-failures 需要清单文件（每行 文件:行号）"),
            )
            "--require-fold" -> requireFold = true
            "--foreign-corpus" -> foreignCorpus = true
            "--engine-profile" -> engineProfile = args.getOrNull(++i) ?: err("--engine-profile 需要参数")
            "--engine-report" -> engineReport = Path(args.getOrNull(++i) ?: err("--engine-report 需要参数"))
            "--engine-report-md" ->
                engineReportMd = Path(args.getOrNull(++i) ?: err("--engine-report-md 需要参数"))
            else -> err("无法识别的 compile 参数: ${args[i]}")
        }
        i++
    }
    if (mode !in setOf("strict", "compat")) err("--mode 只能是 strict|compat，收到 '$mode'")
    if (mode == "compat" && allowList == null) err("compat 档必须带 --allow-parse-failures <清单>")
    if (mode == "strict" && allowList != null) {
        err("strict 档不接受容错清单（要容错请用 --mode compat --allow-parse-failures <清单>）")
    }
    engineReportArgError(
        reportGiven = engineReport != null || engineReportMd != null,
        profileGiven = engineProfile != null,
    )
        ?.let { err(it) }
    val profileArg = parseEngineProfileArg(engineProfile)
    if (profileArg is EngineProfileArg.Bad) err(profileArg.message)
    val profile = (profileArg as? EngineProfileArg.Present)?.view
    val corpusDir = corpus ?: err("缺少 --corpus 参数")
    if (!Files.isDirectory(corpusDir)) err("corpus 不是目录: $corpusDir")
    val root = corpusDir.toAbsolutePath().normalize()
    allowList?.let { if (!Files.isRegularFile(it)) err("容错清单不是文件: $it") }
    if (limit != null) System.err.println("降级模式：只编译前 $limit 个文件（正式产物必须全量）")

    // NativePlugin 装配：清单 + 启用集合 → 禁载表 / 常量覆盖，与 app 宿主同一份纯函数。
    // 未知 id 是拼写错误，必须挡在落盘之前，不许静默当「插件没写」。
    val assembly = NativePluginAssembly.resolve(
        NativePluginData.PLUGINS,
        NativePluginAssembly.parseEnabledIds(nativePluginsRaw),
    )
    if (!assembly.ok) {
        err("--native-plugins 含未知 id: ${assembly.unknownIds.joinToString("、")}（清单在 specs/native-plugins.input.yaml）")
    }
    System.err.println(
        "[native-plugins] 启用 ${assembly.activePlugins.map { it.id }.ifEmpty { listOf("(无)") }.joinToString("、")}" +
            "  常量覆盖 ${assembly.constOverrides.size} 项",
    )
    // ERB 整体禁载两档 = 账本派生表（enabled=false 插件，恒生效）+ 待适配追加清单
    // （--erb-disable，将来可能适配回来）+ 永久清单（--erb-disable-permanent，构建/出包默认强制）。
    // 三处来源合成一张 ErbDisablePlan，判定仍交内核 ErbPatchPolicy 一次完成（不复制判定逻辑）；
    // 派生表恒生效：任何外部清单都无法把「账本说没启用」的插件目录重新编进去。
    // 两档清单都过账本互斥闸：任何一档命中已启用插件路径都在落盘前退 2。
    val enabledPrefixes = NativePluginData.PLUGINS
        .filter { it.enabled }
        .flatMap { it.erbPathPrefixes }
    val pendingExtra = erbDisableFile?.let { file ->
        parseErbDisableRules(file, "--erb-disable")
            .also { rejectEnabledPluginConflicts(it, enabledPrefixes, file, "--erb-disable") }
    } ?: emptyList()
    val permanentRules = erbDisablePermanentFile?.let { file ->
        parseErbDisableRules(file, "--erb-disable-permanent")
            .also { rejectEnabledPluginConflicts(it, enabledPrefixes, file, "--erb-disable-permanent") }
    } ?: emptyList()
    val plan = ErbDisablePlan(
        ledgerDerived = NativePluginData.DERIVED_ERB_DISABLE_RULES,
        pendingExtra = pendingExtra,
        permanent = permanentRules,
    )
    val erbDisableRules = plan.allRules
    if (erbDisableRules.isNotEmpty()) {
        System.err.println(
            "[erb-disable] 规则 ${erbDisableRules.size} 条" +
                "（待适配：派生 ${plan.ledgerDerived.size} + 追加 ${plan.pendingExtra.size}；" +
                "永久 ${plan.permanent.size}）",
        )
    }

    val t0 = System.currentTimeMillis()
    val result = try {
        CorpusCompile.compile(
            root,
            limit,
            degradedStub = mode == "compat",
            patchPolicy = erbDisableRules,
            constOverrides = assembly.constOverrides,
            requireConstantFolding = requireFold,
            foreignCorpus = foreignCorpus,
            engineProfile = profile,
        )
    } catch (e: IllegalStateException) {
        // `--require-fold` 的数据面闸（CorpusCompile 内的 check）：给一行可读报文而不是栈，
        // 出包机上一眼看清缺的是 CSV / 名表 / ERD 表哪一项。
        System.err.println("编译中止：${e.message}")
        return 1
    }
    val st = result.stats
    // --engine-report / --engine-report-md：先写报告、后取退出码（strict 解析失败也要完整落盘
    // 已收集的命中）。unknownCommands / unknownFunctions 由 CorpusCompile 的目标档视图收集
    // （行首预识别 + builtinUnknownSink）；扩展段由既有数据面二次投影（装配单点 =
    // EngineReportCompat）：构造缺口来自 result.failures，原生函数定性查 Builtins 注册表。
    val reportRequested = engineReport != null || engineReportMd != null
    if (profile != null && reportRequested) {
        // 能力面按档位单点取（SCHEMA-CONTRACT §5：唯一入口 = EngineProfiles 公开门面；
        // 未知档返回空能力，不抛）。报告只读不门控，不改变编译行为。
        val capabilities = EngineProfiles.capabilitiesOfProfile(profile.target.profileId)
        val report = EngineReport(
            profile = profile.target.profileId,
            engine = profile.target.engine,
            version = profile.target.version,
            corpusRoot = root,
            files = st.corpusFiles,
            compiled = st.compiled,
            parseFailures = st.parseFailures,
            unknownCommands = result.unknownCommands,
            unknownFunctions = result.unknownFunctions,
            unsupported = EngineReportCompat.unsupported(
                result.unknownCommands,
                result.unknownFunctions,
                result.failures,
                capabilities,
            ),
            nativeFunctions = EngineReportCompat.nativeFunctions(
                result.unknownFunctions,
                capabilities = capabilities,
            ),
        )
        engineReport?.let { out ->
            report.writeJson(out)
            System.err.println(
                "[engine-profile] 报告已写出: ${out.toAbsolutePath().normalize()}" +
                    "（unknownCommands ${result.unknownCommands.size} 条 / " +
                    "unknownFunctions ${result.unknownFunctions.size} 条 / " +
                    "unsupported ${report.unsupported.size} 条 / " +
                    "nativeFunctions ${report.nativeFunctions.size} 条）",
            )
        }
        engineReportMd?.let { out ->
            out.parent?.let { Files.createDirectories(it) }
            Files.writeString(out, EngineReportMarkdown.render(report))
            System.err.println("[engine-profile] Markdown 报告已写出: ${out.toAbsolutePath().normalize()}")
        }
    }
    System.err.println("编译档：$mode")
    System.err.println(
        "编译：文件 ${st.corpusFiles}  切片 ${st.slices}  成功 ${st.compiled}  " +
            "失败 ${st.compileFailures}  解析失败切片 ${st.parseFailures}  事件入口 ${st.eventEntries}  " +
            "（${System.currentTimeMillis() - t0} ms）",
    )
    // ERH 装载拓扑审计（`#INCLUDE`/`#INCLUDEFROM` 行、跨文件 #DEFINE/#DIM 重名、同一文件进两次清单）。
    // 原版这些全是 level 2 中止点，erbcc 只留痕、不改退出码（口径同下一条 dimWarnings）。
    val erhIssues = ErhLoadAudit.audit(
        CorpusCompile.listCorpusFiles(root).filter { it.fileName.toString().endsWith(".erh", ignoreCase = true) },
    )
    if (erhIssues.isNotEmpty()) {
        System.err.println("ERH 装载拓扑审计 ${erhIssues.size} 条（原版 level 2，至多列 50 条）:")
        erhIssues.take(50).forEach { System.err.println("  $it") }
    }
    if (!result.ok) {
        System.err.println("编译失败 ${result.failures.size} 条（至多列 50 条，格式 文件:行号）:")
        result.failures.take(50).forEach { System.err.println("  $it") }
    }
    if (allowList != null) {
        // 结构级失败（Program 都建不起来）不吃容错档：那不是「切片降级」，是根本产不出包。
        if (result.program == null) {
            System.err.println("容错档不放行结构级失败：Program 未能构建，拒绝落盘")
            return 1
        }
        val expected = Files.readAllLines(allowList).mapNotNull { raw ->
            val t = raw.removePrefix("\uFEFF").trim()
            if (t.isEmpty() || t.startsWith("#")) null else t.replace('\\', '/')
        }.toSet()
        val actual = result.failures.mapTo(LinkedHashSet()) { "${it.file}:${it.line}" }
        val unexpected = actual - expected
        val stale = expected - actual
        if (unexpected.isNotEmpty() || stale.isNotEmpty()) {
            if (unexpected.isNotEmpty()) {
                System.err.println("容错清单外的失败 ${unexpected.size} 条（容错档不放行）:")
                unexpected.take(50).forEach { System.err.println("  $it") }
            }
            if (stale.isNotEmpty()) {
                // 未命中要分两桶报，因为成因与修法完全不同（2026-11-04 实测）：整份清单曾钉在一个
                // **没复制进语料根**的第三方口上包上，旧报文一律写「源已修好或行号漂移」，把第三种
                // 成因（包没落盘 / 换了语料根 / 包已撤下）盖掉了 —— 于是有人去逐行比对一个磁盘上
                // 根本不存在的文件的行号。两桶都照旧退 1：容错档不放行任何未点名的东西。
                val (absent, drifted) = stale.partition { listedSourceMissing(root, it) }
                if (absent.isNotEmpty()) {
                    System.err.println(
                        "容错清单的源文件不在语料根（$root）里：${absent.size} 项 —— 口上包没复制进来 / " +
                            "换了语料根 / 包已撤下（不是行号漂移，别去对行号）——先确认包在不在根里，" +
                            "再决定重登清单还是回严格档:",
                    )
                    absent.take(50).forEach { System.err.println("  $it") }
                }
                if (drifted.isNotEmpty()) {
                    System.err.println(
                        "容错清单已过期：${drifted.size} 项在本次编译中未命中（源已修好或行号漂移）——" +
                            "请删掉这些清单项并回到严格档:",
                    )
                    drifted.take(50).forEach { System.err.println("  $it") }
                }
            }
            return 1
        }
        // 读数必须与「实际降级了几条」一致：清单为空且编译 0 失败时，兼容档什么都没容错
        // （产物与严格档逐字节一致，manifest 里连 degraded-slices 段都不写），此时不能再打
        // 「N 条预期内失败，切片降级为入口 THROW 桩随包」——那是让人以为包里的降级在册。
        // 走到这里 expected 空 ⇔ actual 空（非空未命中已在上面退 1），两条分支互斥且穷尽。
        if (expected.isEmpty()) {
            System.err.println(
                "[erbcc] 兼容档：清单 0 条在册、本次编译 0 条失败 ⇒ 未降级任何切片，" +
                    "产物与严格档逐字节一致（degraded-slices 段不写）；出包请用 -PcompileMode=strict，" +
                    "只有语料里确有「不许改源」的失败时才往清单里登记",
            )
        } else {
            System.err.println(
                "[erbcc] 兼容档：${actual.size} 条预期内失败，切片降级为入口 THROW 桩随包" +
                    "（调用时立刻抛原版 CalledFailedFunc 文案，等价原版「该函数不可用」）；清单 $allowList",
            )
        }
    } else if (!result.ok) {
        return 1
    }
    // #DIM 解析告警（level 2，对齐原版 ParserMediator.Warn；spec: ErhLoader.cs:324-331、
    // LogicalLineParser.cs:303-307）。不改变退出码——原版告警同样不中断装载。
    if (result.dimWarnings.isNotEmpty()) {
        System.err.println("#DIM 解析告警 ${result.dimWarnings.size} 条（至多列 50 条）:")
        result.dimWarnings.take(50).forEach { System.err.println("  $it") }
    }
    // 装载/解析期告警（原版 ParserMediator.Warn 族；level 1，不中断装载、不改退出码）。
    // 文案与行号口径对齐 PC 基准 `docs/golden-pc-loadwarnings.txt` 的前两列
    // （`文件:行 | 文案`），见 CompileResult.warnings 的 KDoc。
    if (result.warnings.isNotEmpty()) {
        System.err.println("装载期告警 ${result.warnings.size} 条（至多列 50 条）:")
        result.warnings.take(50).forEach { System.err.println("  ${it.file}:${it.line} | ${it.message}") }
    }
    val report = ErbcArtifacts.write(
        out, result.program!!, root, result.sourceFiles, st, result.bootMetadata,
        degraded = if (allowList != null) result.failures else emptyList(),
        disabledErb = result.disabledErbFiles,
        // P15S 余量三：base 签名段随标准产物落盘（M2-5 旁路块；装载侧 BootMetadata.read 已容差）。
        signatures = result.signatures,
        nativePlugins = assembly.activePlugins.map { it.id },
        constOverrides = assembly.constOverrides,
    )
    if (result.disabledErbFiles.isNotEmpty()) {
        System.err.println(
            "[patch-policy] ERB 补丁整体禁载 ${result.disabledErbFiles.size} 个脚本" +
                "（清单已留 disabled-erb 段）：${result.disabledErbFiles.sorted().joinToString("、")}",
        )
    }
    println("=== 落盘完成 ===")
    println("指令 ${st.instructions}  语句 ${st.statements}  函数 ${st.functions}  " +
        "串池 ${st.strings}  常量 ${st.constants}  表达式 ${st.expressions}  " +
        "全局槽 ${st.globalSlots}  入口 ${st.entryFunction}")
    println("产物: ${report.artifactPath}（${report.artifact.bytes} 字节, sha256 ${report.artifact.sha256}）")
    println("清单: ${report.manifestPath}（源文件 ${report.sources.size} 条）")
    report.metaPath?.let { p ->
        val meta = report.meta
        println("侧车: $p（${meta?.bytes ?: 0} 字节, sha256 ${meta?.sha256 ?: "-"}）")
        println(
            "侧车内容: 函数 ${result.bootMetadata.functions.size}  标签函数 ${result.bootMetadata.labels.size}" +
                "（${result.bootMetadata.labels.values.sumOf { it.size }} 条）  数据节 ${result.bootMetadata.dataSections.size}  " +
                "全局 #DIM ${result.bootMetadata.globalDims.size}  私有 #DIM ${result.bootMetadata.privateDims.size}",
        )
    }
    return 0
}

/**
 * 容错清单项 `相对路径:行号` 里那个**源文件**在本次语料根里存不存在（行号不参与判断）。
 *
 * 只有一个用途：把「清单项未命中」拆成两桶报 —— 「源文件根本不在语料根里」（口上包没复制进来 /
 * 换了语料根 / 包已撤下）与「文件在、但这些行没失败」（源修好了 / 行号漂移）。两桶的修法相反：
 * 前者先把包落盘再用严格档重取清单，后者删条目回严格档；混成一句「源已修好或行号漂移」就会
 * 把人支去逐行比对一个磁盘上不存在的文件的行号（2026-11-04 lane allowlist 实测踩过）。
 *
 * 判据走文件系统存在性，不走编译结果：语料枚举出来的文件才会进
 * [com.kotera.port.erbcc.compile.CompileResult]，「没进枚举」这件事在失败清单里本来就没有痕迹
 * （除非读取失败，那条另有文案）。
 * 项里没有冒号（形状本身不对）⇒ 归「行号漂移」桶，不新造第三类。
 *
 * internal 仅供本模块测试源集直接断言分桶；CLI 侧唯一调用点是 [cmdCompile]。
 */
internal fun listedSourceMissing(corpusRoot: Path, entry: String): Boolean {
    val rel = entry.substringBeforeLast(':', missingDelimiterValue = "")
    if (rel.isEmpty()) return false
    return runCatching { !corpusRoot.resolve(rel).isRegularFile() }.getOrDefault(true)
}

// ---------------------------------------------------------------------------
// compile-module 子命令：RT2 G2 零基线 Mod 模块编译档
// ---------------------------------------------------------------------------

/**
 * RT2 G2 波（P1-5 余量二）：零基线 Mod 模块编译档的 CLI 出口。
 *
 * 与 `compile`（标准全量 base 档）**完全分离**：本子命令只写调用方指定的 `--out`
 * `.erbm`，不进 `erbc.v1/` 产物目录、不改 `manifest.txt`、不碰 `program.meta`。
 * 这就是「`compileCorpus` 出厂 no-op」的结构保证（不是靠运行时开关）。
 *
 * 用法：`compile-module --package <id> --out <file.erbm> [--signature KEY=CANONICAL]... <ERB>...`
 */
internal fun cmdCompileModule(args: List<String>): Int {
    var packageId: String? = null
    var out: Path? = null
    val signatures = LinkedHashMap<String, String>()
    val sources = ArrayList<String>()
    var i = 0
    while (i < args.size) {
        when (val a = args[i]) {
            "--package" -> packageId = args.getOrNull(++i) ?: err("--package 缺参数")
            "--out" -> out = Path(args.getOrNull(++i) ?: err("--out 缺参数"))
            "--signature" -> {
                val kv = args.getOrNull(++i) ?: err("--signature 缺参数")
                val eq = kv.indexOf('=')
                if (eq <= 0) err("--signature 需要 KEY=CANONICAL：$kv")
                signatures[kv.substring(0, eq).uppercase(Locale.ROOT)] = kv.substring(eq + 1)
            }
            else -> if (a.startsWith("--")) err("未知参数: $a") else sources += a
        }
        i++
    }
    val pkg = packageId ?: err("compile-module 需要 --package <id>")
    val target = out ?: err("compile-module 需要 --out <path>")
    if (sources.isEmpty()) err("compile-module 需要至少一个 ERB 源文件")
    val functions = ArrayList<ErbModuleCompiler.FunctionSpec>()
    var fileName = ""
    for (s in sources) {
        val p = Path(s)
        fileName = p.fileName.toString()
        functions += ErbModuleCompiler.specFromErb(pkg, fileName, p.readText().lines(), signatures).functions
    }
    val bytes = ErbModuleCompiler.write(target, ErbModuleCompiler.ModuleSpec(pkg, fileName, functions))
    val sha = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(java.lang.Byte.toUnsignedInt(it)) }
    println("compile-module: $target (${bytes.size} bytes, sha256=$sha, functions=${functions.size})")
    return 0
}

// ---------------------------------------------------------------------------
// check 子命令：产物新鲜度（源改了没重编 ⇒ 当场检出）
// ---------------------------------------------------------------------------

/**
 * 产物新鲜度检查。返回退出码：0 = 全对齐；1 = 有新鲜度问题（逐条 stderr）；参数错误走 [err]。
 *
 * 判据全部在 [ArtifactFreshness]（可执行代码）：容器字节数/摘要/段表、每个源文件摘要、
 * `program.meta` 的 `program-sha256`、`program.stmt.idx` 的语句条数、以及**编译器指纹**
 * `compiler-digest` × 当前编译器源码树（`core-vm/src/commonMain/kotlin` + `core-vm/src/jvmMain/kotlin`
 * + `tools/erbcc/src/main/kotlin` 三棵，`ErbcCompilerDigest` 口径；清单无此行或不等 ⇒ 旧产物）。**不重编**。
 *
 * `--engine-profile` 只做解析与校验（新鲜度检查不消费档位，无过滤面）；未知 id 退出码 2。
 */
internal fun cmdCheck(args: List<String>): Int {
    var out = Path("tools/erbcc/erbc-out")
    var corpus: Path? = null
    var engineProfile: String? = null
    var i = 0
    while (i < args.size) {
        when (args[i]) {
            "--out" -> out = Path(args.getOrNull(++i) ?: err("--out 需要参数"))
            "--corpus" -> corpus = Path(args.getOrNull(++i) ?: err("--corpus 需要参数"))
            "--engine-profile" -> engineProfile = args.getOrNull(++i) ?: err("--engine-profile 需要参数")
            else -> err("无法识别的 check 参数: ${args[i]}")
        }
        i++
    }
    val profileArg = parseEngineProfileArg(engineProfile)
    if (profileArg is EngineProfileArg.Bad) err(profileArg.message)
    val corpusDir = corpus ?: err("缺少 --corpus 参数")
    if (!Files.isDirectory(corpusDir)) err("corpus 不是目录: $corpusDir")
    val report = ArtifactFreshness.check(out, corpusDir)
    println(report.summary())
    return if (report.ok) 0 else 1
}

// ---------------------------------------------------------------------------
// audit 子命令：装载期符号链接审计（解析期使用点 × 运行期真实命名空间）
// ---------------------------------------------------------------------------

/**
 * 全量符号链接审计并落 TSV。返回进程退出码：0 无硬差异（或非 strict）；
 * 1 = 编译失败，或 `--strict` 下存在未被白名单放行的硬差异。
 *
 * `--roundtrip` 走另一条路（CMP-79）：把同一份语料落盘成 `program.erbc` + `program.meta`，
 * 再用**真装载链**（[ProgramLoader] + `BootMetadata.read`）重建会话，与内存产物逐字段对账；
 * 此时不写符号 TSV，改写对账明细，退出码 0 = 全绿 / 1 = 任一项不等。
 */
internal fun cmdAudit(args: List<String>): Int {
    var corpus: Path? = null
    var gameRoot: Path? = null
    var out = Path("tools/erbcc/symbol-audit/unresolved-symbols.tsv")
    var outGiven = false
    var limit: Int? = null
    var strict = false
    var allow: Path? = null
    var roundtrip = false
    var artifactDir: Path? = null
    var reachability = false
    var reachOut: Path? = null
    var reachOutGiven = false
    var reachExpect: Path? = null
    var reachWriteExpect: Path? = null
    var engineProfile: String? = null
    var i = 0
    while (i < args.size) {
        when (args[i]) {
            "--corpus" -> corpus = Path(args.getOrNull(++i) ?: err("--corpus 需要参数"))
            "--game-root" -> gameRoot = Path(args.getOrNull(++i) ?: err("--game-root 需要参数"))
            "--out" -> {
                out = Path(args.getOrNull(++i) ?: err("--out 需要参数"))
                outGiven = true
            }
            "--limit" -> limit = (args.getOrNull(++i) ?: err("--limit 需要参数"))
                .toIntOrNull()?.takeIf { it > 0 } ?: err("--limit 需要正整数")
            "--strict" -> strict = true
            "--allow" -> allow = Path(args.getOrNull(++i) ?: err("--allow 需要参数"))
            "--roundtrip" -> roundtrip = true
            "--artifact-dir" -> artifactDir = Path(args.getOrNull(++i) ?: err("--artifact-dir 需要参数"))
            "--reachability" -> reachability = true
            "--reach-out" -> {
                reachOut = Path(args.getOrNull(++i) ?: err("--reach-out 需要参数"))
                reachOutGiven = true
            }
            "--reach-expect" -> reachExpect = Path(args.getOrNull(++i) ?: err("--reach-expect 需要参数"))
            "--reach-write-expect" ->
                reachWriteExpect = Path(args.getOrNull(++i) ?: err("--reach-write-expect 需要参数"))
            "--engine-profile" -> engineProfile = args.getOrNull(++i) ?: err("--engine-profile 需要参数")
            else -> err("无法识别的 audit 参数: ${args[i]}")
        }
        i++
    }
    val profileArg = parseEngineProfileArg(engineProfile)
    if (profileArg is EngineProfileArg.Bad) err(profileArg.message)
    val corpusDir = corpus ?: err("缺少 --corpus 参数")
    if (!Files.isDirectory(corpusDir)) err("corpus 不是目录: $corpusDir")
    val root = corpusDir.toAbsolutePath().normalize()
    val game = (gameRoot ?: root.parent)?.toAbsolutePath()?.normalize()
        ?: err("无法从 corpus 推断游戏根，请显式传 --game-root")
    if (!Files.isDirectory(game.resolve("CSV"))) {
        err("游戏根缺少 CSV 目录: $game/CSV（关键字表与角色模板都从这里来，缺表时审计会满屏假红）")
    }
    if (limit != null) System.err.println("降级模式：只审计前 $limit 个文件（正式闸必须全量）")
    // --reach-out 是 --reachability 的输出侧参数：只给输出路径不给开关属于入参矛盾，按参数错误挡下，
    // 免得「以为开了报告、实际什么都没写」。
    if (reachOutGiven && !reachability) err("--reach-out 需要配合 --reachability（可达性报告缺省关）")
    if (roundtrip && reachability) err("--reachability 与 --roundtrip 互斥（对账链不产可达性报告）")
    // MODERN-R8-B：两个基线开关是可达性报告的消费面，同样要求报告先开（否则「以为对拍了、
    // 实际什么都没比」）；对拍与写基线是相反动作，同给按入参矛盾挡下（exit 2，`err()` 那把尺）。
    if (reachExpect != null && !reachability) err("--reach-expect 需要配合 --reachability（可达性报告缺省关）")
    if (reachWriteExpect != null && !reachability) {
        err("--reach-write-expect 需要配合 --reachability（可达性报告缺省关）")
    }
    if (reachExpect != null && reachWriteExpect != null) {
        err("--reach-expect 与 --reach-write-expect 互斥（对拍与写基线不能在同一跑里做）")
    }

    if (roundtrip) return cmdAuditRoundTrip(root, game, artifactDir, if (outGiven) out else null, limit)

    // F2（字符集闸）：`--allow` 的字节在解析之前先走**严格 UTF-8** 解码，非 UTF-8 ⇒ 报红退参数错误档。
    // 旧实现是 `path.readText()`（Kotlin 的默认解码动作是 REPLACE），非法字节被换成 U+FFFD 后一路跑完
    // 整份审计并落 TSV —— 「以为挂了白名单，实际挂的是一堆乱码」属于静默放过，本仓要防的形状。
    // 这里只把**读字节**提前，解析与告警仍留在原处（下面 readAllowList 那一格）：合法 UTF-8 白名单的
    // stdout/stderr 读数与 TSV 字节一字不变（对拍读数见 tools/erbcc-rs/build/cli-fixes 的 before/after）。
    // 退出码取 2（`err()` 那把尺，Main.kt:179-182）而不是 1：坏的是入参，不是审计结果；
    // 取 1 会和「--strict 下有硬差异」混成一类，让使用者以为要去看 TSV 里的符号。
    // 校验点在 `--roundtrip` 分派之后（Main.kt:476 原样）：那条子路一个字节都不消费 `--allow`
    // （USAGE 的 `--roundtrip` 行也没有它），把它一起收紧属于超出本格的改动。
    val allowText = try {
        allow?.let { readAllowListText(it) }
    } catch (e: IllegalStateException) {
        err(e.message ?: "白名单读取失败")
    }

    val report = SymbolLinkAudit.audit(root, game, limit)
    val st = report.result.stats
    println("=== 符号链接审计 ===")
    println(
        "编译：文件 ${st.corpusFiles}  切片 ${st.slices}  成功 ${st.compiled}  " +
            "失败 ${st.compileFailures}  解析失败切片 ${st.parseFailures}  指令 ${st.instructions}" +
            "（${report.elapsedMs} ms）",
    )
    if (!report.result.ok) {
        System.err.println("编译失败 ${report.result.failures.size} 条（至多列 50 条）:")
        report.result.failures.take(50).forEach { System.err.println("  $it") }
        return 1
    }
    println(
        "符号使用：语句 ${report.statementsWalked}  VarRef ${report.varRefsSeen} 次 / " +
            "${report.varUseSites} 处  关键字 ${report.keywordRefsSeen} 次 / ${report.keywordUseSites} 处" +
            "（静态 ${report.keywordUseSites - report.dynamicKeywordSites} / 动态 ${report.dynamicKeywordSites}）",
    )
    println(
        "运行期命名空间：全局用户变量 ${report.runtimeGlobals}  注册私有 #DIM ${report.runtimePrivateVars}  " +
            "系统变量 ${report.runtimeSystemVars}",
    )

    val allowed = allow?.let { readAllowList(it, allowText) } ?: AllowList.EMPTY
    val blocking = report.blocking.filterNot { allowed.matches(it) }
    val suppressed = report.blocking.size - blocking.size

    val redKinds = FindingKind.entries.filter { it.blocking && it != FindingKind.COMPILE_DIM_WARNING }
    println()
    println("硬差异：${blocking.size} 处" + if (suppressed > 0) "（另有 $suppressed 处按白名单放行）" else "")
    for (kind in redKinds) {
        val list = blocking.filter { it.kind == kind }
        if (list.isEmpty()) continue
        println("  ${kindLabel(kind)} ${list.size} 处")
        printGroups(list, indent = "    ", limit = 15)
    }
    val warnings = report.findings.filter { it.kind == FindingKind.COMPILE_DIM_WARNING }
    if (warnings.isNotEmpty()) {
        println("编译期 #DIM 告警（level 2，非红）：${warnings.size} 处")
        printGroups(warnings, indent = "    ", limit = 10)
    }
    report.writeTsv(out)
    println()
    println("明细：${out.toAbsolutePath().normalize()}（${report.findings.size} 行）")
    // --reachability：只报告（合同 MODERN-R6 §3.4）。缺省关 ⇒ 上面每一行 stdout / 退出码 / TSV
    // 都与不带本开关时逐字节相同（基线对拍见 ReachabilityCliTest）。开启后复用本次审计的
    // 编译侧车（report.result.bootMetadata），不编译第二遍；报告本身不含绝对路径/耗时。
    if (reachability) {
        if (reachOutGiven) {
            val declared = reachOut!!
            val parent = declared.toAbsolutePath().normalize().parent
            if (parent != null) Files.createDirectories(parent)
        }
        val reach = ReachabilityAudit.audit(
            corpusRoot = root,
            fileLimit = limit,
            bootMetadata = report.result.bootMetadata,
        )
        println(reach.summaryLine())
        val reachPath = if (reachOutGiven) {
            reachOut!!
        } else {
            (out.toAbsolutePath().normalize().parent ?: Path(".")).resolve("reachability.tsv")
        }
        reach.writeTsv(reachPath)
        println("可移植性明细：${reachPath.toAbsolutePath().normalize()}（${reach.rows.size} 行）")
        // MODERN-R8-B：基线面。两个新开关缺省关 ⇒ 上面每一行、退出码、TSV 逐字节不变
        // （对拍见 ReachabilityCliTest 的缺省关基准）。开启后只读/写一份 ASCII 基线，
        // 不改 TSV 与 --reach-out 语义。
        if (applyReachBaseline(reach, reachExpect, reachWriteExpect) != 0) return 1
    }
    if (strict && blocking.isNotEmpty()) {
        System.err.println("审计未通过：--strict 下仍有 ${blocking.size} 处硬差异。")
        return 1
    }
    println("结论：" + if (blocking.isEmpty()) "PASS（解析期使用点全部落在运行期命名空间内）" else "报告模式（加 --strict 可作闸）")
    return 0
}

/**
 * 可达性基线的消费面（MODERN-R8-B）：`--reach-write-expect` 写基线、`--reach-expect` 对拍。
 *
 * 返回退出码增量：0 = 无漂移（或没开对拍）；1 = 有漂移（逐字段行已打到 stderr）。
 * 基线文件坏（不是文件 / 缺键 / 版本不认识 / sha 不是 64 位小写十六进制）不是「报告红」而是
 * 入参或环境坏，走 [err] 的退出码 2；两个开关都给时 `cmdAudit` 已在解析段挡下。
 */
private fun applyReachBaseline(
    report: ReachabilityReport,
    expectPath: Path?,
    writePath: Path?,
): Int {
    val actual = ReachabilityExpect.of(report)
    if (writePath != null) {
        println("reachability 基线已写入：${ReachabilityExpect.write(writePath, actual)}")
    }
    if (expectPath == null) return 0
    val expected = try {
        ReachabilityExpect.read(expectPath)
    } catch (e: IllegalStateException) {
        err(e.message ?: "可达性基线读取失败")
    }
    val drift = ReachabilityExpect.compare(expected, actual)
    if (drift.isEmpty()) println("reachability 基线一致") else drift.forEach { System.err.println(it) }
    return if (drift.isEmpty()) 0 else 1
}

// ---------------------------------------------------------------------------
// audit --roundtrip：落盘后再装载对账（CMP-79）
// ---------------------------------------------------------------------------

/**
 * `audit --roundtrip` 的 CLI 面。
 *
 * 判据全在 [SymbolLinkAudit.roundTrip] 里；本函数只负责打印与退出码：任何一项读数不等
 * 即 1（对账本身是闸，不另设 `--strict`），并保留产物目录供复现。
 */
private fun cmdAuditRoundTrip(
    corpusRoot: Path,
    game: Path,
    artifactDir: Path?,
    out: Path?,
    limit: Int?,
): Int {
    val report = try {
        SymbolLinkAudit.roundTrip(corpusRoot, game, artifactDir, limit)
    } catch (e: IllegalStateException) {
        System.err.println("对账失败：${e.message}")
        return 1
    }
    println("=== 落盘后再装载对账（CMP-79）===")
    println("产物：${report.artifactPath}")
    println("侧车：${report.metaPath}")
    println("使用点名字集合：${report.nameSetSize} 个名字（sha256 ${report.nameSetHash}）")
    println("对拍 ${report.checks.size} 项（${report.elapsedMs} ms）：")
    for (c in report.checks) {
        val mark = if (c.equal) "OK  " else "DIFF"
        println("  $mark  ${c.name}\t内存=${c.inMemory}\t装载=${c.reloaded}")
        if (!c.equal && c.detail.isNotEmpty()) println("        ${c.detail}")
    }
    val outPath = out ?: Path("tools/erbcc/symbol-audit/roundtrip.tsv")
    report.writeTsv(outPath)
    println("明细：${outPath.toAbsolutePath().normalize()}（${report.checks.size} 行）")
    if (!report.ok) {
        System.err.println(
            "对账未通过：${report.mismatches.size} 项不等（${report.mismatches.joinToString("、") { it.name }}）；" +
                "产物保留在 ${report.artifactPath.parent}",
        )
        return 1
    }
    println("结论：PASS（内存产物与落盘再装载逐字段一致）")
    return 0
}

private fun kindLabel(kind: FindingKind): String = when (kind) {
    FindingKind.VAR_UNBOUND -> "未绑定变量"
    FindingKind.VAR_TYPE_MISMATCH -> "变量类型不符"
    FindingKind.VAR_DIM_MISMATCH -> "变量维度不符"
    FindingKind.KEYWORD_UNBOUND -> "未绑定关键字"
    FindingKind.KEYWORD_USER_VAR -> "用户变量关键字缺 ERD 表"
    FindingKind.PRIVATE_DIM_REJECTED -> "私有 #DIM 注册被拒"
    FindingKind.GLOBAL_DIM_REJECTED -> "全局 #DIM 安装被拒"
    FindingKind.COMPILE_DIM_WARNING -> "编译期 #DIM 告警"
}

private fun printGroups(list: List<Finding>, indent: String, limit: Int) {
    val groups = list.groupBy { it.name }
        .toList()
        .sortedWith(compareByDescending<Pair<String, List<Finding>>> { p -> p.second.sumOf { it.occurrences } }
            .thenByDescending { p -> p.second.size }
            .thenBy { p -> p.first })
    for ((name, rows) in groups.take(limit)) {
        val first = rows.first()
        val sites = rows.size
        val occurrences = rows.sumOf { it.occurrences }
        val loc = buildString {
            if (first.file.isNotEmpty()) append(first.file)
            if (first.line >= 0) append(':').append(first.line)
            if (first.functionKey.isNotEmpty()) append(" @").append(first.functionKey)
        }
        println("$indent${sites} 处 / ${occurrences} 次  $name" + if (loc.isNotEmpty()) "  （例：$loc）" else "")
        val detail = first.detail.take(160)
        if (detail.isNotEmpty()) println("$indent        $detail")
    }
    if (groups.size > limit) println("$indent… 另 ${groups.size - limit} 个名字未列出")
}

/** `--allow` 白名单：`kind<TAB>name` 或 `kind<TAB>functionKey<TAB>name`，`#` 开头为注释。 */
internal class AllowList(
    private val byName: Set<String>,
    private val byFunction: Set<String>,
) {
    fun matches(f: Finding): Boolean =
        "${f.kind.name}\t${f.name}" in byName ||
            "${f.kind.name}\t${f.functionKey}\t${f.name}" in byFunction

    companion object {
        val EMPTY = AllowList(emptySet(), emptySet())
    }
}

/**
 * `--allow` 白名单的**字节 → 文本**（F2 的严格 UTF-8 解码）。
 *
 * 返回 null 只表示「不是普通文件」——照旧口径由 [readAllowList] 按空白名单处理并往 stderr 打一行；
 * 非 UTF-8 抛 [IllegalStateException]，消息即给使用者看的报红正文（`错误: ` 前缀由 [err] 统一加），
 * 由 [cmdAudit] 转成退出码 2。
 *
 * 本函数与 [readAllowList]、[allowListCharsetRed]、[AllowList] 是 internal 而非 private：
 * 使用者面报红与白名单解析形状要在单测里逐字钉住（`audit/AllowListCharsetTest.kt`），
 * 而 CLI 那一层的 `err()` 会 `exitProcess`、把跑 JUnit 的 JVM 一起带走，不适合在进程内断言。
 */
internal fun readAllowListText(path: Path): String? {
    if (!path.isRegularFile()) return null
    return try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(java.nio.ByteBuffer.wrap(Files.readAllBytes(path)))
            .toString()
        // 不做 BOM 剥离、也不做 Shift-JIS 回退：旧实现 `readText()` 两者都没做，
        // 合法输入必须逐字同解（语料侧的编码探测是另一套口径，见同文件 detectEncoding）。
    } catch (e: CharacterCodingException) {
        throw IllegalStateException(allowListCharsetRed(path.toString()))
    }
}

/**
 * `--allow` 非法 UTF-8 的报红正文（不含 `错误: ` 前缀）。`pathText` 用 Kotlin 的
 * `WindowsPath.toString()` 口径（分隔符归一成 `\`），与 Rust 侧 `cmd_audit::allow_charset_red`
 * 逐字相同 —— 两腿这条格子的全文对拍见 `tools/erbcc-rs/tests/cli_surface_diff.rs` 的 F2 格。
 */
internal fun allowListCharsetRed(pathText: String): String =
    "--allow 白名单不是合法 UTF-8 文本，已拒绝：$pathText" +
        "（请把该文件另存为 UTF-8 再跑；这里不做有损解码，否则你以为挂上的是白名单，实际是一堆乱码）"

/**
 * 解析已解码的白名单 [text]：形状与告警一字不变（2 列 = `kind<TAB>name`、3 列 = 带 functionKey、
 * `#` 开头与空行跳过、其它列数「跳过 + 一行告警」）。[text] 为 null（不是普通文件）时按空白名单处理。
 */
internal fun readAllowList(path: Path, text: String?): AllowList {
    if (text == null) {
        System.err.println("白名单文件不存在（按空白名单处理）: $path")
        return AllowList.EMPTY
    }
    val byName = HashSet<String>()
    val byFunction = HashSet<String>()
    for (raw in text.split('\n', '\r')) {
        val line = raw.trim()
        if (line.isEmpty() || line.startsWith("#")) continue
        val cols = line.split('\t')
        when (cols.size) {
            2 -> byName.add("${cols[0]}\t${cols[1]}")
            3 -> byFunction.add("${cols[0]}\t${cols[1]}\t${cols[2]}")
            else -> System.err.println("白名单行格式不对（跳过）: $line")
        }
    }
    return AllowList(byName, byFunction)
}

/**
 * spec: ParserMediator.LoadEraExRenameFile —— `置換後 , [[置換前]]`，逗号恰两列。
 *
 * 解码与 [CorpusCompile.loadRenameDic] **完全同源**：三档判据（BOM 五族探测 / 无 BOM
 * 严格 UTF-8 / 非 UTF-8 回落 CP932）只在 [decodeRenameDic] 里实现一份，本函数只负责把
 * 文件字节交给它。旧实现 `file.readText()` 是固定 UTF-8 + REPLACE 静默替换，不认
 * UTF-16/32 BOM、无 CP932 回落，会让 `[[置換名]]` 查不到键；本波起不再复制第四种实现。
 * 可见性 internal 仅为本模块定向单测端到端调用（钉三档判据），不改变生产调用面。
 */
internal fun loadRenameDic(file: Path): Map<String, String> =
    decodeRenameDic(Files.readAllBytes(file))

// ---------------------------------------------------------------------------
// 扫描核心
// ---------------------------------------------------------------------------

/** 诊断的分类（判定「原版同样报错」还是「待查」） */
private const val ROUTE_LABEL = "label"              // @/$ 行解析
private const val ROUTE_SHARP = "sharp"             // # 行解析
private const val ROUTE_CONT = "continuation"       // {} 块 / 预处理
private const val ROUTE_PLUSMINUS = "plusminus"     // +/- 开头非自增减（原版 InvalidLine）
private const val ROUTE_FIRST_IDENT = "first-ident" // 行首非标识符（原版 InvalidLine）
private const val ROUTE_INSTR_TAIL = "instr-tail"   // 指令后跟非法字符（原版 InvalidLine）
private const val ROUTE_ASSIGN = "assign"           // 赋值两段式（原版 CodeEE→InvalidLine）

private class Diag(val lineNo: Int, val route: String, val msg: String)

/** 单文件扫描结果 */
private class FileResult(val relPath: String) {
    var binary = false
    var encoding = "UTF-8"          // UTF-8 / Shift-JIS
    var physicalLines = 0
    var logicalLines = 0
    var tokens = 0
    var stmtLines = 0               // 指令行（参数延后 M2）
    var decodeReplacement = false   // Shift-JIS 解码后仍含 U+FFFD
    val errors = mutableListOf<Diag>()
    val warnings = mutableListOf<LexWarning>()
}

/** 全量扫描报告 */
private class ScanReport {
    val files = mutableListOf<FileResult>()
    var diskCount = 0
    var indexCount = 0
    var indexMissingOnDisk = 0
    var diskNotInIndex = 0
    var indexRelSet: Set<String> = emptySet()
}

/** 文件集策略 */
private enum class Strategy { ALL, INDEX, UNION, ENGINE }/**
 * scan 执行器。
 *
 * @param profile 目标引擎档位视图；`null` = 零过滤（无 flag，行为与产物逐字节一致）。
 *   非空时行首分派用 [EngineProfileView.statementAllowedNames]（接线缝见该属性 KDoc），
 *   命中判定同 B4 审计口径；被裁名不进指令分派、落入赋值两段式 —— 失败即既有
 *   InvalidLine / 解析失败路径，不新增报错文案（I4）。
 */
private class ScanRunner(
    private val corpusDir: Path,
    private val indexFile: Path?,
    private val renameDic: Map<String, String>,
    private val profile: EngineProfileView? = null,
) {

    fun run(): ScanReport {
        val report = ScanReport()

        val diskFiles = walkDisk()
        report.diskCount = diskFiles.size

        val indexRelPaths = indexFile?.let { readIndex(it) } ?: emptyList()
        val indexFiles = indexRelPaths.mapNotNull { rel ->
            val p = corpusDir.resolve(rel)
            if (p.isRegularFile()) p else null
        }
        report.indexCount = indexRelPaths.size
        report.indexMissingOnDisk = indexRelPaths.size - indexFiles.size
        val indexSet = indexFiles.map { it.toAbsolutePath().normalize() }.toSet()
        report.diskNotInIndex = diskFiles.count { it.toAbsolutePath().normalize() !in indexSet }
        report.indexRelSet = indexFiles.map {
            corpusDir.toAbsolutePath().normalize().relativize(it.toAbsolutePath().normalize())
                .toString().replace('\\', '/')
        }.toSet()

        val allFiles = LinkedHashSet(diskFiles.map { it.toAbsolutePath().normalize() })
        for (p in indexFiles) allFiles.add(p.toAbsolutePath().normalize())

        System.err.println("磁盘文件: ${diskFiles.size}  索引文件: ${indexFiles.size}/${indexRelPaths.size}  并集: ${allFiles.size}")

        var done = 0
        val macroNames = collectMacroNames(allFiles)
        for (p in allFiles) {
            val rel = corpusDir.toAbsolutePath().normalize()
                .relativize(p).toString().replace('\\', '/')
            val r = FileResult(rel)
            try {
                scanFile(p, r, macroNames)
            } catch (e: Exception) {
                r.errors.add(Diag(-1, "scanner", "扫描器内部异常: ${e::class.simpleName}: ${e.message}"))
            }
            report.files.add(r)
            done++
            if (done % 500 == 0) System.err.println("  ... $done/${allFiles.size}")
        }
        return report
    }

    /**
     * ERH `#DEFINE` 宏名（大写归一）—— `[IF 宏]` / `[ELSEIF 宏]` 判定用
     * （spec: ErbLoader.cs:94/109；ERH 全量先于 ERB 装载 :40-75，故先扫一遍）。
     * 口径与 `CorpusScan.scan` 的宏名收集同源：`#DEFINE 名 [体]`，名 = 首个空白前 token。
     */
    private fun collectMacroNames(files: Collection<Path>): Set<String> {
        val out = HashSet<String>()
        for (p in files) {
            if (!p.fileName.toString().endsWith(".erh", ignoreCase = true)) continue
            val lines = try {
                LogicalLineReader.readAllLines(Files.readAllBytes(p))
            } catch (e: Exception) {
                continue
            }
            for (raw in lines) {
                val line = raw.trim()
                if (!line.startsWith("#")) continue
                val body = line.substring(1).trim()
                val kw = body.takeWhile { !it.isWhitespace() }.uppercase(Locale.ROOT)
                if (kw == "DEFINE") {
                    val name = body.substring(kw.length).trim().takeWhile { !it.isWhitespace() }
                    if (name.isNotEmpty()) out.add(name.uppercase(Locale.ROOT))
                }
            }
        }
        return out
    }

    private fun walkDisk(): List<Path> {
        if (!Files.isDirectory(corpusDir)) return emptyList()
        Files.walk(corpusDir).use { stream ->
            return stream.filter { it.isRegularFile() }
                .filter { p -> p.name.endsWith(".erb", ignoreCase = true) || p.name.endsWith(".erh", ignoreCase = true) }
                .sorted()
                .toList()
        }
    }

    /** lazyloadingfiles.dat：每行 `相对路径<TAB>FILETIME`，路径相对 corpus 目录，'\' 分隔 */
    private fun readIndex(file: Path): List<String> {
        val text = file.readText()
        return text.split('\n', '\r')
            .map { it.trimStart('\uFEFF') }
            .filter { it.isNotBlank() }
            .map { it.substringBefore('\t').replace('\\', '/') }
            .filter { it.endsWith(".erb", ignoreCase = true) || it.endsWith(".erh", ignoreCase = true) }
    }

    // -- 编码探测（与 LogicalLineReader.readAllLines 一致的 UTF-8 严格校验 → Shift-JIS 回退）--
    private fun detectEncoding(bytes: ByteArray): Pair<String, Boolean> {
        val hasBom = bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()
        val body = if (hasBom) bytes.copyOfRange(3, bytes.size) else bytes
        return try {
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            decoder.decode(java.nio.ByteBuffer.wrap(body))
            "UTF-8" to hasBom
        } catch (e: CharacterCodingException) {
            val text = String(body, charset("Shift_JIS"))
            "Shift-JIS" to text.contains('\uFFFD')
        }
    }

    private fun scanFile(path: Path, r: FileResult, macroNames: Set<String>) {
        val bytes = Files.readAllBytes(path)

        // 二进制探测：出现 NUL 字节即按二进制归类，不做词法分析
        if (bytes.indexOf(0) in 0 until minOf(bytes.size, 8192)) {
            r.binary = true
            r.encoding = detectEncoding(bytes).first
            return
        }

        val (enc, replacement) = detectEncoding(bytes)
        r.encoding = enc
        r.decodeReplacement = replacement

        val physical = LogicalLineReader.readAllLines(bytes)
        r.physicalLines = physical.size

        // TODO(verify): 本装置（ScanRunner，cmdScan 链路）不读游戏根（scan 子命令无
        // --game-root），没有可喂 LexerConfig.fromConfigStore 的 ConfigStore ——
        // reader 仍吃 LexerConfig 出厂默认（SystemAllowFullSpace=true）。
        // 2026-10-26 fixcore 波 A1 未接线，留待组长定补源方案。
        val reader = LogicalLineReader(
            physical,
            r.relPath,
            renameDic = renameDic.ifEmpty { null },
            macroNames = macroNames,
        )
        val lexer = ErbLexer()
        while (true) {
            val line = try {
                reader.readLogicalLine() ?: break
            } catch (e: LexError) {
                r.errors.add(Diag(e.lineNo, ROUTE_CONT, e.message ?: ""))
                continue
            }
            r.logicalLines++
            try {
                when (line.kind) {
                    LineKind.CODE -> routeCodeLine(lexer, line.content, line.lineNo, r)
                    LineKind.FUNCTION_LABEL, LineKind.GOTO_LABEL -> {
                        lexer.parseLabelLine(line.content, line.lineNo, line.filename)
                    }
                    LineKind.SHARP -> lexer.parseSharpLine(line.content, line.lineNo, line.filename)
                }
            } catch (e: LexError) {
                val route = when (line.kind) {
                    LineKind.SHARP -> ROUTE_SHARP
                    LineKind.CODE -> "unrouted" // routeCodeLine 内部已捕获，不应到达
                    else -> ROUTE_LABEL
                }
                r.errors.add(Diag(e.lineNo, route, e.message ?: ""))
            }
        }
        try {
            reader.fileEnd()
        } catch (_: LexError) {
        }
        r.warnings += reader.warnings
        r.warnings += lexer.warnings
    }

    /**
     * 复刻 LogicalLineParser.ParseLine（spec: LogicalLineParser.cs:385-570）第一级分派。
     * 路径上抛出的 LexError 与原版 CodeEE 等价（原版捕获后记 InvalidLine）。
     */
    private fun routeCodeLine(lexer: ErbLexer, content: String, lineNo: Int, r: FileResult) {
        if (content.isEmpty()) return // {} 块合并后全空白：原版 ParseLine 的 SkipWhiteSpace+EOS 返回 null
        var route = ROUTE_ASSIGN
        try {
            // + / - 开头：仅 ++/-- 合法 —— spec: LogicalLineParser.cs:397-410
            val first = content[0]
            if (first == '+' || first == '-') {
                route = ROUTE_PLUSMINUS
                val st = CharStream(content)
                val tokens = lexer.analyse(st, LexEndWith.EoL, LexAnalyzeFlag.NONE, lineNo)
                r.tokens += tokens.size
                val op = (tokens.firstOrNull() as? Token.Operator)?.code
                if (op == OperatorCode.Increment || op == OperatorCode.Decrement) {
                    r.stmtLines++
                } else {
                    r.errors.add(Diag(lineNo, route, "行首为'$first'但不是自增/自减（原版 InvalidLine）"))
                }
                return
            }

            // 行首标识符 —— spec: LogicalLineParser.cs:412-414 ReadFirstIdentifierWord
            val id = lexer.readSingleIdentifier(CharStream(content))
            if (id.isEmpty()) {
                r.errors.add(Diag(lineNo, ROUTE_FIRST_IDENT, "不正な文字で行が始まっています"))
                return
            }

            // 指令/方法命中 → 参数延后语句层 —— spec: LogicalLineParser.cs:415-475
            // 带 --engine-profile 时改用目标档行首合法集（命令集 ∪ 函数集 ∪ PORT_EXTENSIONS ∪
            // 结构码，接线缝 = statementAllowedNames）；数据源未接线时该视图为 null，此处按
            // 零过滤走原 568 项静态表 —— 不拿替代名单充当过滤集（EngineProfileView 类 KDoc）。
            val headSet = profile?.statementAllowedNames ?: ERB_INSTRUCTIONS
            if (id.uppercase(Locale.ROOT) in headSet) {
                route = ROUTE_INSTR_TAIL
                val next = CharStream(content).let { st ->
                    lexer.readSingleIdentifier(st)
                    if (!st.eos) st.current else CharStream.END_OF_STRING
                }
                if (next == CharStream.END_OF_STRING || next == ';' || next == ' ' || next == '\t' || next == '\u3000') {
                    r.stmtLines++
                } else {
                    r.errors.add(Diag(lineNo, route, "指令'$id'之后跟随非法字符（原版 InvalidLine）"))
                }
                return
            }

            // 赋值两段式 —— spec: LogicalLineParser.cs:536-556
            route = ROUTE_ASSIGN
            val st = CharStream(content)
            r.tokens += lexer.analyse(st, LexEndWith.Operator, LexAnalyzeFlag.NONE, lineNo).size
            lexer.readAssignmentOperator(st, lineNo)
        } catch (e: LexError) {
            r.errors.add(Diag(if (e.lineNo >= 0) e.lineNo else lineNo, route, e.message ?: ""))
        }
    }

    private fun ByteArray.indexOf(b: Byte): Int {
        for (i in indices) if (this[i] == b) return i
        return -1
    }
}

// ---------------------------------------------------------------------------
// 报告输出
// ---------------------------------------------------------------------------

private class StrategyAgg(val name: String) {
    var files = 0
    var errors = 0
    var warnings = 0
    var logicalLines = 0L
    var tokens = 0L
    var stmtLines = 0L
    var binary = 0
}

private fun printSummary(report: ScanReport) {
    val (all, index, union, engine) = aggregate(report)
    println()
    println("=== 策略对比 ===")
    println("策略     文件数   二进制  逻辑行        token        指令行        异常   警告")
    for (s in listOf(all, index, union, engine)) {
        println(
            "%-7s  %6d  %6d  %12d  %12d  %12d  %5d  %5d".format(
                s.name, s.files, s.binary, s.logicalLines, s.tokens, s.stmtLines, s.errors, s.warnings
            )
        )
    }
    println()
    println("磁盘不在索引内的文件: ${report.diskNotInIndex}   索引内缺失于磁盘: ${report.indexMissingOnDisk}")
    println("编码统计: " + report.files.groupingBy { it.encoding }.eachCount())
}

/** 按四种策略聚合（同一文件的异常在各策略内重复计数） */
private fun aggregate(report: ScanReport): StrategyAggs {
    val all = StrategyAgg("all")
    val index = StrategyAgg("index")
    val union = StrategyAgg("union")
    val engine = StrategyAgg("engine")
    fun aggInto(s: StrategyAgg, f: FileResult) {
        s.files++
        s.errors += f.errors.size
        s.warnings += f.warnings.size
        s.logicalLines += f.logicalLines
        s.tokens += f.tokens
        s.stmtLines += f.stmtLines
        if (f.binary) s.binary++
    }
    val idx = report.indexRelSet
    for (f in report.files) {
        aggInto(all, f)
        aggInto(union, f)
        if (f.relPath in idx) aggInto(index, f)
        // engine（报告参考用，非最终编译输入）：急切装载集的近似 = 磁盘 - 索引。
        // 定稿口径：erbcc 编译输入 = 全量目录扫描（all），索引内文件运行期懒装载仍会完整解析
        // （spec: ErbLoader.cs:256 !LazyLoadingFiles.Contains()、Process.cs:711、Process.cs:801-870）。
        if (f.relPath !in idx) aggInto(engine, f)
    }
    return StrategyAggs(all, index, union, engine)
}

private data class StrategyAggs(val all: StrategyAgg, val index: StrategyAgg, val union: StrategyAgg, val engine: StrategyAgg)

private fun writeReports(report: ScanReport, outDir: Path) {
    Files.createDirectories(outDir)

    val json = StringBuilder()
    json.append("{\n")

    // 异常按「消息+路由」分组（先写，便于阅读）
    json.append("  \"errorGroups\": [\n")
    appendGroups(json, report.files.flatMap { f -> f.errors.map { f.relPath to it } })
    json.append("  ],\n")

    json.append("  \"warningGroups\": [\n")
    appendWarningGroups(json, report.files.flatMap { f -> f.warnings.map { f.relPath to it } })
    json.append("  ],\n")

    // TOP 50 出错文件
    json.append("  \"topErrorFiles\": [\n")
    val errFiles = report.files.filter { it.errors.isNotEmpty() }
        .sortedWith(compareByDescending<FileResult> { it.errors.size }.thenBy { it.relPath })
        .take(50)
    errFiles.forEachIndexed { i, f ->
        json.append("    {\"file\": ${jstr(f.relPath)}, \"errors\": ${f.errors.size}, \"warnings\": ${f.warnings.size}}")
        json.append(if (i == errFiles.size - 1) "\n" else ",\n")
    }
    json.append("  ],\n")

    // 文件明细
    json.append("  \"files\": [\n")
    val total = report.files.size
    report.files.forEachIndexed { fi, f ->
        json.append("    {\"file\": ${jstr(f.relPath)}, \"encoding\": \"${f.encoding}\"")
        json.append(", \"binary\": ${f.binary}")
        json.append(", \"physicalLines\": ${f.physicalLines}, \"logicalLines\": ${f.logicalLines}, \"tokens\": ${f.tokens}, \"stmtLines\": ${f.stmtLines}")
        if (f.decodeReplacement) json.append(", \"decodeReplacement\": true")
        json.append(", \"errors\": ${f.errors.size}, \"warnings\": ${f.warnings.size}")
        if (f.errors.isNotEmpty() || f.warnings.isNotEmpty()) {
            json.append(", \"diagnostics\": [")
            val diags = (f.errors.map { Triple(it.lineNo, "ERROR", "${it.route}|${it.msg}") } +
                f.warnings.map { Triple(it.lineNo, "WARN", it.message) })
                .sortedBy { it.first }
            diags.forEachIndexed { di, (lineNo, level, msg) ->
                if (di > 0) json.append(", ")
                json.append("{\"line\": $lineNo, \"level\": \"$level\", \"msg\": ${jstr(msg)}}")
            }
            json.append("]")
        }
        json.append("}")
        if (fi != total - 1) json.append(",")
        json.append("\n")
    }
    json.append("  ]\n")
    json.append("}\n")

    val outFile = outDir.resolve("report.json")
    Files.writeString(outFile, json.toString())
    println("报告已写入: ${outFile.toAbsolutePath()}")

    // TSV 摘要：每文件一行
    val tsv = StringBuilder("file\tencoding\tbinary\tphysicalLines\tlogicalLines\ttokens\tstmtLines\terrors\twarnings\n")
    for (f in report.files) {
        tsv.append(f.relPath).append('\t').append(f.encoding).append('\t')
            .append(if (f.binary) 1 else 0).append('\t')
            .append(f.physicalLines).append('\t').append(f.logicalLines).append('\t')
            .append(f.tokens).append('\t').append(f.stmtLines).append('\t')
            .append(f.errors.size).append('\t').append(f.warnings.size).append('\n')
    }
    val tsvFile = outDir.resolve("files.tsv")
    Files.writeString(tsvFile, tsv)
    println("文件清单已写入: ${tsvFile.toAbsolutePath()}")
}

private fun appendGroups(json: StringBuilder, items: List<Pair<String, Diag>>) {
    data class Diag2(val file: String, val lineNo: Int, val route: String, val msg: String)
    val ds = items.map { (f, d) -> Diag2(f, d.lineNo, d.route, d.msg) }
    val groups = ds.groupBy { "${it.route}|${it.msg}" }
    groups.entries.sortedByDescending { it.value.size }.forEachIndexed { gi, (key, list) ->
        val route = list[0].route
        val msg = list[0].msg
        json.append("    {\"route\": ${jstr(route)}, \"msg\": ${jstr(msg)}, \"count\": ${list.size}, \"examples\": [")
        list.take(5).forEachIndexed { i, d ->
            if (i > 0) json.append(", ")
            json.append("{\"file\": ${jstr(d.file)}, \"line\": ${d.lineNo}}")
        }
        json.append("]}")
        json.append(if (gi == groups.size - 1) "\n" else ",\n")
    }
}

private fun appendWarningGroups(json: StringBuilder, items: List<Pair<String, LexWarning>>) {
    data class W(val file: String, val lineNo: Int, val msg: String)
    val ds = items.map { (f, w) -> W(f, w.lineNo, w.message) }
    val groups = ds.groupBy { it.msg }
    groups.entries.sortedByDescending { it.value.size }.forEachIndexed { gi, (msg, list) ->
        json.append("    {\"msg\": ${jstr(msg)}, \"count\": ${list.size}, \"examples\": [")
        list.take(5).forEachIndexed { i, d ->
            if (i > 0) json.append(", ")
            json.append("{\"file\": ${jstr(d.file)}, \"line\": ${d.lineNo}}")
        }
        json.append("]}")
        json.append(if (gi == groups.size - 1) "\n" else ",\n")
    }
}

private fun jstr(s: String): String {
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
