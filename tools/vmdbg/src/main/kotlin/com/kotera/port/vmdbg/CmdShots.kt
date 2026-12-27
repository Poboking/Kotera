package com.kotera.port.vmdbg

import com.kotera.port.render.jvm.ScreenAssembly
import com.kotera.port.render.sprite.Raster
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale

/**
 * `shots --plan <file> --out <dir>`：**一次装配、逐页出图**（SCREENSHOT-SWEEP 的批量腿）。
 *
 * 与 `call --shot` 的区别只有一处：会话只装一次（402 MB 产物约 9 s），后续每页只做
 * 「清屏 → 注入 → 调用 → 泵帧 → 落盘」。实测主菜单页 219 ms、标题页 12.2 s（8M 步脚本）。
 *
 * 计划文件（UTF-8，一行一页；`;;` 分段，段内 `key=value`）：
 * ```
 * # 注释行
 * SYSTEM_TITLE
 * SHOW_SHOP_BODY ;; sets=DAY=37;MONEY=12480 ;; addchara=0 ;; name=main-menu
 * ```
 *
 * 支持的段键：
 * - `sets`：与 `call --sets` 同语法（分号分隔 `NAME[i,j]=V`，逐项走 CmdSet 公开写单点）；
 * - `addchara`：逗号分隔的角色号，逐号走 `VariableStore.addCharacter`（与 ERB ADDCHARA 同实现）；
 * - `name`：输出文件名 slug（缺省 = 函数名小写）。
 *
 * 口径：
 * - 每页先 `deleteLine(全部)` + `clearHtmlIslands()` 清屏，避免上一页残留；
 * - 调用异常**不中断**整批：记 status 后继续下一页（页面需要的状态缺失时正是这样暴露的）；
 * - 每页产出 `<idx>-<slug>.png` + `.txt`（控制台尾 400 行）+ `.json`（status/steps/buttons）；
 * - 出图与 `call --shot` 同一份 ScreenAssembly（与 :desktop / uipreview 同链）。
 */
object CmdShots {

    fun run(a: Args, out: PrintStream): Int {
        val (planPath, outDir) = resolvePaths(a)
        if (!Files.isRegularFile(planPath)) throw CliError("--plan 不是文件: " + planPath)
        val entries = parsePlan(Files.readAllLines(planPath))
        if (entries.isEmpty()) throw CliError("计划文件里没有条目: " + planPath)
        Files.createDirectories(outDir)
        val (w, h) = parseScreen(a.valueOr("--screen", "2400x1080"))
        val columns = a.value("--columns")?.toIntOrNull() ?: Shot.DEFAULT_COLUMNS
        val dpi = a.value("--dpi")?.toIntOrNull() ?: Shot.DEFAULT_DPI
        out.println("shots: plan=" + planPath + " entries=" + entries.size + " out=" + outDir)
        val t0 = System.nanoTime()
        val sink = PlanInputSink()
        val assembled = Assembler.assemble(a, sinkOverride = sink, out = out)
        out.println("shots: assembled ms=" + ((System.nanoTime() - t0) / NS_PER_MS))
        Shot.runPrelude(assembled, a, out)
        a.value("--load-slot")?.toIntOrNull()?.let { slot ->
            val ops = assembled.session.runtime.execContext.systemOps
            val err = runCatching { ops?.loadData(slot) }.exceptionOrNull()
            val st = if (err == null) "PASS" else "FAIL " + err.message
            out.println("load-slot=" + slot + " status=" + st)
        }
        a.value("--seed")?.takeIf { it.isNotBlank() }?.let { raw ->
            val code = CmdSnap.restore(assembled, Path.of(raw).toAbsolutePath().normalize(), out)
            out.println("seed=" + raw + " restore=" + code)
        }
        val assembly = ScreenAssembly(
            session = assembled.session,
            columns = columns,
            screenW = w,
            screenH = h,
            densityDpi = dpi,
            wallMs = 0L,
        )
        var ok = 0
        var failed = 0
        try {
            entries.forEachIndexed { index, e ->
                val tEntry = System.nanoTime()
                val status = runOne(assembled, assembly, sink, e, out)
                val entryMs = (System.nanoTime() - tEntry) / NS_PER_MS
                val base = String.format(Locale.ROOT, "%03d", index + 1) + "-" + (e.slug ?: e.fn.lowercase())
                val raster = lastRaster
                if (raster == null) {
                    failed++
                    out.println("shot[" + (index + 1) + "] " + e.fn + " status=" + status + " png=none")
                } else {
                    val tIo = System.nanoTime()
                    val meta = PageMeta(outDir, base, e.fn, status, a.value("--png-encoder"))
                    writePage(assembled, assembly, raster, meta)
                    lastIoMs = (System.nanoTime() - tIo) / NS_PER_MS
                    ok++
                    out.println(
                        "shot[" + (index + 1) + "] " + e.fn + " status=" + status +
                            " png=" + base + ".png " + raster.width + "x" + raster.height + " ms=" + entryMs +
                            " call=" + lastCallMs + " pump=" + lastPumpMs + " io=" + lastIoMs,
                    )
                }
            }
        } finally {
            runCatching { assembly.close() }
            PngOut.close()
        }
        out.println("shots: done ok=" + ok + " failed=" + failed + " out=" + outDir)
        return if (failed == 0) 0 else 1
    }


