package com.kotera.port.desktop

import com.kotera.port.core.host.CbgLayerSnapshot
import com.kotera.port.core.host.GraphicsSink
import com.kotera.port.core.proc.GameSession
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * DS-3 headless 渲染事件记录器。
 *
 * 本类**不产生任何像素、不开窗口**：它把 core-vm 真实渲染调用缝上的每次调用序列化成
 * JSONL 事件落盘，供人独立核对。事件有两个来源，均来自 core-vm 真实运行路径：
 *
 * 1. [RecordingGraphicsSink] —— 实现 core-vm 纯 JVM 接口 [GraphicsSink]（GRAPH_* 语句的
 *    宿主缝），由桌面主程序经 `session.runtime.execContext.graphics = ...` 注入，与 Android
 *    侧 `GameHost.installGraphics`（app/.../GameHost.kt:2383）是**同一个注入点**。
 *    每次调用记录方法名、参数摘要、调用方 core-vm 类/方法/行号（栈回溯）与线程。
 * 2. [ConsoleFramePoller] —— 补充来源：TITLE/回合的正文与 HTML 形状/按钮实际走
 *    `LineBufferConsoleSink`（ConsoleSink 缝在 ProcessRuntime 是 private，桌面无法替换，
 *    见 DS-3 契约缺口），故用只读轮询 `session.console.tailText/displayLineCount` 在帧变化时
 *    记一条 `console-frame` 快照。它是**轮询快照**，不是逐调用 sink，事件 `source` 字段
 *    明确标注，不与 GraphicsSink 逐调用事件混为一谈。
 *
 * 注意：`:render-api` 本身是作者面声明式契约（RenderNode/ScreenManifest/ScreenStateSnapshot），
 * 没有 host 逐帧 sink；桌面 headless 后端接的是 core-vm 的 [GraphicsSink] 缝，而非 render-api
 * 的某个接口（该缺口见 DS-3 报告）。
 */
