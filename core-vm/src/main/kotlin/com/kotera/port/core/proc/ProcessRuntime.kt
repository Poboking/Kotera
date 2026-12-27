package com.kotera.port.core.proc

import com.kotera.port.core.audio.SoundChannelTable
import com.kotera.port.core.code.CallArg
import com.kotera.port.core.code.EventRegistry
import com.kotera.port.core.code.HookedCallReturn
import com.kotera.port.core.code.InfiniteLoopAlert
import com.kotera.port.core.code.InfiniteLoopAnswer
import com.kotera.port.core.code.RuntimeCallArg
import com.kotera.port.core.code.RuntimeCallResolution
import com.kotera.port.core.code.Opcode
import com.kotera.port.core.code.Program
import com.kotera.port.core.code.SlotAddr
import com.kotera.port.core.code.SymbolCatalog
import com.kotera.port.core.code.VmConfig
import com.kotera.port.core.code.VmHost
import com.kotera.port.core.mod.ModChainRuntimePlan
import com.kotera.port.modapi.ModValue
import com.kotera.port.core.code.VirtualMachine
import com.kotera.port.core.compile.CallDefaults
import com.kotera.port.core.compile.EXPR_STR_TEMP_PREFIX
import com.kotera.port.core.compile.EXPR_TEMP_PREFIX
import com.kotera.port.core.debug.BeforeStatementProbe
import com.kotera.port.core.debug.DEBUG_API_VERSION
import com.kotera.port.core.debug.DebugCapabilities
import com.kotera.port.core.debug.DebugErrorCode
import com.kotera.port.core.debug.DebugPauseController
import com.kotera.port.core.debug.ErrorCode
import com.kotera.port.core.debug.ErrorSnapshot
import com.kotera.port.core.debug.ErrorTrace
import com.kotera.port.core.debug.FrameView
import com.kotera.port.core.debug.FunctionTrace
import com.kotera.port.core.debug.LocalElemPage
import com.kotera.port.core.debug.LocalPage
import com.kotera.port.core.debug.PauseReason
import com.kotera.port.core.debug.PauseState
import com.kotera.port.core.debug.SourceSite
import com.kotera.port.core.debug.StatementBoundary
import com.kotera.port.core.debug.StatementTrace
import com.kotera.port.core.debug.TraceEvent
import com.kotera.port.core.debug.TraceSink
import com.kotera.port.core.debug.TurnTrace
import com.kotera.port.core.debug.VarWriteTrace
import com.kotera.port.core.vars.VarWriteProbe
import com.kotera.port.core.err.CodeEE
import com.kotera.port.core.err.notDefinedLabelName
import com.kotera.port.core.expr.ArgsEndWith
import com.kotera.port.core.lexer.LangKey
import com.kotera.port.core.expr.DotNetDoubleFormat
import com.kotera.port.core.expr.EvalContext
import com.kotera.port.core.expr.Expr
import com.kotera.port.core.expr.ExprEvalException
import com.kotera.port.core.expr.ExprParseException
import com.kotera.port.core.expr.ExprParser
import com.kotera.port.core.expr.FormStringTerm
import com.kotera.port.core.expr.FloatLiteral
import com.kotera.port.core.expr.IntLiteral
import com.kotera.port.core.expr.StrLiteral
import com.kotera.port.core.expr.IdentifierResolver
import com.kotera.port.core.expr.OperandType
import com.kotera.port.core.expr.ParserConfig
import com.kotera.port.core.compat.StringCompareDialect
import com.kotera.port.core.expr.Value
import com.kotera.port.core.expr.VarInfo
import com.kotera.port.core.expr.VarRef
import com.kotera.port.core.expr.VariableReader
import com.kotera.port.core.expr.toCodeEE
import com.kotera.port.core.frontend.EventBucket
import com.kotera.port.core.fn.BuiltinEvalContext
import com.kotera.port.core.fn.BuiltinHost
import com.kotera.port.core.fn.Builtins
import com.kotera.port.core.fn.ConfigMethods
import com.kotera.port.core.fn.EngineSurface
import com.kotera.port.core.fn.UserFunctionKind
import com.kotera.port.core.fn.EmDataPools
import com.kotera.port.core.fn.formatDotNet
import com.kotera.port.core.stmt.BuiltinSymbols
import com.kotera.port.core.save.SaveWiring
import com.kotera.port.core.host.Alignment
import com.kotera.port.core.host.ConsoleBridge
import com.kotera.port.core.host.ConsoleSink
import com.kotera.port.core.host.GlyphMaskHost
import com.kotera.port.core.host.GlyphMaskHostProvider
import com.kotera.port.core.host.GRAPHICS_SLOT
import com.kotera.port.core.host.GraphicsPool
import com.kotera.port.core.host.GraphicsSink
import com.kotera.port.core.host.InputSink
import com.kotera.port.core.host.LineBufferConsoleSink
import com.kotera.port.core.host.NoopGraphicsSink
import com.kotera.port.core.host.NoopInputSink
import com.kotera.port.core.host.NoopSoundSink
import com.kotera.port.core.host.SaveLoadHandoff
import com.kotera.port.core.host.SemConfigHost
import com.kotera.port.core.host.SoundSink
import com.kotera.port.core.host.SpritePool
import com.kotera.port.core.lexer.CharStream
import com.kotera.port.core.lexer.ErbLexer
import com.kotera.port.core.lexer.FormStrEndWith
import com.kotera.port.core.lexer.LexAnalyzeFlag
import com.kotera.port.core.lexer.LexError
import com.kotera.port.core.lexer.LexEndWith
import com.kotera.port.core.lexer.LexerConfig
import com.kotera.port.core.lexer.StrEndWith
import com.kotera.port.core.mod.DispatchDepthGuard
import com.kotera.port.core.mod.FunctionHookWiring
import com.kotera.port.core.mod.ModEventTriggerTarget
import com.kotera.port.core.mod.ModEventTriggerWiring
import com.kotera.port.core.mod.NestedHookGate
import com.kotera.port.core.mod.ModEventWiring
import com.kotera.port.core.rand.Sfmt19937
import com.kotera.port.core.sem.DataSections
import com.kotera.port.core.sem.ExecContext
import com.kotera.port.core.sem.ExecResult
import com.kotera.port.core.sem.SemConfig
import com.kotera.port.core.sem.StatementExecutor
import com.kotera.port.core.sem.SystemOps
import com.kotera.port.core.code.StmtEnv
import com.kotera.port.core.code.StmtOutcome
import com.kotera.port.core.config.ConfigChainSource
import com.kotera.port.core.config.ConfigKey
import com.kotera.port.core.stmt.FunctionCode
import com.kotera.port.core.stmt.Statement
import com.kotera.port.core.stmt.toExprTokens
import com.kotera.port.core.vars.RefUserVar
import com.kotera.port.core.vars.Storage
import com.kotera.port.core.vars.UserVar
import com.kotera.port.core.vars.VarDef
import com.kotera.port.core.vars.VarType
import com.kotera.port.core.vars.VariableStore
import com.kotera.port.core.sem.FlatStmtSource
import kotlin.concurrent.Volatile

/**
 * [ProcessRuntime.frames] 单次返回的帧数上限：超出只保留**最内**的那几帧（排障最有价值的是
 * 靠顶的调用链），但 [FrameView.index] 仍是真实下标 —— 宿主能看出「上面还有 N 层没给我」。
 */
private const val MAX_LIVE_FRAMES = 256

/**
 * 函数调用运行时 —— 原版 `GameProc.Function`（CalledFunction + ProcessState + CALL 家族语句）
 * 的移植核心。
 *
 * ## 三层职责
 *
 * **1. VmHost 桥（VM 驱动的调用全生命周期）**：[VirtualMachine] 的 `_CALL`/`_RET` 触发
 * [onFunctionEnter]/[onFunctionExit]，本类在此完成：
 * - 作用域进入/离开：[VariableStore.enterFunction]/[leaveFunction]（私有 #DIM 栈式嵌套）。
 *   spec: ProcessState.cs:438-450（IntoFunction → ScopeIn + 实参 SetValue）、
 *   Process.cs:531-536（ScopeOut）。
 * - 实参绑定：按位置把实参写入 ARG / ARGS 两套数组（见下方"调用约定"）。
 * - 局部长度注册：#LOCALSIZE / #LOCALSSIZE / 形参数 → [VariableStore.defineLocalLengths]。
 *
 * **2. 根级调用 API（宿主 / 未来语句执行层驱动）**：[execute] / [callFunction] / [tryCall] /
 * [callForm] / [callF] / [tryCallF] / [executeEvent] / [begin]。原版这些语义分散在
 * Process.cs 的状态机里；本类把它们收拢为显式 API。
 *
 * **3. 语句桥（契约 C4/C5/C6，M2 执行层接线）**：VM 主循环把 marker 指令
 * （op 29..197，a=语句池下标）交给 [executeStatement]，sem 的 [StatementExecutor] 在
 * [execContext] 上执行语句语义；`ExecResult.Normal/Quit/Begin` 映射为
 * `StmtOutcome.Normal/Stop`。动态名 CALL 走 `_CALL_BY_NAME` → [resolveFunctionIndex]
 * （命中与 `_CALL` 同一条建帧路径，VM 内部共用 callInto，天然无重入）。
 * 文字流出口唯一：VM 的 `print` 与 sem 语句的 `ExecContext.console` 是**同一个**
 * [consoleBridge]（C6）；[output] 只是它的累计镜像。
 *
 * ## 调用约定（与 compile agent 的字节码契约）
 *
 * - 调用点把整型实参按序放入自己帧的 R0..R(ni-1) **整数槽**，字符串实参按序放入
 *   R0..R(ns-1) **字符串槽**（两套平行数组同槽号）；`_CALL` 的 b 操作数 = max(ni, ns)。
 * - [onFunctionEnter] 触发时 VM 尚未切换 frameBase，运行时经 [VirtualMachine.getInt] /
 *   [VirtualMachine.getStr] 读到的正是调用方帧的实参槽，随后按被调函数的
 *   argIntCount / argStrCount 绑定 ARG:0.. / ARGS:0..。
 * - 分桶按位置 = 原版按形参位置绑定：ConvertArg 强制第 i 个实参类型与第 i 个形参一致
 *   （str→int 直接报错，int→str 按 CompatiFuncArgAutoConvert 包 TOSTR），故两口径等价。
 *   spec: CalledFunction.cs:143-200。
 * - 缺省实参在**调用点**替换为默认值表达式后传满全部形参（spec: CalledFunction.cs:165-173，
 *   Def[i] 替换）；`ARG`/`ARGS`/私有形参的省略位默认由 [bindOmittedArgDefault]
 *   在绑定点补写（spec: ErbLoader.cs:714-722）。实参类型失配与省略位的报错/写值同属
 *   原版 ConvertArg 的分派，逐条见 [bindCallArgs] 的 KDoc。
 *   实参**多于**形参**不报错**：蛇版 4.981 的 `ConvertArg` 已移除 1.824 的
 *   TooManyFuncArgs 硬判，多余实参按位置被静默丢弃（`Process.CalledFunction.cs:212-357`
 *   只循环 `func.Arg.Length` 次；fork 更新记录 CHANGELOG.md「ConvertArg() 多余参数静默丢弃」）。
 *   本侧同样只按被调形参位绑定，多余位不读不写。
 * - 根级调用（无调用方帧）时实参由 API 参数直接给出：`List<Value?>` 通道（[invokeUserMethod]
 *   / [callF] / [tryCallF]）位置完整 ⇒ [bindPositionalValues] 按形参位绑定；旧
 *   `callFunction(key, intArgs, strArgs)` 通道的 int/str 两数组本身已丢位置 ⇒
 *   [bindRootByName] 按形参类型序从桶里取（等价于调用方已按类型排过序）。
 *
 * ## 根级执行机制（任意入口）
 *
 * begin()/事件派发/根级 CALLF 需要从**任意函数**启动。核心 VM 直接支持
 * [VirtualMachine.run]`(entryFunctionIndex)`：目标函数就是第 0 帧，顶层 `_RET`/`_HALT`
 * 结束本次 run（见该重载 KDoc 的等价性说明）。
 *
 * 因此本类**只持有一份** [Program]：不复制 code/lines、不克隆常量池/语句池、不追加合成
 * 根指令。所有执行（含 [execute]）都走同一个 [vm]，全局槽天然同源；内存里不存在
 * 第二份指令流（ADR-002 的 400MB 预算下，全语料 4.6M 指令的拷贝约 74MB + 18.5MB lines）。
 *
 * ## 表达式位置的函数调用（A16 接线，[evalContext]）
 *
 * [EvalContext.callFunction]/[EvalContext.callFunctionRef] 有四条通道（前两条不需要建帧）：
 * 1. **编译期降级的用户 `#FUNCTION`/`#FUNCTIONS` 方法调用**：读回 `#EXPR_RET#<k>` /
 *    `#EXPR_RETS#<k>` 哨兵对应的调用方帧槽
 *    （降级形态与哨兵约定见 `ErbProgramCompiler.kt` 的 [ExprCallTable] / [EXPR_TEMP_PREFIX] KDoc，
 *    喂表方 = erbcc 桥 `com.erbcc.bridge.buildExprCallTable`）；
 * 2. **编译期未降级的用户方法**（惰性求值位：`&&`/`||` 右侧、三目分支、`\@?#\@` 条件位，
 *    以及返回类型未知的方法）→ [invokeUserMethod] 的**运行期重入**通道，与原版同形：
 *    原版就是"解析期绑成 `UserDefinedMethodTerm`、求值期在表达式内部进被调帧"
 *    （spec: Process.cs:514-540），这类调用点在编译期提为前导 `_CALL` 会把
 *    "可能根本不执行"的副作用变成必然执行（伪造副作用），故不降级、走重入；
 * 3. **内建函数** → 直接查 `core/fn` 的 271 注册表执行（[BuiltinEvalContext]）；
 * 4. 用户 `#FUNCTION` **遮蔽**同名内建，故 2 的判定必须先于 3
 *    （spec: IdentifierDictionary.cs:548-586）。
 *
 * 语句位置的 CALLF/CALLFORMF 用 [callF]（根级）；CALLFORM/TRYCALLFORM 动态名调用编译为
 * `_CALL_BY_NAME`，经 [resolveFunctionIndex] 在 VM 帧模型内完成（不重入 run()）。
 */
class ProcessRuntime(
    program: Program,
    val store: VariableStore,
    functionTable: FunctionTable,
    config: VmConfig = VmConfig(),
    /** 原始 print 透传（可选；文字流同时进 [consoleBridge] 与 [output]）。 */
    private val printSink: ((String) -> Unit)? = null,
    /** 文字流宿主出口（契约 C6：与 [execContext] 的 console 同一个桥接 sink；null = 只镜像进 [output]）。 */
    private val consoleSink: ConsoleSink? = null,
    /** 语句层配置注入点（sem 契约：[ExecContext.config]）。 */
    semConfig: SemConfig = SemConfig(),
    /** 存档/系统语句宿主钩子注入点（sem 契约：[ExecContext.systemOps]，构造后经 [execContext] 亦可换）。 */
    systemOps: SystemOps? = null,
    /**
     * 内建函数宿主注入点（`core/fn` 契约：[BuiltinHost] 的 clockMillis / moneyLabel /
     * moneyLabelFirst / saveDataNos / lineIsEmpty / 音频四项）。null = 由 [semConfig] 派生
     * （见 [SemConfigHost]，配置项不另立第二套真相）；lineIsEmpty 需 M3 渲染层的
     * 控制台行状态查询面，本遍恒 false；音频四项（soundChannels / isPlayingSound /
     * isPlayingBgm / audio）绑 [VariableStore.aux] 的声道表——同源单表，见 [SemConfigHost]。
     */
    builtinHost: BuiltinHost? = null,
    /**
     * 函数键（大写）→ 源文件显示名（FN-05），UNICODE 告警的 WarnPrefix 用。
     *
     * 缺省 null = 从 [FunctionTable.sourceFileOfIndex]（帧下标直取 `FuncMeta.position` 的
     * `文件:行号`；B6 FN-05 起不再走按键的 `sourceFileOf`，键形与事件成员帧名不同源）
     * 反推，不额外持有侧车的 `fileByKey` 表；显式注入优先，供装置钉文件表（注入表仍按 key 调用）。
     * 内存编译/测试无 position ⇒ 当前行恒 null，走原版无前缀回落（:5713-5716）。
     */
    private val sourceFileOf: ((String) -> String?)? = null,
    /**
     * RNG 种子（[store] 未注入 randProvider 时接 SFMT19937 用）。null = 时钟——
     * 原版进程级 `new MTRandom()` = Environment.TickCount（MTRandom.cs:25-27），
     * 移植口径 = 当前毫秒低 32 位有符号。宿主自行注入 `store.randProvider` 时本参数无效。
     */
    randSeed: Long? = null,
    /**
     * BEGIN 状态机宿主面（BOOT-2）：默认 [BeginHost.NONE] = 所有能力缺失，
     * 状态机在第一个需要输入/读档的步骤返回 BLOCKED，不伪造结果。
     */
    private val beginHost: BeginHost = BeginHost.NONE,
    /**
     * 语句层音频 sink 注入点（sem 契约：直接成为 [ExecContext.sound]）。缺省
     * [NoopSoundSink] = 宿主没有音频后端：PLAYSOUND / STOPSOUND / PLAYBGM / STOPBGM /
     * SETSOUNDVOLUME / SETBGMVOLUME 六条全为空实现，基准 SOUND-MISSING 读数
     * （fixtures/golden/baseline/pc-golden-root.txt:519-522）依赖该缺省。
     * 接生产后端时传 [com.kotera.port.core.audio.TableSoundSink] 的 aux 构造
     * （`TableSoundSink(store.aux, resolver)`）：它与 [SemConfigHost] 的四项查询共用
     * store.aux 的同一张声道表，语句层播的东西函数层（SOUNDCONTROL 等）立刻读得到。
     */
    soundSink: SoundSink = NoopSoundSink,
    /**
     * functionDispatch 表直通注入（M2 dispatch ISA，ABI-3 候选）：链接产物
     * （[com.kotera.port.core.patch.LinkedProgram.catalog] 的 dispatch 数组）在会话
     * 装配点喂入，透传给 [VirtualMachine]。缺省 null = 无 Mod 产物快路径（行为与
     * 不带 Mod 的既有装配逐位一致）。装配点接线（LinkedProgram → 本参数 → VM）在
     * M2-2 容器读取落地后由 mod 链完成；宿主名字通道（resolveFunctionIndex）已统一消费
     * catalog.bindings 的逻辑胜者，再映射到
     * catalog.dispatch 的最终执行入口；无 catalog 时才消费本参数直通表。
     */
    functionDispatch: IntArray? = null,
    /**
     * 语句层输入 sink 注入点（sem 契约：直接成为 [ExecContext.input]）。缺省
     * [NoopInputSink] = 等待立即返回请求默认值（`InputSink.kt:55-58`），既有装置
     * （`GameBootSmoke` / E2E 装置）的输入读数因此不受影响。
     *
     * 生产装配传 [QueueInputSink]（与 `ConsoleBeginHost` 共用同一条队列）：
     * `ExecContext.input` 是单例注入点，构造后换 sink 需要重跑 `execContext` 的装配，
     * 故只在这里给。
     */
    private val inputSink: InputSink = NoopInputSink,
    /**
     * 语句层图形 sink 注入点（sem 契约：直接成为 [ExecContext.graphics]）。缺省
     * [NoopGraphicsSink] = `PRINT_IMG` / `PRINT_RECT` / `PRINT_SPACE` / `SETBGIMAGE` /
     * `REMOVEBGIMAGE` / `CLEARBGIMAGE` 六条静默空操作（M10-GFX 之前真机的「屏上没有画面」
     * 就是这里没接线）。
     *
     * 生产装配走 `:platform` 的 `AndroidGraphicsSink`；它建不出来时（会话已构造、屏幕才布局
     * 完）可以直接改 `execContext.graphics`（同一注入点，语句层现读），两条路等价。
     */
    graphicsSink: GraphicsSink = NoopGraphicsSink,
    /**
     * output 镜像的封顶字符数（超限即停写，一次性封顶，不做环形）。为什么要有上限：
     * [output] 镜像在生产路径**零读者**（只有测试读它），而文字游戏一局长跑会产出
     * 海量 print 文本——无界累积的 StringBuilder 在 512MiB 堆上必然 OOM，且翻倍扩容
     * 的拷贝峰值更狠。控制台本体（LineBufferConsoleSink）自带 900 行滚动，权威输出
     * 永远在控制台侧；镜像只为测试对账存在，测试文本远小于 256K 默认值，封顶不影响
     * 任何既有断言，也不改变任何脚本可见行为（镜像只是内部副本）。
     */
    maxMirrorChars: Long = 262_144L,
    /**
     * **引擎级函数屏蔽表**（[EngineFunctionPolicy]）：命中名单的函数按「空体 `RETURN 0`」
     * 处理，语料里怎么调都拦得住（静态 `CALL` / 动态 `CALLFORM` / `CALLF` / 尾跳 / 根级 API
     * 全部走同一张表，见 [isStubbedFunction] 与 [runEntry]）。
     *
     * 缺省 [EngineFunctionPolicy.DEFAULT_DISABLED]（含 `BADAPPLE`）= 引擎出厂口径：
     * 任何人的语料都不必手工注释那一行 `CALL BADAPPLE`。传 `emptySet()` = 全部放行
     * （设置页把开关关掉时宿主这样传）。
     *
     * 名字匹配大小写不敏感（口径同 `FuncMeta.key` / `Config.StrComper`，spec: `Config.cs:33`）。
     */
    disabledFunctions: Set<String> = EngineFunctionPolicy.DEFAULT_DISABLED,
    /**
     * 死循环告警（ENGFIX-4）的宿主通道，契约见 [VmHost.askInfiniteLoop]。
     *
     * null（缺省）= [InfiniteLoopAnswer.NoUi]：装置 / headless 与改造前逐条一致，
     * 永不因为「跑太久」被打死；真机由 GameHost 接一个 AlertDialog + CountDownLatch
     * 的阻塞式实现（在 VM 线程上等 UI 线程作答）。**实现方不得抛出**：
     * 异常会沿 VM 语句路径收口成脚本终局，所以本类把回调整段包在 runCatching 里，
     * 失败一律回落 [InfiniteLoopAnswer.NoUi]（同 onPressureCheckpoint 的纪律）。
     */
    private val infiniteLoopPrompt: ((InfiniteLoopAlert) -> InfiniteLoopAnswer)? = null,
    /**
     * `loopguard.device_budget_continue` 轨迹行的落点（宿主运行轨迹通道）。
     *
     * 生产 = app `GameHost` 的 `LoadTrace.mark`，经 `GameSession` 的 `stageMark` 原样传进来
     * （同一根 lambda，不新开写盘面）。只写**取证行**、不参与任何判定：null = 宿主不要这条
     * 踪迹（装置 / 测试），回调抛错一律吞掉（写轨迹失败不该反过来把这一局打死）。
     *
     * 为什么要留这一行：装置预算被「继续」抬过一次，是把 10 亿步口径的现场往后推的唯一原因；
     * 没有它，事后看失败报告只会看到一条「执行步数超过上限」而答不出「玩家是不是点过继续」。
     */
    private val loopGuardTrace: ((String) -> Unit)? = null,
    /**
     * `loopalert.escalate` / 告警现场里「累计后台毫秒」的读数源（见
     * [VmHost.loopGuardBackgroundMs]）。
     *
     * 生产 = app `GameHost` 的后台记账（`onPause`→`onResume` 累计，与注入给
     * `VmConfig.monotonicMs` 的那把尺**同源**）；null（缺省）= 装置 / 测试 / 不记账的宿主，
     * 读数恒 0 —— 取证位缺省即可，不参与任何判定。
     */
    private val backgroundMsProvider: (() -> Long)? = null,
    /**
     * 目标引擎的函数面门控（ENGC-3）。null（缺省）= 不过滤 = eraTW 零干扰 / 装置旧路径；
     * 显式目标档由 [GameSession] 传入，落点只有 [BuiltinEvalContext.surface] 一处：
     * 派发、解析期返回类型、`ENUMFUNC*` 候选表三条读同一份可见性。
     */
    private val engineSurface: EngineSurface? = null,
    /**
     * 字符串关系比较方言（ENGC-4）。缺省 [StringCompareDialect.FIXED] = 4.981 实跑口径；
     * 显式目标档由 [GameSession] 从 [RuntimeCompatibilityProfile.stringCompare] 传入，
     * 落点只有 [EvalContext.stringCompareDialect] 一处（`strCompare` 的 `>=`/`<=` 读它）。
     */
    private val stringCompareDialect: StringCompareDialect = StringCompareDialect.FIXED,
    /**
     * 事件一对多四桶表（M2-6）：Mod 链在场时的**运行期事件派发唯一真源**。
     *
     * 由 [GameSession] 从 [com.kotera.port.core.mod.ModChainRuntimePlan.eventRegistry]
     * 单路注入，与 program / FunctionTable / dispatch 同源（LSC 一次派生、运行期只读）。
     * null（缺省）= 关态 / 无 Mod / 未接线前：[executeEvent] 走原有
     * [FunctionTable.eventCallOrder] 路径，行为逐位不变。
     *
     * **在场即接管，不静默回落**：表在场但事件名为空时按「事件不存在」处理（含非事件名
     * 负控），绝不退回旧表造出第二套派发源。
     */
    eventRegistry: EventRegistry? = null,
    /**
     * 装载期形参默认值表（函数键大写 → 逐位默认值，[CallDefaults]）：**被调侧**的
     * `Def[i]`，由 [GameSession] 从侧车 `BootMetadata.paramDefaults` 单路注入。
     *
     * 为什么运行期还要吃这张表：原版 `Def[i]` 存在 `CalledFunction`（被调定义）上
     * （`reference/emuera-skia-4.981/Emuera/Runtime/Script/Loader/ErbLoader.cs:728`
     * `def = term.Restructure(exm) as SingleTerm`；进帧补位 `Process/CalledFunction.cs:167`），
     * 与调用点是**静态名还是 `CALLFORM` 动态名无关**。编译期 `padOmittedArgs` 只能补
     * 「编译期能定名」的调用点（`ErbProgramCompiler.kt:2049-2050` 的既有 TODO），
     * `CALLFORM`/`TRYCALLFORM`/`TRYCCALLFORM` 的被调名是运行期表达式 ⇒ 只能由绑定点
     * 按本表顶替，否则省略位静默落成隐式 0/""（与 PC 实测的 `dynDefaultInt=7` 不符）。
     *
     * 缺省空表 = 只走既有隐式默认（装置/测试/未接线宿主零改动）。
     *
     * 只对 `ARG`/`ARGS`/私有形参生效（[bindOmittedArgDefault] 的三条目标分支）；表里
     * 折不出值的位（[CallDefaultsCollector.unsupported]）保持 null，仍落隐式 0/""。
     */
    private val callDefaults: CallDefaults = emptyMap(),
    /** 链接期符号真源；null 仅用于未接线的既有装置，名字通道保持 FunctionTable 回退。 */
    symbolCatalog: SymbolCatalog? = null,
) : VmHost {

    /** 引擎级屏蔽表名单（热换装重建屏蔽位图时复用，不再从构造参数读）。 */
    private val disabledFunctionsSet: Set<String> = disabledFunctions

    /**
     * 一次热换装后**原子发布**的引擎视图快照。
     *
     * 五视图（program / FunctionTable / dispatch / catalog / eventRegistry）与从 program
     * 派生的屏蔽位图放在同一个不可变对象里：换装只有一次引用赋值，不会出现「换了
     * program 忘了重建 [StubTable]」或「五个视图只换了四个」的半发布。[generation]
     * 每次成功发布单调 +1，作为派生缓存按代失效的发布身份。
     */
    private class EngineView(
        val generation: Int,
        val views: LinkedViews,
        val stubTable: StubTable,
    ) {
        val program: Program get() = views.program
        val functionTable: FunctionTable get() = views.functionTable
        val dispatch: IntArray? get() = views.dispatch
        val catalog: SymbolCatalog? get() = views.catalog
        val eventRegistry: EventRegistry? get() = views.eventRegistry
    }

    private var view: EngineView = EngineView(
        generation = 0,
        views = LinkedViews(program, functionTable, functionDispatch, symbolCatalog, eventRegistry),
        stubTable = StubTable.of(program, disabledFunctionsSet),
    )

    /**
     * 当前程序。口上包热换装（[installHotViews]）后换成 base+链接模块的产物；
     * 只在会话页边界替换，base 段指令与函数下标逐位不变。
     */
    val program: Program get() = view.program

    /** 当前物理下标 → 执行入口分派表；与 [program] 同源替换。 */
    val functionDispatch: IntArray? get() = view.dispatch

    /** 当前事件四桶表；热追加后换成扩展后的同源视图。 */
    val eventRegistry: EventRegistry? get() = view.eventRegistry

    /** 当前链接期符号真源；热追加后换成扩展后的同源视图。 */
    val symbolCatalog: SymbolCatalog? get() = view.catalog

    /**
     * 当前函数表（与 [view] 同源）。
     *
     * 必须是**真实字段**而非计算属性：崩溃采集走反射 `ProcessRuntime.table` 字段读表，
     * 计算属性没有 backing field，会让报告静默降级成「读不到调用栈」
     * （ErrorReportVmStackTest 钉住字段名/类型）。[installHotViews] 换视图时同步换字段。
     */
    @Volatile
    private var table: FunctionTable = view.functionTable

    /** 当前视图代次（每次成功热换装 +1；同代派生缓存才可复用）。 */
    internal val engineGeneration: Int get() = view.generation

    private fun nonEventMeta(name: String): FuncMeta? {
        val catalog = symbolCatalog ?: return table.nonEvent(name)
        val winner = catalog.winnerIndexOf(name)
        return if (winner >= 0) table.byFunctionIndex(winner) else null
    }

    private fun executionEntry(meta: FuncMeta): Int =
        symbolCatalog?.dispatch?.getOrNull(meta.index) ?: functionDispatch?.getOrNull(meta.index) ?: meta.index

    private fun isEventName(name: String): Boolean = symbolCatalog?.eventMembersOf(name)?.isNotEmpty() == true ||
        (symbolCatalog == null && table.eventCallOrder(name) != null)

    /**
     * 屏蔽表的下标位图（[Program.functions] 下标 → 是否屏蔽）+ 实际命中的函数名。
     *
     * 为什么要位图而不是每次按名查：VM 每执行一条 `_CALL` 都要问一次
     * （[isStubbedFunction]），按名查会变成每条调用一次 `String.uppercase` + 哈希 ——
     * 位图是一次 `BooleanArray` 读 + 一次比较，且只在构造期算一次
     * （110,072 个函数 × 1~2 个名字的 `equals(ignoreCase)`，毫秒级）。
     */
    private val stubTable: StubTable get() = view.stubTable

    /** 实际被屏蔽的函数名（大小写按 `Program.functions` 里的原名；空 = 一个都没命中）。 */
    val stubbedFunctionNames: List<String> get() = stubTable.names

    /** 当前函数元数据快照（口上包热追加链接器的 baseMetas 供给面）。 */
    internal fun currentFunctionMetas(): List<FuncMeta> = table.all()

    /**
     * 一次热换装要换上的五视图（链接产物，或摘到空时的 base 回退产物）。
     *
     * 不直接复用 [ModChainRuntimePlan]：摘到空没有链接计划（plan 为 null），但仍要换回
     * base 视图——这个轻量载体让两种来源走同一条换装路径，避免两套近乎重复的换装实现。
     */
    class LinkedViews(
        val program: Program,
        val functionTable: FunctionTable,
        val dispatch: IntArray?,
        val catalog: SymbolCatalog?,
        val eventRegistry: EventRegistry?,
    ) {
        companion object {
            /** 从链接计划取五视图。 */
            fun of(plan: ModChainRuntimePlan): LinkedViews = LinkedViews(
                program = plan.program,
                functionTable = plan.functionTable,
                dispatch = plan.functionDispatch,
                catalog = plan.catalog,
                eventRegistry = plan.eventRegistry,
            )
        }
    }

    /**
     * 口上包热换装（追加 / 链重建）的视图原子替换。
     *
     * 五视图与派生屏蔽位图打包成一个不可变快照（EngineView），校验全部通过后只做一次
     * 引用发布；快照代次随成功换装单调 +1。任一步先决条件不满足都抛
     * [IllegalArgumentException]，旧快照与 VM 都保持原样（fail-closed）。
     *
     * 模式见 [HotViewChange]：
     * - [HotViewChange.Append]：只许扩尾段；替换前为新函数注册局部长度（含事件组聚合）；
     * - [HotViewChange.Rebuild]：允许回缩；替换前强制执行帧守卫——任何活跃帧下标 ≥
     *   [HotViewChange.Rebuild.preservedFunctions]（仍然有效的函数数）即拒绝，一个视图
     *   都不换。
     *
     * 两种模式共同约束：只在 VM 线程的会话页边界、无嵌套执行时调用（[activeVm] 必须是
     * 主 VM）；[LinkedViews.program] 是「同一 base + 链接模块」的产物，base 段指令与
     * 下标逐位不变；全局槽数不变（新增系统变量的包走冷启动，链接前置闸已拒）。
     *
     * 尾段旧函数的局部长度不回滚（`VariableStore.defineLocalLengths` 只抬不降）：条目按
     * 函数名挂在 store 上，不再被调用即无副作用；同包重装取 max 仍安全。
     */
    fun installHotViews(views: LinkedViews, change: HotViewChange) {
        require(activeVm === vm) {
            "口上包热换装只能在主 VM 页边界、无嵌套执行时进行"
        }
        require(views.program.globalSlots == program.globalSlots) {
            "热换装程序全局槽（${views.program.globalSlots}）与当前会话（${program.globalSlots}）不同长"
        }
        val oldCount = program.functions.size
        val newCount = views.program.functions.size
        when (change) {
            HotViewChange.Append -> require(newCount >= oldCount) {
                "热追加程序函数表（$newCount）短于当前会话（$oldCount）"
            }
            is HotViewChange.Rebuild -> {
                require(newCount >= change.preservedFunctions) {
                    "热重建程序函数表（$newCount）短于仍有效的 base 段（${change.preservedFunctions}）"
                }
                require(!hasActiveFramesAtOrAbove(change.preservedFunctions)) {
                    "热重建的尾段仍有活跃帧：等下一个页边界再摘"
                }
            }
        }
        val newMetas = views.functionTable.all()
        require(newMetas.size == newCount) {
            "热换装元数据（${newMetas.size}）与新程序函数表（$newCount）不同长"
        }
        for ((offset, m) in newMetas.withIndex()) {
            require(m.index == offset) {
                "热换装元数据下标不稠密：位置 $offset 上是 ${m.index}"
            }
        }
        if (views.dispatch != null) {
            require(views.dispatch.size == newCount) {
                "热换装 dispatch（${views.dispatch.size}）必须等于新函数表长度（$newCount）"
            }
        }
        if (change is HotViewChange.Append) {
            registerHotLocalLengths(views.program, views.functionTable, oldCount)
        }
        // 先建好完整快照再动 VM：StubTable 派生失败时旧视图与 VM 都保持原样。
        val newView = EngineView(
            generation = view.generation + 1,
            views = views,
            stubTable = StubTable.of(views.program, disabledFunctionsSet),
        )
        vm.installLinkedProgram(
            newProgram = newView.program,
            newDispatch = newView.dispatch,
            allowShrink = change is HotViewChange.Rebuild,
        )
        view = newView
        table = newView.functionTable
    }

    /**
     * 热换装模式：
     * - [Append] = 热启用（只扩尾段）；
     * - [Rebuild] = 热摘除/链重建（允许回缩，按 [Rebuild.preservedFunctions] 做帧守卫）。
     */
    sealed interface HotViewChange {
        data object Append : HotViewChange
        data class Rebuild(val preservedFunctions: Int) : HotViewChange
    }

    /**
     * 活跃帧安全判据（热摘除用）：有任一帧的函数下标 ≥ [functionIndex] 即 true；
     * 嵌套 VM 占着执行权（[activeVm] 不是主 VM）同样按 true（不安全）处理。
     */
    fun hasActiveFramesAtOrAbove(functionIndex: Int): Boolean {
        if (activeVm !== vm) return true
        return vm.hasActiveFrameAtOrAbove(functionIndex)
    }

    /**
     * 只为热追加的尾段函数注册局部长度（与构造期 init 同口径），并对被触及的事件名
     * 重算组内 max + 档位下限后回写全体成员。旧函数已注册的值不重复计算；事件组回写
     * 复用 [VariableStore.defineLocalLengths] 的 arg/args 取 max 语义。
     */
    private fun registerHotLocalLengths(
        newProgram: Program,
        newTable: FunctionTable,
        oldCount: Int,
    ) {
        val all = newTable.all()
        if (oldCount >= all.size) return
        val newMetas = all.subList(oldCount, all.size)
        val lengths = computeHotLocalLengths(newProgram, newMetas)
        val touched = applyHotEventGroupLengths(newTable, newMetas, lengths, oldCount)
        applyHotFunctionLengths(newMetas, lengths, touched)
    }

    /** 尾段函数的局部长度计算；全零（无局部/无声明形参）返回 null 表示不必注册。 */
    private fun computeHotLocalLengths(
        newProgram: Program,
        newMetas: List<FuncMeta>,
    ): Array<VariableStore.LocalLengths?> {
        val peekNames = newProgram.hasAnyParamNames()
        val lengths = arrayOfNulls<VariableStore.LocalLengths>(newMetas.size)
        for ((offset, m) in newMetas.withIndex()) {
            lengths[offset] = hotLengthOf(newProgram, m, peekNames)
        }
        return lengths
    }

    private fun hotLengthOf(
        newProgram: Program,
        meta: FuncMeta,
        peekNames: Boolean,
    ): VariableStore.LocalLengths? {
        val refs = if (peekNames) newProgram.paramNamesPeek(meta.index) else emptyList()
        val arg = VariableStore.LocalLengths.declaredLength(refs, ARG_VAR, meta.argIntCount)
        val args = VariableStore.LocalLengths.declaredLength(refs, ARGS_VAR, meta.argStrCount)
        val floatArg = if (peekNames) {
            VariableStore.LocalLengths.declaredLength(refs, ARGF_VAR, 0)
        } else {
            0
        }
        val integerFacesZero = meta.localSize == 0 && meta.localsSize == 0 &&
            meta.floatLocalSize == 0
        val argFacesZero = arg == 0 && args == 0 && floatArg == 0
        if (integerFacesZero && argFacesZero) return null
        return VariableStore.LocalLengths(
            local = meta.localSize,
            locals = meta.localsSize,
            arg = arg,
            args = args,
            floatLocal = meta.floatLocalSize,
            floatArg = floatArg,
        )
    }

    /**
     * 被新包触及的事件名：重算组内 max + 档位下限后回写全体成员（旧成员只抬不降；
     * `defineLocalLengths` 对 arg/args 取 max）。
     */
    private fun applyHotEventGroupLengths(
        newTable: FunctionTable,
        newMetas: List<FuncMeta>,
        lengths: Array<VariableStore.LocalLengths?>,
        oldCount: Int,
    ): Set<String> {
        val touched = newMetas.asSequence()
            .filter { it.isEvent }
            .map { it.key }
            .toCollection(LinkedHashSet())
        for (key in touched) {
            val members = newTable.eventCallOrder(key) ?: continue
            val sizes = hotEventGroupSizes(members)
            for (m in members) {
                val offset = m.index - oldCount
                val own = lengths.getOrNull(offset)
                store.defineLocalLengths(
                    m.key,
                    VariableStore.LocalLengths(
                        local = sizes.local,
                        locals = sizes.locals,
                        arg = own?.arg ?: 0,
                        args = own?.args ?: 0,
                        floatLocal = sizes.floatLocal,
                        floatArg = own?.floatArg ?: 0,
                    ),
                )
            }
        }
        return touched
    }

    private fun hotEventGroupSizes(members: List<FuncMeta>): HotGroupSizes {
        var local = 0
        var locals = 0
        var floatLocal = 0
        for (m in members) {
            if (m.localSize > local) local = m.localSize
            if (m.localsSize > locals) locals = m.localsSize
            if (m.floatLocalSize > floatLocal) floatLocal = m.floatLocalSize
        }
        return HotGroupSizes(
            local = maxOf(local, store.localDefaultSize("LOCAL")),
            locals = maxOf(locals, store.localDefaultSize("LOCALS")),
            floatLocal = maxOf(floatLocal, store.localDefaultSize("LOCALF")),
        )
    }

    /** 非事件新函数直接注册；事件成员已在组回写里处理。 */
    private fun applyHotFunctionLengths(
        newMetas: List<FuncMeta>,
        lengths: Array<VariableStore.LocalLengths?>,
        touched: Set<String>,
    ) {
        for ((offset, m) in newMetas.withIndex()) {
            if (m.isEvent && m.key in touched) continue
            lengths[offset]?.let { store.defineLocalLengths(m.key, it) }
        }
    }

    /** 事件组归一后的局部长度三元组。 */
    private data class HotGroupSizes(val local: Int, val locals: Int, val floatLocal: Int)

    /**
     * 文字流累计镜像（测试便捷）。**契约 C6：单一出口是 [consoleBridge]**——
     * VM `_PRINT_*`（[print]）与 sem 语句（[ExecContext.console]）都写经它，
     * 本缓冲只是桥接 sink 的同源镜像，不是第二套输出语义。
     *
     * 镜像只为测试对账存在（生产路径零读者），超过 [maxMirrorChars] 即停写；
     * 控制台的滚动缓冲才是权威输出来源，封顶不改变任何控制台输出。
     */
    val output = StringBuilder()

    /**
     * 语句级观测口注入点（CONTRACT-DBG1 路1，形状见 [StatementProbe]）：非 null 时
     * [executeStatement] 在每条真实 ERB 语句执行完毕后同步回调一次。
     * **null = 生产缺省 = 零行为**——[executeStatement] 的守卫结构保证探针缺席时不取时钟、
     * 不进 try/catch、零分配、零虚调用。@Volatile：宿主线程赋值、VM 线程消费
     * （ADR-003 单线程执行），只需这一处跨线程可见性。
     */
    @Volatile var statementProbe: StatementProbe? = null

    /**
     * 函数级观测口注入点（DBG4 P3，形状见 [FunctionProbe]）：非 null 时
     * [onFunctionEnter] / [onFunctionExit] 在每次帧进出时同步回调一次。
     * **null = 生产缺省 = 零行为**——两个 override 的守卫结构保证探针缺席时零分配、
     * 零虚调用（与 [statementProbe] 同款判据）；@Volatile 单写多读（ADR-003）。
     */
    @Volatile var functionProbe: FunctionProbe? = null

    /**
     * TEMP(perf-probe) E0：嵌套 VM 通道墙钟探针（形状见 [NestedChannelProbe]）。
     * **null = 生产缺省 = 零行为**：所有接线点都是「先判空、再取 nanoTime」。
     */
    @Volatile var nestedChannelProbe: NestedChannelProbe? = null

    /** [nestedChannelProbe] 的逐段计时暂存（单线程 ADR-003；只在 probe != null 时写）。 */
    private var probeArgNs: Long = 0L
    private var probeRefNs: Long = 0L
    private var probeToValueNs: Long = 0L
    private var probeScratchNs: Long = 0L

    /**
     * E1c：REF 形参判定是否复用 [ParamPlan] 缓存（缺省开）。
     * `-Dkotera.perf.noParamPlanRef=true` 为关态（回到每次 `refUserParamAt` 现算）。
     *
     * 实测（2026-11-09，save03 + `.tmp/erbc-e0`，`GMF_METHOD_UPDATE` ×10/批，10 对奇偶翻转）：
     * off 1.589 ms → on 1.305 ms，逐对比值 **median 1.205×**（9/10 对 ≥1.04）；
     * 等价对拍 **3360 次 / 0 不一致**；全量产物 `program.erbc` sha256
     * `5AD90E99C9F20B9F281A2F16C253CBAF4965CFC903D4769EB0BDEC3C1590E9C0` 逐字节不变。
     * 收益来自 Java 宿主侧（`store.userVar` 查表），不是动态指令数。
     */
    @Volatile var useParamPlanRef: Boolean = !java.lang.Boolean.getBoolean("kotera.perf.noParamPlanRef")

    /**
     * E1c 等价性对拍开关：true 时每个实参同时算「缓存值」与「现算值」，
     * 不一致累计到 [refDetectionMismatches]。缺省 false = 生产零额外成本。
     */
    @Volatile var checkParamPlanRef: Boolean = java.lang.Boolean.getBoolean("kotera.perf.checkParamPlanRef")

    /** E1c 对拍计数（只在 [checkParamPlanRef] 为 true 时增长）。 */
    internal var refDetectionChecks: Long = 0L
        private set
    internal var refDetectionMismatches: Long = 0L
        private set

    internal fun resetRefDetectionCounters() {
        refDetectionChecks = 0L
        refDetectionMismatches = 0L
    }

    /** 最近一次外层 `invokeUserMethod` 的 nested VM 执行步数（步数等价断言用）。 */
    internal var lastNestedSteps: Long = 0L
        private set

    internal fun lastNestedStepsForTest(): Long = lastNestedSteps

    /** 外层一次 `invokeUserMethod` 的**总**步数（rootSteps + 所有嵌套 rootSteps 之和）。 */
    internal var lastTotalNestedSteps: Long = 0L
        private set

    internal fun lastTotalNestedStepsForTest(): Long = lastTotalNestedSteps

    /**
     * 嵌套调用 hook 的**实参解码次数**（测试旁路证明用）：只有「无接线 / 该键无槽」两道
     * 快判都通过、且实参投影成功时才自增 —— 无 hook 的嵌套调用必须恒为 0，
     * 即**没有构造过实参数组**。
     */
    internal var nestedHookArgDecodes: Int = 0

    /** 测试用逐函数步数归因：name -> [calls, rootSteps]。 */
    @Volatile var stepAttributionEnabled: Boolean = false
    internal val stepAttribution = LinkedHashMap<String, LongArray>()
    internal fun resetStepAttribution() { stepAttribution.clear() }
    internal fun stepAttributionSnapshot(): Map<String, LongArray> =
        stepAttribution.mapValues { it.value.copyOf() }
    private var probeEnterNs: Long = 0L
    private var probeExitNs: Long = 0L
    private var probeInNestedRun: Boolean = false

    // ------------------------------------------------------------------
    // VM（唯一一份 Program，任意入口执行）
    // ------------------------------------------------------------------

    /**
     * 主 VM：直接持有 [program] 本体（不复制 code/lines/池）。根级调用经
     * [VirtualMachine.run]`(entryFunctionIndex)` 从目标函数起跑。
     */
    private val vm: VirtualMachine

    /** VM 运行配置（构造参数留存：嵌套 VM 派生需同款步数/深度闸）。 */
    private val vmConfig: VmConfig = config

    /**
     * 当前指令流的 VM：主 VM，或 [invokeUserMethod] 重入期间借出的嵌套 VM。
     * 帧槽读取点（[bindArgs] 的实参槽、[evalContext] 哨兵 `#EXPR_RET#k` 读槽）必须跟随
     * 执行流切换——重入执行期间读主 VM 会命中其暂挂帧的槽值（垃圾）。init 块赋值。
     */
    private var activeVm: VirtualMachine

    init {
        // T2-64：扁平语句池在桥构建期一次 encode（幂等）。**受装载期开关控制**：
        // `ProgramLoader.loadMapped(flatStatements = …)` 写入 `Program.flatStatementsEnabled`，
        // Android 传 false（整池压扁 +437.5 MiB，512 MiB 堆挡位装不下，见 CONTRACT-T2-64 §10.6）；
        // 桌面/测试默认 true。关掉时 `flatStmtSource` 恒 null，VM marker 走对象树老路。
        if (program.flatStatementsEnabled) program.ensureFlatStmtSource()
        // ADR-001：RNG 必须走注入的 provider；缺省接 SFMT19937（禁止 kotlin.random 兜底，
        // 非确定性 = 验收不可复现）。spec: VariableEvaluator.cs:28（进程级 rand）+ rng.md §4。
        if (store.randProvider == null) {
            store.randProvider = Sfmt19937(randSeed ?: System.currentTimeMillis().toInt().toLong())
        }
        vm = VirtualMachine(program, this, config, functionDispatch = functionDispatch)
        activeVm = vm

        // 局部长度注册（spec: VariableLocal.cs:40-90 —— LOCAL/LOCALS 声明优先，ARG/ARGS 取 max）
        // ARG/ARGS/ARGF 的声明长是**原版口径 max(下标 + 1)**（spec: ErbLoader.cs:565-576,612-613
        // 整数侧；fork-src ErbLoader.cs:709-710,787 的 ARGF），不是形参个数 —— 见
        // [VariableStore.LocalLengths.declaredLength]。稀疏形参（`@F(ARG, ARG:3)`）必须按 4 开；
        // 按个数算会在第三方把 `VariableSize.csv` 的 ARG 缩到 1 时让省略位写回直接越界
        // （2026-11-12 真机 eratohoReverse 的 `ARG[3]`）。
        // PERF: the full corpus has 110,072 metadata rows; the old loop allocated
        // 110,072 LocalLengths objects plus 110,072 uppercase() calls and HashMap
        // puts. Two equivalent merges:
        // 1) skip rows whose four lengths are all zero: resolveLocalSize reads
        //    `len?.x ?: 0`, so "key absent" and "present with all-zero
        //    LocalLengths" produce the same 0 for LOCAL/LOCALS/ARG/ARGS, and this
        //    map has no iteration reader => final observable semantics are equal;
        // 2) count non-zero rows first and pre-size the bucket table once
        //    (reserveLocalLengths), avoiding repeated HashMap rehash/copies.
        // PERF(MEM)：形参名走 `paramNamesPeek`（段 8 只读视图）而不是
        //    `program.paramNames(...)` —— 后者对惰性表是 `functions.get(i)`，会把 M11-MEM
        //    按需解码的 110,072 个 FunctionInfo 全量物化并**永久驻留**（每装配一次 store 付一次）；
        //    容器根本没有段 8（v1/v2 产物）时整趟读数直接省掉，声明长回落到元数据里的个数
        //    （与改造前同值）。形参表每函数只取一次（旧实现两趟各取一次）。
        val functions = table.all()
        val peekNames = program.hasAnyParamNames()
        // 先算后注册：行数在聚合趟结束后统计（[reserveLocalLengths] 的容量提示），
        // 数组只活到构造结束（4 B × 函数数）；替代旧实现的两趟 110k 形参名扫描。
        val lengths = arrayOfNulls<VariableStore.LocalLengths>(functions.size)
        for ((i, m) in functions.withIndex()) {
            val refs = if (peekNames) program.paramNamesPeek(m.index) else emptyList()
            // 整数侧个数来自元数据（erbcc 分桶），浮点侧没有对应的个数字段 ⇒ 下界 0。
            val arg = VariableStore.LocalLengths.declaredLength(refs, ARG_VAR, m.argIntCount)
            val args = VariableStore.LocalLengths.declaredLength(refs, ARGS_VAR, m.argStrCount)
            val floatArg = if (peekNames) {
                VariableStore.LocalLengths.declaredLength(refs, ARGF_VAR, 0)
            } else {
                0
            }
            // 全零行判据拆层（B2 结构修消 ComplexCondition，阈值 3）：整数三面
            // （LOCAL/LOCALS/LOCALF）与实参三面（ARG/ARGS/ARGF 声明长）各 3 条件，
            // 再 2 条件组合 —— 判断序与原短路链一致；两段谓词均为纯字段/局部 val
            // 读取、无副作用，拆层后两段都完整求值属不可观察差异。
            val integerFacesZero = m.localSize == 0 && m.localsSize == 0 && m.floatLocalSize == 0
            val argFacesZero = arg == 0 && args == 0 && floatArg == 0
            if (integerFacesZero && argFacesZero) {
                continue
            }
            lengths[i] = VariableStore.LocalLengths(
                local = m.localSize,
                locals = m.localsSize,
                arg = arg,
                args = args,
                // `#LOCALFSIZE`：必须在首次 LOCALF/ARGF 访问前注册（FloatLocal 实例懒建并缓存长度）。
                floatLocal = m.floatLocalSize,
                floatArg = floatArg,
            )
        }
        // 事件组聚合（契约 CONTRACT-RT2-M32A 判据 1；C# 锚 = LabelDictionary.cs →
        // `SortLabel` 事件支：同名事件的全部成员共享 LOCAL/LOCALS/LOCALF 有效尺寸 =
        // 组内声明 max，再抬 `IdentifierDictionary.getLocalDefaultSize` 的档位下限，
        // 然后回写全部成员——事件成员声明 `#LOCALSIZE 1` 不等于它只有 1 格）。
        // 聚合在**装配期**一次算好、只改注册值；执行派发面（dispatchEventMembers）不动。
        // 档位值 = `VariableStore.localDefaultSize`（registry dims[0]，即部署 VariableSize.csv
        // 覆盖后的档）：本作 CSV 实值 LOCAL=200 / LOCALS=100（CSV/VariableSize.csv:119-120）、
        // LOCALF 未声明 ⇒ 出厂 10（fork-src ConstantData.cs:309）。
        // C# 事件支不 resize ARG（事件成员无形参），arg/args/floatArg 三字段照抄各成员
        // 原值（全 0）；同名成员共用注册键（帧 funcKey = 大写名），聚合值对组内全体生效。
        // 分组视图 = FunctionTable.eventCallOrder（与 eventMembersByKey 同源）；
        // 非事件函数不进本段（C# 只在事件支聚合），`#LOCALSIZE 1` 缩到 1 是原版语义。
        val eventGroups = LinkedHashMap<String, MutableList<Int>>()
        for ((i, m) in functions.withIndex()) {
            if (m.isEvent) eventGroups.getOrPut(m.key) { ArrayList() }.add(i)
        }
        for ((key, idxs) in eventGroups) {
            if (table.eventCallOrder(key) == null) continue // 双视图一致性守卫（同源时恒非 null）
            var localMax = 0
            var localsMax = 0
            var floatLocalMax = 0
            for (i in idxs) {
                val l = lengths[i]
                if (l != null) {
                    if (l.local > localMax) localMax = l.local
                    if (l.locals > localsMax) localsMax = l.locals
                    if (l.floatLocal > floatLocalMax) floatLocalMax = l.floatLocal
                }
            }
            if (localMax < store.localDefaultSize("LOCAL")) localMax = store.localDefaultSize("LOCAL")
            if (localsMax < store.localDefaultSize("LOCALS")) localsMax = store.localDefaultSize("LOCALS")
            if (floatLocalMax < store.localDefaultSize("LOCALF")) floatLocalMax = store.localDefaultSize("LOCALF")
            for (i in idxs) {
                val l = lengths[i]
                lengths[i] = VariableStore.LocalLengths(
                    local = localMax,
                    locals = localsMax,
                    arg = l?.arg ?: 0,
                    args = l?.args ?: 0,
                    floatLocal = floatLocalMax,
                    floatArg = l?.floatArg ?: 0,
                )
            }
        }
        store.reserveLocalLengths(lengths.count { it != null })
        for ((i, m) in functions.withIndex()) {
            lengths[i]?.let { store.defineLocalLengths(m.key, it) }
        }
    }

    /**
     * `CompatiCALLNAME`（`ConfigCode.cs:56` = 52；条目出厂默认 false `ConfigData.cs:96`；
     * 本作 `emuera.config:50` = `USE NAME IF CALLNAME IS EMPTY:YES`）的现读 ——
     * `Config.cs:366` 由 `SetConfig` 从条目表回填静态字段。
     */
    private fun compatiCallname(): Boolean = configBool(ConfigKey.CompatiCALLNAME)

    /**
     * CALLNAME 为空时以 NAME 填充（`CompatiCALLNAME` 的唯一运行期可见效果）。
     *
     * spec：`ConstantData.cs:168`（构造期把开关捕进 `useCompatiName`）→ `:1263-1272`
     * （全部 `CHARA` CSV 装载完、`SetSpFlag`/重号检查之前，逐模板
     * `if (string.IsNullOrEmpty(tmpl.Callname)) tmpl.Callname = tmpl.Name`；
     * 任务锚点 `:1268` = 内层 if 的左花括号，赋值在 `:1269`）。
     * 下游读点：`CharacterData.cs:133`（`dataString[1] = tmpl.Callname`，即 `CALLNAME`
     * 变量列，`VariableEvaluator.cs:1594-1599` 同源）、`VariableEvaluator.cs:1594-1599`
     * （`CSVCALLNAME` 直读模板）、`ConstantData.cs:747-749`（模板名反查表 `relationDic`）。
     *
     * **相位差异（登记，未复刻）**：原版改的是**模板**，本方法改的是**已入列角色的列**。
     * 因此在装载面完成之前不可达的三处仍取模板原值：
     * 1. 会话开始后 `ADDCHARA` 新建的角色（`VariableStore.addCharacter` 从模板拷贝）；
     * 2. `CSVCALLNAME`（读模板，不是角色列）；
     * 3. 模板名反查（`VariableStore.templateByName`，RELATION 关键字）。
     * 要补齐需在 `GameSession` 注册模板之前按同一判据重写模板（装载面 / 他人文件，
     * 已写进交付报告「需组长接线」）。**本语料 168 个 `CHARA` CSV 全部写了非空
     * `呼び名`**（2026-10-24 独立复核：`CSV/Chara` 下 168 个文件，`grep -L "^呼び名,."`
     * 与逐行取第二列均为 0 命中），故三处差异在本语料不可观测，基准读数不动。
     *
     * @return 实际回填的角色数（0 = 开关关闭或无空 CALLNAME）
     */
    fun applyCompatiCallname(): Int {
        if (!compatiCallname()) return 0
        var filled = 0
        for (i in 0 until store.characters.count) {
            val at = longArrayOf(i.toLong())
            if (store.readStr(CALLNAME_VAR, at).isNotEmpty()) continue
            val name = store.readStr(NAME_VAR, at)
            if (name.isEmpty()) continue
            store.writeStr(CALLNAME_VAR, at, name)
            filled++
        }
        return filled
    }

    // ------------------------------------------------------------------
    // VmHost 桥
    // ------------------------------------------------------------------

    /** 运行时自己的帧深度（含无元数据函数帧），用于识别"根调用的直接被调帧"。 */
    private var scopeDepth = 0

    /**
     * 每帧**建帧调用点 pc** 的诊断镜像（只读取证口，语义零改动）。
     *
     * 下标 = 帧深度（与 [scopeDepth] 同源：本次 enter 之后 `scopeDepth - 1`），
     * 值 = `VirtualMachine.lastCallPc`（根帧/重入入口为 -1）。写入点只有
     * [onFunctionEnter] 一处，退帧**不回卷**（同 `Vm.retPc` 的既有口径）——
     * 这样 `run()` 的 finally 把调用栈回卷之后，[erbFrameStack] 仍能按
     * [VirtualMachine.funcStackAtThrow] 的帧数读回本次异常每一帧的调用点。
     *
     * 为什么需要它：`funcStackAtThrow` 只镜像了函数下标，行号/pc 不在其中；
     * 而 `retPc` 是 VM 的 private 字段，本类不可见。建帧那一刻 `lastCallPc`
     * 正是调用点在**调用方**函数里的 pc，按深度记下来即可反推外层的挂起行。
     *
     * 容量按需翻倍且写前判界：嵌套 VM 与主 VM 共用 [scopeDepth]，极端深度下
     * 宁可丢这一帧的调用点读数，也不许让取证口抛错。
     */
    private var frameCallSitePcs = IntArray(64)

    /**
     * 记录一次建帧的调用点 pc（[activeVm] 侧读取，见 [frameCallSitePcs]）。
     *
     * 由 [onFunctionEnter] 在 `scopeDepth++` 之后调用；`idx < 0`（不该发生）与
     * 扩容失败都静默跳过 —— 取证面绝不反向影响执行。
     */
    private fun recordFrameCallSite(callSitePc: Int) {
        val idx = scopeDepth - 1
        if (idx < 0) return
        var a = frameCallSitePcs
        if (idx >= a.size) {
            a = a.copyOf(maxOf(idx + 1, a.size * 2))
            frameCallSitePcs = a
        }
        a[idx] = callSitePc
    }

    /**
     * 根级调用待绑定的实参；首个带元数据的被调帧消费一次（见 [pendingRootBind]）。
     *
     * ## 类型桶改成**按需构建**（PERF 2026-10-27 第四批）
     *
     * 旧实现 `RootBind(ints, strs, values)` 在 [rootBindOf] 里**立刻**跑两趟 `count{}`
     * 加一趟填充，无条件建出 `LongArray` + `String[]`。但两个消费点都是二选一：
     * `onFunctionEnter` 里 `root.values != null && bindPositionalValues(...)` 成立时
     * （重入方法通道的**常态**）压根不看类型桶；`bindArgs` 那条更冷。
     * JFR 分配采样实测这三样合计 **60.02 MiB**（`RootBind` 25.97 + `long[]` 21.97 +
     * `String[]` 13.00，占执行循环内分配的 15.0%），其中绝大部分桶是**白造的**。
     *
     * 于是把桶做成 [intArgs]/[strArgs] 的惰性属性：真正走到类型桶绑定时才建一次，
     * 建完缓存。语义零变化（同样的数组、同样的内容、同样的顺序）。
     *
     * ## 再进一步：整张表**只有一个实例**（同一批）
     *
     * 桶惰性化之后 `RootBind` **对象本身**升到榜首（36.73 MiB / 21.9%）。而它根本不需要
     * 每调一次造一个：[pendingRoot] 是**单字段**，任何时刻只有一个待消费的根绑定 ——
     * 两个入口（[runEntry] 与 [invokeUserMethod]）都是 `pendingRoot = bind` 直接覆盖，
     * 从来没有队列。覆盖旧值的行为在旧实现里同样是「旧对象从此无人引用」，与新实现
     * 「把同一实例重绑到新实参」逐字等价（旧对象的内容不会被任何读者看到）。
     *
     * 消费点全部在**同一调用栈内同步完成**（`onFunctionEnter` 里绑形参、`bindArgs` 里
     * 绑桶），期间不跑用户代码、不会重绑 ⇒ 重绑不会踩到正在读的桶。
     */
    private class RootBind {
        private var args: List<Value?> = emptyList()
        private var built = false
        private var ints: LongArray = EMPTY_LONGS
        private var strs: Array<out String?> = EMPTY_STRS

        /**
         * 逐位实参（重入方法通道：[invokeUserMethod] 的 `args`）。非 null 且被调
         * [Program.paramNames] 可用时，[onFunctionEnter] 按**头部形参名**逐位写回
         * （`ProcessState.IntoFunction` 的 `Arg[i]` 口径，spec: ProcessState.cs:435-452）；
         * null（根级 `execute()` / 语句 CALL 通道）保持类型桶绑定。
         */
        var values: List<Value?>? = null
            private set

        /** 逐位形态：桶按 [args] 惰性构建（见 [build]）。 */
        fun bind(args: List<Value?>, values: List<Value?>?): RootBind {
            this.args = args
            this.values = values
            this.ints = EMPTY_LONGS
            this.strs = EMPTY_STRS
            this.built = false
            return this
        }

        /** 类型桶形态（[doCall] 的 CALL 通道）：桶由调用方直接给出，无需构建。 */
        fun bindBuckets(intArgs: LongArray, strArgs: Array<out String?>): RootBind {
            this.args = emptyList()
            this.values = null
            this.ints = intArgs
            this.strs = strArgs
            this.built = true
            return this
        }

        /** 整型桶（首次访问时构建，见类 KDoc）。 */
        val intArgs: LongArray
            get() {
                build()
                return ints
            }

        /** 字符串桶（首次访问时构建，见类 KDoc）。 */
        val strArgs: Array<out String?>
            get() {
                build()
                return strs
            }

        /**
         * 一趟数个数、一趟填充（与旧实现同口径：`null` 位两个桶都不收 —— REF 形参由
         * [pendingRefBindings] 单独绑，其余 `null` 位保持原版 `Arguments[i] == null` 的跳过语义）。
         */
        private fun build() {
            if (built) return
            var ni = 0
            var ns = 0
            for (i in args.indices) {
                when (args[i]) {
                    is Value.IntV -> ni++
                    is Value.StrV -> ns++
                    // 浮点实参不进任何类型桶（本轮无浮点变量族，见交付报告的 TODO）
                    is Value.FloatV -> {}
                    null -> {}
                }
            }
            val iv = LongArray(ni)
            val sv = arrayOfNulls<String>(ns)
            var ii = 0
            var ss = 0
            for (i in args.indices) {
                when (val a = args[i]) {
                    is Value.IntV -> iv[ii++] = a.v
                    is Value.StrV -> sv[ss++] = a.v
                    is Value.FloatV -> {}
                    null -> {}
                }
            }
            ints = iv
            strs = sv
            built = true
        }
    }

    /** 根绑定的唯一实例（见 [RootBind] 的「单槽复用」）：稳态零分配。 */
    private val rootBindSlot = RootBind()

    private var pendingRoot: RootBind? = null

    /**
     * [pendingRoot] 待消费标志。根级调用的入口函数本身就是第 0 帧（不再是合成根），
     * 它的 [onFunctionEnter] 直接消费实参；若入口无元数据，则顺延给首个带元数据的帧。
     * 不能以 `scopeDepth==2` 判定：该计数是 ProcessRuntime 全局的，
     * [invokeUserMethod] 重入时外层帧仍在栈上，根绑定的"深度 2"永远等不到。
     */
    private var pendingRootBind = false

    /**
     * 重入调用（[invokeUserMethod]）的 REF 形参绑定：**被调帧进入后**才落到被调私有
     * [RefUserVar] 上。不能在建帧前绑 —— `store.enterFunction` 会对该函数全部私有变量
     * `scopeIn()`，把提前写入的目标清空并压进作用域栈。
     *
     * 实参侧的名字在**调用方作用域**解析（原版 `variableTerm.Identifier.GetArray()` 发生在
     * 调用者侧，spec: UserDefinedFunctionArgument.cs:35-69），故 [PendingRefBinding] 持有
     * 已解析好的数组本体（用户变量路径给 [com.kotera.port.core.vars.UserVar]，
     * `LOCAL`/`LOCALS`/`ARG`/`ARGS` 路径给底层数组）。
     */
    private class PendingRefBinding(
        val target: RefUserVar,
        /** 调用方作用域内解析好的绑定源（并流面 [resolveRefSource] 统一口径）。 */
        val src: RefSource,
        val isStr: Boolean,
        val callee: String,
        val argNo: Int,
    )

    private var pendingRefBindings: List<PendingRefBinding> = emptyList()

    /** 是否正处于根级 [VirtualMachine.run] 中（重入保护）。 */
    private var inRun = false

    /**
     * 调试暂停累计纳秒（DEBUG-API v1 第 2 项 · 计时补偿）：[gateBeforeStatement] 每 park 一次
     * 就把停住的墙钟时长累加到这里，VM 主循环经 [consumeDebugPausedNanos] 取走并平移段落
     * 墙钟起点（见 `VmHost.consumeDebugPausedNanos`）。**VM 线程单写单读**（ADR-003 单线程 VM）。
     */
    private var debugPausedNanos: Long = 0L

    /**
     * VM 线程身份（AE 车 `events.trigger` 的线程闸）：首次根级 [runEntry] 进入时记录
     * `Thread.currentThread()`，`events.trigger` 拿同一线程对象身份比对。
     *
     * 用对象身份而不是线程名/threadLocal 猜测：VM 线程就是「真正执行过根级 run 的那条线程」，
     * 首次 run 之前为 null（此时 trigger 显式 fail-closed，不猜）。@Volatile 只因写入在 run 入口、
     * 读取在 mod 调用点（同线程为主），不承载并发协议。
     */
    @Volatile
    private var vmThread: Thread? = null

    override fun print(text: String) {
        // 契约 C6：VM `_PRINT_*` 内部指令与 sem 语句共用同一桥接出口（[consoleBridge]），
        // 不存在第二套文字流语义；output 只是镜像。
        consoleBridge.print(text)
    }

    /**
     * 表达式求值的裸语境（变量池 = [store]）：只作为 [evalContext] 的 base 提供
     * [VariableReader]，自身不参与函数分发（[BuiltinEvalContext] 覆写了
     * callFunction/callFunctionRef）。
     */
    private val rawEval: EvalContext = object : EvalContext {
        override val variables: VariableReader get() = store

        override fun callFunction(name: String, args: List<Value?>): Value =
            throw CodeEE("表达式调用未经内建桥分发（$name）：请经 [ProcessRuntime.evalContext]")

        /**
         * 系统行上屏（OUTPUTLOG 的 ※※※已创建Log文件…※※※、求值警告、Unicode 警告等）。
         *
         * 原版 `PrintSystemLine`（EmueraConsole.cs:3092-3097）三步：
         * `PrintFlush(force: false)` → **`UseUserStyle = false`** → `PrintSingleLine(str)`。
         * 中间那句是「系统行整条回 `defaultStyle`」的唯一来源（`Style` 取值器第一条分支，
         * `:471-475`），而且**粘滞**：原版不配对写回，下一条 PRINT 系语句才写真。
         * 移植侧 `print` + `newLine` 的缓冲形态与 `PrintSingleLine` 的行形态不同
         * （见 `ConsoleSink.printSingleLine` 的 KDoc），此处不改行模型、只补样式轴：
         * 写假之后 [print] 入缓冲的段取 `defaultStyle` 的三件（前景 / 字型 / 字体名）。
         */
        override fun printSystemLine(message: String) {
            consoleSink?.setUseUserStyle(false)
            consoleSink?.print(message)
            consoleSink?.newLine()
        }
    }

    /**
     * 用户函数目录（`BuiltinHost.userFunctions` 的生产来源）。
     *
     * EXISTFUNCTION / EXISTMETH / GETMETH / GETMETHS / ENUMFUNC* 在原版只认
     * `Process.LabelDictionary` 的**非事件**标签表（FunctionMethodCreator.cs:8222-8304、
     * 8533-8653；EnumNameMethod 的 FUNCTION 源 = NoneventKeys，:280）。本类持有唯一一份
     * [FunctionTable]，直接从它投影：
     * - 事件成员剔除（事件标签在原版进 eventLabelDic，不在非事件域）；
     * - 非事件重名 = 后装载者生效（[FunctionTable.all] 按 defIndex 升序，后写覆盖）；
     * - 编译器合成的「事件入口」不是脚本符号（两条编译路径的 position 标记分别是
     *   `synthetic-event-entry`（core-vm 装置）与 `·event-entry·`（erbcc CorpusCompile），
     *   且其 key 必与某个事件同名），连同含 `#` 的根合成节一起剔除。
     *
     * 种类位 = `FunctionLabelLine.IsMethod` + `MethodType`（:8269-8280）：
     * #FUNCTIONS → 3、#FUNCTION → 2、普通 @label → 1。
     *
     * **惰性**：全量语料 ~11 万条 FuncMeta 投影出的表只在第一次符号查询
     * （EXIST 家族 / GETMETH 家族 / ENUMFUNC 家族）时建，标题画面等不查符号的路径零开销；
     * 建好后随 VM 常驻（原版 LabelDictionary 也是常驻表）。
     *
     * `CompatiCallEvent` 为真时事件名也投影进来：原版此时事件标签在非事件表里
     * （`LabelDictionary.cs:181-184`），故符号查询族对事件名的答案 = `value2[0]`
     * （= [firstEventMember]）的种类位 —— EXISTFUNCTION 返回 1/2/3
     * （FunctionMethodCreator.cs:8248-8280 与 :8282-8302 两形态同结论）、EXISTMETH
     * 返回 0（CallfNonMethodFunc 被 ExistMethMethod 捕获，:8630-8637）、GETMETH/GETMETHS
     * 抛非方法错（:557-560 口径，SymbolQueryMethods.getMethRef 的 PLAIN 分支）、
     * ENUMFUNC* 枚举到事件名（NoneventKeys，LabelDictionary.cs:30）。
     * 事件名标签恒为事件（`IsEventLabelName` 按名判定，IdentifierDictionary.cs:72-89
     * ↔ `Symbols.kt:81`），与非事件键不可能碰撞，直接 put 即可。
     */
    private val userFunctionKinds: Map<String, UserFunctionKind> by lazy {
        buildMap {
            val nonEvents = symbolCatalog?.orderedBindings()?.mapNotNull { table.byFunctionIndex(it.physicalIndex) }
                ?: table.all().filter { !it.isEvent }
            for (m in nonEvents) {
                if (m.isEvent) continue
                if (m.position == "synthetic-event-entry" || m.position == "·event-entry·") continue
                if ('#' in m.key) continue
                put(
                    m.key.uppercase(),
                    when {
                        m.isMethod && m.returnsStr -> UserFunctionKind.STRING_METHOD
                        m.isMethod -> UserFunctionKind.INT_METHOD
                        else -> UserFunctionKind.PLAIN
                    },
                )
            }
            if (compatiCallEvent()) {
                if (symbolCatalog != null) {
                    for (members in symbolCatalog.events.values) {
                        val meta = table.byFunctionIndex(members.first().physicalIndex) ?: continue
                        put(
                            meta.key.uppercase(),
                            when {
                                meta.isMethod && meta.returnsStr -> UserFunctionKind.STRING_METHOD
                                meta.isMethod -> UserFunctionKind.INT_METHOD
                                else -> UserFunctionKind.PLAIN
                            },
                        )
                    }
                } else {
                    for (m in table.all()) {
                        if (!m.isEvent) continue
                        val first = firstEventMember(m.key) ?: continue
                        put(
                            first.key.uppercase(),
                            when {
                                first.isMethod && first.returnsStr -> UserFunctionKind.STRING_METHOD
                                first.isMethod -> UserFunctionKind.INT_METHOD
                                else -> UserFunctionKind.PLAIN
                            },
                        )
                    }
                }
            }
        }
    }

    /**
     * 用户 **`#FUNCTIONF`（浮点方法）** 名集合（大写）：[BuiltinHost.floatUserFunctions] 的
     * 生产投影。
     *
     * 与 [userFunctionKinds] 同源（同一张函数表、同一套剔除规则：事件与编译器合成节），
     * 只是筛 `FuncMeta.returnsFloat`。式中解析（`STRFORM`/`GETVAR`）拿它把 `#FUNCTIONF`
     * 解析成 `OperandType.FLOAT`；4.981 之前的语料没有这一族，集合为空、行为逐位不变。
     */
    private val userFloatFunctionNames: Set<String> by lazy {
        val out = HashSet<String>()
        for (m in table.all()) {
            if (m.isEvent) continue
            if (m.position == "synthetic-event-entry" || m.position == "·event-entry·") continue
            if ('#' in m.key) continue
            if (m.isMethod && m.returnsFloat) out.add(m.key.uppercase())
        }
        out
    }

    /**
     * 表达式求值实际使用的宿主：在注入宿主之上补齐用户函数目录与 GETMETH/GETMETHS 的调用通道。
     *
     * 生产装配（[GameSession] → [ProcessRuntime]）原先只传 [BuiltinHost] 的缺省实现，
     * `userFunctions` / `invokeUserFunction` 恒为 null ⇒ EXISTMETH/EXISTFUNCTION 对真实
     * 用户函数也答 0、GETMETH 退化成默认值（语料 `COMMON.ERB:4326`、`QOL_USERCOM.ERB:168`
     * 都踩这条）。这两个数据只有本类拿得到（函数表 + 重入执行器），所以在装配处一次补齐；
     * 宿主显式提供的表/调用器优先（E2E 装置按符号表自建的表不被覆盖）。
     */
    private val effectiveBuiltinHost: BuiltinHost = userFunctionWiring(
        builtinHost ?: SemConfigHost(semConfig, store),
        { userFunctionKinds },
        { userFloatFunctionNames },
    ) { name, args -> invokeUserMethod(name, args) }

    /**
     * 会话装配收尾：`CompatiCALLNAME` 的角色列回填（`ConstantData.cs:1263-1272`）。
     *
     * **为什么单独一个 init 块**：Kotlin 的 init 块与属性初始化按**声明序**执行，上面的
     * 主 init 块跑时 [effectiveBuiltinHost] 还没初始化，而回填要经它读条目表 —— 放在这里
     * 才读得到。相位（原版在 CSV 装载完、首个 ADDCHARA 之前）与残余差异见
     * [applyCompatiCallname] 的 KDoc。
     */
    init {
        applyCompatiCallname()
    }

    /**
     * 运行期动态解析（PRINTFORMS 二段展开 / RETURNFORM 整数列表）的词法配置 ——
     * System 组两个开关从 VM 条目表读（[com.kotera.port.core.fn.ConfigMethods.lexerConfig]），
     * 与 C# `LexicalAnalyzer` 直读静态字段同源（全角空格 spec: `LexicalAnalyzer.cs:748-754`、
     * 读取点 `Config.cs:370`；三连记号 spec: `LexicalAnalyzer.cs:1138`、读取点 `Config.cs:372`）。
     * 条目表播种是纯内存操作（rooted 宿主重放三层链 / 覆盖表降级），lazy 到首次
     * FORM 展开才付；同 VM 内与 GETCONFIG 共用 `store.aux` 的同一条目表。
     */
    private val runtimeLexerConfig: LexerConfig by lazy {
        ConfigMethods.lexerConfig(store.aux, effectiveBuiltinHost)
    }

    /**
     * 表达式求值语境（A16 任务 1/2）—— [BuiltinEvalContext] 的 proc 侧子类，三条路按
     * 原版优先级（spec: IdentifierDictionary.cs:538-547, 548-586, 559, 562-580, 607-628）：
     *
     * ① **返回值哨兵** `#EXPR_RET#<k>`（int，[exprTempSlotOf]）/ `#EXPR_RETS#<k>`
     *   （str，[exprStrTempSlotOf]，合同 M3-A §3 A7）= 编译期已把用户 `#FUNCTION`/
     *   `#FUNCTIONS` 方法调用降级为"实参升序求值 → `_MOV` R0.. → `_CALL`(c=返回槽；
     *   str 方法另置 b bit28 = STR_RET_FLAG，被调帧经 `_RETS` 返回) → 哨兵读槽"，
     *   求值发生在调用方帧内（前导 `_CALL` 已返回），故读 [SlotAddr] 局部槽 k 即调用方帧
     *   （spec: Vm.kt:438-446/570-580；约定见 ErbProgramCompiler.kt 哨兵前缀定义）。
     * ② **用户方法但编译期未降级**（调用点位于惰性求值位、REF 方法、类型未知、调用方没喂
     *   `ExprCallTable`）：走 [invokeUserMethod] 的**重入被调帧**通道 —— 原版就是运行期在表达式
     *   内部建帧（spec: Process.cs:514-540 `GetValue(SuperUserDefinedMethodTerm)`：
     *   `methodStack++`（:516-520 上限 100 → OverflowFuncStack）→ `state.currentMin` 暂存/还原
     *   （:522-523 / :537）→ `IntoFunction(call, udmt.Argument, exm)`（:527）→ `runScriptProc()`
     *   → `return state.MethodReturnValue`（:529）→ `finally` 私有动态变量 `ScopeOut()`（:533-536）），
     *   实参在**重入点**按升序求值（spec: UserDefinedFunctionArgument.cs:35-69）。
     *   本侧同一套：[nestedVmPool] 借派生 VM、[methodDepth] 计数、[rootBindOf] 分桶绑参。
     *   先于内建查（原版：用户 `#FUNCTION` **遮蔽**同名内建，spec: IdentifierDictionary.cs:548-586）。
     *
     *   REF 形参（原版 `TransporterRef` + `ReferenceToken.SetRef`，
     *   UserDefinedFunctionArgument.cs:43-58 / ProcessState.cs:439-441）走
     *   [EvalContext.callFunctionRef] 的 `exprCallUserMethodRef`：REF 位**不求值**、只取
     *   `VarRef` 本体交 [invokeUserMethod] 的 `refArgs`，由 [buildPendingRefBindings] +
     *   [applyPendingRefBindings] 在进入被调帧时绑成数组别名（见两者的 KDoc）。
     */
    override val evalContext: EvalContext = object : BuiltinEvalContext(
        rawEval,
        store,
        effectiveBuiltinHost,
        // FN-05：只注入「当前行」这一条现读通道，其余参数维持缺省。
        currentScriptLineProvider = { currentScriptLineNow() },
        // ENGC-3：显式目标档才给门控；null 保持全量注册表（eraTW 零干扰）。
        surface = engineSurface,
        // ENGC-4：比较方言只影响 `>=`/`<=`；缺省 FIXED 与 B5 之前等价。
        stringCompareDialect = this@ProcessRuntime.stringCompareDialect,
    ) {
        override fun callFunction(name: String, args: List<Value?>): Value {
            exprSentinelValue(name)?.let { return it }
            if (isUnloweredUserMethod(name)) return exprCallUserMethod(name, args)
            return super.callFunction(name, args)
        }

        override fun callFunctionRef(name: String, args: List<Expr?>): Value {
            // 判定顺序 = 哨兵 → 用户方法 → 内建：实参求值本身可能有副作用（内嵌的惰性位调用会
            // 重入建帧），而引用形参内建（MATCH / GETVAR …）要的是**未求值**的 Expr，
            // 故未确认目标前先不得求值实参（否则双重求值 = 双重副作用）。
            exprSentinelValue(name)?.let { return it }
            if (isUnloweredUserMethod(name)) {
                return exprCallUserMethodRef(name, args)
            }
            return super.callFunctionRef(name, args)
        }

        /** 返回值哨兵（① 路）：读调用方帧槽；不是哨兵返回 null。 */
        private fun exprSentinelValue(name: String): Value? {
            exprSentinelSlot(name, EXPR_STR_TEMP_PREFIX)?.let { slot ->
                // 字符串哨兵 `#EXPR_RETS#<k>`（合同 M3-A §3 A7）：#FUNCTIONS 方法降级产物，
                // 读调用方帧第 k 号局部槽的字符串（_RETS/leaveFrameStr 已写回）。
                return Value.StrV(activeVm.getStr(SlotAddr.local(slot)))
            }
            exprSentinelSlot(name, EXPR_TEMP_PREFIX)?.let { slot ->
                // 小整数走缓存（见 [Value.intV]）：本行是 `Value$IntV` 的**最大**分配点
                // （JFR 实测 69.91 MiB / 54.2% of IntV），返回值多为 0/1 这类标志。
                return Value.intV(activeVm.getInt(SlotAddr.local(slot)))
            }
            return null
        }

        /**
         * 哨兵名 → 槽号的**零分配**解析（PERF 2026-10-27 第二批）。
         *
         * 旧实现直接调 `compile/ErbProgramCompiler.kt` 的 `exprTempSlotOf` / `exprStrTempSlotOf`，
         * 两个都是 `name.substring(prefix.length).toIntOrNull()` —— 每次命中都新建一个 `String`
         * （`byte[]` + 头 ≈ 48 B），而 `callFunction` 一次调用要跑 **4 遍**
         * （[exprSentinelValue] 两遍 + [isUnloweredUserMethod] 两遍）。
         * JFR 分配采样（`jdk.ObjectAllocationSample`，执行循环内 1032.9 MiB 为分母）：
         * `exprTempSlotOf` 独占 **11.1%（114.9 MiB）**，`exprStrTempSlotOf` 另占 0.7%。
         *
         * 改用 `Integer.parseInt(CharSequence, from, to, radix)`（JDK 9+）：按**字符区间**解析，
         * 不切串、不建对象。失败抛 `NumberFormatException` ⇒ 返回 null，与 `toIntOrNull()`
         * 的失败语义逐字相同（空尾、非数字、溢出、正负号、前导零全部同一条 JDK 实现）。
         *
         * 前导 `startsWith` 对普通函数名第一字符就失配（两个前缀都以 `#` 开头，
         * 而 `#` 不是 ERB 标识符字符）⇒ 非哨兵名的成本就是一次字符比较。
         */
        private fun exprSentinelSlot(name: String, prefix: String): Int? {
            if (!name.startsWith(prefix)) return null
            return try {
                name.substring(prefix.length).toInt()
            } catch (_: NumberFormatException) {
                null
            }
        }

        /**
         * 名字是否为**编译期未降级**的用户方法（② 路）；哨兵名排除（`#` 不是 ERB 标识符字符）。
         *
         * `CompatiCallEvent` 为真时事件方法标签也在非事件表里（LabelDictionary.cs:181-184）
         * ⇒ 表达式位按 UserDefinedMethodTerm 调用（IdentifierDictionary.cs:561-564）。
         */
        private fun isUnloweredUserMethod(name: String): Boolean =
            exprSentinelSlot(name, EXPR_TEMP_PREFIX) == null &&
                exprSentinelSlot(name, EXPR_STR_TEMP_PREFIX) == null &&
                (nonEventMeta(name)?.isMethod == true ||
                    (firstEventMember(name)?.isMethod == true && compatiCallEvent()))

        /**
         * ② 路落地：在求值点重入被调帧（见上方 KDoc 的 Process.cs:514-540 行号），
         * 通道按被调方法的声明类型选（[invokeUserMethod]：int 取帧返回值、str 取 `_RETS`
         * 字符串通道、**float 取 `_RETF` 浮点通道**（4.981 路次 g2-returnf-float；浮点位按
         * 「被调帧从 `_RETF` 出帧」识别，因为 [FuncMeta] 尚无浮点位），与原版 `MethodReturnValue` 同源（spec: ProcessState.cs:30、
         * Process.cs:529）。消费侧的类型容错（原版 `SuperUserDefinedMethodTerm.cs:26-38`
         * 不匹配时 int 得 0 / str 得 ""）在本侧由两条既有通道等价覆盖：
         * 编译期降级走 VM 的 `_RET`/`_RETS`（Vm.kt:555-573），本通道按声明类型返回、
         * 与解析期 `funcTypes` 同源 ⇒ 正常语料不会出现消费/声明错配。
         * TODO(verify): 错配时的 0/"" 静默容错未逐字复刻（现走 [Expr] 的"返回了非整数结果"）。
         * 浮点消费侧（[com.kotera.port.core.expr.FuncCall.getFloatValue]）要 `Value.FloatV`，
         * 由本通道的第三支供值；浮点方法**不会**被编译期降级（帧槽无浮点列，
         * 见 ErbProgramCompiler.compileMethod 的 FLOAT 分支），所以浮点位只有这一条消费路。
         */
        private fun exprCallUserMethod(name: String, args: List<Value?>): Value =
            invokeUserMethod(name, args)
                ?: throw CodeEE("表达式位置调用用户方法 $name 失败（符号表无该方法的非事件定义）")

        /**
         * ② 路的 **REF 形参**形态：同一条重入通道，但 REF 位**不求值**，只把裸变量交给
         * [invokeUserMethod] 绑定 —— 原版对 REF 位取 `variableTerm.Identifier.GetArray()`
         * （spec: UserDefinedFunctionArgument.cs:35-69），不读值；求值反而会为 2 维数组的
         * 无下标实参（VariableNoArgTerm）制造「需要 N 个下标」的假错。
         *
         * 位序判定用**头部形参名**（[Program.paramNames]），与语句位 [bindCallArgs] 同源；
         * REF 位拿到非 `VarRef` 实参 / 省略位时按原版 ConvertArg 在**调用点**报错
         * （`RequireArrayBecauseRefArg` / `CanNotOmitRefArg`，CalledFunction.cs:147-158）。
         * 尾部被裁掉的 REF 位也在这里补查（:150-153，CompatiFuncArgOptional 管不到 REF）。
         */
        private fun exprCallUserMethodRef(name: String, args: List<Expr?>): Value {
            val meta = methodMetaOf(name)
                ?: throw CodeEE("表达式位置调用用户方法 $name 失败（符号表无该方法的非事件定义）")
            val paramNames = program.paramNames(meta.index)
            val plans = if (useParamPlanRef || checkParamPlanRef) paramPlansOf(meta) else null
            val probe = nestedChannelProbe
            val probeT0 = if (probe != null) System.nanoTime() else 0L
            if (probe != null) {
                probeRefNs = 0L
                probeToValueNs = 0L
                probeScratchNs = 0L
            }
            // PERF（2026-10-27 第四批）：两张逐位实参表从**借还池**取（见 [refCallScratchPool]）。
            // 旧实现每次调用现开 `ArrayList<Value?>(args.size)` + `ArrayList<VarRef?>(args.size)`，
            // JFR 分配采样实测占执行循环内分配的 **18.6%（82.89 MiB）**，其中 `Object[]` 45.95 +
            // `ArrayList` 壳 39.95 —— 全是「每次 `_CALL` 造一个能复用的容器」。
            // 为什么必须**借还**而不是按深度复用：求值实参本身可能递归进本函数
            // （`@F(@G(1))` 里 G 在外层 F 还没进 `invokeUserMethod` 时就跑了），
            // 按深度索引会撞上同一格；借还池天然隔离。
            // 归还时机 = `invokeUserMethod` 返回之后：它内部 `pendingRoot`/`pendingRefBindings`
            // 只在这期间持有这两张表，返回前已在 finally 里置空，故复用安全。
            val scratchT0 = if (probe != null) System.nanoTime() else 0L
            val scratch = borrowRefCallScratch()
            if (scratchT0 != 0L) probeScratchNs += System.nanoTime() - scratchT0
            val values = scratch.values
            val refs = scratch.refs
            try {
                for (i in args.indices) {
                    val pn = paramNames.getOrNull(i)
                    val refT0 = if (probe != null) System.nanoTime() else 0L
                    val cachedRef = plans?.getOrNull(i)?.isRef == true
                    val isRef: Boolean
                    if (useParamPlanRef) {
                        isRef = cachedRef
                        if (checkParamPlanRef) {
                            val liveRef = pn != null && refUserParamAt(pn, meta) != null
                            refDetectionChecks++
                            if (cachedRef != liveRef) refDetectionMismatches++
                        }
                    } else {
                        val liveRef = pn != null && refUserParamAt(pn, meta) != null
                        isRef = liveRef
                        if (checkParamPlanRef) {
                            refDetectionChecks++
                            if (cachedRef != liveRef) refDetectionMismatches++
                        }
                    }
                    if (refT0 != 0L) probeRefNs += System.nanoTime() - refT0
                    if (isRef) {
                        val e = args[i]
                            ?: throw CodeEE.keyed(LangKey.CanNotOmitRefArg, meta.name, i + 1)
                        val vr = e as? VarRef
                            ?: throw CodeEE("@${meta.name}的第${i + 1}个参数必须是是引用形式的数组变量")
                        values.add(null) // REF 位不求值（原版只取数组本体）
                        refs.add(vr)
                    } else {
                        val valueT0 = if (probe != null) System.nanoTime() else 0L
                        values.add(args[i]?.toValue(this))
                        if (valueT0 != 0L) probeToValueNs += System.nanoTime() - valueT0
                        refs.add(null)
                    }
                }
                for (p in args.size until paramNames.size) {
                    val tailRef = if (useParamPlanRef) plans?.getOrNull(p)?.isRef == true else refUserParamAt(paramNames[p], meta) != null
                    if (tailRef) {
                        throw CodeEE.keyed(LangKey.CanNotOmitRefArg, meta.name, p + 1)
                    }
                }
                if (probe != null) probeArgNs = System.nanoTime() - probeT0
                return invokeUserMethod(name, values, refs)
                    ?: throw CodeEE("表达式位置调用用户方法 $name 失败（符号表无该方法的非事件定义）")
            } finally {
                returnRefCallScratch(scratch)
            }
        }
    }

    /** 语句层执行器（无状态，全程单例）。 */
    private val statementExecutor = StatementExecutor()

    /**
     * 异步 CALLSHARP 等待循环的 VM 心跳回调（ASYNC-A 第二期装配缝）：VM 线程在
     * [com.kotera.port.core.host.async.AsyncWait] 每轮 pump/轮询后调用，参数 = 当前墙钟毫秒，
     * 供 StallSentinel / 看门狗接；null = 不接（默认，既有装置零行为变化）。
     *
     * 宿主（GameSession/app 装配路）在会话构造后经 `gameSession.runtime.asyncWaitHeartbeat = ...`
     * 写入；本属性只转发给内部 [statementExecutor]，不改变解释器语义，也不把 dispatcher 传进语句层。
     * @Volatile 保证装配线程写、VM 线程读的可见性。
     */
    var asyncWaitHeartbeat: ((Long) -> Unit)?
        get() = statementExecutor.asyncWaitHeartbeat
        set(value) {
            statementExecutor.asyncWaitHeartbeat = value
        }

    /**
     * 切场景请求的一次性待消费标志（ASYNC-A2）。
     *
     * 宿主/脚本在「同一局内换地图/换场景真正切换完成后」调 [requestSceneChange] 置位；
     * 语句执行共用体 [executeCore] 在每条语句体执行前经 [consumeSceneChangeBoundary] 取走并
     * 回调 [BeginHost.onSceneChanged]。布尔标志保证同一次切换只触发一次（重复置位不累积），
     * 多次真实切换各自在随后的语句边界触发。@Volatile 保证装配/VM 线程可见性；生产路径只在
     * VM 线程置位与消费。
     */
    @Volatile
    private var sceneChangePending: Boolean = false

    /**
     * 运行期 FORM 解析的标识符解析器（PRINTFORMS 二次展开用）：用户 `#FUNCTION` 先于内建
     * （spec: IdentifierDictionary.cs:548-586），变量按帧内作用域解析。
     * TODO(verify): 运行期才出现的零参用户函数引用仍不可达（VM 单线程不可重入），归 M3 表达式重入。
     */
    private val runtimeFormResolver: IdentifierResolver = object : IdentifierResolver {
        override fun resolveVariable(name: String, subKey: String?): VarInfo? =
            store.resolveVarInfo(name, store.currentFunction)

        override fun resolveFunction(name: String): OperandType? {
            nonEventMeta(name)?.let {
                // 方法返回类型按声明面三分（#FUNCTIONF → FLOAT，路次 g7）。
                return when {
                    it.returnsFloat -> OperandType.FLOAT
                    it.returnsStr -> OperandType.STR
                    else -> OperandType.INT
                }
            }
            return Builtins.registry.returnType(name)
        }

        /**
         * `POWER` 一类：内建方法且任一实参浮点 ⇒ 返回浮点（spec: FunctionMethodTerm.cs:44-56）。
         * 用户函数（[com.kotera.port.core.code.RuntimeCallResolution] 的 nonEvent 表）按声明面定类型，
         * 不参与晋升（fork 只给内建方法设 `CanReturnFloat`，spec: FunctionMethodCreator.cs:5418-5436）。
         */
        override fun canReturnFloat(name: String): Boolean =
            nonEventMeta(name) == null && BuiltinSymbols.canReturnFloat(name)
    }

    /**
     * 运行期 FORM 解析缓存的键：解析结果取决于**文本**与**当前函数作用域** ——
     * [runtimeFormResolver] 的变量解析走 `store.resolveVarInfo(name, store.currentFunction)`，
     * 私有 `#DIM` 只在声明它的函数里可见，跨函数复用同一份解析结果会把变量解析错。
     * 词法/解析模式（`EoL` + `trim=false`、`ParserConfig()`）在本实例内是常量，不进键。
     */
    private data class RuntimeFormKey(val scope: String?, val text: String)

    /** 运行期整数列表解析缓存的键（口径同上）。 */
    private data class RuntimeIntListKey(val scope: String?, val text: String)

    /**
     * 运行期 FORM 解析缓存（有界 LRU，`accessOrder=true`）：键见 [RuntimeFormKey]。
     *
     * 只缓存**解析结果**（AST 结构）；求值每次都用当前 `evalContext`，所以变量改写后
     * 下一次求值立刻读到新值。`VarRef`/`KeywordIndexArg` 的求值期记忆是派生缓存且按
     * `(读取方, 作用域)` 自行失效（见 `core/expr/Expr.kt`），共享 AST 不串值。
     * 只缓存 `text.length <= [RUNTIME_PARSE_CACHE_MAX_TEXT]` 的输入：长文本命中率低、
     * 常驻内存不划算。同步监视器 = 缓存对象本身：运行期单 VM 线程，加锁只为防嵌套 VM /
     * 测试装置跨线程调用的极小可能，热路径上是无竞争锁。
     */
    private val runtimeFormCache = object : LinkedHashMap<RuntimeFormKey, FormStringTerm>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<RuntimeFormKey, FormStringTerm>): Boolean =
            size > RUNTIME_PARSE_CACHE_LIMIT
    }

    /** 运行期 RETURNFORM 整数列表解析缓存（口径同 [runtimeFormCache]）。 */
    private val runtimeIntListCache = object : LinkedHashMap<RuntimeIntListKey, List<Expr>>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<RuntimeIntListKey, List<Expr>>): Boolean =
            size > RUNTIME_PARSE_CACHE_LIMIT
    }

    /** 观测读数：运行期 FORM 的真实解析次数（缓存未命中数；测试锁命中/淘汰用）。 */
    @Volatile
    internal var runtimeFormParseCount: Int = 0
        private set

    /** 观测读数：RETURNFORM 整数列表的真实解析次数（口径同上）。 */
    @Volatile
    internal var runtimeIntListParseCount: Int = 0
        private set

    /**
     * 运行期字符串调用（`_CALL_STR`）的**单槽逐位实参表**（契约 C-CALL-STR-HOST@1）。
     *
     * VM 在 `callInto`/`jumpInto` 之前调 [onRuntimeCallArgs] 写入（键 = 调用点 pc），
     * [bindCallArgs] 在下一次取实参元数据时优先读它并**用后清**：运行期调用点没有静态
     * `callArgsAt` 表，凭这一槽把「实参位 → 类型桶槽号」交给按位置绑定。`pc` 不匹配即
     * 视为无运行期表（退回既有 `program.callArgsAt` 类型桶路径）。
     */
    private var runtimeCallArgsPc: Int = -1
    private var runtimeCallArgs: List<CallArg>? = null

    /**
     * PRINTFORMS 二段展开：CheckEscape → 按 FORM 重新词法/解析 → 求值。
     * spec: FunctionIdentifier.cs:203-209（CheckEscape + AnalyseFormattedString + StrForm.GetString）、
     * ExpressionMediator.cs:92-128（CheckEscape）。
     *
     * 解析结果进 [runtimeFormCache]（键含当前函数作用域），**求值仍每次走当前 evalContext**。
     */
    private fun expandRuntimeForm(text: String): String {
        val key = if (text.length <= RUNTIME_PARSE_CACHE_MAX_TEXT) RuntimeFormKey(store.currentFunction, text) else null
        val hit = if (key != null) synchronized(runtimeFormCache) { runtimeFormCache[key] } else null
        val term = hit ?: run {
            val form = ErbLexer(runtimeLexerConfig).analyseFormattedString(
                CharStream(checkEscape(text)), FormStrEndWith.EoL, trim = false, lineNo = -1,
            )
            val parsed = FormStringTerm.fromLexerStrForm(form, runtimeFormResolver, ParserConfig(), -1, -1)
            if (key != null) {
                synchronized(runtimeFormCache) {
                    runtimeFormCache[key] = parsed
                    runtimeFormParseCount++
                }
            } else {
                runtimeFormParseCount++
            }
            parsed
        }
        return term.getStrValue(evalContext)
    }

    /**
     * RETURNFORM 的运行期逗号整数列表解析（[ExecContext.runtimeIntList] 的注入实现）：
     * 逐段按 `LexEndWith.Comma` 词法、`reduceIntegerTerm`（默认 endWith=EoL）求值，
     * 段间越过逗号并跳过半角空格，spec: FunctionIdentifier.cs:3223-3231。
     * 空串返回空列表（RESULT 补 0 由 sem 负责）；解析器用 [runtimeFormResolver] + 求值用 [evalContext]。
     *
     * 解析出的表达式列表进 [runtimeIntListCache]（键含当前函数作用域），求值每次重做 ——
     * 缓存未命中时仍按「解析一段求值一段」的旧顺序执行，求值异常的出现时点不变。
     */
    private fun parseRuntimeIntList(text: String): List<Long> {
        val key = if (text.length <= RUNTIME_PARSE_CACHE_MAX_TEXT) RuntimeIntListKey(store.currentFunction, text) else null
        val hit = if (key != null) synchronized(runtimeIntListCache) { runtimeIntListCache[key] } else null
        if (hit != null) return hit.map { it.getIntValue(evalContext) }
        val st = CharStream(text)
        val lexer = ErbLexer(runtimeLexerConfig)
        val exprs = ArrayList<Expr>()
        val values = ArrayList<Long>()
        while (!st.eos) {
            val tokens = lexer.analyse(st, LexEndWith.Comma, LexAnalyzeFlag.NONE, -1)
            val expr = ExprParser(toExprTokens(tokens), runtimeFormResolver, ParserConfig()).reduceIntegerTerm()
            exprs.add(expr)
            values.add(expr.getIntValue(evalContext))
            st.shiftNext()
            lexer.skipHalfSpace(st)
        }
        if (key != null) {
            synchronized(runtimeIntListCache) {
                runtimeIntListCache[key] = exprs
                runtimeIntListParseCount++
            }
        } else {
            runtimeIntListParseCount++
        }
        return values
    }

    /**
     * 文字流唯一出口的桥接适配器（契约 C6）：镜像进 [output] + 透传 [consoleSink]
     * 宿主 + [printSink] 原始 print 回调。声明顺序在 [execContext] 之前（属性初始化依赖）。
     */
    private val consoleBridge: ConsoleSink = ConsoleBridge(consoleSink, printSink, output, maxMirrorChars)

    // LINECOUNT 原版即时读 Console.LineCount（spec: VariableData.cs:930-942）：直接查询宿主 sink，
    // 不在语句边界做快照（控制流表达式的求值点在 marker 之间）。
    init {
        // MEM-OPT：compile → runtime 交接处释放语句原文驻留（PERF-1 S2 账单
        // 「statements.raw」≈ 131.0 MiB）。此点之后池内语句 raw 一律为 ""——
        // 运行期生产路径零读者（报错定位走 program.lines + StmtEnv）；ErbcWriter
        // 落盘与 SystemVariableBootstrap 的装载链自采原文都在本构造之前完成。
        // perf 池普查（PoolCensus/SizeModel）须在建 ProcessRuntime 之前做。
        program.releaseStatementRaws()
        // PERF-RAW-LAZY：raw 已确认零读者，惰性池此后**不再解码整行源码**（解了也立刻被
        // releaseRaw 丢弃）。设备实测 −26% min / −41% avg µs 每条语句。位置必须在上一行
        // 之后：写回器与装载链自采原文读 raw，提前跳过会把产物写坏。
        program.skipRawDecodeForRuntime()
        store.lineCountSource = { consoleBridge.lineCount }
        // 4.981 钳制类告警（RAND:n 伪变量等）唯一上屏出口：存储层拿不到 EvalContext，
        // 由这里把系统行桥到 evalContext.printSystemLine —— 它会先 setUseUserStyle(false)
        // 再 print + newLine，走文字流唯一出口 consoleBridge（契约 C6），不另开第二通道。
        store.systemLineSink = { evalContext.printSystemLine(it) }
    }

    /**
     * 语句层运行期语境（契约 C6）。**C1 单一真相**：[ExecContext.variables] 就是本类
     * [store]，[ExecContext.eval] 就是 VM `_EVAL_*` 在用的同一个 [evalContext] 实例——
     * 语句写过的变量，表达式立刻可见，反之亦然（[StatementBridgeTest] 锁死）。
     * sink/[SemConfig]/[SystemOps]/[DataSections] 注入点保持 sem 既有契约：
     * 后两者可直接改 `execContext.systemOps` / [installDataSections]。
     */
    val execContext: ExecContext = ExecContext(
        variables = store,
        eval = evalContext,
        console = consoleBridge,
        input = inputSink,
        config = semConfig,
        systemOps = systemOps,
        sound = soundSink,
        graphics = graphicsSink,
    ).apply {
        // 两条通道同一份数据：扁平通道按池下标直查；对象树通道（Android 生产）按语句实例
        // 经反查表换下标（见 [installDataSectionStatementIndex]）。
        dataSections = object : DataSections {
            override fun groupsOf(stmtIndex: Int): List<List<Expr>>? = dataGroupsOf(stmtIndex)
            override fun groupsOf(stmt: Statement): List<List<Expr>>? = dataGroupsOf(stmt)
        }
        runtimeForm = ::expandRuntimeForm
        runtimeIntList = ::parseRuntimeIntList
        // 输入等待的脚本行身份（原版 `process.getCurrentLine`）：按钮世代推进用它判「换行」。
        scriptLineToken = ::scriptLineTokenNow
        // 原版 `ProcessState.IsFunctionMethod`（RETURN 在方法帧内要先转 ReturnF(null)）。
        isFunctionMethodFrame = ::isMethodFrame
    }

    /**
     * 当前帧是否是 `#FUNCTION`/`#FUNCTIONS` 方法（[ExecContext.isFunctionMethodFrame] 的
     * 注入实现，spec: `ProcessState.cs:289-295`）。
     *
     * 判据取**变量层当前帧的函数键**（[VariableStore.currentFunction]，`onFunctionEnter`
     * 之后就是被调方）再查元数据表：非事件表优先（`#FUNCTION` 一般不在事件表里），
     * 事件表兜底（事件标签也可以带 `#FUNCTION`）。两处都没有 ⇒ 不是方法。
     */
    private fun isMethodFrame(): Boolean {
        return table.byFunctionIndex(activeVm.currentFunctionIndex)?.isMethod == true
    }

    /**
     * VM 语句分派钩子（契约 C4/C6）。marker 指令（op 29..197）由 VM 取出
     * [Statement] 连同 [StmtEnv] 交来，语义在 sem [StatementExecutor]；结果映射：
     * - `ExecResult.Normal` → [StmtOutcome.Normal]
     * - `ExecResult.Quit(*)` → [StmtOutcome.Unwind] (0)：QUIT / FORCE_QUIT /
     *   QUIT_AND_RESTART 的状态机切换（spec: Process.cs:1307-1320）属根级宿主/M4；
     *   restart/force 位本轮没有第二消费方，随 Unwind(0) 归并丢弃（M4 接入时在根级读取）。
     *   C6 复核：QUIT 全程**不产出文字、不触发 flush、不经宿主直写** —— 原版语句体只有
     *   `exm.Console.Quit()`（spec: Process.cs:1307-1309 → EmueraConsole.cs:731-733
     *   仅置 `ConsoleState.Quit`），文字流唯一出口仍是 [consoleBridge]，无绕行/漏 flush/
     *   重复 flush 路径（本映射只改控制流结局，不碰任何 sink）。
     *   例外：`LOADDATA` 成功同样返回 Quit，但它对应 `state.ClearFunctionList()`
     *   （Process.cs:1860），故在下面的标志分支里改出 [StmtOutcome.Unwind]（整栈丢弃）。
     * - `ExecResult.Begin(t)` → [StmtOutcome.Stop] (0)：**真实入口切换属 M4 状态机**
     *   （spec: Process.cs:2136-2546 的 BeginType 系统链，见 [BeginType] KDoc），
     *   本轮按契约 C6 只结束当前帧。
     * - `ExecResult.Return(v)` → [StmtOutcome.Stop] (v)：RETURN/RETURNFORM 的 RESULT 已由 sem
     *   写入，Stop 只负责拆帧/结束本次帧执行（返回直达调用者的调用者，spec: ProcessState.cs:289-311）。
     *
     * sem 抛出的 CodeEE 不带位置——在这里补上 env 的 functionKey/line/pc
     * （原版 CodeEE 由 Process 显示时携带当前行，spec: Process.cs 错误路径），
     * 已带位置的错误原样上抛。VM 不 catch（控制转移/错误一律穿到调用方）。
     */
    override fun executeStatement(stmt: Statement, env: StmtEnv): StmtOutcome {
        // 调试闸（DEBUG-API v1 第 1 项）：**语句执行之前**。tap == null 且没有一次性
        // 暂停请求时（生产缺省）只多两次 @Volatile 读 + 空判；不取时钟、不建边界对象、
        // 不进 try/catch。
        val tap = debugTap
        if (tap != null) {
            if (tap.before != null || pauseCtl.hasPending()) gateBeforeStatement(tap, env)
        } else if (pauseCtl.hasPending()) {
            gateBeforeStatement(null, env)
        }
        // 零开销守卫（CONTRACT-DBG1 §3 的判据本身）：probe == null（生产缺省）时整块跳过
        // ——不取 nanoTime、不进 try/catch、零分配、零虚调用；唯一新增成本是一次私有方法
        // 调用（invokespecial 非虚分派，JIT 单态内联）。probe 非 null 才计时、才回调。
        val probe = statementProbe
        if (probe == null) {
            if (tap == null) return executeStatementRaw(stmt, env)
            // 只装了 trace：不取时钟（事件里没有耗时字段），成功/失败都发一条。
            // 用 runCatching 而不是 catch：这里不需要挑类型，异常照原样重抛（getOrThrow）。
            val result = runCatching { executeStatementRaw(stmt, env) }
            result.exceptionOrNull()?.let { traceStatement(tap, env, null, it) }
            val outcome = result.getOrThrow()
            traceStatement(tap, env, outcome, null)
            return outcome
        }
        val startNs = System.nanoTime()
        // 对象树通道（Android 生产默认：`Program.flatStmtSource == null` 时走到）没有池下标可给：
        // op 用 `FunctionCode.ordinal` 与扁平池同口径，index 用哨兵。
        try {
            val outcome = executeStatementRaw(stmt, env)
            // 正常出口（Normal/Transfer/Stop/Unwind 都是裸路径的返回值，共用这一次回调）。
            // 吞口（StatementProbe KDoc 规定）：探针异常直接吞弃，不影响语句语义。
            runCatching {
                probe.onStatement(
                    stmt.code.ordinal, StatementProbe.NO_STMT_INDEX, env, outcome, null, System.nanoTime() - startNs,
                )
            }
            tap?.let { traceStatement(it, env, outcome, null) }
            return outcome
        } catch (e: Throwable) {
            // 异常重抛前补一次回调（error 非空、outcome 为 null；e 已在裸路径盖好位置章，
            // 与上抛实例同一）。探针异常折进 e 的 suppressed 留痕——类型与 message 不动，
            // 原异常原样上抛（盖章/重抛顺序一字未动）。
            runCatching {
                probe.onStatement(
                    stmt.code.ordinal, StatementProbe.NO_STMT_INDEX, env, null, e, System.nanoTime() - startNs,
                )
            }
                .onFailure { probeError -> e.addSuppressed(probeError) }
            tap?.let { traceStatement(it, env, null, e) }
            throw e
        }
    }

    /**
     * 扁平池通道（T2-64 波次 B；归因/装置通道，`files/flat-statements.on` 或
     * `--ez koteraFlatStatements true` 打开）：VM marker 分支在 Program 扁平池就绪时走这里。
     * 与对象树通道（Android 生产默认）的 [executeStatement] 同一条观测内衬（探针守卫 + 计时 +
     * 吞口），裸路径换成 [executeStatementFlatRaw]；探针只需要 `op`（语句的 `FunctionCode.ordinal`）
     * 与 `index`（语句池下标）两个 int —— 波次 C 起**不再为回调物化语句树**
     * （数据节改下标键、装载期压扁即弃后，物化一次就是整棵树；见 [StatementProbe] KDoc）。
     * 要语句树的探针（vmdbg trace）自己按 index 取。
     */
    override fun executeStatement(source: FlatStmtSource, index: Int, env: StmtEnv): StmtOutcome {
        val tap = debugTap
        if (tap != null) {
            if (tap.before != null || pauseCtl.hasPending()) gateBeforeStatement(tap, env)
        } else if (pauseCtl.hasPending()) {
            gateBeforeStatement(null, env)
        }
        val probe = statementProbe
        if (probe == null) {
            if (tap == null) return executeStatementFlatRaw(source, index, env)
            val result = runCatching { executeStatementFlatRaw(source, index, env) }
            result.exceptionOrNull()?.let { traceStatement(tap, env, null, it) }
            val outcome = result.getOrThrow()
            traceStatement(tap, env, outcome, null)
            return outcome
        }
        val startNs = System.nanoTime()
        try {
            val outcome = executeStatementFlatRaw(source, index, env)
            // op 在回调内现取：裸路径的异常（越界下标等）永远是先抛的那一个，不被取 op 掩盖。
            runCatching {
                probe.onStatement(source.opAt(index), index, env, outcome, null, System.nanoTime() - startNs)
            }
            tap?.let { traceStatement(it, env, outcome, null) }
            return outcome
        } catch (e: Throwable) {
            runCatching {
                probe.onStatement(source.opAt(index), index, env, null, e, System.nanoTime() - startNs)
            }
                .onFailure { probeError -> e.addSuppressed(probeError) }
            tap?.let { traceStatement(it, env, null, e) }
            throw e
        }
    }

    /**
     * 当前执行中的函数键（`activeVm.currentFunctionKey` 的**只读代理**）：无帧时 null。
     *
     * 纯查询、零副作用：不推进状态机、不读写 `store`、不刷缓存。多帧嵌套时返回栈顶帧的键
     * （原版 `getCurrentFunction` 语义），供屏识别（W1）与诊断面在任意时刻取值。
     */
    fun currentFunctionKey(): String? = activeVm.currentFunctionKey

    /**
     * 当前帧下标（`activeVm.currentFunctionIndex` 的**只读代理**）：无帧时 -1。
     *
     * 与 [currentFunctionKey] 同源同帧；纯查询、零副作用。
     */
    fun currentFunctionIndex(): Int = activeVm.currentFunctionIndex

    /**
     * 函数下标 → 源码书写名的公开读口（崩溃报告 / 调试面取名用）：取不到 = null。
     *
     * 走运行期 [FunctionTable] 数组读（`byFunctionIndex`），不碰 `.erbc` 惰性函数表；
     * 单下标读失败也只返回 null、不抛。帧名解析器只许走这条口，不许反射私有 `table`
     * （它已是 `view.functionTable` 的属性表达式、无 backing field，反射必然落空）。
     */
    fun functionNameAt(index: Int): String? = runCatching {
        table.byFunctionIndex(index)?.name
    }.getOrNull()

    /**
     * 当前**等待页**的来源函数键（BEGIN 状态机最近一次真正跑过的脚本函数）：无登记时 null。
     *
     * 为什么不能只用 [currentFunctionKey]：系统/输入等待点全都发生在 `vm.run` 返回之后，
     * VM 已把帧深收回 -1（`Vm.unwindScopes`），此刻 [currentFunctionKey] 按既有承诺给 null
     * —— 直接拿它做屏识别会把整局都归到「无函数」一组。本方法读的是 BEGIN 状态机在
     * `callScript` 真正跑过脚本函数之后登记在宿主上的那一格（[BeginHost.noteWaitPageProducer]），
     * 正是原版 `ProcessState.currentLine` 字段「不清空」形态的移植读数。
     *
     * 纯查询、零副作用：不推进状态机、不读写 `store`。有帧时消费方应优先用
     * [currentFunctionKey]（行级精度更高），无帧时再退到本方法。
     */
    fun currentPageFunctionKey(): String? = beginHost.waitPageProducerKey

    /**
     * 当前脚本行（FN-05）：`(源文件显示名, 0 基行号)`，**按需现算**。
     *
     * 不能只在 [executeStatementRaw] 里刷新：`_EVAL_*`、`_CALL` 这类降级指令不是语句 marker
     * （`_EVAL_STR` 里的 `UNICODE(...)` 前不会有 [StmtEnv]），所以取
     * `activeVm.currentFunctionIndex`（帧下标）+ `activeVm.lastPc` + `Program.lineOf` 三件套。
     * 调用频率 = 诊断路径（UNICODE 控制码告警）本身，热循环零成本。
     * 未注入 [sourceFileOf] / 无帧 / 行号未知 → null（原版 `getCurrentLine == null` 口径）。
     *
     * B6 FN-05 收口：缺省通道**不再**按 VM 的 `currentFunctionKey`（大写函数名）反查
     * `table.sourceFileOf`——事件成员与同文件被遮蔽重名定义在 Program 里的函数名是
     * `KEY#defIndex` 形（erbcc 切片签名），`FunctionTable` 键表存的是裸大写名，两形必不
     * 命中，事件成员帧的源文件曾恒 null。改走 [FunctionTable.sourceFileOfIndex]：帧下标
     * 直取 meta.position，绕开键表（事件成员帧 / 非事件帧 / 合成入口同判据）。
     * 显式注入的 [sourceFileOf] 仍按 key 调用（装置钉文件表的既有契约不变）。
     */
    private fun currentScriptLineNow(): Pair<String, Int>? {
        val key = activeVm.currentFunctionKey ?: return null
        val file = scriptFileOfIndex(activeVm.currentFunctionIndex, key) ?: return null
        val line = program.lineOf(activeVm.lastPc)
        if (line < 0) return null
        return file to line
    }

    /**
     * 函数键 + **帧下标** → 源文件显示名（[currentScriptLineNow]、[stampPosition] 与
     * [scriptFileOf] 共用的唯一判据）：显式注入的 [sourceFileOf] 优先（装置可直接钉文件表）；
     * 缺省从帧下标直取 meta.position（不持有侧车 fileByKey 表，也不经键表，见 B6 FN-05）。
     * 空串与 `·` 起头的合成入口 → null。
     *
     * 下标是**显式参数**而不是就地读 `activeVm.currentFunctionIndex`：跨帧查询（错误在
     * 内层帧抛出、在调用帧被捕获）时两者不同帧，拿当前帧下标配上别帧的 key 会查错文件。
     */
    private fun scriptFileOfIndex(index: Int, key: String): String? {
        val file = sourceFileOf?.invoke(key)
            ?: table.sourceFileOfIndex(index)
            ?: return null
        return if (file.isEmpty() || file.startsWith("·")) null else file
    }

    /**
     * 见 [com.kotera.port.core.code.VmHost.scriptFileOf]：VM 抛点自带的文件维度（MODERN-R8-A）。
     *
     * 判据与语句层逐字同源（[scriptFileOfIndex]）：注入通道按键查、缺省按帧下标直取
     * meta.position。默认宿主没有这条通道（缺省 null），本类是全工程唯一接线方。
     */
    override fun scriptFileOf(functionIndex: Int, functionKey: String): String? =
        scriptFileOfIndex(functionIndex, functionKey)

    /**
     * 当前脚本行的**身份位**（原版 `Process.getCurrentLine` 的对象身份）。
     *
     * 输入等待把它带进 [com.kotera.port.core.host.InputRequest.scriptLine]，控制台的
     * `newGeneration()`（EmueraConsole.cs:789-797）据此判断「脚本走到了另一行」。
     * 约定只用于**相等比较**：同一函数内的同一 pc 恒同值；换语句即变。
     * 返回值必须**非负** —— 消费侧以 `>= 0` 为「宿主已接线」的判据（负数会被
     * 当成缺省的未接线哨兵 `-1` 退回行水位，散策屏 `PRINTW` 插一行再回同一
     * `INPUTS` 时就会把整屏按钮的世代误推走，2026-11-01 玩家反馈「点情侣酒店
     * 后右侧选项全没」即此）。
     * 无帧 / pc 未知 → -1（控制台退回行水位近似）。
     *
     * **AUD-b5-linestamp（挖虫波 W9 判活）**：身份位改「函数键 → 单调 id」打包
     * （高 32 位 id / 低 32 位 pc，见 [LineIdentityIds]），恒非负。旧写法
     * `(key.hashCode().toLong() shl 32) xor pc` 把 JVM `String.hashCode` 的符号位带进来，
     * 负 hash 键（语料实测 `TITLE_MAIN` / `TESTLIFE` / `H_EVAL` 等约半数函数）的 token
     * 为负，被消费端 `scriptLine >= 0L` 的「已接线」哨兵吞掉 ⇒ 身份位静默退化成行水位。
     * 原版判据是行对象引用恒等；id 表按串内容分配，同 `hashCode` 的不同串也不会折叠。
     * 表挂 `store.aux`（铁律 4），随 VariableStore 重建。
     */
    private fun scriptLineTokenNow(): Long {
        val key = activeVm.currentFunctionKey ?: return -1L
        val pc = activeVm.lastPc
        if (pc < 0) return -1L
        return store.aux.slot(LINE_IDENTITY_SLOT) { LineIdentityIds() }.tokenOf(key, pc)
    }

    /** 语句执行裸路径（[executeStatement] 观测内衬所包的原有语义体）。 */
    private fun executeStatementRaw(stmt: Statement, env: StmtEnv): StmtOutcome =
        executeCore({ statementExecutor.execute(stmt, execContext) }, stmt.code, env)

    /**
     * 扁平通道裸路径（T2-64）：直读执行器。`op` 还原成 [FunctionCode] 供共用收尾
     * （流内 op 不可变，执行前后同值）。
     */
    private fun executeStatementFlatRaw(source: FlatStmtSource, index: Int, env: StmtEnv): StmtOutcome =
        executeCore(
            { statementExecutor.execute(source, index, execContext) },
            FunctionCode.entries[source.opAt(index)],
            env,
        )

    /**
     * 语句执行共用体（对象树 / 扁平两条裸路径共用；T2-64 波次 C 从 [executeStatementRaw] 抽出）：
     * `__CAN_SAVE__` 现读 → 执行（CodeEE/ExprEvalException 补位置章）→ LOADDATA/SAVEGAME 交接的
     * Unwind 分支 → [ExecResult] 到 [StmtOutcome] 映射。inline：lambda 装箱会落回每语句一次的
     * 热路径开销。
     */
    private inline fun executeCore(exec: () -> ExecResult, code: FunctionCode, env: StmtEnv): StmtOutcome {
        // ASYNC-A2 切场景代际边界：requestSceneChange() 在「场景切换完成后」置位，这里在每条
        // 语句体 exec() 之前一次性消费 —— 上一条语句已完整返回、下一条语句尚未执行，正是
        // 「场景真正切换完成之后、下一次语句执行之前」的语句边界；回调是纯旁路，不改变本语句语义。
        consumeSceneChangeBoundary()
        // `__CAN_SAVE__` 门的真值供给（FunctionIdentifier.cs:2969-2977 在 DoInstruction 时点
        // 读 `state.SystemState`）：逐语句现读系统状态的标志位，供 sem 的
        // SAVEGAME / LOADGAME 门（ExecContext.canSave 的 KDoc）。
        execContext.canSave = systemState.canSave
        val result = try {
            exec()
        } catch (e: CodeEE) {
            if (code != FunctionCode.THROW) throw stampPosition(e, env)
            // B24 重投链：THROW 命令的钩子分派（4.981 `Process.ScriptProc.cs:784-832` 同位体，
            // 原版位置 = runScriptProc 的语句分发层；本层即其移植同位）。返回 null = 打印后
            // 吞掉（BEFORE_* 帧内 THROW 的 break 语义），否则抛出返回的异常（YES 档 = 原样，
            // 与 bthook 保守形验收行为逐字同）。
            val thrown = throwCommandHook(e, env)
            if (thrown != null) throw thrown
            ExecResult.Normal
        } catch (e: ExprEvalException) {
            // 原版表达式错误本身就是 CodeEE（如 MultStrInt 的「负数(N)不能与字符串相乘」，
            // OperatorMethodManager.cs:99-101），由 Process 显示时携带当前行；移植侧
            // ExprEvalException 若裸穿，失败屏就没有「（函数 行N）」现场 —— 2026-10-25
            // 真机「负数(-16)不能与字符串相乘」启动失败无定位，就是这一处漏盖章。
            throw stampPosition(e.toCodeEE(), env)
        }
        // `LOADDATA` 成功 → `state.ClearFunctionList()`（Process.cs:1860）：
        // 整个函数栈立刻作废（含正在执行本语句的帧及其全部调用者），`begintype` 一并清空
        // （ProcessState.cs:215-216），`runScriptProc` 不再往下跑。等价出口是
        // [StmtOutcome.Unwind]（整栈丢弃）而不是 [StmtOutcome.Stop]（后者只弹一帧，
        // 调用方会继续执行 —— 那正是读档后"脚本还在跑"的错语义）。
        // 信号由 `FileSystemOps.loadData` 落袋（顺序照 `:1860` → `:1861`），一次性取走；
        // 失败路径在 [statementExecutor] 里已抛错，走不到这里。
        //
        // `SAVEGAME` / `LOADGAME` 同形：原版 `saveCurrentState(single: true)`
        // （FunctionIdentifier.cs:2978）把 state 换成 `Clone()` 出的新实例，而 Clone 不复制
        // functionList（ProcessState.cs:475-484 + :20）⇒ `ScriptEnd`（:34）立即为真，
        // 本次脚本运行同样到此结束。区别只有一条：Clone **原样复制** `begintype`
        // （ProcessState.cs:482），故这两条语句不清挂起 BEGIN（清空只属 ClearFunctionList，
        // ProcessState.cs:216）。
        if (isSaveLoadHandoffCode(code) &&
            SaveLoadHandoff.of(store)?.takeFunctionListCleared() == true
        ) {
            // ProcessState.cs:216 —— 只有 ClearFunctionList 清挂起 BEGIN
            // （原版 `begintype = BeginType.NULL`）。
            if (code == FunctionCode.LOADDATA) pendingBeginType = null
            return StmtOutcome.Unwind(0L)
        }
        return when (result) {
            ExecResult.Normal -> StmtOutcome.Normal
            is ExecResult.Quit -> {
                // QUIT 家族（QUIT / QUIT_AND_RESTART / FORCE_QUIT / FORCE_QUIT_AND_RESTART）：
                // 原版只置 ConsoleState.Quit、**不做 state.Return**（Process.cs:1307-1309 →
                // EmueraConsole.cs:733-735），行泵 `while (console.IsRunning && !state.ScriptEnd)`
                // （Process.cs:1081）当行执行完即退出、DoScript 收尾（Process.cs:438-460）⇒
                // 调用方与事件后续成员**整链停止**。故这里必须整栈丢弃（Unwind ≈ IsRunning=false），
                // 不能用 Stop：Stop 在 depth>0 时 leaveFrame 回调用方继续跑，那是 BEGIN/RETURN
                // 专用出口（对照 FunctionIdentifier.cs:2934 的 BEGIN 显式 state.Return(0L)）。
                // 2026-10-26 fixcore 审查 A2：嵌套 QUIT 原先只拆一帧、调用方继续执行。
                // LOADDATA 成功若走到这里，说明读档交接没有记账（生产
                // FileSystemOps.loadData 必记账，走的是上方 Unwind 分支）：
                // 原版语义是清函数栈而非退出，不计退出位（见 [quitRequested]）。
                if (code != FunctionCode.LOADDATA) quitRequested = true
                StmtOutcome.Unwind(0L)
            }
            is ExecResult.Begin -> {
                // ProcessState.SetBegin(keyword, force)（ProcessState.cs:135-167）：
                // 未知关键字在这里就报 CodeEE（原版在语句执行期抛，不等到函数结束）。
                // 挂起入口在**函数栈清空**当刻消费（ProcessState.cs:352-362）：嵌套调用里
                // 的 BEGIN 只结束当前帧、调用方继续跑，留到最外层脚本返回时由 BeginFlow 的
                // handler 立即转态（见 BeginFlow.beginAtScriptReturn 的 KDoc）。
                pendingBeginType = try {
                    BeginType.fromKeyword(result.target)
                } catch (e: CodeEE) {
                    throw stampPosition(e, env)
                }
                // 原版 `EmueraConsole.ResetStyle()`（EmueraConsole.cs:2838-2842）是 BEGIN 方法体的**第 3 句**
                // （FunctionIdentifier.cs:2930-2936，:2935；FORCE_BEGIN 同形 :2947-2953/:2952），
                // 且必须在 SetBegin 之后 —— 未知关键字抛错时原版不会走到复位（:2933-2935 的顺序）。
                // 复位集恰四项：前景/样式位/字体名/对齐；背景色与重绘态不在其中（:200/:455）。
                consoleBridge.resetStyle()
                StmtOutcome.Stop(0)
            }
            is ExecResult.Return -> StmtOutcome.Stop(result.value)
        }
    }

    /**
     * 让出边界读数转发（M10-RUNB · M10-AWAIT）：VM 主循环在每条语句派发后比较本值，变化即把
     * 死循环保护的段落计数归零（阈值与无让出行为不变）。计数源见
     * [com.kotera.port.core.sem.StatementExecutor.yieldBoundaryCount] 与
     * [com.kotera.port.core.code.VmHost.yieldBoundaryCount] 的 KDoc（spec: Process.cs:438-458、
     * `EmueraConsole.cs:849` → `Process.cs:487-491`）。
     */
    override fun yieldBoundaryCount(): Long = statementExecutor.yieldBoundaryCount

    /**
     * 装配转发：把同一让出信号注入宿主等待型方法（C 档 `CALLSHARP "ANDROID_UI"` 的
     * [com.kotera.port.core.fn.NativeUiMethod]），语义见 [StatementExecutor.noteYieldBoundary]。
     */
    fun noteYieldBoundary() = statementExecutor.noteYieldBoundary()

    /**
     * 宿主/脚本在**同一局内换地图/换场景真正切换完成之后**调用（ASYNC-A2）。
     *
     * 本方法只置一个一次性标志，**不立即回调、不阻塞、不加锁**：真正的
     * [BeginHost.onSceneChanged] 通知在随后第一条语句的执行边界（[executeCore] 顶部、
     * 语句体 `exec()` 执行前）发出，保证「场景已切换完成、下一条语句尚未执行」的时序，
     * 且不会在一条语句执行中途插入代际递增。若置位后 VM 停在输入等待、暂无下一条语句，
     * 通知顺延到恢复执行的第一条语句 —— 仍满足「下一次语句执行之前」。
     *
     * **唯一扣扳机入口（ASYNC-A2 追问闭环）**：core-vm **不做自动场景检测**。语料取证
     * （kotera-画蛇添足版 kotera4.980，3818 个 ERB）表明：① `CLEARBGIMAGE`/`CLEARBG`/`SETBGIMAGE`/
     * `REMOVEBGIMAGE`/`BGIMAGE` 指令族**零命中**；② `現在位置` 是逐角色 CFLAG（玩家
     * `CFLAG:MASTER:現在位置` 真赋值约 160 处，混入工作开始结束/睡眠起床/约会/宴会/DLC 地图
     * 重映射/踢出等非切场景传送），`MAIN_MAP` 仅地区号且含调试测试与存档恢复写入，均非可靠单一
     * 信号；③ `@CHARA_MOVEMENT` 是时间推进时遍历全部角色的模拟 tick（MOVEMENT.ERB:7，FOR 循环
     * 调十余个 NPC 例程），`@MOVEMENT共通処理`/`@強制移動`/`@同行処理` 等多为 NPC 洗澡/清理/跟随，
     * 不存在「所有玩家地图移动必经且语义=玩家切场景完成」的公共标签。故本方法只能由**宿主/Mod 在
     * 确认同一局内换地图/换场景真正完成后显式调用**；app 侧公开出口为 `GameHost.notifySceneChanged()`
     * （经 `ConsoleBeginHost.onSceneChangedHook` 回到本 VM 语句边界）。宿主/Mod 若自有更精确的切换
     * 信号，也应只调本入口，不要在一条语句执行中途直接改代际。
     *
     * 语义边界：**不含**读档（读档走 BeginFlow 的 [BeginHost.onSaveLoaded]）与新游戏开局
     * （[BeginHost.onNewGameStarted]），三条通道互不串。重复调用在同一次切换内只生效一次
     * （布尔标志一次性消费）；多次真实切换各自在下次语句边界触发一次。
     *
     * 线程口径：预期 VM 线程调用（与语句执行同线程）；字段 @Volatile 保证可见性，
     * 但不保证多线程并发调用的严格顺序 —— 生产路径只在 VM 线程触发。
     */
    fun requestSceneChange() {
        sceneChangePending = true
    }

    /**
     * 语句边界消费切场景请求（ASYNC-A2）：标志一次性取走，避免同一次切换在每条语句上重复触发。
     * 回调经 [beginHost] 旁路发出，异常吞在本层（与 BeginFlow 的 onSaveLoaded/onNewGameStarted
     * 通知同口径），绝不影响语句执行语义。
     */
    private fun consumeSceneChangeBoundary() {
        if (!sceneChangePending) return
        sceneChangePending = false
        runCatching { beginHost.onSceneChanged() }
    }

    /** 见 [VmHost.askInfiniteLoop]；宿主回调缺席或抛异常时一律按「没有可用 UI」走。 */
    override fun askInfiniteLoop(alert: InfiniteLoopAlert): InfiniteLoopAnswer =
        infiniteLoopPrompt?.let { runCatching { it(alert) }.getOrNull() } ?: InfiniteLoopAnswer.NoUi

    /**
     * 见 [VmHost.askDeviceBudgetContinue]：与墙钟告警**同一条弹框通道**
     * （[infiniteLoopPrompt]，不另造第二张框），区别只在答「继续」时多落一条
     * `loopguard.device_budget_continue` 轨迹行。
     *
     * 缺省（[infiniteLoopPrompt] 为 null = 装置 / headless）返回
     * [InfiniteLoopAnswer.NoUi]，由 VM 走既有可诊断中止 —— 与 [askInfiniteLoop] 的
     * 缺省口径同源，不在这一维引入「没有 UI 也自动继续」的新行为。
     */
    override fun askDeviceBudgetContinue(
        alert: InfiniteLoopAlert,
        steps: Long,
        budget: Long,
        nextBudget: Long,
    ): InfiniteLoopAnswer {
        val answer = infiniteLoopPrompt?.let { runCatching { it(alert) }.getOrNull() }
            ?: InfiniteLoopAnswer.NoUi
        if (answer == InfiniteLoopAnswer.Continue) {
            runCatching {
                loopGuardTrace?.invoke(
                    "loopguard.device_budget_continue steps=$steps budget=$budget next=$nextBudget",
                )
            }
        }
        return answer
    }

    /**
     * 见 [VmHost.loopAlertEscalated]：玩家答「继续」后阈值翻倍的留痕。
     *
     * 落 `loopalert.escalate base=<原始阈值> eff=<新生效阈值> nth=<下一问序号>`，走与
     * `loopguard.device_budget_continue` **同一条** trace 通道（`loopGuardTrace`，
     * 生产 = app `LoadTrace.mark`）。这份台账是「同一段到底问了几次」的唯一事后证据：
     * 没有它，`elapsedMs` 很大的现场分不清「一次跑了 6 分钟」与「问过一次又跑 6 分钟」。
     *
     * 只写取证：回调缺席 / 抛错一律吞掉（写轨迹失败不该反过来把这一局打死）。
     */
    override fun loopAlertEscalated(baseMs: Long, effectiveMs: Long, nth: Int) {
        runCatching {
            loopGuardTrace?.invoke("loopalert.escalate base=$baseMs eff=$effectiveMs nth=$nth")
        }
    }

    /** 见 [VmHost.loopGuardBackgroundMs]：宿主后台记账的原样读数（缺席 ⇒ 0）。 */
    override fun loopGuardBackgroundMs(): Long =
        backgroundMsProvider?.let { runCatching { it() }.getOrNull() } ?: 0L

    /**
     * 见 [VmHost.loopGuardProgressStamp]：死循环「无进展」判据的进展信号 =
     * [LineBufferConsoleSink.revision]（屏上可见变更的累计计数，自增点 = appendGroup /
     * deleteLine，见该类 KDoc）。真计数只存在于这个 sink：core 层纯 JVM，渲染侧看不到
     * 「屏上长没长行」，只能经 [VmHost] 边界把行数注回 VM（QB-A3，2026-11-25）。
     *
     * 宿主未接该 sink（无头装置、假 sink、`consoleSink = null`）⇒ 恒 0 ⇒ 判据退化为
     * 升级前的段落墙钟口径 = 官方同形（1.824 `Process.cs:495-499` 只看段落墙钟，
     * 4.981 skia `Process.cs:494-496` 同），保护不因此消失，只是失去「有进展免问」豁免。
     */
    override fun loopGuardProgressStamp(): Long =
        (consoleSink as? LineBufferConsoleSink)?.revision ?: 0L

    /**
     * 见 [VmHost.infiniteLoopSourceName]：取当前语句的源文件显示名。
     *
     * 当前帧就是 VM 问这一句时正在跑的函数（[functionKey] 与 `activeVm.currentFunctionKey`
     * 同源），所以直接用 [currentScriptLineNow] 的 `文件:行号` 拆出文件名，不另按 key 查表；
     * `.erbc` / 内存编译没有 position（文件名以 `·` 开头的合成键）时返回 null，
     * 让 VM 按原版无前缀口径回落函数名。
     */
    override fun infiniteLoopSourceName(functionKey: String?): String? {
        if (functionKey == null) return null
        return currentScriptLineNow()?.first?.takeUnless { it.startsWith("·") }
    }

    /**
     * 长页自救口（宿主钩子）：VM 指令循环每 ≈30 ms 调一次，宿主用它在**一页还没算完**的时候
     * 回收可重解的图、并把「这一页已经跑了 N 秒、卡在哪支函数」钉进运行轨迹。
     *
     * 为什么挂在运行期而不是等待点：等待点（[com.kotera.port.core.proc.QueueInputSink.onTurnReady]）
     * 是「页尾」，而玩家报的卡死正是页尾迟迟不来（收件箱 0.2.34 的 `turn 58515ms`）。
     * null = 不挂钩（裸装置 / 测试），VM 那一侧是空实现，一条语句都不多跑。
     *
     * 线程与安全点：只在 VM 线程、两条语句之间触发（检查点在取指之前，语句体不会被截断）。
     * 实现方**不得抛出** —— 抛出会被 VM 当成语句异常收口成脚本终局，所以本类把宿主回调
     * 整段 `runCatching` 兜住：自救动作失败不该反过来把这一局打死。
     */
    @Volatile
    var onPressureCheckpoint: (() -> Unit)? = null

    /** 见 [VmHost.pressureCheckpoint]；读一次 [onPressureCheckpoint] 的 @Volatile 引用后调用。 */
    override fun pressureCheckpoint() {
        val hook = onPressureCheckpoint ?: return
        runCatching(hook)
    }

    // ------------------------------------------------------------------
    // 后台暂停闸（跨线程）
    // ------------------------------------------------------------------

    /**
     * 暂停位：宿主线程经 [setBackgroundPaused] 写、VM 线程在主语句循环读（[backgroundPaused]）。
     * `@Volatile` 单写多读（ADR-003 单线程 VM；暂停是宿主线程唯一允许的跨线程写入）。
     */
    @Volatile
    private var backgroundPausedFlag = false

    /** 暂停等待的监视器：恢复时 `signalAll` 立即唤醒，不必等满 250 ms 轮询。 */
    private val pauseLock = java.util.concurrent.locks.ReentrantLock()

    /** 与 [pauseLock] 配对：暂停位由 true 变 false 时唤醒 VM 线程。 */
    private val resumeSignal = pauseLock.newCondition()

    /**
     * 后台暂停（跨线程，任意线程可调，幂等）：true 后 VM 在**下一条语句执行前**阻塞，
     * false 立即唤醒并继续。暂停不消耗步数、不改变执行顺序、不推进任何计时。
     */
    fun setBackgroundPaused(paused: Boolean) {
        pauseLock.lock()
        try {
            backgroundPausedFlag = paused
            if (!paused) resumeSignal.signalAll()
        } finally {
            pauseLock.unlock()
        }
        // 解冻只放行**已停住**的边界暂停（含断点/单步停住的那一档），不撤销尚未消费的
        // 调试请求：`GameSession.close` 只走这条路，若 VM 正停在调试器断点上而这里不放行，
        // close 的 join 会一直等下去；而「取消请求」是 [resume] 的语义，别在解冻里顺手做掉。
        if (!paused) pauseCtl.release()
    }

    /** 见 [com.kotera.port.core.code.VmHost.backgroundPaused]。 */
    override fun backgroundPaused(): Boolean = backgroundPausedFlag

    /**
     * 见 [com.kotera.port.core.code.VmHost.consumeDebugPausedNanos]：取走并清零
     * [debugPausedNanos]，VM 主循环据此平移段落墙钟起点。
     */
    override fun consumeDebugPausedNanos(): Long {
        val n = debugPausedNanos
        debugPausedNanos = 0L
        return n
    }

    /**
     * 见 [com.kotera.port.core.code.VmHost.parkAtStatementBoundary]：后台冻结在这里**真的**
     * 停住之后才发布 [PauseState]（reason = [PauseReason.HOST_REQUEST]），宿主
     * `awaitPaused` 才可能返回 —— 这就是「暂停请求」与「暂停确认」的分界点。
     *
     * 恢复走 [resume]（同时清冻结位）或 `setBackgroundPaused(false)`；两者都会 signal。
     * 等待期间被 interrupt（`GameHost.close`）时**保留中断位**返回，VM 的暂停分支下一行
     * 就会看到它并走 `shutdownInterruptedAt` —— close 不必等满一次超时。
     */
    override fun parkAtStatementBoundary(pc: Int) {
        val site = siteOf(pc, activeVm.currentFunctionIndex, activeVm.currentFunctionKey)
        // 冻结位在这两条指令之间可能已被 `setBackgroundPaused(false)` 清掉：夹一个前置条件，
        // 让「宿主已解冻」与「落停」互斥（否则会停在一次永不重来的 resume 上）。
        pauseCtl.park(PauseReason.HOST_REQUEST, pc, site) { backgroundPausedFlag }
    }

    /**
     * 见 [com.kotera.port.core.code.VmHost.awaitResume]：暂停期间以 250 ms 超时轮询，
     * 线程被 interrupt（`GameHost.close`）或暂停位被清（含 `GameSession.close` 的放行）
     * 时立即返回；返回时**保留中断位**，由 VM 侧决定退出本次 run。
     */
    override fun awaitResume() {
        while (backgroundPausedFlag) {
            if (Thread.currentThread().isInterrupted) return
            pauseLock.lock()
            try {
                // 走进锁前暂停位可能已被清（setBackgroundPaused 的 signal 丢失窗口）⇒ 重查。
                if (backgroundPausedFlag) {
                    resumeSignal.await(250L, java.util.concurrent.TimeUnit.MILLISECONDS)
                }
            } catch (_: InterruptedException) {
                // 恢复中断位再返回：VM 循环看到它即退出，close 不必等满一次超时。
                Thread.currentThread().interrupt()
                return
            } finally {
                pauseLock.unlock()
            }
        }
    }

    // ------------------------------------------------------------------
    // 调试原语（DEBUG-API v1：语句前闸 / 暂停握手 / 实时帧栈 / 局部变量 / trace / 能力位）
    // ------------------------------------------------------------------

    /** 暂停握手的状态机（只做并发语义，不碰 VM 内部；见其 KDoc）。 */
    private val pauseCtl = DebugPauseController()

    /**
     * 调试钩子的**合并槽**（null = 生产缺省 = 一条语句只多一次 @Volatile 引用读）。
     *
     * 为什么合并成一个字段而不是两个：`executeStatement` 是 VM 最热的钩子（每条真实语句
     * 一次），两个独立 @Volatile 字段就是两次跨核可见性读；合成一个不可变壳之后，
     * 热路径只有一次读 + 一次空判。装拆钩子（宿主线程）重建整个壳，@Volatile 单写多读
     * （ADR-003 单线程 VM）：并发装拆只会让某一条语句看见旧壳或新壳，不会看见半个壳。
     */
    @Volatile
    private var debugTap: DebugTap? = null

    /** [debugTap] 的不可变内容（拆装时整体替换，不做原地改写）。 */
    private class DebugTap(val before: BeforeStatementProbe?, val sink: TraceSink?)

    /** trace 发号器（VM 线程单写；1 起）。 */
    private var traceSeq: Long = 0L

    /** 上一次打过 trace 的回合号（-1 = 还没发过；用来在回合切换时补一条 [TurnTrace]）。 */
    private var tracedTurn: Long = -1L

    /**
     * 语句执行**前**的边界探针（DEBUG-API v1 第 1 项）：非 null 时每条真实语句执行前
     * 同步回调一次，返回 true 就在**这条语句执行之前**停住。
     *
     * **null = 生产缺省 = 零行为**：`executeStatement` 只多一次 [debugTap] 的 @Volatile 读，
     * 不取时钟、不建 [StatementBoundary]、不进 try/catch。
     */
    var beforeStatementProbe: BeforeStatementProbe?
        get() = debugTap?.before
        set(value) {
            debugTap = combineTap(value, debugTap?.sink)
        }

    /**
     * 结构化 trace 出口（DEBUG-API v1 第 6 项）。**VM 线程同步调用**，引擎不缓冲、
     * 不丢事件、不做背压：sink 慢就等于 VM 慢（宿主责任）。
     *
     * null = 零行为（与 [beforeStatementProbe] 同一条守卫）。
     *
     * 赋值非 null 时**自动串上**变量写通道（[attachVarWriteTrace]，幂等）—— 宿主只设
     * sink 就能收到 [VarWriteTrace]，不必记得额外调一次；赋 null 时自动卸掉包装、
     * 恢复宿主原来的 `writeProbe`。手动 [attachVarWriteTrace] / [detachVarWriteTrace]
     * 仍是可用的低级入口，重复接管不会二次包装（那样会一条写发两个事件）。
     */
    var traceSink: TraceSink?
        get() = debugTap?.sink
        set(value) {
            debugTap = combineTap(debugTap?.before, value)
            if (value == null) detachVarWriteTrace() else attachVarWriteTrace()
        }

    private fun combineTap(before: BeforeStatementProbe?, sink: TraceSink?): DebugTap? =
        if (before == null && sink == null) null else DebugTap(before, sink)

    /**
     * 当前暂停状态（DEBUG-API v1 第 2 项）。[PauseState.paused] 为 true **只在 VM 真的
     * 停在语句边界之后**成立，不是「请求已受理」。
     */
    fun pauseState(): PauseState = pauseCtl.pauseState()

    /**
     * 阻塞到真正 parked 或超时（[timeoutMs] = 0 时只做一次快照读）。超时返回 null。
     *
     * 走条件变量唤醒（park 那一刻 `signalAll`），不是 250 ms 轮询。
     */
    fun awaitPaused(timeoutMs: Long): PauseState? = pauseCtl.awaitPaused(timeoutMs)

    /**
     * 恢复执行（DEBUG-API v1 第 2 项）：清后台冻结位 + 放行边界暂停，幂等。
     *
     * 恢复后 [pauseState] 的 `paused` = false，`generation` **不再变**；下一次真正 parked
     * 才 +1（宿主据此丢弃排队里的过期事件）。
     */
    fun resume() {
        // 两条语义分开：解冻（release）只唤醒已停住的 park，不动待办请求；显式 resume
        // 还要撤销尚未消费的请求并推进恢复代数（见 DebugPauseController 的 release/resume）。
        setBackgroundPaused(false)
        pauseCtl.resume()
    }

    /**
     * 请求「下一个语句边界停住」（调试器的暂停键 / 单步落点）。
     *
     * 与 [setBackgroundPaused] 的区别：那条是持久的冻结位（切后台），本条是**一次性**请求，
     * 被边界消费一次即失效；[resume] 同样能放行。
     */
    fun requestPause(reason: PauseReason = PauseReason.BREAKPOINT) {
        pauseCtl.request(reason)
    }

    /** 撤销尚未消费的 [requestPause]（已停住的暂停不受影响，要用 [resume] 放行）。 */
    fun clearPauseRequest() {
        pauseCtl.request(null)
    }

    /**
     * 当前引擎支持的能力位（DEBUG-API v1 第 7 项）。
     *
     * 只用来禁用宿主 UI 入口，**不改变引擎语义**：调用不支持的能力一律给明确错误码
     * （见 [DebugErrorCode]），不静默 no-op。
     */
    fun debugCapabilities(): DebugCapabilities = DebugCapabilities(
        apiVersion = DEBUG_API_VERSION,
        beforeStatement = true,
        pauseAck = true,
        liveFrames = true,
        locals = true,
        trace = true,
        sourceMap = true,
    )

    /**
     * 实时帧栈只读快照（DEBUG-API v1 第 3 项）：**最外层在前**（`index == 0`）。
     *
     * 只在 paused 时有效；非暂停返回空表（不抛）。帧数上限 [MAX_LIVE_FRAMES]：超出时保留
     * **最内**的那几帧（排除故障时最有用的是靠顶的那段），[FrameView.index] 仍是真实的下标。
     *
     * 只读：逐帧读函数键（O(depth)）与两个 pc，不遍历任何变量表、不改 VM 状态。
     * 字段读不出一律降级成 null / -1（不抛）。
     *
     * 采集前后各取一次 [pauseState]：代数变化（宿主在采集期间 resume 并重新落停）就丢弃
     * 整份返回空表；成功时返回**不可修改**列表，宿主拿到的是快照而不是内部帧栈。
     */
    fun frames(): List<FrameView> {
        // 停住的 pc 以 [PauseState] 为准：断点/单步是「在目标语句**执行前**停住」，
        // 这时 `activeVm.lastPc` 还指着上一条语句，拿它当顶帧 pc 会让宿主高亮偏一条。
        val before = pauseCtl.pauseState()
        if (!before.paused) return emptyList()
        val out = collectFrames(before)
        // 采集期间宿主可能已 resume 并在下一条语句重新落停：代数变了（或已不在暂停态）
        // 就整份丢弃 —— 混着两代的帧栈比空表更误导。
        val after = pauseCtl.pauseState()
        if (!after.paused || after.generation != before.generation) return emptyList()
        return out.toList()
    }

    /** [frames] 的采集本体（调用方已确认暂停态；返回新列表，出包前再复核一代）。 */
    private fun collectFrames(state: PauseState): List<FrameView> {
        val depth = store.callDepth()
        if (depth <= 0) return emptyList()
        val keys = runCatching { store.frameKeys() }.getOrDefault(emptyList())
        val from = maxOf(0, depth - MAX_LIVE_FRAMES)
        val top = depth - 1
        val topPc = if (state.pc >= 0) state.pc else activeVm.lastPc
        val out = ArrayList<FrameView>(depth - from)
        for (i in from..top) {
            val key = keys.getOrNull(i)
            val pc = if (i == top) topPc else callSitePcAt(i + 1)
            val callPc = callSitePcAt(i)
            out += FrameView(
                index = i,
                function = functionNameOfKey(key),
                pc = pc,
                line = lineOfPc(pc),
                callSitePc = callPc,
                callSiteLine = lineOfPc(callPc),
            )
        }
        return out
    }

    /**
     * 某帧局部变量的**名册页**（DEBUG-API v1 第 5 项）。
     *
     * 只在 paused 时有效；非暂停返回 `error = E_NOT_PAUSED` 的空页（**不要**读成「这一帧
     * 没有变量」）。分页与硬上限由 [VariableStore.localPage] 负责，本方法只做暂停闸。
     */
    fun locals(frameIndex: Int, offset: Int, limit: Int): LocalPage {
        if (!pauseCtl.isPaused) {
            return LocalPage(frameIndex, offset, limit, 0, emptyList(), DebugErrorCode.NOT_PAUSED)
        }
        // generation = 本次落停的代数：同一暂停里翻多页复用变量名册，下一次落停自动重算。
        return runCatching { store.localPage(frameIndex, offset, limit, pauseCtl.pauseState().generation) }.getOrElse {
            LocalPage(frameIndex, offset, limit, 0, emptyList(), DebugErrorCode.UNSUPPORTED)
        }
    }

    /** 某帧某个局部变量的元素页（[locals] 的取值面；非暂停给 `E_NOT_PAUSED`）。 */
    fun localElements(frameIndex: Int, name: String, offset: Int, limit: Int): LocalElemPage {
        if (!pauseCtl.isPaused) {
            return LocalElemPage(offset, 0, null, null, null, DebugErrorCode.NOT_PAUSED)
        }
        return runCatching { store.localElements(frameIndex, name, offset, limit) }.getOrElse {
            LocalElemPage(offset, 0, null, null, null, DebugErrorCode.UNSUPPORTED)
        }
    }

    /**
     * 统一的不可变错误快照（DEBUG-API v1 的 P2 第 8 项）：CodeEE 与运行时异常**同一形状**。
     *
     * 位置链复用 [erbFrameStack]（异常离栈镜像）—— **不含任何变量取值**，只留函数名/行/pc；
     * message 只取首行（多行堆栈说明不进快照，宿主自己按需展开）。
     */
    fun errorSnapshot(error: Throwable): ErrorSnapshot {
        // erbFrameStack 是「最内帧在前」；FrameView 的口径是「最外层在前」⇒ 这里翻一次，
        // 宿主两套读数（实时帧栈 / 错误快照）的行序永远一致。
        val chain = runCatching { erbFrameStack() }.getOrDefault(emptyList())
        val top = chain.firstOrNull()
        val code = error as? CodeEE
        // 文件维度优先取异常自带的抛点文件（MODERN-R8-A 起 VM/语句层都会盖章）；没有时按
        // 最内帧下标回退（与 `scriptFileOf` 同一判据，天然过滤空串与 `·` 合成入口）。
        val file = code?.scriptFile?.takeIf { it.isNotEmpty() }
            ?: top?.let { scriptFileOfIndex(it.functionIndex, it.function ?: "") }
        val site = when {
            top != null -> SourceSite(
                file = file,
                line = top.line,
                function = top.function,
                pc = top.pc,
            )
            // 无异常离栈镜像（非 VM 线程 / 已回卷）但 CodeEE 自带位置：不能因为没帧就丢掉位置。
            code != null && (code.funcName != null || code.line >= 0 || code.pc >= 0 || file != null) ->
                SourceSite(
                    file = file,
                    line = code.line,
                    function = code.funcName,
                    pc = code.pc,
                )
            else -> null
        }
        return ErrorSnapshot(
            code = errorCodeOf(error),
            message = firstLine(error.message ?: error::class.simpleName.orEmpty()),
            site = site,
            frames = chain.asReversed().mapIndexed { i, f ->
                FrameView(
                    index = i,
                    function = f.function,
                    pc = f.pc,
                    line = f.line,
                    callSitePc = f.callSitePc,
                    callSiteLine = f.callSiteLine,
                )
            },
            turnId = inputSink.turnId(),
        )
    }

    private fun firstLine(text: String): String {
        val cut = text.indexOf('\n')
        return if (cut < 0) text else text.substring(0, cut)
    }

    /**
     * 语句边界闸：先消费一次性暂停请求，再跑 [BeforeStatementProbe]；命中就 park。
     *
     * 顺序刻意是「请求优先、探针后置」：`requestPause` 是宿主显式意图（暂停键 / 单步），
     * 不该因为探针恰好返回 false 而被吞掉。
     *
     * **恢复竞态（P0-A）**：登记时记下的恢复代数经 [DebugPauseController.PendingPause.epoch]
     * 传进 [DebugPauseController.park]；探针在跑之前先取一次 [DebugPauseController.currentEpoch]，
     * 用作断点（无显式请求）的期望代数。宿主在「取走请求 / 跑探针」到「真正 park」之间 resume
     * 过，代数就前进，park 判为过期直接返回 —— 不再停在一条永远不会再来的 resume 上。
     *
     * **计时补偿（P0-B）**：各语句 park 的墙钟时长累加进 [debugPausedNanos]，由 VM 主循环
     * 平移段落墙钟起点，避免断点/单步停住的时长被 `maxRunMillis` / 死循环闸误计。
     */
    private fun gateBeforeStatement(tap: DebugTap?, env: StmtEnv) {
        val epochAtGate = pauseCtl.currentEpoch()
        val pend = pauseCtl.takePending()
        var reason = pend?.reason
        val before = tap?.before
        if (before != null) {
            val idx = activeVm.currentFunctionIndex
            val boundary = StatementBoundary(
                pc = env.pc,
                functionIndex = idx,
                function = env.functionName,
                depth = maxOf(scopeDepth - 1, 0),
                line = env.line,
            )
            // 探针抛错按「不暂停」吞掉（观测口故障不得反噬执行流，同 StatementProbe 吞口）。
            val want = runCatching { before.beforeStatement(boundary) }.getOrDefault(false)
            if (want && reason == null) reason = PauseReason.BREAKPOINT
        }
        val why = reason ?: return
        // 显式请求用它登记时的代数；断点（无请求）用闸入口的代数。两者都随 resume 前进而失效。
        val expected = pend?.epoch ?: epochAtGate
        val site = siteOf(env.pc, activeVm.currentFunctionIndex, env.functionKey)
        val pauseStartNs = System.nanoTime()
        val resumed = pauseCtl.park(why, env.pc, site, expected)
        // VM 线程单写：累计本语句的停顿，交给 VM 主循环平移墙钟段落起点（见调用点）。
        val pausedNs = System.nanoTime() - pauseStartNs
        if (pausedNs > 0L) debugPausedNanos += pausedNs
        if (resumed) return
        // park 期间被中断（宿主 close / 会话拆解）：走与 VM 暂停分支同一条出口，
        // 让 close 的 join 不必等这一局跑完（消息逐字同 Vm.shutdownInterruptedAt）。
        throw CodeEE(
            "执行被中断（宿主正在关闭）",
            env.functionName,
            env.line,
            env.pc,
            scriptFile = site.file,
        )
    }

    /** 语句 trace（执行后回调，成功/失败都发；[error] 非 null 时另发一条 [ErrorTrace]）。 */
    private fun traceStatement(tap: DebugTap, env: StmtEnv, outcome: StmtOutcome?, error: Throwable?) {
        val sink = tap.sink ?: return
        val turn = inputSink.turnId()
        traceTurnBoundary(sink, turn)
        val idx = activeVm.currentFunctionIndex
        val site = siteOf(env.pc, idx, env.functionKey)
        val depth = maxOf(scopeDepth - 1, 0)
        if (error != null) {
            emitTrace(
                sink,
                ErrorTrace(
                    seq = nextTraceSeq(),
                    turnId = turn,
                    site = site,
                    pc = env.pc,
                    function = env.functionName,
                    depth = depth,
                    code = errorCodeOf(error),
                    message = firstLine(error.message ?: error::class.simpleName.orEmpty()),
                ),
            )
        }
        emitTrace(
            sink,
            StatementTrace(
                seq = nextTraceSeq(),
                turnId = turn,
                site = site,
                pc = env.pc,
                function = env.functionName,
                depth = depth,
                line = env.line,
                outcome = outcomeName(outcome, error),
            ),
        )
    }

    /**
     * 帧进出 trace（与 [functionProbe] 同一点，各自独立守卫）。
     *
     * [depth] 是**本帧**的 0 基帧深度，进入/退出两个事件必须同值才能配对：进入点
     * （[onFunctionEnter]）在 `scopeDepth++` 之后调，缺省式 `scopeDepth - 1` 即本帧深度；
     * 退出点（[onFunctionExit]）在 `scopeDepth--` **之前**取好本帧深度再传进来，
     * 否则嵌套帧退出比进入少 1（旧实现就是先减再算，调试器里进出事件对不上）。
     */
    private fun traceFunction(
        funcIndex: Int,
        meta: FuncMeta?,
        enter: Boolean,
        depth: Int = maxOf(scopeDepth - 1, 0),
    ) {
        val sink = debugTap?.sink ?: return
        val turn = inputSink.turnId()
        traceTurnBoundary(sink, turn)
        val key = meta?.key ?: activeVm.currentFunctionKey
        val pc = if (enter) activeVm.lastCallPc else activeVm.lastPc
        emitTrace(
            sink,
            FunctionTrace(
                seq = nextTraceSeq(),
                turnId = turn,
                site = siteOf(pc, funcIndex, key),
                pc = pc,
                function = meta?.name ?: key,
                depth = depth,
                functionIndex = funcIndex,
                enter = enter,
            ),
        )
    }

    /** 回合切换的补发：引擎不另设回合点，靠「下一条语句看到的 turnId 变了」判定。 */
    private fun traceTurnBoundary(sink: TraceSink, turn: Long) {
        val prev = tracedTurn
        if (turn == prev) return
        tracedTurn = turn
        emitTrace(sink, TurnTrace(seq = nextTraceSeq(), turnId = turn, previousTurnId = prev, wallMs = 0L))
    }

    private fun emitTrace(sink: TraceSink, event: TraceEvent) {
        runCatching { sink.onTrace(event) }
    }

    /**
     * 把变量写事件接进 trace 总线（DEBUG-API v1 第 6 项 · `VarWrite`）。
     *
     * 为什么不是引擎在写入口直接调 sink：`VariableStore.writeProbe` 是**既有**的写观测
     * 单槽（宿主 `log` 已经在用），引擎再抢一个槽就会把宿主的既有能力顶掉。这里改成
     * **串联**：本方法把总线包装成一个 [VarWriteProbe] 挂在原探针外层，卸载时原样换回。
     *
     * 代价只在挂了 trace 时：每次写多读一次旧值（[readOldValue]，失败 = null）+ 一次
     * `toString`。没挂 trace 时写入口一条语句都没变。
     *
     * 幂等：重复调用不会叠加包装。
     */
    fun attachVarWriteTrace() {
        if (varWriteTap != null) return
        val prev = store.writeProbe
        val tap = VarWriteTap(prev)
        varWriteTap = tap
        store.writeProbe = tap
    }

    /** 卸掉 [attachVarWriteTrace] 的包装，恢复宿主原来的探针（没挂过 / 已被别人换掉 = 空操作）。 */
    fun detachVarWriteTrace() {
        val tap = varWriteTap ?: return
        varWriteTap = null
        // 同一性判定：挂上之后宿主若自己换了 writeProbe，这里不许把别人的槽顶回旧值。
        if (store.writeProbe === tap) store.writeProbe = tap.prev
    }

    /** [attachVarWriteTrace] 装的包装探针（prev = 宿主原有探针，卸载时恢复）。 */
    private var varWriteTap: VarWriteTap? = null

    private inner class VarWriteTap(val prev: VarWriteProbe?) : VarWriteProbe {

        override fun watches(name: String): Boolean = true

        override fun onWriteInt(name: String, indices: LongArray, value: Long) {
            chainPrev(name) { it.onWriteInt(name, indices, value) }
            val old = runCatching { store.readInt(name, indices) }.getOrNull()?.toString()
            emitVarWrite(name, indices, old, value.toString())
        }

        override fun onWriteStr(name: String, indices: LongArray, value: String) {
            chainPrev(name) { it.onWriteStr(name, indices, value) }
            val old = runCatching { store.readStr(name, indices) }.getOrNull()
            emitVarWrite(name, indices, old, value)
        }

        override fun onWriteFloat(name: String, indices: LongArray, value: Double) {
            chainPrev(name) { it.onWriteFloat(name, indices, value) }
            val old = runCatching { store.readFloat(name, indices) }.getOrNull()?.let(DotNetDoubleFormat::format)
            emitVarWrite(name, indices, old, DotNetDoubleFormat.format(value))
        }

        /** 原探针只在 `watches(name)` 为真时回调（它自己的契约），异常照旧吞掉。 */
        private inline fun chainPrev(name: String, call: (VarWriteProbe) -> Unit) {
            val p = prev ?: return
            runCatching { if (p.watches(name)) call(p) }
        }

        private fun emitVarWrite(name: String, indices: LongArray, old: String?, new: String) {
            val sink = debugTap?.sink ?: return
            val turn = inputSink.turnId()
            traceTurnBoundary(sink, turn)
            val pc = activeVm.lastPc
            val key = activeVm.currentFunctionKey
            emitTrace(
                sink,
                VarWriteTrace(
                    seq = nextTraceSeq(),
                    turnId = turn,
                    site = siteOf(pc, activeVm.currentFunctionIndex, key),
                    pc = pc,
                    function = functionNameOfKey(key),
                    depth = maxOf(scopeDepth - 1, 0),
                    name = name,
                    // 标量写（空下标）按 KDoc/契约给 null，不拿空数组冒充「零维」。
                    indices = indices.takeIf { it.isNotEmpty() }?.copyOf(),
                    old = boundValue(old),
                    new = boundValue(new),
                ),
            )
        }
    }

    /** 单值字符串截断（[VarWriteTrace.MAX_VALUE_CHARS]）；null 原样。 */
    private fun boundValue(text: String?): String? {
        if (text == null || text.length <= VarWriteTrace.MAX_VALUE_CHARS) return text
        return text.take(VarWriteTrace.MAX_VALUE_CHARS) + "…"
    }

    private fun nextTraceSeq(): Long {
        traceSeq += 1L
        return traceSeq
    }

    private fun outcomeName(outcome: StmtOutcome?, error: Throwable?): String {
        if (error != null) return "ERROR"
        return when (outcome) {
            StmtOutcome.Normal -> "Normal"
            is StmtOutcome.Transfer -> "Transfer"
            is StmtOutcome.Stop -> "Stop"
            is StmtOutcome.Unwind -> "Unwind"
            null -> "ERROR"
        }
    }

    /**
     * 异常 → 稳定错误码（[ErrorSnapshot.code] 与 [ErrorTrace.code] 的唯一映射点）。
     *
     * 只按异常家族分叉，**不按 message 做语义推断**（唯一例外是步数上限：那条也抛 CodeEE，
     * 但宿主需要把「疑似死循环」与「脚本自己 `THROW`」分开显示，判据是原版那条文案前缀）。
     */
    private fun errorCodeOf(error: Throwable): String = when {
        error is CodeEE ->
            if (error.message?.contains("执行步数超过上限") == true) ErrorCode.STEP_LIMIT else ErrorCode.CODE_EE
        error is StackOverflowError || error is OutOfMemoryError -> ErrorCode.RUNTIME
        error is RuntimeException -> ErrorCode.RUNTIME
        else -> ErrorCode.UNKNOWN
    }

    /** pc + 帧下标 + 帧键 → [SourceSite]（读不出降级成 null / -1，不抛）。 */
    private fun siteOf(pc: Int, functionIndex: Int, functionKey: String?): SourceSite {
        val file = runCatching {
            if (functionKey == null) null else scriptFileOfIndex(functionIndex, functionKey)
        }.getOrNull()
        return SourceSite(file = file, line = lineOfPc(pc), function = functionNameOfKey(functionKey), pc = pc)
    }

    /** 帧键 → 源码书写名（非事件表优先；读不出回落大写键本身，不抛）。 */
    private fun functionNameOfKey(key: String?): String? {
        if (key == null || key.isEmpty()) return null
        return runCatching { table.nonEvent(key)?.name }.getOrNull() ?: key
    }

    /**
     * `_CALL_BY_NAME` 的运行期名字解析（契约 C5）。三条路与原版
     * `CalledFunction.CallFunction` 一一对应：
     * - 命中非事件非方法 → 返回 `Program.functions` 下标（spec: CalledFunction.cs:110-114）。
     * - 未命中 → **null**（spec: CalledFunction.cs:104 —— 返回 null，由 VM 的 try 位
     *   决定静默跳过还是抛 [notDefinedFuncMes] 那条原文，spec: FunctionIdentifier.cs:3577-3588）。
     * - 非法目标 → **在本函数里抛 CodeEE，VM 不吞**（try 位同样不豁免，因为原版
     *   抛发生在 isTry 判断之前）：事件名 spec: CalledFunction.cs:100-103
     *   （`CallToEventFunc`，CompatiCallEvent:NO）；`#FUNCTION` 方法名
     *   spec: CalledFunction.cs:106-109（`CallToUserFunc`）。
     *
     * 错误文案与 [callFunction]/[tryCall] 根级路径同口径（复用 [eventCallError] /
     * [methodCallError]）。
     *
     * 事件名先走 [firstEventMember]：`CompatiCallEvent` 为真时它已登记进非事件表
     * （`LabelDictionary.cs:181-184`）⇒ 当普通函数调用；为假 ⇒ CodeEE（同 NO 的既有行为，
     * 只是判定点从 `classify` 换成"名字是不是事件名"，因为生产侧车给事件名编了合成入口，
     * `classify` 会把事件名误判成 NON_EVENT，见 [firstEventMember] 的 KDoc）。
     */
    override fun resolveFunctionIndex(name: String): Int? {
        eventAsNonEvent(name)?.let { return executionEntry(it) }
        if (isEventName(name)) throw eventCallError(name)
        val meta = nonEventMeta(name) ?: return null
        if (meta.isMethod) throw methodCallError(meta)
        return executionEntry(meta)
    }

    /**
     * CALLF 家族的运行期名字解析（契约 R11/API 6）：只认用户方法。
     * spec: IdentifierDictionary.cs:548-575 —— 事件名不进 non-event 表、未知名返回 null；
     * :557-560 —— userDefinedOnly 下非方法 label 抛 CallfNonMethodFunc。
     * 返回值交给 VM 的 try 位决定跳过（TRYCALLFORMF）还是报错（CALLFORMF）。
     *
     * `CompatiCallEvent` 为真时事件标签进了非事件表（`LabelDictionary.cs:181-184`）⇒
     * `GetNonEventLabel` 命中（`IdentifierDictionary.cs:554`）、`IsMethod` 为假 ⇒
     * `:557-560` 的 CallfNonMethodFunc（而不是 NO 时的"查不到 → NotDefinedUserFunc"）。
     */
    override fun resolveMethodIndex(name: String): Int? {
        firstEventMember(name)?.let { member ->
            if (!compatiCallEvent()) return null
            if (member.isMethod) return executionEntry(member)
            throw callfNonMethodError(name)
        }
        if (isEventName(name)) return null
        val meta = nonEventMeta(name) ?: return null
        if (!meta.isMethod) throw callfNonMethodError(name)
        return executionEntry(meta)
    }

    /**
     * 运行期字符串调用（`TRYCALLSTR`/`TRYCCALLSTR`，操作码 `_CALL_STR`）的解析 + 求值
     * （契约 C-CALL-STR-HOST@1，`specs/isa.yaml:2542`）。
     *
     * 输入 = `a` 槽整串原文；输出 = [RuntimeCallResolution]。**本方法不抛异常**：
     * 词法 / 解析 / 求值 / 非法目标的一切失败折成 [RuntimeCallResolution.Failed]，
     * 目标查不到折成 [RuntimeCallResolution.NotFound]（`name` = 解析后函数名，供 VM 文案），空串 / 全空白折成
     * [RuntimeCallResolution.Blank]，由 VM 按 TRY 位决定上抛 `CodeEE` 或降级。
     *
     * 解析口径：先按 `LeftParenthesis_Bracket_Comma_Semicolon` 读函数名
     *（[ErbLexer.readString] + [StrEndWith.LeftParenthesis_Bracket_Comma_Semicolon]），
     * 再按名后首字符分两种：`(` ⇒ 实参以 `)` 收尾（[ArgsEndWith.RightParenthesis]）；
     * `,` ⇒ 逗号分隔至行尾（[ArgsEndWith.EoL]）。实参逐个求值、按 `Expr.operandType`
     * 分 int / str 桶。目标经 [resolveFunctionIndex] 查 `Program.functions` 下标。
     */
    override fun resolveRuntimeCall(raw: String): RuntimeCallResolution {
        if (raw.isBlank()) return RuntimeCallResolution.Blank
        try {
            val st = CharStream(raw)
            val lexer = ErbLexer(runtimeLexerConfig)
            val name = lexer.readString(st, StrEndWith.LeftParenthesis_Bracket_Comma_Semicolon, -1).trim()
            if (name.isEmpty()) return RuntimeCallResolution.Blank
            val args = ArrayList<RuntimeCallArg>()
            when (st.current) {
                '(' -> {
                    // 从 `(` 起整段词法（保留开括号以维持 nestBracket 配平，否则 analyse 以
                    // "'('に対応する')'が見つかりません" 抛 LexError）；词法后丢掉开头的 `(` token，
                    // 把余下 `实参… )` 交 reduceArguments 以 `)` 收尾。
                    val argText = st.rowString.substring(st.currentPosition)
                    val tokens = lexer.analyse(CharStream(argText), LexEndWith.EoL, LexAnalyzeFlag.NONE, -1)
                    val rest = if (tokens.isNotEmpty()) tokens.subList(1, tokens.size) else tokens
                    val terms = ExprParser(toExprTokens(rest), runtimeFormResolver, ParserConfig())
                        .reduceArguments(ArgsEndWith.RightParenthesis)
                    collectRuntimeArgs(terms, args)
                }
                ',' -> {
                    st.shiftNext()
                    lexer.skipHalfSpace(st)
                    val argText = st.rowString.substring(st.currentPosition)
                    val tokens = lexer.analyse(CharStream(argText), LexEndWith.EoL, LexAnalyzeFlag.NONE, -1)
                    val terms = ExprParser(toExprTokens(tokens), runtimeFormResolver, ParserConfig())
                        .reduceArguments(ArgsEndWith.EoL)
                    collectRuntimeArgs(terms, args)
                }
                else -> {}
            }
            val target = resolveFunctionIndex(name) ?: return RuntimeCallResolution.NotFound(name)
            return RuntimeCallResolution.Ready(target, args)
        } catch (e: ExprEvalException) {
            return RuntimeCallResolution.Failed(e.message ?: "运行期调用实参求值失败")
        } catch (e: ExprParseException) {
            return RuntimeCallResolution.Failed(e.message ?: "运行期调用实参解析失败")
        } catch (e: LexError) {
            return RuntimeCallResolution.Failed(e.message ?: "运行期调用实参词法错误")
        } catch (e: CodeEE) {
            return RuntimeCallResolution.Failed(e.message ?: "运行期调用目标非法")
        }
    }

    /**
     * [resolveRuntimeCall] 的实参求值：逐个 [Expr] 按 `operandType` 分桶求值。
     * `null` 位（空实参位）按 int 0 占位，保持位置数守恒 ——
     * TODO(verify)：运行期调用点拿不到被调缺省值，空实参位一律记 0（无 C# 取证）。
     */
    private fun collectRuntimeArgs(terms: List<Expr?>, out: MutableList<RuntimeCallArg>) {
        for (term in terms) {
            if (term == null) {
                out.add(RuntimeCallArg(false, 0L, null))
            } else if (term.operandType == OperandType.STR) {
                out.add(RuntimeCallArg(true, 0L, term.getStrValue(evalContext)))
            } else if (term.operandType == OperandType.FLOAT) {
                // `#DIMF` 形参的浮点实参（4.981 作者面）：值随 [RuntimeCallArg.floatValue]
                // 交 VM，由 `_CALL_STR` 按位型写进 int 桶（帧槽没有浮点列）。
                out.add(
                    RuntimeCallArg(
                        false, 0L, null,
                        isFloat = true,
                        floatValue = term.getFloatValue(evalContext),
                    ),
                )
            } else {
                out.add(RuntimeCallArg(false, term.getIntValue(evalContext), null))
            }
        }
    }

    /**
     * 运行期调用点的逐位实参元数据落点（契约 C-CALL-STR-HOST@1）：VM 在 `callInto`/`jumpInto`
     * 之前调；[bindCallArgs] 下一次取元数据时优先读这一槽（pc 匹配即用、用后清）。
     */
    override fun onRuntimeCallArgs(pc: Int, args: List<CallArg>) {
        runtimeCallArgsPc = pc
        runtimeCallArgs = args
    }

    /** 取出并清空匹配 [pc] 的运行期实参表（不匹配返回 null，无副作用）。 */
    private fun takeRuntimeCallArgs(pc: Int): List<CallArg>? {
        if (runtimeCallArgsPc != pc) return null
        val table = runtimeCallArgs
        runtimeCallArgsPc = -1
        runtimeCallArgs = null
        return table
    }

    /**
     * 引擎级函数屏蔽的 VM 侧查询面（[EngineFunctionPolicy] 的落点）。
     *
     * 每次 `_CALL` / 尾跳都会问一次，故只做位图查表（见 [stubTable] 的 KDoc）；
     * 命中后 VM 不建帧、不复制实参、不动变量层作用域，调用点直接得到 `0` / `""`
     * （与「函数体只有一句 `RETURN 0`」逐位等价，见 `Vm.callInto`）。
     */
    override fun isStubbedFunction(funcIndex: Int): Boolean = stubTable.hit(funcIndex)

    /**
     * 嵌套调用（VM 指令级 `CALL`）的函数钩子接管点：[VmHost.dispatchNestedHookCall] 的实现。
     *
     * 与顶层「宿主按名调用」走**同一条** [FunctionHookWiring.dispatchCall]：函数键 = 目标函数的
     * 运行期键（[Program.functions] 的 cached upper key，与 [FunctionTable] 的 `meta.key` 同口径），
     * 原函数由 [runHookedNested] 在借出的嵌套 VM 上执行，故 PREFIX/POSTFIX 顺序、Replace 短路、
     * SkipOriginal、实参隔离/回流、返回值投影全部复用既有语义，没有第二套实现。
     *
     * 旁路判据全部收在 [resolveNestedHookTarget]（任一道假就返回 null、**连实参数组都不构造**）：
     * ① [NestedHookGate.installed] 无接线；② 目标函数无 meta；③ 该键无声明槽；④ 实参投影不安全
     * （省略位 / 桶不连续，见 [decodeNestedHookArgs]——运行期调用点的元数据由 VM 构造恒连续，
     * 判据④实际只在静态调用点可触发）。
     *
     * 2026-11-26 B1：旧三道旁路拆除——① 字符串返回位（`isStrRet`，CALLF 家族）按位交割
     * （[runHookedNested] 从嵌套 VM 的 [Vm.stringResult] 取串返回）；② `CALL_STR` 运行期调用点
     * （实参元数据在宿主槽，确定接管才消费表，见 [resolveNestedHookTarget]）；③ `depth == 0`
     * 尾跳（[Vm] 侧哨兵携值交回 run，见 `earlyExitJumpPc` 的 KDoc）。
     */
    override fun dispatchNestedHookCall(
        funcIndex: Int,
        argc: Int,
        isStrRet: Boolean,
        pc: Int,
    ): HookedCallReturn? {
        val target = resolveNestedHookTarget(funcIndex, argc, pc) ?: return null
        nestedHookArgDecodes++
        val value = FunctionHookWiring.dispatchCall(
            store,
            target.key,
            target.args.intArgs,
            target.args.strArgs,
            strRet = isStrRet,
            declaredArity = target.meta.argIntCount + target.meta.argStrCount,
        ) { ints, strs ->
            runHookedNested(target.meta, ints, strs, isStrRet)
        }
        return if (isStrRet) {
            HookedCallReturn(0L, (value as? ModValue.StrValue)?.value ?: "")
        } else {
            HookedCallReturn((value as? ModValue.IntValue)?.value ?: 0L)
        }
    }

    /**
     * 解析「本次嵌套调用是否/如何被钩子接管」；null = 完全旁路（判据顺序见
     * [dispatchNestedHookCall] 的 KDoc，前几道都落在解实参之前）。
     *
     * `CALL_STR` 运行期调用点（`_CALL_BY_NAME` / `_CALL_STR`）的实参元数据在宿主槽
     * （[onRuntimeCallArgs]，消费式）：**只有确定接管才消费**——先验完 meta/键/槽三道，
     * 接管已定局才 [takeRuntimeCallArgs] 取表投影；不走接管时表原样留给 [bindCallArgs] 的
     * 原生绑定（旧实现「见到运行期调用点一律旁路」的保守闸由此拆除）。运行期表的元数据由
     * VM 构造（位置连续、无省略位），投影判据④实际不可触发；若因宿主缺陷触发，显式
     * [CodeEE] 失败优于静默走原生（表已被消费，原生绑定拿不到元数据，静默会把实参绑错）。
     */
    // ReturnCount：四道旁路/失败出口各自语义独立（闸未装 / 目标无槽 / 实参投影失败 / 接管），
    // KDoc 逐道绑定判据顺序，硬拆伤可读性（先例 CellWidth.kt 同款）。
    @Suppress("ReturnCount")
    private fun resolveNestedHookTarget(funcIndex: Int, argc: Int, pc: Int): NestedHookTarget? {
        if (!NestedHookGate.installed(store)) return null
        val functions = program.functions
        val meta = if (funcIndex in functions.indices) table.byFunctionIndex(funcIndex) else null
        val key = meta?.let { functions[funcIndex].upperKey }
        // 旁路后两道：目标无 meta / 该键无声明槽 ⇒ 不解实参、不建数组（与 dispatchCall 同口径）；
        // argc 已在 VM 侧按 arity/slotCount 夹取（与原生帧复制的上界同一条）。
        if (meta == null || key == null || !NestedHookGate.hasHooks(store, key)) return null
        val isRuntimeCall = runtimeCallArgsPc == pc
        val callArgs: List<CallArg>? = if (isRuntimeCall) takeRuntimeCallArgs(pc) else program.callArgsAt(pc)
        val args = decodeNestedHookArgs(
            callArgs,
            argc,
            { activeVm.getInt(SlotAddr.local(it)) },
            { activeVm.getStr(SlotAddr.local(it)) },
        ) ?: run {
            if (isRuntimeCall) {
                // 运行期表被本函数消费后才走到这里 = 宿主缺陷（VM 构造的表恒连续、无省略位）。
                // 显式失败：静默走原生会让原生绑定拿到 null 元数据退化为 v1 类型桶，可能绑错。
                throw CodeEE("嵌套 hook 实参投影失败（运行期调用点 key=$key pc=$pc）：运行期元数据表应恒可投影")
            }
            return null
        }
        return NestedHookTarget(meta, key, args)
    }

    /**
     * 在借出的嵌套 VM 上执行一次「被钩原函数」（[dispatchNestedHookCall] 的 original 通道）。
     *
     * 机制与 [invokeUserMethod] 同源：借 [nestedVmPool]、`activeVm` 指过去、
     * `pendingRoot*` 交给 [onFunctionEnter] 分桶绑参、跑完归还；因此实参绑定与返回值投影和
     * 顶层 `doCall → runEntry(rootBindSlot.bindBuckets)` 逐条一致。
     *
     * 与 [runEntry] 的差异：不设 `inRun`（嵌套 VM 可重入）；stub 判定照旧先短路成 0；
     * 深度上限复用方法栈口径 [METHOD_STACK_LIMIT]（每层钩子换一台派生 VM，VM 自身的
     * `maxCallDepth` 不会增长，必须自带上限，否则钩子链递归会一路顶到 JVM 栈）。
     *
     * 返回通道（2026-11-26 B1/B2）：`strRet` = true 时被调是字符串返回位（`#FUNCTIONS` 家族），
     * 结果取**嵌套 VM 顶层帧** `_RETS` 写入的 [Vm.stringResult]（与 [invokeUserMethod] /
     * `executeMethod` 取 `#FUNCTIONS` 返回值同一条通道）；被调掉尾（编译器尾声 `_RET NONE`，
     * `ErbProgramCompiler.kt:350`）没写串寄存器 → 折 `""`，与原版掉尾 `ReturnF(null)` 的
     * 消费侧空串口径一致。int 通道取 [Vm.run] 的 Long，与旧实现逐位一致。
     */
    private fun runHookedNested(meta: FuncMeta, intArgs: LongArray, strArgs: Array<String>, strRet: Boolean): ModValue {
        // 引擎级函数屏蔽：与 runEntry 的 stub 短路同语义（钩子照跑，原函数按空体 RETURN 0）。
        if (stubTable.hit(meta.index)) {
            return if (strRet) ModValue.StrValue("") else ModValue.IntValue(0L)
        }
        if (methodDepth >= METHOD_STACK_LIMIT) throw CodeEE(OVERFLOW_FUNC_STACK_MES)
        methodDepth++
        val nested = nestedVmPool.removeFirstOrNull() ?: vm.deriveNestedVm(this, vmConfig)
        val prevActive = activeVm
        activeVm = nested
        try {
            pendingRoot = rootBindSlot.bindBuckets(intArgs, strArgs)
            pendingRootBind = true
            val ret = nested.run(meta.index)
            lastNestedSteps = nested.executedSteps
            lastTotalNestedSteps += nested.executedSteps
            return if (strRet) ModValue.StrValue(nested.stringResult ?: "") else ModValue.IntValue(ret)
        } finally {
            pendingRoot = null
            pendingRootBind = false
            activeVm = prevActive
            methodDepth--
            nestedVmPool.addFirst(nested)
        }
    }

    override fun onFunctionEnter(funcIndex: Int) {
        val meta = table.byFunctionIndex(funcIndex)
        // **实参多于形参不报错**：本工程的复刻目标是蛇版 4.981（`reference/emuera-skia-4.981`），
        // 该 fork 的 `ConvertArg` 只按 `func.Arg.Length` 逐位转换、多余实参静默丢弃
        // （Process.CalledFunction.cs:212-357 无 1.824 的 `array.Length < srcArgs.Count` 硬判；
        // fork 更新记录 CHANGELOG.md「ConvertArg() 多余参数静默丢弃：移除 TooManyFuncArgs 报错」）。
        // 1.824 的 `CalledFunction.cs:137-142` TooManyFuncArgs 只是历史对照锚 —— 照它复刻会让
        // 语料里「多传一个参数」的合法写法（如 `fromEN/Addition/lib/DATEPICKER.ERB:56`
        // `GET_MONTH(ACTIVE_MONTH, 1)` 打在 `@GET_MONTH(ARG)` 上）在端口上抛 CodeEE、
        // 在真机宿主上正常运行。绑定点只写被调形参覆盖的位（[bindCallArgs] 的
        // `plans.getOrNull(a.position) ?: continue`），多余位本来就不会被读取。
        scopeDepth++
        // 抛点帧栈取证（只读镜像）：把本帧的建帧调用点按深度记下来，见 frameCallSitePcs。
        recordFrameCallSite(activeVm.lastCallPc)
        // DBG4 P3 观测口：无元数据帧（meta == null）照样发事件（FunctionProbe KDoc）
        functionProbe?.let { fp -> runCatching { fp.onFunctionEnter(meta) } }
        traceFunction(funcIndex, meta, enter = true)
        if (meta == null) return // 无元数据函数：不进变量层
        // spec: ProcessState.cs:438-446 —— ScopeIn（私有动态变量开新作用域）。
        // resetLocals 保持 false：原版 1.824 无"调用即清零 LOCAL"路径
        // （spec: VariableEvaluator.cs:1339,2441,2626 —— 仅 RESETDATA/LOAD 调用）。
        // 调用方函数键必须在 enterFunction 之前取：enter 之后 store.currentFunction 已是被调方，
        // 而 REF 实参的名字要在**调用方作用域**里解析（spec: UserDefinedFunctionArgument.cs:57
        // 的 `variableTerm.Identifier.GetArray()` 发生在调用者侧）。
        val callerKey = store.currentFunction
        // REF 实参的源同样在**进帧之前**解析：解析点即原版 `GetArray()` 的调用点
        // （spec: UserDefinedFunctionArgument.cs:57）。同一函数递归（callerKey == 被调键）时
        // 两边共用同一个 RefUserVar 实例，`enterFunction` 的 `scopeIn()` 会先把 target 清空
        // —— 进帧后再解析只能得到空引用（真机红：五子棋 `GOMOKU_ALPHABETA` 自递归。
        // 无 REF 形参位的函数在这里零成本返回 null。根级/重入帧的 REF 位走
        // `pendingRefBindings`（[buildPendingRefBindings] 已在进帧前解析），故跳过本遍）。
        val refArgSources = if (pendingRootBind) null else resolveRefArgsBeforeEnter(meta, callerKey)
        // PERF（2026-10-26）：`FuncMeta.key` 本就是大写归一键（FuncMeta.kt:25），
        // 旧的 `.uppercase()` 是每次 `_CALL` 一次的多余分配；enterFunction 内部另有归一。
        val probeForEnter = if (probeInNestedRun) nestedChannelProbe else null
        val enterT0 = if (probeForEnter != null) System.nanoTime() else 0L
        store.enterFunction(meta.key)
        if (enterT0 != 0L) probeEnterNs = System.nanoTime() - enterT0
        val root = if (pendingRootBind) pendingRoot else null
        if (root != null) {
            // 根级/重入调用的直接被调帧：实参来自 API 数组（见 pendingRootBind KDoc）。
            pendingRootBind = false
            pendingRoot = null
            // 重入方法通道带逐位实参且有头部形参名 ⇒ 原版逐位写回（含 O_DATA 这类
            // 具名私有形参）；否则退回类型桶（根级 execute / 无形参名的旧产物）。
            // 取一次局部量再判空：`values` 现在是可写属性（[RootBind] 单槽复用要重绑）。
            val rootValues = root.values
            if (rootValues == null || !bindPositionalValues(meta, rootValues)) {
                bindBuckets(meta, root.intArgs, root.strArgs)
            }
            applyPendingRefBindings()
            return
        }
        // 有头部形参名 + 调用点实参元数据 ⇒ 原版逐位写回（ProcessState.cs:435-452）；
        // 缺任一 ⇒ 退回旧的类型桶绑定（`.erbc` 装载路径/重入 API 的既有口径）。
        // 「有没有形参名」这条判据已并进 [bindCallArgs]（首次调用该函数时算一次并缓存），
        // 这里不再每调用一次 `program.paramNames(meta.index).isNotEmpty()`。
        if (bindCallArgs(meta, callerKey, refArgSources)) return
        // 零实参调用点没有 callArgs 表：`Program.declareCallArgs` 只收非空表（Program.kt:1045），
        // 而 v2 段 7 也明确只登记非空站点。此时仍然要把**全部形参位**当省略位处理：
        // 原版 `ConvertArg` 对 `srcArgs.Count == 0` 逐位取 `Def[i]`（CalledFunction.cs:133-200），
        // 而装载期已把 ARG/ARGS/私有形参的无显式默认位折成 0/""（ErbLoader.cs:714-722）
        // ⇒ 每次零参调用都会把被调 ARG/ARGS 复位，语料大量依赖 `SIF ARGS == ""` 的零参缺省实参写法。
        // 旧实现在这里直接 return（误读为「原版 `Arguments[i] == null` 跳过 ⇒ ARG/ARGS 保留上次值」），
        // 于是 DISHNAME_TR 之类函数恒用上一次调用的参数（做菜菜单所有菜名显示成同一个）。
        if (callSiteArgc() == 0) {
            bindZeroArgImplicitDefaults(meta)
            return
        }
        bindArgs(meta)
    }

    override fun onFunctionExit(funcIndex: Int) {
        // 本帧深度必须在 `scopeDepth--` **之前**取：trace 的进入事件记的是
        // `scopeDepth - 1`（进入自增之后），退出若先减再算会报成父帧深度，
        // 嵌套帧进出事件恒差 1、调试器按 depth 配对时错位。
        val frameDepth = maxOf(scopeDepth - 1, 0)
        scopeDepth--
        val meta = table.byFunctionIndex(funcIndex)
        // DBG4 P3 观测口：帧已弹出（VmHost 契约：exit 抛错也不会对同一帧重复调用）
        functionProbe?.let { fp -> runCatching { fp.onFunctionExit(meta, FunctionExitKind.EXIT) } }
        traceFunction(funcIndex, meta, enter = false, depth = frameDepth)
        if (meta == null) return
        // spec: Process.cs:531-536 —— ScopeOut（finally 配对，由 VM 的 finally 兜底异常退出）
        val probeForExit = if (probeInNestedRun) nestedChannelProbe else null
        val exitT0 = if (probeForExit != null) System.nanoTime() else 0L
        store.leaveFunction()
        if (exitT0 != 0L) probeExitNs = System.nanoTime() - exitT0
    }

    /**
     * 撞闸抛点取证：把**当前**帧栈逐帧导出（LOCAL/LOCALS/ARG/ARGS + 函数私有用户变量）。
     *
     * 时机由 VM 卡在 `StepLimitExceeded` 抛出之前（`Vm.kt` 步数闸分支）—— 此刻
     * `store.frames` 还在；宿主拿到异常时已被 `run()` 的 finally 回卷，所以常规
     * `var LOCAL:1` 读不到（2026-10-25 红 J 取证缺口）。
     */
    override fun frameSnapshotLines(): List<String> = store.frameSnapshotLines()

    /**
     * 一次 ERB **抛点帧**（[erbFrameStack] 的元素；列表首位 = 最内帧）。
     *
     * 行号口径与 [com.kotera.port.core.err.CodeEE.line] 同源，**一律 0 基**：
     * [line] = 该帧当前挂起语句的 0 基源码行下标，物理行 = [line] + 1；
     * [callSiteLine] 同理（= 该帧被调用时，调用方那一行的 0 基下标）。
     * 报告层必须同时标注两种口径，不许把 [line] 直接当物理行打印
     * （见 `ErbStack.frameLine` 的 `行N（物理行N+1）`）。
     *
     * @property functionIndex `Program.functions` 下标（名读不出时仍可定位）
     * @property function 源码书写名；null = 运行期函数表读不出（不回落惰性解码面）
     * @property line 本帧挂起语句的 0 基行；-1 = 未知
     * @property pc 本帧当前/挂起指令的绝对 pc；-1 = 未知
     * @property callSiteFunction 调用方帧的函数名；根帧为 null
     * @property callSiteLine 调用点所在行的 0 基下标；-1 = 根帧/未知
     * @property callSitePc 调用点指令的绝对 pc；-1 = 根帧/未知
     */
    data class ErbFrame(
        val functionIndex: Int,
        val function: String?,
        val line: Int,
        val pc: Int,
        val callSiteFunction: String?,
        val callSiteLine: Int,
        val callSitePc: Int,
    )

    /**
     * 最近一次 `run` **异常离栈**时的 ERB 帧栈（最内帧在前，含函数名/0 基行/pc/调用点）。
     *
     * ## 取数来源（全是只读，分配有界）
     *
     * 1. 函数帧：`VirtualMachine.funcStackAtThrow` —— VM 在 `run()` 的 catch 里、
     *    `unwindScopes` 回卷**之前**镜像的帧表（最外层在前）；正常返回时恒 null，
     *    新一次 run 起跑清零，所以不会把上一局的链挂到本报告。
     * 2. 最内帧 pc：`VirtualMachine.lastPc`（抛错指令的绝对 pc，回卷不清）。
     * 3. 外层帧挂起 pc：本类的 [frameCallSitePcs]（建帧时记下的 `lastCallPc`）——
     *    第 i 帧的挂起行 = 第 i+1 帧的调用点所在行。
     * 4. 函数名：只走 [FunctionTable.byFunctionIndex]（一次数组读）。**不读**
     *    `program.functions`：`.erbc` 产物档那张表是未加锁的惰性解码面，错误报告
     *    在崩溃线程上采集时读它会与 VM 线程抢解码缓冲（见 `ErrorReportVmStackTest`）。
     *
     * ## 降级纪律
     *
     * 任何一步失败（镜像缺失、字段越界、行号表越界、函数名读不出）都只降级该帧读数；
     * 整个函数包在 `runCatching` 里，**绝不抛**。没有异常离栈镜像（普通
     * RuntimeException 的非 VM 线程、正常返回、已回卷且无镜像）时返回空表。
     *
     * ## 隐私口径
     *
     * 只导出函数名、行号、pc 与调用点，**不含任何变量取值**，与
     * `core/diag/ErrorReport` 类头的报告隐私口径同源。
     */
    fun erbFrameStack(): List<ErbFrame> = runCatching { erbFrameStackOrEmpty() }.getOrDefault(emptyList())

    private fun erbFrameStackOrEmpty(): List<ErbFrame> {
        val mirror = vm.funcStackAtThrow() ?: return emptyList()
        if (mirror.isEmpty()) return emptyList()
        val top = mirror.size - 1
        val out = ArrayList<ErbFrame>(mirror.size)
        for (i in top downTo 0) {
            val funcIndex = mirror[i]
            // 最内帧用抛错指令 pc；外层帧用「下一帧的调用点」= 本帧此刻的挂起指令。
            val pc = if (i == top) vm.lastPc else callSitePcAt(i + 1)
            val callPc = callSitePcAt(i)
            out += ErbFrame(
                functionIndex = funcIndex,
                function = functionNameOf(funcIndex),
                line = lineOfPc(pc),
                pc = pc,
                callSiteFunction = if (i > 0) functionNameOf(mirror[i - 1]) else null,
                callSiteLine = lineOfPc(callPc),
                callSitePc = callPc,
            )
        }
        return out
    }

    /** 第 [frameIndex] 帧的建帧调用点 pc；越界/未记 = -1（只降级读数，不抛）。 */
    private fun callSitePcAt(frameIndex: Int): Int =
        if (frameIndex in frameCallSitePcs.indices) frameCallSitePcs[frameIndex] else -1

    /** 函数下标 → 源码书写名；只走运行期 [FunctionTable]，读不出 = null。 */
    private fun functionNameOf(functionIndex: Int): String? =
        runCatching { table.byFunctionIndex(functionIndex)?.name }.getOrNull()?.takeIf { it.isNotBlank() }

    /** 绝对 pc → 0 基源码行；-1/越界/行号表缺失一律 -1。 */
    private fun lineOfPc(pc: Int): Int =
        if (pc < 0) -1 else runCatching { program.lineOf(pc) }.getOrDefault(-1)

    /**
     * 当前建帧调用点的实参数；-1 = 非 `_CALL`/`_CALL_BY_NAME` 建帧（根级入口 / 重入 API）。
     *
     * [VirtualMachine.lastCallPc] 在 `callInto`/`jumpInto` 调 [onFunctionEnter] 期间有效，
     * b 操作数的 bit28..31 是返回/尾跳/TRY/CALLF 标志，实参数取 [Opcode.ARG_COUNT_MASK]。
     */
    private fun callSiteArgc(): Int {
        val pc = activeVm.lastCallPc
        return if (pc < 0) -1 else program.b(pc) and Opcode.ARG_COUNT_MASK
    }

    // ------------------------------------------------------------------
    // 「实参多于形参」的处置口径（2026-11-12 按蛇版 4.981 校准）
    //
    // **不报错、按位置静默丢弃多余实参。** 依据是复刻目标（reference/emuera-skia-4.981）的
    // ConvertArg：它只按 func.Arg.Length 逐位转换（Emuera/Runtime/Script/Process.CalledFunction.cs:212-357），
    // 1.824 里那句 `array.Length < srcArgs.Count → TooManyFuncArgs`
    // （reference/emuera-cs/MinorShift.Emuera.Runtime.Script/CalledFunction.cs:137-142）在 fork
    // 里已被删除，fork 更新记录写明「ConvertArg() 多余参数静默丢弃：移除 TooManyFuncArgs 报错」
    // （reference/emuera-skia-4.981/CHANGELOG.md 的 2.0.0 Fixed 段）。
    //
    // 为什么必须这样：语料（含第三方附件）有合法写入依赖这一宽容行为。典型形态
    // fromEN/Addition/lib/DATEPICKER.ERB:56 `MONTH_TEXT '= GET_MONTH(ACTIVE_MONTH, 1)`
    // 打在 `@GET_MONTH(ARG)`（ERB/日時天候管理.ERB:189）上 —— 真机宿主正常、端口按 1.824
    // 复刻就会在「婚礼策划 → 日期」处抛「GET_MONTH函数: 参数过多」。
    //
    // 绑定点本来就只写被调形参位：[bindCallArgs] 用 `plans.getOrNull(a.position) ?: continue`，
    // [bindArgs] 只写 ARG/ARGS 的 meta.argIntCount/argStrCount 段，多余实参不读不写。
    // 同理三条宿主/重入通道（[executeMethod] / [invokeUserMethod]）也不另设 arity 闸。
    // 内建函数/方法的个数校验不受影响（4.981 仍保留：Emuera/Runtime/Script/Statements/Function/FunctionMethod.cs:263、
    // Creator.Method.cs:3381），见 fn/Builtins.kt 的 checkArity。
    // ------------------------------------------------------------------

    /**
     * 实参绑定。三种来源：
     * - [pendingRootBind] 为真：根级/重入 API 调用（[runEntry]/[invokeUserMethod]），
     *   实参取 API 数组（[onFunctionEnter] 已先行消费，不进本函数）；
     * - 根级 API 无实参（bind=null）：根帧槽为零 ⇒ 绑零等价；尾跳替换根帧时实参同样必须绑定
     *   （jumpInto 不加深度、根绑定已消费，故不能按深度早退）；
     * - 其余（普通 `_CALL`）：实参在调用方帧槽（VM 尚未切 frameBase，见类 KDoc）。
     *
     * 零实参调用点在 [onFunctionEnter] 走 [bindZeroArgImplicitDefaults] 后返回，不会进入本函数。
     */
    private fun bindArgs(meta: FuncMeta) {
        val root = pendingRoot
        if (root != null && scopeDepth == 2) {
            pendingRoot = null
            bindBuckets(meta, root.intArgs, root.strArgs)
            return
        }
        for (i in 0 until meta.argIntCount) {
            store.writeInt(ARG_VAR, longArrayOf(i.toLong()), activeVm.getInt(SlotAddr.local(i)))
        }
        for (j in 0 until meta.argStrCount) {
            store.writeStr(ARGS_VAR, longArrayOf(j.toLong()), activeVm.getStr(SlotAddr.local(j)))
        }
    }

    /**
     * 根级实参绑定（API 通道：`runEntry` / [executeMethod] / [invokeUserMethod]）。
     *
     * 有头部形参名（`.erbc` v2 `SECTION_PARAM_NAMES` / 源码编译）⇒ 走 [bindRootByName]
     * 逐位写**形参变量**；没有 ⇒ 退回旧的类型桶口径。
     *
     * ## 为什么必须按形参名绑（红 N，2026-10-25 实机）
     *
     * 原版 `ProcessState.IntoFunction` 逐位写的是 `call.TopLabel.Arg[i]` 这个**变量**
     * （spec: ProcessState.cs:435-452），不是写 `ARG:i`。内建函数调用户方法（GETMETHS /
     * GETMETH 族 → [invokeUserMethod]）走的是根级绑定，旧实现只把类型桶灌进 `ARG:0..` /
     * `ARGS:0..`，于是 `@F角色列表33(ARG, O_DATA, V_NAME)`（`#DIMS O_DATA`）里的
     * `O_DATA` 恒空 ⇒ `SELECTCASE O_DATA` 落空 ⇒ 恒返回 ""；连带
     * `GETMETH_OBJNAME_TO_ID` 拿空名去比对 ⇒ 返回 0 而不是 -1、`CHECK_CHARA` 报
     * 「不明なTYPETARGET列表」。同一根因也命中 GETMETH/GETMETH_STR 族共用通道。
     *
     * 只有 `ARG`/`ARGS` 形参的方法（如 `DIVIDE(ARG, ARG:1)`）在旧口径下恰好正确，
     * 这正是「对照组正常」的原因。
     */
    private fun bindBuckets(meta: FuncMeta, intArgs: LongArray, strArgs: Array<out String?>) {
        if (bindRootByName(meta, intArgs, strArgs)) return
        val ni = minOf(intArgs.size, meta.argIntCount)
        for (i in 0 until ni) {
            store.writeInt(ARG_VAR, longArrayOf(i.toLong()), intArgs[i])
        }
        val ns = minOf(strArgs.size, meta.argStrCount)
        for (j in 0 until ns) {
            store.writeStr(ARGS_VAR, longArrayOf(j.toLong()), strArgs[j] ?: "")
        }
    }

    /**
     * 按**头部形参序**把 API 实参逐位写回形参变量（与 [bindCallArgs] 同名同域写法，
     * 区别只在实参来源：这里是已经丢掉了调用点点位信息的值桶）。
     *
     * 逐位规则（spec: ProcessState.cs:435-452 / CalledFunction.cs:143-200）：
     * - `ARG`/`ARGS` 系形参 → 写系统数组对应元素（整型通道 → `ARG`，字符串通道 → `ARGS`）；
     * - 具名用户变量形参（私有优先）→ 按声明类型写；`#DIM`/`#DIMS` 的下标段只允许常量
     *   （[foldParamSubscripts]），维度不足则跳过该位（与 [bindCallArgs] 同口径）；
     * - REF 形参 → **留空**：API 通道只带值、不带终结子，无法提供引用；
     * - 实参用尽的位 → 不写（原版 `Arguments[i] == null` 跳过，:437）。
     *
     * @return true = 走了逐位路径；false = 被调没有形参名（调用方退回类型桶口径）
     */
    private fun bindRootByName(meta: FuncMeta, intArgs: LongArray, strArgs: Array<out String?>): Boolean {
        val params = program.paramNames(meta.index)
        if (params.isEmpty()) return false
        var ii = 0
        var ss = 0
        for (p in params.indices) {
            val parts = params[p].removeSuffix("$").split(':')
            val baseName = parts[0].trim()
            val idx = foldParamSubscripts(parts.drop(1), meta.name)
            val sysName = baseName.uppercase()
            if (sysName == ARG_VAR || sysName == ARGS_VAR) {
                val index = idx.firstOrNull() ?: 0L
                if (sysName == ARG_VAR) {
                    if (ii < intArgs.size) store.writeInt(ARG_VAR, longArrayOf(index), intArgs[ii++])
                } else {
                    if (ss < strArgs.size) store.writeStr(ARGS_VAR, longArrayOf(index), strArgs[ss++] ?: "")
                }
                continue
            }
            val param = store.userVar(baseName, meta.key)
            if (param == null) {
                // 系统/局部变量形参（`LOCAL`/`LOCALS`/`PLAYER` 一族）—— 见 [writeSystemParam]。
                val def = store.registry.def(baseName)
                if (def != null) {
                    val sIndices = shapeSystemParamIndices(def, idx)
                    if (sIndices != null) {
                        if (def.type == VarType.STR) {
                            if (ss < strArgs.size) store.writeStr(baseName, sIndices, strArgs[ss++] ?: "")
                        } else {
                            if (ii < intArgs.size) store.writeInt(baseName, sIndices, intArgs[ii++])
                        }
                    }
                }
                continue
            }
            if (param.spec.isConst || param.spec.isRef) continue
            val wantsStr = param.spec.isStr || params[p].endsWith("$")
            if (wantsStr) {
                if (ss >= strArgs.size) continue
            } else {
                if (ii >= intArgs.size) continue
            }
            val dims = param.def.dims.size
            if (idx.size > dims) continue
            val indices = LongArray(dims)
            for (k in idx.indices) indices[k] = idx[k]
            if (wantsStr) {
                store.writeStr(baseName, indices, strArgs[ss++] ?: "")
            } else {
                store.writeInt(baseName, indices, intArgs[ii++])
            }
        }
        return true
    }

    /**
     * **逐位实参写回**（重入方法通道的形态）—— 与 [bindCallArgs] 同一条原版语义
     * （`ProcessState.IntoFunction` 按头部形参位写 `Arg[i]`，spec: ProcessState.cs:435-452），
     * 但实参值来自已求值的 [Value] 列表（[invokeUserMethod] 的 `args`），不是调用方帧槽。
     *
     * 为什么必须有这一条：`GETMETH/GETMETHS` 与表达式位未降级方法走的都是
     * [invokeUserMethod]；旧的类型桶绑定只写 `ARG`/`ARGS`，**具名私有形参**
     * （qol_OBJ 的 `@GETMETH_STR(ARG, CLASS_NAME, O_ID, O_DATA)`、`@F角色列表33(ARG, O_DATA, V_NAME)`
     * 的 `O_DATA`）永远拿不到实参 ⇒ GETMETHS 恒返回 ""、OOP 名图全空
     * （`OBJNAME_TO_ID` → -1 → `CHECK_CHARA` 不明なTYPE，2026-10-26 新游戏链实测）。
     *
     * 逐位规则与 [bindCallArgs] 的写回分支一致（省略位由调用方在构造实参表时处理）：
     * - `ARG`/`ARGS` 形参 → 写系统数组对应元素（str → int 硬错误；int → str 依
     *   `CompatiFuncArgAutoConvert` 包 TOSTR，CalledFunction.cs:174-198）；
     * - 具名用户变量形参 → 按声明类型写（REF 位由 [applyPendingRefBindings] 单独绑定）；
     * - 名字查不到 / 常量 / 下标超维 → 跳过该位（与原版 ConvertArg 的保守方向一致）。
     *
     * @return true = 走了逐位路径（被调有头部形参名）；false = 调用方应退回 [bindBuckets]。
     */
    private fun bindPositionalValues(meta: FuncMeta, values: List<Value?>): Boolean {
        // PERF（2026-10-27 第三批）：形参项 `NAME[:n[:m]]` 的拆解改走 [paramPlansOf] 的缓存，
        // 与 [bindCallArgs] 同一个 [ParamPlan]（那里的 KDoc 已说明为什么缓存声明侧是安全的）。
        // 旧实现在这里对**每个实参每次调用**现做 `removeSuffix` + `split(':')` + `drop(1)`
        // + `trim` + `uppercase` —— JFR 分配采样实测这一串占执行循环内分配的 **7.9%（50.9 MiB）**
        // （`String` 21.0 + `byte[]` 16.0 + `SingletonList` 14.0）。
        // `paramPlansOf` 在形参表为空时返回 null，与旧实现「`paramNames.isEmpty() → false`」同口径。
        val plans = paramPlansOf(meta) ?: return false
        for (i in values.indices) {
            val v = values[i] ?: continue
            val plan = plans.getOrNull(i) ?: continue
            val baseName = plan.baseName
            val idx = plan.constIdx
            val argNo = i + 1
            // 单下标一律走复用缓冲：`longArrayOf(...)` 每实参一次分配，而 `idx.firstOrNull()`
            // 还会把 `Long` 装箱（返回 `Long?`）。JFR 里 `long[]` 在这一族占 16 MiB 量级。
            // 安全性与 [bindCallArgs] 的 `bindIdx1` 同一条：`writeInt`/`writeStr` 只读不持有。
            val i0 = if (idx.isEmpty()) 0L else idx[0]
            if (plan.isArg) {
                val iv = intOfValue(meta, argNo, v)
                bindIdx1[0] = i0
                store.writeInt(ARG_VAR, bindIdx1, iv)
                continue
            }
            if (plan.isArgs) {
                val sv = strOfValue(meta, argNo, v)
                bindIdx1[0] = i0
                store.writeStr(ARGS_VAR, bindIdx1, sv)
                continue
            }
            val param = store.userVar(baseName, meta.key)
            if (param == null) {
                // 系统/局部变量形参（`LOCAL`/`LOCALS` 一族）：同 [bindCallArgs] 的 2) 前移档。
                writeSystemParamValue(meta, argNo, baseName, idx, v)
                continue
            }
            if (param.spec.isConst || param.spec.isRef) continue
            val dims = param.def.dims.size
            if (idx.size > dims) continue
            val indices = if (dims == 1) {
                bindIdx1[0] = i0
                bindIdx1
            } else {
                LongArray(dims).also { arr -> for (k in idx.indices) arr[k] = idx[k] }
            }
            if (param.spec.isStr) {
                store.writeStr(baseName, indices, strOfValue(meta, argNo, v))
            } else if (param.spec.isFloat) {
                store.writeFloat(baseName, indices, floatOfValue(meta, argNo, v))
            } else {
                store.writeInt(baseName, indices, intOfValue(meta, argNo, v))
            }
        }
        return true
    }

    /**
     * **逐位实参写回**（原版 `ProcessState.IntoFunction`，spec: ProcessState.cs:435-452；
     * 实参侧 `UserDefinedFunctionArgument.cs:35-69`）—— 具名形参 + `ARG`/`ARGS` 形参 +
     * REF 形参三类统一一条路径。
     *
     * 原版按**头部形参位** i 逐位写 `call.TopLabel.Arg[i]` 这个**变量**（不是写 `ARG:i`）：
     * `@ADDCHARA_INIT(C_ID, ARG:0)` 的 0 号位是私有变量 `C_ID`、1 号位是 `ARG[0]`；
     * 只传 1 个实参时 `Arguments[1] == null` 跳过（:437）⇒ `ARG[0]` **保留旧值**。
     * 这正是旧"类型桶 → ARG:i"绑定做错的形态（桶会把 0 号实参写给 `ARG[0]`，
     * 于是 `SIF !ARG` 恒假、`ADDCHARA` 永不执行）。
     *
     * 数据面：调用点 pc → [com.kotera.port.core.code.Program.callArgsAt]（位置 / 类型桶号 /
     * 裸变量名 / 是否省略位）；形参名 → [com.kotera.port.core.code.Program.paramNames]
     * （**头部**形参序，不是 `#DIM` 声明序）。实参值从**调用方**帧槽读：`onFunctionEnter`
     * 在 VM 切帧之前调用（见 [bindArgs]），槽号 = 编译器登记的类型桶号（`Vm.callInto` 同一约定）。
     *
     * 逐位规则（REF 位校验失败 = 原版同款调用点 CodeEE；其余不满足 → 跳过该位，绝不猜）：
     * 1. 形参名是 `ARG`/`ARG:n`/`ARGS`/`ARGS:n` → 写系统数组对应元素：整型通道写
     *    `ARG[n]`，字符串通道写 `ARGS[n]`（原版 `Arg[i]` 就是这些变量本身，:441-450）；
     * 2. 形参名解析到被调**用户变量**且 `DimSpec.isRef` → REF 绑定（`SetRef`，
     *    :439-441；实参必须是变量、伪变量/常量/角色变量/类型/维度按 `MatchType` 拒绝
     *    （CalledFunction.cs:154-162 / ReferenceToken.cs:130-169），省略位按
     *    CanNotOmitRefArg 拒绝（:150-153）—— 分支细节见 [bindRef] KDoc；
     *    实参可以是用户变量、`LOCAL`/`LOCALS`/`ARG`/`ARGS`（[bindLocalRef]）或
     *    系统数组（[bindSystemRef]）；并流面另有 [resolveRefSource] 的统一查表口径
     *    （IdentifierDictionary.cs:429-495）保留备用，两档解析同一批底层数组；
     * 3. 其余具名形参 → 类型一致照写（`SetValue`，:443-450）；不一致走 ConvertArg 的
     *    类型分支（CalledFunction.cs:174-198）：
     *    * str 实参 → int 形参：调用点即抛 CanNotConvertStrToInt（:176-179，无配置开关）；
     *    * int 实参 → str 形参：`CompatiFuncArgAutoConvert` 为真时按内建 TOSTR 的
     *      格式化口径转成字符串再写（:181-198，:186-189 取 TOSTR、:190-197 包一层
     *      `FunctionMethodTerm`），为假时抛 CanNotConvertIntToStr（:181-185，文案带
     *      该配置的双语名 :183）。两个开关都**现读**会话条目表
     *      （[ConfigMethods.store] 的 aux 槽，Config.cs:374-375 的原版回填点），
     *      不在注册期捕获；
     * 4. 省略位（`present == false`，含尾部超出实参表的位）按原版 ConvertArg 的三段分流
     *    （CalledFunction.cs:165-173）：
     *    * REF 形参 → CanNotOmitRefArg（:150-153）；该判在 :147，先于省略分支 :165，
     *      故不论 CompatiFuncArgOptional 取值都是硬错误；
     *    * `ARG`/`ARGS` 或**私有**用户变量形参 → 隐式默认 0/""（原版装载期
     *      `Def[i]`：无显式默认的 NullTerm 也按形参类型折成 SingleLongTerm(0)/
     *      SingleStrTerm("")，ErbLoader.cs:714-722），此处按位写回（:443-450）；
     *    * 其余（全局/系统变量形参）→ 装载期 `Def[i]` 必为 null（默认值只允许出现在
     *      ARG/ARGS/私有形参上，ErbLoader.cs:729-732 → ArgCanOnlyPrivVar），
     *      CompatiFuncArgOptional 为假 ⇒ CanNotOmitArgWithMessage（:168-172，文案带
     *      配置双语名 :170）；为真 ⇒ 不写（`Arguments[i] == null` 跳过，:437）。
     *    显式**字面量**默认值已由 padOmittedArgs 在调用点补成 `present=true`，不走这里。
     *
     * 校验相位差：原版对**静态名** CALL 在装载期 `SetJumpTo` 就跑 ConvertArg
     * （FunctionIdentifier.cs:3550 + ParserMediator.Warn），动态名在 DoInstruction
     * （:3592-3596 抛 CodeEE）；本侧编译期不校验，统一在进帧绑定点（VM 执行到 `_CALL`
     * 即抛）报出，文案一致、时点晚于装载期（TODO(verify)：装载期相位需编译器面配合，
     * 不在本文件面内）。
     *
     * TODO(verify): 显式**非字面量**默认值（`= C_YELLOW` 一类常量名）本侧编译期不注入
     * （`CallDefaultsCollector` 只注入字面量，语料实测 18/1,936 位不可注入），绑定点会把
     * 这类**私有**形参当「无显式默认」写 0/"" —— 与 PC 的常量值不同；语料实测这类省略位
     * 102 处（全在私有形参上，fromEN/QoL/UPDATE 附件）。同理，`CALLFORM` 族在编译期
     * 拿不到被调定义（[padOmittedArgs] 不补位），其被省略的显式默认值位也会落到这里的
     * 隐式 0/""。卡点：默认值表未进 FuncMeta/Program 侧车；两条都要等容器面补上
     * 「逐位是否有默认值/默认值表达式」才能收敛。
     *
     * REF 绑定的是**数组本身**（别名）：被调写入立即对调用方可见（ReferenceToken.cs:125-128
     * `array = refArray`），与"按值拷贝 + 回写"的近似语义不同。
     *
     * @param callerKey 调用方函数键（进入被调帧**之前**取的 `store.currentFunction`）；
     *   null = 根级帧，只查全局用户变量。
     * @param refSources 进帧**之前**解析好的 REF 位源（[resolveRefArgsBeforeEnter]，按实参表
     *   下标对齐；null = 该调用点没有 REF 位/无调用点元数据）。非 null 时该表对 REF 位
     *   是权威结果（元素 null = 解析不到，与旧口径一样静默跳过该位）。
     * @return true = 走了逐位路径（调用点数据齐备）；false = 调用方应退回旧的类型桶绑定。
     */
    private fun bindCallArgs(
        meta: FuncMeta,
        callerKey: String?,
        refSources: Array<RefSource?>? = null,
    ): Boolean {
        val pc = activeVm.lastCallPc
        if (pc < 0) return false
        // 形参表**先取**：没有头部形参名就直接退回类型桶路径，**不消费**运行期表
        //（2026-11-26 卫生修正——旧序先 takeRuntimeCallArgs 再判 plans，无形参名时表被
        // 消费后丢弃：消费式单槽被白白清掉，同 pc 的重查/诊断面拿不到元数据）。
        val plans = paramPlansOf(meta) ?: return false
        // 运行期字符串调用点没有静态 callArgs 表：优先读 VM 投递的单槽运行期表
        //（pc 匹配即用、用后清），否则退回既有 program.callArgsAt 的类型桶路径。
        val runtimeArgs = takeRuntimeCallArgs(pc)
        val args = runtimeArgs ?: program.callArgsAt(pc) ?: return false
        // 原版 ConvertArg 对被调**全部**头部形参位校验（CalledFunction.cs:143-200）：
        // 实参数不足的位置（i >= srcArgs.Count）落到 REF 形参上是硬错误 CanNotOmitRefArg
        // （:150-153，CompatiFuncArgOptional 分支管不到 REF）。本侧调用点元数据只覆盖到
        // 「最后一个显式字面量默认值的形参位」（padOmittedArgs 只补这类位），REF 形参不可带
        // 默认值（原版装载期 RefArgCanNotInitialize 拒绝，ErbLoader.cs:756-758），故
        // 尾部被裁掉的 REF 位必须在这里补查 —— 否则省略的 REF 会静默留空、推迟到
        // 被调首次读时才报 EmptyRefVar，与原版「调用点即报」的时点与文案都不符。
        // 非 REF 的尾部位由 [bindOmittedArgDefault] 补装载期默认（被调 `Def[i]` 优先，
        // 否则隐式 0/""，ARG/ARGS/私有形参），
        // 其余才落到省略配置分支。
        if (args.size < plans.size) {
            val paramNames = program.paramNames(meta.index)
            val probe = nestedChannelProbe
            val probeT0 = if (probe != null) System.nanoTime() else 0L
            if (probe != null) {
                probeRefNs = 0L
                probeToValueNs = 0L
                probeScratchNs = 0L
            }
            for (p in args.size until plans.size) {
                if (refUserParamAt(paramNames[p], meta) != null) {
                    throw CodeEE.keyed(LangKey.CanNotOmitRefArg, meta.name, p + 1)
                }
                // 非 REF 的尾部省略：ARG/ARGS/私有形参有装载期隐式默认 0/""（ErbLoader.cs:714-722）；
                // 其余形参 Def 必为 null，CompatiFuncArgOptional 关 ⇒ CanNotOmitArgWithMessage
                // （CalledFunction.cs:168-172），开 ⇒ 保持 `Arguments[i] == null` 的跳过语义（:437）。
                if (bindOmittedArgDefault(paramNames[p], meta, p)) continue
                if (!funcArgCompat(ConfigKey.CompatiFuncArgOptional)) {
                    throw cannotOmitArgError(meta.name, p + 1)
                }
            }
        }
        // PERF（2026-10-27 第三批）：这里原本是 `for (a in args)` —— `args` 是 `List<CallArg>`，
        // 增强 for 每次都建一个 `ArrayList$Itr`。JFR 分配采样实测 `bindCallArgs` 的
        // `ArrayList$Itr` 占执行循环内分配的 **13.8%（88.9 MiB）**：一次 `_CALL` 一个迭代器，
        // 一轮 69.8 万次调用。按下标取不建任何对象（`args` 恒是 ArrayList 或 SingletonList）。
        for (ai in 0 until args.size) {
            val a = args[ai]
            if (!a.present) {
                val paramName = program.paramNames(meta.index).getOrNull(a.position) ?: continue
                // 省略的 REF 位：原版 ConvertArg 在调用点报 CanNotOmitRefArg
                // （CalledFunction.cs:150-153）—— 该判在 CompatiFuncArgOptional
                // 分支之前（:147 vs :165），任何配置下都是硬错误。
                if (refUserParamAt(paramName, meta) != null) {
                    throw CodeEE.keyed(LangKey.CanNotOmitRefArg, meta.name, a.position + 1)
                }
                // ARG/ARGS/私有形参的省略 = 被调 `Def[position]`（装载期显式默认值优先，
                // 否则隐式 0/""，ErbLoader.cs:714-728），写回后与原版顶替等价；
                // 其余形参才落到 CompatiFuncArgOptional 分支。
                if (bindOmittedArgDefault(paramName, meta, a.position)) continue
                if (!funcArgCompat(ConfigKey.CompatiFuncArgOptional)) {
                    throw cannotOmitArgError(meta.name, a.position + 1)
                }
                continue
            }
            // 形参项原文 `NAME[:n[:m]]` 的拆解结果（名字 + 常量下标）来自 [ParamPlan]：
            // 旧实现在这里现做 `removeSuffix`/`split`/`drop`/`uppercase` 四步，
            // 每个实参每次调用各一份（JFR 归因 `bindCallArgs` 自耗时 5.91%）。
            val plan = plans.getOrNull(a.position) ?: continue
            val slot = SlotAddr.local(a.bucket)
            val baseName = plan.baseName
            val idx = plan.constIdx
            // ---- 1) ARG / ARGS 系形参：写系统数组对应元素 ----
            if (plan.isArg || plan.isArgs) {
                // 浮点实参没有 ARG（long）/ARGS（string）通道：原版装载期直接拒绝
                // （CanNotConvertFloatToInt / CanNotConvertFloatToStr）。
                if (a.isFloat) throw floatArgTypeError(meta.name, a.position + 1, plan.isArgs)
                val index = if (idx.isEmpty()) 0L else idx[0]
                val argNo = a.position + 1
                if (plan.isArg) {
                    // 形参类型 = ARG（long）：str 实参在原版 ConvertArg 直接拒绝（:176-179）。
                    if (a.isStr) throw strToIntArgError(meta.name, argNo)
                    bindIdx1[0] = index
                    store.writeInt(ARG_VAR, bindIdx1, activeVm.getInt(slot))
                } else {
                    // 形参类型 = ARGS（string）：int 实参按 CompatiFuncArgAutoConvert 包 TOSTR（:181-198）。
                    bindIdx1[0] = index
                    store.writeStr(ARGS_VAR, bindIdx1, strArgValue(meta.name, argNo, a, slot))
                }
                continue
            }
            // ---- 2) 系统/局部变量形参（LOCAL / LOCALS / PLAYER / TARGET 一族） ----
            // 原版 `Arg[i]` 就是 `ErbLoader.parseLabel` 解析出的 VariableTerm，
            // `IdentifierDictionary.GetVariableToken` 的查表顺序是「私有用户变量 → 局部变量
            // （LOCAL/LOCALS/ARG/ARGS）→ 全局系统变量 → 全局用户变量」（:429-495），
            // 故非用户变量的名字必须落到系统/局部那一档上，不能像旧实现那样 `continue` 丢掉
            // —— `@Pt01(LOCAL, …)`（DLC/OPTIONPRINT.ERB:94）的 LOCAL 恒 0 就是这么来的。
            val param = store.userVar(baseName, meta.key)
            if (param == null) {
                writeSystemParam(meta, a, baseName, idx, slot)
                continue
            }
            if (param.spec.isConst) continue
            if (param.spec.isRef) {
                val callee = meta.name
                val argNo = a.position + 1
                // REF 位实参必须是变量（原版 ConvertArg：非 VariableTerm 报
                // RequireArrayBecauseRefArg，CalledFunction.cs:154-158）。非变量实参
                // （表达式字面量等）CallArg.name 为 null —— 原样报错，不再静默留空。
                val name = a.name
                    ?: throw CodeEE("@${callee}的第${argNo}个参数必须是是引用形式的数组变量")
                // 实参解析链同 `IdentifierDictionary.GetVariableToken`（spec: :429-495）：
                // 调用方私有用户变量 → 局部变量（LOCAL/LOCALS/ARG/ARGS）→ 系统数组，
                // 三层由 [resolveRefSource] 统一查表后交 [bindRef] 判型绑定。
                // 进帧前已解析过（[refSources]，按实参表下标）就只认那份快照 ——
                // 同一函数递归时现解析读到的是被调帧 scopeIn 之后的空引用。
                val src = if (refSources != null) refSources.getOrNull(ai) else resolveRefSource(name, callerKey)
                if (src == null) continue
                bindRef(param as RefUserVar, src, a.isStr, callee, argNo)
                continue
            }
            if (a.isFloat && !param.spec.isFloat) {
                // 浮点实参只能进浮点形参（原版 ConvertArg 装载期拒绝，CalledFunction.cs:174-198）。
                throw floatArgTypeError(meta.name, a.position + 1, param.spec.isStr)
            }
            if (param.spec.isStr != a.isStr) {
                // 原版 ConvertArg 的类型失配分派（CalledFunction.cs:174-198）：
                // str 实参 → int 形参一律拒绝（:176-179）；int 实参 → str 形参按
                // CompatiFuncArgAutoConvert 决定 TOSTR 包裹（:181-198）还是报错（:181-185）。
                if (!param.spec.isStr) throw strToIntArgError(meta.name, a.position + 1)
            }
            val dims = param.def.dims.size
            if (idx.size > dims) continue
            // 下标数组的长度必须**精确等于**维数（`checkElement` 按 `indices.size` 判维，
            // 多一格会报「需要 1 个下标（实际 4）」）。dims == 1 走复用缓冲，其余仍现分配。
            val indices = if (dims == 1) {
                bindIdx1[0] = if (idx.isEmpty()) 0L else idx[0]
                bindIdx1
            } else {
                LongArray(dims).also { arr -> for (k in idx.indices) arr[k] = idx[k] }
            }
            if (param.spec.isStr) {
                store.writeStr(baseName, indices, strArgValue(meta.name, a.position + 1, a, slot))
            } else if (param.spec.isFloat) {
                // `#DIMF` 浮点形参（4.981 fork 的第三型变量）：浮点实参按位型从整型桶
                // 重解释（[floatArgValue]）；int 实参则是原版允许的提升
                // （CalledFunction.cs:174-198 的 `Int to Float: auto-promote`，:186-190）。
                store.writeFloat(baseName, indices, floatArgValue(a, slot))
            } else {
                store.writeInt(baseName, indices, activeVm.getInt(slot))
            }
        }
        return true
    }

    /**
     * **系统/局部变量形参位**的写回（`@Pt01(LOCAL, …)`、`@CAN_COM702(PLAYER)` 一族）。
     *
     * ## 为什么需要这一档
     *
     * 原版 `ProcessState.cs:435-452` 逐位写的是 `call.TopLabel.Arg[i]` 这个**变量**，而
     * `Arg[i]` 是 `ErbLoader.parseLabel` 按形参项原文解析出的 `VariableTerm`（`:646-760`）
     * —— 名字是什么就写什么。`IdentifierDictionary.GetVariableToken`（`:429-495`）的查表顺序是
     * 「私有用户变量 → 局部变量（LOCAL/LOCALS/ARG/ARGS）→ 全局系统变量」，所以形参名可以
     * 是 `LOCAL`、`PLAYER`、`TARGET`、`RESULT` 这些**内建**变量。
     *
     * 旧实现只把 `ARG`/`ARGS` 单独接出来，其余一律 `store.userVar(...) ?: continue`：查不到
     * 用户变量就**静默丢掉该位**。语料实测 27 个形参位落在这条缝里
     * （`PLAYER` 11 / `TARGET` 7 / `LOCALS` 5 / `LOCAL` 3 / `RESULT` 1），
     * 其中 `@Pt01(LOCAL,ARG,ARGS,…)`（`DLC/OPTIONPRINT.ERB:94`）的 `LOCAL` 恒 0
     * ⇒ 补丁清单**全部**印「未启动」（2026-10-29 玩家反馈）。
     *
     * ## 下标形状
     *
     * 原版 1 维变量不带下标时补 `ZeroTerm`（`VariableParser.cs:156-168`，`LOCAL` → `LOCAL:0`），
     * 0 维变量（`RESULT`）不带下标。故按 [VarDef.argCount] 定形状：缺的位补 0，多的位
     * （原版装载期 `TooMany…VarArg`）保守跳过。
     *
     * ## 类型
     *
     * 与用户变量形参同一条 `ConvertArg` 口径（`CalledFunction.cs:174-198`）：str 实参 → int
     * 形参直接报错；int 实参 → str 形参按 `CompatiFuncArgAutoConvert` 包 TOSTR
     * （[strArgValue] 已含该配置分支）。
     */
    private fun writeSystemParam(meta: FuncMeta, a: CallArg, baseName: String, idx: LongArray, slot: Int) {
        val def = store.registry.def(baseName) ?: return
        val indices = shapeSystemParamIndices(def, idx) ?: return
        val argNo = a.position + 1
        if (def.type == VarType.STR) {
            if (a.isFloat) throw floatArgTypeError(meta.name, argNo, true)
            store.writeStr(baseName, indices, strArgValue(meta.name, argNo, a, slot))
        } else if (def.type == VarType.FLOAT) {
            // 浮点系统/局部形参位（`#DIMF` 同名内建变量）：同一浮点通道。
            store.writeFloat(baseName, indices, floatArgValue(a, slot))
        } else {
            requireIntSlotArg(meta.name, argNo, a)
            store.writeInt(baseName, indices, activeVm.getInt(slot))
        }
    }

    /**
     * [writeSystemParam] 的「已求值实参」版本（[bindPositionalValues] 走的重入方法通道）。
     *
     * 值来源不同（[Value] 列表 vs 调用方帧槽），逐位规则与 [writeSystemParam] 一致。
     */
    private fun writeSystemParamValue(
        meta: FuncMeta,
        argNo: Int,
        baseName: String,
        idx: LongArray,
        v: Value,
    ) {
        val def = store.registry.def(baseName) ?: return
        val indices = shapeSystemParamIndices(def, idx) ?: return
        if (def.type == VarType.STR) {
            store.writeStr(baseName, indices, strOfValue(meta, argNo, v))
        } else if (def.type == VarType.FLOAT) {
            store.writeFloat(baseName, indices, floatOfValue(meta, argNo, v))
        } else {
            store.writeInt(baseName, indices, intOfValue(meta, argNo, v))
        }
    }

    /**
     * 系统/局部变量形参位的**下标整形**：长度恒等于 [VarDef.argCount]（`checkElement` 按
     * `indices.size` 判维，多一格会报「需要 N 个下标（实际 M）」）。
     *
     * @return null = 形参给的下标个数超过变量维数（原版装载期 `TooMany…VarArg` 硬错误；
     *   本侧保守跳过，不猜）
     */
    private fun shapeSystemParamIndices(def: VarDef, idx: LongArray): LongArray? {
        val n = def.argCount
        if (idx.size > n) return null
        return when (n) {
            0 -> EMPTY_INDICES
            1 -> {
                // 单下标走复用缓冲（同 [bindIdx1] 的安全前提：store 只读不持有下标数组）。
                bindIdx1[0] = if (idx.isEmpty()) 0L else idx[0]
                bindIdx1
            }
            else -> LongArray(n).also { arr -> for (k in idx.indices) arr[k] = idx[k] }
        }
    }

    /** 0 维系统变量（`RESULT` 一类）的下标：长度 0，恒空。 */
    private val EMPTY_INDICES = LongArray(0)

    /**
     * 形参项的**解析结果**（PERF 2026-10-27）：把 `NAME[:n[:m]]` 的字符串拆解从
     * 「每次调用 × 每个实参」搬到「每个被调函数一次」。
     *
     * ## 为什么值得单独缓存
     *
     * 旧实现每个实参每次调用都要现做：`removeSuffix("$")`（1 个 String）+ `split(':')`
     * （1 个 ArrayList + 1 个 String[]）+ `parts.drop(1)`（再 1 个 ArrayList）+
     * `baseName.uppercase()`（1 个 String）+ `LongArray(dims)`。`CHARA_MOVEMENT` 一回合
     * 百万级调用 ⇒ 千万级短命对象，JFR 归因 `bindCallArgs` 自耗时 **5.91%**、
     * `onFunctionEnter` 整链 **11.65%**，几乎全是这些分配与随之而来的 GC。
     *
     * ## 为什么不需要失效
     *
     * 缓存的是**声明侧**的解析结果（`Program.paramNames(meta.index)` 的原文拆解），
     * 形参声明表在装载完成后不可变。变量的**解析**（`store.userVar(baseName, meta.key)`）
     * 仍逐次进行，因此迟到声明、私有/全局分流、REF 绑定这些与作用域相关的判定
     * 一条都没被绕过 —— 与 T2-61 的 `VarRef` 站点缓存同一条原则：
     * 只固化「声明」，不固化「作用域」。
     */
    private class ParamPlan(
        /** 形参变量名：去掉尾部 `$` 与下标段，已 trim。 */
        val baseName: String,
        upperName: String,
        /** 冒号后的常量下标（`NAME:1:2` → `[1, 2]`）；无下标 = 空数组。 */
        val constIdx: LongArray,
        /** 该形参位是否解析到 `#DIM REF` 私有用户变量；构建时算一次，判据同 `refUserParamAt`。 */
        val isRef: Boolean = false,
    ) {
        /** 形参是 `ARG`（整型实参桶）。 */
        val isArg: Boolean = upperName == ARG_VAR

        /** 形参是 `ARGS`（字符串实参桶）。 */
        val isArgs: Boolean = upperName == ARGS_VAR
    }

    /** 形参位 → [ParamPlan]；按 `meta.index` 索引，首次调用该函数时建表（见 [ParamPlan] 的失效说明）。 */
    private val paramPlans = arrayOfNulls<Array<ParamPlan?>?>(program.functions.size)

    /**
     * ARG/ARGS 与 `dims == 1` 用户变量共用的**单下标**复用缓冲。
     *
     * 安全性：`VariableStore.writeInt/writeStr` 只读下标数组，不持有它（REF 绑定持有的是
     * **变量名**，不是下标）；单线程语义（ADR-003）下同一时刻只有一次绑定在写它。
     */
    private val bindIdx1 = LongArray(1)

    /**
     * 形参位 → [ParamPlan]；按 `meta.index` 索引，首次调用该函数时建表。
     *
     * @return `null` = 该函数**没有头部形参名**（`Program.paramNames` 为空）。这条判据
     *   原来由调用方每次 `paramNames(meta.index).isEmpty()` 现查，现在并进本函数的
     *   「未命中即建表」一次里 —— 无形参的函数（语料里占多数）因此每次调用省掉一次
     *   惰性函数表查询 + 一次 `List` 判空。
     */
    private fun paramPlansOf(meta: FuncMeta): Array<ParamPlan?>? {
        val idx = meta.index
        if (idx < 0 || idx >= paramPlans.size) return buildParamPlans(meta)
        if (!useParamPlans) return buildParamPlans(meta)
        val cached = paramPlans[idx]
        if (cached != null) return cached.takeIf { it.isNotEmpty() }
        val built = buildParamPlans(meta)
        paramPlans[idx] = built
        return built.takeIf { it.isNotEmpty() }
    }

    /**
     * [ParamPlan] 缓存的开关（缺省开）。`-Dkotera.perf.noParamPlans=true` 关掉。
     *
     * 与 `Vm.useStmtMemo` 同一理由：只服务**同窗口 A/B**（跨窗口读数在本项目已被证伪，
     * 见 `CONTRACT-T2` T2-62 回执第 4 条）。关掉时走 [buildParamPlans] 的即时版本，
     * 语义与优化前逐字相同，只是每实参每次调用重新拆一次字符串。构造期读一次 ⇒ 热路径零成本。
     */
    private val useParamPlans: Boolean = !java.lang.Boolean.getBoolean("kotera.perf.noParamPlans")

    private fun buildParamPlans(meta: FuncMeta): Array<ParamPlan?> {
        val names = program.paramNames(meta.index)
        return Array(names.size) { p ->
            val parts = names[p].removeSuffix("$").split(':')
            val baseName = parts[0].trim()
            ParamPlan(
                baseName = baseName,
                upperName = baseName.uppercase(),
                constIdx = foldParamSubscripts(parts.drop(1), meta.name),
                isRef = store.userVar(baseName, meta.key)?.spec?.isRef == true,
            )
        }
    }

    /**
     * 形参项的下标段（`NAME:n[:m]` 里冒号后的原文）→ 常量下标数组（CMP-85A）。
     *
     * ## 原版口径：这是**装载期**判定
     *
     * `ErbLoader.parseLabel` 逐位取形参项的 `VariableTerm`：不是引用型且
     * `!variableTerm.isAllConst` ⇒ `ArgSubscriptOnlyConst`
     * （`ErbLoader.cs:690-693` → `:773-775`），外层模板 `FuncArgError`
     * （`ErbLoader.cs:768`；`Lang.cs:2446`）。文案取本作 zhs 语言表
     * （`lang.emuera-zhs.xml`）：`:566` = `函数"@{0}"的参数错误:{1}`、
     * `:576` = `函数定义的参数下标必须指定为一个常量`。
     *
     * ## 生产者侧已于解析期拒绝；这里只留防御
     *
     * `LineParser.extractLabelParamRefs`（2026-10-24，CMP-85A）现在按顶层 `:` 分段、
     * 用 `ExprParser.reduceIntegerTerm` 归约每段，结果必须是 `IntLiteral`，否则解析期直接抛
     * `StmtParseException`（官方 zhs「函数定义的参数下标必须指定为一个常量」+ `ArgSubscriptOnlyConst`）；
     * `tokenText` 也已改为收整个 token 列表，`OUT:1+1` 的原文会完整保留、不再被截成 `OUT:1`。
     * 所以运行期正常不会再走到这里；本函数保留作**手构 `FuncSig` / 旧产物**的防御：
     * 十进制整数之外的形态一律按非 const 报错（旧形态是**静默跳过整位写回**，
     * 形参保留旧值、调用方无从察觉）。
     *
     * @param rawSubs 冒号后的各段原文（`@FA(OUT:1:2)` → ["1", "2"]）
     * @param callee 被调函数名（报错文案用）
     */
    private fun foldParamSubscripts(rawSubs: List<String>, callee: String): LongArray {
        if (rawSubs.isEmpty()) return LongArray(0)
        return LongArray(rawSubs.size) { k ->
            rawSubs[k].trim().toLongOrNull() ?: throw CodeEE(
                "函数\"@$callee\"的参数错误:函数定义的参数下标必须指定为一个常量",
            )
        }
    }

    /**
     * 省略形参位的**装载期隐式默认值**（原版 `FunctionLabelLine.Def[i]` 的 0/"" 形态）。
     *
     * `ErbLoader.parseLabel` 对每个头部形参先取 `[变量, 默认表达式]` 对（:661-676）；
     * 默认表达式是 NullTerm（没有 `= `，或 `= ` 后为空）时：`flag` = 形参是 `ARG`/`ARGS`
     * 或私有变量（:714）→ `Def[i]` 仍写成 `SingleLongTerm(0)` / `SingleStrTerm("")`
     * （:716-722），否则保持 null。于是 ConvertArg 的省略分支（CalledFunction.cs:165-173）
     * 只对「非 ARG/ARGS/私有的形参」才会落到 CanNotOmitArg；其余省略位拿到的是
     * 非 null 的 Def，照常按位写回（ProcessState.cs:443-450）。
     *
     * 本函数在绑定点复刻这个写回：
     * - `ARG`/`ARGS` 形参 → 写 0 / ""；
     * - 私有用户变量形参 → 按声明类型写 0 / ""；
     * - 其余（全局/系统变量形参、查不到的形参名）→ 返回 false，由调用方按
     *   CompatiFuncArgOptional 报错或跳过。默认值只允许出现在 ARG/ARGS/私有形参上
     *   （ErbLoader.cs:729-732 → `ArgCanOnlyPrivVar` :771-772），所以这些形参的
     *   `Def[i]` 必为 null。
     *
     * @return true = 已按隐式默认写回（省略合法，调用方继续下一位）；
     *   false = 该位没有默认值可用，省略合法性由配置决定。
     */
    private fun bindOmittedArgDefault(paramName: String, meta: FuncMeta, position: Int): Boolean {
        // 形参项原文 `NAME[:n[:m]]`：与 [bindCallArgs] 主循环同一解析口径。
        val parts = paramName.removeSuffix("$").split(':')
        val baseName = parts[0].trim()
        val idx = foldParamSubscripts(parts.drop(1), meta.name)
        // 被调侧 `Def[position]` 优先（PC: CALLFORM 族同样按它顶替，
        // 见 ctor 的 [callDefaults] KDoc）；null 才落隐式 0/""。
        return bindOmittedArgDefault(baseName, idx, meta, explicitDefaultAt(meta, position))
    }

    /**
     * 零实参调用点（`_CALL`/`_CALL_BY_NAME` 的 b 实参数 = 0，无调用点实参表）的逐位省略绑定。
     *
     * 原版 `ConvertArg` 对 `srcArgs.Count == 0` 仍逐位判定（CalledFunction.cs:133-200）：
     * 省略位 = 装载期 `Def[i]`，而 `Def[i]` 对 ARG/ARGS/私有形参的无显式默认位是
     * `0`/`""`（ErbLoader.cs:714-722）⇒ **每次零参调用都把被调 ARG/ARGS 复位**。
     * REF 形参省略 = `CanNotOmitRefArg` 硬错误（:150-153）；其余形参按
     * `CompatiFuncArgOptional` 报错或跳过（:165-172）。
     *
     * 走 [ParamPlan] 缓存，热路径（ARG/ARGS 且无下标）零分配。
     */
    private fun bindZeroArgImplicitDefaults(meta: FuncMeta) {
        val plans = paramPlansOf(meta) ?: return
        for (p in plans.indices) {
            val plan = plans[p]!!
            val idx = plan.constIdx
            // 零参调用同样按被调 `Def[p]` 顶替（PC: CalledFunction.cs:167 与名字形态无关）
            val def = explicitDefaultAt(meta, p)
            if (plan.isArg) {
                bindIdx1[0] = if (idx.isEmpty()) 0L else idx[0]
                store.writeInt(ARG_VAR, bindIdx1, intDefaultOf(def))
                continue
            }
            if (plan.isArgs) {
                bindIdx1[0] = if (idx.isEmpty()) 0L else idx[0]
                store.writeStr(ARGS_VAR, bindIdx1, strDefaultOf(def))
                continue
            }
            if (refUserParamAt(plan.baseName, meta) != null) {
                throw CodeEE.keyed(LangKey.CanNotOmitRefArg, meta.name, p + 1)
            }
            if (bindOmittedArgDefault(plan.baseName, idx, meta, def)) continue
            if (!funcArgCompat(ConfigKey.CompatiFuncArgOptional)) {
                throw cannotOmitArgError(meta.name, p + 1)
            }
        }
    }

    /**
     * 被调 `Def[i]` 的整型取值（null / 非整型形态 ⇒ 0 = 原版 `SingleLongTerm(0)`，
     * spec: ErbLoader.cs:714-722）。
     */
    private fun intDefaultOf(default: Expr?): Long = when (default) {
        is IntLiteral -> default.value
        // 浮点默认值只会出现在 `ARGF` 形参上（本函数不写浮点桶），这里按 PC 的
        // 整型转换口径取整，不引入 `EvalContext`（本层没有求值上下文）。
        is FloatLiteral -> default.value.toLong()
        else -> 0L
    }

    /** 被调 `Def[i]` 的字符串取值（null / 非字符串形态 ⇒ "" = 原版 `SingleStrTerm("")`）。 */
    private fun strDefaultOf(default: Expr?): String = (default as? StrLiteral)?.value ?: ""

    /**
     * 被调 `Def[i]` 的浮点取值（只用于 `ARGF` 形参）：null / 非浮点形态 ⇒ 0.0
     * （原版 `SingleFloatTerm(0.0)`）。折出的 [FloatLiteral] 在 [LineParser.foldLiteralDefault]
     * 已按原版 `Restructure` 定值；这里只把它写进每函数一份的浮点局部槽。
     */
    private fun floatDefaultOf(default: Expr?): Double = (default as? FloatLiteral)?.value ?: 0.0

    /** [bindOmittedArgDefault] 的已解析形态（形参名与常量下标来自 [ParamPlan] / 调用点原文）。 */
    private fun bindOmittedArgDefault(
        baseName: String,
        idx: LongArray,
        meta: FuncMeta,
        default: Expr? = null,
    ): Boolean {
        // 原版 `Def[i]` 就是装载期折定的 `SingleTerm`（ErbLoader.cs:728）；这里已由
        // [CallDefaults] 收到字面量形态，直接取它的值，缺省（null）才落隐式 0/""。
        val intValue = intDefaultOf(default)
        val strValue = strDefaultOf(default)
        val sysName = baseName.uppercase()
        if (sysName == ARG_VAR) {
            bindIdx1[0] = if (idx.isEmpty()) 0L else idx[0]
            store.writeInt(ARG_VAR, bindIdx1, intValue)
            return true
        }
        if (sysName == ARGS_VAR) {
            bindIdx1[0] = if (idx.isEmpty()) 0L else idx[0]
            store.writeStr(ARGS_VAR, bindIdx1, strValue)
            return true
        }
        // ARGF（浮点实参桶）：省略位取装载期折出的 FloatLiteral，写进每函数一份的
        // 1 维浮点局部槽（VariableStore.builtinFloatEntry 的 L_FLOAT 支，spec:
        // VariableLocal.cs 的 ARGF 支只读 func.ArgFloatLength）。 ARG/ARGS 各自独占
        // 整型/字符串桶，ARGF 是独立的一列 —— 不能借用 ARG 的 intDefaultOf 取整。
        // 构造期已按 declaredLength(refs, ARGF_VAR, …) 登记长度，这里按位写不越界。
        if (sysName == ARGF_VAR) {
            bindIdx1[0] = if (idx.isEmpty()) 0L else idx[0]
            store.writeFloat(ARGF_VAR, bindIdx1, floatDefaultOf(default))
            return true
        }
        val param = store.userVar(baseName, meta.key) ?: return false
        return bindPrivateArgDefault(param, baseName, idx, OmittedValues(intValue, strValue, default))
    }

    /** 省略位的三态取值：整型列值 / 字符串列值 / 原始默认值表达式（浮点列要按表达式取 Double）。 */
    private class OmittedValues(val int: Long, val str: String, val default: Expr?)

    /**
     * [bindOmittedArgDefault] 的**私有用户变量形参位**尾段（`#DIM`/`#DIMS`/`#DIMF` 私有形参）。
     *
     * 判序与 [com.kotera.port.core.vars.DimSpec] 的 KDoc 同源（`isFloat` 优先于 `isStr`）：
     * `#DIMF` 私有形参要写浮点列，落进 `writeInt` 会抛「变量 … 是浮点变量，不能写入整数」。
     *
     * 不写值（返回 false，交调用方落旧口径）的三种位：
     * - `CONST`：装载期就不许给常量形参默认值；
     * - `REF`：REF 位在调用方先判（CanNotOmitRefArg），且装载期禁止给 REF 形参默认值
     *   （ErbLoader.cs:756-758 → RefArgCanNotInitialize）；
     * - 非私有：`@Pt01(LOCAL, …)` 一类内建变量形参由 [writeSystemParam] 另有通道。
     *
     * 下标位多于声明维数（`idx.size > dims`）时**不写也不报**，只报「已接手」= true：
     * 原版省略位就是 `Def[i]` 定值，多余下标属于调用点本身越界，由运行期读该位时再判。
     */
    private fun bindPrivateArgDefault(
        param: UserVar,
        baseName: String,
        idx: LongArray,
        values: OmittedValues,
    ): Boolean {
        val writable = !param.spec.isConst && !param.spec.isRef && param.spec.isPrivate
        if (writable && idx.size <= param.def.dims.size) {
            val indices = LongArray(param.def.dims.size)
            for (k in idx.indices) indices[k] = idx[k]
            when {
                param.spec.isFloat -> store.writeFloat(baseName, indices, floatDefaultOf(values.default))
                param.spec.isStr -> store.writeStr(baseName, indices, values.str)
                else -> store.writeInt(baseName, indices, values.int)
            }
        }
        return writable
    }

    /**
     * 某个形参位的**装载期显式默认值**（原版 `TopLabel.Def[i]`，spec: ErbLoader.cs:728）。
     *
     * null = 该位没有可注入的默认值（表里为空位 / 函数不在表里 / 未接线）⇒ 调用方落
     * [bindOmittedArgDefault] 的隐式 0/""（等价于原版 `Def[i]` 的 `SingleLongTerm(0)` /
     * `SingleStrTerm("")`，ErbLoader.cs:714-722）。
     *
     * 只在**省略位**上调用（`present == false` 或超出调用点实参数），热路径的
     * 已给实参位不付这次查表成本。
     */
    private fun explicitDefaultAt(meta: FuncMeta, position: Int): Expr? {
        if (callDefaults.isEmpty()) return null
        return callDefaults[meta.key]?.getOrNull(position)
    }

    /**
     * 用户函数实参兼容开关的**现读**（每次绑定现取；不在注册期捕获、不建第二份配置真相）。
     *
     * 条目表走 [ConfigMethods.store] 的 `store.aux` 槽 —— 与 GETCONFIG / 运行期词法配置
     * 同一份 `ConfigData` 镜像（[runtimeLexerConfig] 同源）：三层链（default → emuera →
     * fixed）已由宿主装配重放进该槽，本函数只读条目的 `bool()` 现值。
     *
     * spec：`Config.CompatiFuncArgAutoConvert` / `Config.CompatiFuncArgOptional` 是进程级
     * 静态字段（Config.cs:157、:159），由 `Config.SetConfig` 从条目表回填（:374-375）；
     * 两条目出厂默认均 false（ConfigData.cs:108-109），本作 `emuera.config` 为
     * `AUTO TOSTR CONVERSION FOR USER FUNCTION ARGUMENTS:YES` /
     * `ALLOW ARGUMENTS OMISSION FOR USER FUNCTIONS:NO`（第 62/61 行）。
     */
    private fun funcArgCompat(key: ConfigKey): Boolean =
        ConfigMethods.store(store.aux, effectiveBuiltinHost).itemOf(key).bool()

    /**
     * 原版 `Config.GetConfigName` 的字符串形态（Config.cs:291-294 →
     * ConfigData.cs:204-214：`item.Text + "/" + item.EngText`，两段在注册期被
     * `ToUpperInvariant`，本侧 [com.kotera.port.core.config.ConfigSpec.upperJpLabel] /
     * [com.kotera.port.core.config.ConfigSpec.upperEnLabel] 同形）。
     *
     * 用途 = CanNotOmitArgWithMessage / CanNotConvertIntToStr 文案里的
     * 「兼容性配置「{2}」」占位（CalledFunction.cs:170、:183）。
     */
    private fun funcArgConfigName(key: ConfigKey): String {
        val spec = ConfigMethods.store(store.aux, effectiveBuiltinHost).itemOf(key).spec
        return spec.upperJpLabel + "/" + spec.upperEnLabel
    }

    /** 条目表布尔项的现读（与 [funcArgCompat] 同一条 `store.aux` 链，不建第二份配置真相）。 */
    private fun configBool(key: ConfigKey): Boolean =
        ConfigMethods.store(store.aux, effectiveBuiltinHost).itemOf(key).bool()

    /**
     * `Config.CompatiCallEvent`（`ConfigCode.cs:75` = 71；条目出厂默认 false
     * `ConfigData.cs:105`；本作 `emuera.config:58` = `ALLOW CALL ON EVENT FUNCTIONS:NO`）
     * 的现读。`Config.cs:376` 由 `SetConfig` 从条目表回填静态字段，故运行期取值 = 条目现值。
     *
     * 全仓消费点（2026-10-24 按键名 grep 穷举，reference/emuera-cs 全仓）：
     * - 条目/UI 面（非行为）：`ConfigCode.cs:75`、`ConfigData.cs:105`、
     *   `Config.cs:161`（属性声明）与 `:376`（回填）、`ConfigDialog.cs:745/953/957/1256/1264`；
     * - **运行期行为开关只有两处**（都在 LabelDictionary，均为"把事件标签同时登记进
     *   `noneventLabelDic`"）：`:70-73`（`SortLabel`，逐文件增量登记，ErbLoader.cs:517 调用）
     *   与 `:181-184`（`SortLabels`，全量重排，ErbLoader.cs:574 调用——**最终态由它决定**，
     *   增量登记被 `:165-167` 的 clear 后重建覆盖）；
     * - `CalledFunction.cs:102`：`CALL` 落到事件名那条 CodeEE 的 `{1}` 占位（**文案**用，
     *   不是行为开关 —— 行为分叉只由上面两处登记决定）。
     *
     * 行为分叉的唯一形态 = 「按名查非事件表（`GetNonEventLabel`，LabelDictionary.cs:359-366）
     * 时，事件名从查不到变成查到第一条成员（`value2[0]`，`FunctionLabelLine.CompareTo`
     * 排序首条，FunctionLabelLine.cs:85-96）」。该表的全部运行期读者：
     * - `CalledFunction.cs:93-114`（`CallFunction`）：命中即当**普通函数**建帧
     *   （`IsEvent=false`，只执行那一条成员）—— CALL / CALLFORM / TRYCALL / JUMP
     *   与 BEGIN 的非事件分支（`Process.cs:2090-2099`）同路；
     * - `CalledFunction.cs:71-75`（`CallEventFunction`）：事件名在 eventLabelDic 仍命中
     *   ⇒ 事件派发不受影响；仅非事件名走这条（CalleventToNonEventFunc）；
     * - `IdentifierDictionary.cs:554-575`（`GetFunctionMethod(userDefinedOnly: true)`，
     *   CALLF / CALLFORMF / TRYCALLF 与 GETMETH / GETMETHS 共用）：非方法事件名
     *   ⇒ CallfNonMethodFunc（:557-560），事件方法 ⇒ 可调用（:561-564）；
     * - `FunctionMethodCreator.cs:8248-8280` / `:8282-8302`（EXISTFUNCTION 两形态）、
     *   `:8555-8569` / `:8597-8611`（GETMETH / GETMETHS）、EnumNameMethod 的 FUNCTION 源
     *   `NoneventKeys`（`LabelDictionary.cs:30`，:280）——符号查询族；
     * - `IdentifierDictionary.cs:520`（`GetOverloadedList`，仅诊断面）。
     *
     * 移植侧的等价判定见 [firstEventMember]；各调用点的分叉落地见 [eventAsNonEvent]、
     * [resolveMethodIndex]、[resolveForMethod]、[tryCallF] 与 userFunctionKinds 的投影。
     */
    private fun compatiCallEvent(): Boolean = configBool(ConfigKey.CompatiCallEvent)

    /**
     * `CompatiCallEvent` 为真时事件名在非事件表里的那一条 ——
     * `LabelDictionary.cs:181-184` 的 `noneventLabelDic.Add(key, value2[0])`：
     * `value2` 按 `FunctionLabelLine.CompareTo`（`:85-96`：FileIndex → LineNo → Index）排序，
     * 故取**装载最早**的成员；`CalledFunction.cs:110-114` 以它为 TopLabel/CurrentLabel 建帧。
     *
     * 移植侧等价取值 = `eventCallOrder` 中 `defIndex` 最小者（defIndex = 全语料装载序号）。
     * 注意：不能直接用 `table.nonEvent(key)` —— 生产侧车为事件名额外编了一个
     * 「事件入口」合成函数（`CorpusCompile.kt:500-513` 的 `compileEventEntry`，
     * `FuncMeta.isEvent=false`），它会把事件名顶成 NON_EVENT 并**执行全部成员**，
     * 与 `value2[0]`（单成员）和 NO 分支（CodeEE）都不符。
     *
     * TODO(verify)：`defIndex` 序与 `(FileIndex, LineNo, Index)` 序不一致时（多文件装载序
     * ≠ 文件号序）会取到不同成员。**本语料事件名恰为多定义**（2026-10-24 grep 实测：
     * `IdentifierDictionary.cs:76-84` 的 9 个事件名里 EVENTTRAIN 有 10+ 条定义、
     * EVENTLOAD 7+ 条、EVENTFIRST 2 条，跨 fromEN/QOL/DLC 多文件）⇒ 该排序差在 YES 态
     * 结构上可达；本作 `emuera.config:58` = NO，分叉整体关闭，不可观测。
     *
     * 另登记一条官方 bug（ADR-005，YES 态才触发）：增量登记路径 `SortLabel`
     * （LabelDictionary.cs:70-73）对**同名的第二条事件标签**用 `Dictionary.Add`
     * （`:72`）会抛 ArgumentException —— ErbLoader.cs:517 逐文件调用它，本语料多文件
     * 重复定义事件名 ⇒ YES 态下原版在装载期即崩。移植侧没有逐文件增量登记的对应面
     * （FunctionTable 一次性合并），不复刻该崩溃；NO 态不可达。
     */
    private fun firstEventMember(key: String): FuncMeta? = symbolCatalog?.eventMembersOf(key)?.firstOrNull()
        ?.let { table.byFunctionIndex(it.physicalIndex) }
        ?: if (symbolCatalog == null) table.eventCallOrder(key)?.minByOrNull { it.defIndex } else null

    /**
     * `CompatiCallEvent` 分叉的**唯一判定点**（`CALL` / `CALLFORM` / `TRYCALL` /
     * BEGIN 状态机四条按名解析路径共用，避免四处各写一份）：
     * - 名字不是事件名 → null，调用方走原来的 `classify` 三态；
     * - 是事件名且开关为真 → 返回"已登记进非事件表"的那条成员（[firstEventMember]）；
     * - 是事件名且开关为假 → 抛 CallToEventFunc（`CalledFunction.cs:100-103`）。
     *
     * 方法名判（`CalledFunction.cs:106-109`）放在这里：事件标签若同时带 `#FUNCTION`，
     * 原版两条分支都会走到 CallToUserFunc。
     */
    private fun eventAsNonEvent(key: String): FuncMeta? {
        val member = firstEventMember(key) ?: return null
        if (!compatiCallEvent()) throw eventCallError(key)
        if (member.isMethod) throw methodCallError(member)
        return member
    }

    /**
     * int 实参自动转字符串的取值 —— 与内建 TOSTR 的一参形态同一条格式化实现：
     * `core/fn/PureMethods.kt` 的 [formatDotNet]（空格式 = `Long.toString()`），
     * 与 spec: FunctionMethodCreator.cs:5484-5486 的 `intValue.ToString()` 同口径。
     * 不另写数字格式（MONEYSTR/TOSTR 的格式串实现也只有那一份）。
     */
    private fun intArgToStr(value: Long): String = formatDotNet(value, "", "TOSTR")

    /**
     * 字符串形参位的实参值：实参本是 str 直接取；int 实参按 `CompatiFuncArgAutoConvert`
     * 自动包 TOSTR（spec: CalledFunction.cs:181-198；:186-189 取内建 TOSTR、:190-197 包
     * `FunctionMethodTerm`），开关关闭时抛 CanNotConvertIntToStr（:181-185，文案 :183 带
     * 配置双语名）。
     */
    private fun strArgValue(callee: String, argNo: Int, a: CallArg, slot: Int): String {
        if (a.isStr) return activeVm.getStr(slot)
        return intToStrArgValue(callee, argNo, activeVm.getInt(slot))
    }

    /**
     * 实参位的**浮点值**（`#DIMF` 形参通道）。
     *
     * 帧槽没有浮点列，浮点实参由编译相位以 `doubleToRawLongBits` 位型落进 int 桶
     * （[CallArg.isFloat]，见 `ErbProgramCompiler.evalTempFloatBits` / `Vm._EVAL_FLOAT`），
     * 这里按位型重解释；非浮点实参则按原版 `Int to Float: auto-promote`
     * （CalledFunction.cs:174-198，`:186-190`）提升。
     */
    private fun floatArgValue(a: CallArg, slot: Int): Double {
        val raw = activeVm.getInt(slot)
        return if (a.isFloat) java.lang.Double.longBitsToDouble(raw) else raw.toDouble()
    }

    /**
     * 浮点实参 → 非浮点形参的类型失配（原版 `CanNotConvertFloatToInt` /
     * `CanNotConvertFloatToStr`，装载期即报；本侧在绑定点报，是可观察行为的等价落点
     * —— 两边都中止执行，见 [bindCallArgs] 的 KDoc）。
     */
    private fun floatArgTypeError(callee: String, argNo: Int, toStr: Boolean): CodeEE =
        CodeEE(
            if (toStr) {
                "不能将\"@$callee\"的第${argNo}个参数从浮点型转换为字符串型"
            } else {
                "不能将\"@$callee\"的第${argNo}个参数从浮点型转换为整型"
            },
        )

    /** 帧槽实参 → 整型形参位的失配前置检查（str/浮点实参都按原版口径拒）。 */
    private fun requireIntSlotArg(callee: String, argNo: Int, a: CallArg) {
        if (a.isStr) throw strToIntArgError(callee, argNo)
        if (a.isFloat) throw floatArgTypeError(callee, argNo, false)
    }

    /**
     * 已求值实参（[Value]）→ 整型形参位：与帧槽通道的 [strToIntArgError] /
     * [floatArgTypeError] 同一套失配口径（`CalledFunction.cs:174-198`）。
     */
    private fun intOfValue(meta: FuncMeta, argNo: Int, v: Value): Long = when (v) {
        is Value.IntV -> v.v
        is Value.FloatV -> throw floatArgTypeError(meta.name, argNo, false)
        is Value.StrV -> throw strToIntArgError(meta.name, argNo)
    }

    /** 已求值实参 → 字符串形参位（int 走 `TOSTR` 兼容档；float 按原版拒绝）。 */
    private fun strOfValue(meta: FuncMeta, argNo: Int, v: Value): String = when (v) {
        is Value.StrV -> v.v
        is Value.IntV -> intToStrArgValue(meta.name, argNo, v.v)
        is Value.FloatV -> throw floatArgTypeError(meta.name, argNo, true)
    }

    /** 已求值实参 → 浮点形参位（`Int to Float: auto-promote`，CalledFunction.cs:186-190）。 */
    private fun floatOfValue(meta: FuncMeta, argNo: Int, v: Value): Double = when (v) {
        is Value.FloatV -> v.v
        is Value.IntV -> v.v.toDouble()
        is Value.StrV -> throw strToIntArgError(meta.name, argNo)
    }

    /**
     * int 实参 → str 形参的转换本体 + 报错文案（`Lang.Error.CanNotConvertIntToStr`，
     * CalledFunction.cs:181-198；文案 zhs:686 —— 「从整转换为字符串型型」的重复「型」
     * 是官方原文，按 ADR-005 照抄）。
     *
     * 三条实参通道共用这一份：调用点帧槽（[strArgValue]）、逐位值列表
     * （[bindPositionalValues]）、旧类型桶（本函数无消费方时由前者兜住）——
     * 抄成多份就等于给这条官方错字留了「被顺手改对」的口子。
     */
    private fun intToStrArgValue(callee: String, argNo: Int, value: Long): String {
        if (!funcArgCompat(ConfigKey.CompatiFuncArgAutoConvert)) {
            throw CodeEE(
                "不能将\"@$callee\"的第${argNo}个参数从整转换为字符串型型" +
                    "(此警告可以用兼容性配置「${funcArgConfigName(ConfigKey.CompatiFuncArgAutoConvert)}」来无视)",
            )
        }
        return intArgToStr(value)
    }

    /**
     * str 实参 → int 形参的调用点错误：`Lang.Error.CanNotConvertStrToInt`
     * （spec: CalledFunction.cs:176-179，实参 = 被调标签名 / 头部形参位 1 基）。
     * 文案取本作 zhs 语言表（`lang.emuera-zhs.xml:685` =
     * `不能将"@{0}"的第{1}个参数从字符串型转换为整型`，与既有 CanNotOmitRefArg 同源）。
     */
    private fun strToIntArgError(callee: String, argNo: Int): CodeEE =
        CodeEE("不能将\"@$callee\"的第${argNo}个参数从字符串型转换为整型")

    /**
     * 省略非 REF 实参且 `CompatiFuncArgOptional` 关时的调用点错误：
     * `Lang.Error.CanNotOmitArgWithMessage`（spec: CalledFunction.cs:168-172，实参 =
     * 被调标签名 / 头部形参位 1 基 / `Config.GetConfigName(CompatiFuncArgOptional)` :170）。
     * 文案取本作 zhs 语言表（`lang.emuera-zhs.xml:684`）。
     */
    private fun cannotOmitArgError(callee: String, argNo: Int): CodeEE =
        CodeEE(
            "@${callee}的第${argNo}个参数不能省略" +
                "(此警告可以用兼容性配置「${funcArgConfigName(ConfigKey.CompatiFuncArgOptional)}」来无视)",
        )

    /**
     * REF 目标绑定（`ReferenceToken.SetRef`，spec: ReferenceToken.cs:125-128）。
     *
     * 原版绑的是 CLR 数组对象本身：多维 `long[,]`/`long[,,]` 自带形状，被调的
     * `GetIntValue`/`SetValue` 用 `array[i, j]` 直接寻址（spec: VariableData.cs:2389-2417 /
     * :2458-2488），`CheckElement`/`GetLength` 也问数组本体（spec: ReferenceToken.cs:32-76）。
     * 本移植的存储是行主序压平的一维数组，形状在数组本体上不可见，故必须把
     * [RefSource.dims]（**元素维**，见 [com.kotera.port.core.vars.VarDef.dims]）一起交给
     * [RefUserVar.bindInt]/[RefUserVar.bindStr]，否则被调只能用「全 0 下标」。
     *
     * 目标可以是用户变量、**系统数组**（`TSTR`/`SAVESTR`/`GLOBALS`/`RESULTS` 等全局 1D/2D/3D）与
     * **局部数组**（`LOCAL`/`LOCALS`/`ARG`/`ARGS`）：原版实参按 `IdentifierDictionary.GetVariableToken`
     * 解析（spec: :429-495），`GetArray()` 对局部变量还会惰性分配（spec: VariableData.cs:1202-1209 /
     * :1279-1285）—— 见 [resolveRefSource] / [com.kotera.port.core.vars.VariableStore.refBindTarget]。
     * 真机红 L①（`SPLIT_F(..., LOCALS)`，qol_skipmove.ERB）正是这一档：旧实现只查用户变量，
     * 解析不到就 `continue`，被调首读才抛 EmptyRefVar。
     *
     * **调用点校验**（原版在 `CalledFunction.ConvertArg` → `ReferenceToken.MatchType`，
     * spec: CalledFunction.cs:159-162 / ReferenceToken.cs:130-169，失败即 CodeEE、文案
     * 用 NumberOfArg 包装成「@函数名 的第N个参数:…」，lang.emuera-zhs.xml）：
     * 旧实现把常量/角色变量/类型不符/维度不符一律**静默跳过绑定**，REF 留空推迟到
     * 被调首次读才报 EmptyRefVar —— 与原版「调用点即报、报因明确」可证偏离，现按原版
     * 分支逐条复刻（顺序即 MatchType 的分支顺序）：
     * * 0 维实参（`Dimension == 0`，CalledFunction.cs:154-158）→
     *   RequireArrayBecauseRefArg（此判在 MatchType 之前，不带 NumberOfArg 包装）；
     * * 伪变量（`rother.IsCalc`，ReferenceToken.cs:138-142）→「无法引用伪变量」；
     * * 常量（`rother.IsConst`，:143-147）→「无法引用常量」；
     * * 角色变量（`allowChara: false`，:153-157）→「无法引用角色变量」；
     * * 整型/字符串不符（`IsInteger` 不同，:158-162）→「无法引用类型不同的变量」；
     * * 维数不符（`Dimension` 不同，:163-167）→「无法引用维度不同的数组变量」；
     * * REF 转发时源 REF 未绑定（`GetArray()` 抛 EmptyRefVar，ReferenceToken.cs:116-123）
     *   →「引用类型变量”…“缺少引用对象」。
     * 全局 REF 引用调用方局部变量（`!base.IsPrivate && rother.IsPrivate/IsLocal`，
     * ReferenceToken.cs:148-152）不在本面：ERB 函数头形参一律私有（GLOBAL 关键字在
     * ERB 内被 CanNotUseKeywordLocalVar 拒绝，UserDefinedVariableData.cs:171-175）。
     */
    private fun bindRef(
        target: RefUserVar,
        src: RefSource,
        isStr: Boolean,
        callee: String,
        argNo: Int,
    ) {
        fun fail(msg: String): Nothing = throw CodeEE("@${callee}的第${argNo}个参数:$msg")
        // 0 维实参先于 MatchType（spec: CalledFunction.cs:154-158，RequireArrayBecauseRefArg，
        // 文案不带 NumberOfArg 包装）。
        if (src.dims.isEmpty()) {
            throw CodeEE("@${callee}的第${argNo}个参数必须是是引用形式的数组变量")
        }
        // 以下分支与顺序照 `ReferenceToken.MatchType`（spec: ReferenceToken.cs:130-169）。
        if (src.def.storage == Storage.PSEUDO) fail("无法引用伪变量") // :138-142
        if (src.isConst) fail("无法引用常量") // :143-147
        // ConvertArg 恒以 allowChara: false 调用（spec: CalledFunction.cs:159），故角色变量一律拒绝
        // （spec: ReferenceToken.cs:153-157）；SetTransporter 里的 chara 分支（UserDefinedFunctionArgument.cs:46-54）
        // 因此对用户函数实参不可达。
        if (src.def.isCharacterData) fail("无法引用角色变量")
        // MatchType 的比较对象是 REF 形参 token vs 实参 token（ReferenceToken.cs:158-162），
        // 不是实参自己跟自己 —— isStr 来自实参，必须对 target 比。
        if (target.spec.isStr != isStr) fail("无法引用类型不同的变量")
        if (src.dims.size != target.spec.dims.size) fail("无法引用维度不同的数组变量")
        if (src.isRefSource) {
            // REF 转发：把源 REF 的目标（连同形状）再绑一层，源 REF 未绑即抛 EmptyRefVar
            // （原版 GetArray 在**调用点**取数组，spec: ReferenceToken.cs:116-123；
            // SetTransporter 路径 UserDefinedFunctionArgument.cs:45-58）。
            // 目标数组取 [RefSource] 在解析时留的**快照**，不现读持有者：同一函数递归
            // （callerKey == calleeKey）时两边共用同一个 RefUserVar 实例，被调帧的
            // scopeIn 已把 target 清空 —— 现读只能读到空引用（真机红：五子棋
            // `GOMOKU_ALPHABETA` 自递归 → 「引用类型变量"BOARD"缺少引用对象」）。
            // 形状必须一并转发，否则二维 REF 链会在下游退化成「只取第一个下标」
            // （spec: ReferenceToken.cs:58-76 按 GetLength(d) 逐维判界）。
            if (isStr) {
                val arr = src.strs
                    ?: throw CodeEE("引用类型变量\"${src.def.name}\"缺少引用对象")
                target.bindStr(arr, src.boundDims)
            } else {
                val arr = src.ints
                    ?: throw CodeEE("引用类型变量\"${src.def.name}\"缺少引用对象")
                target.bindInt(arr, src.boundDims)
            }
            return
        }
        // 目标形状 = 被引用变量的元素维（spec: ReferenceToken.cs:58-76 的逐维 GetLength）。
        // 源数组可能是系统全局（[VarDef.dims]）或局部实例（实际长度），都已由 [resolveRefSource] 带出；
        // 形状只在与被调 REF 的声明维数一致时生效，不一致时 RefUserVar.shapeOf 保留 null，
        // 走「1D 原样 / 多维仅全 0」的防静默路径（原版在装载期按 CanNotRefDifferentDim 拒绝，
        // 见 ReferenceToken.cs:163-167；本侧无装载期校验，不在此猜形状）。
        // 这里不预先 copyOf：shapeOf 只在维数一致时接收该数组且自带拷贝，
        // VarDef.dims 全仓只读，绑定点无需双重复制。
        // 绑定通道按实参类型（= 原版 `rother.IsInteger` 侧）走，与上面类型校验同口径。
        if (isStr) src.strs?.let { target.bindStr(it, src.dims) }
        else src.ints?.let { target.bindInt(it, src.dims) }
    }

    /**
     * REF 绑定源（[bindCallArgs] → [bindRef] 的中间形态）：调用方某个实参变量解析出的
     * 「元信息 + 底层数组（别名）」。用户变量 / 系统数组 / 局部数组统一成这一形态，
     * [bindRef] 只按 `ReferenceToken.MatchType` 的分支判型，不关心它来自哪一层。
     */
    private class RefSource(
        val def: VarDef,
        val isConst: Boolean,
        /** 元素维长度；空数组 = 0 维（不可作 REF 目标）。 */
        val dims: IntArray,
        val ints: LongArray?,
        val strs: IntArray?,
        /**
         * true = 实参本身是 REF 变量（转发链，spec: ReferenceToken.cs:91-114）：
         * [ints]/[strs] 是**解析那一刻**持有者目标的快照（未绑定 = 双 null），
         * [boundDims] 是当时的形状。
         */
        val isRefSource: Boolean = false,
        /** REF 持有者目标形状快照（仅 [isRefSource] 时有意义；null = 未知/一维以外的未给形状）。 */
        val boundDims: IntArray? = null,
    )

    /**
     * 解析 REF 实参名 → [RefSource]。
     *
     * 查表顺序同原版 `IdentifierDictionary.GetVariableToken`（spec: :429-495）：调用方私有
     * 用户变量 → 局部变量 → 系统变量（全局用户变量与系统变量同在该字典里，排在局部之后，
     * 但用户变量名不可能与 `LOCAL` 等关键字重名 —— 声明期就被 CanNotUseKeywordLocalVar 拒绝，
     * spec: UserDefinedVariableData.cs:171-175）。
     *
     * 实参带下标（`NAME:k`）时**忽略下标**：原版只取 `VariableTerm.Identifier.GetArray()`
     * （spec: UserDefinedFunctionArgument.cs:45-58），不看 term 上的 arguments，故
     * `FLAG:0` 与 `FLAG` 作 REF 实参等价（RefArgBindingTest 已锁）。
     *
     * 源是 REF 变量时，目标数组与形状在**本函数**取快照：解析点即原版的 `GetArray()`
     * 调用点，而 [applyPendingRefBindings] 落到被调 REF 上时被调帧的 `scopeIn()` 可能
     * 已经把同一个实例（同一函数递归）清空。
     */
    private fun resolveRefSource(name: String, callerKey: String?): RefSource? {
        val user = store.userVar(name, callerKey)
        if (user != null) {
            if (user is RefUserVar) {
                return RefSource(
                    def = user.def,
                    isConst = user.spec.isConst,
                    dims = user.def.dims,
                    ints = user.targetInt,
                    strs = user.targetStr,
                    isRefSource = true,
                    boundDims = user.targetDims,
                )
            }
            val raw = user.rawArray()
            return RefSource(
                def = user.def,
                isConst = user.spec.isConst,
                dims = user.def.dims,
                ints = raw as? LongArray,
                strs = raw as? IntArray,
            )
        }
        // 系统数组 / 局部数组（局部按**调用方**函数取实例，见 VariableStore.refBindTarget）
        val sys = store.refBindTarget(name, callerKey) ?: return null
        return RefSource(
            def = sys.def,
            isConst = sys.def.isConst,
            dims = sys.dims,
            ints = sys.ints,
            strs = sys.strs,
        )
    }

    /**
     * 每函数「头部形参位是否 REF 形参」的懒建缓存（按 `meta.index`），null = 还没算过。
     * 与 [paramPlans] 同一相位：只在首次调用该函数时问一次 `refUserParamAt`，
     * 之后热路径只剩一次数组读（无 REF 位的函数同样缓存空表 ⇒ 逐个 `_CALL` 零成本）。
     */
    private val refParamFlags = arrayOfNulls<BooleanArray>(program.functions.size)

    private val noRefParams = BooleanArray(0)

    private fun refParamFlagsOf(meta: FuncMeta): BooleanArray {
        val idx = meta.index
        if (idx < 0 || idx >= refParamFlags.size) return buildRefParamFlags(meta)
        refParamFlags[idx]?.let { return it }
        return buildRefParamFlags(meta).also { refParamFlags[idx] = it }
    }

    private fun buildRefParamFlags(meta: FuncMeta): BooleanArray {
        val names = program.paramNames(meta.index)
        if (names.isEmpty()) return noRefParams
        var any = false
        val flags = BooleanArray(names.size)
        for (i in names.indices) {
            if (refUserParamAt(names[i], meta) != null) {
                flags[i] = true
                any = true
            }
        }
        return if (any) flags else noRefParams
    }

    /**
     * 调用点的 REF 形参位实参 → 进帧**之前**的 [RefSource] 快照（按实参表下标对齐）。
     *
     * 原版的实参转换发生在**调用点**（`UserDefinedFunctionArgument.cs:45-58` 的
     * `variableTerm.Identifier.GetArray()`，装载期/`DoInstruction` 相位），此时调用方帧
     * 是栈顶、被调私有变量还没 `scopeIn()`。本侧逐位绑定的解析原本放在进帧之后
     * （[bindCallArgs]），对「同一函数递归 + REF 形参」这一形态是错的：caller 与 callee
     * 共用同一个 [RefUserVar] 实例，`enterFunction` 的 `scopeIn()` 先把 target 清空，
     * 进帧后解析只能得到空引用 ⇒ 误报「引用类型变量…缺少引用对象」
     * （真机红：`PLAY_GOMOKU.ERB` 的 `GOMOKU_ALPHABETA` 自递归，2026-10-29 玩家上报）。
     *
     * @return null = 该调用点没有 REF 位 / 拿不到调用点元数据（热路径零分配退出）。
     */
    private fun resolveRefArgsBeforeEnter(meta: FuncMeta, callerKey: String?): Array<RefSource?>? {
        val flags = refParamFlagsOf(meta)
        if (flags.isEmpty()) return null
        val pc = activeVm.lastCallPc
        if (pc < 0) return null
        val args = program.callArgsAt(pc) ?: return null
        var out: Array<RefSource?>? = null
        for (i in 0 until args.size) {
            val a = args[i]
            if (!a.present) continue
            val pos = a.position
            if (pos < 0 || pos >= flags.size || !flags[pos]) continue
            val name = a.name ?: continue
            (out ?: arrayOfNulls<RefSource?>(args.size).also { out = it })[i] =
                resolveRefSource(name, callerKey)
        }
        return out
    }

    /**
     * 消费 [pendingRefBindings]（重入调用建好的 REF 形参绑定），在**被调帧已进入**
     * （私有变量 `scopeIn()` 之后）落到被调 [RefUserVar] 上。绑定顺序与形参位序一致；
     * 异常时不回滚已绑位（原版 `IntoFunction` 同样逐位写、遇错即抛）。
     */
    private fun applyPendingRefBindings() {
        val refs = pendingRefBindings
        if (refs.isEmpty()) return
        pendingRefBindings = emptyList()
        for (r in refs) {
            bindRef(r.target, r.src, r.isStr, r.callee, r.argNo)
        }
    }

    /**
     * 头部形参位原文 → 被调的 `#DIM REF` 私有变量；非 REF 形参 / 名字查不到声明返回 null。
     * 与 [bindCallArgs] 主循环的形参名归一口径一致（剥 `$` 后缀、剥 `:n` 下标段）。
     */
    private fun refUserParamAt(paramName: String, meta: FuncMeta): com.kotera.port.core.vars.UserVar? {
        // PERF（2026-10-27 第二批）：`split(':').first()` 每次都建一个 `ArrayList` + 一个 `String`
        // （JFR 分配采样里 `ProcessRuntime.refUserParamAt` 的 split 占执行循环内分配的 1.9%，
        // 其中 `Collections$SingletonList` + `String` + `byte[]` 三样全是这一句产出的）。
        // `substringBefore` 在**没有分隔符时返回 `this`**（Kotlin 的 `missingDelimiterValue` 缺省），
        // 而形参名绝大多数不带 `:n` 下标段 ⇒ 常规路径零分配；带下标段时与原实现同样切一次。
        // `removeSuffix` / `trim` 在无需改动时同样返回 `this`，整条链只剩必要的切片。
        val baseName = paramName.removeSuffix("$").substringBefore(':').trim()
        val param = store.userVar(baseName, meta.key) ?: return null
        return if (param.spec.isRef) param else null
    }

    // ------------------------------------------------------------------
    // 根级执行
    // ------------------------------------------------------------------

    /** 从程序入口执行到底（等价 `vm.run()`）。 */
    fun execute(): Long {
        // 清一次上一局可能残留的调试暂停累计（异常退出时 VM 主循环没来得及消费），
        // 避免把上一局的停顿时长错加到新一局的首段墙钟起点上（DEBUG-API v1 P0-B）。
        debugPausedNanos = 0L
        return runEntry(program.entryFunction, null)
    }

    /**
     * 从任意函数启动一次完整执行：目标函数直接作为 VM 的第 0 帧
     * （[VirtualMachine.run]`(targetIndex)`），不复制指令流、不追加合成根指令。
     */
    private fun runEntry(targetIndex: Int, bind: RootBind?): Long {
        if (inRun) {
            // VM 不可重入：运行中再入会摧毁外层帧状态。见类 KDoc"表达式位置的函数调用"。
            throw CodeEE("运行期重入调用不受支持（函数下标 $targetIndex）；应由编译期展开为 _CALL")
        }
        if (targetIndex !in program.functions.indices) {
            throw CodeEE("函数下标越界($targetIndex)")
        }
        // 引擎级函数屏蔽（[EngineFunctionPolicy]）：根级入口把目标函数当第 0 帧直接跑，
        // 不经过 VM 的 callInto —— 被屏蔽函数在这里短路，语义与 VM 内一致（空体 `RETURN 0`）：
        // 不建帧、不进 VM、不触发 onFunctionEnter/Exit，直接返回 0。
        if (stubTable.hit(targetIndex)) return 0L
        // AE 车：记录「VM 线程」身份（首次根级 run 入口）。events.trigger 的线程闸不猜线程名，
        // 只认同一条真正执行过根级 run 的线程对象；在 run 之前 trigger 会显式 fail-closed。
        vmThread = Thread.currentThread()
        pendingRoot = bind
        pendingRootBind = bind != null
        inRun = true
        try {
            return vm.run(targetIndex)
        } finally {
            inRun = false
            pendingRoot = null
            pendingRootBind = false
            // AG 车：run 收尾在 VM 线程上按入队序派发 run 内积压的延迟触发（空队列近零开销）。
            ModEventTriggerWiring.flushDeferred(store)
        }
    }

    /**
     * 当前 VM 指令流所属的 [Program]（测试可见）：用于锁死"运行时不再复制第二份
     * code/lines/池"。生产代码不应依赖此访问器。
     */
    internal fun vmProgramForTest(): Program = activeVm.program

    /**
     * 当前指令流 VM 的 [Vm.stringResult]（测试可见）：depth==0 尾跳钩子接管的串返回值
     * 经哨兵写进该寄存器，宿主按名调用（int 通道）拿不到，只能从 VM 读。生产代码不应依赖。
     */
    internal fun vmStringResultForTest(): String? = activeVm.stringResult

    // ------------------------------------------------------------------
    // CALL 家族（CALL / CALLFORM / JUMP / TRYCALL / TRYCALLFORM）
    // ------------------------------------------------------------------

    /**
     * CALL / JUMP 语义的根级入口（JUMP = 调用点不保留返回，根级无差别）。
     *
     * - 未定义 → CodeEE。spec: CALL_Instruction.DoInstruction
     *   FunctionIdentifier.cs:3577-3581（NotDefinedFunc）。
     * - 事件名 → CodeEE。spec: CalledFunction.cs:100-103（CallToEventFunc，
     *   CompatiCallEvent:NO 时事件函数不可 CALL；本游戏 emuera.config
     *   ALLOW CALL ON EVENT FUNCTIONS:NO）。**该键为真时改走普通调用**
     *   （`LabelDictionary.cs:181-184` + `CalledFunction.cs:93-114`，只执行装载最早的成员）。
     * - #FUNCTION 方法名 → CodeEE。spec: CalledFunction.cs:106-109（CallToUserFunc）。
     */
    fun callFunction(
        key: String,
        intArgs: LongArray = LongArray(0),
        strArgs: Array<String> = emptyArray(),
    ): Long {
        val meta = resolveForCall(key)
        return doCall(meta, intArgs, strArgs)
    }

    /**
     * Kotlin mod 主动调用 ERB 函数（REQ-MODAPI-RW-MOTIVE REQ-4，v34；作者面 [EraCallApi]）。
     *
     * 与 [callFunction] 的三处刻意差异（都写进作者面 KDoc，不靠猜）：
     * ① **可重入**：[runEntry] 的 `inRun` 闸只允许「两次 VM run 之间」的根级调用，而本方法借
     *    [nestedVmPool] 的派生 VM（[VirtualMachine.deriveNestedVm]：共享全局槽、独立帧栈），
     *    可在 hook 处理器等 VM 执行中的调用点安全使用；
     * ② **位置实参**：[args] 是有序的 [Value] 列表，走 `rootBindSlot.bind(args, args)` 的逐位通道，
     *    整数 / 字符串混排不重排（`CALL F(ARG,"発生")` 与 `CALL F(0,ARG)` 的位次逐位保留），
     *    不经过 [callFunction] 的 int/str 两桶投影；
     * ③ **只许非事件函数**：事件 / `#FUNCTION` 方法 / 未知名一律 [IllegalArgumentException]，
     *    不复用 [resolveForCall] 的 `compatiCallEvent` 放行分支。
     *
     * 更深的设计裁定：本方法**不过函数 hook 桶**（mod 主动调用是确定性复用，若再过 hook 会让
     * 否决器 / 覆盖 mod 在自身调用链里递归触发），但走 [executionEntry] 分派入口——链接期的
     * 覆盖胜者仍然生效。被调函数自身异常原样透传，只有解析失败才转成 IAE。
     *
     * 深度上限 8 由专用 [DispatchDepthGuard]（domain = `eraCall`）独立计数，不与 hook / decision
     * 域共享——每层调用换一台派生 VM，VM 自身的 maxCallDepth 不增长，必须自带上限防 JVM 栈压穿。
     *
     * @throws IllegalArgumentException 未知名 / 事件名 / 方法名 / 实参类型不支持
     * @throws com.kotera.port.core.mod.DispatchDepthExceededException 重入超过 8 层
     */
    @Suppress("ThrowsCount")
    fun callFromMod(key: String, args: List<Value?>): Long {
        val normalized = key.trim().uppercase()
        require(!isEventName(normalized)) {
            "eraCall 只接受非事件函数：「$normalized」是事件名（请用 EventApi.register/trigger）"
        }
        val meta = nonEventMeta(normalized) ?: throw IllegalArgumentException(
            "eraCall 找不到已装载的非事件函数：「$normalized」（未装载或拼错；函数键请查 HookApi.knownFunctionKeys）",
        )
        require(!meta.isMethod) {
            "eraCall 只接受 @label 函数：「$normalized」是 #FUNCTION 方法（表达式位请用 ERB CALLF）"
        }
        return eraCallDepthGuard.enter({ throw eraCallDepthGuard.exceeded() }) {
            val target = executionEntry(meta)
            // 引擎级屏蔽：与 runEntry / runHookedNested 的 stub 短路同语义（空体 RETURN 0）。
            if (stubTable.hit(target)) return@enter 0L
            val nested = nestedVmPool.removeFirstOrNull() ?: vm.deriveNestedVm(this, vmConfig)
            val prevActive = activeVm
            activeVm = nested
            try {
                // 逐位绑定：pendingRoot 由被调帧的 onFunctionEnter 消费，重入期间外层帧已进栈，
                // 与 invokeUserMethod 同形（单槽串行复用，ADR-003 单线程）。
                pendingRoot = rootBindSlot.bind(args, args)
                pendingRootBind = true
                val ret = nested.run(target)
                lastNestedSteps = nested.executedSteps
                lastTotalNestedSteps += nested.executedSteps
                ret
            } finally {
                pendingRoot = null
                pendingRootBind = false
                activeVm = prevActive
                nestedVmPool.addFirst(nested)
            }
        }
    }

    /**
     * TRYCALL / TRYCALLFORM / TRYJUMP：目标不存在 → 返回 null 静默跳过，不抛错。
     * spec: CALL_Instruction isTry 分支 FunctionIdentifier.cs:3577-3587。
     * TODO(verify)：team-lead 简报称"结果写 RESULT:0"，但 1.824 反编译源码的 isTry
     * 分支无任何 RESULT 写入；按源码实现（不写）。
     * 注意：事件名 / 方法名不豁免 —— CallFunction 在返回 null 之前就无条件抛错
     * （spec: CalledFunction.cs:100-109）；`CompatiCallEvent` 为真时事件名已进非事件表，
     * 于是与普通函数同路调用（`CalledFunction.cs:93-114`）。
     */
    fun tryCall(
        key: String,
        intArgs: LongArray = LongArray(0),
        strArgs: Array<String> = emptyArray(),
    ): Long? {
        eventAsNonEvent(key)?.let { return doCall(it, intArgs, strArgs) }
        if (isEventName(key)) throw eventCallError(key)
        val meta = nonEventMeta(key) ?: return null
        if (meta.isMethod) throw methodCallError(meta)
        return doCall(meta, intArgs, strArgs)
    }

    /**
     * CALLFORM：FORM 求名后按名查表调用（运行期解析）。语义同 [callFunction]。
     * spec: CALL_Instruction（form 变体）FunctionIdentifier.cs:3572-3575 ——
     * 名字经 FuncnameTerm.GetStrValue 求出后走同一条 CallFunction 路径。
     */
    fun callForm(
        name: String,
        intArgs: LongArray = LongArray(0),
        strArgs: Array<String> = emptyArray(),
    ): Long = callFunction(name, intArgs, strArgs)

    /**
     * 宿主按名调用的执行漏斗（`callFunction` / `tryCall` / `callForm` 共用）。
     *
     * §20.1 函数 hook 接在这里：**宿主侧**调用才有介入点（ERB 内部 `CALL` 是 VM 指令内 callInto，
     * 走 [VmHost.dispatchNestedHookCall] 嵌套接管点，B1 起三类调用点全接管）。槽未安装 / 该键无
     * 声明槽时 [FunctionHookWiring.dispatchCall] 直接调原路径，连实参数组都不构造（golden 零变化）。
     * 本漏斗恒整数通道（`resolveForCall` 拒 #FUNCTION 方法，见其 KDoc）；投影保证 int 通道，
     * null/错配已由接线层折 0。
     */
    private fun doCall(meta: FuncMeta, intArgs: LongArray, strArgs: Array<String>): Long {
        val value = FunctionHookWiring.dispatchCall(
            store, meta.key, intArgs, strArgs, strRet = false,
            declaredArity = meta.argIntCount + meta.argStrCount,
        ) { ints, strs ->
            ModValue.IntValue(runEntry(executionEntry(meta), rootBindSlot.bindBuckets(ints, strs)))
        }
        return (value as? ModValue.IntValue)?.value ?: 0L
    }

    /**
     * `CalledFunction.CallFunction` 的名字解析（`:87-115`）。顺序照原版：
     * 先查非事件表（`:93`）→ 查不到再看是不是事件名（`:100`）→ 都不是则 null（`:104`）。
     *
     * `CompatiCallEvent` 为真时事件标签也在非事件表里（`LabelDictionary.cs:70-73` /
     * `:181-184`），所以事件名在第一步就命中 ⇒ 当普通函数调用（`:106-114` 的
     * `IsMethod` 判与建帧）。为假时第二步抛 CallToEventFunc（`:102`）。
     */
    private fun resolveForCall(key: String): FuncMeta {
        eventAsNonEvent(key)?.let { return it }
        if (isEventName(key)) throw eventCallError(key)
        return (nonEventMeta(key) ?: throw CodeEE(notDefinedFuncMes(key))).also { meta ->
            if (meta.isMethod) throw methodCallError(meta)
        }
    }

    /**
     * CALL / CALLFORM / JUMP 目标名解析不到时的上屏原文（原版 zhs 表形，逐字照抄）。
     *
     * 原版 key = `Lang.Error.NotDefinedFunc`：
     * jp 字面量 `Lang.cs:2262` = 指定された関数名"@{0}"は存在しません；
     * zhs 表形 `lang.emuera-zhs.xml:520` = **没有找到指定的函数"@{0}"**。
     * 引号是**成对直引号**、引号内带 `@` 前缀 —— `@` 是原版 format 串里的字面量
     * （调用方传的是不带 `@` 的函数名，见 `FunctionIdentifier.cs:3569` / `:3574`），
     * 不是装饰、也不能由调用方预先拼上。
     *
     * 抛出相位：`FunctionIdentifier.cs:3577-3581`（`CALL_Instruction.DoInstruction`：
     * 空判定 `:3574`/`:3575` → `!isTry` 才抛 `:3577-3579`）；静态名与 FORM 动态名**共用**
     * 这一条串。装载期同一条文案在 `ErbLoader.cs:1619`。
     *
     * 与 `core/code/Vm.kt` 的 `_CALL_BY_NAME` 分支必须同口径（两处各写一份字面量，
     * 由 `CallMesTextTest` 的交叉用例钉住相等）。
     */
    internal fun notDefinedFuncMes(name: String): String = "没有找到指定的函数\"@$name\""

    /**
     * CALLF / CALLFORMF 运行期解析不到用户 `#FUNCTION` 方法时的上屏原文。
     *
     * 原版 key = `Lang.Error.NotDefinedUserFunc`：jp `Lang.cs:2210` =
     * 式中関数"{0}"が見つかりません；zhs `lang.emuera-zhs.xml:507` =
     * **没有找到行内函数"{0}"**。这条**不带 `@`**（与 [notDefinedFuncMes] 是两条不同 key，
     * 别互相"统一"）。相位：`FunctionIdentifier.cs:1161-1163`
     * （`CALLF_Instruction.DoInstruction` 动态名解析 null 后抛）。
     *
     * 注意装载期是**另一条**：const 名的 CALLF 在 `FunctionIdentifier.cs:1133-1137` 报
     * `NotDefinedFunc`（带 `@` 那条）；移植侧语句层的 [callF] 是运行期入口，取 `:1163`。
     */
    internal fun notDefinedUserFuncMes(name: String): String = "没有找到行内函数\"$name\""

    /**
     * BEGIN / FORCE_BEGIN 的目标函数缺失且 `force=true` 时的上屏原文。
     *
     * 原版相位 = `Process.cs:2090-2099`（`Process.callFunction(name, force, isEvent)`：
     * `CalledFunction` 为 null 且 force → 抛），key = `Lang.Error.FuncIsNotFound`：
     * jp `Lang.cs:3126` = 関数"@{0}"が見つかりません；zhs `lang.emuera-zhs.xml:736` =
     * **找不到函数"@{0}"**。这条**带 `@` 但措辞与 [notDefinedFuncMes] 不同**（第三条 key），
     * 事件与非事件两条分支共用（`Process.cs:2092` 的三元只决定查哪张表）。
     */
    internal fun funcIsNotFoundMes(name: String): String = "找不到函数\"@$name\""

    /**
     * `CALL` 落到**事件函数名**上的上屏原文 —— `Lang.Error.CallToEventFunc`
     * （spec: CalledFunction.cs:100-103；`CompatiCallEvent` 为假才可达）。
     *
     * zhs 表形 `lang.emuera-zhs.xml:679` =
     * `对事件函数"@{0}"进行CALL调用(此警告可以用兼容性配置「{1}」来无视)`：
     * `{0}` = 调用点写的名字原文（`@` 由模板补，调用方不预拼），
     * `{1}` = `Config.GetConfigName(CompatiCallEvent)`（Config.cs:291-294 →
     * ConfigData.cs:204-214 的 `Text + "/" + EngText` 大写形）。
     *
     * 旧实现自造串「不能调用事件函数 X（ALLOW CALL ON EVENT FUNCTIONS:NO）」——
     * 与官方表形不符（缺 `对…进行CALL调用` 骨架、缺「兼容性配置」指引），2026-10-26 改钉。
     */
    private fun eventCallError(name: String) = CodeEE(
        "对事件函数\"@$name\"进行CALL调用" +
            "(此警告可以用兼容性配置「${funcArgConfigName(ConfigKey.CompatiCallEvent)}」来无视)",
    )

    /**
     * 普通 `CALL` 落到 **`#FUNCTION`/`#FUNCTIONS` 方法**上的上屏原文 ——
     * `Lang.Error.CallToUserFunc`（spec: CalledFunction.cs:106-109；方法只能由
     * `CALLF` 家族或表达式位置调用）。
     *
     * zhs 表形 `lang.emuera-zhs.xml:680` =
     * `对标记为#FUCNTION(S)的函数"@{0}"({1}:第{2}行)进行CALL调用`：
     * `{0}` = 标签名原文，`{1}` = 定义所在文件，`{2}` = 定义行号。
     * **`FUCNTION` 是官方拼写错误（原文如此）**，按 ADR-005 原样复刻，不许"顺手改正"。
     *
     * `{1}:{2}` 由 [FuncMeta.position]（erbcc 写 `"<相对路径>:<行号>"`，
     * CorpusCompile.kt:682）拆出；手构 `FuncMeta` 不带 position 时退化成 `(:第0行)`，
     * 与"无位置信息"同义（不猜）。
     */
    private fun methodCallError(meta: FuncMeta): CodeEE {
        val (file, line) = splitPosition(meta.position)
        return CodeEE(
            "对标记为#FUCNTION(S)的函数\"@${meta.name}\"($file:第${line}行)进行CALL调用",
        )
    }

    /** [FuncMeta.position] 的 `文件:行号` 拆分；解析不出行号时行号记 0（不猜）。 */
    private fun splitPosition(position: String): Pair<String, String> {
        val i = position.lastIndexOf(':')
        if (i <= 0 || i == position.length - 1) return position to "0"
        val line = position.substring(i + 1)
        if (line.toIntOrNull() == null) return position to "0"
        return position.substring(0, i) to line
    }

    /**
     * `CALLEVENT`（事件调用）落到**非事件同名函数**上的上屏原文 ——
     * `Lang.Error.CalleventToNonEventFunc`（spec: CalledFunction.cs:71-76；CompatiCallEvent
     * 与事件存在性无关，只由「事件表无成员、非事件表命中」触发）。
     *
     * zhs 表形 `lang.emuera-zhs.xml:678` = `对非事件函数"@{0}"({1}:第{2}行)进行事件调用`
     * （`@` 由模板补）：`{0}` = 查询名原文（`label`），`{1}/{2}` = 命中的非事件 label
     * 定义的文件/行。旧实现自造串「事件调用指向了非事件函数 X」，2026-10-26 改钉。
     */
    private fun nonEventAsEventError(name: String, meta: FuncMeta): CodeEE {
        val (file, line) = splitPosition(meta.position)
        return CodeEE("对非事件函数\"@$name\"($file:第${line}行)进行事件调用")
    }

    /**
     * `CALLF` 家族落到**非方法 label** 上的上屏原文 —— `Lang.Error.CallfNonMethodFunc`
     * （spec: IdentifierDictionary.cs:557-560）。
     *
     * zhs 表形 `lang.emuera-zhs.xml:214` =
     * `对为被标记为#FUNCTION的函数"@{0}"使用了CALLF系列的命令进行调用`
     * （「对为被标记为」是官方原句，照抄；`@` 由模板补）。
     * 旧实现自造串「非方法函数 @X 不能由 CALLF 系命令调用」，2026-10-26 改钉。
     */
    private fun callfNonMethodError(name: String) = CodeEE(
        "对为被标记为#FUNCTION的函数\"@$name\"使用了CALLF系列的命令进行调用",
    )

    /**
     * 语句层抛出的 CodeEE 若不带位置，用 [StmtEnv] 补齐（契约 C4：报错必须能定位函数/行/pc）；
     * 位置与文件都缺时随重建一并带上。
     *
     * **已定位的错误原样返回，不再补文件**（MODERN-R8-A）：文件维度已上移到抛点帧
     * （[com.kotera.port.core.code.VirtualMachine] 的 `errorAt` / 步数闸 / 调用栈闸一族经
     * [scriptFileOf] 自带），语句层只可能是**别的帧**的捕获点，按本帧查文件会写出错的文件名
     * —— R7-F1 的 `sameFrame` 守卫与「已定位只补文件」分支就是为绕开这一点而生的猜帧启发式，
     * 抛点自带文件后它的前提不存在。原版口径同此：位置挂在异常自己身上
     * （`CodeEE.cs:5-8`、`EmueraException.cs:7-13`），上屏时优先于捕获点那一行
     * （`Process.cs:598-606`）。
     *
     * 重建分支仍要带文件：语句层自抛的 CodeEE / ExprEvalException 都是**无位置**的
     * （`funcName == null && line < 0 && pc < 0`），它们属于本帧，本帧文件就是它的源文件。
     *
     * **重建必须搬齐异常自带的元数据**：重建是把「无位置」的异常复制成带位置的**另一个**
     * 实例，凡是不在构造器参数里的字段（`cause` 因果链、`langKey`/`langArgs` 三语文案键、
     * `operandA`/`operandB`/`exprText` 算术取证）都会被这一句丢掉。搬运落点收敛在
     * [rebuildCodeEEWithPosition] 一处，别在这里再写第二份 `CodeEE(...)`。
     */
    private fun stampPosition(e: CodeEE, env: StmtEnv): CodeEE {
        // 首写为准：不带位置即「语句层自抛」，只有这一支需要盖章。
        if (e.funcName != null || e.line >= 0 || e.pc >= 0) return e
        return rebuildCodeEEWithPosition(
            e,
            env.functionName ?: env.functionKey,
            env.line,
            env.pc,
            scriptFileOfIndex(activeVm.currentFunctionIndex, env.functionKey),
        )
    }

    // ------------------------------------------------------------------
    // CALLF / CALLFORMF / TRYCALLF（表达式内调用家族的语句形式）
    // ------------------------------------------------------------------

    /**
     * CALLF：调用用户 #FUNCTION 方法，结果丢弃（不写 RESULT、不跳转）。
     * spec: CALLF_Instruction.DoInstruction FunctionIdentifier.cs:1137-1140（GetValue 后弃值）；
     * 未定义 → NotDefinedUserFunc（FunctionIdentifier.cs:1145-1148）。
     */
    fun callF(name: String, args: List<Value?> = emptyList()) {
        executeMethod(resolveForMethod(name), args)
    }

    /**
     * TRYCALLF / TRYCALLFORMF：目标不存在 → 静默跳过返回 false。
     * spec: TRYCALLF_Instruction.DoInstruction FunctionIdentifier.cs:1271-1285
     * （aExpression == null → 不调用、不报错）。
     *
     * `CompatiCallEvent` 分叉口径同 [resolveForMethod]（CALLF 家族共用
     * `GetFunctionMethod(userDefinedOnly: true)`，IdentifierDictionary.cs:554-575）；
     * 注意 TRYCALLF 的 DoInstruction 对 GetFunctionMethod 的抛出**不捕获**
     * （只有装载期 SetJumpTo 试解 catch，:1264-1267）⇒ YES + 非方法事件名照抛。
     */
    fun tryCallF(name: String, args: List<Value?> = emptyList()): Boolean {
        firstEventMember(name)?.let { member ->
            if (!compatiCallEvent()) return false
            if (!member.isMethod) throw callfNonMethodError(name)
            executeMethod(member, args)
            return true
        }
        val meta = nonEventMeta(name)
        if (meta == null || !meta.isMethod) return false
        executeMethod(meta, args)
        return true
    }

    /**
     * 方法解析：`userDefinedOnly` 的 `GetFunctionMethod`（`IdentifierDictionary.cs:551-575`）。
     *
     * 三条判据的顺序照 C# 逐行：
     * 1. 名字在非事件表里存在且**不是方法** → `CallfNonMethodFunc`
     *    （`IdentifierDictionary.cs:557-560`，zhs:214，[callfNonMethodError]）——
     *    这是「存在但不是方法」，不是「不存在」；
     * 2. 存在且是方法 → 建 `UserDefinedMethodTerm` 返回（:561-564）；
     * 3. 不存在 → 返回 null，由调用方抛 `NotDefinedUserFunc`
     *    （`FunctionIdentifier.cs:1161-1163`，zhs:507，[notDefinedUserFuncMes]）。
     *
     * 旧实现把 1 与 3 合并成一条 NotDefinedUserFunc —— `CALLF <非方法>` 会报
     * 「没有找到行内函数」而不是官方的「对为被标记为#FUNCTION的函数…」，2026-10-26 收口拆回。
     *
     * `CompatiCallEvent` 分叉（IdentifierDictionary.cs:554-575）：为真时事件标签在
     * 非事件表里（LabelDictionary.cs:181-184）⇒ 非方法事件名抛 CallfNonMethodFunc
     * （:557-560）、事件**方法**可建帧（:561-564）；为假时事件名查不到 ⇒ null ⇒
     * NotDefinedUserFunc（FunctionIdentifier.cs:1161-1163）。
     */
    private fun resolveForMethod(name: String): FuncMeta {
        firstEventMember(name)?.let { member ->
            if (!compatiCallEvent()) throw CodeEE(notDefinedUserFuncMes(name))
            if (!member.isMethod) throw callfNonMethodError(name)
            return member
        }
        val meta = nonEventMeta(name) ?: throw CodeEE(notDefinedUserFuncMes(name))
        if (!meta.isMethod) throw callfNonMethodError(name)
        return meta
    }

    /**
     * 方法执行：独立帧（形参绑定与 CALL 一致——按**头部形参位**逐位写，见
     * [bindPositionalValues]、私有 #DIM 作用域），返回值整型取 `_RET` 槽值、
     * 字符串取顶层 `_RETS` 写入的 [VirtualMachine.stringResult]（**不碰 RESULTS 数组**）、
     * 浮点取 [VirtualMachine.floatResult]。方法栈深度上限 100。
     * spec: Process.cs:502-506（methodStack > 100 → OverflowFuncStack）。
     */
    private fun executeMethod(meta: FuncMeta, args: List<Value?>): Value {
        if (methodDepth >= METHOD_STACK_LIMIT) {
            throw CodeEE(OVERFLOW_FUNC_STACK_MES)
        }
        // 实参多于形参不报错：与 VM 建帧同一条 4.981 口径（见上方「实参多于形参」注释块），
        // 多余位由 [bindPositionalValues] 的 `plans.getOrNull(i) ?: continue` 丢弃。
        methodDepth++
        try {
            // 逐位实参必须一起交出（`rootBindOf(args, args)`）：只给类型桶会让
            // `CALLF F("s", 7)` 打到 `@F(ARG, ARGS)` 时整段错位且静默 —— 原版
            // `ConvertArg` 只有「形参位 i ↔ srcArgs[i]」一种对位方式
            // （CalledFunction.cs:136-200），没有按类型分桶这一步。
            val entry = executionEntry(meta)
            val ret = runEntry(entry, rootBindOf(args, args))
            return when {
                // 判序与编译期同一条：浮点位**先于**字符串位（`ErbProgramCompiler.kt:350`
                // 的掉尾兜底、`:1066` 的 `RETURNF` 发射都先 `sig.returnsFloat`；本文件
                // :908 的 `UserDefinedMethodTerm` 类型判定同序）。两真时若这里让
                // `returnsStr` 先，编译器发的是 `_RETF`、运行期取的是 `stringResult`
                // ⇒ 静默 `StrV("")`。互斥是合同（见 `FunctionBytecode.kt:30`），
                // 本行只保证「合同破了也按浮点通道走」。
                meta.returnsFloat -> {
                    // 浮点方法（4.981 `#FUNCTIONF`，路次 g7）：按**声明**选道（不再靠
                    // 「寄存器非 null」反推）。`_RETF` 在 depth 0 把值写进
                    // [VirtualMachine.floatResult]，long 结果恒 0 —— 与 `_RETS`/stringResult 同形。
                    // 被屏蔽方法（stubTable）不进 VM，寄存器可能是上一次执行的残留 ⇒ 按原版
                    // 消费侧默认项给 0.0（`UserDefinedMethodTerm.cs:39-49`）；同理寄存器为
                    // null（声明与旧产物不一致）也按 0.0，仍是原版 `GetFloatValue` 的容错口径。
                    Value.FloatV(if (stubTable.hit(entry)) 0.0 else activeVm.floatResult ?: 0.0)
                }
                meta.returnsStr -> {
                    // `#FUNCTIONS` 的返回通道是 `_RETS`（合同 M3-A §3 A7）：depth 0 处写进
                    // [VirtualMachine.stringResult]（只认顶层帧的 `_RETS`），**不碰 RESULTS 数组**。
                    // 旧实现读 `RESULTS:0` 拿到的是上一次 METHOD 语句留下的陈旧串
                    // （与 [invokeUserMethod] 的 `nested.stringResult` 口径不一致）。
                    Value.StrV(activeVm.stringResult ?: "")
                }
                else -> Value.IntV(ret)
            }
        } finally {
            methodDepth--
        }
    }

    /**
     * 实参分桶（按值类型各自的位置序）。spec: CalledFunction.cs:143-200 位置绑定口径。
     *
     * [values] 非 null = 同时交出逐位实参，供 [bindPositionalValues] 按头部形参名写回
     * （重入方法通道；类型桶只是退路）。
     */
    private fun rootBindOf(args: List<Value?>, values: List<Value?>? = null): RootBind {
        // PERF（2026-10-27 第四批）：这里原本立刻跑两趟 `count{}` 再填充，无条件建出
        // `LongArray` + `String[]`。改成惰性（见 [RootBind] 的类 KDoc）：类型桶只在
        // `bindBuckets` 真正被调用时才建，重入方法通道的常态路径一次都不建。
        // 连对象本身也不新建 —— 重绑 [rootBindSlot]（单槽复用的论证见同一个 KDoc）。
        return rootBindSlot.bind(args, values)
    }

    private var methodDepth = 0

    // ------------------------------------------------------------------
    // 宿主驱动的方法重入执行（BuiltinHost.invokeUserFunction 通道）
    // ------------------------------------------------------------------

    /**
     * 按名调用用户 `#FUNCTION`/`#FUNCTIONS` 方法并取回返回值（GETMETH/GETMETHS 的执行通道；
     * 对应原版 `IdentifierDictionary.GetFunctionMethod` 绑定实参后
     * `functionMethod.GetIntValue/GetStrValue(exm)`，FunctionMethodCreator.cs:8571/8613）。
     *
     * 与 [callF]（语句位，外层不在 run 中）不同，本方法在**表达式求值回调里**被调，
     * 外层 [vm.run] 活跃中——[runEntry] 的 inRun 闸不可用，改从 [nestedVmPool] 借一台
     * 派生 VM（[VirtualMachine.deriveNestedVm]：共享全局槽、独立帧栈），以
     * [VirtualMachine.run]`(meta.index)` 从方法函数直接起跑；[pendingRoot] 由根级/重入
     * 路径串行复用（单线程，ADR-003）。
     * ARG/ARGS 绑定、私有 #DIM 作用域与 [callF] 同一条 [onFunctionEnter] 路径；
     * 方法栈深度与 [callF] 共用 [methodDepth] 上限（spec: Process.cs:502-506）。
     *
     * @return 方法返回值（int 走 `_RET` 顶层返回值；str 走 `_RETS` 顶层字符串通道
     *   [VirtualMachine.stringResult]，run() 每次重置故必为本次的返回）。
     *   null = 该名不是用户方法（未定义/普通 @label/事件名）——语义差异（类型不符、
     *   默认值回落）由调用方按原版口径处理（FunctionMethodCreator.cs:8561-8565 等）。
     * @param refArgs 逐位实参的**未求值**形态（表达式位调用保留的 [VarRef]）；REF 形参位
     *   用它解析调用方数组，其余位可为 null。空表 = 纯按值通道（GETMETH 等宿主调用）。
     */
    fun invokeUserMethod(
        name: String,
        args: List<Value?>,
        refArgs: List<VarRef?> = emptyList(),
    ): Value? {
        // `CompatiCallEvent` 为真时事件标签也在非事件表里（LabelDictionary.cs:181-184）
        // ⇒ 事件**方法**（`#FUNCTION` 事件标签）经 GetFunctionMethod 可建
        // UserDefinedMethodTerm（IdentifierDictionary.cs:561-564）并由 GETMETH 执行
        // （FunctionMethodCreator.cs:8571）。非方法事件名到不了这里：GETMETH 在种类位
        // （PLAIN）处先抛（SymbolQueryMethods.getMethRef，IdentifierDictionary.cs:557-560 口径）。
        val probe = nestedChannelProbe
        val t0 = if (probe != null) System.nanoTime() else 0L
        if (methodDepth == 0) lastTotalNestedSteps = 0L
        val meta = methodMetaOf(name) ?: return null
        val entry = executionEntry(meta)
        // 引擎级函数屏蔽（[EngineFunctionPolicy]）：本通道用派生 VM 的 `run(index)` 直接起跑，
        // 同样绕开 `callInto` —— 被屏蔽方法按空体 `RETURN 0`/`RETURN ""` 就地短路，
        // 不借嵌套 VM、不动方法栈深度（与 [runEntry] 的根级短路同口径）。
        if (stubTable.hit(entry)) {
            return when {
                // 判序同 [executeMethod]：浮点位先于字符串位。
                // 浮点方法被屏蔽 = 空体 `RETURN 0` 的浮点默认项（原版消费侧 0.0）。
                meta.returnsFloat -> Value.FloatV(0.0)
                meta.returnsStr -> Value.StrV("")
                else -> Value.IntV(0L)
            }
        }
        if (methodDepth >= METHOD_STACK_LIMIT) {
            throw CodeEE(OVERFLOW_FUNC_STACK_MES)
        }
        // 实参多于形参不报错：同 [executeMethod]（GETMETH 族经本通道调用户方法，4.981 同一条 ConvertArg 口径）。
        // REF 形参的名字要在**调用方**作用域解析（enterFunction 之后 currentFunction 已换人）。
        val callerKey = store.currentFunction
        val refs = buildPendingRefBindings(meta, args, refArgs, callerKey)
        val nested = nestedVmPool.removeFirstOrNull() ?: vm.deriveNestedVm(this, vmConfig)
        val prevActive = activeVm
        activeVm = nested
        try {
            // `methodDepth++` 必须是 try 里**第一句**：上面四行（`store.currentFunction` 读、
            // [buildPendingRefBindings] 的形参名/REF 源解析、[VirtualMachine.deriveNestedVm] 的
            // VM 分配）任何一处抛 —— 真机 512 MiB 堆上 OOM 完全可能 —— 都不许吃掉配额。
            // `methodDepth` 与 [executeMethod] **共用**同一条 100 上限（spec: Process.cs:502-506），
            // 且 GETMETH/GETMETHS/CALLF 全走本通道：泄漏累计到上限即本局所有方法调用永久抛
            // OverflowFuncStack，只能重开游戏。配额只由下面 finally 的**唯一**一处
            // `methodDepth--` 无条件归还（配对在同一个 try/finally 里，不设标志位）。
            // 形状与 [executeMethod] 的 :3797-:3831 同一条（那里 `methodDepth++` 紧跟 try）。
            methodDepth++
            pendingRoot = rootBindOf(args, args)
            pendingRootBind = true
            pendingRefBindings = refs
            val t2 = if (probe != null) System.nanoTime() else 0L
            if (probe != null) {
                probeEnterNs = 0L
                probeExitNs = 0L
                probeInNestedRun = true
                nested.runResetProbe = true
            }
            try {
                val ret = nested.run(entry)
                lastNestedSteps = nested.executedSteps
                lastTotalNestedSteps += nested.executedSteps
                if (stepAttributionEnabled) {
                    val a = stepAttribution.getOrPut(name.uppercase()) { LongArray(2) }
                    a[0]++
                    a[1] += nested.executedSteps
                }
                val t3 = if (probe != null) System.nanoTime() else 0L
                if (probe != null) probeInNestedRun = false
                // 三条返回通道（4.981：g2 补浮点通道，g7 把选道判据改到**声明面**）：
                // * `#FUNCTIONS`（str）→ `VirtualMachine.stringResult`（`_RETS` 落的寄存器）。
                // * 浮点方法（`FuncMeta.returnsFloat`）→ `VirtualMachine.floatResult`
                //   （`_RETF` 落的寄存器）：本移植的帧槽只有整型列/字符串列，浮点返回值
                //   **不经槽**，见 Vm.kt 的 floatResult KDoc。浮点方法的**所有**出帧点
                //   （RETURNF 浮点表达式 / RETURNF 无参 / RETURNF 类型不符 / 掉尾兜底）都由
                //   编译器编成 `_RETF`，且 `run` 起始把该寄存器重置为 null。
                //   语义依据（fork-src qirchen421/emuera.sk@48494165）：载体是
                //   `ProcessState.MethodReturnValue`（Process.State.cs:760、:762-789，
                //   RETURNF **不写 RESULTF**），浮点态 = `SingleFloatTerm`（Term.cs:108-141），
                //   消费侧 `UserDefinedMethodTerm.cs:19-38` 按**项类型**取值、不符静默 0/""/0.0。
                // * 其余（`#FUNCTION` int）→ `_RET` 的 long 读数。
                val floatRet = nested.floatResult
                val out = when {
                    // 浮点判位先于字符串判位，与 [executeMethod]、本文件 :908 的
                    // `OperandType` 选定和编译期 `ErbProgramCompiler.kt:350/:1066` 同序。
                    meta.returnsFloat -> {
                        // 浮点方法按**声明**选道（FuncMeta.returnsFloat，4.981 `#FUNCTIONF`，
                        // 路次 g7）：被调帧的所有出帧点都由编译器编成 `_RETF`，`run` 起始把
                        // 寄存器重置为 null，所以不会把上一次执行的残留读成浮点返回。
                        // 寄存器为 null（声明与旧产物不一致）按原版消费侧默认项 0.0
                        // （`UserDefinedMethodTerm.cs:39-49` 的 GetFloatValue 容错口径）。
                        Value.FloatV(floatRet ?: 0.0)
                    }
                    meta.returnsStr -> Value.StrV(nested.stringResult ?: "")
                    else -> {
                        // 小整数走缓存（见 [Value.intV]）：方法返回值同样多为 0/1 标志，
                        // JFR 实测这一行分配 26.97 MiB 的 `Value$IntV`。
                        Value.intV(ret)
                    }
                }
                val t4 = if (probe != null) System.nanoTime() else 0L
                if (probe != null) {
                    runCatching {
                        probe.onCall(name, probeArgNs, probeRefNs, probeToValueNs, probeScratchNs, t4 - t0, t3 - t2, nested.lastResetNanos, probeEnterNs, probeExitNs, t4 - t3)
                    }
                }
                return out
            } finally {
                pendingRoot = null
                pendingRootBind = false
                pendingRefBindings = emptyList()
                if (probe != null) probeInNestedRun = false
            }
        } finally {
            activeVm = prevActive
            methodDepth--
            nestedVmPool.addFirst(nested)
        }
    }

    /** 重入执行借出的嵌套 VM 池（严格栈式借还，单线程下 LIFO 复用）。 */
    private val nestedVmPool = ArrayDeque<VirtualMachine>()

    /** eraCall 专用重入深度闸（REQ-4，v34）：上限 8，与 hook / decision 域各自独立。 */
    private val eraCallDepthGuard = DispatchDepthGuard(maxDepth = 8, domainName = "eraCall")

    /**
     * 表达式位方法调用的**逐位实参缓冲**（PERF 2026-10-27 第四批）。
     *
     * 两张表一一对应被调方法的形参位：`values[i]` = 该位的值（REF 位为 `null`，不求值），
     * `refs[i]` = 该位的裸 [VarRef]（非 REF 位为 `null`）。生命周期严格等于
     * 「[invokeUserMethod] 一次调用」—— 见 [borrowRefCallScratch] 的 KDoc。
     */
    private class RefCallScratch {
        val values = ArrayList<Value?>(6)
        val refs = ArrayList<VarRef?>(6)
    }

    /**
     * [RefCallScratch] 的借还池（单线程，ADR-003）。
     *
     * 为什么是**借还**而不是「按 `methodDepth` 索引的固定格」：求值实参时会递归进
     * `exprCallUserMethodRef`（`@F(@G(1))` 里 G 在外层 F 还没进 `invokeUserMethod`
     * 之前就跑了，此时 `methodDepth` 还没涨），按深度索引会撞同一格、把外层的
     * 半成品实参表覆盖掉。借还池没有这个问题：借出去的不在池里。
     *
     * 归还时机 = `invokeUserMethod` 返回（含抛错）之后 —— 它内部的 `pendingRoot` /
     * `pendingRefBindings` 只在这期间持有这两张表，返回前已在 `finally` 里置空。
     */
    private val refCallScratchPool = ArrayDeque<RefCallScratch>()

    /** 借一格实参缓冲（池空则新建）。 */
    private fun borrowRefCallScratch(): RefCallScratch =
        refCallScratchPool.removeFirstOrNull() ?: RefCallScratch()

    /** 还一格实参缓冲：先断引用（`ArrayList.clear` 会把元素槽置空、保留容量）再入池。 */
    private fun returnRefCallScratch(scratch: RefCallScratch) {
        scratch.values.clear()
        scratch.refs.clear()
        // 上限只是防御「异常路径上池无限长」；正常语料深度不会超过它。
        if (refCallScratchPool.size < REF_CALL_SCRATCH_POOL_MAX) refCallScratchPool.addFirst(scratch)
    }

    /**
     * 名字 → 用户方法元数据（非事件表优先；`CompatiCallEvent` 为真时事件方法也入选）。
     * 与表达式位 [isUnloweredUserMethod] 的判定同源（spec: IdentifierDictionary.cs:561-564）。
     */
    private fun methodMetaOf(name: String): FuncMeta? =
        nonEventMeta(name)?.takeIf { it.isMethod }
            ?: firstEventMember(name)?.takeIf { it.isMethod && compatiCallEvent() }

    /**
     * 重入调用实参表 → REF 形参绑定清单（[PendingRefBinding]）。
     *
     * 只处理「头部形参位是 `#DIM REF` 私有变量 + 实参是裸 [VarRef]」的位（原版
     * `UserDefinedFunctionArgument.cs:35-69` 对 REF 位取 `Identifier.GetArray()`）：
     * - 名字解析在**调用方**作用域（[callerKey]），三层（用户变量 / `LOCAL`/`LOCALS`/
     *   `ARG`/`ARGS` / 系统数组 TARGET/ASSI/…）统一走 [resolveRefSource] →
     *   [com.kotera.port.core.vars.VariableStore.refBindTarget] 的查表链
     *   （原版 `LocalVariableToken.GetArray()` spec: LocalVariableToken.cs:17-37、
     *   `VariableToken.GetArray()` spec: VariableData.cs:2389-2488）；
     * - 全部查不到的实参（角色变量等 `allowChara:false` 面）保持旧口径静默跳过
     *   （TODO(verify)），被调首次读时才报 EmptyRefVar。
     */
    private fun buildPendingRefBindings(
        meta: FuncMeta,
        args: List<Value?>,
        refArgs: List<VarRef?>,
        callerKey: String?,
    ): List<PendingRefBinding> {
        if (refArgs.isEmpty()) return emptyList()
        val paramNames = program.paramNames(meta.index)
        if (paramNames.isEmpty()) return emptyList()
        var out: ArrayList<PendingRefBinding>? = null
        for (i in args.indices) {
            val vr = refArgs.getOrNull(i) ?: continue
            val pn = paramNames.getOrNull(i) ?: continue
            val target = refUserParamAt(pn, meta) as? RefUserVar ?: continue
            val isStr = vr.operandType == OperandType.STR
            // 实参侧名字在**调用方**作用域解析（原版 variableTerm.Identifier.GetArray()
            // 发生在调用者侧）；用户变量 / 局部 / 系统三层由 resolveRefSource 统一查表。
            val src = resolveRefSource(vr.name, callerKey) ?: continue
            (out ?: ArrayList<PendingRefBinding>(4).also { out = it })
                .add(PendingRefBinding(target, src, isStr, meta.name, i + 1))
        }
        return out ?: emptyList()
    }

    // ------------------------------------------------------------------
    // 事件派发（CALLEVENT / EVENTFIRST / EVENTTRAIN / ...）
    // ------------------------------------------------------------------

    private var eventActive = false

    /**
     * 事件派发的统一成员引用（M2-6）：四桶表与 FunctionTable 两条装载视图归一到同一形状，
     * 执行器只认物理下标 + 桶位 + ONLY / SINGLE 旗标，不关心元数据来自哪张表。
     */
    private class EventMemberRef(
        val physicalIndex: Int,
        val bucket: Int,
        val isOnly: Boolean,
        val isSingle: Boolean,
    )

    /**
     * 解析事件成员执行序（M2-6 派发源裁定）：[eventRegistry] 在场即接管，否则回退
     * [FunctionTable.eventCallOrder]。
     *
     * **在场即接管，不静默回落**：四桶表在场而该事件无成员时返回 null（按「事件不存在」
     * 处理），绝不退回旧表造出第二套派发源。两条路的成员形状归一到 [EventMemberRef]，
     * 调用方只认物理下标 + 桶位 + 旗标。两条路都按 C# 的**并列加桶**展开（在册 B23）：
     * 成员命中几个桶就出现几条引用（`#PRI`+`#LATER` 两次、`#ONLY` 桶 0 与桶 2 各一条），
     * 序 = 外层桶序 + 同桶装载序，由 [FunctionTable.eventDispatchOrder] /
     * [com.kotera.port.core.code.EventRegistry.of] 单源给出，不依赖 Map 迭代次序。
     */
    private fun resolveEventMembers(name: String): List<EventMemberRef>? {
        val registry = eventRegistry
        if (registry != null) {
            val fromRegistry = registry.membersOf(name)
            return fromRegistry.takeIf { it.isNotEmpty() }?.map {
                EventMemberRef(it.physicalIndex, it.bucket, it.isOnly, it.isSingle)
            }
        }
        return table.eventDispatchOrder(name)?.map { (meta, bucket) ->
            EventMemberRef(meta.index, bucket, meta.isOnly, meta.isSingle)
        }
    }

    /**
     * 事件派发：按四桶执行序（ONLY → PRI → NORMAL → LATER，同桶链接序）逐成员执行。
     *
     * **派发源（M2-6）**：[eventRegistry] 在场（Mod 链装配）时以它为唯一真源，成员来自
     * LSC 的显式一对多事件视图，base 与各 Mod 同名事件成员全保留；null（关态 / 无 Mod）
     * 时走 [FunctionTable.eventCallOrder]，逐位不变。**在场即接管**，事件名为空按「不存在」
     * 处理，不静默退回旧表造出第二套派发源。
     * - #ONLY 成员执行完即终止整个派发。spec: ProcessState.cs:326-333（IsOnly →
     *   FinishEvent）+ CalledFunction.cs:259-264。
     * - #SINGLE 成员返回 1 → 跳过同桶剩余成员。spec: ProcessState.cs:306-310 +
     *   CalledFunction.cs:245-257（ShiftNextGroup）。
     * - 非事件同名函数存在 → CodeEE。spec: CalledFunction.cs:69-77
     *   （CalleventToNonEventFunc）。
     * - 事件不存在 → 返回 false 静默跳过。spec: CALLEVENT_Instruction
     *   FunctionIdentifier.cs:3602-3610（calledFunction == null → 无动作）。
     * - 事件进行中再入 → CodeEE。spec: ProcessState.cs:386-393
     *   （CalleventBeforeFinishEvent）。
     *
     * @return 是否执行了至少一个成员（false = 事件不存在）
     */
    fun executeEvent(name: String): Boolean {
        val order = resolveEventMembers(name) ?: run {
            // spec: CalledFunction.cs:69-76 —— GetEventLabels 为空但 GetNonEventLabel 命中
            // ⇒ CalleventToNonEventFunc（官方 zhs 文案，含被命中非事件 label 的文件:行号）。
            nonEventMeta(name)?.let { throw nonEventAsEventError(name, it) }
            // A1（2026-11-26）：mod 自定义事件域（EventDispatchRegistry.declare）的键在构建期
            // EventRegistry 里没有成员链，但已声明且运行期有处理器时必须照常派发——否则
            // declare → register → trigger 全链在引擎侧静默无效果（旧形态：成员链 null 直接
            // false，连 Kotlin 处理器都不跑）。空成员表进同一派发体：四桶序 / SINGLE 截断 /
            // hook 包裹逐位同口径，ERB 成员循环自然为零趟。
            if (!ModEventWiring.hasHandlers(store, name)) return false
            emptyList()
        }
        if (eventActive) {
            // 官方 zhs CalleventBeforeFinishEvent（lang.emuera-zhs.xml:735 / Lang.cs:3122）。
            throw CodeEE("EVENT函数结束前执行了CALLEVENT命令")
        }
        eventActive = true
        try {
            // §20.1 事件 hook：按**事件名**查槽（无槽 = 直接派发，逐位不变）；SkipOriginal 时
            // 整个事件成员链不跑、Postfix 照常，返回值经 [FunctionHookWiring] 折回 Boolean。
            return FunctionHookWiring.dispatchEvent(store, name) {
                dispatchEventMembers(order, name)
                true
            }
        } finally {
            eventActive = false
            // AL 车：事件派发收尾 flush —— 四桶与 hook 全部跑完、eventActive 已清、尚未返回
            // 调用方，此刻才允许派发「处理器里 events.trigger 入队」的事件（不嵌套、不乱序）。
            ModEventTriggerWiring.flushDeferred(store)
        }
    }

    /**
     * 逐成员派发（[executeEvent] 的循环体）：ONLY 命中即整链终止，SINGLE 返回 1 只截断本桶。
     *
     * 整链终止（2026-10-26 深审补）：原版事件成员全在同一次 runScriptProc 行泵里派发
     * （ProcessState.cs:326-337 的 ShiftNext 逐成员推进，泵条件 Process.cs:1081
     * `while (console.IsRunning && !state.ScriptEnd)`）。任一成员把整条脚本链停掉后后续成员
     * 一律不再派发：QUIT 家族只置 ConsoleState.Quit（Process.cs:1307-1319 → EmueraConsole.cs:731-735，
     * IsRunning 转假 :270-284）；SAVEGAME/LOADGAME 把 state 换成 Clone() 出的空 functionList
     * （ProcessState.cs:475-484）、LOADDATA 清空函数栈（:202-217）⇒ ScriptEnd（:34）即为真。
     * 移植侧每个成员是独立一次 runEntry，其 StmtOutcome.Unwind 只结束该次 run、退回本循环继续
     * i++ —— 故在每次成员 run 之后按「整链终止读数」收尾：quitRequested（QUIT 粘滞位）或
     * SaveLoadHandoff 新落下的待消费系统状态位（SAVEGAME/LOADGAME/LOADDATA 的脚本链作废信号）。
     * 入口快照用于区分「本就挂着待消费状态」（不该由本循环认领）与「本循环内新落下」。
     */
    private fun dispatchEventMembers(order: List<EventMemberRef>, eventKey: String) {
        val handoff = SaveLoadHandoff.of(store)
        val handoffAtEntry = handoff?.systemState
        // 桶 0（#ONLY）：执行完即终止整个派发。运行期注册硬拒 ONLY 桶
        // （见 EventDispatchRegistry.register），故这里只可能是 ERB 成员。
        val start = dispatchOnlyBucket(order)
        // 桶 1..3（PRI → NORMAL → LATER）：同桶内先 ERB 成员（链接序），再运行期处理器（注册序）。
        if (start >= 0) dispatchRemainingBuckets(order, start, eventKey, handoff, handoffAtEntry)
    }

    /**
     * 跑 PRI / NORMAL / LATER 三桶（`#ONLY` 已由 [dispatchOnlyBucket] 处理）。
     *
     * 整链终止读数一旦为真就跳出循环：`QUIT` 或脚本链作废时余下桶一律不跑。
     */
    private fun dispatchRemainingBuckets(
        order: List<EventMemberRef>,
        start: Int,
        eventKey: String,
        handoff: SaveLoadHandoff?,
        handoffAtEntry: SystemStateCode?,
    ) {
        var i = start
        var bucket = EventBucket.PRI.index
        var aborted = false
        while (!aborted && bucket <= EventBucket.LATER.index) {
            val outcome = dispatchBucketMembers(order, i, bucket, handoff, handoffAtEntry)
            i = outcome.nextIndex
            aborted = outcome.chainAborted
            // §6.1 事件贡献点：本桶的运行期 Kotlin 处理器（未安装接线 / 无注册 = 完全旁路）。
            // 与 ERB 的 #SINGLE 同口径：本桶已被截断时就不再跑本桶余下成员（含这些处理器）。
            if (!aborted && !outcome.truncated && ModEventWiring.hasHandlers(store, eventKey)) {
                ModEventWiring.runBucket(store, eventKey, bucket)
                aborted = chainAborted(handoff, handoffAtEntry)
            }
            bucket++
        }
    }

    /**
     * 跑 `#ONLY` 桶（桶 0）。
     *
     * @return 后续桶的起始下标；`-1` = ONLY 成员已把整条事件链终止，调用方直接收尾。
     */
    private fun dispatchOnlyBucket(order: List<EventMemberRef>): Int {
        if (order.isEmpty() || order.first().bucket != EventBucket.ONLY.index) return 0
        runEntry(order.first().physicalIndex, null)
        // ONLY 成员执行完即终止整条派发（spec ProcessState.cs:326-333）。
        return -1
    }

    /** 一个可注册桶（PRI/NORMAL/LATER）的派发读数：下一个下标 / 是否被 #SINGLE 截断 / 整链是否终止。 */
    private class BucketOutcome(val nextIndex: Int, val truncated: Boolean, val chainAborted: Boolean)

    /**
     * 跑某桶的 ERB 成员（同桶链接序），并在每次成员 run 之后按「整链终止读数」收尾。
     *
     * [truncated] 只截断本桶余下成员（`#SINGLE` 语义），跨桶照派；[BucketOutcome.chainAborted]
     * 一旦为真，调用方必须立即结束整个派发。已截断时本桶余下成员连 run 都不做。
     */
    private fun dispatchBucketMembers(
        order: List<EventMemberRef>,
        start: Int,
        bucket: Int,
        handoff: SaveLoadHandoff?,
        handoffAtEntry: SystemStateCode?,
    ): BucketOutcome {
        var i = start
        var truncated = false
        while (i < order.size && order[i].bucket == bucket) {
            val member = order[i]
            i++
            if (!truncated) {
                val ret = runEntry(member.physicalIndex, null)
                if (chainAborted(handoff, handoffAtEntry)) return BucketOutcome(i, truncated, chainAborted = true)
                truncated = member.isSingle && ret == 1L
            }
        }
        return BucketOutcome(i, truncated, chainAborted = false)
    }

    /**
     * 整链终止读数（逐成员 run 之后取）：`QUIT` 粘滞位置位，或 `SaveLoadHandoff` 新落下了
     * 待消费系统状态（SAVEGAME/LOADGAME/LOADDATA 使本条脚本链作废）。
     * 入口快照区分「本就挂着待消费状态」（不该由本循环认领）与「本循环内新落下」。
     */
    private fun chainAborted(handoff: SaveLoadHandoff?, handoffAtEntry: SystemStateCode?): Boolean =
        quitRequested || handoff?.systemState?.let { it != handoffAtEntry } == true

    // ------------------------------------------------------------------
    // B24 重投链（BEFORE_THROW / BEFORE_ERROR —— 4.981 蛇版专属事件钩子）
    // ------------------------------------------------------------------

    // 以下三状态位与五枚暂存是 4.981 执行相位的错误传播/事件重投状态机
    // （`Process.State.cs:188-199` 的属性族），1.824 全树无此三维（其 `Process.cs:438-478`
    // 的 DoScript catch 是单段直接分派）⇒ 按复刻目标 4.981 取，属有意偏离 1.824（代际差）。
    // 端口承载点 = 本类实例字段（事件派发与脚本泵都是本类职责，会话生命周期同 store），
    // 禁静态可变全局（铁律 4）。

    /**
     * 「BEFORE_THROW 事件帧在执行栈上」（原版 `Process.State.cs:195` 属性；置位
     * `Process.ScriptProc.cs:830` + `Process.State.cs:532-538`，清位 `Process.cs:425`）。
     * 原版语义 = functionList 里存在 `IsEvent && FunctionName == "BEFORE_THROW"` 帧；
     * 端口事件成员是独立（嵌套）VM run（[dispatchBucketMembers] 同形），位在派发前置于
     * 派发出口（含异常穿出时保持）清/读 —— 覆盖窗口与栈扫描判定等价（含成员内 CALL 的
     * 函数执行期）。读点 = [throwCommandHook] 的嵌套判定（`Process.ScriptProc.cs:795-804`）
     * 与 [scriptCatchGuarded] 的段 3 分派（`Process.cs:422`）。
     */
    private var inBeforeThrow = false

    /**
     * 「BEFORE_ERROR 事件帧在执行栈上」（`Process.State.cs:193`；置位 `Process.cs:441`，
     * 正常派发完成后**保持 true** `Process.State.cs:547`）。读点 = [scriptCatchGuarded]
     * 段 1 分派（`Process.cs:386`）。
     */
    private var inBeforeError = false

    /**
     * 「BEFORE_THROW 重投后跳过 BEFORE_ERROR」一次性位（`Process.State.cs:194`；置位
     * `Process.State.cs:535`，清位 `Process.cs:408`）。读点 = [scriptCatchGuarded] 段 2
     * （`Process.cs:405`）：THROW 的重投异常以此报告并终止，**不再派发 BEFORE_ERROR**
     * —— 这是契约 §2-④ 两条独立开关规则之外的第二处「不叠」语义（原版位驱动，非键驱动）。
     */
    private var skipBeforeError = false

    /** THROW 消息暂存（`Process.ScriptProc.cs:817` 写；`Process.State.cs:190` ClearPendingThrow）。 */
    private var pendingThrowMessage: String? = null

    /**
     * THROW 指令行暂存（`Process.ScriptProc.cs:818` 写 `func` = THROW 指令行）。
     * 原版形状是 `InstructionLine`；端口存轻量位置四元组（[ThrowSite]）——[StmtEnv] 是
     * VM 内部可复用可变对象、不得跨语句持有（其 KDoc 约定），重投盖章时经
     * [rebuildCodeEEWithPosition] 复制进新异常。消费点 = 重投位置（`Process.State.cs:539`）、
     * 段 2/段 3 的 throwLine（`Process.cs:409`/`:427`）。
     */
    private var pendingThrowLine: ThrowSite? = null

    /** 派发 BEFORE_ERROR 时暂存的原始异常（`Process.cs:449` 写；`Process.State.cs:559-561` 消费）。 */
    private var pendingErrorException: CodeEE? = null

    /** 派发 BEFORE_ERROR 时暂存的出错行（`Process.cs:450` 写；`Process.cs:389` 段 1 消费）。 */
    private var pendingErrorCurrentLine: ThrowSite? = null

    /**
     * 派发 BEFORE_ERROR 时暂存的「出错时是否系统 proc 期」（`Process.cs:451` 写；
     * `Process.cs:396` 段 1 消费，决定 handleExceptionInSystemProc / handleException 文案差）。
     * 端口系统 handler 与脚本同泵（[BeginFlow] 一步一停，没有独立 systemProc 泵），本位
     * 恒 false = 报错文案一律走脚本路径变体。TODO(verify)：若将来宿主错误面要区分
     * 「函数结束后发生错误」（FuncEndError）文案，位面接线点在 [scriptCatchGuarded] 段 4。
     */
    private var pendingErrorSystemProc = false

    /** `Process.State.cs:190` `ClearPendingThrow()` 的同形。 */
    private fun clearPendingThrow() {
        pendingThrowMessage = null
    }

    /**
     * 暂存的「脚本行位置」（原版 `LogicalLine`/`InstructionLine` 的端口最小面）：
     * 报错盖章只用这五元（[stampPosition] 同一判据），不持有行对象。
     */
    private class ThrowSite(
        val funcName: String?,
        val functionKey: String,
        val line: Int,
        val pc: Int,
        val scriptFile: String?,
    )

    /** [StmtEnv] 现场快照（[throwCommandHook] 的 `PendingThrowLine = func` 写点形状）。 */
    private fun siteOfEnv(env: StmtEnv): ThrowSite = ThrowSite(
        env.functionName,
        env.functionKey,
        env.line,
        env.pc,
        scriptFileOfIndex(activeVm.currentFunctionIndex, env.functionKey),
    )

    /** 异常自带位置读出（`line`/`pc` 的无值哨兵 = -1，[stampPosition] 同判据）；无位置 → null。 */
    private fun siteOfCodeEE(e: CodeEE): ThrowSite? {
        if (e.funcName == null && e.line < 0 && e.pc < 0) return null
        return ThrowSite(e.funcName, e.funcName ?: "", e.line, e.pc, e.scriptFile)
    }

    /** 按暂存位置给异常盖章（消息与元数据原样保留，只换位置维度）。 */
    private fun repositioned(e: CodeEE, site: ThrowSite?): CodeEE {
        site ?: return e
        return rebuildCodeEEWithPosition(e, site.funcName, site.line, site.pc, site.scriptFile)
    }

    /**
     * THROW 命令的钩子分派（4.981 `Process.ScriptProc.cs:784-832` 逐步同构；此处 `e` 就是
     * 语句层抛出的 `CodeEE(throwMessage)`，`e.message` 在 [stampPosition] 之前 = 原始消息）。
     *
     * 1. 嵌套判定（`:795-812` 扫 functionList）：BEFORE_* 帧内 THROW → `console.PrintSingleLine`
     *    + break（继续下一条指令）⇒ 端口打印后返回 null（吞掉 = [ExecResult.Normal]）。
     * 2. 暂存（`:817-818`）+ 开关门（`:819`，规则 B：`DisableBeforeErrorThrow` 只掐
     *    BEFORE_THROW 取用）+ 事件解析（`CallEventFunction` 的 null/throw 二态，
     *    `Process.CalledFunction.cs:133-157`）。
     * 3. 无钩子（YES 档 / 无 BEFORE_THROW 事件定义）→ `ClearPendingThrow()`（`:822`）+
     *    原样盖章重抛（`:823`）＝ bthook 保守形（开关 YES、零派发）行为逐字不变。
     * 4. 有钩子 → `InBeforeThrow = true`（`:830`）+ 行泵执行 BEFORE_THROW 体（`:831` break）
     *    ⇒ 端口 = [dispatchBeforeEventMembers] 嵌套 VM 同步派发（`Process.State.cs:598-614`
     *    isBeforeEvent 豁免嵌套事件闸的同位：不走 [executeEvent] 的 eventActive 闸）。
     *    成员体执行中抛错（THROW 派发体内新错）**不在此接**：`inBeforeThrow` 保持 true
     *    穿出，交 [scriptCatchGuarded] 段 3 报原始 THROW 消息（`Process.cs:426` 的
     *    `PendingThrowMessage ?? ec.Message`）。
     * 5. 派发正常返回 = BEFORE_THROW 帧结束（`Process.State.cs:528-540` Return 同位体）：
     *    pending 在 → 清 pending + `skipBeforeError = true`（`:534`）+ 以 THROW 行为位置
     *    重投 CodeEE（`:539`），它穿出本语句、穿出整条调用栈，交 [scriptCatchGuarded] 段 2。
     *
     * @return null = 打印后吞掉（继续下一条指令）；非 null = 抛出该异常。
     */
    private fun throwCommandHook(e: CodeEE, env: StmtEnv): CodeEE? {
        val throwMessage = e.message ?: ""
        if (inBeforeThrow || inBeforeError) {
            // Process.ScriptProc.cs:808-816 —— BEFORE_* 帧内 THROW：打印消息、继续。
            execContext.console.printSingleLine(throwMessage)
            return null
        }
        pendingThrowMessage = throwMessage
        val site = siteOfEnv(env)
        pendingThrowLine = site
        val order = if (configBool(ConfigKey.DisableBeforeErrorThrow)) {
            null
        } else {
            resolveBeforeEventOrder("BEFORE_THROW")
        }
        // 单出口形状（detekt ReturnCount）：无钩子分支与重投分支各自算出要抛的异常。
        val out: CodeEE = if (order == null) {
            // Process.ScriptProc.cs:822-823 —— YES 档 / 无钩子 / 非事件同名：原行为。
            throwWithoutHook(e, env)
        } else {
            inBeforeThrow = true
            dispatchBeforeEventMembers(order)
            // Process.State.cs:528-540 —— BEFORE_THROW 帧结束（Return 同位体；嵌套 run 的
            // depth==0 _RET 即成员/整链 RETURN）。inBeforeThrow = false 同时覆盖 pending
            // 分支（`:532`）与 fall-through 分支（`:537-538`）。
            inBeforeThrow = false
            // `:531` 清 pendingThrowMessage；`:534` 置跳过位；`:539` 重投（位置 = THROW 行）。
            // pendingThrowLine 就此清空：位置已由重投异常携带，段 2（`:409-410`）的
            // `PendingThrowLine ?? currentLine` 消费侧拿到同值，可观测等价。
            val msg = pendingThrowMessage
            clearPendingThrow()
            pendingThrowLine = null
            if (msg != null) {
                skipBeforeError = true
                rebuildCodeEEWithPosition(CodeEE(msg), site.funcName, site.line, site.pc, site.scriptFile)
            } else {
                // pending 为空的 fall-through（`:537-538` → `currentLine = ReturnAddress`）
                // 理论不可达：THROW 派发必先设 pending（`:817`），端口路径无第二处清写点。
                // 保底按无钩子语义抛原异常，可观测行为 = 与 YES 档一致。
                throwWithoutHook(e, env)
            }
        }
        return out
    }

    /** 无钩子出口（`:822-823`）：清暂存 + 原异常盖语句位置章重抛（开关 YES 档的原行为）。 */
    private fun throwWithoutHook(e: CodeEE, env: StmtEnv): CodeEE {
        clearPendingThrow()
        pendingThrowLine = null
        return stampPosition(e, env)
    }

    /**
     * BEFORE_* 事件成员序解析（`CallEventFunction` 的 null/throw 二态同位，
     * `Process.CalledFunction.cs:133-157`）：有成员 → 返回成员序；非事件同名命中 →
     * `CalleventToNonEventFunc`（`CalledFunction.cs:143-149` 在 `return null` 之前 throw）
     * ⇒ 走 [nonEventAsEventError] 同一条文案源（契约 §2-⑥：YES/NO 两档同路——YES 档
     * 根本不进解析（开关短路在 [throwCommandHook]/[scriptCatchGuarded]），NO 档走这里）；
     * 两表皆无 → null（无钩子）。
     */
    private fun resolveBeforeEventOrder(name: String): List<EventMemberRef>? =
        resolveEventMembers(name) ?: run {
            nonEventMeta(name)?.let { throw nonEventAsEventError(name, it) }
            null
        }

    /**
     * BEFORE_* 成员泵（`IntoFunction` + 行泵 continue 的端口同位）：桶序 = ONLY → PRI →
     * NORMAL → LATER（`resolveEventMembers` 已展开并列加桶），#ONLY 执行完即终止整链
     * （`ProcessState.cs:326-333`），#SINGLE 返回 1 只截断本桶（`:306-310`），
     * QUIT/读档整链终止读数与 [dispatchBucketMembers] 同一判据。成员用 [runBeforeEventMember]
     * 的嵌套 VM 独立 run 执行（外层 [runEntry] 的 inRun 闸不可用），不走
     * FunctionHookWiring —— mod 域事件钩子不覆盖引擎内部错误事件（无 C# 对应物，忠实保守）。
     */
    private fun dispatchBeforeEventMembers(order: List<EventMemberRef>) {
        val handoff = SaveLoadHandoff.of(store)
        val handoffAtEntry = handoff?.systemState
        if (order.isNotEmpty() && order.first().bucket == EventBucket.ONLY.index) {
            runBeforeEventMember(order.first().physicalIndex)
            return
        }
        // 单层游标：成员已按桶展开（resolveEventMembers 单源，桶位单调不减），
        // 桶位切换即重置截断；被截断桶的余下成员只推游标不跑（跳转语句零 continue）。
        var i = 0
        var bucket = EventBucket.PRI.index
        var truncated = false
        while (i < order.size) {
            val member = order[i]
            i++
            if (member.bucket != bucket) {
                bucket = member.bucket
                truncated = false
            }
            if (!truncated) {
                val ret = runBeforeEventMember(member.physicalIndex)
                if (chainAborted(handoff, handoffAtEntry)) return
                truncated = member.isSingle && ret == 1L
            }
        }
    }

    /**
     * 单个 BEFORE_* 成员的独立 run（[invokeUserMethod] 嵌套通道同形：借 [nestedVmPool]
     * 的派生 VM、切 [activeVm]、`run(memberIndex)` 从成员函数直接起跑、finally 成对归还）。
     * 事件成员零实参（`CallEventFunction` 不绑 ARG，`Process.CalledFunction.cs:133-157`），
     * 引擎级函数屏蔽与根级短路同口径（被屏蔽成员按空体 `RETURN 0`）。
     */
    private fun runBeforeEventMember(memberIndex: Int): Long {
        if (stubTable.hit(memberIndex)) return 0L
        val nested = nestedVmPool.removeFirstOrNull() ?: vm.deriveNestedVm(this, vmConfig)
        val prevActive = activeVm
        activeVm = nested
        try {
            pendingRoot = null
            pendingRootBind = false
            return nested.run(memberIndex)
        } finally {
            activeVm = prevActive
            pendingRoot = null
            pendingRootBind = false
            nestedVmPool.addFirst(nested)
        }
    }

    /**
     * BEFORE_ERROR 帧正常结束的重投读数（`Process.State.cs:541-563` 三出口同构）。
     * `inBeforeError` 保持 true（`:547`）——由 [scriptCatchGuarded] 段 1 消费后终局清。
     * `:562` 的「BEFORE_ERROR finished but no pending error」是取证面文案（端口盘上
     * 0 命中核对过），不进三语文案表（契约 §2-②）。
     */
    private fun beforeErrorReturnThrow(): CodeEE {
        val throwMsg = pendingThrowMessage
        val err = pendingErrorException
        // 单出口形状（detekt ReturnCount）：三分支各自算出要重投的异常，副作用就地清。
        val out: CodeEE = when {
            throwMsg != null -> {
                // `:551-557`：BEFORE_ERROR 期间挂着的 THROW 暂存优先（端口路径上不可达——
                // BEFORE_* 帧内 THROW 被 [throwCommandHook] 打印吞掉、不再写 pending；
                // 防御性同形保留，保证两代宿主对同一暂存状态的出口一致）。
                val pos = pendingThrowLine
                pendingThrowMessage = null
                pendingThrowLine = null
                pendingErrorException = null
                if (pos != null) {
                    rebuildCodeEEWithPosition(CodeEE(throwMsg), pos.funcName, pos.line, pos.pc, pos.scriptFile)
                } else {
                    CodeEE(throwMsg)
                }
            }
            err != null -> {
                // `:558-562`：位置 = 原异常自带 Position（`ec is EmueraException ee` 分支）
                // 优先，否则 `pendingErrorCurrentLine`；消息 = 原异常 message。
                pendingErrorException = null
                repositioned(CodeEE(err.message ?: ""), siteOfCodeEE(err) ?: pendingErrorCurrentLine)
            }
            else -> {
                pendingErrorException = null
                CodeEE("BEFORE_ERROR finished but no pending error")
            }
        }
        return out
    }

    /**
     * DoScript catch 的端口同位体（4.981 `Process.cs:365-459` 四段分派；1.824
     * `Process.cs:438-478` 是单段直接分派，无此链——段数差表见
     * `.workbuddy/GAP-BTCHAIN1.md` §1，按 4.981 形实现）。包住 [beginFlow.step] 的三处
     * 宿主驱动入口（[beginStep] / [resumeSystem] / [gotoTitle]）。
     *
     * while 循环复刻原版行泵 continue：段 4 派发 BEFORE_ERROR 后，帧结束重投
     * （[beforeErrorReturnThrow]）或成员体内新错回到段 1 终局收口（`Process.cs:386-403`）。
     * 「handleException 同位」= 报错异常穿出本方法交宿主终局展示（壳层只做终局展示，
     * 契约 §1；重投链本身全部落在本执行相位）。`ClearFunctionListPreserveTrace`
     * （`Process.cs:401`/`:418`/`:437`）端口 = no-op：CodeEE 穿出 run 时 finally
     * unwindScopes 已拆整栈，trace 面端口无此维度。终局清位（[finishScriptErrorFace]）
     * 是端口附加语义：原版 DoScript 返回后位面随下次 BeginTitle 换 state 重建，端口
     * [ProcessRuntime] 实例跨局复用，抛出前显式清 = 等价重建（位无读者）。
     *
     * 开关 YES 档可观测性不变：三位皆否进段 4，`DisableBeforeErrorThrow` 短路解析 →
     * 原异常原样穿出（`Process.cs:443` 规则 A 的 null 分支 + `:457-459`）。
     */
    private fun scriptCatchGuarded(step: () -> StateStep): StateStep {
        // F-I-02：首段 step() 抛出**非 CodeEE**（引擎缺陷 NPE/IOOBE/Error 等）时，第二个 try
        // 的 finally 尚未进入，finishScriptErrorFace 兜不到，BEFORE_* 位会残留。用 runCatching
        // 收首段结果（stdlib 内联兜 Throwable，源码不写过宽 catch 子句）：成功直接返回；
        // CodeEE 进下方错误泵；其余异常幂等清位面后原样抛出（清理再包 runCatching，保证原异常
        // 不被清理异常掩盖），不吞错、不转 CodeEE。正常返回 StateStep（StepOutcome 状态机码，
        // BeginFlow.kt:536-605）是状态机返回值，不走异常分支。
        val outcome = runCatching { step() }
        if (outcome.isSuccess) return outcome.getOrThrow()
        val thrown = requireNotNull(outcome.exceptionOrNull())
        val first: CodeEE = if (thrown is CodeEE) {
            thrown
        } else {
            runCatching { finishScriptErrorFace() }
            throw thrown
        }
        var ec: CodeEE = first
        try {
            while (true) {
                // 段 1-3（Process.cs:386-439）：BEFORE_* 位驱动的终局分派；命中即收口抛出。
                val terminal = terminalOfBeforeSegments(ec)
                if (terminal != null) throw terminal
                // 段 4 Normal path（Process.cs:441-459）：null = 无钩子 → 原异常原样穿出
                //（:457-459，YES 档零派发的逐字保证）。
                val next = dispatchBeforeErrorSegment(ec) ?: throw ec
                // Process.cs:455 continue 行泵：帧结束重投或体内新错回环到段 1（原版再进
                // catch 的等价形状）。
                ec = next
            }
        } finally {
            // 位面兜底复位（端口附加）：原版 DoScript 抛出后 `state` 随下一次 BeginTitle 重建，
            // 三位随旧实例一起丢；端口 [ProcessRuntime] 实例跨局复用，必须显式清。
            // 不兜会漏的正是「段 4 里解析就抛」这条出口：`dispatchBeforeErrorSegment` 已置
            // inBeforeError=true，`resolveBeforeEventOrder` 命中非事件同名时
            // CalleventToNonEventFunc 直接穿出（`CalledFunction.cs:143-149` 在 return null 之前
            // throw），位就永久留 true ⇒ 之后整局的 THROW 都被 [throwCommandHook] 当
            // 「BEFORE_* 帧内 THROW」打印后吞掉。终局分支内部已各自调过，这里幂等；
            // 本泵只会抛不会正常返回，故此 finally 等价「异常出口兜底」而不改成功路径。
            finishScriptErrorFace()
        }
    }

    /**
     * 段 1-3 终局分派（[scriptCatchGuarded] 的循环体前半）：命中某段则完成终局清位并
     * 返回要抛出的报错异常；三位皆否返回 null（交段 4）。
     */
    private fun terminalOfBeforeSegments(ec: CodeEE): CodeEE? {
        // 三位互斥（同一时刻至多一段活跃）；单出口形状（detekt ReturnCount）。
        val out: CodeEE? = when {
            // 段 1（Process.cs:386-403）：BEFORE_ERROR 帧期出错 —— 报最新错、原出错行。
            //（`:396` 的 pendingErrorSystemProc 分派在端口恒 false，见位 KDoc；文案差
            // 归宿主错误面，分派异常本身两路同形 = 穿出。）
            inBeforeError -> {
                val errorLine = pendingErrorCurrentLine ?: siteOfCodeEE(ec)
                val out = repositioned(ec, errorLine)
                finishScriptErrorFace()
                out
            }
            // 段 2（Process.cs:405-419）：BEFORE_THROW 重投异常 —— 报该异常 + THROW 行。
            skipBeforeError -> {
                skipBeforeError = false
                val throwLine = pendingThrowLine ?: siteOfCodeEE(ec)
                pendingThrowLine = null
                val out = repositioned(ec, throwLine)
                finishScriptErrorFace()
                out
            }
            // 段 3（Process.cs:422-439）：BEFORE_THROW 帧期出错 —— 报原始 THROW 消息
            // （不叠 BEFORE_ERROR；契约 §2-④ 的位驱动规则）。
            inBeforeThrow -> {
                inBeforeThrow = false
                val throwMsg = pendingThrowMessage ?: (ec.message ?: "")
                val throwLine = pendingThrowLine ?: siteOfCodeEE(ec)
                pendingThrowMessage = null
                pendingThrowLine = null
                val out = rebuildCodeEEWithPosition(
                    CodeEE(throwMsg),
                    throwLine?.funcName,
                    throwLine?.line ?: -1,
                    throwLine?.pc ?: -1,
                    throwLine?.scriptFile,
                )
                finishScriptErrorFace()
                out
            }
            else -> null
        }
        return out
    }

    /**
     * 段 4 Normal path（Process.cs:441-459）：置 BEFORE_ERROR 位 + 暂存三枚 + 派发 +
     * 帧结束重投。返回值 = 下一轮循环进段 1 的异常（重投读数或成员体内新错）；
     * null = 无钩子（YES 档 / 无 BEFORE_ERROR 定义），调用方按 `:457-459` 原样抛出
     * 现异常。`resolveBeforeEventOrder` 的 CalleventToNonEventFunc 抛出照原版穿出
     * DoScript catch 面。
     */
    private fun dispatchBeforeErrorSegment(ec: CodeEE): CodeEE? {
        inBeforeError = true
        val order = if (configBool(ConfigKey.DisableBeforeErrorThrow)) {
            null
        } else {
            resolveBeforeEventOrder("BEFORE_ERROR")
        }
        if (order == null) {
            inBeforeError = false
            return null
        }
        pendingErrorException = ec
        pendingErrorCurrentLine = siteOfCodeEE(ec)
        pendingErrorSystemProc = false
        return try {
            dispatchBeforeEventMembers(order)
            beforeErrorReturnThrow()
        } catch (inner: CodeEE) {
            inner
        }
    }

    /**
     * 终局清位（端口附加，见 [scriptCatchGuarded] KDoc）：等价原版「DoScript 返回后
     * state 随 BeginTitle 重建」的位面复位。pendingThrow 两枚在段 2/段 3 已清，这里兜底。
     */
    private fun finishScriptErrorFace() {
        inBeforeThrow = false
        inBeforeError = false
        skipBeforeError = false
        clearPendingThrow()
        pendingThrowLine = null
        pendingErrorException = null
        pendingErrorCurrentLine = null
        pendingErrorSystemProc = false
    }

    // ------------------------------------------------------------------
    // GOTOFORM / TRYGOTOFORM（$ 标签运行期解析）
    // ------------------------------------------------------------------

    /**
     * $ 标签表注入点 —— m3-compile（erbcc）落地后，把编译元数据里的
     * `$标签 → pc` 映射按函数键灌进来（[installLabelTable]）。
     *
     * 控制转移本身属语句层：GOTOFORM 编译为"`$名`求值 + 动态跳转"，语句执行器
     * 运行期经 [resolveLabel]/[tryResolveLabel] 把标签解析为目标 pc，再驱动 VM
     * 转移（core/code 目前无按 pc 的动态跳转指令，需与 compile agent 协商，
     * 见 TODO(verify)）。
     *
     * **现行生产路径并不经过本接口**（2026-11-04 lane labeldollar 核）：扁平字节码通道里
     * GOTOFORM/TRYGOTOFORM 编成 `_JUMP_BY_NAME`，由 [com.kotera.port.core.code.VirtualMachine]
     * 直查 `FunctionInfo.labelNames/labelPcs`（`Vm.kt` 的 `_JUMP_BY_NAME` 分支）；本表只服务
     * 侧车投影（`BootMetadata.labelPc` / `GameSession` 装配）与测试/探针注入。两条入口的
     * 名字归一必须保持同口径（大写归一，见 [tryResolveLabel] 的 KDoc）。
     */
    interface LabelTable {
        /** 返回目标 pc；未定义返回 null。functionKey 与 label 均已大写归一。 */
        fun labelPc(functionKey: String, label: String): Int?
    }

    private var labelTable: LabelTable? = null

    /** 注入标签表（编译元数据落地后调用；幂等，后装覆盖）。 */
    fun installLabelTable(t: LabelTable) {
        labelTable = t
    }

    /**
     * GOTOFORM 的标签解析（不含转移）。未定义 → CodeEE。
     * spec: GOTO_Instruction.DoInstruction（form 变体）
     * FunctionIdentifier.cs:3694-3704 —— 名字运行期求值后
     * CurrentCalled.CallLabel → LabelDictionary.GetLabelDollar
     * （按**当前函数**查，LabelDictionary.cs:382-389）；未定义 → CodeEE
     * NotDefinedLabelName。
     *
     * 屏上文案（2026-11-04 lane labeldollar 逐字核）：zhs 模板
     * `当前函数中不存在指定的标签名"${0}"`（lang.emuera-zhs.xml:540）**自带字面 `$`**，
     * `{0}` = 求值名**原文**（FunctionIdentifier.cs:3703 传 `text`，不大写化、不剥 `$`）；
     * 故命中失败显示 `名"$TAIL"`，求值名自带 `$` 时显示 `名"$$TAIL"`（官方双 `$`，照抄不修）。
     * 官方**从不剥 `$`**：`$` 只在标签定义行被词法剥掉（LogicalLineParser.cs:316-328，
     * ShiftNext 跳过行首 `$`/`@` 后取标识符），字典键因此恒不带 `$`
     * （LabelDictionary.cs:339-348）；引用侧 `$TAIL` 拼进 GOTO/GOTOFORM 参数时按字面查表
     * 恒 miss（LexicalAnalyzer.cs:330-399 的 ReadString 原样保留 `$`）。
     */
    fun resolveLabel(functionKey: String, label: String): Int =
        tryResolveLabel(functionKey, label)
            // 官方 zhs 文案（emuera-zhs.xml:540，模板自带字面 `$`；抛点
            // FunctionIdentifier.cs:3703 传 text 原文）走 err/LabelErrorText.kt 的单一真源，
            // 与 `Vm.kt` 的 `_JUMP_BY_NAME` 分支是同一条串（判据见上方 KDoc）。
            ?: throw notDefinedLabelName(label)

    /**
     * TRYGOTOFORM 的标签解析：未定义 → null（纯 TRY 语句层静默跳过本行；TRYC 变体由
     * 编译期两步式跳 catch 体首，见下）。
     * spec: FunctionIdentifier.cs:3699-3708（isTry：JumpToEndCatch 有则跳，无则不动作）。
     *
     * 「$CATCH」口径更正（2026-11-04 lane labeldollar 核）：官方**不存在** `$CATCH` 标签——
     * TRY 变体未命中时跳的是 `func.JumpToEndCatch`，即**装载期**由 TRYC 配对链写进语句对象的
     * CATCH/ENDCATCH 行（ErbLoader.cs:1339-1358：CATCH 行把 TRYC\* 语句的 JumpToEndCatch 指到
     * 自己、ENDCATCH 把 CATCH 行的指到 ENDCATCH），配合主循环 JumpTo-后先 ShiftNext 的口径
     * （Process.cs:1011/1016 + ProcessState.cs:129-133）落进 catch 体首。**纯 TRY**
     * （TRYGOTO/TRYGOTOFORM）不配对 CATCH、JumpToEndCatch 恒 null ⇒ 未命中 = 什么都不做、
     * 顺序落到下一行（= 跳过本行）。移植侧对应：`_JUMP_BY_NAME` 未命中 TRY 位 pc++；
     * TRYCGOTOFORM 由编译期两步式（miss 顺序落入 `_JUMP → catch 体首`，
     * `ErbProgramCompiler.kt` DYNAMIC_LABEL_CODES 分支）承担。
     *
     * 大小写口径：官方查表用 `Config.StrComper`（LabelDictionary.cs:16；= OrdinalIgnoreCase，
     * Config.cs:33/299-308，由 `IgnoreCase` 配置决定、默认 true（ConfigData.cs:45），本游戏
     * emuera.config 未关闭）。OrdinalIgnoreCase 是**逐字符 ASCII 折叠**；本侧归一用
     * `String.uppercase()`（**全 Unicode 大小写映射**）。ASCII 面两侧恒同；非 ASCII 折叠面
     * （全角拉丁 `ｔ→Ｔ`、`ß→SS`、`ﬁ→FI`、`ı→I`）`uppercase()` 会合并官方 Ordinal 判不同的
     * 键 = 移植侧**多命中**方向。双语料实测可达性：4.980/4.981 共 3624 条 `$标签` 定义里含
     * 全角拉丁者仅 6 条（`COUNTERＣ/Ｃ/Ｖ`、`Ｍ絶頂系`），其 GOTO 引用与定义**逐字节同形**，
     * 两种口径给出同一命中；汉字标签 `uppercase()` 恒等（单测实测钉死），两侧同果。
     * 语料 0 处 GOTOFORM/TRYGOTOFORM、0 处 `GOTO $X` 形态。差异登记见 specs/isa.yaml GOTO
     * 条目注释块（不修的判据：折叠口径是**全工程键归一**（VarDef/符号表/loader.md §keyOf），
     * 单改标签面会与已落盘的 .erbc/侧车大写键互斥）。
     *
     * 作用域口径：官方按**当前被调函数的定义实例**查（`CalledFunction.CallLabel` 传
     * `CurrentLabel`，CalledFunction.cs:204-207；字典内层键是 FunctionLabelLine **对象引用**，
     * LabelDictionary.cs:382-389 + 339-348，默认引用等值）——同名标签跨函数/跨文件**永不
     * 互串**，事件多成员时 `CurrentLabel` 随 ShiftNext 切到当前成员（CalledFunction.cs:228-243），
     * 查的是**正在跑的那一条定义**的标签，不是同名事件的并集。移植侧：VM 通道
     * `program.functions[funcStack[depth]]` 与官方同形；本接口的 `functionKey` 是**按定义**
     * 唯一的键（事件成员 = `KEY#defIndex`，`BootMetadata.labels` KDoc），调用方传错键即错域。
     */
    fun tryResolveLabel(functionKey: String, label: String): Int? =
        labelTable?.labelPc(functionKey.uppercase(), label.uppercase())

    // ------------------------------------------------------------------
    // PRINTDATA / STRDATA 数据节（注入点，键为语句池下标）
    // ------------------------------------------------------------------

    /**
     * 数据节供给注入点 —— 契约与 sem 的 ExecContext.dataSections 对齐（`sem/ExecContext.kt`
     * 的 [DataSections] KDoc）：键为该 PRINTDATA/STRDATA 语句的**语句池下标**
     * （`Program.statement(i)` 的 i；扁平通道里就是 marker 指令的 `a` 操作数），值为
     * "DATA → StrLiteral / DATAFORM → FormStringTerm" 的表达式组列表。
     *
     * 数据源头是编译产物（erbcc 导出），由本运行时持有；语句分派在 sem 侧。
     * **适配必须两条通道都接**（本类 [execContext] 已按此接线）：扁平通道读
     * `groupsOf(index)`，对象树通道读 `groupsOf(stmt)` —— 只写
     * `DataSections { rt.dataGroupsOf(it) }` 这种单方法 lambda 会在 Android
     * （扁平关）上落到默认实现、直接抛异常（2026-10-29 真机启动失败）。未注入时语句层按
     * 契约走 no-op（`StatementExecutor.execPrintData/execStrData` 的
     * `groupsOf(...) ?: return`）。
     *
     * 侧车 `BootMetadata.dataSections` 的键本来就是**语句池下标**
     * （`core/loader/BootMetadata.kt` 的该字段 KDoc），装配点是 `GameSession`
     * （`core/proc/GameSession.kt` 的 `SidecarTables`）：波次 C 起**直查**，不再建
     * 「池下标 → 语句实例」身份表（那层要 3,874 次 `Program.statement(i)`，且把语句树
     * 钉在常驻里，与「压扁即弃」相反）。容器**不**承载这段映射（规约 §9 第 4 项已结）。
     *
     * **对象树通道例外**：扁平通道关掉时（Android 生产，`GameHost` 传
     * `flatStatements = false`）VM 走语句树老路，数据节读点是
     * `DataSections.groupsOf(stmt)`（语句实例），由 [installDataSectionStatementIndex]
     * 补一张「实例 → 池下标」反查表（全量 3,874 条）。
     */
    fun interface DataSectionSource {
        /** 语句池下标 → 数据节组；未登记（含越界下标）= null。 */
        fun groupsOf(stmtIndex: Int): List<List<Expr>>?
    }

    private var dataSectionSource: DataSectionSource? = null

    /** 注入数据节表（编译产物落地后调用；幂等，后装覆盖）。 */
    fun installDataSections(src: DataSectionSource) {
        dataSectionSource = src
    }

    /**
     * 对象树通道（扁平通道关闭）用的「数据节语句实例 → 语句池下标」反查表。
     *
     * 键只收侧车登记过的下标（全量 3,874 条），不扫整个语句池（1.7M 条）；
     * 由 [com.kotera.port.core.proc.GameSession] 在 `flatStatementsEnabled == false` 时装入。
     * 扁平通道全开时没人读它，`null` 即可。
     *
     * 为什么必须有：树通道的 `PRINTDATA`/`STRDATA` 只能按实例查（`execPrintData`/`execStrData`），
     * 而波次 C 把侧车的键换成了池下标 —— 没有反查表就只能抛异常。桌面/测试默认开扁平通道，
     * 这条缝直到真机 0.2.1 才暴露（2026-10-29 启动失败「数据节键已改语句池下标」）。
     */
    // 声明为只读 Map 以去掉 java.util.IdentityHashMap 导入；运行时实际实例必须是引用相等的
    // IdentityHashMap（由 GameSession 装入）——Statement 实例按身份区分，若误传结构相等的
    // HashMap 会把不同语句实例错误合并，故调用方不得换成普通 Map。
    private var dataSectionStmtIndex: Map<Statement, Int>? = null

    /** 装反查表（仅扁平通道关闭时需要；null = 撤掉）。[index] 必须是引用相等的 IdentityHashMap。 */
    fun installDataSectionStatementIndex(index: Map<Statement, Int>?) {
        dataSectionStmtIndex = index
    }

    /** 语句层的数据节查询（未注入返回 null）。[stmtIndex] = 语句池下标。 */
    fun dataGroupsOf(stmtIndex: Int): List<List<Expr>>? = dataSectionSource?.groupsOf(stmtIndex)

    /**
     * 对象树通道的数据节查询：语句实例经 [dataSectionStmtIndex] 换成池下标再查。
     *
     * 未装反查表时**显式失败**（不静默查空：静态空会把「有数据节」与「本来没有」混成
     * 同一个 no-op，PRINTDATA 少印一段却看不出来）。未登记的语句 = 本来没有数据节 → null。
     */
    fun dataGroupsOf(stmt: Statement): List<List<Expr>>? {
        val index = dataSectionStmtIndex ?: throw UnsupportedOperationException(
            "对象树通道的数据节查询需要反查表：扁平通道关闭时须先 installDataSectionStatementIndex",
        )
        return dataGroupsOf(index[stmt] ?: return null)
    }

    // ------------------------------------------------------------------
    // BEGIN / START（游戏入口选择）
    // ------------------------------------------------------------------

    /** 原版 `Process.systemResult`（系统输入结果；`Process.cs:2052-2088`）。 */
    var systemResult: Long = 0L

    /**
     * 脚本 `QUIT` 家族（QUIT / QUIT_AND_… 等）在语句层留下的退出请求。
     * 原版脚本 QUIT 是 `ConsoleState.Quit`（`EmueraConsole.cs:731-734`），下一次
     * `IsRunning` 读数即 false（`EmueraConsole.cs:270-284`），DoScript 的内层泵
     * （`Process.cs:445-460`）随之停转 —— 转态由宿主判断，状态机不区分。
     * 本移植 QUIT 在 VM 内同步收栈、对状态机不可见，宿主泵读不到「退出」，
     * 故在语句执行处记一个粘滞位，供宿主 `GameHost.drive` 的泵停转。
     * **不含** LOADDATA 成功：那只是恰好以 [ExecResult.Quit] 表达的读档交接
     * （`StatementExecutor.kt:995`），原版语义是清函数栈继续跑，不是退出
     * （交接在 [executeStatement] 上方的 Unwind 分支截走，正常到不了 Quit 分支）。
     */
    var quitRequested: Boolean = false
        private set

    /**
     * 脚本 `BEGIN <keyword>` 写下的挂起入口（原版 `ProcessState.begintype`，
     * `ProcessState.cs:26/38/169-188`）。下一次 [begin]/[resumeSystem] 开头消费。
     */
    private var pendingBeginType: BeginType? = null

    /** 只读视图：脚本是否请求了尚未执行的入口切换（`ProcessState.isBegun`）。 */
    val pendingBegin: BeginType? get() = pendingBeginType

    /**
     * `CALLTRAIN` 指令队列（原版 `Process.isCTrain` + `coms` + `count`，`Process.cs:116-120`）：
     * `callTrainCommands` = `coms`，`callTrainCount` = 已执行的指令数（`Process.count`）。
     */
    private var callTrainActive = false
    private val callTrainCommands = ArrayList<Long>()
    private var callTrainCount = 0

    /**
     * `STOPCALLTRAIN` 在脚本执行中清队列后要调 `CALLTRAINEND`（原版 `ClearCommands` 内
     * `callFunction` 只推帧，等当前语句返回后才真正跑 CALLTRAINEND 函数体）；VM 运行中不可
     * 重入 `runEntry`，故先记位、下一次系统步边界由 [flushPendingCallTrainEnd] 补调。
     */
    private var pendingCallTrainEnd = false

    /**
     * 宿主/CALLTRAIN 接线：进入批量训练（指令数组版，保持旧宿主 API）。
     */
    fun startCallTrain(commands: LongArray) {
        callTrainActive = true
        callTrainCommands.clear()
        callTrainCommands.addAll(commands.toList())
        callTrainCount = 0
    }

    /** 宿主/CALLTRAIN 接线：退出批量训练。 */
    fun stopCallTrain() {
        callTrainActive = false
        callTrainCommands.clear()
        callTrainCount = 0
    }

    /** 单测探针：`isCTrain` 与 `coms` 快照（只读拷贝，生产代码不用）。 */
    internal fun callTrainQueueForTest(): Pair<Boolean, List<Long>> =
        callTrainActive to callTrainCommands.toList()

    /**
     * 桌面批量探针（vmdbg probe）隔离复位：还原进程内瞬态状态，使每个函数调用都从
     * 同一基线起步（变量池与存档由调用方按快照另行还原）。
     *
     * 复位项：`CALLTRAIN` 队列/游标/待补 `CALLTRAINEND`、`quitRequested`、`pendingBeginType`、
     * `ExecContext.skipPrint/mesSkip/saveSkip`，以及 [BeginFlow.resetTransientForProbe] 的
     * 状态机锚点与瞬态字段。[anchor] = null 保留当前系统状态。
     */
    fun resetTransientForProbe(anchor: SystemStateCode? = null) {
        callTrainActive = false
        callTrainCommands.clear()
        callTrainCount = 0
        pendingCallTrainEnd = false
        quitRequested = false
        pendingBeginType = null
        execContext.skipPrint = false
        execContext.mesSkip = false
        execContext.saveSkip = false
        beginFlow.resetTransientForProbe(anchor ?: beginFlow.state)
    }

    /**
     * `Process.SetCommnds(count)`（`Process.cs:369-382`）：校验 `count < SELECTCOM.Length`
     * （zhs 文案「CALLTRAIN命令的参数值超过SELECTCOM的元素数」），把 `SELECTCOM[1..count]`
     * 拷进 `coms` 并置 `isCTrain`。
     */
    private fun setCallTrainFromSelectCom(count: Long) {
        val length = store.registry.def("SELECTCOM")?.dims?.firstOrNull() ?: 0
        if (count < 0L || count >= length.toLong()) {
            throw CodeEE("CALLTRAIN命令的参数值超过SELECTCOM的元素数")
        }
        callTrainActive = true
        callTrainCommands.clear()
        callTrainCount = 0
        for (i in 0 until count.toInt()) {
            callTrainCommands.add(store.readInt("SELECTCOM", longArrayOf((i + 1).toLong())))
        }
    }

    /**
     * `STOPCALLTRAIN`（`Process.cs:1924-1930` + `ClearCommands` `:384-390`）：仅 `isCTrain`
     * 时清队列（isCTrain=false, count=0）并清 skipPrint，随后补调 `CALLTRAINEND`（force=false）。
     */
    private fun onStopCallTrainCommand() {
        if (!callTrainActive) return
        callTrainActive = false
        callTrainCommands.clear()
        callTrainCount = 0
        execContext.skipPrint = false
        pendingCallTrainEnd = true
    }

    /** 在两次 VM run 边界补调 [onStopCallTrainCommand] 挂起的 `CALLTRAINEND`（force=false）。 */
    private fun flushPendingCallTrainEnd() {
        if (!pendingCallTrainEnd) return
        pendingCallTrainEnd = false
        callScriptFunction("CALLTRAINEND", false, false)
    }

    /**
     * BEGIN 状态机（BOOT-2）。`select` = `ProcessState.Begin(BeginType)`，
     * `step` = `runSystemProc()` 的单次调用（`Process.cs:2042-2045`）。
     */
    private val beginFlow: BeginFlow = BeginFlow(
        object : BeginCallPort {
            override fun callFunction(name: String, force: Boolean, isEvent: Boolean): Boolean =
                callScriptFunction(name, force, isEvent)

            override fun result(): Long = store.readInt("RESULT", longArrayOf(0L))
            // Process.cs:2372 / :2506 —— `vEvaluator.RESULT = systemResult`：写脚本变量
            // RESULT:0（VariableEvaluator.cs:46-48 的 setter）。与下面 systemResult 的
            // 宿主字段是**两个槽**，原版同样分开（`Process.systemResult` vs RESULT_ARRAY[0]）。
            override fun setResult(value: Long) {
                store.writeInt("RESULT", longArrayOf(0L), value)
            }
            override fun systemResult(): Long = this@ProcessRuntime.systemResult
            override fun setSystemResult(value: Long) {
                this@ProcessRuntime.systemResult = value
            }

            override fun nextCom(): Long = store.readInt("NEXTCOM", longArrayOf(0L))
            override fun setNextCom(value: Long) {
                store.writeInt("NEXTCOM", longArrayOf(0L), value)
            }

            override fun selectCom(): Long = store.readInt("SELECTCOM", longArrayOf(0L))
            override fun setSelectCom(value: Long) {
                store.writeInt("SELECTCOM", longArrayOf(0L), value)
            }

            override fun isCTrain(): Boolean = callTrainActive

            override fun clearCommands(): Boolean {
                val was = callTrainActive
                callTrainActive = false
                callTrainCommands.clear()
                callTrainCount = 0
                return was
            }

            override fun callTrainTotal(): Int = callTrainCommands.size
            override fun callTrainCount(): Int = this@ProcessRuntime.callTrainCount
            override fun callTrainCommandAt(index: Int): Long =
                callTrainCommands.getOrNull(index) ?: 0L
            override fun advanceCallTrainCount() {
                if (callTrainCount < callTrainCommands.size) callTrainCount++
            }
            override fun skipPrint(): Boolean = execContext.skipPrint
            override fun setSkipPrint(value: Boolean) {
                execContext.skipPrint = value
            }

            /** `VariableEvaluator.UpdateInBeginTrain`（`VariableEvaluator.cs:1668-1718`）。 */
            override fun beginTrainReset() {
                store.writeInt("ASSIPLAY", longArrayOf(0L), 0L)
                store.writeInt("PREVCOM", longArrayOf(0L), -1L)
                store.writeInt("NEXTCOM", longArrayOf(0L), -1L)
                // eraTW 面板折叠开关（TFLAG:170 `PALAM非表示` / :171 `Status非表示` /
                // :173 `USERCOM非表示` / :174 `LOOK非表示`，`AutoConst_TFLAG.ERH:147-150`）
                // —— 移植侧**有意偏差**，登记于 `specs/verify-notes.md` §28：
                // 原版底下 TFLAG 整表清 0（:1673-1676），于是每次 BEGIN TRAIN（每日起床
                // `SHOP.ERB:304-308` RESULT==100）后 `SHOW_INFO_PALAM` 读到
                // `TFLAG:PALAM非表示 = 0` 就重新展开（`INFO.ERB:695`）；玩家 2026-11-03
                // 反馈「每次开始新的一天都会自动把palam打开」。仅这四个开关跨复位保留，
                // 其余 TFLAG 元素照 C# 清 0。
                val panelToggles = PANEL_TOGGLE_TFLAG_INDEXES.map {
                    it to store.readInt("TFLAG", longArrayOf(it))
                }
                // 全局 TFLAG（`DataIntegerArray[4]`）整表清 0（:1673-1676）。
                clearGlobalInt("TFLAG")
                // 回写面板折叠开关（见上）。
                for ((index, value) in panelToggles) store.writeInt("TFLAG", longArrayOf(index), value)
                // 全局 TSTR（`DataStringArray[6]`）整表清空串（:1677-1680）。
                clearGlobalStr("TSTR")
                // 逐角色整数段（C# 每角色 foreach 内，列下标见 SystemLayout.charaInt1D）：
                // GOTJUEL[15]/TEQUIP[13]/EX[8]/PALAM[6]/SOURCE[7]/TCVAR[20] 清零
                // （:1681-1699、:1704-1717）。
                clearCharacterInt("GOTJUEL")
                clearCharacterInt("TEQUIP")
                clearCharacterInt("EX")
                clearCharacterInt("PALAM")
                clearCharacterInt("SOURCE")
                clearCharacterInt("TCVAR")
                // STAIN[14] ← Config.StainDefault（:1700 → setDefaultStain :1903-1918 / :1921）。
                resetCharacterStainToDefault("STAIN", configLongList(ConfigKey.StainDefault))
            }

            /**
             * `VariableEvaluator.UpdateAfterShowUsercom`（`VariableEvaluator.cs:1719-1754`）：
             * 全局 `UP`/`DOWN`/`LOSEBASE` + 每角色 `DOWNBASE`/`CUP`/`CDOWN` 清零。
             * 时机：`endCallShowUserCom`（`Process.cs:2327`）与 `doTrain`（`:2379`）。
             */
            override fun afterShowUserComReset() {
                clearGlobalInt("UP")
                clearGlobalInt("DOWN")
                clearGlobalInt("LOSEBASE")
                clearCharacterInt("DOWNBASE")
                clearCharacterInt("CUP")
                clearCharacterInt("CDOWN")
            }

            /** `VariableEvaluator.UpdateAfterInputCom`（`:1756-1766`）：每角色 `NOWEX` 清零。 */
            override fun afterInputComReset() {
                clearCharacterInt("NOWEX")
            }

            /** `VariableEvaluator.UpdateAfterSourceCheck`（`:1768-1778`）：每角色 `SOURCE` 清零。 */
            override fun afterSourceCheckReset() {
                clearCharacterInt("SOURCE")
            }

            override fun trainName(code: Int): String? {
                val len = trainNameCount()
                if (code < 0 || code >= len) return null
                // 不兜 runCatching：CSV 名字表按 maxDataList 满容建（空槽读回空串，
                // CsvNameTable.get），界内取不到值本身就是缺陷，兜成 null 会让那一格
                // 在指令菜单里静默消失（真机 0.2.35 那条「宿主未提供 TrainName 表」的
                // 误报就是这么来的 —— 见 trainNameCount 的 KDoc）。
                val s = store.readStr("TRAINNAME", longArrayOf(code.toLong()))
                return s.ifEmpty { null }
            }

            /**
             * `TrainName.Length` —— 原版是数组字段直读，永不失败，所以这里读注册表的
             * 声明尺寸而不是走 [VariableStore.getLength]：后者按名查表，查不到要抛 CodeEE，
             * 而上一版把整段 `runCatching` 兜住 ⇒ 任何一次抛错（真机 512 MiB 挡位下的
             * `OutOfMemoryError` 也算）都被折成「宿主未提供 TrainName 表」的 BLOCKED，
             * 一局好档当场判死、报告里连异常都留不下。
             *
             * 表真没装载时 dims[0] = 0（`ConstantData.cs` 的 `MaxDataList` 槽位），
             * 与原版 0 长度数组同形：枚举整趟跳过，直接 SHOW_USERCOM（Process.cs:2263-2318）。
             */
            override fun trainNameCount(): Int =
                store.registry.def("TRAINNAME")?.dims?.firstOrNull() ?: 0

            /**
             * 系统字符串变量 `SAVEDATA_TEXT`（`VariableEvaluator.cs:119-129`：属性即
             * `varData.DataString[0]`）。与语句层 `PUTFORM`/`CALLSAVEINFO` 的追加路
             * （`StatementExecutor` 的 `Process.cs:1295-1306` 分支）**同一格变量**：
             * 自动存档链写入（`Process.cs:2573`）→ `SAVEINFO` 脚本可改写 → `SaveTo`
             * 读当前值（`:2583`），旁路另存就会把这条链断在中间。
             */
            override fun savedataText(): String =
                runCatching { store.readStr("SAVEDATA_TEXT", longArrayOf()) }.getOrDefault("")

            override fun setSavedataText(value: String) {
                store.writeStr("SAVEDATA_TEXT", longArrayOf(), value)
            }

            /** 原版 `count == coms.Count`（`Process.cs:2437`）：CALLTRAIN 队列已全部执行完。 */
            override fun commandsConsumed(): Boolean =
                this@ProcessRuntime.callTrainCount >= callTrainCommands.size

            override fun pendingBegin(): BeginType? = pendingBeginType
            override fun takePendingBegin(): BeginType? =
                pendingBeginType.also { pendingBeginType = null }
            override fun clearPendingBegin() {
                pendingBeginType = null
            }
        },
        beginHost,
    )

    init {
        // 《DOTRAIN 是进程内语句，不是宿主能力》：状态门、doTrainSelectCom 与
        // Train_DoTrain 都在 [BeginFlow] 里（spec: Process.cs:1931-1954）。
        // 见 [ExecContext.doTrainHook] 的 KDoc（语料 USERCOM → DOTRAIN 999 主链）。
        execContext.doTrainHook = { no -> beginFlow.doTrain(no) }
        // CALLTRAIN / STOPCALLTRAIN 同属进程内语句（Process.SetCommnds / ClearCommands）：
        // 语料 COMSEQ_TRAIN:232 的 `CALLTRAIN FLAG:1550` 自动调教链走这里，不能落到宿主 SystemOps。
        execContext.callTrainHook = { no -> setCallTrainFromSelectCom(no) }
        execContext.stopCallTrainHook = { onStopCallTrainCommand() }
        // AE 车：把「引擎事件派发」作为 mod 面 `events.trigger` 的派发目标挂进 store.aux。
        // 装配点在 core-vm 内自接线（生产 app 装配不允许本车改动）；ModEventWiring.install 在
        // 装配期把它桥进 EventDispatchRegistry.trigger。无 mod 会话只多一次 aux 槽登记，
        // 不参与任何热路径。
        ModEventTriggerWiring.install(
            store,
            object : ModEventTriggerTarget {
                override fun isOnVmThread(): Boolean = vmThread === Thread.currentThread()

                override fun isInEventDispatch(): Boolean = eventActive

                override fun isInVmRun(): Boolean = inRun

                override fun triggerEvent(eventKey: String): Boolean = executeEvent(eventKey)
            },
        )
    }

    /**
     * eraTW 四个面板折叠开关的 TFLAG 下标（`AutoConst_TFLAG.ERH:147-150`）：
     * 170 `PALAM非表示` / 171 `Status非表示` / 173 `USERCOM非表示` / 174 `LOOK非表示`。
     * 这四个开关跨 BEGIN TRAIN 保留（移植侧有意偏差），落点见 [beginTrainReset] 的说明。
     */
    private val PANEL_TOGGLE_TFLAG_INDEXES = longArrayOf(170L, 171L, 173L, 174L)

    /**
     * 系统 1 维整数数组整体清零（C# `VariableEvaluator.UpdateAfterShowUsercom` 对
     * `varData.DataIntegerArray[5]/[9]/[16]` 的 `for` 循环，`VariableEvaluator.cs:1721-1735`）。
     *
     * 长度取注册表的声明尺寸 `dims[0]`（禁用数组为 0 ⇒ 循环自然 no-op，与 C# 长度 0 的
     * 数组同形）；不复用 [VariableStore.getLength]，后者对 IsForbid 变量会抛 CodeEE。
     */
    private fun clearGlobalInt(name: String) {
        val n = store.registry.def(name)?.dims?.firstOrNull() ?: return
        val idx = longArrayOf(0)
        for (i in 0 until n) {
            idx[0] = i.toLong()
            store.writeInt(name, idx, 0L)
        }
    }

    /**
     * 角色 1 维整数**整列**清零（C# 逐角色逐元素写 0，`VariableEvaluator.cs:1736-1753`；
     * 移植侧角色表是列存，ADR-004 —— 直接按列 `fill`，语义等价且不做 N×M 次下标校验）。
     */
    private fun clearCharacterInt(name: String) {
        val def = store.registry.def(name) ?: return
        val col = store.characters.int1.getOrNull(def.index) ?: return
        for (i in 0 until store.characters.count) col.fill(i, 0L)
    }

    /**
     * 全局 1 维字符串数组整体清空串（C# `VariableEvaluator.UpdateInBeginTrain` 对
     * `varData.DataStringArray[6]` 的 `for` 循环，`VariableEvaluator.cs:1677-1680`）。
     * 长度同 [clearGlobalInt] 取注册表声明尺寸 `dims[0]`（禁用数组为 0 ⇒ 自然 no-op）。
     */
    private fun clearGlobalStr(name: String) {
        val n = store.registry.def(name)?.dims?.firstOrNull() ?: return
        val idx = longArrayOf(0)
        for (i in 0 until n) {
            idx[0] = i.toLong()
            store.writeStr(name, idx, "")
        }
    }

    /**
     * 角色 `STAIN` 整列复位为 Configuration `StainDefault`（C# `setDefaultStain`，
     * `VariableEvaluator.cs:1903-1918`；BEGIN 调用点 `:1700`）。
     *
     * C# 两条分支（`array.Length >= StainDefault.Count` 的 `CopyTo` + 补 0 / else 逐项取）
     * 语义等价于：`array[i] = i < StainDefault.Count ? StainDefault[i] : 0`——超出列表
     * 长度的高位一律 0。初始 _Replace.csv 无该行时列表为空 ⇒ 整列清 0。
     */
    private fun resetCharacterStainToDefault(name: String, defaults: List<Long>) {
        val def = store.registry.def(name) ?: return
        val col = store.characters.int1.getOrNull(def.index) ?: return
        val len = col.blockSize
        for (p in 0 until store.characters.count) {
            for (e in 0 until len) {
                col.set(p, e, defaults.getOrElse(e) { 0L })
            }
        }
    }

    /** 条目表 `List<long>` 项的现读（与 [configBool] 同一条 `store.aux` 链，不建第二份配置真相）。 */
    private fun configLongList(key: ConfigKey): List<Long> =
        ConfigMethods.store(store.aux, effectiveBuiltinHost).itemOf(key).longList()

    /** 当前系统状态（原版 `ProcessState.SystemState`）。 */
    val systemState: SystemStateCode get() = beginFlow.state

    /**
     * BEGIN 入口：按 [BeginType] 选择系统状态并执行**一步** handler
     * （等价 `Process.Begin(type)` + 一次 `runSystemProc()`，见 `Process.cs:444-470`）。
     *
     * 与原 M2 API 的语义保持一致：
     * - `true` = 入口目标函数已执行（[StepOutcome.CALLED]），**或**目标函数执行完被脚本
     *   `BEGIN` 当即带到新入口（[StepOutcome.REENTERED]，见下条）；
     * - `false` = 目标不存在且 `force=false`（宿主走默认流程，如 TITLE 缺失时画默认标题，
     *   `Process.cs:2136-2158`）；**也**包括 BOOT-2 新增的非调用结果：
     *   `BLOCKED`（宿主能力缺失）/ `CONTINUE` / `AWAIT_INPUT`——需要区分时改用 [beginStep]；
     * - `force=true` 且目标缺失 → 抛 `CodeEE`（`Process.cs:2093-2100`）。
     *
     * 后续状态（例如 SYSTEM_TITLE 里执行 `BEGIN FIRST`，TITLE.ERB:117）**不会在这里执行
     * handler**，但入口切换本身在脚本返回、函数栈空当刻就已完成（`ProcessState.cs:352-362`）：
     * 本方法返回时 [systemState] 已指向新入口（如 `First_Begin`），新状态的第一步由宿主调
     * [resumeSystem]（或再调 [begin]）。REENTERED 只可能来自本次调用内的脚本返回
     * （[beginStep] 的 `select` 先清掉了旧 pending），故也算「目标已执行」。
     */
    fun begin(type: BeginType): Boolean {
        val outcome = beginStep(type).outcome
        return outcome == StepOutcome.CALLED || outcome == StepOutcome.REENTERED
    }

    /** [begin] 的诊断版本：返回完整 [StateStep]（含阻塞点五元组）。 */
    fun beginStep(type: BeginType): StateStep {
        // 读档待办优先于宿主给的入口选择：原版 `LOADDATA` 之后不会走 `Begin(type)`
        // —— 函数栈已空（Process.cs:1860），DoScript 的外层循环直接 `runSystemProc()`
        // （Process.cs:445-452），而 `state.SystemState` 已是 LoadData_DataLoaded（`:1861`）。
        adoptHandoffState()?.let { return it }
        beginFlow.select(type)
        return scriptCatchGuarded {
            flushPendingCallTrainEnd()
            beginFlow.step()
        }
    }

    /**
     * 继续执行当前系统状态的下一 handler（`runSystemProc()`）。
     *
     * 宿主驱动约定：脚本函数返回后调用一次；本方法**一步一停**，不会循环。
     */
    fun resumeSystem(): StateStep {
        adoptHandoffState()?.let { return it }
        return scriptCatchGuarded {
            flushPendingCallTrainEnd()
            beginFlow.step()
        }
    }

    /**
     * 消费 [SaveLoadHandoff] 的系统状态位（`Process.cs:1861` / `FunctionIdentifier.cs:2979`）
     * 并**跳过本步 handler**。
     *
     * 原版把「置状态」写在语句里、把「跑 handler」留给下一次 `runSystemProc()`
     * （`Process.cs:445-452` + `:2042-2045`）；移植侧语句层够不到 `BeginFlow.state`，
     * 两半分别在 [executeStatement]（整栈丢弃）与这里（置状态）落。本步不调任何脚本，
     * 只在下一步由 `BeginFlow.step()` 进对应 handler（`beginDataLoaded` `:2660-2667`；
     * `beginSaveGame` / `beginLoadGame` `:2685-2697` —— M11-E saveflow 已接管，
     * 见 `BeginFlow.stepSaveOrLoadGameBegin`；其后的 `SaveGame_WaitInput` /
     * `LoadGame_WaitInput` 存档 UI handler 未接管 ⇒「未接管」阻塞步，交组长接线）。
     *
     * @return null = 没有待办（读档没发生过，或状态位已被消费）
     */
    private fun adoptHandoffState(): StateStep? {
        val code = SaveLoadHandoff.of(store)?.takeSystemState() ?: return null
        val from = beginFlow.enterState(code)
        return StateStep(
            from = from,
            handler = HANDOFF_HANDLER_NAMES[code] ?: LOAD_DATA_HANDOFF_HANDLER,
            to = code,
            outcome = StepOutcome.CONTINUE,
            calledFunction = null,
            blocker = null,
            evidence = HANDOFF_EVIDENCE[code] ?: "Process.cs:445-452 / Process.cs:1860-1861",
        )
    }

    // ------------------------------------------------------------------
    // 回标题（GOTOTITLE-CHANNEL：原版错误屏后的进程内恢复通道）
    // ------------------------------------------------------------------

    /**
     * 回到标题（进程内恢复通道，非重启进程）—— 逐句复刻原版
     * `EmueraConsole.GotoTitle()`（`MinorShift.Emuera.GameView/EmueraConsole.cs:2569-2581`），
     * 语句顺序与该方法的九条一一对应：
     *
     * | 原版（`EmueraConsole.cs`） | 本方法 |
     * |---|---|
     * | `:2572 ClearDisplay()` | [clearDisplayForGotoTitle]（显示行 + 逻辑行计数 + HTML 浮岛） |
     * | `:2573 AppContents.UnloadGraphicList()` | [unloadGraphicListForGotoTitle]（`AppContents.cs:196-203`） |
     * | `:2574 redraw = ConsoleRedraw.Normal` | `setRedraw(1)`（`ConsoleRedraw.cs:6-10` 的枚举序 None=0/Normal=1；`EmueraConsole.cs:1693-1707` 的折减只由 bit0 决定，bit1 的「立即重绘」是副作用，原版这里直接赋状态 ⇒ 传 1） |
     * | `:2575-2576 UseUserStyle = false` + `userStyle = new StringStyle(Config.ForeColor, FontStyle.Regular, null)` | `setUseUserStyle(false)` + `resetStyle()`（逐句对应：前者是「此后打印一律走 `defaultStyle`」的粘滞开关，见 `ConsoleSink.setUseUserStyle` 的 KDoc；后者是 `EmueraConsole.cs:2838-2842` 的四件样式复位，见 `ConsoleSink.resetStyle` 的 KDoc） |
     * | `:2577 process.BeginTitle()` | `store.resetData()` + [BeginFlow.resetToBootState] + `beginFlow.select(BeginType.TITLE)`（`Process.cs:480-485` = `vEvaluator.ResetData()` + `state = originalState` + `state.Begin(TITLE)`；`VariableStore.resetData` 对应 `VariableEvaluator.cs:1336-1346`） |
     * | `:2578 ReadAnyKey()` | 无对应动作：它只是把控制台置 `ConsoleState.WaitInput`（`EmueraConsole.cs:876-895`，写点 `:893`）——移植侧的「等输入」是宿主阻塞式的，这条门控解除落在 [BeginFlow.resetToBootState] 清掉的终局粘滞位上（证据链见 `BeginFlow.terminalEndNormalStep` 的 KDoc） |
     * | `:2579 RunEmueraProgram("")` | 本方法末尾的一次 `beginFlow.step()`（`RunEmueraProgram` → `process.DoScript()`（`EmueraConsole.cs:1092-1110`）→ 外层 `while (ScriptEnd) runSystemProc()`（`Process.cs:445-452` + `:2042-2045`）⇒ 恰好等价于**一步**系统 handler，返回那一步的 [StateStep]） |
     * | `:2580 RefreshStrings(force_Paint: true)` | `publishFrame()`（`ConsoleSink.publishFrame` 的 KDoc：原版 `force_Paint` 的强制上屏就是这条帧闸语义） |
     *
     * 返回的一步就是重跑的**第一个**标题 handler（正常语料下 `handler = beginTitle` +
     * `calledFunction = SYSTEM_TITLE`，[StepOutcome.CALLED]），宿主照常继续泵 [resumeSystem]
     * （原版 `DoScript` 之后每次回车都只泵一步，`Process.cs:445-452`）。
     *
     * ## 入口闸（原版「タイトルへ戻る」的两道拒绝）
     *
     * `MainWindow.cs:1079-1104` 的菜单分支在 `console.IsInProcess`（脚本正在跑）与
     * `console.notToTitle` 时拒绝，后者还按 `byError` 分两种文案；`byError` 只由
     * `ThrowTitleError` 置位（`EmueraConsole.cs:750-755`）= **装载/标题级**硬失败，
     * 普通游戏中错误（`ThrowError`，`:757-768`）**不**置它，因而照常允许回标题
     * （`MainWindow.cs:1028-1034` 的 `GotoTitle()` → `console.GotoTitle()` 这一跳没有任何判定）。
     * 「脚本正在跑」与「notToTitle」在移植侧各对应 [inRun] 与「装载期硬失败」两个宿主事实，
     * 都不属于 core-vm 自己判得出的量 ⇒ **本方法不做拒绝判定**，由宿主（应用层按钮 / Ctrl+Z
     * 入口）照 `MainWindow.cs:1079-1104` 的口径把关；这里只保证「被调用即按原版顺序复位」。
     *
     * ## 移植侧的两条额外动作（都有出处，非顺手扩面）
     *
     * 1. [quitRequested] 归 false：该位是移植侧对「脚本 `QUIT` → `ConsoleState.Quit`
     *    （`EmueraConsole.cs:731-734`）⇒ `IsRunning` 转假（`:270-284`）⇒ DoScript 外层泵停转
     *    （`Process.cs:445-460`）」的建模（本字段 KDoc `:1367-1379`）。原版 `ReadAnyKey()`
     *    把 `state` **无条件**写成 `ConsoleState.WaitInput`（`:893`），Quit 态随之被覆盖 ⇒
     *    泵停条件消失。不清它，宿主泵（`app/.../GameHost.kt:784` 的
     *    `while (!closed && !runtime.quitRequested)`）会在回标题后立刻停转，通道失效。
     * 2. `SaveLoadHandoff.reset()`：原版 `LOADDATA` 把待进入状态写在 `ProcessState.sysStateCode`
     *    上（`Process.cs:1861`），`Begin(TITLE)` 的 `sysStateCode = Title_Begin`
     *    （`ProcessState.cs:276`）当场把它**覆盖掉**；移植侧那份挂在 aux 槽上，不在
     *    [BeginFlow] 里（见 `host/SaveLoadHandoff.kt` 的「存什么、谁消费」），不显式清就会
     *    被宿主下一次 [resumeSystem] 的 [adoptHandoffState] 截走、把标题流程拐进读档链。
     *
     * ## Ctrl+Z **不是**本方法
     *
     * 菜单「タイトルへ戻る」走 `GotoTitle()` = 本方法；Ctrl+Z 走
     * `GotoTitleAndLoadAndRepeatInput()`（`MainWindow.cs:532-536` →
     * `EmueraConsole.cs:2583-...`），它的 `:2603-2612` 十条与本方法逐字同形，但之后还要
     * `ctrlZ.mRewindInProgress = true`（`:2613`）+ `Rand.SetRand(mRandomSeed)`（`:2614`）+
     * `Process.LoadSilent()`（`:2615`）+ 逐条重放 `mInputs`（`:2616` 起）—— 那是「回滚到最近
     * 一次自动存档再重放输入」的 rewinder 簇，不在恢复通道契约内。宿主若要给 Ctrl+Z 复用
     * 本方法，得另建 rewinder API（`TODO(verify)`：rewinder 需要 RNG 种子快照与静默读档，
     * 卡点是 `core/rng` 的 SetRand 面与 `LoadSilent` 都还没接）。
     *
     * ## 刻意**不做**的（逐条有出处，铁律「不顺手修好」）
     *
     * - **不停音频**：`GotoTitle` 的第一句 `forceStopTimer()`（`EmueraConsole.cs:2571` →
     *   方法体 `:1084-1091`）只把 `genericTimer.Enabled` 置 false —— 那是**定时输入**的倒计时
     *   定时器（`System.Timers.Timer`，声明 `:130`、构造 `:550-553`、`presetTimer` 里 `:998`
     *   开启），与音频无关（音频只在错误提示里被**播**一次：`ThrowError(playSound)` 的
     *   `SystemSounds.Hand.Play()`，`:757-768`）。移植侧没有 `genericTimer`（输入等待是宿主
     *   阻塞式的，`InputSink` 无倒计时线程），这一步在 core-vm **没有落点**；
     *   所以 `audio.channels`（[SoundChannelTable]）的 `closeAll()` 不调。
     * - **不清 `keytoggle`**：原版它是进程级 `private static readonly short[]`
     *   （声明 `FunctionMethodCreator.cs:9035`、唯一分配点在静态构造 `:9039` 的 `new short[256]`；
     *   此后只有 GETKEY/GETKEYTRIGGERED 的取值处按项改写），`GotoTitle` 的九条语句没有任何一条
     *   碰它 ⇒ 陈旧按键沿与原版同形（官方行为，ADR-005 口径）。
     *   移植侧它挂在 aux 槽 `keytoggle`（`fn/InputMethods.kt:169`），**同 VM 实例**内跨本方法
     *   存活，正好等于原版的进程级存活；真要「新开局清空」得由换 VM 的通道做
     *   （`RuntimeAux.clear()` 会把 `imageDecoder` / `save.wiring` / `config.state` 一起抹掉，
     *   本方法绝不调它）。
     * - **不清 CbgPool**：`GotoTitle` 与它调的 `ClearDisplay` 都不碰 `cbgList` /
     *   `cbgButtonMap`（`EmueraConsole.cs:2569-2581` + `:2801-2813`），原版回到标题后背景层
     *   仍在表里，只是其引用的 `GraphicsImage` 已被 `UnloadGraphicList` 释放而画不出东西。
     * - **不整表卸 sprite**：`UnloadGraphicList` 只遍历 `gList`（`AppContents.cs:196-203`），
     *   `imageDictionary` 不动 ⇒ sprite **登记项保留**，只是 base 图变未创建
     *   （`SpriteG.IsCreated => BaseImage.IsCreated`，`ASpriteSingle.cs:24-34`）；
     *   动画 sprite 的 `IsCreated` 原版恒 true（`SpriteAnime.cs:54`），卸掉它会读成 0，属偏离。
     */
    fun gotoTitle(): StateStep {
        // EmueraConsole.cs:2572 ClearDisplay()
        clearDisplayForGotoTitle()
        // EmueraConsole.cs:2573 AppContents.UnloadGraphicList()
        unloadGraphicListForGotoTitle()
        // EmueraConsole.cs:2574 redraw = ConsoleRedraw.Normal
        consoleBridge.setRedraw(REDRAW_NORMAL)
        // EmueraConsole.cs:2575-2576 UseUserStyle = false + userStyle = 出厂 StringStyle
        // 两条语句分开写，与原文逐句对应：:2575 是「此后打印一律走 defaultStyle」的粘滞开关
        // （ConsoleSink.setUseUserStyle 的 KDoc），:2576 才是四件样式字段的复位。
        // 顺序不能反 —— 先复位 userStyle 再关开关在终态上同值，但关开关本身要独立成句，
        // 否则「GotoTitle 之后系统行不吃用户样式」这条语义会被当成 resetStyle 的副作用。
        consoleBridge.setUseUserStyle(false)
        consoleBridge.resetStyle()
        // Process.cs:480-485 BeginTitle() 的变量池半边（VariableEvaluator.cs:1336-1346）。
        // ResetData 第一步是 RemoveEMSaveData（:1338 → VariableData.cs:4006-4029）：回标题同样
        // 要清上一局 SAVE 命名 MAP/XML/DT，否则旧局扩展池残留（2026-10-26 fixcore 审查 B1，
        // 与 RESETDATA 同修；此前只有 LOADDATA 接了这一步）。
        SaveWiring.of(store)?.emSets?.let { em -> EmDataPools.clear(store, em.save) }
        store.resetData()
        // 移植侧闩锁，逐条理由见方法 KDoc 的「额外动作」
        quitRequested = false
        SaveLoadHandoff.of(store)?.reset()
        // EmueraConsole.cs:2577 process.BeginTitle() 的状态机半边：清终局粘滞位 + 输入闩锁，
        // 然后 Begin(TITLE)（BeginFlow.resetToBootState 的 KDoc 说明为何原版
        // `state = originalState` 那一句不必移植）
        beginFlow.resetToBootState()
        beginFlow.select(BeginType.TITLE)
        // EmueraConsole.cs:2578-2579 ReadAnyKey() + RunEmueraProgram("") —— 一步系统 handler
        val step = scriptCatchGuarded { beginFlow.step() }
        // EmueraConsole.cs:2580 RefreshStrings(force_Paint: true)
        consoleBridge.publishFrame()
        return step
    }

    /**
     * `ClearDisplay()`（`EmueraConsole.cs:2801-2813`）在移植侧的等价终态。
     *
     * 原版四件事：`CBProc.ClearScreen()`（`:2803`）、`displayLineList.Clear()`（`:2804`）、
     * `_htmlElementList.Clear()`（`:2805`）、`ConsoleEscapedParts.Clear()` + 三个计数器复位
     * （`:2806-2810`）+ `window.Refresh()`（`:2812`）。[ConsoleSink] 目前**没有** ClearDisplay
     * 这一面（`clearText()` 对应的是 `CLEARTEXTBOX` = `EmueraConsole.ClearText`，
     * `:3355-3358`，清输入框而不是显示区，且 `LineBufferConsoleSink` 是空实现），所以这里用
     * 既有语句面拼出**同一终态**而不是新造 API：
     * - 显示行 + 逻辑行计数：`deleteLine(lineCount)`。`LineBufferConsoleSink.deleteLine`
     *   从尾部按逻辑行摘除、摘不满时把差额直接扣在 `logicalLineCount` 上
     *   （`host/LineBufferConsoleSink.kt:688-711`，对应 `EmueraConsole.cs:2999-3051` 的
     *   `:3033-3037`），因此传「当前 LINECOUNT」必然把显示行清空并把计数打到 **0** ——
     *   正是 `displayLineList.Clear()`（`:2804`）+ `logicalLineCount = 0L`（`:2807`）两条不变量。
     *   计数不会小于现存逻辑行：超出 `maxLines` 的头部淘汰（`:1616-1617`）不回退计数
     *   （原版 `displayLineList` 淘汰同样走 `deletedLines`，`EmueraConsole.cs:2808`）。
     * - HTML 浮岛：`clearHtmlIslands()` ↔ `_htmlElementList.Clear()`（`:2805`）。
     * - `window.Refresh()`（`:2812`）：由 [gotoTitle] 末尾的 `publishFrame()` 承担
     *   （原版这条与 `RefreshStrings(force_Paint: true)`（`:2580`）是同一个动作的两次触发）。
     * - TODO(verify)：`CBProc.ClearScreen()`（剪贴板处理器）与 `ConsoleEscapedParts.Clear()`
     *   （转义片段表）在移植侧无对应面（两块能力都未落地）⇒ 卡点是这两张表本身还没有宿主，
     *   已作为「建议 ConsoleSink 新增 `clearDisplay()`」写进交付报告的组长接线项。
     */
    private fun clearDisplayForGotoTitle() {
        val logical = consoleBridge.lineCount
        if (logical > 0) consoleBridge.deleteLine(logical.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        consoleBridge.clearHtmlIslands()
    }

    /**
     * `AppContents.UnloadGraphicList()`（`AppContents.cs:196-203`：逐个 `GDispose` 再
     * `gList.Clear()`）在移植侧的等价实现。
     *
     * `GraphicsPool` 只开了 `get`/`peek`/`clear` 三个口（`host/GraphicsBuffer.kt:495-505`），
     * **没有**遍历面，所以「逐个 GDispose」这一半改从**可达引用**那侧做：原版里还握着
     * `GraphicsImage` 实例引用的运行时对象就是 sprite（`SpriteG` 的 `BaseImage`、
     * `SpriteAnime.AnimeFrame.BaseImage`，`SpriteG.cs:8-27` / `SpriteAnime.cs:65-77`），
     * 移植侧同构（`SpritePool.Sprite.buffer` 与 `SpritePool.Frame.buffer` 就是池里同一个
     * GraphicsBuffer 实例，见 `fn/GraphicsMethods.kt` 的 SPRITECREATE / SPRITEANIMEADDFRAME
     * 都取 `gfx().get(gid)`）。于是：
     * 1. 遍历 sprite 池，只把 **gList 段**的基图与动画帧基图就地调用
     *    `GraphicsBuffer.dispose()`。判据是 [GraphicsBuffer.id] >= 0：gList 装的是
     *    `GraphicsImage` = SpriteG 的基图，由 `GraphicsPool.get(gid)` 发号，而
     *    `GraphicsMethods.readGraphics` 逐字拒绝负编号 —— 正号段与 gList 一一对应。
     *    CSV 资源父图（`SpriteF`）是负号段（`ResourceContents.kt:255` 用
     *    `-(buffers.size + 1)` 发号），不在 gList 里，官方一个都不卸，这里同样跳过。
     *    —— 效果与原版一致：SpriteG 的 `isCreated` 转 false（`ASpriteSingle.cs:24-34`），
     *    动画 sprite 的 `isCreated` 保持 true（`SpriteAnime.cs:54`），SpriteF 的创建态是
     *    登记期事实（[SpritePool.Sprite.isCreated]），而**登记项不删**
     *    （原版不动 `imageDictionary`，`AppContents.cs:196-203`）。
     * 2. `GraphicsPool.clear()` ↔ `gList.Clear()`：此后按编号取到的都是未创建的空条目
     *    （`AppContents.GetGraphics` 的惰性建条目语义，`AppContents.cs:28-37` ↔
     *    `GraphicsPool.get`，`GraphicsBuffer.kt:499`）。
     *
     * 与原版的一处**已知残差**：只被 gList 持有、不被任何 sprite 引用的缓冲，移植侧只丢引用
     * 不显式 dispose。纯 JVM 像素数组无 GDI+ 位图句柄要释放，GC 回收即等价；若将来渲染层
     * 另立了缓冲引用表，这条要改成在 `GraphicsPool` 上加遍历/disposeAll 的口子
     * （他人文件，已写进交付报告「需组长接线」）。
     */
    private fun unloadGraphicListForGotoTitle() {
        val aux = store.aux
        aux.peek<SpritePool>("sprite")?.let { pool ->
            // 流式口（census3 波）：旧形状 `for (name in pool.names()) { pool.find(name) ?: continue }`
            // 每一发都在回标题相位现搭一份按登记数长的名字集合、再逐名 uppercase + 二次查表，
            // 而循环体只要 sprite 本身。直遍历在同一把池锁内走登记序（与旧 `keys.toSet()` 同序），
            // 每条恰好一次、不存在「找不到」分支；登记项一律保留（见上方 KDoc），
            // dispose 的作用域按下方的「正号段 = gList」判据收窄。
            pool.forEachSprite { sprite ->
                // 官方 `AppContents.UnloadGraphicList()` 只遍历 `gList.Values` 逐条 GDispose
                // （AppContents.cs:196-203）：gList 装的是 GraphicsImage = `SpriteG` 的基图，
                // 本移植里就是**正号段 gid** 的缓冲。CSV 资源表（`SpriteF`，负号段父图，
                // `ResourceContents.kt:252-255` 发号）根本不在 gList 里，官方一个都不卸。
                //
                // 旧实现逐 sprite 无差别 `dispose()`，把整张 CSV 资源表也打成「未创建」，而且
                // 回标题后 `installGraphics` 不会重装资源表 ⇒ 从此这一会话里所有
                // `SPRITECREATED(资源名)` 恒假、`SPRITEHEIGHT` 恒 0。语料
                // `Toolkits.ERB:135` 的 MOB 分支正是拿它当除数（玩家报「除数为0的除法运算」）。
                // 负号段父图的像素回收归 `evictDeferredPixels` 那一档（只退像素、保尺寸/重解源），
                // 不该由回标题这一刀 dispose 掉。
                sprite.buffer?.takeIf { it.id >= 0 }?.dispose()
                sprite.frames?.forEach { frame -> frame.buffer.takeIf { it.id >= 0 }?.dispose() }
            }
        }
        aux.peek<GraphicsPool>(GRAPHICS_SLOT)?.clear()
    }

    /**
     * BEGIN 的目标函数调用（原 `begin` 的调用体，逐字保留）：
     * 事件派发 / 非事件 `doCall` / 事件名与方法名的拒绝语义。
     *
     * 非事件分支与原版 `Process.callFunction(name, force, isEvent=false)`
     * （Process.cs:2090-2099 → CalledFunction.cs:87-115）同路：`CompatiCallEvent` 为真时
     * 事件名在非事件表里（LabelDictionary.cs:181-184）⇒ 直接当普通函数调用，
     * 与 `force` 无关（目标确实存在）；为假时抛 CallToEventFunc。
     */
    private fun callScriptFunction(name: String, force: Boolean, isEvent: Boolean): Boolean {
        if (isEvent) {
            if (!isEventName(name)) {
                // CalleventToNonEventFunc（spec: CalledFunction.cs:69-77）：事件派发路命中
                // **非事件同名函数**时无条件当场抛（官方在 `return null` 之前就 throw）——
                // `force`（Process.cs:2090-2099）只在 calledFunction==null（两表皆无）后才生效。
                // 旧次序把 nonEvent 查找整个漏掉：静默 false 等于把「错标 @EVENT 调用普通函数」
                // 伪装成「没有这个事件」。文案走 executeEvent 同一条 zhs key（:2906- 深审波已接）。
                nonEventMeta(name)?.let { throw nonEventAsEventError(name, it) }
                if (force) throw CodeEE(funcIsNotFoundMes(name))
                return false
            }
            return executeEvent(name)
        }
        firstEventMember(name)?.let { member ->
            if (!compatiCallEvent()) throw eventCallError(name)
            if (member.isMethod) throw methodCallError(member)
            doCall(member, LongArray(0), emptyArray())
            return true
        }
        if (isEventName(name)) throw eventCallError(name)
        val meta = nonEventMeta(name)
        if (meta == null) {
            if (force) throw CodeEE(funcIsNotFoundMes(name))
            return false
        }
        if (meta.isMethod) throw methodCallError(meta)
        doCall(meta, LongArray(0), emptyArray())
        return true
    }

    // ------------------------------------------------------------------
    // 工具
    // ------------------------------------------------------------------

    private companion object {
        const val METHOD_STACK_LIMIT = 100

        /** 运行期 FORM / RETURNFORM 解析缓存的条目上限（LRU 淘汰，见 [runtimeFormCache]）。 */
        const val RUNTIME_PARSE_CACHE_LIMIT = 256

        /** 只缓存不超过该长度的输入（长文本命中率低、常驻内存不划算）。 */
        const val RUNTIME_PARSE_CACHE_MAX_TEXT = 512

        /**
         * [refCallScratchPool] 的容量上限（防御性，正常语料远达不到）。
         *
         * 取 64：一个格只占两张 `ArrayList`（空表 + 数组），64 格 ≈ 几十 KB 常驻；
         * 而表达式位方法调用的实际嵌套深度在语料里是个位数。
         */
        const val REF_CALL_SCRATCH_POOL_MAX = 64

        /** [RootBind] 惰性桶的空占位（共享实例，永不被写：只在 `build()` 之前读到）。 */
        val EMPTY_LONGS = LongArray(0)

        /** [RootBind] 惰性字符串桶的空占位。 */
        val EMPTY_STRS = arrayOfNulls<String>(0)

        /**
         * 用户方法调用栈溢出原文 —— `Lang.Error.OverflowFuncStack`
         * （spec: Process.cs:517-520；zhs 表 `lang.emuera-zhs.xml:689`）。
         * 原版**只有这一处**用它（`Process.GetValue(SuperUserDefinedMethodTerm)`），
         * 旧实现自造串「函数方法调用栈溢出(100)」缺了「是否发生了无限递归调用？」这段
         * 排障指引，2026-10-26 改钉。
         */
        const val OVERFLOW_FUNC_STACK_MES = "函数调用栈溢出(是否发生了无限递归调用？)"

        const val ARG_VAR = "ARG"
        const val ARGS_VAR = "ARGS"

        /** 4.981 fork 的浮点 ARG 面（形参声明长口径与 ARG/ARGS 相同，spec: fork-src ErbLoader.cs:709-710,787）。 */
        const val ARGF_VAR = "ARGF"

        /** 角色 0 维字符串列名（`SystemLayout.charaStr0D` 的 0/1 位，spec: CharacterData.cs:131-134）。 */
        const val NAME_VAR = "NAME"
        const val CALLNAME_VAR = "CALLNAME"

        /** [adoptHandoffState] 的 [StateStep.handler] 标记（不是 C# 方法名，是移植侧步骤名）。 */
        const val LOAD_DATA_HANDOFF_HANDLER = "(loaddata handoff)"

        /**
         * [adoptHandoffState] 的步骤名覆盖：值是原版 `systemProcessDictionary` 里的 handler
         * 方法名（`Process.cs:2023` / `:2027` 注册，方法体 `:2685-2697`）。
         */
        val HANDOFF_HANDLER_NAMES: Map<SystemStateCode, String> = mapOf(
            SystemStateCode.SaveGame_Begin to "beginSaveGame",
            SystemStateCode.LoadGame_Begin to "beginLoadGame",
        )

        /** [adoptHandoffState] 的证据行覆盖（语句里置状态的原版出处 + 该状态的 handler）。 */
        val HANDOFF_EVIDENCE: Map<SystemStateCode, String> = mapOf(
            SystemStateCode.SaveGame_Begin to
                "FunctionIdentifier.cs:2978-2979 / ProcessState.cs:190-195 / Process.cs:2685-2690",
            SystemStateCode.LoadGame_Begin to
                "FunctionIdentifier.cs:2978-2979 / ProcessState.cs:196-199 / Process.cs:2692-2697",
        )

        /**
         * 三条「语句内改 state 并把脚本栈作废」的语句：`LOADDATA`（`Process.cs:1860`）与
         * `SAVEGAME` / `LOADGAME`（`FunctionIdentifier.cs:2978`，换 `Clone()` 出的空 functionList
         * 实例，`ProcessState.cs:475-484`）。只有前者清挂起 BEGIN（`:216`）。
         */
        fun isSaveLoadHandoffCode(code: FunctionCode): Boolean =
            code == FunctionCode.LOADDATA ||
                code == FunctionCode.SAVEGAME ||
                code == FunctionCode.LOADGAME

        /**
         * `ConsoleRedraw.Normal`（`ConsoleRedraw.cs:6-10` 的枚举序 None=0 / Normal=1），
         * 即 `setRedraw` 折减后 bit0=1 的那个值（`EmueraConsole.cs:1693-1707`）。
         * [gotoTitle] 用它复刻 `EmueraConsole.cs:2574` 的 `redraw = ConsoleRedraw.Normal`：
         * 原版那里是**直接赋状态**，不走 `SetRedraw` ⇒ bit1（立即重绘）不该带上，传 1 而不是 3。
         */
        const val REDRAW_NORMAL = 1
    }
}

/**
 * 用户函数宿主面补丁：只补 [BuiltinHost.userFunctions] / [BuiltinHost.invokeUserFunction]
 * 两项，其余成员原样委托（[BuiltinHost] 的默认实现会转发给 delegate，见 ConsoleBuiltinHost
 * 类 KDoc 的委托陷阱）。
 *
 * 宿主**显式**给出的两项优先：E2E 装置（GoldenPipeline）按符号表自建表并延迟绑定
 * [ProcessRuntime.invokeUserMethod]，不能被本包装层的投影顶掉；生产宿主两项为 null
 * （接口缺省）时回落到 [functions] 与 [invoke]。
 *
 * @param functions 名字（大写）→ 种类的**惰性**来源，见 [ProcessRuntime.userFunctionKinds]
 * @param invoke GETMETH/GETMETHS 的执行通道（[ProcessRuntime.invokeUserMethod]）
 */
private open class UserFunctionWiring(
    private val delegate: BuiltinHost,
    private val functions: () -> Map<String, UserFunctionKind>,
    private val floats: () -> Set<String>,
    private val invoke: (String, List<Value?>) -> Value?,
) : BuiltinHost by delegate, GlyphMaskHostProvider {
    override val userFunctions: Map<String, UserFunctionKind> get() = delegate.userFunctions ?: functions()

    /** `#FUNCTIONF` 名集合：宿主显式给出优先（E2E 装置自建表），否则用函数表投影。 */
    override val floatUserFunctions: Set<String> get() = delegate.floatUserFunctions ?: floats()

    override val invokeUserFunction: ((String, List<Value?>) -> Value?)? get() =
        delegate.invokeUserFunction ?: invoke

    /**
     * 保留**可选能力面** [GlyphMaskHostProvider]：`GraphicsMethods` 用
     * `c.host as? GlyphMaskHostProvider` 取真字形通道（GraphicsMethods.kt:510）。本包装层是
     * [ProcessRuntime.effectiveBuiltinHost] 的最外层，`BuiltinHost by delegate` 只委托
     * BuiltinHost 自身成员，别的接口面会被丢掉 —— 不显式转发则生产运行时该探测恒落空、
     * `GDRAWTEXT` 永久退化推进盒（与 AuxMacroHost 同类，见 Builtins.kt:870-876）。
     */
    override val glyphMaskHost: GlyphMaskHost?
        get() = (delegate as? GlyphMaskHostProvider)?.glyphMaskHost
}

/**
 * 同 [UserFunctionWiring]，但**保留 [ConfigChainSource] 这一面**：
 * `ConfigMethods.storeFromHost` 用 `host as? ConfigChainSource` 选优先通道
 * （三层链 + 固定层钉位，ConfigMethods.kt:182-191）。生产宿主
 * [com.kotera.port.core.proc.ConsoleBuiltinHost] 实现了该接口，包装后不能把类型信息丢掉。
 */
private class UserFunctionWiringOnChain(
    private val chainSource: ConfigChainSource,
    functions: () -> Map<String, UserFunctionKind>,
    floats: () -> Set<String>,
    invoke: (String, List<Value?>) -> Value?,
) : UserFunctionWiring(chainSource as BuiltinHost, functions, floats, invoke),
    ConfigChainSource by chainSource

/** 装配点：按宿主是否带配置链面选包装类型。 */
private fun userFunctionWiring(
    delegate: BuiltinHost,
    functions: () -> Map<String, UserFunctionKind>,
    floats: () -> Set<String>,
    invoke: (String, List<Value?>) -> Value?,
): BuiltinHost = if (delegate is ConfigChainSource) {
    UserFunctionWiringOnChain(delegate, functions, floats, invoke)
} else {
    UserFunctionWiring(delegate, functions, floats, invoke)
}

/**
 * 转义复原（PRINTFORMS 二段展开的前置步骤）：`\\`→`\\`、`\%`/`\@`/`\{`/`\}` 保留反斜杠，
 * 其余 `\x` 变为 `\\x`，保证再解析时不被当作 FORM 记号。spec: ExpressionMediator.cs:92-128
 */
private fun checkEscape(str: String): String = buildString {
    var i = 0
    while (i < str.length) {
        val c = str[i]
        if (c != '\\') { append(c); i++; continue }
        if (i + 1 >= str.length) { append(c); break }
        when (val n = str[i + 1]) {
            '\\' -> append("\\\\")
            '%', '@', '{', '}' -> append('\\').append(n)
            else -> append("\\\\").append(n)
        }
        i += 2
    }
}

/** `store.aux` 槽名：脚本行身份位的函数 id 表（[LineIdentityIds]，AUD-b5-linestamp）。 */
private const val LINE_IDENTITY_SLOT = "proc.lineid"

/**
 * 「无位置」[CodeEE] → 带函数/行/pc/源文件的**同文案**副本（[ProcessRuntime.stampPosition]
 * 的唯一重建落点）。
 *
 * ## 为什么单独抽出来（2026-11-27 上报端点扫荡，波 `wave/rptstamp`）
 * 重建是「复制成另一个实例」，构造器参数之外的字段不会自动跟着走。旧写法只搬
 * `message` 与位置，于是三类元数据在每次盖章时被静默丢掉：
 * 1. `cause`：`initCause` 挂上的根因（`FileSystemOps.kt:743/:767`、`CharaFileIO.kt:393`、
 *    `SaveFileIo` 一族）——报告小节的 `[异常栈（含因果链）]` 只用 `Throwable.cause` 走链，
 *    丢了就是整节只剩顶层一帧。
 * 2. `langKey`/`langArgs`：三语文案键（[CodeEE.keyed] 造内建函数实参错误等）；丢了以后
 *    上屏层拿不到键，EN/JA 玩家看到的是 zhs 定型串。
 * 3. `operandA`/`operandB`/`exprText`：除零/取模的算术取证（报告「算术现场」行）。
 *
 * 现场实测（2026-11-25~27 窗口，端点 253 份报告正文）：
 * - 带 `--- 第1 层：` 因果链节的 **0 份**；带「根因：」行的 **0 份**；
 * - 带「算术现场：」行的 **0 份**。
 * 相反原版根本不重建异常对象（位置挂在异常自己身上，`CodeEE.cs:5-8`、
 * `EmueraException.cs:7-13`；上屏优先读异常自带位置 `Process.cs:598-606`），
 * 所以 .NET 的 `InnerException` 与 `ScriptPosition` 从不需要「搬」。移植侧既然用重建补位置，
 * 就得在这一处把字段搬齐。
 *
 * 只搬**已有**值，不造新值：`cause` 为空就不 `initCause`（`Throwable` 的
 * `initCause` 只允许一次，对已带 cause 的实例调用会抛 `IllegalStateException`）。
 */
internal fun rebuildCodeEEWithPosition(
    source: CodeEE,
    funcName: String?,
    line: Int,
    pc: Int,
    scriptFile: String?,
): CodeEE {
    val rebuilt = CodeEE(
        source.message ?: "",
        funcName,
        line,
        pc,
        langKey = source.langKey,
        langArgs = source.langArgs,
        scriptFile = scriptFile,
        operandA = source.operandA,
        operandB = source.operandB,
        exprText = source.exprText,
    )
    source.cause?.let { rebuilt.initCause(it) }
    return rebuilt
}
