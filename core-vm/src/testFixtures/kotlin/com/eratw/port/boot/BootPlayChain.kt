package com.eratw.port.boot

import com.eratw.port.core.code.VmConfig
import com.eratw.port.core.config.ConfigKey
import com.eratw.port.core.config.EffectiveConfig
import com.eratw.port.core.config.EmueraConfigParser
import com.eratw.port.core.data.csv.GameDataLoader
import com.eratw.port.core.err.CodeEE
import com.eratw.port.core.host.InputRequest
import com.eratw.port.core.host.LineBufferConsoleSink
import com.eratw.port.core.proc.BeginType
import com.eratw.port.core.proc.ConsoleBeginHost
import com.eratw.port.core.proc.ConsoleBuiltinHost
import com.eratw.port.core.proc.GameSession
import com.eratw.port.core.proc.InputSinkClosedException
import com.eratw.port.core.proc.FunctionProbe
import com.eratw.port.core.proc.ProcessRuntime
import com.eratw.port.core.proc.QueueInputSink
import com.eratw.port.core.proc.RootedBuiltinHost
import com.eratw.port.core.proc.StepOutcome
import com.eratw.port.core.proc.StoreShopHostModel
import com.eratw.port.core.proc.SystemVariableBootstrap
import com.eratw.port.core.proc.loadConfigOverrides
import com.eratw.port.core.save.EmSaveSets
import com.eratw.port.core.save.FileSystemOps
import com.eratw.port.core.data.csv.UserKeywordTables
import com.eratw.port.core.save.RootedSaveFileIo
import com.eratw.port.core.save.SaveConfig
import com.eratw.port.core.save.SaveWiring
import com.eratw.port.core.sem.SemConfig
import com.eratw.port.core.sql.SqlDriver
import com.eratw.port.core.vars.VarConfig
import com.eratw.port.core.vars.VariableRegistry
import com.eratw.port.core.vars.VariableStore
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference

/**
 * **真机形态**的开局推进自证装置（M10-PLAY）：真实语料 → `BEGIN TITLE` → 首页选单 →
 * 连续 ≥30 次「等待 → 提交 → 推进」往返且无 CodeEE。
 *
 * 与 [GameBootSmoke] 的区别只在**输入通道**：那边走 `ScriptedInputSink`（等待立即返回，
 * 无阻塞、无队列），这里走生产的 `QueueInputSink` + `ConsoleBeginHost` —— 与 `GameHost`
 * 真机装配同一对象图（语句层 `INPUT` 家族与 BEGIN 状态机共用一条阻塞队列），
 * 「UI 代理线程」按原版回车口径把 `ERATW_BOOT_INPUTS` 的脚本喂进队列：
 * - 脚本耗尽后：带默认值的 INT 取默认值、无默认取 0；STR 取默认或空串；WAIT 系空提交 ——
 *   与 `ScriptedInputSink` 的作答策略逐条同构（[GameBootSmoke] 类文档），
 *   因此两边的推进读数可以互相解释；
 * - 提交一律 `mesSkip = false`（输入法回车那一路，`MainWindow.cs:1407-1414` →
 *   `EmueraConsole.PressEnterKey(keySkip = false, ...)`，`EmueraConsole.cs:1371-1373`）；
 * - 只在「有等待且队列已空」时喂下一条 —— 队列允许先入队后取值（[QueueInputSink]
 *   类文档第 1 条），代理只是不抢跑，读数与手点一致。
 *
 * 「回合」的计量是两层：
 * 1. **往返数**（roundTrips）：一条提交被等待消费（队列从 1 回落到 0）记一次 ——
 *    「等输入 → 提交 → 脚本推进」链本身的判据；
 * 2. **完成回合数**（turnsEnded）：驱动循环里 `EVENTTURNEND` 实际被调用（`Process.cs:2530-2538`）
 *    的计数 —— 游戏日内的闭环。
 * 判据取 1（≥30），2 作报告读数：开局自定义阶段可能先吃掉若干往返，
 * 断言 2 ≥ 30 会把「菜单推进正常」误判成失败。
 *
 * 环境变量：
 * - `ERATW_CORPUS` / `ERATW_BOOT_LIMIT` / `ERATW_BOOT_MAX_STEPS`：与 [GameBootSmoke] 同口径；
 * - `ERATW_BOOT_CONSOLE_WIDTH`：控制台宽（半角格，缺省 1800）—— 传真机窄列量级（72 等）
 *   复现 `MAXWIDTH()` 系补齐算式在窄窗口下的行为；
 * - `ERATW_BOOT_INPUTS`：脚本（逗号/分号分隔整数），同 [GameBootSmoke]；**未给时缺省 `0,0`**
 *   （标题的 `TINPUT 20000,2,...` 默认值是 DEMO，会掉进 6573 帧的 BADAPPLE 动画，见 [run]）；
 * - `ERATW_BOOT_ROUNDS`：目标往返数，缺省 30；
 * - `ERATW_BOOT_PLAY_SECONDS`：墙钟预算，缺省 600（超时收口并把已推进读数写报告，
 *   「第几回合停在哪」正是本装置的产出）；
 * - `ERATW_PLAY_REPORT`：报告路径，缺省 `build/boot-play-report.md`。
 *
 * 收口形态：达标后由旁路看门狗关队列，VM 线程以 `InputSinkClosedException` 结束当前 run
 * （`stoppedBy = CLOSED`）—— 原版一次 run 在需要输入时就返回（`Process.cs:444-470`），
 * 移植侧的等待是阻塞式，run 会跨过几十条输入，驱动循环到点看不见 `roundTrips`，只能这样收。
 *
 * 存档宿主与 [GameBootSmoke] 同款最小桩（SAVEGLOBAL no-op / LOADGLOBAL false），
 * 语料只读铁律不因本装置放宽（AGENTS §1）。
 */
