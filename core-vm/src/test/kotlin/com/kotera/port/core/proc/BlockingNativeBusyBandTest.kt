package com.kotera.port.core.proc

import com.kotera.port.core.code.Program
import com.kotera.port.core.code.VmConfig
import com.kotera.port.core.compile.ErbProgramCompiler
import com.kotera.port.core.compile.ExprCallTable
import com.kotera.port.core.compile.FuncSig
import com.kotera.port.core.expr.OperandType
import com.kotera.port.core.fn.BlockingNativeMethod
import com.kotera.port.core.fn.NativeMethod
import com.kotera.port.core.fn.nativeMethods
import com.kotera.port.core.fn.prefillSharpLinks
import com.kotera.port.core.host.BusyIndicator
import com.kotera.port.core.host.LineBufferConsoleSink
import com.kotera.port.core.lexer.LineKind
import com.kotera.port.core.lexer.LogicalLine
import com.kotera.port.core.stmt.LineParser
import com.kotera.port.core.stmt.Statement
import com.kotera.port.core.stmt.SymbolTable
import com.kotera.port.core.vars.DimSpec
import com.kotera.port.core.vars.VariableStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * 阻塞型本机方法（[BlockingNativeMethod]）在 `CALLSHARP` 调用窗内的忙碌横带契约。
 *
 * 病根：`CALLSHARP` 是**同步**语句，方法本体在 VM 线程上等到返回；这期间页中检查点不再发，
 * 控制台的长页忙碌横带（`少女祈祷中`）连同 VM 线程一起冻住 —— 玩家看到「整屏不动」。
 * AI 对话每次行动结束都要打一次网络，所以这一步必现。
 *
 * 本类钉四条：
 * 1. **调用窗内必有指示器**，且是**运行中读数**（`startedAtNanos != 0`）—— 只写 `elapsedMs`
 *    的检查点读数在阻塞期间不会前进，横带等于冻住；
 * 2. **读数按读侧时钟推进**：进去那一刻的起点 + 1.5 s ⇒ 已跑 ≥ 1 s（绘制闸开始上屏）；
 * 3. **不冲掉长页自己的读数**：进去之前那条（已跑 5 s）在调用窗内仍从 5 s 起算，
 *    出来原样放回 —— 否则横带会闪一下再回来、调用结束后又被凭空熄掉；
 * 4. **快方法零改动**：没标 [BlockingNativeMethod] 的方法连读都不读，指示器原样不碰。
 */
class BlockingNativeBusyBandTest {

    private fun parse(vararg lines: String): List<Statement> {
        val p = LineParser(
            SymbolTable()
                .declareVariable("模型API", OperandType.STR, 0)
                .declareVariable("模型Key", OperandType.STR, 0)
                .declareVariable("模型名称", OperandType.STR, 0)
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
            p.parseLogicalLine(LogicalLine(kind, "对话调用.erb", i + 1, text))
        }.filterNotNull()
    }

    private fun compileChat(): Program {
        val c = ErbProgramCompiler()
        c.compileFunction(
            FuncSig("CHAT_LIKE", 0),
            parse(
                "@CHAT_LIKE",
                "CALLSHARP Chat(AI对话返回信息, 返回对话)",
            ),
            setOf(),
            ExprCallTable(),
        )
        return c.build("CHAT_LIKE")
    }

    private fun newStore(): VariableStore {
        val store = VariableStore()
        for (name in listOf("模型API", "模型Key", "模型名称", "AI对话返回信息", "返回对话")) {
            store.declareUserVar(DimSpec(name, isStr = true, dims = IntArray(0), isGlobal = true))
        }
        return store
    }

    private fun newSink(): LineBufferConsoleSink =
        LineBufferConsoleSink(clientWidth = 136, printCWidth = 25, maxLines = 900)

    private fun run(program: Program, store: VariableStore, sink: LineBufferConsoleSink): ProcessRuntime {
        assertEquals(emptyList(), prefillSharpLinks(store.aux, program), "本钉必须走已注册路径")
        val rt = ProcessRuntime(
            program,
            store,
            FunctionTable(emptyList()),
            VmConfig(maxStepsPerRun = 100_000),
            consoleSink = sink,
        )
        rt.execute()
        return rt
    }

