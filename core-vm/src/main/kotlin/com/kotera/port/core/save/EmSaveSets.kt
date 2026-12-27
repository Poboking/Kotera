package com.kotera.port.core.save

import com.kotera.port.core.data.text.DetectedTextDecoder
import com.kotera.port.core.fn.EmDataNames
import com.kotera.port.core.proc.defaultFileSystemPort
import com.kotera.port.spi.FileSystemPort
import com.kotera.port.spi.PortIoException

/**
 * 存档扩展段（Map/Xml/DT）的**名字表**：`VarExt*.csv` 的九条指令按存档种类分组。
 *
 * 原版把九个 `HashSet` 放在 `ConstantData`（`ConstantData.cs:132-156`，实读：`:132` GlobalSaveMaps、
 * `:135` SaveMaps、`:138` GlobalSaveXmls、`:141` SaveXmls、`:144` GlobalSaveDTs、`:147` SaveDTs、
 * `:150/153/156` StaticMaps/StaticXmls/StaticDTs），由
 * `loadGlobalVarExSetting` 从 **`Directory.GetFiles(csvPath, "VarExt*.csv", AllDirectories)`**
 * 逐行读入（`:1309-1408`）：
 * - `SAVE_MAPS` / `SAVE_XMLS` / `SAVE_DTS` → 普通存档（`VariableData.cs:3936-3959`）；
 * - `GLOBAL_MAPS` / `GLOBAL_XMLS` / `GLOBAL_DTS` → 全局存档（`:3911-3934`）；
 * - `STATIC_MAPS` / `STATIC_XMLS` / `STATIC_DTS` → **既不写档也不读档**，只在 RESETGLOBAL 清（见下）。
 *
 * 读档时的接受集是前两者的并集（`VariableData.cs:4099/4109/4119`：`Save* || Global*`），
 * 故 [FileSystemOps] 装载时传 `save.union(global)`。
 *
 * ## 解析口径（逐条照 `ConstantData.cs:1334-1408` + 行读取侧 `EraStreamReader`）
 *
 * - 行切分 = `File.ReadAllLines`（EraStreamReader.cs:51）：`\r\n`、`\r`、`\n` 三种行尾都算，
 *   所以纯 CR（老 Mac 导出）的 CSV 也是逐行读；
 * - 只认 `ReadEnabledLine` 的行（EraStreamReader.cs:96-129）：先按
 *   `LexicalAnalyzer.SkipWhiteSpace`（LexicalAnalyzer.cs:647-686）跳过行首的 `' '`/`\t`，
 *   遇 `;` 即整行作废（`:668-672` 的 `st.Seek(0, SeekOrigin.End)`），全空白行跳过；
 *   `;!;` / `;^;` 三个字符是被**跳过的标记**而非注释（`:664-670`），其后内容照读；
 *   `;#;` 只在 `Program.DebugMode` 下同等待遇（`:662-663`），默认（非调试）按注释处理；
 *   全角空格 U+3000 **不跳**（`:676-680` 受 `Config.SystemAllowFullSpace` 门，kotera 的
 *   emuera.config 是 `WHITESPACE INCLUDES FULL-WIDTH SPACE:NO`），故行首全角空格会让该行落空；
 * - `body.Split(',')`，`array[0]` **不 trim**、只按 [ignoreCase] 比较指令名（
 *   `array[0].Equals("SAVE_MAPS", Config.StringComparison)`，ConstantData.cs:1353 等九处；
 *   `Config.StringComparison` 由 `IgnoreCase` 决定，`Config.cs:299-307`，而 `IgnoreCase`
 *   的出厂默认是 true（`ConfigData.cs:45` `t: true`）且 kotera 的 emuera.config 明写
 *   `IGNORE CASE:YES` ⇒ 本层 [ignoreCase] 缺省 true。`SAVE_DTS ` （带尾空格）这类
 *   「指令名后有空格」的行两侧都不认；
 * - 后段逐个 `Trim()`（ConstantData.cs:1350 等九处），**空串照样入表**（原版
 *   `HashSet.Add("")`）——写侧 `DataStringMaps.ContainsKey("")` 恒假故不可观测，
 *   但读侧接受集里确实有这一条，故不复刻成过滤；
 * - `array.Length < 2`（无逗号）与 `array[0].Length == 0` 的行整体忽略（原版只 Warn，
 *   不中断，ConstantData.cs:1338/1342）；
 * - 同一条指令可重复出现（`HashSet.Add` 幂等）；名字表本身**大小写敏感**
 *   （`new HashSet<string>()` 用默认 Ordinal 比较器，ConstantData.cs:132-156，
 *   不受 `Config.StringComparison` 影响）⇒ `dt_x` 与 `DT_X` 是两条。
 *
 * ## 三口径（原版第 7–9 条指令：`STATIC_*`）
 *
 * `ConstantData.cs:1388-1408` 还有三条 `STATIC_XMLS` / `STATIC_MAPS` / `STATIC_DTS`，
 * 落到 `ConstantData.cs:150/153/156` 的 `StaticMaps`/`StaticXmls`/`StaticDTs` 三个 `HashSet`。
 * 这三张表**只出现在复位口径里**（`VariableData.cs:4056-4079` 的 `RemoveEMStaticData`，
 * 由 `VariableEvaluator.cs:1351` 的 `ResetGlobalData` 调用）：
 * - **存盘侧没有** `SaveStaticEMDataToStreamBinary`（全仓 grep 只找到 `SaveEMDataToStreamBinary`
 *   `:3936` 与 `SaveGlobalEMDataToStreamBinary` `:3911` 两支）⇒ static 容器**永不写档**；
 * - **装载侧也不接受**：`LoadVariableBinary` 的 Map/Xml/DT 三支只判 `Save* || Global*`
 *   （`:4099` / `:4109` / `:4119`，实读无 `Static*` 支）⇒ static 名字**读不回来**。
 *
 * 故 [staticSets] 只能用于 RESETGLOBAL 的清空，**绝不能**并进 [loadAccept]，也不参与
 * [SaveCapture] 的抓取（并进去会凭空多出存档段、破逐字节幂等）。
 *
 * ## 与原版的一处**已登记**差异（不硬造实现）
 *
 * `ConstantData.cs:1311-1316` 只清 6 张表里的 4 张 Xml/Map + `StaticMaps`/`StaticXmls`，
 * **三张 `*DTs` 都不清**（`:1311-1316` 无 `SaveDTs.Clear()`/`GlobalSaveDTs.Clear()`/`StaticDTs.Clear()`）：
 * 原版重复调用 `loadGlobalVarExSetting` 时 DT 名单会累积。移植侧 [parse] 每次返回全新实例、
 * 天然不累积。本语料只调用一次（开局装载），两侧读数相同 ⇒ 差异不可观测，仅登记。
 *
 * 目录里没有 `VarExt*.csv` 时九张表都是空 = 不写/不读扩展段（原版同样清空六表）。
 */
