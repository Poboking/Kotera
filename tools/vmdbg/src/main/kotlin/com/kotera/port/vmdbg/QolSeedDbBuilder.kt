package com.kotera.port.vmdbg

import com.kotera.port.core.host.InputOutcome
import com.kotera.port.core.host.InputRequest
import com.kotera.port.core.host.InputSink
import com.kotera.port.core.proc.BeginType
import com.kotera.port.core.proc.GameSession
import com.kotera.port.core.proc.StateStep
import com.kotera.port.core.proc.StepOutcome
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.Comparator
import java.util.concurrent.atomic.AtomicInteger
import kotlin.system.exitProcess

/**
 * `plugins/qol_data.db` 预置种子库生产者（出包「跳过首次建图」档的唯一建库入口）。
 *
 * ## 职责（单一）
 *
 * 走一次真链路冷启：`Assembler.assemble` 装配真会话（真 SQLite + 真输入宿主），`beginStep(TITLE)`
 * 之后把状态机泵到第一个等待点（TITLE 链 = `QOL_DB_INIT` → `GRAPH_DB_INIT` 整段建图），
 * 脚本侧的 12 张表在这段链里落进沙箱 SQL 写根；结束后把库拷到输出路径。
 *
 * 建库口径（表 schema / 行数 / 脱敏 / 排序 / 去重）全部由语料脚本在真链路里产出，本类不重写
 * 任何建表语句、不补默认行——与被删的 `BootChainProfile` 探针同源同链，只是剥掉了探针的
 * 量测外壳（分段计时、等待点/栈采样、SQL 分类归因、报表落盘），那部分按裁决不复活。
 *
 * ## 环境变量
 *
 * - `KOTERA_ERBC_DIR` / `KOTERA_GAMEDIR`：必填（erbc.v1 产物目录 / 游戏根）。
 * - `KOTERA_BCP_WORK`：工作目录，缺省 `<project>/build/qol-seed/work`；沙箱固定在其下 `sandbox/`。
 * - `KOTERA_BCP_FRESH=1`：先递归清空沙箱（首启从零建库）。
 * - `KOTERA_BCP_STOP_AFTER`：泵到第几个等待点即停，缺省 1（TITLE 链）。
 * - `KOTERA_BCP_WALL_MS`：启动推进墙钟上限（毫秒），缺省 180000。
 * - `KOTERA_BCP_STEPS`：可选，覆盖会话步数闸。
 * - `KOTERA_SEED_DB_OUT`：输出 `qol_data.db` 路径，缺省 `<project>/build/qol-seed/qol_data.db`
 *   （Gradle 任务 `-PkoteraSeedDbOut=` 透传为本变量）。
 *
 * 铁律：语料与 erbc 产物只读；写侧只有 work 下的沙箱与输出目录。
 */
@Suppress("TooGenericExceptionCaught") // 进程边界：任何异常都要落成非零退出码与可读栈
fun main() {
    try {
        QolSeedDbBuilder.run()
    } catch (t: Throwable) {
        System.err.println("qolSeedDb 失败: " + t)
        for (frame in t.stackTrace) System.err.println("    at " + frame)
        exitProcess(1)
    }
    exitProcess(0)
}

object QolSeedDbBuilder {

    private const val NANOS_PER_MILLI = 1_000_000L
    private const val DEFAULT_WALL_MS = 180_000L
    private const val DEFAULT_STOP_AFTER = 1
    private const val DEFAULT_WORK_DIR = "build/qol-seed/work"
    private const val DEFAULT_OUT_DB = "build/qol-seed/qol_data.db"