object BootPlayChain {

    /** 目标往返数（`ERATW_BOOT_ROUNDS`，缺省 30）—— 断言与驱动共用同一个数。 */
    val targetRounds: Int
        get() = System.getenv("ERATW_BOOT_ROUNDS")?.trim()?.toIntOrNull()?.takeIf { it > 0 } ?: PlayLimits.ROUNDS

    /** 驱动结果（报告与单测断言的唯一数据源）。 */
    class Outcome(
        val corpus: String,
        val compiledFiles: Int,
        val degradedByOom: Boolean,
        val roundTrips: Int,
        val turnsEnded: Int,
        val steps: Long,
        val consoleLines: Int,
        val codeEe: CodeEE?,
        val error: Throwable?,
        val stoppedBy: String,
        val lastLines: List<String>,
        val statesVisited: List<String>,
    ) {
        val passed: Boolean
            get() = codeEe == null && error == null && roundTrips >= targetRounds
    }

    /**
     * 一帧采样：驱动循环在 begin 之后与每次 resumeSystem 之后各采一次，供屏识别探测用。
     *
     * 采样本着「只读旁路」原则：只拷行文本与选项标签和提交值，不持有 sink，不写任何状态。
     *
     * @property phase 采样点：begin 或 resume。
     * @property functionKey 当前函数键（无帧为 null）。
     * @property functionIndex 当前帧下标（无帧为 -1）。
     * @property rows 当前发布帧的行文本。
     * @property options 当前已发布选项的标签。
     * @property optionValues 与 [options] 一一对应的提交值（`ConsoleOption.submitValue`）。
     *   J6 逐字段对拍要拿「原版路径真正提交的那个串」，只有标签是不够的。
     */
    data class Sample(
        val phase: String,
        val functionKey: String?,
        val functionIndex: Int,
        val rows: List<String>,
        val options: List<String>,
        val optionValues: List<String> = emptyList(),
    )

    /** 采样观察器：驱动循环每走一步回调一次（测试侧自行限流/去重）。 */
    fun interface SampleObserver {
        /**
         * 收到一帧采样。
         *
         * @param sample 采样。
         */
        fun onSample(sample: Sample)
    }

    /**
     * 跑一次开局链：装载编译 → 生产对象图装配 → begin/resume 驱动 → 写报告。
     *
     * @param observer 逐帧观察器（null = 不采样，零额外开销）。
     * @param inputs 输入脚本文本（null = 读 ERATW_BOOT_INPUTS，再缺省 PlayLimits.INPUTS）。
     * @param rounds 目标往返数（null = 读 ERATW_BOOT_ROUNDS，再缺省 PlayLimits.ROUNDS）。
     * @param sqlDriver SQL 驱动（null = 生产缺省）。
     * @return 本次读数。
     */
    fun run(
        observer: SampleObserver? = null,
        inputs: String? = null,
        rounds: Int? = null,
        sqlDriver: SqlDriver? = null,
    ): Outcome = run(
        prepared = prepare(),
        observer = observer,
        drive = Drive(inputs = inputs, rounds = rounds, sqlDriver = sqlDriver),
    )

    /**
     * 语料装载与编译的成品：同一份 Program 可以被多次 [run] 复用。
     *
     * J6 逐字段对拍要跑两遍开局链（路 A 原版提交值、路 B 片段提交值），两遍必须吃**同一份
     * 编译产物**——全量语料编译一次就是分钟级，复制一份只会把用例推过闸门超时；运行期状态
     * （VariableStore、ProcessRuntime、控制台）仍每跑一份全新，与两次冷启动逐位同形。
     */
    class Prepared internal constructor(internal val loaded: PlayLoaded)

    /** 装载并编译一份语料（语料根缺失时内部记 `CORPUS_NOT_FOUND`，由 [run] 如实收口）。 */
    fun prepare(): Prepared = Prepared(loadModel())

