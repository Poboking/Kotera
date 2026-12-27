package com.kotera.port.core.vars

import com.kotera.port.core.compat.RelationMasternamePolicy
import com.kotera.port.core.host.IdentityKeyMap
import com.kotera.port.spi.HostEnvPort
import com.kotera.port.core.debug.DebugErrorCode
import com.kotera.port.core.debug.LocalElemPage
import com.kotera.port.core.debug.LocalKind
import com.kotera.port.core.debug.LocalPage
import com.kotera.port.core.debug.LocalVarView
import com.kotera.port.core.entity.ICharaSlotProjector
import com.kotera.port.core.entity.VirtualCharaIndexResolver
import com.kotera.port.core.err.RAND_TOKEN_CLAMP_KIND
import com.kotera.port.core.err.SafeArithmetic
import com.kotera.port.core.err.clampWarnings
import com.kotera.port.core.err.randTokenClampMessage
import com.kotera.port.core.expr.OperandType
import com.kotera.port.core.expr.VarInfo
import com.kotera.port.core.expr.VariableHandles
import com.kotera.port.core.expr.VariableReader
import com.kotera.port.core.expr.VariableWriter
import kotlin.concurrent.Volatile

/**
 * 下标暂存池的嵌套深度上限（`VariableStore.borrowIndices` 的分槽基数）。
 *
 * 8 层足够覆盖语料里最深的下标嵌套（下标表达式里再套带下标的变量访问，实测最深 3 层）；
 * 超过就退回分配，只影响那一次，不影响借还配对。
 */
private const val SCRATCH_DEPTH = 8

/**
 * 「变量名 → 定义」绑定缓存的槽数（直接映射，2 的幂）。
 *
 * 语料里不同的变量名有 2 万余个，但**热**名字（`CFLAG`/`TALENT`/`BASE`/`LOCAL`/`GMF_*`…）
 * 只有几百个，512 槽足以把热集常驻；槽冲突只损失一次重查，不会给结果。
 *
 * ⚠ 别为了降冲突把它加大：三个平行数组按 `hashCode and MASK` **随机**取下标，槽数一上去
 * 每个数组就是几十 KB，热路径从「整表常驻 L1」退化成逐次 L1 miss。2026-10-27 实测
 * 4096 槽（≈116 KB）比 512 槽（≈12 KB）**慢 12%**（同窗口配对 median 431.0 → 484.2 ns/指令）。
 */
private const val BIND_SLOTS = 512
private const val BIND_MASK = BIND_SLOTS - 1

/** 绑定缓存的「查过、确实不存在」哨兵（与 null 区分：null 表示这一槽还没填）。 */
private val BIND_MISSING: Any = Any()

/** `localPage` 单页变量条数硬上限（宿主分页；超了给 `E_BAD_RANGE`，不静默截断）。 */
private const val MAX_LOCAL_PAGE = 512

/** `localElements` 单页元素条数硬上限（大数组只翻一页，不深拷贝整张）。 */
private const val MAX_LOCAL_ELEMS = 1024

/**
 * [VariableStore.Frame.bySlot] 的初始容量。
 *
 * 语料的局部变量名字只有四个（`LOCAL`/`LOCALS`/`ARG`/`ARGS`，见
 * `VariableStore.LOCAL_NAME_ORDER`），所以 4 槽一次到位、稳态不再扩容；
 * 万一语料出现更多（`Storage.L_INT` 的其他名字），`localForBind` 按需翻倍。
 */
private const val LOCAL_SLOT_INITIAL = 4

/**
 * 绑定缓存的「该名字的解析结果与当前作用域无关」哨兵。
 *
 * 别名/系统变量（绝大多数热名字）在任何函数里都解析成同一条目：它们的绑定结果不必绑
 * 当前帧的私有变量表。`bindPriv` 存这个哨兵，命中判据就不必比较 `currentPrivMap`，
 * 于是**跨函数调用恒命中**。
 */
private val SCOPE_ANY: Any = Any()

/**
 * 稀疏 1 维覆盖层（[VariableStore.readSparseIntOor] 一族）的条数上限。
 *
 * PC 端的 `SparseArray` 字典没有上限，但那是桌面 PC 的 C# 实现；本引擎跑在手机上，
 * 一条脚本 bug（`ITEM:RANDOM(...)` 一类）往越界下标写几百万格会把 HashMap 撑成 OOM
 * —— 那正好是上报端点里「堆贴顶」那一簇。正常语料不会走到这条分支（见
 * [VariableStore] 稀疏段的 KDoc），真的写到 6.5 万格说明是脚本侧 runaway，
 * 此时**丢弃新写入**比撑爆堆更接近可玩。
 *
 * TODO(verify)：原版保存档是否会把 SparseArray 里越界的键落盘（`EraBinaryDataWriter`
 * 只按逻辑长度写 1D 数组，本实现据此判定「覆盖层不参与存档」，需真机存读档反证）。
 */
private const val SPARSE_OVERFLOW_LIMIT = 1 shl 16

/**
 * 内建浮点标量列（fork-src `dataFloat`）的槽数。
 *
 * = 1.824 的 `__COUNT_STRING__`（fork-src `VariableData.cs:155-160` 复用该计数建
 * `double[__COUNT_STRING__]`）。`RESULTF` 占第 1 格（spec: variables.yaml 的
 * float_vars.scalars，转引 fork-src `VariableData.cs:182`），其槽位号现在由
 * [VariableRegistry] 里那条定义的 `index`（= `code & 0xFFFF`）给出，本层不再抄一遍。
 */
private const val FLOAT_SCALAR_SLOTS = 2

/**
 * 变量存储池：全局列 + 角色列 + 用户变量 + 局部变量，并实现 expr 层的 [VariableReader]。
 *
 * 布局（ADR-004）：
 * - 全局：`LongArray` 列（1D/2D/3D 各按行主序压平）；字符串列存 [StringTable] 下标。
 * - 角色：见 [CharacterTable]，`charIndex * blockSize + elem`。
 * - 用户 `#DIM`：静态单份 / 私有动态栈 / REF 绑定 / CHARADATA 追加列。
 *
 * 下标一律先经 [checkElement] 逐维检查（spec: VariableData.cs:81-100, CharaVariableToken.cs:56-70），
 * 越界抛 [CodeEE]（对应原版 OoRVarArg / OoRCharaVarArg）。
 */
