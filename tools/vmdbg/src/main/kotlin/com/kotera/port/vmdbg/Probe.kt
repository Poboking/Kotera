package com.kotera.port.vmdbg

import com.kotera.port.core.proc.FuncMeta
import com.kotera.port.core.proc.SystemStateCode
import com.kotera.port.core.vars.Storage
import com.kotera.port.core.vars.VarType
import com.kotera.port.core.vars.VariableStore
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale

/**
 * `probe`：功能性批量探针（桌面 VM 核，逐函数隔离调用）。
 *
 * 与 `sweep` 的差别是**隔离**：`sweep` 在同一会话里顺序复用状态，前序函数写脏变量会让
 * 后序函数误报，且中途挂死会留下半张表；`probe` 先对装配/前置状态拍一份基线快照
 * （[SnapShots.take]，变量面 + RNG），每个函数调用前：
 * 1. [SnapShots.restore] 还原基线变量面与 RNG；
 * 2. [com.kotera.port.core.proc.ProcessRuntime.resetTransientForProbe] 复位进程内瞬态
 *    （CALLTRAIN 队列、skipPrint、BEGIN 状态机锚点/挂起位、quitRequested 等）；
 * 3. 以相同伪造实参（形参个数的 0 / 空串）调用 [ProcessRuntime.callFunction]；
 * 4. 单函数墙钟预算（`--wall-ms`）+ 捕获一切异常，失败不中断后续函数。
 *
 * 输出 `probe.jsonl`（每函数一条终态，字段同 sweep.jsonl）+ `summary.md`。摘要把
 * **宿主能力缺口**（message 含「需要宿主提供」「未实现」「未接线」「NotImpl」）单独列在最前
 * —— 这就是「点某个选项/某条路径才走到、在真机才报红」的引擎缺口扫描面；其余 CODEEE
 * 按指纹聚簇，多半是前置条件不满足/噪声，供人工复核。
 *
 * 基线来源：有 `--seed-snap <快照>` 时先还原该快照（可用 explore 的 seed.dbg 或
 * `vmdbg snapshot` 产物），否则用装配后的干净会话；随后统一应用 `--pre` / `--addchara` /
 * `--sets` / `--inputs` 作为公共基线。注意：直接调用不推进 BEGIN 状态机等待点，
 * 菜单选项实际走到的 `*_COM` 函数通过 --only 指定或全量调用覆盖。
 */
object CmdProbe {

    /** 高信号失败判定：引擎/宿主能力缺口类文案（不是单纯的前置条件或脚本业务错误）。 */
    internal fun hostCapabilityGap(message: String): Boolean {
        val m = message.trim()
        return "需要宿主提供" in m || "尚未实现" in m || "未接线" in m ||
            "未实现" in m || "NotImpl" in m || "not implemented" in m.lowercase(Locale.ROOT)
    }