    /** 校验并解析 `--plan` / `--out`（两条错误合并在这里，run 的 throw 预算留给后续校验）。 */
    private fun resolvePaths(a: Args): Pair<Path, Path> {
        val planRaw = a.value("--plan") ?: throw CliError("用法: shots --plan <文件> --out <目录>")
        val outRaw = a.value("--out") ?: throw CliError("shots 需要 --out <目录>")
        return Path.of(planRaw).toAbsolutePath().normalize() to Path.of(outRaw).toAbsolutePath().normalize()
    }

    /** 最近一帧（每页重置；null = 该页没有脏帧）。 */
    private var lastRaster: Raster? = null

    /** 上一页的分段耗时（ms）：调用 / 泵帧 / 落盘（PNG+文本+JSON）。 */
    private var lastCallMs = 0L
    private var lastPumpMs = 0L
    private var lastIoMs = 0L

    /** 一页：清屏 → 注入 → 调用 → 泵帧；返回状态串（PASS / CODEEE / ERROR 等）。 */
    private fun runOne(
        assembled: Assembler.Assembled,
        assembly: ScreenAssembly,
        sink: PlanInputSink,
        e: Entry,
        out: PrintStream,
    ): String {
        lastRaster = null
        clearScreen(assembled)
        sink.feed(e.inputs)
        applySets(assembled, e.sets, out)
        e.addChara.forEach { no -> runCatching { assembled.session.store.addCharacter(no) } }
        val meta = assembled.metadata.functions.firstOrNull { it.key == e.fn.uppercase() }
        if (meta == null) return "NOT_FOUND"
        val tCall = System.nanoTime()
        val error = runCatching { assembled.session.runtime.callFunction(meta.key) }.exceptionOrNull()
        lastCallMs = (System.nanoTime() - tCall) / NS_PER_MS
        if (error != null && error !is PlanInputExhausted) {
            out.println("  error=" + error.javaClass.simpleName + ": " + error.message)
        }
        var raster: Raster? = null
        val tPump = System.nanoTime()
        repeat(Shot.PUMP_FRAMES) {
            val r = runCatching { assembly.pump() }.getOrNull()
            if (r != null) raster = r
        }
        lastPumpMs = (System.nanoTime() - tPump) / NS_PER_MS
        lastRaster = raster
        return when (error) {
            null -> "PASS"
            is PlanInputExhausted -> "AWAIT"
            else -> Status.classify(error)
        }
    }

    private fun clearScreen(assembled: Assembler.Assembled) {
        val console = assembled.session.console
        runCatching {
            console.deleteLine(console.displayLineCount)
            console.clearHtmlIslands()
        }
    }

