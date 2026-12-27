package com.kotera.port.kernel

import com.kotera.port.core.compile.ErbProgramCompiler
import com.kotera.port.core.compile.FuncSig
import com.kotera.port.core.host.ConsoleSink
import com.kotera.port.core.host.NoopConsoleSink
import com.kotera.port.core.proc.FuncMeta
import com.kotera.port.core.proc.FunctionTable
import com.kotera.port.core.proc.ProcessRuntime
import com.kotera.port.core.stmt.LineParser
import com.kotera.port.core.vars.VariableStore
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/**
 * M0 golden-event capture on the JVM reference engine (CONTRACT-RUST-KERNEL §4.4).
 *
 * Event schema (written to `<out>/events.jsonl`, one JSON object per line):
 *   {"seq":<u64>,"kind":"print","utf16le_hex":"<lowercase hex of UTF-16LE code units>"}
 *   {"seq":<u64>,"kind":"newline"}
 * A non-empty text chunk emitted through [ConsoleSink.print] becomes one `print`
 * event; each [ConsoleSink.newLine] becomes one `newline` event. `seq` starts at 0
 * and increases by 1 per event.
 *
 * State schema (`<out>/state.json`):
 *   {"return_int":<i64>,"rng_state_hex":"","pc":0,"call_depth":0}
 * M0 has no RNG use and the root call has returned when the state is written.
 * The Rust `m0_driver` must emit the same four keys (the contract allows pruning
 * state fields as long as both sides share one schema).
 *
 * Compilation: the fixture ERB is compiled in memory with LineParser +
 * ErbProgramCompiler (same path as TraceFrameDepthPairingTest), avoiding any
 * game-root/resource/SQLite assembly.  Only the M0 subset (plain functions,
 * LOCAL/LOCALS/ARG, no #DIM globals) is expected here.
 */
object KernelOracleCapture {
    private val HEX = "0123456789abcdef".toCharArray()

    private fun utf16leHex(s: String): String {
        val sb = StringBuilder(s.length * 4)
        for (ch in s) {
            val v = ch.code
            sb.append(HEX[(v ushr 4) and 0xF]).append(HEX[v and 0xF])
                .append(HEX[(v ushr 12) and 0xF]).append(HEX[(v ushr 8) and 0xF])
        }
        return sb.toString()
    }

    /** Records the logical console stream (text chunk / newline) as M0 events. */
    private class RecordingConsoleSink : ConsoleSink by NoopConsoleSink {
        val events = ArrayList<String>()
        private var seq = 0L

        private fun recordText(text: String) {
            if (text.isEmpty()) return
            events.add("{\"seq\":$seq,\"kind\":\"print\",\"utf16le_hex\":\"${utf16leHex(text)}\"}")
            seq++
        }

        private fun recordNewline() {
            events.add("{\"seq\":$seq,\"kind\":\"newline\"}")
            seq++
        }

        override fun print(text: String) = recordText(text)

        override fun print(text: String, lineEnd: Boolean) = recordText(text)

        override fun printLine(text: String) {
            recordText(text)
            recordNewline()
        }

        override fun newLine() = recordNewline()
    }

    private class FunctionSource(
        val name: String,
        val arity: Int,
        val paramNames: List<String>,
        val body: List<String>,
    )

    private fun parseFixture(path: Path): List<FunctionSource> {
        val header = Regex("^@([^\\s(]+)(?:\\((.*)\\))?\\s*$")
        val result = ArrayList<FunctionSource>()
        var name: String? = null
        var paramNames: List<String> = emptyList()
        var body = ArrayList<String>()
        fun flush() {
            val n = name ?: return
            result.add(FunctionSource(n, paramNames.size, paramNames, body))
        }
        for (raw in Files.readAllLines(path, StandardCharsets.UTF_8)) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith(";")) continue
            val m = header.matchEntire(line)
            if (m != null) {
                flush()
                name = m.groupValues[1].uppercase()
                val argList = m.groupValues[2].trim()
                paramNames = if (argList.isEmpty()) emptyList() else argList.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                body = ArrayList()
            } else {
                if (name == null) {
                    throw IllegalArgumentException("$path: statement outside any @function: $line")
                }
                body.add(line)
            }
        }
        flush()
        return result
    }

    private fun readOption(args: Array<String>, key: String): String? {
        var i = 0
        while (i < args.size) {
            if (args[i] == key) return args.getOrNull(i + 1)
            i++
        }
        return null
    }

    @JvmStatic
    fun run(args: Array<String>, out: PrintStream = System.out, err: PrintStream = System.err): Int {
        val fixtureArg = readOption(args, "--fixture")
        val outArg = readOption(args, "--out")
        if (fixtureArg == null || outArg == null) {
            err.println("usage: KernelOracleCapture --fixture <file.erb|dir> --out <dir> [--entry MAIN]")
            return 2
        }
        var fixturePath = Paths.get(fixtureArg).toAbsolutePath().normalize()
        if (Files.isDirectory(fixturePath)) {
            val flow = fixturePath.resolve("m0_flow.erb")
            if (Files.isRegularFile(flow)) fixturePath = flow
        }
        if (!Files.isRegularFile(fixturePath)) {
            err.println("fixture not found: $fixturePath")
            return 2
        }
        val entry = (readOption(args, "--entry") ?: "MAIN").uppercase()
        val outDir = Paths.get(outArg).toAbsolutePath().normalize()
        Files.createDirectories(outDir)

        val funcs = parseFixture(fixturePath)
        val parser = LineParser()
        val compiler = ErbProgramCompiler()
        for (f in funcs) {
            val stmts = f.body.mapIndexed { i, text -> parser.parseCodeLine(text, i + 1) }
            compiler.compileFunction(FuncSig(f.name, arity = f.arity, paramNames = f.paramNames), stmts)
        }
        val program = compiler.build(entry)
        val metas = program.functions.mapIndexed { i, info ->
            FuncMeta(index = i, key = info.upperKey, name = info.name)
        }
        val table = FunctionTable(metas)
        val store = VariableStore()
        val sink = RecordingConsoleSink()
        val runtime = ProcessRuntime(program, store, table, consoleSink = sink)
        val ret = runtime.callFunction(entry)

        Files.write(
            outDir.resolve("events.jsonl"),
            (if (sink.events.isEmpty()) "" else sink.events.joinToString("\n") + "\n").toByteArray(StandardCharsets.UTF_8),
        )
        val state = "{\"return_int\":$ret,\"rng_state_hex\":\"\",\"pc\":0,\"call_depth\":0}\n"
        Files.write(outDir.resolve("state.json"), state.toByteArray(StandardCharsets.UTF_8))
        out.println("capture OK: events=${sink.events.size} return_int=$ret out=$outDir")
        return 0
    }

    @JvmStatic
    fun main(args: Array<String>) {
        kotlin.system.exitProcess(run(args))
    }
}