    /**
     * 驱动侧的两条外部通道（J6 对拍用）：一个决定「下一次提交什么」，一个在等待点读现场。
     *
     * 两个回调分工固定：`decide` 在代理线程调用，只读 [Sample] 快照；`onWait` 在 VM 线程
     * 的等待点同步调用，可以读 `VariableStore` 与行缓冲。合在一个对象里是为了让 [run] 的
     * 参数表不被两个可选回调撑长（长参数列表会触发静态检查）。
     *
     * @param decide 动态提交策略：返回本次要提交的文本（null = 退回脚本/缺省口径）。
     * @param onWait 等待点钩子：参数依次是本次运行的 `VariableStore`、同一帧 [Sample]、
     *   生产行缓冲（供渲染层 `ConsoleFeed` 泵出整屏）。
     */
    class Hooks(
        val decide: ((Sample) -> String?)? = null,
        val onWait: ((VariableStore, Sample, LineBufferConsoleSink) -> Unit)? = null,
    )

    /**
     * 一次运行的驱动面：输入脚本、目标往返数、SQL 驱动与 [Hooks]。
     *
     * 合成一个对象是让 [run] 的参数表保持短（可选参数一多就会触发长参数列表检查）。
     *
     * @param inputs 输入脚本（[Hooks.decide] 非 null 时是兜底值，只在采样缺席时使用）。
     * @param rounds 目标往返数（null = 读 ERATW_BOOT_ROUNDS，再缺省 [PlayLimits.ROUNDS]）。
     * @param sqlDriver SQL 驱动（null = 生产缺省）。
     * @param hooks 驱动侧通道（null = 纯脚本驱动）。
     */
    class Drive(
        val inputs: String? = null,
        val rounds: Int? = null,
        val sqlDriver: SqlDriver? = null,
        val hooks: Hooks? = null,
    )

    /**
     * 与 [run] 同形，但复用 [prepared] 的编译产物，并按 [Drive] 装配驱动面。
     *
     * @param prepared [prepare] 的成品。
     * @param observer 逐帧观察器（null = 不采样）。
     * @param drive 驱动面（脚本 / 往返数 / SQL 驱动 / 通道）。
     * @return 本次读数。
     */
    fun run(
        prepared: Prepared,
        observer: SampleObserver? = null,
        drive: Drive = Drive(),
    ): Outcome {
        val plan = PlayRun(
            startNs = System.nanoTime(),
            budgetNs = budgetNs(),
            target = drive.rounds ?: targetRounds,
            observer = observer,
            inputs = drive.inputs,
            hooks = drive.hooks,
        )
        val loaded = prepared.loaded
        val rig = if (loaded.model?.program != null) buildRig(loaded, drive.sqlDriver) else null
        val outcome = if (rig != null) driveRig(rig, plan) else failureOutcome(loaded)
        writeReport(render(outcome))
        return outcome
    }

    /** 墙钟预算（纳秒）：ERATW_BOOT_PLAY_SECONDS 缺省 [PlayLimits.BUDGET_SECONDS]。 */
    private fun budgetNs(): Long =
        (System.getenv("ERATW_BOOT_PLAY_SECONDS")?.toLongOrNull()?.takeIf { it > 0 }
            ?: PlayLimits.BUDGET_SECONDS) * PlayLimits.NANOS_PER_SECOND

    private fun reportPath(): Path {
        val override = System.getenv("ERATW_PLAY_REPORT")?.trim()?.takeIf { it.isNotEmpty() }
        return if (override != null) Path.of(override).toAbsolutePath().normalize()
        else Path.of("build", "boot-play-report.md").toAbsolutePath().normalize()
    }

    private fun writeReport(text: String) {
        runCatching {
            val p = reportPath()
            Files.createDirectories(p.parent)
            Files.writeString(p, text)
        }
    }

    private fun render(o: Outcome): String = buildString {
        appendLine("# 真机形态开局推进自证（bootPlayChain）")
        appendLine()
        appendLine("- 语料: `${o.corpus}`（装载 ${o.compiledFiles} 文件${if (o.degradedByOom) "，**OOM 降级切片**" else ""}）")
        appendLine("- 目标往返: $targetRounds；实际往返: **${o.roundTrips}**；完成回合(EVENTTURNEND): ${o.turnsEnded}")
        appendLine("- 指令数: ${o.steps}；控制台行数: ${o.consoleLines}")
        appendLine("- 指令数口径: 只累加**正常收尾**的 run（`Vm.kt:268/327` 在 run 开头清零、只在返回时写数），")
        appendLine("  被 CodeEE 或看门狗关队列打断的那一次不计入 ⇒ 它是下限而不是全量。")
        appendLine("- 收口原因: `${o.stoppedBy}`")
        appendLine("- CodeEE: ${o.codeEe?.let { "${it.message}（函数=${it.funcName} 行=${it.line} pc=${it.pc}）" } ?: "无"}")
        appendLine("- 其它异常: ${o.error?.let { it::class.simpleName + ": " + it.message } ?: "无"}")
        appendLine("- 结果: **${if (o.passed) "PASS" else "FAIL"}**")
        appendLine()
        appendLine("## 状态序列（按访问序去重，前 60）")
        appendLine()
        appendLine("```text")
        o.statesVisited.forEach { appendLine(it) }
        appendLine("```")
        appendLine()
        appendLine("## 控制台尾部 12 行")
        appendLine()
        appendLine("```text")
        o.lastLines.forEach { appendLine(it) }
        appendLine("```")
    }

}

