package com.kotera.port.kernel

import com.kotera.port.core.compile.ErbProgramCompiler
import com.kotera.port.core.compile.FuncSig
import com.kotera.port.core.compat.StringCompareDialect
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
import java.security.MessageDigest
import java.util.Locale

/**
 * M3 exec-vector capture on the JVM reference engine (WAVE-18 lane k0-oracle-m3).
 *
 * Each vector is an ERB source fragment (a `@MAIN` function plus optional callees)
 * compiled in memory with LineParser + ErbProgramCompiler, then run on ProcessRuntime.
 * Unlike the M0 event stream, the observable here is a triple:
 *   - returned value of the entry call (`return_int`),
 *   - final RESULT / RESULTS system variables (`result_int`, `result_str_utf16le_hex`),
 *   - the whole console text (`console_utf16le_hex`, lowercase UTF-16LE hex).
 * A vector that is rejected while parsing/compiling records `status=compile_error`;
 * one that throws while running records `status=error` with the exception chain, so
 * hard-error semantics (float /0, float %, integer MIN / -1) are first-class vectors.
 *
 * Output tree (must be deterministic, the generator runs this twice and compares sha):
 *   <out>/cases/<case_id>.erb     source text compiled for the vector (input)
 *   <out>/cases/<case_id>.json    expected output (see fields below)
 *   <out>/manifest.tsv            index: one row per case, in case_id order
 *
 * JSON schema `kotera-kernel-exec-vector/v1`:
 *   schema, case_id, group, dialect (fixed|legacy), entry, anchor, note,
 *   source_sha256, status (ok|error|compile_error), return_int (int|null),
 *   result_int (int|null), result_str_utf16le_hex, console_utf16le_hex,
 *   error_class, error_message_utf16le_hex,
 *   cause_class, cause_message_utf16le_hex
 *
 * Text hex encodes a Kotlin String's UTF-16 code units little-endian (two hex digits
 * per byte), identical to the M0/M3a convention. Console text is the concatenation
 * of every ConsoleSink.print / printLine / newLine emitted during the whole call,
 * including runtime warnings such as integer overflow and zero-divide.
 */
object ExecVectorsCapture {
    private const val SCHEMA = "kotera-kernel-exec-vector/v1"
    private const val HEX = "0123456789abcdef"

    // ------------------------------------------------------------------ model

    private class FuncDef(val name: String, val params: List<String>, val body: List<String>)

    private class Vector(
        val id: String,
        val group: String,
        val dialect: String,
        val anchor: String,
        val note: String,
        val funcs: List<FuncDef>,
        val entry: String = "MAIN",
    ) {
        /** The exact source text written to cases/<id>.erb and compiled. */
        fun sourceText(): String {
            val sb = StringBuilder()
            for ((i, f) in funcs.withIndex()) {
                if (i > 0) sb.append('\n')
                sb.append('@').append(f.name)
                if (f.params.isNotEmpty()) sb.append('(').append(f.params.joinToString(", ")).append(')')
                sb.append('\n')
                for (line in f.body) sb.append(line).append('\n')
            }
            return sb.toString()
        }
    }

    private class CaseResult(
        val id: String,
        val group: String,
        val dialect: String,
        val entry: String,
        val anchor: String,
        val note: String,
        val sourceSha: String,
        val status: String,
        val returnInt: Long?,
        val resultInt: Long?,
        val resultStrHex: String,
        val consoleHex: String,
        val errorClass: String,
        val errorMessageHex: String,
        val causeClass: String,
        val causeMessageHex: String,
    )

    private class RecordingConsoleSink : ConsoleSink by NoopConsoleSink {
        val text = StringBuilder()

        override fun print(text: String) {
            this.text.append(text)
        }

        /** lineEnd 只是主机缓冲的断行标记；真正的换行由随后的 newLine()（L/W 后缀）送达。 */
        override fun print(text: String, lineEnd: Boolean) {
            this.text.append(text)
        }

        override fun printLine(text: String) {
            this.text.append(text).append('\n')
        }

        override fun printPlain(text: String) {
            this.text.append(text)
        }

        override fun newLine() {
            this.text.append('\n')
        }
    }

    // --------------------------------------------------------------- helpers

