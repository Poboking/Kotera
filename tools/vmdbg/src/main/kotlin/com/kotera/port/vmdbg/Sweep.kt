package com.kotera.port.vmdbg

import com.kotera.port.core.code.FunctionInfo
import com.kotera.port.core.code.Opcode
import com.kotera.port.core.code.Program
import com.kotera.port.core.proc.FuncMeta
import com.kotera.port.core.proc.StatementExecutionCounter
import com.kotera.port.core.proc.StatementProbe
import java.io.PrintStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.BitSet
import java.util.Locale

/**
 * `sweep`：全量函数清扫（CONTRACT-DBG1 路2 本波核心交付）。
 *
 * ## 清单与过滤
 *
 * 清单 = [com.kotera.port.core.loader.BootMetadata] 的 `functions` 全量，**跳过**：
 * - `isEvent`（事件函数由 BEGIN 状态机驱动，直调会破坏会话状态机 —— 契约规格）；
 * - 编译器合成的「事件入口」（position = `·event-entry·` / `synthetic-event-entry`，
 *   与 ProcessRuntime.kt:411 把它们剔出符号表的判据同源；它们与事件同名，
 *   callFunction 会以事件名报错，纯噪音）；
 * - key 含 `#` 的根合成节（ProcessRuntime.kt:412 的同一剔除判据；ERB 标识符不含 `#`，
 *   不会误伤用户函数）。
 *
 * `--only <regex>` 对 name 或 key 做 find；`--skip-methods` 剔除 `#FUNCTION(S)` 方法；
 * `--shard i/n` 按**原清单下标** `idx % n == i` 分片（i 从 0 起）—— 分片只看原下标，
 * 与其它过滤正交，n 个分片并跑恰好覆盖全量且互不相交。已知取舍：不按 key 去重，
 * 被遮蔽定义（同 key 多 meta）会以相同 key 调到同一个生效体，结果重复属预期噪音。
 *
 * ## 每函数执行
 *
 * 伪造实参（`argIntCount` 个 0 + `argStrCount` 个空串，FuncMeta.kt:42-44 的形参计数）→
 * `runtime.callFunction` → 异常全捕获折成状态（Status.classify）。**首错截断不中断批跑**；
 * 同一会话逐函数复用 —— 状态串染是已知限制：**sweep 结果是挖虫线索，不是功能判据；
 * PASS 不证明该函数正确**（本句同时写进 summary.md）。
 *
 * ## 挂起检测与 sweep.jsonl
 *
 * 每函数执行**前**先追加一行 RUNNING 占位并 flush；执行完把文件截断回占位行起点、
 * 原地覆写为终态记录（单线程下占位行必是文件末行，截断无副作用）。进程挂死时
 * 最后一行 RUNNING 的 fn 就是肇事者。`--resume` 先读旧文件、剔除一切 RUNNING 行、
 * 保留终态记录（同 key 以最后一条为准）并重写文件，随后只跑没有终态记录的函数。
 *
 * ## --resume 的跳过集跨过滤复用（挖虫 W5-misc 第 3 条之三，**用之前先读这段**）
 *
 * 跳过集是从 `--out/sweep.jsonl` 里读出来的 **key 集合**，它不知道这份 jsonl 当初是按
 * 什么过滤跑出来的：`--only`、`--skip-methods`、`--shard i/n` 换了、去掉了、或 n 改了，
 * 旧集合照样生效。后果不是「少跑一点」而是**静默少跑**：换过滤复用同一个 `--out` 时，
 * 命中旧终态记录的函数一个都不会重跑，屏上却仍是「本次清扫 N + 全部片结束」的全绿形状。
 *
 * 三条纪律：
 * - **换过滤就换新 `--out`**（或先删掉那份 jsonl）；同一片断点续跑才用 `--resume`；
 * - 分片数 `n` 改变时 `--shard i/n` 的下标映射整体错位（分片按**原清单下标**取模），
 *   这种 `--resume` 等于随机跳过，读数不可用；
 * - 摘要行与 summary.md 把两个数分开写：`跳过 N 个` 是本轮**真**少跑的，
 *   `终态集 M 个` 是 jsonl 里的全部 —— `M > N` 就是「旧轮命中了非本片/非本过滤的函数」，
 *   看到差值先怀疑复用了目录，而不是继续等它跑完。
 *
 * 墙钟兜底： ImmediateInputSink 挂 [WallBudget]，逐函数换装（见 Assembler.kt）。
 *
 * ## 输出
 *
 * `--out <目录>`（必填）：`sweep.jsonl`（每函数一条终态记录，字段 fn/key/status/cls/
 * line/pc/msg/steps/elapsedMs/covered/stmts/coverPct/file）+ `summary.md`（状态计数 +
 * 失败指纹 TOP 表 + 语句覆盖率仪表，指纹算法见 [Ledger.fingerprint]）。
 * 目录不落时间戳，两次同语料 sweep 可逐字节 diff（墙钟类状态除外）。
 *
 * `file` 是**该记录函数自身**的源文件（`position` 的文件列，不是失败点所在文件 ——
 * 失败点看 `line/pc`）：sweep 一行一个被清函数，这一列回答「这个函数定义在哪个文件」；
 * 失败点归属要按 `pc` 另查 [SourceMap.at]。该列只做显示，不进 [Ledger.fingerprint]。
 *
 * ## 语句覆盖率（DBG1 增量 2026-10-25）
 *
 * 分母 = 函数指令区间内的语句 marker 数（op ∈ [Opcode.INTERNAL_COUNT]..
 * [Opcode.MAX_STATEMENT_OPCODE]，逐指令扫一遍）；分子 = 本次调用执行过的 distinct
 * marker pc（[StatementExecutionCounter] 按区间过滤 —— 嵌套被调方的 pc 不计入本函数）。
 * 「执行过」≠「成功」：错误路径的回调同样计入分子；函数体外代码段不存在（boot-report
 * 实测差额 0），区间末端 = 下一函数 entryPc（[FuncMeta.index] = Program.functions 下标）。
 * 已知近似：同一条 Statement 若被去重共享到多个 marker，分母分子都按 marker 口径走，
 * 覆盖率不因此越界；墙钟/步数截断的函数分子只反映截断前执行到的部分（线索价值正在于此）。
 */