    fun run(a: Args, out: PrintStream, err: PrintStream): Int {
        val outDir = Path.of(
            a.value("--out") ?: throw CliError("probe 需要 --out <输出目录>"),
        ).toAbsolutePath().normalize()
        val only = a.value("--only")?.let {
            runCatching { Regex(it) }.getOrElse { e -> throw CliError("--only 不是合法正则: $it（$e）", e) }
        }
        val skipMethods = a.flag("--skip-methods")
        val shard = a.value("--shard")?.let { parseShard(it) }
        val wallMs = a.longOr("--wall-ms", 5_000L)
        if (wallMs < 0) throw CliError("--wall-ms 不得为负: $wallMs")
        val maxN = a.longOr("--max", Long.MAX_VALUE)
        if (maxN <= 0L) throw CliError("--max 必须为正: $maxN")

        val assembled = Assembler.assemble(a, out = out)
        val session = assembled.session
        val rt = session.runtime
        val sink = assembled.inputSink

        val seedPath = a.value("--seed-snap")?.let { Path.of(it).toAbsolutePath().normalize() }
        var anchor: SystemStateCode = rt.systemState
        if (seedPath != null) {
            val seed = SnapShots.loadSeed(seedPath)
            SnapShots.restore(session, assembled.sandboxDir, seed)
            if (seed.systemStateName.isNotEmpty()) {
                runCatching { SystemStateCode.valueOf(seed.systemStateName) }.getOrNull()?.let { anchor = it }
            }
            rt.resetTransientForProbe(anchor)
        }
        // 公共基线前置（--pre / --addchara / --sets），失败直接返回其退出码。
        CmdCall.applyPreState(assembled, a, out)?.let { return it }

        anchor = rt.systemState
        rt.resetTransientForProbe(anchor)
        val baseSnap = SnapShots.take(session, assembled.sandboxDir, anchor.name)
        val baseMem = ProbeMemorySnapshot.capture(session.store)
        val baseSkipPrint = rt.execContext.skipPrint
        val baseMesSkip = rt.execContext.mesSkip

        val all = assembled.metadata.functions
        val skippedEvent = all.count {
            it.isEvent || it.position == "·event-entry·" || it.position == "synthetic-event-entry"
        }
        val selected = ArrayList<FuncMeta>()
        all.forEachIndexed { idx, m ->
            if (m.isEvent || m.position == "·event-entry·" || m.position == "synthetic-event-entry") return@forEachIndexed
            if ('#' in m.key) return@forEachIndexed
            if (skipMethods && m.isMethod) return@forEachIndexed
            if (only != null && !only.containsMatchIn(m.name) && !only.containsMatchIn(m.key)) return@forEachIndexed
            if (shard != null && idx % shard.n != shard.i) return@forEachIndexed
            if (selected.size.toLong() >= maxN) return@forEachIndexed
            selected.add(m)
        }
        out.println(
            "probe: 清单 ${all.size} 跳过事件/合成入口 $skippedEvent 本次探测 ${selected.size}" +
                (if (shard != null) " shard=${shard.i}/${shard.n}" else "") +
                (if (seedPath != null) " seed=$seedPath" else "") +
                " wallMs=$wallMs",
        )
        val t0 = System.currentTimeMillis()
        var pass = 0
        val records = ArrayList<SweptRecord>(selected.size)
        for ((i, m) in selected.withIndex()) {
            SnapShots.restore(session, assembled.sandboxDir, baseSnap)
            baseMem.restore(session.store)
            rt.resetTransientForProbe(anchor)
            rt.execContext.skipPrint = baseSkipPrint
            rt.execContext.mesSkip = baseMesSkip
            sink.budget = WallBudget(wallMs)
            val fnStart = System.nanoTime()
            var error: Throwable? = null
            try {
                rt.callFunction(m.key, LongArray(m.argIntCount), Array(m.argStrCount) { "" })
            } catch (t: Throwable) {
                error = t
            } finally {
                sink.budget = null
            }
            val elapsedMs = (System.nanoTime() - fnStart) / 1_000_000L
            val steps = StepReader.executedSteps(rt)
            val rec = SweptRecord.of(m, error, steps, elapsedMs)
            records.add(rec)
            if (rec.status == "PASS") pass++
            if ((i + 1) % 200 == 0 || i + 1 == selected.size) {
                err.println("probe 进度 ${i + 1}/${selected.size}（PASS $pass，失败 ${i + 1 - pass}，${System.currentTimeMillis() - t0} ms）")
            }
        }

        val high = records.filter { it.failed && hostCapabilityGap(it.msg) }
        val normalFailures = records.filter { it.failed && !hostCapabilityGap(it.msg) }
        val byStatus = records.groupingBy { it.status }.eachCount().toSortedMap()
        Files.createDirectories(outDir)
        Files.writeString(
            outDir.resolve("probe.jsonl"),
            records.joinToString("\n", postfix = "\n") { it.toJson() },
            Charsets.UTF_8,
        )
        val summary = renderSummary(
            all.size, skippedEvent, selected.size, seedPath, records, byStatus, high, normalFailures,
            SourceMap.of(assembled.program, assembled.metadata),
        )
        Files.writeString(outDir.resolve("summary.md"), summary, Charsets.UTF_8)
        out.println("probe 完成：探测 ${records.size}（PASS $pass / 失败 ${records.size - pass} / 高信号 ${high.size}）")
        out.println("out=$outDir")
        return 0
    }

