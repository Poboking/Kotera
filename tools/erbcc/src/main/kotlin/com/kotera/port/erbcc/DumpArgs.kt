package com.kotera.port.erbcc

import com.kotera.port.core.expr.Expr
import com.kotera.port.core.expr.ExprEvalException
import com.kotera.port.core.expr.OperatorCode
import com.kotera.port.core.expr.ExprParseException
import com.kotera.port.core.expr.ParserConfig
import com.kotera.port.core.lexer.CharStream
import com.kotera.port.core.lexer.ErbLexer
import com.kotera.port.core.lexer.LexAnalyzeFlag
import com.kotera.port.core.lexer.LexEndWith
import com.kotera.port.core.lexer.LexError
import com.kotera.port.core.lexer.LexerConfig
import com.kotera.port.core.lexer.Token
import com.kotera.port.core.lexer.LineKind
import com.kotera.port.core.lexer.LogicalLineReader
import com.kotera.port.core.stmt.ArgBuilders
import com.kotera.port.core.stmt.ArgCtx
import com.kotera.port.core.stmt.ArgType
import com.kotera.port.core.stmt.Argument
import com.kotera.port.core.stmt.CaseArgument
import com.kotera.port.core.stmt.CaseExpression
import com.kotera.port.core.stmt.ExpressionArgument
import com.kotera.port.core.stmt.ExpressionArrayArgument
import com.kotera.port.core.stmt.LineParser
import com.kotera.port.core.stmt.PrintSpec
import com.kotera.port.core.stmt.SpForNextArgument
import com.kotera.port.core.stmt.SpCallArgument
import com.kotera.port.core.stmt.SpCallFArgument
import com.kotera.port.core.stmt.SpCallSharpArgument
import com.kotera.port.core.stmt.SpColorArgument
import com.kotera.port.core.stmt.SpTimesArgument
import com.kotera.port.core.stmt.SpPrintVArgument
import com.kotera.port.core.stmt.SpSetArgument
import com.kotera.port.core.stmt.SpSetArrayArgument
import com.kotera.port.core.stmt.BitArgument
import com.kotera.port.core.stmt.SpVarSetArgument
import com.kotera.port.core.stmt.SpCVarSetArgument
import com.kotera.port.core.stmt.PrintDataArgument
import com.kotera.port.core.stmt.SpInputsArgument
import com.kotera.port.core.stmt.SpButtonArgument
import com.kotera.port.core.stmt.StrDataArgument
import com.kotera.port.core.stmt.SpSwapCharaArgument
import com.kotera.port.core.stmt.SpSwapVarArgument
import com.kotera.port.core.stmt.SpSplitArgument
import com.kotera.port.core.stmt.SpArrayControlArgument
import com.kotera.port.core.stmt.SpArrayShiftArgument
import com.kotera.port.core.stmt.SpCopyArrayArgument
import com.kotera.port.core.stmt.SpHtmlPrint
import com.kotera.port.core.stmt.MethodArgument
import com.kotera.port.core.stmt.SpTInputsArgument
import com.kotera.port.core.stmt.SpPowerArgument
import com.kotera.port.core.stmt.SpHtmlSplitArgument
import com.kotera.port.core.stmt.SpSaveDataArgument
import com.kotera.port.core.stmt.ExpressionsArgument
import com.kotera.port.core.stmt.SpVarsizeArgument
import com.kotera.port.core.stmt.SpArraySortArgument
import com.kotera.port.core.stmt.SortOrder
import com.kotera.port.core.stmt.SpPrintShapeArgument
import com.kotera.port.core.stmt.SpDtColumnOptions
import com.kotera.port.core.stmt.StmtParseConfig
import com.kotera.port.core.stmt.StmtParseException
import java.io.File
import java.io.IOException

/**
 * `dump-args` —— 参数构建层（P2-2b / B1 批）跨语言对拍夹具（CONTRACT-RUSTFULL §6.13）。
 *
 * 本版只量**单表达式/常量族**（`ArgType` ∈ [B1_TYPES]）：表达式树已由 `dump-expr` 钉住，
 * 这一层剩下的是「参数条数 / 类型闸 / 单值形态 / 常量身份（`isConst`/`constStr`/`constInt`）」。
 * `PRINT`（38%）、`CASE`、`INT_ANY`、`SP_*` 等批次另起版本，格式沿用本文件。
 *
 * **错误面只比分类、不比文案**：`F` 行只落「该参数构造成立/不成立」，不落错误文本 ——
 * 官方的错误文案来自 `LangKey` 资源表，Rust 侧要另建一份文本表才有逐字可比性，
 * 那属语义面（方案 1）的活。计数（`ok`/`fail`）逐文件闭合，分类不一致即立刻在 sha 上暴露。
 *
 * 用法：`erbcc dump-args <语料根> [--limit N] [--substr 过滤] [--out <tsv>]`
 */
