package com.eratw.port.core.debug

import com.eratw.port.core.code.Program
import com.eratw.port.core.loader.BootMetadata
import java.util.Locale

/** 反查未命中的共享空数组（不分配）。 */
private val EMPTY_PCS = IntArray(0)

/** 「该函数没有真实文件归属」的槽位值（不进反查表）。 */
private const val NO_FILE_INDEX = -1

/** 反向索引两张表的初始容量（避免小成品上反复扩容）。 */
private const val INITIAL_INDEX_CAPACITY = 1024

/** 反向索引键的打包：高 [KEY_FILE_SHIFT] 位放文件下标，低位放 0 基行号。 */
private const val KEY_FILE_SHIFT = 32

/** 低位掩码（行号区间；`0xFFFF_FFFFL` = 低 32 位全 1）。 */
private const val KEY_LINE_MASK = 0xFFFF_FFFFL

/** 文件下标 + 行号 → 反向索引键（高位文件、低位行）。 */
private fun packKey(fileIdx: Int, line: Int): Long =
    (fileIdx.toLong() shl KEY_FILE_SHIFT) or (line.toLong() and KEY_LINE_MASK)

/** `./` 或 `.\` 前缀（`SourceMap.normalizeFileKey` 的剥除判据）。 */
private fun hasDotSlashPrefix(s: String): Boolean {
    if (s.length < 2 || s[0] != '.') return false
    return s[1] == '/' || s[1] == '\\'
}

/** 单一函数槽（原序下标 + 解析后的 position）。 */
internal class FnSlot(
    val funcIndex: Int,
    val name: String,
    val entryPc: Int,
    val position: ParsedPosition,
)

/**
 * pc → 源码位置（`文件:行:函数`）的**纯函数层**（MODERN-R4-C；DEBUG-API v1 第 4 项起
 * 从 `tools/vmdbg` 提升到本包，CLI 与 Kojo/宿主共用同一份实现）。
 *
 * ## 为什么是「拼」而不是「读」
 *
 * 产物里三块事实各有各的粒度，没有任何一块直接给出「pc → 文件:行:函数」：
 *
 * | 事实 | 粒度 | 来源 |
 * |---|---|---|
 * | 函数名 + `entryPc` | 函数级区间起点 | 容器段 4（`Program.functions`） |
 * | 逐 pc 行号（0 基，`-1` = 未知） | 指令级行号 | 容器段 6 → `Program.lineOf` |
 * | 逐函数 `position`（`相对路径:行号` / 合成标记） | 函数级文件归属 | `program.meta`（`BootMetadata.functions`） |
 *
 * 段 6 的 `fileTableCount` 恒 0，所以「指令 → 文件」必须**两跳**：pc → 函数区间（本类按
 * `entryPc` 原序推导）→ 该函数的 `position` 里的文件列。
 *
 * ## 区间推导口径
 *
 * - 函数下标 = [Program.functions] 的**原序**（= `_CALL` 的 a 操作数）。
 * - 区间 = `[entryPc_i, entryPc_{i+1})`，最后一个函数到 `instructionCount`。
 * - **原序不是 entryPc 递增时**（P6）：不改写 `funcIndex`（输出仍用原下标），只把区间表
 *   按 `entryPc` 升序重建（同值按原序稳定），并把「非递增处数」照实计入
 *   [AuditReport.funcNonIncreasingEntry]。
 * - 该口径下区间**无缝**：`end_i = start_{i+1}`，所以「落在间隙」只可能是**头部**
 *   （`pc < min entryPc`）或**尾部**；本类对二者都报 `owned=false`，不猜。
 *
 * ## 行号两列的口径（钉死）
 *
 * - [SourceLocation.line0] = `Program.lineOf(pc)` **原值**（0 基；`-1` = 未知）
 * - [SourceLocation.line1] = `line0 + 1`（`line0 < 0` 时**原样**，不做 0 基换算）
 *
 * ## 内部划分
 *
 * 三个查询面各自成类，互不共享可变状态（都只读装配期定下的表）：
 * [PcTable]（pc → 位置 / pc 面审计）、[FnTable]（函数面：摘要 / 名字 / 审计）、
 * [LineIndex]（位置 → pc 反查，惰性建表）。本类只做对外门面 + 装配。
 */