    private fun renderSummary(
        allSize: Int,
        skippedEvent: Int,
        probed: Int,
        seedPath: Path?,
        records: List<SweptRecord>,
        byStatus: Map<String, Int>,
        high: List<SweptRecord>,
        normalFailures: List<SweptRecord>,
        sourceMap: SourceMap,
    ): String {
        val sb = StringBuilder()
        sb.append("# vmdbg probe summary\n\n")
        sb.append("> 隔离批跑：每函数调用前还原基线快照并复位进程内瞬态；fake 实参为零值/空串。\n")
        sb.append("> 高信号 = message 命中宿主能力缺口模式；其余失败多为状态前置/噪声，需人工归类。\n\n")
        sb.append("- 清单（metadata.functions）: $allSize\n")
        sb.append("- 跳过事件/合成入口: $skippedEvent\n")
        sb.append("- 本次探测: $probed\n")
        sb.append("- 基线快照: ").append(seedPath?.toString() ?: "(装配后会话)").append("\n\n")
        sb.append("## 状态计数\n\n| 状态 | 条数 |\n|---|---|\n")
        for ((s, c) in byStatus) sb.append("| $s | $c |\n")
        sb.append("\n## 宿主能力缺口（高信号，${high.size} 条）\n\n")
        if (high.isEmpty()) {
            sb.append("- （无）\n")
        } else {
            sb.append("| 函数 | 状态/异常 | 失败位置 | message |\n|---|---|---|---|\n")
            for (r in high) {
                val loc = if (r.pc >= 0) sourceMap.at(r.pc) else null
                val where = "${loc?.file ?: r.file}:${loc?.line1 ?: r.line} (pc=${r.pc})"
                sb.append("| ${r.fn} | ${r.status}/${r.cls} | $where | ").append(r.msg.replace("|", "\\|").take(180)).append(" |\n")
            }
        }
        sb.append("\n## 其他失败指纹 TOP（非高信号，${normalFailures.size} 条）\n\n")
        val clusters = normalFailures
            .groupBy { Ledger.fingerprint(it.cls, it.fn, it.line, it.pc, it.msg) }
            .entries.sortedWith(compareByDescending<Map.Entry<String, List<SweptRecord>>> { it.value.size }.thenBy { it.key })
            .take(40)
        if (clusters.isEmpty()) {
            sb.append("- （无）\n")
        } else {
            sb.append("| 次数 | 状态 | 异常类 | 样例函数 | 行/pc | message(归一化) |\n|---|---|---|---|---|---|\n")
            for ((_, group) in clusters) {
                val h = group.first()
                sb.append("| ${group.size} | ${h.status} | ${h.cls} | ${h.fn} | ${h.line}/${h.pc} | ")
                    .append(Ledger.normalizeMessage(h.msg).replace("|", "\\|").take(120)).append(" |\n")
            }
        }
        return sb.toString()
    }

