package com.kotera.port.render.jvm

import com.kotera.port.core.proc.BeginType
import com.kotera.port.core.proc.GameSession
import com.kotera.port.core.proc.InputSinkClosedException
import com.kotera.port.core.proc.StepOutcome

/** 会话循环的终局分类。 */
enum class TerminalKind {
    /** 脚本 QUIT，正常收尾。 */
    QUIT,

    /**
     * 宿主主动关闭输入队列（`InputSinkClosedException`）= **正常退出路径**。
     *
     * 与 [ERROR] 分开的理由：关输入队列是宿主收摊的规定动作（KDoc「线程」一节：阻塞中的
     * VM 线程按 `InputSinkClosedException` 收敛），不是运行期故障。混进 [ERROR] 会让
     * 宿主在**成功**跑完后打出「vm failure」，也逼每个宿主自己去认这条消息串。
     */
    SHUTDOWN,

    /** 系统状态机停转（BLOCKED / FAILED）。 */
    BLOCKED,

    /** 运行期异常（含墙钟超限 [WallLimitExceeded]、`InputSinkClosedException` 之外的 Throwable）。 */
    ERROR,
}

/** 会话循环终局：类别 + 人读消息。 */
class Terminal(val kind: TerminalKind, val message: String?)

/**
 * 会话循环的回调面（宿主各自决定怎么呈现）：
 * - [progress]：每次 `resumeSystem` 正常返回后调（喂 [WallGuard]，防误判挂死）
 * - [failure]：落失败终局时调（宿主决定是落日志、出失败屏还是弹框）
 * - [quit]：脚本 QUIT 正常收尾
 * - [onStep]：可选的单步墙钟探针（参数 = `resumeSystem()` 纳秒数；缺省 null = 零开销）
 */
class SessionHooks(
    val progress: () -> Unit = {},
    val failure: (String) -> Unit = {},
    val quit: () -> Unit = {},
    val onStep: ((Long) -> Unit)? = null,
)

/**
 * VM 循环（生产者）：`begin(TITLE)` + `resumeSystem()` 重直到停转。
 *
 * 停转条件与消息格式照 Android `GameHost.pumpUntilTerminal`：只有 close
 * （`InputSinkClosedException`）、QUIT（`runtime.quitRequested`）、BLOCKED/FAILED 三类出口；
 * 其余 outcome（AWAIT_INPUT / CONTINUE / CALLED / REENTERED）照旧循环。
 *
 * **归属**：这条语义（哪些 outcome 算终局、失败串怎么拼）原本有三份潜在副本
 * （Android 宿主、预览工具、桌面产物）。按铁律 11 收到本模块一份：宿主只提供
 * [SessionHooks]，不再各写一套终局判据；失败串里的 CodeEE 位置格式也因此不会三处漂移。
 *
 * 只能在 VM 线程调一次（阻塞到终局）。
 */
fun runSessionLoop(session: GameSession, hooks: SessionHooks = SessionHooks()): Terminal =
    beginTerminal(session, hooks) ?: loopTerminal(session, hooks)

/**
 * `begin(TITLE)` 的终局：成功返回 null（继续跑循环），失败返回 [Terminal]。
 *
 * 用 `runCatching` 而不是 `try/catch` 分支：**任何**从 TITLE 链逃出来的异常都只有一个去处
 * ——变成可读的失败串交给宿主（不能让它从 VM 线程里出去，否则窗口停在半帧上、宿主也无法
 * 区分「还在跑」与「已经死了」）；关队列是唯一的例外，它属于正常退出。
 */
private fun beginTerminal(session: GameSession, hooks: SessionHooks): Terminal? {
    val outcome = runCatching { session.begin(BeginType.TITLE) }
    val thrown = outcome.exceptionOrNull()
    return when {
        thrown is InputSinkClosedException ->
            Terminal(TerminalKind.SHUTDOWN, thrown.message ?: MSG_SINK_CLOSED)
        thrown != null -> fail(hooks, "begin(TITLE) 异常：${thrown.message ?: thrown.javaClass.simpleName}")
        outcome.getOrDefault(false) -> null
        else -> fail(hooks, "begin(TITLE) 被拒：函数表里没有 SYSTEM_TITLE（产物与侧车不配对或产物是旁路编译档）")
    }
}

/** 重入循环直到 QUIT / 停转；正常退出走 [TerminalKind.QUIT]。 */
private fun loopTerminal(session: GameSession, hooks: SessionHooks): Terminal {
    while (!session.runtime.quitRequested) {
        stepTerminal(session, hooks)?.let { return it }
    }
    hooks.quit()
    return Terminal(TerminalKind.QUIT, null)
}

/**
 * 推进一次系统状态机，终局则返回 [Terminal]（否则 null = 继续循环）。
 *
 * 三处 `catch` 都是**分类**而不是「吞异常」：墙钟超限、宿主关队列、脚本异常各自要落成
 * 不同的终局类别，拆成更小的函数只会把同一段判据摊平到多个地方，读起来更碎。
 */
@Suppress("TooGenericExceptionCaught", "ReturnCount")
private fun stepTerminal(session: GameSession, hooks: SessionHooks): Terminal? {
    val startedNs = if (hooks.onStep != null) System.nanoTime() else 0L
    val step = try {
        session.resumeSystem()
    } catch (e: WallLimitExceeded) {
        return fail(hooks, e.message ?: "墙钟超限")
    } catch (e: InputSinkClosedException) {
        // 宿主收摊的规定动作，不是故障：不调 hooks.failure（宿主会把 failure 当异常上报）。
        return Terminal(TerminalKind.SHUTDOWN, e.message ?: MSG_SINK_CLOSED)
    } catch (t: Throwable) {
        return fail(hooks, vmError(t))
    }
    hooks.onStep?.invoke(System.nanoTime() - startedNs)
    hooks.progress()
    if (step.outcome != StepOutcome.BLOCKED && step.outcome != StepOutcome.FAILED) return null
    val blocker = step.blocker
    val msg = "系统状态机停在 ${step.from.name}：" +
        (blocker?.message ?: "未知阻塞") +
        "（${blocker?.evidence ?: "无证据"}）"
    hooks.failure(msg)
    return Terminal(TerminalKind.BLOCKED, msg)
}

/** 失败串里的 CodeEE 位置（诊断用；无位置的异常保持原格式）。 */
private fun vmError(t: Throwable): String {
    val where = (t as? com.kotera.port.core.err.CodeEE)?.let { e ->
        if (e.funcName == null && e.line < 0 && e.pc < 0) null
        else "@${e.funcName ?: "?"}#${e.line} (pc=${e.pc})"
    }
    return "VM 异常：${t.javaClass.simpleName}: ${t.message}" + (where?.let { " [$it]" } ?: "")
}

/** 落一条 [TerminalKind.ERROR] 终局（先报 failure，再给宿主返回值）。 */
private fun fail(hooks: SessionHooks, msg: String): Terminal {
    hooks.failure(msg)
    return Terminal(TerminalKind.ERROR, msg)
}

/** 关队列终局在异常没带消息时的兜底文案（宿主日志要能读懂）。 */
private const val MSG_SINK_CLOSED = "输入队列已关闭（宿主退出）"
