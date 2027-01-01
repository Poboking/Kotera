package com.kotera.port.core.proc

import com.kotera.port.core.config.ConfigChainLayer
import com.kotera.port.core.config.ConfigChainLoad
import com.kotera.port.core.config.ConfigChainRole
import com.kotera.port.core.config.ConfigChainSource
import com.kotera.port.core.config.ConfigDebugLoad
import com.kotera.port.core.config.ConfigFile
import com.kotera.port.core.config.ConfigKey
import com.kotera.port.core.config.ConfigLayerPresence
import com.kotera.port.core.config.ConfigReplaceLoad
import com.kotera.port.core.config.ConfigStore
import com.kotera.port.core.config.CSV_DIR_NAME
import com.kotera.port.core.config.DEFAULT_CONFIG_CANDIDATES
import com.kotera.port.core.config.EMUERA_CONFIG_CANDIDATES
import com.kotera.port.core.config.EmueraConfigParser
import com.kotera.port.core.config.FIXED_CONFIG_CANDIDATES
import com.kotera.port.core.fn.BuiltinHost
import com.kotera.port.core.fn.ConfigMethods
import com.kotera.port.core.fn.DirectoryProbeFileOps
import com.kotera.port.core.fn.EraDataState
import com.kotera.port.core.fn.SaveDataCheck
import com.kotera.port.core.fn.SaveFileKind
import com.kotera.port.core.host.BinaryFileOps
import com.kotera.port.core.host.FileOps
import com.kotera.port.core.host.GlyphMaskHost
import com.kotera.port.core.host.GlyphMaskHostProvider
import com.kotera.port.core.save.SaveDataProbe
import com.kotera.port.core.sql.SqlDriver
import com.kotera.port.spi.CompressionPort
import com.kotera.port.spi.FileSystemPort
import com.kotera.port.spi.HashingPort
import com.kotera.port.spi.LogPort
import com.kotera.port.spi.PlatformPorts
import com.kotera.port.spi.TextCharset
import com.kotera.port.spi.TextCodecPort
import com.kotera.port.spi.jvm.JvmPlatformPorts

/**
 * 以固定根目录为基准的 [FileOps]（原版 `Program.ExeDir` 口径）。
 *
 * 为什么需要：`LOADTEXT` / `ENUMFILES` / `EXISTFILE` / `GCREATEFROMFILE` 在 core 层
 * 全部经 `BuiltinHost.fileOps`；未接线时函数直接抛 CodeEE（`GraphicsMethods.kt:90`、
 * `HostMethods.kt:174` 等）。BOOT-2 的头号阻塞点 `RM_TITLE` 正落在资源管理脚本里，
 * 该脚本一旦越过常量解析就会走到 `GCREATEFROMFILE`，因此这一层必须同时就位。
 *
 * 规则：
 * - 相对路径一律 `root.resolve(path)`；绝对路径也必须落在 [root] 内（防脚本越狱）；
 * - `\` 与 `/` 都接受（core 的 `getValidPath` 会把 `/` 换成 `\`，见 `HostMethods.kt:264-267`）；
 * - 列表返回**相对 root、`/` 分隔**的路径，与 `ENUMFILES` 的返回值口径一致
 *   （`FunctionMethodCreator.cs:364-372`）。
 * - 文本读写的编码按原版两处口径：读 = `EncodingHandler.DetectEncoding` 的三段回退
 *   （`EncodingHandler.cs:15-41`），写 = UTF-8（原版 `Config.SaveEncode = UTF8BOMEncoding`
 *   的**前导符由调用方以正文前的 U+FEFF 表达**，见 [writeText]）；
 * - 目录判定走 [DirectoryProbeFileOps]（`Directory.Exists`，`FunctionMethodCreator.cs:355`），
 *   与 [exists]（`File.Exists`，:1918）分开报告。
 *
 * TODO(verify)：原版 `Directory.EnumerateFiles` 的返回序依赖文件系统；这里 `sorted()`
 * 以保证可复现。若资源加载序影响结果，需要以 PC 实机顺序为准。
 */
