package com.kotera.port.core.proc

import com.kotera.port.core.code.Program
import com.kotera.port.core.code.VmConfig
import com.kotera.port.core.compile.ErbProgramCompiler
import com.kotera.port.core.compile.ExprCallTable
import com.kotera.port.core.compile.FuncSig
import com.kotera.port.core.expr.OperandType
import com.kotera.port.core.fn.NativeMethodRegistry
import com.kotera.port.core.fn.NativeParam
import com.kotera.port.core.fn.nativeMethods
import com.kotera.port.core.host.LineBufferConsoleSink
import com.kotera.port.core.lexer.LineKind
import com.kotera.port.core.lexer.LogicalLine
import com.kotera.port.core.loader.BootMetadata
import com.kotera.port.core.stmt.LineParser
import com.kotera.port.core.stmt.Statement
import com.kotera.port.core.stmt.SymbolTable
import com.kotera.port.core.vars.VariableStore
import com.kotera.port.modapi.SceneSignal
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

/**
 * ASYNC-B2 切场景扳机「Mod / 剧本显式调用」验收（core-vm 侧，桌面 JVM）。
 *
 * 两条显式路径都收敛到既有 [ProcessRuntime.requestSceneChange]，再由语句边界钩子回调宿主：
 * - T1/T2：Mod Kotlin facade（[SceneSignal] 端口 → [ProcessRuntimeSceneSignal]）在语句边界前
 *   扣扳机，[ConsoleBeginHost.onSceneChangedHook] 恰好一次、且先于下一条语句体；同边界前连调合并。
 * - T3：剧本 CALLSHARP 入口 `SCENECHANGED` 的方法工厂键集合、大小写归一注册与调用消费。
 * - T4：[GameSession] 构造期把 `SCENECHANGED` 注册进本会话 aux 注册表，并把 runtime 挂进
 *   app 装配槽（真实构造 GameSession，夹具照 GameSessionStageMarkTest 的合成 program + 空目录）。
 *
 * 不跑游戏、不读语料；时序装置复用 [SceneChangedHookTest] 的两语句脚本与 sink 快照。
 */
class SceneSignalModTriggerTest {

    private fun newSink(): LineBufferConsoleSink =
        LineBufferConsoleSink(clientWidth = 136, printCWidth = 25, maxLines = 900)

