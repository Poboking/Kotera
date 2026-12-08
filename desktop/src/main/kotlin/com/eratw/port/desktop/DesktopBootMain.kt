package com.eratw.port.desktop

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.eratw.port.core.host.InputRequest
import com.eratw.port.core.host.InputRequest.InputType
import com.eratw.port.core.loader.BootMetadata
import com.eratw.port.core.loader.LoadStageMark
import com.eratw.port.core.loader.MappedErbc
import com.eratw.port.core.loader.ProgramLoader
import com.eratw.port.core.fn.BuiltinHost
import com.eratw.port.core.proc.GameSession
import com.eratw.port.core.proc.NoSaveSystemOps
import com.eratw.port.render.jvm.ScreenAssembly
import com.eratw.port.render.view.ScreenLayout
import com.eratw.port.sqlite.AndroidXSqliteDriver
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.security.MessageDigest
import kotlin.system.exitProcess

/**
 * DS-2 桌面宿主最小闭环入口。
 *
 * 同一份 erbc.v1 四件套 → core-vm 既有装载链（[ProgramLoader] / [BootMetadata] /
 * StmtOffsetSidecar 由 loadMapped 内部消费）→ [GameSession] → boot(BEGIN TITLE)
 * → 至少一个回合（inputSink.submit 推进）→ stdout 可核对读数。
 *
 * 本类只做「宿主接线 + 读数」，不重造任何 erbc 解析；manifest.txt 仅由桌面侧读取做
 * 版本/字节/SHA 交叉核对（core-vm 运行时不读 manifest，见 CONTRACT-DESKTOP-0.md §2.1）。
 *
 * SQLite：TITLE 链 `@SYSTEM_TITLE → QOL_DB_INIT → GRAPH_DB_INIT` 会真实执行 SQL，
 * 故桌面侧接 [:sqlite-adapter] 的 [AndroidXSqliteDriver] + sqlite-bundled-jvm（与 vmdbg
 * 同一适配器/同一 SQLite 引擎）；读根 = 游戏根（只读 seed），写根 = 临时沙箱 sql/，
 * 游戏语料一个字节都不动。
 *
 * 本棒无窗口、无渲染（DS-3）。
 */
fun main(args: Array<String>) {
    val code = try {
        runDesktop(args)
    } catch (t: Throwable) {
        println("[desktop][FATAL] ${t.javaClass.name}: ${t.message}")
        t.printStackTrace()
        2
    }
    exitProcess(code)
}

private data class CliArgs(
    val erbcDir: String? = null,
    val gameDir: String? = null,
    val workDir: String? = null,
    val turns: Int = 1,
    val input: String? = null,
    val renderEvents: String? = null,
    /** 帧泵模式（`ScreenAssembly` 全链路；不建窗口）。无此开关 = 原 headless 闭环，逐行不变。 */
    val pump: Boolean = false,
    /** 非 null = 把最后一帧落成 PNG 到该路径（无人值守核对用）。 */
    val screenshot: String? = null,
    /** 画布宽（像素）。 */
    val screenW: Int = 2400,
    /** 画布高（像素）。 */
    val screenH: Int = 1350,
    /** 显示密度（只进字号反推的 18dp 兜底）。 */
    val densityDpi: Int = 160,
    /** 截图/基准模式下自动按回车次数（游戏开局有若干等待点）。 */
    val advance: Int = 0,
    /** >0 = 就位后强制整屏重绘 N 次并报 p95（D-2 性能判据）。 */
    val bench: Int = 0,
    /** >0 = 帧泵最多跑 N 毫秒自动收摊（防脚本挂死）。 */
    val pumpMs: Long = 0,
    val help: Boolean = false,
)

private data class ManifestArtifact(val rel: String, val bytes: Long, val sha256: String)

private data class ManifestInfo(
    val manifestFormat: String?,
    val formatVersion: String?,
    val containerMagic: String?,
    val containerVersion: String?,
    val buildMode: String?,
    val artifactsCount: String?,
    val sourceFiles: String?,
    val programInstructions: String?,
    val programStatements: String?,
    val programFunctions: String?,
    val programStrings: String?,
    val programConstants: String?,
    val programExpressions: String?,
    val programGlobalSlots: String?,
    val programEntryFunction: String?,
    val artifacts: List<ManifestArtifact>,
)