object CmdSweep {

    fun run(a: Args, out: PrintStream, err: PrintStream): Int {
        val outDir = a.value("--out") ?: throw CliError("sweep 需要 --out <输出目录>")
        val outPath = Path.of(outDir).toAbsolutePath().normalize()
        val only = a.value("--only")?.let {
            runCatching { Regex(it) }.getOrElse { e -> throw CliError("--only 不是合法正则: $it（$e）", e) }
        }
        val skipMethods = a.flag("--skip-methods")
        val shard = a.value("--shard")?.let { parseShard(it) }
        val resume = a.flag("--resume")
        val wallMs = a.longOr("--wall-ms", Cli.DEFAULT_WALL_MS)

        val assembled = Assembler.assemble(a, out = out)
        val rt = assembled.session.runtime
        val sink = assembled.inputSink
        val stepsCap = a.longOr("--steps", Cli.DEFAULT_SWEEP_STEPS)
        val program = assembled.program
        val functions = program.functions
        // 本片函数群触碰过的 distinct 语句（全程序 marker pc 口径；跨函数共享语句只计一次）
        val globalPcs = BitSet(program.instructionCount)

        // 覆盖 --steps：装配期已按 sweep 缺省/显式值建会话（Assembler 读同一选项），
        // 这里只做一致性提示 —— maxStepsPerRun 是会话构造参数，无法事后改。
        val all = assembled.metadata.functions
        val selected = ArrayList<FuncMeta>()
        val skippedEvent = all.count { it.isEvent || it.position == "·event-entry·" || it.position == "synthetic-event-entry" }
        Files.createDirectories(outPath)
        val jsonl = outPath.resolve("sweep.jsonl")
        if (!resume) {
            // 全新跑（非 --resume）从空文件开始：appendLine 是 CREATE+APPEND，--out 复用
            // 旧目录时上一轮的终态行会原样混进本次结果（2026-10-25 合并 8 片时实测翻倍）。
            Files.deleteIfExists(jsonl)
        }
        // --resume：先清 RUNNING 并收终态 key 集合；有终态记录的函数跳过（契约：跳过一切
        // 非 RUNNING 记录续跑），只跑没有终态记录的函数。
        //
        // 跳过集按 **key** 收，而 key 来自 `--out` 里那份**旧 jsonl** —— 它完全不认本轮的
        // --only/--shard/--skip-methods（口径与坑见类头「--resume 的跳过集跨过滤」段）。
        val resumedKeys = HashSet<String>()
        if (resume && Files.isRegularFile(jsonl)) {
            resumedKeys.addAll(rewriteWithoutRunning(jsonl))
        }
        // 本轮**真的**因为 resume 少跑了几个（走到过滤链最后一步才被跳过的）。
        var resumedSkipped = 0
        all.forEachIndexed { idx, m ->
            if (m.isEvent || m.position == "·event-entry·" || m.position == "synthetic-event-entry") return@forEachIndexed
            if ('#' in m.key) return@forEachIndexed
            if (skipMethods && m.isMethod) return@forEachIndexed
            if (only != null && !only.containsMatchIn(m.name) && !only.containsMatchIn(m.key)) return@forEachIndexed
            if (shard != null && idx % shard.n != shard.i) return@forEachIndexed
            if (m.key in resumedKeys) {
                resumedSkipped++
                return@forEachIndexed
            }
            selected.add(m)
        }
        // 集合里那些**没落到本轮过滤内**的 key（旧轮跑过、本轮被 --only/--shard 滤掉，或压根
        // 不在本轮清单里）。它只解释「两个数为什么不一样」，不影响本轮清扫对象。
        val resumedOutOfFilter = (resumedKeys.size - resumedSkipped).coerceAtLeast(0)

        out.println("sweep: 清单 ${all.size} 跳过事件/合成入口 $skippedEvent 本次清扫 ${selected.size}" +
            (if (shard != null) " shard=${shard.i}/${shard.n}" else "") +
            (if (resume) {
                " resume(跳过 $resumedSkipped 个/终态集 ${resumedKeys.size} 个" +
                    "（其中 $resumedOutOfFilter 个不在本片/本过滤命中内，不构成跳过）)"
            } else "") +
            " steps=$stepsCap wallMs=$wallMs")
        val t0 = System.currentTimeMillis()
        var pass = 0
        val records = ArrayList<SweptRecord>(selected.size)
        for ((i, m) in selected.withIndex()) {
            val offset = if (Files.exists(jsonl)) Files.size(jsonl) else 0L
            appendLine(jsonl, Jsonl.obj(listOf("fn" to m.name, "key" to m.key, "status" to "RUNNING")))

            // 覆盖率仪表：每函数一枚区间过滤计数器（嵌套被调方不计入），同一探针顺带喂
            // 全片 globalPcs（不过滤）。函数区间/分母不可得时 covered/stmts 记 -1（不适用）。
            val range = functionBounds(functions, m.index, program.instructionCount)
            val stmtTotal = if (range == null) -1 else countMarkers(program, range.first, range.endExclusive)
            val counter = if (range == null) null else StatementExecutionCounter(range.first, range.endExclusive)
            if (counter != null) {
                rt.statementProbe = StatementProbe { op, index, e, o, er, ns ->
                    counter.onStatement(op, index, e, o, er, ns)
                    globalPcs.set(e.pc)
                }
            }

            sink.budget = WallBudget(wallMs)
            val fnStart = System.nanoTime()
            var error: Throwable? = null
            try {
                rt.callFunction(m.key, LongArray(m.argIntCount), Array(m.argStrCount) { "" })
            } catch (t: Throwable) {
                error = t
            }
            val elapsedMs = (System.nanoTime() - fnStart) / 1_000_000L
            sink.budget = null
            rt.statementProbe = null
            val steps = StepReader.executedSteps(rt)
            val rec = SweptRecord.of(
                m, error, steps, elapsedMs,
                covered = counter?.distinctStatements() ?: -1,
                stmts = stmtTotal,
            )
            records.add(rec)

            // 原地覆写：截断回占位行起点，再写终态记录（挂死窗口 = 截断到写之间，微秒级；
            // 该窗口挂死时本函数无记录，--resume 视为待重跑，安全方向一致）。
            RandomAccessFile(jsonl.toFile(), "rw").use { raf ->
                raf.setLength(offset)
                raf.seek(offset)
                raf.write((rec.toJson() + "\n").toByteArray(Charsets.UTF_8))
            }
            if (rec.status == "PASS") pass++
            if ((i + 1) % 500 == 0 || i + 1 == selected.size) {
                err.println("sweep 进度 ${i + 1}/${selected.size}（PASS $pass，失败 ${i + 1 - pass}，${System.currentTimeMillis() - t0} ms）")
            }
        }

        val summary = renderSummary(
            all.size, skippedEvent, records, shard, resumedSkipped, resumedKeys.size,
            programStmtTotal = program.statementCount,
            touchedStmts = globalPcs.cardinality(),
        )
        Files.writeString(outPath.resolve("summary.md"), summary, Charsets.UTF_8)
        out.println("sweep 完成：清扫 ${records.size}（PASS $pass / 失败 ${records.size - pass}）")
        out.println("out=$outPath")
        return 0
    }

