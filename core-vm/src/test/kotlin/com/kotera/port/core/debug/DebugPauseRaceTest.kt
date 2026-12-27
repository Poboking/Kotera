package com.kotera.port.core.debug

import com.kotera.port.core.code.Assembler
import com.kotera.port.core.code.Program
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
import java.util.concurrent.TimeUnit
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
 * 暂停握手竞态（DEBUG-API v1 P0-A）的定向单测。
 *
 * 修复前的失效模式：`requestPause()` 登记的是「下一个边界停住」，VM 在语句前闸里
 * `takePending()` 取走后、还没走到 `park()` 时，宿主若立刻 `resume()`，旧的
 * `resumeRequested` 布尔位**只被下一次 park 清、不被这次 resume 消费**，于是 VM 仍会
 * 停在一代已经恢复的请求上（停在一条永远不会再来的 resume）。
 *
 * 修复后：`resume()` 推进单调的恢复代数并把登记代数写进待办请求；park 拿到期望代数后
 * 先比一次，代数前进就按「已恢复」返回。两条窗口（请求被取走后 resume / 探针执行期间
 * resume）都被覆盖。
 */
class DebugPauseRaceTest {

    private fun literalStr(s: String) = ExpressionArgument(StrLiteral(s))

    private fun printStmt(text: String = "spin"): PrintStmt =
        PrintStmt(PrintSpec.parse(FunctionCode.PRINTL)!!, literalStr(text), 1, FunctionCode.PRINTL.name)

    /** `N` 次语句 marker + 回边的有界循环（跑到 N 条 PRINTL 后 `_HALT`）。 */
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

    private fun runtime(program: Program): ProcessRuntime =
        ProcessRuntime(
            program,
            VariableStore(),
            FunctionTable(listOf(FuncMeta(index = 0, key = "MAIN", name = "MAIN"))),
        )

    // ------------------------------------------------------------------
    // 控制器级：resume 清掉尚未消费的待办请求
    // ------------------------------------------------------------------

    @Test
    fun `resume 清掉尚未消费的待办请求`() {
        val ctl = DebugPauseController()
        ctl.request(PauseReason.STEP)
        ctl.resume()
        assertNull(ctl.takePending(), "resume 后待办请求必须被清，否则会停在一代已恢复的请求上")
    }

    // ------------------------------------------------------------------
    // 控制器级：请求被 take 走之后才 resume ⇒ park 判过期、不落停、不推代
    // ------------------------------------------------------------------

    @Test
    fun `请求被取走后 resume 再 park 按已恢复返回且不落停不推代`() {
        val ctl = DebugPauseController()
        ctl.request(PauseReason.STEP)
        val taken = ctl.takePending()!!
        ctl.resume()
        // 期望代数是登记时的旧值（0），当前代数已前进到 1 ⇒ 过期落停。
        assertTrue(ctl.park(taken.reason, 0, null, taken.epoch), "期望代数已过期 ⇒ 正常恢复")
        assertFalse(ctl.isPaused, "过期的 park 不许落停")
        assertEquals(0L, ctl.pauseState().generation, "过期落停不许推代")
    }

    // ------------------------------------------------------------------
    // 端到端：探针执行期间 resume ⇒ VM 不再停在过期请求上
    // ------------------------------------------------------------------