class VariableStore(
    val registry: VariableRegistry = VariableRegistry(),
    val config: VarConfig = VarConfig(),
    val pool: StringTable = StringTable(),
    /**
     * 角色表初始容量（缺省 1，用到才长）；理由与原版对照见 [CharacterTable] 的类 KDoc。
     * 显式传更大值仍是合法提示（少几次扩容），不改变任何格子取值。
     */
    initialCharaCapacity: Int = 1,
    var randProvider: RandProvider? = null,
    /**
     * 角色下标解析层（D-2/§16.4；null = 无 Mod = 逐位旁路，连 resolve 都不调）。
     *
     * 由宿主装配（core 不持有投射状态）：resolver 持有 `VirtualCharaNoRegistry` 的
     * **引用**而非快照——读档时 `mergeSnapshot` 填充内容对本类透明，构造注入即可满足
     * 「先恢复 .rt2 注册表、再解析 .sav 角色块」的读档序（§16 第 6 点）。
     * `rowOfEntity` 桥（生产 = `ICharaSlotProjector.charIndexOf`，M5-2 接真实桥）同由
     * 宿主在构造 resolver 时提供。宿主未注入而脚本访问 v ≥ CHARANUM 的下标：走既有
     * 越界判定抛 `OoRCharaVarArg`——与原版行为一致，不是错误。
     */
    charaIndexResolver: VirtualCharaIndexResolver? = null,
    /**
     * 角色槽投射桥（M5-2；`null` = 无实体系统 = 逐位旁路：五个行操作接点零调用、
     * 零分配，与 [charaIndexResolver] 同形态并列、互不替代）。
     *
     * 接点（era-arch-v61u.md §7 Active Roster Pinning）：[deleteCharacter] /
     * [deleteCharacters] 删行后逐次 [ICharaSlotProjector.onCharacterRowDeleted]；
     * [swapCharacters] 换位后以恒等 + a↔b permutation 调
     * [ICharaSlotProjector.onCharacterRowsPermuted]；[sortCharacters] 在 reorder 后
     * **由排序实现产出的 order 逆映射**调 [ICharaSlotProjector.onCharacterRowsPermuted]
     * （禁止事后按值猜映射）；[pickUpCharacters] 不单设接点——其内部逐次调用
     * [swapCharacters]/[deleteCharacter]，复合即整场 oldToNew 映射的逐次同步。
     *
     * **构造后绑定**（循环依赖破法）：桥持本 store 引用、本类又持桥，二者不能在同一
     * 构造表达式里互喂 —— 装配序 = 先建 store、再建桥（构造拿到 store 完整引用）、
     * 最后回填本属性。`var` 与 [writeProbe] 同形（ADR-003 单线程执行；
     * @Volatile 照 writeProbe 先例：宿主线程赋值、VM 线程消费）。
     */
    @Volatile
    var charaSlotProjector: ICharaSlotProjector? = null,
    /** 宿主属性面（`kotera.perf.*` 同窗口 A/B 开关）；未注入 = [HostEnvPort.Noop]（开关缺省开）。 */
    private val env: HostEnvPort = HostEnvPort.Noop,
) : VariableReader, VariableWriter, VariableHandles {

    private val sizes = registry.sizes
    val characters: CharacterTable = CharacterTable(sizes, config, initialCharaCapacity)

    /**
     * 角色下标解析层（见构造参数 KDoc）；`null` 时 [resolveCharaPos] 原值直通。
     *
     * RT2 车次表 F 车（MR-2b-2）：生产 store 由 `GameSession` 在声明事务**之前**构造，
     * 那时虚拟 NO 注册表与真投射桥都还不存在，resolver 无法当构造实参喂进来。故本属性
     * 与 [charaSlotProjector] 同形（`@Volatile` + 可后期装配），且只经
     * [bindCharaIndexResolver] / [unbindCharaIndexResolver] 两个显式缝改写：重绑即拒绝、
     * 解绑按实例比对幂等，不静默覆盖别人的解析器。构造参数注入的既有语义零改动。
     *
     * 装配相位单线程（ADR-003，与 [charaSlotProjector] 回填同相位）；解析热路径
     * [resolveCharaPos] 只读一次 volatile，零同步块、零分配。
     */
    @Volatile
    private var charaIndexResolver: VirtualCharaIndexResolver? = charaIndexResolver

    /** 当前已装配的解析器观察面（取证 / 收口比对用；未装配 = null）。 */
    val charaIndexResolverOrNull: VirtualCharaIndexResolver? get() = charaIndexResolver

    /**
     * 后期装配角色下标解析器（F 车生产装配序的 store 侧落点）。
     *
     * 幂等边界：已装配时（无论来自构造实参还是上一次绑定）**拒绝重绑**，当场抛而不静默
     * 替换——静默覆盖会让共用 store 的另一会话的虚拟 NO 突然解析到别人的投射行。
     * 要换解析器须先 [unbindCharaIndexResolver] 再绑，或使用新的 store。
     */
    fun bindCharaIndexResolver(resolver: VirtualCharaIndexResolver) {
        require(charaIndexResolver == null) {
            "VariableStore.charaIndexResolver 重复绑定：先解绑本会话解析器再重绑"
        }
        charaIndexResolver = resolver
    }

    /**
     * 收口解绑：只解 [resolver] 自己那一份；重复解绑或传来别人的实例一律 no-op。
     * 与 [bindCharaIndexResolver] 成对，保证 shutdown 幂等且不误伤后一会话的绑定。
     */
    fun unbindCharaIndexResolver(resolver: VirtualCharaIndexResolver) {
        if (charaIndexResolver === resolver) charaIndexResolver = null
    }

    /**
     * [withCharacterReplacement] 的作用域深度（配对计数，可重入）。
     * 0 = 缺省 = 整表清空按**世界重置**语义回收投射身份面（见 [deleteAllCharacters]）。
     */
    private var characterReplacementDepth: Int = 0

    /**
     * 整表替换作用域：期间 [deleteAllCharacters] **不**回收投射身份面。
     *
     * 目前唯一生产用法 = [com.kotera.port.core.save.FileSystemOps.loadData] 包住
     * `SaveData.applyTo`（读档前清空，core/data/save/SaveData.kt:325）：读档是「同一世界
     * 的存档替换」，角色表被 .sav 重建，但虚拟 NO / 关系身份归 .rt2 侧车在同一个读档流程
     * 里并入（[com.kotera.port.core.save.SaveService.restoreBundle]），在这里回收会把刚并入
     * 的身份表清掉。
     *
     * 用作用域而不是给 [deleteAllCharacters] 加形参：整表清空发生在 `SaveData.applyTo`
     * 内部（不在本层，形参传不进去），而调用方语义必须在读档入口**一处**声明清楚。
     * 作用域外（纯单测 / 旧宿主 / 脚本指令）调用仍是世界重置语义，行为不变。
     * 可重入（配对计数），异常路径经 finally 恢复深度。
     */
    internal fun <T> withCharacterReplacement(block: () -> T): T {
        characterReplacementDepth++
        try {
            return block()
        } finally {
            characterReplacementDepth--
        }
    }

    /**
     * 附属运行时状态（XML/Map/DT/图形池）。与变量池同生命周期——一个 VM 一套，
     * 测试并行与读档重建都不会串味。见 [com.kotera.port.core.host.RuntimeAux]。
     */
    val aux: com.kotera.port.core.host.RuntimeAux = com.kotera.port.core.host.RuntimeAux()

    /**
     * 变量写观察口（DBG4 P3 log 事件流，形状见 [VarWriteProbe]）：非 null 且
     * [VarWriteProbe.watches] 命中时，[writeInt] / [writeStr] 在**入口**（校验前）同步回调。
     * **null = 生产缺省 = 零行为**——守卫是单次 volatile 读 + 名单查找短路，miss 零分配
     * 零虚调用（StatementProbe 同款判据；写路径百万级/秒，名单判定必须 O(1)）。
     * @Volatile：宿主线程赋值、VM 线程消费（ADR-003 单线程执行）。
     */
    @Volatile
    var writeProbe: VarWriteProbe? = null

    // ---- 全局列 ----
    // 系统整数列**按需分配**（mem6 2026-10-28）。三张 `Array<LongArray?>` 里 null = 「这一列
    // 还没人写过」，读它等价于读一个刚 new 出来、全 0 的数组。理由与边界：
    //
    // - **为什么值得改**：语料 `CSV/VariableSize.csv` 没给 3 维尺寸 ⇒ `TA`/`TB` 吃出厂值
    //   `109951267635300L`（= 100×100×100，spec: ConstantData.cs:232-235），两列各
    //   1,000,000 个 long。真产物 §5 实测「系统全局整数列」桶 = **16.0 MiB / 74 个 LongArray**，
    //   占 §1 那枚「VariableStore + 运行期图」34.0 MiB 的一半；标题页一行脚本都没跑过，
    //   这两列连一个元素都没被读过。1 维/2 维列合计不到 1 MiB，改动对它们只是形态一致。
    // - **读**：越界判定发生在取数**之前**（[checkFlat] → [checkElement]，
    //   spec: VariableData.cs:81-100 / CharaVariableToken.cs:56-70），列缺席不会把「越界读」
    //   吞成 0；列在场时 `a[elem]` 的越界形态照旧原样保留。
    // - **写 / REF 绑定 / 整组赋值 / 初值回填**：一律经 [intCol] 现分配，尺寸与初值与旧写法
    //   逐字节相同（`dimProduct` 的**报错时点**也保持构造期：见 [gInt2Len]/[gInt3Len]）。
    // - **复位**：[resetValues] / [resetGlobalValues] 只把**已分配**的列原地 `fill(0)`，
    //   绝不丢回 null —— 原版 `SetDefaultValue` 对同一个数组对象原地清零，而 REF 绑的就是
    //   那个对象（spec: ReferenceToken.cs:125-128 `SetRef(Array)`）；换对象会让已绑定的 REF
    //   看不见复位结果，那是行为改动，本路不许。
    // - 尺寸仍来自 [VariableSizes]（构造后不再变化：`VariableSize.csv` 在 registry 构造之前
    //   就装载完，spec: ConstantData.cs:309-551 的 `changeVariableSizeData` 全在装载期）。
    private val gInt1: Array<LongArray?> = arrayOfNulls(sizes.int1D.size)
    private val gInt2: Array<LongArray?> = arrayOfNulls(sizes.int2D.size)
    private val gInt3: Array<LongArray?> = arrayOfNulls(sizes.int3D.size)

    /**
     * 各维乘积（**构造期算完**，与旧的 `LongArray(dimProduct(…))` 同一条报错时序）：
     * VARSIZE.CSV 把维度乘积写过 2^31 时，装载当场 CodeEE，而不是等第一次写到那一列才炸。
     * 口径与理由见 [VarDef.totalSize] 与 [dimProduct]。
     */
    private val gInt2Len: IntArray =
        IntArray(sizes.int2D.size) { dimProduct("系统 2 维整数数组 #$it", sizes.int2D[it]) }
    private val gInt3Len: IntArray =
        IntArray(sizes.int3D.size) { dimProduct("系统 3 维整数数组 #$it", sizes.int3D[it]) }

    /** 取列并必要时分配（写侧唯一入口；`length` 恒等于旧实现一次性分配时的数组长度）。 */
    private fun intCol(cols: Array<LongArray?>, index: Int, length: Int): LongArray {
        val existing = cols[index]
        if (existing != null) return existing
        val fresh = LongArray(length)
        cols[index] = fresh
        return fresh
    }

    private fun intCol1(index: Int): LongArray = intCol(gInt1, index, sizes.int1D[index])

    private fun intCol2(index: Int): LongArray = intCol(gInt2, index, gInt2Len[index])

    private fun intCol3(index: Int): LongArray = intCol(gInt3, index, gInt3Len[index])

    /**
     * 存档写侧的**零拷贝系统整型列视图**（SAVE-STREAM 波，2026-11-13）。
     *
     * ## 为什么不再复制
     *
     * 原版 `VariableData.SaveToStreamBinary` 只是 `writer.WriteWithKey(item.Key, value.GetArray())`
     * （VariableData.cs:3980-3997），而 `GetArray()` 直接 `return array`（:76 / :168 / :268）——
     * 存档全程**只有活列这一份**。移植侧此前先 `copyOf()` 整列、或对未分配列造一整列零，
     * 把整个池又复制了一份：`globalIntDeclaredBytes` 实测 16.7 MiB，加真档 168 角色 × 208 KB
     * ≈ 35 MiB，单次 `SAVEDATA` 瞬时分配在 50 MiB 量级。512 MiB 挡位下稳态水位 88%~93% 时
     * 这一笔必然分不出来，屏上只剩「SAVEDATA命令在存档时发生了意料之外的错误」——
     * 玩家「一天玩 38 分钟、试三次都存不了、重启就好」的机制就在这里。
     *
     * ## 活引用安全吗
     *
     * 安全：本视图只在**存档写调用栈内**被读，而存档是 VM 线程的同步调用
     * （`FileSystemOps.saveData` 由 `StatementExecutor` 的 SAVEDATA 直接调），写盘期间脚本
     * 不可能执行（ADR-003 单线程 VM）。原版同口径：writer 直接持有活数组写到 FileStream 关闭。
     * 视图离开写调用栈后没有消费者 —— 它不是长期快照，调用方也不许缓存它。
     *
     * ## 判据不变
     *
     * 三个前置条件与旧批量面逐条相同（[VarDef.isForbid] / 按名解析身份 / 列长 == 维度乘积），
     * 任一不满足仍返回 null，调用方退回逐元素读法 —— 条目长度与顺序因此不会变。
     */
    /** 能走整列视图的三张存储形态（G_INT1/2/3）；其余形态一律退回逐元素读法。 */
    private val intColumnStorages = setOf(Storage.G_INT1, Storage.G_INT2, Storage.G_INT3)

    internal class IntColumnView(
        val length: Int,
        private val values: LongArray?,
    ) {
        /** 未分配列按全 0 读（与逐元素 `?.get(elem) ?: 0L` 同一口径），且**不造数组**。 */
        fun get(i: Int): Long = values?.get(i) ?: 0L
    }

    /**
     * [IntColumnView] 的字符串列版本（`G_STR1`）。
     *
     * `gStr1` 存的是驻留池下标，逐元素解码走 [pool] 的 [StringTable.lookup]（返回池内已驻留的
     * 同一实例，不分配）；旧实现为每个元素新建 `Array<String?>` 再逐个塞进去。
     */
    internal class StrColumnView(
        val length: Int,
        private val ids: IntArray,
        private val pool: StringTable,
    ) {
        fun get(i: Int): String = pool.lookup(ids[i])
    }

    /**
     * 系统整型列 → 零拷贝视图；null = 不满足整列口径（调用方退回逐元素读法）。
     *
     * 长度口径与旧批量面逐字相同：已分配列取 `column.size`，未分配列取分配时的声明读数
     * （`sizes.int1D` / `gInt2Len` / `gInt3Len`）。
     */
    internal fun systemIntColumn(def: VarDef): IntColumnView? {
        val eligible = !def.isForbid &&
            resolveEntry(def.name) === def &&
            def.storage in intColumnStorages
        if (!eligible) return null
        var product = 1L
        for (n in def.dims) product *= n
        val values = when (def.storage) {
            Storage.G_INT1 -> gInt1[def.index]
            Storage.G_INT2 -> gInt2[def.index]
            else -> gInt3[def.index]
        }
        val length = values?.size ?: when (def.storage) {
            Storage.G_INT1 -> sizes.int1D[def.index]
            Storage.G_INT2 -> gInt2Len[def.index]
            else -> gInt3Len[def.index]
        }
        return if (product == length.toLong()) IntColumnView(length, values) else null
    }

    /** [systemIntColumn] 的字符串列版本（`G_STR1`）；null = 不满足整列口径。 */
    internal fun systemStrColumn(def: VarDef): StrColumnView? {
        val eligible = !def.isForbid &&
            def.storage == Storage.G_STR1 &&
            resolveEntry(def.name) === def &&
            def.dims.size == 1
        if (!eligible) return null
        val column = gStr1[def.index]
        return if (column.size == def.dims[0]) StrColumnView(column.size, column, pool) else null
    }

    // 维度乘积走 [dimProduct]（Long 预乘 + 上限判定）：VARIABLESIZE.CSV 会把这里的维度
    // 换成装载期数值，Int 折叠溢出会先分配成负数/偏小数组，再在寻址时炸成 AIOOBE。
    private val gStr1: Array<IntArray> = Array(sizes.str1D.size) { IntArray(sizes.str1D[it]) }
    private val gStr0: IntArray = IntArray(1)

    /** ITEMPRICE 的常量来源（ITEM.CSV 第 3 列）。spec: ConstantData.cs:1803-1813 */
    private var itemPriceSource: LongArray = LongArray(sizes.int1D[60])

    // ---- 浮点列（4.981 fork 第三型；1.824 完全没有） ----
    //
    // 语义权威 = `specs/variables.yaml` 的 `float_vars.storage` 一段，它转引 **fork-src**
    // `MinorShift.Emuera.GameData.Variable/VariableData.cs`：
    // - `:26,29,32,35` —— 四件套字段 `dataFloat`(double[]) / `dataFloatArray`(double[][]) /
    //   `dataFloatArray2D`(double[][,,]) / `dataFloatArray3D`；
    // - `:155-160` —— 构造时长复用整数侧的计数常量：`dataFloat` 取 `__COUNT_STRING__`(=2)、
    //   `dataFloatArray` 取 `__COUNT_STRING_ARRAY__`(=7)，各槽先置**空数组**；2D/3D 只是空容器；
    // - `:668-669` —— `SetDefaultValue` 只把 `dataFloat` 整列清 `0.0`（不清 dataFloatArray）；
    // - `:182` + `VariableToken.cs:947-971` —— `RESULTF` 是 `dataFloat[1]` 的 0 维包装，
    //   读写入口 = `VariableEvaluator.RESULTF`（`VariableEvaluator.cs:3105-3108`）。
    //
    // ⚠ **1.824 参考树没有这一面**：本机 `reference/emuera-cs/` 的 VariableData.cs 里
    // `grep double` 零命中（`dataString` 还在 :2878、`SetDefaultValue` 在 :3385 —— 与上述行号
    // 完全不同源）。⇒ 本节行号一律对 **4.981 fork 证据树**（vendor emuera-skia @48494165）
    // 逐条实测复核过（2026-10-31，g9 路次），不再是 spec 转引的二手依据。
    //
    // 移植形态的取舍（有意与四件套**不同**，理由逐条）：
    // - 只有 `dataFloat`（标量列）在移植侧真实存在，且只服务 `RESULTF` 一个名字 ⇒
    //   按 [FLOAT_SCALAR_SLOTS] 建 2 格、`RESULTF` 占第 1 格；第 0 格按 fork 同样存在但
    //   **归属名字未钉**（TODO(verify)），移植侧留空、不可达。
    //   `dataFloatArray/2D/3D` 在 fork 里是「系统 1D/2D/3D 浮点数组列」，而 4.981 语料里
    //   唯一的系统浮点只有标量 `RESULTF` 与函数局部 `LOCALF`/`ARGF` ⇒ 移植侧不建那三张
    //   空表（建了也没有槽名可指），改为下面按需的浮点局部实例 + 用户 `#DIMF` 列。
    // - `LOCALF`/`ARGF` 不是「一列系统数组」而是**每帧一份**的 1 维实例，与
    //   `LOCAL`/`ARG`（[Storage.L_INT]）同形：原版数组挂在 ExecutionContext 上
    //   （spec: 4.981 ExecutionContext.cs:10-15，每次 CALL 新建），不是按函数共享。
    //   复用 [Local1D] 那套密集槽位镜像会把热路径的作废判据牵进来，而浮点访问在语料里
    //   只有两条触发点 ⇒ 单开一张挂帧上的冷表（[Frame.floatLocals]）。
    // - 三名的名字/code/维度/出厂档位归 [VariableRegistry]（[Storage.L_FLOAT] /
    //   [Storage.G_FLOAT0]），本层只按 `storage` 分派数据落点；`LOCALF`/`ARGF` 的
    //   **默认长度**取注册表 `dims[0]` = [VariableSizes.float1D] 那一格
    //   （VARIABLESIZE.CSV 的浮点行改写它，spec: fork-src ConstantData.cs:532-533；
    //   原版同一条链是 `VariableData.cs:376-379` 读 `VariableFloatArrayLength`），
    //   再按函数由 `#LOCALFSIZE` / 形参声明拉长（[LocalLengths.floatLocal] /
    //   [LocalLengths.floatArg]，见 [resolveFloatLocalSize]）。
    private val floatScalars: DoubleArray = DoubleArray(FLOAT_SCALAR_SLOTS)

    /** 浮点局部/标量的一次解析结果（句柄式的轻壳，只为让读写共用同一个函数体）。 */
    private class FloatLocal(val name: String, val size: Int) {
        var data: DoubleArray? = null
    }

    /** `RESULTF` 的内建浮点标量落点（0 维，数组本体是 [floatScalars]）。 */
    private class FloatScalar(val slot: Int)

    /** 用户 `#DIMF` 变量的公共基类（见 [StaticFloatUserVar] / [DynamicFloatUserVar]）。 */
    abstract class FloatUserVar(spec: DimSpec, def: VarDef) : UserVar(spec, def) {
        /** 元素下标（已压平）读；越界由 [VariableStore] 的校验负责，本层不再判。 */
        abstract fun readElem(elem: Int): Double

        abstract fun writeElem(elem: Int, value: Double)

        // 浮点列**不提供**整数/字符串通道：原版浮点 token 只覆写 GetFloatValue/SetValue(double)，
        // 按整数或字符串读它在 fork 里同样是错误（TODO(verify)：fork-src 的具体文案未取证）。
        // 报错文案与 `UserVar` 基类（UserVariables.kt:1599-1613）的「不是整数变量」区分开，
        // 让「把浮点当整数读」在报文里一眼可辨。
        override fun readInt(charPos: Int, elem: Int): Long =
            throw CodeEE("变量 ${def.name} 是浮点变量，不能当整数读取")

        override fun writeInt(charPos: Int, elem: Int, value: Long) =
            throw CodeEE("变量 ${def.name} 是浮点变量，不能写入整数")

        override fun readStr(charPos: Int, elem: Int): String =
            throw CodeEE("变量 ${def.name} 是浮点变量，不能当字符串读取")

        override fun writeStr(charPos: Int, elem: Int, value: String) =
            throw CodeEE("变量 ${def.name} 是浮点变量，不能写入字符串")
    }

    /**
     * 静态（含 GLOBAL/SAVEDATA）`#DIMF` 变量：一份 `DoubleArray`，按 `#DIMF` 初值建列。
     *
     * 依据：fork-src `VariableData.cs:469-474`（全局/静态分支）；初值来自 `DefaultFloat`
     * （`UserDefinedVariableData.cs:21,317-338`，单值广播到全格），没写初值时为 0.0
     * （fork-src `:668-669` 的 `dataFloat` 出厂口径）。
     */
    class StaticFloatUserVar(spec: DimSpec, def: VarDef) : FloatUserVar(spec, def) {
        private var data: DoubleArray? = null

        /** 声明的浮点初值（null ⇒ 0.0）；单值广播到全部格子。 */
        private val defaultValue: Double get() = spec.defaultsFloat ?: 0.0

        private fun arr(): DoubleArray = data ?: DoubleArray(spec.totalSize) { defaultValue }.also { data = it }

        override fun readElem(elem: Int): Double = arr()[elem]

        /**
         * 单格写。常量闸相位同 `StaticIntUserVar.writeInt`（UserVariables.kt）：官方存储层
         * 写入口无常量闸，拦截在解析期（移植侧 `stmt/ArgBuilders.kt` 的 set :1768 等），
         * 这里不再二次拦。
         */
        override fun writeElem(elem: Int, value: Double) {
            arr()[elem] = value
        }

        override fun setDefault() {
            // 原地重置、不换数组对象（与 StaticIntUserVar 同理：REF/外部别名指向同一实例）；
            // 复位的目标是 `#DIMF` 初值（不是无条件 0.0），与整数侧 `defArray` 回填同口径。
            arr().fill(defaultValue)
        }

        override fun rawArray(): Any = arr()
    }

    /**
     * 私有动态（DYNAMIC）`#DIMF` 变量：栈式嵌套作用域，与 `DynamicIntUserVar` 同构。
     *
     * 依据：fork-src `VariableData.cs:585-591`（私有动态分支，1 维）；作用域压弹的
     * 1.824 同族口径见 `UserVariables.kt:1694-1721`（`VariableData.cs:1820-1901`）。
     * 动态变量「作用域外访问」报错照抄整数侧文案方向。
     */
    class DynamicFloatUserVar(spec: DimSpec, def: VarDef) : FloatUserVar(spec, def) {
        private var data: DoubleArray? = null
        private val stack = ArrayDeque<DoubleArray>()

        private fun arr(): DoubleArray =
            data ?: throw CodeEE("动态变量 ${def.name} 在当前作用域外被访问")

        override fun readElem(elem: Int): Double = arr()[elem]

        override fun writeElem(elem: Int, value: Double) {
            arr()[elem] = value
        }

        /** 每次 ScopeIn 新建的列按 `#DIMF` 初值填（null ⇒ 0.0），与静态侧同口径。 */
        private fun newScopeArray(): DoubleArray = DoubleArray(spec.totalSize) { spec.defaultsFloat ?: 0.0 }

        override fun scopeIn() {
            data?.let { stack.addLast(it) }
            data = newScopeArray()
        }

        override fun scopeOut() {
            data = if (stack.isEmpty()) null else stack.removeLast()
        }

        /** 动态变量无值时不做初始化（与 `DynamicIntUserVar` 同口径，spec: VariableData.cs:1836-1838）。 */
        override fun setDefault() {}

        override fun rawArray(): Any? = data
    }


    // ---- 用户变量 ----
    private val userVars = LinkedHashMap<String, UserVar>()
    private val privateVars = LinkedHashMap<String, LinkedHashMap<String, UserVar>>()
    private val globalUserVars = LinkedHashMap<String, UserVar>()
    private val savedUserVars = LinkedHashMap<String, UserVar>()

    // ---- 函数帧 / 局部变量 ----
    private class Local1D(val def: VarDef, var size: Int) {
        var ints: LongArray? = null
        var strs: IntArray? = null
    }

    /**
     * 一帧的局部作用域快照：`(函数键, 本帧局部表, 私有变量表)`。
     *
     * ## 为什么字段全是 `var`（PERF 2026-10-27 第三批）
     *
     * 旧实现每次 `_CALL` 都 `new Frame(...)`。JFR 分配采样实测 `VariableStore$Frame`
     * 占执行循环内分配的 **16.0%（102.9 MiB）**，而它只有 4 个引用字段（32 B）——
     * 纯属「每调一次造一个能复用的壳」。改成**池化**：`leaveFunction` 归还、
     * `enterFunction` 取用，稳态下池里只有「最深的那个调用栈」那么多个实例。
     *
     * 因此字段不能是 `val`：复用时要重写。**安全性**依据是「帧的生命周期严格等于它在
     * [frames] 栈上的时间」——全类内 `Frame` 只有两种持有方式：栈内（`frames`）与
     * 方法内的临时参数（`localForBind` / `localSizeOf`），没有任何字段或闭包跨
     * `enterFunction`/`leaveFunction` 边界持有它。
     *
     * ## 局部表按帧（语义修正）
     *
     * 原版局部数组挂在 ExecutionContext 上，每次 CALL 新建一份（spec: 4.981
     * `ExecutionContext.cs:10-15`、`Process.State.cs:650-651`）；旧实现按函数键共享
     * 一份（`localsByFunc`），递归或嵌套同函数调用共用 ARG/LOCAL，返回后外层值被改写
     * （`call_recursive_factorial` Kotlin=1 / C#=120）。现在 [locals]、[bySlot]、
     * [floatLocals] 全部挂在帧上：归还池时清空实例，下一次 `bind` 零值起步。
     */
    private class Frame {
        /** 该函数的键（已过 [upperOf]）；归还池时清成空串，避免池钉住字符串。 */
        var funcKey: String = ""

        /** 本帧的局部实例表（按帧独立，每次 CALL 零值起步，见类 KDoc）。 */
        var locals: LinkedHashMap<String, Local1D> = LinkedHashMap()

        /**
         * 该函数的私有用户变量表（`privateVars[funcKey]`，没有就是 null）。
         *
         * 建帧时取一次 ⇒ [refreshPrivMap] 从「一次哈希查表」变成「一次字段读」，
         * 而它在每次 `enterFunction`/`leaveFunction` 都会被调用（一轮 69.8 万次 ×2）。
         *
         * **必须可写**：`#DIM …, isPrivate` 可以在帧建立**之后**才执行（过程体内声明），
         * 那一刻建帧时取的快照还是 null。[refreshPrivMap] 会在 null 时回查一次并回填，
         * 之后仍是字段读 —— 语义与旧实现「每次都现查」一致。
         */
        var privMap: MutableMap<String, UserVar>? = null

        /**
         * 按 [VarDef.localSlot] 直取的**密集镜像**；元素恒与 [locals] 里同一实例。
         *
         * 只是缓存，不是权威：未命中时回落 [locals]（`localForBind` 现建并写回）。
         * 取用侧必须再用 `v.def === def` 验身份 —— 槽位号是全局单调分配的，
         * 跨 `VariableStore` 实例复用同一批 `VarDef` 时可能撞号。
         * 按帧一份：每次 CALL 的镜像与名字表同生共死。
         */
        var bySlot: Array<Local1D?>? = null

        /** 本帧的浮点局部实例（`LOCALF`/`ARGF`），懒建；数组同样懒分配。 */
        var floatLocals: HashMap<String, FloatLocal>? = null

        /** 复用：把这一帧指向一次新调用（[locals] 由上次 [release] 清空）。 */
        fun bind(funcKey: String, privMap: MutableMap<String, UserVar>?) {
            this.funcKey = funcKey
            this.privMap = privMap
            this.bySlot = null
            this.floatLocals = null
        }

        /** 归还池前清空本帧的局部数据并断开所有引用（否则池会钉住名字表/私有表）。 */
        fun release() {
            funcKey = ""
            locals.clear()
            privMap = null
            bySlot = null
            floatLocals = null
        }
    }

    private val frames = ArrayList<Frame>()

    /**
     * 空闲帧池（PERF 2026-10-27 第三批）：`leaveFunction` 归还、`enterFunction` 取用。
     *
     * 稳态大小 = 历史最深调用栈深度（不是调用次数）—— 一次 `CHARA_MOVEMENT` 回合
     * 69.8 万次 `_CALL` 只在这一条池上反复取还。归还时 [Frame.release] 断开全部引用，
     * 否则池会把每个函数的名字表与私有变量表钉到进程结束。
     */
    private val framePool = ArrayList<Frame>()

    /**
     * 复用缓冲（PERF 2026-10-27 第六批）：替代 `enterFunction` 里每次 `_CALL` 的
     * `privMap.values.toList()`（`ArrayList` + `Object[]` 分配）。仅在 `enterFunction`
     * 方法体内使用，`scopeIn()` 是纯数据结构操作（压一层值）不会重入 `enterFunction`
     * ⇒ 单实例安全。
     */
    private val scopeInBuf = ArrayList<UserVar>(16)

    /**
     * 当前帧（热路径直取末元素）。
     *
     * `frames.lastOrNull()` 是带接收者空检查的 Kotlin 扩展调用：真机采样里
     * `Intrinsics.checkNotNullParameter <- CollectionsKt.lastOrNull <- userVar` 占
     * 世界初始化那页 2.4%（每个变量访问都走一次）。直接判空 + 下标即可。
     */
    private fun topFrame(): Frame? = if (frames.isEmpty()) null else frames[frames.size - 1]
    private var localLengths = HashMap<String, LocalLengths>()

    /**
     * 「局部变量实例按 [VarDef.localSlot] 直取」的开关（缺省开）。
     * `-Dkotera.perf.noLocalSlots=true` 退回旧的「两层名字哈希」路径。
     *
     * 只为一件事存在：**同窗口 A/B**。跨窗口比较在本项目已被证伪（`CONTRACT-T2` 的
     * T2-62 回执第 4 条：单轮内 7 个稳态样本自身跨 17%），而「改代码 → 重编 → 再测」
     * 天然是跨窗口。构造期读一次 ⇒ 热路径零成本。
     */
    private val useLocalSlots: Boolean = !env.flag(PROP_NO_LOCAL_SLOTS)

    /** [VarDef.localSlot] 的单调分配游标（只增；语料里只有 LOCAL/LOCALS/ARG/ARGS 四个）。 */
    private var localSlotCount = 0

    private fun assignLocalSlot(def: VarDef): Int {
        val s = localSlotCount
        localSlotCount = s + 1
        def.localSlot = s
        return s
    }

    /** [frameSnapshotLines] 的导出序：整数在前、字符串在后（与 `#DIM` 声明顺序无关）。 */
    private val LOCAL_NAME_ORDER = arrayOf("LOCAL", "LOCALS", "ARG", "ARGS")

    /** [localPage] 里的浮点槽导出序（4.981 fork 的两条局部浮点变量）。 */
    private val floatLocalNameOrder = arrayOf("LOCALF", "ARGF")

    // ---- 角色模板 ----
    private val templatesByNo = LinkedHashMap<Long, CharacterTemplate>()
    private val templatesByName = LinkedHashMap<String, CharacterTemplate>()

    // ---- 宿主状态（伪变量取值来源）----
    var lineCount: Long = 0
    /**
     * LINECOUNT 的实时来源（原版 `Console.LineCount`，spec: VariableData.cs:930-942）。
     * 非 null 时优先于 [lineCount] 快照；纯变量池测试无宿主，走快照。
     */
    var lineCountSource: (() -> Long)? = null

    /**
     * 4.981 钳制类告警的**系统行出口**（`Console.PrintError` / `Console.PrintWarning`）。
     *
     * 伪变量通道（`RAND:n`）在存储层，拿不到 `EvalContext.printSystemLine`，故按
     * [lineCountSource] 的同一形态由宿主注入；`null` = 纯变量池（测试 / erbcc 自检）
     * 不上屏，但告警仍留在 [aux] 的 `clamp-warnings` 槽里可取证。
     *
     * 生产由 `ProcessRuntime.init` 接到 `evalContext.printSystemLine` —— 走的是文字流
     * 唯一出口 `consoleBridge`（契约 C6），并带上 `UseUserStyle = false` 的系统行样式。
     * @Volatile 与 [writeProbe] 同形（ADR-003：宿主线程赋值、VM 线程消费）。
     */
    @Volatile
    var systemLineSink: ((String) -> Unit)? = null
    var isTimeout: Boolean = false
    var windowTitle: String = ""
    var moneyLabel: String = "$"
    var drawLineStr: String = ""
    var lastLoadText: String = ""
    var lastLoadVersion: Long = -1
    var lastLoadNo: Long = -1
    var debugFile: String = ""
    var debugFunction: String = ""
    var debugLine: Long = -1

    /**
     * 4.981 稀疏 1 维背板的越界覆盖层（见 [readSparseIntOor] 一族）。
     *
     * 声明位置必须在 [init] 的 `resetValues()` 之前：构造函数里就会清一次。
     */
    private val sparseIntOverflow = HashMap<SparseKey, Long>()
    private val sparseStrOverflow = HashMap<SparseKey, String>()

    init {
        resetValues()
    }

    // ==================================================================
    // VariableReader
    // ==================================================================

    override fun isConst(name: String): Boolean {
        userVar(name)?.let { return it.spec.isConst }
        return registry.def(name)?.isConst ?: false
    }

    override fun readInt(name: String, indices: LongArray): Long =
        readIntEntry(resolveEntry(name) ?: throw CodeEE("未定义的变量 $name"), indices)

    override fun readStr(name: String, indices: LongArray): String =
        readStrEntry(resolveEntry(name) ?: throw CodeEE("未定义的变量 $name"), indices)

    override fun plusInt(name: String, indices: LongArray, delta: Long): Long =
        plusIntEntry(resolveEntry(name) ?: throw CodeEE("未定义的变量 $name"), name, indices, delta)

    /**
     * 浮点读入口（4.981 第三型）。
     *
     * 解析序与 [readInt] **不同**，且这是有意的：原版 `IdentifierDictionary.GetVariableToken`
     * 的优先序是「私有 → 局部 → 系统」，而 `LOCALF`/`ARGF` 落在 `localvarTokenDic`
     * （spec: fork-src VariableData.cs:376-379）、`RESULTF` 落在 `varTokenDic`（spec: 同文件 :182），
     * 三者都**每帧/每格一份**地按当前帧就地取实例（理由见 [Frame.floatLocals] 的 KDoc），
     * 不能复用 `resolveEntry` 那条「先用户变量再系统表」的整型/字符串通道。
     * 优先序本身与 [readInt] 同构：先看用户变量（含同名 `#DIMF`），再看系统表，见
     * [resolveFloatEntry]。
     */
    override fun readFloat(name: String, indices: LongArray): Double =
        readFloatEntry(resolveFloatEntry(name) ?: throw CodeEE("未定义的变量 $name"), name, indices)

    /**
     * 名字 → 浮点条目（系统浮点寄存器 / 浮点局部实例 / 用户 `#DIMF`）。
     *
     * 非浮点条目命中时**在这里就报错**（而不是交给读函数再判），因为「未定义的变量 X」
     * 与「X 不是浮点变量」是两句不同的话，前者必须只在名字彻底不存在时才说。
     */
    private fun resolveFloatEntry(name: String): Any? {
        lookupUserVar(name)?.let { v ->
            return if (v is FloatUserVar) v else throw CodeEE("变量 $name 不是浮点变量")
        }
        val def = registry.def(name) ?: return null
        if (def.type != VarType.FLOAT) throw CodeEE("变量 $name 不是浮点变量")
        return builtinFloatEntry(def)
    }

    /**
     * 名字 → 系统浮点条目；名字不在注册表里、或登记的不是浮点 ⇒ null（调用方自决报错口径）。
     *
     * [getLength] 用它来回答 `VARSIZE("LOCALF")`。
     */
    private fun builtinFloatOf(name: String): Any? {
        val def = registry.def(name) ?: return null
        if (def.type != VarType.FLOAT) return null
        return builtinFloatEntry(def)
    }

    /**
     * 注册表里那条浮点定义 → 运行期条目。
     *
     * - [Storage.L_FLOAT]（`LOCALF`/`ARGF`）：**每帧一份**（原版数组挂在 ExecutionContext 上，
     *   每次 CALL 新建，spec: 4.981 VariableToken.cs:1694-1728），需要当前有帧；原版局部变量
     *   在函数外访问是装载期就禁止的形态，移植侧的等价报错与 `Local1D` 路径同文案方向
     *   （「只能在函数内使用」）。实例按 [resolveFloatLocalSize] 定长并缓存在本帧的
     *   [Frame.floatLocals]（递归各帧独立，返回值后外层值保留）。
     * - [Storage.G_FLOAT0]（`RESULTF`）：内建浮点标量列的第 `def.index` 格
     *   （spec: fork-src VariableEvaluator.cs:3105-3108 的
     *   `DataFloat[(int)(VariableCode.RESULTF & __LOWERCASE__)]` —— 槽位号就是 code 的低 16 位）。
     */
    private fun builtinFloatEntry(def: VarDef): Any = when (def.storage) {
        Storage.L_FLOAT -> {
            val f = topFrame() ?: throw CodeEE("变量 ${def.upperName} 只能在函数内使用")
            val floats = f.floatLocals ?: HashMap<String, FloatLocal>().also { f.floatLocals = it }
            floats.getOrPut(def.upperName) { FloatLocal(def.upperName, resolveFloatLocalSize(f.funcKey, def)) }
        }
        Storage.G_FLOAT0 -> FloatScalar(def.index)
        else -> throw CodeEE("变量 ${def.name} 不是浮点变量")
    }

    /**
     * 浮点局部的有效长度（**严格照抄 fork**，组长裁决落地，契约 CONTRACT-RT2-M32A 判据 2）：
     *
     * - `LOCALF`：`#LOCALFSIZE` 声明 > 0 用声明（**不抬档位下限**），否则档位
     *   [VariableSizes.float1D] 那一格（出厂 10，spec: fork-src
     *   `ConstantData.cs:211-217`；`VARIABLESIZE.CSV` 的浮点行改写它，spec: :532-533）。
     *   锚 = `VariableLocal.cs` → `GetNewLocalVariableToken` 的 LOCALF 支
     *   （`newSize = func.LocalFloatLength`；`> 0` 直接 `creater(..., newSize)`——
     *   钳制名单 `varCode ∈ {ARG, ARGS, ARGF}` 里没有 LOCALF，spec: fork-src
     *   `VariableLocal.cs:48-53`）⇒ 非事件函数 `#LOCALFSIZE 4` 缩到 4；
     *   事件函数的档位下限在**分组聚合**时抬（`LabelDictionary.cs` → `SortLabel` 事件支
     *   `localFloatMax < getLocalDefaultSize("LOCALF")` ⇒ 组内回写值已 ≥ 档位），
     *   本式读到的 `floatLocal` 就是聚合值。
     * - `ARGF`：`max(档位, 形参声明长)`——**不并入 `#LOCALFSIZE`**。锚 = `VariableLocal.cs`
     *   的 ARGF 支只读 `func.ArgFloatLength`（`#LOCALFSIZE` 记在 `func.LocalFloatLength` 上，
     *   两者不互相抬界，spec: fork-src `VariableLocal.cs:48-49` + `LogicalLineParser.cs:257-266`），
     *   且 ARGF 在钳制名单里（`newSize < size ⇒ newSize = size`）。
     *
     * 历史注记：本式曾按 g1 契约取 `max(档位, #LOCALFSIZE, 形参声明长)` 三者上界
     * （两处口径差当时登记为 TODO 留组长裁决）；本波按严格照抄裁决改为上述 fork 口径，
     * 受影响的既有断言（`FloatDeclFaceTest` 2 例 / `FloatVarLocalLengthTest` 2 例）已
     * 逐例刷新并给理由（见 DELIVERY-RT2-M32A）。
     */
    private fun resolveFloatLocalSize(funcKey: String, def: VarDef): Int {
        val base = def.dims[0]
        val len = localLengths[upperOf(funcKey)] ?: return base
        return when (def.code) {
            VariableCode.ARGF -> maxOf(base, len.floatArg)
            else -> if (len.floatLocal > 0) len.floatLocal else base
        }
    }

    /**
     * 浮点读的**唯一**函数体（与 [writeFloat] / [plusFloat] 同一套条目与校验）。
     *
     * 未分配的浮点局部等价于全 `0.0`（默认值依据 = fork-src `VariableData.cs:668-669`）。
     */
    private fun readFloatEntry(e: Any, name: String, indices: LongArray): Double = when (e) {
        is FloatUserVar -> {
            val slot = checkAndSlot(e, indices)
            e.readElem(slot.toInt())
        }
        is FloatScalar -> {
            checkFloatScalarSlot(name, indices)
            floatScalars[e.slot]
        }
        is FloatLocal -> {
            val elem = checkFloatLocalSlot(e, name, indices)
            e.data?.get(elem) ?: 0.0
        }
        else -> throw CodeEE("变量 $name 不是浮点变量")
    }

    /** 浮点写的**唯一**函数体；[name] 口径同 [writeIntEntry]（只喂写观察口，源拼写原样传）。 */
    private fun writeFloatEntry(e: Any, name: String, indices: LongArray, value: Double) {
        // DBG4 P3 观察口（入口、校验前），守卫与整数/字符串支逐字同形：
        // 单次 volatile 读 + `watches` 名单短路 ⇒ 生产路径（probe 为 null）零开销、miss 零分配。
        // 浮点走**自己的通道** [VarWriteProbe.onWriteFloat]（默认实现是空体 ⇒ 既有实现方
        // 一行不改也照常编译），不把 double 折成 `toRawBits()` 塞进整数通道 ——
        // 那会让调试器显示一个看不懂的巨大整数，比不报更糟。
        val p = writeProbe
        if (p != null && p.watches(name)) runCatching { p.onWriteFloat(name, indices, value) }
        when (e) {
            is FloatUserVar -> {
                val slot = checkAndSlot(e, indices)
                e.writeElem(slot.toInt(), value)
            }
            is FloatScalar -> {
                checkFloatScalarSlot(name, indices)
                floatScalars[e.slot] = value
            }
            is FloatLocal -> {
                val elem = checkFloatLocalSlot(e, name, indices)
                val arr = e.data ?: DoubleArray(e.size).also { e.data = it }
                arr[elem] = value
            }
            else -> throw CodeEE("变量 $name 不是浮点变量")
        }
    }

    /** 浮点增量（`+=` 的落点）；返回加完的新值。口径同 [plusIntEntry]（读-加-写，非原子）。 */
    private fun plusFloatEntry(e: Any, name: String, indices: LongArray, delta: Double): Double {
        val cur = readFloatEntry(e, name, indices)
        val next = cur + delta
        writeFloatEntry(e, name, indices, next)
        return next
    }

    /**
     * 0 维浮点（`RESULTF`）的下标校验：不带下标。
     *
     * 文案与 [checkFlat] 的 0 维分支同源（都走 [zeroDVarHasArg]，官方 `Error.ZeroDVarHasArg`），
     * 保证「按浮点读」与「按下标个数读」报的是同一句话。
     */
    private fun checkFloatScalarSlot(name: String, indices: LongArray) {
        if (indices.isNotEmpty()) throw zeroDVarHasArg(name)
    }

    /**
     * 1 维浮点局部（`LOCALF`/`ARGF`）的下标校验：恰好 1 个下标，且**在 Long 域**判界。
     *
     * 判据来自 `LocalVariableToken.cs:39-45`（`arguments[0] < 0 || arguments[0] >= size`，
     * arguments 是 long）—— 先 toInt 会把 `2^32` 回绕成 0 静默别名到 0 号元素。
     * 文案与 [localInt] / [checkElement] 的局部支同形。
     */
    private fun checkFloatLocalSlot(l: FloatLocal, name: String, indices: LongArray): Int {
        if (indices.size != 1) {
            throw CodeEE("变量 ${l.name} 需要 1 个下标（实际 ${indices.size}）")
        }
        val x = indices[0]
        if (x < 0 || x >= l.size) {
            throw oorVarArg(name, 1, x)
        }
        return x.toInt()
    }

    /**
     * 名字 → 变量条目（[UserVar] 或 [VarDef]），解析顺序与原生 `readInt` 一致：
     * 先用户变量（私有按当前帧隔离），再系统变量表。
     *
     * 一条**唯一**的解析入口：按名路径与句柄路径共用它，`resolveInt`/`resolveStr` 也走它。
     * 这样「按名读」与「按句柄读」不是两份实现，而是同一份实现的两个入口 —— 差分测试
     * 想红都红不了，也不可能在后续改动里各自漂移。
     *
     * 实现走 [bindOf]（PERF 2026-10-26 绑定缓存）：语义与 `userVar(name) ?:
     * registry.def(name)` 逐字相同（私有变量优先当前帧，其次全局用户变量，最后系统变量），
     * 只是把「四次哈希查表」的结果记住了。
     */
    private fun resolveEntry(name: String): Any? = bindOf(name)

    // ------------------------------------------------------------------
    // 下标暂存缓冲（PERF 2026-10-26）
    // ------------------------------------------------------------------

    /**
     * 按下标个数复用的缓冲池，**栈式借还**（[borrowIndices] / [returnIndices]）。
     *
     * 带下标的变量访问（`CFLAG:LOCAL:X` 之类）在环体里是百万级次数，旧实现每次
     * `LongArray(n)`。改成按「嵌套深度 × 下标个数」取用：同一层、同一下标个数的访问
     * 复用同一块，于是稳态下**零分配**。可重入：下标表达式本身可能又是带下标的变量访问，
     * 它拿的是更深一层的缓冲，不会踩掉外层正在填的那块。
     *
     * **数组长度必须精确等于本次下标个数**：存储层按 `indices.size` 校验下标个数
     * （`checkElement` 的 `indices.size != def.argCount`），借出超长数组会被判成
     * 「多给了下标」（2026-10-26 实测：复用 4 长缓冲去读 1 维 `LOCALS` 报
     * 「变量 LOCALS 需要 1 个下标（实际 4）」）。故按 `深度*8 + 下标个数` 分槽，长度恒精确。
     *
     * 只服务 VM 单线程（ADR-003）；借用方只有表达式层的 `VarRef` / 一元 `++` `--`，
     * 语句层与宿主读口仍自带数组，不进这个池。
     */
    private val indexScratch = arrayOfNulls<LongArray>(SCRATCH_DEPTH * 8)

    private var indexScratchDepth = 0

    override fun borrowIndices(size: Int): LongArray {
        val d = indexScratchDepth
        indexScratchDepth = d + 1
        // 深于池容量或下标多到没分槽（异常形态）：照旧分配，但仍占一个深度位，保证借还配对。
        if (d >= SCRATCH_DEPTH || size !in 0 until 8) return LongArray(size)
        val slot = d * 8 + size
        val cur = indexScratch[slot]
        if (cur != null) return cur
        val fresh = LongArray(size)
        indexScratch[slot] = fresh
        return fresh
    }

    override fun returnIndices() {
        if (indexScratchDepth > 0) indexScratchDepth--
    }

    // ------------------------------------------------------------------
    // 「变量名 → 定义」绑定缓存（PERF 2026-10-26 第二轮 / 2026-10-27 定稿）
    // ------------------------------------------------------------------

    /**
     * 每个变量访问原本要付**四次哈希查表**：`userVar` 的 `privateVars[funcKey]`、
     * `userVarsRaw[name]`、`upperOf(name)` 的 `upperNames[name]`、`userVars[upper]`；
     * 未命中用户变量再走 `registry.def(name)`。JFR（`perf3.jfr`，1462 条应用采样）实测
     * `lookupUserVar` 15.5% + `VariableRegistry.def` 5.6% + `upperOf` 5.0% ≈ **26%**，
     * 叶子帧 `StringLatin1.hashCode` 16.1% / `HashMap.getNode` 15.0% 基本都花在这里。
     *
     * 缓存把这一串压成「一次数组下标 + 两次引用比较」：`bindNames[slot] === name`
     * （`VarRef` 的名字是稳定字段，同一实例恒命中）+ 作用域判据（见下）。
     *
     * ## 作用域判据：只有「可能私有」的名字才绑当前帧
     *
     * 首版把 `bindPriv[slot] === currentPrivMap` 当无条件判据。`currentPrivMap` 在每次
     * `enterFunction`/`leaveFunction` 都可能换身份（没有私有变量的函数是 null），所以这个
     * 判据理论上会让热变量的缓存在每次跨调用时作废。
     *
     * **但实测它不是主因**（2026-10-27，`t61.jfr` 同窗口的计数器读数，2.75 亿次访问）：
     * `hit=33.45%`、`missScope=86,383`（**0.03%**）、`missEmpty=67`、
     * `missCollide=183,259,220`（**66.5%**）。真病根是**槽位冲突**：语料的热名字集合远大于
     * 512 槽，任何「按名字直接映射」的表都会被冲掉；而加大表会撞 L1 局部性这堵墙（4096 槽
     * 实测慢 12%，见 [BIND_SLOTS]）。所以按名字的表无论怎么调参都救不回来 —— 命中率的那一
     * 跳来自**按访问点绑定**（`VarRef` 站点字段，结构上零冲突），本表的 33% → 99% 是它的
     * 副产物（`VarRef` 命中后不再走到这里）。
     *
     * [SCOPE_ANY] 的作用因此不是「提升命中率」，而是**把这 0.03% 也消掉**，并且让命名语义
     * 与站点缓存对齐：[privateNames] 是「语料里**任何**函数声明过私有变量的名字」的集合
     * （声明期维护，`#DIM` 全在装配期落地），名字不在其中 ⇒ 无论当前帧是谁解析结果都一样 ⇒
     * 判据里不必比较作用域；名字在其中 ⇒ 保留严格判据（`bindPriv` 与 `currentPrivMap` 比
     * 身份）。两个分支都不会给错结果，差别只在命中率。
     *
     * 判据由 [nameScopedOf] 统一提供，读侧的 `VarRef` 站点缓存调
     * [VariableHandles.nameScoped] 拿的是同一个答案 —— 两条缓存路径不分叉。
     *
     * ## 为什么用「名字实例身份」而不是 equals
     * `name` 来自语句/表达式树的字段，全程是同一个 String 对象；身份比较既避开了
     * `String.equals` 的逐字符，也避开了 `hashCode()` 的重复计算。身份不匹配
     * （不同实例、同内容）只是退化成一次重查，**不会给错结果**。
     *
     * ## 失效
     * - 帧切换：不整表失效（那会把跨调用的热变量全冲掉），靠上面的判据自动区分。
     * - 声明新变量：[declareUserVar] 等声明点调 [invalidateBindCache] 整表清空（装载期行为，
     *   不在热路径上）。
     */
    private val bindNames = arrayOfNulls<String>(BIND_SLOTS)

    /**
     * 解析该条目时的作用域，或 [SCOPE_ANY]（该名字的作用域无关）。
     *
     * 用一个哨兵而不是另一个 `BooleanArray`：热路径每多碰一个平行数组就多一条缓存行，
     * 512 槽 × 3 个数组已经占满 L1 的一半，第 4 个数组的边际成本远大于它省下的那次比较。
     */
    private val bindPriv = arrayOfNulls<Any>(BIND_SLOTS)
    private val bindVals = arrayOfNulls<Any>(BIND_SLOTS)

    /**
     * 语料里**被某个函数声明为私有**的变量名（大写）。
     *
     * 只增不减：`privateVars` 本身没有删除路径（重名声明直接抛错），所以这张表能安全地
     * 当「该名字的作用域是否敏感」的判据。为空时（纯系统变量脚本）[bindOf] 完全跳过大写
     * 记忆表探测。
     */
    private val privateNames = HashSet<String>(64)

    /**
     * 当前帧的私有用户变量表（`privateVars[currentFuncKey]`，没有就是 null）。
     *
     * 只在 [enterFunction] / [leaveFunction] / 私有变量声明三处刷新 —— 那几处本来就是
     * 作用域变化点。有了它，作用域敏感的名字判断「当前帧解析成什么」只需一次引用比较，
     * 不必再查 `privateVars`（那本身又是一次哈希查表）。
     */
    private var currentPrivMap: MutableMap<String, UserVar>? = null

    /** 声明点整表清空（[declareUserVar] 等）；装载期行为，热路径不调用。 */
    private fun invalidateBindCache() {
        bindNames.fill(null)
    }

    /**
     * 解析一次「名字 → 用户变量 / 系统变量定义」，结果进绑定缓存。
     *
     * 语义与原来的 `userVar(name) ?: registry.def(name)` 逐字相同（私有变量优先当前帧，
     * 其次全局用户变量，最后系统变量），只是把结果记住了。查不到返回 null。
     */
    private fun bindOf(name: String): Any? {
        val slot = name.hashCode() and BIND_MASK
        if (bindNames[slot] === name) {
            val sc = bindPriv[slot]
            if (sc === currentPrivMap || sc === SCOPE_ANY) {
                val v = bindVals[slot]
                return if (v === BIND_MISSING) null else v
            }
        }
        val found: Any? = lookupUserVar(name) ?: registry.def(name)
        bindNames[slot] = name
        // 只有「某个函数声明过同名私有变量」时，解析结果才随作用域变化。
        bindPriv[slot] = if (nameScopedOf(name)) currentPrivMap else SCOPE_ANY
        bindVals[slot] = found ?: BIND_MISSING
        return found
    }

    /**
     * 当前作用域解析到的 [name] 是否恰为指定 [code] 的系统变量定义。
     * 用于 PICKUPCHARA 等按 `Identifier.Code` 豁免的站点（spec: Process.ScriptProc.cs:284）。
     */
    fun isSystemVarCode(name: String, code: Int): Boolean =
        (bindOf(name) as? VarDef)?.code == code

    /**
     * 系统变量被按**错的类型**读写时的文案（三型各说各的）。
     *
     * 存在理由：4.981 的三个浮点名进 [VariableRegistry] 后，`LOCALF` 这类名字在整型/字符串
     * 通道里也查得到定义，沿用改造前那句「是字符串变量」（整数↔字符串两型时代的写法）
     * 会把浮点说成字符串。口径与 [FloatUserVar] 的「是浮点变量，不能当整数读取」同一句式；
     * INT/STR 两型的原文案逐字不变。
     */
    private fun wrongTypeError(def: VarDef, want: String): CodeEE {
        val actual = when (def.type) {
            VarType.FLOAT -> "浮点"
            VarType.STR -> "字符串"
            VarType.INT -> "整数"
        }
        return CodeEE("变量 ${def.name} 是${actual}变量，不能$want")
    }

    /** 整型读的**唯一**函数体（按名入口与 [readIntH] 共用）。 */
    private fun readIntEntry(e: Any, indices: LongArray): Long {
        if (e is UserVar) {
            val slot = checkAndSlot(e, indices)
            return e.readInt((slot ushr 32).toInt(), slot.toInt())
        }
        val def = e as VarDef
        if (def.type != VarType.INT) throw wrongTypeError(def, "当整数读取")
        if (def.storage == Storage.PSEUDO) return pseudoInt(def, indices)
        if (def.storage == Storage.L_INT) {
            // 局部变量：长度按函数声明决定（可能大于默认 1000），[localInt] 自带 Long 口径
            // 判界；保留原路径（不是热路径的主要形态）。
            checkElement(def, indices)
            return localInt(def, indices[0])
        }
        val slot = checkFlat(def, indices)
        val charPos = (slot ushr 32).toInt()
        val elem = slot.toInt()
        return when (def.storage) {
            Storage.G_INT1 -> gInt1[def.index]?.get(elem) ?: 0L
            Storage.G_INT2 -> gInt2[def.index]?.get(elem) ?: 0L
            Storage.G_INT3 -> gInt3[def.index]?.get(elem) ?: 0L
            Storage.C_INT0 -> characters.int0[def.index].get(charPos, 0)
            Storage.C_INT1 -> characters.int1[def.index].get(charPos, elem)
            Storage.C_INT2 -> characters.int2[def.index].get(charPos, elem)
            else -> throw CodeEE("变量 ${def.name} 不是整数数组")
        }
    }

    /** 字符串读的**唯一**函数体（按名入口与 [readStrH] 共用）。 */
    private fun readStrEntry(e: Any, indices: LongArray): String {
        if (e is UserVar) {
            val slot = checkAndSlot(e, indices)
            return e.readStr((slot ushr 32).toInt(), slot.toInt())
        }
        val def = e as VarDef
        if (def.type != VarType.STR) throw wrongTypeError(def, "当字符串读取")
        if (def.storage == Storage.PSEUDO) return pseudoStr(def)
        if (def.storage == Storage.L_STR) {
            checkElement(def, indices)
            return localStr(def, indices[0])
        }
        val slot = checkFlat(def, indices)
        val charPos = (slot ushr 32).toInt()
        val elem = slot.toInt()
        return when (def.storage) {
            Storage.G_STR0 -> pool.lookup(gStr0[0])
            Storage.G_STR1 -> pool.lookup(gStr1[def.index][elem])
            Storage.C_STR0 -> pool.lookup(characters.str0[def.index].get(charPos, 0))
            Storage.C_STR1 -> pool.lookup(characters.str1[def.index].get(charPos, elem))
            Storage.CSV_CONST -> registry.csvTables[def.index][elem]
            else -> throw CodeEE("变量 ${def.name} 不是字符串数组")
        }
    }

    /**
     * `++`/`--`/`+=` 的**唯一**函数体（按名入口与 [plusIntH] 共用）。
     *
     * ## 4.981 溢出语义（2026-11-20 溢出族）
     *
     * `PlusValue` 在 4.981 全部改走 `SafeArithmetic.SafeAdd`（`VariableToken.cs:752`
     * 的 1 维数组、`:818` 的 2 维、`:888` 的 3 维、`:1062` 的角色标量等），越界时
     * `PrintWarning("整数溢出: {旧值} + {增量}")` 并**返回饱和值**（`SafeArithmetic.cs:7-20`）。
     *
     * `OperatorMethod.cs:807-817`（前置 `++`）/:830-840（前置 `--`）/:853-863（后置 `++`）
     * /:877-887（后置 `--`）那圈 `catch (OverflowException)` **不可达**：`PlusValue` 内部
     * 的 SafeAdd 已经把溢出吞成饱和值，不会再抛。所以上屏的文案是 SafeAdd 那一句
     * （`整数溢出: X + 1`），不是 catch 里的 `整数溢出: ++操作` —— 移植侧照此实现，
     * 既不漏告警也不重复打第二条。
     *
     * 后置形态的旧值 = 饱和后的新值 ∓ 1（MAX-1 / MIN+1，都在域内），与 4.981 catch 分支
     * 的返回值同值，见 `Expr.UnaryAfter` 的 KDoc。
     */
    private fun plusIntEntry(e: Any, name: String, indices: LongArray, delta: Long): Long {
        if (e is UserVar) {
            val slot = checkAndSlot(e, indices)
            val charPos = (slot ushr 32).toInt()
            val elem = slot.toInt()
            val nv = SafeArithmetic.add(e.readInt(charPos, elem), delta) { warnArithmeticOverflow(it) }
            e.writeInt(charPos, elem, nv)
            return nv
        }
        val def = e as VarDef
        if (def.storage == Storage.PSEUDO && def.pseudo != PseudoKind.WINDOW_TITLE) {
            throw pseudoAssignError(def, wantStr = false, arrayForm = false)
        }
        if (!def.isWritable) throw CodeEE("变量 ${def.name} 是常量，不能赋值")
        val cur = readIntEntry(e, indices)
        val nv = SafeArithmetic.add(cur, delta) { warnArithmeticOverflow(it) }
        writeIntEntry(e, name, indices, nv)
        return nv
    }

    /**
     * 整数溢出的唯一告警出口：4.981 是 `Console.PrintWarning`（**每次都打、不去重**），
     * 移植侧照上屏并落 `ClampWarnings` 的 overflow 桶（错误报告 / 定向单读取证）。
     *
     * 上屏走 [systemLineSink]（生产由 `ProcessRuntime` 接到
     * `evalContext.printSystemLine`）；直接改 `ClampWarnings` 而不上屏会让玩家看不见，
     * 只上屏而不留痕则崩溃报告里查不到 —— 两件都要。
     */
    private fun warnArithmeticOverflow(message: String) {
        val text = aux.clampWarnings().overflow(message)
        systemLineSink?.invoke(text)
    }

    // ==================================================================
    // 4.981 稀疏 1 维背板（VariableReader.readSparseIntOor 一族）
    //
    // 4.981 fork 把**只有 1 维**的内置数组换成字典背板：全局 `SparseArray<long>[]`
    // （VariableData.cs:44；1D 字符串同理）与角色 1 维（CharacterData.cs:25）都是，
    // 其下标器对任意 long 取键——缺席读返回默认值、写直接落字典（SparseArray.cs:25-40）
    // ⇒ **运行期下标越界不再报错**。解析期常量下标仍由 VariableTerm.Restructure →
    // VariableToken.CheckBounds 拦下（VariableTerm.cs:316-347），那条路继续走上面的严格
    // 函数体（readIntEntry 一族），本段只负责「越界那半场」。
    //
    // 入口只有一处：`VarRef` 先走严格通道，严格通道抛 CodeEE 且最后一位下标是运行期值
    // 时才转来这里（见 VarRef.lastIndexIsDynamic）。公共 API（readInt / writeInt /
    // plusInt）保持严格：既有单测钉的就是严格口径（VariablePoolTest 的 `DAY:-1` 必抛）。
    //
    // 覆盖层（overflow）是「写后读回」的必然后果：PC 实测 `ITEM:X = 7`（X = -1）之后
    // `{ITEM:X}` 读回 7、`ITEM:X += 5` 读回 5、`STR:X = "ab"` 读回 "ab"，落 no-op 会产生
    // 可观察差异。还真空语义：写**默认值**（0 / ""）等价于删键，与 SparseArray 的 setter 一致。
    // ==================================================================

    /** 覆盖层键：数组序号 + 角色行（非角色变量恒 0）+ 元素下标。 */
    private data class SparseKey(val array: Int, val pos: Int, val elem: Long)

    /**
     * 稀疏维度长度；-1 = 稠密。
     *
     * 只认「恰好 1 维」的内置 int/str 变量（全局或角色）：这与 4.981 里
     * `SparseArray<long>[]` / `SparseArray<string>[]` 的覆盖面一一对应。2D/3D 仍是
     * `long[][,]` 稠密数组（VariableData.cs:47,50）、CSV 常量表是稠密表、用户 `#DIM`
     * 在 fork 里也没换成字典背板 ⇒ 一律 -1（越界照旧抛，PC 同样）。
     */
    private fun sparseDimLength(def: VarDef): Int {
        if (def.dims.size != 1) return -1
        return when (def.storage) {
            Storage.G_INT1, Storage.G_STR1, Storage.C_INT1, Storage.C_STR1 -> def.dims[0]
            else -> -1
        }
    }

    /** 稠密部分的前置校验（IsForbid、下标个数）；判定顺序与文案逐字对齐 [checkFlat] 前两段。 */
    private fun requireSparseShape(def: VarDef, indices: LongArray) {
        if (def.isForbid) throw CodeEE("变量 ${def.name} 的尺寸为 0（IsForbid），不可使用")
        if (indices.size != def.argCount) {
            throw CodeEE("变量 ${def.name} 需要 ${def.argCount} 个下标（实际 ${indices.size}）")
        }
    }

    /** 角色行校验（越界抛 OoRCharaVarArg），返回合法行号。 */
    private fun requireSparseCharaRow(def: VarDef, pos: Long): Int {
        if (pos < 0 || pos >= characters.count) throw oorCharaVarArg(def.name, 1, pos)
        return pos.toInt()
    }

    /**
     * 越界访问的前置校验 + 覆盖层键。
     *
     * 只校验**稠密**部分：IsForbid、下标个数、角色行 —— 稀疏维度本身恰好
     * 因为「越界」才走到这里，不再判界。判定顺序与文案逐字对齐 [checkFlat] 的前两段。
     */
    private fun sparseKeyOf(def: VarDef, indices: LongArray): SparseKey {
        requireSparseShape(def, indices)
        if (!def.isCharacterData) return SparseKey(def.index, 0, indices[0])
        return SparseKey(def.index, requireSparseCharaRow(def, resolveCharaPos(indices[0])), indices[1])
    }

    override fun readSparseIntOor(name: String, indices: LongArray): Long {
        val e = resolveEntry(name) ?: throw CodeEE("未定义的变量 $name")
        val def = e as? VarDef
        if (def == null || sparseDimLength(def) < 0) return readIntEntry(e, indices)
        if (def.type != VarType.INT) throw wrongTypeError(def, "当整数读取")
        return sparseIntOverflow[sparseKeyOf(def, indices)] ?: 0L
    }

    override fun readSparseStrOor(name: String, indices: LongArray): String {
        val e = resolveEntry(name) ?: throw CodeEE("未定义的变量 $name")
        val def = e as? VarDef
        if (def == null || sparseDimLength(def) < 0) return readStrEntry(e, indices)
        if (def.type != VarType.STR) throw wrongTypeError(def, "当字符串读取")
        return sparseStrOverflow[sparseKeyOf(def, indices)] ?: ""
    }

    override fun writeSparseIntOor(name: String, indices: LongArray, value: Long) {
        val e = resolveEntry(name) ?: throw CodeEE("未定义的变量 $name")
        val def = e as? VarDef
        if (def == null || sparseDimLength(def) < 0) return writeIntEntry(e, name, indices, value)
        // DBG4 P3 观察口：与 writeIntEntry 同位置（校验前、miss 短路），断点行为一致。
        val probe = writeProbe
        if (probe != null && probe.watches(name)) runCatching { probe.onWriteInt(name, indices, value) }
        if (def.type != VarType.INT) throw wrongTypeError(def, "写入整数")
        if (!def.isWritable) throw CodeEE("变量 ${def.name} 是常量，不能赋值")
        val key = sparseKeyOf(def, indices)
        if (value == 0L) {
            sparseIntOverflow.remove(key)
        } else if (sparseIntOverflow.containsKey(key) || sparseIntOverflow.size < SPARSE_OVERFLOW_LIMIT) {
            // 满层时只挡**新增键**：改写已有键不增加堆占用，冻结它会让跑飞后已落层的格子
            // 静默停在旧值（KDoc 的「丢弃新写入」不包含这种情况）。
            sparseIntOverflow[key] = value
        }
    }

    override fun writeSparseStrOor(name: String, indices: LongArray, value: String) {
        val e = resolveEntry(name) ?: throw CodeEE("未定义的变量 $name")
        val def = e as? VarDef
        if (def == null || sparseDimLength(def) < 0) return writeStrEntry(e, name, indices, value)
        val probe = writeProbe
        if (probe != null && probe.watches(name)) runCatching { probe.onWriteStr(name, indices, value) }
        if (def.type != VarType.STR) throw wrongTypeError(def, "写入字符串")
        if (!def.isWritable) throw CodeEE("变量 ${def.name} 是常量，不能赋值")
        val key = sparseKeyOf(def, indices)
        if (value.isEmpty()) {
            sparseStrOverflow.remove(key)
        } else if (sparseStrOverflow.containsKey(key) || sparseStrOverflow.size < SPARSE_OVERFLOW_LIMIT) {
            // 同整数侧：满层只挡新增键，改进已有键照常落层。
            sparseStrOverflow[key] = value
        }
    }

    override fun plusSparseIntOor(name: String, indices: LongArray, delta: Long): Long {
        // 稀疏背板同样走 SafeAdd（4.981 的 SparseArray 写回也经由 PlusValue →
        // VariableToken.cs:752 的钳制）：`ITEM:-1 += 5` 这类形态不得在溢出时回绕。
        val nv = SafeArithmetic.add(readSparseIntOor(name, indices), delta) { warnArithmeticOverflow(it) }
        writeSparseIntOor(name, indices, nv)
        return nv
    }

    override fun keywordToInteger(varName: String, dim: Int, keyword: String): Long {
        if (varName.uppercase() == "RELATION") {
            if (dim != 1) throw CodeEE("变量 RELATION 的第 ${dim + 1} 个参数不能用字符串指定")
            val tmpl = templatesByName[keyword]
                ?: throw CodeEE("未定义角色名 \"$keyword\"（chara*.csv 中不存在）")
            return tmpl.no
        }
        if (userVar(varName) != null) {
            // ERD 用户变量关键字表（spec: ConstantData.cs:1090-1190 的 VAR*/CVAR* 分支）：
            // 文件 = `<变量名>.csv`（1D）或 `<变量名>@<维>.csv`（2D/3D），装载点见
            // `UserKeywordTables.install`；这里只查表。
            val table = userKeywordTable(varName, dim)
                ?: throw CodeEE(
                    "变量 $varName 的第 ${dim + 1} 个参数不能用字符串指定" +
                        "（未找到 ERD 表 ${varName.uppercase()}.csv）",
                )
            // 空关键词先于查表报错（VariableStrArgTerm.GetIntValue 的 KeyWordCanNotEmpty）。
            if (keyword.isEmpty()) throw CodeEE("关键字不能为空")
            return table[keyword]?.toLong()
                ?: throw CodeEE("${varName.uppercase()}.csv 中未定义关键字 \"$keyword\"")
        }
        return registry.keywordIndex(varName, dim, keyword).toLong()
    }

    // ------------------------------------------------------------------
    // ERD 用户变量关键字表（spec: ErhLoader.cs:344-392 + ConstantData.cs:758-803）
    // ------------------------------------------------------------------

    /** 用户变量名（大写）+ 0 基下标位置 → 关键字表。装载点 = `UserKeywordTables.install`。 */
    private val userKeywordTables = HashMap<Pair<String, Int>, Map<String, Int>>()

    /** 挂一张 ERD 表到 `(变量名, 下标位置)`；同键后到者覆盖（同一变量多处私有声明共享文件）。 */
    fun registerKeywordTable(varName: String, dim: Int, table: Map<String, Int>) {
        userKeywordTables[varName.uppercase() to dim] = table
    }

    /** 查 ERD 表；null = 该变量在这个下标位置没有表（不是用户变量也返回 null）。 */
    fun userKeywordTable(varName: String, dim: Int): Map<String, Int>? =
        userKeywordTables[varName.uppercase() to dim]

    /**
     * `GETNUM` / `ERDNAME` 的维度后缀查表（原版 `TryKeywordToInteger` /
     * `TryIntegerToKeyword`，ConstantData.cs:849-895）。
     *
     * 原版把第三参**直接拼进键名**（`FunctionMethodCreator.cs:4819` Getnum / `:8397` ErdName）：
     * 省略 ⇒ **裸变量名**；显式 ⇒ `名字@<第三参>`。而 ERD 表的注册键（`ErhLoader.cs:273-311`）是
     * 1 维变量 = 裸名（`:279`），多维变量 = `名字@1` / `名字@2` / `名字@3`（`:291` / `:308`）。
     * ⇒ 两个键空间**不可互换**：省略后缀只有 **1 维**变量能命中，显式后缀只有 **多维**
     * 变量的合法维度号能命中；交叉形态在原版一律查表失败（Getnum 折 `-1`、ErdName 折空串，
     * `ConstantData.cs:866` / `:884` 的 `TryGetValue` 落空）。
     *
     * 本层把「键」投影成**完整下标位**（角色变量第 0 位是角色维，注册侧见
     * `UserKeywordTables`），故后缀必须按同一投影换算；旧实现把 `null` 当成 `@1` 再换算，
     * 于是「多维 + 省略后缀」会误命中 `名字@1` 表、「1 维 + 显式后缀」会误命中裸名表，
     * 均与原版相反（语料无此二形态，纯对齐）。
     */
    fun userKeywordTableBySuffix(varName: String, dimSuffix: Long?): Map<String, Int>? {
        val v = userVar(varName) ?: return null
        val dims = v.spec.dims.size
        val charaOffset = if (v.spec.isCharaData) 1 else 0
        if (dimSuffix == null) {
            // 省略第三参 ⇒ 裸名键。只有 1 维变量的 ERD 表以裸名挂载（其余维数只有 `名字@n`）。
            if (dims != 1) return null
            return userKeywordTable(varName, charaOffset)
        }
        // 显式第三参 ⇒ `名字@n` 键。1 维变量没有 `名字@n` 条目，不许回落裸名表。
        if (dims < 2 || dimSuffix < 1 || dimSuffix > dims) return null
        val pos = (dimSuffix - 1).toInt() + charaOffset
        return userKeywordTable(varName, pos)
    }

    /** [userKeywordTableBySuffix] 的反查（`TryIntegerToKeyword`）；未命中返回 null。 */
    fun userKeywordNameBySuffix(varName: String, dimSuffix: Long?, value: Long): String? {
        val table = userKeywordTableBySuffix(varName, dimSuffix) ?: return null
        if (value < 0 || value > Int.MAX_VALUE) return null
        return table.entries.firstOrNull { it.value.toInt() == value.toInt() }?.key
    }

    // ==================================================================
    // 写
    // ==================================================================

    override fun writeInt(name: String, indices: LongArray, value: Long) =
        writeIntEntry(resolveEntry(name) ?: throw CodeEE("未定义的变量 $name"), name, indices, value)

    override fun writeStr(name: String, indices: LongArray, value: String) =
        writeStrEntry(resolveEntry(name) ?: throw CodeEE("未定义的变量 $name"), name, indices, value)

    /** 浮点写入口（[VariableWriter.writeFloat] 的实现）。解析序见 [readFloat] 的 KDoc。 */
    override fun writeFloat(name: String, indices: LongArray, value: Double) =
        writeFloatEntry(resolveFloatEntry(name) ?: throw CodeEE("未定义的变量 $name"), name, indices, value)

    /** 浮点增量入口（[VariableReader.plusFloat] 的实现）。 */
    override fun plusFloat(name: String, indices: LongArray, delta: Double): Double =
        plusFloatEntry(resolveFloatEntry(name) ?: throw CodeEE("未定义的变量 $name"), name, indices, delta)

    /**
     * 整型写的**唯一**函数体（按名入口与 [writeIntH] 共用）。
     *
     * [name] 只喂写观察口：`VarWriteProbe.watches` 是大小写敏感的名单判定，传源拼写才与
     * 改造前的调试断点行为逐字一致（存储定位只认 [e]）。
     */
    private fun writeIntEntry(e: Any, name: String, indices: LongArray, value: Long) {
        // DBG4 P3 观察口（入口、校验前）：miss 短路零分配；命中才进 runCatching 吞口。
        // 校验前挂点意味着校验失败的写入也会发事件（new = 请求值），KDoc 已声明。
        val p = writeProbe
        if (p != null && p.watches(name)) runCatching { p.onWriteInt(name, indices, value) }
        if (e is UserVar) {
            val slot = checkAndSlot(e, indices)
            e.writeInt((slot ushr 32).toInt(), slot.toInt(), value)
            return
        }
        val def = e as VarDef
        if (def.type != VarType.INT) throw wrongTypeError(def, "写入整数")
        if (def.storage == Storage.PSEUDO) throw pseudoAssignError(def, wantStr = false, arrayForm = false)
        if (!def.isWritable) throw CodeEE("变量 ${def.name} 是常量，不能赋值")
        if (def.storage == Storage.L_INT) {
            checkElement(def, indices)
            setLocalInt(def, indices[0], value)
            return
        }
        val slot = checkFlat(def, indices)
        val charPos = (slot ushr 32).toInt()
        val elem = slot.toInt()
        when (def.storage) {
            Storage.G_INT1 -> intCol1(def.index)[elem] = value
            Storage.G_INT2 -> intCol2(def.index)[elem] = value
            Storage.G_INT3 -> intCol3(def.index)[elem] = value
            Storage.C_INT0 -> characters.int0[def.index].set(charPos, 0, value)
            Storage.C_INT1 -> characters.int1[def.index].set(charPos, elem, value)
            Storage.C_INT2 -> characters.int2[def.index].set(charPos, elem, value)
            // 整数伪变量全部只读：上面 `pseudoAssignError` 已无条件抛出，本分支不可达。
            // 保留是为了与 writeStrEntry 的 PSEUDO 分支（那条是活路径）对称，别误删。
            Storage.PSEUDO -> setPseudo(def, value)
            else -> throw CodeEE("变量 ${def.name} 不能写入整数")
        }
    }

    /** 字符串写的**唯一**函数体（按名入口与 [writeStrH] 共用）；[name] 口径同上。 */
    private fun writeStrEntry(e: Any, name: String, indices: LongArray, value: String) {
        // DBG4 P3 观察口（入口、校验前），同 writeInt 的守卫判据
        val p = writeProbe
        if (p != null && p.watches(name)) runCatching { p.onWriteStr(name, indices, value) }
        if (e is UserVar) {
            val slot = checkAndSlot(e, indices)
            e.writeStr((slot ushr 32).toInt(), slot.toInt(), value)
            return
        }
        val def = e as VarDef
        if (def.type != VarType.STR) throw wrongTypeError(def, "写入字符串")
        if (!def.isWritable) throw CodeEE("变量 ${def.name} 是常量，不能赋值")
        if (def.storage == Storage.L_STR) {
            checkElement(def, indices)
            setLocalStr(def, indices[0], pool.intern(value))
            return
        }
        val slot = checkFlat(def, indices)
        val charPos = (slot ushr 32).toInt()
        val elem = slot.toInt()
        val id = pool.intern(value)
        when (def.storage) {
            Storage.G_STR0 -> gStr0[0] = id
            Storage.G_STR1 -> gStr1[def.index][elem] = id
            Storage.C_STR0 -> characters.str0[def.index].set(charPos, 0, id)
            Storage.C_STR1 -> characters.str1[def.index].set(charPos, elem, id)
            // 字符串伪变量（WINDOW_TITLE 可写，其余在 setPseudoStr 里抛「不能赋值」）：
            // 与 writeIntEntry 不同，这里**没有**前置的 pseudoAssignError 拦截，分支是活路径。
            Storage.PSEUDO -> setPseudoStr(def, value)
            else -> throw CodeEE("变量 ${def.name} 不能写入字符串")
        }
    }

    // ==================================================================
    // 句柄化存取（T2-11 的句柄层；T2-23 的装期绑定消费它）
    //
    // 句柄 = 本 store 私有的小整数下标，指向 [handleEntries] 里的**既有**条目
    // （`UserVar` 或 `VarDef` 本体，不是复制品）。因此按句柄访问与按名访问走的是同一份
    // 函数体（readIntEntry 一族），差别只在「名字 → 条目」这一步有没有做。
    //
    // 私有变量的句柄带隐含前提：解析时的栈顶帧 == 使用时执行帧。调用方（VM）的缓存键
    // 因此必须是 `(函数, 变量名串池下标)`，见 `Vm.varHandle`。
    //
    // 句柄长期有效的前提是「条目实例不被替换」：本类的 [declareUserVar] 重名即抛
    // （不覆盖）、重置走 `setDefault()` 原地清零、读档走原地回填 ⇒ `UserVar` 与
    // `VarDef` 一经注册就不换实例，句柄不会指向陈旧对象。若将来引入「热重载替换变量
    // 实例」，必须同时让 VM 的 `varHandleTables` 作废（换 store 那条判据救不了同池换实例）。
    // ==================================================================

    /** 句柄 → 条目。下标 0 是 [VariableHandles.NONE] 的占位（永远不读）。 */
    private val handleEntries: ArrayList<Any> = ArrayList<Any>(64).apply { add(Any()) }

    /** 条目 → 句柄（`VarDef`/`UserVar` 都未覆写 equals ⇒ 天然身份语义）。 */
    private val handleSlots: HashMap<Any, Int> = HashMap(64)

    /**
     * 取句柄对应的条目。
     *
     * 越界与哨兵一律 [CodeEE]：句柄是本层分配的，坏句柄只可能来自「跨 store 复用」
     * 或调用方自己算错。裸 `IndexOutOfBoundsException` 没有变量名也没有行号，
     * 与「字节码不完整必须 CodeEE」的全局口径冲突。
     *
     * **本层只做严格存取，不接稀疏补径**（QB-A1 遗留缺口，2026-11-27 写明）：`readIntH` /
     * `readStrH` / `plusIntH` / `writeIntH` / `writeStrH` 一族对 1 维内置数组的越界下标
     * 照旧抛 `CodeEE`；「运行期下标越界 ⇒ 读默认值 / 写进 sparse 覆盖层」的判据（常量下标
     * 仍抛、运行期下标才容忍）只有调用方持有，所以补径统一在外层做：表达式通道由
     * `VarRef.getIntValue` 等五路在 catch 后调 `readSparseIntOor` 一族，栈码由
     * `Vm.readVarInt` 等五个口在 catch 后调同一族（C# 侧判据见
     * `Runtime/Script/SparseArray.cs:25-40`，越界容忍发生在数据层，句柄口是其最内层落点）。
     * 把补径下推到本层会让「常量下标越界」也静默通过，与装载期拒绝的口径分叉。
     */
    private fun entryOf(handle: Int): Any {
        if (handle <= VariableHandles.NONE || handle >= handleEntries.size) {
            throw CodeEE("变量句柄 $handle 无效（句柄只在分配它的变量池内有效）")
        }
        return handleEntries[handle]
    }

    private fun internHandle(e: Any): Int {
        handleSlots[e]?.let { return it }
        val h = handleEntries.size
        handleEntries.add(e)
        handleSlots[e] = h
        return h
    }

    /**
     * 解析整型变量句柄。
     *
     * **不做类型过滤**：字符串变量也会拿到合法句柄，`readIntH` 再按与按名路径**同一句**
     * 报错（用户变量走 `UserVar.readInt` 的「不是整数变量」，系统变量走「是字符串变量，
     * 不能当整数读取」）。在这里提前过滤会让两条路径的报错文案分叉。
     */
    override fun resolveInt(name: String): Int =
        resolveEntry(name)?.let { internHandle(it) } ?: VariableHandles.NONE

    /** 解析字符串变量句柄；口径同 [resolveInt]。 */
    override fun resolveStr(name: String): Int =
        resolveEntry(name)?.let { internHandle(it) } ?: VariableHandles.NONE

    override fun readIntH(handle: Int, indices: LongArray): Long = readIntEntry(entryOf(handle), indices)

    override fun readStrH(handle: Int, indices: LongArray): String = readStrEntry(entryOf(handle), indices)

    override fun plusIntH(handle: Int, indices: LongArray, delta: Long): Long =
        plusIntEntry(entryOf(handle), handleNameForProbe(handle), indices, delta)

    override fun writeIntH(handle: Int, name: String, indices: LongArray, value: Long) =
        writeIntEntry(entryOf(handle), name, indices, value)

    override fun writeStrH(handle: Int, name: String, indices: LongArray, value: String) =
        writeStrEntry(entryOf(handle), name, indices, value)

    /**
     * 该名字的解析结果是否随私有作用域变化（[VariableHandles.nameScoped] 的实现）。
     *
     * 唯一判据是 [privateNames]：里面的名字在语料某个函数里被声明过私有 `#DIM`，
     * 于是「当前帧是谁」会影响解析结果；不在里面的名字（绝大多数系统变量与全局用户
     * 变量）无论从哪个函数访问都解析成同一条目。
     *
     * 与 [bindOf] **共用**这一个函数：读侧的 `VarRef` 站点缓存与写侧的按名字缓存
     * 用同一套语义决定「要不要绑作用域」，两边不可能分叉。`#DIM` 全在装配期落地
     * （见 `GameSession` 的启动序列），执行期集合不再变化。
     */
    private fun nameScopedOf(name: String): Boolean =
        privateNames.isNotEmpty() && privateNames.contains(upperOf(name))

    override fun nameScoped(name: String): Boolean = nameScopedOf(name)

    /**
     * 当前私有作用域的身份 = 当前帧的私有变量表本体。
     *
     * 用表**身份**而不是函数名：没有私有变量的函数（以及顶层）都返回 null，它们的解析
     * 结果相同（只看全局/系统），共用同一个键正合适；有私有变量的函数各自一张表，
     * 身份互不相同。声明新私有变量走 `getOrPut` 复用既有那张表（身份不变）并调
     * [invalidateBindCache]，读侧缓存由 `VarRef` 的 `(reader, scopeKey)` 键与
     * [resolveInt] 的 `bindOf` 各自兜住。
     */
    override fun scopeKey(): Any? = currentPrivMap

    /**
     * [VariableHandles.plusIntH] 的观察口名字。
     *
     * `plusInt` 的 `++/--` 在**系统变量**分支内部会走一次 `writeInt`（观察口随之触发），
     * 而按句柄入口没有源拼写可传。这里退回变量表里的规范名（与按名路径的 `def.name`
     * 同一字符串）—— 大小写敏感名单在 `++/--` 上本来就要写规范名才能命中，
     * 行为与改造前的 `writeInt(name=调用方拼写)` 只在「调用方用了非规范拼写」时有差异，
     * 而那条差异在原实现里同样存在（`watches` 大小写敏感 ⇒ 非规范拼写本就不命中）。
     */
    private fun handleNameForProbe(handle: Int): String =
        when (val e = entryOf(handle)) {
            is UserVar -> e.def.name
            else -> (e as VarDef).name
        }

    // ==================================================================
    // 数组语义
    // ==================================================================

    /** VARSIZE。spec: VariableData.cs:62-74,154-166,202-210；REF 另见 ReferenceToken.cs:32-56 */
    fun getLength(name: String, dimension: Int = -1): Int {
        userVar(name)?.let { v ->
            val rank = v.def.dims.size
            if (v.spec.isRef) {
                // spec: ReferenceToken.cs:32-56 —— 未绑定目标抛 EmptyRefVar，已绑定返回目标数组长度。
                // 旧实现直接返回声明尺寸（REF 恒为 0），VARSIZE 会静默得到 0。
                val ref = v as RefUserVar
                val len = ref.boundLength()
                    ?: throw emptyRefVar(v.def.name)
                if (dimension < 0) {
                    // spec: ReferenceToken.cs:38-41 —— array != null 但 Dimension != 1 时
                    // 无参 GetLength 抛 GetSizeDimError（实参 = 维数、变量名，`Lang.cs:1630`）。
                    if (rank != 1) throw getSizeDimError(rank, v.def.name)
                    return len
                }
                if (dimension >= rank) {
                    // 官方逐字（2026-11-05 lane negrange）：ReferenceToken.cs:55 的 GetSizeNonExistDim，
                    // 实参 = varName。旧自造串「变量 X 不存在第 N 维（维度 R）」退役。
                    throw getSizeNonExistDim(v.def.name)
                }
                // spec: ReferenceToken.cs:45-56 —— 每维长度 = `array.GetLength(dimension)`，
                // 即**目标数组的形状**（不是声明尺寸，REF 声明期恒 0）。形状由绑定点
                // （ProcessRuntime.bindRef → RefUserVar.bindInt/bindStr）随目标一起记录；
                // 原版目标 rank 恒等于声明 rank（MatchType，:163-167），形状与 rank 不符
                // 即绑定不信任，不许按错位形状给值。手工绑定只给了压平数组时，1 维仍按
                // 目标长度返回（旧口径，:32-43 GetLength() = array.Length），多维没有形状
                // 可查 ⇒ 报「长度未知」而不是静默给一个 0。
                val dims = ref.targetDims
                if (dims != null && dims.size == rank) return dims[dimension]
                if (rank == 1) return len
                throw CodeEE(
                    "变量 $name 的第 ${dimension + 1} 维长度未知：引用目标的各维长度未随绑定记录" +
                        "（仅手工绑定未提供形状时可见）",
                )
            }
            if (dimension < 0) {
                // spec: UserDefinedVariableToken.cs:40-47 —— 非 REF 的用户变量同形态抛
                // GetSizeDimError（`Lang.cs:1630`；实参 = Dimension、varName）。
                if (rank != 1) throw getSizeDimError(rank, v.def.name)
                return v.def.dims[0]
            }
            return v.def.length(dimension)
        }
        // 系统浮点（`LOCALF`/`ARGF` 有长度、`RESULTF` 是 0 维没有长度）在注册表里有定义，
        // 但长度是**按当前帧**算的（`#LOCALFSIZE` / 形参声明 / VARSIZE 档位三者取上界），
        // 不是注册表里那个装载期 `dims[0]` ⇒ 先于下面的通用支问它们，
        // 否则 `VARSIZE("LOCALF")` 会报「未定义的变量」。
        builtinFloatOf(name)?.let { b ->
            when (b) {
                is FloatLocal -> {
                    if (dimension > 0) throw CodeEE("变量 ${b.name} 不存在第 ${dimension + 1} 维")
                    return b.size
                }
                is FloatScalar -> throw CodeEE("伪变量 ${upperOf(name)} 没有尺寸")
            }
        }
        val def = registry.def(name) ?: throw CodeEE("未定义的变量 $name")
        if (def.storage == Storage.PSEUDO) throw CodeEE("伪变量 ${def.name} 没有尺寸")
        if (def.storage == Storage.CSV_CONST) {
            if (dimension > 0) throw CodeEE("变量 ${def.name} 不存在第 ${dimension + 1} 维")
            return def.dims[0]
        }
        if (def.storage == Storage.L_INT || def.storage == Storage.L_STR) {
            val f = topFrame() ?: throw CodeEE("变量 ${def.name} 只能在函数内使用")
            return localSizeOf(f, def)
        }
        // 0 长度数组（IsForbid）的 GetLength 仍返回 0：C# 各 token 的 GetLength 直接返回
        // array.Length（spec: VariableData.cs:25 记 IsForbid = Length == 0，:62-65/:154-166
        // 的 GetLength 本身不抛），元素访问才由 CheckElement 判越界。旧实现抛 CodeEE 会让
        // VARSIZE 与 VARSET 的缺省区间（end = GetLength()）在禁用数组上直接失败。
        if (dimension < 0) {
            // 官方按 token 族分三条键，本支按 storage 族分流（2026-11-05 lane errtext4 收文案）：
            // - 角色变量 0 维 = GetSize0DCharaVar（CharaVariableToken.cs:36-38）；
            // - 角色变量多维 = GetSizeCharaVarWithoutDim（:40）；
            // - 其余（系统全局 / 用户变量族）= GetSizeDimError（VariableData.cs:156「2」/:256「3」、
            //   UserDefinedVariableToken.cs:46）。
            // 判界条件一字未动（仍 `rank != 1` 才抛）：0 维非角色变量原版不抛、本层历来抛，
            // 那是**语义**偏差、不属本波文案面，登记在交付回执。
            val rank = def.dims.size
            if (rank != 1) {
                throw when {
                    def.isCharacterData && rank == 0 -> getSize0DCharaVar(def.name)
                    def.isCharacterData -> getSizeCharaVarWithoutDim(rank, def.name)
                    else -> getSizeDimError(rank, def.name)
                }
            }
            return def.dims[0]
        }
        // spec: CharaVariableToken.GetLength(dimension) —— dimension 直接索引元素尺寸（不含角色位置）
        return def.length(dimension)
    }

    /**
     * 区间赋值合法性：端点允许等于长度。spec: VariableData.cs:89-100
     *
     * 官方端点越界的文案是 `Error.OoRInstructionArg`（`{funcName}命令的第{argNo}个参数({值})超出数组"{变量名}"的范围`），
     * 实参号由官方各调用点自带（VARSET=3/4、SUMARRAY=2/3…）。本函数是官方
     * `IsArrayRangeValid` 的移植侧镜像、**生产无调用点**（现存 caller 只有 vars 测试装置），
     * 参数号按「区间双端点在实参表中的 1 基位置」默认 1/2，由调用方按自己的语句覆盖
     * （2026-11-05 lane negrange：退役自造串「X 的第 1/2 个区间参数 N 越界（变量 Y 长度 L）」，
     * 判界逻辑一字未动）。
     */
    fun isArrayRangeValid(
        name: String,
        indices: LongArray,
        index1: Long,
        index2: Long,
        funcName: String = "SET",
        startArgNo: Int = 1,
        endArgNo: Int = 2,
    ) {
        val def = registry.def(name) ?: throw CodeEE("未定义的变量 $name")
        checkElement(def, indices)
        // 角色变量的区间按第 1 个元素维判定（spec: CharaVariableToken.cs:72-83 用的是 sizes[0]）；
        // 全局 2D/3D 按最后一维（spec: VariableData.cs:185-196 / :289-300）；
        // 局部变量按函数声明的实际长度（spec: LocalVariableToken.cs:47-58）。
        val len = when {
            // 0 维角色变量：原版 `sizes[0]` 在空 sizes 上崩成裸 IndexOutOfRangeException
            // （CharaVariableToken.cs:72-83 无前置判），Lang 表无对应串 ⇒ 崩溃折码、自造允许。
            def.isCharacterData -> def.dims.firstOrNull() ?: throw CodeEE("变量 ${def.name} 不是数组，没有区间")
            def.storage == Storage.L_INT || def.storage == Storage.L_STR -> {
                val f = topFrame() ?: throw CodeEE("变量 ${def.name} 只能在函数内使用")
                localSizeOf(f, def)
            }
            else -> def.dims.last()
        }
        if (index1 < 0 || index1 > len) {
            throw oorInstructionArg(funcName, startArgNo, index1, def.name)
        }
        if (index2 < 0 || index2 > len) {
            throw oorInstructionArg(funcName, endArgNo, index2, def.name)
        }
    }

    /**
     * 批量赋值：从 indices 指定的位置起连续覆盖。spec: VariableData.cs:38-46
     *
     * **先查 userVar 再查 registry**（A15-E2E 任务 2；spec: e2e diagnosis §1）：与标量
     * 写入口 [writeInt]（:168-173）同序。旧实现只查 `registry.def`，私有/全局 `#DIM`
     * 数组的批量形态（`ARR = 1,2,3`，经 sem StatementExecutor.kt:1212/1216 调入）
     * 一律误报"未定义的变量"。未命中 registry 的报错文案与标量路径保持同口径。
     * 命中 userVar 时逐元素复用 [writeInt] —— 下标个数/越界/REF/常量的检查语义
     * 全部由它自带的 userVar 分支覆盖（checkAndSlot/refElem），行为与原
     * registry 分支对私有变量等价。
     */
    fun setValues(name: String, indices: LongArray, values: LongArray) {
        if (userVar(name) != null) {
            val lastDim = if (indices.isEmpty()) 0 else indices.size - 1
            val base = if (indices.isEmpty()) longArrayOf(0L) else indices
            val start = base[lastDim]
            for (i in values.indices) {
                val idx = base.copyOf()
                idx[lastDim] = start + i
                writeInt(name, idx, values[i])
            }
            return
        }
        val def = registry.def(name) ?: throw CodeEE("未定义的变量 $name")
        if (def.type != VarType.INT) throw CodeEE("变量 ${def.name} 不是整数数组")
        // 原版的数组形态 SetValue(long[]) 只由数组 token 覆写（VariableData.cs:38/125/221/461/572/
        // 1166/1346/…），非数组目标落基类 VariableToken.cs:177-180。整条拒绝发生在任何写入之前，
        // 不留「0 号位先落盘、后续位才报越界」的半写态。
        if (def.storage == Storage.PSEUDO) throw pseudoAssignError(def, wantStr = false, arrayForm = true)
        if (def.storage == Storage.C_INT0) {
            // C_INT0（ISASSI/NO）的 CharaIntVariableToken 未覆写 SetValue(long[])
            // （spec: VariableData.cs:412-441 无该覆写）⇒ 基类 CallNDStrAsInt
            // （zhs xml:352）。旧实现逐元素写：0 号位先落盘、第 2 位起才报越界。
            throw CodeEE("非数值数组变量\"${def.name}\"被当作数值调用")
        }
        if (!def.isWritable) throw CodeEE("变量 ${def.name} 是常量，不能赋值")
        checkElement(def, indices)
        val lastDim = indices.size - 1
        // 起始下标保持 Long 直传：先 toInt 会把 2^32 回绕成 0，后续逐元素 writeInt
        // 的越界检查（LocalVariableToken.cs:39-45 的 long 口径）就永远看不到原始下标。
        val start = indices[lastDim]
        for (i in values.indices) {
            val idx = indices.copyOf()
            idx[lastDim] = start + i
            writeInt(def.name, idx, values[i])
        }
    }

    /** 批量赋值（字符串形态）。userVar 回落口径同 [setValues] 整数重载，复用 [writeStr]。 */
    fun setValues(name: String, indices: LongArray, values: Array<String>) {
        if (userVar(name) != null) {
            val lastDim = if (indices.isEmpty()) 0 else indices.size - 1
            val base = if (indices.isEmpty()) longArrayOf(0L) else indices
            val start = base[lastDim]
            for (i in values.indices) {
                val idx = base.copyOf()
                idx[lastDim] = start + i
                writeStr(name, idx, values[i])
            }
            return
        }
        val def = registry.def(name) ?: throw CodeEE("未定义的变量 $name")
        if (def.type != VarType.STR) throw CodeEE("变量 ${def.name} 不是字符串数组")
        // 原版的数组形态 SetValue(string[]) 只由数组 token 覆写（VariableData.cs:353/532/1253/…）。
        // G_STR0（StrVariableToken）/C_STR0（CharaStrVariableToken）/伪变量（WINDOW_TITLE 等）
        // 都没有数组形态 ⇒ 基类 VariableToken.cs:182-185 抛 CallNDIntAsStr（zhs xml:353）。
        // 旧实现这里逐元素写：0 维目标（SAVEDATA_TEXT/WINDOW_TITLE）的 indices 为空，
        // indices[size-1] 直接 IndexOutOfBoundsException —— ERB `SAVEDATA_TEXT '= "a", "b"`
        // 实测崩溃（2026-10-25）；C_STR0 则是 0 号位先落盘的半写态。整条前移拒绝。
        if (def.storage == Storage.PSEUDO) throw pseudoAssignError(def, wantStr = true, arrayForm = true)
        if (def.storage == Storage.G_STR0 || def.storage == Storage.C_STR0) {
            throw CodeEE("非字符串数组变量\"${def.name}\"被当作字符串调用")
        }
        if (!def.isWritable) throw CodeEE("变量 ${def.name} 是常量，不能赋值")
        checkElement(def, indices)
        val lastDim = indices.size - 1
        // 同整数重载：起始下标不许先 toInt（2^32 回绕成 0）。
        val start = indices[lastDim]
        for (i in values.indices) {
            val idx = indices.copyOf()
            idx[lastDim] = start + i
            writeStr(def.name, idx, values[i])
        }
    }

    /**
     * 批量赋值的浮点形态（`SET 倍率, 1.0, 2.0` 一类）。
     *
     * 与整数/字符串重载同一口径：**先查 userVar 再查系统表**，未命中复用 [writeFloat]
     * 逐元素写 ⇒ 下标个数/越界/常量的检查语义与标量写完全一致（同一函数体，不可能分叉）。
     * 原版 `SetValue(double[])` 只由浮点数组 token 覆写（fork-src 的 `dataFloatArray` 一族，
     * 转引 specs/variables.yaml float_vars.storage）；0 维的 `RESULTF` 没有数组形态 ⇒
     * 与 [setValues] 的 G_STR0 分支同方向报「被当作数组调用」。
     */
    fun setValues(name: String, indices: LongArray, values: DoubleArray) {
        val e = resolveFloatEntry(name) ?: throw CodeEE("未定义的变量 $name")
        if (e is FloatScalar) throw CodeEE("非数组浮点变量\"$name\"被当作数组调用")
        val lastDim = if (indices.isEmpty()) 0 else indices.size - 1
        val base = if (indices.isEmpty()) longArrayOf(0L) else indices
        val start = base[lastDim]
        if (values.isNotEmpty()) {
            // 前移判界（整数/字符串重载的同一口径，见上面两段 KDoc 的「整条前移拒绝」）：
            // 逐元素写会先把 0..n-1 落成新值、才在越界那一格报错 ⇒ `#DIMF 倍率,3` 上
            // `SET 倍率, 1,2,3,4` 留下半写态。区间连续，两端合法即全合法。
            val last = base.copyOf()
            last[lastDim] = start
            checkFloatArraySlot(e, name, last)
            if (values.size > 1) {
                val tail = base.copyOf()
                tail[lastDim] = start + values.size - 1
                checkFloatArraySlot(e, name, tail)
            }
        }
        for (i in values.indices) {
            val idx = base.copyOf()
            idx[lastDim] = start + i
            writeFloat(name, idx, values[i])
        }
    }

    /** [writeFloatEntry] 的前置校验部分（不写值）；数组形态赋值的前移判界用。 */
    private fun checkFloatArraySlot(e: Any, name: String, indices: LongArray) {
        when (e) {
            is FloatUserVar -> checkAndSlot(e, indices)
            is FloatLocal -> checkFloatLocalSlot(e, name, indices)
            is FloatScalar -> checkFloatScalarSlot(name, indices)
            else -> throw CodeEE("变量 $name 不是浮点变量")
        }
    }

    /**
     * 伪变量赋值的报错分派表。
     *
     * 原版的「伪变量」由三类 token 组成，赋值报错按 token 类虚派发，本层把三类压进同一个
     * [Storage.PSEUDO] 桶后按 [PseudoKind] 还原：
     * - **ConstantToken** 家族（GAMEBASE_*，spec: VariableData.cs:613-635）→ AssignToConst
     *   （`试图赋值给只读变量"{0}"`，zhs xml:307）；
     * - **直继 VariableToken** 的 WINDOW_TITLE/MONEYLABEL/DRAWLINESTR（spec:
     *   VariableData.cs:943-985）未覆写 SetValue/PlusValue ⇒ 落基类 VariableToken.cs:166-194，
     *   标量形态（[arrayForm] = false）CallStrAsInt/CallIntAsStr（zhs xml:350/:351）、
     *   数组形态（true）CallNDStrAsInt/CallNDIntAsStr（zhs xml:352/:353），按 [wantStr] 分通道；
     * - **PseudoVariableToken** 家族（RAND、CHARANUM、LASTLOAD 族、LINECOUNT、ISTIMEOUT、
     *   INT_MAX 与 INT_MIN、EMUERA_VERSION、FILE 族，spec: VariableData.cs:802-812 的
     *   各 SetValue 与 PlusValue 覆写）→ AssignToPseudoVar（`试图赋值给伪变量"{0}"`，zhs xml:373）。
     *
     * 可达性：本分派**不经 ERB 赋值语句到达** —— 伪变量族的 `VariableCode` 全部带
     * `__UNCHANGEABLE__`(0x400000)（`VariableCode.cs:11`；`CHARANUM = 12713985`、`LINECOUNT =
     * 29491208`、`ISTIMEOUT = 29491211`、`RAND = 13238272` 逐条含该位，见 :155/:208/:209/:154），
     * 因此 `IsConst` 为真（`VariableToken.cs:44`），`SP_SET_ArgumentBuilder` 在**解析期**先报
     * `LeftIsConst`（`ArgumentParser.cs:903-907` + `ArgumentBuilder.cs:19-28` 的 level≥2 ⇒
     * `line.IsError`），`CHARANUM = 5` 一族到不了这里。本守卫服务的是宿主 API / 测试直调
     * 写入口（`setValues` / `writeInt` / `plusInt`），按 `PseudoVariableToken.SetValue`
     * 覆写抛 AssignToPseudoVar 保持原版虚派发口径。
     * WINDOW_TITLE 是唯一可写伪变量：
     * 字符串标量写在 [writeStr] 走 [setPseudoStr]，不进本分派（[plusInt] 的豁免与 [writeInt]
     * 的类型检查各拦一道）；数组写在 [setValues] 落 CallNDIntAsStr 桶（其 token 未覆写数组形态，
     * spec: VariableData.cs:943-958）。旧文案「是常量，不能赋值」「不能进行增量赋值」是本文件
     * 自创口径，与原版虚派发结果不符（SetAddConstTest 的 KDoc 早已引用 AssignToPseudoVar）。
     */
    private fun pseudoAssignError(def: VarDef, wantStr: Boolean, arrayForm: Boolean): CodeEE {
        if (def.pseudo == PseudoKind.GAMEBASE_INT || def.pseudo == PseudoKind.GAMEBASE_STR) {
            return CodeEE("试图赋值给只读变量\"${def.name}\"")
        }
        val windowTitleFamily = def.pseudo == PseudoKind.WINDOW_TITLE ||
            def.pseudo == PseudoKind.MONEYLABEL || def.pseudo == PseudoKind.DRAWLINESTR
        if (windowTitleFamily) {
            if (wantStr) {
                return if (arrayForm) CodeEE("非字符串数组变量\"${def.name}\"被当作字符串调用")
                else CodeEE("非字符串变量\"${def.name}\"被当作字符串调用")
            }
            return if (arrayForm) CodeEE("非数值数组变量\"${def.name}\"被当作数值调用")
            else CodeEE("非数值变量\"${def.name}\"被当作数值调用")
        }
        return CodeEE("试图赋值给伪变量\"${def.name}\"")
    }

    /**
     * 全体赋值。1D 用 [start],[end) 区间；2D/3D 忽略区间、覆盖全部元素
     * （spec: VariableData.cs:48-54,135-146）。角色变量需给 [charaPos]。
     *
     * REF 用户变量的「长度」是**绑定目标**的长度，不是声明尺寸（声明期恒 0）：
     * - 1D：`SetValueAll` 直接按 [start],[end) 写目标数组，end 的缺省值来自
     *   `VariableDest.GetLength()` = 目标数组长度（spec: FunctionIdentifier.cs:1640-1647）；
     * - 2D/3D：`IsArray1D` 为假 ⇒ VARSET 的 end 恒 0，但 SetValueAll 忽略区间、
     *   整块覆盖（spec: VariableData.cs:2421-2436 / :2490-2509）；
     * - 未绑定目标：任何一条路径都先抛 EmptyRefVar（spec: ReferenceToken.cs:32-43）。
     * 旧实现拿声明尺寸 0 当 total：1D 带 end 的 VARSET 必抛区间越界，2D 静默不清零。
     */
    fun setAll(name: String, value: Long, start: Int = 0, end: Int = -1, charaPos: Int = -1) {
        userVar(name)?.let { v ->
            val def = v.def
            if (def.type != VarType.INT) throw CodeEE("变量 $name 不是整数变量")
            if (v.spec.isConst) throw CodeEE("变量 $name 是常量，不能赋值")
            if (v is RefUserVar) {
                // VARSET/VARSETEX 落在 REF 上要**写穿目标数组**（spec: VariableData.cs:2357-2367），
                // 未绑定先抛 EmptyRefVar（:2361）。1D 的 end 缺省 = VariableDest.GetLength()
                // = 绑定目标长度（spec: FunctionIdentifier.cs:1640-1647 + ReferenceToken.cs:32-43），
                // 区间端点按目标长度判界、端点可等于长度
                // （spec: ReferenceToken.cs:78-89 IsArrayRangeValid + VariableEvaluator.cs:271-276）；
                // 2D/3D 的 IsArray1D 为假 ⇒ end 恒 0、跳过区间校验，SetValueAll 忽略 start/end
                // 整块覆盖目标（spec: VariableData.cs:2421-2436 / :2490-2509）。
                // 这里不许改回 getLength(name)：它 dimension<0 时走 ReferenceToken.GetLength()，
                // 多维 REF 会先抛「必须指定维度」（:38-41），与上面的整块覆盖口径冲突。
                val len = v.boundLength()
                    ?: throw emptyRefVar(name)
                if (def.dims.size == 1) {
                    val to = if (end >= 0) end else len
                    checkRangeEndpoints(def, len, start, to)
                    for (e in start until to) v.writeInt(0, e, value)
                } else {
                    for (e in 0 until len) v.writeInt(0, e, value)
                }
                return
            }
            val total = def.elementCount
            val from = if (def.dims.size == 1) start else 0
            val to = if (def.dims.size == 1 && end >= 0) end else total
            // 端点判界同 [checkRangeEndpoints] 一套口径（spec: UserDefinedVariableToken.cs:90-102 ——
            // 仅当端点 ∉ [0, sizes[Dimension-1]] 抛 CodeEE；不比较两端，空区间由 SetValueAll
            // 的 for 循环天然空转，spec: VariableData.cs:48-54）。2D/3D 忽略区间、整块覆盖，
            // from=0/to=total 恒过守卫。
            checkRangeEndpoints(def, total, from, to)
            val charPos = if (def.isCharacterData) {
                // D-2：整段写通道的角色位同过唯一翻译入口（§16.4）；OOR 原值穿透。
                val pos = resolveCharaPos(charaPos.toLong())
                if (pos < 0 || pos >= characters.count) {
                    throw oorCharaVarArg(name, 1, pos)
                }
                pos.toInt()
            } else {
                0
            }
            for (e in from until to) v.writeInt(charPos, e, value)
            return
        }
        val def = registry.def(name) ?: throw CodeEE("未定义的变量 $name")
        if (def.storage == Storage.PSEUDO) {
            // spec: VariableEvaluator.cs:265-273 —— VARSET 对 IsCalc 变量（伪变量/常量）**静默返回**，
            // 连 WINDOW_TITLE 的整数形态也不动作（字符串形态见 [setAllStr]）。
            return
        }
        if (def.type != VarType.INT) throw CodeEE("变量 ${def.name} 不是整数变量")
        if (!def.isWritable) throw CodeEE("变量 ${def.name} 是常量，不能赋值")
        when (def.storage) {
            Storage.G_INT1 -> {
                val a = intCol1(def.index)
                // 区间守卫与 C_INT1/L_INT/G_STR1 同走 [checkRangeEndpoints]：原版只按端点 ∈
                // [0, array.Length] 判界（spec: VariableData.cs:89-100），不比较两端大小；
                // start>end 在语句层已交换（spec: FunctionIdentifier.cs:1651-1655），token 层
                // SetValueAll 的 `for i = start; i < end` 对空区间天然空转（:48-54）。
                // 旧内联守卫的 `start > to ⇒ 抛` 是本文件独有口径，此处抹平（交换复刻属语句层新工作项）。
                val to = if (end >= 0) end else a.size
                checkRangeEndpoints(def, a.size, start, to)
                if (start < to) a.fill(value, start, to)
            }
            Storage.G_INT2 -> intCol2(def.index).fill(value)
            Storage.G_INT3 -> intCol3(def.index).fill(value)
            Storage.C_INT0 -> {
                // D-2：同上（§16.4）；OOR 原值穿透，文案第 3 实参 = 原始下标。
                val pos = resolveCharaPos(charaPos.toLong())
                if (pos < 0 || pos >= characters.count) {
                    throw oorCharaVarArg(def.name, 1, pos)
                }
                characters.int0[def.index].set(pos.toInt(), 0, value)
            }
            Storage.C_INT1 -> {
                // D-2：同上（§16.4）。
                val pos = resolveCharaPos(charaPos.toLong())
                if (pos < 0 || pos >= characters.count) {
                    throw oorCharaVarArg(def.name, 1, pos)
                }
                val col = characters.int1[def.index]
                val len = col.sizes[0]
                // spec: VariableEvaluator.cs:271-286 + CharaVariableToken.cs:72-83 ——
                // 区间端点必须在 [0, len] 内（端点可等于长度）；旧实现静默截断、负下界还会漏成
                // IndexOutOfBoundsException，而原版是 CodeEE(OoRInstructionArg)。
                checkRangeEndpoints(def, len, start, end)
                val to = if (end >= 0) end else len
                for (e in start until to) col.set(pos.toInt(), e, value)
            }
            Storage.C_INT2 -> {
                // D-2：同上（§16.4）。
                val pos = resolveCharaPos(charaPos.toLong())
                if (pos < 0 || pos >= characters.count) {
                    throw oorCharaVarArg(def.name, 1, pos)
                }
                characters.int2[def.index].fill(pos.toInt(), value)
            }
            Storage.L_INT -> {
                // 整组写入必须是**首次触碰** LOCAL 的常见形态（`VARSET LOCAL` 开函数）：
                // currentLocal 只查已建的局部表，会把它误判成「不在函数内」。
                val lv = localFor(def)
                val arr = lv.ints ?: LongArray(lv.size).also { lv.ints = it }
                val to = if (end >= 0) end else lv.size
                // 区间端点必须在 [0, len]（端点可等于长度，spec: LocalVariableToken.cs:47-58）；
                // 旧实现直接 arr.fill，负下界/超上界漏成 IndexOutOfBoundsException 而非 CodeEE。
                checkRangeEndpoints(def, lv.size, start, to)
                if (start < to) arr.fill(value, start, to)
            }
            else -> throw CodeEE("变量 ${def.name} 不能整体赋值")
        }
    }

    fun setAllStr(name: String, value: String, start: Int = 0, end: Int = -1, charaPos: Int = -1) {
        userVar(name)?.let { v ->
            if (v.def.type != VarType.STR) throw CodeEE("变量 $name 不是字符串变量")
            if (v.spec.isConst) throw CodeEE("变量 $name 是常量，不能赋值")
            // REF 的区间/全量口径同 [setAll]：1D 用绑定长度收窄区间，2D/3D 整块覆盖
            // （spec: VariableData.cs:2563-2573 / :2617-2631 / :2676-2694，未绑定 :2567 抛
            // EmptyRefVar；end 缺省取绑定长度 spec: FunctionIdentifier.cs:1640-1647 +
            // VariableEvaluator.cs:289-314；端点判界 spec: ReferenceToken.cs:78-89）。
            if (v is RefUserVar) {
                val len = v.boundLength()
                    ?: throw emptyRefVar(name)
                if (v.def.dims.size == 1) {
                    val to = if (end >= 0) end else len
                    checkRangeEndpoints(v.def, len, start, to)
                    for (e in start until to) v.writeStr(0, e, value)
                } else {
                    for (e in 0 until len) v.writeStr(0, e, value)
                }
                return
            }
            val total = v.def.elementCount
            val from = if (v.def.dims.size == 1) start else 0
            val to = if (v.def.dims.size == 1 && end >= 0) end else total
            // 同 [setAll] 非 REF 分支：端点判界走 [checkRangeEndpoints] 一套口径
            // （spec: UserDefinedVariableToken.cs:90-102 + VariableData.cs:48-54，空区间空转）。
            checkRangeEndpoints(v.def, total, from, to)
            val pos = if (v.def.isCharacterData) {
                // D-2：同上（§16.4）。
                val p = resolveCharaPos(charaPos.toLong())
                if (p < 0 || p >= characters.count) {
                    throw oorCharaVarArg(name, 1, p)
                }
                p.toInt()
            } else {
                0
            }
            for (e in from until to) v.writeStr(pos, e, value)
            return
        }
        val def = registry.def(name) ?: throw CodeEE("未定义的变量 $name")
        if (def.storage == Storage.PSEUDO) {
            // spec: VariableEvaluator.cs:289-296 —— IsCalc 变量只对 WINDOW_TITLE 生效（设置窗口标题），
            // 其余（MONEYLABEL/DRAWLINESTR/EMUERA_VERSION/…）**静默返回**而不是抛错。
            if (def.pseudo == PseudoKind.WINDOW_TITLE) setPseudoStr(def, value)
            return
        }
        if (def.type != VarType.STR) throw CodeEE("变量 ${def.name} 不是字符串变量")
        if (!def.isWritable) throw CodeEE("变量 ${def.name} 是常量，不能赋值")
        val id = pool.intern(value)
        when (def.storage) {
            Storage.G_STR0 -> gStr0[0] = id
            Storage.G_STR1 -> {
                val a = gStr1[def.index]
                // spec: VariableEvaluator.cs:299-314 —— 非整组写入先过 IsArrayRangeValid 再 SetValueAll；
                // Str1D 的 SetValueAll 按下标直写（VariableData.cs:363-369），越界必须在此之前抛 CodeEE。
                checkRangeEndpoints(def, a.size, start, end)
                val to = if (end >= 0) end else a.size
                if (start < to) a.fill(id, start, to)
            }
            Storage.C_STR0 -> {
                // D-2：同上（§16.4）；OOR 原值穿透，文案第 3 实参 = 原始下标。
                val pos = resolveCharaPos(charaPos.toLong())
                if (pos < 0 || pos >= characters.count) {
                    throw oorCharaVarArg(def.name, 1, pos)
                }
                characters.str0[def.index].set(pos.toInt(), 0, id)
            }
            Storage.C_STR1 -> {
                // D-2：同上（§16.4）。
                val pos = resolveCharaPos(charaPos.toLong())
                if (pos < 0 || pos >= characters.count) {
                    throw oorCharaVarArg(def.name, 1, pos)
                }
                val col = characters.str1[def.index]
                val len = col.sizes[0]
                // 同 [setAll]：spec: VariableEvaluator.cs:289-314 + CharaVariableToken.cs:72-83
                checkRangeEndpoints(def, len, start, end)
                val to = if (end >= 0) end else len
                for (e in start until to) col.set(pos.toInt(), e, id)
            }
            Storage.L_STR -> {
                // 同 setAll：VARSET/VARSETS 可能是函数内首次触碰 LOCAL/LOCALS。
                val lv = localFor(def)
                val arr = lv.strs ?: IntArray(lv.size).also { lv.strs = it }
                val to = if (end >= 0) end else lv.size
                // 同整数侧：端点按 [0, len] 判界并抛 CodeEE（spec: LocalVariableToken.cs:47-58）。
                checkRangeEndpoints(def, lv.size, start, to)
                if (start < to) arr.fill(id, start, to)
            }
            else -> throw CodeEE("变量 ${def.name} 不能整体赋值")
        }
    }

    /**
     * 角色变量 1 维区间端点检查（端点可等于长度）。
     * spec: VariableEvaluator.cs:271-314 的 `IsArrayRangeValid` + CharaVariableToken.cs:72-83。
     *
     * 文案 = 官方 `Error.OoRInstructionArg`（`Lang.cs:1626` / reference 内嵌表 :361 /
     * 语料根表 :575 同文），实参依次「语句名、1 基参数号、端点值、变量名」——
     * 原版到这一层的唯一喂值是 `VariableEvaluator.cs:275/:303` 的
     * `IsArrayRangeValid(start, end, "VARSET", 3L, 4L)`（起点是 VARSET 的第 3 参、终点第 4 参），
     * 所以缺省就按这一组喂。函数侧（SUMARRAY / MATCH / MAXARRAY / FINDELEMENT /
     * INRANGEARRAY / STRJOIN）各自带语句名与参数号，那一路在 `fn/VarMethods.kt` 的
     * `arrayRangeOoR`，不经本函数。
     *
     * 本层的可达性：`setAll` / `setAllStr` 的生产调用点只有两处 ——
     * `sem/StatementExecutor.kt` 的 VARSET（2096/2098、4171/4173）与
     * `fn/VarWriteMethods.kt` 的 VARSETEX（370/410）；后者在 `checkRangeEndpoint`
     * 里已自持一道端点闸（负终点则被折算成 `to = len` 后才进本函数），
     * 故本函数的串实际只会随 VARSET 上屏。**判界逻辑一字未动**（2026-11-05 lane errtext4
     * 只换文案；负端点的语句层闸同在 `StatementExecutor`，2026-11-05 lane negrange
     * 已把那一道的文案接到本键 —— 官方 `IsArrayRangeValid` 对 index1/index2 的 `< 0`
     * 一支即抛 `OoRInstructionArg`，两侧现在同串同键）。
     */
    private fun checkRangeEndpoints(
        def: VarDef,
        len: Int,
        start: Int,
        end: Int,
        funcName: String = "VARSET",
        startArgNo: Int = 3,
        endArgNo: Int = 4,
    ) {
        if (start < 0 || start > len) {
            throw oorInstructionArg(funcName, startArgNo, start.toLong(), def.name)
        }
        if (end > len) {
            throw oorInstructionArg(funcName, endArgNo, end.toLong(), def.name)
        }
    }

    // ==================================================================
    // 角色库
    // ==================================================================

    /**
     * 注册角色模板（CSV 装载期）。同 NO 重复时保留**首次**出现的定义：
     * 原版 `GetCharacterTemplate` 对 CharacterTmplList 线性扫描、命中即返回
     * （spec: ConstantData.cs:1218-1228），即列表里第一条。
     *
     * `MASTERNAME` 列只在该档 `RELATION` 逆引表收录时登记（[VarConfig.relationMastername]）：
     * 原版 relationDic 建表循环 v24/em 加 Mastername（spec: ConstantData.cs:640-641 /
     * :711-712），snake/cs 不加（:854-863 / :743-753）。Name/Callname/Nickname 四树一致。
     */
    fun registerTemplate(template: CharacterTemplate) {
        templatesByNo.putIfAbsent(template.no, template)
        if (template.name.isNotEmpty()) templatesByName.putIfAbsent(template.name, template)
        if (template.callname.isNotEmpty()) templatesByName.putIfAbsent(template.callname, template)
        if (template.nickname.isNotEmpty()) templatesByName.putIfAbsent(template.nickname, template)
        if (config.relationMastername == RelationMasternamePolicy.INCLUDED && template.mastername.isNotEmpty()) {
            templatesByName.putIfAbsent(template.mastername, template)
        }
    }

    fun clearTemplates() {
        templatesByNo.clear()
        templatesByName.clear()
    }

    fun template(no: Long): CharacterTemplate? = templatesByNo[no]

    /**
     * 按名字查角色模板（`name` / `callname` / `nickname` 三个键，先到先得，
     * 见 [registerTemplate]）。消费者是 `RELATION:MASTER:名字` 的关键字反查
     * （运行期 [keywordToInteger]，装载期符号审计用它判「模板名是否存在」）。
     */
    fun templateByName(name: String): CharacterTemplate? = templatesByName[name]

    /** `RELATION` 逆引键 → 角色 NO（未登记返回 null；口径见 [registerTemplate]）。 */
    fun relationIndex(keyword: String): Long? = templatesByName[keyword]?.no

    /**
     * `RELATION` 逆引表快照（键 → NO，先到先得）。装载期 `GETNUM` 折叠用；与运行期
     * [keywordToInteger] 的 RELATION 分支同表，避免两处口径分叉。
     */
    fun relationKeywords(): Map<String, Int> =
        templatesByName.mapValuesTo(LinkedHashMap()) { it.value.no.toInt() }

    /** ADDCHARA：按 NO 查模板，未命中则 CodeEE。spec: VariableEvaluator.cs:1201-1210 */
    fun addCharacter(no: Long): Int {
        val tmpl = templatesByNo[no] ?: throw CodeEE("ADDCHARA 失败：未定义的角色 NO $no")
        return addCharacter(tmpl)
    }

    /**
     * ADDCHARA 的 CSV 号变体：未命中则伪角色。spec: VariableEvaluator.cs:1223-1232
     *
     * 扫描源与原版不同口径（AUD-d1 语料普查后判死，登记以备换游戏时复核）：原版
     * `GetCharacterTemplateFromCsvNo` 扫**全模板列表**（spec: ConstantData.cs:1240-1250，
     * `foreach` 命中即返回），本处扫 [templatesByNo] 的值集 ⇒ 只在「同一 NO 有多个模板」时
     * 分叉（[registerTemplate] 对重复 NO 只保首个，后面的模板在本表里根本没有）。本语料
     * `CSV/Chara` 的 168 个模板 `番号` 取 0..167 且互不重复（逐文件首列普查），分叉条件不成立。
     *
     * 唯一消费点是 `ADDDEFCHARA`（sem/StatementExecutor.kt，spec: Process.cs:1284-1294）：
     * 先取 0 号，再在 `GameBase.最初からいるキャラ > 0` 时补一条 —— 本语料 `CSV/GameBase.csv`
     * 连「キャラ」开头的键都没有 ⇒ data/csv/GameBaseLoader.kt 不落值、保持
     * 默认 -1 ⇒ 只有 0 号那一次。`ADDSPCHARA` 不走这里（按 NO 查表，
     * spec: FunctionIdentifier.cs:1376-1383）。
     *
     * csvNo 取值两侧也不同（原版从相对路径名取数字 ⇒ 本语料 168 个模板全 0；本移植按文件名
     * 取 ⇒ 0..167），但 `csvNo=0` 两侧都落在 `Chara0.csv` 那一个模板上，无可观测差异；
     * 换游戏时会分叉的口径详见 data/csv/CharaCsvLoader.kt 类 KDoc。
     */
    fun addCharacterFromCsvNo(csvNo: Long): Int {
        val tmpl = templatesByNo.values.firstOrNull { it.csvNo == csvNo } ?: CharacterTemplate.pseudo(csvNo)
        return addCharacter(tmpl)
    }

    /** 追加伪角色（ADDVOIDCHARA）。 */
    fun addPseudoCharacter(): Int = addCharacter(CharacterTemplate.pseudo())

    /**
     * 按模板新建角色。字段拷贝顺序照 `CharacterData(constant, tmpl, varData)`
     * （spec: CharacterData.cs:128-192）：Maxbase 双写 BASE/MAXBASE，RELATION 先全填默认再覆盖。
     */
    fun addCharacter(template: CharacterTemplate): Int {
        val pos = characters.addBare()
        val c = characters

        c.int0[VariableCode.lowIndex(VariableCode.NO_VAR)].set(pos, 0, template.no)
        c.str0[0].set(pos, 0, pool.intern(template.name))
        c.str0[1].set(pos, 0, pool.intern(template.callname))
        c.str0[2].set(pos, 0, pool.intern(template.nickname))
        c.str0[3].set(pos, 0, pool.intern(template.mastername))

        val base = c.int1[VariableCode.lowIndex(VariableCode.BASE)]
        val maxbase = c.int1[VariableCode.lowIndex(VariableCode.MAXBASE)]
        for ((k, v) in template.maxbase) {
            base.set(pos, k, v)
            maxbase.set(pos, k, v)
        }
        for ((k, v) in template.mark) c.int1[VariableCode.lowIndex(VariableCode.MARK)].set(pos, k, v)
        for ((k, v) in template.exp) c.int1[VariableCode.lowIndex(VariableCode.EXP)].set(pos, k, v)
        for ((k, v) in template.abl) c.int1[VariableCode.lowIndex(VariableCode.ABL)].set(pos, k, v)
        for ((k, v) in template.talent) c.int1[VariableCode.lowIndex(VariableCode.TALENT)].set(pos, k, v)

        c.fillRelation(pos)
        for ((k, v) in template.relation) c.int1[VariableCode.lowIndex(VariableCode.RELATION)].set(pos, k, v)

        for ((k, v) in template.cflag) c.int1[VariableCode.lowIndex(VariableCode.CFLAG)].set(pos, k, v)
        for ((k, v) in template.equip) c.int1[VariableCode.lowIndex(VariableCode.EQUIP)].set(pos, k, v)
        for ((k, v) in template.juel) c.int1[VariableCode.lowIndex(VariableCode.JUEL)].set(pos, k, v)
        for ((k, v) in template.cstr) {
            c.str1[VariableCode.lowIndex(VariableCode.CSTR)].set(pos, k, pool.intern(v))
        }
        return pos
    }

    /**
     * DELCHARA 的**单实参**重载：越界报**具体编号**，随后该位置起整体左移。
     *
     * spec: VariableEvaluator.cs:1241-1249（方法体三句：`:1243` 越界判定 →
     * `:1247` `CharacterList[(int)charaNo].Dispose()` → `:1248` `RemoveAt((int)charaNo)`）。
     * 选型在**语句层**（FunctionIdentifier.cs:1387-1390 `array.Length == 1`），
     * 见 `core/sem/StatementExecutor.kt` 的 DELCHARA 分支；本入口只承载单参语义。
     *
     * 文案原文 = `Lang.Error.OoRDelChara`（注册 Lang.cs:1438；zhs 表形
     * `MinorShift.Emuera.Properties.lang.emuera-zhs.xml:314` =
     * `试图删除不存在的注册角色({0})`），`:1245` 的 format 实参是
     * `charaNo.ToString()` ⇒ **带越界的那个编号本身**（数组参重载 [deleteCharacters] 已按
     * ADR-005 直修为同一文案，两条重载越界读数逐字一致）。
     *
     * `:1247` 的 `Dispose()`（CharacterData.cs:756-773）只把**本实例**的
     * dataIntegerArray / dataStringArray / dataIntegerArray2D 置 null，不写任何共享状态、
     * 也不动 CharacterList；移植侧角色数据是 SoA 列存（CharacterTable），一行角色没有
     * 「实例私有数组」可置 null ⇒ 这条 Dispose 在成功路径无可对应动作，删行即其全部效果。
     */
    fun deleteCharacter(pos: Long) {
        if (pos < 0 || pos >= characters.count) {
            // spec: VariableEvaluator.cs:1245 + lang.emuera-zhs.xml:314；{0} = charaNo.ToString()
            throw CodeEE("试图删除不存在的注册角色(" + pos.toString() + ")")
        }
        characters.removeAt(pos.toInt())
        // M5-2 行删除钩子：原生行变更完成后、与既有变量状态一致时逐次通知（§7）。
        charaSlotProjector?.onCharacterRowDeleted(pos.toInt())
    }

    /**
     * DELCHARA 的**数组实参**重载（单一语义入口：0 个或 ≥2 个实参）。
     *
     * ## 分流在语句层，不在本函数（FunctionIdentifier.cs:1344-1397，ADDCHARA/ADDSPCHARA/
     * DELCHARA 同一个类，三个注册位 `:3943/:3944/:3947`，DELCHARA = `flagDel: true`）
     * - `:1352` `ArgBuilder = INT_ANY`、`:1353` `flag = 4` ⇒ 实参任意个数，全部收成
     *   `ExpressionArrayArgument.TermList`；
     * - isDel 分支 `:1371-1375` 只求值收集进 `array`，**不即时删**；
     * - `:1385-1394` 按**实参个数**选型：`array.Length == 1` → `DelCharacter(array[0])`（单参），
     *   否则（含 0 个）→ `DelCharacter(array)`（本函数）。
     * 这个分岔原版就在语句层 ⇒ 移植侧同层复刻（`core/sem/StatementExecutor.kt` 的 DELCHARA
     * 分支）。本函数**只**承载数组参语义：即便传进来的数组只有 1 个元素，也按数组参路径
     * 走，不会自己转成单参。单参语义见 [deleteCharacter]。
     *
     * ## ADR-005 引擎侧直修：真确语义（2026-11-17 口径）
     * 原版数组参重载有两处缺陷，移植侧不再复刻，直接按语义本意实现：
     * - **B2 越界文案丢编号**：`:1258` 的 format 实参写的是 `charaNoList.ToString()`
     *   （数组对象本身），不是出错的那个 `num` ⇒ CLR 上数组的 `ToString()` 只返回类型
     *   全名，上屏 `试图删除不存在的注册角色(System.Int64[])`。本侧与单参版 `:1245`
     *   （传 `charaNo.ToString()`）对齐，输出**具体越界编号**（半角括号、十进制），
     *   两条重载逐字一致。
     * - **B3 失败路径半死态**：原版 `:1253-1273` 是「边校验边 `Dispose()`、校验全过后才
     *   `Remove`」，第 k 个元素抛 CodeEE 时前 k 个已释放却仍在表内（`:1269-1272` 的摘除
     *   循环不可达）。本侧改为**两阶段**：先全量校验、全部通过后才统一摘除 ⇒ 抛错时表
     *   一个字节都没动，半死态从根上不可能再生（`CharacterTable.disposed` 半死位与
     *   配套读写闸已随之整体删除，见 [CharacterTable] 的类 KDoc）。
     * 文案骨架仍是 `Lang.Error.OoRDelChara`（Lang.cs:1438；zhs 表
     * `lang.emuera-zhs.xml:314` = `试图删除不存在的注册角色({0})`），`:1259` 的 `{0}`
     * 取具体编号 ⇒ 越界编号不再丢失。
     *
     * ## 判重依据：按**对象**，不是按位置（`VariableEvaluator.cs:1262-1265`）
     * `if (list.Contains(characterData))` 判的是「同一个 CharacterData 实例被二次指定」。
     * `CharacterData` 未覆写 `Equals`/`GetHashCode`（该类只有 `Dispose` 于 `:756`，全类无
     * Equals 覆写）⇒ `List.Contains` 走引用相等。原版 CharacterList 的每个元素都由
     * `new CharacterData(...)` 产生（`:1209/:1220/:1231/:1238/:2315(经 :2310 new)`/
     * `:2449/:2634`；`COPYCHARA` 是 `CopyTo` 值拷贝 :1366，不搬实例），**可达状态里不存在
     * 两个位置同实例** ⇒ 移植侧继续按位置判重（SoA 表没有实例可比），在可达输入上与原版
     * 读数一致；差异登记于此 + `TODO(verify)`（见下）。
     * 文案 = `Lang.Error.DuplicateDelChara`（Lang.cs:1442；zhs 表形
     * `lang.emuera-zhs.xml:315` = `相同的注册角色编号({0})被重复指定`），`:1264` 的
     * format 实参是 `num.ToString()` ⇒ **带编号**。
     *
     * ## 校验/删除次序（真确语义口径）
     * 1. **校验相位**：按实参顺序逐个查越界（`:1257` 对**删除前**的 `Count`、long 直接比、
     *    不先 `(int)` 截断）与重复（`seen` 集合），第一条失败即抛 ⇒ 此时未动过
     *    [CharacterTable] 的任何一列，`CHARANUM` 与逐行数据保持抛错前原样（零损坏）。
     * 2. **摘除相位**：全部通过后按行号**降序** `removeAt`。降序保证每次摘除的目标行号
     *    未被此前删除移动（更大行号已删不影响更小者），故逐次回调的行号 = 该行被删瞬间的
     *    实际原生行号（§7 钩子顺序契约）。从同一个列表里摘掉同一组互异元素，余下元素的
     *    相对顺序与摘除次序无关 ⇒ 终态与原版 `:1269-1272` 按实参顺序 `Remove` 逐行相同。
     * 3. `(int)` 截断只发生在**通过越界判定之后**取元素时（`:1261`）。
     *
     * 空数组（DELCHARA 零实参）：`:1254` 循环零次、`:1269` 空转 ⇒ **整体 no-op**，本侧同。
     */
    fun deleteCharacters(positions: LongArray) {
        // 相位一：全量校验（越界 → 重复，按实参顺序；第一条失败即抛，表未动一个字节）
        val seen = ArrayList<Int>(positions.size)
        for (p in positions) {
            if (p < 0 || p >= characters.count) {
                // 真确语义：与单参版 VariableEvaluator.cs:1245 同文案，输出具体编号
                // （半角括号 + 十进制）。文案骨架 = Lang.cs:1438 / lang.emuera-zhs.xml:314。
                throw CodeEE("试图删除不存在的注册角色(" + p.toString() + ")")
            }
            val i = p.toInt()
            if (seen.contains(i)) {
                // spec: VariableEvaluator.cs:1262-1265 + lang.emuera-zhs.xml:315；{0} = num.ToString()
                throw CodeEE("相同的注册角色编号(" + p.toString() + ")被重复指定")
            }
            seen.add(i)
        }
        // 相位二：全部通过后统一摘除（降序，逐次回调实际原生行号）。
        for (i in seen.sortedDescending()) {
            characters.removeAt(i)
            charaSlotProjector?.onCharacterRowDeleted(i)
        }
    }

    /**
     * 整表清空：**世界重置语义**（DELCHARA-ALL / RESETDATA / 回标题）。
     * spec: VariableEvaluator.cs:1275-1285（DelAllCharacter：逐角色 Dispose 再 Clear）——
     * 复位归还列容量的对拍与安全性论证见 [CharacterTable.clear] 的 KDoc。
     *
     * 行全没了 ⇒ 投射身份面必须整体作废（[ICharaSlotProjector.onWorldReset]）：清表本身
     * **不发逐行删除钩子**，虚拟 NO 与行映射会留下指向已不存在行的残影，下次投射按旧号
     * 解析会命中原实体（§16「永不复用」不变量被破坏）。这是本层必须补整表钩子的原因。
     *
     * 调用方按语义分两类（**改调用方不改 clear 语义本身**）：
     * - 世界重置：DELALLCHARA（core/sem/StatementExecutor.kt:913、:3556）、RESETDATA
     *   （[resetData]）、回标题 `GotoTitle`（core/proc/ProcessRuntime.kt:5078 → [resetData]）
     *   ⇒ 缺省路径，清表后即调 [ICharaSlotProjector.onWorldReset]；
     * - 整表替换：读档前清空（core/data/save/SaveData.kt:325，宿主入口
     *   [com.kotera.port.core.save.FileSystemOps.loadData]）⇒ 包在
     *   [withCharacterReplacement] 里，**什么都不做**（保留 .rt2 并入的身份表）。
     */
    fun deleteAllCharacters() {
        characters.clear()
        if (characterReplacementDepth == 0) charaSlotProjector?.onWorldReset()
    }

    /**
     * COPYCHARA。spec: VariableEvaluator.cs:1355-1366 —— `CopyChara(x, y)` 是
     * `CharacterList[x].CopyTo(CharacterList[y])`：**x = 源（from）**，y = 目标（to）。
     *
     * 形参名与内部调用名相反是历史噪声，方向以本注释为准：
     * `CharacterTable.copy(dst, src)`（CharacterTable.kt:233）首形参是 **目标**，
     * 故本函数的 `characters.copy(to, from)` = 「把 from 复制到 to」，与
     * [copyCharacter] 的 `from`/`to` 命名一致、也与原版一致。
     * 两句校验都用 long 与 CharacterList.Count 比较（:1357-1364），先 toInt 会把 2^32
     * 回绕成 0 静默自拷贝；文案 = Lang.Error.NotExistFromCopyChara / NotExistToCopyChara
     * （lang.emuera-zhs.xml:316-317）。ADDCOPYCHARA 走 [addCopyCharacter]，不复用本函数。
     */
    fun copyCharacter(from: Long, to: Long) {
        if (from < 0 || from >= characters.count) {
            throw CodeEE("复制的原角色不存在")
        }
        if (to < 0 || to >= characters.count) {
            throw CodeEE("复制的目标角色不存在")
        }
        characters.copy(to.toInt(), from.toInt())
    }

    /**
     * ADDCOPYCHARA。spec: VariableEvaluator.cs:1368-1376 —— `AddCopyChara(x)` 的 x 是
     * **源**下标：先按 long 判界（NotExistFromCopyChara，文案同 [copyCharacter] 的 from 侧，
     * lang.emuera-zhs.xml:316），**再** AddPseudoCharacter 追加伪角色，最后把 x 号复制到
     * 追加出的末位（:1375 `CharacterList[x].CopyTo(CharacterList[Count-1])`）。
     * 源越界时抛错且**不追加**任何角色（判界在 :1374 的追加之前）。
     */
    fun addCopyCharacter(src: Long): Int {
        if (src < 0 || src >= characters.count) {
            throw CodeEE("复制的原角色不存在")
        }
        val pos = addPseudoCharacter()
        characters.copy(pos, src.toInt())
        return pos
    }

    /**
     * SWAPCHARA。spec: VariableEvaluator.cs:1378-1395 —— 两个位置用同一条越界判定
     * 一起按 long 判界（:1380，先判后截），`x == y` 时不动（:1384）。
     * 文案 = Lang.Error.OoRSwapChara（lang.emuera-zhs.xml:318）。
     */
    fun swapCharacters(a: Long, b: Long) {
        if (a < 0 || a >= characters.count || b < 0 || b >= characters.count) {
            throw CodeEE("试图替换一个不存在的注册角色")
        }
        characters.swap(a.toInt(), b.toInt())
        // M5-2 行排列钩子：交换后以「恒等 + a↔b」permutation 通知（§7）。
        // a == b 时行一格未动（spec: VariableEvaluator.cs:1384「x == y 不动」，与
        // [CharacterTable.swap] 的同位早退一致）⇒ 不调钩子：纯自交换不该假递增世代。
        if (a != b) {
            charaSlotProjector?.let { projector ->
                val map = IntArray(characters.count) { it }
                map[a.toInt()] = b.toInt()
                map[b.toInt()] = a.toInt()
                projector.onCharacterRowsPermuted(map)
            }
        }
    }

    // ---- 角色指针（MASTER/TARGET/ASSI）----

    /**
     * 角色指针读取。数组被 VariableSize.CSV 禁成 0 长时返回 **-1** 而不是抛错。
     *
     * 原版 MASTER/TARGET/ASSI 的求值器属性走 `get_Variable_canforbid`
     * （spec: VariableEvaluator.cs:2728-2736：`array.Length == 0` → return -1），
     * SORTCHARA（:1414-1426）与 PICKUPCHARA（:1290-1293）读的就是这条属性；
     * 脚本层直接写 `TARGET:0` 才走 token 的 CheckElement 抛 OoR。本侧
     * [sortCharacters] / [pickUpCharacters] 对应原版求值器内读法，故同口径。
     */
    internal fun charaPointer(name: String): Long {
        if (registry.mustDef(name).isForbid) return -1L
        return readInt(name, longArrayOf(0L))
    }

    /** 角色指针写入。数组禁用（0 长）时**静默丢弃**。spec: VariableEvaluator.cs:2738-2745 */
    internal fun setCharaPointer(name: String, value: Long) {
        if (registry.mustDef(name).isForbid) return
        writeInt(name, longArrayOf(0L), value)
    }

    /**
     * PICKUPCHARA 的实体操作：把 [noList] 里的角色按给定顺序挪到表头，其余删除；
     * MASTER/TARGET/ASSI 重绑到各自角色对象的新位置，没被选中的指针归 -1。
     *
     * spec: VariableEvaluator.cs:1288-1353（PickUpChara），语句层实参校验在
     * Process.cs:1267-1283。逐句对应：
     * - `:1290-1293` 先把三个指针的**旧值**抄下来，随即全部写 -1 —— 所以没被选中的
     *   角色即使原本被 TARGET 指着，PICKUPCHARA 之后指针也是 -1（不是保持旧值）；
     * - `:1295-1301` 收集待选下标：**去重**（`list.Contains`）且**跳过负数**
     *   （`NoList[i] >= 0`）—— 语句层豁免的 MASTER/ASSI/TARGET 引用可以合法取 -1；
     * - `:1303-1317` 逐位交换就位（`SwapChara(list[j], j)` + 把后面等于 j 的表项改写成
     *   被换出去的位置），并按「表项值 == 指针旧值」重绑三个指针（各自只绑一次，
     *   `TARGET < 0` 保证；指针旧值本身为 -1 时永不命中）；
     * - `:1319-1326` 余下角色从表尾**降序**逐个删除（等价于整段截断）。
     *
     * 与原版的表示差异（登记）：`:1290-1292` 抄的是三个独立变量，本侧依次读同一数组；
     * `:1307` `list.IndexOf(j)` 找**首个**等于 j 的表项 —— 本侧用 `head`（同值首现下标）
     * 加 `next`（同值后继链）实现 O(1) 查询：每次回写 `picked[k] = picked[j]` 只摘除值 j 的
     * 链头（k = head[j]），链头推进到 `next[k]`，与原 `IndexOf` 逐句等价（200k 随机对拍）。
     */
    fun pickUpCharacters(noList: LongArray) {
        val oldTarget = charaPointer("TARGET")
        val oldAssi = charaPointer("ASSI")
        val oldMaster = charaPointer("MASTER")
        setCharaPointer("TARGET", -1L)
        setCharaPointer("ASSI", -1L)
        setCharaPointer("MASTER", -1L)
        // :1295-1301 去重 + 跳负数（Long 键开放寻址零装箱；保持首次出现序）
        val heads = CharaPickHeadMap(noList.size)
        val picked = LongArray(noList.size)
        var pickedCount = 0
        for (v in noList) {
            if (v >= 0 && !heads.contains(v)) {
                heads.put(v, -1)
                picked[pickedCount++] = v
            }
        }
        // 同值后继链：backwards 建链后 heads[v] = 首个出现下标（-1 = 无后继/不存在）
        val next = IntArray(pickedCount) { -1 }
        for (idx in pickedCount - 1 downTo 0) {
            val v = picked[idx]
            next[idx] = heads.get(v)
            heads.put(v, idx)
        }
        // :1303-1317 交换就位 + 指针重绑
        for (j in 0 until pickedCount) {
            val pj = picked[j]
            if (pj != j.toLong()) {
                swapCharacters(pj, j.toLong())
                val k = heads.get(j.toLong())
                if (k > j) {
                    picked[k] = pj
                    heads.put(j.toLong(), next[k])
                }
            }
            if (charaPointer("TARGET") < 0 && picked[j] == oldTarget) setCharaPointer("TARGET", j.toLong())
            if (charaPointer("ASSI") < 0 && picked[j] == oldAssi) setCharaPointer("ASSI", j.toLong())
            if (charaPointer("MASTER") < 0 && picked[j] == oldMaster) setCharaPointer("MASTER", j.toLong())
        }
        // :1319-1326 尾段降序删除
        if (pickedCount < characters.count) {
            for (num in characters.count - 1 downTo pickedCount) {
                deleteCharacter(num.toLong())
            }
        }
    }

    /**
     * [pickUpCharacters] 专用 Long 键 → Int 值开放寻址表（键恒 >= 0，-1 作空槽哨兵；零装箱）。
     * 容量按输入规模一次定好（装载因子 <= 0.5），只做 contains/get/put 就地覆盖，不扩容。
     */
    private class CharaPickHeadMap(expected: Int) {
        private val mask: Int
        private val keys: LongArray
        private val vals: IntArray

        init {
            var cap = INITIAL_CAPACITY
            while (cap < expected * 2) cap = cap shl 1
            mask = cap - 1
            keys = LongArray(cap) { EMPTY_KEY }
            vals = IntArray(cap) { -1 }
        }

        private fun slot(key: Long): Int {
            var h = key xor (key ushr MIX_SHIFT)
            h *= HASH_MULTIPLIER
            h = h xor (h ushr MIX_SHIFT)
            return h.toInt() and mask
        }

        fun contains(key: Long): Boolean {
            var i = slot(key)
            while (true) {
                val k = keys[i]
                if (k == EMPTY_KEY) return false
                if (k == key) return true
                i = (i + 1) and mask
            }
        }

        fun get(key: Long): Int {
            var i = slot(key)
            while (true) {
                val k = keys[i]
                if (k == EMPTY_KEY) return -1
                if (k == key) return vals[i]
                i = (i + 1) and mask
            }
        }

        fun put(key: Long, value: Int) {
            var i = slot(key)
            while (true) {
                val k = keys[i]
                if (k == EMPTY_KEY) {
                    keys[i] = key
                    vals[i] = value
                    return
                }
                if (k == key) {
                    vals[i] = value
                    return
                }
                i = (i + 1) and mask
            }
        }

        private companion object {
            const val EMPTY_KEY = -1L
            const val INITIAL_CAPACITY = 16
            const val MIX_SHIFT = 32
            const val HASH_MULTIPLIER = -49064778989728563L
        }
    }

    /**
     * SORTCHARA（int 键）：键相同保持原顺序（稳定）。
     * spec: CharacterData.cs:772-790（Asc/DescCharacterComparison：先比 temp_SortKey，
     * 相等再比 temp_CurrentOrder → 稳定）、VariableEvaluator.cs:1397-1467（SortChara）。
     *
     * @param elementIndices 除角色位置外的下标（如 CFLAG 的 flag 号）
     */
    fun sortCharactersByInt(name: String, elementIndices: LongArray, ascending: Boolean = true) {
        sortCharacters({ i -> readInt(name, longArrayOf(i.toLong()) + elementIndices) }, ascending)
    }

    /** 按字符串变量排序（CALLNAME 等）。同 [sortCharactersByInt]。 */
    fun sortCharactersByStr(name: String, elementIndices: LongArray, ascending: Boolean = true) {
        sortCharacters({ i -> readStr(name, longArrayOf(i.toLong()) + elementIndices) }, ascending)
    }

    /**
     * SORTCHARA 共用骨架。spec: VariableEvaluator.cs:1397-1467。
     *
     * 关键点（原版 `fixMaster: true`，唯一调用点在 FunctionIdentifier.cs:1487）：
     * - MASTER 合法（`0 <= MASTER < CHARANUM`）时把主人公角色**摘出**、只排序其余角色、
     *   再插回 MASTER 位置（:1414-1417 / :1431-1450）→ 主人公位置不动；
     * - 此时若 CHARANUM <= 2 直接返回（:1433-1436）；
     * - 排序后 TARGET / ASSI 重新指向各自角色对象的新位置（:1451-1466）；
     *   MASTER 因 fixMaster 不参与重定位（:1455-1458 的 `!fixMaster` 分支）。
     *
     * MASTER 的合法性判定留在 **Long 域**（:1414 `MASTER >= 0 && MASTER < Count`，
     * 两侧都是 long）：先 toInt 会把 2^32 回绕成 0，把「无主人公」（超大负/正占位值）
     * 误判成钉住 0 号位 —— 与 :1459-1466 的 TARGET/ASSI 重定位同一口径（见
     * [remapGlobalPosition]）。
     */
    private fun <K : Comparable<K>> sortCharacters(keyOf: (Int) -> K, ascending: Boolean) {
        val n = characters.count
        if (n <= 1) return
        val masterPos = charaPointer("MASTER")
        val pin = masterPos in 0 until n
        if (pin && n <= 2) return
        val keys = List(n) { keyOf(it) }
        val cmp = Comparator<Int> { a, b ->
            val c = keys[a].compareTo(keys[b])
            if (c != 0) (if (ascending) c else -c) else a.compareTo(b) // temp_CurrentOrder → 稳定
        }
        val rest = (0 until n).filter { !pin || it.toLong() != masterPos }.sortedWith(cmp)
        // order[新位置] = 旧位置：MASTER 钉在 masterPos，其余按排序结果依次填。
        val order = IntArray(n)
        var src = 0
        for (pos in 0 until n) {
            order[pos] = if (pin && pos.toLong() == masterPos) masterPos.toInt() else rest[src++]
        }
        characters.reorder(order)
        remapGlobalPosition("TARGET", order)
        remapGlobalPosition("ASSI", order)
        // M5-2 行排列钩子：整场排序（行重排 + TARGET/ASSI 重定位）落定后才通知，钩子看到
        // 的就是「与既有变量状态一致」的 roster。映射**由排序实现产出的 order 取逆**得来
        // （§7 裁定：禁止事后按列值猜映射）：order[新位置] = 旧位置 ⇒ 逆即
        // oldToNew[旧位置] = 新位置，直接从 order 翻转，不经任何列值反推。
        charaSlotProjector?.let { projector ->
            val oldToNew = IntArray(n)
            for (newPos in order.indices) oldToNew[order[newPos]] = newPos
            projector.onCharacterRowsPermuted(oldToNew)
        }
    }

    /**
     * 排序后把全局角色位置变量重新指向同一角色对象的新位置。spec: VariableEvaluator.cs:1459-1466
     * （`characterData2 != null` 才写 —— 即旧值落在 `0 <= TARGET < Count` 才重定位，
     * 长口径见 :1419-1426；数组禁用时 [charaPointer] 的 -1 同样不命中）。
     */
    private fun remapGlobalPosition(name: String, order: IntArray) {
        val old = charaPointer(name)
        if (old < 0 || old >= order.size) return
        for (newPos in order.indices) {
            if (order[newPos].toLong() == old) {
                setCharaPointer(name, newPos.toLong())
                return
            }
        }
    }

    // ==================================================================
    // 用户变量（#DIM）
    // ==================================================================

    /**
     * 声明用户变量。私有变量（函数内 #DIM）以 [functionKey] 隔离实例。
     *
     * [functionKey] 约定用符号表的 `LabelDef.key`（IGNORE CASE 时已是 uppercase）：
     * 原版 `FunctionLabelLine.privateVar` 用 `Config.StrComper`（spec: FunctionLabelLine.cs:17），
     * 即 `@Foo` 与 `@FOO` 必须是同一个私有作用域。
     *
     * 重名标签：**只给胜者定义注册**（装载期被覆盖的定义不会被 CALL 到）；
     * 同一 key 下同名再声明会抛"重复定义"，不要灌入被遮蔽定义的 #DIM。
     *
     * ## 函数内声明压过**系统禁用**（IsForbid）的系统变量
     *
     * 与系统变量重名一律拒绝 —— **唯一例外**是「该同名系统变量本身已被禁用」时声明的
     * **私有**变量：那是原版允许的**遮蔽**，不是冲突。
     *
     * 语义链（emuera 1.824，reference/emuera-cs）：
     * - 解析期先查当前函数的私有表，命中即返回，**不看**全局表：
     *   `IdentifierDictionary.GetVariableToken` 的 `allowPrivate` 段在
     *   `IdentifierDictionary.cs:432-447`，优先于 :448（LOCAL 族）与 :474（系统/全局）；
     * - 全局那条 IsForbid 抛错只发生在**走到全局分支**之后（`:476-483`），被私有表遮蔽时
     *   根本不会执行；私有 token 的 IsForbid 由**它自己的**字节数决定
     *   （`UserDefinedVariableToken.cs:29-34`：`totalSize == 0`，而 `VARI I` 的默认
     *   尺寸是 `[1]`，`LogicalLineParser.cs:440-446`）⇒ 遮蔽后 isForbid=false；
     * - 登记侧没有任何「与全局重名」检查：`FunctionLabelLine.AddPrivateVariable`
     *   （`FunctionLabelLine.cs:98-111`）只查**同一函数内**重复（`privateVar.ContainsKey`），
     *   全局表 `varTokenDic` 完全不参与（`VariableData.cs:3292-3345` 也不查）。
     *
     * 四条声明形态（私有 `#DIM` / `#DIMS` / `VARI` / `VARS`）**同形**：原版都走
     * `FunctionLabelLine.AddPrivateVariable`（`LogicalLineParser.cs:279-287` 与
     * `:463-471` / `:500-508`）进同一张 `privateVar`，本侧也都落成
     * `BootMetadata.privateDims` 的一条 `DimSpec(isPrivate = true)` 再进本方法 ⇒ 一处放行
     * 即四形态同时可用。
     *
     * **不放宽全局禁令**：本方法不碰 `registry`，被遮蔽的系统变量仍是 0 长
     * （`VarDef.isForbid`），函数**外**访问它照旧抛「尺寸为 0（IsForbid）」。放行的只是
     * 「该名字在本函数里解析到私有实例」这一条（`bindOf` = `lookupUserVar` →
     * `registry.def`，`VariableStore.kt:1111-1126`）。
     *
     * ## 调用时机：必须在 VM 执行前完成（执行期冻结）
     *
     * 本方法（经 `GameSession` / `SystemVariableBootstrap` / `BootMetadata`）只发生在启动
     * 序列里，VM 起跑后 `privateNames` 与全部句柄条目即冻结。两级缓存的正确性都踩在这条
     * 不变式上：`bindOf` 的 [nameScopedOf] 判据与读侧 `VarRef` 站点缓存的 `nameScoped`
     * 答案都是**绑定当时**取的 —— 若执行期再声明同名私有变量（先按全局解析缓存、后进
     * 私有帧），站点缓存不会重读判据，会静默读到全局实例。测试假体手工模拟声明时同样
     * 必须守「先声明、后求值」的顺序（`VarBindScopeTest` 的用例全部如此排列）。
     */
    fun declareUserVar(spec: DimSpec, functionKey: String? = null): UserVar {
        val key = spec.name.uppercase()
        // 与系统变量重名 ⇒ 拒绝；但「私有声明 + 该同名系统变量已被禁用（IsForbid）」是原版
        // 允许的**遮蔽**（见类内 KDoc「函数内声明压过系统禁用」段），放行且不动 registry：
        // 全局那一份仍是 0 长，函数外解析到它照旧报 IsForbid。
        val systemDef = registry.def(key)
        if (systemDef != null && !(spec.isPrivate && systemDef.isForbid)) {
            throw CodeEE("变量名 ${spec.name} 与系统变量重名")
        }
        checkUserVarShape(spec)
        if (spec.isRef && !spec.isPrivate) {
            // 原版对非私有 REF #DIM 的可观测行为是装载失败：ERH 装载对任何 Reference 声明
            // 直接抛 NotImplCodeEE（ErhLoader.cs:262-265，先于 :267 的建表调用）；REF 与
            // GLOBAL 关键字在解析期即互斥（UserDefinedVariableData.cs:99-102）。全局建表处
            // VariableData.cs:3246 CreateUserDefVariable 不查 Reference，其对 REF 理论上的
            // Static 0 长形态（REF 声明尺寸恒 0，UserDefinedVariableData.cs:309-311）是不可达
            // 死代码。NotImplCodeEE 文案 =「该功能不能在现版本使用」（NotImplCodeEE.cs:5-15，
            // lang.emuera-zhs.xml:824；specs/variables.yaml scoping.ref 同口径）。
            throw CodeEE("该功能不能在现版本使用")
        }
        if (spec.isPrivate) {
            val fk = (functionKey ?: throw CodeEE("函数内变量 ${spec.name} 缺少所属函数")).uppercase()
            val map = privateVars.getOrPut(fk) { LinkedHashMap() }
            if (map.containsKey(key)) throw CodeEE("变量名 ${spec.name} 在函数 $fk 内重复定义")
            val def = spec.toVarDef(0, chara = false, code = userCode(spec, chara = false))
            val v = createUserVar(spec, def, chara = false)
            map[key] = v
            // 这个名字从此「可能私有」⇒ 绑定缓存里它的解析结果必须绑作用域（见 bindOf）。
            privateNames.add(key)
            // 新私有变量可能把「此前解析为不存在」的名字变成存在 ⇒ 作废单条记忆与绑定缓存。
            invalidateUserVarMemo()
            invalidateBindCache()
            refreshPrivMap()
            return v
        }
        if (userVars.containsKey(key)) throw CodeEE("变量名 ${spec.name} 重复定义")

        val chara = spec.isCharaData
        val def: VarDef
        val v: UserVar
        if (chara) {
            val dims = spec.dims
            if (spec.isStr) {
                val col = characters.appendStrColumn(dims)
                def = spec.toVarDef(col, chara = true, code = userCode(spec, chara = true))
                v = CharaStrUserVar(spec, def, characters, col, pool)
            } else {
                val col = characters.appendIntColumn(dims)
                def = spec.toVarDef(col, chara = true, code = userCode(spec, chara = true))
                v = CharaIntUserVar(spec, def, characters, col)
            }
        } else {
            def = spec.toVarDef(0, chara = false, code = userCode(spec, chara = false))
            v = createUserVar(spec, def, chara = false)
        }
        userVars[key] = v
        // 原文名索引（见 userVarsRaw 的 KDoc）：让「按声明写法访问」只查一次表。
        userVarsRaw[def.name] = v
        invalidateUserVarMemo()
        invalidateBindCache()
        if (spec.isGlobal) globalUserVars[key] = v
        if (spec.isSavedata) savedUserVars[key] = v
        return v
    }

    private fun createUserVar(spec: DimSpec, def: VarDef, chara: Boolean): UserVar = when {
        spec.isRef -> RefUserVar(spec, def, pool)
        // 浮点支**必须在 isStr 之前**判：`DimSpec.isFloat` 与 `isStr` 互斥，但两者都 false
        // 不代表整数（spec: UserVariables.kt:54-61 的字段注释同口径）。
        // 依据 fork-src VariableData.cs:469-474（静态/全局）与 :585-591（私有动态），
        // **两支都只建 1 维**；本机 reference 是 1.824（无浮点族）⇒ 行号转引自
        // specs/variables.yaml 的 float_vars 段，TODO(verify) 见 [floatScalars] 的 KDoc。
        spec.isFloat && !spec.isStatic -> DynamicFloatUserVar(spec, def)
        spec.isFloat -> StaticFloatUserVar(spec, def)
        spec.isStr && (!spec.isStatic) -> DynamicStrUserVar(spec, def, pool)
        spec.isStr -> StaticStrUserVar(spec, def, pool)
        !spec.isStatic -> DynamicIntUserVar(spec, def)
        else -> StaticIntUserVar(spec, def)
    }

    /**
     * `#DIMF` 的维度守卫：只允许 **1 维**，0 维与 2D/3D 一律报错。
     *
     * 依据（fork-src，转引 specs/variables.yaml 的 float_vars.dimf）：
     * `VariableData.cs:469-474`（全局/静态只建 1D 浮点 token）、`:553-559`（私有静态）、
     * `:585-591`（私有动态）—— 三处都是「非 1 维即 `ExeEE(AbnormalVarDeclaration)`」。
     *
     * 落点为什么在**存储层**再来一遍：声明期 `DimParser` 已经挡掉「显式写了两段及以上尺寸」
     * （UserVariables.kt 的 `#DIMF` 段），但 `declareUserVar` 还有第二个入口 =
     * 编译期元数据（BootMetadata 的 private-dim）与测试手工构造的 DimSpec —— 那两条不经过
     * `DimParser`。本守卫与声明期同一口径，报错文案对齐原版 `AbnormalVarDeclaration` 的语义
     * （「只能是 1 维」），不让非法形状静默落成一张多维浮点列。
     */
    private fun checkFloatDimShape(spec: DimSpec) {
        if (spec.dims.size != 1) {
            throw CodeEE(
                "#DIMF ${spec.name} 只能是 1 维（实得 ${spec.dims.size} 维；" +
                    "2D/3D 一律 ExeEE(AbnormalVarDeclaration)）",
            )
        }
    }

    /**
     * 声明期形状守卫：各维在 `Long` 上预乘，超过可分配上限即 CodeEE。
     *
     * 用户变量的实际分配用的是 `DimSpec.totalSize`（`UserVariables.kt`），那里仍是
     * Int 折叠 —— 一旦乘积越过 2^31，`LongArray(n)` 会先拿到负数（`NegativeArraySizeException`）
     * 或偏小的正数（后续行主序寻址 AIOOBE），两种都不是 CodeEE。ERB 源的声明已由
     * `DimParser` 卡在 1..1000000（spec: UserDefinedVariableData.cs:337-340），
     * 本守卫兜住**编译期元数据**（BootMetadata 的 private-dim）与手工构造的 DimSpec。
     */
    private fun checkUserVarShape(spec: DimSpec) {
        // `#DIMF` 的 1 维限制先于乘积守卫：0 维（`dims` 空）在下面那条会**直接 return**
        // （标量按 1 个元素），浮点的 0 维形态必须报错而不是放行。
        if (spec.isFloat) checkFloatDimShape(spec)
        if (spec.isRef || spec.dims.isEmpty()) return // REF 声明尺寸恒 0；标量按 1 个元素
        dimProduct(spec.name, spec.dims)
    }

    private fun userCode(spec: DimSpec, chara: Boolean): Int {
        val d = spec.dims.size
        if (spec.isRef) {
            return when {
                chara -> if (spec.isStr) {
                    if (d == 2) VariableCode.CVARS2D else VariableCode.CVARS
                } else {
                    if (d == 2) VariableCode.CVAR2D else VariableCode.CVAR
                }
                spec.isStr -> when (d) {
                    2 -> VariableCode.REFS2D
                    3 -> VariableCode.REFS3D
                    else -> VariableCode.REFS
                }
                else -> when (d) {
                    2 -> VariableCode.REF2D
                    3 -> VariableCode.REF3D
                    else -> VariableCode.REF
                }
            }
        }
        if (chara) {
            return if (spec.isStr) {
                if (d == 2) VariableCode.CVARS2D else VariableCode.CVARS
            } else {
                if (d == 2) VariableCode.CVAR2D else VariableCode.CVAR
            }
        }
        return if (spec.isStr) {
            when (d) {
                2 -> VariableCode.VARS2D
                3 -> VariableCode.VARS3D
                else -> VariableCode.VARS
            }
        } else {
            when (d) {
                2 -> VariableCode.VAR2D
                3 -> VariableCode.VAR3D
                else -> VariableCode.VAR
            }
        }
    }

    /**
     * 变量名大写化记忆（**真机性能热点，2026-10-23**）。
     *
     * 读侧每个变量访问都要把名字归一到大写（编译期存的是大写键）；`String.uppercase()` 在
     * ART 上走 ICU CaseMapper（逐字符 `String.charAt` + `Character.toUpperCaseImpl`），
     * 世界初始化那一页实测占 VM 线程采样 9% 并逐次分配。变量名集合有限（全量语料 2 万余个），
     * 用一张名字表记忆归一结果；命中路径只剩一次 String.hashCode（JDK/ART 自带缓存）+ equals。
     *
     * **有界（fix-varcapacity）**：条目数钳在 [MAX_UPPER_NAMES]（LRU 逐出，accessOrder 表）。
     * 纯缓存论据：`upperOf` 的结果是 `name.uppercase()` 的**纯函数**（无宿主态、无计数器），
     * 逐出后重建得到同一个值；全量语料约 2 万余名，上限取 3 倍余量 ⇒ 生产档位实际逐不出，
     * 只在「运行期动态拼名字」这类非原版路径上兜住无界增长。缓存不进
     * `StateHash`（它不属可观测状态，且本对象在哈希装置的 OPAQUE_MARKERS「Store」里止步）。
     */
    private val upperNames: MutableMap<String, String> =
        object : LinkedHashMap<String, String>(4096, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
                size > MAX_UPPER_NAMES
        }

    /**
     * [upperOf] 的**单槽身份备忘**（PERF 2026-10-27）。
     *
     * `upperOf` 的最大调用方是 [enterFunction]：每次 `_CALL` 一次（一轮 69.8 万次），
     * 传进来的永远是 `FuncMeta.key` —— **同一个 `String` 实例**。于是按引用比较
     * 一次就能短路，连 `upperNames` 那次 `hashCode` + 桶查找都省掉。
     *
     * 判据是 `===`（引用），不是 `==`：同一个实例的 `uppercase()` 结果恒等，
     * 所以命中即正确；未命中只是回到原来那条路，不会错。
     *
     * 为什么单槽够用：`upperOf` 的其余调用点（[isPrivateName]、[userVar] 的回落、
     * [localFor] 的 REF 分支）都在冷路径上，偶尔把槽冲掉也只是让 `enterFunction`
     * 重走一次哈希表 —— 方向不会反。
     *
     * JFR 里 `upperOf ← enterFunction` 占 `getNode` 采样的 5.5%。
     */
    private var lastUpperIn: String? = null
    private var lastUpperOut: String = ""

    /** [upperOf] 单槽备忘的开关（缺省开）；`-Dkotera.perf.noUpperMemo=true` 关掉，只为同窗口 A/B。 */
    private val useUpperMemo: Boolean = !env.flag(PROP_NO_UPPER_MEMO)

    private fun upperOf(name: String): String {
        if (useUpperMemo && name === lastUpperIn) return lastUpperOut
        val hit = upperNames[name]
        if (hit != null) {
            lastUpperIn = name
            lastUpperOut = hit
            return hit
        }
        val u = name.uppercase()
        upperNames[name] = u
        lastUpperIn = name
        lastUpperOut = u
        return u
    }

    /**
     * 用户变量的**原文名**单跳索引（PERF 2026-10-26）：与 [userVars] 同一批实例，
     * 只是键换成声明时写的那个名字。
     *
     * 语料里的变量名本来就用声明的大小写书写（`GMF_约会中同行转换` 之类），
     * `upperOf(name) → userVars[key]` 的两跳里第一跳纯属白付。真机采样中
     * `upperOf`+`userVar`+`userVars` 三级合计占 19%（`jfr-turn2.jfr`）。
     * 写入点只有 [declareUserVar]（与 [userVars] 同一行旁边），不存在运行期漂移；
     * 未命中（语料大小写与声明不一致）仍回落 [upperOf] 那条原路径，语义不变。
     */
    private val userVarsRaw = HashMap<String, UserVar>()

    /**
     * [userVar] 的**单条记忆**（PERF 2026-10-26）。
     *
     * 变量访问在脚本里高度重复：`FOR LOCAL, 1, CHARANUM` 环体里同一个 `CFLAG:LOCAL:X`
     * 要被读上百万次，每次都要过「私有作用域表 → 全局用户变量表」两张 `HashMap`
     * （真机采样：`userVar` 入栈 31%、`HashMap.getNode` 独占 40%）。
     * 名字串来自编译产物里的同一个 `VarRef`，比较走引用快路径。
     *
     * **判据是「命中值自己的名字与请求相同」**（只读一个引用字段，并发下最坏是未命中
     * 而重算，绝不会把 A 变量当成 B 返回）。作用域/声明一变就必须作废，见
     * [invalidateUserVarMemo] 的调用点。查不到（null）不记忆。
     */
    private var lastUserVar: UserVar? = null

    /** 作废 [userVar] 的单条记忆。作用域/声明一变就必须调。 */
    private fun invalidateUserVarMemo() {
        lastUserVar = null
    }

    /** 运行期按名字找用户变量：私有变量优先当前函数作用域。 */
    fun userVar(name: String): UserVar? {
        val memo = lastUserVar
        if (memo != null) {
            val d = memo.def
            if (d.name == name || d.upperName == name) return memo
        }
        val found = lookupUserVar(name)
        if (found != null) lastUserVar = found
        return found
    }

    private fun lookupUserVar(name: String): UserVar? {
        topFrame()?.let { f ->
            val m = privateVars[f.funcKey]
            if (m != null) {
                val v = m[name] ?: m[upperOf(name)]
                if (v != null) return v
            }
        }
        return userVarsRaw[name] ?: userVars[upperOf(name)]
    }

    /**
     * 按函数归属查用户变量（解析期用：此时还没有运行期帧）。
     * [functionKey] 为 null 时等价于只看全局用户变量。
     */
    fun userVar(name: String, functionKey: String?): UserVar? {
        if (functionKey != null) {
            val m = privateVars[upperOf(functionKey)]
            if (m != null) {
                val v = m[name] ?: m[upperOf(name)]
                if (v != null) return v
            }
        }
        return userVarsRaw[name] ?: userVars[upperOf(name)]
    }

    /**
     * REF 绑定源（[com.kotera.port.core.proc.ProcessRuntime] 用）：系统数组 / 局部数组解析出的
     * 「元信息 + 底层数组（**别名**）」。
     *
     * 原版 REF 绑的是变量 token 交出的数组对象本身（spec: UserDefinedFunctionArgument.cs:45-58
     * `TransporterRef[i] = Identifier.GetArray()` → ReferenceToken.cs:125-128 `array = refArray`），
     * 而实参的变量解析与普通表达式走同一条链 `IdentifierDictionary.GetVariableToken`：
     * 调用方私有变量 → 局部变量（LOCAL/ARGS 族以 subKey = 调用方函数名取实例）
     * → 系统变量（spec: IdentifierDictionary.cs:429-495，局部 :448-473、系统 :474-489）。
     * 用户变量那一档由 [com.kotera.port.core.proc.ProcessRuntime] 先用 [userVar] 解析；本结构补齐局部 / 系统两档。
     */
    internal class RefBindTarget internal constructor(
        val def: VarDef,
        /** 整型底层数组；与 [strs] 互斥。null = 该目标类型不提供数组（角色/伪变量/CSV 常量/0 维）。 */
        val ints: LongArray?,
        /** 字符串底层数组（**StringTable 驻留下标**，与 [com.kotera.port.core.vars.RefUserVar] 一致）。 */
        val strs: IntArray?,
        /**
         * 元素维长度。局部变量取**当前实例**长度（可能大于默认声明尺寸，
         * spec: VariableLocal.cs:40-90 `SetLength` / [resolveLocalSize]），其余取 [VarDef.dims]。
         */
        val dims: IntArray,
    )

    /**
     * REF 绑定用：按名字解析**系统 / 局部**变量的底层数组（别名）。
     *
     * @param functionKey 实参所在的**调用方**函数键。REF 源在进被调帧**之前**解析
     *   （见 `ProcessRuntime.onFunctionEnter` 的 `resolveRefArgsBeforeEnter` / `buildPendingRefBindings`）；
     *   局部数组按帧独立（每次 CALL 一份），不按函数共享，所以这里必须用 [frameByKey]
     *   从栈顶向下找**最内层** `funcKey == functionKey` 的帧 —— 在进帧前调用时它就是调用方帧；
     *   同一函数递归时也得到了调用方那一帧，而不是被调方或外层帧。
     *   null = 调用方函数未知（根级帧）⇒ 局部变量不解析。
     * @return null = 既不是局部也不是系统变量（名字不存在 / 用户变量，后者由调用方先查 [userVar]）。
     *
     * TODO(verify)：`IsForbid`（尺寸 0）的系统/局部变量在原版**解析期**就报 UsedProhibitedVar
     * （spec: IdentifierDictionary.cs:448-453 / :476-483），本侧没有解析期校验，这里会交出
     * 0 长数组，越界读时才报 OoRVarArg —— 文案与时点都不同。卡点：禁止使用表未进编译面。
     */
    internal fun refBindTarget(name: String, functionKey: String?): RefBindTarget? {
        val def = registry.def(name) ?: return null
        return when (def.storage) {
            Storage.G_INT1 -> RefBindTarget(def, intCol1(def.index), null, def.dims)
            Storage.G_INT2 -> RefBindTarget(def, intCol2(def.index), null, def.dims)
            Storage.G_INT3 -> RefBindTarget(def, intCol3(def.index), null, def.dims)
            Storage.G_STR1 -> RefBindTarget(def, null, gStr1[def.index], def.dims)
            Storage.G_STR0 -> RefBindTarget(def, null, gStr0, def.dims)
            // 局部 1 维：惰性分配口径同原版（`GetArray()` 在 null 时现分配，
            // spec: VariableData.cs:1202-1209 整数 / :1279-1285 字符串）
            Storage.L_INT -> {
                val f = frameByKey(functionKey) ?: return null
                val lv = localFor(f, def)
                RefBindTarget(def, lv.ints ?: LongArray(lv.size).also { lv.ints = it }, null, intArrayOf(lv.size))
            }
            Storage.L_STR -> {
                val f = frameByKey(functionKey) ?: return null
                val lv = localFor(f, def)
                RefBindTarget(def, null, lv.strs ?: IntArray(lv.size).also { lv.strs = it }, intArrayOf(lv.size))
            }
            // 用户变量只在**调用方作用域**下有效（私有优先、其次全局）：这里拿到的是别的函数的
            // 私有变量，原版解析期就看不到（IdentifierDictionary.cs:432-447）⇒ 不解析。
            Storage.USER -> null
            // 角色 / 伪变量 / CSV 常量：只交元信息，由 bindRef 按 ReferenceToken.MatchType
            // 的分支拒绝（spec: ReferenceToken.cs:138-167），此处不提供数组。
            else -> RefBindTarget(def, null, null, def.dims)
        }
    }

    fun allUserVars(): Collection<UserVar> = userVars.values

    /** 全部函数私有用户变量（ERD 表装载用；同一名字可能在多个函数各有一份）。 */
    fun allPrivateUserVars(): Collection<UserVar> =
        privateVars.values.flatMap { it.values }

    fun privateUserVars(functionKey: String): Collection<UserVar> =
        privateVars[functionKey]?.values ?: emptyList()

    fun globalUserVarList(): Collection<UserVar> = globalUserVars.values

    fun savedUserVarList(): Collection<UserVar> = savedUserVars.values

    // ==================================================================
    // 函数帧 / 局部变量
    // ==================================================================

    /**
     * 函数声明中的 LOCAL/LOCALS/ARG/ARGS 长度（由参数声明决定），以及 4.981 fork 的
     * 浮点局部面（`floatLocal` = `#LOCALFSIZE n`，`floatArg` = 形参声明长出的 ARGF 长度）。
     *
     * spec: VariableLocal.cs:40-90（整数侧）；浮点侧 `#LOCALFSIZE` 见
     * fork-src `LogicalLineParser.cs:257-266`、`ConstantData.cs:211-217`。
     */
    data class LocalLengths(
        val local: Int = 0,
        val locals: Int = 0,
        val arg: Int = 0,
        val args: Int = 0,
        /** `#LOCALFSIZE n`；0 = 未声明（取默认 10）。 */
        val floatLocal: Int = 0,
        /** 形参声明长出的浮点局部长度（ARGF）；0 = 未声明。 */
        val floatArg: Int = 0,
    ) {
        companion object {
            /**
             * 形参表里 [code] 变量（`ARG` / `ARGS` / `ARGF`）的**声明长** = 该函数对应数组的长度。
             *
             * 原版是 `max(下标 + 1)` 而不是形参**个数**：
             * `ErbLoader.cs:565-576`（`if (maxArg < vTerm.getEl1forArg + 1) maxArg = …`，
             * ARGS 同段）→ `:612-613` 落 `label.ArgLength` / `label.ArgsLength`；
             * 4.981 fork 的 ARGF 同一口径（fork-src `ErbLoader.cs:709-710,787`）。
             * `@F(ARG, ARG:3)` ⇒ 4（下标跳号时个数 2 会少算），`@F(ARGF:5)` ⇒ 6。
             *
             * 这正是第三方语料把 `VariableSize.csv` 的 `ARG,1` 缩到底后暴露的缺陷：
             * 省略位写回 `ARG[3]` 撞「超出数组范围」（2026-11-12 真机 eratohoReverse）。
             *
             * 形参表用 [com.kotera.port.core.stmt.FuncLabelStmt.paramRefs]（保留 `:n` 原文，
             * 经 `.erbc` 段 8 到达运行期）；[count] 是旧口径（形参个数），从下面两点作为**下界**保留：
             * - `.erbc` v1 容器没有段 8 ⇒ 形参表为空，只有个数可用（此时返回值 = [count]，
             *   与改造前逐字同值）；
             * - 类型桶回退路径（`ProcessRuntime.bindArgs`）按个数写 `ARG:0..count-1`，
             *   把声明长缩到个数以下会让这条旧路径凭空越界。
             * 个数 ≥ 下标上界时两者一致（稠密形参 = 语料常态），故该下界只影响「有私有形参
             * 混在 ARG 里」这类退化写法，不会掩掉稀疏下标的扩张。
             */
            /** 十进制基数：下标累算 `v = v * 10 + d` 的 10（B2 常量化消 MagicNumber，语义不变）。 */
            private const val DEC_RADIX = 10

            /** 十进制最大数字：溢出护栏 `(Int.MAX_VALUE - 9) / 10` 的 9，保证 `v * 10 + d` 不溢出。 */
            private const val DEC_MAX_DIGIT = 9

            fun declaredLength(paramRefs: List<String>, code: String, count: Int): Int {
                var max = count
                for (ref in paramRefs) {
                    val sub = subscriptAfterCode(ref, code) ?: continue
                    if (sub + 1 > max) max = sub + 1
                }
                return max
            }

            /**
             * 单条形参引用 [ref] 中 [code] 变量（`ARG` / `ARGS` / `ARGF`）的十进制下标。
             *
             * 返回 `null` = 按无此形参处理（与原地实现逐字同语义）：前缀不匹配 [code]；
             * [code] 后跟非 `:` 后缀（整名匹配：ARG 不能吃掉 ARGS/ARGF）；下标段非十进制
             * 形态——不该出现（装载期已把下标折成规范化十进制，spec: LineParser.constSubscripts），
             * 出现就不猜。裸名（`ARG` / `ARG$`）无下标段 ⇒ `0`。
             *
             * 从 [declaredLength] 原地循环体**逐行搬出**（2026-11-19/20 detekt 存量债 B2 结构修）：
             * 纯读取、无副作用，判断次序与短路链逐条保持，求值顺序不变。前缀匹配与十进制
             * 解析再拆两段私有函数（[argSubscriptStart] / [decimalSubscriptFrom]）同样是
             * detekt 结构修——ReturnCount 上限 2，原地 6 个出口收进三段各 ≤2 个 return，
             * 不含任何逻辑改动。
             * 语义锚：fork-src `ErbLoader.cs:696-710`（ARG/ARGS/ARGF 声明长 = max(下标+1)）、
             * `:785-786` 落 `label.ArgLength` / `label.ArgsLength`；1.824 基线同口径
             * `ErbLoader.cs:703-712`。
             */
            private fun subscriptAfterCode(ref: String, code: String): Int? {
                val start = argSubscriptStart(ref, code) ?: return null
                return when {
                    // 裸名：前缀（含可选 $）即整串 ⇒ 无下标段，按 0 处理。
                    start >= ref.length -> 0
                    // 整名匹配：ARG 不能吃掉 ARGS/ARGF。
                    ref[start] != ':' -> null
                    else -> decimalSubscriptFrom(ref, start + 1)
                }
            }

            /**
             * [ref] 是否以 [code] 变量前缀（大小写不敏感）开头，并跳过紧随的可选 `$`
             * 分隔；返回下标段起始位置，不匹配返回 `null`。
             *
             * 判断序：长度 → 前缀 → `$`，`||` 短路与原地两条独立 if 逐字同序同语义。
             */
            private fun argSubscriptStart(ref: String, code: String): Int? {
                if (ref.length < code.length ||
                    !ref.regionMatches(0, code, 0, code.length, ignoreCase = true)
                ) {
                    return null
                }
                var i = code.length
                if (i < ref.length && ref[i] == '$') i++
                return i
            }

            /**
             * [ref] 从 [from] 起的十进制下标解析：空段或非十进制形态返回 `null`（按无此
             * 形参处理，不猜），溢出护栏与累算式逐字同原地实现（[DEC_MAX_DIGIT] / [DEC_RADIX]）。
             */
            private fun decimalSubscriptFrom(ref: String, from: Int): Int? {
                var i = from
                var v = 0
                var ok = i < ref.length
                while (i < ref.length) {
                    val c = ref[i]
                    if (c < '0' || c > '9' || v > (Int.MAX_VALUE - DEC_MAX_DIGIT) / DEC_RADIX) {
                        ok = false
                        break
                    }
                    v = v * DEC_RADIX + (c - '0')
                    i++
                }
                return if (ok) v else null
            }
        }
    }

    /**
     * 注册一条函数的局部长度；同名（key 归一）重复注册时做**跨定义合并**：
     *
     * - `arg` / `args` / `floatArg`（ARG/ARGS/ARGF）：**跨定义单调合并**（取 max，含被覆盖
     *   定义）——C# 非事件支每条定义装载时按自己的声明触发一次 `resizeLocalVars`
     *   （spec: `LabelDictionary.cs` → `SortLabel` 非事件支），而
     *   `VariableLocal.ResizeLocalVariableToken` 是**单调不缩**（`if (size < newSize)
     *   ret.resize(newSize) else ret.resize(size)`，spec: fork-src `VariableLocal.cs:75-83`）
     *   ⇒ 同名多重定义的有效声明长 = 跨定义 max；旧实现的 plain put（后写覆盖）只有
     *   最后一条定义生效，与原版分叉（本波 M3-2-A 收口，契约判据 3）。
     * - `local` / `locals` / `floatLocal`（LOCAL/LOCALS/LOCALF）：**后写胜**——C# 非事件
     *   支 `noneventLabelDic[key] = label` 直接覆盖（spec: `LabelDictionary.cs:111-118`），
     *   生效定义就是最后装载者，它的 LOCAL 声明就是有效声明；事件成员的 LOCAL/LOCALS/
     *   LOCALF 已由装配期事件组聚合（`ProcessRuntime.init`，C# `SortLabel` 事件支）
     *   抬到组内 max + 档位下限后再到这里，组内各成员写的是同一聚合值，覆盖与回写同值。
     *
     * 单定义（每 key 首次注册）走 `old == null` 快路，逐位等价旧实现；全零行不进
     * 本方法（`ProcessRuntime.init` 的全零 continue），事件成员 arg 全零经 max(0,·)
     * 亦不回退。
     */
    fun defineLocalLengths(funcKey: String, lengths: LocalLengths) {
        val key = funcKey.uppercase()
        val old = localLengths[key] ?: run {
            localLengths[key] = lengths
            return
        }
        localLengths[key] = LocalLengths(
            local = lengths.local,
            locals = lengths.locals,
            arg = maxOf(old.arg, lengths.arg),
            args = maxOf(old.args, lengths.args),
            floatLocal = lengths.floatLocal,
            floatArg = maxOf(old.floatArg, lengths.floatArg),
        )
    }

    /**
     * 局部变量档位默认尺寸（`LOCAL` / `LOCALS` / `LOCALF` 名 → 注册表那一格的 dims[0]）。
     *
     * C# 锚：`IdentifierDictionary.cs` → `getLocalDefaultSize(key)` 返回 `localvarTokenDic
     * [key].GetDefaultSize()`（= `VariableLocal.size` = `VariableIntArrayLength` /
     * `VariableFloatArrayLength` 那一格，spec: `IdentifierDictionary.cs` 同名符号 +
     * `VariableData.cs:367-379`）；移植侧同一格 = [VariableRegistry] 的 `VarDef.dims[0]`
     * （`VariableSizes` 表镜像，`VariableSize.csv` 装载覆盖后即本作档位）。装配期事件组
     * 聚合用它抬组内 max 的下限（spec: `LabelDictionary.cs` → `SortLabel` 事件支尾部三个
     * `if (xxxMax < getLocalDefaultSize(...))`）。未知名字返回 0（不抬档）。
     */
    internal fun localDefaultSize(name: String): Int =
        registry.def(name)?.dims?.firstOrNull() ?: 0

    /**
     * Capacity hint for the per-function local-length table. Purely an
     * optimization: it changes bucket count only, never keys, values, lookup
     * results or any iteration product (`localLengths` is private and has no
     * iteration reader in production).
     *
     * ProcessRuntime registers ~110,072 function entries during assembly; a
     * default HashMap grows from 16 buckets through repeated full-table copies.
     * Rebuild only while the table is empty, so existing registrations
     * (tests / repeated assembly) are never discarded.
     */
    internal fun reserveLocalLengths(expectedSize: Int) {
        if (localLengths.isEmpty() && expectedSize > 0) {
            localLengths = HashMap(expectedSize + (expectedSize shr 1) + 1)
        }
    }

    val currentFunction: String? get() = topFrame()?.funcKey

    /**
     * 进入函数：为私有动态变量开新作用域（栈式嵌套）。
     * spec: ProcessState.cs:438-446（IntoFunction → TopLabel.ScopeIn）。
     *
     * **由 VM 调用**：`_CALL` 经 `VmHost.onFunctionEnter` 驱动（m2-bytecode 负责），
     * 语句层与脚本层不直接调用。调用时序：实参求值之后、执行被调函数体之前。
     *
     * [resetLocals]：原版 1.824 **没有**"每次函数调用清零 LOCAL"的调用点——
     * `SetDefaultLocalValue` 只被 RESETDATA 与两个存档装载函数调用
     * （spec: VariableEvaluator.cs:1339, 2441, 2626），故默认 false。
     * skia 魔改引擎（4.981 实跑的 Emuera_skia）同一口径：全树 `SetDefaultLocalValue`
     * 也只有这三处调用点、`ClearLocalValue` 只在 `Dispose()`
     * （unpacked/skia-decompiled: VariableData.cs:3362,3374,4212；
     * VariableEvaluator.cs:1339,2441,2626）。
     * 但 4.981 的 `LocalVariableToken.GetArrayLocal` 返回的是**当前** ExecutionContext 的
     * `LocalIntegers/ArgIntegers`（`VariableToken.cs:1694-1728`，ctx 每次 CALL 新建，
     * `Process.State.cs:650-651`），`SetDefault()` 只清当前帧的数组（:1737-1742）——
     * 「不清零」≠「跨调用持久」：每次调用天然拿一份新的零值数组。[resetLocals] 的清零
     * 因此对新帧是空操作，保留只服务 CLEARL/RESETDATA 的显式语义。
     */
    fun enterFunction(funcKey: String, resetLocals: Boolean = false) {
        // PERF（2026-10-26）：走 [upperOf] 名字大写记忆表，替代每次 `_CALL` 一次的
        // `funcKey.uppercase()`（ART/ICU 逐字符分配）。命中路径零分配；输入的键即便
        // 已是大写（FuncMeta.key）也只有首次一次 uppercase，之后恒命中。语义不变。
        val key = upperOf(funcKey)
        // 建帧时把该函数的私有变量表取一次挂到帧上：热路径只剩字段读。
        // 局部表（LOCAL/ARG/LOCALF/ARGF）按帧独立：原版数组挂在 ExecutionContext 上，
        // 每次 CALL 新建一份（spec: 4.981 ExecutionContext.cs:10-15、Process.State.cs:650-651）。
        // 旧实现按函数键共享 localsByFunc，导致递归调用共用 ARG/LOCAL、返回后外层值被改写
        // （call_recursive_factorial Kotlin=1 / C#=120）。帧从池里取出时已由 release() 清空。
        val privMap = privateVars[key]
        // 帧从池里取（见 [framePool]）：稳态零分配。
        val frame = if (framePool.isEmpty()) Frame() else framePool.removeAt(framePool.size - 1)
        frame.bind(key, privMap)
        frames.add(frame)
        // 作用域换了 ⇒ userVar 的私有变量优先序变了（见 invalidateUserVarMemo）。
        invalidateUserVarMemo()
        // 绑定缓存的判据是「当前帧私有变量表的身份」，这里跟着换（见 bindOf）。
        refreshPrivMap()
        // 原子性：ScopeIn 中途失败时回滚已压栈的动态变量并弹出帧，
        // 保证 VM 侧"enter 抛错则该帧不出现于 exit 序列"的假设成立。
        //
        // PERF（2026-10-27 第六批）：快照改用**复用缓冲**。旧写法 `privMap.values.toList()`
        // 每次 `_CALL` 造一个 `ArrayList` + 它的 `Object[]`，JFR 实测这一族在
        // `enterFunction` 上合计 7.00 MiB（`ArrayList` 3.00 + `Collections$1` 3.00 +
        // 数组分摊），而一轮 69.8 万次 `_CALL`。缓冲只在**本方法内**使用，`scopeIn()`
        // 是纯数据结构操作（压一层值）不会重入 `enterFunction` ⇒ 单实例安全。
        val vars: List<UserVar>?
        if (privMap == null || privMap.isEmpty()) {
            vars = null
        } else {
            scopeInBuf.clear()
            scopeInBuf.addAll(privMap.values)
            vars = scopeInBuf
        }
        var entered = 0
        if (vars != null) {
            try {
                for (v in vars) {
                    v.scopeIn()
                    entered++
                }
            } catch (t: Throwable) {
                for (i in entered - 1 downTo 0) vars[i].scopeOut()
                // 池化闭环（PERF 2026-10-27 第三批）：回滚也要把帧还池，否则这条冷路径
                // 每抛一次就漏一个 `Frame`（虽然几乎不会走到，但池化改造必须自洽）。
                // 顺序：先出栈（`refreshPrivMap` 读的是新栈顶）→ 再断引用 → 最后还池。
                val f = frames.removeAt(frames.size - 1)
                f.release()
                framePool.add(f)
                // 回滚等于「这次 enter 没发生过」⇒ 两个缓存都要跟着回到父帧的视角。
                invalidateUserVarMemo()
                refreshPrivMap()
                throw t
            }
        }
        if (resetLocals) resetLocalsFor(key)
    }

    /**
     * 离开函数：动态变量弹栈恢复。spec: Process.cs:531-536 (ScopeOut in finally)。
     * **由 VM 调用**（`_RET` 经 `VmHost.onFunctionExit`），必须与 [enterFunction] 严格配对。
     *
     * TODO(verify)（2026-10-27 第六批验收时登记，**存量问题、非该批引入**；销账条目见
     * specs 的 verify-notes §21）：出场遍历的是**实时 map**，不是 [enterFunction] 那份
     * 快照 —— 两者不对称。若私有动态变量是在函数体内才声明的（[refreshPrivMap] 的
     * 兜底注释承认这一顺序存在），它从未 scopeIn 过，出场却会对它跑 scopeOut
     * （空栈分支 → data 置 null）。这可能是正确语义（动态私有本就随调用作废），
     * 也可能是与原版分歧。卡点：未对质 C# 侧 ScopeOut 的遍历对象（Process.cs:531-536
     * 到底是按调用时记录的变量清单还是函数当前变量表），且未量过语料里
     * 「函数体内部声明 DYNAMIC 私有 `#DIM`」是否真实可达。判定前不改行为。
     */
    fun leaveFunction() {
        val f = frames.removeLastOrNull() ?: throw CodeEE("leaveFunction 与 enterFunction 不配对")
        // 帧上已存好私有变量表（[Frame.privMap]）⇒ 不再查 `privateVars`（PERF 2026-10-27）。
        // 兜底那次 `?:` 只服务「帧建立后才声明私有变量」的极端顺序（见 [refreshPrivMap]）。
        (f.privMap ?: privateVars[f.funcKey])?.values?.forEach { it.scopeOut() }
        // 归还池：先断开引用（`funcKey` 在上面那次兜底查表之后才清）。
        f.release()
        framePool.add(f)
        invalidateUserVarMemo()
        refreshPrivMap()
    }

    /**
     * 刷新 [currentPrivMap]：当前帧（`frames` 栈顶）的私有用户变量表。
     *
     * 帧切换与私有变量声明都会让「当前作用域里这个名字解析成什么」变化；绑定缓存
     * （[bindOf]）用这张表的**身份**当判据，所以这三个点必须同步刷新。
     * 栈空时是 null —— 顶层（`EVENTTRAIN` 之前）本来就没有私有作用域。
     */
    private fun refreshPrivMap() {
        // 帧上已存好（[Frame.privMap]，建帧时取一次）⇒ 这里只剩字段读，不再查 `privateVars`。
        // 本函数在每次 `enterFunction`/`leaveFunction` 都跑（一轮 69.8 万次 ×2）。
        val f = topFrame()
        if (f == null) {
            currentPrivMap = null
            return
        }
        var m = f.privMap
        if (m == null) {
            // 帧建立之后才声明私有变量（`#DIM …, isPrivate` 写在过程体内）时，
            // 建帧那一刻 `privateVars[key]` 还不存在。这里回查一次并回填，
            // 之后（含 [leaveFunction]）都走字段读。语义与旧实现「每次现查」一致。
            m = privateVars[f.funcKey]
            f.privMap = m
        }
        currentPrivMap = m
    }

    fun callDepth(): Int = frames.size

    /**
     * 帧局部变量导出（只读取证口）。
     *
     * ## 为什么需要绕开 [topFrame]
     *
     * 常规读口（[readInt]）的 LOCAL/ARG 只能按**当前帧**解析（[localFor] → [topFrame]），
     * 而真机取证总在撞闸之后：`Vm.run` 的 finally 已经把调用栈回卷，`frames` 空
     * ⇒ 宿主 `var LOCAL:1` 一律报「变量 LOCAL 只能在函数内使用」。2026-10-25 红 J
     * （`ABL.ERB:88` 的 `FOR LOCAL:1,0,100` 烧穿 5,000,001 步）就卡在这个缺口：
     * 「FOR 计数器到底有没有写回」无法取证。本函数直接按帧栈顺序导出各帧现值，
     * 不受回卷影响（配合 `StepLimitExceeded.frameSnapshot` 在**抛点**取一次）。
     *
     * ## 输出格式（每帧两行以内）
     *
     * `#<i> <FUNC> LOCAL[0..n]=… LOCALS[0..n]=… ARG[0..n]=… ARGS[0..n]=…`
     * —— `#0` 是入口帧，末行是当前帧；`n = min(maxElems, 该变量长度)`。
     * 后面紧跟该帧的私有用户变量（`#DIM`/`#DIMS`，动态作用域栈顶值）：
     * `#<i> <FUNC> 私有 <NAME>[0..n]=…`。
     *
     * 惰性分配的局部数组（原版 `LocalVariableToken.GetArray()` 首次触碰才分配，
     * spec: VariableData.cs:1202-1209 整数 / :1279-1285 字符串）尚未分配时该段打
     * `=-`（= 全零未触碰，与「值是 0」区分开）。字符串局部按驻留池取回原文，
     * 超过 24 字符截断。
     *
     * 纯只读：不分配数组、不改任何值、不推进作用域栈 —— 未触碰的 LOCAL 不会因为
     * 被取证而变成「已触碰」。
     *
     * @param maxElems 每个变量最多导出多少个元素（默认 8）
     */
    fun frameSnapshotLines(maxElems: Int = 8): List<String> {
        if (frames.isEmpty()) return listOf("帧快照: 调用栈空（VM 已回卷）")
        val out = ArrayList<String>(frames.size * 2)
        for (i in frames.indices) {
            val key = frames[i].funcKey
            val locals = frames[i].locals
            out += buildString {
                append('#').append(i).append(' ').append(key)
                for (name in LOCAL_NAME_ORDER) {
                    append(' ').append(name)
                    val lv = locals[name]
                    if (lv == null) {
                        append("=-")
                        continue
                    }
                    val n = minOf(maxElems, lv.size)
                    append('[').append(n).append("]=")
                    val ints = lv.ints
                    val strs = lv.strs
                    if (ints == null && strs == null) {
                        append('-') // 未触碰（惰性数组还没分配）
                    } else if (ints != null) {
                        for (e in 0 until minOf(n, ints.size)) {
                            if (e > 0) append(',')
                            append(ints[e])
                        }
                    } else if (strs != null) {
                        for (e in 0 until minOf(n, strs.size)) {
                            if (e > 0) append(',')
                            val s = pool.lookup(strs[e])
                            append(if (s.length > 24) s.take(24) + "…" else s)
                        }
                    }
                }
            }
            privateVars[key]?.values?.forEach { v ->
                val n = minOf(maxElems, v.spec.totalSize)
                out += buildString {
                    append('#').append(i).append(' ').append(key).append(" 私有 ").append(v.spec.name)
                    append('[').append(n).append("]=")
                    for (e in 0 until n) {
                        if (e > 0) append(',')
                        val text = runCatching {
                            if (v.spec.isStr) {
                                v.readStr(0, e).let { if (it.length > 24) it.take(24) + "…" else it }
                            } else {
                                v.readInt(0, e).toString()
                            }
                        }.getOrElse { "?" }
                        append(text)
                    }
                }
            }
        }
        return out
    }

    // ------------------------------------------------------------------
    // 调试面：帧栈 / 局部变量只读快照（DEBUG-API v1 第 3、5 项的数据面）
    // ------------------------------------------------------------------

    /**
     * 帧栈的**函数键**快照（最外层在前，`scopeDepth` 同序）。O(depth)，不碰变量表。
     *
     * 只给调试器用：正常执行路径一次都不调，缺省零成本。返回的是新建列表（调用方
     * 可以安全持有），元素是帧上已归一的键（[upperOf] 后的值，`FuncMeta.key` 同口径）。
     */
    fun frameKeys(): List<String> {
        if (frames.isEmpty()) return emptyList()
        val out = ArrayList<String>(frames.size)
        for (f in frames) out += f.funcKey
        return out
    }

    /**
     * 某帧的局部变量**名册页**（DEBUG-API v1 第 5 项）。
     *
     * 收录范围（顺序固定，宿主画变量树靠它稳定）：
     * `LOCAL` / `LOCALS` / `ARG` / `ARGS`（四个内建槽总会列出，未触碰也给出声明长度）→
     * `LOCALF` / `ARGF`（该帧真用过的浮点槽）→ 该函数私有 `#DIM`/`#DIMS`/`#DIMF`
     * （按名字字典序）。
     *
     * **只读**：不 `getOrPut`、不给惰性数组分配内存 —— 未被触碰的局部变量被看一眼之后
     * 仍然是「未触碰」形态（与 [frameSnapshotLines] 的判据同源）。
     * **分页**：`offset`/`limit` 数的是变量条数；`limit` 硬上限 [MAX_LOCAL_PAGE]，
     * 超了返回 [DebugErrorCode.BAD_RANGE]（不静默截断，宿主该知道自己越界了）。
     * 元素值一律不在此返回：大数组走 [localElements] 分页，避免一次深拷贝几万个格子。
     *
     * [generation] = 调用方那次落停的暂停代数（[com.kotera.port.core.debug.PauseState.generation]）。
     * 同一代数、同一帧下标下的多次翻页复用同一份名册（只算一次）；代数变化即重算 ——
     * 名册本身仍不分配、不写任何变量。宿主按单线程调用（VM 已 parked）。
     */
    fun localPage(frameIndex: Int, offset: Int, limit: Int, generation: Long): LocalPage {
        badPage(frameIndex, offset, limit, MAX_LOCAL_PAGE)?.let { return it }
        val all = cachedLocalViews(frameIndex, generation)
        val from = minOf(offset, all.size)
        val to = minOf(from + limit, all.size)
        // 缓存的是名册结构，不缓存「宿主手里的对象」：dims 是可变 IntArray，直接回传缓存
        // 实例会让宿主的一次就地改写污染之后每一页。按页拷贝（条数 ≤ MAX_LOCAL_PAGE）。
        val page = all.subList(from, to).map { LocalVarView(it.name, it.kind, it.dims.copyOf(), it.total) }
        return LocalPage(frameIndex, offset, limit, all.size, page)
    }

    /** 名册缓存键：帧下标 + 暂停代数 + 帧实例（同一停下期间多页只算一次）。 */
    private var rosterGeneration: Long = Long.MIN_VALUE
    private var rosterFrameIndex: Int = -1
    private var rosterFrame: Frame? = null
    private var roster: List<LocalVarView>? = null

    private fun cachedLocalViews(frameIndex: Int, generation: Long): List<LocalVarView> {
        val f = frames[frameIndex]
        val cached = roster
        if (cached != null) {
            val same = rosterGeneration == generation && rosterFrameIndex == frameIndex && rosterFrame === f
            if (same) return cached
        }
        val all = localViewsOf(f)
        roster = all
        rosterFrame = f
        rosterFrameIndex = frameIndex
        rosterGeneration = generation
        return all
    }

    /** 名册页的入参守卫（`null` = 参数与帧下标都合法）。 */
    private fun badPage(frameIndex: Int, offset: Int, limit: Int, cap: Int): LocalPage? = when {
        offset < 0 || limit < 0 || limit > cap ->
            LocalPage(frameIndex, offset, limit, 0, emptyList(), DebugErrorCode.BAD_RANGE)

        frameIndex !in frames.indices ->
            LocalPage(frameIndex, offset, limit, 0, emptyList(), DebugErrorCode.BAD_FRAME)

        else -> null
    }

    /** [localPage] 的完整名册（导出序写死：内建四槽 → 浮点槽 → 私有 `#DIM` 字典序）。 */
    private fun localViewsOf(f: Frame): List<LocalVarView> {
        val all = ArrayList<LocalVarView>(LOCAL_NAME_ORDER.size)
        all += builtinLocalViews(f)
        all += floatLocalViews(f)
        all += privateLocalViews(f)
        return all
    }

    /** 四个内建槽（总会列出：未触碰按声明长度报，不分配）。 */
    private fun builtinLocalViews(f: Frame): List<LocalVarView> {
        val out = ArrayList<LocalVarView>(LOCAL_NAME_ORDER.size)
        for (name in LOCAL_NAME_ORDER) {
            val def = registry.def(name) ?: continue
            val size = f.locals[name]?.size ?: resolveLocalSize(f.funcKey, name, def)
            val kind = if (def.type == VarType.STR) LocalKind.STR else LocalKind.INT
            out += LocalVarView(name, kind, intArrayOf(size), size)
        }
        return out
    }

    /** 该帧真用过的浮点局部（`LOCALF`/`ARGF`；没用过就一条不报）。 */
    private fun floatLocalViews(f: Frame): List<LocalVarView> {
        val floats = f.floatLocals ?: return emptyList()
        val out = ArrayList<LocalVarView>(floatLocalNameOrder.size)
        for (name in floatLocalNameOrder) {
            val fl = floats[name] ?: continue
            out += LocalVarView(fl.name, LocalKind.FLOAT, intArrayOf(fl.size), fl.size)
        }
        return out
    }

    /** 该函数私有的 `#DIM`/`#DIMS`/`#DIMF`（按名字字典序，维度尺寸复制出去）。 */
    private fun privateLocalViews(f: Frame): List<LocalVarView> {
        val priv = privateVars[f.funcKey] ?: return emptyList()
        return priv.values.sortedBy { it.spec.name.uppercase() }.map { v ->
            LocalVarView(v.spec.name, kindOfSpec(v.spec), v.spec.dims.copyOf(), v.spec.totalSize)
        }
    }

    private fun kindOfSpec(spec: DimSpec): LocalKind = when {
        spec.isFloat -> LocalKind.FLOAT
        spec.isStr -> LocalKind.STR
        else -> LocalKind.INT
    }

    /**
     * 某帧某个局部变量的**元素页**（DEBUG-API v1 第 5 项的取值面）。
     *
     * 三个通道按变量类型只填一个：INT → [LocalElemPage.ints]、STR → `strs`（驻留池取回原文）、
     * FLOAT → `floats`。未触碰的数组按「全默认值」读（整数 0 / 空串 / 0.0），**不顺带分配**
     * —— 看一眼不该让一道 `FOR LOCAL` 的计数器变成「已分配」。
     *
     * 上限 [MAX_LOCAL_ELEMS]/页；`offset+limit` 越界按实际尾端截断（[LocalElemPage.total]
     * 永远给全量长度，宿主自己知道还有多少）。
     *
     * 角色维私有变量（`#DIM …, CHARADATA`）返回 [DebugErrorCode.UNSUPPORTED]：本 API 没有
     * 角色号维度，硬拿 charPos=0 读会把「某个角色的值」冒充成「这个变量的值」。
     */
    fun localElements(frameIndex: Int, name: String, offset: Int, limit: Int): LocalElemPage {
        badElem(frameIndex, offset, limit)?.let { return it }
        val f = frames[frameIndex]
        return builtinElems(f, name.uppercase(), offset, limit)
            ?: privateVarPage(f, name, offset, limit)
            ?: badName(offset)
    }

    /** 元素页的入参守卫（`null` = 参数与帧下标都合法）。 */
    private fun badElem(frameIndex: Int, offset: Int, limit: Int): LocalElemPage? = when {
        offset < 0 || limit < 0 || limit > MAX_LOCAL_ELEMS ->
            LocalElemPage(offset, 0, null, null, null, DebugErrorCode.BAD_RANGE)

        frameIndex !in frames.indices ->
            LocalElemPage(offset, 0, null, null, null, DebugErrorCode.BAD_FRAME)

        else -> null
    }

    /** 内建槽（`LOCAL`/`ARG` 走整数、`LOCALS`/`ARGS` 走驻留池）；不是这四个返回 null。 */
    private fun builtinElems(f: Frame, key: String, offset: Int, limit: Int): LocalElemPage? {
        if (key !in LOCAL_NAME_ORDER) return null
        val def = registry.def(key)
        return when {
            def == null -> badName(offset)
            def.type == VarType.STR -> strSlotElems(f, key, def, offset, limit)
            else -> intSlotElems(f, key, def, offset, limit)
        }
    }

    private fun intSlotElems(f: Frame, key: String, def: VarDef, offset: Int, limit: Int): LocalElemPage {
        val lv = f.locals[key]
        val total = lv?.size ?: resolveLocalSize(f.funcKey, key, def)
        val (from, to) = clampRange(offset, limit, total)
        val src = lv?.ints
        return LocalElemPage(offset, total, LongArray(to - from) { src?.get(from + it) ?: 0L }, null, null)
    }

    private fun strSlotElems(f: Frame, key: String, def: VarDef, offset: Int, limit: Int): LocalElemPage {
        val lv = f.locals[key]
        val total = lv?.size ?: resolveLocalSize(f.funcKey, key, def)
        val (from, to) = clampRange(offset, limit, total)
        val src = lv?.strs
        val out = ArrayList<String>(to - from)
        for (i in from until to) out += pool.lookup(src?.get(i) ?: 0)
        return LocalElemPage(offset, total, null, out, null)
    }

    /**
     * 浮点槽与私有变量两个通道的合取：先试 `LOCALF`/`ARGF`（真用过的浮点槽），
     * 再按名字找私有 `#DIM`（大小写不敏感）。
     *
     * 角色维（`CHARADATA`）返回 [DebugErrorCode.UNSUPPORTED]：本 API 没有角色号维度。
     */
    private fun privateVarPage(f: Frame, name: String, offset: Int, limit: Int): LocalElemPage? =
        floatSlotElems(f, name.uppercase(), offset, limit) ?: privateDimElems(f, name, offset, limit)

    private fun privateDimElems(f: Frame, name: String, offset: Int, limit: Int): LocalElemPage? {
        val v = privateVars[f.funcKey]?.values?.firstOrNull { it.spec.name.equals(name, ignoreCase = true) }
            ?: return null
        return when {
            v.spec.isCharaData -> LocalElemPage(
                offset, v.spec.totalSize, null, null, null, DebugErrorCode.UNSUPPORTED,
            )

            v.spec.isFloat -> floatVarElems(v, offset, limit)
            v.spec.isStr -> strVarElems(v, offset, limit)
            else -> intVarElems(v, offset, limit)
        }
    }

    /** `LOCALF`/`ARGF`（真用过的浮点槽）；没用过返回 null，交给私有变量通道再试。 */
    private fun floatSlotElems(f: Frame, key: String, offset: Int, limit: Int): LocalElemPage? {
        val fl = f.floatLocals?.get(key) ?: return null
        val (from, to) = clampRange(offset, limit, fl.size)
        val src = fl.data
        val out = DoubleArray(to - from) { i -> src?.get(from + i) ?: 0.0 }
        return LocalElemPage(offset, fl.size, null, null, out)
    }

    private fun floatVarElems(v: UserVar, offset: Int, limit: Int): LocalElemPage? {
        val fv = v as? FloatUserVar ?: return null
        val total = fv.spec.totalSize
        val (from, to) = clampRange(offset, limit, total)
        return LocalElemPage(offset, total, null, null, DoubleArray(to - from) { fv.readElem(from + it) })
    }

    private fun strVarElems(v: UserVar, offset: Int, limit: Int): LocalElemPage {
        val total = v.spec.totalSize
        val (from, to) = clampRange(offset, limit, total)
        val out = ArrayList<String>(to - from)
        for (i in from until to) out += v.readStr(0, i)
        return LocalElemPage(offset, total, null, out, null)
    }

    private fun intVarElems(v: UserVar, offset: Int, limit: Int): LocalElemPage {
        val total = v.spec.totalSize
        val (from, to) = clampRange(offset, limit, total)
        return LocalElemPage(offset, total, LongArray(to - from) { v.readInt(0, from + it) }, null, null)
    }

    private fun badName(offset: Int): LocalElemPage =
        LocalElemPage(offset, 0, null, null, null, DebugErrorCode.BAD_NAME)

    /** `[offset, offset+limit)` 按 `[0, total)` 夹紧（越界只截断，不抛）。 */
    private fun clampRange(offset: Int, limit: Int, total: Int): Pair<Int, Int> {
        val from = minOf(offset, total)
        return from to minOf(from + limit, total)
    }

    /** 把一帧里已分配的局部数组就地清零（保留实例与长度，与 C# `Array.Clear` 同口径）。 */
    private fun zeroFrameLocals(f: Frame) {
        for (lv in f.locals.values) {
            lv.ints?.fill(0)
            lv.strs?.fill(0)
        }
        // 浮点局部（`LOCALF`/`ARGF`）随同一条 `#LOCALFSIZE`/RESETDATA 面复位；
        // 默认值 0.0 的依据 = fork-src VariableData.cs:668-669（dataFloat 全清 0.0）。
        f.floatLocals?.values?.forEach { it.data?.fill(0.0) }
    }

    /**
     * `enterFunction(resetLocals = true)` 用：只清**当前帧**（刚进入的那一帧）。
     * 新帧刚由零值起步，这里等价空操作；保留给「同帧内重入」的显式调用口径。
     */
    private fun resetLocalsFor(funcKey: String) {
        val f = topFrame() ?: return
        if (f.funcKey != funcKey) return
        zeroFrameLocals(f)
    }

    private fun currentLocal(name: String): Local1D? =
        topFrame()?.locals?.get(name.uppercase())

    /**
     * 当前帧的局部实例（**热路径**）。
     *
     * PERF（2026-10-27）：旧实现每次访问要付**四次哈希查表** —— 这里
     * 名字哈希（函数表 + `[upperName]`）两次，[checkElement] 的局部支再两次。
     * JFR 运行期归因（1863 条 app 叶采样，已按栈滤掉装载期）实测
     * `HashMap.getNode` 14.49% + `hashCode` 11.38% = **25.87%**，其中
     * `localFor` 占 23%、`checkElement` 占 39%。
     *
     * 现在：[VarDef.localSlot] 是稳定小整数，帧侧 [Frame.bySlot] 直接下标取 ⇒
     * **命中路径零哈希**（一次数组读 + 一次引用比较）。未命中才回落 [localForBind]。
     * 引用比较 `v.def === def` 兼作撞号保护（见 [VarDef.localSlot] 的 KDoc）。
     */
    private fun localFor(def: VarDef): Local1D {
        val f = topFrame() ?: throw CodeEE("变量 ${def.name} 只能在函数内使用")
        return localFor(f, def)
    }

    /** 指定帧的局部实例（热路径的同体；REF 绑定用它取调用方帧，见 [frameByKey]）。 */
    private fun localFor(f: Frame, def: VarDef): Local1D {
        if (useLocalSlots) {
            val slot = def.localSlot
            if (slot >= 0) {
                val a = f.bySlot
                if (a != null && slot < a.size) {
                    val v = a[slot]
                    if (v != null && v.def === def) return v
                }
            }
        }
        return localForBind(f, def)
    }

    /**
     * [localFor] 的未命中路径：从 [Frame.locals]（**权威表**）取或建实例，再回填 [Frame.bySlot]。
     *
     * 权威表就是本帧的 [Frame.locals]（每次 CALL 独立一份；原版数组挂在 ExecutionContext 上，
     * spec: 4.981 ExecutionContext.cs:10-15、VariableToken.cs:1694-1728），[Frame.bySlot] 只是
     * 它的密集镜像 —— 元素恒为同一实例，所以「镜像有、权威表没有」这种不一致不可能发生。
     */
    private fun localForBind(f: Frame, def: VarDef): Local1D {
        val key = f.funcKey
        val name = def.upperName
        val v = f.locals.getOrPut(name) {
            Local1D(def, resolveLocalSize(key, name, def))
        }
        if (useLocalSlots) {
            val slot = if (def.localSlot >= 0) def.localSlot else assignLocalSlot(def)
            val a = f.bySlot
            if (a == null || slot >= a.size) {
                val grown = arrayOfNulls<Local1D>(maxOf(slot + 1, LOCAL_SLOT_INITIAL))
                if (a != null) a.copyInto(grown)
                grown[slot] = v
                f.bySlot = grown
            } else {
                a[slot] = v
            }
        }
        return v
    }

    /**
     * 当前帧里某局部变量的**长度**（只读，不建实例）。
     *
     * 与 [localFor] 的区别是**语义**：`GetLength` / `IsArrayRangeValid` / `checkElement`
     * 只问「多长」，未触碰的 LOCAL 不该因为被问了一句就变成「已触碰」——
     * [frameSnapshotLines] 里 `LOCAL=-`（未建）与 `LOCAL[n]=-`（已建但未分配数组）
     * 是两种不同的显示，所以这里**不许**走 `getOrPut`。
     *
     * 因此命中 [Frame.bySlot] 时零哈希；未命中回落 [Frame.locals] 的 `get`（一次哈希，
     * 一次哈希），再不行才现算
     * [resolveLocalSize]（纯算术，无副作用）。
     */
    private fun localSizeOf(f: Frame, def: VarDef): Int {
        if (useLocalSlots) {
            val slot = def.localSlot
            if (slot >= 0) {
                val a = f.bySlot
                if (a != null && slot < a.size) {
                    val v = a[slot]
                    if (v != null && v.def === def) return v.size
                }
            }
        }
        val key = def.upperName
        return f.locals[key]?.size ?: resolveLocalSize(f.funcKey, key, def)
    }

    /**
     * 按函数键找**在栈上最内层**的那一帧（调用方帧）。
     *
     * 局部数组按帧独立（原版挂在 ExecutionContext 上，每次 CALL 新建一份），所以 REF
     * 绑定不能按函数共享查表。REF 源在进帧前解析（见 `ProcessRuntime.onFunctionEnter`），
     * 此时栈顶就是调用方；同一函数递归时「最内层同键帧」也正是这层调用方。
     * 返回 null = 没有该函数的在栈帧（根级/调用方未知）⇒ 局部 REF 不解析。
     */
    private fun frameByKey(functionKey: String?): Frame? {
        if (functionKey == null) return null
        val key = upperOf(functionKey)
        for (i in frames.size - 1 downTo 0) {
            val f = frames[i]
            if (f.funcKey == key) return f
        }
        return null
    }

    /**
     * 局部变量尺寸：函数声明里给了长度且更大时用它，否则用默认值
     * （ARG/ARGS 取 max(声明, 默认)，LOCAL/LOCALS 声明优先）。spec: VariableLocal.cs:40-90
     */
    private fun resolveLocalSize(funcKey: String, name: String, def: VarDef): Int {
        val len = localLengths[funcKey]
        val declared = when (name) {
            "LOCAL" -> len?.local ?: 0
            "LOCALS" -> len?.locals ?: 0
            "ARG" -> len?.arg ?: 0
            "ARGS" -> len?.args ?: 0
            else -> 0
        }
        val defSize = def.dims[0]
        return when (name) {
            "ARG", "ARGS" -> if (declared > defSize) declared else defSize
            else -> if (declared > 0) declared else defSize
        }
    }

    /**
     * LOCAL/ARG 的读入口：**下标先按 Long 比较长度、再截断**。
     *
     * 原版 `LocalVariableToken.CheckElement` 用 `arguments[0] < 0 || arguments[0] >= size`
     * 判越界（spec: LocalVariableToken.cs:39-45，arguments 是 long），随后才取元素。
     * 旧实现先 `index.toInt()` 再判：`LOCAL[2^32]` 截断成 0，会静默读写 0 号元素。
     */
    private fun localInt(def: VarDef, index: Long): Long {
        val lv = localFor(def)
        // spec: LocalVariableToken.cs:39-45 —— 先用 long 与长度比较再转 Int；
        // 先 toInt 会把 2^32 回绕成 0 静默读写第 0 个元素。
        if (index < 0 || index >= lv.size) {
            throw oorVarArg(def.name, 1, index)
        }
        val i = index.toInt()
        val arr = lv.ints ?: LongArray(lv.size).also { lv.ints = it }
        return arr[index.toInt()]
    }

    /** 同 [localInt]：Long 比较后再落 Int 下标。 */
    private fun setLocalInt(def: VarDef, index: Long, value: Long) {
        val lv = localFor(def)
        if (index < 0 || index >= lv.size) {
            throw oorVarArg(def.name, 1, index)
        }
        val arr = lv.ints ?: LongArray(lv.size).also { lv.ints = it }
        arr[index.toInt()] = value
    }

    /** 同 [localInt]。 */
    private fun localStr(def: VarDef, index: Long): String {
        val lv = localFor(def)
        if (index < 0 || index >= lv.size) {
            throw oorVarArg(def.name, 1, index)
        }
        val arr = lv.strs ?: IntArray(lv.size).also { lv.strs = it }
        return pool.lookup(arr[index.toInt()])
    }

    /** 同 [localInt]。 */
    private fun setLocalStr(def: VarDef, index: Long, id: Int) {
        val lv = localFor(def)
        if (index < 0 || index >= lv.size) {
            throw oorVarArg(def.name, 1, index)
        }
        val arr = lv.strs ?: IntArray(lv.size).also { lv.strs = it }
        arr[index.toInt()] = id
    }

    // ==================================================================
    // 伪变量
    // ==================================================================

    private fun pseudoInt(def: VarDef, indices: LongArray): Long = when (def.pseudo) {
        PseudoKind.RAND -> random(indices)
        PseudoKind.CHARANUM -> characters.count.toLong()
        PseudoKind.LASTLOAD_VERSION -> lastLoadVersion
        PseudoKind.LASTLOAD_NO -> lastLoadNo
        PseudoKind.LINECOUNT -> lineCountSource?.invoke() ?: lineCount
        PseudoKind.ISTIMEOUT -> if (isTimeout) 1L else 0L
        PseudoKind.INT_MAX -> Long.MAX_VALUE
        PseudoKind.INT_MIN -> Long.MIN_VALUE
        PseudoKind.GAMEBASE_INT -> gameBaseInt(def.name)
        PseudoKind.DEBUG_LINE -> if (config.debugMode) debugLine else 0L
        else -> throw CodeEE("变量 ${def.name} 不是整数变量")
    }

    private fun pseudoStr(def: VarDef): String = when (def.pseudo) {
        PseudoKind.LASTLOAD_TEXT -> lastLoadText
        PseudoKind.EMUERA_VERSION -> "1.824.0.0" // spec: VariableData.cs:1127,3164
        PseudoKind.WINDOW_TITLE -> windowTitle
        PseudoKind.MONEYLABEL -> moneyLabel
        PseudoKind.DRAWLINESTR -> drawLineStr
        PseudoKind.GAMEBASE_STR -> gameBaseStr(def.name)
        PseudoKind.DEBUG_FILE -> if (config.debugMode) debugFile else ""
        PseudoKind.DEBUG_FUNCTION -> if (config.debugMode) debugFunction else ""
        else -> throw CodeEE("变量 ${def.name} 不是字符串变量")
    }

    private fun setPseudo(def: VarDef, value: Long) {
        if (def.pseudo != PseudoKind.WINDOW_TITLE) throw CodeEE("变量 ${def.name} 不能赋值")
        throw CodeEE("变量 ${def.name} 不是整数变量")
    }

    private fun setPseudoStr(def: VarDef, value: String) {
        if (def.pseudo != PseudoKind.WINDOW_TITLE) throw CodeEE("变量 ${def.name} 不能赋值")
        windowTitle = value
    }

    private fun gameBaseInt(name: String): Long = when (name.uppercase()) {
        "GAMEBASE_GAMECODE" -> registry.gameBase.gameCode
        "GAMEBASE_VERSION" -> registry.gameBase.version
        "GAMEBASE_ALLOWVERSION" -> registry.gameBase.allowVersion
        "GAMEBASE_DEFAULTCHARA" -> registry.gameBase.defaultChara
        "GAMEBASE_NOITEM" -> registry.gameBase.noItem
        else -> throw CodeEE("未知的 GAMEBASE 常量 $name")
    }

    private fun gameBaseStr(name: String): String = when (name.uppercase()) {
        "GAMEBASE_AUTHOR", "GAMEBASE_AUTHER" -> registry.gameBase.author
        "GAMEBASE_INFO" -> registry.gameBase.info
        "GAMEBASE_YEAR" -> registry.gameBase.year
        "GAMEBASE_TITLE" -> registry.gameBase.title
        "GAMEBASE_URL" -> registry.gameBase.url
        "GAMEBASE_VERSIONNAME" -> registry.gameBase.versionName
        else -> throw CodeEE("未知的 GAMEBASE 常量 $name")
    }

    /**
     * RAND 伪变量。
     *
     * 4.981 `VariableToken.cs:1413-1436` 的 `RandToken`（12.2.0，见 `CHANGELOG.md:105-112`）
     * 已把 1.824 `VariableData.cs:846-851` 的 `num <= 0 → throw RandArgIsNegative`
     * 改成「钳制返回 0 + 首次 PrintError」。真机上报的 `RAND不能指定0以下的值(0)`
     * 就是移植侧仍停在 1.824 语义、把本不该中断的脚本打断了。
     *
     * `CompatiRandToken`（`VariableToken.cs:1438+`）是另一条归一化通道，1.824 起就不抛，
     * 上面的 `config.compatiRand` 分支原样保留、不在本轮改动范围。
     */
    private fun random(indices: LongArray): Long {
        if (indices.size != 1) throw CodeEE("RAND 需要 1 个参数")
        val rng = randProvider ?: throw CodeEE("RAND 需要注入 RandProvider（M2 第二批接 SFMT19937）")
        if (config.compatiRand) {
            val n = indices[0]
            if (n == 0L) return 0L
            val bound = if (n < 0) -n else n
            return rng.next(32768L) % bound
        }
        val bound = indices[0]
        if (bound <= 0L) {
            // 与 RandToken 同序：先判非法、直接 return 0，不调 GetNextRand（不消耗 RNG）。
            // clampedWarned 在 4.981 是 RandToken 类的 private static；这里按会话槽分桶，
            // 与 RandMethod 那一支互不共用（4.981 也是各自一份 static）。
            val message = randTokenClampMessage(bound)
            aux.clampWarnings().once(RAND_TOKEN_CLAMP_KIND, message)
                ?.let { systemLineSink?.invoke(it) }
            return 0L
        }
        return rng.next(bound)
    }

    // ==================================================================
    // 下标检查 / 索引
    // ==================================================================

    /**
     * 系统变量的下标校验（冷路径入口：批量/区间赋值）。
     *
     * 热路径（[readIntEntry] 一族）直接调 [checkFlat]，一次遍历完成「校验 + 压平」；
     * 本函数只留作「只要校验副作用」的调用点，数组部分**委托同一个** [checkFlat]
     * —— 两条路径共用一份文案与判定，不可能分叉。
     *
     * 局部变量（`L_INT`/`L_STR`）保留原分支：长度由函数声明决定（可能大于默认 1000），
     * 且 [localInt] 族自带 Long 口径的越界检查，热路径另有分流（见 [readIntEntry]）。
     */
    private fun checkElement(def: VarDef, indices: LongArray) {
        if (def.storage == Storage.L_INT || def.storage == Storage.L_STR) {
            if (def.isForbid) throw CodeEE("变量 ${def.name} 的尺寸为 0（IsForbid），不可使用")
            if (indices.size != def.argCount) {
                throw CodeEE("变量 ${def.name} 需要 ${def.argCount} 个下标（实际 ${indices.size}）")
            }
            // 局部变量的长度由函数声明决定（可能大于默认 1000），在实际数组中检查。
            // 判定必须留在 Long 域（spec: LocalVariableToken.cs:39-45 —— arguments[0] 直接与 int size 比），
            // 先 toInt 会把 LOCAL:2^32+5 截成 LOCAL:5 静默别名。
            if (indices.size != 1) throw CodeEE("变量 ${def.name} 需要 1 个下标")
            val f = topFrame()
            if (f != null) {
                val len = localSizeOf(f, def)
                val x = indices[0]
                if (x < 0 || x >= len) {
                    throw oorVarArg(def.name, 1, x)
                }
            }
            return
        }
        checkFlat(def, indices)
    }

    /**
     * 系统数组的「一遍遍历」校验 + 压平（T2-62）：返回元素下标。
     *
     * ## 为什么合并
     *
     * 旧实现是 `checkElement`（逐维校验）+ `flat`（再遍历一遍压平）两遍走同一份 `dims`，
     * 角色变量还被 `checkElement` 与 `checkUserElementImpl` 各查一次位置、`argCount` 查两次。
     * JFR（T2-61 之后的 `t62-base.jfr`，2190 条应用采样）实测这条链合计 **10.5%** 自耗时：
     * `flat` 3.1% + `checkUserElement` 2.6% + `VarDef.isForbid` 1.8% +
     * `checkUserElementImpl` 1.7% + `checkElement` 1.3%（另有 `readIntEntry`/`readIntH` 的
     * 分派成本 4.3%，不在本项范围）。合并后每次访问只遍历一遍 dims、只判一次前置条件。
     *
     * ## 红线：文案与触发条件逐字不变
     *
     * 每个 `throw` 的字符串与旧实现逐字相同，且**第一次越界的那句**仍是同一句
     * （判定顺序 = 旧 `checkElement` 的顺序：isForbid → argCount → 角色位置 → 逐维）。
     * 旧 `checkUserElementImpl` 里第二次角色位置检查与第二次 argCount 检查在旧路径上
     * 也必然通过（同一份 indices、两步之间无副作用），删掉不改变可观测行为。
     *
     * 只服务**非局部变量**（`L_INT`/`L_STR` 由 [checkElement] 的原分支处理）。
     *
     * D-2 起返回 [packSlot] 形态（角色位高 32 位 + 元素下标低 32 位），角色位经
     * [resolveCharaPos] 翻译（无 resolver = 原值直通，golden 零变化）；非角色变量
     * 高 32 位恒 0。调用方解包后用翻译值访问存储——`indices[0]` 原值在虚拟 NO 域
     * 不再是合法行号，禁止再直接使用。
     */
    private fun checkFlat(def: VarDef, indices: LongArray): Long {
        if (def.isForbid) throw CodeEE("变量 ${def.name} 的尺寸为 0（IsForbid），不可使用")
        if (indices.size != def.argCount) {
            throw CodeEE("变量 ${def.name} 需要 ${def.argCount} 个下标（实际 ${indices.size}）")
        }
        val dims = def.dims
        if (def.isCharacterData) {
            // D-2：角色位唯一翻译入口（§16.4）。OOR 时 resolveCharaPos 返回**原值**，
            // 下面的既有判定与文案（第 3 实参 = 脚本看到的原始下标）零改动。
            val pos = resolveCharaPos(indices[0])
            if (pos < 0 || pos >= characters.count) {
                throw oorCharaVarArg(def.name, 1, pos)
            }
            if (dims.isEmpty()) return packSlot(pos.toInt(), 0)
            // PERF：角色 1 维（CFLAG/CSLOT 一类）是环体里的主形态，绕开循环与乘法。
            if (dims.size == 1) {
                val v = indices[1]
                val n = dims[0]
                if (v < 0 || v >= n) {
                    throw oorCharaVarArg(def.name, 2, v)
                }
                return packSlot(pos.toInt(), v.toInt())
            }
            var elem = 0
            var d = 0
            while (d < dims.size) {
                val v = indices[d + 1]
                val n = dims[d]
                if (v < 0 || v >= n) {
                    throw oorCharaVarArg(def.name, d + 2, v)
                }
                elem = elem * n + v.toInt()
                d++
            }
            return packSlot(pos.toInt(), elem)
        }
        if (dims.isEmpty()) {
            if (indices.isNotEmpty()) throw zeroDVarHasArg(def.name)
            return 0L
        }
        // PERF：非角色 1 维（A..Z / FLAG 一类）同样绕开循环；elem = 0*n + v = v。
        if (dims.size == 1) {
            val v = indices[0]
            val n = dims[0]
            if (v < 0 || v >= n) {
                throw oorVarArg(def.name, 1, v)
            }
            return v
        }
        var elem = 0
        var d = 0
        while (d < dims.size) {
            val v = indices[d]
            val n = dims[d]
            if (v < 0 || v >= n) {
                throw oorVarArg(def.name, d + 1, v)
            }
            elem = elem * n + v.toInt()
            d++
        }
        return elem.toLong()
    }

    /**
     * 角色位的**唯一翻译入口**（D-2/§16.4）：`resolver == null`（无 Mod）或注册表空时
     * 逐位旁路——原值直通，热路径只多一次 null 比较。
     *
     * 关键形态：resolver 返回 `OOR`（未投射/未分配/负数/超 Int 域）时**返回原值而非
     * 哨兵**——翻译后的值要么是合法行号（`0 until characters.count` 内，resolver 自身
     * 已判 `row in 0 until charaNum`），要么是原始越界值；调用点既有的
     * `pos < 0 || pos >= characters.count` 判定与 `oorCharaVarArg` 抛点因此**零改动**，
     * 且报错文案的第 3 实参显示的是脚本看到的原值（如未投射的虚拟 NO 10005），
     * 不是翻译后的 -1——官方 `OoRCharaVarArg` 的 {2} 必须是原值
     * （spec: CharaVariableToken.cs:56-70 的 `arguments[0].ToString()`）。
     */
    private fun resolveCharaPos(raw: Long): Long {
        val resolver = charaIndexResolver ?: return raw
        val row = resolver.resolve(raw, characters.count)
        return if (row == VirtualCharaIndexResolver.OOR) raw else row.toLong()
    }

    /**
     * 引用变量的元素下标（压平后）。
     *
     * - 1D：目标数组本身就是行主序压平的一维，下标原样使用
     *   （spec: VariableData.cs:2325-2341 `((long[])array)[arguments[0]]`）；
     *   比较用 Long（目标长度是 Int，`2^32` 之类不能先 toInt 再判）。
     * - 2D/3D：原版按各维取元素（spec: :2389-2417 / :2458-2488 的 `array[i, j]` /
     *   `array[i, j, k]`），`CheckElement` 逐维问 `array.GetLength(d)`
     *   （spec: ReferenceToken.cs:58-76）。本移植的目标是行主序压平的一维数组，
     *   各维长度由绑定点随目标写入 [RefUserVar.targetDims]（见 bindRef/bindInt/bindStr），
     *   这里逐维校验后按同一行主序公式压平，与全局多维数组的 [flat] 同口径。
     * - 没有形状（`targetDims == null`，只有手工 `bindInt(array)` 的老调用点会这样）：
     *   1D 行为不变；多维只有「所有下标为 0」（行主序压平恒为 0 号元素）可证明正确，
     *   其余一律抛 CodeEE —— 宁可报错，也不许静默落到错误元素。
     */
    private fun refElem(ref: RefUserVar, indices: LongArray): Int {
        val len = ref.boundLength()
            ?: throw emptyRefVar(ref.def.name)
        val rank = ref.spec.dims.size
        if (rank <= 0) throw CodeEE("引用变量 ${ref.def.name} 的下标个数非法（$rank）")
        if (indices.size != rank) {
            throw CodeEE("引用变量 ${ref.def.name} 需要 $rank 个下标（实际 ${indices.size}）")
        }
        val dims = ref.targetDims
        if (dims == null || dims.size != rank) {
            if (rank == 1) {
                val i = indices[0]
                if (i < 0 || i >= len) {
                    throw oorVarArg(ref.def.name, 1, i)
                }
                return i.toInt()
            }
            if (indices.all { it == 0L }) {
                if (len <= 0) throw oorVarArg(ref.def.name, 1, 0)
                return 0
            }
            throw CodeEE(
                "引用变量 ${ref.def.name} 是多维引用变量（$rank 维），目标各维长度未随绑定记录，" +
                    "无法校验/压平下标 ${indices.joinToString(",")}（TODO(verify)，禁止静默写错）",
            )
        }
        // spec: ReferenceToken.cs:58-76 —— 逐维 `arguments[d] < 0 || >= array.GetLength(d)`，
        // 报错文案按维号（1 起）走官方 `Error.OoRVarArg`（原版实参就是变量名 + 字面量维号 + 下标）。
        // 下标比较用 Long（目标维度是 Int，先 toInt 会截断）。
        var idx = 0
        for (d in dims.indices) {
            val v = indices[d]
            if (v < 0 || v >= dims[d]) {
                throw oorVarArg(ref.def.name, d + 1, v)
            }
            idx = idx * dims[d] + v.toInt()
        }
        return idx
    }

    /**
     * 用户变量的「一遍遍历」校验 + 落点（T2-62）：返回 `(charPos << 32) | elem`。
     *
     * 旧实现 `checkUserElement`（校验）+ `userSlot`（落点）各判一次 `is RefUserVar`，
     * 非 REF 又各遍历一遍 `dims`（校验一遍、`flat` 再一遍）；REF 的 `refElem` 也被算两次
     * （校验一次丢弃结果、落点一次）。本函数只判一次、只遍历一次、`refElem` 只算一次。
     *
     * ## 红线：文案与触发条件逐字不变
     *
     * 每个 `throw` 的字符串与旧 `checkUserElementImpl` 逐字相同，判定顺序也相同
     * （dims 空 → argCount → 角色位置 → 逐维）。`RefUserVar` 一条仍走 [refElem]：
     * 未绑定抛 `EmptyRefVar`、已绑定逐维校验目标长度（spec: ReferenceToken.cs:58-76，
     * 下标比较用 Long，先 toInt 会让 2^32 回绕成 0）。
     *
     * 注意：本函数**不做** `isForbid` 检查 —— 用户变量的声明期尺寸守卫在
     * [checkUserVarShape]（只查乘积溢出），旧路径同样不查，保持一致。
     */
    private fun checkAndSlot(v: UserVar, indices: LongArray): Long {
        if (v is RefUserVar) return packSlot(0, refElem(v, indices))
        val def = v.def
        val dims = def.dims
        if (dims.isEmpty()) {
            if (def.isCharacterData) {
                if (indices.size != 1) throw CodeEE("变量 ${def.name} 需要 1 个下标（角色位置）")
                // D-2：角色位唯一翻译入口（§16.4）；OOR 时原值穿透，判定与文案零改动。
                val pos = resolveCharaPos(indices[0])
                if (pos < 0 || pos >= characters.count) {
                    throw oorCharaVarArg(def.name, 1, pos)
                }
                return packSlot(pos.toInt(), 0)
            }
            if (indices.isNotEmpty()) throw zeroDVarHasArg(def.name)
            return packSlot(0, 0)
        }
        if (indices.size != def.argCount) {
            throw CodeEE("变量 ${def.name} 需要 ${def.argCount} 个下标（实际 ${indices.size}）")
        }
        var off = 0
        var pos = 0
        if (def.isCharacterData) {
            // D-2：同上（§16.4），OOR 原值穿透。
            val p = resolveCharaPos(indices[0])
            if (p < 0 || p >= characters.count) {
                throw oorCharaVarArg(def.name, 1, p)
            }
            pos = p.toInt()
            off = 1
        }
        var elem = 0
        var d = 0
        while (d < dims.size) {
            val x = indices[d + off]
            val n = dims[d]
            if (x < 0 || x >= n) {
                // 角色变量的第 1 个实参是角色位，故逐维文案的序号要连着角色位往后数
                // （spec: CharaVariableToken.cs:60-68 喂的是 "2"/"3"）。
                if (off == 1) throw oorCharaVarArg(def.name, d + 2, x) else throw oorVarArg(def.name, d + 1, x)
            }
            elem = elem * n + x.toInt()
            d++
        }
        return packSlot(pos, elem)
    }

    private fun packSlot(charPos: Int, elem: Int): Long =
        (charPos.toLong() shl 32) or (elem.toLong() and 0xFFFF_FFFFL)

    // ==================================================================
    // 默认值 / 重置
    // ==================================================================

    /**
     * 系统数组与伪变量的默认值（原版 `SetDefaultValue`）。
     * spec: VariableData.cs:3385-3514 —— 只复位系统数组/伪变量，用户 #DIM 不在其中
     * （见 [resetLocalValues] 的 KDoc）。
     */
    fun resetValues() {
        // 稀疏 1 维背板的越界覆盖层也是「系统数组状态」的一部分：新局/复位后必须清空，
        // 否则上一局 `ITEM:-1` 里写过的值会穿越到下一局（PC 的 SparseArray 随池重建）。
        sparseIntOverflow.clear()
        sparseStrOverflow.clear()
        val globalIndex = VariableCode.lowIndex(VariableCode.GLOBAL_VAR)
        val priceIndex = VariableCode.lowIndex(VariableCode.ITEMPRICE)
        for (i in gInt1.indices) {
            // GLOBAL(63) 不在 SetDefaultValue 的清理范围内（spec: VariableData.cs:3398-3399）
            if (i == globalIndex) continue
            // 惰性列（mem6）：null = 从没写过 = 已经全是 0，**不**为「清零」而分配；
            // 已分配的列必须原地 fill —— REF 绑的是同一个数组对象（ReferenceToken.cs:125-128），
            // 换对象会让已绑定的 REF 看不见这次复位（那是行为改动）。
            gInt1[i]?.fill(0)
        }
        // ITEMPRICE 复制常量表。spec: VariableData.cs:3395-3397
        val price = intCol1(priceIndex)
        itemPriceSource.copyInto(price, 0, 0, minOf(price.size, itemPriceSource.size))

        for (i in gInt2.indices) gInt2[i]?.fill(0)
        for (i in gInt3.indices) gInt3[i]?.fill(0)

        for (i in gStr1.indices) {
            if (i == VariableCode.lowIndex(VariableCode.GLOBALS_VAR)) continue // GLOBALS 不清
            gStr1[i].fill(0)
        }
        gStr0[0] = 0

        // 浮点标量列（fork-src `dataFloat`）在原版 `SetDefaultValue` 里是**整列清 0.0**
        // （fork-src VariableData.cs:668-669，且只清 dataFloat、不清 dataFloatArray/2D/3D）。
        // 移植侧该列只有 `RESULTF` 一个可达槽 ⇒ 原地 fill，不换数组对象（与整数列同一红线：
        // 外部若持有别名必须看得见这次复位）。
        floatScalars.fill(0.0)

        // STR 用 STR.CSV 的名字表填充以兼容旧脚本。spec: VariableData.cs:3414-3416
        val strCol = gStr1[VariableCode.lowIndex(VariableCode.STR)]
        val csvStr = registry.csvTables[10]
        for (i in 0 until minOf(strCol.size, csvStr.size)) {
            val name = csvStr[i]
            if (name.isNotEmpty()) strCol[i] = pool.intern(name)
        }

        // PALAMLV / EXPLV。spec: VariableData.cs:3485-3490
        val palamLv = intCol1(VariableCode.lowIndex(VariableCode.PALAMLV))
        config.palamLvDef.copyInto(palamLv, 0, 0, minOf(palamLv.size, config.palamLvDef.size))
        val expLv = intCol1(VariableCode.lowIndex(VariableCode.EXPLV))
        config.expLvDef.copyInto(expLv, 0, 0, minOf(expLv.size, config.expLvDef.size))
        // ASSI[0] = -1, TARGET[0] = 1, PBAND[0] = 4, EJAC[0] = 10000
        // VariableSize.CSV 把 CanForbid 数组禁用成 0 长度时，C# 先判 Length != 0 再写
        // （spec: VariableData.cs:3491-3510）；直接 [0]= 会在 boot 期 ArrayIndexOutOfBounds。
        val assi = intCol1(VariableCode.lowIndex(VariableCode.ASSI))
        if (assi.isNotEmpty()) assi[0] = -1L
        val target = intCol1(VariableCode.lowIndex(VariableCode.TARGET))
        if (target.isNotEmpty()) target[0] = 1L
        val pband = intCol1(VariableCode.lowIndex(VariableCode.PBAND))
        if (pband.isNotEmpty()) pband[0] = config.pbandDef
        val ejac = intCol1(VariableCode.lowIndex(VariableCode.EJAC))
        if (ejac.isNotEmpty()) ejac[0] = 10000L

        lastLoadVersion = -1L
        lastLoadNo = -1L
        lastLoadText = ""
        // 注意：原版 SetDefaultValue 只复位系统数组与伪变量，**不碰用户 #DIM**
        // （spec: VariableData.cs:3385-3514）；用户静态变量由 SetDefaultLocalValue 负责
        // （:3365-3375），全局用户变量由 SetDefaultGlobalValue 负责（:3347-3363）。
    }

    /**
     * RESETGLOBAL 的第三步：`SetDefaultGlobalValue()`。
     *
     * spec: VariableData.cs:3347-3363 —— 三件事，且**只**这三件事：
     * ① `dataIntegerArray[63]`（下标 63 那一列 = GLOBAL 整表，长度按 VariableSize）全部置 0
     * （:3349-3354）；
     * ② `dataStringArray[5]`（下标 5 那一列 = GLOBALS）全部置 **null**，不是空串
     * （:3355-3358，:3357）；
     * ③ `userDefinedGlobalVarList` 逐个 `SetDefault()`（:3359-3362）。
     *
     * ②的 null 口径：本工程全局字符串槽是 `StringTable` 下标（IntArray），
     * 下标 0 出厂即空串（StringTable.kt:19-22），移植侧**没有**「null 与空串」的可观测
     * 区分（`ISINITIALNULLSTR` 一类判空语义在本仓不存在）。故这里以 fill(0) 落地，
     * 与 [resetValues] 复位其余全局字符串列的写法同源。TODO(verify)：若将来要复刻
     * null/空串二分，需要先给 StringTable 加一个「未赋值」哨兵，属跨层接线。
     *
     * ③的 `SetDefault()` 是「回到 `#DIM`/`DEFAULT` 声明的初值」而**不是归零**：
     * 整数列 `StaticInt1DVariableToken.SetDefault`（:1323-1332）先清零再回填 `defArray`
     * （`defArray = data.DefaultInt`，构造 :1303-1309）；字符串列
     * `StaticStr1DVariableToken.SetDefault`（:1595-1606）在 `defArray` 非空时**只**回填
     * `defArray` 那一段、其后的元素保持原值（与整数列不对称，官方怪癖照抄，ADR-005）。
     * 两族口径移植侧已落在 `UserVar.setDefault`（UserVariables.kt:1216-1220、
     * :1248-1259），本函数只负责选对复位集。
     *
     * 复位集边界（原版 `userDefinedGlobalVarList` 的入表面 = `CreateUserDefVariable`，
     * :3246-3268 ⇒ 只有 `#DIM GLOBAL`；`CreateSaveVariable`（:3276-3290）与
     * `CreatePrivateVariable`（:3292-3345）进的是 `userDefinedGlobalSaveVarList` /
     * `userDefinedStaticVarList`，**不**由本函数复位）：
     * 移植侧同名集合是 [globalUserVars]（`declareUserVar` 里按 `spec.isGlobal` 入表），
     * 逐元素 `setDefault()`。`#DIM GLOBAL SAVEDATA` 也在复位集里：装载期**所有**非
     * CHARADATA 的 `#DIM` 一律只走 `CreateUserDefVariable`
     * （spec: ErhLoader.cs:261-267 是唯一调用点，`!CharaData` 分支），故经 :3265-3268
     * 进 `userDefinedGlobalVarList`；SAVEGLOBAL 侧也是遍历同一份表再按 `IsSavedata`
     * 过滤（:3971-3974），两侧同源。
     *
     * 与 [resetValues]（RESETDATA 的系统数组面）互不重叠：那边显式**跳过** GLOBAL
     * 与 GLOBALS（:3398-3399、:3417-3418），本函数只碰这两列 + GLOBAL 用户变量。
     * 两者都不碰角色表、局部变量、STATIC 用户变量。
     */
    fun resetGlobalValues() {
        // 惰性列：null 已经是「全 0」，不为清零而分配；在场则原地 fill（REF 别名同 [resetValues]）。
        gInt1[VariableCode.lowIndex(VariableCode.GLOBAL_VAR)]?.fill(0)
        gStr1[VariableCode.lowIndex(VariableCode.GLOBALS_VAR)].fill(0)
        // CHARADATA 用户变量不入 `userDefinedGlobalVarList`（原版另走
        // `CreateUserDefCharaVariable`，只进 `UserDefinedCharaVarList`，
        // VariableData.cs:3220-3244）⇒ 复位时按 isCharacterData 排除。
        for (v in globalUserVars.values) {
            if (!v.def.isCharacterData) v.setDefault()
        }
    }

    /**
     * 函数局部 + 静态用户变量复位（RESETDATA 的一部分）。
     *
     * spec: VariableData.cs:3365-3375 —— `localvarTokenDic` 的全部函数局部实例
     * + `userDefinedStaticVarList`（= 函数内 STATIC 与**非 GLOBAL** 的全局静态 #DIM；
     * 进表见 :3270-3272 与 :3342）。CHARADATA 用户变量不在任何一份表里
     * （:3220-3244 只进 UserDefinedCharaVarList），GLOBAL 用户变量进的是
     * `userDefinedGlobalVarList`（:3265-3268），都不由本方法复位。
     */
    fun resetLocalValues() {
        // 每个函数的局部 token 只有一份，`SetDefault()` 调 `GetArrayLocal()`
        // （VariableToken.cs:1694-1728、:1737-1742）：当前 ctx 与 token 的 subID 同名时
        // 清当前帧；否则 `FindContextByLabel(subID)`（Process.State.cs:119-131，按栈顶到栈底
        // 逐层找第一帧）清**栈上最内层**的那个同名帧。因此同函数递归时只清最内层帧，
        // 外层同名帧保留原值；数组对象与长度保留（REF 别名不断）。
        val cleared = HashSet<String>()
        for (i in frames.size - 1 downTo 0) {
            val f = frames[i]
            if (cleared.add(f.funcKey)) zeroFrameLocals(f)
        }
        for (v in userVars.values) {
            if (v.spec.isStatic && !v.spec.isConst && !v.spec.isGlobal && !v.def.isCharacterData) {
                v.setDefault()
            }
        }
        for (map in privateVars.values) {
            for (v in map.values) if (v.spec.isStatic && !v.spec.isConst) v.setDefault()
        }
    }

    /** 丢弃所有局部变量实例（换文件时）。spec: VariableData.cs:3377-3383 */
    fun clearLocalValues() {
        // 丢掉所有活帧的局部实例：下一次访问按 localLengths 重建一份零值数组（与
        // VariableLocal.Clear → localVarTokens.Clear 后 GetArrayLocal 走 Fallback/新建同向）。
        // 正在执行的帧对象本身不弹出（调用栈不变）；只清它的局部表/镜像/浮点表。
        for (f in frames) {
            f.locals.clear()
            f.bySlot = null
            f.floatLocals = null
        }
    }

    /**
     * RESETDATA：局部 + 全局 + 清空角色 + 串表压实。spec: VariableEvaluator.cs:1336-1346
     *
     * 前三步是原版逐句的移植；第四步 [compactStringPool] 是本层存储形态带来的**额外**一步，
     * 它对脚本层零可观测差异（理由与不变式见那里的 KDoc），对应原版「角色 Dispose +
     * 各串列清空后，被清空的 `string` 引用自然归还 GC」这一半 —— 本层槽里是池下标，
     * 清空不会让串变便宜，必须显式收池才拿得到同一份内存。
     */
    fun resetData() {
        resetLocalValues()
        resetValues()
        deleteAllCharacters()
        compactStringPool()
    }

    /**
     * [compactStringPool] 的一个载体：[ids] 的 `[from, until)` 区间里存的是 [StringTable] 下标。
     * 区间化只为了角色表那种「数组比可达行数大」的列（复位后 `count = 0` ⇒ 整列不可达）。
     */
    private class StrIdRange(val ids: IntArray, val from: Int, val until: Int)

    /**
     * 复位链的串表半边：收集「复位后仍然可达的池下标」→ 压实 [pool] → **就地**改写这些载体。
     *
     * ## 为什么只能这么做（清池 [StringTable.clear] 为什么进不了复位链）
     * 原版 `VariableData.SetDefaultValue` 对字符串列 `case 5: continue;`（**GLOBALS 跨复位存活**，
     * spec: `reference/emuera-cs/MinorShift.Emuera.GameData.Variable/VariableData.cs:3417-3418`，
     * 移植侧 [resetValues] 的同名 `continue`），且 `ResetData` 不调 `SetDefaultGlobalValue`
     * （spec: `VariableEvaluator.cs:1336-1346` 只有 LocalValue/DefaultValue/DelAllCharacter 三句 ⇒
     * 移植侧 [resetData] 也不调 [resetGlobalValues]）；用户 `GLOBAL` 与非 static 私有串变量同样
     * 不在复位表里（spec: `VariableData.cs:3365-3375`，见 [resetLocalValues] 的 KDoc）。
     * 原版这些槽持有的是 `string` 引用，怎么清别的表都不影响它们；本层槽里是 **Int 下标**，
     * 直接清池会把它们打成悬空（`lookup` 抛 CodeEE）或错别名（同下标指向另一条串，静默读错）。
     * 所以这条路只能是「按存活集重建 + 就地改写」，语义逐字不变。
     *
     * ## 持有者清单（[strIdCarriers] 的枚举面；逐条都在复位后仍可达）
     *
     * 其中 CHARADATA 串列随 `deleteAllCharacters` → `CharacterTable.clear` 全量清空（`count` 打到 0 ⇒ 可达行数为 0），
     * C# 侧对应 `VariableEvaluator.cs:1275-1285`（Dispose 归还）与 `CharacterData.cs:756-770`。
     *
     * | 载体 | 复位后是否存活 | 出处 |
     * |---|---|---|
     * | 系统 1 维串列 `gStr1[*]`（含 GLOBALS(5) / STR / RESULTS…） | GLOBALS **存活**（[resetValues] 跳过），其余被 `fill(0)` ⇒ 只剩 0 | 本文件 :2831-2834；spec: VariableData.cs:3417-3418 |
     * | 系统 0 维串 `gStr0[0]` | 被清 ⇒ 不存活（登记一次只为「只剩 0」） | :2835 |
     * | 函数局部 `Local1D.strs`（LOCAL/LOCALS/ARG/ARGS 实例，每帧一份） | 活帧的数组**对象**保留，内容被 `fill(0)` ⇒ 只剩 0；已弹出帧的数组随 release 丢弃（不在池里保留），故复位时不在存活集 | [resetLocalValues]；spec: VariableData.cs:3365-3375、4.981 VariableToken.cs:1737-1742 |
     * | 用户串变量：`StaticStrUserVar.data` + **`defaults` 初值下标缓存** | GLOBAL / const / static 各自的处置见 [resetLocalValues] 与 [resetGlobalValues]；`defaults` 永远跨复位存活（它只由 [StringTable.intern] 现算一次） | UserVariables.kt:1617-1653、:1626-1630 |
     * | 私有动态串：`DynamicStrUserVar.data` + `stack`（作用域栈上未丢弃的实例） | 非 static 私有**不**由复位链 `setDefault` ⇒ 数组与内容整体存活 | UserVariables.kt:1686-1714；spec: VariableData.cs:3365-3375 |
     * | REF：`RefUserVar.targetStr` + `saved` 栈里的串目标 | 绑定关系跨复位存活（复位链不 unbind）；目标数组本体另由上面各面登记 | UserVariables.kt:1733-1846；spec: ReferenceToken.cs:125-128 |
     * | CHARADATA 串列（系统 str0/str1 + 用户 #DIM） | **不存活**：删光角色后 count=0 ⇒ 空集 | :1541、CharacterTable.kt:198-215 |
     * | 装载面串表（erbc 的 `ConstantPool` / 各段局部串表） | 与本池**无关**：那是编译期串表，下标由 `Vm` 按 `program.stringCount` 判界（Vm.kt:1929/:1947），不经 [StringTable] | code/ErbcFormat.kt:691、loader/MappedErbc.kt:662 |
     * | 存档（`CharaFileIO` / `SaveFormat`） | 写档瞬间就 `lookup` 成**真串**再落盘（CharaFileIO.kt:223-225、SaveFormat.kt:1187），档里没有池下标；读档经 `writeStr` 现 `intern` ⇒ 压实对档零影响 | specs/save-format.yaml（口径同上两处） |
     * | `store.aux` 的 XML/MAP/DT/图形池、角色模板 | 持的是**真串**（`template.name` 一类）或整数（G_ID），不含池下标 | host/RuntimeAux.kt:20-22、:1388-1391 |
     *
     * **不在清单里、也不该加的**：形状/尺寸数组（`RefUserVar.targetDims`、`VarDef.dims`）与
     * 句柄缓存（[internHandle] 的 `handleEntries`/`handleSlots`）—— 它们存的不是池下标，
     * 就地改写会把多维 REF 的形状或句柄乘平。
     *
     * ## 不变式与成本
     * 每个**可达**的格子都在这一趟里被读进存活集、又被就地改写一次，于是
     * 「复位后 `readStr` 读回的串」与复位前**逐字相同**（[StringTable.compact] 第 1 条）；
     * 载体数组对象身份不变 ⇒ REF 别名照旧（[resetValues] 的惰性列口径同源：
     * spec: ReferenceToken.cs:125-128）。漏登记某处的话，读到的是**越界**（第 3 条把死下标
     * 映到 -1），会立刻响在测试里而不是静默错串。
     * 成本 O(全部串列格数 + 池条数)，无 IO、无两两比较：复位链本来就已经对每张串列做
     * 整列 `fill`（[resetValues] :2831-2834），这一趟与它同量级。
     */
    private fun compactStringPool(): StringPoolReclaim? {
        val oldSize = pool.distinctCount
        val charsBefore = pool.charsTotal
        if (oldSize <= 1) return null // 只有空串：没有可回收的条目
        val carriers = strIdCarriers()
        val live = pool.newLiveMask()
        for (c in carriers) {
            val a = c.ids
            val end = c.until.coerceAtMost(a.size)
            var i = c.from.coerceIn(0, end)
            while (i < end) {
                val id = a[i]
                if (id in 1 until oldSize) live[id] = true
                i++
            }
        }
        val remap = pool.compact(live)
        // 就地改写：不换数组对象（REF 绑的就是对象本体）。remap 的长度是**压实前**的条数，
        // 载体里若已存在越界下标（跨 store 复用这类内部错误），一并映到 -1 保持「读到时响」。
        for (c in carriers) {
            val a = c.ids
            val end = c.until.coerceAtMost(a.size)
            var i = c.from.coerceIn(0, end)
            while (i < end) {
                val id = a[i]
                a[i] = if (id in remap.indices) remap[id] else -1
                i++
            }
        }
        // 迟滞（只对运行期上界有意义，复位链收完就走）：把下次触发点抬到「收后字符 +25%」，
        // 池里本来就有成规模真活串时不至于每回合白扫一遍载体。
        val charsAfter = pool.charsTotal
        val entriesAfter = pool.distinctCount
        strPoolNextTriggerChars = charsAfter + (charsAfter shr 2)
        strPoolNextTriggerEntries = entriesAfter + (entriesAfter shr 2)
        return StringPoolReclaim(oldSize, pool.distinctCount, charsBefore, charsAfter)
    }

    /**
     * 枚举「复位后可能还持有 [StringTable] 下标」的**全部**载体（清单与逐条判定见
     * [compactStringPool] 的表）。按**对象身份**去重：同一张数组可能既是变量本体又是
     * 某个 REF 的目标，改写只能对每格做一次，做两次会把下标映射到错的第三格。
     *
     * 新增任何「把池下标存进长命对象」的面，必须同时在这里登记 —— 漏登记的那一处
     * 在复位后读到的是 -1（CodeEE），这是刻意的失败方向（[StringTable.compact] 第 3 条）。
     */
    private fun strIdCarriers(): ArrayList<StrIdRange> {
        val out = ArrayList<StrIdRange>()
        val seen = IdentityKeyMap<IntArray, Boolean>()

        fun add(ids: IntArray, from: Int, until: Int) {
            if (until <= from) return
            if (seen.containsKey(ids)) return
            seen.put(ids, true)
            out.add(StrIdRange(ids, from, until))
        }

        fun sink(ids: IntArray) = add(ids, 0, ids.size)

        // ① 系统串列：整列都在可达面内（复位后只有 GLOBALS 会留下非 0 值）。
        for (col in gStr1) sink(col)
        sink(gStr0)
        // ② 活帧的函数局部实例（数组对象跨复位存活，内容已被 resetLocalValues 清成 0）。
        //    已弹出帧的局部数组已随 release() 丢弃，池里的帧 locals 为空。
        for (f in frames) {
            for (lv in f.locals.values) lv.strs?.let { sink(it) }
        }
        // ③ 用户变量（全局 + 私有；globalUserVars/savedUserVars 是 userVars 的子集，
        //    同一批实例，靠身份去重不会重复计）。
        for (v in userVars.values) v.visitStrIds { sink(it) }
        for (map in privateVars.values) {
            for (v in map.values) v.visitStrIds { sink(it) }
        }
        // ④ 角色表串列：只有 [0, count) 行可达（`checkElement`/`requireIndex` 都按 count 判界，
        //    spec: VariableData.cs:81-100 / CharaVariableToken.cs:56-70），尾部属不可达区。
        //    复位链里走到这里时 count 恒为 0 ⇒ 整列不贡献存活项。
        val rows = characters.count
        if (rows > 0) {
            for (col in characters.str0) add(col.data, 0, reachableCells(col.data.size, rows, col.blockSize))
            for (col in characters.str1) add(col.data, 0, reachableCells(col.data.size, rows, col.blockSize))
        }
        return out
    }

    /**
     * 运行期串表上界：复位链的 [compactStringPool] 只在 RESETDATA 上跑，中后局**一直写 STR**
     * 的会话拿不到它 —— 2026-11-25 真机 OOM 报告里驻留串表 63,636 条 / 43,685,878 字符
     * （账面 ≈83 MiB），而池只进不出（[StringTable.intern] 无预算无驱逐）。
     *
     * ## 为什么漏在这里（原版对照）
     * 原版槽里是 C# `string` 引用：覆盖写只换引用，旧串由 GC 归还（`VariableData.cs` 的串列
     * 就是 `List<string>` / `string[]`）。本层槽里是**池下标** ⇒ 覆盖写只改下标，串本体留在池里
     * ⇒ 必须显式收池才拿得到同一份内存。复位链已经按这个口径写了（[resetData] 的 KDoc），
     * 只是把「收池」绑在了复位上，中后局那条路一直是敞开的。
     *
     * ## 为什么只能在安全点调（调用契约，最要紧的一条）
     * [compactStringPool] 会**就地改写**全部载体里的下标。调它时如果 Kotlin 局部变量里还攥着
     * 一个「待写回的下标」（语句/表达式执行中途就会），改写后那个下标指向的是另一条串 ——
     * 静默错值，比响更坏。所以只许在两类安全点上调：
     * - **页/回合边界**：VM 线程停在输入等待（WAIT 语句内，调用方是输入通道的 onTurnReady
     *   回调）。此时 ERB 调用帧仍在，但语义层只经 readStr/writeStr 交换 String、不持下标；
     * - **页中检查点**：VM 指令循环取指之前（[com.kotera.port.core.code.Vm] 的
     *   pressureCheckpoint 挂点，缺省每 65536 条指令 / 宿主侧 250 ms 一次）。两条指令之间不会
     *   截断语句体：每条指令的处理在取指与下一次取指之间跑完，语义层的中间下标只活在处理器的
     *   Kotlin 栈帧里，回到循环顶部时已经写回载体或丢弃。
     * 两处共同的前提是同一条：池下标**不活在** store 之外的任何地方 —— 下标的全部持有面就是
     * [strIdCarriers] 的清单（新增持有面必须先在那里登记）。
     *
     * ## 迟滞
     * 收完把下次触发点抬到「收后字符 +25%」，池里真有成规模的活串时不会每回合白扫载体。
     *
     * @param charBudget 字符上界（UTF-16 code unit 数）。策略值由调用方给，本层不内置。
     * @param entryBudget 条目上界（池里不同串的条数）。缺省 = 只看字符上界；压实峰值与条数成正比，
     *   条目多、串短的形态要由调用方给一个小值让回收提前发生。
     * @return 真收了 ⇒ 读数；两道上界都没到 / 池里只有空串 ⇒ null（调用方不必记账）
     */
    fun reclaimStringPoolIfOver(charBudget: Long, entryBudget: Int = Int.MAX_VALUE): StringPoolReclaim? {
        val chars = pool.charsTotal
        val entries = pool.distinctCount
        val overChars = chars >= maxOf(charBudget, strPoolNextTriggerChars)
        val overEntries = entries >= maxOf(entryBudget, strPoolNextTriggerEntries)
        if (!overChars && !overEntries) return null
        return compactStringPool()
    }

    /** 一次串表回收的读数（[reclaimStringPoolIfOver] / 复位链共用）。 */
    data class StringPoolReclaim(
        val distinctBefore: Int,
        val distinctAfter: Int,
        val charsBefore: Long,
        val charsAfter: Long,
    ) {
        /** 归还的条数（无主串的条数）。 */
        val freedEntries: Int get() = distinctBefore - distinctAfter

        /** 归还的串载荷字符数（UTF-16 code unit）。 */
        val freedChars: Long get() = charsBefore - charsAfter

        /** 一行台账（进日志/报告，不在热路径拼）。 */
        val line: String
            get() = "条 $distinctBefore→$distinctAfter / 字 $charsBefore→$charsAfter（归还 $freedChars）"
    }

    /**
     * 运行期串表回收的**迟滞触发点**（[reclaimStringPoolIfOver]）：0 = 只看调用方给的上界。
     * 实例字段而非静态量 —— core 层禁静态可变全局（AGENTS.md 铁律 4）。
     */
    private var strPoolNextTriggerChars = 0L

    /**
     * 条目数的迟滞触发点（与 [strPoolNextTriggerChars] 同形）：0 = 只看调用方给的条目上界。
     *
     * 为什么字符上界之外还要一条条目上界：压实本身要按**条数**重建反查表
     * （StringTable.compact），池里条目多、串短的形态下按字符上界触发，会在堆最紧的时刻
     * 再付一份「老表 + 新表」的峰值。条目上界让这类形态提前收，峰值随条数线性可控。
     */
    private var strPoolNextTriggerEntries = 0

    /** 角色列里「前 [rows] 行」占用的格子数（Long 预乘防溢出，再夹到数组实际长度）。 */
    private fun reachableCells(dataSize: Int, rows: Int, blockSize: Int): Int {
        val cells = rows.toLong() * blockSize.toLong()
        return if (cells >= dataSize) dataSize else cells.toInt()
    }


    /** 读入 ITEM.CSV 的第三列（常量数组）。spec: ConstantData.cs:1803-1813 */
    fun loadItemPrice(values: LongArray) {
        val price = intCol1(VariableCode.lowIndex(VariableCode.ITEMPRICE))
        itemPriceSource = values.copyOf(price.size)
        itemPriceSource.copyInto(price, 0, 0, itemPriceSource.size)
    }

    /** CSV 装载完成后，用 STR.CSV 重刷 STR 初始值（只在开局调用）。 */
    fun reloadStrNames() {
        val strCol = gStr1[VariableCode.lowIndex(VariableCode.STR)]
        val csvStr = registry.csvTables[10]
        for (i in 0 until minOf(strCol.size, csvStr.size)) {
            val name = csvStr[i]
            strCol[i] = if (name.isEmpty()) 0 else pool.intern(name)
        }
    }

    // ==================================================================
    // 给解析层 / 语句层的元信息
    // ==================================================================

    /**
     * 名称解析（系统 + 用户），供 IdentifierResolver 委托。
     *
     * [subKey] 对应源码里的 `变量@函数`（原版 `IdentifierDictionary.GetVariableToken(key, subKey, …)`，
     * `IdentifierDictionary.cs:429-495`），只影响**绑定是否成立**，不改写解析目标：
     * - 私有 / 全局用户变量命中且 [subKey] 非 null ⇒ 原版 `:440-443` UsedAtForPrivVar、
     *   `:484-487` UsedAtForGlobalVar 都在**解析期**抛 CodeEE ⇒ 这里返回 null，让审计按
     *   「运行期必红」报出（detail 由审计侧区分「非法 @」与「名字不存在」）。
     * - LOCAL/ARG/LOCALS/ARGS 命中且 [subKey] 非 null ⇒ 合法（`:448-473` 按 subKey 建独立
     *   local token，长度取**当前函数**声明，不是 subKey 指向的函数）⇒ 照旧返回元信息。
     * - 其余（系统变量带 @）按同一 CodeEE 口径返回 null。
     *
     * 默认 null ⇒ 全部既有调用点行为不变；只有 `SymbolLinkAudit` 传 subKey。
     */
    fun resolveVarInfo(
        name: String,
        functionKey: String? = null,
        subKey: String? = null,
    ): VarInfo? {
        val resolved = if (functionKey == null) userVar(name) else userVar(name, functionKey)
        resolved?.let { v ->
            if (subKey != null) return null
            return VarInfo(
                name = v.def.name,
                operandType = when (v.def.type) {
                    VarType.INT -> OperandType.INT
                    VarType.STR -> OperandType.STR
                    VarType.FLOAT -> OperandType.FLOAT
                },
                dimension = v.def.dimension,
                isCharacterData = v.def.isCharacterData,
                isConst = v.spec.isConst,
            )
        }
        val def = registry.def(name) ?: return null
        if (subKey != null && def.storage != Storage.L_INT && def.storage != Storage.L_STR) return null
        return def.toVarInfo()
    }

    /** 存档遍历用：系统变量里 IsSavedata 的那些。 */
    fun savedataDefs(): List<VarDef> = registry.all().filter { it.isSavedata }

    /**
     * 观测用：全局整数列总字节数（1D+2D+3D）。
     *
     * 列改成按需分配后这里按**声明尺寸**算（与改前的实际分配总量同值）：它是「这一列有多大」
     * 的口径，不是「现在占了多少堆」——后者由堆探针自己量（`perf/HeapCompositionProbeTest` §5），
     * 账面侧由 [globalIntResidentBytes] 给（同一批列的**实际长度**求和）。
     */
    fun estimateGlobalIntBytes(): Long =
        (sizes.int1D.sumOf { it.toLong() } + gInt2Len.sumOf { it.toLong() } + gInt3Len.sumOf { it.toLong() }) * 8L

    /**
     * 观测用：全局整数列**实际已分配**的字节数（1D+2D+3D 三张 `Array<LongArray?>` 里非 null 列的
     * `length` 求和 × 8 B）。
     *
     * 为什么需要它（EP3/L10 census 对账）：[estimateGlobalIntBytes] 是**声明尺寸**，而列是按需
     * 分配的（类头「全局列」节：null = 这一列还没人写过）⇒ 两者之差就是「没付的那部分」。
     * O(列数)：三张表的格子总数（`sizes.int1D/int2D/int3D` 的 size，真产物百余列），
     * **只读引用与 `length`，不碰元素、不分配、不建列** ⇒ 与角色数/语句数无关，诊断热路径可取
     * （`LiveSetCensus` 类头「只读、禁物化」第 2 条的第二种形态）。
     * 并发：VM 线程可能正在 [intCol] 里写槽位。JVM 引用赋值不撕裂，最坏读到分配前（少计一列）
     * 或分配后（多计一列）的某一个瞬间 ⇒ 读数是**近似**（诊断口径，同 `GraphicsPool` 的原子读）；
     * 本函数**不会**把 null 列现分配成非 null（那是语义改动）。
     */
    fun globalIntResidentBytes(): Long {
        var elements = 0L
        for (col in gInt1) if (col != null) elements += col.size.toLong()
        for (col in gInt2) if (col != null) elements += col.size.toLong()
        for (col in gInt3) if (col != null) elements += col.size.toLong()
        return elements * 8L
    }

    /**
     * 观测用：单个角色占用的整数字节数（系统 84 列 + 用户列）——**每行宽**，不是总量。
     *
     * 总量口径见 [characterIntResidentBytes]（EP3/L10：`LiveSetCensus` 曾把本读数当总量入账，
     * 少乘了行数 ⇒ 账面少报整簇；字段 KDoc 里那条「少乘少报」就是这一枚）。
     */
    fun estimateBytesPerCharacter(): Long =
        (characters.int0 + characters.int1 + characters.int2).sumOf { it.blockSize.toLong() } * 8L

    /**
     * 观测用：角色整数列**实际驻留**字节（int0/int1/int2 逐列 `data.size × 8 B`）。
     *
     * 这是 EP3/L10 修 `charaIntBytes` 少乘少报时选的**最终口径**：读数组自己的长度，而不是
     * 「每行宽 × 某个行数」的公式 —— `CharacterTable.LongCol.data` 是按
     * `columnElements(capacity, blockSize)` 分配的（`CharacterTable.kt:75`，扩容 `:78-82` 同形），
     * 所以本读数与 `estimateBytesPerCharacter() × characters.allocatedCapacity` **逐字相等**
     * （`LiveSetCensusTest` 把这条等式钉住），而与乘 `count` **不相等**（差 `(capacity − count)` 行，
     * 本臂 25 行 ≈ 5 MiB）⇒ 「乘容量」由结构与实际数组长度双重证实，不是选边猜出来的。
     *
     * 成本：O(列数)（百余列），只读 `size`，不分配、不搬列。
     */
    fun characterIntResidentBytes(): Long {
        var elements = 0L
        for (col in characters.int0) elements += col.data.size.toLong()
        for (col in characters.int1) elements += col.data.size.toLong()
        for (col in characters.int2) elements += col.data.size.toLong()
        return elements * 8L
    }
}

