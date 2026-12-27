package com.kotera.port.desktop

import com.kotera.port.core.proc.GameSession
import com.kotera.port.core.proc.StepOutcome
import com.kotera.port.core.proc.SystemStateCode
import com.kotera.port.core.vars.VariableStore
import com.kotera.port.render.jvm.ScreenAssembly
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.LocalDateTime

/**
 * 桌面 wgpu 存读档 E2E 调试入口（`--save-e2e=save|load`）。
 *
 * 两个进程各跑一次：
 *  - `save` 进程：用调试入口（RESETDATA / ADDCHARA 等价物 `store.resetData()` + `store.addCharacter(0)`
 *    + 写关键变量）构造可存档状态，清屏后直接调用 `SHOW_SHOP` 得到真实菜单画面，截图/文本/变量落盘，
 *    再调用 `saveManageSaveGame(slot, 0, note)` 走真实 `SAVEDATA`/`SAVEGLOBAL` 写入 `sav/saveNN.sav` 与
 *    `sav/global.sav`，之后校验落盘文件。
 *  - `load` 进程：新起 JVM + 新 GameSession，先 `systemOps.loadGlobal()`（真实游戏在启动 TITLE 流程里由
 *    LOADGLOBAL 触发），再 `systemOps.loadData(slot)`（与 LOADDATA 语句调用的宿主方法相同），
 *    `resumeSystem()` 推进事件链（EVENTLOAD…SHOW_SHOP），随后清屏重绘 `SHOW_SHOP`，与 `save` 进程的
 *    文本/变量/画面逐项比对。
 *
 * 全程不通过指令选择任何选项；仅调用调试入口与脚本函数。所有等待放在守护线程里并带超时，避免
 * `FORCEWAIT` 之类交互等待让测试进程挂死。
 */