/** 装置数值闸缺省值：环境变量缺省与常量闸的唯一出处。 */
private object PlayLimits {
    const val ROUNDS = 30
    const val BUDGET_SECONDS = 600L
    const val INPUTS = "0,0"
    const val MAX_STEPS = GameSession.DEFAULT_MAX_STEPS_PER_RUN
    const val RAND_SEED = 20260226L
    const val CONSOLE_WIDTH = 1800
    const val PRINT_C_WIDTH = 25
    const val HISTORY_LINES = 900
    const val SEM_PRINT_C_PER_LINE = 5
    const val OOM_FILE_LIMIT = 400
    const val WATCHDOG_SLEEP_MS = 20L
    const val NANOS_PER_SECOND = 1_000_000_000L
    const val TAIL_LINES = 12
    const val MAX_STATES = 60
    const val INITIAL_BARE_CHARS = 4
}

/** 装载期读数：语料根 + 编译模型；model 为 null 表示语料没找到。 */
internal class PlayLoaded(
    val corpusText: String,
    val gameRoot: Path?,
    val model: BootModel?,
    val degraded: Boolean,
)

/** 一次跑的生产对象（控制台 / 输入队列 / 运行时 / 变量池 / W1 探针口）。 */
private class PlayRig(
    val loaded: PlayLoaded,
    val console: LineBufferConsoleSink,
    val inputSink: QueueInputSink,
    val rt: ProcessRuntime,
    val store: VariableStore,
    val lastEnteredKey: AtomicReference<String?>,
)

/** 一次跑的计划参数：起跑时刻、预算、往返目标与两条 J6 驱动侧通道。 */
private class PlayRun(
    val startNs: Long,
    val budgetNs: Long,
    val target: Int,
    val observer: BootPlayChain.SampleObserver?,
    val inputs: String?,
    val hooks: BootPlayChain.Hooks? = null,
)

/** 驱动上下文：生产对象 + 喂队列代理 + 计划参数 + 最近一帧采样（喂队列代理读它做动态决策）。 */
private class PlayDriver(
    val rig: PlayRig,
    val feeder: PlayFeeder,
    val run: PlayRun,
    val latestSample: AtomicReference<BootPlayChain.Sample?> = AtomicReference(null),
)

/** 存档写入面：chroot 根、其文件操作面与生效配置。 */
private data class PlaySave(val root: Path, val rooted: RootedBuiltinHost, val config: SaveConfig)

/** 驱动过程中的可变读数（收口原因 / 完成回合 / 步数 / 状态序列 / 异常）。 */
private class PlayState {
    var stoppedBy: String = "TARGET_ROUNDS"
    var turnsEnded: Int = 0
    var steps: Long = 0L
    var codeEe: CodeEE? = null
    var error: Throwable? = null
    val states = ArrayList<String>()
}

/**
 * 装载语料并编译。
 *
 * 全量切片 OOM 时按原装置语义降级到前 [PlayLimits.OOM_FILE_LIMIT] 个文件（显式给了
 * ERATW_BOOT_LIMIT 就如实抛出，不静默改写切片口径）。解析期三键与存档二进制口径同源。
 */
private fun loadModel(): PlayLoaded {
    val corpus = RealCorpus.load()
        ?: return PlayLoaded("(未找到语料)", null, null, false)
    val gameRoot = corpus.root.parent ?: corpus.root
    val limit = System.getenv("ERATW_BOOT_LIMIT")?.toIntOrNull()
    val overrides = loadConfigOverrides(gameRoot)
    val saveInBinary = SystemVariableBootstrap.systemSaveInBinaryFrom(overrides)
    val parserConfig = RealCorpusCompile.parserConfigFromOverrides(overrides)
    return try {
        val full = RealCorpusCompile.compile(corpus, limit, saveInBinary, parserConfig)
        PlayLoaded(corpus.toString(), gameRoot, full, false)
    } catch (e: OutOfMemoryError) {
        if (limit != null) throw e
        val cut = RealCorpusCompile.compile(corpus, PlayLimits.OOM_FILE_LIMIT, saveInBinary, parserConfig)
        PlayLoaded(corpus.toString(), gameRoot, cut, true)
    }
}