/**
 * [VariableStore.upperNames] 名字归一记忆的条目硬上限（fix-varcapacity）。
 *
 * 全量语料的变量名约 2 万余（`upperNames` 属性 KDoc 登记的实测规模），取 3 倍余量：
 * 生产档位逐不出（命中率不受影响），只在「运行期动态拼名字」这类非原版路径上兜住无界增长。
 * 纯缓存论据（逐出=重算、结果恒等）写在该属性的 KDoc 里，用例钉在 `UpperNamesBoundTest`。
 */
internal const val MAX_UPPER_NAMES: Int = 65536

/**
 * 变量写观察口（DBG4 P3 log 事件流；挂点见 [VariableStore.writeProbe]）。
 *
 * - [watches] 是热路径守卫的名单判定：写路径百万级/秒，实现必须 O(1) 且 **miss 零分配**
 *   （`name.uppercase()` 在 miss 路径会分配，禁用；建议装配期把每个监视名的原形与其
 *   大写形同时入集，判定只做一次 [Set.contains]）。
 * - [onWriteInt] / [onWriteStr] / [onWriteFloat] 在写入**入口、校验前**回调
 *   （VariableStore.writeInt / writeStr / writeFloat 的守卫位）：校验失败的写入也发事件，
 *   `value` = 请求值；old→new 由实现方自行回读
 *   （命令层持有 store 引用，在回调里读旧值，本接口不搬运）。
 * - 三个通道都是**默认空体**：加一个不影响既有实现方（4.981 的浮点面就是按这条加的
 *   [onWriteFloat]，app / vmdbg 侧不改一行照常编译，想要浮点事件自行覆写）。
 * - 实现不得阻塞、不得抛（探针异常由 store 的 runCatching 吞口吞弃，不反噬写入语义）。
 */