class RootedFileOps(
    root: String,
    private val files: FileSystemPort = defaultFileSystemPort(),
    private val textCodec: TextCodecPort = defaultTextCodecPort(),
) : DirectoryProbeFileOps, BinaryFileOps, FileRootReadout {

    private val base: String = files.normalize(root)

    override fun exists(path: String): Boolean =
        resolveWithCaseFold(files, base, path)?.let { files.exists(it) } ?: false

    /**
     * `Directory.Exists(path)`（`FunctionMethodCreator.cs:355`）。**与 [exists] 分开**：
     * 原版两个判据对目录/文件各认一边，合成一个布尔会让 `EXISTFILE("sav")` 与
     * `ENUMFILES("plain.txt")` 同时错（F3 / F4）。
     */
    override fun isDirectory(path: String): Boolean =
        resolveWithCaseFold(files, base, path)?.let { files.isDirectory(it) } ?: false

    /**
     * 读文本 —— 原版 `File.ReadAllText(path, EncodingHandler.DetectEncoding(path))`（:8082）。
     *
     * 解码按 `EncodingHandler.cs:15-41` 的三段回退：UTF-8 BOM →（StreamReader 嗅探的）
     * UTF-16/UTF-32 BOM → 严格 UTF-8 → **CP932**（`shiftjisEncoding = GetEncoding(932)`，
     * :11）。BOM 由解码步消费，不留在返回串里。解不出来返回 null（原版 `LoadTextMethod`
     * 把 `ReadAllText` 整个包在 try/catch 里给 ""，:8084-8087）。
     */
    override fun readText(path: String): String? {
        val f = resolveWithCaseFold(files, base, path) ?: return null
        if (!files.isFile(f)) return null
        val bytes = runCatching { files.readBytes(f) }.getOrNull() ?: return null
        if (bytes.isEmpty()) return ""
        return decodeWithDetectedEncoding(bytes, textCodec)
    }

    /**
     * 写文本 —— 原版 `File.WriteAllText(path, text, Config.SaveEncode)`（:8010）。
     *
     * 编码分工（与 `OUTPUTLOG` 同一条约定，见 `DebugMiscMethods.kt:275-276`）：
     * 宿主只管 UTF-8 落字节；`Config.SaveEncode = UTF8BOMEncoding`（`Config.cs:19`）要求的
     * 编码前导符由**调用方**在正文前放 U+FEFF 表达（该码元按 UTF-8 正好编码成 EF BB BF）。
     * 这样「带 BOM / 不带 BOM」是各调用点自己的口径，宿主不替所有调用方决定。
     */
    override fun writeText(path: String, text: String, append: Boolean): Boolean = runCatching {
        val f = resolveWithCaseFold(files, base, path) ?: return false
        files.parent(f)?.let { files.createDirectories(it) }
        val bytes = text.encodeToByteArray()
        if (append) {
            files.appendBytes(f, bytes)
        } else {
            files.writeBytes(f, bytes, atomic = false)
        }
        true
    }.getOrDefault(false)

    override fun list(dir: String, pattern: String, recursive: Boolean): List<String> {
        val d = resolveWithCaseFold(files, base, dir) ?: return emptyList()
        if (!files.isDirectory(d)) return emptyList()
        val regex = globToRegex(pattern)
        val absolute = if (recursive) files.walkFiles(d) else files.listFiles(d)
        return absolute
            .map { relativizeUnderBase(base, it) }
            .filter { regex.matches(it.substringAfterLast('/')) }
            .sorted()
    }

    /**
     * 覆盖写二进制（GSAVE 写真 PNG 的通道，[BinaryFileOps]）。
     *
     * 逐条口径与原版 GSAVE 对齐（spec: `FunctionMethodCreator.cs:8124-8125`）：
     * - 原版先 `Config.CreateSavDir()` 再 `Bitmap.Save` ⇒ 父目录由本方法创建
     *   （[Files.createDirectories] 对已存在的目录是幂等空操作，与 CreateSavDir 的
     *   `Directory.CreateDirectory` 同形；原版仅在 `UseSaveFolder` 时真正铺目录
     *   ——`Config.cs:545-548`，false 时 SavDir = ExeDir 本就在，两分支结局一致）；
     * - `Bitmap.Save` 是覆盖语义 ⇒ 这里 `Files.write`（默认 CREATE + TRUNCATE +
     *   WRITE）不带 APPEND；
     * - Save 抛异常被上层 catch 折成 GSAVE 返回 0（:8127-8130）⇒ 本方法把 IO 失败
     *   收成 false，与 [writeText] 的失败口径一致，不把异常抛回函数层；
     * - 出根路径（`resolvePath` 给 null —— normalize 后必须仍落在 [base] 内才有效）
     *   一律 false，与读路径同一边界，不逃逸。
     */
    override fun writeBytes(path: String, bytes: ByteArray): Boolean = runCatching {
        val f = resolveWithCaseFold(files, base, path) ?: return false
        files.parent(f)?.let { files.createDirectories(it) }
        files.writeBytes(f, bytes, atomic = false)
        true
    }.getOrDefault(false)

    /**
     * 只读读数出口（2026-11-05 report-sqlroot）：解释「这一根会怎么解析 [path]」。
     *
     * **不加行为、不改判停**：解析判定整体复用同一个私有 [resolvePath]（本方法只是再跑一遍
     * 纯函数 + 存在性 stat），读/写/存在性各路径的返回值与接线前逐字相同。它存在的唯一理由：
     * `resolvePath` 出根即 null，调用方（如 `SqlMethods.kt:181` 的「找不到文件」抛点）
     * 事后无法区分「根内没有这个文件」与「路径被越界闸拦掉」，也无法看出**试的是哪个根**
     * （2026-11-04 装置红「SQL_IMPORT_MAP_XML：找不到文件 plugins/tw_csv_chs.xml」的判读代价）。
     */
    override fun describeReadAttempt(path: String): FileReadAttempt = runCatching {
        val abs = resolveWithCaseFold(files, base, path)
        // resolve 给 null 的来源里，「出根被拒」的判据 = 路径本身合法且非空（isValidPath）。
        val parsable = files.isValidPath(path)
        FileReadAttempt(
            request = path,
            root = base,
            resolved = abs,
            rejectedOutOfRoot = abs == null && parsable,
            regularFile = abs != null && runCatching { files.isFile(abs) }.getOrDefault(false),
            isDirectory = abs != null && runCatching { files.isDirectory(abs) }.getOrDefault(false),
        )
    }.getOrElse {
        // 读数出口自我要求同 SaveDiagnostics：永远不抛，做不到就给「无从判读」的形状。
        FileReadAttempt(path, base, null, rejectedOutOfRoot = false, regularFile = false, isDirectory = false)
    }

    /**
     * Windows 通配 → 正则：`*` = 任意串、`?` = 单个字符（其余字符字面量）。
     *
     * 对应原版 `Directory.EnumerateFiles(validPath, searchPattern, searchOption)`
     * （`FunctionMethodCreator.cs:364`，ENUMFILES 的 pattern）对 **Windows 通配** 的解释。
     * 上一版只处理 `*`、把 `?` 当字面量 ⇒ 含 `?` 的 pattern 行为偏离（`?` 是合法的单字符
     * 通配）。只对**文件名**（[list] 里 `substringAfterLast('/')` 的字段）匹配，故 `*`
     * 用 `.*` 不跨目录即正确。语料实测 pattern 只有 `*`（缺省）与 `*.xml`
     * （`リソース管理/ResourceManager.ERB:46`）⇒ 本修当前零输出差，仅纠正通配语义。
     */
    private fun globToRegex(pattern: String): Regex {
        val sb = StringBuilder("^")
        for (c in pattern) {
            when (c) {
                '*' -> sb.append(".*")
                '?' -> sb.append('.')
                else -> sb.append(Regex.escape(c.toString()))
            }
        }
        sb.append('$')
        return Regex(sb.toString())
    }
}

/**
 * 一次路径解析的**判读快照**（只描述，不参与任何读写判定）。
 *
 * 消费方：`core/diag/FileReadTrail`（「找不到文件 X」族的报告读数）。字段口径：
 * - [root] null = 该 FileOps 不是按根解析的实现（自定义宿主，如单测桩）；
 * - [resolved] null 且 [rejectedOutOfRoot] true = 出根被拒（越界闸生效）；
 * - [resolved] null 且 [rejectedOutOfRoot] false = 空串/非法路径，resolvePath 的前两行出口。
 */
data class FileReadAttempt(
    val request: String,
    val root: String?,
    val resolved: String?,
    val rejectedOutOfRoot: Boolean,
    val regularFile: Boolean,
    val isDirectory: Boolean,
)

/**
 * 文件宿主的**只读读数能力位**（2026-11-05 report-sqlroot）：给出「若按本实现解析 [path]，
 * 会试哪个根、解析到哪、是否被出根闸拒绝、落点现场是什么」。
 *
 * 与 [DirectoryProbeFileOps] / [BinaryFileOps] 同一个接线形状：函数层用
 * `ops as? FileRootReadout` 选通道，未实现的实现（自定义宿主桩）拿不到读数，
 * 读数记「无根」而**绝不抛**——它只做判读，读/写/存在性的任何判定都不经过它。
 */
interface FileRootReadout {
    fun describeReadAttempt(path: String): FileReadAttempt
}

/**
 * `EncodingHandler.DetectEncoding(string)`（:15-41）的端口移植：先看 BOM，再看严格 UTF-8，
 * 最后回落 CP932。解码全部经 [TextCodecPort]，不直接碰 JDK Charset。
 *
 * 逐段口径：
 * 1. 前三字节等于 `EF BB BF` ⇒ UTF-8 BOM：跳过 3 字节后**严格**解码，坏字节返回 null。
 * 2. 不带 UTF-8 BOM 时嗅探 UTF-16/UTF-32 前导符（顺序 UTF-32LE / UTF-16LE / UTF-32BE /
 *    UTF-16BE）；这几支对应 `Encoding.Unicode` 一类无抛异常编码，坏字节按替换字符**宽松**解码。
 * 3. 无 BOM 且整份是合法 UTF-8 ⇒ 严格 UTF-8。
 * 4. UTF-8 严格失败 ⇒ CP932 严格（.NET 侧 `DecoderFallback.ExceptionFallback`，坏字节 → null）。
 *
 * 任一支解码失败都落回 null = LOADTEXT 的 ""（与原版 catch 同形）。
 */