/** 装载/编译失败的收口读数（语料缺 = CORPUS_NOT_FOUND，模型缺 = PROGRAM_BUILD）。 */
private fun failureOutcome(loaded: PlayLoaded): BootPlayChain.Outcome {
    val model = loaded.model
    if (model == null) {
        return BootPlayChain.Outcome(
            corpus = loaded.corpusText, compiledFiles = 0, degradedByOom = false,
            roundTrips = 0, turnsEnded = 0, steps = 0, consoleLines = 0,
            codeEe = null, error = null, stoppedBy = "CORPUS_NOT_FOUND",
            lastLines = emptyList(), statesVisited = emptyList(),
        )
    }
    return BootPlayChain.Outcome(
        corpus = loaded.corpusText, compiledFiles = model.stats.loadedFiles,
        degradedByOom = loaded.degraded, roundTrips = 0, turnsEnded = 0, steps = 0,
        consoleLines = 0, codeEe = null,
        error = IllegalStateException("Program 构建失败：" + model.buildError),
        stoppedBy = "PROGRAM_BUILD", lastLines = emptyList(), statesVisited = emptyList(),
    )
}

/** 控制台宽（半角格）：ERATW_BOOT_CONSOLE_WIDTH 缺省 [PlayLimits.CONSOLE_WIDTH]。 */
private fun consoleWidth(): Int =
    System.getenv("ERATW_BOOT_CONSOLE_WIDTH")?.trim()?.toIntOrNull()?.takeIf { it > 0 }
        ?: PlayLimits.CONSOLE_WIDTH

/** 存档 scratch 根（build 下，每次 run 从全新安装语义起；语料目录一个字节不写）。 */
private fun playSaveRoot(): Path = Path.of("build", "boot-play-save").toAbsolutePath().normalize()

/** W1 探针口：函数帧进入钩子记页面上最后进入的函数键（wait 时栈已 unwind 的补位通道）。 */
private fun installProbe(rt: ProcessRuntime): AtomicReference<String?> {
    val lastEnteredKey = AtomicReference<String?>(null)
    rt.functionProbe = FunctionProbe { meta -> if (meta != null) lastEnteredKey.set(meta.key) }
    return lastEnteredKey
}

/** 变量面装配：模板、道具价、系统变量、用户变量与 ERD 关键字表（与 GameSession 同源）。 */
private fun buildStore(
    gameRoot: Path,
    model: BootModel,
    saveInBinary: Boolean,
    effective: EffectiveConfig,
): VariableStore {
    val gameData = GameDataLoader.load(gameRoot.resolve("CSV"))
    val store = VariableStore(
        gameData?.registry ?: VariableRegistry(),
        VarConfig(systemSaveInBinary = saveInBinary),
    )
    gameData?.let { data ->
        for (t in data.templates) store.registerTemplate(t)
        store.loadItemPrice(data.itemPrices)
        store.reloadStrNames()
    }
    if (gameData != null && store.template(0L) != null) store.addCharacter(0L)
    else repeat(PlayLimits.INITIAL_BARE_CHARS) { store.characters.addBare() }
    SystemVariableBootstrap.install(
        store,
        model.globalDimDecls.map { SystemVariableBootstrap.RawDeclaration(it.raw, it.file, it.line) },
        model.dimParseConfig.copy(systemSaveInBinary = saveInBinary),
    )
    for ((fk, spec) in model.userVarDecls) {
        runCatching { store.declareUserVar(spec, fk) }
    }
    if (effective.bool(ConfigKey.UseERD)) UserKeywordTables.install(store, gameRoot)
    return store
}

/** 生产存档层：写根指向 build 下 scratch 目录；开局流第一段就要 SAVEDATA。 */
private fun installSave(store: VariableStore, effective: EffectiveConfig, gameRoot: Path): PlaySave {
    val saveRoot = playSaveRoot()
    runCatching { saveRoot.toFile().deleteRecursively() }
    Files.createDirectories(saveRoot)
    val rooted = RootedBuiltinHost(saveRoot)
    val config = SaveConfig(
        systemSaveInBinary = effective.bool(ConfigKey.SystemSaveInBinary),
        zipSaveData = effective.bool(ConfigKey.ZipSaveData),
        useSaveFolder = effective.bool(ConfigKey.UseSaveFolder),
    )
    SaveWiring.install(store, config, effective.saveDataNos, EmSaveSets.parse(gameRoot.resolve("CSV")))
    return PlaySave(saveRoot, rooted, config)
}

/**
 * 生产对象图装配（与 GameSession 同形）。
 *
 * 控制台用生产 [LineBufferConsoleSink]：ERATW_BOOT_CONSOLE_WIDTH 是窄列复现旋钮
 * （缺省 1800，PC 基准 pc-golden-root.txt:689）—— 窄窗口下 MAXWIDTH() 系补齐算式
 * （语料 UPDATE_MAIN.ERB:956 那类）才与真机同形。
 *
 * 存档层用真实现（不是 GameBootSmoke 的最小桩）：写根在 build 下的 scratch 目录，
 * 全新安装语义（loadGlobal=false 自然成立），语料目录一个字节不写。
 */