internal object DumpArgs {
    private const val FORMAT = "erbcc-dump-args 1"

    /**
     * skip 原因（`K <行号> <原因>` 行）。skip 桶混了四种完全不同的原因，
     * 不标原因就没法判断「覆盖真的动了」还是「换了个桶」（CONTRACT-RUSTFULL §6.15）。
     */
    private const val SKIP_DISPATCH_ERR = "DISPATCH_ERR" // 分派层就解析失败（错误行，两侧一致）
    private const val SKIP_UNPORTED_TYPE = "UNPORTED_TYPE" // 该 ArgType 尚未移植到 Rust
    private const val SKIP_FORM_ARG = "FORM_ARG" // 参数含 FORM 子词（等 FormStringTerm）
    /** `f64` 位型的十六进制宽度（`TM(<dest>:<bits>)` 的 `bits` 段，两侧同口径）。 */
    private const val F64_HEX_DIGITS = 16
    private const val USAGE = "usage: erbcc dump-args <语料根> [--limit N] [--substr 过滤] [--out <tsv>]"

    /** B1+B2 批：单表达式与常量族（`VOID` 45.6 万条）+ `PRINT` 家族的三种参数形态。 */
    private val B1_TYPES = setOf(
        ArgType.VOID,
        ArgType.EXPRESSION,
        ArgType.EXPRESSION_NULLABLE,
        ArgType.INT_EXPRESSION,
        ArgType.INT_EXPRESSION_NULLABLE,
        ArgType.STR,
        ArgType.STR_NULLABLE,
        ArgType.KEYWORD,
        // B2：PRINT 家族（全语料 128 万条）。`FORM_STR_NULLABLE`（PRINTFORM）要
        // `FormStringTerm`（P2-2c 未移植面）⇒ 不进本批，两侧同样计 skip。
        ArgType.SP_PRINTV,
        ArgType.STR_EXPRESSION,
        ArgType.STR_EXPRESSION_NULLABLE,
        // B3：INT_ANY（可变个数整型实参，23 万条）。
        ArgType.INT_ANY,
        // B3b：CASE 分支集合（27.5 万条）—— 项级切分在表达式层复算，本层只装箱。
        ArgType.CASE,
        // B2b：FORM 串族 —— 常量形态折 `StrLiteral`（CMP-51），带子词的走 `FormStringTerm`
        // 在 `termOf` 抛 `IllegalStateException` ⇒ 计 `FORM_ARG`。
        ArgType.FORM_STR,
        ArgType.FORM_STR_NULLABLE,
        // B4：赋值（`SET` / 自增减，22.6 万条）—— 左值来自两段式第一段（`probe.destTokens`）。
        // 字符串左值的 `=` 走 `FormStringTerm`（`ArgBuilders.kt:1917-1929`），属 P2-2c，本批计 `FORM_ARG`。
        ArgType.SP_SET,
        // B5：CALL 族静态名四型（15.45 万条）。`CALLFORM` 族（1,590 行）要 `FormStringTerm`，
        // 整族留给 P2-2c，**不进 B1_TYPES**（两侧同口径计 `UNPORTED_TYPE`）。
        ArgType.SP_CALL,
        ArgType.SP_CALLF,
        ArgType.SP_CALLCSHARP,
        ArgType.SP_CALLSTR,
        // B6：颜色 / 循环 / 次数三型（36,123 行）。`SP_FOR_NEXT` 与 B4 的 `REPEAT` 共用
        // `SpForNextArgument`，串格式 `FN(…)` 两侧同口径。
        ArgType.SP_COLOR,
        ArgType.SP_FOR_NEXT,
        ArgType.SP_TIMES,
        // B7a：位操作 / 赋值三型（4,543 行）。`SP_CVAR_SET` 与 `SP_VAR_SET` 的缺省槽位
        // （`index`/`term`）必须真落串，否则「整参省略」与「显式写默认值」在 A 行不可分。
        ArgType.BIT_ARG,
        ArgType.SP_VAR_SET,
        ArgType.SP_CVAR_SET,
        // B7b：打印数据 / 输入 / 按钮三型（6,393 行）。`SP_INPUT` 构造的是 `SpInputsArgument`
        // （`shape` = `SP_INPUTS`，`Argument.kt:303-305`），故两侧的 shape 列都是 `SP_INPUTS`。
        // `SP_INPUTS`（129 行）首参是 FORM 串（`FormStringTerm`）⇒ 仍留 P2-2c，不进本批。
        ArgType.VAR_INT,
        ArgType.SP_INPUT,
        ArgType.SP_BUTTON,
        // B7c：串数据 / 交换 / 切分 / 数组三族 / HTML 打印 / 方法调用九型（约 2,081 行）。
        // `METHOD` 的返回类型来自 `resolveFunction`（宽松档同口径），`SP_SPLIT` 的第 3 参目标
        // 只落名字（不进下标），缺省槽位（`RESULTS`/`RESULT`/`IntLiteral(0)`）必须真落串。
        ArgType.VAR_STR,
        ArgType.SP_SWAP,
        ArgType.SP_SWAPVAR,
        ArgType.SP_SPLIT,
        ArgType.SP_CONTROL_ARRAY,
        ArgType.SP_SHIFT_ARRAY,
        ArgType.SP_COPY_ARRAY,
        ArgType.SP_HTML_PRINT,
        ArgType.METHOD,
        // B7d：TINPUT 族 / 幂 / HTML 切分 / 角色存档 / 存盘 / 图层七型（约 65 行）。
        // `SP_SAVECHARA` 构造 `ExpressionArrayArgument`（`shape` = `INT_ANY`），与 `INT_ANY` 共用 AR 串。
        ArgType.SP_TINPUT,
        ArgType.SP_TINPUTS,
        ArgType.SP_POWER,
        ArgType.SP_HTMLSPLIT,
        ArgType.SP_SAVECHARA,
        ArgType.SP_SAVEDATA,
        ArgType.SP_SETIMAGELAYERL,
        // B7e：词列/切词层五型（约 22 行）。`SP_PRINT_SPACE` 与 `SP_PRINT_RECT` 共用
        // `SpPrintShapeArgument`（shape 恒 SP_PRINT_RECT），`px` 位进 PS 串。
        ArgType.SP_VAR,
        ArgType.SP_SORTARRAY,
        ArgType.SP_PRINT_RECT,
        ArgType.SP_PRINT_SPACE,
        // P2-2c：FORM 串族三型（约 1,881 行）。`CALLFORM`/`CALLFORMF` 走 `SpCallArgument`/
        // `SpCallFArgument`（`shape` 仍是 SP_CALL/SP_CALLF），`SP_INPUTS` 首参是 `FormStringTerm`。
        // `FM(T"…"|C(表达式,宽度,L|R)|P(…)|Y(条件,真,假))`。
        ArgType.SP_CALLFORM,
        ArgType.SP_CALLFORMF,
        ArgType.SP_INPUTS,
        ArgType.SP_DT_COLUMN_OPTIONS,
    )