class SourceMap private constructor(
    /** 指令条数（= `Program.instructionCount`；pc 合法域 = `[0, instructionCount)`）。 */
    val instructionCount: Int,
    /** 原序函数槽（下标 = 函数下标）。 */
    private val slots: List<FnSlot>,
    /** 区间表：按 `entryPc` 升序（同值按原序），相邻区间首尾相接。 */
    private val spans: List<PcSpan>,
    /** 原下标 → 区间（P6 的原序乱序也照样能按原下标取回）。 */
    private val spanOfIndex: Array<PcSpan?>,
    /** 逐 pc 行号（0 基，`-1` = 未知）；装配期从 [Program.lineOf] 绑一次。 */
    private val lineOf: (Int) -> Int,
) {
    private val pcTable = PcTable(instructionCount, spans, slots, lineOf)

    private val fnTable = FnTable(slots, spanOfIndex, lineOf)

    private val lineIndex = LineIndex(spans, slots, lineOf)

    /** 函数条数（= `Program.functions.size`）。 */
    val functionCount: Int get() = slots.size

    /** 真实文件列去重后的数量（合成标记与不可拆不计；与 [AuditReport.distinctFiles] 同口径）。 */
    val distinctFiles: Int by lazy(LazyThreadSafetyMode.NONE) { fnTable.distinctFileCount() }

    /** 原序下标 → 函数名（审计/摘要用；越界返回 null）。 */
    fun functionName(funcIndex: Int): String? = fnTable.functionName(funcIndex)

    /**
     * 单 pc 归属。pc 越界（`< 0` 或 `>= instructionCount`）按「无归属」返回 —— 越界判定是
     * CLI 的活（退出码 2），本层不抛。
     */
    fun at(pc: Int): SourceLocation = pcTable.at(pc)

    /**
     * 按名字查函数原下标（IGNORE CASE 全等，口径 = `Config.StrComper = OrdinalIgnoreCase`；
     * 不做 glob、不做前缀）。重名返回**首个**原下标（Program 函数名本就唯一）。找不到返回 null。
     */
    fun findFunction(name: String): Int? = fnTable.findFunction(name)

    /**
     * 反查：**该文件该行**有哪些可执行 pc（升序）。
     *
     * [file] 按 [normalizeFileKey] 归一后比较（分隔符统一 `/`、大小写不敏感，口径 =
     * `Config.StrComper` 的 OrdinalIgnoreCase）；[line] 是 **0 基**行号（= [SourceLocation.line0]）。
     * 查不到返回空数组 —— 「这一行没有可执行代码」是正常读数，不是错误。
     *
     * 与 [at] 的分工：[at] 是「pc → 位置」，本条是「位置 → pc」；两者共用同一张区间表。
     */
    fun pcsAt(file: String, line: Int): IntArray = lineIndex.pcsAt(file, line)

    /** 函数区间摘要（[funcIndex] = 原下标；越界返回 null）。 */
    fun summarize(funcIndex: Int): FuncSummary? = fnTable.summarize(funcIndex)

    /**
     * 全量完备性审计：遍历 `[0, instructionCount)` 每个 pc，汇总七计数（另加三个诊断计数）。
     *
     * 计数口径（逐条写死，避免「读数相同、含义不同」）：
     * - `pcTotal` = `instructionCount`
     * - `pcUnowned` = 无归属 pc 数（头部/尾部空隙 + 区间为空）
     * - `funcNoPosition` = `position` 缺失 / 空串 / 不可拆的函数数
     * - `funcSyntheticPosition` = `position` 以 `·` 开头的函数数（P2，不当真实文件）
     * - `funcNonIncreasingEntry` = 原序里 `entryPc_i <= entryPc_{i-1}` 的位置数（P6；只报不修）
     * - `distinctFiles` = **真实文件**（P1 拆出的文件列）去重数；合成标记与不可拆不计
     * - `linesUnknown` = `lineOf(pc) == -1` 的 pc 数（分母 = `pcTotal`，含 unowned）
     */
    fun audit(): AuditReport = AuditReport(
        pc = pcTable.auditPc(),
        fn = fnTable.auditFunctions(),
        distinctFiles = distinctFiles,
        linesUnknown = pcTable.countUnknownLines(),
    )

    companion object {

        /**
         * `position` 的合成标记前缀：erbcc 给「合成事件入口」写的占位
         * （`·event-entry·`），不当真实文件。
         */
        const val SYNTHETIC_PREFIX = "·"

        /**
         * 文件列归一：去首尾空白、反复剥 `./` 前缀、分隔符统一 `/`、转小写。
         *
         * 为什么必须归一：同一文件在 `position` 里可能写成 `ERB/foo.ERB`、`.\ERB\foo.erb`，
         * 而宿主画断点槽用的路径来自自己的文件树 —— 不做归一的话 [pcsAt] 会「查不到」而
         * 被当成「这行没有代码」。大小写口径 = `Config.StrComper`（OrdinalIgnoreCase），
         * 这里用小写表近似同一比较（不用默认 Locale：土耳其语环境会把 I 折成 ı）。
         */
        fun normalizeFileKey(path: String): String {
            var s = path.trim()
            while (hasDotSlashPrefix(s)) s = s.substring(2)
            s = s.replace('\\', '/')
            return s.lowercase(Locale.ROOT)
        }

        /** 正式入口：`Program`（函数表 + 逐 pc 行号）+ `BootMetadata`（逐函数 position）。 */
        fun of(program: Program, metadata: BootMetadata): SourceMap {
            // 侧车按 FuncMeta.index 归位（不是列表序）：事件成员的 index 就是 Program 函数下标。
            // 同一 index 多条时**后写者生效** —— 与 FunctionTable 的 byIndex 装配同口径。
            val posByIndex = HashMap<Int, String>(metadata.functions.size * 2)
            for (m in metadata.functions) posByIndex[m.index] = m.position
            val fns = program.functions
            val names = ArrayList<String>(fns.size)
            val entries = ArrayList<Int>(fns.size)
            val positions = ArrayList<String?>(fns.size)
            for (i in fns.indices) {
                names += fns[i].name
                entries += fns[i].entryPc
                positions += posByIndex[i]
            }
            return build(names, entries, program.instructionCount, positions) { program.lineOf(it) }
        }

        /**
         * 内存构造（单测/夹具用；与 [of] 走**同一条**装配逻辑，不另立一套判据）。
         *
         * 四个列表等长，下标即函数原下标；`positions[i]` 为 null = 该函数侧车无记录。
         */
        fun build(
            functionNames: List<String>,
            entryPcs: List<Int>,
            instructionCount: Int,
            positions: List<String?>,
            lineOf: (Int) -> Int,
        ): SourceMap {
            require(functionNames.size == entryPcs.size) { "函数名/entryPc 长度不一致" }
            require(functionNames.size == positions.size) { "函数名/position 长度不一致" }
            require(instructionCount >= 0) { "instructionCount 不得为负: $instructionCount" }
            val slots = ArrayList<FnSlot>(functionNames.size)
            for (i in functionNames.indices) {
                slots += FnSlot(i, functionNames[i], entryPcs[i], parsePosition(positions[i]))
            }
            // 排序只影响区间表；funcIndex 仍用原下标（P6：不静默排序掩盖读数）。
            val sorted = slots.sortedBy { it.entryPc }
            val spans = ArrayList<PcSpan>(sorted.size)
            val spanOfIndex = arrayOfNulls<PcSpan>(slots.size)
            for (k in sorted.indices) {
                val s = sorted[k]
                val start = s.entryPc
                val rawEnd = if (k + 1 < sorted.size) sorted[k + 1].entryPc else instructionCount
                val end = if (rawEnd < start) start else rawEnd
                val span = PcSpan(start, end, s.funcIndex)
                spans += span
                spanOfIndex[s.funcIndex] = span
            }
            return SourceMap(instructionCount, slots, spans, spanOfIndex, lineOf)
        }

        /**
         * `position` 拆分（P1/P2/P3）。
         *
         * - null / 空串 ⇒ [PositionKind.NONE]
         * - 以 `·` 开头 ⇒ [PositionKind.SYNTHETIC]（`file` = 原文，不许当真实文件）
         * - 取**最后一个**冒号作分隔；冒号前非空、冒号后是十进制数字 ⇒ [PositionKind.FILE_LINE]
         * - 其余（无冒号、冒号在 0 位、冒号后非数字或溢出）⇒ [PositionKind.UNSPLITTABLE]
         */
        fun parsePosition(raw: String?): ParsedPosition = when {
            raw == null || raw.isEmpty() -> ParsedPosition(null, -1, PositionKind.NONE)
            raw.startsWith(SYNTHETIC_PREFIX) -> ParsedPosition(raw, -1, PositionKind.SYNTHETIC)
            else -> splitFileLine(raw)
        }

        /** `文件:行号` 的真拆分（最后一个是 trail 的冒号；行号必须整段十进制）。 */
        private fun splitFileLine(raw: String): ParsedPosition {
            val cut = raw.lastIndexOf(':')
            val digits = if (cut in 1 until raw.length - 1) raw.substring(cut + 1) else ""
            val line = if (digits.isNotEmpty() && digits.all { it in '0'..'9' }) digits.toIntOrNull() else null
            return if (line == null) {
                ParsedPosition(null, -1, PositionKind.UNSPLITTABLE)
            } else {
                ParsedPosition(raw.substring(0, cut), line, PositionKind.FILE_LINE)
            }
        }

        /**
         * 绝对路径判据（只用于输出面掩码；meta 的 position 理应是相对路径）。
         *
         * 两条：`/` 或 `\` 开头；第二字符为冒号（盘符 `X:` 与 `file:`/`http:` 同判据）。
         */
        fun isAbsolutePath(p: String): Boolean {
            if (p.startsWith("/") || p.startsWith("\\")) return true
            return p.length >= 2 && p[1] == ':' && p[0].isLetter()
        }
    }
}

