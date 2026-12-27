package com.kotera.port.vmdbg

import java.io.PrintStream
import kotlin.system.exitProcess

/**
 * vmdbg CLI 入口（CONTRACT-DBG1 路2）：子命令式、无交互、面向 agent。
 *
 * ## 全局约定
 *
 * - **选项可在任意位置**（全局与子命令选项共用一个解析器，见 [Args]）；子命令 = 第一个位置参数。
 * - `--erbc <erbc.v1 目录>` / `--game <游戏根>` 优先；缺省读环境变量 `KOTERA_ERBC_DIR` /
 *   `KOTERA_GAMEDIR`（与 `erbcBootProfile` 同名同义，core-vm/build.gradle.kts:196-209 的旋钮口径，
 *   不发明第三套名字）。
 * - 退出码：`0` = 命令成功（call/trace = PASS；where = 已读到现场或无错误记录；
 *   sweep/ledger/disasm/var/vars = 正常完成）；`1` = 用法错误或装配失败；`2` = 目标不存在
 *   （call/trace 的 NOT_FOUND、var 的未定义变量；snapshot validate/expand/diff = 快照主文件缺失）；
 *   `3` = 运行期脚本错误（call/trace 的 CODEEE / STEP_LIMIT / STACK_OVERFLOW / WALL_LIMIT / ERROR）
 *   或快照分析 INVALID（sidecar 不可解析 / schema 违规、二进制容器版本 ≠ 1808）。sweep 的失败
 *   **不是**工具错误 —— 挖虫结果全部落 `--out`，进程退出码恒 0。
 * - 输出给人读也给脚本读：机器可断言的字段用 `key=value` 行，人看的补充段（控制台尾、
 *   反汇编正文）跟在 `---` 分隔行之后。
 * - **语料只读铁律的落地点在 [Assembler]**：存档层写侧全部重定向到临时沙箱目录，
 *   游戏根只读；`writeRoot` 保持 null（SAVETEXT / OUTPUTLOG 拒写）。
 *
 * ## 子命令（W1 交付集合）
 *
 * | 命令 | 语义 |
 * |---|---|
 * | `call <函数名> [--args 0,1,...] [--steps N]` | runtime.callFunction 调任意函数，输出状态/位置/步数/耗时/控制台尾 10 行 |
 * | `trace <函数名> [--steps N] [--capacity N] [--out 文件]` | 依赖路1 语句探针（StatementProbe），环形缓冲逐语句轨迹 |
 * | `where` | 最近一次错误的现场（call 落盘的 last-error.json，经 `--work` 共享） |
 * | `var <名字>[i,j]` / `vars <glob>` | 读单变量 / 枚举变量名 |
 * | `disasm <pc> [-n 条数]` | Program.op/a/b/c/lineOf + Disassembler 还原指令区间 |
 * | `sweep [--out 目录] [--only regex] [--skip-methods] [--shard i/n] [--resume]` | 全量函数清扫（见 [CmdSweep]） |
 * | `ledger diff --base <sweep.jsonl> --head <sweep.jsonl>` | 失败指纹台账 diff（见 [CmdLedger]） |
 * | `set <名字>[i,j] = <值>` / `cheat <配方>` | 状态注入 + 审计 trail（DBG4 P1，见 [CmdSet]） |
 */
fun main(args: Array<String>) {
    exitProcess(Cli.run(args, System.out, System.err))
}

/** 进程级常量与用法文本。 */
object Cli {

    /** 会话 RNG 种子（CONTRACT-DBG1 路2 钉死；与 GameBootSmoke.RAND_SEED 同值）。 */
    const val RAND_SEED = 20260226L

    /**
     * call/trace 的步数闸缺省 = 产品 GameSession.DEFAULT_MAX_STEPS_PER_RUN
     * （20,000,000，GameSession.kt:718 / :119-120）。红 J（NEWGAME-STEP-SPIN）：重载模组
     * INIT_STARTINGLV→SHOW_ABLUP_SELECT 合法步耗可达 5-10M，旧值 5,000,000 会误杀。
     */
    const val DEFAULT_CALL_STEPS = 20_000_000L