    /**
     * 函数 [index] 的指令区间（first = entryPc 含，endExclusive = 下一函数 entryPc /
     * 程序末尾）：函数在 code 上连续（boot-report 实测「函数体外代码段差额 0」）。
     * [FuncMeta.index] = Program.functions 下标（FuncMeta.kt:37）；越界/退化返回 null
     * （记录 covered/stmts = -1）。
     */
    private fun functionBounds(functions: List<FunctionInfo>, index: Int, instructionCount: Int): IntRange? {
        if (index !in functions.indices) return null
        val start = functions[index].entryPc
        if (start !in 0 until instructionCount) return null
        val end = (if (index + 1 < functions.size) functions[index + 1].entryPc else instructionCount)
            .coerceIn(start, instructionCount)
        return start until end
    }

    /** 覆盖率分母：区间内语句 marker 数（op ∈ INTERNAL_COUNT..MAX_STATEMENT_OPCODE）。 */
    private fun countMarkers(program: Program, start: Int, endExclusive: Int): Int {
        var n = 0
        for (pc in start until endExclusive) {
            if (program.op(pc) in Opcode.INTERNAL_COUNT..Opcode.MAX_STATEMENT_OPCODE) n++
        }
        return n
    }

    /** `--shard i/n`（i 从 0 起）。 */
    private fun parseShard(raw: String): Shard {
        val parts = raw.split('/')
        val i = parts.getOrNull(0)?.trim()?.toIntOrNull() ?: throw CliError("--shard 形如 i/n: $raw")
        val n = parts.getOrNull(1)?.trim()?.toIntOrNull() ?: throw CliError("--shard 形如 i/n: $raw")
        if (n <= 0 || i !in 0 until n) throw CliError("--shard 越界（要求 0 <= i < n）: $raw")
        return Shard(i, n)
    }