interface VarWriteProbe {

    /** 名单判定：true 才回调三个 `onWrite*`。 */
    fun watches(name: String): Boolean

    /** 整数变量写入事件（[VariableStore.writeInt] 入口）。 */
    fun onWriteInt(name: String, indices: LongArray, value: Long) {}

    /** 字符串变量写入事件（[VariableStore.writeStr] 入口）。 */
    fun onWriteStr(name: String, indices: LongArray, value: String) {}

    /**
     * 浮点变量写入事件（[VariableStore.writeFloat] 入口）。4.981 fork 的第三型。
     *
     * `LOCALF`/`ARGF`/`RESULTF` 与用户 `#DIMF` 变量都从这里出；`+=` / `++` 这类复合赋值
     * 走的是同一条写通道（`plusFloat` → `writeFloatEntry`），因此同样发事件。
     */
    fun onWriteFloat(name: String, indices: LongArray, value: Double) {}
}

/** 局部变量直取开关（`-D` 前缀由宿主端口剥离，见 [VariableStore.useLocalSlots]）。 */
internal const val PROP_NO_LOCAL_SLOTS: String = "kotera.perf.noLocalSlots"

/** `upperOf` 单槽备忘开关。 */
internal const val PROP_NO_UPPER_MEMO: String = "kotera.perf.noUpperMemo"