    /** sweep 的逐函数步数闸缺省（CONTRACT-DBG1 路2 sweep 规格）。 */
    const val DEFAULT_SWEEP_STEPS = 2_000_000L

    /** sweep 的逐函数墙钟缺省（毫秒）： ImmediateInputSink 挂起检测的兜底（见 WallBudget）。 */
    const val DEFAULT_WALL_MS = 10_000L

    /** trace 环形缓冲缺省条数（CONTRACT-DBG1 路2 trace 规格：定长缺省 100,000 条，超限丢最旧）。 */
    const val DEFAULT_TRACE_CAPACITY = 100_000

    /** call/trace 输出的控制台尾行数（CONTRACT-DBG1 路2 call 规格：控制台尾 10 行）。 */
    const val CONSOLE_TAIL_LINES = 10

    const val USAGE = """vmdbg —— kotera VM 调试器（CONTRACT-DBG1 路2；无交互、面向 agent）

用法: vmdbg [--erbc <erbc.v1 目录>] [--game <游戏根>] [--work <目录>] <子命令> [参数] [--steps N]

全局选项:
  --erbc <目录>     erbc.v1 产物目录（含 program.erbc / program.meta）；缺省读 KOTERA_ERBC_DIR
  --game <目录>     游戏根（ERB 的上一级，含 CSV / emuera.config）；缺省读 KOTERA_GAMEDIR
  --work <目录>     状态目录（call 落 last-error.json，where 读它）；缺省 <系统临时目录>/kotera-vmdbg
  --sandbox <目录>  固定存档/内存库沙箱（必须是 --work 下的子目录）；缺省每次 <work>/save-sandbox-<随机>。
                    显式给定时跨进程复用同一写根，用于验证「首次建库 / 二次会话不重建」。
  --steps N         单次 run 步数闸（VmConfig.maxStepsPerRun）；call/trace 缺省 20000000，sweep 缺省 2000000
  --step-wall-ms N  单段落墙钟闸（VmConfig.maxRunMillis，段落 = 相邻两次让出点之间）；缺省 0 = 关闭。
                    >0 时「一次提交后不回等待点」的纯计算挂起会在超时点被中断，抛点函数名/行号/pc/
                    调用链随 StepLimitExceeded(elapsedMs>=0) 进台账（与 --steps 的步数闸互不顶替）
  --compat-load     兼容装载档（obs-compat512）：loadMapped(compat = true)（解码期去重/校验串行）
                    + 照产品侧逢段必收（每个解码分段 mark 一次全量 GC，侧车/会话交界各一次）。
                    缺省关 = 单参 loadMapped、无 mark、无额外 GC（与改前逐字相同）
  --load-precheck   装载前打一行 estimateHeap 读数（requiredBytes/requiredMiB/maxMemoryBytes/
                    maxMemoryMiB/sufficient/artifactBytes/metaBytes/instructions），
                    同时自证 -Xmx 挡位真的生效（512m ⇒ maxMemoryBytes=536870912）

子命令:
  call <函数名> [--args 0,1,...] [--pre "FN1;FN2"] [--addchara 1,2] [--sets "NAME[i,j]=V;..."] [--inputs "768,0"] [--steps N]
      调用任意函数。能解析成整数的实参进 intArgs、其余进 strArgs（桶内保序）。
      --pre 先在同一 GameSession 里按序跑无实参真实函数（分号分隔；SQL_CONNECT 连接不跨进程，
            真启动链必须同会话先跑 QOL_DB_INIT 这类入口）；逐条打印 preCall[i]=...；
      --addchara 逐号走 VariableStore.addCharacter（与 ERB ADDCHARA 语句同一实现）；
      --sets 逐项走 CmdSet 的公开写单点（分号分隔，值内不含分号），三者都在目标调用前生效。
      --inputs 按序喂给 INPUT/INPUTS 的取值面（逗号分隔；INT 等待点的项必须是整数，
            脚本耗尽即回落缺省口径：INT 取默认/0、STR 取默认/空串）；用于「取值决定分支」
            的真实入口复现（如菜单用玩家输入号选详情），--pre 会先消费脚本。
      输出 status/target/location/message/steps/elapsedMs/callChain + 控制台尾 10 行。
      status: PASS / NOT_FOUND / CODEEE / STEP_LIMIT / STACK_OVERFLOW / WALL_LIMIT / ERROR
  trace <函数名> [--pre "FN1;FN2"] [--addchara 1,2] [--sets "NAME[i,j]=V;..."] [--inputs "768,0"] [--steps N] [--capacity N] [--out <文件>]
      依赖路1 语句探针（ProcessRuntime.statementProbe）。逐条输出「函数 行号 语句摘要 耗时ns」，
      环形缓冲定长（缺省 100000）超限丢最旧；--out 落盘代替 stdout。
  where
      最近一次错误的现场（funcName/line/pc/callChain/message）；数据来自 call/trace 写下的
      last-error.json。没有记录时输出 status=NO_ERROR 并以 0 退出。
  var <名字>[i,j]
      读单个变量（缺省下标 [0]；先按整数读，字符串变量自动换 readStr）。
  vars <glob>
      枚举变量名（系统注册表 registry.all + 用户变量 allUserVars，glob 支持 星号 与 问号）。
  disasm <pc> [-n 条数]
      从 pc 起反汇编 n 条（缺省 16）：每条输出 pc/line/words + Disassembler 文本。
  srcmap <pc> [-n 条数] | srcmap --func <名字> | srcmap --audit
      pc → 文件:行:函数 的离线查询面（MODERN-R4-C）：只读 --erbc（program.erbc + 同目录
      program.meta），不装配会话、不需要 --game。行号两列：line0 = Program.lineOf 原值（0 基），
      line1 = line0 + 1（line0 < 0 时原样）；合成标记 position（· 开头）标 synthetic=true，
      不可拆标 posUnsplit=true，无归属标 owned=false（func=- file=- line0=-1 line1=-1）。
      --audit 报七计数（pcTotal/pcUnowned/funcNoPosition/funcSyntheticPosition/
      funcNonIncreasingEntry/distinctFiles/linesUnknown）+ 三个诊断计数（pcSynthetic/funcTotal/
      funcAbsoluteFile）。退出码 0 正常（含 --audit 报了异常）/ 1 用法或装载失败 /
      2 pc 越界或函数名不存在。
  sweep [--out <目录>] [--only <regex>] [--skip-methods] [--shard i/n] [--resume] [--wall-ms N]
  probe --out <目录> [--seed-snap <快照>] [--only <regex>] [--skip-methods] [--shard i/n] [--wall-ms N] [--max N]
      逐函数隔离批跑（每函数前还原基线快照 + 复位进程内瞬态），输出 probe.jsonl / summary.md；
      「宿主能力缺口」高信号单列，专抓 CALLTRAIN/UPCHECK 这类选项路径才触发的 SystemOps 未接错误。
      全量函数清扫（跳过事件函数与编译器合成入口）。产 sweep.jsonl（每函数一条终态记录，
      字段 fn/key/status/cls/line/pc/msg/steps/elapsedMs + covered/stmts/coverPct =
      语句覆盖率%（分母 = 函数区间语句 marker 数，分子 = distinct 执行 marker pc，
      -1 = 不适用；「执行过」≠「成功」）；执行前先写 RUNNING 占位并 flush，
      完成后原地覆写 —— 挂死时最后一行 RUNNING 即肇事者。
      summary.md = 状态计数 + 失败分层（fresh 线索 TOP / 已知噪声两表）+ 语句覆盖率仪表。
  recheck --from <sweep.jsonl> [--status CODEEE,...] [--max N] [--out <目录>]
      sweep 失败条目的 fresh 单跑批量复核（CONTRACT-DBG-TOOLING）：每条独立装配、与 sweep
      同口径裸跑（全 0 整参 + 全空串参），产 recheck.jsonl + recheck.md 对照表。
      结论：CONFIRMED（仍失败且同状态，真线索）/ CLEAR（fresh PASS，串染实锤）/
      SHIFTED（仍失败但状态变了，需人工）/ NOT_FOUND（产物换过，无法复核）。
      有 CONFIRMED 时退出码 3。一条 ≈ 全量装载，--max 默认 20。
  ledger diff --base <sweep.jsonl> --head <sweep.jsonl>
      失败指纹台账 diff：新增 / 修复 / 回归 三类 + 计数表（见 CmdLedger 的口径说明）。
  set <名字>[i,j,...] = <整数 或 "字符串">
      写单变量（写前读旧值、写后立即回读 old→new）。值：首尾成对双引号 = 字符串，
      其余先试整数、失败按原样字符串。每次成功注入追加一行 JSONL 到 <work>/audit.jsonl
      （ts/op/name/idx/old/new）。未定义名 / 维度不符 / 类型不符 → status=CODEEE + 退出码 2。
  cheat money <N> | cheat day <N> | cheat raw <名字>[i]=<值>
      零脑配配方：money/day = MONEY[0] / DAY[0] 设为 N（SystemLayout.kt:15-16）；
      raw 是 set 的别名。eraTW 专用配方待按语料核实后追加（不猜变量名）。
  sql <连接串> <语句> [--max N]
      用真实桌面 SQLite 驱动（与 GameSession 同一个 DesktopSqliteHost）在 --sandbox 的
      sql/ 写根上开库执行一条语句；SELECT 逐行输出 row[i]=列值（--max 缺省 100 行，
      截断时 rows 为实际返回行数），非查询输出 changes=total_changes 差值。
      用于读回首次/二次会话后的行数（GRAPH_DISTANCE / QOL_DISH_DB / MAX(slot)）。
  snapshot [--out <文件>]
      调试快照（DBG4 P2）：变量面走引擎 saveData 全链（落快照专用槽 99、只进 --work 沙箱，
      游戏根零接触），主文件 = 游戏自身 save 格式；sidecar（<主文件>.json）记 RNG 状态 /
      console 尾 200 行 / funcStack-depth 反射快照（只记录）/ commit / randSeed / 墙钟。
      缺省 --out <work>/snapshot.dbg。
  snapshot validate [<快照>]
      离线校验（MODERN-T3 R1）：主文件容器（二进制魔数/版本 1808/校验表；文本首行整数；
      未知只告警）+ sidecar schema（必需字段/类型/rngState 长度 0 或 625）。不装配会话、
      不读 --erbc/--game。退出码 0 PASS / 2 主文件缺失 / 3 INVALID；sidecar 缺席只告警。
  snapshot expand [<快照>] [--out <文件>]
      离线可读化：主文件字节数/sha256/容器 + sidecar 全部字段 + funcStack（栈顶在前）
      与 console 尾段；rngState 给 head 前 8 个与整态 sha256。变量值必须装配会话 ——
      输出 vars=not-expanded(offline; use restore)。--out 给了只打印 status/out 一行。
  snapshot diff <快照a> <快照b>
      两份快照对比：主文件 sha256/字节数/容器、sidecar 逐字段 same、funcStack 与
      consoleTail 首个差异下标、rngState 差异计数；末行 same=<bool>。报告恒产出，
      same=false 仍退出 0；主文件缺失 2、sidecar 不可解析 3。
  restore <快照>
      新装配会话（同 randSeed）后还原：变量面走引擎 LOADDATA 全链（读侧 = 沙箱的
      FileSystemOps），RNG 按 sidecar setState。调用栈不还原 = 正确语义（原版 LOADDATA
      整栈丢弃）。快照路径缺省 <work>/snapshot.dbg。
  heap
      打印本进程真实生效的 JVM 挡位（jvmMaxHeapBytes / jvmMaxHeapMiB / jvmTotalMiB /
      jvmUsedMiB / jvmVersion / jvmName）。用于自证 desktop.py --xmx 真的透传到了
      被测进程：512m 挡位下 jvmMaxHeapBytes 应为 536870912（devtools/heap_gate.py 的挡位项就用它）。
  log [--tags event,rng[,var]] [--watch N1,N2] [--max N] [--out <文件>] -- call <FN> [--args ...]
      结构化事件流（DBG4 P3）：-- 之后原样转发给 call（只包装 call）。每行
      {"seq","tag","event","payload"} 落 --out（缺省 <work>/dbg-log.jsonl）。三个挂点
      （函数进出 / RNG 出号 / watch 名单命中写入）全部 core 侧可空观察口，缺省零行为。
      --max 缺省 1000000 条截断；--tags var 必须带 --watch 名单。
  moddiag <jsonl 文件>
      失败归因摘要（只读）：读 RuntimeDiagnostics.exportJsonLines 的落盘文件，按
      (domain, package, outcome) 聚合出 mod.diag.summary 行（只 FAILED/REJECTED，
      count 降序 + key 字典序；聚合口径与引擎同一个函数）。坏路径/坏行折退出码 1。
  modlist <gameRoot>
      按包声明清单（只读）：解码 <gameRoot>/mods/rt2 下的全部 manifest（生产同一个
      ManifestCodec.decode），逐包输出 mod.decl.* 行 —— 身份/版本/minApi、各声明域计数、
      hook 槽（target/phase/priority/权限位）、任务槽与模板、全局/私有变量、实体原型与
      schema、设置项、chara 路由、写授权、宏、覆盖函数、CSV 补丁、依赖与外部调用。
      坏 manifest 只上 mod.decl.error 一行，不中断其余包。这是「作者写了什么」的静态面，
      与 moddiag 的「跑起来哪失败了」互补。
  explore ... --boot-only
      只引导不跑局（obs-compat512）：引导到落 <out>/seed.dbg 即收工，不跑任何局；
      与 --soak-min 互斥。缺省关 = 既有行为
  bench-load
      性能度量：走真实装配链（loadMapped + BootMetadata.read + GameSession 装配）只装载不执行，
      输出 phase=<名> ms=<值> 与 bench=load status=PASS elapsedMs=<值>（供 devtools/perf_vm.py）
  bench-exec
      性能度量：编译内置固定 ERB 脚本并调用入口函数一次（无输入等待、不选选项），
      输出 bench=exec status=PASS steps=<值> elapsedMs=<值> nsPerStep=<值>
  kernel-oracle --fixture <file.erb|目录> --out <目录> [--entry MAIN]
      M0 golden 捕获（CONTRACT-RUST-KERNEL §4.4）：在内存中编译 fixture ERB 并调用入口，
      写 <out>/events.jsonl（print/newline 事件，UTF-16LE 小写 hex）与 <out>/state.json
      （return_int/rng_state_hex/pc/call_depth）。--fixture 缺省目录时取其中的 m0_flow.erb。
      退出码 0 成功 / 1 用法或装配错误 / 2 fixture 不存在。
  help
"""

