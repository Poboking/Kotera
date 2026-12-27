package com.kotera.port.core.proc

import com.kotera.port.core.code.Program
import com.kotera.port.core.code.VmConfig
import com.kotera.port.core.compile.ErbProgramCompiler
import com.kotera.port.core.compile.ExprCallTable
import com.kotera.port.core.compile.FuncSig
import com.kotera.port.core.expr.OperandType
import com.kotera.port.core.host.LineBufferConsoleSink
import com.kotera.port.core.lexer.LineKind
import com.kotera.port.core.lexer.LogicalLine
import com.kotera.port.core.stmt.LineParser
import com.kotera.port.core.stmt.Statement
import com.kotera.port.core.stmt.SymbolTable
import com.kotera.port.core.vars.VariableStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * ASYNC-A2 切场景代际钩子验收（core-vm 侧）。
 *
 * 钉死三件事：
 * 1. 通道分离：`ConsoleBeginHost.onSceneChanged` 只触发 `onSceneChangedHook`，
 *    绝不串到读档 `onSaveLoadedHook` / 新局 `onNewGameStartedHook`，反向亦然；
 * 2. 语句边界：`ProcessRuntime.requestSceneChange()` 置位后，在第一条语句体执行前的
 *    `executeCore` 顶部被一次性消费（时序 = 场景切换完成之后、下一条语句执行之前）；
 * 3. 幂等：同一次切换重复 `requestSceneChange()` 只回调一次（布尔标志不累积、不造成代际乱跳），
 *    未请求时语句正常执行也绝不触发。
 *
 * 读档/新局的既有触发点（BeginFlow.stepEventLoad / 新局收尾）不在本测重跑，
 * 通道互不串由第 1 项在宿主面直接断言。
 */
class SceneChangedHookTest {

    private fun newSink(): LineBufferConsoleSink =
        LineBufferConsoleSink(clientWidth = 136, printCWidth = 25, maxLines = 900)

    // ------------------------------------------------------------------
    // 1. ConsoleBeginHost 三通道互不串
    // ------------------------------------------------------------------

    @Test
    fun `切场景钩子只由 onSceneChanged 触发 不串读档与新局通道`() {
        val host = ConsoleBeginHost(QueueInputSink(), newSink())
        var scene = 0
        var save = 0
        var newGame = 0
        host.onSceneChangedHook = { scene++ }
        host.onSaveLoadedHook = { save++ }
        host.onNewGameStartedHook = { newGame++ }

        host.onSceneChanged()
        assertEquals(1, scene)
        assertEquals(0, save, "切场景不得触发读档通道")
        assertEquals(0, newGame, "切场景不得触发新局通道")

        host.onSaveLoaded()
        assertEquals(1, save)
        assertEquals(1, scene, "读档不得回头触发切场景")
        assertEquals(0, newGame, "读档不得触发新局通道")

        host.onNewGameStarted()
        assertEquals(1, newGame)
        assertEquals(1, scene, "新局不得触发切场景")
        assertEquals(1, save, "新局不得触发读档通道")
    }

    @Test
    fun `未挂切场景 hook 时 onSceneChanged 静默不抛`() {
        val host = ConsoleBeginHost(QueueInputSink(), newSink())
        host.onSceneChanged() // 无 hook：runCatching 兜底，必须不外抛
    }

    // ------------------------------------------------------------------
    // 2/3. ProcessRuntime 语句边界消费 + 幂等
    // ------------------------------------------------------------------

    /** 记录回调次数，并在回调当下快照控制台，证明 hook 先于第一条 PRINTL 语句体。 */
    private class TimingBeginHost(private val sink: LineBufferConsoleSink) : BeginHost {
        var sceneCalls: Int = 0
        var firstPrintAlreadyOnScreen: Boolean = false

        override fun onSceneChanged() {
            sceneCalls++
            val text = sink.snapshot().joinToString("") { line ->
                line.segments.joinToString("") { it.text }
            }
            firstPrintAlreadyOnScreen = text.contains("A")
        }
    }

    private class CountingBeginHost : BeginHost {
        var sceneCalls: Int = 0
        override fun onSceneChanged() { sceneCalls++ }
    }

    private fun parse(vararg lines: String): List<Statement> {
        val p = LineParser(
            SymbolTable()
                .declareVariable("AI对话返回信息", OperandType.STR, 0)
                .declareVariable("返回对话", OperandType.STR, 0),
        )
        return lines.mapIndexed { i, text ->
            val kind = when {
                text.startsWith("@") -> LineKind.FUNCTION_LABEL
                text.startsWith("$") -> LineKind.GOTO_LABEL
                text.startsWith("#") -> LineKind.SHARP
                else -> LineKind.CODE
            }
            p.parseLogicalLine(LogicalLine(kind, "场景.erb", i + 1, text))
        }.filterNotNull()
    }

    private fun compileDemo(): Program {
        val c = ErbProgramCompiler()
        c.compileFunction(
            FuncSig("SCENE_DEMO", 0),
            parse(
                "@SCENE_DEMO",
                "PRINTL \"A\"",
                "PRINTL \"B\"",
            ),
            setOf(),
            ExprCallTable(),
        )
        return c.build("SCENE_DEMO")
    }

    private data class RunResult(
        val runtime: ProcessRuntime,
        val sink: LineBufferConsoleSink,
        val host: BeginHost,
    )

    private fun runDemo(
        host: BeginHost,
        sink: LineBufferConsoleSink,
        requestBeforeRun: Boolean,
        requestTwice: Boolean = false,
    ): RunResult {
        val program = compileDemo()
        val store = VariableStore()
        val rt = ProcessRuntime(
            program,
            store,
            FunctionTable(emptyList()),
            VmConfig(maxStepsPerRun = 100_000),
            consoleSink = sink,
            beginHost = host,
        )
        if (requestBeforeRun) {
            rt.requestSceneChange()
            if (requestTwice) rt.requestSceneChange()
        }
        rt.execute()
        return RunResult(rt, sink, host)
    }

    private fun sinkText(sink: LineBufferConsoleSink): String =
        sink.snapshot().joinToString("") { line ->
            line.segments.joinToString("") { it.text }
        }

    @Test
    fun `requestSceneChange 在首条语句体执行前触发一次 重复置位不累积`() {
        val sink = newSink()
        val host = TimingBeginHost(sink)
        val result = runDemo(host, sink, requestBeforeRun = true, requestTwice = true)

        assertEquals(1, host.sceneCalls, "布尔标志一次性消费：同一次切换重复 request 不得多次回调")
        assertFalse(
            host.firstPrintAlreadyOnScreen,
            "回调必须落在第一条 PRINTL 语句体执行之前（此刻 A 尚未上屏）",
        )
        val text = sinkText(result.sink)
        assertTrue(text.contains("A") && text.contains("B"), "切场景边界不得影响后续语句正常执行：A/B 都应输出")
    }

    @Test
    fun `未请求切场景时语句执行不触发 onSceneChanged`() {
        val host = CountingBeginHost()
        runDemo(host, newSink(), requestBeforeRun = false)
        assertEquals(0, host.sceneCalls, "无 requestSceneChange 时不得凭空触发切场景回调")
    }

    @Test
    fun `切场景回调异常被吞 不影响语句继续执行`() {
        val throwing = object : BeginHost {
            override fun onSceneChanged() { throw IllegalStateException("boom") }
        }
        val result = runDemo(throwing, newSink(), requestBeforeRun = true)
        val text = sinkText(result.sink)
        assertTrue(text.contains("A") && text.contains("B"), "回调异常隔离后语句仍正常跑完")
    }
}