private fun runDesktop(args: Array<String>): Int {
    val cli = parseArgs(args)
    if (cli.help) {
        printUsage()
        return 0
    }

    val projectRoot = System.getProperty("eratw.projectRoot")?.let { Paths.get(it) }
    val cwd = Paths.get("").toAbsolutePath()

    val erbcDir = resolveDir(
        explicit = cli.erbcDir,
        envKey = "ERATW_ERBC_DIR",
        propKey = "eratw.erbcDir",
        candidates = listOfNotNull(
            projectRoot?.resolve("tools/erbcc/build/erbc-out/erbc.v1")?.normalize(),
            projectRoot?.resolve("../../tools/erbcc/build/erbc-out/erbc.v1")?.normalize(),
            cwd.resolve("tools/erbcc/build/erbc-out/erbc.v1").normalize(),
        ),
    )
    val gameDir = resolveDir(
        explicit = cli.gameDir,
        envKey = "ERATW_GAMEDIR",
        propKey = "eratw.gameDir",
        candidates = listOfNotNull(
            projectRoot?.resolve("../eraTW4.981-261116-EAGLOV3")?.normalize(),
            projectRoot?.resolve("../eraTW4.981-261116-EAGLOV3")?.normalize(),
            cwd.resolve("eraTW4.981-261116-EAGLOV3").normalize(),
        ),
    )

    if (erbcDir == null || gameDir == null) {
        println("[desktop][ERROR] 未能解析 erbcDir / gameDir。")
        printUsage()
        return 2
    }

    val erbcPath = erbcDir.resolve("program.erbc")
    val metaPath = erbcDir.resolve("program.meta")
    val idxPath = erbcDir.resolve("program.stmt.idx")
    val manifestPath = erbcDir.resolve("manifest.txt")

    val missing = listOf(erbcPath, metaPath, idxPath, manifestPath).filter { !Files.exists(it) }
    if (missing.isNotEmpty()) {
        println("[desktop][ERROR] erbc.v1 四件套缺失：")
        missing.forEach { println("[desktop]   missing: $it") }
        return 2
    }
    if (!Files.isDirectory(gameDir) ||
        (!Files.isDirectory(gameDir.resolve("CSV")) && !Files.isDirectory(gameDir.resolve("ERB")))
    ) {
        println("[desktop][ERROR] gameDir 不像游戏根（缺 CSV/ERB）：$gameDir")
        return 2
    }

    println("===== ERATW DESKTOP MINIMAL CLOSED LOOP (DS-2) =====")
    println("[desktop] java.version=${System.getProperty("java.version")} " +
        "java.vm=${System.getProperty("java.vm.name")} maxHeapMiB=${Runtime.getRuntime().maxMemory() / 1024 / 1024}")
    println("[desktop] erbcDir=$erbcDir")
    println("[desktop] gameDir=$gameDir")
    println("[desktop] projectRoot=$projectRoot")

    // ---- 1) 装载件数与字节（运行时 core-vm 实际消费的三件 + 桌面侧报告用 manifest）----
    println("[desktop] -- artifact inventory (runtime consumed by core-vm) --")
    val runtimeFiles = listOf("program.erbc", "program.meta", "program.stmt.idx")
    runtimeFiles.forEach { name ->
        val p = erbcDir.resolve(name)
        println("[desktop] artifact runtime file=$name bytes=${Files.size(p)} exists=${Files.exists(p)}")
    }
    println("[desktop] artifact report-only file=manifest.txt bytes=${Files.size(manifestPath)} " +
        "(core-vm runtime does NOT read it; desktop reads for cross-check)")
    println("[desktop] runtimeLoadedArtifactCount=${runtimeFiles.size} (erbc + meta + stmt.idx)")

    // ---- 2) manifest.txt 解析（桌面侧报告/核对，不是 erbc 解析）----
    val manifest = parseManifest(manifestPath)
    if (manifest == null) {
        println("[desktop][ERROR] manifest.txt 解析失败：$manifestPath")
        return 2
    }
    println("[desktop] -- manifest.txt header --")
    println("[desktop] manifest manifest-format=${manifest.manifestFormat} format-version=${manifest.formatVersion} " +
        "container-magic=${manifest.containerMagic} container-version=${manifest.containerVersion} " +
        "build-mode=${manifest.buildMode} artifacts=${manifest.artifactsCount} source-files=${manifest.sourceFiles}")
    println("[desktop] manifest program instructions=${manifest.programInstructions} statements=${manifest.programStatements} " +
        "functions=${manifest.programFunctions} strings=${manifest.programStrings} constants=${manifest.programConstants} " +
        "expressions=${manifest.programExpressions} global-slots=${manifest.programGlobalSlots} entry-function=${manifest.programEntryFunction}")

    println("[desktop] -- manifest artifact byte/sha cross-check --")
    var allArtifactMatch = true
    manifest.artifacts.forEach { a ->
        val base = a.rel.substringAfterLast('/')
        val p = erbcDir.resolve(base)
        if (!Files.exists(p)) {
            println("[desktop] manifest-check artifact=$base MISSING diskFile=$p")
            allArtifactMatch = false
            return@forEach
        }
        val diskBytes = Files.size(p)
        val diskSha = sha256(p)
        val bytesMatch = diskBytes == a.bytes
        val shaMatch = diskSha.equals(a.sha256, ignoreCase = true)
        if (!bytesMatch || !shaMatch) allArtifactMatch = false
        println("[desktop] manifest-check artifact=$base manifestBytes=${a.bytes} diskBytes=$diskBytes " +
            "bytesMatch=$bytesMatch manifestSha256=${a.sha256.take(16)}… diskSha256=${diskSha.take(16)}… shaMatch=$shaMatch")
    }
    println("[desktop] manifest artifactCount=${manifest.artifacts.size} allBytesAndShaMatch=$allArtifactMatch")

    // ---- 3) erbc 容器头版本（经 core-vm MappedErbc，不手造解析）----
    var headerVersion: Int? = null
    MappedErbc.open(erbcPath).use { mapped ->
        headerVersion = mapped.header.version
        println("[desktop] erbc container header via core-vm MappedErbc: version=${mapped.header.version} " +
            "flags=${mapped.header.flags} sectionCount=${mapped.header.sectionCount}")
    }
    val containerVersionMatch = manifest.containerVersion?.toIntOrNull() == headerVersion
    println("[desktop] version-crosscheck container: manifest.container-version=${manifest.containerVersion} " +
        "erbc.header.version=$headerVersion match=$containerVersionMatch")

    // ---- 4) 预检 estimateHeap（core-vm 同一条判据，先开 erbc 校验段布局）----
    val (estimate, preMs) = measureMs { ProgramLoader.estimateHeap(erbcPath, metaPath) }
    println("[desktop] precheck ProgramLoader.estimateHeap ms=$preMs " +
        "artifactBytes=${estimate.artifactBytes} metaBytes=${estimate.metaBytes} instructions=${estimate.instructionCount} " +
        "requiredMiB=${estimate.requiredMiB} maxMemoryMiB=${estimate.maxMemoryMiB} sufficient=${estimate.sufficient}")

    // ---- 5) 装载 loadMapped（既有链路；StmtOffsetSidecar 在内部消费）----
    val stageLast = longArrayOf(System.nanoTime())
    val stageMs = LinkedHashMap<String, Long>()
    val mark = LoadStageMark { stage ->
        val now = System.nanoTime()
        stageMs[stage] = (now - stageLast[0]) / 1_000_000L
        stageLast[0] = now
    }
    val (program, loadMs) = measureMs {
        ProgramLoader.loadMapped(erbcPath, mark = mark)
    }
    println("[desktop] loadMapped total ms=$loadMs (compat=false flatStatements=true)")
    stageMs.forEach { (stage, ms) -> println("[desktop] load-stage $stage ms=$ms") }
    val instrMatch = program.instructionCount.toString() == manifest.programInstructions
    println("[desktop] loaded program.instructionCount=${program.instructionCount} " +
        "manifest.instructions=${manifest.programInstructions} match=$instrMatch")

    // ---- 6) BootMetadata 侧车 ----
    val (metadata, metaMs) = measureMs { BootMetadata.read(metaPath) }
    println("[desktop] BootMetadata.read ms=$metaMs functions=${metadata.functions.size} " +
        "labels=${metadata.labels.size} engineTag=${metadata.engineTag} " +
        "programSha256=${metadata.programSha256?.take(16) ?: "null"}")
    val metaFirstLine = Files.lines(metaPath).findFirst().orElse("")
    println("[desktop] program.meta first line (self-reported; hard validation done by BootMetadata.read): $metaFirstLine")

    // ---- 7) SQLite 驱动（真实引擎；写盘只进临时沙箱，游戏语料只读）----
    val workDir = resolveWorkDir(cli.workDir)
    val sqlDir = workDir.resolve("sql")
    Files.createDirectories(sqlDir)
    val (sqlDriver, sqlMs) = measureMs {
        AndroidXSqliteDriver(BundledSQLiteDriver(), gameDir, sqlDir)
    }
    println("[desktop] sqlite driver=AndroidXSqliteDriver(bundled-jvm) createMs=$sqlMs " +
        "seedRoot=$gameDir writeRoot=$sqlDir (corpus read-only; writes only into sqlDir)")

    // ---- 8) 装配 GameSession（纯 JVM 宿主；systemOps 用 core-vm 自带 NoSaveSystemOps）----
    // 帧泵模式要「一屏一帧」（泵线程是帧读者，与 app 生产装配同口径）；headless 闭环保持原值。
    val frameGate = cli.pump
    // 版面反推必须在会话装配**之前**：`CLIENTWIDTH()` / `CLIENTHEIGHT()` 的注入端是
    // GameSession 的 clientWidthPx / clientHeightPx，读数是装配期定下的（LIVE-REFLOW 之后
    // 由 resizeConsole 跟随，但桌面画布恒定不转屏）。不喂这两条，脚本读到出厂 760×461
    // ——TITLE.ERB:79 的 `xpos='{CLIENTWIDTH()-200}px'` 浮动 div（【欢落五子棋】按钮）
    // 就会落在屏幕中段而不是右上角。
    //
    // ScreenLayout.fixedColumns 是 (宽, 密度, 列数) 的**纯函数**，而 runPumpMode 里
    // ScreenAssembly 用同一组入参再算一次 —— 两处必然同值，故此处不传实例、只借用读数。
    val layout = if (cli.pump) {
        ScreenLayout.fixedColumns(cli.screenW, cli.densityDpi, CONSOLE_COLUMNS)
    } else {
        null
    }
    val (session, sessionMs) = measureMs {
        GameSession(
            gameRoot = gameDir,
            program = program,
            metadata = metadata,
            consoleWidth = CONSOLE_COLUMNS,
            randSeed = 20260226L,
            systemOps = NoSaveSystemOps,
            frameGateEnabled = frameGate,
            sqlDriver = sqlDriver,
            // 设备像素两条 + 设备字号（折算比例的另一半）。缺省值 = 原版出厂窗口，
            // headless 路径逐字不变（layout == null 时原样吃缺省）。
            clientWidthPx = layout?.canvasWidthPx?.toLong() ?: BuiltinHost.DEFAULT_CLIENT_WIDTH,
            clientHeightPx = layout?.let { cli.screenH.toLong() } ?: BuiltinHost.DEFAULT_CLIENT_HEIGHT,
            deviceFontPixelSize = layout?.fontPixelSize ?: 0,
        )
    }
    println(
        "[desktop] GameSession assemble ms=$sessionMs " +
            "(systemOps=NoSaveSystemOps, frameGateEnabled=$frameGate, sqlDriver=bundled-jvm)",
    )
    layout?.let {
        val scriptFont = session.scriptFontPixelSize
        println(
            "[desktop] script-screen wired host: clientWidthPx=${it.canvasWidthPx} " +
                "clientHeightPx=${cli.screenH} deviceFontPixelSize=${it.fontPixelSize} " +
                "scriptFontPx=$scriptFont " +
                "⇒ CLIENTWIDTH()=${session.screenState.scriptWidthPx(scriptFont)} " +
                "CLIENTHEIGHT()=${session.screenState.scriptHeightPx(scriptFont)} (script px)",
        )
    }

    // ---- 8.1) 帧泵分支（D-2 剩余物）：装配 ScreenAssembly，走帧泵 + 可选落 PNG ----
    if (cli.pump) {
        return runPumpMode(session, cli, workDir)
    }

    // ---- 8.5) DS-3 headless 渲染事件记录：与 Android 同一注入点装 GraphicsSink ----
    val renderEventsPath = cli.renderEvents?.let { Paths.get(it) }
        ?: workDir.resolve("render-events.jsonl")
    Files.createDirectories(renderEventsPath.parent)
    val renderRecorder = RenderEventRecorder(renderEventsPath, erbcDir, gameDir)
    // 关键：session.runtime.execContext.graphics 是 public var，setter 同步 aux 的
    // GRAPHICS_SINK_SLOT；Android 侧 GameHost.installGraphics（GameHost.kt:2383）正是同一赋值。
    session.runtime.execContext.graphics = RecordingGraphicsSink(renderRecorder)
    val consolePoller = ConsoleFramePoller(session, renderRecorder)
    println("[desktop] render recorder installed: RecordingGraphicsSink -> " +
        "session.runtime.execContext.graphics (same injection point as Android GameHost.kt:2383); " +
        "eventsFile=$renderEventsPath (headless capture, NO pixels/window)")

    // ---- 9) boot：BEGIN TITLE，脚本线程跑到首个输入等待点 ----
    renderRecorder.phase = "boot"
    consolePoller.start()
    val pump = ScriptPump(session)
    try {
    val bootStart = System.nanoTime()
    pump.start()
    val bootReachedWait = waitForAwait(session, BOOT_TIMEOUT_MS) { pump.terminal != null }
    val bootMs = (System.nanoTime() - bootStart) / 1_000_000L
    val sink = session.inputSink
    println("[desktop] -- BOOT result --")
    println("[desktop] boot ms=$bootMs reachedInputWait=$bootReachedWait terminal=${pump.terminal} " +
        "systemState=${session.runtime.systemState} currentFunction=${session.runtime.currentFunctionKey()} " +
        "consoleLines=${session.console.displayLineCount}")
    val bootReq = sink.awaiting
    println("[desktop] boot awaiting request=${bootReq?.let { "${it.type} form=${it.form} hasDef=${it.hasDef} defInt=${it.defInt} defStr=${it.defStr}" } ?: "null"} " +
        "awaitingAnyKey=${sink.awaitingAnyKey} pendingCount=${sink.pendingCount}")
    pump.firstReturnedStep?.let {
        println("[desktop] boot firstReturnedStep outcome=${it.outcome} handler=${it.handler} " +
            "from=${it.from} to=${it.to} calledFunction=${it.calledFunction} blocker=${it.blocker?.tuple()}")
    }
    consoleTail(session, 12).forEach { println("[desktop] boot console| $it") }

    val bootOk = pump.terminal == null && bootReachedWait
    if (!bootOk) {
        println("[desktop] RESULT=FAIL bootOk=false (terminal=${pump.terminal}, reachedInputWait=$bootReachedWait)")
        return 1
    }

    // ---- 10) 至少一个回合：submit 输入，以「输入被 VM 消费」为回合推进判据 ----
    var turnsOk = true
    val turnCount = cli.turns.coerceIn(1, 5)
    renderRecorder.phase = "turn"
    repeat(turnCount) { idx ->
        val seqBefore = sink.lastConsumedSeq
        val linesBefore = session.console.displayLineCount
        val req = sink.awaiting
        val submitText = chooseSubmit(req, cli.input)
        val turnStart = System.nanoTime()
        val submitted = sink.submit(submitText, false)
        val consumed = waitForConsumed(session, seqBefore, TURN_CONSUME_TIMEOUT_MS) { pump.terminal != null }
        // 消费后给控制台一点发布时间，再采回合后读数（不阻塞等下一个等待点：开场初始化可能很长）。
        Thread.sleep(SETTLE_MS)
        val turnMs = (System.nanoTime() - turnStart) / 1_000_000L
        val seqAfter = sink.lastConsumedSeq
        val linesAfter = session.console.displayLineCount
        val vmSteps = vmExecutedSteps(session)
        val seqDelta = seqAfter - seqBefore
        val lineDelta = linesAfter - linesBefore
        val reachedNextWait = sink.isAwaiting && sink.pendingCount == 0
        if (seqDelta <= 0) turnsOk = false
        println("[desktop] -- TURN#${idx + 1} result --")
        println("[desktop] turn#${idx + 1} submit='$submitText' submitted=$submitted consumed=$consumed " +
            "reachedNextWait=$reachedNextWait ms=$turnMs seqConsumedDelta=$seqDelta consoleLinesDelta=$lineDelta " +
            "vmExecutedSteps=$vmSteps (注：VM.executedSteps 仅在 run 正常出口写，脚本停在输入等待点时可能为 0；" +
            "回合可观测指标以 seqConsumedDelta/consoleLinesDelta/turnMs/lastStep 为准)")
        println("[desktop] turn#${idx + 1} systemState=${session.runtime.systemState} " +
            "currentFunction=${session.runtime.currentFunctionKey()} terminal=${pump.terminal}")
        pump.lastStep?.let {
            println("[desktop] turn#${idx + 1} lastStep outcome=${it.outcome} handler=${it.handler} " +
                "from=${it.from} to=${it.to} calledFunction=${it.calledFunction} blocker=${it.blocker?.tuple()}")
        }
        consoleTail(session, 12).forEach { println("[desktop] turn#${idx + 1} console| $it") }
    }

    val resultOk = bootOk && turnsOk
    println("[desktop] RESULT=${if (resultOk) "OK" else "FAIL"} bootOk=$bootOk turnOk=$turnsOk " +
        "bootReachedInputWait=$bootReachedWait turnCount=$turnCount")

    return if (resultOk) 0 else 1
    } finally {
        consolePoller.stop()
        renderRecorder.phase = "done"
        renderRecorder.close()
        renderRecorder.printSummary()
        runCatching { session.close() }
        pump.join(2000)
    }
}