private const val BOM_UTF8_LEN = 3
private const val BOM_UTF16_LEN = 2
private const val BOM_UTF32_LEN = 4
private const val BOM_BYTE_MASK = 0xFF
private const val BOM_UTF8_0 = 0xEF
private const val BOM_UTF8_1 = 0xBB
private const val BOM_UTF8_2 = 0xBF
private const val BOM_UTF16LE_0 = 0xFF
private const val BOM_UTF16LE_1 = 0xFE
private const val BOM_UTF16BE_0 = 0xFE
private const val BOM_UTF16BE_1 = 0xFF
private const val BOM_ZERO = 0

/** 嗅探到的 BOM 编码；[strict] = true 走严格解码（坏序列返 null），否则宽松解码。 */
private enum class DetectedBom(val charset: TextCharset, val offset: Int, val strict: Boolean) {
    UTF8(TextCharset.UTF8, BOM_UTF8_LEN, true),
    UTF32_LE(TextCharset.UTF32_LE, BOM_UTF32_LEN, false),
    UTF16_LE(TextCharset.UTF16_LE, BOM_UTF16_LEN, false),
    UTF32_BE(TextCharset.UTF32_BE, BOM_UTF32_LEN, false),
    UTF16_BE(TextCharset.UTF16_BE, BOM_UTF16_LEN, false),
}

private fun decodeWithDetectedEncoding(bytes: ByteArray, text: TextCodecPort): String? {
    val bom = detectBom(bytes)
    if (bom != null) return decodeBom(bytes, text, bom)
    val utf8 = text.decodeStrict(bytes, 0, TextCharset.UTF8)
    return utf8 ?: text.decodeStrict(bytes, 0, TextCharset.CP932)
}

private fun decodeBom(bytes: ByteArray, text: TextCodecPort, bom: DetectedBom): String? =
    if (bom.strict) {
        text.decodeStrict(bytes, bom.offset, bom.charset)
    } else {
        text.decodeLenient(bytes, bom.offset, bom.charset)
    }

/** 按 StreamReader 顺序嗅探 BOM：UTF-8 / UTF-32LE / UTF-16LE / UTF-32BE / UTF-16BE。 */
private fun detectBom(bytes: ByteArray): DetectedBom? = when {
    hasPrefix(bytes, BOM_UTF8_0, BOM_UTF8_1, BOM_UTF8_2) -> DetectedBom.UTF8
    hasPrefix(bytes, BOM_UTF16LE_0, BOM_UTF16LE_1) -> detectLeBom(bytes)
    hasPrefix(bytes, BOM_UTF16BE_0, BOM_UTF16BE_1) -> detectBeBom(bytes)
    else -> null
}

/** FF FE 前缀下再看后两字节是否为 00 00，区分 UTF-32LE 与 UTF-16LE。 */
private fun detectLeBom(bytes: ByteArray): DetectedBom =
    if (hasPrefix(bytes, BOM_UTF16LE_0, BOM_UTF16LE_1, BOM_ZERO, BOM_ZERO)) DetectedBom.UTF32_LE
    else DetectedBom.UTF16_LE

/** FE FF 前缀下再看后两字节是否为 00 00，区分 UTF-32BE 与 UTF-16BE。 */
private fun detectBeBom(bytes: ByteArray): DetectedBom =
    if (hasPrefix(bytes, BOM_UTF16BE_0, BOM_UTF16BE_1, BOM_ZERO, BOM_ZERO)) DetectedBom.UTF32_BE
    else DetectedBom.UTF16_BE

/** 字节数组是否以给定 BOM 字节序列开头（长度不足即 false）；比较按无符号字节。 */
private fun hasPrefix(bytes: ByteArray, vararg prefix: Int): Boolean =
    bytes.size >= prefix.size &&
        prefix.indices.all { i -> (bytes[i].toInt() and BOM_BYTE_MASK) == prefix[i] }

/**
 * `RootedBuiltinHost` 的**开局单次读盘快照**（`CONTRACT-RT2-CFG16C`）。
 *
 * ## 为什么存在
 *
 * 原版配置是**进程级单实例**（`Program.cs:95` 一次 `LoadConfig` + `ConfigData.cs:494`
 * `SetConfig` 写同一实例）：控制台字体/日志行数、`GETCONFIG` 的条目表、`MONEYSTR` 的货币
 * 标签、存档目录探测的 `UseSaveFolder` 读的都是那一份。移植侧按铁律 4 每 VM 一份条目表，
 * 于是宿主装配曾出现第三次读盘：A/L7 + L9B 已让 View 度量与会话配置段共用 `GameHost` 的
 * 一次读取，但 `RootedBuiltinHost` 构造器内部仍会自行 `loadChainFromDisk` + `_Replace.csv`
 * —— 两次读之间文件被改写，就会让 `fileOps` 一族的读数（`configOverrides` / `moneyLabel` /
 * `useSaveFolder`）与 View/会话不同源。
 *
 * ## 形状与用法
 *
 * 两个字段必须来自**同一次读盘**（生产 = `GameHost.applyBootFontMetrics` 里那一次）：
 * - [store]：链后 [ConfigStore]（`applyChainTo` 已重放三层链 + `_Replace.csv`，`WindowX`
 *   已由宿主按 View 实测版面宽回填）；
 * - [rawEntries]：原始条目表（键 = 条目标签大写英文形，值 = 文件原文 `Trim` 后；
 *   与 `RootedBuiltinHost.configOverrides` 同形）。
 *
 * 传给 [RootedBuiltinHost] 后，该宿主的构造器**不再读盘**：`configChain` 是从 [store]
 * 派生的只读视图、`configOverrides` 直接取 [rawEntries]、`moneyLabel` / `useSaveFolder`
 * 读 [store]、`applyChainTo`（`ConfigMethods.storeFromHost` 的优先通道）把 [store] 的
 * 条目原样复制过去，而不是重放文件。缺省 null（headless / 装置 / 既有测试）时宿主维持
 * 各成员自读的旧路径，逐位不变。
 *
 * @property rawEntries `BuiltinHost.configOverrides` 的形状（键 = `ConfigSpec.upperEnLabel`）
 * @property store 链后条目表；与 `GameSession.configStore` / `BootViewMetrics.configStore`
 *   可以是同一实例（同一份数据，不复制）
 */
data class RootedConfigSnapshot(
    val rawEntries: Map<String, String>,
    val store: ConfigStore,
)