/**
 * pc → 位置查询 + pc 面审计。
 *
 * 区间表已按 `start` 升序首尾相接，「归属」= 落在某个 `[start, end)` 里；头部空隙与
 * 空区间都不归属（`owned=false`），不猜第一个函数。
 */
internal class PcTable(
    private val instructionCount: Int,
    private val spans: List<PcSpan>,
    private val slots: List<FnSlot>,
    private val lineOf: (Int) -> Int,
) {
    fun at(pc: Int): SourceLocation {
        val slot = if (pc in 0 until instructionCount) spanAt(pc)?.funcIndex?.let { slots.getOrNull(it) } else null
        return if (slot == null) SourceLocation.unowned(pc) else locate(pc, slot)
    }

    /** 区间查找（头部空隙返回 null；尾部/空区间靠 `pc < end` 挡住）。 */
    fun spanAt(pc: Int): PcSpan? {
        val n = spans.size
        var found: PcSpan? = null
        if (n > 0 && pc >= spans[0].start) {
            var lo = 0
            var hi = n - 1
            while (lo < hi) {
                val mid = (lo + hi + 1) ushr 1
                if (spans[mid].start <= pc) lo = mid else hi = mid - 1
            }
            val s = spans[lo]
            if (pc < s.end) found = s
        }
        return found
    }

    /** pc 面的三计数（一次性顺序扫；区间已按 start 升序首尾相接）。 */
    fun auditPc(): PcAudit {
        var unowned = 0
        var synthetic = 0
        var k = 0
        for (pc in 0 until instructionCount) {
            while (k + 1 < spans.size && pc >= spans[k + 1].start) k++
            if (!owns(pc, k)) unowned++ else if (isSyntheticPc(k)) synthetic++
        }
        return PcAudit(total = instructionCount, unowned = unowned, synthetic = synthetic)
    }

    /** `lineOf(pc) < 0` 的 pc 数（分母 = `pcTotal`）。 */
    fun countUnknownLines(): Int {
        var unknown = 0
        for (pc in 0 until instructionCount) if (lineOf(pc) < 0) unknown++
        return unknown
    }

    /** 归属判定（与 [spanAt] 同一口径：头部空隙/尾部/空区间都不算归属）。 */
    private fun owns(pc: Int, k: Int): Boolean {
        if (spans.isEmpty() || pc < spans[0].start) return false
        return pc < spans[k].end
    }

    /** 第 k 个区间归属的函数是否挂合成标记 position（P2 规模读数）。 */
    private fun isSyntheticPc(k: Int): Boolean =
        slots.getOrNull(spans[k].funcIndex)?.position?.kind == PositionKind.SYNTHETIC

    private fun locate(pc: Int, slot: FnSlot): SourceLocation = SourceLocation(
        pc = pc,
        funcName = slot.name,
        funcIndex = slot.funcIndex,
        file = slot.position.file,
        line0 = lineOf(pc),
        positionKind = slot.position.kind,
    )
}