    /** CLI 主入口；[out]/[err] 注入以便单测捕获。 */
    fun run(args: Array<String>, out: PrintStream, err: PrintStream): Int {
        val parsed = Args.parse(args.toList())
        val cmd = parsed.positional.firstOrNull()
        if (cmd == null || cmd == "help" || cmd == "--help" || parsed.flag("help")) {
            out.println(USAGE)
            return if (cmd == null && !parsed.flag("help") && args.isNotEmpty()) 1 else 0
        }
        return try {
            when (cmd) {
                "call" -> CmdCall.run(parsed, out, err)
                "trace" -> CmdTrace.run(parsed, out, err)
                "where" -> CmdWhere.run(parsed, out, err)
                "var" -> CmdVar.run(parsed, out, err)
                "vars" -> CmdVars.run(parsed, out, err)
                "disasm" -> CmdDisasm.run(parsed, out, err)
                "srcmap" -> CmdSrcMap.run(parsed, out, err)
                "shots" -> CmdShots.run(parsed, out)
                "sweep" -> CmdSweep.run(parsed, out, err)
                "probe" -> CmdProbe.run(parsed, out, err)
                "recheck" -> CmdRecheck.run(parsed, out, err)
                "ledger" -> CmdLedger.run(parsed, out, err)
                "set" -> CmdSet.run(parsed, out, err)
                "cheat" -> CmdSet.runCheat(parsed, out, err)
                "sql" -> CmdSql.run(parsed, out)
                "snapshot" -> CmdSnap.run(parsed, out, err)
                "restore" -> CmdSnap.runRestore(parsed, out, err)
                "heap" -> CmdHeap.run(out)
                "moddiag" -> CmdModDiag.run(parsed, out)
                "modlist" -> CmdModList.run(parsed, out)
                "bench-load" -> CmdBench.runLoad(parsed, out)
                "bench-exec" -> CmdBench.runExec(parsed, out)
                "kernel-oracle" -> CmdKernelOracle.run(parsed, out, err)
                "log" -> CmdLog.run(args, out, err)
                "explore" -> run {
                    CmdExplore.policyFactory = CmdExplore.PolicyFactory { name, seed -> createExplorePolicy(name, seed) }
                    CmdExplore.run(parsed, out, err)
                }
                else -> {
                    err.println("无法识别的子命令: $cmd")
                    err.println(USAGE)
                    1
                }
            }
        } catch (e: CliError) {
            err.println("vmdbg: ${e.message}")
            // 因果链逐段打印（2026-11-15 装置取证面）：CodeEE 现在会挂原始异常（根因），
            // 只打 message 会把「为什么」再次吞掉 —— agent 台账要的是整条链的类名+消息。
            var c = e.cause
            while (c != null) {
                err.println("vmdbg:   ↳ ${c.javaClass.simpleName}: ${c.message}")
                c = c.cause
            }
            1
        }
    }
}

