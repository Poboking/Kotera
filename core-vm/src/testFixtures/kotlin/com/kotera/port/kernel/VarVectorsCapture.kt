package com.kotera.port.kernel

import com.kotera.port.core.err.CodeEE
import com.kotera.port.core.vars.DimSpec
import com.kotera.port.core.vars.SystemLayout
import com.kotera.port.core.vars.VariableStore
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

// M1 variable/string oracle capture (WAVE-18 K0-VARORACLE).
// Emits Kotlin VariableStore truth as a deterministic TSV; no Rust logic lives here.

private val HEX = "0123456789abcdef".toCharArray()

private fun unitsOf(s: String): IntArray = IntArray(s.length) { s[it].code }

private fun stringOf(units: IntArray): String {
    val sb = StringBuilder(units.size)
    for (u in units) sb.append(u.toChar())
    return sb.toString()
}

private fun hexOf(units: IntArray): String {
    val sb = StringBuilder(units.size * 4)
    for (u in units) {
        val b0 = u and 0xFF
        val b1 = (u ushr 8) and 0xFF
        sb.append(HEX[(b0 ushr 4) and 0xF]).append(HEX[b0 and 0xF])
            .append(HEX[(b1 ushr 4) and 0xF]).append(HEX[b1 and 0xF])
    }
    return sb.toString()
}

private fun i(vararg xs: Int): LongArray = LongArray(xs.size) { xs[it].toLong() }

private fun bitsHex(d: Double): String = java.lang.Long.toHexString(java.lang.Double.doubleToRawLongBits(d))

private data class Decl(val name: String, val storage: String, val dims: IntArray)

private enum class Op { WI, RI, WS, RS, WIR, RIR, WSR, RSR, AIR, RESET, WF, RF }

private data class Step(
    val op: Op,
    val name: String = "",
    val indices: LongArray = LongArray(0),
    val value: Long = 0L,
    val delta: Long = 0L,
    val units: IntArray? = null,
    val dbl: Double = 0.0,
    val fault: String? = null,
    val wantLong: Long? = null,
    val wantUnits: IntArray? = null,
    val wantDouble: Double? = null,
)

private class Case(val id: String, val tags: String, val note: String) {
    val decls = ArrayList<Decl>()
    val steps = ArrayList<Step>()
}

private fun Case.decl(name: String, storage: String, vararg dims: Int) {
    decls.add(Decl(name, storage, dims.copyOf()))
}

private fun Case.wi(name: String, idx: LongArray, value: Long) {
    steps.add(Step(Op.WI, name, idx, value = value))
}
private fun Case.wiErr(name: String, idx: LongArray, value: Long, fault: String) {
    steps.add(Step(Op.WI, name, idx, value = value, fault = fault))
}
private fun Case.ri(name: String, idx: LongArray, want: Long) {
    steps.add(Step(Op.RI, name, idx, wantLong = want))
}
private fun Case.riErr(name: String, idx: LongArray, fault: String) {
    steps.add(Step(Op.RI, name, idx, fault = fault))
}
private fun Case.ws(name: String, idx: LongArray, text: String) {
    steps.add(Step(Op.WS, name, idx, units = unitsOf(text)))
}
private fun Case.wsErr(name: String, idx: LongArray, text: String, fault: String) {
    steps.add(Step(Op.WS, name, idx, units = unitsOf(text), fault = fault))
}
private fun Case.rs(name: String, idx: LongArray, want: String? = null) {
    steps.add(Step(Op.RS, name, idx, wantUnits = want?.let(::unitsOf)))
}
private fun Case.rsErr(name: String, idx: LongArray, fault: String) {
    steps.add(Step(Op.RS, name, idx, fault = fault))
}
private fun Case.wir(name: String, idx: LongArray, value: Long) {
    steps.add(Step(Op.WIR, name, idx, value = value))
}
private fun Case.wirErr(name: String, idx: LongArray, value: Long, fault: String) {
    steps.add(Step(Op.WIR, name, idx, value = value, fault = fault))
}
private fun Case.rir(name: String, idx: LongArray, want: Long) {
    steps.add(Step(Op.RIR, name, idx, wantLong = want))
}
private fun Case.rirErr(name: String, idx: LongArray, fault: String) {
    steps.add(Step(Op.RIR, name, idx, fault = fault))
}
private fun Case.wsr(name: String, idx: LongArray, text: String) {
    steps.add(Step(Op.WSR, name, idx, units = unitsOf(text)))
}
private fun Case.wsrErr(name: String, idx: LongArray, text: String, fault: String) {
    steps.add(Step(Op.WSR, name, idx, units = unitsOf(text), fault = fault))
}
private fun Case.rsr(name: String, idx: LongArray, want: String? = null) {
    steps.add(Step(Op.RSR, name, idx, wantUnits = want?.let(::unitsOf)))
}
private fun Case.rsrErr(name: String, idx: LongArray, fault: String) {
    steps.add(Step(Op.RSR, name, idx, fault = fault))
}
private fun Case.air(name: String, idx: LongArray, delta: Long, want: Long? = null) {
    steps.add(Step(Op.AIR, name, idx, delta = delta, wantLong = want))
}
private fun Case.reset() {
    steps.add(Step(Op.RESET))
}
private fun Case.wf(name: String, idx: LongArray, d: Double) {
    steps.add(Step(Op.WF, name, idx, dbl = d))
}
private fun Case.rf(name: String, idx: LongArray, want: Double? = null) {
    steps.add(Step(Op.RF, name, idx, wantDouble = want))
}

private class GenFail(message: String) : RuntimeException(message)

object VarVectorsCapture {
    private const val NOTE_DENSE =
        "Kotlin VariableStore readInt/writeInt entry -> readIntEntry/writeIntEntry -> checkFlat; Rust store.rs read_int_core/write_int_core; recheck if check_flat ordering changes"
    private const val NOTE_OOB =
        "Kotlin checkFlat/checkElement -> oorVarArg/oorCharaVarArg; Rust check_flat_inner; assert fault tag + UTF-16LE error text"
    private const val NOTE_SPARSE =
        "Kotlin readSparseIntOor/writeSparseIntOor/plusSparseIntOor; Rust store.rs read_int_rt_core/write_int_rt_core/add_assign_int_rt; sparse bank + default/remove semantics"
    private const val NOTE_STR_SPARSE =
        "Kotlin readSparseStrOor/writeSparseStrOor; Rust store.rs read_str_rt_core/write_str_rt_core; string pool UTF-16 units preserve lone surrogates"
    private const val NOTE_RESET =
        "Kotlin VariableStore.resetValues vs Rust reset_values; only vars both clear (dense gInt1/gStr1 + sparse maps); defaults/chara/CSV intentionally omitted"
    private const val NOTE_USER =
        "Kotlin UserVar declareUserVar(DimSpec) read/write; Rust make_def renamed? user defs are fresh defs appended; strict bounds only"
    private const val NOTE_FLOAT_SKIP =
        "Kotlin VariableStore readFloat/writeFloat (Float1 user var); Rust M2 layout has no float bank -> skipped in var_oracle.rs"
    private const val NOTE_CSV_SKIP =
        "Kotlin CSV const default is empty/read-only; Rust Csv column default is CSV_k_j -> initial content differs; skipped by tag"
    private const val NOTE_ITEMPRICE_SKIP =
        "Kotlin VariableCode.isConst(ITEMPRICE)=true -> write throws NotWritable; Rust system_defs makes INT1_60 writable -> gap skipped by tag"

