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
import com.eratw.port.core.proc.SessionIdentity
import com.eratw.port.core.proc.SessionRuntime
import com.eratw.port.core.proc.SessionUi
import com.eratw.port.core.proc.VmIntrospection
import com.eratw.port.render.ir.FrameIrDirtyConfig
import com.eratw.port.render.jvm.ScreenAssembly
import com.eratw.port.render.view.ScreenLayout
import com.eratw.port.sqlite.AndroidXSqliteDriver
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.security.MessageDigest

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
    // AWT 收尾：`System.exit` 会跑 AWT 的 shutdown hook 并等 EDT 退出；EDT 若仍停在原生
    // 调用里，进程会在打印 RESULT=OK 后永不退出（E2E_END EXIT=-1）。会话、窗口与 FFI
    // 已在 runDesktop 的 finally 里释放，这里刷完管道后直接 halt 终止 JVM，不再等钩子。
    try {
        Thread.sleep(EXIT_FLUSH_GRACE_MS)
    } catch (_: InterruptedException) {
    }
    System.out.flush()
    System.err.flush()
    Runtime.getRuntime().halt(code)
}

/** 收尾刷管道前的短暂等待（毫秒）：给已排队的 EDT dispose 一点时间，随后 halt 兜底退出。 */
private const val EXIT_FLUSH_GRACE_MS = 300L

/** FrameIR v5 脏矩形生产开关的环境变量名（`ERATW_FRAMEIR_V5=1`；与 `--frameir-v5` 取或）。 */
internal const val FRAMEIR_V5_ENV = "ERATW_FRAMEIR_V5"

internal data class CliArgs(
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
    /** 阶段 3：建 Win32 窗口，帧经进程内 C ABI 到 Rust wgpu（不再走 InkPainter 落屏）。 */
    val wgpu: Boolean = false,
    /** 非 null = 把窗口档**首帧 FrameIR 字节**落盘（真游戏现场的离线复算入口）。 */
    val firDump: String? = null,
    /** 非 null = 存读档 E2E 调试入口：`save` 构造状态并存盘，`load` 新会话读档并比对。 */
    val saveE2e: String? = null,
    val saveSlot: Int = 1,
    val saveNote: String = "DSE2E",
    /**
     * FrameIR v5（脏矩形）开关：`--frameir-v5` 或 `ERATW_FRAMEIR_V5=1`（两者取或）。
     * 只在帧泵路径（`--pump` / `--wgpu`）生效；缺省 false = v4 字节路径逐字节不变。
     */
    val frameIrV5: Boolean = false,
    val help: Boolean = false,
)

/** 开关判据：显式参数 `--frameir-v5` 或环境变量 `ERATW_FRAMEIR_V5=1`（两者取或）。 */
internal fun frameIrV5Requested(cliFlag: Boolean, envValue: String?): Boolean =
    cliFlag || envValue?.trim() == "1"