    private data class Shard(val i: Int, val n: Int)

    /** 追加一行并 flush（挂起检测的占位行必须立刻可见）。 */
    private fun appendLine(path: Path, line: String) {
        Files.writeString(
            path,
            line + "\n",
            Charsets.UTF_8,
            StandardOpenOption.CREATE,
            StandardOpenOption.APPEND,
        )
        // FileChannel.force 太重；writeString 关闭时已落页缓存，进程被 kill -9 也由 OS 落盘。
    }

    /**
     * --resume 的前置清理：读旧 sweep.jsonl，同 key 取最后一条终态记录，剔除一切 RUNNING，
     * 重写为纯终态文件；返回保留的 key 集合（调用方据此跳过已清扫函数）。
     */
    private fun rewriteWithoutRunning(jsonl: Path): Set<String> {
        val lastByKey = LinkedHashMap<String, SweptRecord>()
        for (line in Files.readAllLines(jsonl, Charsets.UTF_8)) {
            if (line.isBlank()) continue
            val fields = Jsonl.parseLine(line) ?: continue
            val status = fields["status"] ?: continue
            if (status == "RUNNING") continue
            val key = fields["key"] ?: continue
            lastByKey[key] = SweptRecord.fromFields(fields) ?: continue
        }
        RandomAccessFile(jsonl.toFile(), "rw").use { raf ->
            raf.setLength(0)
            for (rec in lastByKey.values) {
                raf.write((rec.toJson() + "\n").toByteArray(Charsets.UTF_8))
            }
        }
        return lastByKey.keys
    }