/** 函数面：摘要、名字查找、函数面审计、文件去重计数。 */
internal class FnTable(
    private val slots: List<FnSlot>,
    private val spanOfIndex: Array<PcSpan?>,
    private val lineOf: (Int) -> Int,
) {
    fun functionName(funcIndex: Int): String? = slots.getOrNull(funcIndex)?.name

    /**
     * 大写名 → 首个原下标（首次 [findFunction] 惰性建表，之后 O(1)）。
     *
     * 口径不变：`IGNORE CASE` 全等（`Config.StrComper` 的 OrdinalIgnoreCase），重名取首个
     * 原下标。表只读装配期数据，与 [slots] 同生命周期。
     */
    private val byUpperName: Map<String, Int> by lazy {
        val out = HashMap<String, Int>(slots.size * 2)
        for (s in slots) out.putIfAbsent(s.name.uppercase(Locale.ROOT), s.funcIndex)
        out
    }

    fun findFunction(name: String): Int? = byUpperName[name.uppercase(Locale.ROOT)]

    fun summarize(funcIndex: Int): FuncSummary? {
        val slot = slots.getOrNull(funcIndex)
        val span = spanOfIndex.getOrNull(funcIndex)
        return if (slot == null || span == null) null else summaryOf(slot, span)
    }

    /** 真实文件去重数（合成标记与不可拆不计）。 */
    fun distinctFileCount(): Int {
        val set = HashSet<String>()
        for (s in slots) {
            val f = s.position.file
            if (s.position.kind == PositionKind.FILE_LINE && f != null) set.add(SourceMap.normalizeFileKey(f))
        }
        return set.size
    }

    /** 函数面计数（position 三态 + 原序递增性 + 绝对路径脏数据）。 */
    fun auditFunctions(): FuncAudit {
        var noPosition = 0
        var synthetic = 0
        var absFiles = 0
        for (s in slots) {
            when {
                s.position.kind == PositionKind.SYNTHETIC -> synthetic++
                s.position.kind != PositionKind.FILE_LINE -> noPosition++
                isAbsFile(s.position) -> absFiles++
            }
        }
        var nonIncreasing = 0
        for (i in 1 until slots.size) {
            if (slots[i].entryPc <= slots[i - 1].entryPc) nonIncreasing++
        }
        return FuncAudit(
            total = slots.size,
            noPosition = noPosition,
            syntheticPosition = synthetic,
            nonIncreasingEntry = nonIncreasing,
            absoluteFile = absFiles,
        )
    }

    private fun isAbsFile(position: ParsedPosition): Boolean =
        position.file?.let { SourceMap.isAbsolutePath(it) } == true

    /** [summarize] 的真正计算（区间行号范围 + 未知计数）。 */
    private fun summaryOf(slot: FnSlot, span: PcSpan): FuncSummary {
        var lo = Int.MAX_VALUE
        var hi = Int.MIN_VALUE
        var unknown = 0
        for (pc in span.start until span.end) {
            val line = lineOf(pc)
            if (line < 0) {
                unknown++
            } else {
                if (line < lo) lo = line
                if (line > hi) hi = line
            }
        }
        // 区间内一条有行号的指令都没有（含空区间）⇒ 范围全报 -1，不拿 0 冒充。
        val hasLine = lo != Int.MAX_VALUE
        return FuncSummary(
            funcIndex = slot.funcIndex,
            name = slot.name,
            span = span,
            position = slot.position,
            lines = LineRange(
                min0 = if (hasLine) lo else -1,
                max0 = if (hasLine) hi else -1,
                unknown = unknown,
            ),
        )
    }
}