    /**
     * 不做「表单 token 预探」的类型：`STR`/`KEYWORD` 族是原文直取（`ArgBuilders.kt:287-294`）；
     * `SP_PRINTV` 走私用词法标志（`'…'` 即字符串），拿默认标志预探会把 `'('` 判成词法错误。
     */
    private val RAW_TEXT_TYPES = setOf(
        ArgType.STR,
        ArgType.STR_NULLABLE,
        ArgType.KEYWORD,
        ArgType.SP_PRINTV,
        // FORM 族自带「到行尾」词法（`Forms.kt:30`），不能被普通 EoL 词法预探掉。
        ArgType.FORM_STR,
        ArgType.FORM_STR_NULLABLE,
        // B7c：`HTML_PRINT` 与 `PRINTV` 同款私用词法（`ArgBuilders.kt:1611-1618`，`'…'` 即字符串）。
        ArgType.SP_HTML_PRINT,
    )

    fun run(args: List<String>): Int {
        var root: String? = null
        var outPath: String? = null
        var limit = Int.MAX_VALUE
        var substr: String? = null
        var i = 0
        while (i < args.size) {
            when (val a = args[i]) {
                "--help", "-h" -> {
                    println(USAGE)
                    return 0
                }
                "--out" -> {
                    outPath = args.getOrNull(i + 1) ?: return bad("--out 缺路径")
                    i += 2
                }
                "--limit" -> {
                    val n = args.getOrNull(i + 1)?.toIntOrNull()
                    if (n == null || n <= 0) return bad("--limit 要给正整数")
                    limit = n
                    i += 2
                }
                "--substr" -> {
                    substr = args.getOrNull(i + 1) ?: return bad("--substr 缺值")
                    i += 2
                }
                else -> if (a.startsWith("--")) return bad("不认识的参数: $a") else {
                    root = a
                    i++
                }
            }
        }
        val dir = root?.let(::File)
        if (dir == null || !dir.isDirectory) return bad("需要一个语料目录")

        val files = dir.walkTopDown()
            .filter { it.isFile && (it.extension.equals("erb", true) || it.extension.equals("erh", true)) }
            .filter { substr == null || it.path.replace('\\', '/').contains(substr!!) }
            .sortedBy { it.path.replace('\\', '/') }
            .take(limit)
            .toList()

        val out = StringBuilder(1 shl 20)
        out.append("#format ").append(FORMAT).append('\n')
        out.append("#parser loose args=B1\n")
        val stmtParser = LineParser(
            resolver = LooseResolver(),
            stmtConfig = StmtParseConfig(useScopedVariableInstruction = false),
        )
        var tOk = 0
        var tFail = 0
        var tSkip = 0
        val reasons = HashMap<String, Int>()
        for (f in files) {
            val rel = f.relativeTo(dir).path.replace('\\', '/')
            val body = StringBuilder()
            val counts = try {
                dumpFile(f, stmtParser, body)
            } catch (e: IOException) {
                body.setLength(0)
                intArrayOf(0, 0, 1, 0)
            }
            out.append("file ").append(rel).append(' ').append(counts[0]).append(' ')
                .append(counts[1]).append(' ').append(counts[2]).append(' ').append(counts[3]).append('\n')
                .append(body)
            tOk += counts[1]
            tFail += counts[2]
            tSkip += counts[3]
            // 原因计数直接从 `K` 行回读，省一条跨函数的状态通道。
            for (k in body.lineSequence()) {
                if (k.startsWith("K ")) {
                    val r = k.substringAfterLast(' ')
                    reasons[r] = (reasons[r] ?: 0) + 1
                }
            }
        }
        val p = outPath?.let(::File)
        if (p == null) {
            print(out)
            return 0
        }
        p.absoluteFile.parentFile?.mkdirs()
        p.writeText(out.toString())
        System.err.println("已导出 ${files.size} 个文件 / 成功 $tOk / 失败 $tFail / 跳过 $tSkip → ${p.absolutePath}")
        return 0
    }