private const val BOOT_TIMEOUT_MS = 300_000L
private const val TURN_CONSUME_TIMEOUT_MS = 180_000L
private const val SETTLE_MS = 2_000L

/** 折行宽（半角格）：core 侧 `consoleWidth` 与 render 侧 `clientWidth` 必须同值。 */
private const val CONSOLE_COLUMNS = 199

/** 缺省画布宽（像素）：2380 = 199 列 × 23px 字号下的整幅宽度（与 Android 侧同量级）。 */
private const val DEFAULT_SCREEN_W = 2400

/** 缺省画布高（像素）。 */
private const val DEFAULT_SCREEN_H = 1350

/** 缺省密度（dpi）：160 = 1dp = 1px，只进 `ScreenLayout.fixedColumns` 的 18dp 兜底。 */
private const val DEFAULT_DENSITY_DPI = 160

/** 截图模式最少帧数（首帧可能是空屏，多泵几帧拿到稳定画面）。 */
private const val SHOT_FRAMES = 3

/** 截图模式超时（TITLE 链含 DB 初始化，留足）。 */
private const val SHOT_TIMEOUT_MS = 600_000L

/** 帧泵超时：只防「脚本挂死但泵还在转」的无限等待。 */
private const val PUMP_TIMEOUT_MS = 86_400_000L

