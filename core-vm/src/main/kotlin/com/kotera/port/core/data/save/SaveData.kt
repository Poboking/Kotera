package com.kotera.port.core.data.save

import com.kotera.port.core.err.CodeEE
import com.kotera.port.core.fn.SaveFileKind
import com.kotera.port.core.vars.GameBaseData
import com.kotera.port.core.vars.VarDef
import com.kotera.port.core.vars.VarType
import com.kotera.port.core.vars.VariableStore

/**
 * 单次读档可新增的角色表字节预算（角色数 × 每角色行字节数）。
 *
 * 二进制存档头里的角色数最大可声明到 `SaveFormat.MAX_CHARA`（1e6），而一个**空**角色块
 * 在负载里只占 1 字节（EOC）；若照单全收地逐行扩容，1e6 个空块（约 1 MiB 档）会要求
 * 数十 GB 的角色列内存（默认 84 列 × 100 元素）—— `OutOfMemoryError` 是 Error，读档链
 * 接不住。预算取与 `SaveFormat.MAX_TOTAL_BYTES` 同量级；超限抛 [CodeEE]（受控失败），
 * 且检查发生在任何角色被删除/新增之前。
 *
 * 合法档读数（2026-12-01 语料 261116、取消整合露米娅 Moe茗 扩展包后）：
 * 168 角色 × 约 278,860 B ≈ **45 MiB**（删包前为 1,194,700 B/角色 ≈ 191 MiB；
 * 差额来自该包的 `MOE_RUMIA_COM_RECORD` 100,000 格字符串与 6 条 `RUMIA_*` 日记数组）。
 * 预算仍保留 256 MiB —— 它防的是「1e6 个空角色块」这类坏档，不是给语料留的额度。
 */
private const val MAX_RESTORE_CHARACTER_BYTES: Long = 256L * 1024 * 1024

/**
 * 存档条目模型（对应原版 `EraSaveDataType` 的十三种值类型 + 分隔符）。
 *
 * 每个条目 = `类型字节 + 变量名（7-bit 字节长度 + UTF-16LE）+ 值`，
 * 布局证据：`EraBinaryDataWriter.WriteWithKey`（EraBinaryDataWriter.cs:83-173）。
 *
 * 整数与字符串数组**行主序压平**（与 .NET 多维数组一致，spec: VariableData.cs:117）：
 * - [IntArray2]：`values[i * dim1 + j]`
 * - [IntArray3]：`values[(i * dim1 + j) * dim2 + k]`
 *
 * 字符串数组保留 `null`（原版跳过项读回为 null，spec: EraBinaryDataReader.cs:481-497）。
 *
 * 浮点四型（[FloatValue]/[FloatArray1]/[FloatArray2]/[FloatArray3]）走的是**另一套编码**：
 * 定长 8 字节小端 IEEE-754、密集无压缩，整数数组那套 0 游程与 `0xFF` 终止符对它们不存在
 * （证据见各类型自己的 KDoc）。压平口径与整数一致：`dim0`/`dim1`/`dim2` 就是档内声明的
 * 各维长度，[FloatArray2.values] 的第 `i * dim1 + j` 项即档内第 i 行第 j 列。
 */
sealed class SaveEntry {
    abstract val key: String

    /** 类型字节 0。 */
    data class IntValue(override val key: String, val value: Long) : SaveEntry()

    /** 类型字节 1。长度由 `values.size` 决定（原版先写 Int32 长度）。 */
    data class IntArray1(override val key: String, val values: LongArray) : SaveEntry()

    /** 类型字节 2。 */
    data class IntArray2(
        override val key: String,
        val dim0: Int,
        val dim1: Int,
        val values: LongArray,
    ) : SaveEntry()

    /** 类型字节 3。 */
    data class IntArray3(
        override val key: String,
        val dim0: Int,
        val dim1: Int,
        val dim2: Int,
        val values: LongArray,
    ) : SaveEntry()

    /**
     * 类型字节 0x04（`EraSaveDataType.Float`）。
     *
     * 落盘 = 8 字节小端 IEEE-754 `double`，**不走**整数那套变长整数：
     * `writer.Write((double)v)`（EraBinaryDataWriter.cs:132-137，.NET `BinaryWriter.Write(double)`
     * 即 8 字节 LE）；读侧 `reader.ReadDouble()` 同宽（EraBinaryDataReader.cs:170/:283-285）。
     */
    data class FloatValue(override val key: String, val value: Double) : SaveEntry()