/**
 * headless 开局的最小 [BuiltinHost]：文件 IO + 时钟 + 存档槽探测 + 音频目录 + **三层配置链**。
 *
 * 只补「没有它就连第一屏都过不去」的能力，其余一律走接口默认值：
 * - [checkSaveData]：`save{NN}.sav`（根目录或 `sav/`，取决于 `UseSaveFolder`）不存在 →
 *   `FILENOTFOUND` + `"----"`（原版 `VariableEvaluator.cs:2162-2166`）；文件存在时返回
 *   null = 「本宿主只判定存在性，头三分支交给函数层」——`CHKDATA` 会用
 *   `core/save/SaveDataProbe.check` 带着 registry.gameBase 补全探测
 *   （`VariableEvaluator.cs:2196-2217`），不伪造描述文本；
 * - [clockMillis]：可注入，默认 `System.currentTimeMillis()`，对应 GETTIME 家族
 *   （`BuiltinHost.clockMillis`）；
 * - [readFileBytes]：二进制读，`SAVECHARA`/`LOADCHARA` 的通道；
 * - [configOverrides] / [configChain] / [configReplace] / [applyChainTo]：开局一次读盘的
 *   三层配置链加 `_Replace.csv`（见下面几个成员各自的逐条口径）。传入 [RootedConfigSnapshot]
 *   时改由快照供数，本类**一次盘都不读**（`CONTRACT-RT2-CFG16C`）。
 *
 * 其余项（字体表、控制台行、输入、音频后端）**故意留空**：BOOT-2 不猜。
 *
 * @param analysisMode 原版 `-a` / 带文件参数的分析模式（spec: `Program.cs:87-91`）；
 *   true 时 `MAXLOG` 被改写成 10000（spec: `ConfigData.cs:569-572`）。默认 false = 正常开局。
 * @param debugMode 原版 `-debug` 开关（spec: `Program.cs:81`）；只有它为 true 才读
 *   `debug.config`（spec: `Program.cs:142-144` 的 `if (DebugMode)` 守卫）。默认 false。
 * @param glyphMaskHost 字形掩码宿主（M11-E 遗留项②透出；契约 §4 钉死签名的可选能力）。
 *   null（缺省）= 未接线，`GDRAWTEXT` 的消费点按「无 provider」回落推进盒现状
 *   （`fn/GraphicsMethods.kt` 的 `(c.host as? GlyphMaskHostProvider)?.glyphMaskHost`
 *   同 `ops as? BinaryFileOps` 判定，不因此改 `Builtins.kt`）；非 null = 经
 *   [GlyphMaskHostProvider.glyphMaskHost] 透出给函数层。
 *   **位次说明**：插在 [clock] 之前而非末尾 —— 既有调用方（`boot/ConsoleBuiltinHostTest.kt:122`
 *   的 `RootedBuiltinHost(root) { … }`）靠**尾随 lambda 绑定最后一个参数**注入时钟，
 *   新参若排在末尾会抢走该槽位（lambda 类型对不上 `GlyphMaskHost?` 直接编译失败）。
 *   clock 保持末位后该用法原样可编译，本参一律按命名实参传入。
 * @param configSnapshot 开局**单次读盘**的配置快照（[RootedConfigSnapshot]，生产 =
 *   `GameHost.applyBootFontMetrics` 那一次读取）。非 null ⇒ [configChain] / [configDebug] /
 *   [configReplace] / [configOverrides] / [applyChainTo] 全部从快照供数，构造器**不再读盘**；
 *   null（缺省 / headless / 装置 / 既有测试）= 原路自读，逐位不变。位次同样在 [clock] 之前
 *   （理由见 [glyphMaskHost]）。
 * @param sqlDriver SQLite 驱动注入位（`CONTRACT-SQLITE-MIGRATION` §1/§4）。null（缺省）=
 *   宿主未接线 ⇒ `SQL_*` 按契约抛 CodeEE，禁止静默建内存库；生产由 [GameSession] 的
 *   `sqlDriver` 参数喂入，Android 侧 bundled 驱动与桌面 JVM 驱动共用同一端口。
 *   位次在 [clock] 之前：clock 保持末位，既有 `RootedBuiltinHost(root) { … }` 的**尾随 lambda**
 *   仍绑定时钟（理由同 [glyphMaskHost]）。
 */