/**
 * 帧泵模式（`CONTRACT-DESKTOP-1` D-2 剩余物）。
 *
 * 装配 [ScreenAssembly]（会话 → 一帧 Raster 的全链路，与 `:tools:uipreview` 共用同一份），
 * 交给 [DesktopHost]：VM 线程跑会话循环，泵线程按 16 ms 节拍取帧。
 *
 * **不建窗口** —— 窗口与呈现归 `eratw-render` crate（`CONTRACT-RENDER-WGPU-1` §6，R5a 落地）。
 * 本模式只给人位值守核对：`--screenshot=` 落 PNG，`--bench=` 出 p95。
 */
private fun runPumpMode(session: com.eratw.port.core.proc.GameSession, cli: CliArgs, workDir: Path): Int {
    println("[desktop] ===== PUMP MODE (no window) =====")
    println(
        "[desktop] canvas=${cli.screenW}x${cli.screenH} columns=$CONSOLE_COLUMNS dpi=${cli.densityDpi} " +
            "screenshot=${cli.screenshot ?: "null"} pumpMs=${cli.pumpMs}",
    )
    val assembly = ScreenAssembly(
        session = session,
        columns = CONSOLE_COLUMNS,
        screenW = cli.screenW,
        screenH = cli.screenH,
        densityDpi = cli.densityDpi,
    )
    val shotPath = cli.screenshot?.let { raw ->
        val p = Paths.get(raw)
        if (p.isAbsolute) p else workDir.resolve(raw)
    }
    val host = DesktopHost(
        session = session,
        assembly = assembly,
        screenshot = shotPath,
        shotFrames = SHOT_FRAMES,
        timeoutMs = if (shotPath != null) SHOT_TIMEOUT_MS else PUMP_TIMEOUT_MS,
        autoAdvance = cli.advance,
        benchFrames = cli.bench,
        pumpMs = cli.pumpMs,
    )
    val code = host.run()
    val mode = if (shotPath != null) "screenshot" else "pump"
    println("[desktop] RESULT=${if (code == 0) "OK" else "FAIL"} mode=$mode")
    return code
}