    private fun bad(reason: String): Int {
        System.err.println("错误: dump-args $reason")
        return 2
    }

    private fun dumpFile(f: File, stmtParser: LineParser, body: StringBuilder): IntArray {
        val reader = LogicalLineReader(LogicalLineReader.readAllLines(f.readBytes()), "file")
        var lines = 0
        var ok = 0
        var fail = 0
        var skip = 0
        var line = reader.readLogicalLine()
        while (line != null) {
            val ln = line
            val lineNo = ln.lineNo
            lines++
            if (ln.kind == LineKind.CODE) {
                val probe = try {
                    stmtParser.probeCodeLine(ln.content, ln.lineNo)
                } catch (e: StmtParseException) {
                    skip++
                    body.append("K ").append(lineNo).append(' ').append(SKIP_DISPATCH_ERR).append('\n')
                    line = reader.readLogicalLine()
                    continue
                } catch (e: LexError) {
                    skip++
                    body.append("K ").append(lineNo).append(' ').append(SKIP_DISPATCH_ERR).append('\n')
                    line = reader.readLogicalLine()
                    continue
                }
                // PRINT 家族的参数形态编在语句名后缀里（`PrintSpec.kt:44-125`），
                // 生产路径靠 `ArgCtx.argTypeOverride` 传给 `ArgBuilders.create`（`LineParser.kt:265-278`）。
                var argType = probe.code.argType
                if (argType == ArgType.PRINT) {
                    val spec = PrintSpec.parse(probe.code)
                    if (spec == null) {
                        fail++
                        body.append("F ").append(lineNo).append('\n')
                        line = reader.readLogicalLine()
                        continue
                    }
                    argType = spec.argType
                }
                // REPEAT 的 INT_EXPRESSION 在构造器内改写成 SpForNextArgument（`ArgBuilders.kt:383-397`）。
                if (argType !in B1_TYPES) {
                    skip++
                    body.append("K ").append(lineNo).append(' ').append(SKIP_UNPORTED_TYPE).append('\n')
                } else {
                    val stmtName = ln.content.trimStart(' ', '\t')
                        .takeWhile { it.isLetterOrDigit() || it == '_' }
                    val ctx = ArgCtx(
                        line = lineNo,
                        code = probe.code,
                        statementName = stmtName,
                        argText = probe.argText,
                        resolver = LooseResolver(),
                        config = ParserConfig(),
                        warn = { },
                        lexerConfig = LexerConfig(),
                        // 赋值两段式的左值词列与运算符（生产侧同一来源，`LineParser.kt:346-394`）。
                        // 不传 ⇒ `ArgBuilders.set` 恒走「赋值语句缺少左值」，B4 面等于没量。
                        destTokens = probe.destTokens,
                        assignOp = probe.assignOp,
                        argTypeOverride = argType,
                    )
                    // 含 FORM token 的整行本版不量（Rust 侧 `pop_terms` 见 `TokKind::Form` 即 `FormSkip`）：
                    // 必须在 build 之前探。**只对走表达式词法的类型探**：`STR`/`KEYWORD` 族
                    // 是原文直取（`ArgBuilders.kt:287-294`），`CUSTOMDRAWLINE =` 这类行原文本身
                    // 不是合法表达式，拿 EoL 词法去探会把它们误判成失败（实测 58 条差异）。
                    if (argType !in RAW_TEXT_TYPES) {
                        val tokens = try {
                            ErbLexer(LexerConfig()).analyse(
                                CharStream(probe.argText), LexEndWith.EoL, LexAnalyzeFlag.NONE, lineNo,
                            )
                        } catch (e: LexError) {
                            fail++
                            body.append("F ").append(lineNo).append('\n')
                            line = reader.readLogicalLine()
                            continue
                        }
                        if (tokens.any { it is Token.FormStr }) {
                            skip++
                            body.append("K ").append(lineNo).append(' ').append(SKIP_FORM_ARG).append('\n')
                            line = reader.readLogicalLine()
                            continue
                        }
                    }
                    try {
                        val arg = ArgBuilders.create(ctx)
                        // 含 FormStringTerm 的参数（`"..."` 内嵌 `{...}`）本版不量：表达式层夹具
                        // 已整行跳过它们，这里同样计 skip（两侧口径必须一致）。用 describe 的
                        // `IllegalStateException` 兜底而不是白名单遍历：Form 可能藏在任意子节点。
                        val term = try {
                            termOf(arg)
                        } catch (e: IllegalStateException) {
                            skip++
                            body.append("K ").append(lineNo).append(' ').append(SKIP_FORM_ARG).append('\n')
                            line = reader.readLogicalLine()
                            continue
                        }
                        ok++
                        body.append("A ").append(lineNo).append(' ')
                            .append(arg::class.simpleName).append(' ')
                            .append(arg.shape.name).append(' ')
                            .append(if (arg.isConst) '1' else '0').append(' ')
                            .append(arg.constStr?.let(::quote) ?: "-").append(' ')
                            .append(arg.constInt?.toString() ?: "-").append(' ')
                            .append(term).append('\n')
                    } catch (e: StmtParseException) {
                        fail++
                        body.append("F ").append(lineNo).append('\n')
                    } catch (e: ExprParseException) {
                        fail++
                        body.append("F ").append(lineNo).append('\n')
                    } catch (e: ExprEvalException) {
                        fail++
                        body.append("F ").append(lineNo).append('\n')
                    }
                }
            }
            line = reader.readLogicalLine()
        }
        reader.fileEnd()
        return intArrayOf(lines, ok, fail, skip)
    }