    /**
     * 类型字节 0x05（`FloatArray`）。长度前缀是定长 Int32，其后**逐个** 8 字节 double，
     * 全零元素照常落盘（原版 `for (i…) writer.Write(arr[i])`，EraBinaryDataWriter.cs:138-146）。
     * 与 [IntArray1] 不同：**没有 0 游程压缩、也没有结尾的 `0xFF`**。
     */
    data class FloatArray1(override val key: String, val values: DoubleArray) : SaveEntry()

    /** 类型字节 0x06（`FloatArray2D`）。先两个 Int32 维度，再 `dim0 * dim1` 个 double，行主序密集。 */
    data class FloatArray2(
        override val key: String,
        val dim0: Int,
        val dim1: Int,
        val values: DoubleArray,
    ) : SaveEntry()

    /** 类型字节 0x07（`FloatArray3D`）。先三个 Int32 维度，再 `dim0 * dim1 * dim2` 个 double，行主序密集。 */
    data class FloatArray3(
        override val key: String,
        val dim0: Int,
        val dim1: Int,
        val dim2: Int,
        val values: DoubleArray,
    ) : SaveEntry()

    /** 类型字节 16。null 值在写侧落成空串（EraBinaryDataWriter.cs:334-344）。 */
    data class StrValue(override val key: String, val value: String) : SaveEntry()

    /** 类型字节 17。 */
    data class StrArray1(override val key: String, val values: Array<String?>) : SaveEntry()

    /** 类型字节 18。 */
    data class StrArray2(
        override val key: String,
        val dim0: Int,
        val dim1: Int,
        val values: Array<String?>,
    ) : SaveEntry()

    /** 类型字节 19。 */
    data class StrArray3(
        override val key: String,
        val dim0: Int,
        val dim1: Int,
        val dim2: Int,
        val values: Array<String?>,
    ) : SaveEntry()

    /** 类型字节 32。保持插入序（原版 .NET Dictionary 无删除时即插入序）。 */
    data class MapValue(override val key: String, val entries: List<Pair<String, String>>) : SaveEntry()

    /** 类型字节 33。`xml` = `XmlDocument.OuterXml` 原文。 */
    data class XmlValue(override val key: String, val xml: String) : SaveEntry()

    /** 类型字节 34。两段 .NET `DataTable.WriteXmlSchema` / `WriteXml` 产物。 */
    data class DataTableValue(
        override val key: String,
        val schemaXml: String,
        val dataXml: String,
    ) : SaveEntry()

    /** 类型字节 253：角色块内的用户自定义变量分界（CharacterData.cs:545-555）。 */
    object Separator : SaveEntry() {
        override val key: String get() = ""
    }
}

/**
 * 浮点条目写回变量池的接缝。
 *
 * 形状刻意照抄 [VariableStore.writeInt]（`key` + 逐维下标 + 值），实际接线点见
 * [FileSystemOps] 的 `loadData` / `loadGlobal`（传入 `store::writeFloat`）。
 * 签名对不上时只改这一处，存档层的编解码与容错规则不受影响。
 *
 * 只需要写、不需要读：原版浮点装载全程不回读旧值（VariableData.cs:1486-1554），
 * 「文件比声明短 → 尾段保持原值」是靠**不写**实现的。
 */
fun interface FloatSink {
    fun writeFloat(key: String, index: LongArray, value: Double)
}

/**
 * 一份解析后的存档（二进制格式）。
 *
 * 字段与写入顺序一一对应 `VariableEvaluator.SaveToStreamBinary`
 * （VariableEvaluator.cs:2591-2607）：
 * ```
 * header(魔数,1808,0) | fileType | uniqueCode | scriptVersion | text
 *   NORMAL/CHARVAR: 角色数 + 每个角色（条目…, EOC=0xFE）
 *   NORMAL/GLOBAL/VAR: 全局条目…, EOF=0xFF
 *   NORMAL/GLOBAL: EM 条目…, EOF=0xFF
 * ```
 * 注意 `GLOBAL` 没有角色数（VariableEvaluator.cs:2483-2493），`CHARVAR` 只有角色块
 * （VariableEvaluator.cs:2248-2275），`VAR` 只有全局条目（VariableEvaluator.cs:2332-2353）。
 *
 * [sourceFile] / [sourcePayload] 是**未改动时的原样回写**依据：见 [SaveFormat.write] 的说明。
 *
 * [version] 只是**读入时容器头里那个 UInt32 的留档**（[SaveFormat.VERSION] 恒 1808，非 1808 的
 * 容器在读侧就被拒收）；写侧不吃它 —— 原版 `WriteHeader` 把 `1808u` 写死
 * （EraBinaryDataWriter.cs:45），与存档内容里的 [scriptVersion] 是两个互不相干的字段。
 */