class RenderEventRecorder(
    private val file: Path,
    private val erbcDir: Path,
    private val gameDir: Path,
) {
    private val writer = Files.newBufferedWriter(
        file,
        StandardCharsets.UTF_8,
        StandardOpenOption.CREATE,
        StandardOpenOption.TRUNCATE_EXISTING,
        StandardOpenOption.WRITE,
    )

    private val seq = AtomicLong(0)
    private val totalData = AtomicLong(0)
    private val byType = ConcurrentHashMap<String, AtomicLong>()
    private val firstLines = ArrayDeque<String>()
    private val lastLines = ArrayDeque<String>()
    private val startedNanos = System.nanoTime()

    @Volatile
    var phase: String = "assemble"

    init {
        val meta = buildString {
            append('{')
            append("\"seq\":0,\"event\":\"_meta\",\"schema\":\"kotera-desktop-render-events/1\",")
            append("\"sink\":\"com.kotera.port.desktop.RecordingGraphicsSink\",")
            append("\"injection\":\"session.runtime.execContext.graphics (same point as Android GameHost.installGraphics GameHost.kt:2383)\",")
            append("\"startedEpochMs\":").append(System.currentTimeMillis()).append(',')
            append("\"erbcDir\":\"").append(jsonEscape(erbcDir.toString())).append("\",")
            append("\"gameDir\":\"").append(jsonEscape(gameDir.toString())).append("\",")
            append("\"note\":\"headless event capture only; NO pixels, NO window, NO rendering (DS-3); not a visible render\"")
            append('}')
        }
        synchronized(this) {
            writer.write(meta)
            writer.newLine()
            writer.flush()
        }
    }

    /** 记录一条 GraphicsSink 逐调用事件。 */
    fun recordGraphics(method: String, argsJson: String) {
        val (caller, chain) = callerInfo()
        val line = buildString {
            append('{')
            append("\"seq\":").append(seq.incrementAndGet()).append(',')
            append("\"tsMs\":").append((System.nanoTime() - startedNanos) / 1_000_000L).append(',')
            append("\"epochMs\":").append(System.currentTimeMillis()).append(',')
            append("\"phase\":\"").append(jsonEscape(phase)).append("\",")
            append("\"source\":\"core-vm:GraphicsSink\",")
            append("\"method\":\"").append(jsonEscape(method)).append("\",")
            append("\"caller\":\"").append(jsonEscape(caller)).append("\",")
            append("\"callerChain\":[").append(chain.joinToString(",") { "\"" + jsonEscape(it) + "\"" }).append("],")
            append("\"thread\":\"").append(jsonEscape(Thread.currentThread().name)).append("\",")
            append("\"args\":").append(argsJson)
            append('}')
        }
        appendLine(line, method)
    }

    /** 记录一条控制台帧轮询快照（补充来源，非逐调用）。 */
    fun recordConsoleFrame(displayLineCount: Int, tail: List<String>) {
        val summary = tail.joinToString(" | ") { it }.take(240)
        val args = buildString {
            append('{')
            append("\"displayLineCount\":").append(displayLineCount).append(',')
            append("\"tailLines\":").append(tail.size).append(',')
            append("\"tailSummary\":\"").append(jsonEscape(summary)).append("\"")
            append('}')
        }
        val line = buildString {
            append('{')
            append("\"seq\":").append(seq.incrementAndGet()).append(',')
            append("\"tsMs\":").append((System.nanoTime() - startedNanos) / 1_000_000L).append(',')
            append("\"epochMs\":").append(System.currentTimeMillis()).append(',')
            append("\"phase\":\"").append(jsonEscape(phase)).append("\",")
            append("\"source\":\"core-vm:LineBufferConsoleSink.tailText(polled)\",")
            append("\"method\":\"console-frame\",")
            append("\"caller\":\"desktop:ConsoleFramePoller (read-only poll of session.console; NOT a sink call)\",")
            append("\"callerChain\":[],")
            append("\"thread\":\"").append(jsonEscape(Thread.currentThread().name)).append("\",")
            append("\"args\":").append(args)
            append('}')
        }
        appendLine(line, "console-frame")
    }

    private fun appendLine(line: String, type: String) {
        totalData.incrementAndGet()
        byType.computeIfAbsent(type) { AtomicLong(0) }.incrementAndGet()
        synchronized(this) {
            writer.write(line)
            writer.newLine()
            writer.flush()
            if (firstLines.size < 5) firstLines.addLast(line)
            while (lastLines.size >= 5) lastLines.removeFirst()
            lastLines.addLast(line)
        }
    }

    private fun callerInfo(): Pair<String, List<String>> {
        val core = Thread.currentThread().stackTrace
            .filter { it.className.startsWith("com.kotera.port.core.") }
        val chain = core.take(5).map { "${it.className}#${it.methodName}:${it.lineNumber}" }
        val best = core.firstOrNull()
        val bestStr = if (best != null) "${best.className}#${best.methodName}:${best.lineNumber}" else "unknown"
        return bestStr to chain
    }

    fun close() {
        synchronized(this) {
            runCatching { writer.flush() }
            runCatching { writer.close() }
        }
    }

    fun printSummary() {
        println("[desktop] -- render event capture summary (DS-3 headless; NO pixels) --")
        println("[desktop] renderEventsFile=$file")
        println("[desktop] renderEventTotal=${totalData.get()} (excludes _meta header)")
        byType.entries.sortedByDescending { it.value.get() }.forEach { (type, n) ->
            println("[desktop] renderEventByType type=$type count=${n.get()}")
        }
        println("[desktop] renderEventFirstLines (up to 5):")
        synchronized(this) { firstLines.forEach { println("[desktop]   FIRST $it") } }
        println("[desktop] renderEventLastLines (up to 5):")
        synchronized(this) { lastLines.forEach { println("[desktop]   LAST  $it") } }
    }
}

/**
 * core-vm [GraphicsSink] 的桌面 headless 实现：只记录、不绘制。
 * 所有方法都走 [RenderEventRecorder]，参数摘要做截断，避免大列表撑爆 JSONL。
 */
class RecordingGraphicsSink(private val recorder: RenderEventRecorder) : GraphicsSink {

    override fun printImage(name: String, nameb: String?, namem: String?, params: List<Pair<Long, Boolean>>) {
        recorder.recordGraphics(
            "printImage",
            """{"name":${j(name)},"nameb":${j(nameb)},"namem":${j(namem)},"paramCount":${params.size},"params":${params.take(6).paramsJson()}}""",
        )
    }

    override fun printRect(params: List<Pair<Long, Boolean>>) {
        recorder.recordGraphics("printRect", """{"paramCount":${params.size},"params":${params.take(6).paramsJson()}}""")
    }