    private fun termOf(arg: Argument): String = when (arg) {
        is ExpressionArgument -> arg.term?.let { DumpExpr.describe(it) } ?: "-"
        // PRINTV 没有单 term，落全部实参（两侧同一序列化，逐字节可比）。
        is SpPrintVArgument -> "PV(" + arg.terms.joinToString("|") { DumpExpr.describe(it) } + ")"
        is ExpressionArrayArgument ->
            "AR(" + arg.terms.joinToString("|") { it?.let { t -> DumpExpr.describe(t) } ?: "-" } + ")"
        // CASE 分支逐项落盘（`CS(<kind>:<op>:<left>:<right>|…)`）—— 只比 class/shape 等于没测，
        // 分支类型（`IS`/`TO`/`NORMAL`）、运算符、两端表达式树都必须进闸。
        is CaseArgument -> "CS(" + arg.caseExps.joinToString("|") { ce ->
            val kind = when (ce.caseType) {
                CaseExpression.CaseType.NORMAL -> "N"
                CaseExpression.CaseType.TO -> "T"
                CaseExpression.CaseType.IS -> "I"
            }
            val op = if (ce.operator == OperatorCode.NULL) "-" else ce.operator.name
            val l = ce.leftTerm?.let { DumpExpr.describe(it) } ?: "-"
            val r = ce.rightTerm?.let { DumpExpr.describe(it) } ?: "-"
            "$kind:$op:$l:$r"
        } + ")"
        // B4：赋值。左值（`VarRef`）、右值（可空）、`AddConst`（`++`/`--`/`+= 常量`的增量形态）
        // 三者缺一不可比 —— `x = 1`（`isConst=1,constInt=1,addConst=false`）与 `x++`
        // （`constInt=±1,addConst=true,term=null`）的 A 行列完全相同，只有 AddConst 能分开
        // （`Argument.kt:355`，spec `ArgumentParser.cs:1073-1090`）。
        is SpSetArgument -> "ST(" + DumpExpr.describe(arg.dest) + ":" +
            (arg.term?.let { DumpExpr.describe(it) } ?: "-") + ":" +
            (if (arg.addConst) "1" else "0") + ")"
        // 数组形态：常量表（`constIntList` / `constStrList`）同样不在 A 行的四列里，
        // 不落盘就无法判「全常量折叠」是否成立（`ArgBuilders.kt:1809-1815`）。
        is SpSetArrayArgument -> {
            val ci = arg.constIntList
            val cs = arg.constStrList
            "SA(" + DumpExpr.describe(arg.dest) + ":" +
                arg.terms.joinToString("|") { it?.let { t -> DumpExpr.describe(t) } ?: "-" } + ":" +
                when {
                    ci != null -> "I(" + ci.joinToString(",") + ")"
                    cs != null -> "S(" + cs.joinToString(",") { quote(it) } + ")"
                    else -> "-"
                } + ")"
        }
        // B6：`SpColorArgument` 四槽位固定 —— 1 参（rgb）与 3 参（r,g,b）两种形态只有槽位能分开
        // （`Argument.kt:232-242`，spec `ArgumentParser.cs:1937-1982`）；常量折叠落在
        // A 行的 `isConst`/`constInt` 两列（`(r shl 16) + (g shl 8) + b`）。
        is SpColorArgument -> "SC(" + (arg.rgb?.let { DumpExpr.describe(it) } ?: "-") + ":" +
            listOf(arg.r, arg.g, arg.b).joinToString("|") {
                it?.let { t -> DumpExpr.describe(t) } ?: "-"
            } + ")"
        // B6：`SpTimesArgument` 的实数落 **IEEE-754 位型**而不是十进制文本 —— 跨语言
        // `f64` 十进制格式化是 K18 的另一道闸，本闸只要求位型一致（同值即同位型）。
        is SpTimesArgument -> "TM(" + DumpExpr.describe(arg.dest) + ":" +
            java.lang.Long.toHexString(arg.doubleValue.toBits()).padStart(F64_HEX_DIGITS, '0') + ")"
        // REPEAT 的 `FOR COUNT, 0, n, 1` 改写（`ArgBuilders.kt:383-397`）：四槽位全落，
        // 否则「常量 n 已折成字面量」与「原样带表达式」在 A 行不可分。
        is SpForNextArgument -> "FN(" + DumpExpr.describe(arg.cnt) + ":" +
            (arg.start?.let { DumpExpr.describe(it) } ?: "-") + ":" +
            (arg.end?.let { DumpExpr.describe(it) } ?: "-") + ":" +
            (arg.step?.let { DumpExpr.describe(it) } ?: "-") + ")"
        // B5：CALL 族三形态（名字 `funcNameTerm` + 下标名 + 行实参）。三者缺一不可比 ——
        // 名字链、`[a]` 下标位、`(…)` 实参位都是构造结果，只比 class/shape 等于没测。
        // `CALLSTR` 复用 `SpCallArgument`（`ArgBuilders.kt:1658`），故同样落 `CA`。
        is SpCallArgument -> callLike("CA", arg.funcNameTerm, arg.subNames, arg.rowArgs)
        is SpCallFArgument -> callLike("CF", arg.funcNameTerm, arg.subNames, arg.rowArgs)
        is SpCallSharpArgument -> callLike("CH", arg.funcNameTerm, arg.subNames, arg.rowArgs)
        // B7a：位操作 —— 目标 + 位序号列表（`Argument.kt:96-98`）。位序号列表是构造结果，
        // 只比 class/shape 看不出「截断到几个、常量落哪个值」。
        is BitArgument -> "BT(" + DumpExpr.describe(arg.dest) + "|" +
            (if (arg.terms.isEmpty()) "-" else arg.terms.joinToString("|") { DumpExpr.describe(it) }) + ")"
        // B7a：`VARSET` —— 缺省 `term`（目标 STR ⇒ `StrLiteral("")`，否则 `IntLiteral(0)`）必须真落，
        // 否则「整参省略」与「显式写默认值」在 A 行不可分（`ArgBuilders.kt:1225-1226`）。
        is SpVarSetArgument -> "VS(" + DumpExpr.describe(arg.dest) + ":" +
            (arg.term?.let { DumpExpr.describe(it) } ?: "-") + ":" +
            (arg.start?.let { DumpExpr.describe(it) } ?: "-") + ":" +
            (arg.end?.let { DumpExpr.describe(it) } ?: "-") + ")"
        // B7a：`CVARSET` —— 五槽位全落（`Argument.kt:188-196`）：`index` 缺省与 `term` 缺省
        // 都在 A 行之外，不落串就分不出「省略」与「显式 0」。
        is SpCVarSetArgument -> "CV(" + DumpExpr.describe(arg.dest) + ":" +
            (arg.index?.let { DumpExpr.describe(it) } ?: "-") + ":" +
            (arg.term?.let { DumpExpr.describe(it) } ?: "-") + ":" +
            (arg.start?.let { DumpExpr.describe(it) } ?: "-") + ":" +
            (arg.end?.let { DumpExpr.describe(it) } ?: "-") + ")"
        // B7b：`PRINTDATA*`（`PrintDataArgument.dest` 可空：省参语句不取变量，`ArgBuilders.kt:1179`）。
        is PrintDataArgument -> "PD(" + (arg.dest?.let { DumpExpr.describe(it) } ?: "-") + ")"
        // B7b：`INPUT` 族落 `SpInputsArgument` 的 1/2/3 参形态（`Argument.kt:303-305`）。
        is SpInputsArgument -> "SI(" + (arg.def?.let { DumpExpr.describe(it) } ?: "-") + ":" +
            (arg.mouse?.let { DumpExpr.describe(it) } ?: "-") + ":" +
            (arg.canSkip?.let { DumpExpr.describe(it) } ?: "-") + ")"
        // B7b：`PRINTBUTTON*`（`SpButtonArgument`：显示串 + 按钮词，`Argument.kt:183-185`）。
        is SpButtonArgument -> "BN(" + (arg.printStrTerm?.let { DumpExpr.describe(it) } ?: "-") + ":" +
            (arg.buttonWord?.let { DumpExpr.describe(it) } ?: "-") + ")"
        // B7c：`STRDATA*`（`StrDataArgument.dest`，空参给 `RESULTS` 占位变量）。
        is StrDataArgument -> "SD(" + (arg.dest?.let { DumpExpr.describe(it) } ?: "-") + ")"
        // B7c：`SWAPCHARA` / `TWAIT` 等（两参形态固定，`Argument.kt:384-386`）。
        is SpSwapCharaArgument -> "SW(" + (arg.x?.let { DumpExpr.describe(it) } ?: "-") + ":" +
            (arg.y?.let { DumpExpr.describe(it) } ?: "-") + ")"
        // B7c：`SWAP`（两个左值变量，`Argument.kt:389-391`）。
        is SpSwapVarArgument -> "SV(" + DumpExpr.describe(arg.var1) + ":" +
            DumpExpr.describe(arg.var2) + ")"
        // B7c：`SPLIT` —— 目标只留**名字**（Kotlin 字段就是 `destVarName: String`），
        // 第 4 参缺省是 `RESULT` 占位变量（`ArgBuilders.kt:1320-1333`）。
        is SpSplitArgument -> "SPL(" + (arg.targetStr?.let { DumpExpr.describe(it) } ?: "-") + ":" +
            (arg.split?.let { DumpExpr.describe(it) } ?: "-") + ":" +
            arg.destVarName + ":" +
            (arg.num?.let { DumpExpr.describe(it) } ?: "-") + ")"
        // B7c：数组控制三族（`Argument.kt:148-161`、`:245-247`）。
        is SpArrayControlArgument -> "AC(" + DumpExpr.describe(arg.dest) + ":" +
            (arg.num1?.let { DumpExpr.describe(it) } ?: "-") + ":" +
            (arg.num2?.let { DumpExpr.describe(it) } ?: "-") + ")"
        is SpArrayShiftArgument -> "AS(" + DumpExpr.describe(arg.dest) + ":" +
            (arg.num1?.let { DumpExpr.describe(it) } ?: "-") + ":" +
            (arg.num2?.let { DumpExpr.describe(it) } ?: "-") + ":" +
            (arg.num3?.let { DumpExpr.describe(it) } ?: "-") + ":" +
            (arg.num4?.let { DumpExpr.describe(it) } ?: "-") + ")"
        is SpCopyArrayArgument -> "CP(" + (arg.varName1?.let { DumpExpr.describe(it) } ?: "-") + ":" +
            (arg.varName2?.let { DumpExpr.describe(it) } ?: "-") + ")"
        // B7c：`HTML_PRINT` —— 常量折叠落 A 行的三列（`Argument.kt:281-288` 的 init）。
        is SpHtmlPrint -> "HP(" + (arg.str?.let { DumpExpr.describe(it) } ?: "-") + ":" +
            (arg.opt?.let { DumpExpr.describe(it) } ?: "-") + ")"
        // B7c：`METHOD` —— 整行参数装进 `FuncCall`，直接落它的 describe。
        is MethodArgument -> "MD(" + (arg.methodTerm?.let { DumpExpr.describe(it) } ?: "-") + ")"
        // B7d：`TINPUT`/`TINPUTS` 六槽（`Argument.kt:394-402`）。
        is SpTInputsArgument -> "TI(" + (arg.time?.let { DumpExpr.describe(it) } ?: "-") + ":" +
            (arg.def?.let { DumpExpr.describe(it) } ?: "-") + ":" +
            (arg.disp?.let { DumpExpr.describe(it) } ?: "-") + ":" +
            (arg.timeout?.let { DumpExpr.describe(it) } ?: "-") + ":" +
            (arg.mouse?.let { DumpExpr.describe(it) } ?: "-") + ":" +
            (arg.canSkip?.let { DumpExpr.describe(it) } ?: "-") + ")"
        // B7d：`POWER`（目标 + 两参，`Argument.kt` 的 `SpPowerArgument`）。
        is SpPowerArgument -> "PW(" + DumpExpr.describe(arg.dest) + ":" +
            (arg.x?.let { DumpExpr.describe(it) } ?: "-") + ":" +
            (arg.y?.let { DumpExpr.describe(it) } ?: "-") + ")"
        // B7d：`HTML_TAGSPLIT` —— 目标只落名字，第 3 参缺省 `RESULT`。
        is SpHtmlSplitArgument -> "HS(" + (arg.targetStr?.let { DumpExpr.describe(it) } ?: "-") + ":" +
            arg.destVarName + ":" +
            (arg.num?.let { DumpExpr.describe(it) } ?: "-") + ")"
        // B7d：`SAVEDATA`（`SpSaveDataArgument`：数值目标 + 串表达式）。
        is SpSaveDataArgument -> "SDT(" + (arg.target?.let { DumpExpr.describe(it) } ?: "-") + ":" +
            (arg.strExpression?.let { DumpExpr.describe(it) } ?: "-") + ")"
        // B7d：`SETIMAGELAYERL` —— 超 8 槽静默丢弃，落串才能看出截断点。
        is ExpressionsArgument -> "EX(" + (if (arg.terms.isEmpty()) "-" else
            arg.terms.joinToString("|") { it?.let { t -> DumpExpr.describe(t) } ?: "-" }) + ")"
        // B7e：`VARSIZE` —— 只留变量名（下标面由 `resolveVariable` 判过）。
        is SpVarsizeArgument -> "VSz(" + arg.varName + ")"
        // B7e：`ARRAYSORT` —— 目标 + 方向 + 两个可选数值；`ARRAYSORT X` 的缺省 `0/null` 必须落串。
        is SpArraySortArgument -> "ASort(" + DumpExpr.describe(arg.dest) + ":" +
            (if (arg.order == SortOrder.DESENDING) "B" else "F") + ":" +
            (arg.num1?.let { DumpExpr.describe(it) } ?: "-") + ":" +
            (arg.num2?.let { DumpExpr.describe(it) } ?: "-") + ")"
        // B7e：`PRINT_RECT`/`PRINT_SPACE` —— 每槽 `表达式/px位`；空槽位只参与「槽位数」判定，
        // 写进 AST 的只有非空项（`ArgBuilders.kt:1588-1604`），故落串项数 = `param.size`。
        is SpPrintShapeArgument -> "PS(" + arg.param.size + ":" +
            (if (arg.param.isEmpty()) "-" else arg.param.joinToString("|") { m ->
                (m.num?.let { t -> DumpExpr.describe(t) } ?: "-") + "/" + (if (m.isPx) 1 else 0)
            }) + ")"
        // B7e：`DT_COLUMN_OPTIONS` —— 选项名 + 值各落一串（当前只有 DEFAULT）。
        is SpDtColumnOptions -> "DTO(" + (arg.dt?.let { DumpExpr.describe(it) } ?: "-") + ":" +
            (arg.column?.let { DumpExpr.describe(it) } ?: "-") + ":" +
            arg.options.joinToString(",") { it.name } + "|" +
            arg.values.joinToString("|") { it?.let { t -> DumpExpr.describe(t) } ?: "-" } + ")"
        else -> "-"
    }

    /** `CA(<name>:<subs>|<args>)`：空列表落 `-`，元素之间 `|`（与 Rust `args::slot_list` 同口径）。 */
    private fun callLike(tag: String, name: Expr?, subs: List<Expr?>, args: List<Expr?>): String =
        tag + "(" + (name?.let { DumpExpr.describe(it) } ?: "-") + ":" +
            (if (subs.isEmpty()) "-" else subs.joinToString("|") {
                it?.let { t -> DumpExpr.describe(t) } ?: "-"
            }) + "|" +
            (if (args.isEmpty()) "-" else args.joinToString("|") {
                it?.let { t -> DumpExpr.describe(t) } ?: "-"
            }) + ")"

    private fun quote(s: String): String {
        val sb = StringBuilder(s.length + 2)
        sb.append('"')
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (c < ' ') {
                    sb.append("\\u").append(c.code.toString(16).padStart(4, '0'))
                } else {
                    sb.append(c)
                }
            }
        }
        sb.append('"')
        return sb.toString()
    }
}