class SaveData(
    val fileType: SaveFileKind,
    val uniqueCode: Long,
    val scriptVersion: Long,
    val text: String,
    val characters: List<List<SaveEntry>> = emptyList(),
    val variables: List<SaveEntry> = emptyList(),
    val emData: List<SaveEntry> = emptyList(),
    val compressed: Boolean = true,
    /** 读入时容器头的版本字段（只认 1808）；写侧恒按常量 1808 落盘，与本值无关（EraBinaryDataWriter.cs:45）。 */
    val version: Int = SaveFormat.VERSION,
    /**
     * 二进制读侧按 `keepKey` 丢弃的**顶层变量键**（M1-2）：值没留下、不建数组，
     * 键名留在这里供 `applyTo` 的「未声明键」报告使用（域由 [fileType] 定）。
     * 文本格式不筛键，恒为空（未知条目会作为普通条目进 [variables]）。
     */
    val droppedVariables: List<String> = emptyList(),
    /** 同 [droppedVariables]，角色块内被丢弃的键。 */
    val droppedCharacterVariables: List<String> = emptyList(),
    internal val sourceFile: ByteArray? = null,
    internal val sourcePayload: ByteArray? = null,
) {
    /**
     * 顶层**未认领**条目（`keepKey` 判 false）的原始编码切片，保持读入原序（L15 / ADR-005 例外）。
     *
     * - 读侧 [SaveFormat.read] 在丢弃未知键时截下「类型字节 + 键名 + 值」的原始字节，
     *   不解析、不重编码（见 [UnclaimedSaveEntry]）；
     * - 写侧 [SaveFormat.writePayload] 在已知变量之后、`EOF` 之前逐条原样回写；
     * - 缺省空表 ⇒ 无未知键的档逐字节不变；**顶层之外**的域不进本字段：角色块走
     *   [unclaimedCharacterVariables]（L17），EM 段仍按原版丢弃。
     *
     * 为什么不进构造参数：构造参数表已触发 `LongParameterList`（见 detekt baseline 的
     * 既有登记），再添一参会让「加一个缺省空字段」去改写整条 baseline；这里用类体属性 +
     * `internal set`，读侧装载后一次性赋值，对外仍是只读视图。
     */
    var unclaimedVariables: List<UnclaimedSaveEntry> = emptyList()
        internal set

    /**
     * **角色块**内未认领条目的原始编码切片（L17 / L23，ADR-005 例外第二波），按该块内 `NO`
     * 条目的数值分桶，桶内保持读入原序；每条切片自带块内相位 [UnclaimedCharaEntry.phase]。
     *
     * - 读侧 [SaveFormat.read] 在普通存档（`SaveFileKind.NORMAL`）的角色块里截取被 `keepKey`
     *   拒绝的条目，相位以块内 `Separator` 为界（之前 = 系统项、之后 = 用户项）；`CHARVAR`
     *   角色档与 EM 段不捕获（见 [SaveUnclaimedPassthrough] 类 KDoc）；
     * - 写侧 [SaveFormat.writePayload] 在**同一 `NO` 的角色块**里按相位放回：SYSTEM 落
     *   `Separator` 之前、USER 落 `Separator` 之后（块里没有 `Separator` 而存在 USER 切片时
     *   补一个）；当前档里没有这个 `NO` 的块 ⇒ 该桶不写（不新建角色块、不改已知条目）；
     * - 缺省空表 ⇒ 无角色块未知键的档逐字节不变。
     *
     * 为什么不按块位置（列表下标）绑定：角色顺序/数量在「读档 → 存档」之间可能变化
     * （ADDCHARA / DELCHARA / 排序），位置绑定会把切片挂到**别人**身上 —— 比丢失更坏。
     * `NO` 是原版角色登记号，是块内唯一稳定的身份项。
     *
     * 为什么还要相位：原版读侧 `CharacterData.LoadFromStreamBinary` 在 `case Separator:`
     * 之后只认 `UserDefinedCharaVariableToken`（`CharacterData.cs:702-720`）；系统项切片
     * 落到用户段（或反之）会在同名变量将来被重新声明时落到错误的查找分支而被丢 ——
     * 文件里有键、运行期读不到。
     */
    var unclaimedCharacterVariables: Map<Long, List<UnclaimedCharaEntry>> = emptyMap()
        internal set

    /**
     * 因**身份不可判定**而整块丢弃的角色块未认领键名（L17，只用于留痕）。
     *
     * 三种来源：块内 `NO` 缺失、块内 `NO` 重复、唯一 `NO` 不是整数标量；以及两个以上角色块
     * 解出同一个 `NO`（桶键撞车）。**不进** [droppedCharacterVariables] 的报告
     * —— 那一条仍只报「当前游戏没声明」的键名清单（L12 口径不变）。
     */
    var unclaimedCharacterDroppedKeys: List<String> = emptyList()
        internal set

    /**
     * **EM 段**（Map / Xml / DataTable）里被接受集拒绝的条目的原始编码切片
     * （L28 / ADR-005 例外第三波），保持读入原序。
     *
     * - 读侧 [SaveFormat.read] 在传入 EM 接受谓词（`emKeepKey`）时，对 `Map/Xml/DT`
     *   三类标签按容器名判：不在接受集里的名字**只走标签、不建值对象**，把
     *   「类型字节 + 容器名 + 值」的原始字节截进本字段（复用 [UnclaimedSaveEntry] 的形状：
     *   `bytes` = 类型字节起到值末字节）。`emKeepKey` 为 null（旧签名）时本字段恒空，
     *   与改动前逐字等价 —— 未知名仍被完整解析进 [emData] 后由池侧丢弃。
     * - 写侧 [SaveFormat.writePayload] 在 [emData] 的已知条目之后、EM 段的 `EOF` **之前**
     *   逐条原样回写；`SaveCapture.emitNormal` / `emitGlobal` 走同一个插入点。
     * - 缺省空表 ⇒ 无未知 EM 条目的档逐字节不变。
     *
     * 为什么与 [unclaimedVariables] 分字段：EM 名是**容器名**（`SAVE_MAPS/SAVE_XMLS/SAVE_DTS`
     * 声明的名字，`ConstantData.cs:1311-1316` 一族），不是变量名；写回位置也在另一个段
     * （变量段 `EOF` 之后、EM 段 `EOF` 之前）。混进变量段会造出原版读不回来的档。
     *
     * 为什么不进 [RestoreReport]：EM 名不是变量，报告只收「变量」（原版对这些名字本就
     * 读完即丢，`VariableData.cs:4095-4124` 的 `Contains` 守卫）；本例外只补文件层面的保留。
     * 2026-11-15 起报告只作内部读数，不再有玩家面上屏通道（原版读档全程静默，
     * `VariableData.cs:1418-1426`）。
     */
    var unclaimedEmData: List<UnclaimedSaveEntry> = emptyList()
        internal set

    /** 便捷入口：把存档还原进变量池。返回实际写入/跳过的条目数。 */
    fun applyTo(
        store: VariableStore,
        restoreCharacters: Boolean = true,
        setLastLoad: Boolean = true,
        /**
         * 浮点写回面；`null` = 变量池还没有浮点存储（路 [f1] 未合并时的默认），
         * 此时浮点条目**按 skipped 计数**而不是静默丢弃 —— 与 [FloatSink] 的接线点一一对应。
         */
        floatSink: FloatSink? = null,
    ): RestoreReport {
        var applied = 0
        var skipped = 0
        // M1-2：三域「未声明键」清单（仅变量池查不到定义的键；类型/维度不符只进 skipped）。
        // 顶层条目按 fileType 分域：global.sav / var_*.dat 的顶层是全局变量，普通档是 normal 域。
        // 二进制读侧按 keepKey 丢弃的键值已不建数组，键名从 dropped* 直接并进来。
        val unclaimedNormal = sortedSetOf<String>()
        val unclaimedGlobal = sortedSetOf<String>()
        val unclaimedChara = sortedSetOf<String>().apply { addAll(droppedCharacterVariables) }
        val globalTop = fileType == SaveFileKind.GLOBAL || fileType == SaveFileKind.VAR
        val topLevelUnclaimed = if (globalTop) unclaimedGlobal else unclaimedNormal
        topLevelUnclaimed.addAll(droppedVariables)
        fun account(e: SaveEntry, charPos: Long?, report: MutableSet<String>) {
            when (applyEntry(store, e, charPos, floatSink)) {
                EntryOutcome.APPLIED -> applied++
                EntryOutcome.UNKNOWN -> {
                    skipped++
                    report += e.key
                }
                EntryOutcome.SKIPPED -> skipped++
            }
        }

        // 伪变量 LASTLOAD_VERSION / LASTLOAD_TEXT 的赋值点（VariableEvaluator.cs:2627-2629）。
        // LOADDATA 写它们；LOADCHARA 不写（LoadChara 全程不碰 LASTLOAD_*，:2285-2330），
        // 故角色存档还原时传 setLastLoad = false。
        if (setLastLoad) {
            store.lastLoadVersion = scriptVersion
            store.lastLoadText = text
        }

        var charBase = 0
        if (restoreCharacters && (fileType == SaveFileKind.NORMAL || fileType == SaveFileKind.CHARVAR)) {
            // 先按「角色数 × 每行字节」判预算，再做任何删除/新增（口径与流式读档共用
            // [checkCharaBudget]，见其 KDoc）。
            checkCharaBudget(store, characters.size)
            if (fileType == SaveFileKind.NORMAL) store.deleteAllCharacters()
            charBase = store.characters.count
            repeat(characters.size) { store.characters.addBare() }
            for ((ci, block) in characters.withIndex()) {
                val pos = (charBase + ci).toLong()
                for (e in block) {
                    if (e is SaveEntry.Separator) continue
                    account(e, pos, unclaimedChara)
                }
            }
        } else if (restoreCharacters) {
            skipped += characters.sumOf { it.size }
        }

        for (e in variables) {
            account(e, null, topLevelUnclaimed)
        }
        // Map/Xml/DT 由各自的池消费（A2/A3），存档层只负责原样保留（不属「未声明键」）。
        skipped += emData.size

        return RestoreReport(
            applied = applied,
            skipped = skipped,
            characters = characters.size,
            unclaimedNormal = unclaimedNormal.toList(),
            unclaimedGlobal = unclaimedGlobal.toList(),
            unclaimedChara = unclaimedChara.toList(),
        )
    }

    companion object {

        /** 单条目写回结局（M1-2 区分「未声明」与「已声明但不符」）。 */
        internal enum class EntryOutcome {
            APPLIED,
            SKIPPED,
            UNKNOWN,
        }

        /**
         * 角色表还原预算闸：按「角色数 × 每行字节」判预算，超限抛 [CodeEE]（受控失败）。
         * 检查必须发生在任何删除/新增之前 —— 角色数来自档头，与负载大小脱钩
         * （1e6 个空块 ≈ 1 MiB），不判就可能 OOM。合法档读数见
         * [MAX_RESTORE_CHARACTER_BYTES] 的 KDoc（261116 取消整合露米娅扩展包后是
         * 168 × 约 278,860 B ≈ 45 MiB；含该包时曾达 191 MiB）。
         *
         * L15 单源：[applyTo] 的整表替换段与 `FileSystemOps` 流式读档共用本闸。
         */
        internal fun checkCharaBudget(store: VariableStore, rows: Int) {
            if (rows <= 0) return
            val rowBytes = store.characters.rowBytes()
            if (rowBytes > 0 && rows.toLong() > MAX_RESTORE_CHARACTER_BYTES / rowBytes) {
                throw CodeEE(
                    "存档角色数 $rows 超过可还原上限（每角色 $rowBytes 字节，" +
                        "预算 $MAX_RESTORE_CHARACTER_BYTES 字节）",
                )
            }
        }

    /**
     * 单条目写回变量池（companion = **无实例态**：流式读档在 `SaveData` 对象树尚未建成时
     * 也能逐条写回 —— 这是把 168 角色档的 `LongArray` 对象树（真机 OOM 现场约 131 MiB）
     * 从「一次性全建再 applyTo」压到「一次一条」的唯一接线点，见 [SaveFormat.readStreaming]）。
     *
     * 未知变量（存档里有、当前游戏没声明）与类型/维度不符一律返回 false 而不是抛错——
     * 原版 `LoadVariableBinary` 对未知键也是「读掉值再丢弃」（VariableData.cs:4081-4160）。
     *
     * 两个口径对齐原版：
     * - 查找只用**静态用户变量**（`userVar(key, null)`）：原版 `LoadVariableBinary` 走
     *   `GetVariableType` 的固定排除表，函数内 `#DIM PRIVATE` / 局部变量从不参与存档还原
     *   （VariableData.cs:4089-4091 排除 IsPrivate/IsLocal/IsCalc）；运行期帧里若有同名
     *   私有变量，按名查找会错把存档值写进帧里。
     * - `isConst` 条目跳过：原版常量变量 `IsConst` 不带 setter、存档读取同样排除
     *   （VariableData.cs:4089-4091 的排除条件含常量路径）。
     *
     * needInit 尾段清零：原版已知变量一律 `needInit: true` 读入（VariableData.cs:4145-4206），
     * 读到文件 EOF 记号后把「文件长度 ≤ 当前声明长度」的剩余元素清零/置 null
     * （EraBinaryDataReader.cs:161-166 一维、:270-277 二维、:430-437 三维、:501-506 字符串一维
     * 置 null——移植侧按已登记偏离把 null 落成空串，spec/save-format.md:47）；
     * 但若声明尺寸**小于**文件尺寸，原版走临时数组、只把 min 区域拷回，
     * 剩余部分**保留旧值**（EraBinaryDataReader.cs:114-118 临时数组、:172-173 / :280-291 / :447-458
     * 拷回 min 区域）。因此移植侧的清零必须以「各维 store ≥ 各维 file」为前提，
     * 否则会把原版会保留的旧值抹掉。
     */
    internal fun applyEntry(store: VariableStore, e: SaveEntry, charPos: Long?, floatSink: FloatSink?): EntryOutcome =
        when {
            e is SaveEntry.Separator || e is SaveEntry.MapValue ||
                e is SaveEntry.XmlValue || e is SaveEntry.DataTableValue -> EntryOutcome.SKIPPED
            else -> {
                // 只在系统注册表与静态用户变量里找（见 KDoc 的排除表口径）。
                // 查不到 = 档里有、当前游戏没声明 ⇒ 三域未声明键（M1-2），进 RestoreReport 清单。
                val def = store.registry.def(e.key) ?: store.userVar(e.key, null)?.def
                when {
                    def == null -> EntryOutcome.UNKNOWN
                    applyDefined(store, e, charPos, floatSink, def) -> EntryOutcome.APPLIED
                    else -> EntryOutcome.SKIPPED
                }
            }
        }

    /** 已解析到声明的写回半边；返回是否真正落进变量池（类型/维度不符 = false）。 */
    private fun applyDefined(
        store: VariableStore,
        e: SaveEntry,
        charPos: Long?,
        floatSink: FloatSink?,
        def: VarDef,
    ): Boolean {
        if (def.isConst) return false
        if (charPos != null && !def.isCharacterData) return false
        if (charPos == null && def.isCharacterData) return false

        val wantStr = e is SaveEntry.StrValue || e is SaveEntry.StrArray1 ||
            e is SaveEntry.StrArray2 || e is SaveEntry.StrArray3
        val wantFloat = e is SaveEntry.FloatValue || e is SaveEntry.FloatArray1 ||
            e is SaveEntry.FloatArray2 || e is SaveEntry.FloatArray3
        // 三型互斥：原版每个 case 都先验 `vToken.IsInteger / IsString / IsFloat` 再加
        // `Dimension` 相符（VariableData.cs:1429-1554），不符即「读掉值再丢弃」。
        // 早先只有 `(type == STR) != wantStr` 两型判据，FLOAT 声明会被 INT 条目蒙混过关。
        val entryType = when {
            wantFloat -> VarType.FLOAT
            wantStr -> VarType.STR
            else -> VarType.INT
        }
        if (def.type != entryType) return false
        val fs = floatSink

        /** 角色变量前置角色位置；全局变量无前置。 */
        fun indices(vararg rest: Long): LongArray =
            if (charPos != null) longArrayOf(charPos) + rest else longArrayOf(*rest)

        /** 数组写入按当前声明尺寸截断（原版尺寸不足时会扩容，本层不扩容）。 */
        fun intAt(i: Long, v: Long): Boolean {
            if (def.dims.isEmpty()) return false
            if (i < 0 || i >= def.dims[0]) return false
            store.writeInt(e.key, indices(i), v)
            return true
        }

        return when (e) {
            is SaveEntry.IntValue -> {
                if (def.dims.isNotEmpty()) return false
                store.writeInt(e.key, indices(), e.value); true
            }
            is SaveEntry.IntArray1 -> {
                if (def.dims.size != 1) return false
                // needInit：声明长度 ≥ 文件长度时，文件内容之后的尾段全清零
                // （EraBinaryDataReader.cs:161-166，EOF 后 for(; i < num2; i++) refArray[i] = 0）。
                val d0 = def.dims[0]
                var n = 0
                for (i in 0 until d0) {
                    val v = if (i < e.values.size) e.values[i] else 0L
                    if (intAt(i.toLong(), v)) n++
                }
                n > 0 || e.values.isEmpty()
            }
            is SaveEntry.IntArray2 -> {
                if (def.dims.size != 2) return false
                val d0 = def.dims[0]
                val d1 = def.dims[1]
                var n = 0
                for (i in 0 until minOf(e.dim0, d0)) {
                    for (j in 0 until minOf(e.dim1, d1)) {
                        store.writeInt(e.key, indices(i.toLong(), j.toLong()), e.values[i * e.dim1 + j])
                        n++
                    }
                }
                // 行尾 + 末尾整行清零，但仅在 store 各维 ≥ file 各维时
                // （EraBinaryDataReader.cs:270-277；声明更小时原版走临时数组、
                // 只拷回 min 区域、其余保留旧值，:280-291）。
                if (d0 >= e.dim0 && d1 >= e.dim1) {
                    for (i in 0 until d0) {
                        val jFrom = if (i < e.dim0) e.dim1 else 0
                        for (j in jFrom until d1) {
                            store.writeInt(e.key, indices(i.toLong(), j.toLong()), 0L)
                            n++
                        }
                    }
                }
                n > 0 || e.values.isEmpty()
            }
            is SaveEntry.IntArray3 -> {
                if (def.dims.size != 3) return false
                val d0 = def.dims[0]
                val d1 = def.dims[1]
                val d2 = def.dims[2]
                var n = 0
                for (i in 0 until minOf(e.dim0, d0)) {
                    for (j in 0 until minOf(e.dim1, d1)) {
                        for (k in 0 until minOf(e.dim2, d2)) {
                            store.writeInt(
                                e.key, indices(i.toLong(), j.toLong(), k.toLong()),
                                e.values[(i * e.dim1 + j) * e.dim2 + k],
                            )
                            n++
                        }
                    }
                }
                // 同二维：清零以 store 各维 ≥ file 各维为前提（EraBinaryDataReader.cs:430-437）。
                if (d0 >= e.dim0 && d1 >= e.dim1 && d2 >= e.dim2) {
                    for (i in 0 until d0) {
                        val jFrom = if (i < e.dim0) e.dim1 else 0
                        for (j in jFrom until d1) {
                            val kFrom = if (i < e.dim0 && j < e.dim1) e.dim2 else 0
                            for (k in kFrom until d2) {
                                store.writeInt(e.key, indices(i.toLong(), j.toLong(), k.toLong()), 0L)
                                n++
                            }
                        }
                    }
                }
                n > 0 || e.values.isEmpty()
            }
            // ---------------- 浮点四型（VariableData.cs:1486-1554）----------------
            // 三条与整数数组**不同**的容错口径，逐条照抄原版，不做「顺手对齐」：
            // 1. 尾段不清零。整数数组在「声明 ≥ 文件」时把多余元素清 0（needInit），
            //    浮点只写 `min(文件, 声明)` 区间、区间之后一个字节都不碰
            //    （VariableData.cs:1510-1512 只 `reader.ReadDouble()` 丢弃）⇒ 声明更长时尾段**保持旧值**。
            // 2. 多维按**流位置**落位，不按档内下标。原版是
            //    `for i0 < min(d0,arr0) for i1 < min(d1,arr1) arr[i0,i1] = reader.ReadDouble()`
            //    （:1526-1529）：档内行宽是 d1，读进去却按 `len1` 摆 ⇒ 声明比档窄时整块错位斜铺。
            //    这是原版的既有行为（ADR-005 原样复刻），不是移植侧的偏离。
            // 3. 丢弃量按 `dim0*dim1(*dim2) - len0*len1(*len2)` 计（:1530 / :1551），
            //    本层已在解码时把整段读进 [values]，多余尾部天然不进变量池。
            is SaveEntry.FloatValue -> {
                if (fs == null || def.dims.isNotEmpty()) return false
                fs.writeFloat(e.key, indices(), e.value); true
            }
            is SaveEntry.FloatArray1 -> {
                if (fs == null || def.dims.size != 1) return false
                val d0 = def.dims[0]
                val n = minOf(e.values.size, d0)
                for (i in 0 until n) fs.writeFloat(e.key, indices(i.toLong()), e.values[i])
                n > 0 || e.values.isEmpty()
            }
            is SaveEntry.FloatArray2 -> {
                if (fs == null || def.dims.size != 2) return false
                val len0 = minOf(e.dim0, def.dims[0])
                val len1 = minOf(e.dim1, def.dims[1])
                for (i in 0 until len0) {
                    for (j in 0 until len1) {
                        fs.writeFloat(e.key, indices(i.toLong(), j.toLong()), e.values[i * len1 + j])
                    }
                }
                len0 * len1 > 0 || e.values.isEmpty()
            }
            is SaveEntry.FloatArray3 -> {
                if (fs == null || def.dims.size != 3) return false
                val len0 = minOf(e.dim0, def.dims[0])
                val len1 = minOf(e.dim1, def.dims[1])
                val len2 = minOf(e.dim2, def.dims[2])
                for (i in 0 until len0) {
                    for (j in 0 until len1) {
                        for (k in 0 until len2) {
                            fs.writeFloat(
                                e.key, indices(i.toLong(), j.toLong(), k.toLong()),
                                e.values[(i * len1 + j) * len2 + k],
                            )
                        }
                    }
                }
                len0 * len1 * len2 > 0 || e.values.isEmpty()
            }
            is SaveEntry.StrValue -> {
                if (def.dims.isNotEmpty()) return false
                store.writeStr(e.key, indices(), e.value); true
            }
            is SaveEntry.StrArray1 -> {
                if (def.dims.size != 1) return false
                // needInit：整个声明范围写满——文件内容之后置 null，移植侧按登记偏离落空串
                // （EraBinaryDataReader.cs:501-506 置 null；spec/save-format.md:47）。
                val d0 = def.dims[0]
                var n = 0
                for (i in 0 until d0) {
                    val v = if (i < e.values.size) (e.values[i] ?: "") else ""
                    store.writeStr(e.key, indices(i.toLong()), v)
                    n++
                }
                n > 0 || e.values.isEmpty()
            }
            is SaveEntry.StrArray2 -> {
                if (def.dims.size != 2) return false
                val d0 = def.dims[0]
                val d1 = def.dims[1]
                var n = 0
                for (i in 0 until minOf(e.dim0, d0)) {
                    for (j in 0 until minOf(e.dim1, d1)) {
                        store.writeStr(
                            e.key, indices(i.toLong(), j.toLong()),
                            e.values[i * e.dim1 + j] ?: "",
                        )
                        n++
                    }
                }
                if (d0 >= e.dim0 && d1 >= e.dim1) {
                    for (i in 0 until d0) {
                        val jFrom = if (i < e.dim0) e.dim1 else 0
                        for (j in jFrom until d1) {
                            store.writeStr(e.key, indices(i.toLong(), j.toLong()), "")
                            n++
                        }
                    }
                }
                n > 0 || e.values.isEmpty()
            }
            is SaveEntry.StrArray3 -> {
                if (def.dims.size != 3) return false
                val d0 = def.dims[0]
                val d1 = def.dims[1]
                val d2 = def.dims[2]
                var n = 0
                for (i in 0 until minOf(e.dim0, d0)) {
                    for (j in 0 until minOf(e.dim1, d1)) {
                        for (k in 0 until minOf(e.dim2, d2)) {
                            store.writeStr(
                                e.key, indices(i.toLong(), j.toLong(), k.toLong()),
                                e.values[(i * e.dim1 + j) * e.dim2 + k] ?: "",
                            )
                            n++
                        }
                    }
                }
                if (d0 >= e.dim0 && d1 >= e.dim1 && d2 >= e.dim2) {
                    for (i in 0 until d0) {
                        val jFrom = if (i < e.dim0) e.dim1 else 0
                        for (j in jFrom until d1) {
                            val kFrom = if (i < e.dim0 && j < e.dim1) e.dim2 else 0
                            for (k in kFrom until d2) {
                                store.writeStr(e.key, indices(i.toLong(), j.toLong(), k.toLong()), "")
                                n++
                            }
                        }
                    }
                }
                n > 0 || e.values.isEmpty()
            }
            is SaveEntry.MapValue, is SaveEntry.XmlValue, is SaveEntry.DataTableValue, SaveEntry.Separator -> false
        }
    }
    } // companion object（checkCharaBudget / applyEntry 无实例态，流式读档直调）
}

/**
 * [SaveData.applyTo] 的统计。
 *
 * @property applied  成功写进变量池的条目数
 * @property skipped  当前游戏不认识 / 类型不符 / 由其它池消费的条目数
 * @property characters 存档中的角色数
 * @property unclaimedNormal 顶层档内**变量池查不到定义**的键（normal 域；排序去重）
 * @property unclaimedGlobal 同上（global 域；来自 global.sav 的顶层条目）
 * @property unclaimedChara 同上（角色块内的未声明键；排序去重）
 */
data class RestoreReport(
    val applied: Int,
    val skipped: Int,
    val characters: Int,
    val unclaimedNormal: List<String> = emptyList(),
    val unclaimedGlobal: List<String> = emptyList(),
    val unclaimedChara: List<String> = emptyList(),
)