    /**
     * 完整基线内存快照的补充面：引擎存档只保存 `isSavedata` 变量，**普通 `#DIM` 全局用户
     * 变量与未标 SAVEDATA 的系统全局数组不在存盘格式里**。probe 若只靠 [SnapShots.restore]，
     * 前序函数写过的这类全局量会污染后序函数（MiniCorpus 的 GLOBAL_TOTAL 隔离用例即此）。
     * 这里用公开读写单点把「非存档全局变量」按值抄一份，restore 时原样写回。
     */
    private class ProbeMemorySnapshot(
        private val intSlots: List<IntSlot>,
        private val strSlots: List<StrSlot>,
        private val floatSlots: List<FloatSlot>,
    ) {
        private class IntSlot(val name: String, val indices: List<LongArray>, val values: LongArray)
        private class StrSlot(val name: String, val indices: List<LongArray>, val values: Array<String>)
        private class FloatSlot(val name: String, val indices: List<LongArray>, val values: DoubleArray)

        fun restore(store: VariableStore) {
            for (s in intSlots) for (i in s.indices.indices) store.writeInt(s.name, s.indices[i], s.values[i])
            for (s in strSlots) for (i in s.indices.indices) store.writeStr(s.name, s.indices[i], s.values[i])
            for (s in floatSlots) for (i in s.indices.indices) store.writeFloat(s.name, s.indices[i], s.values[i])
        }

        companion object {
            private const val MAX_ELEMS = 200_000

            fun capture(store: VariableStore): ProbeMemorySnapshot {
                val ints = ArrayList<IntSlot>()
                val strs = ArrayList<StrSlot>()
                val floats = ArrayList<FloatSlot>()
                // 1) 全部全局用户变量（含非 SAVEDATA；REF/常量/角色数据跳过）
                for (uv in store.allUserVars()) {
                    if (uv.spec.isRef || uv.spec.isConst || uv.def.isCharacterData) continue
                    val indices = indicesOf(uv.def.dims) ?: continue
                    when (uv.def.type) {
                        VarType.INT -> runCatching {
                            LongArray(indices.size) { store.readInt(uv.def.name, indices[it]) }
                        }.getOrNull()?.let { ints += IntSlot(uv.def.name, indices, it) }
                        VarType.STR -> runCatching {
                            Array(indices.size) { store.readStr(uv.def.name, indices[it]) }
                        }.getOrNull()?.let { strs += StrSlot(uv.def.name, indices, it) }
                        VarType.FLOAT -> runCatching {
                            DoubleArray(indices.size) { store.readFloat(uv.def.name, indices[it]) }
                        }.getOrNull()?.let { floats += FloatSlot(uv.def.name, indices, it) }
                    }
                }
                // 2) 未标 SAVEDATA 的系统全局数组/标量（存档链同样不覆盖）
                for (def in store.registry.all()) {
                    if (def.isSavedata || def.isConst || def.isCharacterData) continue
                    val storage = def.storage
                    if (storage != Storage.G_INT1 && storage != Storage.G_INT2 && storage != Storage.G_INT3 &&
                        storage != Storage.G_STR1 && storage != Storage.G_STR0
                    ) continue
                    val indices = indicesOf(def.dims) ?: continue
                    if (storage == Storage.G_STR1 || storage == Storage.G_STR0) {
                        runCatching {
                            Array(indices.size) { store.readStr(def.name, indices[it]) }
                        }.getOrNull()?.let { strs += StrSlot(def.name, indices, it) }
                    } else {
                        runCatching {
                            LongArray(indices.size) { store.readInt(def.name, indices[it]) }
                        }.getOrNull()?.let { ints += IntSlot(def.name, indices, it) }
                    }
                }
                return ProbeMemorySnapshot(ints, strs, floats)
            }

            private fun indicesOf(dims: IntArray): List<LongArray>? {
                if (dims.isEmpty()) return listOf(LongArray(0))
                var total = 1L
                for (d in dims) {
                    if (d <= 0) return null
                    total *= d
                    if (total > MAX_ELEMS) return null
                }
                val out = ArrayList<LongArray>(total.toInt())
                val cur = LongArray(dims.size)
                fun rec(pos: Int) {
                    if (pos == dims.size) {
                        out.add(cur.copyOf())
                        return
                    }
                    for (i in 0 until dims[pos]) {
                        cur[pos] = i.toLong()
                        rec(pos + 1)
                    }
                }
                rec(0)
                return out
            }
        }
    }

    private data class Shard(val i: Int, val n: Int)

    private fun parseShard(raw: String): Shard {
        val parts = raw.split('/')
        val i = parts.getOrNull(0)?.trim()?.toIntOrNull() ?: throw CliError("--shard 形如 i/n: $raw")
        val n = parts.getOrNull(1)?.trim()?.toIntOrNull() ?: throw CliError("--shard 形如 i/n: $raw")
        if (n <= 0 || i !in 0 until n) throw CliError("--shard 越界（要求 0 <= i < n）: $raw")
        return Shard(i, n)
    }
}
