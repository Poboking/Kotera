package com.kotera.port.core.proc

import com.kotera.port.core.code.Program
import com.kotera.port.core.code.VmConfig
import com.kotera.port.core.compile.ErbProgramCompiler
import com.kotera.port.core.compile.ExprCallTable
import com.kotera.port.core.compile.FuncSig
import com.kotera.port.core.expr.OperandType
import com.kotera.port.core.fn.BlockingNativeMethod
import com.kotera.port.core.fn.NativeMethod
import com.kotera.port.core.fn.NativeParam
import com.kotera.port.core.fn.nativeMethods
import com.kotera.port.core.fn.prefillSharpLinks
import com.kotera.port.core.host.LineBufferConsoleSink
import com.kotera.port.core.host.async.AsyncCallContext
import com.kotera.port.core.host.async.AsyncCancelledException
import com.kotera.port.core.host.async.AsyncDispatcher
import com.kotera.port.core.host.async.AsyncEvent
import com.kotera.port.core.host.async.AsyncEventSink
import com.kotera.port.core.host.async.AsyncNativeMethod
import com.kotera.port.core.host.async.CancellationToken
import com.kotera.port.core.host.async.StreamSink
import com.kotera.port.core.host.async.SuspendSyncRunner
import com.kotera.port.core.host.async.installAsyncDispatcher
import com.kotera.port.core.lexer.LineKind
import com.kotera.port.core.lexer.LogicalLine
import com.kotera.port.core.stmt.LineParser
import com.kotera.port.core.stmt.Statement
import com.kotera.port.core.stmt.SymbolTable
import com.kotera.port.core.vars.DimSpec
import com.kotera.port.core.vars.VariableStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * CALLSHARP 异步分支在真 ProcessRuntime 链上的契约钉（ASYNC-A 第一期）。
 *
 * 覆盖任务要求的：
 * ② 流式完成后临时行清空，且正式输出与不开流式（同步降级）逐字节相同；
 * ⑥ 无 AsyncDispatcher 时 AsyncNativeMethod 静默降级为 VM 线程同步执行，行为等价
 *    今日 BlockingNativeMethod（出参回写、横带点亮/放回、正式输出一致）。
 *
 * ①③④⑤⑦ 在 host/async/AsyncWaitTest 直接对等待循环覆盖。
 */