    private fun parseFn(text: String): FuncDef {
        val lines = text.trimIndent().lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith(";") }
        require(lines.isNotEmpty()) { "empty function text" }
        val header = Regex("^@([^\\s(]+)(?:\\((.*)\\))?\\s*$")
        val m = header.matchEntire(lines[0]) ?: throw IllegalArgumentException("bad function header: ${lines[0]}")
        val name = m.groupValues[1].uppercase()
        val argList = m.groupValues[2].trim()
        val params = if (argList.isEmpty()) emptyList() else argList.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        return FuncDef(name, params, lines.drop(1))
    }

    private class VecBuilder {
        val funcs = ArrayList<FuncDef>()
        fun fn(text: String) {
            funcs.add(parseFn(text))
        }
    }

    private fun vec(
        id: String,
        group: String,
        anchor: String,
        note: String,
        dialect: String = "fixed",
        body: VecBuilder.() -> Unit,
    ): Vector {
        val b = VecBuilder()
        b.body()
        return Vector(id, group, dialect, anchor, note, b.funcs)
    }

    private fun utf16leHex(s: String): String {
        val sb = StringBuilder(s.length * 4)
        for (ch in s) {
            val v = ch.code
            sb.append(HEX[(v ushr 4) and 0xF]).append(HEX[v and 0xF])
                .append(HEX[(v ushr 12) and 0xF]).append(HEX[(v ushr 8) and 0xF])
        }
        return sb.toString()
    }

    private fun sha256(bytes: ByteArray): String {
        val d = MessageDigest.getInstance("SHA-256").digest(bytes)
        val sb = StringBuilder(d.size * 2)
        for (b in d) {
            val v = b.toInt() and 0xFF
            sb.append(HEX[v ushr 4]).append(HEX[v and 0xF])
        }
        return sb.toString()
    }

    private fun jsonStr(s: String): String {
        val sb = StringBuilder(s.length + 2)
        sb.append('"')
        for (ch in s) {
            when (ch) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (ch.code < 0x20) sb.append(String.format(Locale.ROOT, "\\u%04x", ch.code)) else sb.append(ch)
            }
        }
        sb.append('"')
        return sb.toString()
    }

    private fun tsvField(s: String): String = s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ')

    // ------------------------------------------------------------- C# anchors
    // All anchors point at the 4.981 fork reference tree (read-only) under:
    //   reference/emuera-skia-4.981/Emuera/Runtime/Script/Statements/
    // with short names used in the anchor strings below.

    private const val IC = "emuera-skia-4.981 Instraction.Child.cs"
    private const val OM = "emuera-skia-4.981 OperatorMethod.cs"
    private const val SA = "emuera-skia-4.981 SafeArithmetic.cs"

    // ---------------------------------------------------------------- vectors

    private fun defineVectors(): List<Vector> {
        val out = ArrayList<Vector>()

        // ---- IF ----------------------------------------------------------
        out += vec(
            "if_true_no_else", "if", "$IC:3292-3343 (IF_Instruction; ELSE 3308-3316)",
            "IF 1 条件为真只执行 THEN 体；ENDIF 后继续。期望 console=A\\n、返回 0。",
        ) {
            fn("""
                @MAIN
                IF 1
                PRINTL A
                ENDIF
                RETURN 0
            """)
        }
        out += vec(
            "if_elseif_selected", "if", "$IC:3308-3338 (IF_Instruction IfCaseList 求值)",
            "IF 0 跳过，ELSEIF 1 命中，ELSE 不执行；期望 console=ELSEIF\\n。",
        ) {
            fn("""
                @MAIN
                IF 0
                PRINTL IF
                ELSEIF 1
                PRINTL ELSEIF
                ELSE
                PRINTL ELSE
                ENDIF
                RETURN 0
            """)
        }
        out += vec(
            "if_else_fallback", "if", "$IC:3312-3315 (ELSE 作为跳转目标)",
            "IF 0 且只有 ELSE 时进入 ELSE 分支；期望 console=F\\n。",
        ) {
            fn("""
                @MAIN
                IF 0
                PRINTL T
                ELSE
                PRINTL F
                ENDIF
                RETURN 0
            """)
        }
        out += vec(
            "if_elseif_false_to_else", "if", "$IC:3323-3338 (ELSEIF 逐个求值后落到 ELSE)",
            "IF 0 / ELSEIF 0 均假 → ELSE；期望 console=C\\n。",
        ) {
            fn("""
                @MAIN
                IF 0
                PRINTL A
                ELSEIF 0
                PRINTL B
                ELSE
                PRINTL C
                ENDIF
                RETURN 0
            """)
        }
        out += vec(
            "if_truthy_nonzero", "if", "$IC:3334 (value != 0 即真)",
            "非 1 非零整数 2 也是真；期望 console=NZ\\n。",
        ) {
            fn("""
                @MAIN
                IF 2
                PRINTL NZ
                ENDIF
                RETURN 0
            """)
        }

        // ---- WHILE -------------------------------------------------------
        out += vec(
            "while_counts_to_three", "while", "$IC:3205-3218 (WHILE_Instruction; 真则穿行, 假则跳到对应 WEND 之后)",
            "LOCAL 从 0 累加到 3；每轮打印 1,2,3；RETURN LOCAL → 3。",
        ) {
            fn("""
                @MAIN
                LOCAL = 0
                WHILE LOCAL < 3
                LOCAL = LOCAL + 1
                PRINTVL LOCAL
                WEND
                RETURN LOCAL
            """)
        }
        out += vec(
            "while_zero_iterations", "while", "$IC:3215-3217 (首次条件为假直接 JumpTo)",
            "WHILE 0 入口即假，body 不执行；期望 console=0\\n、返回 0。",
        ) {
            fn("""
                @MAIN
                LOCAL = 0
                WHILE LOCAL
                LOCAL = 1
                WEND
                PRINTVL LOCAL
                RETURN 0
            """)
        }

        // ---- REPEAT / REND ------------------------------------------------
        out += vec(
            "repeat_three_counts", "repeat", "$IC:3174-3202 (REPEAT/FOR 构造: LoopCounter=Start, LoopEnd, LoopStep), 3629-3653 (REND 增量)",
            "REPEAT 3 以 COUNT 计 0,1,2 共 3 轮；REND 自增 COUNT 后 CONDITION 判 LoopEnd>counter；返回 COUNT → 3。",
        ) {
            fn("""
                @MAIN
                REPEAT 3
                PRINTVL COUNT
                REND
                RETURN COUNT
            """)
        }
        out += vec(
            "repeat_zero_skips_body", "repeat", "$IC:3197-3201 (循环入口判 LoopEnd>counter 且 step>0)",
            "REPEAT 0 0 轮，体不执行；REND 后 COUNT=0；期望 console=0\\n。",
        ) {
            fn("""
                @MAIN
                REPEAT 0
                PRINTVL COUNT
                REND
                PRINTVL COUNT
                RETURN 0
            """)
        }

        // ---- FOR / NEXT ---------------------------------------------------
        out += vec(
            "for_ascending_exclusive_end", "for", "$IC:3174-3202, 3645-3653 (FOR/NEXT: 计数从 Start 到 End 前停, 步进 += Step)",
            "FOR LOCAL,0,5 排他上界：打印 0..4，结束时 LOCAL=5；返回 5。",
        ) {
            fn("""
                @MAIN
                FOR LOCAL, 0, 5
                PRINTVL LOCAL
                NEXT
                RETURN LOCAL
            """)
        }
        out += vec(
            "for_negative_step", "for", "$IC:3199 (LoopStep<0 且 LoopEnd<counter 才可执行), 3651-3652",
            "步长 -1 降序 4,3,2,1（End 排他）；结束时 LOCAL=0；返回 0。",
        ) {
            fn("""
                @MAIN
                FOR LOCAL, 4, 0, -1
                PRINTVL LOCAL
                NEXT
                RETURN LOCAL
            """)
        }
        out += vec(
            "for_zero_step_skips_body", "for", "$IC:3197-3201 (step=0 既不满足 >0 也不满足 <0 → JumpTo 出口)",
            "步长 0 时入口即退出，但计数器先被置为 Start(0)；体不执行；期望 console=0\\n。",
        ) {
            fn("""
                @MAIN
                FOR LOCAL, 0, 5, 0
                PRINTL body
                NEXT
                PRINTVL LOCAL
                RETURN 0
            """)
        }
        out += vec(
            "for_empty_positive_range", "for", "$IC:3197 (step>0 且 LoopEnd>LoopCounter 才进入)",
            "Start=5 End=3 正步长无迭代，LOCAL 保留初始 5；期望 console=5\\n。",
        ) {
            fn("""
                @MAIN
                FOR LOCAL, 5, 3
                PRINTL body
                NEXT
                PRINTVL LOCAL
                RETURN 0
            """)
        }
        out += vec(
            "for_step_snapshot_once", "for",
            "$IC:3194-3196 (Start/End/Step 在 FOR 行一次性求值存 LoopCounter/LoopEnd/LoopStep), 3647 (NEXT 用 LoopStep 快照)",
            "步长表达式 LOCAL:2 在 FOR 行取快照(1)；体内把 LOCAL:2 改成 2 不影响 NEXT 步进，仍走 6 轮；期望 LOCAL=6、LOCAL:1=6，console 6\\n6\\n。",
        ) {
            fn("""
                @MAIN
                LOCAL:2 = 1
                FOR LOCAL, 0, 6, LOCAL:2
                LOCAL:2 = 2
                LOCAL:1 = LOCAL:1 + 1
                NEXT
                PRINTVL LOCAL:1
                PRINTVL LOCAL
                RETURN 0
            """)
        }

        // ---- SELECTCASE / CASE / CASEELSE / ENDSELECT ---------------------
        out += vec(
            "switch_int_exact_match", "switch", "$IC:3347-3444 (SELECTCASE_Instruction; 整型精确匹配目标 CASE)",
            "SELECTCASE 2 命中 CASE 2 分支，不落 CASEELSE 也不穿到别的 CASE；期望 console=two\\n。",
        ) {
            fn("""
                @MAIN
                LOCAL = 2
                SELECTCASE LOCAL
                CASE 1
                PRINTL one
                CASE 2
                PRINTL two
                CASEELSE
                PRINTL other
                ENDSELECT
                PRINTL done
                RETURN 0
            """)
        }
        out += vec(
            "switch_caseelse", "switch", "$IC:3391-3394 (CASEELSE 候选默认分支)",
            "值 9 不匹配任何 CASE → CASEELSE；期望 console=other\\ndone\\n。",
        ) {
            fn("""
                @MAIN
                LOCAL = 9
                SELECTCASE LOCAL
                CASE 1
                PRINTL one
                CASE 2
                PRINTL two
                CASEELSE
                PRINTL other
                ENDSELECT
                PRINTL done
                RETURN 0
            """)
        }
        out += vec(
            "switch_int_range_hit", "switch", "$IC:3401-3412 (CaseExpression.GetBool 整型范围), CaseExpression.cs:62-70 (lo TO hi 判定)",
            "CASE 3 TO 5 闭区间含 4；期望 console=inrange\\n。",
        ) {
            fn("""
                @MAIN
                LOCAL = 4
                SELECTCASE LOCAL
                CASE 3 TO 5
                PRINTL inrange
                CASEELSE
                PRINTL no
                ENDSELECT
                RETURN 0
            """)
        }
        out += vec(
            "switch_int_range_edges", "switch", "$IC:3401-3412 (范围判定), CaseExpression.cs:62-70",
            "同一向量验证闭区间两端 3 与 5 都命中、6 落到 CASEELSE；期望 console=3:yes\\n5:yes\\n6:no\\n。",
        ) {
            fn("""
                @MAIN
                SELECTCASE 3
                CASE 3 TO 5
                PRINTL 3:yes
                CASEELSE
                PRINTL 3:no
                ENDSELECT
                SELECTCASE 5
                CASE 3 TO 5
                PRINTL 5:yes
                CASEELSE
                PRINTL 5:no
                ENDSELECT
                SELECTCASE 6
                CASE 3 TO 5
                PRINTL 6:yes
                CASEELSE
                PRINTL 6:no
                ENDSELECT
                RETURN 0
            """)
        }
        out += vec(
            "switch_no_match_without_else", "switch", "$IC:3377 (无匹配且无 CASEELSE 跳 ENDSELECT 之后)",
            "SELECTCASE 7 无匹配且无 CASEELSE → 直接退出 ENDSELECT，继续后续语句；期望 console=after\\n。",
        ) {
            fn("""
                @MAIN
                SELECTCASE 7
                CASE 1
                PRINTL x
                ENDSELECT
                PRINTL after
                RETURN 0
            """)
        }
        out += vec(
            "switch_string_range", "switch", "$IC:3427-3437 (字符串型 SelectCase 用 CaseExpression.GetBool), CaseExpression.cs:62-70, ArgBuilders.kt:1907-1930 (字符串变量 = 右侧是 FORM 串不是表达式：'= 才按表达式求值)",
            "SELECTCASE 字符串变量 LOCALS=\"b\"（用 '= 表达式赋值；该 fork 的字符串变量 = 是 FORM 串、双引号会被当字面量收进去）命中 CASE \"a\" TO \"c\" 范围；期望 console=hit\\n。",
        ) {
            fn("""
                @MAIN
                LOCALS '= "b"
                SELECTCASE LOCALS
                CASE "a" TO "c"
                PRINTL hit
                CASEELSE
                PRINTL miss
                ENDSELECT
                RETURN 0
            """)
        }

        out += vec(
            "switch_string_literal_range", "switch", "$IC:3427-3437 (字符串型 SelectCase 用 CaseExpression.GetBool), CaseExpression.cs:62-70",
            "SELECTCASE 字符串字面量 \"b\"（不经变量）命中 CASE \"a\" TO \"c\" 范围；期望 console=hit\\n。",
        ) {
            fn("""
                @MAIN
                SELECTCASE "b"
                CASE "a" TO "c"
                PRINTL hit
                CASEELSE
                PRINTL miss
                ENDSELECT
                RETURN 0
            """)
        }
        out += vec(
            "switch_string_var_equality", "switch", "$IC:3408-3425 (字符串型 SELECTCASE + CASE 等值表达式比较), ArgBuilders.kt:1907-1930 (字符串 = 是 FORM 串；'= 才求值表达式)",
            "LOCALS '= \"b\" 可读回并打印 b；SELECTCASE LOCALS 的 CASE \"b\" 等值分支命中；期望 console=b\\neq\\n。",
        ) {
            fn("""
                @MAIN
                LOCALS '= "b"
                PRINTFORML %LOCALS%
                SELECTCASE LOCALS
                CASE "b"
                PRINTL eq
                CASEELSE
                PRINTL ne
                ENDSELECT
                RETURN 0
            """)
        }

        // ---- GOTO ----------------------------------------------------------
        out += vec(
            "goto_forward_skip", "goto", "$IC:3877-3944 (GOTO_Instruction; 常量标签在 SetJumpTo 绑定, 执行期跳转)",
            "向前跳过 PRINTL no 直达 \\\$SKIP；期望 console=yes\\n。",
        ) {
            fn("""
                @MAIN
                GOTO SKIP
                PRINTL no
                ${'$'}SKIP
                PRINTL yes
                RETURN 0
            """)
        }
        out += vec(
            "goto_backward_loop", "goto", "$IC:3877-3944 (\$label 定义与向后 GOTO 成环)",
            "\\\$AGAIN 标签 + 条件 GOTO 构成循环，LOCAL 0→3；期望 console=3\\n、返回 0。",
        ) {
            fn("""
                @MAIN
                LOCAL = 0
                ${'$'}AGAIN
                LOCAL = LOCAL + 1
                IF LOCAL < 3
                GOTO AGAIN
                ENDIF
                PRINTVL LOCAL
                RETURN 0
            """)
        }

        // ---- CALL / CALLS / CALLFORM / JUMP ---------------------------------
        out += vec(
            "call_add2", "call", "$IC:3747-3845 (CALL_Instruction; 3867-3844 DoInstruction: IntoFunction), FunctionIdentifier.cs:4041 附近",
            "CALL ADD2(7,5) 传整型实参进入函数帧，RETURN 12 写回 RESULT；PRINTVL RESULT → 12。",
        ) {
            fn("""
                @MAIN
                CALL ADD2(7, 5)
                PRINTVL RESULT
                RETURN RESULT
            """)
            fn("""
                @ADD2(ARG, ARG:1)
                RETURN ARG + ARG:1
            """)
        }
        out += vec(
            "call_recursive_factorial", "call", "C# 4.981 reference ExecutionContext.cs:10-15,78-82 + Process.State.cs:650-651 (每次 CALL PushContext 新建 Local/Arg 数组=独立帧 → 阶乘应 120); Kotlin VariableStore.kt:681-692,3297-3312 (局部状态按函数共享, 递归帧共用同一 LocalState → oracle 实测 1)",
            "语义差异（详见 evidence/lanes/k0-oracle-m3.md）：C# 4.981 每次调用新建 ExecutionContext 局部数组，递归 FACT(5) 应为 120；Kotlin oracle 当前实测返回 1（内层 FACT(1) 改写共享 ARG 后各级 RETURN ARG*RESULT 都得 1）。本向量只记录 Kotlin oracle 当前实际 console=1\\n、返回 1，不代表 C# 4.981 语义，待根因层裁决。",
        ) {
            fn("""
                @MAIN
                CALL FACT(5)
                PRINTVL RESULT
                RETURN RESULT
            """)
            fn("""
                @FACT(ARG)
                IF ARG <= 1
                RETURN 1
                ENDIF
                CALL FACT(ARG - 1)
                RETURN ARG * RESULT
            """)
        }
        out += vec(
            "call_recursive_shared_arg_trace", "call", "C# 4.981 execution context ExecutionContext.cs:10-15,78-82 + Process.State.cs:650-651 (每次 CALL PushContext 新建数组=独立帧 → 应 in=3/in=2/in=1/back=2 r=1/back=3 r=2/120); Kotlin VariableStore.kt:681-692,3297-3312 (共享 LocalState → oracle 实测 in=3/in=2/in=1/back=1 r=1/back=1 r=1/1)",
            "共享 ARG 追踪（记录 Kotlin oracle 当前实际）：F(3)→F(2)→F(1) 打印 in=3,in=2,in=1；回到外层后 ARG 仍是 1 → 两次 back=1 r=1，MAIN 打印 1。C# 4.981 每帧独立（ExecutionContext.cs:20-82）本应 back=2 r=1、back=3 r=2、返回 120，故本向量标明 Kotlin 端口与 C# 的差异，待裁决。",
        ) {
            fn("""
                @MAIN
                CALL F(3)
                PRINTVL RESULT
                RETURN RESULT
            """)
            fn("""
                @F(ARG)
                PRINTFORML in={ARG}
                IF ARG <= 1
                RETURN 1
                ENDIF
                CALL F(ARG - 1)
                PRINTFORML back={ARG} r={RESULT}
                RETURN ARG * RESULT
            """)
        }
        out += vec(
            "call_nested_return_chain", "call", "$IC:3805-3845 (CALL DoInstruction 返回链)",
            "OUTER 调 INNER(20) 得 40 后 RETURN 41；MAIN 打印 RESULT；期望 console=41\\n、返回 41。",
        ) {
            fn("""
                @MAIN
                CALL OUTER()
                PRINTVL RESULT
                RETURN RESULT
            """)
            fn("""
                @OUTER()
                CALL INNER(20)
                RETURN RESULT + 1
            """)
            fn("""
                @INNER(ARG)
                RETURN ARG * 2
            """)
        }
        out += vec(
            "call_string_arg", "call", "$IC:3747-3845 (CALL 对字符串实参经 ConvertArg 复制到形参), FormStringTerm.kt:231-245 (4.981 fork: { } 仅数值型, % % 才收字符串)",
            "CALL SHOW(\"str-arg\") 把字符串字面量传给形参 ARGS，函数内 PRINTFORML s=%ARGS%（字符串占位符必须用 % %，{ } 在 4.981 fork 只收数值型）；期望 console=s=str-arg\\n、返回 0。",
        ) {
            fn("""
                @MAIN
                CALL SHOW("str-arg")
                RETURN 0
            """)
            fn("""
                @SHOW(ARGS)
                PRINTFORML s=%ARGS%
                RETURN 0
            """)
        }
        out += vec(
            "callform_const_form", "call", "$IC:3747-3845 (CALLFORM 解析模板后走同一 CALL 指令; SP_CALLFORM 见 ArgBuilders.kt:910-979)",
            "CALLFORM ADD2(3, 4)：FORM 语法把整段「名(实参)」当表单解析（名 ADD2 + rowArgs 3,4），不是带引号的字符串；期望打印 7、返回 7。",
        ) {
            fn("""
                @MAIN
                CALLFORM ADD2(3, 4)
                PRINTVL RESULT
                RETURN RESULT
            """)
            fn("""
                @ADD2(ARG, ARG:1)
                RETURN ARG + ARG:1
            """)
        }
        out += vec(
            "jump_no_return_to_caller", "jump", "$IC:3805-3845 (CALL_Instruction; 3830 call.IsJump=isJump, 3844 state.IntoFunction)",
            "JUMP LEAF(5) 不发回 MAIN：LEAF 执行后直接回宿主，MAIN 的 PRINTL unreachable 与 RETURN 99 不执行；期望 console=5\\n、返回 6。",
        ) {
            fn("""
                @MAIN
                JUMP LEAF(5)
                PRINTL unreachable
                RETURN 99
            """)
            fn("""
                @LEAF(ARG)
                PRINTVL ARG
                RETURN ARG + 1
            """)
        }
        out += vec(
            "jump_with_arg_expression", "jump", "$IC:3805-3845 (CALL_Instruction: JUMP 尾跳，实参在调用点先求值), 3747-3760",
            "JUMP LEAF3(4 + 5) 实参表达式在 MAIN 帧求值得 9，尾跳后 LEAF3 打印 9 并 RETURN 18；MAIN 的 PRINTL never 与 RETURN 99 不执行；期望 console=9\\n、返回 18。",
        ) {
            fn("""
                @MAIN
                JUMP LEAF3(4 + 5)
                PRINTL never
                RETURN 99
            """)
            fn("""
                @LEAF3(ARG)
                PRINTVL ARG
                RETURN ARG * 2
            """)
        }
        out += vec(
            "calls_runtime_stmt_gap", "calls",
            "emuera-skia-4.981 Instraction.Child.cs:3950-4066 (CALLS_Instruction: STR_EXPRESSION 求值→解析脚本行→CallFunction) ; Kotlin FunctionCode.kt 无 CALLS 条目",
            "4.981 fork 有 CALLS 语句（字符串表达式当调用行执行），Kotlin FunctionCode 未见 CALLS 条目。本向量记录 JVM oracle 对该语法的实际处理（缺口证据，期望语义=按 C# 动态调用 ADD2(3,4) 得 7），不改生产代码。",
        ) {
            fn("""
                @MAIN
                CALLS "ADD2(3, 4)"
                PRINTVL RESULT
                RETURN RESULT
            """)
            fn("""
                @ADD2(ARG, ARG:1)
                RETURN ARG + ARG:1
            """)
        }
        out += vec(
            "calls_runtime_stmt_gap_comma_form", "calls",
            "emuera-skia-4.981 Instraction.Child.cs:3950-4066 (CALLS_Instruction, NAME, arg… 形态); Kotlin FunctionCode.kt 无 CALLS 条目",
            "CALLS \"ADD2, 3, 4\" 逗号分隔形态：同一缺口（Kotlin 未识别 CALLS，按赋值语句回落解析失败）；记录 compile_error 原文作缺口证据，期望语义=按 C# 动态调用 ADD2(3,4) 得 7。",
        ) {
            fn("""
                @MAIN
                CALLS "ADD2, 3, 4"
                PRINTVL RESULT
                RETURN RESULT
            """)
            fn("""
                @ADD2(ARG, ARG:1)
                RETURN ARG + ARG:1
            """)
        }

        // ---- BREAK / CONTINUE ----------------------------------------------
        out += vec(
            "break_while", "break", "$IC:3548-3570 (BREAK_Instruction; WHILE/DO 直接跳出口, FOR/REPEAT 先 ChangeValue(LoopStep))",
            "WHILE 内 LOCAL==3 时 BREAK 退出，不打印 3；期望 console=1\\n2\\n、返回 3。",
        ) {
            fn("""
                @MAIN
                LOCAL = 0
                WHILE LOCAL < 10
                LOCAL = LOCAL + 1
                IF LOCAL == 3
                BREAK
                ENDIF
                PRINTVL LOCAL
                WEND
                RETURN LOCAL
            """)
        }
        out += vec(
            "break_for_increments_counter", "break", "$IC:3559-3569 (BREAK: jumpTo.FunctionCode 非 WHILE/DO 时 LoopCounter.ChangeValue(LoopStep))",
            "FOR 内 LOCAL==2 时 BREAK：参考实现先在跳出前把循环计数 += Step → LOCAL=3；期望 console=0\\n1\\nstop\\n、返回 3。",
        ) {
            fn("""
                @MAIN
                FOR LOCAL, 0, 10
                IF LOCAL == 2
                PRINTL stop
                BREAK
                ENDIF
                PRINTVL LOCAL
                NEXT
                RETURN LOCAL
            """)
        }
        out += vec(
            "break_repeat_increments_count", "break", "$IC:3559-3569 (BREAK 对 REPEAT/FOR 同样先 ChangeValue(LoopStep))",
            "REPEAT 5 内 COUNT==1 时 BREAK，跳出前 COUNT 自增到 2；期望 console=0\\n、返回 2。",
        ) {
            fn("""
                @MAIN
                REPEAT 5
                IF COUNT == 1
                BREAK
                ENDIF
                PRINTVL COUNT
                REND
                RETURN COUNT
            """)
        }
        out += vec(
            "continue_for", "continue", "$IC:3573-3602 (CONTINUE: FOR/REPEAT 先 ChangeValue(LoopStep) 再验条件)",
            "FOR 0..4 在 LOCAL==2 时 CONTINUE：跳过打印 2 但仍步进；期望 console=0\\n1\\n3\\n4\\n、返回 5。",
        ) {
            fn("""
                @MAIN
                FOR LOCAL, 0, 5
                IF LOCAL == 2
                CONTINUE
                ENDIF
                PRINTVL LOCAL
                NEXT
                RETURN LOCAL
            """)
        }
        out += vec(
            "continue_while", "continue", "$IC:3573-3602 (CONTINUE 非 FOR/REPEAT 直接跳 LoopStart=跳回 WHILE 条件)",
            "WHILE 内 LOCAL==2 时 CONTINUE → 回条件判断；期望 console=1\\n3\\n4\\n、返回 4。",
        ) {
            fn("""
                @MAIN
                LOCAL = 0
                WHILE LOCAL < 4
                LOCAL = LOCAL + 1
                IF LOCAL == 2
                CONTINUE
                ENDIF
                PRINTVL LOCAL
                WEND
                RETURN LOCAL
            """)
        }
        out += vec(
            "continue_repeat", "continue", "$IC:3583-3601 (CONTINUE: FOR/REPEAT 计数步进后判断并回到循环头/条件)",
            "REPEAT 3 在 COUNT==1 时 CONTINUE：跳过打印 1，计数仍推进；期望 console=0\\n2\\n、返回 3。",
        ) {
            fn("""
                @MAIN
                REPEAT 3
                IF COUNT == 1
                CONTINUE
                ENDIF
                PRINTVL COUNT
                REND
                RETURN COUNT
            """)
        }

        // ---- RETURN ----------------------------------------------------------
        out += vec(
            "return_no_value_is_zero", "return", "$IC:3491-3517 (RETURN_Instruction; 3501-3506 无参 TermList.Length==0 → state.Return(0))",
            "子函数 @ZERO 裸 RETURN：返回 0，MAIN 打印 RESULT → 0。",
        ) {
            fn("""
                @MAIN
                CALL ZERO()
                PRINTVL RESULT
                RETURN RESULT
            """)
            fn("""
                @ZERO()
                RETURN
            """)
        }
        out += vec(
            "return_explicit_value", "return", "$IC:3491-3517 (RETURN exp: state.Return(exm.VEvaluator.RESULT) 3517)",
            "MAIN 显式计算 LOCAL=2*21 后 RETURN LOCAL → 返 42；返回值为 42。",
        ) {
            fn("""
                @MAIN
                LOCAL = 2 * 21
                RETURN LOCAL
            """)
        }
        out += vec(
            "return_early_from_if", "return", "$IC:3498-3517 (RETURN 任意控制流位置即刻返回)",
            "FIRST(0) 经末尾 RETURN 22；FIRST(1) 在 IF 内提前 RETURN 11；期望 console=22\\n11\\n、返回 0。",
        ) {
            fn("""
                @MAIN
                CALL FIRST(0)
                PRINTVL RESULT
                CALL FIRST(1)
                PRINTVL RESULT
                RETURN 0
            """)
            fn("""
                @FIRST(ARG)
                IF ARG
                RETURN 11
                ENDIF
                RETURN 22
            """)
        }
        out += vec(
            "return_explicit_zero_and_one", "return", "$IC:3491-3517 (RETURN_Instruction: TermList 求值 state.Return(值) 3517)",
            "RET0 显式 RETURN 0、RET1 显式 RETURN 1：MAIN 依次 CALL 后 PRINTVL RESULT；期望 console=0\\n1\\n、返回 0。",
        ) {
            fn("""
                @MAIN
                CALL RET0()
                PRINTVL RESULT
                CALL RET1()
                PRINTVL RESULT
                RETURN 0
            """)
            fn("""
                @RET0()
                RETURN 0
            """)
            fn("""
                @RET1()
                RETURN 1
            """)
        }

        // ---- SAT arithmetic ---------------------------------------------------
        out += vec(
            "sat_add_max", "sat", "$SA:8-19 (SafeAdd checked; Overflow → warning + a>0 ? MaxValue : MinValue)",
            "MAX+1 饱和为 9223372036854775807，控制台出现溢出告警；期望 console=9223372036854775807 与告警行、返回 MAX。",
        ) {
            fn("""
                @MAIN
                LOCAL = 9223372036854775807 + 1
                PRINTVL LOCAL
                RETURN LOCAL
            """)
        }
        out += vec(
            "sat_add_min", "sat", "$SA:8-19 (SafeAdd Overflow → a>0 ? MaxValue : MinValue)",
            "MIN+(-1) 饱和为 -9223372036854775808；期望 console=MIN 与告警、返回 MIN。",
        ) {
            fn("""
                @MAIN
                LOCAL = -9223372036854775807 - 2
                PRINTVL LOCAL
                RETURN LOCAL
            """)
        }
        out += vec(
            "sat_sub_max", "sat", "$SA:23-35 (SafeSubtract checked; Overflow → warning + a>0 ? MaxValue : MinValue)",
            "MAX-(-1) 饱和为 MAX；期望 console=MAX 与告警、返回 MAX。",
        ) {
            fn("""
                @MAIN
                LOCAL = 9223372036854775807 - (-1)
                PRINTVL LOCAL
                RETURN LOCAL
            """)
        }
        out += vec(
            "sat_mul_max", "sat", "$SA:38-50 (SafeMultiply checked; (a>0)==(b>0) ? MaxValue : MinValue)",
            "3037000500^2 超过 MAX 饱和为 MAX（两操作数同号）；期望 console=MAX 与告警、返回 MAX。",
        ) {
            fn("""
                @MAIN
                LOCAL = 3037000500 * 3037000500
                PRINTVL LOCAL
                RETURN LOCAL
            """)
        }
        out += vec(
            "sat_mul_min", "sat", "$SA:38-50 (SafeMultiply 异号饱和 MinValue)",
            "3037000500*(-3037000500) 饱和为 MIN（异号）；期望 console=MIN 与告警、返回 MIN。",
        ) {
            fn("""
                @MAIN
                LOCAL = 3037000500 * (-3037000500)
                PRINTVL LOCAL
                RETURN LOCAL
            """)
        }
        out += vec(
            "sat_negate_min", "sat", "$SA:53-64 (SafeNegate checked; Overflow → warning + return MaxValue)",
            "MIN 取负溢出，SafeNegate 返回 9223372036854775807（不是回绕 MIN）；期望 console=MAX 与告警、返回 MAX。",
        ) {
            fn("""
                @MAIN
                LOCAL = -9223372036854775807 - 1
                LOCAL = -LOCAL
                PRINTVL LOCAL
                RETURN LOCAL
            """)
        }
        out += vec(
            "sat_in_range_control", "sat", "$SA:38-50 (checked 未溢出则原样返回)",
            "3037000000*3000000000=9111000000000000000 不溢出，无告警；对照向量。",
        ) {
            fn("""
                @MAIN
                LOCAL = 3037000000 * 3000000000
                PRINTVL LOCAL
                RETURN LOCAL
            """)
        }

        // ---- integer DIV / MOD -------------------------------------------------
        out += vec(
            "int_div_truncates_toward_zero", "div", "$SA:68-76 (SafeDivide: b==0 → warning+0, else a/b; C# 整除向零), $OM:364-376 (DivIntInt)",
            "7/2=3, -7/2=-3, 7/-2=-3, -7/-2=3（向零截断）；打印四值、返回 0。",
        ) {
            fn("""
                @MAIN
                LOCAL = 7 / 2
                LOCAL:1 = -7 / 2
                LOCAL:2 = 7 / -2
                LOCAL:3 = (-7) / (-2)
                PRINTVL LOCAL
                PRINTVL LOCAL:1
                PRINTVL LOCAL:2
                PRINTVL LOCAL:3
                RETURN 0
            """)
        }
        out += vec(
            "int_div_zero_warns_zero", "div", "$SA:68-76 (SafeDivide b==0 → PrintWarning(\"零除: {a} / 0\") + return 0), $OM:372-375",
            "7/0 不抛硬错：告警 + 结果 0；期望 console 含 零除: 7 / 0 与 0\\n、返回 0。",
        ) {
            fn("""
                @MAIN
                LOCAL = 7 / 0
                PRINTVL LOCAL
                RETURN LOCAL
            """)
        }
        out += vec(
            "int_div_min_by_neg_one_error", "div", "$SA:68-76 (C# a/b: long.MinValue/-1 抛 OverflowException), Kotlin Expr.kt:822-825 抛除算溢出",
            "MIN/-1 整数除法溢出：4.981 语义为硬错（SafeDivide 未捕获）；记录 JVM oracle 的异常类与文案。",
        ) {
            fn("""
                @MAIN
                LOCAL = (-9223372036854775807 - 1) / -1
                PRINTVL LOCAL
                RETURN 0
            """)
        }
        out += vec(
            "int_mod_sign_follows_dividend", "mod", "$SA:80-88 (SafeModulo: a % b; C# 符号随被除数), $OM:378-390 (ModIntInt)",
            "-7%3=-1, 7%-3=1, -7%-3=-1, 7%3=1；打印四值、返回 0。",
        ) {
            fn("""
                @MAIN
                LOCAL = -7 % 3
                LOCAL:1 = 7 % -3
                LOCAL:2 = (-7) % (-3)
                LOCAL:3 = 7 % 3
                PRINTVL LOCAL
                PRINTVL LOCAL:1
                PRINTVL LOCAL:2
                PRINTVL LOCAL:3
                RETURN 0
            """)
        }
        out += vec(
            "int_mod_zero_warns_zero", "mod", "$SA:80-88 (SafeModulo b==0 → PrintWarning(\"零除: {a} \\\\ 0\") + return 0), $OM:386-389",
            "7%0 不抛硬错：告警 + 结果 0；期望 console 含告警与 0\\n、返回 0。",
        ) {
            fn("""
                @MAIN
                LOCAL = 7 % 0
                PRINTVL LOCAL
                RETURN LOCAL
            """)
        }

        // ---- float -------------------------------------------------------------
        out += vec(
            "float_div_by_zero_error", "float", "$OM:975-989 (DivFloatFloat: divisor == 0.0 → CodeEE(DivideByZero)), Kotlin Expr.kt divModByZero",
            "1.0/0.0 浮点除零为硬错（与整数 7/0 告警+0 对照）；记录异常类与本地化文案。",
        ) {
            fn("""
                @MAIN
                LOCAL = 1.0 / 0.0
                PRINTVL LOCAL
                RETURN 0
            """)
        }
        out += vec(
            "float_div_by_zero_zero_error", "float", "$OM:975-989 (DivFloatFloat divisor==0.0 硬错, 分子 0.0 同样)",
            "0.0/0.0 仍走 divisor==0.0 硬错，不产生 NaN；记录异常。",
        ) {
            fn("""
                @MAIN
                LOCAL = 0.0 / 0.0
                PRINTVL LOCAL
                RETURN 0
            """)
        }
        out += vec(
            "float_modulo_hard_error", "float", "$OM:80-89 (binaryFloatFloatDic 未注册 Modulo), OperatorMethod.cs:1076-1236 混合浮点也无 Modulo; Kotlin Expr.kt 整型通道拒浮点",
            "5.5 % 2.0：4.981 浮现无取模登记 → 硬错（解析或求值期）；记录 JVM oracle 的实际阶段与异常。",
        ) {
            fn("""
                @MAIN
                LOCAL = 5.5 % 2.0
                PRINTVL LOCAL
                RETURN 0
            """)
        }
        out += vec(
            "float_comparison_and_precision", "float", "$OM:992-1074 (Equal/NotEqual/Less/Greater/LessEqual/GreaterEqual FloatFloat → 返回 1/0 long), $OM:84-89 注册",
            "浮点比较产出整型 1/0：1.5<2.0、2.0<=2.0、1.5==1.5、1.5!=2.0 均 1；0.1+0.2==0.3 为 0（二进制浮点）；2*0.5==1.0 与 1+0.5==1.5 为 1。期望 1,1,1,1,0,1,1。",
        ) {
            fn("""
                @MAIN
                LOCAL = 1.5 < 2.0
                LOCAL:1 = 2.0 <= 2.0
                LOCAL:2 = 1.5 == 1.5
                LOCAL:3 = 1.5 != 2.0
                LOCAL:4 = (0.1 + 0.2) == 0.3
                LOCAL:5 = (2 * 0.5) == 1.0
                LOCAL:6 = (1 + 0.5) == 1.5
                PRINTVL LOCAL
                PRINTVL LOCAL:1
                PRINTVL LOCAL:2
                PRINTVL LOCAL:3
                PRINTVL LOCAL:4
                PRINTVL LOCAL:5
                PRINTVL LOCAL:6
                RETURN 0
            """)
        }
        out += vec(
            "float_division_ok", "float", "$OM:975-989 (DivFloatFloat divisor!=0 → a/divisor)",
            "10.0/4.0==2.5 与 1.0/3.0>0.33 均为 1；正常浮点除法不误报；期望 1\\n1\\n。",
        ) {
            fn("""
                @MAIN
                LOCAL = (10.0 / 4.0) == 2.5
                LOCAL:1 = (1.0 / 3.0) > 0.33
                PRINTVL LOCAL
                PRINTVL LOCAL:1
                RETURN 0
            """)
        }

        // ---- string compare, two dialects --------------------------------------
        out += vec(
            "strcmp_fixed_dialect", "strcmp", "$OM:537-550 (GreaterEqualStrStr c>=0), 568-580 (LessEqualStrStr c<=0), 474-530 (>/<), 410-441 (==), Kotlin Expr.kt:992-1007 FIXED 分档",
            "FIXED 档：\"a\">=\"a\"=1、\"a\"<=\"a\"=1、\"a\">=\"b\"=0、\"a\"<=\"b\"=1、\"a\">\"B\"=1(序数)、==/!= 各 1；期望 1,1,0,1,1,1,1。",
        ) {
            fn("""
                @MAIN
                LOCAL = "a" >= "a"
                LOCAL:1 = "a" <= "a"
                LOCAL:2 = "a" >= "b"
                LOCAL:3 = "a" <= "b"
                LOCAL:4 = "a" > "B"
                LOCAL:5 = "abc" == "abc"
                LOCAL:6 = "abc" != "abd"
                PRINTVL LOCAL
                PRINTVL LOCAL:1
                PRINTVL LOCAL:2
                PRINTVL LOCAL:3
                PRINTVL LOCAL:4
                PRINTVL LOCAL:5
                PRINTVL LOCAL:6
                RETURN 0
            """)
        }
        out += vec(
            "strcmp_fixed_equal_order", "strcmp", "$OM:537-550, 568-580 (c>=0 / c<=0 在等值时为真)",
            "FIXED 等值：\"abc\">=\"abd\"=0、\"abc\"<=\"abd\"=1、\"abd\">=\"abc\"=1、\"abd\"<=\"abc\"=0、\"abc\">=\"abc\"=1；期望 0,1,1,0,1。",
        ) {
            fn("""
                @MAIN
                LOCAL = "abc" >= "abd"
                LOCAL:1 = "abc" <= "abd"
                LOCAL:2 = "abd" >= "abc"
                LOCAL:3 = "abd" <= "abc"
                LOCAL:4 = "abc" >= "abc"
                PRINTVL LOCAL
                PRINTVL LOCAL:1
                PRINTVL LOCAL:2
                PRINTVL LOCAL:3
                PRINTVL LOCAL:4
                RETURN 0
            """)
        }
        out += vec(
            "strcmp_legacy_both_lt", "strcmp", "$OM:537-580 (4.981 FIXED c>=0/c<=0), v24 OperatorMethod.cs:487/:518 (LEGACY: >= 与 <= 都判 c<0), Kotlin Expr.kt:1003-1006 LEGACY_BOTH_LT",
            "LEGACY 档把 >= 与 <= 都编译成 c<0：\"a\">=\"a\"=0、\"a\"<=\"a\"=0、\"a\">=\"b\"=1(异常)、\"a\"<=\"b\"=1、\"a\">\"B\"=1、==/!= 各 1；期望 0,0,1,1,1,1,1。",
            dialect = "legacy",
        ) {
            fn("""
                @MAIN
                LOCAL = "a" >= "a"
                LOCAL:1 = "a" <= "a"
                LOCAL:2 = "a" >= "b"
                LOCAL:3 = "a" <= "b"
                LOCAL:4 = "a" > "B"
                LOCAL:5 = "abc" == "abc"
                LOCAL:6 = "abc" != "abd"
                PRINTVL LOCAL
                PRINTVL LOCAL:1
                PRINTVL LOCAL:2
                PRINTVL LOCAL:3
                PRINTVL LOCAL:4
                PRINTVL LOCAL:5
                PRINTVL LOCAL:6
                RETURN 0
            """)
        }
        out += vec(
            "strcmp_legacy_equal_order", "strcmp", "v24 OperatorMethod.cs:487/:518 (LEGACY c<0 双档), Kotlin Expr.kt:1003-1006",
            "LEGACY 档：\"abc\">=\"abd\"（c=-1 → c<0 真）=1；\"abc\"<=\"abd\"=1；\"abd\">=\"abc\"（c=+1 → 假）=0；\"abd\"<=\"abc\"=0；\"abc\">=\"abc\"（c=0 → 假）=0、\"abc\"<=\"abc\"=0；期望 1,1,0,0,0,0。",
            dialect = "legacy",
        ) {
            fn("""
                @MAIN
                LOCAL = "abc" >= "abd"
                LOCAL:1 = "abc" <= "abd"
                LOCAL:2 = "abd" >= "abc"
                LOCAL:3 = "abd" <= "abc"
                LOCAL:4 = "abc" >= "abc"
                LOCAL:5 = "abc" <= "abc"
                PRINTVL LOCAL
                PRINTVL LOCAL:1
                PRINTVL LOCAL:2
                PRINTVL LOCAL:3
                PRINTVL LOCAL:4
                PRINTVL LOCAL:5
                RETURN 0
            """)
        }

        // ---- short-circuit AND / OR / NAND / NOR -------------------------------
        out += vec(
            "logic_and_or_truth", "logic", "$OM:592-598 (AndIntInt: 0&&...=0, ...&&0=0, 非零&&非零=1), 609-614 (OrIntInt 归一 1/0)",
            "&&/|| 真值表：0&&0=0,1&&0=0,2&&3=1,0||0=0,0||5=1,2||0=1,2||3=1；期望 0,0,1,0,1,1,1。",
        ) {
            fn("""
                @MAIN
                LOCAL = 0 && 0
                LOCAL:1 = 1 && 0
                LOCAL:2 = 2 && 3
                LOCAL:3 = 0 || 0
                LOCAL:4 = 0 || 5
                LOCAL:5 = 2 || 0
                LOCAL:6 = 2 || 3
                PRINTVL LOCAL
                PRINTVL LOCAL:1
                PRINTVL LOCAL:2
                PRINTVL LOCAL:3
                PRINTVL LOCAL:4
                PRINTVL LOCAL:5
                PRINTVL LOCAL:6
                RETURN 0
            """)
        }
        out += vec(
            "logic_nand_nor_truth", "logic", "$OM:644-650 (NandIntInt: arg0==0 || arg1==0 → 1), 661-666 (NorIntInt: arg0==0 && arg1==0 → 1)",
            "!&/!| 真值表：0!&0=1,1!&0=1,1!&1=0,2!&2=0,0!|0=1,1!|0=0,0!|1=0,0!|2=0；期望 1,1,0,0,1,0,0,0。",
        ) {
            fn("""
                @MAIN
                LOCAL = 0 !& 0
                LOCAL:1 = 1 !& 0
                LOCAL:2 = 1 !& 1
                LOCAL:3 = 2 !& 2
                LOCAL:4 = 0 !| 0
                LOCAL:5 = 1 !| 0
                LOCAL:6 = 0 !| 1
                LOCAL:7 = 0 !| 2
                PRINTVL LOCAL
                PRINTVL LOCAL:1
                PRINTVL LOCAL:2
                PRINTVL LOCAL:3
                PRINTVL LOCAL:4
                PRINTVL LOCAL:5
                PRINTVL LOCAL:6
                PRINTVL LOCAL:7
                RETURN 0
            """)
        }
        out += vec(
            "logic_and_or_side_effects", "logic", "$OM:594 (if (arg0 != 0 && arg1 != 0) C# && 短路), 611 (C# || 短路), Kotlin Expr.kt:745-774 (UnaryAfter 后置 ++ 返回改写前旧值), Expr.kt:803-810/837",
            "右侧 LOCAL++（后置 ++ 返回旧值）探测短路：LOCAL 初值 0；0&&跳过→L1=0；1&&求值(返回旧值0,L→1)→L2=0；1||跳过→L3=1；0||求值(返回旧值1,L→2)→L4=1；期望打印 LOCAL=2, L1=0, L2=0, L3=1, L4=1。",
        ) {
            fn("""
                @MAIN
                LOCAL = 0
                LOCAL:1 = 0 && (LOCAL++)
                LOCAL:2 = 1 && (LOCAL++)
                LOCAL:3 = 1 || (LOCAL++)
                LOCAL:4 = 0 || (LOCAL++)
                PRINTVL LOCAL
                PRINTVL LOCAL:1
                PRINTVL LOCAL:2
                PRINTVL LOCAL:3
                PRINTVL LOCAL:4
                RETURN 0
            """)
        }
        out += vec(
            "logic_nand_nor_side_effects", "logic", "$OM:646 (arg0==0 || arg1==0 C# 短路), 663 (arg0==0 && arg1==0 C# 短路), Kotlin Expr.kt:745-774 (后置 ++/-- 返回旧值), Expr.kt:836-843",
            "!= 家族短路（后置 ++/-- 返回旧值）：LOCAL 初值 0；0!&(L++)→左决定(1)跳过 RHS，L1=1,L→0；1!&(L++)→求值(旧值0,L→1)，arg1==0→L2=1；1!|(L++)→arg0!=0 短路得 L3=0；0!|(L--)→求值(旧值1,L→0)，arg1!=0→L4=0；期望打印 LOCAL=0, L1=1, L2=1, L3=0, L4=0。",
        ) {
            fn("""
                @MAIN
                LOCAL = 0
                LOCAL:1 = 0 !& (LOCAL++)
                LOCAL:2 = 1 !& (LOCAL++)
                LOCAL:3 = 1 !| (LOCAL++)
                LOCAL:4 = 0 !| (LOCAL--)
                PRINTVL LOCAL
                PRINTVL LOCAL:1
                PRINTVL LOCAL:2
                PRINTVL LOCAL:3
                PRINTVL LOCAL:4
                RETURN 0
            """)
        }
        out += vec(
            "logic_short_circuit_avoids_float_divzero", "logic", "$OM:594/611/646/663 (C# 短路求值, 未求值分支不发生异常), $OM:975-989 (浮点除零硬错)",
            "若右侧的 1.0/0.0 被短路跳过则不抛错：0&&err=0, 1||err=1, 0!&err=1, 1!|err=0；期望打印 0,1,1,0、返回 0。",
        ) {
            fn("""
                @MAIN
                LOCAL = 0 && ((1.0 / 0.0) > 0.0)
                LOCAL:1 = 1 || ((1.0 / 0.0) > 0.0)
                LOCAL:2 = 0 !& ((1.0 / 0.0) > 0.0)
                LOCAL:3 = 1 !| ((1.0 / 0.0) > 0.0)
                PRINTVL LOCAL
                PRINTVL LOCAL:1
                PRINTVL LOCAL:2
                PRINTVL LOCAL:3
                RETURN 0
            """)
        }

        // ---- ternary ? # --------------------------------------------------------
        out += vec(
            "ternary_int_select", "ternary", "$OM:891-903 (TernaryIntIntInt: arg0!=0 ? arg1 : arg2), $OM:119 注册",
            "cond ? a # b：1→10，0→20，非零 2→-3；期望 10,20,-3。",
        ) {
            fn("""
                @MAIN
                LOCAL = 1 ? 10 # 20
                LOCAL:1 = 0 ? 10 # 20
                LOCAL:2 = 2 ? -3 # 4
                PRINTVL LOCAL
                PRINTVL LOCAL:1
                PRINTVL LOCAL:2
                RETURN 0
            """)
        }
        out += vec(
            "ternary_string_select", "ternary", "$OM:905-917 (TernaryIntStrStr: arg0!=0 ? arg1.GetStrValue : arg2.GetStrValue), ArgBuilders.kt:1907-1930 (字符串变量 = 是 FORM 串；'= 才按表达式求值), FormStringTerm.kt:231-245 (% % 收字符串占位符)",
            "三元字符串两分支：1→\"yes\"、0→\"no\"（字符串变量用 '= 表达式赋值，=\"/= 会把双引号当 FORM 字面量；PRINTFORML 的 % % 收字符串占位符，{ } 只收数值型）；期望 console=yes\\nno\\n、返回 0。",
        ) {
            fn("""
                @MAIN
                LOCALS '= 1 ? "yes" # "no"
                LOCALS:1 '= 0 ? "yes" # "no"
                PRINTFORML %LOCALS%
                PRINTFORML %LOCALS:1%
                RETURN 0
            """)
        }
        out += vec(
            "ternary_float_select", "ternary", "$OM:919-931 (TernaryIntFloatFloat), $OM:121 注册",
            "浮点分支三元：(1?1.5#2.5)==1.5 与 (0?1.5#2.5)==2.5 均为 1；期望 1\\n1\\n。",
        ) {
            fn("""
                @MAIN
                LOCAL = (1 ? 1.5 # 2.5) == 1.5
                LOCAL:1 = (0 ? 1.5 # 2.5) == 2.5
                PRINTVL LOCAL
                PRINTVL LOCAL:1
                RETURN 0
            """)
        }
        out += vec(
            "ternary_lazy_branches", "ternary", "$OM:899-931 (C# ?: 只对选中分支 Get*Value), Kotlin Expr.kt Ternary 同形",
            "未选中分支不触发浮点除零硬错：(0 ? err # 7) → 7；(1 ? 8 # err) → 8；期望 7\\n8\\n、返回 0。",
        ) {
            fn("""
                @MAIN
                LOCAL = 0 ? ((1.0 / 0.0) > 0.0) # 7
                LOCAL:1 = 1 ? 8 # ((1.0 / 0.0) > 0.0)
                PRINTVL LOCAL
                PRINTVL LOCAL:1
                RETURN 0
            """)
        }

        // ---- sanity checks on vector table --------------------------------------
        val ids = HashSet<String>()
        for (v in out) {
            require(ids.add(v.id)) { "duplicate vector id: ${v.id}" }
            require(v.funcs.any { it.name == v.entry }) { "${v.id}: entry ${v.entry} missing" }
            require(v.dialect == "fixed" || v.dialect == "legacy") { "${v.id}: bad dialect ${v.dialect}" }
        }
        return out.sortedBy { it.id }
    }

    // ---------------------------------------------------------------- execute

    private fun runVector(v: Vector): CaseResult {
        val sourceText = v.sourceText()
        val sourceSha = sha256(sourceText.toByteArray(StandardCharsets.UTF_8))
        val parser = LineParser()
        val compiler = ErbProgramCompiler()

        var returnInt: Long? = null
        var resultInt: Long? = null
        var resultStrHex = ""
        val console = RecordingConsoleSink()
        var status = "ok"
        var errorClass = ""
        var errorMessageHex = ""
        var causeClass = ""
        var causeMessageHex = ""

        try {
            for (f in v.funcs) {
                val stmts = f.body.mapIndexed { i, text ->
                    if (text.startsWith("$")) parser.parseLabelLine(text, i + 1) else parser.parseCodeLine(text, i + 1)
                }
                compiler.compileFunction(FuncSig(f.name, arity = f.params.size, paramNames = f.params), stmts)
            }
            val program = compiler.build(v.entry)
            val metas = program.functions.mapIndexed { i, info ->
                val params = v.funcs.firstOrNull { it.name == info.upperKey }?.params ?: emptyList()
                val strCount = params.count { it.endsWith("$") || it == "ARGS" || it.startsWith("ARGS:") }
                FuncMeta(
                    index = i,
                    key = info.upperKey,
                    name = info.name,
                    argIntCount = params.size - strCount,
                    argStrCount = strCount,
                )
            }
            val table = FunctionTable(metas)
            val store = VariableStore()
            val dialect = if (v.dialect == "legacy") StringCompareDialect.LEGACY_BOTH_LT else StringCompareDialect.FIXED
            val runtime = ProcessRuntime(program, store, table, consoleSink = console, stringCompareDialect = dialect)
            try {
                returnInt = runtime.callFunction(v.entry)
            } catch (e: Throwable) {
                status = "error"
                var cur: Throwable? = e
                var depth = 0
                while (cur != null && depth < 12) {
                    if (depth == 0) {
                        errorClass = cur.javaClass.simpleName
                        errorMessageHex = utf16leHex(cur.message ?: "")
                    } else if (causeClass.isEmpty()) {
                        causeClass = cur.javaClass.simpleName
                        causeMessageHex = utf16leHex(cur.message ?: "")
                    }
                    cur = cur.cause
                    depth++
                }
            }
            try {
                resultInt = store.readInt("RESULT", LongArray(0))
            } catch (_: Throwable) {
                resultInt = null
            }
            try {
                resultStrHex = utf16leHex(store.readStr("RESULTS", LongArray(0)))
            } catch (_: Throwable) {
                resultStrHex = ""
            }
        } catch (e: Throwable) {
            status = "compile_error"
            errorClass = e.javaClass.simpleName
            errorMessageHex = utf16leHex(e.message ?: "")
            var c: Throwable? = e.cause
            if (c != null) {
                causeClass = c.javaClass.simpleName
                causeMessageHex = utf16leHex(c.message ?: "")
            }
        }

        return CaseResult(
            id = v.id, group = v.group, dialect = v.dialect, entry = v.entry, anchor = v.anchor, note = v.note,
            sourceSha = sourceSha, status = status, returnInt = returnInt, resultInt = resultInt,
            resultStrHex = resultStrHex, consoleHex = utf16leHex(console.text.toString()),
            errorClass = errorClass, errorMessageHex = errorMessageHex, causeClass = causeClass, causeMessageHex = causeMessageHex,
        )
    }

    private fun writeCaseJson(r: CaseResult): String {
        fun num(v: Long?): String = v?.toString() ?: "null"
        val sb = StringBuilder()
        sb.append("{\n")
        sb.append("  \"schema\": ").append(jsonStr(SCHEMA)).append(",\n")
        sb.append("  \"case_id\": ").append(jsonStr(r.id)).append(",\n")
        sb.append("  \"group\": ").append(jsonStr(r.group)).append(",\n")
        sb.append("  \"dialect\": ").append(jsonStr(r.dialect)).append(",\n")
        sb.append("  \"entry\": ").append(jsonStr(r.entry)).append(",\n")
        sb.append("  \"anchor\": ").append(jsonStr(r.anchor)).append(",\n")
        sb.append("  \"note\": ").append(jsonStr(r.note)).append(",\n")
        sb.append("  \"source_sha256\": ").append(jsonStr(r.sourceSha)).append(",\n")
        sb.append("  \"status\": ").append(jsonStr(r.status)).append(",\n")
        sb.append("  \"return_int\": ").append(num(r.returnInt)).append(",\n")
        sb.append("  \"result_int\": ").append(num(r.resultInt)).append(",\n")
        sb.append("  \"result_str_utf16le_hex\": ").append(jsonStr(r.resultStrHex)).append(",\n")
        sb.append("  \"console_utf16le_hex\": ").append(jsonStr(r.consoleHex)).append(",\n")
        sb.append("  \"error_class\": ").append(jsonStr(r.errorClass)).append(",\n")
        sb.append("  \"error_message_utf16le_hex\": ").append(jsonStr(r.errorMessageHex)).append(",\n")
        sb.append("  \"cause_class\": ").append(jsonStr(r.causeClass)).append(",\n")
        sb.append("  \"cause_message_utf16le_hex\": ").append(jsonStr(r.causeMessageHex)).append("\n")
        sb.append("}\n")
        return sb.toString()
    }

    @JvmStatic
    fun run(args: Array<String>, out: PrintStream = System.out, err: PrintStream = System.err): Int {
        var outArg: String? = null
        var i = 0
        while (i < args.size) {
            if (args[i] == "--out-dir") {
                outArg = args.getOrNull(i + 1)
                i += 2
            } else {
                i++
            }
        }
        if (outArg == null) {
            err.println("usage: ExecVectorsCapture --out-dir <dir>")
            return 2
        }
        val outDir = Paths.get(outArg).toAbsolutePath().normalize()
        val casesDir = outDir.resolve("cases")
        try {
            Files.createDirectories(outDir)
            if (Files.isDirectory(casesDir)) {
                val old = Files.newDirectoryStream(casesDir)
                try {
                    for (p in old) Files.deleteIfExists(p)
                } finally {
                    old.close()
                }
            }
            Files.createDirectories(casesDir)
        } catch (e: Throwable) {
            err.println("cannot prepare out dir: ${e.javaClass.simpleName}: ${e.message}")
            return 1
        }

        val vectors = defineVectors()
        val results = ArrayList<CaseResult>()
        for (v in vectors) {
            val r = runVector(v)
            val src = v.sourceText().toByteArray(StandardCharsets.UTF_8)
            val json = writeCaseJson(r).toByteArray(StandardCharsets.UTF_8)
            Files.write(casesDir.resolve("${v.id}.erb"), src)
            Files.write(casesDir.resolve("${v.id}.json"), json)
            results.add(r)
            if (r.status != "ok") {
                out.println("case ${r.id}: ${r.status} class=${r.errorClass} cause=${r.causeClass}")
            }
        }

        val manifest = StringBuilder()
        manifest.append("# kotera kernel exec-oracle vectors (M3) — generated by com.kotera.port.kernel.ExecVectorsCapture\n")
        manifest.append("# ").append(SCHEMA).append("; do not hand-edit; regenerate with tools/kernel-oracle/gen_exec_vectors.py\n")
        manifest.append("case_id\tgroup\tdialect\tentry\tstatus\treturn_int\tresult_int\tsource_sha256\tjson_sha256\tanchor\tnote\n")
        var okCount = 0
        var errorCount = 0
        var compileErrorCount = 0
        for (r in results) {
            when (r.status) {
                "ok" -> okCount++
                "error" -> errorCount++
                else -> compileErrorCount++
            }
            val jsonBytes = Files.readAllBytes(casesDir.resolve("${r.id}.json"))
            manifest.append(tsvField(r.id)).append('\t')
                .append(tsvField(r.group)).append('\t')
                .append(tsvField(r.dialect)).append('\t')
                .append(tsvField(r.entry)).append('\t')
                .append(tsvField(r.status)).append('\t')
                .append(r.returnInt?.toString() ?: "").append('\t')
                .append(r.resultInt?.toString() ?: "").append('\t')
                .append(r.sourceSha).append('\t')
                .append(sha256(jsonBytes)).append('\t')
                .append(tsvField(r.anchor)).append('\t')
                .append(tsvField(r.note)).append('\n')
        }
        Files.write(outDir.resolve("manifest.tsv"), manifest.toString().toByteArray(StandardCharsets.UTF_8))
        out.println("exec-oracle: cases=${results.size} ok=$okCount error=$errorCount compile_error=$compileErrorCount out=$outDir")
        return 0
    }

    @JvmStatic
    fun main(args: Array<String>) {
        kotlin.system.exitProcess(run(args))
    }
}