    /** summary.md 渲染（确定性输出：无时间戳、排序稳定）。 */
    private fun renderSummary(
        listSize: Int,
        skippedEvent: Int,
        records: List<SweptRecord>,
        shard: Shard?,
        reused: Int,
        reusedTotal: Int,
        programStmtTotal: Int,
        touchedStmts: Int,
    ): String {
        val sb = StringBuilder()
        sb.append("# vmdbg sweep summary\n\n")
        sb.append("> sweep 结果是挖虫线索，不是功能判据；PASS 不证明该函数正确。\n")
        sb.append("> 已知限制：同一会话逐函数复用（状态串染）——前序函数可能改写全局状态，\n")
        sb.append("> 后序函数的行为与单跑不同；对拍请用 call 单函数验证。\n\n")
        sb.append("- 清单（metadata.functions）: $listSize\n")
        sb.append("- 跳过事件/合成入口: $skippedEvent\n")
        shard?.let { sb.append("- 分片: ${it.i}/${it.n}\n") }
        if (reusedTotal > 0 || reused > 0) {
            // 两个数都要写：只写「终态集 M」会让人以为本轮已经跑过 M 个（其实 M 里绝大多数
            // 是别片/别过滤的产物），只写 N 又看不出这份目录被谁用过。见类头 resume 段。
            sb.append("- resume：本轮实际跳过 $reused 个（旧 jsonl 终态集 $reusedTotal 个，" +
                "其余 ${(reusedTotal - reused).coerceAtLeast(0)} 个不在本片/本过滤命中内）\n")
            sb.append("> 提示：--resume 的跳过集跨过滤复用 —— 换了 --only/--shard/--skip-methods\n")
            sb.append("> 却复用同一个 --out，命中的函数会**静默不重跑**；要换过滤请换新目录。\n")
        }
        sb.append("- 本次清扫: ${records.size}\n\n")

        val byStatus = records.groupingBy { it.status }.eachCount().toSortedMap()
        sb.append("## 状态计数\n\n| 状态 | 条数 |\n|---|---|\n")
        for ((s, c) in byStatus) sb.append("| $s | $c |\n")
        sb.append("\n")

        val failures = records.filter { it.failed }
        appendFailureLayers(sb, failures)

        // 语句覆盖率仪表（DBG1 增量）：口径见本文件头「语句覆盖率」节。
        sb.append("\n## 语句覆盖率\n\n")
        val touchedPct = if (programStmtTotal > 0) String.format(Locale.ROOT, "%.1f", touchedStmts * 100.0 / programStmtTotal) else "-1"
        sb.append("- 本片函数群触碰 distinct 语句（全程序语句池 $programStmtTotal 条口径）: $touchedStmts（$touchedPct%）\n")
        val measured = records.filter { it.covered >= 0 && it.stmts > 0 }
        if (measured.isNotEmpty()) {
            val pcts = measured.map { it.covered * 100.0 / it.stmts }.sorted()
            val mean = pcts.average()
            val median = if (pcts.size % 2 == 1) pcts[pcts.size / 2] else (pcts[pcts.size / 2 - 1] + pcts[pcts.size / 2]) / 2.0
            fun bucket(lo: Double, hi: Double) = pcts.count { it >= lo && it < hi }
            sb.append("- 有分母样本 ${measured.size} 条（stmts=0 的函数不适用，计 ${records.size - measured.size} 条）\n")
            sb.append("- 覆盖率均值 ${String.format(Locale.ROOT, "%.1f", mean)}% / 中位 ${String.format(Locale.ROOT, "%.1f", median)}%\n")
            sb.append(
                "- 分布: 0% ${pcts.count { it == 0.0 }} 条 · (0,25)% ${bucket(0.0, 25.0)} · [25,50)% ${bucket(25.0, 50.0)} · " +
                    "[50,75)% ${bucket(50.0, 75.0)} · [75,100)% ${bucket(75.0, 100.0)} · 100% ${pcts.count { it == 100.0 }} 条\n",
            )
        } else {
            sb.append("- （本片无可测样本）\n")
        }
        return sb.toString()
    }