class AsyncCallSharpTest {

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
            p.parseLogicalLine(LogicalLine(kind, "对话调用.erb", i + 1, text))
        }.filterNotNull()
    }

    /** CALLSHARP Chat 后紧跟 PRINTL 出参，便于对拍正式输出。 */
    private fun compileChatAndPrint(): Program {
        val c = ErbProgramCompiler()
        c.compileFunction(
            FuncSig("CHAT_LIKE", 0),
            parse(
                "@CHAT_LIKE",
                "CALLSHARP Chat(AI对话返回信息, 返回对话)",
                "PRINTL 返回对话",
            ),
            setOf(),
            ExprCallTable(),
        )
        return c.build("CHAT_LIKE")
    }

    private fun newStore(): VariableStore {
        val store = VariableStore()
        for (name in listOf("AI对话返回信息", "返回对话")) {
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

    private fun visibleLines(sink: LineBufferConsoleSink): List<String> =
        sink.snapshot().map { line -> line.segments.joinToString("") { it.text } }

    /** 工作线程跑 suspend 块、回投 Done/Fail 的最小假运行时（pump 空转，本钉不验邮箱）。 */
    private class StreamingFakeDispatcher : AsyncDispatcher {
        @Volatile
        private var generation: Long = 1L

        override fun dispatch(
            generation: Long,
            deadlineMs: Long,
            token: CancellationToken,
            sink: AsyncEventSink,
            block: suspend (AsyncCallContext) -> Unit,
        ): Boolean {
            this.generation = generation
            val ctx = object : AsyncCallContext {
                override val token: CancellationToken = token
                override val stream: StreamSink = object : StreamSink {
                    override fun emit(chunk: String) = sink.onEvent(AsyncEvent.Chunk(chunk))
                    override fun finish(finalText: String?) = sink.onEvent(AsyncEvent.Done(finalText))
                }
                override val deadlineMs: Long = deadlineMs
                override fun diagnostics(line: String) = Unit
            }
            Thread {
                try {
                    SuspendSyncRunner.runBlocking { block(ctx) }
                    sink.onEvent(AsyncEvent.Done())
                } catch (e: AsyncCancelledException) {
                    sink.onEvent(AsyncEvent.Fail(cancelled = true, reason = e.reason))
                } catch (t: Throwable) {
                    sink.onEvent(AsyncEvent.Fail(cancelled = false, reason = t::class.simpleName, diagnostic = t.message))
                }
            }.apply { isDaemon = true; name = "fake-async-worker"; start() }
            return true
        }

        override fun pump(budgetMs: Long): Int = 0

        override fun currentGeneration(): Long = generation
    }

    private fun asyncChatMethod(reply: String, onRun: (() -> Unit)? = null) = object : AsyncNativeMethod {
        override suspend fun run(args: Array<NativeParam>, ctx: AsyncCallContext) {
            onRun?.invoke()
            ctx.stream.emit(reply)
            args[1].strValue = reply
        }
    }

    private fun blockingChatMethod(reply: String) = BlockingNativeMethod(
        NativeMethod { args -> args[1].strValue = reply },
    )

    @Test
    fun `② 流式完成后临时行清空 正式输出与不开流式逐字节相同`() {
        val program = compileChatAndPrint()

        // A：装了假异步运行时，Chat 走 AsyncWait 事件循环（工作线程分片 emit）。
        val sinkA = newSink()
        val storeA = newStore()
        installAsyncDispatcher(storeA.aux, StreamingFakeDispatcher())
        nativeMethods(storeA.aux).register("Chat", asyncChatMethod("流式回复"))
        run(program, storeA, sinkA)

        // B：不装 dispatcher，同一个 AsyncNativeMethod 静默降级同步执行。
        val sinkB = newSink()
        val storeB = newStore()
        nativeMethods(storeB.aux).register("Chat", asyncChatMethod("流式回复"))
        run(program, storeB, sinkB)

        // 正式输出（PRINTL 返回对话）逐行一致：流式临时行不进 snapshot，故两边相同。
        assertEquals(visibleLines(sinkB), visibleLines(sinkA), "流式路径不得改变正式输出")
        assertEquals("流式回复", storeA.readStr("返回对话", LongArray(0)))
        assertEquals("流式回复", storeB.readStr("返回对话", LongArray(0)))
        // 等待结束后流式临时行无残留（LineBuffer 侧状态；经 ConsoleBridge 转发的生产接线另由装配路保证）。
        assertEquals("", sinkA.liveLineText(), "Done 后流式临时行必须清空")
    }

    @Test
    fun `⑥ 无 dispatcher 时降级同步 在 VM 线程执行且等价 BlockingNativeMethod`() {
        val program = compileChatAndPrint()

        // A：AsyncNativeMethod + 无 dispatcher → AsyncWait 同步降级。
        val sinkA = newSink()
        val storeA = newStore()
        var ranOnThread: String? = null
        var bandInside: com.kotera.port.core.host.BusyIndicator? = null
        nativeMethods(storeA.aux).register(
            "Chat",
            asyncChatMethod("同步回复") {
                ranOnThread = Thread.currentThread().name
                bandInside = sinkA.busyIndicator()
            },
        )
        run(program, storeA, sinkA)

        assertEquals(Thread.currentThread().name, ranOnThread, "降级必须在 VM 线程同步执行")
        assertEquals("同步回复", storeA.readStr("返回对话", LongArray(0)))
        val inside = bandInside
        assertTrue(inside != null && inside.startedAtNanos != 0L, "调用窗内必须点亮运行中横带")
        assertNull(sinkA.busyIndicator(), "调用结束后横带必须放回（无旧读数 → null）")

        // B：今日 BlockingNativeMethod 路径，正式输出对拍。
        val sinkB = newSink()
        val storeB = newStore()
        nativeMethods(storeB.aux).register("Chat", blockingChatMethod("同步回复"))
        run(program, storeB, sinkB)

        assertEquals(visibleLines(sinkB), visibleLines(sinkA), "同步降级输出必须与 BlockingNativeMethod 一致")
        assertEquals("同步回复", storeB.readStr("返回对话", LongArray(0)))
    }
}