/**
 * 位置 → pc 反查（`pcsAt`），含惰性反向索引。
 *
 * 「某文件某行有哪些 pc」在编辑器画断点槽时要按行问，逐行全扫是 O(指令数 × 行数)。
 * 本类在**第一次** [pcsAt] 时惰性建一张 `(文件下标 shl 32 | line0) → pc 数组` 的表
 * （单个 IntArray 背衬，不持有字符串键）；不建表时零额外内存。建表与读取都按
 * **单线程**使用（宿主 UI 线程 / CLI 主线程各持一份），不加锁。
 */
internal class LineIndex(
    private val spans: List<PcSpan>,
    private val slots: List<FnSlot>,
    private val lineOf: (Int) -> Int,
) {
    private var reverseIndex: HashMap<Long, IntArray>? = null

    /** 反向索引用的文件键表（归一化后的小写相对路径），下标参与 [reverseIndex] 打包。 */
    private var fileKeys: List<String>? = null

    /** 归一化文件键 → 下标（首次反查时与 [fileKeys] 一起建；避免每次查询线性找文件）。 */
    private var fileIndexMap: HashMap<String, Int>? = null

    fun pcsAt(file: String, line: Int): IntArray {
        if (line < 0 || slots.isEmpty()) return EMPTY_PCS
        val keys = fileKeys ?: buildFileKeys().also { fileKeys = it }
        val fileIdx = fileIndexOf(keys, SourceMap.normalizeFileKey(file))
        val index = if (fileIdx < 0) null else reverseIndex ?: buildReverseIndex(keys).also { reverseIndex = it }
        val hit = if (index == null) null else index[packKey(fileIdx, line)]
        // 拷一份再出门：反查表是缓存，宿主一旦就地排序/改写就会把之后每次查询都污染掉。
        return hit?.copyOf() ?: EMPTY_PCS
    }

    private fun fileIndexOf(keys: List<String>, key: String): Int =
        (fileIndexMap ?: buildFileIndexMap(keys).also { fileIndexMap = it })[key] ?: -1

    private fun buildFileIndexMap(keys: List<String>): HashMap<String, Int> {
        val out = HashMap<String, Int>(keys.size * 2)
        for (i in keys.indices) out[keys[i]] = i
        return out
    }

    /** 展开出全部真实文件键（首次出现序，归一化后的小写相对路径）。 */
    private fun buildFileKeys(): List<String> =
        slots.filter { it.position.kind == PositionKind.FILE_LINE }
            .mapNotNull { it.position.file?.let { f -> SourceMap.normalizeFileKey(f) } }
            .distinct()

    /** 两趟建反向索引（先数再填），单个 IntArray 背衬，避免为每行造一个 List。 */
    private fun buildReverseIndex(keys: List<String>): HashMap<Long, IntArray> {
        val keyOfSlot = slotFileIndexes(keys)
        val counts = HashMap<Long, Int>(INITIAL_INDEX_CAPACITY)
        forEachOwnedPc(keyOfSlot) { key, _ -> counts[key] = (counts[key] ?: 0) + 1 }
        val out = HashMap<Long, IntArray>(counts.size + INITIAL_INDEX_CAPACITY)
        for ((key, size) in counts) out[key] = IntArray(size)
        val fill = HashMap<Long, Int>(counts.size + INITIAL_INDEX_CAPACITY)
        forEachOwnedPc(keyOfSlot) { key, pc ->
            val arr = out.getValue(key)
            val at = fill[key] ?: 0
            arr[at] = pc
            fill[key] = at + 1
        }
        return out
    }

    /** 逐槽的「文件下标」表（-1 = 该函数不是真实文件归属 ⇒ 不进反查）。 */
    private fun slotFileIndexes(keys: List<String>): IntArray {
        val index = fileIndexMap ?: buildFileIndexMap(keys).also { fileIndexMap = it }
        val keyOfSlot = IntArray(slots.size) { NO_FILE_INDEX }
        for (i in slots.indices) {
            val s = slots[i]
            val f = s.position.file
            if (s.position.kind == PositionKind.FILE_LINE && f != null) {
                keyOfSlot[i] = index[SourceMap.normalizeFileKey(f)] ?: NO_FILE_INDEX
            }
        }
        return keyOfSlot
    }

    /** 遍历所有「有真实文件 + 有行号」的 pc（两趟建索引共用同一条过滤口径）。 */
    private inline fun forEachOwnedPc(keyOfSlot: IntArray, action: (key: Long, pc: Int) -> Unit) {
        for (span in spans) {
            val fileIdx = keyOfSlot[span.funcIndex]
            if (fileIdx < 0) continue
            for (pc in span.start until span.end) {
                val line = lineOf(pc)
                if (line >= 0) action(packKey(fileIdx, line), pc)
            }
        }
    }
}