internal fun runSaveE2E(
    session: GameSession,
    mode: String,
    slot: Int,
    note: String,
    columns: Int,
    screenW: Int,
    screenH: Int,
    densityDpi: Int,
    wgpu: Boolean,
    workDir: Path,
    gameRoot: Path,
): Int {
    val outDir = workDir.resolve("save-e2e")
    Files.createDirectories(outDir)
    val cfg = session.saveConfig
    val savDir = gameRoot.resolve("sav")
    val ops = session.runtime.execContext.systemOps
    println("[save-e2e] mode=$mode slot=$slot pid=${ProcessHandle.current().pid()} at=${LocalDateTime.now()}")
    println("[save-e2e] gameRoot=$gameRoot outDir=$outDir")
    println(
        "[save-e2e] saveConfig systemSaveInBinary=${cfg.systemSaveInBinary} zipSaveData=${cfg.zipSaveData} " +
            "useSaveFolder=${cfg.useSaveFolder} normalPath($slot)=${cfg.normalPath(slot)} globalPath=${cfg.globalPath()}",
    )
    if (ops == null) {
        println("[save-e2e] FAIL systemOps=null")
        Files.writeString(outDir.resolve("result-$mode.txt"), "FAIL systemOps=null\n")
        return 2
    }
    println("[save-e2e] systemOps=${ops::class.qualifiedName}")

    var wgpuHost: DesktopWgpuHost? = null
    val assembly = ScreenAssembly(
        session = session,
        columns = columns,
        screenW = screenW,
        screenH = screenH,
        densityDpi = densityDpi,
        referenceRender = !wgpu,
        ktx2Uploader = { handle, generation, bytes -> wgpuHost?.uploadKtx2(handle, generation, bytes) ?: false },
    )
    val wgpuW = assembly.layout.canvasWidthPx
    val wgpuH = screenH
    val window: DesktopWgpuWindow? = if (wgpu) {
        DesktopWgpuWindow(
            width = wgpuW,
            height = wgpuH,
            title = "kotera-save-e2e",
            callbacks = DesktopInputCallbacks(
                onTap = { x, y, button -> assembly.requestTap(x, y, button) },
                onPointer = { x, y -> assembly.requestPointer(x, y) },
                onText = { text -> assembly.requestText(text) },
                onScroll = { rows -> assembly.requestScroll(rows) },
            ),
            firDump = null,
        )
    } else {
        null
    }
    wgpuHost = window?.backend
    println("[save-e2e] wgpu=$wgpu window=${window != null} canvas=${wgpuW}x$wgpuH layoutW=${assembly.layout.canvasWidthPx}")

    var lastRgba: ByteArray? = null
    var lastW = 0
    var lastH = 0

    fun pumpFrames(iterations: Int) {
        repeat(iterations) {
            try {
                assembly.pump()
            } catch (e: Throwable) {
                println("[save-e2e][WARN] pump: ${e.javaClass.name}: ${e.message}")
            }
            window?.let { win ->
                try {
                    val ir = assembly.encodeFrameIr()
                    val ok = win.present(ir)
                    if (!ok) println("[save-e2e][WARN] present=false lastError=${win.lastError}")
                    val rgba = win.readRgba()
                    if (rgba.isNotEmpty()) {
                        lastRgba = rgba
                        lastW = win.surfaceWidth
                        lastH = win.surfaceHeight
                    }
                } catch (e: Throwable) {
                    println("[save-e2e][WARN] present: ${e.javaClass.name}: ${e.message}")
                }
            }
            Thread.sleep(16)
        }
    }

    fun consoleText(): String = session.console.tailText(600).joinToString("\n")

    fun shootFile(baseName: String): ByteArray? {
        val w = window
        val rgba = lastRgba
        if (w == null || rgba == null || lastW <= 0 || lastH <= 0) {
            println("[save-e2e] shoot($baseName): no wgpu frame (window=${w != null} rgba=${rgba?.size} ${lastW}x$lastH)")
            return null
        }
        val png = outDir.resolve("$baseName.png")
        writePng(png, rgba, lastW, lastH)
        Files.write(outDir.resolve("$baseName.rgba"), rgba)
        Files.writeString(outDir.resolve("$baseName.size"), "$lastW $lastH")
        val sha = sha256(rgba)
        println("[save-e2e] shot $baseName png=${Files.size(png)}B rgba=${rgba.size}B ${lastW}x$lastH rgbaSha256=$sha")
        return rgba
    }

    fun snapshotVars(store: VariableStore): List<String> {
        val out = ArrayList<String>()
        fun intVar(name: String, vararg idx: Long) {
            val label = "$name(${idx.joinToString(",")})"
            out += try {
                "$label=${store.readInt(name, longArrayOf(*idx))}"
            } catch (e: Throwable) {
                "$label=<ERR ${e.javaClass.simpleName}>"
            }
        }
        fun strVar(name: String, vararg idx: Long) {
            val label = "$name(${idx.joinToString(",")})"
            out += try {
                "$label=${store.readStr(name, longArrayOf(*idx)).replace("\n", "\\n")}"
            } catch (e: Throwable) {
                "$label=<ERR ${e.javaClass.simpleName}>"
            }
        }
        intVar("DAY", 0)
        intVar("MONEY", 0)
        intVar("MAIN_MAP", 0)
        for (k in 0L..5L) intVar("TIME", k)
        for (k in 0L..3L) intVar("FLAG", k)
        intVar("TFLAG", 0)
        intVar("默认初期位置", 0)
        intVar("RANDOM_CHARANUM", 0)
        intVar("SaveDataInTrain", 0)
        intVar("CFLAG", 0, 0)
        intVar("CFLAG", 0, 311)
        intVar("CFLAG", 0, 312)
        strVar("MAPNAME", 0)
        out += "CHARANUM=${store.characters.count}"
        return out
    }

    class WorkerProgress {
        @Volatile var phase: String = "init"
        @Volatile var steps: Int = 0
        @Volatile var globOk: Boolean? = null
        @Volatile var loadDataDone: Boolean = false
        @Volatile var error: String? = null
        @Volatile var timer: Thread? = null
    }

    class SaveGate {
        val lock = Object()
        @Volatile var ready: Boolean = false
        @Volatile var captureDone: Boolean = false
    }

    val gate = SaveGate()
    val prog = WorkerProgress()
    val stepLog = ArrayList<String>()
    val HARD_TIMEOUT_MS = 240_000L
    var saveCallsDone = false
    var callRets: List<String> = emptyList()
    val feedLog = ArrayList<String>()
    var lastFedGen = Long.MIN_VALUE

    // 调试驱动：仅对「任意键等待」(readAnyKey) 自动送一次空回车；取值等待 (INPUT/INPUTS) 只记录，不代选。
    fun feedWaitInput(tag: String): Boolean {
        val sink = session.inputSink
        if (!sink.isAwaiting) return false
        val gen = sink.waitGeneration
        if (gen == lastFedGen) return false
        val req = sink.awaiting
        if (req != null) {
            lastFedGen = gen
            val line = "[save-e2e][INPUT-WAIT] $tag value-wait gen=$gen type=${req.type} form=${req.form} " +
                "oneInput=${req.oneInput} hasDef=${req.hasDef} defInt=${req.defInt} defStr=${req.defStr} " +
                "timeLimit=${req.timeLimit} state=${session.runtime.systemState} phase=${prog.phase}"
            println(line)
            synchronized(feedLog) { feedLog += line }
            return false
        }
        if (!sink.awaitingAnyKey) return false
        lastFedGen = gen
        val ok = sink.submit("", false)
        val line = "[save-e2e][INPUT-AUTOFEED] $tag anykey gen=$gen submitOk=$ok " +
            "state=${session.runtime.systemState} phase=${prog.phase}"
        println(line)
        synchronized(feedLog) { feedLog += line }
        return ok
    }

    val worker = Thread({
        prog.timer = Thread {
            Thread.sleep(HARD_TIMEOUT_MS)
            println("[save-e2e][TIMEOUT] worker still alive after ${HARD_TIMEOUT_MS}ms phase=${prog.phase} steps=${prog.steps}")
            println("[save-e2e][TIMEOUT] stack:")
            workerStack().forEach { println("[save-e2e][TIMEOUT]   $it") }
            println("[save-e2e][TIMEOUT] console tail:\n" + runCatching { consoleText().lines().takeLast(15).joinToString("\n") }.getOrElse { "<$it>" })
            Files.writeString(outDir.resolve("result-$mode.txt"), "TIMEOUT phase=${prog.phase}\n")
            Runtime.getRuntime().halt(4)
        }.apply { isDaemon = true; name = "save-e2e-timer" }
        prog.timer?.start()
        try {
            // 真实启动流程在 TITLE.ERB:28 调 QOL_DB_INIT（SQL_CONNECT "TR_DB" 等）；
            // 本调试入口绕过 TITLE，故按同一调试口径补做该初始化（非选项输入）。
            prog.phase = "qol-db-init"
            val initRes = runCatching { session.runtime.callFunction("QOL_DB_INIT") }
            initRes.exceptionOrNull()?.let { e ->
                println(
                    "[save-e2e][ERROR] callFunction(QOL_DB_INIT): ${e.javaClass.name}: ${e.message}\n" +
                        e.stackTraceToString(),
                )
                prog.error = "QOL_DB_INIT: ${e.javaClass.name}: ${e.message}"
            }
            println("[save-e2e] callFunction(QOL_DB_INIT) -> ${initRes.getOrElse { -1L }} error=${initRes.exceptionOrNull()?.javaClass?.name}")
            if (mode == "save") {
                prog.phase = "construct-state"
                session.store.resetData()
                val pos0 = session.store.addCharacter(0L)
                // 按真实新游戏 EVENTS 顺序补齐初始化（全部是调试入口直接调游戏函数，不做任何选项输入）：
                //   EVENTFIRST(SYSTEM.ERB:8-30) → INIT_NG_OR_LOAD(159) → NEWGAME → ADD_ALL_CHARACTERS(NEWGAME.ERB:42,90)
                //   → NEWGAME_MAKE_INIT(NEWGAME_MAKE.ERB:15) ；住居初始化走 MAP_DEFAULTRESIDENT(0,0)
                //   （MAP_MANAGE.ERB:208-244，等价 SET_MAINHOME L167 的收尾，绕过 L104 的 INPUT）。
                fun step(name: String, args: LongArray = longArrayOf(), strArgs: Array<String> = emptyArray()) {
                    prog.phase = name
                    val r = runCatching {
                        if (args.isEmpty() && strArgs.isEmpty()) session.runtime.callFunction(name)
                        else session.runtime.callFunction(name, args, strArgs)
                    }
                    println(
                        "[save-e2e] callFunction($name ${args.contentToString()}) -> ${r.getOrElse { -1L }} " +
                            "charaNum=${session.store.characters.count} error=${r.exceptionOrNull()?.javaClass?.name}: ${r.exceptionOrNull()?.message}",
                    )
                    r.exceptionOrNull()?.let { e ->
                        println("[save-e2e][ERROR] $name: ${e.javaClass.name}: ${e.message}\n${e.stackTraceToString()}")
                        if (prog.error == null) prog.error = "$name: ${e.javaClass.name}: ${e.message}"
                    }
                }
                step("INIT_NG_OR_LOAD")
                step("ADD_ALL_CHARACTERS")
                step("NEWGAME_MAKE_INIT")
                // 补齐真实新游戏里被交互选项挡住的主干初始化（仍只调游戏脚本函数，不做任何选项输入）：
                //  - CHARA_VALIDATE(0)：NEWGAME_MAKE.ERB:838 在选完模式后对 MASTER 跑排他/生殖器初始化
                //    （ADD_ALL_CHARACTERS 的循环从 1 起，不覆盖 MASTER）。缺它则 SYSTEM.ERB:105-116 的
                //    EVENTLOAD #LATER 校验会把 MASTER 判成非法并"你的鸡鸡信息修正中..."。
                //  - ADD_EXTENDED_TRAITS_SET_ALL：NEWGAME.ERB:70 新游戏收尾调用；缺它则每次 EVENTLOAD 的
                //    #LATER(ADD_EXTENDED_TRAITS.ERB:5-7) 都与存档态不一致、补改 48 个角色的 EXTENDED_TRAITS_SET/TALENT。
                //  - VERSION_UP：NEWGAME_VERUP(NEWGAME.ERB:204-214) 调用；给 生活系统_存档版本 盖章
                //    (VERSION_UP.ERB:237-280)，缺它则每次读档都重跑生活系统迁移。
                step("CHARA_VALIDATE", longArrayOf(0L))
                step("ADD_EXTENDED_TRAITS_SET_ALL")
                // 版本与一次性提示旗标：真实新游戏在 NEWGAME.ERB:7 记 SAVESTR:本体バージョン(SAVESTR 索引 8，
                // DIM.ERH:7) 与 NEWGAME_VERUP(NEWGAME.ERB:204-214) 里 modding_version=NOW_VERSION(DIM.ERH:2,5)、
                // SETBIT FLAG:1000,3/4；KAISYONASI(VERSION_UP.ERB:285-299, 交互 ASK_YN) 补 bit1。
                // 不补这些：读档 EVENTLOAD(SYSTEM.ERB:74 VERSION_UP → KAISYONASI 的交互 ASK_YN；
                // L95-96 版本不符 → UPDATE_MAIN("init")) 会卡在真实游戏新手指引的交互上。
                session.store.writeStr("SAVESTR", longArrayOf(8), "4.981")
                session.store.writeInt("modding_version", longArrayOf(0), 20261116L)
                session.store.writeInt("FLAG", longArrayOf(1000), 2L or 8L or 16L)
                println(
                    "[save-e2e] versions: SAVESTR[8]=${session.store.readStr("SAVESTR", longArrayOf(8))} " +
                        "modding_version=${session.store.readInt("modding_version", longArrayOf(0))} " +
                        "FLAG:1000=${session.store.readInt("FLAG", longArrayOf(1000))}",
                )
                prog.phase = "home-init"
                // 绕过交互式「第一天限定：选择住的地点」(MAP_MANAGE.ERB:360, 由 ROOMSETTING L315 的
                // 私室候補>0 → 引っ越し初期位置設定 触发)：直接用默认家主函数固定 默认初期位置=P53仓库
                // (ROOMSETTING_0.ERB:256-258)，并让 ROOMSETTING 的三个条件(ゲーム開始処理中/默认初期位置/引っ越し)全部为否。
                step("DEFAULT_OWNER_0")
                session.store.writeInt("ゲーム開始処理中", longArrayOf(0), 0L)
                session.store.writeInt("引っ越し", longArrayOf(0), 0L)
                step("MAP_DEFAULTRESIDENT", longArrayOf(0L, 0L))
                step("VERSION_UP")
                println(
                    "[save-e2e] home: defaultStart=${session.store.readInt("默认初期位置", longArrayOf(0))} " +
                        "masterHome=${session.store.readInt("CFLAG", longArrayOf(0, 311))} " +
                        "sumikomi=${session.store.readInt("SUMIKOMI_ROOM", longArrayOf(0))} " +
                        "lifeSaveVer=${session.store.readInt("生活系统_存档版本", longArrayOf(0))}",
                )
                // 关键状态：日期/金钱/主地图/起床时间(6:30)/随机路人编号（住居变量由 MAP_DEFAULTRESIDENT 真实设置，不再手写）。
                session.store.writeInt("DAY", longArrayOf(0), 37L)
                session.store.writeInt("MONEY", longArrayOf(0), 12480L)
                session.store.writeInt("MAIN_MAP", longArrayOf(0), 0L)
                session.store.writeInt("TIME", longArrayOf(3), 390L)
                session.store.writeInt("RANDOM_CHARANUM", longArrayOf(0), 1L)
                println("[save-e2e] resetData + addCharacter(0) -> pos=$pos0 charaNum=${session.store.characters.count}")
                prog.phase = "show-shop"
                session.console.deleteLine(session.console.displayLineCount)
                session.console.clearHtmlIslands()
                val shopRes = runCatching { session.runtime.callFunction("SHOW_SHOP") }
                shopRes.exceptionOrNull()?.let { e ->
                    println(
                        "[save-e2e][ERROR] callFunction(SHOW_SHOP): ${e.javaClass.name}: ${e.message}\n" +
                            e.stackTraceToString(),
                    )
                    prog.error = "SHOW_SHOP: ${e.javaClass.name}: ${e.message}"
                }
                val rShop = shopRes.getOrElse { -1L }
                println("[save-e2e] callFunction(SHOW_SHOP) -> $rShop")
                // 让主线程先截 SHOW_SHOP 画面？不行：worker 正在跑；save 的 callFunction 之后主线程会截。
                // 这里继续尾段：延迟到主线程泵帧之后，由主线程调用保存不行（需要会话线程）。
                // 用锁让 worker 等主线程拍完“存档前画面”再继续保存。
                synchronized(gate.lock) {
                    gate.ready = true
                    gate.lock.notifyAll()
                    var waited = 0L
                    while (!gate.captureDone) {
                        gate.lock.wait(100)
                        waited += 100
                        if (waited > 120_000) break
                    }
                }
                if (!gate.captureDone) {
                    throw IllegalStateException("save pre-screenshot not completed")
                }
                prog.phase = "saveManageSaveGame"
                val noteArg = note.ifBlank { "DSE2E" }
                val ret = runCatching {
                    session.runtime.callFunction("saveManageSaveGame", longArrayOf(slot.toLong(), 0L), arrayOf(noteArg))
                }.getOrElse { e ->
                    println(
                        "[save-e2e][ERROR] callFunction(saveManageSaveGame): ${e.javaClass.name}: ${e.message}\n" +
                            e.stackTraceToString(),
                    )
                    prog.error = "saveManageSaveGame: ${e.javaClass.name}: ${e.message}"
                    -1L
                }
                callRets = listOf("saveManageSaveGame($slot,0,\"$noteArg\") -> $ret", "showShopRet=$rShop")
                saveCallsDone = true
            } else if (mode == "load") {
                prog.phase = "loadGlobal"
                prog.globOk = runCatching { ops.loadGlobal() }.getOrNull()
                prog.phase = "loadData"
                ops.loadData(slot)
                prog.loadDataDone = true
                prog.phase = "resume-system"
                while (prog.steps < 64) {
                    val st = session.runtime.systemState
                    if (st == SystemStateCode.Shop_CallShowShop || st == SystemStateCode.Shop_WaitInput) break
                    val step = session.runtime.resumeSystem()
                    prog.steps += 1
                    synchronized(stepLog) {
                        stepLog += "step#${prog.steps} outcome=${step.outcome} from=${step.from} to=${step.to} handler=${step.handler} called=${step.calledFunction} blocker=${step.blocker}"
                    }
                    if (step.outcome == StepOutcome.BLOCKED || step.outcome == StepOutcome.FAILED) break
                }
            } else {
                throw IllegalArgumentException("unknown save-e2e mode: $mode")
            }
        } catch (e: Throwable) {
            prog.error = e.stackTraceToString()
        } finally {
            prog.timer?.interrupt()
            prog.phase = "done"
        }
    }, "save-e2e-$mode")
    worker.isDaemon = true
    worker.start()

    if (mode == "save") {
        // 等 worker 走到 SHOW_SHOP 后（saveReady），主线程泵帧、截“存档前画面”，通知 worker 继续 SAVEDATA。
        val ready = synchronized(gate.lock) {
            var waited = 0L
            while (!gate.ready && worker.isAlive && waited < 240_000L) {
                feedWaitInput("save-pre-shot")
                gate.lock.wait(50)
                waited += 50
            }
            gate.ready
        }
        if (ready) {
            pumpFrames(4)
            val saveText = consoleText()
            Files.writeString(outDir.resolve("save-text.txt"), saveText)
            println("[save-e2e] ---- SAVE SCREEN TEXT (begin) ----\n$saveText\n[save-e2e] ---- SAVE SCREEN TEXT (end) ----")
            val vars = snapshotVars(session.store)
            Files.writeString(outDir.resolve("save-vars.txt"), vars.joinToString("\n"))
            println("[save-e2e] save vars:\n" + vars.joinToString("\n"))
            shootFile("save-screen")
            synchronized(gate.lock) {
                gate.captureDone = true
                gate.lock.notifyAll()
            }
        } else {
            println("[save-e2e] worker did not reach SHOW_SHOP capture point: phase=${prog.phase} error=${prog.error}")
            synchronized(gate.lock) {
                gate.captureDone = true
                gate.lock.notifyAll()
            }
        }
    }

    val joinDeadline = System.nanoTime() + 120_000_000_000L
    var fedAnyKey = 0
    while (worker.isAlive && System.nanoTime() < joinDeadline) {
        if (feedWaitInput(if (mode == "save") "save-post-shot" else "load-chain")) fedAnyKey += 1
        worker.join(50)
    }
    println("[save-e2e] input-drive done mode=$mode fedAnyKey=$fedAnyKey lastGen=$lastFedGen")
    Files.writeString(
        outDir.resolve("input-feed-$mode.txt"),
        synchronized(feedLog) { feedLog.joinToString("\n") } + "\n",
    )
    if (worker.isAlive) {
        println("[save-e2e][TIMEOUT] worker still alive: phase=${prog.phase} steps=${prog.steps}")
        workerStack().forEach { println("[save-e2e][TIMEOUT]   $it") }
        Files.writeString(outDir.resolve("result-$mode.txt"), "TIMEOUT phase=${prog.phase}\n")
        window?.close()
        return 4
    }

    try {
        if (mode == "save") {
            pumpFrames(3)
            val afterText = consoleText()
            Files.writeString(outDir.resolve("save-after-text.txt"), afterText)
            println("[save-e2e] ---- AFTER-SAVE CONSOLE TAIL ----\n" + afterText.lines().takeLast(12).joinToString("\n") + "\n[save-e2e] ---- END TAIL ----")
            val savePath = gameRoot.resolve(cfg.normalPath(slot))
            val globalPath = gameRoot.resolve(cfg.globalPath())
            val lines = ArrayList<String>()
            for (p in listOf(savePath, globalPath)) {
                if (!Files.isRegularFile(p)) {
                    lines += "ABSENT $p"
                    continue
                }
                val bytes = Files.readAllBytes(p)
                val headHex = bytes.take(24).joinToString(" ") { "%02x".format(it.toInt() and 0xff) }
                lines += "FILE $p bytes=${bytes.size} sha256=${sha256(bytes)} head24=$headHex mtime=${Files.getLastModifiedTime(p)}"
            }
            val savListing = listFiles(savDir).joinToString("\n") { f ->
                val b = Files.readAllBytes(f)
                "  ${f.fileName} bytes=${b.size} sha256=${sha256(b)} head8=${b.take(8).joinToString(" ") { "%02x".format(it.toInt() and 0xff) }}"
            }
            lines += "SAV_DIR listing:\n$savListing"
            Files.writeString(outDir.resolve("save-files.txt"), lines.joinToString("\n"))
            println("[save-e2e] ---- SAVE FILES ----\n" + lines.joinToString("\n") + "\n[save-e2e] ---- END SAVE FILES ----")
            val exists = Files.isRegularFile(savePath) && Files.size(savePath) > 0L
            val gExists = Files.isRegularFile(globalPath) && Files.size(globalPath) > 0L
            val savedMsg = afterText.contains("已存档$slot")
            val err = prog.error
            val ok = saveCallsDone && exists && gExists && savedMsg && err == null
            Files.writeString(
                outDir.resolve("result-save.txt"),
                "ok=$ok saveCallsDone=$saveCallsDone saveFileExists=$exists globalExists=$gExists consoleSavedMsg=$savedMsg error=$err\n" +
                    callRets.joinToString("\n") + "\n" + lines.joinToString("\n") + "\n",
            )
            println("[save-e2e] SAVE_RESULT=${if (ok) "OK" else "FAIL"} saveRet=${callRets.firstOrNull()} exists=$exists globalExists=$gExists consoleSavedMsg=$savedMsg error=$err")
            return if (ok) 0 else 1
        } else if (mode == "load") {
            pumpFrames(3)
            val stepsSnapshot = synchronized(stepLog) { stepLog.toList() }
            Files.writeString(outDir.resolve("load-steps.txt"), stepsSnapshot.joinToString("\n"))
            val stateAfterChain = session.runtime.systemState
            println("[save-e2e] load chain globOk=${prog.globOk} loadDataDone=${prog.loadDataDone} steps=${prog.steps} state=$stateAfterChain")
            println(stepsSnapshot.joinToString("\n"))
            val chainText = consoleText()
            Files.writeString(outDir.resolve("load-after-chain-text.txt"), chainText)
            println("[save-e2e] ---- LOAD CHAIN CONSOLE (tail 60) ----\n" + chainText.lines().takeLast(60).joinToString("\n") + "\n[save-e2e] ---- END LOAD CHAIN CONSOLE ----")
            val chainVars = snapshotVars(session.store)
            Files.writeString(outDir.resolve("load-after-chain-vars.txt"), chainVars.joinToString("\n"))
            // 全量状态对拍：刚读档完立刻把当前 store 重新存到诊断槽 90（与存档时同一 SaveData 编码路径），
            // 外部再解压 save01.sav 与 save90.sav 比对明文（比抽样 23 项变量强：整份 SAVEDATA 状态逐字节）。
            val resavePath = gameRoot.resolve(cfg.normalPath(90))
            val resaveRet = runCatching { ops.saveData(90, "DSE2E") }.getOrElse { e ->
                println("[save-e2e][ERROR] resave slot 90: ${e.javaClass.name}: ${e.message}\n${e.stackTraceToString()}")
                prog.error = prog.error ?: "resave: ${e.javaClass.name}: ${e.message}"
                null
            }
            val resaveExists = Files.isRegularFile(resavePath)
            val resaveInfo = "resaveSlot90: ret=$resaveRet exists=$resaveExists path=$resavePath bytes=${if (resaveExists) Files.size(resavePath) else -1L}"
            println("[save-e2e] $resaveInfo")
            Files.writeString(outDir.resolve("load-resave.txt"), resaveInfo + "\n")

            // 规范重绘：清屏 + 调试调用 SHOW_SHOP，和 save 进程“存档前画面”同口径比对。
            session.console.deleteLine(session.console.displayLineCount)
            session.console.clearHtmlIslands()
            val rShop = runCatching { session.runtime.callFunction("SHOW_SHOP") }.getOrElse { e ->
                println("[save-e2e][WARN] SHOW_SHOP after load failed: ${e.javaClass.name}: ${e.message}")
                -1L
            }
            println("[save-e2e] post-load callFunction(SHOW_SHOP) -> $rShop state=${session.runtime.systemState}")
            pumpFrames(4)
            val loadText = consoleText()
            Files.writeString(outDir.resolve("load-text.txt"), loadText)
            println("[save-e2e] ---- LOAD SCREEN TEXT (begin) ----\n$loadText\n[save-e2e] ---- LOAD SCREEN TEXT (end) ----")
            val loadVars = snapshotVars(session.store)
            Files.writeString(outDir.resolve("load-vars.txt"), loadVars.joinToString("\n"))
            println("[save-e2e] load vars:\n" + loadVars.joinToString("\n"))
            val rgba = shootFile("load-screen")

            val saveTextPath = outDir.resolve("save-text.txt")
            val saveVarsPath = outDir.resolve("save-vars.txt")
            val saveText = if (Files.isRegularFile(saveTextPath)) Files.readString(saveTextPath) else null
            val saveVars = if (Files.isRegularFile(saveVarsPath)) Files.readString(saveVarsPath) else null
            val textEqual = saveText != null && normalizeText(saveText) == normalizeText(loadText)
            val varsEqual = saveVars != null && comparableVars(saveVars) == comparableVars(loadVars.joinToString("\n"))
            val varsDiff = if (saveVars != null) {
                diffLines(saveVars.lines(), loadVars).take(30).joinToString("\n")
            } else {
                "<save-vars.txt absent>"
            }
            val pixel = compareRgba(outDir.resolve("save-screen.rgba"), outDir.resolve("save-screen.size"), rgba, lastW, lastH)
            val saveFilesNow = compareSaveFiles(gameRoot, cfg, slot, outDir)
            val blocked = stateAfterChain != SystemStateCode.Shop_CallShowShop && stateAfterChain != SystemStateCode.Shop_WaitInput
            val err = prog.error
            val ok = err == null && !blocked && textEqual && varsEqual
            val summary = buildString {
                appendLine("loadChain: globOk=${prog.globOk} loadDataDone=${prog.loadDataDone} steps=${prog.steps} state=$stateAfterChain showShopRet=$rShop")
                appendLine("error=$err")
                appendLine("textEqual=$textEqual (saveTextPathExists=${saveText != null})")
                appendLine("varsEqual=$varsEqual (excluded= RANDOM_CHARANUM: EVENTLOAD SYSTEM.ERB:85-94 读档时按行きずり重定；EVENTFIRST SYSTEM.ERB:19-24 新游戏设路人)")
                appendLine("varsDiff(first 30):\n$varsDiff")
                appendLine("pixels: $pixel")
                appendLine("saveFilesAfterLoad:\n$saveFilesNow")
                appendLine(resaveInfo)
                appendLine("LOAD_RESULT=${if (ok) "OK" else "FAIL"}")
            }
            Files.writeString(outDir.resolve("load-compare.txt"), summary)
            Files.writeString(outDir.resolve("result-load.txt"), summary)
            println("[save-e2e] ---- LOAD COMPARE ----\n$summary[save-e2e] ---- END LOAD COMPARE ----")
            return if (ok) 0 else 1
        } else {
            println("[save-e2e] unknown mode=$mode")
            return 2
        }
    } finally {
        runCatching { window?.close() }
        runCatching { session.close() }
    }
}

