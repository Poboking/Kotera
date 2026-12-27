package com.kotera.port.desktop

import com.kotera.port.core.proc.GameSession
import com.kotera.port.render.jvm.ScreenAssembly
import com.kotera.port.render.jvm.SessionHooks
import com.kotera.port.render.jvm.Terminal
import com.kotera.port.render.jvm.TerminalKind
import com.kotera.port.render.jvm.runSessionLoop
import com.kotera.port.render.sprite.Raster
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import javax.imageio.ImageIO

/**
 * 桌面帧泵运行器：起 VM 线程、按节拍调 [ScreenAssembly.pump]、把画布落成 PNG。
 *
 * **本类不建窗口**；这里只是「会话 → 一帧 Raster」的驱动器。带了 [presentFrame] 就把每帧
 * 交给窗口档（wgpu）呈现；没有窗口/截图档是无人值守核对，有窗且非截图档是交互游玩：
 * 后者停在输入等待只是等玩家操作，**不是退出条件**（`Application.Run` 语义：窗口存活即循环）。
 *
 * @param screenshot 非 null = 落 PNG 到该路径
 * @param autoAdvance 脚本停在等待点时自动「按回车」的次数（游戏开局有若干次等待）
 * @param benchFrames >0 = 就位后强制 [benchFrames] 次整屏重绘并报 p95（滚动置脏触发全量）
 * @param pumpMs >0 = 帧泵最多跑这么多毫秒就收摊（防脚本挂死）
 * @param interactive true = 交互游玩档（有窗且非截图）：就位只是等玩家操作，窗口存活即循环
 * @param windowClosed 非 null = 窗口的关窗判据：值变 true（用户点 X）即收摊
 */
