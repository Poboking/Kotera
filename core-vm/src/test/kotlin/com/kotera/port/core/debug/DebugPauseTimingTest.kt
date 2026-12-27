package com.kotera.port.core.debug

import com.kotera.port.core.code.Assembler
import com.kotera.port.core.code.InfiniteLoopAlert
import com.kotera.port.core.code.InfiniteLoopAnswer
import com.kotera.port.core.code.Program
import com.kotera.port.core.code.VmConfig
import com.kotera.port.core.expr.StrLiteral
import com.kotera.port.core.proc.FuncMeta
import com.kotera.port.core.proc.FunctionTable
import com.kotera.port.core.proc.ProcessRuntime
import com.kotera.port.core.stmt.ExpressionArgument
import com.kotera.port.core.stmt.FunctionCode
import com.kotera.port.core.stmt.PrintSpec
import com.kotera.port.core.stmt.PrintStmt
import com.kotera.port.core.vars.VariableStore
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 调试暂停时长与墙钟/死循环闸的隔离（DEBUG-API v1 P0-B）的定向单测。
 *
 * 修复前的失效模式：断点/单步在语句前闸里 park 的时长被计入 VM 的段落墙钟
 * （`segStartMs`）与无进展起点（`noProgressStartMs`），于是一段本该被暂停保护的脚本
 * 在 resume 后把「停住的这几百毫秒」当成「本段落算了太久」，误触 `maxRunMillis`
 * （抛 `StepLimitExceeded`）或死循环告警。
 *
 * 修复后：语句前闸把 park 时长累加进 [ProcessRuntime.consumeDebugPausedNanos] 的累加器，
 * VM 主循环在 `executeStatement` 返回后取走并平移两个起点（与后台冻结同一口径）。
 *
 * ## 装置口径
 *
 * 真钟（`monotonicMs = null`，缺省 [com.kotera.port.core.code.FALLBACK_MONOTONIC_MS]）：
 * 暂停用 `Thread.sleep` 真的睡，墙钟读数也真的走 —— 这是唯一能复现「暂停被当成耗时」的场景
 * （注入宿主尺时那段真实睡眠未必进宿主读数，复现不了本 bug）。阈值取 [RUN_LIMIT_MS]，
 * 与真实执行时长留足余量，只让「暂停时长」明确越过阈值。
 */
class DebugPauseTimingTest {

    private companion object {
        /** 墙钟/死循环闸阈值：真实执行远低于它，暂停 [PAUSE_MS] 明确越过它。 */
        const val RUN_LIMIT_MS = 600L

        /** 调试器停顿时长：必须 > [RUN_LIMIT_MS]，且 ≫ 真实执行时长。 */
        const val PAUSE_MS = 1_000L

        /**
         * 迭代数：需 > 65536 指令（触发一次 `maxRunMillis` 的 65536 步检查点）且
         * > 10000 行（触发一次死循环告警采样）。每轮 5 条指令 ⇒ 13200 轮 = 66000 指令。
         */
        const val ITERATIONS = 13_200
    }

    private fun literalStr(s: String) = ExpressionArgument(StrLiteral(s))

    private fun printStmt(text: String = "spin"): PrintStmt =
        PrintStmt(PrintSpec.parse(FunctionCode.PRINTL)!!, literalStr(text), 1, FunctionCode.PRINTL.name)

    /** `N` 次语句 marker + 回边的有界循环（每轮一条 PRINTL，跑到 N 轮后 `_HALT`）。 */
    private fun loopProgram(iterations: Int): Program = Assembler.assemble(
        """
        .func main slots=4
          _SET_INT R0, 0
          _SET_INT R1, 1
          _SET_INT R3, $iterations
        loop:
          PRINTL stmt#0
          _ADD R0, R0, R1
          _LT R2, R0, R3
          _JUMP_IF_FALSE R2, done
          _JUMP loop
        done:
          _HALT
        """.trimIndent(),
        statements = listOf(printStmt()),
    )

    /**
     * 真钟宿主：`maxRunMillis` / `infiniteLoopAlertTimeMs` 都设 [RUN_LIMIT_MS]；
     * 死循环告警通道只记录、返回 [InfiniteLoopAnswer.NoUi]（不中止、不挂死），
     * 用来断言「暂停时长没有触发死循环」。
     */
    private fun runtime(program: Program, alerts: MutableList<InfiniteLoopAlert>): ProcessRuntime =
        ProcessRuntime(
            program,
            VariableStore(),
            FunctionTable(listOf(FuncMeta(index = 0, key = "MAIN", name = "MAIN"))),
            VmConfig(
                maxStepsPerRun = Long.MAX_VALUE,
                maxRunMillis = RUN_LIMIT_MS,
                infiniteLoopAlertTimeMs = RUN_LIMIT_MS,
            ),
            infiniteLoopPrompt = { alert ->
                alerts.add(alert)
                InfiniteLoopAnswer.NoUi
            },
        )

    // ------------------------------------------------------------------
    // 首个断点 park [PAUSE_MS] 后 resume：不误触墙钟闸、不触发死循环、整条循环跑完
    // ------------------------------------------------------------------

    @Test
    fun `断点停住数百毫秒不误触墙钟与死循环闸且照常跑完`() {
        val alerts = ArrayList<InfiniteLoopAlert>()
        val rt = runtime(loopProgram(ITERATIONS), alerts)
        // 只在第一条语句上落停（模拟调试器在断点停一下），其余语句放行。
        val firstOnly = AtomicBoolean(true)
        rt.beforeStatementProbe = BeforeStatementProbe { if (firstOnly.getAndSet(false)) true else false }

        val thrown = AtomicReference<Throwable?>(null)
        val t = thread(name = "debugpause-timing-vm") {
            try {
                rt.execute()
            } catch (e: Throwable) {
                thrown.set(e)
            }
        }
        try {
            val paused = rt.awaitPaused(10_000)
            assertNotNull(paused, "首个断点必须真停住（否则本条用例测不到计时补偿）")
            // 调试器停顿：远超 RUN_LIMIT_MS。修复前这段时长会被算进段落墙钟。
            Thread.sleep(PAUSE_MS)
            rt.resume()

            t.join(30_000)
            assertFalse(t.isAlive, "VM 未在 30s 内跑完")
            assertNull(thrown.get(), "断点停住的时长不该计入墙钟/死循环闸，实际抛出：${thrown.get()}")
            assertTrue(alerts.isEmpty(), "断点停住不该触发死循环告警，实际 ${alerts.size} 次")
            assertEquals(
                ITERATIONS,
                rt.output.count { it == '\n' },
                "断点恢复后必须把整条循环（每条语句一个 PRINTL）跑完",
            )
        } finally {
            t.interrupt()
            t.join(2_000)
        }
    }
}