/** 由 CLI 开关与环境变量得到装配口用的 [FrameIrDirtyConfig]（关闭 = 原样 v4）。 */
internal fun frameIrDirtyConfig(cliFlag: Boolean, envValue: String?): FrameIrDirtyConfig =
    if (frameIrV5Requested(cliFlag, envValue)) {
        FrameIrDirtyConfig(enabled = true)
    } else {
        FrameIrDirtyConfig.DISABLED
    }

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
    val cli = fitWgpuCliToDisplay(parseArgs(args))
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
            projectRoot?.resolve("../../eratw-安卓移植计划/eratw-android/tools/erbcc/build/erbc-out/erbc.v1")?.normalize(),
            cwd.resolve("tools/erbcc/build/erbc-out/erbc.v1").normalize(),
        ),
    )
    val gameDir = resolveDir(
        explicit = cli.gameDir,
        envKey = "ERATW_GAMEDIR",
        propKey = "eratw.gameDir",
        candidates = listOfNotNull(
            projectRoot?.resolve("../../eratw-安卓移植计划/eraTW4.981-261116-EAGLOV3")?.normalize(),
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
    val (metadata, metaMs) = measureMs { BootMetadata.read(metaPath.toString()) }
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
    // 存读档 E2E（`--save-e2e=`）例外：systemOps 传 null → GameSession 走生产默认接线
    // （FileSystemOps(store, RootedSaveFileIo(gameRoot, rooted.fileOps), saveConfig)），存档落在
    // `--game-dir` 指定的隔离游戏根内，不进真实语料根。
    val saveE2eMode = cli.saveE2e
    val frameGate = cli.pump || saveE2eMode != null
    // 版面反推必须在会话装配**之前**：`CLIENTWIDTH()` / `CLIENTHEIGHT()` 的注入端是
    // GameSession 的 clientWidthPx / clientHeightPx，读数是装配期定下的（LIVE-REFLOW 之后
    // 由 resizeConsole 跟随，但桌面画布恒定不转屏）。不喂这两条，脚本读到出厂 760×461
    // ——TITLE.ERB:79 的 `xpos='{CLIENTWIDTH()-200}px'` 浮动 div（【欢落五子棋】按钮）
    // 就会落在屏幕中段而不是右上角。
    //
    // ScreenLayout.fixedColumns 是 (宽, 密度, 列数) 的**纯函数**，而 runPumpMode 里
    // ScreenAssembly 用同一组入参再算一次 —— 两处必然同值，故此处不传实例、只借用读数。
    val layout = if (cli.pump || saveE2eMode != null) {
        ScreenLayout.fixedColumns(cli.screenW, cli.densityDpi, CONSOLE_COLUMNS)
    } else {
        null
    }
    val pumpSaveRoot = if (cli.pump) workDir.resolve("save").toString() else null
    pumpSaveRoot?.let { Files.createDirectories(java.nio.file.Path.of(it)) }
    val (session, sessionMs) = measureMs {
        GameSession(
            sessionIdentity = SessionIdentity(
                gameRoot = gameDir,
                program = program,
                metadata = metadata,
                // 真窗口存档隔离到 workDir/save；与 RootedBuiltinHost 的 CHKDATA/默认 FileSystemOps 同根。
                saveRoot = pumpSaveRoot,
            ),
            sessionRuntime = SessionRuntime(
                randSeed = 20260226L,
                // pump/存读档 E2E 都走 GameSession 生产默认接线（RootedSaveFileIo(saveRoot)），
                // 不能再在装配后单独替换 systemOps 造成「SAVEDATA 写 workDir/save、CHKDATA 查语料根」。
                systemOps = if (cli.pump || saveE2eMode != null) null else NoSaveSystemOps,
                sqlDriver = sqlDriver,
            ),
            sessionUi = SessionUi(
                consoleWidth = CONSOLE_COLUMNS,
                frameGateEnabled = frameGate,
                // 设备像素两条 + 设备字号（折算比例的另一半）。缺省值 = 原版出厂窗口，
                // headless 路径逐字不变（layout == null 时原样吃缺省）。
                clientWidthPx = layout?.canvasWidthPx?.toLong() ?: BuiltinHost.DEFAULT_CLIENT_WIDTH,
                clientHeightPx = layout?.let { cli.screenH.toLong() } ?: BuiltinHost.DEFAULT_CLIENT_HEIGHT,
                deviceFontPixelSize = layout?.fontPixelSize ?: 0,
            ),
        )
    }
    println(
        "[desktop] GameSession assemble ms=$sessionMs " +
            "(systemOps=${if (cli.pump || saveE2eMode != null) "default(FileSystemOps)" else "NoSaveSystemOps"}, " +
            "saveRoot=${pumpSaveRoot ?: "<gameRoot>"}, frameGateEnabled=$frameGate, sqlDriver=bundled-jvm)",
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

    // ---- 8.0) 存读档 E2E 调试入口（save / load 两个独立进程）----
    if (saveE2eMode != null) {
        return runSaveE2E(
            session = session,
            mode = saveE2eMode,
            slot = cli.saveSlot,
            note = cli.saveNote,
            columns = CONSOLE_COLUMNS,
            screenW = cli.screenW,
            screenH = cli.screenH,
            densityDpi = cli.densityDpi,
            wgpu = cli.wgpu,
            workDir = workDir,
            gameRoot = gameDir,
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
 * 三种档：`--wgpu`（无 `--screenshot`）= 交互游玩窗口，窗口存活期间一直泵到关窗/终局/宽限；
 * `--wgpu --screenshot=` = 无人值守截图（就位后读回 PNG 即收）；无窗 `--screenshot=`/`--bench=`
 * 走参考 Raster 验收面。
 */
private fun runPumpMode(session: com.eratw.port.core.proc.GameSession, cli: CliArgs, workDir: Path): Int {
    println("[desktop] ===== ${if (cli.wgpu) "WGPU WINDOW" else "PUMP"} MODE =====")
    println(
        "[desktop] canvas=${cli.screenW}x${cli.screenH} columns=$CONSOLE_COLUMNS dpi=${cli.densityDpi} " +
            "screenshot=${cli.screenshot ?: "null"} pumpMs=${cli.pumpMs} interactive=${cli.wgpu && cli.screenshot == null}",
    )
    var wgpuHost: DesktopWgpuHost? = null
    val frameIrDirty = frameIrDirtyConfig(cli.frameIrV5, System.getenv(FRAMEIR_V5_ENV))
    println("[desktop] frameIr=${if (frameIrDirty.enabled) "v5(dirty)" else "v4"} (--frameir-v5=${cli.frameIrV5} $FRAMEIR_V5_ENV=${System.getenv(FRAMEIR_V5_ENV) ?: "null"})")
    val assembly = ScreenAssembly(
        session = session,
        columns = CONSOLE_COLUMNS,
        screenW = cli.screenW,
        screenH = cli.screenH,
        densityDpi = cli.densityDpi,
        // 产品路径（wgpu 窗口）不跑参考光栅：像素只由 Rust 核心产出。非 wgpu 的
        // `--screenshot` 仍是参考 Raster 的验收/预览面，必须保留 InkPainter/AwtGlyphRaster，
        // 否则 1×1 哨兵会落成假截图。
        referenceRender = !cli.wgpu,
        ktx2Uploader = { handle, generation, bytes ->
            wgpuHost?.uploadKtx2(handle, generation, bytes) ?: false
        },
        frameIrDirty = frameIrDirty,
    )
    println("[desktop] resourcesRoot=${assembly.resourcesRoot}")
    val shotPath = cli.screenshot?.let { raw ->
        val p = Paths.get(raw)
        if (p.isAbsolute) p else workDir.resolve(raw)
    }
    // 阶段 3：窗口档只建 Surface；帧由 ScreenAssembly → FrameIR v4 → C ABI → Rust wgpu。
    // 窗口/表面取**画布像素宽**（`ScreenLayout` 的列数反推结果），不是 `--screen` 的逻辑宽：
    // 桌面泵的 Raster 也是同一尺寸，两者不一致会让 FrameIR 的 x 坐标被 surface 裁掉。
    val wgpuW = assembly.layout.canvasWidthPx
    val wgpuH = cli.screenH
    val window = if (cli.wgpu) DesktopWgpuWindow(
        width = wgpuW,
        height = wgpuH,
        title = "eratw",
        callbacks = DesktopInputCallbacks(
            onTap = { x, y, button -> assembly.requestTap(x, y, button) },
            onPointer = { x, y -> assembly.requestPointer(x, y) },
            onPointerUp = { x, y -> assembly.requestPointerUp(x, y) },
            onPointerExit = { -> assembly.requestPointerExit() },
            onText = { text -> assembly.requestText(text) },
            onSkip = { text -> assembly.requestText(text, mesSkip = true) },
            onScroll = { rows -> assembly.requestScroll(rows) },
            onInputEdit = { -> assembly.markInputDirty() },
        ),
        firDump = cli.firDump?.let { raw ->
            val p = Paths.get(raw)
            if (p.isAbsolute) p else workDir.resolve(raw)
        },
    ) else null
    wgpuHost = window?.backend
    // 回显源：把窗口输入缓冲挂到装配体，等待输入时把缓冲 + 光标叠到帧底。
    window?.let { win -> assembly.attachHostInput(win.hostInput) }
    val host = DesktopHost(
        session = session,
        assembly = assembly,
        screenshot = if (window == null) shotPath else null,
        shotFrames = SHOT_FRAMES,
        timeoutMs = when {
            shotPath != null -> SHOT_TIMEOUT_MS
            // 交互游玩档：主机不设时限——窗口活多久由玩家（关窗）决定；防挂死用 --pump-ms 宽限。
            window != null -> 0L
            else -> PUMP_TIMEOUT_MS
        },
        autoAdvance = cli.advance,
        benchFrames = cli.bench,
        pumpMs = cli.pumpMs,
        presentFrame = window?.let { win ->
            { bytes ->
                if (shotPath != null) {
                    check(win.requestCapture()) { "请求抓帧失败: ${win.lastError}" }
                }
                check(win.present(bytes)) { "C ABI 呈现失败: ${win.lastError}" }
                // 淘汰回执：上一帧 touch 失败的独立纹理，清编码侧 sent/gidSent，下一帧整幅重传。
                win.lastStats()?.let { st ->
                    val n = st.missingTextureCount
                        .coerceIn(0L, ERATW_MISSING_TEXTURE_IDS_CAP.toLong()).toInt()
                    assembly.onWgpuUploadReceipt(
                        st.missingTextureIds.copyOf(n),
                        st.missingTextureIdsTruncated != 0L,
                    )
                }
                if (DesktopPerfProbe.ENABLED) win.backend.lastProbe() else null
            }
        },
        interactive = window != null && shotPath == null,
        windowClosed = window?.let { win -> { win.isClosed } },
    )
    val code = try {
        host.run()
    } finally {
        window?.let { win ->
            if (shotPath != null) {
                val rgba = win.readRgba()
                if (rgba.isNotEmpty()) writePng(shotPath, rgba, win.surfaceWidth, win.surfaceHeight)
            }
            win.close()
        }
    }
    val mode = if (shotPath != null) "screenshot" else "pump"
    println("[desktop] RESULT=${if (code == 0) "OK" else "FAIL"} mode=$mode")
    return code
}

/**
 * wgpu 窗口档把画布钳到显示器可用区内（避免「画布 2400×1350 > 实际窗口 1479×930」时
 * FrameIR 按 1:1 被表面裁掉下半屏：TITLE 的 34 行空行之后的标题/按钮全部落在裁掉区）。
 *
 * 只改画布逻辑尺寸 `--screen` 的缺省/超屏值；显示器能放下时逐值不变。
 * `--screen` 是**设备像素**；`maximumWindowBounds` 是 AWT 用户空间逻辑单位，必须乘当前
 * 显示缩放（Windows 175% 下 1463×914 逻辑 = 2560×1600 物理）再算可用区。
 */
internal fun fitWgpuCliToDisplay(cli: CliArgs): CliArgs {
    val bounds = if (!cli.wgpu) {
        null
    } else {
        runCatching {
            java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds
        }.getOrNull()
    }
    val fitted = if (bounds == null || bounds.width <= 0 || bounds.height <= 0) {
        cli
    } else {
        val uiScale = defaultUiScale()
        val physW = (bounds.width * uiScale).toInt().coerceAtLeast(1)
        val physH = (bounds.height * uiScale).toInt().coerceAtLeast(1)
        // 预留窗口边框 + 标题栏（Windows 10/11 外框约 16×39 逻辑像素）。
        val availW = (physW - (FRAME_MARGIN_W * uiScale).toInt()).coerceAtLeast(MIN_AVAIL_W)
        val availH = (physH - (FRAME_MARGIN_H * uiScale).toInt()).coerceAtLeast(MIN_AVAIL_H)
        val (scaleW, scaleH) = fitScreenSize(cli.screenW, cli.screenH, cli.densityDpi, availW, availH)
        if (scaleW == cli.screenW && scaleH == cli.screenH) {
            cli
        } else {
            val canvasW = ScreenLayout.fixedColumns(scaleW, cli.densityDpi, CONSOLE_COLUMNS).canvasWidthPx
            println(
                "[desktop] screen clamped to display bounds=${bounds.width}x${bounds.height} logical " +
                    "(${physW}x$physH phys @${"%.2f".format(uiScale)}x) avail=${availW}x$availH " +
                    "→ canvas=${canvasW}x$scaleH (requested ${cli.screenW}x${cli.screenH})",
            )
            cli.copy(screenW = scaleW, screenH = scaleH)
        }
    }
    return fitted
}

private const val FRAME_MARGIN_W = 24
private const val FRAME_MARGIN_H = 48
private const val MIN_AVAIL_W = 320
private const val MIN_AVAIL_H = 240
private const val MIN_SCREEN_W = 640
private const val MIN_SCREEN_H = 360
private const val SCREEN_STEP = 16

/**
 * 纯计算：给定可用区（设备像素），把 `--screen`（设备像素）缩到 `canvasWidthPx <= availW`
 * 且 `screenH <= availH`；放得下逐值返回原值。字号取整可能让画布宽反弹，按 16px 步进。
 */
internal fun fitScreenSize(
    screenW: Int,
    screenH: Int,
    densityDpi: Int,
    availW: Int,
    availH: Int,
): Pair<Int, Int> {
    var layout = ScreenLayout.fixedColumns(screenW, densityDpi, CONSOLE_COLUMNS)
    if (layout.canvasWidthPx <= availW && screenH <= availH) return screenW to screenH
    val scale = minOf(
        availW.toDouble() / layout.canvasWidthPx.toDouble(),
        availH.toDouble() / screenH.toDouble(),
    )
    var w = (screenW * scale).toInt().coerceAtLeast(MIN_SCREEN_W)
    var h = (screenH * scale).toInt().coerceAtLeast(MIN_SCREEN_H)
    layout = ScreenLayout.fixedColumns(w, densityDpi, CONSOLE_COLUMNS)
    while (layout.canvasWidthPx > availW && w > MIN_SCREEN_W) {
        w -= SCREEN_STEP
        layout = ScreenLayout.fixedColumns(w, densityDpi, CONSOLE_COLUMNS)
    }
    if (h > availH) h = availH
    return w to h
}

/** AWT 默认屏的用户空间 → 设备像素缩放（无图形环境或异常时回退 1×）。 */
internal fun defaultUiScale(): Double = runCatching {
    val gc = java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment()
        .defaultScreenDevice.defaultConfiguration
    val sx = gc.defaultTransform.scaleX
    if (sx > 0.0) sx else 1.0
}.getOrDefault(1.0)

private fun parseArgs(args: Array<String>): CliArgs = parseDesktopArgs(args)

/** [parseArgs] 的 internal 别名：桌面单测核 CLI 开关解析用（生产路径仍只经 [runDesktop] 调）。 */
internal fun parseDesktopArgs(args: Array<String>): CliArgs {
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
    var wgpu = false
    var firDump: String? = null
    var saveE2e: String? = null
    var saveSlot = 1
    var saveNote = "DSE2E"
    var frameIrV5 = false
    var help = false
    var i = 0
    while (i < args.size) {
        val a = args[i]
        when {
            a == "--help" || a == "-h" -> help = true
            a == "--wgpu" -> { wgpu = true; pump = true }
            a == "--frameir-v5" -> frameIrV5 = true
            a == "--pump" -> pump = true
            a.startsWith("--fir-dump=") -> firDump = a.substringAfter('=')
            a == "--fir-dump" -> { i++; firDump = args.getOrNull(i) }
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
            a.startsWith("--save-e2e=") -> saveE2e = a.substringAfter('=')
            a == "--save-e2e" -> { i++; saveE2e = args.getOrNull(i) }
            a.startsWith("--save-slot=") -> saveSlot = a.substringAfter('=').toIntOrNull() ?: 1
            a == "--save-slot" -> { i++; saveSlot = args.getOrNull(i)?.toIntOrNull() ?: 1 }
            a.startsWith("--save-note=") -> saveNote = a.substringAfter('=')
            a == "--save-note" -> { i++; saveNote = args.getOrNull(i) ?: "DSE2E" }
            else -> println("[desktop][WARN] 未知参数忽略：$a")
        }
        i++
    }
    return CliArgs(
        erbcDir = erbc, gameDir = game, workDir = work, turns = turns, input = input,
        renderEvents = renderEvents, pump = pump, screenshot = screenshot,
        screenW = screenW, screenH = screenH, densityDpi = densityDpi,
        advance = advance, bench = bench, pumpMs = pumpMs, wgpu = wgpu,
        firDump = firDump, saveE2e = saveE2e, saveSlot = saveSlot, saveNote = saveNote,
        frameIrV5 = frameIrV5, help = help,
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

/** 取本次 run 已执行步数（反射面收口在 [VmIntrospection]；只读，不改 core-vm）。 */
private fun vmExecutedSteps(session: GameSession): Long? =
    VmIntrospection.executedStepsOf(session.runtime)

private fun consoleTail(session: GameSession, n: Int): List<String> = runCatching {
    session.console.tailText(n)
}.getOrDefault(emptyList())

private fun printUsage() {
    println(
        """
        Usage: gradlew :desktop:run [--args="--erbc-dir=<dir> --game-dir=<dir> --work=<dir> --turns=1 --input=<text> --render-events=<path>"]
        帧泵模式：--pump [--pump-ms=15000]
        wgpu 窗口档（阶段 3）：--wgpu（同 --pump，帧经进程内 C ABI 到 Rust 核心，无 stdin 管道）
        截图模式（无人值守）：--screenshot=shot.png [--screen=2400x1350] [--dpi=160]
                            [--advance=3]（开局自动按回车次数） [--bench=200]（整屏重绘压测）
        P4-3 取证：--wgpu --screenshot=shot.png --fir-dump=frame.fir
                  （窗口档首帧 FrameIR 落盘，可用 `eratw-desktop --fir frame.fir --offscreen --shot x.png` 离线复算）
        FrameIR v5 脏帧（默认关，仍产 v4）：--frameir-v5 或环境变量 ERATW_FRAMEIR_V5=1（两者取或）
        或 -Pdesktop.erbcDir=... -Pdesktop.gameDir=... -Pdesktop.xmx=3g
        环境变量：ERATW_ERBC_DIR / ERATW_GAMEDIR
        缺省候选路径相对 eratw.projectRoot（eratw-android/）解析；SQLite 写盘进临时 work/sql；
        渲染事件默认写 <work>/render-events.jsonl（headless 事件捕获，无像素）。
        不带 --pump 时行为与 DS-2 headless 闭环逐行一致。
        """.trimIndent()
    )
}