@Suppress("LongParameterList")
class RootedBuiltinHost(
    root: String,
    private val analysisMode: Boolean = false,
    private val debugMode: Boolean = false,
    glyphMaskHost: GlyphMaskHost? = null,
    private val configSnapshot: RootedConfigSnapshot? = null,
    override val sqlDriver: SqlDriver? = null,
    /**
     * 路径级覆盖表（ERA-A3 方案 B 二期 / ASSET-OWN-1 L2 的 v2 `FILE` kind）。
     *
     * null（缺省）= 未接线，[readFileBytes] 与本参数加入前逐字节相同（老盘 / 装置 / 单测）。
     * 生产由 `GameHost` 的**唯一装配点** `assetOverlayFor` 传进来，与绘制侧
     * `GameImageFiles.decodeFileByPath` 拿到的是**同一张表**：两条读同一路径的通道必须同源，
     * 只接一条会出现「有的屏换了、有的屏没换」（见 CONTRACT-ASSETOWN-1 §0.3）。
     *
     * 位次在 [clock] 之前：clock 必须留在末位，否则既有 `RootedBuiltinHost(root) { … }`
     * 的尾随 lambda 会改绑到本参数（理由同 [glyphMaskHost]）。
     */
    private val assetOverlay: com.kotera.port.core.mod.EraA3AssetOverlay.AssetMap? = null,
    /**
     * 端口集合（K1-P3 注入链）：装配根默认 [JvmPlatformPorts.create] 一次，沿构造链下传给
     * [RootedFileOps] 等；生产由 GameSession / app 装配显式传入同一实例。
     * 位次在 [clock] 之前：clock 保持末位，既有 `RootedBuiltinHost(root) { … }` 尾随 lambda 不改绑。
     */
    private val ports: PlatformPorts = JvmPlatformPorts.create(),
    /**
     * 可写存档根覆盖（null = 与 [root] 同根，原版 `Program.ExeDir` 口径）。
     * 桌面真窗口/真机把语料放在只读目录时，SAVEDATA 的落盘根（FileSystemOps）与
     * CHKDATA 的探测根（本类 [checkSaveData]）必须同源，否则「存进去但列表全空」。
     */
    private val saveRoot: String? = null,
    private val clock: () -> Long = { System.currentTimeMillis() },
) : BuiltinHost, ConfigChainSource, GlyphMaskHostProvider {

    /** 字形掩码宿主透出（见构造参数 KDoc）；透出即注入实例本身，不复制不改写。 */
    override val glyphMaskHost: GlyphMaskHost? = glyphMaskHost

    private val base: String = ports.files.normalize(root)
    private val saveBase: String = saveRoot?.let { ports.files.normalize(it) } ?: base

    private val logger: java.util.logging.Logger =
        java.util.logging.Logger.getLogger(RootedBuiltinHost::class.java.name)

    override val fileOps: FileOps = RootedFileOps(base, ports.files, ports.text)

    /**
     * 开局一次读盘的**三层链**（原版 `ConfigData.LoadConfig`，spec: `ConfigData.cs:479-510`；
     * 调用点 `Program.cs:95`）：
     *
     * ```text
     * CsvDir/_default.config（缺失则 default.config）  fix = false   :481-486, :491
     * ExeDir/emuera.config                              fix = false   :33, :492
     * CsvDir/_fixed.config（缺失则 fixed.config）      fix = true    :487-490, :493
     * ```
     *
     * 这里的 [ConfigChainLoad.store] 是**宿主侧的条目快照**（`useSaveFolder` 与各层读数从它取；
     * [configReplace] 在位时同一份快照也带 Replace 值，见下），
     * 每 VM 的正式条目表由 [applyChainTo] 把同一批字节重放出去 —— 原版只有一个进程级
     * `ConfigData.Instance`（spec: `ConfigData.cs:21`、`:29-36`），移植侧按铁律 4 不能照搬。
     *
     * 语料实测（画蛇添足版 4.980，只读数不改）：三层**全在位** ——
     * `CSV/_default.config` 17 行、`emuera.config` 97 行、`CSV/_fixed.config` 8 行；
     * default 的 17 个键与 fixed 的 8 个键都被 `emuera.config` 的 96 个键覆盖且值一致，
     * 所以**链合并后的值读数与单层完全相同**，差别只有 `fixed` 层的钉位
     * （判据与逐条清单见 `ConfigChainWireTest` 的语料用例与交付报告）。
     *
     * `CONTRACT-RT2-CFG16C`：传入 [configSnapshot] 时本属性改为从快照派生的只读视图
     * （[snapshotChainOf]）—— 条目表 = 快照 store（同一实例），三层读数如实报
     * [ConfigLayerPresence.ABSENT]（本宿主实例没有读盘，不冒充别人的读数）。
     */
    override val configChain: ConfigChainLoad =
        configSnapshot?.let { snapshotChainOf(base, it.store, analysisMode, ports.files) }
            ?: EmueraConfigParser.loadChainFromDisk(
                base, ConfigStore(), analysisMode = analysisMode,
                files = ports.files, text = ports.text,
            )

    /**
     * `-debug` 时才有的 `debug.config` 层（spec: `Program.cs:142-144`、
     * `ConfigData.cs:667-710`；路径 `Program.DebugDir + "debug.config"`，
     * spec: `ConfigData.cs:34` + `Program.cs:213-215`）。
     *
     * 它是 `DEBUG` 组七条（spec: `ConfigData.cs:152-158`）的**唯一**写入口：主链只查
     * `GetConfigItem`（spec: `:539`），查不到就 `:541` 静默 continue，所以三层文件里
     * 写「デバッグウィンドウ位置X:777」也改不动那一条；反向也一样，本层的键只比
     * `Name`/`Text`（spec: `:330-348`），英文标签形永远落空。两侧都是原版分区＋原版缺陷，
     * 原样保留（ADR-005）。
     *
     * 语料实测：**没有** `debug/` 目录（根下只有 `DEBUG_MODE.bat` 与
     * `Debug Mode (拖曳启动).bat` 两支 `-debug` 启动脚本），故真语料上恒为
     * [ConfigLayerPresence.ABSENT]，`DEBUG` 七条保持注册默认。
     *
     * [configSnapshot] 在位时恒 null：快照是**一次读盘**的产物，调试层若在原读取时
     * 在位则已并入快照 store；本宿主不再去开 `debug.config`（不构成第二次读盘）。
     */
    override val configDebug: ConfigDebugLoad? =
        if (configSnapshot != null) {
            null
        } else if (debugMode) {
            EmueraConfigParser.loadDebugFromDisk(base, ConfigStore(), files = ports.files, text = ports.text)
        } else {
            null
        }

    /**
     * `_Replace.csv` 层（spec: `Process.cs:240-270` → `ConfigData.cs:594-639`）——
     * `REPLACE` 组 16 条（`ConfigData.cs:159-174`）的唯一写入口。
     *
     * 守卫照抄原版 `if (Config.UseReplaceFile && !Program.AnalysisMode && File.Exists(...))`
     * （spec: `Process.cs:240`）：
     *   * `UseReplaceFile` 取**链跑完之后**的条目值（注册默认 true，spec: `ConfigData.cs:47`；
     *     语料 `emuera.config:3` 是 YES）—— 原版 `Config.UseReplaceFile` 由 `Config.SetConfig`
     *     在 `LoadConfig` 末尾写好，`Process.Initialize` 才读它（spec: `ConfigData.cs:494`、
     *     `Process.cs:240`），顺序一致；
     *   * [analysisMode] 为 true 时不读（同一行的 `!Program.AnalysisMode`）。
     * 文件不存在仍返回一个 [ConfigLayerPresence.ABSENT] 的读数对象（与 [configDebug] 同形，
     * 便于把「开关关着」和「文件缺」分开断言）。
     *
     * 解析结果**就地写进 [configChain] 的 store**：原版只有一张进程级条目表，
     * `replaceArray` 与 `configArray` 在同一实例上（spec: `ConfigData.cs:23-27`）；
     * 这里让宿主侧的条目快照先带上 Replace 值，[configOverrides] 与 [applyChainTo]
     * 再分别从同一份记录摊平 / 重放，消费者不会看到两套读数。
     *
     * [configSnapshot] 在位时恒 null：_Replace 的值已并入快照 store（生产读取时由
     * `configReplace` 就地写入链 store），本宿主不再开 `_Replace.csv`。
     *
     * @see EmueraConfigParser.loadReplaceFromDisk
     */
    val configReplace: ConfigReplaceLoad? =
        if (configSnapshot != null) null else loadReplaceFor(base, configChain, analysisMode, ports.files, ports.text)

    /**
     * 宿主级配置覆盖表 = **三层链 + `_Replace.csv` 合并后的值快照**（层序即优先级，
     * `default` → `emuera` → `fixed` → `_Replace.csv`，后层覆盖前层；链的部分见
     * `ConfigData.cs:491-493`，Replace 在原版里晚于 `LoadConfig` 且在 `SetReplace` 前
     * 才写进条目表，spec: `Process.cs:240-270`）。
     * 键取条目标签的**大写英文形**（`AConfigItem.EngText` 在注册期就被 `ToUpperInvariant`，
     * spec: `AConfigItem.cs:22-23`），值取文件里写着的原文（`Trim` 后）。消费侧全部同源：
     * `LangCodec.fromConfig`（码页，`core/expr/FormStringTerm.kt:461`）、
     * Compati 开关族（`core/fn/CompatiOptions.kt:47`）、
     * `LOADTEXT`/`SAVETEXT` 扩展名白名单（`core/fn/HostMethods.kt:329`）、
     * `BARSTR` 填充字符（`core/fn/HostMethods.kt:368` 的 `barChars`）、
     * 存档二进制开关（`core/proc/SystemVariableBootstrap.kt`）、控制台字体与日志行数
     * （`core/proc/GameSession.kt`），以及没实现 [ConfigChainSource] 的宿主下
     * `GETCONFIG` 族的降级播种（`core/fn/ConfigMethods.kt` 的 storeFromHost）。
     *
     * 为什么 Replace 也进这张表：原版这些消费者读的都是 `Config.SetConfig` / `SetReplace`
     * 之后的静态字段（spec: `ConfigData.cs:494` → `Config.cs:296` 起、`:719-741`），
     * 而 `SetReplace` 吃的就是 `replaceArray` 跑完 `LoadReplaceFile` 的条目表；只把 Replace
     * 接进 `GETCONFIG` 而让 `barChars` / 白名单继续读出厂值，就是同一份配置两套读数。
     *
     * 表的形状丢了两件事，逐条登记在交付报告：
     *   * `fixed` 层的**钉位**（`Map` 表达不了 `Fixed`，spec: `ConfigData.cs:493`、`:573-576`）
     *     —— 所以钉位只走 [applyChainTo] 那条通道；
     *   * `EditorArgument` 的**未 Trim 原文**（spec: `ConfigData.cs:566`）。
     *
     * 失败口径（本波合同，与切换前逐项相同）：**任一层**行级解析中止 ⇒ `emptyMap()`，不抛；
     * 三层都不存在同样是 `emptyMap()`。原版是「每层独立 try/catch，抛错的那层保住已解析前缀、
     * 其余层照旧装载」（spec: `ConfigData.cs:579-586`，catch 包在 while 外），本层按合同取更保守的
     * 整表空 —— 半张表会让 `DEFAULT ANSI ENCODING` 一类关键项静默丢值。
     * REPLACE 层的中止不触发这条整表空守卫：原版 `LoadReplaceFile` 的 catch 同样保住前缀
     * （spec: `ConfigData.cs:625-635`），且它写不到 GAME 组任何条目。
     * TODO(verify)：若后续要对齐原版前缀语义，只改 [mergedOverrideMap] 里的中止守卫；
     * [applyChainTo] 那条通道已经是原版口径（逐层独立中止，互不牵连）。
     *
     * `CONTRACT-RT2-CFG16C`：[configSnapshot] 在位时直接取快照的原始条目表（同一次读盘的
     * 另一半），不重摊平、不再读盘 —— 消费这张表的函数层（码页 / Compati / 扩展名白名单 /
     * `SystemSaveInBinary`）与快照 store 不可能分叉。
     */
    override val configOverrides: Map<String, String> =
        configSnapshot?.rawEntries ?: mergedOverrideMap(configChain, configReplace)

    /**
     * 存档目录开关的**交出面**：`UseSaveFolder` 条目现值（注册默认 false，spec: `ConfigData.cs:97`；
     * 语料 `emuera.config:51` 与 `CSV/_default.config:17` 都是 YES）。
     *
     * 原版拿它决定 `SavDir`（spec: `Config.cs:147` 字段、`:367` 取值、`:471-481` 拼目录），
     * 存档路径全部拼在 `SavDir` 上（spec: `VariableEvaluator.cs:2018-2037`）。
     * M4-L l-savefolder 收口后本类的 [checkSaveData] **已经**把它喂进
     * `SaveDataProbe.candidatePaths`（true ⇒ 仅 `sav/`、false ⇒ 仅根目录，
     * `core/save/SaveDataProbe.kt:97-142`），不再走「装配缺失才双候选」的回落。
     */
    val useSaveFolder: Boolean get() = ConfigMethods.useSaveFolder(configChain.store)

    /**
     * `MONEYSTR` 的货币标签 / 位置（`BuiltinHost.moneyLabel` / `moneyLabelFirst`）——
     * 原版是 `Config.MoneyLabel` / `Config.MoneyFirst`（spec: `Config.cs:199`、`:201`），
     * 由 `SetReplace` 从 `replaceArray` 写入（spec: `Config.cs:719-741`），读取点
     * `MoneyStrMethod`（spec: `FunctionMethodCreator.cs:3873-3921`）与 `MONEYLABEL` 伪变量
     * （spec: `VariableData.cs:962-971`）。
     *
     * 读 [configChain] 的条目快照（[configReplace] 在位时已带 `_Replace.csv` 的值），与
     * `GETCONFIG` 的条目表同源；不落回接口默认 `$` / true，否则同一局里 `MONEYSTR(123)`
     * 会印 `$123` 而 `GETCONFIGS("お金の単位")` 给出 `￥` —— 又变成两套读数。
     */
    override val moneyLabel: String get() = configChain.store.itemOf(ConfigKey.MoneyLabel).string()

    override val moneyLabelFirst: Boolean get() = configChain.store.itemOf(ConfigKey.MoneyFirst).bool()

    override fun clockMillis(): Long = clock()

    /**
     * 把开局读到的三层链、调试模式在位时的 `debug.config` 层与 `_Replace.csv` 层重放进
     * 调用方的条目表。
     *
     * 重放而不是重新读盘：两条通道（这张覆盖表与函数层的条目表）因此必然是同一批字节，
     * 层序与 `fix` 开关也照抄 `ConfigData.cs:491-493` 的三次调用。`debug` 层在链之后叠
     * （spec: `Program.cs:95` 的 `LoadConfig` 在前、`:144` 的 `LoadDebugConfig` 在后）；
     * Replace 层在最后（原版 `Process.Initialize` 才 `LoadReplaceFile`，晚于两条配置装载，
     * spec: `Process.cs:240-270`）。
     *
     * **不重复叠加**：Replace 的逐行赋值走 `ConfigItem.tryParse`，`List<long>` 条目每次先清空
     * 再写（spec: `ConfigItem.cs:147-158`），同一批行重放多次结果一致；链层同理由
     * （每层都是「写值」而不是「追加」）。正常路径每个 VM 只调一次（见
     * `ConfigMethods.storeFromHost`：先新建 [ConfigStore] 再重放）。
     *
     * `CONTRACT-RT2-CFG16C`：传入 [configSnapshot] 时**不重放任何文件层** —— 开销为零次读盘、
     * 零次重解析，改为把快照 store 的条目逐项复制到调用方的表（`ConfigItem.copyTo`，
     * 值 + `Fixed` 钉位一起带过去，spec: `ConfigData.cs` 的 `Copy` 同形）。因此
     * `ConfigMethods.storeFromHost` 的优先通道与 [configOverrides] / [moneyLabel] 读到的是
     * 同一份数据；快照里没写到过的条目给出快照的注册默认（也就是原版单实例的那份终值），
     * 而不是本宿主运行态种子值 —— 生产上两者同源（种子也取自同一次读取）。
     */
    override fun applyChainTo(store: ConfigStore): ConfigChainLoad {
        val snapshot = configSnapshot
        if (snapshot != null) {
            for (item in snapshot.store.items) {
                store.item(item.spec.key)?.let { target -> item.copyTo(target) }
            }
            return configChain
        }
        EmueraConfigParser.replayChainOn(configChain, store, analysisMode)
        configDebug?.let { EmueraConfigParser.replayDebugOn(it, store) }
        configReplace?.let { EmueraConfigParser.replayReplaceOn(it, store) }
        return configChain
    }

    override fun readFileBytes(path: String): ByteArray? =
        // 路径级覆盖（v2 FILE）先于盘上读：`SAVECHARA`/`LOADCHARA` 与 `GCREATEFROMFILE`
        // 的字节通道共用同一解析口（[EraA3AssetOverlay.AssetMap.file] 的 `resolveSafeFile` 全闸），
        // 绘制侧 `GameImageFiles.decodeFileByPath` 查的是同一张表 —— 只改一条会让同一路径
        // 在「有的屏换了、有的屏没换」两态之间摇摆（契约 §0.3）。
        // 查不到/不安全 ⇒ overrideFile=null，直接走基础源，一个分支都不变。
        readBytesWithOverrideFallback(
            path = path,
            // mod 层 resolveSafeFile 仍吃 java.io.File（mod/* 本波禁碰），边界处 FQN 转换；
            // 取 absolutePath 后在本宿主内一律走 FileSystemPort，不把 File 传进读盘函数。
            overrideFile = assetOverlay?.file(path)?.resolveSafeFile(java.io.File(base))?.absolutePath,
        )

    /** 存档槽探测按 [saveBase] 解析（与 SAVEDATA 的 RootedSaveFileIo 同根；普通 [fileOps] 仍按语料根）。 */
    override fun saveSlotExists(path: String): Boolean {
        val p = resolveWithCaseFold(ports.files, saveBase, path)
        return p != null && ports.files.isFile(p)
    }

    override fun readSaveSlotBytes(path: String): ByteArray? {
        val p = resolveWithCaseFold(ports.files, saveBase, path)?.takeIf { ports.files.isFile(it) } ?: return null
        return runCatching { ports.files.readBytes(p) }.getOrNull()
    }

    /**
     * 覆盖源读取 + 基础源回落（F-I-05）：[overrideFile] 非空时先读覆盖字节；读取失败
     * （IO 异常 / 目标是目录 / 权限）WARN 后**继续**走基础源，而不是把 `null` 当结果直接返回
     * （旧实现 `runCatching{}.getOrNull()` 吞错并提前 return，基础源永不被尝试）。
     * [overrideFile]=null（无映射 / 不安全 / 不存在）直接走基础源。抽成 internal 便于用
     * 目录等确定性故障注入测回落，无需权限 hack。
     */
    internal fun readBytesWithOverrideFallback(path: String, overrideFile: String?): ByteArray? {
        val overrideBytes = overrideFile?.let {
            runCatching { ports.files.readBytes(it) }.getOrNull()
        }
        if (overrideBytes != null) return overrideBytes
        // 仅在确实尝试过覆盖源但读取失败时留 WARN（overrideFile=null 是无映射，不算失败）。
        if (overrideFile != null) {
            logger.warning("覆盖素材读取失败，回落基础源：$path -> $overrideFile")
        }
        val baseFile = resolveWithCaseFold(ports.files, base, path)
        return baseFile?.takeIf { ports.files.isFile(it) }?.let {
            runCatching { ports.files.readBytes(it) }.getOrNull()
        }
    }

    override fun checkSaveData(no: Long, kind: SaveFileKind): SaveDataCheck? {
        // 槽位候选目录与存在性判定统一收在 SaveDataProbe.candidatePaths
        // （VariableEvaluator.cs:2018-2047 的 getSaveDataPath*）。组长接线（M4-L l-savefolder）：
        // 本宿主本来就装好了三层配置链，所以把 [useSaveFolder] 现值传进去 —— 原版 `SavDir`
        // 是**唯一**一个目录（Config.cs:471-477 的 true ⇒ ExeDir\sav\ / :478-481 的 false ⇒ ExeDir），
        // 另一侧的同名文件不算存在；官方靠 Config.SetConfig 时的 File.Move 迁移旧档
        // （Config.cs:482-485 + :551-590），不靠「两边都读一遍」。
        val found = SaveDataProbe.candidatePaths(this, kind, no, useSaveFolder).any { rel ->
            val p = ports.files.resolve(saveBase, rel)
            p != null && ports.files.isFile(p)
        }
        if (!found) return SaveDataCheck(EraDataState.FILENOTFOUND, "----")
        // 命中真实存档：GAME_ERROR / VIRSION_ERROR / OK 三个分支依赖 registry.gameBase，
        // 宿主接口签名（BuiltinHost.checkSaveData）拿不到变量池，宿主层不猜、不伪造状态码。
        // 返回 null = 「宿主只判定存在性」，函数层（HostMethods 的 CHKDATA）用 SaveDataProbe.check
        // 带着真实 gameBase 补全头探测；只有完全无探测能力的宿主才落到「未接线」抛错。
        return null
    }

    // fn/Builtins.kt 的 BuiltinHost.soundDir 仍钉 java.io.File?（fn/* 本波禁碰）；
    // 这里删 import、体内 FQN 保编译，待音频 lane 把接口根路径改 String + FileSystemPort 后收掉。
    override val soundDir: java.io.File get() = java.io.File(base, "sound")
}