private fun workerStack(): List<String> =
    Thread.getAllStackTraces().entries.filter { it.key.name.startsWith("save-e2e") }.flatMap { (t, st) ->
        listOf("thread ${t.name} state=${t.state}") + st.take(12).map { "    at $it" }
    }

/**
 * 画面文本归一：去掉随机「温馨提示」行（每轮 SHOW_SHOP 从提示库随机抽一条，非存档状态）。
 */
private fun normalizeText(s: String): String =
    s.replace("\r\n", "\n").lines().filterNot { it.contains("温馨提示") }.joinToString("\n").trimEnd('\n')

/**
 * 变量抽查归一：去掉 RANDOM_CHARANUM。
 * 读侧 EVENTLOAD 每次按 SYSTEM.ERB:85-94 重新选「行きずり」路人写 RANDOM_CHARANUM（脚本设计），
 * 与存档里 EVENTFIRST(SYSTEM.ERB:19-24) 记的编号本就不要求相等。
 */
private fun comparableVars(s: String): String =
    s.replace("\r\n", "\n").lines().filterNot { it.startsWith("RANDOM_CHARANUM(") }.joinToString("\n").trim()

private fun diffLines(a: List<String>, b: List<String>): List<String> {
    val out = ArrayList<String>()
    val n = maxOf(a.size, b.size)
    for (i in 0 until n) {
        val x = a.getOrNull(i)
        val y = b.getOrNull(i)
        if (x != y) out += "line ${i + 1}: save=<$x> load=<$y>"
    }
    return out
}