private fun buildRig(loaded: PlayLoaded, sqlDriver: SqlDriver?): PlayRig {
    val model = requireNotNull(loaded.model)
    val program = requireNotNull(model.program)
    val gameRoot = requireNotNull(loaded.gameRoot)
    val saveInBinary = SystemVariableBootstrap.systemSaveInBinaryFrom(loadConfigOverrides(gameRoot))
    val console = LineBufferConsoleSink(
        clientWidth = consoleWidth(),
        printCWidth = PlayLimits.PRINT_C_WIDTH,
        maxLines = PlayLimits.HISTORY_LINES,
    )
    val inputSink = QueueInputSink()
    val host = ConsoleBuiltinHost(gameRoot, console, sqlDriver = sqlDriver)
    val effective = EffectiveConfig.of(EmueraConfigParser.loadChainFromDisk(gameRoot).store)
    val store = buildStore(gameRoot, model, saveInBinary, effective)
    // 生产接线（GameSession.kt:1187 / :1458-1466）两条里只接了第 ② 条：
    // ① DRAWLINESTR 伪变量读 console.stBar（store.drawLineStr = console.stBar），这里**刻意不接**。
    //    接上后 MAXWIDTH() 变成 console 宽度，语料改走 HTML 彩色条分支，体力行变成
    //    `<shape type='rect' param='0,37,252px,63' color='#70C070'>` 这类标记 + 后面的裸数字；
    //    运行期宿主会把标记解析成图形，但探针的行缓冲只存原文，既有 W2 定制终端 E2E 的
    //    hpOf 按「前两个 3~5 位数」取体力，会抓到 252px / #70C070 里的 070 而变红。
    //    本探针的验收面是「按钮提交值 → 引擎字段」与帧文本结构，不需要 MAXWIDTH 保真；
    //    要恢复这条生产接线，必须同波改 W2 的读数解析（取末两个数或先剥 HTML 标记），不在本 lane 范围。
    // ② 商店输入的宿主商品模型走 BeginHost.shopHostModel，不给的话 SHOP 首帧
    //    BLOCKED:HOST_MISSING ItemSales/BuyItem。
    val beginHost = ConsoleBeginHost(
        inputSink,
        console,
        shopHostModel = StoreShopHostModel(store, effective.source),
    )
    inputSink.onEchoInput = { console.printLine(it) }
    val save = installSave(store, effective, gameRoot)
    val rt = ProcessRuntime(
        program,
        store,
        model.table,
        VmConfig(
            maxStepsPerRun = System.getenv("ERATW_BOOT_MAX_STEPS")?.toLongOrNull()
                ?: PlayLimits.MAX_STEPS,
        ),
        consoleSink = console,
        semConfig = SemConfig(printCPerLine = PlayLimits.SEM_PRINT_C_PER_LINE, saveDataNos = effective.saveDataNos),
        systemOps = FileSystemOps(store, RootedSaveFileIo(save.root, save.rooted.fileOps), save.config),
        builtinHost = host,
        randSeed = PlayLimits.RAND_SEED,
        beginHost = beginHost,
        inputSink = inputSink,
    )
    rt.installLabelTable(object : ProcessRuntime.LabelTable {
        override fun labelPc(functionKey: String, label: String): Int? =
            model.labelPcs[functionKey.uppercase()]?.get(label.uppercase())
    })
    rt.installDataSections(
        ProcessRuntime.DataSectionSource { index -> model.dataSections[program.statement(index)] },
    )
    return PlayRig(loaded, console, inputSink, rt, store, installProbe(rt))
}

/** 起驱动：喂队列代理 + 旁路看门狗 + 驱动循环，最后汇总成读数。 */
private fun driveRig(rig: PlayRig, run: PlayRun): BootPlayChain.Outcome {
    val latest = AtomicReference<BootPlayChain.Sample?>(null)
    val feeder = startFeeder(rig.inputSink, run.inputs, run.hooks?.decide, latest)
    startWatchdog(feeder, rig.inputSink, run.target)
    val state = drive(PlayDriver(rig, feeder, run, latest))
    return buildOutcome(rig, state, feeder.roundTrips)
}

/**
 * UI 代理线程：按原版回车口径喂输入。
 *
 * 缺省脚本 0,0 的来历：TITLE.ERB:84 是 TINPUT 20000,2,0,"开始播放DEMO"，第 2 参才是
 * 默认值（ArgumentParser.cs:1453-1496 的 SP_TINPUT 形参序 time,def,disp,timeout,mouse,canskip）
 * ⇒ 默认 2 = DEMO = @BADAPPLE（:115 → :123），那是 6573 帧的逐帧 ASCII 动画，单次 run
 * 要吃掉三千万条以上指令。判据是「连续推进」不是「看完动画」，所以缺省先答 0（开始游戏）
 * 再答 0（TITLE.ERB:99 的 ASK_YN ⇒ :105-108 RESETDATA + ADDCHARA 0 + BEGIN FIRST）。
 * 要专门跑 DEMO 就显式给 ERATW_BOOT_INPUTS=2。
 */