/**
 * 把端口返回的绝对路径转成相对 [base] 的 '/' 分隔路径（[RootedFileOps.list] 的返回口径）。
 * 不在 base 下时原样返回（兜底；正常由 [FileSystemPort.resolve] 越界闸保证不会发生）。
 */
private fun relativizeUnderBase(base: String, abs: String): String {
    val b = base.replace('\\', '/').trimEnd('/')
    val a = abs.replace('\\', '/')
    return if (a.startsWith(b)) a.removePrefix(b).trimStart('/') else a
}

/**
 * 根内解析 + 大小写无关回落（Windows 口径）：精确路径命中优先；落空时逐段在当前目录里找
 * 忽略大小写的同名项（Android/Linux 大小写敏感，游戏语料里存在 `GLOBAL_GOAL_schema.xml`
 * 对 `global_goal_schema.xml` 这类写法）；仍找不到返回原解析结果 —— 写路径照常按调用方
 * 给的名字创建，不改变新建语义。
 */
private fun resolveWithCaseFold(files: FileSystemPort, base: String, path: String): String? {
    val abs = files.resolve(base, path) ?: return null
    if (files.exists(abs)) return abs
    val rel = relativizeUnderBase(base, abs)
    if (rel.startsWith("/") || rel.startsWith("\\")) return abs
    var cur = base
    for (segment in rel.split('/')) {
        if (segment.isEmpty()) continue
        val direct = files.resolve(cur, segment)
        if (direct != null && files.exists(direct)) {
            cur = direct
            continue
        }
        if (!files.isDirectory(cur)) return abs
        val hit = files.list(cur).firstOrNull { it.equals(segment, ignoreCase = true) } ?: return abs
        cur = files.resolve(cur, hit) ?: return abs
    }
    return cur
}