private fun listFiles(dir: Path): List<Path> =
    if (!Files.isDirectory(dir)) emptyList() else Files.newDirectoryStream(dir).use { it.toList() }.sortedBy { it.fileName.toString() }

private fun sha256(b: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it.toInt() and 0xff) }

private fun compareRgba(saveRgbaPath: Path, saveSizePath: Path, loadRgba: ByteArray?, w: Int, h: Int): String {
    if (!Files.isRegularFile(saveRgbaPath) || !Files.isRegularFile(saveSizePath)) return "save screenshot absent"
    if (loadRgba == null) return "load screenshot absent"
    val saveRgba = Files.readAllBytes(saveRgbaPath)
    val saveDims = Files.readString(saveSizePath).trim().split(" ")
    val sw = saveDims.getOrNull(0)?.toIntOrNull() ?: -1
    val sh = saveDims.getOrNull(1)?.toIntOrNull() ?: -1
    if (sw != w || sh != h) return "dimension mismatch save=${sw}x$sh load=${w}x$h"
    if (saveRgba.size != loadRgba.size) return "rgba byte size mismatch save=${saveRgba.size} load=${loadRgba.size}"
    val shaSave = sha256(saveRgba)
    val shaLoad = sha256(loadRgba)
    var diffPixels = 0
    var maxDelta = 0
    var diffBytes = 0
    for (i in 0 until saveRgba.size step 4) {
        var pd = 0
        for (k in 0..3) {
            val d = kotlin.math.abs((saveRgba[i + k].toInt() and 0xff) - (loadRgba[i + k].toInt() and 0xff))
            if (d != 0) diffBytes += 1
            pd = maxOf(pd, d)
        }
        if (pd != 0) diffPixels += 1
        maxDelta = maxOf(maxDelta, pd)
    }
    val total = saveRgba.size / 4
    return "rgba sha256 equal=${shaSave == shaLoad} save=$shaSave load=$shaLoad " +
        "diffPixels=$diffPixels/$total (${"%.6f".format(diffPixels * 100.0 / total)}%) diffBytes=$diffBytes maxChannelDelta=$maxDelta"
}