@Suppress("LongParameterList", "TooManyFunctions") // 见类 KDoc：形参/成员就是这台宿主的全部接线
internal class DesktopHost(
    private val session: GameSession,
    private val assembly: ScreenAssembly,
    private val screenshot: Path?,
    private val shotFrames: Int,
    private val timeoutMs: Long,
    private val autoAdvance: Int = 0,
    private val benchFrames: Int = 0,
    private val pumpMs: Long = 0,
    /**
     * 阶段 3：wgpu 窗口档的帧出口（null = 只落 Raster/PNG 的参考路径）。
     * 返回 Rust 侧分阶段计时回执（探针关闭时宿主 lambda 返回 null，不额外走 FFI）。
     */
    private val presentFrame: ((ByteArray) -> KoteraHostProbe?)? = null,
    /** 交互游玩档：有窗且非截图——窗口存活期间不停泵（`Application.Run` 语义）。 */
    private val interactive: Boolean = false,
    /** 交互窗口的关窗判据（null = 无窗口/无窗口收摊信号）。 */
    private val windowClosed: (() -> Boolean)? = null,
) {

    /** `KOTERA_WGPU_PROBE=1` 时建；缺省 null。 */
    private val perf: DesktopPerfProbe? = DesktopPerfProbe.createIfEnabled()

    /** 上一帧结束时刻（[frame.interval] 起点；0 = 还没出过帧）。 */
    private var lastFrameEndNs = 0L

    /** 泵阶段（[ScreenAssembly.stageProbe]）暂存：产出一帧并对齐探针入账窗口后才提交。 */
    private var pumpStages: ArrayList<Pair<String, Long>>? = null

    init {
        perf?.let { _ -> assembly.stageProbe = { name, ns -> pumpStages?.add(name to ns) } }
    }

    private val terminalRef = AtomicReference<Terminal?>(null)

    /** 泵线程本轮异常（非 null ⇒ 收摊并判失败）。 */
    private var lastError: String? = null

    /** 最近一次成功产出的画布（截图落盘对象）。 */
    private var lastRaster: Raster? = null

    /** 最近一次压测读数行。 */
    private var benchReport: String? = null

    /** 脚本「停在输入等待」的起始时刻（0 = 还没进入就位窗口）。 */
    private var settleAt = 0L

    /** 本轮已自动推进的次数。 */
    private var advanced = 0

    /** 压测是否已跑过（只跑一次）。 */
    private var benchDone = false

    /** 帧泵时间上限（[pumpMs] 为 0 时永远不触发）。 */
    private var graceDeadline = Long.MAX_VALUE

    fun run(): Int {
        val vmThread = startVm()
        val outcome = try {
            pumpLoop()
        } finally {
            vmThread.interrupt()
        }
        val term = terminalRef.get()
        println(
            "[desktop] pump terminal=${term?.kind ?: "RUNNING"} " +
                "message=${term?.message ?: "null"} frames=${outcome.frames} advanced=${outcome.advanced} " +
                "drawAvgMs=${fmt(outcome.avgMs)} drawP95Ms=${fmt(outcome.p95Ms)} drawMaxMs=${fmt(outcome.maxMs)}",
        )
        benchReport?.let { println("[desktop] $it") }
        perf?.let { p -> p.report().lineSequence().forEach { println("[desktop] probe $it") } }
        runCatching { session.close() }
        reportSurvivingThreads()
        return when {
            outcome.error != null -> {
                println("[desktop][ERROR] 泵失败：${outcome.error}")
                1
            }
            // SHUTDOWN = 我们自己关了输入队列（收摊动作），不是故障。
            term?.kind == TerminalKind.SHUTDOWN -> 0
            term?.kind == TerminalKind.ERROR -> 1
            term?.kind == TerminalKind.BLOCKED -> 1
            else -> 0
        }
    }

    /**
     * VM 线程：跑会话循环，终局写进 [terminalRef]。
     *
     * `catch (Throwable)` 是**边界闸**不是偷懒：VM 线程是宿主最后一道拦截，任何逃出来的
     * Throwable 都会让 `terminalRef` 恒 null（外边无法区分「还在跑」与「已经死了」）。
     * 这里统一收成 [TerminalKind.ERROR] 让宿主能判死并退出。
     */
    @Suppress("TooGenericExceptionCaught")
    private fun startVm(): Thread {
        val t = Thread({
            val terminal = try {
                runSessionLoop(
                    session,
                    SessionHooks(
                        progress = { assembly.progress() },
                        failure = { msg -> println("[desktop] vm failure: $msg") },
                        quit = { println("[desktop] vm quit") },
                        onStep = { ns -> perf?.stage("vm.step", ns) },
                    ),
                )
            } catch (t: Throwable) {
                println("[desktop][FATAL] VM 线程异常：${t.javaClass.name}: ${t.message}")
                Terminal(TerminalKind.ERROR, t.message)
            }
            terminalRef.set(terminal)
        }, "desktop-vm")
        t.isDaemon = true
        t.start()
        return t
    }

    /** 一帧的观测读数（`draws` 留着原始毫秒，均值与分位按需算）。 */
    private class Outcome(
        val draws: List<Long>,
        val advanced: Int,
        val error: String?,
    ) {
        val frames: Int get() = draws.size
        val avgMs: Double get() = if (draws.isEmpty()) 0.0 else draws.sum().toDouble() / draws.size
        val p95Ms: Double get() = percentile(draws.sorted(), PERCENTILE_P95)
        val maxMs: Double get() = draws.maxOrNull()?.toDouble() ?: 0.0
    }

    /**
     * 帧泵主循环：出帧 → 就位判定 → 收摊判定 → 等一个节拍。
     *
     * 循环体只做这四步；「这一帧要不要停」「要不要自动按回车」全在 [idleAction] 里判，
     * 免得把就位逻辑摊进循环体（那会同时踩长方法 / 圈复杂度 / 嵌套深度三条）。
     */
    private fun pumpLoop(): Outcome {
        // timeoutMs <= 0 = 不设主机时限（交互档：窗口该活多久由玩家决定；防挂死靠 pump-ms 宽限）。
        val deadline = if (timeoutMs > 0) System.nanoTime() + timeoutMs * NS_PER_MS else Long.MAX_VALUE
        if (pumpMs > 0) {
            graceDeadline = System.nanoTime() + pumpMs * NS_PER_MS
            println("[desktop] pump session grace=${pumpMs}ms")
        }
        val draws = ArrayList<Long>(DRAW_SAMPLES_HINT)
        var running = true
        while (running) {
            if (windowClosed?.invoke() == true) {
                // 用户关窗（或测试投递同路径的 WINDOW_CLOSING）：正常收摊，不是失败。
                println("[desktop] window closed; pump stops")
                running = false
            } else if (System.nanoTime() > deadline) {
                lastError = "超时 ${timeoutMs}ms 未达退出条件"
                running = false
            } else {
                drawOnce(draws)
                running = lastError == null && !shouldStop(draws.size) && sleepTick()
            }
        }
        val shot = lastRaster
        if (screenshot != null && shot != null) writePng(shot, screenshot)
        return Outcome(draws, advanced, lastError)
    }

    /** 泵一帧；异常记进 [lastError]，不抛出（泵线程死了比掉一帧严重得多）。 */
    @Suppress("TooGenericExceptionCaught") // 泵线程是宿主边界：任何异常都要落成可读失败串
    private fun drawOnce(draws: MutableList<Long>) {
        val ns = produceFrame() ?: return
        draws.add(ns / NS_PER_MS)
    }

    /**
     * 产出一帧（泵 → 可选编码 → 可选呈现）并记账；返回帧墙钟纳秒。
     *
     * 异常落进 [lastError] 并返回 null（不抛出）。探针开启时记录 `frame.wall` /
     * `frame.pump` / `frame.encode` / `frame.present` / `frame.interval` 与 Rust 回执。
     */
    @Suppress("TooGenericExceptionCaught") // 泵线程是宿主边界：任何异常都要落成可读失败串
    private fun produceFrame(): Long? {
        val started = System.nanoTime()
        val staged = if (perf != null) ArrayList<Pair<String, Long>>() else null
        pumpStages = staged
        val raster = try {
            assembly.pump()
        } catch (t: Throwable) {
            lastError = "${t.javaClass.simpleName}: ${t.message}\n${t.stackTraceToString()}"
            return null
        } finally {
            pumpStages = null
        }
        if (raster == null) return null
        val perfOn = perf != null
        val pumpedNs = if (perfOn) System.nanoTime() - started else 0L
        perf?.let { p ->
            if (lastFrameEndNs != 0L) p.stage("frame.interval", started - lastFrameEndNs)
            p.onFrame()
            p.stage("frame.pump", pumpedNs)
            staged?.forEach { (name, ns) -> p.stage(name, ns) }
        }
        if (presentFrame != null) {
            val encodeStart = if (perfOn) System.nanoTime() else 0L
            try {
                val frameIr = assembly.encodeFrameIr()
                val encodeEnd = if (perfOn) System.nanoTime() else 0L
                val hostProbe = presentFrame.invoke(frameIr)
                val presentEnd = if (perfOn) System.nanoTime() else 0L
                perf?.let { p ->
                    p.stage("frame.encode", encodeEnd - encodeStart)
                    p.stage("frame.present", presentEnd - encodeEnd)
                    if (hostProbe != null) p.native(presentEnd - encodeEnd, hostProbe)
                }
            } catch (t: Throwable) {
                // 关窗与呈现竞态：宿主已关导致的 present 失败不是错误，静默收摊。
                if (windowClosed?.invoke() == true) return null
                lastError = "wgpu present 失败: ${t.javaClass.simpleName}: ${t.message}"
                return null
            }
        }
        val ended = System.nanoTime()
        lastRaster = raster
        lastFrameEndNs = ended
        perf?.stage("frame.wall", ended - started)
        return ended - started
    }

    /** 就位后的动作（把「等稳 → 推进 → 压测/截图/收摊」的判定从循环体里提出来）。 */
    private enum class IdleAction {
        /** 还没就位 / 还在等稳 / 帧数不够：继续泵。 */
        NONE,

        /** 脚本停在等待点且自动化额度未用完：补一次回车。 */
        AUTO_ADVANCE,

        /** 该收摊了。 */
        STOP,
    }

    /**
     * 判断此刻该不该收摊，顺带消耗一次自动推进额度。
     *
     * 就位 = 脚本停在输入等待（`isAwaiting` 且无排队）且已稳定 [settleNs]。稳定窗口内
     * 有新画面就重计时 —— 开局 TITLE 链会连着吐若干屏，太早按回车会把还没画完的屏按掉。
     */
    private fun idleAction(draws: Int): IdleAction {
        val now = System.nanoTime()
        val waiting = isWaiting()
        if (!waiting) settleAt = 0L
        if (waiting && settleAt == 0L) settleAt = now
        val settled = waiting && heldLongEnough(now)
        val advanceLeft = autoAdvance > 0 && advanced < autoAdvance
        val advancing = settled && advanceLeft
        if (advancing) triggerAdvance()
        return when {
            !settled -> IdleAction.NONE
            advancing -> IdleAction.AUTO_ADVANCE
            // 截图模式在攒够帧之前不停（首帧可能是空屏）。
            screenshot != null && draws < shotFrames -> IdleAction.NONE
            else -> IdleAction.STOP
        }
    }

    /** 脚本是否停在输入等待、且 VM 还没终局。 */
    private fun isWaiting(): Boolean {
        val sink = session.inputSink
        return terminalRef.get() == null && sink.isAwaiting && sink.pendingCount == 0
    }

    /** 已进入就位窗口 [SETTLE_NS] 以上（窗口内出现新画面时 [settleAt] 会被重置）。 */
    private fun heldLongEnough(now: Long): Boolean = settleAt != 0L && now - settleAt > SETTLE_NS

    /** 消耗一次自动推进额度：补一个空回车（脚本停在等待点时等价于按回车）。 */
    private fun triggerAdvance() {
        session.inputSink.submit("", false)
        advanced++
        settleAt = 0L
        println("[desktop] auto-advance #$advanced（脚本停在等待点，补一次回车）")
    }

    /** 循环收摊判据：就位动作、压测、终局。 */
    private fun shouldStop(draws: Int): Boolean {
        val action = idleAction(draws)
        val atIdleStop = action == IdleAction.STOP
        if (atIdleStop && benchFrames > 0 && !benchDone) {
            benchDone = true
            benchReport = runBench(benchFrames)
            lastRaster = assembly.pump() ?: lastRaster
        }
        return pumpShouldStop(
            windowClosed = windowClosed?.invoke() == true,
            graceExpired = System.nanoTime() > graceDeadline,
            autoAdvanced = action == IdleAction.AUTO_ADVANCE,
            interactive = interactive,
            terminalReached = terminalRef.get() != null,
            atIdleStop = atIdleStop,
            screenshot = screenshot != null,
        )
    }

    /** 睡一个帧节拍；被中断 = 宿主收摊，返回 false。 */
    private fun sleepTick(): Boolean = try {
        val started = if (perf != null) System.nanoTime() else 0L
        Thread.sleep(TICK_MS)
        perf?.stage("input.wait", System.nanoTime() - started)
        true
    } catch (_: InterruptedException) {
        false
    }

    /** 强制整屏重绘 N 次（滚动置脏触发全量），返回 p95 读数行；wgpu 档走 [runPresentBench]。 */
    private fun runBench(n: Int): String {
        if (presentFrame != null) return runPresentBench(n)
        val samples = LongArray(n)
        var last: Raster? = null
        for (i in 0 until n) {
            assembly.requestScroll(if (i % 2 == 0) 1 else -1)
            val started = System.nanoTime()
            last = assembly.pump() ?: last
            samples[i] = (System.nanoTime() - started) / NS_PER_MS
        }
        val sorted = samples.sorted()
        return "bench frames=$n fullRedraw avgMs=${fmt(samples.sum().toDouble() / n)} " +
            "p95Ms=${fmt(percentile(sorted, PERCENTILE_P95))} maxMs=${sorted.last()} " +
            "lastCanvas=${last?.width}x${last?.height}"
    }

    /**
     * wgpu 窗口档压测：每帧跑完整链（pump → encodeFrameIr → C ABI → wgpu），
     * 前 `KOTERA_WGPU_PROBE_WARMUP` 帧只热身不入账（探针开启时）。
     */
    private fun runPresentBench(n: Int): String {
        val samples = LongArray(n)
        var produced = 0
        var last: Raster? = null
        val warm = perf?.warmup ?: 0
        if (warm > 0) perf?.forceSkip(true)
        for (i in 0 until n) {
            if (i == warm) perf?.forceSkip(false)
            assembly.requestScroll(if (i % 2 == 0) 1 else -1)
            val ns = produceFrame()
            if (ns != null) {
                samples[produced++] = ns / NS_PER_MS
                last = lastRaster
            }
            if (lastError != null) break
        }
        perf?.forceSkip(false)
        val taken = samples.take(produced).sorted()
        if (taken.isEmpty()) return "bench frames=$n fullFrame produced=0 error=${lastError ?: "none"}"
        return "bench frames=$n fullFrame produced=$produced " +
            "avgMs=${fmt(taken.sum().toDouble() / produced)} " +
            "p95Ms=${fmt(percentile(taken, PERCENTILE_P95))} maxMs=${taken.last()} " +
            "lastCanvas=${last?.width}x${last?.height}"
    }

    /**
     * 写 PNG 并报「真墨迹」占比。
     *
     * 两个读数各有用途：`opaquePct` 判「画布真的被填满」（不是透明贴图），
     * `inkPct` 判「有字」（不透明且既非纯黑也非纯白 —— 全空白屏与纯底色都不会被算进来）。
     */
    private fun writePng(raster: Raster, path: Path) {
        val abs = path.toAbsolutePath()
        abs.parent?.let { Files.createDirectories(it) }
        val img = BufferedImage(raster.width, raster.height, BufferedImage.TYPE_INT_ARGB)
        img.setRGB(0, 0, raster.width, raster.height, raster.pixels, 0, raster.width)
        ImageIO.write(img, "png", abs.toFile())
        var opaque = 0
        var ink = 0
        for (p in raster.pixels) {
            if (p ushr ALPHA_SHIFT == 0) continue
            opaque++
            val rgb = p and RGB_MASK
            if (rgb != 0 && rgb != RGB_MASK) ink++
        }
        val total = raster.pixels.size.coerceAtLeast(1)
        val opaquePct = fmt(opaque * PERCENT.toDouble() / total)
        val inkPct = fmt(ink * PERCENT.toDouble() / total)
        println("[desktop] shot png=$path ${raster.width}x${raster.height} opaquePct=$opaquePct inkPct=$inkPct")
    }

    private fun fmt(v: Double): String = String.format(Locale.ROOT, "%.1f", v)

    /**
     * 收摊后清点存活线程：判据是**我们自己的**非守护线程 = 0。
     *
     * 只打印不干预：入口的 `exitProcess` 会兜住任何漏网的线程，但把名字打出来才能在
     * 回归时看出「谁没散」。帧泵是守护线程（[startVm] 里 `isDaemon = true`），
     * 出现在这里就是真泄漏。
     */
    private fun reportSurvivingThreads() {
        val me = Thread.currentThread()
        val alive = Thread.getAllStackTraces().keys
            .filter { it !== me && it.isAlive && !it.isDaemon }
            .map { it.name }
            .sorted()
        val verdict = if (alive.isEmpty()) "（干净）" else " ${alive.joinToString(", ", "[", "]")}"
        println("[desktop] 收摊线程清点：非守护存活=${alive.size}" + verdict)
    }

    private companion object {
        /** 第 P95 百分位。 */
        const val PERCENTILE_P95 = 95

        /** 百分位换算的基数。 */
        const val PERCENT = 100

        /** 纳秒 → 毫秒。 */
        const val NS_PER_MS = 1_000_000L

        /** 帧节拍：泵线程周期（毫秒）。 */
        const val TICK_MS = 16L

        /** 就位等待稳定时长（纳秒）：这段时间内一直停在输入等待才算「就位」。 */
        const val SETTLE_NS = 1_500_000_000L

        /** 采样表初始容量（一屏刷几轮就到，省几次扩容）。 */
        const val DRAW_SAMPLES_HINT = 512

        /** ARGB 打包里 alpha 的右移位数。 */
        const val ALPHA_SHIFT = 24

        /** RGB 三通道掩码（判「非黑非白」用）。 */
        const val RGB_MASK = 0xFFFFFF

        /** 有序表里取第 p 百分位（夹在末位，避免越界）。 */
        fun percentile(sorted: List<Long>, p: Int): Double {
            if (sorted.isEmpty()) return 0.0
            return sorted[(sorted.size * p / PERCENT).coerceAtMost(sorted.lastIndex)].toDouble()
        }
    }
}