/** `position` 的可拆三态 + 缺失（P1/P2/P3 的机器可断言形态）。 */
enum class PositionKind {
    /** 侧车没有该函数的 position（或空串）。 */
    NONE,

    /** 有 position，但不是 `文件:行号` 形（无冒号 / 冒号位置非法 / 行号非十进制）。 */
    UNSPLITTABLE,

    /** 合成标记（`·` 开头，如 `·event-entry·`），`file` 是标记原文而非真实文件。 */
    SYNTHETIC,

    /** 正常拆分：`file` = 冒号前全部，[ParsedPosition.startLine] = 声明行（1 基）。 */
    FILE_LINE,
}

/** 一条 position 的拆分结果。 */
class ParsedPosition(
    /** P1 的文件列 / P2 的标记原文；P3 与缺失为 null。 */
    val file: String?,
    /** 声明行（1 基；P2/P3/缺失为 -1）。 */
    val startLine: Int,
    val kind: PositionKind,
)

/**
 * 单 pc 的归属结果。
 *
 * 无归属（P4）时 [funcName] / [file] 为 null、[funcIndex] 为 -1、[line0] / [line1] 为 -1，
 * [owned] 为 false —— 不猜、不回落成「第一个函数」。
 */
class SourceLocation(
    val pc: Int,
    val funcName: String?,
    val funcIndex: Int,
    val file: String?,
    /** `Program.lineOf(pc)` 原值（0 基；-1 = 未知）。 */
    val line0: Int,
    val positionKind: PositionKind,
) {
    /** 是否归属到某个函数（= [funcIndex] 有效；无归属时 -1）。 */
    val owned: Boolean get() = funcIndex >= 0

    /** `line0 + 1`；`line0 < 0` 时原样（0 基/1 基两列永不同步走偏）。 */
    val line1: Int get() = if (line0 < 0) line0 else line0 + 1

    /** P2：该 pc 归属的函数 position 是合成标记（`file` 不是真实文件）。 */
    val synthetic: Boolean get() = positionKind == PositionKind.SYNTHETIC

    /** P3：归属到了函数，但它的 position 不可拆（`file` 为 null）。 */
    val positionUnsplittable: Boolean get() = positionKind == PositionKind.UNSPLITTABLE ||
        positionKind == PositionKind.NONE

    companion object {
        /** 无归属形态（P4）。 */
        fun unowned(pc: Int): SourceLocation = SourceLocation(
            pc = pc,
            funcName = null,
            funcIndex = -1,
            file = null,
            line0 = -1,
            positionKind = PositionKind.NONE,
        )
    }
}