    @JvmStatic
    fun main(args: Array<String>) {
        val rc = run(args)
        if (rc != 0) kotlin.system.exitProcess(rc)
    }

    @JvmStatic
    fun run(args: Array<String>, out: PrintStream = System.out, err: PrintStream = System.err): Int {
        var tsvPath: Path? = null
        var mapPath: Path? = null
        var i = 0
        while (i < args.size) {
            when (args[i]) {
                "--out" -> {
                    i++
                    if (i >= args.size) { err.println("var-oracle: --out needs a path"); return 2 }
                    tsvPath = Paths.get(args[i])
                }
                "--map-out" -> {
                    i++
                    if (i >= args.size) { err.println("var-oracle: --map-out needs a path"); return 2 }
                    mapPath = Paths.get(args[i])
                }
                else -> { err.println("var-oracle: unknown argument ${args[i]}"); return 2 }
            }
            i++
        }
        if (tsvPath == null || mapPath == null) {
            err.println("var-oracle: usage: VarVectorsCapture --out <var_vectors.tsv> --map-out <system_name_map.tsv>")
            return 2
        }
        return try {
            val cases = buildCases()
            val ids = HashSet<String>()
            val lines = ArrayList<String>(cases.size)
            for (c in cases) {
                if (!ids.add(c.id)) throw GenFail("duplicate case_id ${c.id}")
                lines.add(executeCase(c))
            }
            val header = buildString {
                append("# kotera kernel-vectors vars v1 (Kotlin VariableStore -> Rust kotera-vm-store)\n")
                append("# generated by core-vm-testkit VarVectorsCapture; do not hand-edit\n")
                append("# UTF-16LE hex: lowercase, 2 bytes per code unit, BOM absent; strings may contain lone surrogates and NUL\n")
                append("# columns: case_id<TAB>tags<TAB>decls<TAB>steps<TAB>oracle_note\n")
                append("# decls separated by '|': U:NAME:STORAGE:d1,d2 (storage GInt1/GInt2/GInt3/GStr1/CInt1/CInt2/CStr1/Float1)\n")
                append("# steps separated by '|': WI/RI/WS/RS strict dense; WIR/RIR/WSR/RSR runtime sparse-tolerant; AIR=plusSparseIntOor; WF/RF float (skipped rows); RESET=resetValues\n")
                append("# fault suffix: !<FaultTag>:<utf16le-hex-of-Kotlin-CodeEE.message>; expected success has no suffix\n")
                append("# tags containing skip-unsupported-float / skip-unsupported-csv-init are emitted by Kotlin but counted skipped by Rust replay\n")
                append("case_id\ttags\tdecls\tsteps\toracle_note\n")
            }
            writeWithParents(tsvPath, header + lines.joinToString("\n") + "\n")
            val map = buildString {
                append("# kotlin_name\trust_synthetic_name\n")
                for ((k, r) in systemMapPairs()) append(k).append('\t').append(r).append('\n')
            }
            writeWithParents(mapPath, map)
            out.println("var-oracle: cases=${cases.size} skipped_float_or_csv=${cases.count { it.tags.contains("skip-") }} out=$tsvPath map=$mapPath")
            out.flush()
            0
        } catch (e: GenFail) {
            err.println("var-oracle: FAILED: ${e.message}")
            err.flush()
            1
        } catch (e: Throwable) {
            err.println("var-oracle: CRASH: ${e.javaClass.name}: ${e.message}")
            e.printStackTrace(err)
            err.flush()
            1
        }
    }

    private fun writeWithParents(path: Path, text: String) {
        val parent = path.toAbsolutePath().parent
        if (parent != null) Files.createDirectories(parent)
        Files.write(path, text.toByteArray(StandardCharsets.UTF_8))
    }

    private fun systemMapPairs(): List<Pair<String, String>> {
        val m = ArrayList<Pair<String, String>>()
        fun add(list: List<Pair<String, Int>>, prefix: String) {
            for ((name, code) in list) m.add(name to (prefix + (code and 0xFFFF)))
        }
        add(SystemLayout.int1D, "INT1_")
        add(SystemLayout.str1D, "STR1_")
        add(SystemLayout.int2D, "INT2_")
        add(SystemLayout.int3D, "INT3_")
        add(SystemLayout.charaInt1D, "CINT1_")
        add(SystemLayout.charaStr1D, "CSTR1_")
        add(SystemLayout.charaInt2D, "CINT2_")
        for ((name, code) in SystemLayout.csvConsts) m.add(name to ("CSV_" + (code and 0xFFFF)))
        return m
    }

    private fun classify(msg: String): String = when {
        msg.startsWith("角色数组变量\"") -> "CharaOor"
        msg.startsWith("数组变量\"") -> "Oor"
        msg.startsWith("未定义的变量 ") -> "Undefined"
        msg.contains("IsForbid") && msg.contains("不可使用") -> "Forbid"
        msg.startsWith("变量 ") && msg.contains("个下标（实际") -> "ArgCount"
        msg.startsWith("变量 ") && msg.contains("是常量，不能赋值") -> "NotWritable"
        msg.startsWith("变量 ") && msg.contains("不能当整数读取") -> "NotInt"
        msg.startsWith("变量 ") && msg.contains("不能当字符串读取") -> "NotStr"
        else -> "Other"
    }

    private fun arg(name: String, idx: LongArray): String =
        if (idx.isEmpty()) name else name + "," + idx.joinToString(",")