    override fun printRect(params: List<Pair<Long, Boolean>>, rgb: Int) {
        recorder.recordGraphics(
            "printRect(rgb)",
            """{"rgb":${rgb},"rgbHex":"#${"%06X".format(rgb and 0xFFFFFF)}","paramCount":${params.size},"params":${params.take(6).paramsJson()}}""",
        )
    }

    override fun printSpace(params: List<Pair<Long, Boolean>>) {
        recorder.recordGraphics("printSpace", """{"paramCount":${params.size},"params":${params.take(6).paramsJson()}}""")
    }

    override fun setBgImage(name: String, depth: Long?, opacity: Long?) {
        recorder.recordGraphics("setBgImage", """{"name":${j(name)},"depth":${depth ?: "null"},"opacity":${opacity ?: "null"}}""")
    }

    override fun removeBgImage(name: String) {
        recorder.recordGraphics("removeBgImage", """{"name":${j(name)}}""")
    }

    override fun clearBgImages() {
        recorder.recordGraphics("clearBgImages", "{}")
    }

    override fun setTextBgColor(rgb: Long, opacity: Long) {
        recorder.recordGraphics("setTextBgColor", """{"rgb":$rgb,"opacity":$opacity}""")
    }

    override fun setImageLayer(
        spriteName: String, depth: Long, lineNo: Int, xpos: Int, ypos: Int,
        width: Int, height: Int, opacity: Int, followScroll: Boolean,
        colorMatrix: FloatArray?,
    ) {
        val matrixJson = colorMatrix?.joinToString(",", prefix = "[", postfix = "]") ?: "null"
        recorder.recordGraphics(
            "setImageLayer",
            """{"spriteName":${j(spriteName)},"depth":$depth,"lineNo":$lineNo,"xpos":$xpos,"ypos":$ypos,"width":$width,"height":$height,"opacity":$opacity,"followScroll":$followScroll,"colorMatrix":$matrixJson}""",
        )
    }

    override fun setCbgLayers(layers: List<CbgLayerSnapshot>) {
        val summary = layers.take(8).joinToString(",") { l ->
            """{"depth":${l.depth},"x":${l.x},"y":${l.y},"spriteName":${j(l.spriteName)},"gid":${l.gid},"w":${l.widthPx},"h":${l.heightPx},"isButton":${l.isButton},"buttonValue":${l.buttonValue},"frames":${l.frames.size}}"""
        }
        recorder.recordGraphics(
            "setCbgLayers",
            """{"layerCount":${layers.size},"layers":[$summary]}""",
        )
    }

    private fun List<Pair<Long, Boolean>>.paramsJson(): String =
        joinToString(",", prefix = "[", postfix = "]") { "[${it.first},${it.second}]" }

    private fun j(s: String?): String = if (s == null) "null" else "\"" + jsonEscape(s) + "\""
}

/**
 * 只读轮询 [GameSession.console] 的补充记录器。
 * 仅在 tail 签名变化时写一条 console-frame；守护线程，stop 幂等。
 */
class ConsoleFramePoller(
    private val session: GameSession,
    private val recorder: RenderEventRecorder,
) {
    @Volatile
    private var running = false
    private var thread: Thread? = null

    fun start() {
        if (running) return
        running = true
        thread = Thread({ loop() }, "desktop-console-poll").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running = false
        thread?.join(2000)
        thread = null
    }

    private fun loop() {
        var lastSig: String? = null
        while (running) {
            try {
                val lines = session.console.tailText(6)
                val count = session.console.displayLineCount
                val sig = count.toString() + "|" + lines.joinToString("\u0001")
                if (sig != lastSig) {
                    lastSig = sig
                    recorder.recordConsoleFrame(count, lines)
                }
            } catch (_: Throwable) {
                // 轮询只读探针：任何瞬时并发/关闭异常都不影响主流程。
            }
            Thread.sleep(100)
        }
    }
}

internal fun jsonEscape(s: String): String {
    val sb = StringBuilder(s.length + 8)
    for (c in s) {
        when (c) {
            '"' -> sb.append("\\\"")
            '\\' -> sb.append("\\\\")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            else -> if (c.code < 0x20) sb.append("\\u%04x".format(c.code)) else sb.append(c)
        }
    }
    return sb.toString()
}