/** 一段连续指令区间 `[start, end)` 及其归属函数（P6 乱序后按 `entryPc` 排序得到）。 */
class PcSpan(val start: Int, val end: Int, val funcIndex: Int)

/** 区间行号读数：`[min0, max0]`（0 基；全未知时均 -1）与 `-1` 的条数。 */
class LineRange(val min0: Int, val max0: Int, val unknown: Int)

/** 函数区间摘要（`srcmap --func` 的数据面）。 */
class FuncSummary(
    val funcIndex: Int,
    val name: String,
    /** 实际区间 `[start, end)`（P6 乱序后按 `entryPc` 排序得到）。 */
    val span: PcSpan,
    /** 该函数的 position（文件/声明行/三态）。 */
    val position: ParsedPosition,
    /** 区间行号读数。 */
    val lines: LineRange,
) {
    /** 区间内 `lineOf` 最小值（全未知时为 -1）。 */
    val line0Min: Int get() = lines.min0

    /** 区间内 `lineOf` 最大值（全未知时为 -1）。 */
    val line0Max: Int get() = lines.max0

    /** 区间内 `lineOf(pc) == -1` 的条数。 */
    val linesUnknown: Int get() = lines.unknown

    /** 容器里的区间起点（= [PcSpan.start]；P6 的乱序不改写它）。 */
    val entryPc: Int get() = span.start

    val start: Int get() = span.start

    val end: Int get() = span.end

    val file: String? get() = position.file

    /** position 的声明行（1 基；合成/缺失为 -1）。 */
    val positionLine: Int get() = position.startLine

    val positionKind: PositionKind get() = position.kind

    /** 区间指令数（= `end - start`；空区间为 0）。 */
    val instrCount: Int get() = end - start

    /** `line0Max + 1`（全未知时 -1），与 [SourceLocation.line1] 同口径。 */
    val line1Max: Int get() = if (line0Max < 0) line0Max else line0Max + 1

    /** `line0Min + 1`（全未知时 -1）。 */
    val line1Min: Int get() = if (line0Min < 0) line0Min else line0Min + 1

    val synthetic: Boolean get() = positionKind == PositionKind.SYNTHETIC
}