    /** `sets` 逐项走 CmdSet 公开写单点；失败行只在真正失败时打出来（成功不刷屏）。 */
    private fun applySets(assembled: Assembler.Assembled, sets: List<String>, out: PrintStream) {
        sets.forEach { expr ->
            val eq = expr.indexOf('=')
            if (eq <= 0) return@forEach
            val sink = ByteArrayOutputStream()
            val quiet = PrintStream(sink, true, Charsets.UTF_8)
            val (name, idx) = CmdSet.parseLhs(expr.substring(0, eq).trim())
            val code = CmdSet.apply(
                assembled, Args.parse(emptyList()), "set", name, idx, expr.substring(eq + 1).trim(), quiet,
            )
            if (code != 0) out.println("  set-failed: " + expr + " :: " + sink.toString(Charsets.UTF_8).trim())
        }
    }

    /** 一页的落盘坐标（把 7 个形参收成一个值对象，避免 LongParameterList）。 */
    private data class PageMeta(
        val outDir: Path,
        val base: String,
        val fn: String,
        val status: String,
        val encoder: String?,
    )

    private fun writePage(
        assembled: Assembler.Assembled,
        assembly: ScreenAssembly,
        raster: Raster,
        meta: PageMeta,
    ) {
        PngOut.write(raster, meta.outDir.resolve(meta.base + ".png"), meta.encoder)
        Files.writeString(meta.outDir.resolve(meta.base + ".txt"), consoleText(assembled))
        Files.writeString(
            meta.outDir.resolve(meta.base + ".json"),
            "{\"fn\":\"" + meta.fn + "\",\"status\":\"" + meta.status + "\"," +
                "\"steps\":" + (StepReader.executedSteps(assembled.session.runtime) ?: -1L) + "," +
                "\"buttons\":" + assembly.screen.buttons.all().size + "}",
        )
    }

    private fun consoleText(assembled: Assembler.Assembled): String =
        runCatching { assembled.session.console.tailText(CONSOLE_TAIL_LINES).joinToString("\n") }.getOrDefault("")


    private fun parseScreen(raw: String): Pair<Int, Int> {
        val parts = raw.lowercase().split('x')
        if (parts.size != 2) throw CliError("--screen 要 WxH 形式（如 2400x1080），实到: " + raw)
        val w = parts[0].trim().toIntOrNull()
        val h = parts[1].trim().toIntOrNull()
        val ok = w != null && h != null && w >= 1 && h >= 1
        if (!ok) throw CliError("--screen 宽高必须是正整数: " + raw)
        return requireNotNull(w) to requireNotNull(h)
    }

    /** 控制台文本快照行数（给设计逐字看，不是渲染输入）。 */
    private const val CONSOLE_TAIL_LINES = 400

    private const val NS_PER_MS = 1_000_000L

    /** 计划行 → 条目。 */
    data class Entry(
        val fn: String,
        val sets: List<String> = emptyList(),
        val addChara: List<Long> = emptyList(),
        val inputs: List<String> = emptyList(),
        val slug: String? = null,
    )

    fun parsePlan(lines: List<String>): List<Entry> = lines.mapNotNull { raw ->
        val line = raw.trim()
        if (line.isEmpty() || line.startsWith("#")) return@mapNotNull null
        val segs = line.split(";;").map { it.trim() }
        val fn = segs.first()
        if (fn.isEmpty()) return@mapNotNull null
        var sets: List<String> = emptyList()
        var add: List<Long> = emptyList()
        var inputs: List<String> = emptyList()
        var slug: String? = null
        segs.drop(1).forEach { seg ->
            val eq = seg.indexOf('=')
            if (eq <= 0) return@forEach
            val k = seg.substring(0, eq).trim()
            val v = seg.substring(eq + 1).trim()
            when (k) {
                "sets" -> sets = v.split(';').map { it.trim() }.filter { it.isNotEmpty() }
                "addchara" -> add = v.split(',').mapNotNull { it.trim().toLongOrNull() }
                "inputs" -> inputs = v.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                "name" -> slug = v
            }
        }
        Entry(fn, sets, add, inputs, slug)
    }
}