private fun parseArgs(args: Array<String>): CliArgs {
    var erbc: String? = null
    var game: String? = null
    var work: String? = null
    var turns = 1
    var input: String? = null
    var renderEvents: String? = null
    var pump = false
    var screenshot: String? = null
    var screenW = DEFAULT_SCREEN_W
    var screenH = DEFAULT_SCREEN_H
    var densityDpi = DEFAULT_DENSITY_DPI
    var advance = 0
    var bench = 0
    var pumpMs = 0L
    var help = false
    var i = 0
    while (i < args.size) {
        val a = args[i]
        when {
            a == "--help" || a == "-h" -> help = true
            a == "--pump" -> pump = true
            a.startsWith("--screenshot=") -> { screenshot = a.substringAfter('='); pump = true }
            a == "--screenshot" -> { i++; screenshot = args.getOrNull(i); pump = true }
            a.startsWith("--screen=") -> {
                val (w, h) = parseSize(a.substringAfter('='))
                if (w > 0 && h > 0) { screenW = w; screenH = h }
            }
            a == "--screen" -> {
                i++
                val (w, h) = parseSize(args.getOrNull(i) ?: "")
                if (w > 0 && h > 0) { screenW = w; screenH = h }
            }
            a.startsWith("--dpi=") -> densityDpi = a.substringAfter('=').toIntOrNull() ?: DEFAULT_DENSITY_DPI
            a == "--dpi" -> { i++; densityDpi = args.getOrNull(i)?.toIntOrNull() ?: DEFAULT_DENSITY_DPI }
            a.startsWith("--advance=") -> advance = a.substringAfter('=').toIntOrNull() ?: 0
            a == "--advance" -> { i++; advance = args.getOrNull(i)?.toIntOrNull() ?: 0 }
            a.startsWith("--bench=") -> bench = a.substringAfter('=').toIntOrNull() ?: 0
            a == "--bench" -> { i++; bench = args.getOrNull(i)?.toIntOrNull() ?: 0 }
            a.startsWith("--pump-ms=") -> { pumpMs = a.substringAfter('=').toLongOrNull() ?: 0L; pump = true }
            a == "--pump-ms" -> {
                i++
                pumpMs = args.getOrNull(i)?.toLongOrNull() ?: 0L
                pump = true
            }
            a.startsWith("--erbc-dir=") -> erbc = a.substringAfter('=')
            a == "--erbc-dir" -> { i++; erbc = args.getOrNull(i) }
            a.startsWith("--game-dir=") -> game = a.substringAfter('=')
            a == "--game-dir" -> { i++; game = args.getOrNull(i) }
            a.startsWith("--work=") -> work = a.substringAfter('=')
            a == "--work" -> { i++; work = args.getOrNull(i) }
            a.startsWith("--turns=") -> turns = a.substringAfter('=').toIntOrNull() ?: 1
            a == "--turns" -> { i++; turns = args.getOrNull(i)?.toIntOrNull() ?: 1 }
            a.startsWith("--input=") -> input = a.substringAfter('=')
            a == "--input" -> { i++; input = args.getOrNull(i) }
            a.startsWith("--render-events=") -> renderEvents = a.substringAfter('=')
            a == "--render-events" -> { i++; renderEvents = args.getOrNull(i) }
            else -> println("[desktop][WARN] 未知参数忽略：$a")
        }
        i++
    }
    return CliArgs(
        erbcDir = erbc, gameDir = game, workDir = work, turns = turns, input = input,
        renderEvents = renderEvents, pump = pump, screenshot = screenshot,
        screenW = screenW, screenH = screenH, densityDpi = densityDpi,
        advance = advance, bench = bench, pumpMs = pumpMs, help = help,
    )
}