    @Test
    fun `探针执行期间 resume 后 VM 不再停在过期请求上`() {
        val rt = runtime(loopProgram(50))
        val probeEntered = CountDownLatch(1)
        val releaseProbe = CountDownLatch(1)
        val blocked = AtomicBoolean(false)
        rt.beforeStatementProbe = BeforeStatementProbe {
            // 只在第一条语句上卡住：模拟「探针正在判定」时宿主恢复。
            if (blocked.compareAndSet(false, true)) {
                probeEntered.countDown()
                releaseProbe.await(10, TimeUnit.SECONDS)
            }
            false
        }
        rt.requestPause(PauseReason.STEP)

        val thrown = AtomicReference<Throwable?>(null)
        val t = thread(name = "debugpause-race-vm") {
            try {
                rt.execute()
            } catch (e: Throwable) {
                thrown.set(e)
            }
        }
        try {
            assertTrue(probeEntered.await(10, TimeUnit.SECONDS), "探针必须被调到（否则测不到窗口）")
            // 探针仍卡着、park 还没发生：宿主此刻恢复，这一代请求就此作废。
            rt.resume()
            releaseProbe.countDown()
            t.join(10_000)
            assertFalse(t.isAlive, "VM 未在 10s 内跑完")
            assertNull(thrown.get(), "VM 应正常跑完，不应抛出：${thrown.get()}")
            assertFalse(rt.pauseState().paused, "过期请求不得落停")
            assertEquals(0L, rt.pauseState().generation, "自始至终没落停过 ⇒ generation 仍为 0")
            assertEquals(50, rt.output.count { it == '\n' }, "恢复后必须把整条循环跑完")
        } finally {
            releaseProbe.countDown()
            t.interrupt()
            t.join(2_000)
        }
    }

    // ------------------------------------------------------------------
    // 正常路径：请求后不 resume ⇒ 真停住；resume 后跑完
    // ------------------------------------------------------------------

    @Test
    fun `正常请求真停住且 resume 后跑完`() {
        val rt = runtime(loopProgram(50))
        rt.requestPause(PauseReason.BREAKPOINT)
        val thrown = AtomicReference<Throwable?>(null)
        val t = thread(name = "debugpause-normal-vm") {
            try {
                rt.execute()
            } catch (e: Throwable) {
                thrown.set(e)
            }
        }
        try {
            val paused = rt.awaitPaused(10_000)
            assertNotNull(paused, "请求后必须真的停住")
            assertEquals(1L, paused.generation, "首代 = 1")
            assertEquals(PauseReason.BREAKPOINT, paused.reason)
            assertTrue(paused.paused)

            rt.resume()
            t.join(10_000)
            assertFalse(t.isAlive, "resume 后 VM 未在 10s 内跑完")
            assertNull(thrown.get(), "VM 应正常跑完，不应抛出：${thrown.get()}")
            assertFalse(rt.pauseState().paused, "恢复后 paused 必须为 false")
            assertEquals(50, rt.output.count { it == '\n' }, "恢复后必须把整条循环跑完")
        } finally {
            t.interrupt()
            t.join(2_000)
        }
    }

    // ------------------------------------------------------------------
    // T8：生命周期解冻只放行已停住的 park，不撤销调试请求
    // ------------------------------------------------------------------

    @Test
    fun `release 不撤销尚未消费的待办请求`() {
        val ctl = DebugPauseController()
        ctl.request(PauseReason.STEP)
        ctl.release()
        assertNotNull(ctl.takePending(), "解冻不是恢复请求：待办请求必须还在")
    }

    @Test
    fun `解冻先到时不吞掉已登记的暂停请求`() {
        val rt = runtime(loopProgram(20))
        rt.requestPause(PauseReason.STEP)
        rt.setBackgroundPaused(false) // 生命周期解冻先发生：不得顺手撤销调试请求
        val thrown = AtomicReference<Throwable?>(null)
        val t = thread(name = "debugpause-release-vm") {
            try {
                rt.execute()
            } catch (e: Throwable) {
                thrown.set(e)
            }
        }
        try {
            val paused = rt.awaitPaused(10_000)
            assertNotNull(paused, "解冻先到也不得吞掉已登记的暂停请求")
            assertEquals(PauseReason.STEP, paused.reason)
            rt.resume()
            t.join(10_000)
            assertFalse(t.isAlive, "resume 后 VM 未在 10s 内跑完")
            assertNull(thrown.get(), "VM 应正常跑完，不应抛出：${thrown.get()}")
        } finally {
            t.interrupt()
            t.join(2_000)
        }
    }
}
