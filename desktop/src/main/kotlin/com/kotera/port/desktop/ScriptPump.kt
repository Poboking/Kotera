package com.kotera.port.desktop

import com.kotera.port.core.code.StepLimitExceeded
import com.kotera.port.core.err.CodeEE
import com.kotera.port.core.proc.BeginType
import com.kotera.port.core.proc.GameSession
import com.kotera.port.core.proc.InputSinkClosedException
import com.kotera.port.core.proc.StateStep
import com.kotera.port.core.proc.StepOutcome

/**
 * DS-2 桌面宿主的最小脚本泵：在独立守护线程上跑 core-vm 既有的
 * `beginStep(TITLE) -> resumeSystem()` 状态机，主线程按 `inputSink` 等待点喂输入。
 *
 * 与 core-vm 测试源集 `PhaseHeapLadderProbe` 的 VmPump 同形（只读参照，未改 core-vm），
 * 但本类位于 desktop 模块内，只调用 core-vm main 公共 API。
 *
 * 线程模型：脚本线程在输入等待点阻塞在 `resumeSystem()` 内；主线程 submit 后该线程
 * 继续跑到下一个等待点或终局。`lastStep` 只在一次 `resumeSystem()` 正常返回后更新，
 * 因此脚本停在等待点时它保留的是「进入阻塞前最后一个返回步」。
 */
class ScriptPump(private val session: GameSession) {

    /** 非 null = 脚本线程已终局（QUIT / FAILED / BLOCKED / 异常）。 */
    @Volatile
    var terminal: String? = null
        private set

    /** `beginStep(TITLE)` 首次正常返回的步（脚本在首个输入等待点阻塞时可能仍为 null）。 */
    @Volatile
    var firstReturnedStep: StateStep? = null
        private set

    /** 最近一次 `resumeSystem()` 返回的步。 */
    @Volatile
    var lastStep: StateStep? = null
        private set

    @Volatile
    var threadAlive: Boolean = true
        private set

    private val thread = Thread(::runLoop, "desktop-kotera-vm").apply { isDaemon = true }

    fun start() = thread.start()

    fun join(timeoutMs: Long) = thread.join(timeoutMs)

    private fun runLoop() {
        val rt = session.runtime
        try {
            var step = rt.beginStep(BeginType.TITLE)
            firstReturnedStep = step
            lastStep = step
            while (true) {
                if (rt.quitRequested) {
                    terminal = "QUIT_REQUESTED"
                    return
                }
                when (step.outcome) {
                    StepOutcome.FAILED -> {
                        terminal = "FAILED: ${step.blocker?.tuple() ?: step.evidence}"
                        return
                    }
                    StepOutcome.BLOCKED -> {
                        terminal = "BLOCKED: ${step.blocker?.kind} ${step.blocker?.message ?: ""}".trim()
                        return
                    }
                    else -> Unit
                }
                step = rt.resumeSystem()
                lastStep = step
            }
        } catch (e: InputSinkClosedException) {
            terminal = "INPUT_SINK_CLOSED: ${e.message}"
        } catch (e: StepLimitExceeded) {
            terminal = "STEP_LIMIT_EXCEEDED steps=${e.steps}: ${e.message}"
        } catch (e: CodeEE) {
            terminal = "CODE_EE: ${e.message}"
        } catch (t: Throwable) {
            terminal = "${t.javaClass.name}: ${t.message}"
        } finally {
            threadAlive = false
        }
    }
}