/** 解析 `宽x高`（也接受 `*` 与 `,` 分隔）。非法返回 (0, 0)。 */
private fun parseSize(raw: String): Pair<Int, Int> {
    val parts = raw.lowercase().split('x', '*', ',')
    if (parts.size != 2) return 0 to 0
    return (parts[0].trim().toIntOrNull() ?: 0) to (parts[1].trim().toIntOrNull() ?: 0)
}

private fun resolveDir(
    explicit: String?,
    envKey: String,
    propKey: String,
    candidates: List<Path>,
): Path? {
    val raw = explicit?.takeIf { it.isNotBlank() }
        ?: System.getenv(envKey)?.takeIf { it.isNotBlank() }
        ?: System.getProperty(propKey)?.takeIf { it.isNotBlank() }
    if (raw != null) {
        val p = Paths.get(raw)
        if (Files.isDirectory(p)) return p
        println("[desktop][WARN] 指定目录不存在：$p（继续尝试候选路径）")
    }
    return candidates.firstOrNull { Files.isDirectory(it) }
}

private fun resolveWorkDir(explicit: String?): Path {
    val dir = if (!explicit.isNullOrBlank()) {
        Paths.get(explicit)
    } else {
        Paths.get(System.getProperty("java.io.tmpdir"), "eratw-desktop")
    }.toAbsolutePath().normalize()
    Files.createDirectories(dir)
    return dir
}