    private fun baseText(s: Step): String = when (s.op) {
        Op.WI -> "WI(${arg(s.name, s.indices)})=${s.value}"
        Op.RI -> "RI(${arg(s.name, s.indices)})"
        Op.WS -> "WS(${arg(s.name, s.indices)})=${hexOf(s.units ?: IntArray(0))}"
        Op.RS -> "RS(${arg(s.name, s.indices)})"
        Op.WIR -> "WIR(${arg(s.name, s.indices)})=${s.value}"
        Op.RIR -> "RIR(${arg(s.name, s.indices)})"
        Op.WSR -> "WSR(${arg(s.name, s.indices)})=${hexOf(s.units ?: IntArray(0))}"
        Op.RSR -> "RSR(${arg(s.name, s.indices)})"
        Op.AIR -> "AIR(${arg(s.name, s.indices)})=${s.delta}"
        Op.RESET -> "RESET"
        Op.WF -> "WF(${arg(s.name, s.indices)})=${bitsHex(s.dbl)}"
        Op.RF -> "RF(${arg(s.name, s.indices)})"
    }

    private fun executeCase(c: Case): String {
        val st = VariableStore()
        st.addPseudoCharacter()
        st.addPseudoCharacter()
        for (d in c.decls) {
            val isChara = d.storage.startsWith("C")
            val isStr = d.storage.contains("Str")
            val isFloat = d.storage == "Float1"
            st.declareUserVar(
                DimSpec(
                    name = d.name,
                    isStr = isStr,
                    dims = d.dims.copyOf(),
                    isCharaData = isChara,
                    isFloat = isFloat,
                )
            )
        }
        val encoded = ArrayList<String>(c.steps.size)
        for ((n, step) in c.steps.withIndex()) {
            val base = baseText(step)
            try {
                val text = successText(st, step)
                if (step.fault != null) {
                    throw GenFail("${c.id} step#$n ${step.op}: expected fault ${step.fault} but succeeded: $text")
                }
                encoded.add(text)
            } catch (e: CodeEE) {
                val msg = e.message ?: ""
                if (step.fault == null) {
                    throw GenFail("${c.id} step#$n ${step.op} ${base}: unexpected CodeEE: $msg")
                }
                val tag = classify(msg)
                if (tag != step.fault) {
                    throw GenFail("${c.id} step#$n ${step.op} ${base}: expected fault ${step.fault}, got $tag: $msg")
                }
                val body = if (step.op == Op.RI || step.op == Op.RS || step.op == Op.RIR || step.op == Op.RSR) base else base
                encoded.add(body + "!" + tag + ":" + hexOf(unitsOf(msg)))
            }
        }
        val declText = if (c.decls.isEmpty()) "-" else c.decls.joinToString("|") { d ->
            "U:${d.name}:${d.storage}:${d.dims.joinToString(",")}"
        }
        return listOf(c.id, c.tags, declText, encoded.joinToString("|"), c.note).joinToString("\t")
    }

    private fun checkLong(step: Step, got: Long, c: String) {
        val want = step.wantLong ?: return
        if (got != want) throw GenFail("$c expectation mismatch: want=$want actual=$got")
    }

    private fun successText(st: VariableStore, s: Step): String {
        return when (s.op) {
            Op.WI -> {
                st.writeInt(s.name, s.indices, s.value)
                "WI(${arg(s.name, s.indices)})=${s.value}"
            }
            Op.RI -> {
                val got = st.readInt(s.name, s.indices)
                checkLong(s, got, "readInt(${s.name})")
                "RI(${arg(s.name, s.indices)})=$got"
            }
            Op.WS -> {
                st.writeStr(s.name, s.indices, stringOf(s.units ?: IntArray(0)))
                "WS(${arg(s.name, s.indices)})=${hexOf(s.units ?: IntArray(0))}"
            }
            Op.RS -> {
                val got = st.readStr(s.name, s.indices)
                val units = unitsOf(got)
                val want = s.wantUnits
                if (want != null && !units.contentEquals(want)) {
                    throw GenFail("readStr(${s.name}) mismatch: want=${hexOf(want)} actual=${hexOf(units)}")
                }
                "RS(${arg(s.name, s.indices)})=${hexOf(units)}"
            }
            Op.WIR -> {
                st.writeSparseIntOor(s.name, s.indices, s.value)
                "WIR(${arg(s.name, s.indices)})=${s.value}"
            }
            Op.RIR -> {
                val got = st.readSparseIntOor(s.name, s.indices)
                checkLong(s, got, "readSparseIntOor(${s.name})")
                "RIR(${arg(s.name, s.indices)})=$got"
            }
            Op.WSR -> {
                st.writeSparseStrOor(s.name, s.indices, stringOf(s.units ?: IntArray(0)))
                "WSR(${arg(s.name, s.indices)})=${hexOf(s.units ?: IntArray(0))}"
            }
            Op.RSR -> {
                val got = st.readSparseStrOor(s.name, s.indices)
                val units = unitsOf(got)
                val want = s.wantUnits
                if (want != null && !units.contentEquals(want)) {
                    throw GenFail("readSparseStrOor(${s.name}) mismatch: want=${hexOf(want)} actual=${hexOf(units)}")
                }
                "RSR(${arg(s.name, s.indices)})=${hexOf(units)}"
            }
            Op.AIR -> {
                val got = st.plusSparseIntOor(s.name, s.indices, s.delta)
                checkLong(s, got, "plusSparseIntOor(${s.name})")
                "AIR(${arg(s.name, s.indices)})=${s.delta}"
            }
            Op.RESET -> {
                st.resetValues()
                "RESET"
            }
            Op.WF -> {
                st.writeFloat(s.name, s.indices, s.dbl)
                "WF(${arg(s.name, s.indices)})=${bitsHex(s.dbl)}"
            }
            Op.RF -> {
                val got = st.readFloat(s.name, s.indices)
                val want = s.wantDouble
                if (want != null && got.toRawBits() != want.toRawBits()) {
                    throw GenFail("readFloat(${s.name}) mismatch: want=${bitsHex(want)} actual=${bitsHex(got)}")
                }
                "RF(${arg(s.name, s.indices)})=${bitsHex(got)}"
            }
        }
    }

    private fun int1Len(name: String): Int = when (name) {
        "FLAG" -> 10000
        "RANDDATA" -> 625
        else -> 1000
    }

    private fun charaInt1Len(name: String): Int = when (name) {
        "TALENT", "CFLAG" -> 1000
        "JUEL", "GOTJUEL" -> 200
        else -> 100
    }