/**
 * 装配根默认压缩端口（仅 jvmMain）。
 *
 * 过渡期兼容：app / platform 的 object 与伴生静态入口（`SidecarSaveBundle.decode`、
 * `RuntimeSnapshot.encodeWithin`）在集成波尚未显式注入 [PlatformPorts] 前，用本默认值保源码
 * 兼容；生产装配应经 [RootedBuiltinHost] 的 `ports` 显式下传，app / platform 调用点由组长
 * 接线（CONTRACT-KMP-IOS-3 §2 规则 3：业务文件禁止 `new Jvm*Port()`，实例化只许在装配根）。
 * 端口无状态，每次调用新建一套，不做单例（与 [JvmPlatformPorts.create] 口径一致）。
 */
fun defaultCompressionPort(): CompressionPort = JvmPlatformPorts.create().compression

/**
 * 装配根默认哈希端口（仅 jvmMain）。用途与 [defaultCompressionPort] 相同：
 * object / 顶层函数入口（SignatureExport、BaseSignatureCatalog、LinkFingerprint、
 * DecisionPipeline、ModRandomApi、ModStorageFingerprint、SaveTransactionIo 等）在集成波
 * 尚未显式注入 [PlatformPorts] 前，用本默认值保源码兼容；生产装配应经 [RootedBuiltinHost]
 * 的 `ports` 显式下传。端口无状态，每次调用新建一套，不做单例。
 */
fun defaultHashingPort(): HashingPort = JvmPlatformPorts.create().hashing

/**
 * 装配根默认文本编解码端口（仅 jvmMain）。用途与 [defaultCompressionPort] 相同：
 * object / 顶层函数入口（DetectedTextDecoder、ManifestCodec、PatchHeader、
 * EntityRefDeclarationCodec、ErbcFormat 等）在集成波尚未显式注入 [PlatformPorts] 前，
 * 用本默认值保源码兼容；生产装配应经 [RootedBuiltinHost] 的 `ports` 显式下传。
 * 端口无状态，每次调用新建一套，不做单例。
 */
