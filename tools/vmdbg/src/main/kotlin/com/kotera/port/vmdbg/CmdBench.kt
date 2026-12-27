package com.kotera.port.vmdbg

import com.kotera.port.core.compile.ErbProgramCompiler
import com.kotera.port.core.compile.FuncSig
import com.kotera.port.core.proc.FuncMeta
import com.kotera.port.core.proc.FunctionTable
import com.kotera.port.core.proc.ProcessRuntime
import com.kotera.port.core.stmt.LineParser
import com.kotera.port.core.vars.VariableStore
import java.io.PrintStream

/**
 * 性能度量专用子命令（`bench-load` / `bench-exec`），供 `devtools/perf_vm.py` 以
 * 独立进程反复采样。只做度量，不改任何产品语义。
 *
 * - `bench-load`：走真实装配链（`Assembler.assemble`：ProgramLoader.loadMapped +
 *   BootMetadata.read + GameSession 装配），分阶段打印 `phase=<名> ms=<值>`，末行给出
 *   `bench=load status=PASS elapsedMs=<值>`；装载后不跑任何脚本。
 * - `bench-exec`：编译内置固定 ERB 脚本（无文件/资源/输入等待依赖，不靠选选项推进流程），
 *   在干净 `VariableStore` 上调用入口函数一次，输出 `bench=exec status=PASS steps=<值>
 *   elapsedMs=<值> nsPerStep=<值>`；测的是注释器/语句执行/表达式与变量面。
 */
object CmdBench {

    private const val NANOS_PER_MILLI = 1_000_000L
    private const val EXIT_EXEC_ERROR = 3

    /** 固定基准脚本：主循环 + 每轮调用辅助函数，覆盖算术/取模/分支/循环/调用帧/参数桶。 */
    private val MAIN_LINES = listOf(
        "A = 0",
        "WHILE ARG:0 < 40000",
        "A = A + (ARG:0 % 7) + (ARG:0 * 3) / 2",
        "IF A > 1000000",
        "A = A - 999983",
        "ENDIF",
        "CALL BENCH_HELPER(A, ARG:0)",
        "ARG:0 = ARG:0 + 1",
        "WEND",
        "RETURNF A",
    )

    private val HELPER_LINES = listOf(
        "IF ARG:0 % 2 == 0",
        "ARG:1 = ARG:0 + (ARG:0 % 13)",
        "ELSE",
        "ARG:1 = ARG:0 - (ARG:0 % 11)",
        "ENDIF",
    )

    /** 只装配、不执行；阶段回调只用于度量读数。`--bench-warm` 时先丢弃一次完整装载再计时。 */
    fun runLoad(a: Args, out: PrintStream): Int {
        if (a.flag("--bench-warm")) {
            assembleDiscarded(a)
        }
        val phases = HashMap<String, Long>()
        val started = System.nanoTime()
        val assembled = Assembler.assemble(
            a,
            out = null,
            observers = Assembler.Observers(
                phaseMark = { name, ms ->
                    phases[name] = ms
                    out.println("phase=$name ms=$ms")
                },
            ),
        )
        val elapsedNs = System.nanoTime() - started
        out.println("bench=load status=PASS elapsedMs=${elapsedNs / NANOS_PER_MILLI}")
        out.println("elapsedNs=$elapsedNs")
        out.println("loadMappedMs=${phases["loadMapped.total"] ?: -1L}")
        out.println("bootMetaMs=${phases["BootMetadata.read"] ?: -1L}")
        out.println("sessionMs=${phases["GameSession.assemble"] ?: -1L}")
        out.println("statements=${assembled.program.statementCount}")
        return 0
    }

    private fun assembleDiscarded(a: Args) {
        val warm = Assembler.assemble(a, out = null)
        // 丢弃预热装载结果；局部出块即可被回收。
        if (warm.program.statementCount < 0) throw CliError("bench-load: unreachable")
    }

    /** 编译内置固定基准脚本（计时区外）；返回入口函数表项。 */
    private fun compileBench(): Pair<com.kotera.port.core.code.Program, List<FuncMeta>> {
        val parser = LineParser()
        val compiler = ErbProgramCompiler()
        val mainStmts = MAIN_LINES.mapIndexed { i, text -> parser.parseCodeLine(text, i + 1) }
        compiler.compileFunction(
            FuncSig("BENCH_MAIN", arity = 1, isMethod = true, paramNames = listOf("I")),
            mainStmts,
        )
        val helperStmts = HELPER_LINES.mapIndexed { i, text -> parser.parseCodeLine(text, i + 1) }
        compiler.compileFunction(
            FuncSig("BENCH_HELPER", arity = 2, paramNames = listOf("A", "B")),
            helperStmts,
        )
        val program = compiler.build("BENCH_MAIN")
        val metas = program.functions.mapIndexed { i, info ->
            FuncMeta(
                index = i,
                key = info.upperKey,
                name = info.name,
                isMethod = info.name.equals("BENCH_MAIN", ignoreCase = true),
                argIntCount = info.arity,
            )
        }
        return program to metas
    }

    /** 一次执行：全新 VariableStore/运行时（不跨样本复用状态）。 */
    private fun runOnce(
        program: com.kotera.port.core.code.Program,
        metas: List<FuncMeta>,
    ): Pair<Long, ProcessRuntime> {
        val table = FunctionTable(metas)
        val store = VariableStore()
        val rt = ProcessRuntime(program, store, table, randSeed = Cli.RAND_SEED)
        val result = rt.execute()
        return result to rt
    }

    /** 运行固定基准脚本一次（入口函数为 #FUNCTION 方法，结果经 A/RETURNF），输出步数/结果/耗时。 */
    fun runExec(a: Args, out: PrintStream): Int {
        val (program, metas) = compileBench()
        if (a.flag("--bench-warm")) {
            // 预热：完整跑一遍全新运行时，不计时、不复用其状态。
            runOnce(program, metas)
        }
        val started = System.nanoTime()
        val outcome = runCatching { runOnce(program, metas) }
        val elapsedNs = System.nanoTime() - started
        val error = outcome.exceptionOrNull()
        var result = 0L
        var rtRef: ProcessRuntime? = null
        if (outcome.isSuccess) {
            val (r, rt) = outcome.getOrThrow()
            result = r
            rtRef = rt
        }
        val status = if (error == null) "PASS" else "ERROR"
        val steps = rtRef?.let { StepReader.executedSteps(it) } ?: -1L
        out.println("bench=exec status=$status steps=$steps result=$result elapsedMs=${elapsedNs / NANOS_PER_MILLI}")
        out.println("elapsedNs=$elapsedNs")
        out.println("nsPerStep=${if (steps > 0) elapsedNs / steps else -1L}")
        if (error != null) {
            out.println("message=${error.javaClass.simpleName}: ${error.message}")
            return EXIT_EXEC_ERROR
        }
        return 0
    }
}