private fun compareSaveFiles(gameRoot: Path, cfg: com.kotera.port.core.save.SaveConfig, slot: Int, outDir: Path): String {
    val sb = StringBuilder()
    val record = outDir.resolve("save-files.txt")
    val recorded = if (Files.isRegularFile(record)) Files.readString(record) else ""
    for (rel in listOf(cfg.normalPath(slot), cfg.globalPath())) {
        val p = gameRoot.resolve(rel)
        if (!Files.isRegularFile(p)) {
            sb.appendLine("  $rel ABSENT")
            continue
        }
        val b = Files.readAllBytes(p)
        val sha = sha256(b)
        val was = Regex("FILE .*[\\\\/]${Regex.escape(rel.replace('/', '\\'))} bytes=\\d+ sha256=([0-9a-f]{64})").find(recorded)?.groupValues?.get(1)
            ?: Regex("FILE .*[\\\\/]${Regex.escape(rel.replace('/', '/'))} bytes=\\d+ sha256=([0-9a-f]{64})").find(recorded)?.groupValues?.get(1)
            ?: if (recorded.contains("$rel bytes=")) recorded.lines().firstOrNull { it.contains("$rel ") }?.let { Regex("sha256=([0-9a-f]{64})").find(it)?.groupValues?.get(1) } else null
        sb.appendLine("  $rel bytes=${b.size} sha256=$sha loadUnchanged=${if (was != null) sha == was else "unknown(save-run record missing)"}")
    }
    return sb.toString().trimEnd()
}