/** pc 面审计三计数。 */
class PcAudit(val total: Int, val unowned: Int, val synthetic: Int)

/** 函数面审计五计数。 */
class FuncAudit(
    val total: Int,
    val noPosition: Int,
    val syntheticPosition: Int,
    val nonIncreasingEntry: Int,
    val absoluteFile: Int,
)

/** `srcmap --audit` 的七计数（+ 三个诊断计数）。 */
class AuditReport(
    /** pc 面三计数（总数 / 无归属 / 归属合成标记）。 */
    val pc: PcAudit,
    /** 函数面五计数。 */
    val fn: FuncAudit,
    /** 真实文件去重数（合成标记与不可拆不计）。 */
    val distinctFiles: Int,
    /** `lineOf(pc) == -1` 的 pc 数（分母 = [PcAudit.total]）。 */
    val linesUnknown: Int,
) {
    val pcTotal: Int get() = pc.total

    val pcUnowned: Int get() = pc.unowned

    /** 归属到合成标记函数的 pc 数（P2 的规模读数）。 */
    val pcSynthetic: Int get() = pc.synthetic

    val funcTotal: Int get() = fn.total

    val funcNoPosition: Int get() = fn.noPosition

    val funcSyntheticPosition: Int get() = fn.syntheticPosition

    val funcNonIncreasingEntry: Int get() = fn.nonIncreasingEntry

    /** position 的文件列是绝对路径的函数数（正常产物恒 0；非 0 说明侧车有脏数据）。 */
    val funcAbsoluteFile: Int get() = fn.absoluteFile
}