    private fun sinkText(sink: LineBufferConsoleSink): String =
        sink.snapshot().joinToString("") { line ->
            line.segments.joinToString("") { it.text }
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

    private fun buildRuntime(
        host: BeginHost,
        sink: LineBufferConsoleSink,
        store: VariableStore = VariableStore(),
    ): ProcessRuntime = ProcessRuntime(
        compileDemo(),
        store,
        FunctionTable(emptyList()),
        VmConfig(maxStepsPerRun = 100_000),
        consoleSink = sink,
        beginHost = host,
    )

    /** T1：Mod 端口链路——钩子恰好一次，且回调发生在「下一条语句执行前」。 */
    @Test
    fun `T1 Mod 端口在语句边界前触发 ConsoleBeginHost 钩子一次 且先于下一条语句体`() {
        val sink = newSink()
        val host = ConsoleBeginHost(QueueInputSink(), sink)
        var calls = 0
        var aOnScreenAtCallback = false
        host.onSceneChangedHook = {
            calls++
            // 回调当下快照控制台：若 A 已上屏，说明钩子落在第一条 PRINTL 语句体之后（错误时序）。
            aOnScreenAtCallback = sinkText(sink).contains("A")
        }
        val rt = buildRuntime(host, sink)

        // 假 Mod：生产中 ModContextImpl.sceneSignal 给出的就是同一适配器；这里直接面向端口调用。
        val signal: SceneSignal = ProcessRuntimeSceneSignal(rt)
        signal.notifySceneChanged()
        rt.execute()

        assertEquals(1, calls, "Mod 显式扣一次扳机必须恰好回调一次宿主钩子")
        assertFalse(
            aOnScreenAtCallback,
            "钩子必须在第一条 PRINTL 语句体执行前（此刻 A 尚未上屏）",
        )
        val text = sinkText(sink)
        assertTrue(text.contains("A") && text.contains("B"), "切场景边界不得影响后续语句正常执行：A/B 都应输出")
    }

    /** T2：同一语句边界前连调 3 次，布尔标志合并为一次回调。 */
    @Test
    fun `T2 同一语句边界前连调三次 notifySceneChanged 钩子只回调一次`() {
        val sink = newSink()
        val host = ConsoleBeginHost(QueueInputSink(), sink)
        var calls = 0
        host.onSceneChangedHook = { calls++ }
        val rt = buildRuntime(host, sink)

        val signal: SceneSignal = ProcessRuntimeSceneSignal(rt)
        repeat(3) { signal.notifySceneChanged() }
        rt.execute()

        assertEquals(1, calls, "同一语句边界前重复调用必须合并为一次（布尔标志不累积）")
    }

    /** T3：CALLSHARP 工厂键集合、大小写归一注册、调用后消费者触发一次。 */
    @Test
    fun `T3 CALLSHARP 工厂键集合 大小写归一注册 调用后消费者触发一次`() {
        val sink = newSink()
        val host = ConsoleBeginHost(QueueInputSink(), sink)
        var calls = 0
        host.onSceneChangedHook = { calls++ }
        val rt = buildRuntime(host, sink)

        val methods = sceneSignalMethods(rt)
        assertEquals(setOf(METHOD_SCENE_CHANGED), methods.keys)
        assertEquals(setOf("SCENECHANGED"), methods.keys)

        val registry = NativeMethodRegistry()
        for ((name, method) in methods) registry.register(name, method)
        assertTrue(registry.find("SCENECHANGED") != null, "大写名 find 必须命中")
        assertTrue(registry.has("scenechanged"), "小写名 has 经 uppercase 归一必须命中")

        // 等价剧本 CALLSHARP SCENECHANGED 解析到的方法体：忽略实参，只置位 requestSceneChange。
        registry.find("SCENECHANGED")!!.execute(emptyArray<NativeParam>())
        rt.execute()

        assertEquals(1, calls, "NativeMethod 调用置位后，标志在语句边界被消费一次")
    }

    /** T4：GameSession 构造期注册 + app 装配槽（真实构造，夹具照 GameSessionStageMarkTest）。 */
    @Test
    fun `T4 GameSession 构造期已注册 SCENECHANGED 并把 runtime 挂进 app 装配槽`(@TempDir dir: Path) {
        val f = fixture()
        val session = GameSession(
            gameRoot = dir,
            program = f.program,
            metadata = f.metadata,
            consoleWidth = 199,
            randSeed = 20260226L,
        )
        try {
            assertTrue(
                nativeMethods(session.store.aux).has("SCENECHANGED"),
                "会话构造期必须把 CALLSHARP 入口注册进本会话 store.aux 注册表",
            )
            assertSame(
                session.runtime,
                session.store.aux.peek<ProcessRuntime>(SCENE_SIGNAL_RUNTIME_SLOT),
                "会话 runtime 必须挂进 aux 槽，供 app ModRuntimeAssembly 包成 SceneSignal",
            )
        } finally {
            session.close()
        }
    }

    private data class Fixture(val program: Program, val metadata: BootMetadata)

    private fun fixture(): Fixture {
        val parser = LineParser(SymbolTable())
        val lines = listOf(
            LogicalLine(LineKind.FUNCTION_LABEL, "TEST.ERB", 1, "@SYSTEM_TITLE"),
            LogicalLine(LineKind.CODE, "TEST.ERB", 2, "PRINTL HELLO"),
        )
        val statements = lines.mapNotNull { parser.parseLogicalLine(it) }
        val compiler = ErbProgramCompiler()
        val function = compiler.compileFunction(
            FuncSig("SYSTEM_TITLE"),
            statements,
            setOf("SYSTEM_TITLE"),
        )
        val program = compiler.build("SYSTEM_TITLE")
        val metadata = BootMetadata(
            labels = emptyMap(),
            dataSections = emptyMap(),
            globalDims = emptyList(),
            privateDims = emptyList(),
            functions = listOf(
                FuncMeta(
                    index = function.index,
                    key = "SYSTEM_TITLE",
                    name = "SYSTEM_TITLE",
                    defIndex = 0,
                    position = "TEST.ERB:1",
                ),
            ),
            fileByKey = emptyMap(),
        )
        return Fixture(program, metadata)
    }
}