    /**
     * 失败分层的渲染（DBG-TOOLING 波）：先按指纹聚簇，再按 NoisePolicy 把历轮结构性噪声
     * （裸跑伪造空实参必然产出的越界/EmptyRefVar/#FUNCTION 拒调）分出去——它们只累计
     * 计数不占 TOP 榜位，TOP 表留给 fresh 线索。判定只看簇首条（同簇同模板）。
     */
    private fun appendFailureLayers(sb: StringBuilder, failures: List<SweptRecord>) {
        val (noiseGroups, freshGroups) = partitionClusters(failures)
        sb.append(
            "- 失败分层: fresh 线索 ${freshGroups.sumOf { it.second.size }} 条（${freshGroups.size} 簇） / " +
                "已知噪声 ${noiseGroups.sumOf { it.second.size }} 条（${noiseGroups.size} 簇，见下表）\n\n",
        )
        val clusters = freshGroups
            .sortedWith(compareByDescending<Pair<String, List<SweptRecord>>> { it.second.size }.thenBy { it.first })
            .take(50)
        sb.append("## 失败指纹 TOP（fresh 线索，${clusters.size} 簇，按次数降序；指纹口径见 Ledger.fingerprint）\n\n")
        sb.append("| 次数 | 状态 | 异常类 | 函数 | 行 | pc | message(归一化) | 指纹 |\n")
        sb.append("|---|---|---|---|---|---|---|---|\n")
        for ((fp, group) in clusters) {
            val head = group.first()
            sb.append(
                "| ${group.size} | ${head.status} | ${head.cls} | ${head.fn} | ${head.line} | ${head.pc} | " +
                    Ledger.normalizeMessage(head.msg).take(80) + " | ${fp.take(12)} |\n",
            )
        }

        // 已知噪声表：模式判定见 NoisePolicy；只累计计数供趋势核对，不进 TOP 榜。
        // 表按次数降序，全列（噪声族通常个位数簇）。
        if (noiseGroups.isNotEmpty()) {
            sb.append("\n## 已知噪声（${noiseGroups.size} 簇，符合 NoisePolicy 模式的结构性失败；只累计，不占 TOP 榜位）\n\n")
            sb.append("| 次数 | 状态 | 函数数 | message(归一化样例) |\n")
            sb.append("|---|---|---|---|\n")
            for ((_, group) in noiseGroups.sortedWith(
                compareByDescending<Pair<String, List<SweptRecord>>> { it.second.size }.thenBy { it.first },
            )) {
                val head = group.first()
                val fnCount = group.map { it.fn }.distinct().size
                sb.append("| ${group.size} | ${head.status} | $fnCount | " +
                    Ledger.normalizeMessage(head.msg).take(80) + " |\n")
            }
        }
    }

    /**
     * 失败簇分层（DBG-TOOLING 波）：按指纹聚簇后按 [NoisePolicy] 分成 (noise, fresh) 两组。
     * 判定只看簇首条（同簇同模板 ⇒ 同噪声性）；两组内部各按（首次出现序）保持输入稳定序，
     * 排序由调用方做。internal 供单测直接喂合成记录验证分层与噪声模式。
     */
    internal fun partitionClusters(
        failures: List<SweptRecord>,
    ): Pair<List<Pair<String, List<SweptRecord>>>, List<Pair<String, List<SweptRecord>>>> {
        val grouped = failures.groupBy { Ledger.fingerprint(it.cls, it.fn, it.line, it.pc, it.msg) }
        return grouped.entries
            .map { it.key to it.value }
            .partition { NoisePolicy.isKnownNoise(it.second.first().cls, it.second.first().msg) }
    }
}