data class EmSaveSets(
    val save: EmDataNames = EmDataNames.EMPTY,
    val global: EmDataNames = EmDataNames.EMPTY,
    /**
     * `STATIC_MAPS`/`STATIC_XMLS`/`STATIC_DTS` 三张名单（`ConstantData.cs:1388-1408`）。
     *
     * 唯一消费者是 RESETGLOBAL 的清空步（`VariableData.cs:4056-4079`）：
     * `EmDataPools.clear(store, em.staticSets)`。既不进 [loadAccept] 也不进抓取侧。
     */
    val staticSets: EmDataNames = EmDataNames.EMPTY,
) {

    /** 装载接受集（`Save* ∪ Global*`，`VariableData.cs:4099`；`staticSets` **不在**此集，见类 KDoc）。 */
    val loadAccept: EmDataNames get() = save.union(global)

    companion object {

        val EMPTY: EmSaveSets = EmSaveSets()

        /**
         * 解析 `<csvDir>/VarExt*.csv`（递归）。
         *
         * 文件顺序按名字排序，只为让读档条目顺序确定（原版 `GetFiles` 是文件系统序，
         * 而**顺序不可观测**：读回按条目名整表替换，与先后无关）。
         *
         * 编码：逐文件走 [DetectedTextDecoder]（= 原版 `EncodingHandler.DetectEncoding` 链：
         * BOM → 严格 UTF-8 → 严格 CP932；EraStreamReader.cs:50-59），**解码失败即放弃全部剩余
         * 文件**（原版 Open 返回 false 走 `break`，ConstantData.cs:1320-1326）——不是跳过这一个：
         * 继续读会多收后续文件的容器名，SAVE/SAVEGLOBAL 随之写出原版不写的扩展段，破逐字节幂等。
         *
         * @param ignoreCase 指令名是否忽略大小写 = 原版 `Config.StringComparison`
         *   （由 `IgnoreCase` 决定，Config.cs:299-307；出厂默认 true，ConfigData.cs:45，
         *   kotera 的 emuera.config 明写 `IGNORE CASE:YES`）。宿主装配时应把 `ConfigStore`
         *   的 `IgnoreCase` 现值传进来（`GameSession` 的调用点目前用缺省值）。
         *
         * 注意这个不敏感**只作用于指令名**：名单里的容器名走 `HashSet.Add`/`Contains`，
         * 是 .NET 默认序数比较（`ConstantData.cs:132-156` 声明为 `HashSet<string>`，
         * `VariableData.cs:4099` 的 `SaveMaps.Contains(text)` 同理）⇒ 移植侧名字表按
         * 原样字符串保存、比较时区分大小写，与本实现一致。
         *
         * 近似登记：Kotlin 的 `equals(ignoreCase = true)` 走 Unicode 大小写折叠，与 .NET
         * `OrdinalIgnoreCase`（ASCII ToUpperInvariant 口径）在非 ASCII 指令名上可能不同；
         * 九条指令名全为 ASCII ⇒ 本语料无差异可观测。TODO(verify)：非 ASCII 情形未验证。
         *
         * C 档（M5）：`parse(csvDir: Path)` 暂留 jvmMain。阻断符号：`Files.walk(csvDir)` 递归遍历
         * （第 119 行，原版 AllDirectories）+ `Files.isRegularFile` / `Files.readAllBytes`
         * （第 120、143 行）与公开 `Path` 形参；FileSystemPort.list 仅平铺非递归、无递归 walk，路径面为 String。
         */
        fun parse(
            csvDir: String,
            ignoreCase: Boolean = true,
            files: FileSystemPort = defaultFileSystemPort(),
        ): EmSaveSets {
            val csvFiles = if (files.isDirectory(csvDir)) listCsvFiles(files, csvDir) else null
            if (csvFiles == null) return EMPTY
            val pools = EmSavePools()
            for (f in csvFiles) {
                // 打开/解码失败 ⇒ 放弃**全部剩余文件**（不是跳过这一个）：原版
                // `if (!eraStreamReader.Open(path)) { PrintError; break; }`
                // （spec: ConstantData.cs:1320-1326，`EraStreamReader.Open` 的 false 来自
                // 严格解码失败，spec: EraStreamReader.cs:50-59）。继续读会在移植侧多收后续
                // 文件的容器名 ⇒ SAVE/SAVEGLOBAL 写出原版不写的扩展段，破逐字节幂等。
                val text = readDecoded(files, f) ?: break
                ingestLines(text, ignoreCase, pools)
            }
            return pools.toEmSaveSets()
        }

        /** 递归列出 `<csvDir>/VarExt*.csv`（已按名排序、只含普通文件）；IO 失败折成 null。 */
        private fun listCsvFiles(files: FileSystemPort, csvDir: String): List<String>? =
            try {
                files.walkFiles(csvDir).filter { matchesPattern(files.baseName(it)) }
            } catch (_: PortIoException) {
                null
            }

        /** 读单文件并按原版编码链解码；端口读失败折成 null（调用方据此 break 全量放弃）。 */
        private fun readDecoded(files: FileSystemPort, path: String): String? =
            try {
                DetectedTextDecoder.decode(files.readBytes(path))
            } catch (_: PortIoException) {
                null
            }

        /** 逐行解析九条指令并累加进 [pools]；行级非法直接跳过（不中断其余行）。 */
        private fun ingestLines(text: String, ignoreCase: Boolean, pools: EmSavePools) {
            splitLines(text).forEach { raw ->
                val body = lineBody(raw) ?: return@forEach
                val parts = body.split(',')
                if (parts.size < 2 || parts[0].isEmpty()) return@forEach
                pools.applyDirective(parts[0], parts.drop(1).map { it.trim() }, ignoreCase)
            }
        }

        /** 九张指令名集合的累加器（SAVE_、GLOBAL_、STATIC_ 三组前缀），解析完一次性转 [EmSaveSets]。 */
        private class EmSavePools {
            val saveMaps = LinkedHashSet<String>()
            val saveXmls = LinkedHashSet<String>()
            val saveDts = LinkedHashSet<String>()
            val globalMaps = LinkedHashSet<String>()
            val globalXmls = LinkedHashSet<String>()
            val globalDts = LinkedHashSet<String>()
            val staticMaps = LinkedHashSet<String>()
            val staticXmls = LinkedHashSet<String>()
            val staticDts = LinkedHashSet<String>()

            fun applyDirective(directive: String, names: List<String>, ignoreCase: Boolean) {
                when {
                    directive.equals("SAVE_MAPS", ignoreCase) -> saveMaps.addAll(names)
                    directive.equals("SAVE_XMLS", ignoreCase) -> saveXmls.addAll(names)
                    directive.equals("SAVE_DTS", ignoreCase) -> saveDts.addAll(names)
                    directive.equals("GLOBAL_MAPS", ignoreCase) -> globalMaps.addAll(names)
                    directive.equals("GLOBAL_XMLS", ignoreCase) -> globalXmls.addAll(names)
                    directive.equals("GLOBAL_DTS", ignoreCase) -> globalDts.addAll(names)
                    // :1388-1408（次序照原版：XMLS → MAPS → DTS）；只服务 RESETGLOBAL
                    directive.equals("STATIC_XMLS", ignoreCase) -> staticXmls.addAll(names)
                    directive.equals("STATIC_MAPS", ignoreCase) -> staticMaps.addAll(names)
                    directive.equals("STATIC_DTS", ignoreCase) -> staticDts.addAll(names)
                    else -> {}
                }
            }

            fun toEmSaveSets(): EmSaveSets = EmSaveSets(
                save = EmDataNames(saveMaps.toList(), saveXmls.toList(), saveDts.toList()),
                global = EmDataNames(globalMaps.toList(), globalXmls.toList(), globalDts.toList()),
                staticSets = EmDataNames(staticMaps.toList(), staticXmls.toList(), staticDts.toList()),
            )
        }

        /**
         * `File.ReadAllLines` 的切行：`\r\n` / `\r` / `\n` 三种行尾都算
         * （EraStreamReader.cs:51；`\n\n` 之间的空行由 [lineBody] 判掉）。
         */
        private fun splitLines(text: String): List<String> {
            if (text.isEmpty()) return emptyList()
            val out = ArrayList<String>()
            val sb = StringBuilder()
            var i = 0
            while (i < text.length) {
                val c = text[i]
                when (c) {
                    '\r' -> {
                        out.add(sb.toString()); sb.setLength(0)
                        if (i + 1 < text.length && text[i + 1] == '\n') i++
                    }

                    '\n' -> {
                        out.add(sb.toString()); sb.setLength(0)
                    }

                    else -> sb.append(c)
                }
                i++
            }
            out.add(sb.toString())
            return out
        }

        /**
         * 行首空白/注释跳过后的正文（`LexicalAnalyzer.SkipWhiteSpace`，LexicalAnalyzer.cs:647-686
         * 的语义；`EraStreamReader.ReadEnabledLine` :123-128 就是先跑它再判 EOS）。
         *
         * @return null = 整行作废（全空白行，或以 `;` 注释收尾后没有正文）
         */
        private fun lineBody(line: String): String? {
            var i = 0
            while (true) {
                if (i >= line.length) return null
                val c = line[i]
                if (c == ' ' || c == '\t') { i++; continue }
                if (c.code <= 32) return line.substring(i)
                if (c == ';') {
                    val rest = line.substring(i)
                    if (rest.startsWith(";!;") || rest.startsWith(";^;")) { i += 3; continue }
                    return null
                }
                return line.substring(i)
            }
        }

        /** `Directory.GetFiles(csvPath, "VarExt*.csv")`：文件名前缀 + 后缀，大小写不敏感（Windows 口径）。 */
        private fun matchesPattern(fileName: String): Boolean =
            fileName.startsWith("VarExt", ignoreCase = true) &&
                fileName.endsWith(".csv", ignoreCase = true)

        /**
         * 过渡重载：core-vm-testkit（BootPlayChain）与 core-vm jvmTest 仍传 `java.nio.file.Path`；
         * 跨模块调用方迁 String 后删除本重载（与 data/csv 各加载器同口径）。
         */
        fun parse(csvDir: java.nio.file.Path, ignoreCase: Boolean = true): EmSaveSets =
            parse(csvDir.toString(), ignoreCase)
    }
}