private fun parseManifest(path: Path): ManifestInfo? {
    return try {
        val lines = Files.readAllLines(path, Charsets.UTF_8)
        fun field(prefix: String): String? =
            lines.firstOrNull { it.startsWith(prefix) }?.substringAfter(prefix)?.trim()
        val artifacts = lines.mapNotNull { line ->
            val m = ARTIFACT_REGEX.matchEntire(line.trim()) ?: return@mapNotNull null
            ManifestArtifact(rel = m.groupValues[1], bytes = m.groupValues[2].toLong(), sha256 = m.groupValues[3])
        }
        ManifestInfo(
            manifestFormat = field("manifest-format"),
            formatVersion = field("format-version"),
            containerMagic = field("container-magic"),
            containerVersion = field("container-version"),
            buildMode = field("build-mode"),
            artifactsCount = field("artifacts"),
            sourceFiles = field("source-files"),
            programInstructions = field("program instructions"),
            programStatements = field("program statements"),
            programFunctions = field("program functions"),
            programStrings = field("program strings"),
            programConstants = field("program constants"),
            programExpressions = field("program expressions"),
            programGlobalSlots = field("program global-slots"),
            programEntryFunction = field("program entry-function"),
            artifacts = artifacts,
        )
    } catch (t: Throwable) {
        println("[desktop][WARN] manifest.txt 读取/解析异常：${t.javaClass.simpleName}: ${t.message}")
        null
    }
}