    @Test
    fun `调用窗内点亮运行中读数 返回后放回原值`() {
        val program = compileChat()
        val store = newStore()
        val sink = newSink()
        var seenInside: BusyIndicator? = null
        // 长页自己的横带：已跑 5 s。
        val pageBand = BusyIndicator(5_000L)
        sink.setBusyIndicator(pageBand)
        nativeMethods(store.aux).register(
            "Chat",
            BlockingNativeMethod(
                NativeMethod { args ->
                    seenInside = sink.busyIndicator()
                    args[1].strValue = "回复"
                },
            ),
        )

        run(program, store, sink)

        val inside = assertNotNull(seenInside, "调用窗内必须持有指示器（否则阻塞期间没有任何反馈）")
        assertTrue(inside.startedAtNanos != 0L, "必须是运行中读数；只有 elapsedMs 的检查点读数不会前进")
        assertEquals(5_000L, inside.elapsedMs, "长页已跑时长必须原样带进调用窗，不许冲回 0")
        val atOneAndHalfSecond = inside.elapsedAt(inside.startedAtNanos + 1_500_000_000L)
        assertTrue(
            atOneAndHalfSecond >= BusyIndicator.MIN_ELAPSED_MS,
            "读侧时钟推进 1.5 s 后必须越过绘制闸：实际 $atOneAndHalfSecond",
        )
        assertEquals(pageBand, sink.busyIndicator(), "调用结束后必须原样放回调用前的读数")
        assertEquals("回复", store.readStr("返回对话", LongArray(0)), "调用窗包装不得影响出参回写")
    }

    @Test
    fun `运行中形态的旧读数按已跑时长带进调用窗 不冲回 0`() {
        val program = compileChat()
        val store = newStore()
        val sink = newSink()
        var seenInside: BusyIndicator? = null
        // 长页自己已经在跑的横带：运行中形态（起点戳 3 s 前），elapsedMs 字段本身恒 0。
        val pageBand = BusyIndicator.startedNow(System.nanoTime() - 3_000_000_000L)
        sink.setBusyIndicator(pageBand)
        nativeMethods(store.aux).register(
            "Chat",
            BlockingNativeMethod(
                NativeMethod { args ->
                    seenInside = sink.busyIndicator()
                    args[1].strValue = "回复"
                },
            ),
        )

        run(program, store, sink)

        val inside = assertNotNull(seenInside)
        assertTrue(inside.startedAtNanos != 0L)
        assertTrue(
            inside.elapsedMs >= 2_500L,
            "基线必须取旧读数的 elapsedAt()（已跑 ≈3 s），不许拿恒 0 的 elapsedMs 把横带冲回 0：实际 ${inside.elapsedMs}",
        )
        assertEquals(pageBand, sink.busyIndicator(), "调用结束后必须原样放回")
    }

    @Test
    fun `没有旧读数时 调用结束回 null`() {
        val program = compileChat()
        val store = newStore()
        val sink = newSink()
        var seenInside: BusyIndicator? = null
        nativeMethods(store.aux).register(
            "Chat",
            BlockingNativeMethod(
                NativeMethod {
                    seenInside = sink.busyIndicator()
                },
            ),
        )

        run(program, store, sink)

        assertEquals(0L, assertNotNull(seenInside, "调用窗内必须有指示器").elapsedMs)
        assertNull(sink.busyIndicator(), "没有旧读数时调用结束必须清成 null")
    }

    @Test
    fun `快方法不碰指示器`() {
        val program = compileChat()
        val store = newStore()
        val sink = newSink()
        val pageBand = BusyIndicator(7_000L)
        sink.setBusyIndicator(pageBand)
        var seenInside: BusyIndicator? = null
        nativeMethods(store.aux).register(
            "Chat",
            NativeMethod { seenInside = sink.busyIndicator() },
        )

        run(program, store, sink)

        assertSame(pageBand, seenInside, "未标记的方法不许改写指示器")
        assertSame(pageBand, sink.busyIndicator(), "未标记的方法不许在调用结束后清指示器")
    }
}