fun defaultTextCodecPort(): TextCodecPort = JvmPlatformPorts.create().text

/**
 * 装配根默认文件系统端口（仅 jvmMain）。用途与 [defaultCompressionPort] 相同：
 * app / platform 直接调用的 object 装载器（CsvLoader / GameDataLoader 等）在集成波尚未显式
 * 注入 [PlatformPorts] 前，用本默认值保源码兼容；生产装配应经 [RootedBuiltinHost] 的 `ports`
 * 显式下传。端口无状态，每次调用新建一套，不做单例。
 */
fun defaultFileSystemPort(): FileSystemPort = JvmPlatformPorts.create().files

/**
 * 装配根默认日志端口（仅 jvmMain）。用途与 [defaultFileSystemPort] 相同：object 装载器
 * （ModPatchLoader 等）在集成波尚未显式注入 [PlatformPorts] 前用本默认值保源码兼容；
 * 生产装配应经 [RootedBuiltinHost] 的 `ports` 显式下传。端口无状态，每次调用新建一套。
 */
fun defaultLogPort(): LogPort = JvmPlatformPorts.create().log

/**
 * `_Replace.csv` 的装载守卫（spec: `Process.cs:240` 的
 * `Config.UseReplaceFile && !Program.AnalysisMode && File.Exists(...)`）。
 *
 * [ConfigReplaceLoad] 只在**前两条**过的时候才建；文件是否存在交给
 * [EmueraConfigParser.loadReplaceFromDisk]（缺失返回 `ABSENT` 读数对象，与 `debug.config`
 * 同形）。`UseReplaceFile` 取链跑完后的条目值（注册默认 true，spec: `ConfigData.cs:47`）。
 */
private fun loadReplaceFor(
    base: String,
    load: ConfigChainLoad,
    analysisMode: Boolean,
    files: FileSystemPort,
    text: TextCodecPort,
): ConfigReplaceLoad? =
    if (!analysisMode && load.store.itemOf(ConfigKey.UseReplaceFile).bool()) {
        EmueraConfigParser.loadReplaceFromDisk(base, load.store, load.csvDir, files = files, text = text)
    } else {
        null
    }

/**
 * 三层链 + Replace 层 → 宿主覆盖表，外加**本波失败合同**的守卫：任一层行级解析中止 ⇒ `emptyMap()`。
 *
 * 合并口径全部在 [EmueraConfigParser.toOverrideMap] 里（层序即优先级、只收 `changedValue` 行、
 * 键取大写英文标签、值取原文 Trim；Replace 层最后摊）；这里只保留宿主侧的保守策略。
 *
 * 中止守卫是**宿主面**的选择，不是原版口径：原版每层一个独立的 `try/catch`，抛错的那层保住
 * 已解析前缀、后面的层照旧装载（spec: `ConfigData.cs:579-586`，catch 包在整个 while 外，
 * 三次 `loadConfig` 调用 `:491-493` 彼此独立）。函数层的条目表走
 * [RootedBuiltinHost.applyChainTo]，那条通道已经是原版口径。
 * Replace 层的中止不计入这条守卫（它只写 REPLACE 组，原版同样保前缀，spec: `ConfigData.cs:625-635`）。
 * TODO(verify)：若要让覆盖表也按前缀语义，只删这里的 `abortedAtLine` 守卫。
 */
private fun mergedOverrideMap(load: ConfigChainLoad, replace: ConfigReplaceLoad? = null): Map<String, String> {
    if (load.results.any { it.abortedAtLine != null }) return emptyMap() // 本波合同：整表空，不抛
    return EmueraConfigParser.toOverrideMap(load, replace)
}

/**
 * 快照 store → [ConfigChainLoad] 的**只读视图**（`CONTRACT-RT2-CFG16C`）。
 *
 * 为什么必须伪造一个链对象：`RootedBuiltinHost.configChain` 是公开读数（`ConfigChainWireTest` /
 * `HostContractAuditTest` 直接读层定位与钉位），类型不能改成 nullable。快照路径下本宿主**没有**
 * 读盘，所以三层如实报 [ConfigLayerPresence.ABSENT]、`results` 空表（无逐行记录、无告警）——
 * 不把别人的读取冒充成自己的；`store` 就是快照那一份（同一实例，`fixedKeys` 之类读数照常
 * 从条目表派生），`csvDir` 走字面目录名（不 stat 磁盘，避免这次「不读盘」又夹带一次目录探测）。
 */
private fun snapshotChainOf(
    base: String,
    store: ConfigStore,
    analysisMode: Boolean,
    files: FileSystemPort,
): ConfigChainLoad {
    val csv = files.resolve(base, CSV_DIR_NAME) ?: files.normalize("$base/$CSV_DIR_NAME")
    val layers = listOf(
        ConfigChainLayer(
            ConfigChainRole.DEFAULT, csv, DEFAULT_CONFIG_CANDIDATES,
            ConfigLayerPresence.ABSENT, file = null, resolvedPath = null,
        ),
        ConfigChainLayer(
            ConfigChainRole.EMUERA, base, EMUERA_CONFIG_CANDIDATES,
            ConfigLayerPresence.ABSENT, file = null, resolvedPath = null,
        ),
        ConfigChainLayer(
            ConfigChainRole.FIXED, csv, FIXED_CONFIG_CANDIDATES,
            ConfigLayerPresence.ABSENT, file = null, resolvedPath = null,
        ),
    )
    return ConfigChainLoad(store, layers, emptyList(), csv, analysisMode)
}

/**
 * 独立读一遍三层链 + `_Replace.csv` 并摊平成覆盖表 —— [RootedBuiltinHost.configOverrides] 的无宿主形态。
 *
 * 留着它的唯一理由：`GameBootSmoke`（开局装置）与既有报告口径按「给个目录就要一张表」调用它。
 * 内容与 [RootedBuiltinHost.configOverrides] 同源同口径（同一条链、同一条 Replace、同一个合并器、
 * 同一个中止守卫），差别是它不建宿主、也不带 `-a`/`-debug` 开关 —— 因此 `UseReplaceFile` 与
 * `File.Exists` 两条守卫照走，`analysisMode` 恒为 false。
 *
 * 解码口径与切单层时一致：UTF-8（语料三个文件都带 BOM，BOM 由 [ConfigFile.stripBom] 只在
 * 第 0 行剥）。TODO(verify)：原版无 BOM 时还有「UTF-8 嗅探 → Shift-JIS」两级回落
 * （spec: `EncodingHandler.cs:15-41`），那是 `core/loader` 的探测口径、不在本路文件面内。
 *
 * 可见性：I1（CONTRACT-KMP-IOS-2）后测试装置抽到独立模块 :core-vm-testkit，BootPlayChain
 * 需跨模块调用本无宿主覆盖表加载函数，故由 internal 升 public；内容与 [RootedBuiltinHost.configOverrides]
 * 同源同口径，语义不变。
 */
fun loadConfigOverrides(base: String): Map<String, String> {
    val files = defaultFileSystemPort()
    val text = defaultTextCodecPort()
    val load = EmueraConfigParser.loadChainFromDisk(
        base, ConfigStore(), files = files, text = text,
    )
    return mergedOverrideMap(
        load,
        loadReplaceFor(base, load, analysisMode = false, files = files, text = text),
    )
}