private val ARTIFACT_REGEX = Regex("""^artifact\s+(\S+)\s+(\d+)\s+([0-9a-fA-F]{64})\s*$""")

private fun sha256(path: Path): String {
    val md = MessageDigest.getInstance("SHA-256")
    Files.newInputStream(path).use { input ->
        val buf = ByteArray(1 shl 20)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            md.update(buf, 0, n)
        }
    }
    return md.digest().joinToString("") { "%02x".format(it) }
}

private inline fun <T> measureMs(block: () -> T): Pair<T, Long> {
    val start = System.nanoTime()
    val value = block()
    return value to (System.nanoTime() - start) / 1_000_000L
}

private fun waitForAwait(session: GameSession, timeoutMs: Long, terminal: () -> Boolean): Boolean {
    val sink = session.inputSink
    val deadline = System.nanoTime() + timeoutMs * 1_000_000L
    while (System.nanoTime() < deadline) {
        if (terminal()) return false
        if (sink.isAwaiting && sink.pendingCount == 0) return true
        Thread.sleep(100)
    }
    return false
}

/** 等本次 submit 被 VM 消费（lastConsumedSeq 增长）或脚本终局；不要求回到下一等待点。 */
private fun waitForConsumed(session: GameSession, seqBefore: Long, timeoutMs: Long, terminal: () -> Boolean): Boolean {
    val sink = session.inputSink
    val deadline = System.nanoTime() + timeoutMs * 1_000_000L
    while (System.nanoTime() < deadline) {
        if (terminal()) return true
        if (sink.lastConsumedSeq > seqBefore) return true
        Thread.sleep(50)
    }
    return false
}

private fun chooseSubmit(req: InputRequest?, forced: String?): String {
    if (forced != null) return forced
    if (req == null) return ""
    return when (req.type) {
        InputType.INT -> if (req.hasDef) req.defInt.toString() else "0"
        InputType.STR -> if (req.hasDef) req.defStr else ""
    }
}

/** 反射读 ProcessRuntime.vm.executedSteps（core-vm 未公开 getter；只读，不改 core-vm）。 */
private fun vmExecutedSteps(session: GameSession): Long? = try {
    val rt = session.runtime
    val vmField = rt.javaClass.getDeclaredField("vm").apply { isAccessible = true }
    val vm = vmField.get(rt) ?: return null
    val getter = vm.javaClass.getMethod("getExecutedSteps")
    (getter.invoke(vm) as? Number)?.toLong()
} catch (t: Throwable) {
    null
}

private fun consoleTail(session: GameSession, n: Int): List<String> = runCatching {
    session.console.tailText(n)
}.getOrDefault(emptyList())

private fun printUsage() {
    println(
        """
        Usage: gradlew :desktop:run [--args="--erbc-dir=<dir> --game-dir=<dir> --work=<dir> --turns=1 --input=<text> --render-events=<path>"]
        帧泵模式（D-2 剩余物，不建窗口）：--pump [--pump-ms=15000]
        截图模式（无人值守）：--screenshot=shot.png [--screen=2400x1350] [--dpi=160]
                            [--advance=3]（开局自动按回车次数） [--bench=200]（整屏重绘压测）
        窗口与呈现归 eratw-render crate（CONTRACT-RENDER-WGPU-1 §6，R5a 落地）；本 CLI 不出窗口。
        或 -Pdesktop.erbcDir=... -Pdesktop.gameDir=... -Pdesktop.xmx=3g
        环境变量：ERATW_ERBC_DIR / ERATW_GAMEDIR
        缺省候选路径相对 eratw.projectRoot（eratw-android/）解析；SQLite 写盘进临时 work/sql；
        渲染事件默认写 <work>/render-events.jsonl（headless 事件捕获，无像素）。
        不带 --pump 时行为与 DS-2 headless 闭环逐行一致。
        """.trimIndent()
    )
}