    fun run() {
        val cfg = Config.fromEnv()
        if (cfg.fresh) deleteRecursively(cfg.sandbox)

        val hits = AtomicInteger(0)
        val assembled = Assembler.assemble(cfg.toArgs(), sinkOverride = SeedSink(hits))
        val session = assembled.session
        val beginNote = try {
            boot(session, hits, cfg)
        } finally {
            runCatching { session.close() }
        }

        val produced = assembled.sandboxDir.resolve("sql/plugins/qol_data.db")
        if (!Files.isRegularFile(produced)) {
            throw CliError("建库后未找到产物: $produced（begin=$beginNote）")
        }
        val out = cfg.outDb
        Files.createDirectories(out.parent)
        Files.copy(produced, out, StandardCopyOption.REPLACE_EXISTING)
        println("qolSeedDb: out=$out bytes=${Files.size(out)} begin=$beginNote")
    }

    /**
     * 启动推进：`beginStep(TITLE)` → 泵到第 [Config.stopAfter] 个等待点即停。
     *
     * 等待点计数挂在生效 sink 的两个等待入口（与被删探针 `RecSink` 同口径）：执行链只走
     * 生效 sink，内建队列的等待回调不会被触发，计数必须从 sink 侧取，否则永远达不到停点、
     * 会一路泵进开场 EVENTFIRST 无等待大桶。
     */
    @Suppress("TooGenericExceptionCaught") // 泵链路异常要记进 stopNote 落诊断，不在此抛断
    private fun boot(session: GameSession, hits: AtomicInteger, cfg: Config): String {
        val startedNs = System.nanoTime()
        val begin = beginTitle(session)
        var steps = 0L
        var stopNote: String? = begin.stopNote
        try {
            while (stopNote == null && hits.get() < cfg.stopAfter) {
                val reason = pumpStopReason(session, cfg, startedNs)
                if (reason != null) {
                    stopNote = reason
                    break
                }
                val step = session.resumeSystem()
                steps++
                stopNote = terminalStepNote(step)
            }
        } catch (t: Throwable) {
            stopNote = "启动推进抛异常: " + t
        }
        val stopLabel = stopNote ?: "达到等待点上限 ${cfg.stopAfter}（TITLE 链）"
        return "begin=${begin.note} steps=$steps waits=${hits.get()} stops=$stopLabel"
    }

    /**
     * 立即应答输入 sink：等待入口记一次等待点，取值回落 `0`/缺省（与 vmdbg `ImmediateInputSink`
     * 同一口径）。本类不喂具体选项——种子库只需要 TITLE 链把 12 张表建出来，不在标题菜单做分支选择。
     */
    private class SeedSink(private val hits: AtomicInteger) : InputSink {
        override fun readAnyKey(anyKey: Boolean, stopMesSkip: Boolean) {
            hits.incrementAndGet()
        }

        override fun waitInput(request: InputRequest): InputOutcome {
            hits.incrementAndGet()
            return when (request.type) {
                InputRequest.InputType.INT ->
                    if (request.hasDef) InputOutcome(intValue = request.defInt) else InputOutcome(intValue = 0L)
                InputRequest.InputType.STR ->
                    InputOutcome(strValue = if (request.hasDef) request.defStr else "")
            }
        }
    }

    private class BeginState(val note: String, val stopNote: String?)

    @Suppress("TooGenericExceptionCaught") // beginStep 异常要记进 note/stopNote，不在此抛断
    private fun beginTitle(session: GameSession): BeginState {
        var note = "beginStep(TITLE) 未执行"
        var stopNote: String? = null
        try {
            val first = session.runtime.beginStep(BeginType.TITLE)
            note = describeBegin(first)
            if (first.outcome == StepOutcome.BLOCKED || first.outcome == StepOutcome.FAILED) {
                stopNote = "beginStep 即终态: $note"
            }
        } catch (t: Throwable) {
            note = "beginStep(TITLE) 抛异常: $t"
            stopNote = note
        }
        return BeginState(note, stopNote)
    }

    private fun describeBegin(first: StateStep): String =
        "outcome=" + first.outcome + " from=" + first.from +
            " handler=" + first.handler + " to=" + first.to +
            " called=" + first.calledFunction +
            (first.blocker?.let { " blocker=" + it.kind + ":" + it.message } ?: "")