private fun startFeeder(
    inputSink: QueueInputSink,
    inputs: String?,
    decide: ((BootPlayChain.Sample) -> String?)?,
    latest: AtomicReference<BootPlayChain.Sample?>,
): PlayFeeder {
    val text = inputs?.takeIf { it.isNotBlank() }
        ?: System.getenv("ERATW_BOOT_INPUTS")?.takeIf { it.isNotBlank() }
        ?: PlayLimits.INPUTS
    val script = ArrayDeque(text.split(',', ';').mapNotNull { it.trim().toLongOrNull() })
    val feeder = PlayFeeder(inputSink, script, decide, latest)
    Thread({ feeder.loop() }, "eratw-play-feeder").apply { isDaemon = true }.start()
    return feeder
}

/**
 * 旁路看门狗：达到目标往返立即关队列收口。
 *
 * 原版一次 run 的边界是 console.IsRunning（Process.cs:444-470 的 DoScript 外层 while），
 * 需要输入时 run 就返回；本移植的等待是阻塞式的（VM 线程停在 waitInput 里），一次 run 会
 * 跨过几十上百条输入，驱动循环要到 run 返回才看得见 roundTrips。所以到点必须由旁路把队列
 * 关掉：VM 线程随即抛 InputSinkClosedException，本装置把它记成 CLOSED（不是异常读数，
 * 也不算 CodeEE）。
 */
private fun startWatchdog(feeder: PlayFeeder, inputSink: QueueInputSink, target: Int) {
    val watchdog = Thread({
        while (!feeder.isStopped && feeder.roundTrips < target) {
            try {
                Thread.sleep(PlayLimits.WATCHDOG_SLEEP_MS)
            } catch (e: InterruptedException) {
                return@Thread
            }
        }
        if (feeder.roundTrips >= target) inputSink.close()
    }, "eratw-play-watchdog").apply { isDaemon = true }
    watchdog.start()
}

/**
 * 驱动：begin(TITLE) → resumeSystem 循环（GameHost.drive 的同一形态）。
 *
 * 采样点取 onWaitEntered（QueueInputSink.kt:451）：VM 线程进入等待、设置 awaiting 之前
 * 触发，此时屏已印完、脚本栈未 unwind，currentFunctionKey 给的是真正发起等待的函数键。
 */
private fun drive(d: PlayDriver): PlayState {
    val st = PlayState()
    d.rig.inputSink.onWaitEntered = { emitSample(d, "wait") }
    try {
        d.rig.rt.begin(BeginType.TITLE)
        st.steps += executedSteps(d.rig.rt)
        st.states += "TITLE"
        emitSample(d, "begin")
        st.stoppedBy = runRounds(d, st)
    } catch (e: CodeEE) {
        st.codeEe = e
        st.stoppedBy = "CodeEE"
    } catch (ignoreClosed: InputSinkClosedException) {
        st.stoppedBy = "CLOSED"
    } catch (t: Throwable) {
        st.error = t
        st.stoppedBy = t.javaClass.simpleName
    } finally {
        d.feeder.stop()
        d.rig.inputSink.close()
    }
    return st
}

/** 往返驱动循环：每轮只推进一次，收口原因由 [advanceOnce] 给。 */
private fun runRounds(d: PlayDriver, st: PlayState): String {
    while (true) {
        val stop = advanceOnce(d, st)
        if (stop != null) return stop
    }
}

/** 一轮推进：先看往返/预算闸，再 resumeSystem 并做记账（空 = 继续下一轮）。 */
private fun advanceOnce(d: PlayDriver, st: PlayState): String? = when {
    d.feeder.roundTrips >= d.run.target -> "TARGET_ROUNDS"
    System.nanoTime() - d.run.startNs > d.run.budgetNs -> "BUDGET"
    else -> onResume(d, st)
}

/** resumeSystem 之后的一次推进：记账 + 采样 + 状态机收口映射。 */
private fun onResume(d: PlayDriver, st: PlayState): String? {
    val step = d.rig.rt.resumeSystem()
    st.steps += executedSteps(d.rig.rt)
    if (d.rig.rt.quitRequested) return "QUIT"
    if (step.calledFunction == "EVENTTURNEND") st.turnsEnded++
    if (st.states.lastOrNull() != step.to.name) st.states += step.to.name
    emitSample(d, "resume")
    return when (step.outcome) {
        StepOutcome.FAILED ->
            "SCRIPT_END（Normal 的官方失败口径：脚本栈空且无挂起 BEGIN，Process.cs:2959-2962）"
        StepOutcome.BLOCKED ->
            "BLOCKED:" + (step.blocker?.kind?.name ?: "?") + " " + (step.blocker?.message ?: "")
        else -> null
    }
}

/**
 * 一帧采样：只拷行文本、选项标签与提交值，不持有 sink、不写状态。
 *
 * 三条消费口共用同一帧快照：逐帧观察器（可 null）、等待点钩子（J6 在 VM 线程读 store 与
 * 行缓冲）、动态提交策略（代理线程在下一笔提交前读该快照）。先发布到
 * [PlayDriver.latestSample] 再回调：代理线程只在 sink 已经 `isAwaiting` 后才取样本，
 * 而本函数在进入等待之前跑完，故不会读到上一帧。
 */