/** 一条 sweep 终态记录（sweep.jsonl 的一行）。 */
class SweptRecord(
    val fn: String,
    val key: String,
    val status: String,
    val cls: String,
    val line: Int,
    val pc: Int,
    val msg: String,
    val steps: Long,
    val elapsedMs: Long,
    /** distinct 执行过的语句 marker pc（区间过滤后）；-1 = 函数区间/分母不可得。 */
    val covered: Int = -1,
    /** 覆盖率分母 = 函数区间内语句 marker 总数；-1 = 不可得，0 = 函数无语句。 */
    val stmts: Int = -1,
    /**
     * **该函数自身**的源文件（`position` 的文件列；无 position / 合成标记 / 不可拆 / 绝对路径
     * 按 [fileColumn] 的口径落 `-` 或 `<absolute>`）。不做判定，只供人工与外部脚本。
     */
    val file: String = "-",
) {

    /** 非 PASS 即失败（RUNNING 不会出现在终态文件；手工档里出现也按失败计）。 */
    val failed: Boolean get() = status != "PASS"

    /** 语句覆盖率%（一位小数，Locale.ROOT 免小数逗号）；分母不可得时 "-1" = 不适用。 */
    val coverPct: String
        get() = if (covered < 0 || stmts <= 0) "-1" else String.format(Locale.ROOT, "%.1f", covered * 100.0 / stmts)

    fun toJson(): String = Jsonl.obj(
        listOf(
            "fn" to fn,
            "key" to key,
            "status" to status,
            "cls" to cls,
            "line" to line,
            "pc" to pc,
            "msg" to msg,
            "steps" to steps,
            "elapsedMs" to elapsedMs,
            "covered" to covered,
            "stmts" to stmts,
            "coverPct" to coverPct,
            "file" to file,
        ),
    )

    companion object {
        /** 异常 → 记录（异常类名进 cls：StepLimitExceeded/CallStackOverflow 是 CodeEE 子类，Status 已先分类）。 */
        fun of(
            m: FuncMeta,
            error: Throwable?,
            steps: Long?,
            elapsedMs: Long,
            covered: Int = -1,
            stmts: Int = -1,
        ): SweptRecord {
            val status = Status.classify(error)
            val cls = when (error) {
                null -> "-"
                else -> error.javaClass.simpleName
            }
            val ee = error as? com.kotera.port.core.err.CodeEE
            // 函数自身的文件（不是失败点文件）：失败点 pc 可能落在被调方，见类头输出段。
            val pos = SourceMap.parsePosition(m.position)
            return SweptRecord(
                fn = m.name,
                key = m.key,
                status = status,
                cls = cls,
                line = ee?.line ?: -1,
                pc = ee?.pc ?: -1,
                msg = error?.message ?: "",
                steps = steps ?: -1L,
                elapsedMs = elapsedMs,
                covered = covered,
                stmts = stmts,
                file = fileColumn(pos.file, pos.kind),
            )
        }

        /** 从 JSONL 行字段还原（缺字段按零值；解析容错由调用方兜）。 */
        fun fromFields(f: Map<String, String>): SweptRecord? {
            val key = f["key"] ?: return null
            return SweptRecord(
                fn = f["fn"] ?: key,
                key = key,
                status = f["status"] ?: "-",
                cls = f["cls"] ?: "-",
                line = f["line"]?.toIntOrNull() ?: -1,
                pc = f["pc"]?.toIntOrNull() ?: -1,
                msg = f["msg"] ?: "",
                steps = f["steps"]?.toLongOrNull() ?: -1L,
                elapsedMs = f["elapsedMs"]?.toLongOrNull() ?: -1L,
                covered = f["covered"]?.toIntOrNull() ?: -1,
                stmts = f["stmts"]?.toIntOrNull() ?: -1,
                // 旧档（R7 之前）没有该键 ⇒ `-`：不当真实文件，也不编造。
                file = f["file"] ?: "-",
            )
        }
    }
}