/** 用法/装配错误（统一折成退出码 1，不暴露堆栈给 agent）。 */
class CliError(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * 极简选项解析：`--key value`、`--flag`、位置参数混收；选项可在任意位置。
 * `-n 4`（disasm 的条数）按 `-key value` 同形解析。
 */
class Args private constructor(
    val positional: List<String>,
    private val values: Map<String, String>,
    private val flags: Set<String>,
) {

    companion object {
        /** 带值的选项名（其余 `--xxx` 记为布尔旗标）。 */
        private val VALUE_OPTS = setOf(
            "--erbc", "--game", "--work", "--sandbox", "--steps", "--step-wall-ms", "--args", "--out",
            "--only", "--addchara", "--sets", "--pre", "--inputs",
            "--shard", "--wall-ms", "--capacity", "-n", "--base", "--head", "--from",
            "--tags", "--watch", "--max",
            // DBG-TOOLING 波：recheck 的状态过滤条；产物新鲜度校验的源码树根（缺省自动定位）。
            "--status", "--source-root",
            // SCREENSHOT-SWEEP：call --shot 的出图旋钮（渲染口径与 :desktop / uipreview 同源）。
            "--shot", "--screen", "--columns", "--dpi", "--plan", "--frames", "--seed", "--png-encoder", "--load-slot",
            // WAVE-18 kernel-oracle 子命令：M0 夹具与 golden 输出目录、入口函数。
            "--fixture", "--entry",
        ) + CmdExplore.VALUE_OPTS_NEEDED + CmdSrcMap.VALUE_OPTS_NEEDED

        fun parse(tokens: List<String>): Args {
            val positional = ArrayList<String>()
            val values = HashMap<String, String>()
            val flags = HashSet<String>()
            var i = 0
            while (i < tokens.size) {
                val t = tokens[i]
                if (t in VALUE_OPTS) {
                    val v = tokens.getOrNull(i + 1)
                        ?: throw CliError("选项 $t 缺少参数")
                    values[t] = v
                    i += 2
                } else if (t.startsWith("--")) {
                    flags.add(t)
                    i += 1
                } else {
                    positional.add(t)
                    i += 1
                }
            }
            return Args(positional, values, flags)
        }
    }

    /** 布尔旗标（`--skip-methods` / `--resume` / `--help`）。 */
    fun flag(name: String): Boolean = name in flags

    /** 选项值；未给 = null。 */
    fun value(name: String): String? = values[name]

    /** 选项值；未给 = 缺省。 */
    fun valueOr(name: String, def: String): String = values[name] ?: def

    /** 长整选项；给了但解析不动 = 用法错误。 */
    fun longOr(name: String, def: Long): Long {
        val raw = values[name] ?: return def
        return raw.toLongOrNull() ?: throw CliError("选项 $name 不是整数: $raw")
    }
}