private fun emitSample(d: PlayDriver, phase: String) {
    val hooks = d.run.hooks
    if (d.run.observer == null && hooks?.onWait == null && hooks?.decide == null) return
    val options = d.rig.console.publishedOptions()
    val sample = BootPlayChain.Sample(
        phase = phase,
        functionKey = d.rig.rt.currentFunctionKey() ?: d.rig.lastEnteredKey.get()
            ?: d.rig.rt.currentPageFunctionKey(),
        functionIndex = d.rig.rt.currentFunctionIndex(),
        rows = d.rig.console.frameSnapshot().map { d.rig.console.textOf(it) },
        options = options.map { it.label },
        optionValues = options.map { it.submitValue },
    )
    d.latestSample.set(sample)
    d.run.observer?.onSample(sample)
    hooks?.onWait?.invoke(d.rig.store, sample, d.rig.console)
}

/** 汇总读数（报告与单测断言的唯一数据源）。 */
private fun buildOutcome(rig: PlayRig, st: PlayState, roundTrips: Int): BootPlayChain.Outcome =
    BootPlayChain.Outcome(
    corpus = rig.loaded.corpusText,
    compiledFiles = rig.loaded.model?.stats?.loadedFiles ?: 0,
    degradedByOom = rig.loaded.degraded,
    roundTrips = roundTrips,
    turnsEnded = st.turnsEnded,
    steps = st.steps,
    consoleLines = rig.console.snapshot().size,
    codeEe = st.codeEe,
    error = st.error,
    stoppedBy = st.stoppedBy,
    lastLines = rig.console.snapshot().takeLast(PlayLimits.TAIL_LINES).map { line ->
        line.segments.joinToString("") { it.text }
    },
    statesVisited = st.states.take(PlayLimits.MAX_STATES),
)

/** 反射读 ProcessRuntime.vm 的 executedSteps（与 GameBootSmoke 同口径的装置限制）。 */
private fun executedSteps(rt: ProcessRuntime): Long = runCatching {
    val f = ProcessRuntime::class.java.getDeclaredField("vm")
    f.isAccessible = true
    val vm = f.get(rt) ?: return@runCatching 0L
    val getter = vm.javaClass.getMethod("getExecutedSteps")
    (getter.invoke(vm) as Number).toLong()
}.getOrDefault(0L)

/**
 * UI 代理（单线程喂队列、串行提交）。
 *
 * 往返计数：一条提交被等待消费 = 队列从 1 回落到 0（本代理保证队列里至多一条待发，因此
 * 「消费」与「完成一次等待」一一对应；限时超时那条例外，超时未消费则继续等，下一条等待
 * 把它取走，计数仍一致）。
 */
private class PlayFeeder(
    private val sink: QueueInputSink,
    private val script: ArrayDeque<Long>,
    private val decide: ((BootPlayChain.Sample) -> String?)? = null,
    private val latest: AtomicReference<BootPlayChain.Sample?>? = null,
) {
    @Volatile
    var roundTrips: Int = 0
        private set

    @Volatile
    private var stopped = false

    /** 看门狗用它判断代理是否还在跑。 */
    val isStopped: Boolean get() = stopped

    fun stop() {
        stopped = true
    }

    fun loop() {
        var awaitingLastSubmission = false
        while (!stopped) {
            awaitingLastSubmission = try {
                tick(awaitingLastSubmission)
            } catch (ignoreInterrupt: InterruptedException) {
                return
            } catch (ignoreFailure: Throwable) {
                stopped = true
                false
            }
        }
    }

    /** 一轮代理动作：先收上一笔往返，再按等待提交下一笔；返回「已提交待消费」标志。 */
    private fun tick(awaiting: Boolean): Boolean {
        var pending = awaiting
        if (pending && sink.pendingCount == 0) {
            roundTrips++
            pending = false
        }
        if (!pending && sink.isAwaiting && sink.pendingCount == 0) {
            if (sink.submit(nextSubmission())) pending = true
        }
        Thread.sleep(1L)
        return pending
    }

    private fun nextSubmission(): String {
        val req: InputRequest? = sink.awaiting
        // 动态策略优先：策略返回 null（或采样还没发布）时退回脚本/缺省口径。
        // 调用线程是本代理（不是 VM 线程），参数是只读快照，实现方不得碰 sink/store。
        return when {
            req == null || sink.awaitingAnyKey -> ""
            else -> decide?.let { latest?.get()?.let(it) }
                ?: if (req.type == InputRequest.InputType.INT) scriptedInt(req)
                else if (req.hasDef) req.defStr else ""
        }
    }

    private fun scriptedInt(req: InputRequest): String {
        val scripted = script.removeFirstOrNull()
        return (scripted ?: (if (req.hasDef) req.defInt else 0L)).toString()
    }
}