    private fun buildCases(): List<Case> {
        val out = ArrayList<Case>()

        val int1s = listOf(
            "DAY" to 1000, "FLAG" to 10000, "GLOBAL" to 1000,
            "RANDDATA" to 625, "A" to 1000, "M" to 1000, "Z" to 1000,
        )
        for ((name, len) in int1s) {
            out.add(Case("int1_${name}_dense", "dense,int1,global,1d,write,read", NOTE_DENSE).apply {
                wi(name, i(0), 10L)
                ri(name, i(0), 10L)
                wi(name, i(len - 1), -20L)
                ri(name, i(len - 1), -20L)
                wi(name, i(1), 111L)
                ri(name, i(1), 111L)
                wi(name, i(1), 222L)
                ri(name, i(1), 222L)
            })
            out.add(Case("int1_${name}_oob", "dense,int1,global,1d,oob,error", NOTE_OOB).apply {
                riErr(name, i(len), "Oor")
                riErr(name, i(-1), "Oor")
                wiErr(name, i(len), 5L, "Oor")
                wiErr(name, i(-1), 5L, "Oor")
            })
            out.add(Case("int1_${name}_argcount", "dense,int1,global,1d,argcount,error", NOTE_OOB).apply {
                riErr(name, longArrayOf(), "ArgCount")
                wiErr(name, longArrayOf(), 1L, "ArgCount")
                riErr(name, i(0, 0), "ArgCount")
                wiErr(name, i(1, 2), 1L, "ArgCount")
            })
        }
        for (name in listOf("DAY", "FLAG", "A", "Z")) {
            val len = int1Len(name)
            out.add(Case("int1_${name}_reset", "reset,dense,int1,global,1d", NOTE_RESET).apply {
                wi(name, i(2), 77L)
                wi(name, i(len - 1), 88L)
                reset()
                ri(name, i(2), 0L)
                ri(name, i(len - 1), 0L)
            })
        }
        for (name in listOf("DAY", "FLAG", "A", "Z")) {
            val len = int1Len(name)
            out.add(Case("int1_${name}_rt_oob_roundtrip", "sparse,rt,int1,global,1d,write,read", NOTE_SPARSE).apply {
                rir(name, i(len + 5), 0L)
                wir(name, i(len + 5), 777L)
                rir(name, i(len + 5), 777L)
                rir(name, i(len + 6), 0L)
                rir(name, i(len), 0L)
            })
            out.add(Case("int1_${name}_rt_negative_huge", "sparse,rt,int1,global,1d,boundary", NOTE_SPARSE).apply {
                wir(name, i(-7), -5L)
                rir(name, i(-7), -5L)
                wir(name, longArrayOf(Long.MIN_VALUE), 9L)
                rir(name, longArrayOf(Long.MIN_VALUE), 9L)
                wir(name, longArrayOf(Long.MAX_VALUE), -9L)
                rir(name, longArrayOf(Long.MAX_VALUE), -9L)
            })
            out.add(Case("int1_${name}_rt_zero_removes", "sparse,rt,int1,global,1d,remove", NOTE_SPARSE).apply {
                wir(name, i(len + 7), 12345L)
                rir(name, i(len + 7), 12345L)
                wir(name, i(len + 7), 0L)
                rir(name, i(len + 7), 0L)
                wir(name, i(len + 7), -1L)
                rir(name, i(len + 7), -1L)
            })
            out.add(Case("int1_${name}_rt_overflow_add", "sparse,rt,int1,global,1d,add,overflow", NOTE_SPARSE).apply {
                wir(name, i(len + 8), Long.MAX_VALUE)
                air(name, i(len + 8), 1L, Long.MAX_VALUE)
                rir(name, i(len + 8), Long.MAX_VALUE)
                wir(name, i(-8), Long.MIN_VALUE)
                air(name, i(-8), -1L, Long.MIN_VALUE)
                rir(name, i(-8), Long.MIN_VALUE)
            })
            out.add(Case("int1_${name}_rt_add_normal", "sparse,rt,int1,global,1d,add", NOTE_SPARSE).apply {
                wir(name, i(len + 9), 5L)
                air(name, i(len + 9), -2L, 3L)
                rir(name, i(len + 9), 3L)
            })
        }
        out.add(Case("int1_DAY_reset_sparse", "reset,sparse,rt,int1,1d", NOTE_RESET).apply {
            wir("DAY", i(5010), 8L)
            reset()
            rir("DAY", i(5010), 0L)
        })

        for (name in listOf("DITEMTYPE", "DA", "DB", "DC", "DD", "DE")) {
            out.add(Case("int2_${name}_dense", "dense,int2,global,2d,write,read", NOTE_DENSE).apply {
                wi(name, i(0, 0), 11L)
                ri(name, i(0, 0), 11L)
                wi(name, i(99, 99), -22L)
                ri(name, i(99, 99), -22L)
                wi(name, i(12, 34), 7L)
                ri(name, i(12, 34), 7L)
                wi(name, i(12, 34), -8L)
                ri(name, i(12, 34), -8L)
            })
            out.add(Case("int2_${name}_oob", "dense,int2,global,2d,oob,error", NOTE_OOB).apply {
                riErr(name, i(100, 0), "Oor")
                riErr(name, i(0, 100), "Oor")
                riErr(name, i(-1, 0), "Oor")
                riErr(name, i(0, -1), "Oor")
                wiErr(name, i(100, 99), 1L, "Oor")
                wiErr(name, i(99, 100), 1L, "Oor")
            })
            out.add(Case("int2_${name}_argcount", "dense,int2,global,2d,argcount,error", NOTE_OOB).apply {
                riErr(name, longArrayOf(), "ArgCount")
                riErr(name, i(0), "ArgCount")
                riErr(name, i(0, 0, 0), "ArgCount")
                wiErr(name, longArrayOf(), 1L, "ArgCount")
            })
            out.add(Case("int2_${name}_rt_oob", "sparse,rt,int2,global,2d,error", NOTE_OOB).apply {
                rirErr(name, i(100, 0), "Oor")
                wirErr(name, i(0, 100), 1L, "Oor")
            })
        }
        for (name in listOf("TA", "TB")) {
            out.add(Case("int3_${name}_dense", "dense,int3,global,3d,write,read", NOTE_DENSE).apply {
                wi(name, i(0, 0, 0), 1L)
                ri(name, i(0, 0, 0), 1L)
                wi(name, i(99, 99, 99), -2L)
                ri(name, i(99, 99, 99), -2L)
                wi(name, i(1, 2, 3), 7L)
                ri(name, i(1, 2, 3), 7L)
                wi(name, i(1, 2, 3), -8L)
                ri(name, i(1, 2, 3), -8L)
            })
            out.add(Case("int3_${name}_oob", "dense,int3,global,3d,oob,error", NOTE_OOB).apply {
                riErr(name, i(100, 0, 0), "Oor")
                riErr(name, i(0, 100, 0), "Oor")
                riErr(name, i(0, 0, 100), "Oor")
                riErr(name, i(-1, 0, 0), "Oor")
                wiErr(name, i(99, 100, 0), 1L, "Oor")
                wiErr(name, i(0, 0, 100), 1L, "Oor")
            })
            out.add(Case("int3_${name}_argcount", "dense,int3,global,3d,argcount,error", NOTE_OOB).apply {
                riErr(name, longArrayOf(), "ArgCount")
                riErr(name, i(0, 0), "ArgCount")
                riErr(name, i(0, 0, 0, 0), "ArgCount")
                wiErr(name, i(0, 0), 1L, "ArgCount")
            })
            out.add(Case("int3_${name}_rt_oob", "sparse,rt,int3,global,3d,error", NOTE_OOB).apply {
                rirErr(name, i(100, 0, 0), "Oor")
                wirErr(name, i(0, 100, 0), 1L, "Oor")
            })
        }

        val str1s = listOf(
            "SAVESTR" to 100, "STR" to 20000, "RESULTS" to 100, "GLOBALS" to 100, "TSTR" to 100,
        )
        for ((name, len) in str1s) {
            out.add(Case("str1_${name}_dense", "dense,str1,global,1d,string,write,read", NOTE_DENSE).apply {
                ws(name, i(0), "abc")
                rs(name, i(0), "abc")
                ws(name, i(len - 1), "tail-末")
                rs(name, i(len - 1), "tail-末")
                ws(name, i(1), "a\"b\\c")
                rs(name, i(1), "a\"b\\c")
            })
            out.add(Case("str1_${name}_overwrite", "dense,str1,global,1d,string,overwrite", NOTE_DENSE).apply {
                ws(name, i(1), "a")
                rs(name, i(1), "a")
                ws(name, i(1), "")
                rs(name, i(1), "")
                ws(name, i(1), "b")
                rs(name, i(1), "b")
            })
            out.add(Case("str1_${name}_oob", "dense,str1,global,1d,oob,error", NOTE_OOB).apply {
                rsErr(name, i(len), "Oor")
                rsErr(name, i(-1), "Oor")
                wsErr(name, i(len), "x", "Oor")
                wsErr(name, i(-1), "x", "Oor")
            })
            out.add(Case("str1_${name}_argcount", "dense,str1,global,1d,argcount,error", NOTE_OOB).apply {
                rsErr(name, longArrayOf(), "ArgCount")
                wsErr(name, longArrayOf(), "x", "ArgCount")
                rsErr(name, i(0, 0), "ArgCount")
            })
        }
        for (name in listOf("SAVESTR", "TSTR")) {
            out.add(Case("str1_${name}_reset", "reset,dense,str1,global,1d,string", NOTE_RESET).apply {
                ws(name, i(2), "reset-me")
                reset()
                rs(name, i(2), "")
            })
        }
        for ((name, len) in str1s) {
            out.add(Case("str1_${name}_rt_roundtrip", "sparse,rt,str1,global,1d,string", NOTE_STR_SPARSE).apply {
                rsr(name, i(len + 5), "")
                wsr(name, i(len + 5), "稀疏😀")
                rsr(name, i(len + 5), "稀疏😀")
                rsr(name, i(len + 6), "")
            })
            out.add(Case("str1_${name}_rt_negative", "sparse,rt,str1,global,1d,string,boundary", NOTE_STR_SPARSE).apply {
                wsr(name, i(-1), "neg")
                rsr(name, i(-1), "neg")
                wsr(name, i(-1), "")
                rsr(name, i(-1), "")
            })
            out.add(Case("str1_${name}_rt_overwrite", "sparse,rt,str1,global,1d,string,overwrite", NOTE_STR_SPARSE).apply {
                wsr(name, i(len + 7), "first")
                rsr(name, i(len + 7), "first")
                wsr(name, i(len + 7), "second😀")
                rsr(name, i(len + 7), "second😀")
                wsr(name, i(len + 7), "")
                rsr(name, i(len + 7), "")
            })
        }
        val strValues = listOf(
            "00_empty" to "",
            "01_ascii" to "abc",
            "02_cjk" to "中文汉字",
            "03_emoji" to "😀🎉",
            "04_lone_high" to "\uD800",
            "05_lone_low" to "\uDC00",
            "06_reversed_pair" to "\uDE00\uD83D",
            "07_nul" to "A\u0000B",
            "08_ws" to "line1\nline2\ttab\r",
            "09_quotes" to "quote\"back\\slash",
            "10_long" to "长".repeat(300),
            "11_surrogate_mix" to "x\uD83D\uDE00\uD800y",
        )
        for ((suffix, value) in strValues) {
            out.add(
                Case(
                    "str1_value_$suffix",
                    "dense,str1,global,1d,string,value",
                    "Kotlin writeStr/readStr -> writeStrEntry/readStrEntry; UTF-16 code units incl lone surrogates/NUL; Rust store.rs write_str_core/read_str_core",
                ).apply {
                    ws("SAVESTR", i(7), "seed")
                    rs("SAVESTR", i(7), "seed")
                    ws("SAVESTR", i(7), value)
                    rs("SAVESTR", i(7), value)
                }
            )
        }
        out.add(Case("type_read_int_from_STR", "type,error,read", NOTE_OOB).apply {
            riErr("STR", i(0), "NotInt")
        })
        out.add(Case("type_read_str_from_DAY", "type,error,read", NOTE_OOB).apply {
            rsErr("DAY", i(0), "NotStr")
        })
        out.add(Case("type_read_int_from_CSTR", "type,error,read,chara", NOTE_OOB).apply {
            riErr("CSTR", i(0, 0), "NotInt")
        })
        out.add(Case("type_read_str_from_TALENT", "type,error,read,chara", NOTE_OOB).apply {
            rsErr("TALENT", i(0, 0), "NotStr")
        })
        out.add(Case("csv_write_readonly_ABLNAME", "csv,readonly,error", NOTE_OOB).apply {
            wsErr("ABLNAME", i(0), "x", "NotWritable")
        })
        out.add(Case("float_user_dense_skip", "skip-unsupported-float,dense,float", NOTE_FLOAT_SKIP).apply {
            decl("UF1", "Float1", 4)
            wf("UF1", i(0), 1.5)
            rf("UF1", i(0), 1.5)
            wf("UF1", i(3), -2.25)
            rf("UF1", i(3), -2.25)
            wf("UF1", i(1), 0.0)
            rf("UF1", i(1), 0.0)
        })
        out.add(Case("csv_read_initial_skip", "skip-unsupported-csv-init,csv,read", NOTE_CSV_SKIP).apply {
            rs("ABLNAME", i(0))
            rs("DAYNAME", i(0))
        })
        out.add(Case("int1_ITEMPRICE_readonly_skip", "skip-unsupported-rust-itemprice-readonly,int1,global,readonly", NOTE_ITEMPRICE_SKIP).apply {
            wiErr("ITEMPRICE", i(0), 10L, "NotWritable")
            ri("ITEMPRICE", i(0), 0L)
        })

        for ((name, _) in SystemLayout.charaInt1D) {
            val len = charaInt1Len(name)
            out.add(Case("chara1_${name}_dense", "dense,chara1,int,chara,write,read", NOTE_DENSE).apply {
                wi(name, i(0, 0), 11L)
                ri(name, i(0, 0), 11L)
                wi(name, i(1, len - 1), -22L)
                ri(name, i(1, len - 1), -22L)
                wi(name, i(1, 0), 7L)
                ri(name, i(1, 0), 7L)
                wi(name, i(0, 1), -8L)
                ri(name, i(0, 1), -8L)
            })
            out.add(Case("chara1_${name}_oob", "dense,chara1,int,chara,oob,error", NOTE_OOB).apply {
                riErr(name, i(2, 0), "CharaOor")
                riErr(name, i(-1, 0), "CharaOor")
                riErr(name, i(0, len), "CharaOor")
                riErr(name, i(1, -1), "CharaOor")
                wiErr(name, i(2, 0), 5L, "CharaOor")
                wiErr(name, i(0, len), 5L, "CharaOor")
            })
            out.add(Case("chara1_${name}_argcount", "dense,chara1,int,chara,argcount,error", NOTE_OOB).apply {
                riErr(name, longArrayOf(), "ArgCount")
                riErr(name, i(0), "ArgCount")
                riErr(name, i(0, 0, 0), "ArgCount")
                wiErr(name, longArrayOf(), 5L, "ArgCount")
            })
            out.add(Case("chara1_${name}_rt_sparse", "sparse,rt,chara1,int,chara", NOTE_SPARSE).apply {
                rir(name, i(0, len + 3), 0L)
                wir(name, i(0, len + 3), 77L)
                rir(name, i(0, len + 3), 77L)
                wir(name, i(1, len + 4), -8L)
                rir(name, i(1, len + 4), -8L)
                rirErr(name, i(2, len + 3), "CharaOor")
            })
        }
        out.add(Case("chara2_CDFLAG_dense", "dense,chara2,int,chara,write,read", NOTE_DENSE).apply {
            wi("CDFLAG", i(0, 0, 0), 10L)
            ri("CDFLAG", i(0, 0, 0), 10L)
            wi("CDFLAG", i(1, 0, 0), -20L)
            ri("CDFLAG", i(1, 0, 0), -20L)
            wi("CDFLAG", i(0, 0, 0), 5L)
            ri("CDFLAG", i(0, 0, 0), 5L)
            wi("CDFLAG", i(1, 0, 0), -6L)
            ri("CDFLAG", i(1, 0, 0), -6L)
        })
        out.add(Case("chara2_CDFLAG_oob", "dense,chara2,int,chara,oob,error", NOTE_OOB).apply {
            riErr("CDFLAG", i(2, 0, 0), "CharaOor")
            riErr("CDFLAG", i(-1, 0, 0), "CharaOor")
            riErr("CDFLAG", i(0, 1, 0), "CharaOor")
            riErr("CDFLAG", i(0, 0, 1), "CharaOor")
            wiErr("CDFLAG", i(1, 1, 0), 1L, "CharaOor")
        })
        out.add(Case("chara2_CDFLAG_argcount", "dense,chara2,int,chara,argcount,error", NOTE_OOB).apply {
            riErr("CDFLAG", longArrayOf(), "ArgCount")
            riErr("CDFLAG", i(0, 0), "ArgCount")
            riErr("CDFLAG", i(0, 0, 0, 0), "ArgCount")
            wiErr("CDFLAG", i(0, 0), 1L, "ArgCount")
        })
        out.add(Case("chara2_CDFLAG_rt_oob", "sparse,rt,chara2,int,chara,error", NOTE_OOB).apply {
            rirErr("CDFLAG", i(2, 0, 0), "CharaOor")
            rirErr("CDFLAG", i(0, 1, 0), "CharaOor")
            wirErr("CDFLAG", i(0, 0, 1), 1L, "CharaOor")
        })
        out.add(Case("chara_str_CSTR_dense", "dense,chara_str,str,chara,write,read", NOTE_DENSE).apply {
            ws("CSTR", i(0, 0), "abc")
            rs("CSTR", i(0, 0), "abc")
            ws("CSTR", i(1, 99), "末😀")
            rs("CSTR", i(1, 99), "末😀")
            ws("CSTR", i(0, 0), "")
            rs("CSTR", i(0, 0), "")
            ws("CSTR", i(1, 0), "x\"y")
            rs("CSTR", i(1, 0), "x\"y")
        })
        out.add(Case("chara_str_CSTR_oob", "dense,chara_str,str,chara,oob,error", NOTE_OOB).apply {
            rsErr("CSTR", i(2, 0), "CharaOor")
            rsErr("CSTR", i(-1, 0), "CharaOor")
            rsErr("CSTR", i(0, 100), "CharaOor")
            wsErr("CSTR", i(2, 0), "x", "CharaOor")
            wsErr("CSTR", i(0, -1), "x", "CharaOor")
        })
        out.add(Case("chara_str_CSTR_argcount", "dense,chara_str,str,chara,argcount,error", NOTE_OOB).apply {
            rsErr("CSTR", longArrayOf(), "ArgCount")
            rsErr("CSTR", i(0), "ArgCount")
            rsErr("CSTR", i(0, 0, 0), "ArgCount")
            wsErr("CSTR", i(0), "x", "ArgCount")
        })
        out.add(Case("chara_str_CSTR_rt_sparse", "sparse,rt,chara_str,str,chara", NOTE_STR_SPARSE).apply {
            rsr("CSTR", i(0, 150), "")
            wsr("CSTR", i(0, 150), "稀疏😀")
            rsr("CSTR", i(0, 150), "稀疏😀")
            wsr("CSTR", i(1, 151), "neg")
            rsr("CSTR", i(1, 151), "neg")
            wsr("CSTR", i(1, 151), "")
            rsr("CSTR", i(1, 151), "")
            rsrErr("CSTR", i(2, 150), "CharaOor")
        })

        out.add(Case("user_i1_dense", "user,dense,int,1d,write,read", NOTE_USER).apply {
            decl("U_I1", "GInt1", 7)
            wi("U_I1", i(0), 5L)
            ri("U_I1", i(0), 5L)
            wi("U_I1", i(6), -9L)
            ri("U_I1", i(6), -9L)
            wi("U_I1", i(6), 0L)
            ri("U_I1", i(6), 0L)
        })
        out.add(Case("user_i1_oob", "user,dense,int,1d,oob,error", NOTE_OOB).apply {
            decl("U_I1", "GInt1", 7)
            riErr("U_I1", i(7), "Oor")
            riErr("U_I1", i(-1), "Oor")
            wiErr("U_I1", i(7), 1L, "Oor")
            wiErr("U_I1", i(-1), 1L, "Oor")
        })
        out.add(Case("user_i1_argcount", "user,dense,int,1d,argcount,error", NOTE_OOB).apply {
            decl("U_I1", "GInt1", 7)
            riErr("U_I1", longArrayOf(), "ArgCount")
            wiErr("U_I1", longArrayOf(), 1L, "ArgCount")
            riErr("U_I1", i(0, 0), "ArgCount")
        })
        out.add(Case("user_s1_dense", "user,dense,str,1d,string,write,read", NOTE_USER).apply {
            decl("U_S1", "GStr1", 5)
            ws("U_S1", i(0), "abc")
            rs("U_S1", i(0), "abc")
            ws("U_S1", i(4), "末😀")
            rs("U_S1", i(4), "末😀")
            ws("U_S1", i(4), "new")
            rs("U_S1", i(4), "new")
            ws("U_S1", i(4), "")
            rs("U_S1", i(4), "")
        })
        out.add(Case("user_s1_oob", "user,dense,str,1d,oob,error", NOTE_OOB).apply {
            decl("U_S1", "GStr1", 5)
            rsErr("U_S1", i(5), "Oor")
            wsErr("U_S1", i(5), "x", "Oor")
            rsErr("U_S1", i(-1), "Oor")
            wsErr("U_S1", i(-1), "x", "Oor")
        })
        out.add(Case("user_s1_argcount", "user,dense,str,1d,argcount,error", NOTE_OOB).apply {
            decl("U_S1", "GStr1", 5)
            rsErr("U_S1", longArrayOf(), "ArgCount")
            wsErr("U_S1", longArrayOf(), "x", "ArgCount")
            rsErr("U_S1", i(0, 0), "ArgCount")
        })
        out.add(Case("user_i2_dense", "user,dense,int,2d,write,read", NOTE_USER).apply {
            decl("U_I2", "GInt2", 3, 4)
            wi("U_I2", i(0, 0), 1L)
            ri("U_I2", i(0, 0), 1L)
            wi("U_I2", i(2, 3), -2L)
            ri("U_I2", i(2, 3), -2L)
            wi("U_I2", i(2, 3), 4L)
            ri("U_I2", i(2, 3), 4L)
        })
        out.add(Case("user_i2_oob", "user,dense,int,2d,oob,error", NOTE_OOB).apply {
            decl("U_I2", "GInt2", 3, 4)
            riErr("U_I2", i(3, 0), "Oor")
            riErr("U_I2", i(0, 4), "Oor")
            riErr("U_I2", i(-1, 0), "Oor")
            wiErr("U_I2", i(3, 3), 1L, "Oor")
        })
        out.add(Case("user_i2_argcount", "user,dense,int,2d,argcount,error", NOTE_OOB).apply {
            decl("U_I2", "GInt2", 3, 4)
            riErr("U_I2", longArrayOf(), "ArgCount")
            riErr("U_I2", i(0), "ArgCount")
            riErr("U_I2", i(0, 0, 0), "ArgCount")
        })
        out.add(Case("user_i3_dense", "user,dense,int,3d,write,read", NOTE_USER).apply {
            decl("U_I3", "GInt3", 2, 3, 4)
            wi("U_I3", i(0, 0, 0), 7L)
            ri("U_I3", i(0, 0, 0), 7L)
            wi("U_I3", i(1, 2, 3), -8L)
            ri("U_I3", i(1, 2, 3), -8L)
            wi("U_I3", i(1, 0, 2), 5L)
            ri("U_I3", i(1, 0, 2), 5L)
        })
        out.add(Case("user_i3_oob", "user,dense,int,3d,oob,error", NOTE_OOB).apply {
            decl("U_I3", "GInt3", 2, 3, 4)
            riErr("U_I3", i(2, 0, 0), "Oor")
            riErr("U_I3", i(0, 3, 0), "Oor")
            riErr("U_I3", i(0, 0, 4), "Oor")
            wiErr("U_I3", i(1, 2, 4), 9L, "Oor")
        })
        out.add(Case("user_i3_argcount", "user,dense,int,3d,argcount,error", NOTE_OOB).apply {
            decl("U_I3", "GInt3", 2, 3, 4)
            riErr("U_I3", longArrayOf(), "ArgCount")
            riErr("U_I3", i(0, 0), "ArgCount")
            riErr("U_I3", i(0, 0, 0, 0), "ArgCount")
        })
        out.add(Case("user_s2_dense", "user,dense,str,2d,string,write,read", NOTE_USER).apply {
            decl("U_S2", "GStr1", 2, 3)
            ws("U_S2", i(0, 0), "a")
            rs("U_S2", i(0, 0), "a")
            ws("U_S2", i(1, 2), "末😀")
            rs("U_S2", i(1, 2), "末😀")
            ws("U_S2", i(1, 2), "")
            rs("U_S2", i(1, 2), "")
        })
        out.add(Case("user_s2_oob", "user,dense,str,2d,oob,error", NOTE_OOB).apply {
            decl("U_S2", "GStr1", 2, 3)
            rsErr("U_S2", i(2, 0), "Oor")
            rsErr("U_S2", i(0, 3), "Oor")
            wsErr("U_S2", i(2, 0), "x", "Oor")
            wsErr("U_S2", i(0, -1), "x", "Oor")
        })
        out.add(Case("user_s2_argcount", "user,dense,str,2d,argcount,error", NOTE_OOB).apply {
            decl("U_S2", "GStr1", 2, 3)
            rsErr("U_S2", longArrayOf(), "ArgCount")
            rsErr("U_S2", i(0), "ArgCount")
            rsErr("U_S2", i(0, 0, 0), "ArgCount")
        })
        out.add(Case("user_s3_dense", "user,dense,str,3d,string,write,read", NOTE_USER).apply {
            decl("U_S3", "GStr1", 2, 2, 2)
            ws("U_S3", i(0, 0, 0), "x")
            rs("U_S3", i(0, 0, 0), "x")
            ws("U_S3", i(1, 1, 1), "é😀")
            rs("U_S3", i(1, 1, 1), "é😀")
            ws("U_S3", i(1, 0, 1), "")
            rs("U_S3", i(1, 0, 1), "")
        })
        out.add(Case("user_s3_oob", "user,dense,str,3d,oob,error", NOTE_OOB).apply {
            decl("U_S3", "GStr1", 2, 2, 2)
            rsErr("U_S3", i(2, 0, 0), "Oor")
            rsErr("U_S3", i(0, 2, 0), "Oor")
            rsErr("U_S3", i(0, 0, 2), "Oor")
            wsErr("U_S3", i(1, 0, 2), "x", "Oor")
        })
        out.add(Case("user_s3_argcount", "user,dense,str,3d,argcount,error", NOTE_OOB).apply {
            decl("U_S3", "GStr1", 2, 2, 2)
            rsErr("U_S3", i(0, 0), "ArgCount")
            wsErr("U_S3", i(0, 0, 0, 0), "x", "ArgCount")
        })
        out.add(Case("user_c1_dense", "user,dense,chara1,int,chara,write,read", NOTE_USER).apply {
            decl("U_C1", "CInt1", 5)
            wi("U_C1", i(0, 0), 11L)
            ri("U_C1", i(0, 0), 11L)
            wi("U_C1", i(1, 4), -22L)
            ri("U_C1", i(1, 4), -22L)
            wi("U_C1", i(1, 0), 3L)
            ri("U_C1", i(1, 0), 3L)
        })
        out.add(Case("user_c1_oob", "user,dense,chara1,int,chara,oob,error", NOTE_OOB).apply {
            decl("U_C1", "CInt1", 5)
            riErr("U_C1", i(2, 0), "CharaOor")
            riErr("U_C1", i(0, 5), "CharaOor")
            riErr("U_C1", i(-1, 0), "CharaOor")
            wiErr("U_C1", i(0, 5), 1L, "CharaOor")
        })
        out.add(Case("user_c1_argcount", "user,dense,chara1,int,chara,argcount,error", NOTE_OOB).apply {
            decl("U_C1", "CInt1", 5)
            riErr("U_C1", longArrayOf(), "ArgCount")
            riErr("U_C1", i(0), "ArgCount")
            riErr("U_C1", i(0, 0, 0), "ArgCount")
        })
        out.add(Case("user_c2_dense", "user,dense,chara2,int,chara,write,read", NOTE_USER).apply {
            decl("U_C2", "CInt2", 2, 3)
            wi("U_C2", i(0, 0, 0), 5L)
            ri("U_C2", i(0, 0, 0), 5L)
            wi("U_C2", i(1, 1, 2), -6L)
            ri("U_C2", i(1, 1, 2), -6L)
            wi("U_C2", i(1, 1, 2), 7L)
            ri("U_C2", i(1, 1, 2), 7L)
        })
        out.add(Case("user_c2_oob", "user,dense,chara2,int,chara,oob,error", NOTE_OOB).apply {
            decl("U_C2", "CInt2", 2, 3)
            riErr("U_C2", i(2, 0, 0), "CharaOor")
            riErr("U_C2", i(0, 2, 0), "CharaOor")
            riErr("U_C2", i(0, 0, 3), "CharaOor")
            wiErr("U_C2", i(1, 2, 0), 1L, "CharaOor")
        })
        out.add(Case("user_c2_argcount", "user,dense,chara2,int,chara,argcount,error", NOTE_OOB).apply {
            decl("U_C2", "CInt2", 2, 3)
            riErr("U_C2", i(0, 0), "ArgCount")
            riErr("U_C2", i(0), "ArgCount")
            riErr("U_C2", i(0, 0, 0, 0), "ArgCount")
        })
        out.add(Case("user_cs1_dense", "user,dense,chara_str,str,chara,write,read", NOTE_USER).apply {
            decl("U_CS1", "CStr1", 4)
            ws("U_CS1", i(0, 0), "a")
            rs("U_CS1", i(0, 0), "a")
            ws("U_CS1", i(1, 3), "末😀")
            rs("U_CS1", i(1, 3), "末😀")
            ws("U_CS1", i(1, 3), "")
            rs("U_CS1", i(1, 3), "")
        })
        out.add(Case("user_cs1_oob", "user,dense,chara_str,str,chara,oob,error", NOTE_OOB).apply {
            decl("U_CS1", "CStr1", 4)
            rsErr("U_CS1", i(2, 0), "CharaOor")
            rsErr("U_CS1", i(0, 4), "CharaOor")
            wsErr("U_CS1", i(0, 4), "x", "CharaOor")
            wsErr("U_CS1", i(-1, 0), "x", "CharaOor")
        })
        out.add(Case("user_cs1_argcount", "user,dense,chara_str,str,chara,argcount,error", NOTE_OOB).apply {
            decl("U_CS1", "CStr1", 4)
            rsErr("U_CS1", longArrayOf(), "ArgCount")
            rsErr("U_CS1", i(0), "ArgCount")
            rsErr("U_CS1", i(0, 0, 0), "ArgCount")
        })
        out.add(Case("user_cs2_dense", "user,dense,chara_str,str,chara,2d,write,read", NOTE_USER).apply {
            decl("U_CS2", "CStr1", 2, 2)
            ws("U_CS2", i(0, 0, 0), "a")
            rs("U_CS2", i(0, 0, 0), "a")
            ws("U_CS2", i(1, 1, 1), "末😀")
            rs("U_CS2", i(1, 1, 1), "末😀")
            ws("U_CS2", i(1, 1, 1), "")
            rs("U_CS2", i(1, 1, 1), "")
        })
        out.add(Case("user_cs2_oob", "user,dense,chara_str,str,chara,2d,oob,error", NOTE_OOB).apply {
            decl("U_CS2", "CStr1", 2, 2)
            rsErr("U_CS2", i(2, 0, 0), "CharaOor")
            rsErr("U_CS2", i(0, 2, 0), "CharaOor")
            rsErr("U_CS2", i(0, 0, 2), "CharaOor")
            wsErr("U_CS2", i(0, 1, 2), "x", "CharaOor")
        })
        out.add(Case("user_cs2_argcount", "user,dense,chara_str,str,chara,2d,argcount,error", NOTE_OOB).apply {
            decl("U_CS2", "CStr1", 2, 2)
            rsErr("U_CS2", i(0, 0), "ArgCount")
            wsErr("U_CS2", i(0, 0, 0, 0), "x", "ArgCount")
        })

        return out
    }
}