    private fun pumpStopReason(session: GameSession, cfg: Config, startedNs: Long): String? = when {
        session.runtime.quitRequested -> "quitRequested（脚本要求退出）"
        (System.nanoTime() - startedNs) / NANOS_PER_MILLI > cfg.wallMs -> "墙钟上限 ${cfg.wallMs}ms"
        else -> null
    }

    private fun terminalStepNote(step: StateStep): String? {
        if (step.outcome != StepOutcome.BLOCKED && step.outcome != StepOutcome.FAILED) return null
        return "状态机终态: " + step.outcome.name + " from=" + step.from +
            " to=" + step.to + " handler=" + step.handler +
            (step.blocker?.let { " blocker=" + it.kind + ":" + it.message } ?: "")
    }

    /** 配置（环境变量 → 路径/开关；缺省值与 KDoc 同口径）。 */
    private data class Config(
        val erbcDir: Path,
        val gameRoot: Path,
        val work: Path,
        val sandbox: Path,
        val fresh: Boolean,
        val wallMs: Long,
        val stopAfter: Int,
        val outDb: Path,
    ) {
        fun toArgs(): Args {
            val tokens = ArrayList<String>()
            fun opt(name: String, value: String) {
                tokens += name
                tokens += value
            }
            opt("--erbc", erbcDir.toString())
            opt("--game", gameRoot.toString())
            opt("--work", work.toString())
            opt("--sandbox", sandbox.toString())
            env("KOTERA_BCP_STEPS")?.let { opt("--steps", it) }
            tokens += "boot-chain" // 位置参数：非 sweep ⇒ 装置缺省 20,000,000 步
            return Args.parse(tokens)
        }

        companion object {
            fun fromEnv(): Config {
                val erbcDir = env("KOTERA_ERBC_DIR") ?: error("缺 KOTERA_ERBC_DIR（erbc.v1 目录）")
                val gameRootRaw = env("KOTERA_GAMEDIR") ?: error("缺 KOTERA_GAMEDIR（游戏根）")
                val work = env("KOTERA_BCP_WORK")?.let { Path.of(it) }?.toAbsolutePath()?.normalize()
                    ?: Path.of(DEFAULT_WORK_DIR).toAbsolutePath().normalize()
                val sandbox = env("KOTERA_BCP_SANDBOX")?.let { Path.of(it) }?.toAbsolutePath()?.normalize()
                    ?: work.resolve("sandbox")
                val outDb = env("KOTERA_SEED_DB_OUT")?.let { Path.of(it) }?.toAbsolutePath()?.normalize()
                    ?: Path.of(DEFAULT_OUT_DB).toAbsolutePath().normalize()
                val wallMs = env("KOTERA_BCP_WALL_MS")?.toLongOrNull() ?: DEFAULT_WALL_MS
                val stopAfter = (env("KOTERA_BCP_STOP_AFTER")?.toIntOrNull() ?: DEFAULT_STOP_AFTER)
                    .coerceAtLeast(1)
                return Config(
                    erbcDir = Path.of(erbcDir).toAbsolutePath().normalize(),
                    gameRoot = Path.of(gameRootRaw).toAbsolutePath().normalize(),
                    work = work,
                    sandbox = sandbox,
                    fresh = env("KOTERA_BCP_FRESH") == "1",
                    wallMs = wallMs,
                    stopAfter = stopAfter,
                    outDb = outDb,
                )
            }
        }
    }

    private fun env(name: String): String? = System.getenv(name)?.trim()?.takeIf { it.isNotEmpty() }

    private fun deleteRecursively(root: Path) {
        if (!Files.exists(root)) return
        runCatching {
            Files.walk(root).use { stream ->
                stream.sorted(Comparator.reverseOrder()).forEach { p -> runCatching { Files.deleteIfExists(p) } }
            }
        }
    }
}
