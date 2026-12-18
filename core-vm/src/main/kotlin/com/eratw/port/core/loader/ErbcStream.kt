/**
 * C 档（准入类别：线程池 / Thread）：本文件在装载热路径真用 JVM 线程，commonMain 无等价物——
 * 并行工作线程池 ErbcStream.kt:1702（arrayOfNulls 持有 Thread、:1706 Thread 启动）、
 * 语句段 3 预取线程 :4039/:4042（stmt3Thread）与段 4/6/7 预取线程 :4093（prefetchThread，
 * join 与中断收口见 :4185-4311）、字符串驻留线程 :4452（internThread，:4459 isDaemon、:4460 start）。
 * 线程生命周期、interrupt、join 是 JVM 平台能力，K1 归零阶段保留 jvmMain。
 *
 * K1 归零（wave/k1-pk）：原三条非 C 残留已拆——
 * - ByteBuffer：SectionWindow 全程改用 core-platform 的 [ReadWindow]（MappedErbc.mapWindow 返回
 *   端口类型，JVM 适配内部仍走 FileChannel.map 的 mmap）；
 * - AtomicReferenceArray：BlockRefs/BlockU32s 改用 kotlin.concurrent.atomics 的 AtomicArray
 *   （loadAt/storeAt/compareAndSetAt，无锁 CAS 发布语义不变）；
 * - CharacterCodingException：StrictUtf8 冷路径归一抛 common 的 StrictUtf8DecodeException。
 * 本文件仍因装载热路径真用 JVM 线程（见上）保留 jvmMain 与 C 档线程准入。
 */
package com.eratw.port.core.loader

import com.eratw.port.core.code.CallArg
import com.eratw.port.core.code.CodeCacheCensus
import com.eratw.port.core.code.StatementCacheHooks
import com.eratw.port.core.nativevm.NativeFlatBridge
import com.eratw.port.core.code.CallArgIndex
import com.eratw.port.core.code.CallArgSource
import com.eratw.port.core.code.ConstantPool
import com.eratw.port.core.code.ErbcDecodeException
import com.eratw.port.core.code.ErbcFormat
import com.eratw.port.core.code.ErbcFormat.ArgTag
import com.eratw.port.core.code.ErbcFormat.ExprTag
import com.eratw.port.core.code.ErbcFormatException
import com.eratw.port.core.code.LazyExprSource
import com.eratw.port.core.code.ErbcFormat.NONE_REF
import com.eratw.port.core.code.ErbcFormat.StmtTag
import com.eratw.port.core.code.ErbcFormat.WireEnum
import com.eratw.port.core.code.ErbcHeader
import com.eratw.port.core.code.ErbcReader
import com.eratw.port.core.code.FlatStatements
import com.eratw.port.core.code.FunctionInfo
import com.eratw.port.core.code.Instruction
import com.eratw.port.core.code.LazyFunctionTable
import com.eratw.port.core.code.LazyStatementPool
import com.eratw.port.core.code.LineBlockSource
import com.eratw.port.core.code.LineTable
import com.eratw.port.core.code.Opcode
import com.eratw.port.core.code.Program
import com.eratw.port.core.code.ProgramBase
import com.eratw.port.core.code.RuntimeCodeRelease
import com.eratw.port.core.diag.LockWatch
import com.eratw.port.core.err.CodeEE
import com.eratw.port.core.expr.Binary
import com.eratw.port.core.expr.Expr
import com.eratw.port.core.expr.FloatLiteral
import com.eratw.port.core.expr.FormConversion
import com.eratw.port.core.expr.FormPart
import com.eratw.port.core.expr.FormStringTerm
import com.eratw.port.core.expr.FuncCall
import com.eratw.port.core.expr.IntLiteral
import com.eratw.port.core.expr.KeywordIndexArg
import com.eratw.port.core.expr.NullTerm
import com.eratw.port.core.expr.OperandType
import com.eratw.port.core.expr.OperatorCode
import com.eratw.port.core.expr.StrLiteral
import com.eratw.port.core.expr.Ternary
import com.eratw.port.core.expr.Unary
import com.eratw.port.core.expr.UnaryAfter
import com.eratw.port.core.expr.VarRef
import com.eratw.port.core.host.DecodeGate
import com.eratw.port.core.host.HeapReserve
import com.eratw.port.core.host.MemoryGovernor
import com.eratw.port.core.stmt.ArgInterner
import com.eratw.port.core.stmt.ArgType
import com.eratw.port.core.stmt.ArgValueType
import com.eratw.port.core.stmt.Argument
import com.eratw.port.core.stmt.AssignStmt
import com.eratw.port.core.stmt.BitArgument
import com.eratw.port.core.stmt.CallFStmt
import com.eratw.port.core.stmt.CallSharpStmt
import com.eratw.port.core.stmt.CallStmt
import com.eratw.port.core.stmt.CaseArgument
import com.eratw.port.core.stmt.CaseElseStmt
import com.eratw.port.core.stmt.CaseExpression
import com.eratw.port.core.stmt.CaseStmt
import com.eratw.port.core.stmt.CatchStmt
import com.eratw.port.core.stmt.DataListStmt
import com.eratw.port.core.stmt.DataStmt
import com.eratw.port.core.stmt.DoStmt
import com.eratw.port.core.stmt.ElseIfStmt
import com.eratw.port.core.stmt.ElseStmt
import com.eratw.port.core.stmt.EndBlockStmt
import com.eratw.port.core.stmt.EndCatchStmt
import com.eratw.port.core.stmt.EndIfStmt
import com.eratw.port.core.stmt.EndSelectStmt
import com.eratw.port.core.stmt.ExpressionArgument
import com.eratw.port.core.stmt.ExpressionArrayArgument
import com.eratw.port.core.stmt.ExpressionsArgument
import com.eratw.port.core.stmt.FlowStmt
import com.eratw.port.core.stmt.ForStmt
import com.eratw.port.core.stmt.FuncLabelStmt
import com.eratw.port.core.stmt.FunctionCode
import com.eratw.port.core.stmt.GotoLabelStmt
import com.eratw.port.core.stmt.HtmlPrintArgument
import com.eratw.port.core.stmt.IfStmt
import com.eratw.port.core.stmt.InstructionStmt
import com.eratw.port.core.stmt.IntAsignArgument
import com.eratw.port.core.stmt.JumpStmt
import com.eratw.port.core.stmt.LoopStmt
import com.eratw.port.core.stmt.MethodArgument
import com.eratw.port.core.stmt.MethodStmt
import com.eratw.port.core.stmt.MixedIntegerExprTerm
import com.eratw.port.core.stmt.NextStmt
import com.eratw.port.core.stmt.PrintDataArgument
import com.eratw.port.core.stmt.PrintDataStmt
import com.eratw.port.core.stmt.PrintSpec
import com.eratw.port.core.stmt.PrintStmt
import com.eratw.port.core.stmt.RefArgument
import com.eratw.port.core.stmt.RendStmt
import com.eratw.port.core.stmt.RepeatStmt
import com.eratw.port.core.stmt.ReturnFStmt
import com.eratw.port.core.stmt.ReturnStmt
import com.eratw.port.core.stmt.SelectCaseStmt
import com.eratw.port.core.stmt.SharpStmt
import com.eratw.port.core.stmt.SortOrder
import com.eratw.port.core.stmt.SpArrayControlArgument
import com.eratw.port.core.stmt.SpArrayShiftArgument
import com.eratw.port.core.stmt.SpArraySortArgument
import com.eratw.port.core.stmt.SpBarArgument
import com.eratw.port.core.stmt.SpButtonArgument
import com.eratw.port.core.stmt.SpCVarSetArgument
import com.eratw.port.core.stmt.SpCallArgument
import com.eratw.port.core.stmt.SpCallFArgument
import com.eratw.port.core.stmt.SpCallSharpArgument
import com.eratw.port.core.stmt.SpColorArgument
import com.eratw.port.core.stmt.SpCopyArrayArgument
import com.eratw.port.core.stmt.SpDtColumnOptions
import com.eratw.port.core.stmt.SpForNextArgument
import com.eratw.port.core.stmt.SpGetIntArgument
import com.eratw.port.core.stmt.SpHtmlPrint
import com.eratw.port.core.stmt.SpHtmlSplitArgument
import com.eratw.port.core.stmt.SpInputsArgument
import com.eratw.port.core.stmt.SpPowerArgument
import com.eratw.port.core.stmt.SpPrintImgArgument
import com.eratw.port.core.stmt.SpPrintShapeArgument
import com.eratw.port.core.stmt.SpPrintVArgument
import com.eratw.port.core.stmt.SpSaveDataArgument
import com.eratw.port.core.stmt.SpSaveVarArgument
import com.eratw.port.core.stmt.SpSetArgument
import com.eratw.port.core.stmt.SpSetArrayArgument
import com.eratw.port.core.stmt.SpSortcharaArgument
import com.eratw.port.core.stmt.SpSplitArgument
import com.eratw.port.core.stmt.SpSwapCharaArgument
import com.eratw.port.core.stmt.SpSwapVarArgument
import com.eratw.port.core.stmt.SpTInputsArgument
import com.eratw.port.core.stmt.SpTimesArgument
import com.eratw.port.core.stmt.SpVarSetArgument
import com.eratw.port.core.stmt.SpVarsizeArgument
import com.eratw.port.core.stmt.Statement
import com.eratw.port.core.stmt.StrAsignArgument
import com.eratw.port.core.stmt.StrDataArgument
import com.eratw.port.core.stmt.StrDoubleArgument
import com.eratw.port.core.stmt.VarDeclStmt
import com.eratw.port.core.stmt.VoidArgument
import com.eratw.port.core.stmt.WendStmt
import com.eratw.port.core.stmt.WhileStmt
import com.eratw.port.spi.ReadWindow
import kotlin.concurrent.atomics.AtomicArray
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.atomicArrayOfNulls
import com.eratw.port.core.host.typeSimpleName

/**
 * 按段流式解码 `.erbc` → [Program]：段数据只按窗口映射，堆上不留整份产物字节。
 *
 * C 档（M5）：本文件暂留 jvmMain、本波不改任何逻辑。真实阻断符号：
 * 1. `java.nio.ByteBuffer`（import 第 145 行）用于状态化窗口缓冲：`SectionWindow.pinned`
 *    （第 404 行）、`buf.duplicate()` 视图（第 474 行）、position / 绝对 get 与 Android 兼容分支
 *    （第 470、531 行），不是单纯字节序读写，ByteReader/ByteWriter 无状态化窗口 / duplicate 语义；
 * 2. `java.util.concurrent.atomic.AtomicReferenceArray`（import 第 147 行）用于 `BlockRefs`
 *    块内元素的 volatile 读写（第 1994、2011 行），无对应端口原语；
 * 3. `java.nio.charset.CharacterCodingException`（import 第 146 行，第 1117 行 catch）属严格
 *    UTF-8 字符集解码面，不在本次四类目标（zip / io / nio.file / ByteBuffer 字节序）内。
 * 另：本文件是 `core/code/ErbcReader.kt` 的机械副本（见下），改动需双份同步；M5 仅加本注释。
 *
 * ## 为什么存在（判据 = CONTRACT-M6-A §2.1）
 *
 * 旧链路 [MappedErbc.toProgram] 走 `fullBytes()`，把整份产物顺序拷进一个 `ByteArray`
 * 再交给 [ErbcReader]：323,711,756 B（全量语料，≈ 308.7 MiB）在装载期整份躺在堆上。
 * 本类把字节源换成**按窗口映射**的 [SectionWindow]：游标仍按文件绝对偏移逐字段读，
 * 段解完窗口即可回收，堆上只剩解码结果本身（`lines` 行表 + 各池对象；段 5 的指令流自
 * M8-COD-EMAP 起是**只读映射页**（`MappedCodeSource`），堆内 0 常驻）。
 *
 * ## 与 [ErbcReader] 的关系：不是「相似」，是**逐字副本**
 *
 * 本文件的 `decodeProgram` / `validate` / `requirePool` / `RecordSource` 四段是
 * `core/code/ErbcReader.kt` 同名字段的**机械复制**（按行切片后只做类型名替换），
 * 目的正是让「解码语义」不可能出现第二套实现。全部差异只有四处：
 * - `ErbcCursor` → [StreamCursor]：字节来源从连续 `ByteArray` 换成 [SectionWindow]，
 *   `pos` 仍是文件绝对偏移、`remaining` 仍算到**文件尾**、越界消息逐字相同；
 * - `ErbcStringView` → [StreamStringTable]：字符串表数据块不再 `copyOfRange` 复制，
 *   第 i 项按 `offsets[i]..offsets[i+1]` 现切（严格 UTF-8，两条报错同 `ErbcFormat` 的视图）；
 * - `needsStatementPool(op)` → `ErbcReader.needsStatementPool(op)`（原式在 object 内可见）；
 * - 段边界上的 `stage(...)` 计量钩子（[LoadStageSink]，生产路径传 null ⇒ 一次空判，
 *   不改变任何读取/校验路径；只服务装载期分配归因，见 `ErbcStreamAllocProfileTest`）。
 *
 * `core/code` 本波禁改（契约 §2.1），而 `ErbcReader.decode` 只吃连续 `ByteArray`，
 * 所以「换字节源」只能落成一份副本。**改 `ErbcReader` 时必须同步本文件**；
 * `ErbcStreamEquivalenceTest` 在真实产物上比计数/哈希、在小产物上做逐字节变异差分
 * （同一批畸形字节走两条路径，异常类型与消息必须逐字相同）来守住这条约束。
 *
 * ## 读取边界（畸形产物也不放宽）
 *
 * 正常产物每段自描述、不越段读；畸形产物可以让记录读进下一段（全读路径允许，因为字节连续）。
 * [SectionWindow] 因此不假设「读到段尾就结束」：越出当前窗口就从新的绝对偏移再映射一块，
 * 读到的字节与全量路径逐字相同；只有 `StreamCursor.need` 的越界判定（文件尾）生效。
 * 地址空间峰值 = max(记录流窗口 [WINDOW_BYTES], 单张字符串表数据块 ≤ [MAX_TABLE_WINDOW_BYTES])；
 * 全量语料上最大的一块是语句池局部表 104,923,457 B（≈ 100.1 MiB），堆仍是 0。
 */

/** 段窗口大小：一次映射覆盖一段里的连续 8 MiB（顺序读摊到每 8 MiB 一次 mmap）。 */
internal const val WINDOW_BYTES: Int = 8 shl 20

/** 线格式上一个 u32 占 4 字节（偏移表 / 下标表每项宽度）。 */
internal const val U32_WIRE_BYTES: Int = 4

/** 装载分段 mark 的段内块数（索引趟每 1/8 条带报一次；与 [RecordSource.buildRecordOffsets] 同源）。 */
internal const val BLOCK_MARKS: Int = 8

/**
 * 装载期并行校验趟的线程上限（引用范围校验的指令条带 / 函数记录条带）。
 *
 * 只在这两趟里用：它们纯只读、条带互不相交，且都在 `program` 建好之后（此时没有别的
 * 装载线程在跑）。上限 6 = 不占满 8 核，给 ART 的 GC/JIT 线程留位。
 */
internal const val MAX_VALIDATE_WORKERS: Int = 6

/** 每条校验线程至少分到的函数记录数：低于它就退回单线程（小产物不值得起线程）。 */
internal const val RECORDS_PER_VALIDATE_WORKER: Int = 4096

/** 线格式上一条函数标签记录的宽度：`u32 名字下标 + i32 pc`。 */
private const val LABEL_WIRE_BYTES: Int = 8

/** 十六进制展开的基数（标志位/摘要这类诊断文案用）。 */
private const val HEX_RADIX: Int = 16

/**
 * 畸形产物的统一出口：`throw` 只长在这里。
 *
 * 逐条判界的地方要连着报五六种不同字段的错误，每处各写一条 `throw` 会让「这一趟判了
 * 几条界」淹没在样板里（也过不了 diff 闸的 `ThrowsCount`）；文案与偏移仍在**调用点**
 * 逐字拼好，[ErbcDecodeException] 的类型/消息/位置与改造前逐字相同。
 */
private fun decodeFail(offset: Int, message: String): Nothing = throw ErbcDecodeException(offset, message)

/** 校验趟标签暂存的初始容量（超出即整条重开，按需增长；成功路径只在第一次用到时分配一次）。 */
private const val LABEL_SCAN_INITIAL: Int = 8

/**
 * 惰性节点重建的递归上限（M10-MEM；CMP-21 起**可配**且默认值回到 ART 安全区）。
 *
 * 递归方向恒为「子下标 < 父下标」⇒ 深度 = 表达式树的嵌套层数；本仓编译出的语料最深也只有
 * 几十层（`ExprCanonicalizer` 的后序折叠），超过这个上限就改走 `RecordSource` 的升序退路
 * （`buildPrefixThrough`），结果逐字段相同、只是不再省内存。
 *
 * ## 为什么从 2048 降到 256（CMP-21）
 *
 * 2048 是「桌面 HotSpot 主线程默认栈」量出来的，不是 ART 的：每层至少 3 帧
 * （`lazyEnsure` → `readNode` → `child`/`childOpt`），ART 的 VM 线程栈还比主线程小
 * ⇒ 递归会**先于**上限打穿栈。`StackOverflowError` 是 `Error`，旧装载收口只接
 * `RuntimeException`/`IOException`，失败屏于是裸报 `StackOverflowError`。
 * 256 对「几十层」的语料仍有 8× 余量，且 256×3 帧在 ART 的最小栈上也装得下。
 *
 * 需要更大上限的调用方走 `ErbcStreamDecoder.decode(..., maxEnsureDepth = …)` /
 * [ProgramLoader.decodeMapped] 的显式形参（测试用它把退路压到一两条就触发）。
 */
internal const val MAX_ENSURE_DEPTH: Int = 256

/**
 * 运行期节点缓存上界（**每张记录源一张表**；段 2 / 段 3 各自独立计，entries 折块）。装载趟不设界。
 *
 * 为什么要有这一条：`RecordSource.nodes` 把解码过的结点按表下标钉住、永不归还，而运行期
 * 解码面 = 「玩到过的全部代码」—— 2026-11-14 桌面 soak512 实测（真语料 + 512 MiB 挡）
 * 25 分钟 GC 后 live 从装载基线 139 MiB 爬到 434~491 MiB 且逐字恒定不再涨（91 步零增长）：
 * 不是每步泄漏，是「只进不出」的缓存把堆吃满。512 MiB 真机再叠加图形/渲染驻留
 * （真机报告 Java 堆 live ≈ 505 MiB / GC 后 <1% 空闲）⇒ 玩家侧 OOM。
 *
 * 逐出策略 = **块级 LRU**（4,096 槽/块，热块按访问戳幸存、冷块渐进归还），不是整表重置：
 * 整表重置会连当前工作集一起扔掉，紧随其后的重放是纯 decode 开销 —— 同一臂实测引导期
 * ~28 次整表重置把引导从 ~3 分钟拖到 28 分钟（每次重置丢 ~50 万缓存结点，后续语句的
 * 共享子树全部重放），本策略下热块幸存、只有冷数据按块归还，被逐出块里的实例只要
 * 还被已物化语句/扁平片持有就照常活着，之后对该块的读取重放解出逐字段相同的结点。
 *
 * 取值口径：512 KiB 条/表（= 128 块 ≈ 8.5 MiB 结点引用 + 结点本体），两张表合计
 * 结点簇 ≈ 20~40 MiB 封顶；装载基线 ≈ 139 MiB + 图形 62 MiB + 语句缓存之下，
 * 真机 512 MiB 挡的 OOM 缺口由此收掉。触发频率随游玩覆盖面走，逐出成本 = 一次
 * O(块数) 扫描（~200 块），只在新块分配越过预算时发生。
 */
internal const val RUNTIME_NODE_ENTRY_BUDGET: Int = 1 shl 19

/** 运行期规范化代表表上界（单池一张表； ArgInterner.armRuntimeBudget）。取值口径同上节。 */
internal const val RUNTIME_INTERN_FORM_BUDGET: Int = 1 shl 18

/** 运行期内建串池去重表上界（StringPool.armRuntimeDistinctBudget）。取值口径同上节。 */
internal const val RUNTIME_INTERN_STRING_BUDGET: Int = 1 shl 18

/**
 * 运行期语句条目缓存上界（**每张惰性语句池一张表**；entries 折块）。
 *
 * 为什么要有这一条：`LazyStatementRecords.cached` 把物化过的语句实例按池下标钉住、只进不出，
 * 而运行期物化面 = 「玩到过的全部代码」。全量语料语句池 1,712,420 条，单条常驻实测 277 B
 * （Statement 壳 26 B + 实参/表达式/串 251 B）⇒ 无界时最坏 1,712,420 × 277 B ≈ 474 MB，
 * 512 MiB 挡位上是一颗迟早要炸的雷，且**炸在哪里（玩家玩到多远）不可控**。
 *
 * 取值口径（算式）：单条常驻按 277 B 计（壳 26 B + 实参/表达式/串 251 B；同一口径的常量
 * `SINGLE_STMT_RESIDENT_BYTES` 在测试源集 `com.eratw.port.perf.PhaseFacets`，主代码不引用它，
 * 只在此复述数值），则 131,072 条 × 277 B = 36,318,944 B ≈ 34.6 MiB。
 *
 * - 为什么取 1 shl 17：真机（512 MiB 挡）实测一局死亡时只物化 41,887 条 ≈ 11.9 MiB
 *   （11.9 MiB / 41,887 ≈ 298 B/条，与上面的单条口径同量级，差在容器与块背衬开销），
 *   预算给到实测工作集的 3.1 倍 ⇒ 正常游玩（长挂机、主线 + 支线铺开）不触发逐出；
 *   逐出只在「玩过的代码」真超 13 万条时才发生，且是块级 LRU，不是整表重置。
 * - 为什么不再往上取（**本常量 = 512 MiB 挡的上界，宿主按堆档抬**）：512 MiB 挡位里图形/渲染
 *   驻留按真机报告 ≈ 200 MiB、装载基线 ≈ 139 MiB；代码缓存侧三件相加 = 节点两表硬顶 32 MiB
 *   （[RUNTIME_NODE_ENTRY_BUDGET]）+ 本表 34.6 MiB + 钉住表 ≤ 0.8 MiB
 *   （[RUNTIME_STMT_PIN_BUDGET]，口径见其注记）≈ 67.4 MiB。再上一档（1 shl 18 = 69.2 MiB 本表）
 *   就让这一侧顶到 102 MiB，单独看会挤压变量与渲染临时。
 *   但 2026-12-09 现场把「挤」换成了「慢」：0.2.490（组合池缓存三件套首次真正可还）真机上
 *   语句池 2,051,238 条、日结算长页 `turn.end ms=21172`，同时读数 `语句缓存 块 0/逐出 341150`
 *   —— 131,072 条的预算把长页工作集反复挤出，后半程每句冷读重物化。故**宿主动态抬档**：
 *   `GameHost` 装载后按 `Runtime.maxMemory()` 调 `Program.applyRuntimeCacheTier`
 *   （512 MiB 挡 → 1 shl 18，≥768 MiB → 1 shl 19；< 384 MiB 保持本常量），并用页中 1/4 分片
 *   回收 + 块内二次机会逐出 + 95% 水位把峰值风险对冲 —— 抬的是**上界**，不是稳态占用。
 * - 为什么不再往下压：整表重置型的收缩实测把引导从 ~3 分钟拖到 28 分钟（见
 *   [RUNTIME_NODE_ENTRY_BUDGET]）；块级 LRU 的代价来自「工作集被反复逐出重解」，
 *   预算压到实测工作集（41,887）以下就等于把正常游玩推进抖动区。
 *
 * 语义边界：装载趟与编译器档不武装（无运行期物化）；武装后只有**运行期填块**受界。
 * 「同一下标恒同一实例」对未被逐出的块成立；被逐出块里的下标重新物化会得到新实例 ——
 * 需要跨逐出保身份的下标（CALLSHARP 候选、数据节语句）走
 * [LazyStatementRecords.pinStatementIdentities] 按条钉住，见下一条常量。
 */
internal const val RUNTIME_STMT_ENTRY_BUDGET: Int = 1 shl 17

/**
 * 钉住条目表上界（条）。钉住集 = CALLSHARP 候选 ∪ 数据节语句下标（全量语料约 4,000 条量级）。
 *
 * 取值口径（算式）：每条钉住条目的增量成本 = 4 B 下标（排序 `IntArray` 里一项）
 * + 一条 `HashMap<Int, Statement>` 表项 ≈ 48 B（Integer 键 16 B + 表项槽 32 B，按 0.75
 * 装载因子摊到每项；条目实例本身本来就要物化，不算增量）≈ 52 B。1 shl 14 = 16,384 条
 * ⇒ 最坏 16,384 × 52 B = 851,968 B ≈ 0.81 MiB。
 *
 * 为什么按条钉、不按块钉：数据节 3,874 条散在全量池 1,712,420 条里（平均每 442 条一条），
 * 按块钉等于把 418 个块**全部**钉死，上界当场失效。
 *
 * 超限处置 = fail-closed：不静默丢弃钉住（丢掉等于悄悄破身份契约），照旧收进表里并在
 * census 读数（`stmtPinOverflow`）里计超限条数 ⇒ 宁可让内存上界短暂失效**且失效可见**，
 * 也不许让「同一下标恒同一实例」无声破裂。写入方只有两处、都在装载/会话建立期各一次
 * （`ConstantPool.sharpStatementIndices`、`SidecarTables.dataSectionStatementIndex`），
 * 运行期没有增长点。
 */
internal const val RUNTIME_STMT_PIN_BUDGET: Int = 1 shl 14

/** 单条物化语句的常驻实测字节（277 B：壳 26 + 实参/表达式/串 251），口径同 [RUNTIME_STMT_ENTRY_BUDGET]。 */
internal const val RUNTIME_STMT_ENTRY_BYTES: Long = 277L

/** 单条钉住条目的增量字节（52 B：4 B 下标 + 48 B 表项摊薄），口径同 [RUNTIME_STMT_PIN_BUDGET]。 */
internal const val RUNTIME_STMT_PIN_ENTRY_BYTES: Long = 52L

/** 节点两表硬顶的账面字节（32 MiB）：`RUNTIME_NODE_ENTRY_BUDGET` 的真机口径读数，KDoc 在册。 */
internal const val RUNTIME_NODE_TABLE_BYTES: Long = 32L * 1024L * 1024L

/**
 * 代码缓存三件的**账面字节**（账本用，W2）。
 *
 * 只做「条目 → 字节」这一个方向的折算，**不改任何条目硬顶**（条目才是武装接口的权威单位，
 * 见 [Program.armRuntimeCodeCacheBudgets]）。折算口径全部来自上面四个常量的既有实测/算式，
 * 不在这里新拍数：节点 32 MiB + 语句 `1 shl 17 × 277 B` + 钉住 `1 shl 14 × 52 B` ≈ 67.4 MiB。
 */
internal fun runtimeCodeCacheBudgetBytes(): Long =
    RUNTIME_NODE_TABLE_BYTES +
        RUNTIME_STMT_ENTRY_BUDGET.toLong() * RUNTIME_STMT_ENTRY_BYTES +
        RUNTIME_STMT_PIN_BUDGET.toLong() * RUNTIME_STMT_PIN_ENTRY_BYTES

/**
 * 单张字符串表数据块的映射上限（128 MiB）。
 *
 * 字符串表是**随机访问**（同一条原文被上千条语句共用），按 8 MiB 分块会让几乎每次取值都
 * 是一次 mmap/munmap —— 全量产物的语句池局部表数据 104,923,457 B（1,679,631 项），实测
 * 装载 123 s、多分配 ~485 MiB。所以表数据**整块映射**：地址空间 = 表大小，堆 = 0。
 * 超过上限（本语料没有）时退回 8 MiB 分块（[WINDOW_BYTES]）：变慢但不会因为地址空间不足
 * 直接失败 —— 分块大小与 [MAX_TABLE_WINDOW_BYTES] 的「整块/分块」判定都收在
 * [stringTableWindowChunk] 一处（CMP-22：注释与实现必须同式）。
 */
internal const val MAX_TABLE_WINDOW_BYTES: Int = 128 shl 20

/**
 * 单张字符串表数据块的**映射块大小**（CMP-22 的注释与实现对齐点）。
 *
 * - `dataBytes <= MAX_TABLE_WINDOW_BYTES`：整块映射（随机访问不换块；全量语料语句段局部表
 *   104,923,457 B 走这条）；
 * - 超过上限：退回 [WINDOW_BYTES]（8 MiB）分块，地址空间峰值不再等于表大小。
 *
 * 旧实现这里传的是 `minOf(dataLen, MAX_TABLE_WINDOW_BYTES)` ⇒ 超限时窗口仍是 128 MiB，
 * 与 KDoc 承诺的「8 MiB 分块」相反（BOARD CMP-22 的第二半）。
 */
internal fun stringTableWindowChunk(dataBytes: Int): Int =
    if (dataBytes <= MAX_TABLE_WINDOW_BYTES) dataBytes else WINDOW_BYTES

/**
 * 「这张串表的数据块可以整块 pin 进一份映射吗」（CMP-19 的释放前提）。
 *
 * 只有整块 pin 住的表才能在**关掉产物通道之后**继续随机取值：窗口不在当前映射块里就要
 * 再 `channel.map` 一次，而通道已关 ⇒ `映射已关闭` 异常（惰性解码当场断）。
 * 超过 [MAX_TABLE_WINDOW_BYTES] 时窗口按 [WINDOW_BYTES]（8 MiB）换块（地址空间策略，见
 * [MAX_TABLE_WINDOW_BYTES] 与 [stringTableWindowChunk]），此时**不** pin、也不许关通道
 * —— 宁可多留一个 fd。
 *
 * 空表不算 pin：它没有任何字节要读，本来就不碰通道（[LazyStatementRecords.releaseMmap]
 * 把这一档当「无回读」处理）。
 */
internal fun canPinStringTable(dataBytes: Int): Boolean = dataBytes > 0 && dataBytes <= MAX_TABLE_WINDOW_BYTES

/**
 * 一段的只读映射视图：`[start, end)` 是段区间，实际映射按 [chunk] 分块，
 * 读到块外就从该绝对偏移重映射（不缓存、不池化，块引用随时可被 GC 回收）。
 *
 * 为什么按块而不是「整段一次映射」：全量语料的语句池单段 196,193,040 B，
 * 整段映射在 32 位进程里会白占一半地址空间；按块后地址空间峰值与段大小解耦。
 * 顺序读的记录流用 [WINDOW_BYTES]；随机读的字符串表数据区用整块（见
 * [MAX_TABLE_WINDOW_BYTES] 与 [sibling]）。
 *
 * ## 读序陷阱（2026-10-20 实际踩过，全量产物第一处 8 MiB 重映射就炸）
 *
 * **不能写 `buf.get(offsetIn(pos, n), ...)`**：Kotlin 先取接收者 `buf`、再求参数，
 * 于是 `buffer` 拿到的是**重映射之前**的那个块，而 `offsetIn` 返回的是**新块**里的下标 0
 * —— 读到的字节来自旧窗口。小样本装得进一个块时完全看不出来；真实产物（表达式段 25 MB、
 * 语句段 196 MB）第一次跨块就解出乱字节（表现为「字符串表第 N 项不是合法 UTF-8」）。
 * 所以每个方法都先把 `offsetIn` 的结果落进局部变量，再读 [buf]。
 */
internal class SectionWindow private constructor(
    private val file: MappedErbc,
    private val start: Int,
    private val end: Int,
    private val chunk: Int,
    /**
     * **整段预映射**的只读缓冲（M10-MEM 惰性语句池用）；null = 按 [chunk] 换块。
     *
     * 传了它就不再换块：[base]/[limit] 直接铺满这份缓冲覆盖的偏移区间
     * （[pinnedFrom] 起），任何落在其中的绝对偏移都走命中快路径。惰性池要的就是这个 ——
     * 按需解码的下标是跳着的，每次跳回文件都换一块 8 MiB 窗口会把 mmap 塞进取指路径；
     * `MappedCodeSource` 早就验证过「映射与 Program 同寿、通道可以关」这条路（M8-COD-EMAP）。
     * 堆内常驻 = 0，代价是一段地址空间（全量语料的语句段 196,193,040 B ≈ 187 MiB），
     * 见 [LazyStatementRecords] 类末的 TODO(verify)。
     */
    private val pinned: ReadWindow?,
    private val pinnedFrom: Int,
) {
    constructor(
        file: MappedErbc,
        start: Int,
        end: Int,
        chunk: Int = WINDOW_BYTES,
    ) : this(file, start, end, chunk, null, 0)

    /** 用一份已有的整段映射建窗口（[from] = 该缓冲第 0 字节对应的绝对偏移）。 */
    constructor(
        file: MappedErbc,
        start: Int,
        end: Int,
        pinned: ReadWindow,
        pinnedFrom: Int,
    ) : this(file, start, end, WINDOW_BYTES, pinned, pinnedFrom)

    /**
     * 同一段区间上的**另一个独立窗口**（游标与换块状态互不干扰）。
     *
     * 只给「同一份只读产物上的并行装载趟」用（装载期引用范围校验的函数记录条带）：
     * 每个线程拿一份自己的 fork，[buf]/[base]/[limit] 全部实例私有；
     * 共享的只有 [pinned] 那份只读映射（只读、无游标），因此不会互相踩。
     * 非 pinned 档各 fork 各自按 [chunk] 映射，地址空间开销与线程数成正比（条带数 ≤ 8）。
     */
    internal fun fork(): SectionWindow =
        if (pinned != null) SectionWindow(file, start, end, pinned, pinnedFrom)
        else SectionWindow(file, start, end, chunk)

    /**
     * 本窗口的**整段 pin** 是否覆盖 `[from, from + 4 × u32Count)`（MEM7 刀 C 的判据：
     * 一张只读偏移表能不能就地改从映射页直取）。
     *
     * 非整段 pin（按 [chunk] 换块的窗口）恒 false —— 那种窗口每次跳读都可能换一块，
     * 把运行期的随机取数面接到它上面等于把 mmap 塞进取指路径，而且 [closeUnderlying]
     * 之后就再也换不了块。覆盖判定用 `pinnedFrom + limit`（pin 的真实区间），
     * 不是本窗口的 `[start,end)` —— 惰性档的段 pin 从段首铺起，而串池偏移表在记录区之前。
     */
    /**
     * 本窗口是不是**整段 pin**（一次映射铺满，运行期取值不再换块）。
     *
     * 这是 [closeUnderlying] 安全性的唯一判据：非整段 pin 的窗口每次跳读都可能要
     * `channel.map` 一次，通道关掉之后就再也补不了块 ⇒ 运行期取用当场抛「映射已关闭」。
     * 与 [pinnedCovers] 的区别：本属性只回答「窗口自己不换块」，不涉及具体区间。
     */
    internal val isPinnedWhole: Boolean get() = pinned != null

    /** 只读产物文件路径（原生扁平块构建器据此打开自己的映射视图）。 */
    internal val sourcePath: String get() = file.path.toString()

    internal fun pinnedCovers(
        from: Int,
        u32Count: Int,
    ): Boolean {
        val pin = pinned ?: return false
        if (u32Count <= 0 || from < pinnedFrom) return false
        return from.toLong() + u32Count.toLong() * 4L <=
            pinnedFrom.toLong() + pin.limit.toLong()
    }

    private var base = if (pinned == null) 0 else pinnedFrom
    private var limit = if (pinned == null) 0 else pinnedFrom + pinned.limit
    // 当前块窗口（端口类型）。非整段 pin 时首块在 offsetIn 未命中分支映射；命中分支沿用既有块。
    private var buf: ReadWindow? = pinned

    /** offsetIn 之后取当前块；正常装载路径下 offsetIn 必已赋值，null 只可能是编程错误。 */
    private val current: ReadWindow
        get() = checkNotNull(buf) { "SectionWindow 窗口尚未映射" }

    /**
     * 保证 `[pos, pos + n)` 落在当前块里；不在就从 [pos] 起重映射一块够长的。
     * 整段预映射时（见构造参数）永远命中，走不到换块分支。
     */
    private fun offsetIn(pos: Int, n: Int): Int {
        if (pos >= base && pos.toLong() + n <= limit.toLong()) return pos - base
        val want = maxOf(chunk.toLong(), n.toLong())
        val to = minOf(end.toLong(), pos.toLong() + want, file.byteSize.toLong()).toInt()
        val mapped = file.mapWindow(pos, maxOf(to, pos + n))
        buf = mapped
        base = pos
        limit = base + mapped.limit
        return pos - base
    }

    fun byteAt(pos: Int): Int {
        val i = offsetIn(pos, 1)
        return current.get(i).toInt() and BYTE_MASK
    }

    fun u16At(pos: Int): Int {
        val i = offsetIn(pos, 2)
        return (current.get(i).toInt() and BYTE_MASK) or
            ((current.get(i + 1).toInt() and BYTE_MASK) shl BITS_PER_BYTE)
    }

    fun u32At(pos: Int): Int {
        val i = offsetIn(pos, 4)
        return (current.get(i).toInt() and BYTE_MASK) or
            ((current.get(i + 1).toInt() and BYTE_MASK) shl BITS_PER_BYTE) or
            ((current.get(i + 2).toInt() and BYTE_MASK) shl SHIFT_16) or
            ((current.get(i + U32_LAST_INDEX).toInt() and BYTE_MASK) shl SHIFT_24)
    }

    fun i64At(pos: Int): Long {
        val i = offsetIn(pos, 8)
        var x = 0L
        for (k in I64_LAST_INDEX downTo 0) {
            x = (x shl BITS_PER_BYTE) or (current.get(i + k).toLong() and BYTE_MASK_LONG)
        }
        return x
    }

    /**
     * 把 `[pos, pos + len)` 读进调用方的复用缓冲（[StreamStringTable] 的逐条解码走这里）。
     *
     * 为什么不每次新分配 `ByteArray`：全量产物要取上千万次字符串（语句原文 + 变量名 + 运算符名），
     * 每次一个新数组实测让装载期总分配多出 ~950 MiB、装载时间从秒级涨到 114 s
     * （2026-10-20 实测）。缓冲由调用方持有，读到的字节与逐次分配逐字相同。
     */
    fun readInto(
        pos: Int,
        len: Int,
        dst: ByteArray,
    ) {
        if (len == 0) return
        val i = offsetIn(pos, len)
        // 端口绝对批量读：等价旧 duplicate().position(i).get(dst, 0, len)，零拷贝、不移动共享游标；
        // JVM 适配内部用 duplicate 只读副本实现，不分配目标字节数组（dst 由调用方持有）。
        current.readInto(dst, 0, len, i)
    }

    /**
     * 同一段区间里的**另一个独立窗口**（窗口游标互不干扰）。
     *
     * 为什么必须分开：一张字符串表的数据区在段首附近，而记录游标一路向段尾推进；共用一个窗口时
     * 每读一条字符串就要把记录游标刚映射的块换掉、读完再换回来 —— 实测全量产物上变成
     * 「每条记录两次 mmap/munmap」，装载 943 s、分配 7.5 GiB（2026-10-20 实测）。
     * 拆成两个窗口后两边各自推进。
     *
     * @param from 新窗口的起点（字符串表数据区首字节）
     * @param end 新窗口的上界（数据区末字节）
     * @param chunk 单次映射的字节数；字符串表传 [stringTableWindowChunk] 的结果（≤128 MiB 整块，
     *   超过则 8 MiB 分块），记录流用默认 [WINDOW_BYTES]
     */
    fun sibling(
        from: Int,
        end: Int = this.end,
        chunk: Int = WINDOW_BYTES,
    ): SectionWindow {
        val shared = pinned
        // 整段预映射的表共享同一份缓冲（base 仍从 pinnedFrom 起算）：串池随机取值
        // 因此也永远不会换块。
        if (shared != null) return SectionWindow(file, from, end, shared, pinnedFrom)
        return SectionWindow(file, from, end, chunk)
    }

    /**
     * 同一段区间里**整块预映射**的窗口（CMP-19 的 pin 动作），建不出来返回 null。
     *
     * 只给「关通道之后还要回读」的那一张表用（惰性档的语句段局部串表）：一次 `mapWindow`
     * 把 `[from, from + len)` 全铺上，此后无论正读、回读还是跳读都不会再换块，所以
     * [MappedErbc.close] 之后照样能取值。
     *
     * 拒绝条件两条，任一成立就返回 null（调用方据此**不**关通道）：
     * - 数据块超过 [MAX_TABLE_WINDOW_BYTES]（地址空间策略，见 [canPinStringTable]）；
     * - `mapWindow` 抛异常（通道已关 / 段越界）。
     */
    fun pinnedSibling(
        from: Int,
        len: Int,
    ): SectionWindow? {
        if (!canPinStringTable(len)) return null
        return try {
            SectionWindow(file, from, from + len, file.mapWindow(from, from + len), from)
        } catch (_: RuntimeException) {
            null
        }
    }

    /**
     * 关掉本窗口底下的产物通道（CMP-19 的释放动作；幂等）。
     *
     * 只允许在「本段所有回读都落在 pin 住的映射里」时调用 —— 关通道不 unmap，
     * 已建映射继续可读（JVM 语义，见 [MappedErbc.close]），但没有 pin 住的部分之后
     * 再读就会撞 `映射已关闭`。
     */
    fun closeUnderlying() {
        file.close()
    }

    private companion object {
        /** 小端线格式单字节无符号掩码。 */
        private const val BYTE_MASK: Int = 0xFF

        /** 每字节位数，小端拼装的移位步长。 */
        private const val BITS_PER_BYTE: Int = 8

        private const val SHIFT_16: Int = BITS_PER_BYTE * 2
        private const val SHIFT_24: Int = BITS_PER_BYTE * 3

        /** u32 末字节下标（小端第 4 字节）。 */
        private const val U32_LAST_INDEX: Int = 3

        /** i64 最高字节下标（小端第 8 字节）。 */
        private const val I64_LAST_INDEX: Int = 7

        /** i64 小端拼装的 Long 字节掩码。 */
        private const val BYTE_MASK_LONG: Long = 0xFFL
    }
}

/**
 * 批量表分配上界守卫：字节数超过 JVM 单数组上界时抛解码异常，避免 `toInt()` 截断成小数组后
 * 解释循环越界。Long 乘法在 [StreamCursor.u32Array] 里防了溢出，这里再卡 Int.MAX 上界。
 */
internal object ErbcArraySizeGuard {
    fun requireMaxArrayBytes(bytes: Long, what: String, offset: Int) {
        if (bytes > Int.MAX_VALUE) {
            throw ErbcDecodeException(
                offset,
                "$what 计数对应 $bytes 字节，超出单个数组上界 ${Int.MAX_VALUE}（每项 4 字节）",
            )
        }
    }
}

/**
 * 与 `core/code/ErbcFormat.kt` 的 `ErbcCursor` **逐方法同构**：读序、越界消息
 * （「X 需要 n 字节，文件只剩 R 字节（总长 N）」里的 N 取**文件**长度）、
 * `count()` 的负值与「大于剩余字节数」两条判定全部同口径。
 *
 * 唯一有意的差异：判界用 Long 运算（`pos + n` 不会在 2 GiB 附近被 Int 溢出吞掉）。
 */
internal class StreamCursor(
    private val win: SectionWindow,
    start: Int,
    private val fileSize: Int,
) {
    var pos: Int = start
        private set

    /** 本游标所在的段窗口（字符串表切片用）。 */
    val window: SectionWindow get() = win

    val remaining: Int get() = fileSize - pos

    /**
     * 把游标直接推进到 [position]（不读字节、不做判界）。
     *
     * 只给「批量扫描器代读」用：扫描器（[BulkScanCursor]）已在堆内缓冲上按**同一读序**
     * 消费到 [position]，这里把游标同步到那个终点，后续 [skip] / [view] / [u32Array] 的
     * 行为与逐字段读完一遍之后相同。等价性由扫描器自己的 `need()` 判定保证。
     */
    internal fun advanceTo(position: Int) {
        pos = position
    }

    private fun need(n: Int, what: String) {
        if (n < 0 || pos.toLong() + n > fileSize.toLong()) {
            throw ErbcDecodeException(pos, "$what 需要 $n 字节，文件只剩 $remaining 字节（总长 $fileSize）")
        }
    }

    fun u8(): Int {
        need(1, "u8")
        val v = win.byteAt(pos)
        pos += 1
        return v
    }

    fun bool(): Boolean = u8() != 0

    fun u16(): Int {
        need(2, "u16")
        val v = win.u16At(pos)
        pos += 2
        return v
    }

    /** u32 按 Int 原样取回（可为负；无符号语义由调用方判）。 */
    fun u32(): Int {
        need(4, "u32")
        val v = win.u32At(pos)
        pos += 4
        return v
    }

    /**
     * 批量读 [count] 个小端 u32（偏移表 / 下标表专用，2026-10-24 装载提速）。
     *
     * 逐项 [u32] 在真机上是「每项一次 `SectionWindow.u32At` = 一次换块判定 + 4 次映射读」；
     * 全量产物段 2 的局部串池偏移表有 167 万项，逐项读实测 ~270 ms。这里一次
     * [SectionWindow.readInto] 把整块搬进堆内 `ByteArray`，再用手写小端循环解释
     * （与 [CodeSource] 的页批量拷贝同一招），量级降到几十毫秒。
     *
     * 判界口径与逐项读**逐字相同**：先按 `count * 4` 卡一次（溢出用 Long），不够就由同一条
     * [need] 抛「u32 需要 4 字节，文件只剩 N 字节」；调用方（如 `readStringTable`）本来就会
     * 在这之前用更具体的文案挡一次截断，所以畸形产物的报错点/文案不变。
     */
    fun u32Array(count: Int, what: String = "u32 表"): IntArray {
        if (count < 0) need(U32_WIRE_BYTES, what)
        val bytes = count.toLong() * U32_WIRE_BYTES.toLong()
        if (bytes > remaining.toLong()) need(U32_WIRE_BYTES, what)
        ErbcArraySizeGuard.requireMaxArrayBytes(bytes, what, pos)
        val n = bytes.toInt()
        if (n == 0) return IntArray(0)
        val raw = ByteArray(n)
        win.readInto(pos, n, raw)
        val out = IntArray(count)
        var b = 0
        var i = 0
        while (i < count) {
            out[i] = (raw[b].toInt() and 0xFF) or
                ((raw[b + 1].toInt() and 0xFF) shl 8) or
                ((raw[b + 2].toInt() and 0xFF) shl 16) or
                ((raw[b + 3].toInt() and 0xFF) shl 24)
            b += 4
            i++
        }
        pos += n
        return out
    }

    fun i32(): Int = u32()

    /**
     * 计数类字段：u32 落在负半轴即畸形；大于「到文件尾的剩余字节数」同样畸形。
     *
     * [minBytesPerItem] 与 `ErbcFormat.ErbcCursor.count` 同口径：按元素最小字节宽度
     * 在**分配之前**卡死上界（LongArray 8 / IntArray 4 / 串表项 4 …），畸形计数
     * 不会撑出远超文件大小的数组。
     */
    fun count(
        what: String,
        minBytesPerItem: Int = 1,
    ): Int = countAt({ what }, minBytesPerItem)

    /**
     * [count] 的**惰性文案**版本：`what` 只在判界失败时求值。
     *
     * 存在理由（装载 churn 的同型面）：逐条记录那几处写的是 `"函数 $name 的标签数"` ——
     * 那句拼接在**成功路径**上也会为 11 万条函数记录各造一个短命 String。判界口径与
     * 字符串版**同一个实现**（[countAt]），只有文案求值时机不同 ⇒ 报错点/文案逐字不变。
     */
    fun count(
        what: () -> String,
        minBytesPerItem: Int = 1,
    ): Int = countAt(what, minBytesPerItem)

    private fun countAt(what: () -> String, minBytesPerItem: Int): Int {
        val v = u32()
        if (v < 0) decodeFail(pos - U32_WIRE_BYTES, "${what()} 计数越界(u32=$v)")
        if (v > remaining) decodeFail(pos - U32_WIRE_BYTES, "${what()} 计数($v)大于剩余字节数($remaining)")
        if (minBytesPerItem > 1) {
            val need = v.toLong() * minBytesPerItem
            if (need > remaining) {
                decodeFail(
                    pos - U32_WIRE_BYTES,
                    "${what()} 计数($v)至少需要 $need 字节（每项 ≥ $minBytesPerItem 字节），剩余 $remaining 字节",
                )
            }
        }
        return v
    }

    fun i64(): Long {
        need(8, "i64")
        val v = win.i64At(pos)
        pos += 8
        return v
    }

    fun f64(): Double = Double.fromBits(i64())

    fun skip(n: Int) {
        need(n, "skip")
        pos += n
    }

    /** 跳过 [n] 字节并返回该段起点（同 `ErbcCursor.view`：判界后只前进）。 */
    fun view(
        n: Int,
        what: String,
    ): Int {
        need(n, what)
        val from = pos
        pos += n
        return from
    }
}

/**
 * 段 2 / 段 3 节点边界扫描专用的**批量读游标**：读序、判界与报错文案与 [StreamCursor] 逐字同构，
 * 差别只在介质 —— 每次从映射窗口搬一块进堆内 `ByteArray`，字段解释在堆内数组上做。
 *
 * 动机：逐字段版每读一个 u32 就是一次 `SectionWindow.u32At`（一次换块判定 + 4 次映射读），
 * 段 2 节点表 24.4 MB / 898,118 条即 ~2400 万次单字节 `ByteBuffer.get`，是装载主杆。
 * 同型先例见 [StreamCursor.u32Array] 与 `CodeSource.readPageInto`（后者一页 4096 次绝对读
 * 实测占 VM 线程采样 39%，改成一次 `get(byte[])` 拷贝后降到 memcpy 级）。
 *
 * 保真口径：块重灌只发生在**字段边界**（[need] 先卡住 `n <= fileSize - pos`），因此字节读的
 * 地址序列与逐字段版完全相同 —— 截断、未知标签、串表下标越界、子下标越界仍在同一字节位置
 * 抛同一句话。扫描结束后由调用方用 [StreamCursor.advanceTo] 把原游标推进到同一终点。
 */
internal class BulkScanCursor(
    private val win: SectionWindow,
    private val fileSize: Int,
    start: Int,
) {
    var pos: Int = start
        private set

    val remaining: Int get() = fileSize - pos

    /** 当前块覆盖 `[blockStart, blockStart + blockLen)`；`blockLen == 0` = 还没有有效块。 */
    private val block = ByteArray(SCAN_BLOCK_BYTES)
    private var blockStart = 0
    private var blockLen = 0

    private fun need(n: Int, what: String) {
        if (n < 0 || pos.toLong() + n > fileSize.toLong()) {
            throw ErbcDecodeException(pos, "$what 需要 $n 字节，文件只剩 $remaining 字节（总长 $fileSize）")
        }
    }

    /** 保证 `[pos, pos+n)` 落在块内，返回 `pos` 在块内的下标（必要时从当前 pos 整块重灌）。 */
    private fun index(n: Int): Int {
        val i = pos - blockStart
        if (i >= 0 && i + n <= blockLen) return i
        val len = if (fileSize - pos < SCAN_BLOCK_BYTES) fileSize - pos else SCAN_BLOCK_BYTES
        if (len > 0) win.readInto(pos, len, block)
        blockStart = pos
        blockLen = len
        return 0
    }

    fun u8(): Int {
        need(1, "u8")
        val i = index(1)
        val v = block[i].toInt() and BYTE_MASK
        pos += 1
        return v
    }

    fun bool(): Boolean = u8() != 0

    /** u32 按 Int 原样取回（可为负；无符号语义由调用方判），与 [StreamCursor.u32] 同口径。 */
    fun u32(): Int {
        need(U32_BYTES, "u32")
        val i = index(U32_BYTES)
        val b = block
        val v = (b[i].toInt() and BYTE_MASK) or
            ((b[i + 1].toInt() and BYTE_MASK) shl BITS_PER_BYTE) or
            ((b[i + 2].toInt() and BYTE_MASK) shl (BITS_PER_BYTE * 2)) or
            ((b[i + U32_LAST_INDEX].toInt() and BYTE_MASK) shl SHIFT_24)
        pos += U32_BYTES
        return v
    }

    fun i32(): Int = u32()

    fun i64(): Long {
        need(I64_BYTES, "i64")
        val i = index(I64_BYTES)
        var v = 0L
        for (k in I64_BYTES - 1 downTo 0) {
            v = (v shl BITS_PER_BYTE) or (block[i + k].toLong() and BYTE_MASK.toLong())
        }
        pos += I64_BYTES
        return v
    }

    /**
     * 计数类字段：三条判定与 [StreamCursor.count] **逐字相同**（含报错位置 `pos - 4`、
     * 负值 / 大于剩余字节数 / 按元素最小字节宽度卡上界）。
     */
    fun count(
        what: String,
        minBytesPerItem: Int = 1,
    ): Int {
        val v = u32()
        if (v < 0) failCount("$what 计数越界(u32=$v)")
        if (v > remaining) failCount("$what 计数($v)大于剩余字节数($remaining)")
        if (minBytesPerItem > 1) {
            val needBytes = v.toLong() * minBytesPerItem
            if (needBytes > remaining) {
                failCount("$what 计数($v)至少需要 $needBytes 字节（每项 ≥ $minBytesPerItem 字节），剩余 $remaining 字节")
            }
        }
        return v
    }

    /**
     * 三条畸形判定共用出口：报错位置回退到 u32 头（`pos - 4`），与 [StreamCursor.count] 同口径。
     * 返回类型是 [Nothing]，调用点因此不需要再写 `throw`。
     */
    private fun failCount(message: String): Nothing {
        throw ErbcDecodeException(pos - COUNT_HEAD_BYTES, message)
    }

    private companion object {
        /** 块大小：64 KiB（段 2 / 段 3 各一个实例，常驻 128 KiB，扫描结束即可回收）。 */
        const val SCAN_BLOCK_BYTES = 64 * 1024

        /** 单字节掩码（与本文件 `SectionWindow.u32At` 的拼接口径同源）。 */
        const val BYTE_MASK = 0xFF

        /** u32 / i64 的字节宽度。 */
        const val U32_BYTES = 4
        const val I64_BYTES = 8

        /** 小端拼接的每字节移位步长 / 第 4 字节的移位量。 */
        const val BITS_PER_BYTE = 8
        const val SHIFT_24 = BITS_PER_BYTE * 3

        /** u32 最后一个字节相对首字节的下标。 */
        const val U32_LAST_INDEX = 3

        /** `count()` 报错位置相对游标的回退量：u32 头已消费 4 字节。 */
        const val COUNT_HEAD_BYTES = 4
    }
}

/**
 * 段内局部字符串表（布局见规约 §5.1）：堆上只放 `count+1` 个偏移，条目现取现切。
 *
 * 与 `ErbcFormat.kt` 的 `ErbcStringView` 同两条报错（下标越界报 -1、非法 UTF-8 报
 * 表内相对偏移），区别只是数据块留在映射窗口里而不是先复制成 `ByteArray`。
 * [win] 是**数据区自己的窗口**（[SectionWindow.sibling]），不与记录游标抢同一个块。
 */
internal class StreamStringTable(
    private val win: SectionWindow,
    private val dataFrom: Int,
    /**
     * 堆上那张 `count + 1` 偏移表；**null = 偏移表已改成映射页的稀疏分块 [BlockU32s]**（MEM7 刀 C，
     * 见 [useMappedOffsets]）。构造时恒非 null（装载期的单调性/首末偏移校验要逐条读），
     * 只有「偏移表正好落在一张已经整段 pin 住的映射页上」的表才会在收尾把这张数组弃掉。
     */
    private var offsets: IntArray?,
    /** 计量计数器（生产路径为 null）；只记解码次数/字节，不参与取值。 */
    private val stats: DecodeStats? = null,
    /**
     * 是否备忘（默认是）。
     *
     * 惰性语句池（M10-MEM）把这一张表的 [cache] 关掉：备忘表会把**每一条被解过的原文**钉住，
     * 而全量产物的语句段局部池正是那 131.0 MiB「statements.raw 原文」
     * （perf-report §2）；索引趟解完即弃语句，若还留着原文，按需解码就省不出内存。
     * 关掉之后同一条原文会被重复解码（实测平均每项 3.65 次），换来的是「只有真跑到的语句
     * 才为它的字符串付内存」—— 取值语义逐字不变（[StrictUtf8] 的解码结果与两条报错同口径）。
     */
    private val memoize: Boolean = true,
    /**
     * 本表的数据块是否已经**整块 pin 在一份映射里**（CMP-19）。
     *
     * true ⇒ 关掉产物通道之后仍可随机取值（不会换块）；false ⇒ 运行期还可能 `channel.map`，
     * 宿主据此拒绝释放通道。判定与构造同源：见 [SectionWindow.pinnedSibling] 与
     * [canPinStringTable]。
     */
    val channelFree: Boolean = false,
    /**
     * 偏移表区在产物文件里的绝对起点与项数（MEM7 刀 C 的接线坐标；项数 = [count] + 1）。
     * 由 [readStringTable] 一次性算好，[useMappedOffsets] 据此在映射页上定位。
     */
    val indexFrom: Int = 0,
    val indexEntries: Int = 0,
    /** 数据块字节数（诊断/装置读数；原形态可由偏移表末项推出，映射形态推不出 ⇒ 显式带上）。 */
    val dataBytes: Int = 0,
) {
    /** 条目数（= 偏移表项数 − 1）；构造期定死，之后偏移表换形态也不变。 */
    private val entryCount: Int = (offsets?.size ?: indexEntries) - 1

    val count: Int get() = entryCount

    /** 偏移表改走分块映射直取后的读数面（null = 还在用堆上那张数组）。 */
    private var offsetBlocks: BlockU32s? = null

    /** 灌块用的窗口（[threadView] 要各线程一份游标，故把窗口本体留着）。 */
    private var indexWin: SectionWindow? = null

    /** 逐条解码的复用缓冲（只有超过它的那条字符串才扩一次）。实例字段，不是静态可变全局。 */
    private var scratch = ByteArray(0)

    /**
     * 第 [i] 个偏移。**判界一律在取数之前**（与 [get] 的下标判定同口径）：堆上数组与分块表
     * 越界都抛 [IndexOutOfBoundsException]，两条都不许把「越界读」吞成 0。
     */
    private fun offAt(i: Int): Int {
        offsets?.let { return it[i] }
        return offsetBlocks?.get(i)
            ?: throw ErbcDecodeException(-1, "字符串表偏移表未驻留也未接映射块表（内部接线错误）")
    }

    /**
     * 把堆上那张偏移表换成**分块映射直取**（MEM7 刀 C）。
     *
     * 只在 [window] 是整段 pin、且 pin 覆盖 `[indexFrom, indexFrom + 4 × indexEntries)` 时生效 ——
     * 生效即 `offsets = null`（那张 `count + 1` 的 IntArray 随即成为垃圾），此后取值走
     * [BlockU32s]：块第一次被碰到时从同一条映射页一次灌满（**不新增映射、不新增 fd、
     * 不改容器格式**），之后就是数组直取。
     * 条件不成立（换块窗口 / 覆盖不到）返回 false 并原样保留堆上数组。
     *
     * **幂等只看 [offsetBlocks]**（真产物首跑抓出来的接线洞，2026-10-28）：装载期的并行校验趟
     * 用 [threadView]，视图是**带着 `offsets = null` 构造**出来的 —— 若这里再看一眼
     * `offsets == null` 就当「已经接过」返回 true，视图就既没有堆上数组也没有块表，
     * 取值直接撞 [offAt] 的「内部接线错误」。合成样本量不到这一条（校验趟只在真实产物的
     * 并行分带上跑），所以判据只钉在 `offsetBlocks` 这一个真状态上。
     *
     * @return true = 偏移表已改成稀疏分块（装载后堆上只剩块位表）
     */
    internal fun useMappedOffsets(window: SectionWindow): Boolean {
        if (offsetBlocks != null) return true
        if (indexEntries <= 0 || !window.pinnedCovers(indexFrom, indexEntries)) return false
        indexWin = window
        offsetBlocks = BlockU32s(window.fork(), indexFrom, indexEntries)
        offsets = null
        return true
    }

    /** 分块表的已灌块数（perf 装置与判据用例经 [offsetBlockTable] 取；不参与任何取值）。 */
    internal fun offsetBlockTable(): BlockU32s? = offsetBlocks

    /**
     * 条目 → 已解码 `String` 的备忘表（懒分配，一项 4 字节的引用槽）。
     *
     * 为什么值这一张表：语句段局部池 1,679,631 项在装载期被取 6,140,654 次
     * （`[erbc-alloc]` 实测），也就是说**平均每项被取 3.65 次** —— 函数名 / 运算符名 /
     * 变量名 / 高频语句原文都是同一项被上千条语句反复引用。以前每次取值都重新切字节
     * 再解码，重复出来的 `String` 实例还要各自常驻；备忘后同一下标恒返回同一实例。
     *
     * 为什么不担心「把无人引用的串也钉住」：这些条目本来就是写侧从 `Program` 的
     * 语句/表达式字段 intern 出来的，每个条目至少有一个落点，备忘只增加一个引用槽，
     * 不增加字符串本体。
     *
     * **例外**（[memoize] = false）：惰性语句池的表只服务索引趟与按需解码，钉住即前功尽弃，
     * 见构造参数。
     */
    private var cache: Array<String?>? = null

    /**
     * **短串备忘**（仅 `memoize = false` 的惰性档）：对 ≤ [SHORT_MEMO_MAX_BYTES] 的条目仍缓存解码结果。
     *
     * 为什么收窄而不是全开：全量备忘会把 131.0 MiB 的语句原文钉住（[memoize] 的 KDoc）。
     * 但惰性档实测「同一项平均被取 3.65 次」，其中**枚举名 / 变量名 / 运算符名 / 短语句原文**
     * 复用极高、单条又只有几字节 —— 它们才是重复解码的主要来源，而池子字节数被长原文占满。
     * 只按字节长度设闸，等于「用一个字节阈值把高频短串从 131 MiB 里切出来」。
     *
     * 上界两条：条目下标 < [SHORT_MEMO_ENTRY_LIMIT]（引用槽至多 1 MiB）且串长 ≤ 24 B。
     * 分配与写入都是引用写，竞态最坏重复分配一次，不影响取值语义。
     */
    private var shortCache: Array<String?>? = null

    /**
     * 短串备忘的上界（条目下标；**-1 = 用缺省 [SHORT_MEMO_ENTRY_LIMIT]**，0 = 整条快路关掉）。
     *
     * 诊断 / A-B 专用（PERF-STRMEMO）：缺省闸只覆盖语句段局部池的前 262,144 项，而池子
     * 实测 1,679,631 项 —— 放宽它 = 让更长段的下标也享受「解一次、之后同实例」，
     * 代价是引用槽与命中的短串本体常驻。写入时把已建的备忘表丢掉（旧表按旧上界分配，
     * 留着只会让新上界看不出来）。
     */
    internal var shortMemoLimitForDiag: Int = -1
        set(value) {
            if (field == value) return
            field = value
            shortCache = null
        }

    /** 生效的短串备忘上界（[shortMemoLimitForDiag] 未设时取缺省常量）。 */
    private val shortMemoLimit: Int
        get() = if (shortMemoLimitForDiag < 0) SHORT_MEMO_ENTRY_LIMIT else shortMemoLimitForDiag

    /**
     * **直接映射短串缓存**的槽数（0 = 关，走 [shortCache] 的下标截断档）。诊断 / A-B 专用。
     *
     * 存在理由（PERF-STRMEMO 桌面四档读数，2026-12-12）：[shortCache] 的闸按**下标**取前
     * 262,144 项，等于假设「池子前段的串才高频」—— 而串表下标是编译期写入顺序，与取用频次
     * 无关。同一组簇形长页上：闸关 162.6 µs/条、262k 截断 9.9、1M 4.9、2M（覆盖全表）3.7。
     * 放大闸有效，但代价是命中的短串本体常驻（2M 档约 +55 MiB）。
     *
     * 本条改成 `槽 = 下标 and (槽数 - 1)` 的**直接映射**：容量固定、命中由访问分布自己决定。
     * 槽数取 2 的幂；key 数组初值 -1 = 空槽（下标恒 ≥ 0，无歧义）。结构上不保证「同下标恒
     * 同实例」（撞槽会把旧项顶掉），但**取值语义不变** —— 每次命中的都是同一条下标解出的
     * 同一串字节，[get] 的判界与报错口径一字不改。
     *
     * **缺省改成开**（PERF-STRMEMO-MIN，2026-12-12 设备热态实测）：预热后按「档位轮转 ×
     * 三轮、min 与 avg 同时看」，直接映射 262,144 槽 8.65 µs/条（avg）、截断 262,144 档
     * 9.83、截断 1,048,576 档 9.79 —— 直映射省 12%，且槽表只要 2 MiB（截断 1M 档要常驻
     * 1M 个串本体）。注意这条结论只在**预热后**成立：同一组向量在 JIT 未编译时读出来是
     * 「三档无差 30 µs 上下」，之前据此判「只值 5%」是量错了状态。
     */
    internal var shortMemoDirectSlotsForDiag: Int = SHORT_MEMO_DIRECT_SLOTS
        set(value) {
            if (field == value) return
            field = value
            directKeys = null
            directVals = null
        }

    private var directKeys: IntArray? = null

    private var directVals: Array<String?>? = null

    /** 只做下标判界（与 [get] 的第一句同一条文案与位置），**不解码** —— 边界扫描趟用。 */
    internal fun checkIndex(i: Int) {
        if (i < 0 || i >= count) throw ErbcDecodeException(-1, "字符串表下标越界: $i（共 $count 项）")
    }

    operator fun get(i: Int): String {
        if (i < 0 || i >= count) throw ErbcDecodeException(-1, "字符串表下标越界: $i（共 $count 项）")
        val memo = if (!memoize) null else cache ?: arrayOfNulls<String>(count).also { cache = it }
        memo?.get(i)?.let {
            stats?.onStringHit()
            return it
        }
        // 惰性档的短串快路（见 [shortCache]）：命中即免解码、免分配。
        // 直接映射档优先（见 [shortMemoDirectSlotsForDiag]）：一槽一 key，撞槽即顶掉。
        val directSlots = if (memo == null) shortMemoDirectSlotsForDiag else 0
        if (directSlots > 0) {
            val keys = directKeys
                ?: IntArray(directSlots) { -1 }.also {
                    directKeys = it
                    directVals = arrayOfNulls(directSlots)
                }
            val slot = i and (directSlots - 1)
            if (keys[slot] == i) {
                stats?.onStringHit()
                return directVals!![slot]!!
            }
        }
        val shortLimit = if (memo == null) shortMemoLimit else 0
        if (memo == null && i < shortLimit) {
            val sc = shortCache
                ?: arrayOfNulls<String>(minOf(count, shortLimit)).also { shortCache = it }
            sc[i]?.let {
                stats?.onStringHit()
                return it
            }
        }
        val from = offAt(i)
        val len = offAt(i + 1) - from
        val s = if (len == 0) {
            stats?.onStringDecode(0)
            ""
        } else {
            if (scratch.size < len) scratch = ByteArray(maxOf(len, scratch.size * 2))
            win.readInto(dataFrom + from, len, scratch)
            stats?.onStringDecode(len)
            try {
                // 严格 UTF-8：手写结构校验 + `String` 快路径（每次省掉 CharsetDecoder/CharBuffer，
                // 见 [StrictUtf8]）；非法序列由 StrictUtf8 抛 common 失败信号。
                StrictUtf8.decode(scratch, 0, len)
            } catch (e: StrictUtf8DecodeException) {
                // 与 `ErbcFormat.kt` 的 ErbcStringView 同一收口：严格解码失败必须在装载层包成
                // ErbcDecodeException —— 否则它越过 ProgramLoader 的异常收口，
                // BootFailures.classify 会把畸形产物误判成 OTHER。
                throw ErbcDecodeException(from, "字符串表第 $i 项不是合法 UTF-8", e)
            }
        }
        if (memo != null) {
            memo.set(i, s)
        } else if (len <= SHORT_MEMO_MAX_BYTES) {
            if (directSlots > 0) {
                // 先写值再写 key：key 是唯一命中判据，顺序反了会让「旧 key + 新值」被读成命中。
                val keys = directKeys
                if (keys != null) {
                    val slot = i and (directSlots - 1)
                    directVals!![slot] = s
                    keys[slot] = i
                }
            } else {
                shortCache?.let { if (i < it.size) it[i] = s }
            }
        }
        return s
    }

    /**
     * 同一张表上的**线程私有视图**：共享偏移表与数据窗口区间（只读），各自一份
     * [scratch] 解码缓冲（[get] 的 `scratch` 是实例字段，跨线程共用会把字节混掉）。
     *
     * 只给装载期的并行校验趟用；备忘表关掉（校验趟解完即弃，钉住只会白占堆）。
     * 偏移表在分块直取形态时（MEM7 刀 C）视图**自己**开一块 `BlockU32s`：块位表与灌满的块
     * 都是视图私有的（`BlockU32s` 内部 fork 窗口 ⇒ 每条线程一份游标），共享的只有那份只读 pin。
     */
    internal fun threadView(): StreamStringTable {
        val view = StreamStringTable(
            win.fork(),
            dataFrom,
            // 堆上数组形态：只读共享（视图只读，不改表）；分块形态传 null，由下面的
            // useMappedOffsets 在视图自己的 fork 上另开一张 BlockU32s。
            offsets,
            null,
            memoize = false,
            channelFree,
            indexFrom,
            indexEntries,
            dataBytes,
        )
        if (offsets == null) {
            val w = indexWin ?: return view
            view.useMappedOffsets(w)
        }
        return view
    }
}

/**
 * 读一张字符串表（游标停在表首）；判定与 `ErbcFormat.kt` 的同名函数逐条一致，
 * 只多一条**偏移表字节数**的前置判界（见下）。
 *
 * `count` 在 [StreamCursor.count] 里只按「不超过到文件尾的剩余字节」判界，而这里随即
 * `IntArray(count + 1)` 是 4 B/槽：1 MB 的剩余字节可以声明 1,000,000 项、先申请 4 MB，
 * 之后 `u32()` 才逐个撞见文件结束。先要求 `(count + 1) * 4 <= remaining`，把分配
 * 压回「不超过实际存在的偏移表字节数」，畸形表在分配前就被拒。
 *
 * 越限时的报错**位置与文案**复刻「逐个 `u32()` 读到文件尾」的必然结果
 * （`StreamCursor.need` 的措辞），差分测试要求两条装载路径逐字一致，故不另起新文案。
 */
private fun readStringTable(
    cur: StreamCursor,
    stats: DecodeStats? = null,
    memoize: Boolean = true,
    /**
     * 是否在装载期把数据块**整块 pin 住**（CMP-19）：惰性档的语句段局部串表要这么干 ——
     * 这张表在第一次 `CALL` 之后仍会被回读，不 pin 就不敢关产物通道。
     * 其余表（全局串池 / 表达式段局部表）在装载期就被读成堆内列表，pin 了也没人再用。
     */
    pinWhole: Boolean = false,
): StreamStringTable {
    // 每项至少有 1 个 u32 偏移（count+1 张偏移表），先按 4 字节/项卡分配上界。
    val count = cur.count("字符串表项数", 4)
    val dataLen = cur.count("字符串表数据长度")
    val offsetBytes = (count.toLong() + 1L) * 4L
    if (offsetBytes > cur.remaining.toLong()) {
        val lastPos = cur.pos + (cur.remaining / 4) * 4
        throw ErbcDecodeException(
            lastPos,
            "u32 需要 4 字节，文件只剩 ${cur.remaining % 4} 字节（总长 ${cur.pos + cur.remaining}）",
        )
    }
    // 偏移表批量读（2026-10-24）：逐项 `cur.u32()` 在真机上是 ~270 ms 的长杆（167 万项），
    // 一次搬字节 + 堆内小端解释即可；截断判界由上面那条 `offsetBytes > remaining` 先挡。
    // MEM7 刀 C：这张数组只是**装载期的临时形态**（下面三条判定要逐条读），
    // 表落在已 pin 的整段映射页上时，构造完就地弃掉（`useMappedOffsets`）。
    val indexFrom = cur.pos
    val indexEntries = count + 1
    val offsets = cur.u32Array(indexEntries, "字符串表偏移表")
    if (count == 0) {
        if (dataLen != 0) throw ErbcDecodeException(cur.pos - 4, "空字符串表的数据长度应为 0，实为 $dataLen")
        // 空表没有字节要读 ⇒ 运行期不碰通道，按「无回读」放行（channelFree = true）
        return StreamStringTable(
            cur.window.sibling(cur.pos, cur.pos),
            cur.pos,
            offsets,
            stats,
            memoize,
            channelFree = true,
            indexFrom = indexFrom,
            indexEntries = indexEntries,
            dataBytes = 0,
        )
    }
    if (offsets[0] != 0) throw ErbcDecodeException(cur.pos - 4, "字符串表首偏移应为 0，实为 ${offsets[0]}")
    if (offsets[count] != dataLen) {
        throw ErbcDecodeException(cur.pos - 4, "字符串表末偏移(${offsets[count]})与数据长度($dataLen)不符")
    }
    for (i in 1..count) {
        if (offsets[i] < offsets[i - 1]) throw ErbcDecodeException(cur.pos - 4, "字符串表偏移非单调: $i")
    }
    val from = cur.view(dataLen, "字符串表数据")
    // CMP-19：惰性档的语句段局部串表在装载期整块 pin（见参数注释）。pin 不成就退回原形态，
    // 并把「运行期还会换块」如实报给宿主（channelFree = false ⇒ 不许关通道）。
    val pinned = if (pinWhole) cur.window.pinnedSibling(from, dataLen) else null
    val table = StreamStringTable(
        pinned ?: cur.window.sibling(from, from + dataLen, stringTableWindowChunk(dataLen)),
        from,
        offsets,
        stats,
        memoize,
        channelFree = pinned != null,
        indexFrom = indexFrom,
        indexEntries = indexEntries,
        dataBytes = dataLen,
    )
    // 游标本就在**整段 pin** 的窗口上（段 4 函数名表、段 8 形参名表都是这种）⇒ 偏移表就地转映射页。
    // 段 2 / 段 3 的偏移表在装载期用的游标是换块窗口，pin 是**之后**由解码器在主线程铺的
    // （`decodeProgram` 的 `mapWindow(sectionFrom, sectionEnd)`），那两处各自补一次
    // [StreamStringTable.useMappedOffsets]。
    table.useMappedOffsets(cur.window)
    return table
}

/**
 * 装载分段 mark 的公开接缝（M10-MEM）。
 *
 * ## 为什么要有它（不是又一套计量装置）
 *
 * 装载期埋点原本只有宿主那五段（`preflight` / `program` / `meta` / `session` / `ready`），
 * 而 M8-DEVICE-BOOT 实测的 OOM 恰好发生在 `load.program` **段内部**
 * （`ErbcStreamDecoder.decodeProgram`），失败屏的峰值行因此只能显示上一段的读数。
 * 本接缝让解码器在**每个段边界**与**索引趟的每个大块**回调宿主：宿主在自己的 mark 实现里
 * 采样（`app/LoadTrace.mark` 已经是这个形状），峰值归属就落在真正出事的那一段上。
 *
 * core 层只报段名、**不采样**（采样口径归宿主，两处采样会互相打脸），
 * 也不改变任何读取/校验路径：生产路径不传 ⇒ 每次调用只是一次空判。
 * 与内部的 [LoadStageSink]（分配剖析装置）分工不同：那个带计数、只给 perf 测试用，
 * 这个只带段名、给装机装载链用。
 */
fun interface LoadStageMark {
    /** 段名（[LoadStages] 的常量 + `program.` 前缀；索引趟按大块追加 `k/8` 序号）。 */
    fun onStage(stage: String)
}

/**
 * 流式解码器：持有一份 [MappedErbc]（段表已解析、段布局已由调用方校验），
 * 每段各自开窗口解码，解码结果与 [ErbcReader] 对同一份字节逐字段相同。
 */
/**
 * 流式副本：段 7 调用点实参表。与 `ErbcReader.kt:readCallArgs` 逐条判定一致
 * （`ErbcCursor` → `StreamCursor`，`ErbcStringView` → `StreamStringTable`）。
 *

 * 站点 pc 是**绝对** pc（写侧按 CodeBuilder.declareCallArgs 的原值落盘），合法区间是
 * `[pcFrom, pcFrom + instructionCount)`；无基线（[pcFrom] = 0）时与 `[0, instructionCount)`
 * 逐位相同（`ErbcReader.readCallArgs` 的同一条区间口径）。
 *
 * **MEM9 刀 1：建的是 [CallArgIndex.Builder]，不是 `LinkedHashMap`。**
 * 判定/报错/读序与 `ErbcReader` 那份逐字相同（每条 `cur.*` 的顺序、位置、文案一个字节没动），
 * 换掉的只是「登记容器」：旧写法把 151,120 个站点登记进 `LinkedHashMap<Int, List<CallArg>>`
 * （节点 40 B + 装箱 `Integer` 键 16 B + 桶数组 4 B/槽 ≈ 9.1 MiB），`Program` 构造时
 * [canonicalCallArgs] 再去重成**第二张** LinkedHashMap、`callArgsPcs`/`callArgsVals`
 * 再复制**第三份索引**（mem7 探针 §1 的「段7 桶 10.7 MiB」）。
 * 现在解码趟边读边归一（`CallArg` 结构 / 实参表序列，同一套「首个到达者当代表」），
 * 出来的就是那两张平行数组 —— 装载期与稳态都不再有任何 Map 壳。
 */
private fun readCallArgs(
    cur: StreamCursor,
    /** 合法 pc 下界（本段第一条指令的绝对 pc；全量产物 = 0，与 `ErbcReader.readCallArgs` 同参）。 */
    pcFrom: Int,
    instructionCount: Int,
    stats: DecodeStats? = null,
): CallArgIndex {
    val siteCount = cur.count("调用点条数", 8)
    val totalArgCount = cur.count("实参总数")
    val names = readStringTable(cur, stats)
    val out = CallArgIndex.Builder()
    var seenArgs = 0
    var prevPc = -1
    for (i in 0 until siteCount) {
        val at = cur.pos
        val pc = cur.u32()
        if (pc < pcFrom || pc >= pcFrom + instructionCount) {
            throw ErbcDecodeException(at, "第 $i 个调用点 pc=$pc 越界（指令数 $instructionCount）")
        }
        if (pc <= prevPc) {
            throw ErbcDecodeException(at, "调用点 pc 未严格升序：$pc 紧跟 $prevPc（同一 pc 只能有一份实参表）")
        }
        prevPc = pc
        // 每条实参记录 = position 4 + bucket 4 + flags 1 + name 4 = 13 字节。
        val argCount = cur.count("调用点 pc=$pc 的实参个数", 13)
        if (argCount == 0) {
            throw ErbcDecodeException(cur.pos - 4, "调用点 pc=$pc 的实参个数为 0（v2 只登记非空表）")
        }
        seenArgs += argCount
        val args = ArrayList<CallArg>(argCount)
        var prevPos = -1
        for (j in 0 until argCount) {
            val atArg = cur.pos
            val position = cur.u32()
            if (position < 0) throw ErbcDecodeException(atArg, "调用点 pc=$pc 的第 $j 个实参位为负: $position")
            if (position <= prevPos) {
                throw ErbcDecodeException(atArg, "调用点 pc=$pc 的实参位未严格升序：$position 紧跟 $prevPos")
            }
            prevPos = position
            val bucket = cur.u32()
            if (bucket < 0) throw ErbcDecodeException(atArg + 4, "调用点 pc=$pc 的实参桶号为负: $bucket")
            val flags = cur.u8()
            if ((flags and ErbcFormat.CallArgFlags.MASK.inv()) != 0) {
                throw ErbcDecodeException(atArg + 8, "调用点 pc=$pc 的实参 flags 含未定义位: 0x${flags.toString(16)}")
            }
            val nameIdx = cur.u32()
            val name = if (nameIdx == NONE_REF) null else names[nameIdx]
            args.add(
                CallArg(
                    position = position,
                    bucket = bucket,
                    isStr = (flags and ErbcFormat.CallArgFlags.IS_STR) != 0,
                    name = name,
                    present = (flags and ErbcFormat.CallArgFlags.PRESENT) != 0,
                    isFloat = (flags and ErbcFormat.CallArgFlags.IS_FLOAT) != 0,
                ),
            )
        }
        out.add(pc, args)
    }
    if (seenArgs != totalArgCount) {
        throw ErbcDecodeException(0, "实参总数声明 $totalArgCount，逐站求和为 $seenArgs（文件被截断或计数被篡改）")
    }
    return out.build()
}

/**
 * 流式副本：段 8 函数头部形参名表（与 `ErbcReader.kt:readParamNames` 逐条判定一致）。
 *
 * M11-MEM：装载期只留「每个函数形参块的偏移 + 条数」两张 `IntArray`，名字本体按需解码
 * （[LazyParamNames]）。索引趟仍逐条把名字读一遍（含严格 UTF-8 校验）⇒ 畸形产物的报错
 * 时机、类型与字节位置与整池解码逐字相同；串池备忘关掉后这些临时 `String` 解完即弃。
 */
private fun readParamNameTable(
    cur: StreamCursor,
    expectedFuncCount: Int,
    stats: DecodeStats? = null,
    gate: RuntimeMaterializationGate,
): ParamNameTable {
    val funcCount = cur.count("形参名段函数个数", 4)
    if (funcCount != expectedFuncCount) {
        throw ErbcDecodeException(
            cur.pos - 4,
            "形参名段函数个数($funcCount)与函数表($expectedFuncCount)不符",
        )
    }
    val names = readStringTable(cur, stats, memoize = false)
    val counts = IntArray(funcCount)
    val dataFrom = IntArray(funcCount)
    for (i in 0 until funcCount) {
        // 每个函数至少一个 u32 paramCount。
        val n = cur.count("函数 $i 的形参个数", 4)
        counts[i] = n
        if (n == 0) continue
        dataFrom[i] = cur.pos
        repeat(n) { names[cur.u32()] }
    }
    return ParamNameTable(cur.window, names, counts, dataFrom, gate)
}

/**
 * 段 8 的惰性形参名索引（M11-MEM）。
 *
 * 读面只有两件事：[namesOf] 给出某函数的只读名表（空表复用全局单例），[hasAny] 回答
 * 「有没有任一函数带形参名」（`Program.bindsCallArgsPositionally` 用，不物化任何函数）。
 */
private class ParamNameTable(
    private val window: SectionWindow,
    private val strings: StreamStringTable,
    private val counts: IntArray,
    private val dataFrom: IntArray,
    private val gate: RuntimeMaterializationGate,
) {
    fun namesOf(funcIndex: Int): List<String> {
        val n = counts[funcIndex]
        return if (n == 0) emptyList() else LazyParamNames(window, strings, dataFrom[funcIndex], n, gate)
    }

    fun hasAny(): Boolean {
        for (c in counts) if (c > 0) return true
        return false
    }
}

/**
 * 单个函数的形参名只读视图：第 i 项 = 段 8 里该函数块的第 i 个 u32 名字下标。
 *
 * 索引趟已经校验过下标范围与 UTF-8，故取值只可能是「表内合法项」；`AbstractList` 提供
 * `toList`/`iterator`/`equals`，对外与旧的 `ArrayList<String>` 同口径。
 */
private class LazyParamNames(
    private val window: SectionWindow,
    private val strings: StreamStringTable,
    private val dataFrom: Int,
    private val count: Int,
    private val gate: RuntimeMaterializationGate,
) : AbstractList<String>() {
    /**
     * 逐项备忘（只有真被取过的项才落槽）：`ProcessRuntime.onFunctionEnter` 每次调用都会读
     * 一遍形参名，不备忘就会把「每条调用的每个形参」都重新走一次 UTF-8 解码。
     * 槽位与 [FunctionInfo] 同寿，规模 = 该函数的形参数（不是全表）。
     */
    private val memo = arrayOfNulls<String>(count)

    /**
     * 运行期物化失败的收敛备忘（口径见 [MaterializationFailures]）。实例与 [FunctionInfo]
     * 同寿 ⇒ 备忘同样同寿，「同节点（同函数的同个形参名）不重复抛」在实例内成立。
     */
    private val failures = MaterializationFailures(gate)

    override val size: Int get() = count

    @Suppress("TooGenericExceptionCaught")
    override fun get(index: Int): String {
        if (index < 0 || index >= count) {
            // 越界分支（stab-b 修复批）：门关 = 原样 IOOBE（装载期形状）；门开 = 运行期口径
            // 同句收敛 CodeEE。
            if (gate.runtimeEntered) {
                throw CodeEE("形参名下标越界: $index（共 $count 项）（${gate.source}）")
            }
            throw IndexOutOfBoundsException("形参名下标越界: $index（共 $count 项）")
        }
        memo[index]?.let { return it }
        try {
            val s = strings[window.u32At(dataFrom + index * 4)]
            memo[index] = s
            return s
        } catch (e: Throwable) {
            // 门关原样上抛 / 门开收敛 CodeEE —— 口径与理由见
            // [MaterializationFailures.convergeOrRethrow]。
            // @Suppress 理由：这里**刻意**接住 Throwable（含 Error）—— 收敛口径要求
            // 「物化失败任何非 CodeEE 异常」都不得直穿 VM，根因经 initCause 进因果链。
            throw failures.convergeOrRethrow(index, "形参名", e)
        }
    }
}

/**
 * 段 4 的**惰性函数表**（M11-MEM）。
 *
 * ## 换掉了什么
 *
 * 改造前 `decodeProgram` 把全部函数记录一次解进 `ArrayList<FunctionInfo>`：全量语料
 * 110,072 个条目，每个条目持有函数名 `String`、形参名表、以及（少数）标签平行表。
 * 现在装载只付三样：
 *
 * 1. **记录偏移表** `IntArray(funcCount)`（4 B/条 ≈ 0.44 MiB）—— 索引趟顺走每条记录、
 *    只读定长头与标签表长度，不构造 `FunctionInfo`；
 * 2. **条目缓存** `Array<FunctionInfo?>`（4 B/槽 ≈ 0.44 MiB）—— 同一下标恒返回同一实例；
 * 3. 函数名/形参名的**段窗口整段映射**（堆内 0 常驻），名字在条目第一次被取用时才解码。
 *
 * ## 为什么语义不变
 *
 * 取值走的是**同一个**记录起始偏移、同一段字节、同一套读序；索引趟已经走完每条记录，
 * 所以重复函数名 / 非零标志位 / 标签计数越界仍然在装载期、在同一个字节位置抛出同一句话。
 * `validateRecords` 在 `Program` 构造后逐条重放一遍定长字段与标签 pc 的判界（不缓存），
 * 报错顺序与改造前 `validate` 的 `for (f in program.functions)` 完全一致。
 *
 * 依据：原版函数元数据是**逐条自描述**的 ——
 * `reference/emuera-cs/MinorShift.Emuera.Runtime.Script.Statements/FunctionLabelLine.cs:19-53`
 * 的 `LabelName`/`ArgLength`/`LocalLength`/`Index` 都挂在单个函数行上；函数下标即声明序，
 * 由 `reference/emuera-cs/MinorShift.Emuera.Runtime.Script.Data/LabelDictionary.cs:318-322`
 * 的 `point.Index = count; count++` 逐条登记，不存在需要全表聚合的字段。
 */
/**
 * 段 4 惰性函数表的**按产物上下文**（stab-b 修复批）：解码常量 + 运行期交接门。
 * 单独成类只为把 [MappedFunctionTable] 的构造参数压回阈值内 —— 语义上它们是同一份
 * 「本产物」读数（文件长度 / pc 下界来自装载趟，门随产物交接）。
 */
private class FunctionTableContext(
    /** 产物文件长度（解码游标的越界判据口径，与装载趟同值）。 */
    val fileSize: Int,
    /** 记录校验趟的绝对 pc 下界（R7 基线；全量产物 = 0）。 */
    val pcFrom: Int,
    /** 运行期交接门：见 [RuntimeMaterializationGate]。 */
    val gate: RuntimeMaterializationGate,
)

private class MappedFunctionTable(
    private val window: SectionWindow,
    ctx: FunctionTableContext,
    private val recordOffsets: IntArray,
    private val strings: StreamStringTable,
    private val paramNames: ParamNameTable?,
) : AbstractList<FunctionInfo>(), LazyFunctionTable {
    private val fileSize = ctx.fileSize

    /**
     * 记录校验趟的绝对 pc 下界（R7 基线；全量产物 = 0）。
     *
     * 接口 `LazyFunctionTable.validateRecords(instructionCount)` 只带**上界**（code 层接缝，
     * 不随基线扩参），带基线时下界由实现自持：entryPc 与标签 pc 都是绝对 pc，合法区间是
     * `[pcFrom, instructionCount)`（与 `ErbcReader.validate` 的窗口判界同口径）。
     */
    private val pcFrom = ctx.pcFrom

    private val gate = ctx.gate

    private val cache = arrayOfNulls<FunctionInfo>(recordOffsets.size)

    /** 运行期物化失败的收敛备忘（口径见 [MaterializationFailures]）。 */
    private val failures = MaterializationFailures(gate)

    override val size: Int get() = recordOffsets.size

    override var materializedCount: Int = 0
        private set

    @Suppress("TooGenericExceptionCaught")
    override fun get(index: Int): FunctionInfo {
        if (index < 0 || index >= recordOffsets.size) {
            // 越界分支（stab-b 修复批）：门关 = 原样 IOOBE（装载期形状）；门开 = 运行期口径
            // 同句收敛 CodeEE（VM 调度层的函数下标判界先行，这里只兜直取面）。
            if (gate.runtimeEntered) {
                throw CodeEE("函数下标越界: $index（共 ${recordOffsets.size} 个）（${gate.source}）")
            }
            throw IndexOutOfBoundsException("函数下标越界: $index（共 ${recordOffsets.size} 个）")
        }
        cache[index]?.let { return it }
        try {
            val f = decode(index)
            cache[index] = f
            materializedCount++
            return f
        } catch (e: Throwable) {
            // 门关原样上抛 / 门开（运行期首次物化失败：产物磁盘损坏 / 补丁窗口被改）收敛
            // CodeEE —— 口径与理由见 [MaterializationFailures.convergeOrRethrow]。
            // @Suppress 理由：这里**刻意**接住 Throwable（含 Error）—— 收敛口径要求
            // 「物化失败任何非 CodeEE 异常」都不得直穿 VM，根因经 initCause 进因果链。
            throw failures.convergeOrRethrow(index, "函数", e)
        }
    }

    /** 从记录自己的起始偏移重放一条函数记录（读序与索引趟、与 `ErbcReader` 逐字相同）。 */
    private fun decode(index: Int): FunctionInfo = decodeInto(index, window, strings)

    /**
     * [decode] 的**指定窗口/串表**版本：解析与报错逐字相同，只是不认成员字段。
     *
     * 并行校验趟每个条带持一份自己的 [SectionWindow]（[SectionWindow.fork]）与
     * [StreamStringTable]（[StreamStringTable.threadView]）—— 两者的换块游标/解码缓冲
     * 都是实例字段，不能跨线程共用；记录偏移表与产物字节仍然共享（只读）。
     */
    private fun decodeInto(
        index: Int,
        win: SectionWindow,
        str: StreamStringTable,
    ): FunctionInfo {
        val cur = StreamCursor(win, recordOffsets[index], fileSize)
        val name = str[cur.u32()]
        val entryPc = cur.i32()
        val arity = cur.i32()
        val slotCount = cur.i32()
        val funcFlags = cur.u32()
        if (funcFlags != 0) {
            throw ErbcDecodeException(
                cur.pos - 4,
                "函数 $name 带标志位(0x${funcFlags.toString(16)})，但 FunctionInfo 无对应字段（规约 §5.5 / §9）",
            )
        }
        // 每条标签记录 = u32 名字下标 + i32 pc。
        val labelCount = cur.count("函数 $name 的标签数", 8)
        val info = FunctionInfo(name, entryPc, arity, slotCount, paramNames?.namesOf(index) ?: emptyList())
        for (j in 0 until labelCount) {
            // 求值序不可换：先读名字下标、再读 pc，与容器里的「名字, pc」成对序一致。
            info.addLabel(str[cur.u32()], cur.i32())
        }
        return info
    }

    /**
     * 只读记录里的 `entryPc`（名字下标只跳过、**不解串**）。
     *
     * 每条函数记录至少 24 字节（见 [validateRecordOffsets]），前 8 字节固定是
     * `u32 名字下标 + i32 entryPc` ⇒ 定长读不会越界，也不需要 `FunctionInfo` 分配。
     */
    private fun entryPcAt(index: Int): Int {
        val cur = StreamCursor(window, recordOffsets[index], fileSize)
        cur.u32()
        return cur.i32()
    }

    /** 只在**报错路径**取函数名（解一条子串）；正常装载零调用。 */
    fun nameAt(index: Int): String = strings[StreamCursor(window, recordOffsets[index], fileSize).u32()]

    /**
     * 段 8 的只读形参名视图（与 [decode] 里喂给 `FunctionInfo` 的是同一份数据，
     * 但**不构造** `FunctionInfo`、不写惰性缓存）；无段 8 = 空表。
     */
    override fun paramNamesAt(index: Int): List<String> =
        if (index in recordOffsets.indices) paramNames?.namesOf(index) ?: emptyList() else emptyList()

    /**
     * 只读记录里的标签 pc 数组（函数名下标与标签名下标都跳过、不解串）。
     *
     * 返回 null = 记录区本身畸形（标签数越界）：这类畸形归 [validateRecords] 在跳转校验
     * **之前**统一报，`_JUMP_DYN` 扫描不得抢先抛出另一句话。
     */
    fun labelPcsAt(index: Int): IntArray? =
        try {
            val cur = StreamCursor(window, recordOffsets[index], fileSize)
            cur.u32() // 函数名下标
            cur.i32() // entryPc
            cur.i32() // arity
            cur.i32() // slotCount
            cur.u32() // flags
            val labelCount = cur.count("函数标签数", 8)
            val pcs = IntArray(labelCount)
            for (j in 0 until labelCount) {
                cur.u32() // 标签名下标
                pcs[j] = cur.i32()
            }
            pcs
        } catch (_: ErbcDecodeException) {
            null
        }

    /**
     * 建跳转归属扫描器（CMP-55 映射路接线）：只读每条记录的 `entryPc`，按 entryPc 排序后
     * 求区间端点。**不物化**任何 [FunctionInfo] —— 常驻是三个 `IntArray(size)`（110k 时各
     * 440 KiB），打包排序用的 `LongArray` 用完即弃。
     */
    fun jumpScan(instructionCount: Int): JumpScan {
        val n = recordOffsets.size
        val entry = IntArray(n)
        for (i in 0 until n) entry[i] = entryPcAt(i)
        // 打包 (entryPc, index) 排序：避免 110k 个 Integer 装箱。负 entryPc（记录区畸形）
        // 按无符号排到末尾 —— 那种产物会被 validateRecords 先拒，这里只需要一个不会崩的顺序。
        val packed = LongArray(n) { ((entry[it].toLong() and 0xFFFF_FFFFL) shl 32) or it.toLong() }
        java.util.Arrays.sort(packed)
        val order = IntArray(n)
        val starts = IntArray(n)
        for (k in 0 until n) {
            val fi = (packed[k] and 0xFFFF_FFFFL).toInt()
            order[k] = fi
            starts[k] = entry[fi]
        }
        val ends = IntArray(n)
        for (k in 0 until n) ends[k] = if (k + 1 < n) starts[k + 1] else instructionCount
        return JumpScan(this, order, starts, ends)
    }

    override fun validateRecords(instructionCount: Int) {
        val n = recordOffsets.size
        // 并行条带：110,072 条函数记录在真机上单线程 ~1.9 s（每条都要重放记录 + 取名字串），
        // 记录之间完全独立。条带**连续升序** + 主线程按升序 join ⇒ 最先抛出的必然是
        // 最小函数下标的那条错误，与串行首差同一条文案。
        val workers = minOf(
            MAX_VALIDATE_WORKERS,
            Runtime.getRuntime().availableProcessors() - 1,
            n / RECORDS_PER_VALIDATE_WORKER,
        ).coerceAtLeast(1)
        if (workers <= 1) {
            val labels = LabelScan()
            for (i in 0 until n) validateRecordAt(i, window, strings, instructionCount, labels)
            return
        }
        val errors = arrayOfNulls<Throwable>(workers)
        val threads = arrayOfNulls<Thread>(workers)
        for (w in 0 until workers) {
            val lo = (n.toLong() * w / workers).toInt()
            val hi = (n.toLong() * (w + 1) / workers).toInt()
            val t = Thread({
                try {
                    val win = window.fork()
                    val str = strings.threadView()
                    val labels = LabelScan()
                    for (i in lo until hi) validateRecordAt(i, win, str, instructionCount, labels)
                } catch (t: Throwable) {
                    errors[w] = t
                }
            }, "eratw-fnvalidate-$w")
            t.isDaemon = true
            threads[w] = t
        }
        for (t in threads) t?.start()
        // 先 join 干净再抛：绝不允许带着活线程离开（调用方下一帧就 close 映射，CMP-11）。
        var first: Throwable? = null
        for (w in threads.indices) {
            threads[w]?.join()
            val e = errors[w] ?: continue
            val prev = first
            if (prev == null) first = e else prev.addSuppressed(e)
        }
        first?.let { throw it }
    }

    /**
     * 单条函数记录的**偏移趟**判界：不构造 [FunctionInfo]、不建 [Label]、不求形参名清单。
     *
     * 为什么不是「解出对象再验」（2026-12-13 改）：旧写法每条记录解一只 `FunctionInfo`
     * + 每个标签一只 `Label` + 一句 `"函数 $name 的标签数"` 文案，验完即弃 —— 11 万条
     * 记录在真机上就是 **+70~81 MiB 一次性垃圾**（报告 `xref：0.2.490 两趟峰值 +70 / +81`），
     * 且它落在装载链最后一个回收点之后的窗口里，直接把 512 MiB 档顶到 86%。
     * 校验需要的只是 `entryPc / arity / slotCount / 标签 pc` 四个数，**按偏移读就够**。
     *
     * ## 读序与报错口径（不许漂）
     *
     * 逐条读序 = [decodeInto]：名字下标 → entryPc → arity → slotCount → flags → 标签数 →
     * （标签名下标, pc）×N；**先走完整条记录、再做范围判界**，所以「记录区截断/坏下标」
     * 永远先于「entryPc 越界」报出。四条范围判界的条目序与文案逐字沿用改造前的
     * `validateFunctionRecord`（函数名/标签名只在**报错路径**解串，成功路径零字符串分配）。
     *
     * 名字下标本身不解串：函数名与每个标签名在下标趟（[index]）已按同一读序解过一次
     * （坏下标/非 UTF-8 在那里就拒），故这里只做 [StreamStringTable.checkIndex] 判界 ——
     * 报错形态与 `get` 的第一句完全相同。
     */
    private fun validateRecordAt(
        index: Int,
        win: SectionWindow,
        str: StreamStringTable,
        instructionCount: Int,
        labels: LabelScan,
    ) {
        val cur = StreamCursor(win, recordOffsets[index], fileSize)
        val nameIndex = cur.u32()
        val entryPc = cur.i32()
        val arity = cur.i32()
        val slotCount = cur.i32()
        val funcFlags = cur.u32()
        if (funcFlags != 0) {
            decodeFail(
                cur.pos - U32_WIRE_BYTES,
                "函数 ${str[nameIndex]} 带标志位(0x${funcFlags.toString(HEX_RADIX)})，" +
                    "但 FunctionInfo 无对应字段（规约 §5.5 / §9）",
            )
        }
        val labelCount = cur.count({ "函数 ${str[nameIndex]} 的标签数" }, LABEL_WIRE_BYTES)
        labels.ensure(labelCount)
        for (j in 0 until labelCount) {
            val labelName = cur.u32()
            str.checkIndex(labelName)
            labels.names[j] = labelName
            labels.pcs[j] = cur.i32()
        }
        if (entryPc !in pcFrom until instructionCount) {
            decodeFail(0, "函数 ${str[nameIndex]} 的 entryPc=$entryPc 越界（指令数 $instructionCount）")
        }
        if (arity < 0 || slotCount < 0) {
            decodeFail(0, "函数 ${str[nameIndex]} 的 arity/slotCount 为负: $arity/$slotCount")
        }
        // 跨字段不变量（与 `ErbcReader.validate` 逐字同款）：arity 是被调帧 R0..R(arity-1)
        // 的实参落位数，必须 <= 帧槽数 slotCount；否则 VM 建帧时实参复制会越出被调帧。
        // 整池档与惰性档必须同判，否则「同一畸形产物两条装载路径读出的异常」会出现分叉。
        if (arity > slotCount) {
            decodeFail(
                0,
                "函数 ${str[nameIndex]} 的 arity($arity) 大于 slotCount($slotCount)：" +
                    "实参复制会越出被调帧槽区间（畸形产物）",
            )
        }
        for (j in 0 until labelCount) {
            val pc = labels.pcs[j]
            if (pc !in pcFrom until instructionCount) {
                decodeFail(
                    0,
                    "函数 ${str[nameIndex]} 的标签 \$${str[labels.names[j]]} 的 pc=$pc 越界（指令数 $instructionCount）",
                )
            }
        }
    }

    /** 校验趟的标签暂存：每条记录复用、按需增长 ⇒ 成功路径零分配（只读两个 IntArray）。 */
    private class LabelScan {
        var pcs: IntArray = IntArray(LABEL_SCAN_INITIAL)
        var names: IntArray = IntArray(LABEL_SCAN_INITIAL)

        fun ensure(n: Int) {
            if (n > pcs.size) {
                pcs = IntArray(n)
                names = IntArray(n)
            }
        }
    }

    override fun hasAnyParamNames(): Boolean = paramNames?.hasAny() ?: false

    companion object {
        /**
         * 索引趟：逐条走完函数记录，只留每条记录的起始偏移。
         *
         * 与逐条解码的唯一差别是**不构造 `FunctionInfo`**：重复名、标志位、标签计数与标签
         * 名字的读取/校验全部照做，所以畸形产物的报错点不变。
         */
        fun index(
            cur: StreamCursor,
            funcCount: Int,
            strings: StreamStringTable,
            paramNames: ParamNameTable?,
            ctx: FunctionTableContext,
        ): MappedFunctionTable {
            val offsets = IntArray(funcCount)
            val seen = HashSet<String>(funcCount)
            for (i in 0 until funcCount) {
                offsets[i] = cur.pos
                val name = strings[cur.u32()]
                if (!seen.add(name)) throw ErbcDecodeException(cur.pos - 4, "函数重复声明: $name")
                cur.i32() // entryPc
                cur.i32() // arity
                cur.i32() // slotCount
                val flags = cur.u32()
                if (flags != 0) {
                    throw ErbcDecodeException(
                        cur.pos - 4,
                        "函数 $name 带标志位(0x${flags.toString(16)})，但 FunctionInfo 无对应字段（规约 §5.5 / §9）",
                    )
                }
                // 每条标签记录 = u32 名字下标 + i32 pc。
                val labelCount = cur.count("函数 $name 的标签数", 8)
                for (j in 0 until labelCount) {
                    strings[cur.u32()]
                    cur.i32()
                }
            }
            return MappedFunctionTable(cur.window, ctx, offsets, strings, paramNames)
        }
    }
}

/**
 * 跳转归属的**无物化**扫描器（CMP-55 的映射路接线，2026-10-26）。
 *
 * 判据与文案和 [ErbcReader.requireJumpTargets] 逐条相同，只是区间端点来自记录里的
 * `entryPc`（[MappedFunctionTable.jumpScan]），不把 110,072 条 `FunctionInfo` 物化 ——
 * 后者的常驻代价是装载峰值的主要嫌疑项（每次 `program.functions[i]` 都会解函数名子串
 * 并永久缓存）。
 *
 * **错误优先级**照字节路：那边把 `requireJumpTargets` 放在函数记录校验**之后**，所以
 * 「同一份产物既有记录区畸形又有跨函数跳」时报的是记录区。这里把指令趟里发现的越界记成
 * 「(函数下标, pc) 最小」的那一条候选，等 `validateRecords` 通过后再抛 —— 既不多走一遍
 * 480 万条指令，报出的又是字节路会先报的那一条。
 */
private class JumpScan(
    private val table: MappedFunctionTable,
    private val order: IntArray,
    private val starts: IntArray,
    private val ends: IntArray,
) {
    private var cursor = 0
    private var labelFunc = -1
    private var labelPcs: IntArray? = null

    private var pendingFunc = Int.MAX_VALUE
    private var pendingPc = Int.MAX_VALUE
    private var pendingMes: String? = null

    /** 指令趟逐条喂（pc 必须严格递增）。 */
    fun observe(pc: Int, op: Int, a: Int, b: Int, c: Int) {
        // 推进到「entryPc ≤ pc 的最后一个函数」：重复 entryPc 时前者区间为空（end == start），
        // 与字节路的 `if (end <= start) continue` 同口径，由后者独占该区间。
        while (cursor + 1 < order.size && starts[cursor + 1] <= pc) cursor++
        if (starts[cursor] > pc) return
        val start = starts[cursor]
        val end = ends[cursor]
        if (pc >= end) return
        when (op) {
            Opcode._JUMP -> consider(start, end, pc, op, pc.toLong() + 1 + a)
            Opcode._JUMP_IF_FALSE, Opcode._JUMP_IF_TRUE -> consider(start, end, pc, op, pc.toLong() + 1 + b)
            // 条件位融合超指令（246，MODERN-T1）：偏移在 c，与 `_JUMP_IF_FALSE` 同一档。
            Opcode._EVAL_INT_JZ, Opcode._LT_JZ, Opcode._GT_JZ ->
            consider(start, end, pc, op, pc.toLong() + 1 + c)
            Opcode._JUMP_DYN -> {
                val labels = labelsOf(order[cursor]) ?: return
                if (a < 0 || a >= labels.size) {
                    note(order[cursor], pc) {
                        ErbcReader.jumpDynLabelIndexMes(pc, a, table.nameAt(order[cursor]), labels.size)
                    }
                } else {
                    consider(start, end, pc, op, labels[a].toLong())
                }
            }
        }
    }

    /** 记录校验通过之后调用：有候选即抛（顺序与字节路一致）。 */
    fun throwIfPending() {
        pendingMes?.let { throw ErbcDecodeException(0, it) }
    }

    private fun consider(start: Int, end: Int, pc: Int, op: Int, target: Long) {
        if (target >= start && target < end) return
        note(order[cursor], pc) {
            ErbcReader.jumpOutOfRangeMes(pc, op, target, table.nameAt(order[cursor]), start, end)
        }
    }

    /** 只留「按字节路优先序会更早报」的那一条；`(函数下标, pc)` 严格更小才替换。 */
    private fun note(funcIndex: Int, pc: Int, mes: () -> String) {
        if (funcIndex > pendingFunc || (funcIndex == pendingFunc && pc >= pendingPc)) return
        pendingFunc = funcIndex
        pendingPc = pc
        pendingMes = mes()
    }

    /** 该函数的标签 pc 表（一函数缓存）；记录区畸形返回 null（由 validateRecords 统一报）。 */
    private fun labelsOf(funcIndex: Int): IntArray? {
        if (funcIndex == labelFunc) return labelPcs
        val pcs = table.labelPcsAt(funcIndex)
        labelFunc = funcIndex
        labelPcs = pcs
        return pcs
    }
}

/** 函数记录的装载期判界（整池档与惰性档共用同一句话，M11-MEM；判据与 `ErbcReader.validate` 同款）。 */
private fun validateFunctionRecord(
    f: FunctionInfo,
    instructionCount: Int,
    /** 绝对 pc 区间下界（R7 基线；全量产物 = 0，与 `ErbcReader.validate` 的 pcFrom 同口径）。 */
    pcFrom: Int,
) {
    if (f.entryPc !in pcFrom until instructionCount) {
        throw ErbcDecodeException(0, "函数 ${f.name} 的 entryPc=${f.entryPc} 越界（指令数 $instructionCount）")
    }
    if (f.arity < 0 || f.slotCount < 0) {
        throw ErbcDecodeException(0, "函数 ${f.name} 的 arity/slotCount 为负: ${f.arity}/${f.slotCount}")
    }
    // 跨字段不变量（与 ErbcReader 逐字同款）：arity 是被调帧 R0..R(arity-1) 的实参落位数，
    // 必须 <= 帧槽数 slotCount；否则 VM 建帧时实参复制会越出被调帧。整池档与惰性档必须同判，
    // 否则「同一畸形产物两条装载路径读出的异常」会出现分叉（见 ErbcStreamEquivalenceTest）。
    if (f.arity > f.slotCount) {
        throw ErbcDecodeException(
            0,
            "函数 ${f.name} 的 arity(${f.arity}) 大于 slotCount(${f.slotCount})：" +
                "实参复制会越出被调帧槽区间（畸形产物）",
        )
    }
    for (i in 0 until f.labelCount) {
        val pc = f.labelPcs[i]
        if (pc !in pcFrom until instructionCount) {
            throw ErbcDecodeException(0, "函数 ${f.name} 的标签 \$${f.labelNames[i]} 的 pc=$pc 越界（指令数 $instructionCount）")
        }
    }
}

/**
 * 装载分阶段计量钩子（只服务装载期分配剖析，生产路径不传）。
 *
 * 存在的理由：装载期 churn 的归因必须落到**段**上（头/字符串表/常量池/表达式池/语句池/
 * 函数表/指令流/行号表），否则「1966 MiB 分配」只能整体看，看不出该先动哪一段。
 * 钩子由调用方以参数传入（不是静态可变全局，AGENTS §2 铁律 4），`null` 时每次
 * 调用只是一次 `?.invoke`，`decodeProgram` 的分支预测不受影响。
 *
 * 边界语义：每次 [onStage] 恰好落在「某段的解码结束、下一段开始之前」，因此
 * `alloc(第 k+1 次) - alloc(第 k 次)` 就是该段的一次性分配量（含该段局部串池与节点表）。
 * [LoadStage] 同时带上**本段内的字符串解码计数**（`StreamStringTable.get` 的调用次数与
 * 解码字节数）：JVM 没有精确的对象分配计数器，而「一次 `get` = 一个 `String` +
 * 一个紧凑字节数组」是唯一能逐条点清的构造点 —— 它也是装载 churn 的主要来源。
 */
internal fun interface LoadStageSink {
    fun onStage(stage: LoadStage)
}

/** 一次段边界的统计快照（只在 [LoadStageSink] 非空时创建，一段一个对象）。 */
internal class LoadStage(
    val name: String,
    val stringDecodes: Long,
    val stringBytes: Long,
    val stringHits: Long,
)

/** 解码期计数（只挂在解码器实例上，无静态可变状态）。 */
internal class DecodeStats {
    var stringDecodes: Long = 0
    var stringBytes: Long = 0
    var stringHits: Long = 0

    fun onStringDecode(len: Int) {
        stringDecodes++
        stringBytes += len.toLong()
    }

    fun onStringHit() {
        stringHits++
        stringDecodes++
    }
}

/** 分阶段计量用一个常量表：阶段的**发射顺序**就是这张表，读数按它对齐。 */
internal object LoadStages {
    /** 读容器头（`MappedErbc.open`：magic/版本/标志位/段表）。 */
    const val HEADER = "读容器头"

    /** 段偏移表校验（`checkSectionLayout`：段起点/段长/CODE 与行表计数）。 */
    const val SECTION_TABLE = "段偏移表校验"

    /** 段 3 语句偏移侧车（`program.stmt.idx`；缺失也算一段，读数为 0）。 */
    const val STMT_SIDECAR = "语句偏移侧车"

    const val STRINGS = "段0 字符串池"
    const val CONSTANTS = "段1 常量池"
    const val EXPR_STRINGS = "段2 局部串池"
    const val EXPR_NODES = "段2 节点表"
    const val EXPR_ROOTS = "段2 池根表"
    const val STMT_STRINGS = "段3 局部串池"
    const val STMT_NODES = "段3 节点表"
    const val STMT_RECORDS = "段3 语句记录"
    const val FUNCTIONS = "段4 函数表（含段8 形参名）"
    const val CODE = "段5 指令流"
    const val LINES = "段6 行号表"
    const val CALL_ARGS = "段7 调用点实参表"
    const val POOL_REFILL = "池重灌与下标保真"
    const val VALIDATE = "引用范围校验"

    /**
     * 装载后的规范化去重（`Program.internStatementArgs`，M6-PERFINT）。
     *
     * 之前这一步**没有埋点**，全量产物上真机 7.5 s 全部落进 `program` 与上一段之间的空白里
     * （2026-10-23 性能：`引用范围校验` 报点 14.1 s、`program` 报点 21.6 s）。单独报一段，
     * 失败屏/loadtrace 才能说清这 7.5 秒花在哪儿。
     */
    const val INTERN = "语句实参规范化去重"

}

/**
 * 稀疏引用表（MEM7 刀 2）：[size] 个可空引用槽，**只有被写过的那一块才分配**。
 *
 * ## 为什么存在
 *
 * 惰性池的条目槽原来是「条数 × 4 B 的一整张数组」：段 3 的 1,716,636 槽 = 6.5 MiB、
 * 段 3 / 段 2 的节点表 827,992 / 898,111 槽 = 3.2 / 3.4 MiB。mem56 报告 §1 实测这三张表
 * **装载后的非空槽都是 0** —— 为一条都没被取用的条目常驻了 13.1 MiB，而标题页稳态就是这笔。
 * 改成 4,096 槽一块的分块表后：常驻 = 块表本体（1,716,636 槽 → 419 个块位 ≈ 1.7 KiB）
 * 加上**真被物化到的那些块**；取用面多一次块定位（一次数组读 + 一次位运算）。
 *
 * ## 语义边界
 *
 * - 判界与文案由调用方负责（与改造前的 `Array` / `AtomicReferenceArray` 一样：本类不做
 *   越界友好化，越界就是 [IndexOutOfBoundsException]，取用面的显式下标判定一条不动）；
 * - 「同一下标恒同一实例」靠块内元素仍是 `AtomicReferenceArray`（元素读写带 volatile 语义，
 *   与 [LazyStatementRecords] 的 CMP-56 口径一致）；块本身的安装走 `compareAndSet`，
 *   并发首次写同一块时不会有人拿到一块**没发布出去的**空块而当 miss 用（两个块实例并存
 *   只会让同一下标解出两个实例，那种并发本就不被承诺）。
 */
@OptIn(ExperimentalAtomicApi::class)
internal class BlockRefs<T : Any>(val size: Int) {

    // 块表本体：每个槽装一块 AtomicArray<T?>（块内引用槽）；JVM actual = JDK AtomicReferenceArray。
    private val blocks = atomicArrayOfNulls<Any>(if (size <= 0) 0 else ((size - 1) shr BLOCK_SHIFT) + 1)

    /** 块位数（= 表长换算出来的块数；perf 装置按「块位数 × 4 B」算块表本体常驻）。 */
    val blockCount: Int get() = blocks.size

    operator fun get(index: Int): T? {
        val b = blocks.loadAt(index shr BLOCK_SHIFT) ?: return null
        return castBlock(b).loadAt(index and BLOCK_MASK)
    }

    operator fun set(
        index: Int,
        value: T,
    ) {
        val bi = index shr BLOCK_SHIFT
        val existing = blocks.loadAt(bi)
        val b: Any = if (existing == null) {
            // 内层块运行时就是 AtomicReferenceArray（泛型擦除），用具体 Any 经 reified 工厂构造，
            // 再由 castBlock 的 unchecked cast 转回 AtomicArray<T?>；与外层块表 AtomicArray<Any?> 同型。
            val fresh = atomicArrayOfNulls<Any>(blockLength(bi))
            // CAS 发布：null → fresh；竞争失败取赢家块，仍为空时回退 fresh（与旧实现同口径）。
            if (blocks.compareAndSetAt(bi, null, fresh)) fresh else blocks.loadAt(bi) ?: fresh
        } else {
            existing
        }
        castBlock(b).storeAt(index and BLOCK_MASK, value)
    }

    /** 整表清空（[RecordSource.enableLazyNodes] / [RecordSource.discardBuiltNodes]）：块一并弃掉。 */
    fun clear() {
        for (i in 0 until blocks.size) blocks.storeAt(i, null)
    }

    /**
     * 单块清空（运行期节点缓存的**块级 LRU 逐出**专用）：只弃一块的背衬数组，
     * 其余块与其中的实例原样保留。被逐出块里的实例只要还被语句/片持有就照常活着。
     */
    fun clearBlock(blockIndex: Int) {
        blocks.storeAt(blockIndex, null)
    }

    /**
     * 该块是否已分配背衬（OOM 准入判式的**唯一**用途，OOM-B2）。
     *
     * 为什么要单独问一句：`set` 里「块缺席 ⇒ 新建 `AtomicReferenceArray`」的那一下是
     * 16,400 B 的分配，而堆贴顶时正是这一下失败（真机报告 B：语句 1195043、16,400 B）。
     * 已经分配的块再写槽只改已有数组元素、不再分配 —— 所以只有「块缺席」才需要过保留线。
     */
    fun hasBlock(blockIndex: Int): Boolean = blocks.loadAt(blockIndex) != null

    /**
     * 单块内**按槽**清空（堆压回收的细粒度补充）：[keep] 返回 true 的槽保留，其余置空；
     * 块本体不弃 —— 钉住实例还要留在原下标上（整块弃会解出第二个实例，数据节以实例为键）。
     *
     * 返回清掉的槽数。与 [clearBlock] 的分工：块里没有钉住实例时整块弃更彻底，有钉住时走这条。
     */
    fun clearSlots(blockIndex: Int, keep: (Int) -> Boolean): Int {
        val b = blocks.loadAt(blockIndex) ?: return 0
        val arr = castBlock(b)
        val base = blockIndex shl BLOCK_SHIFT
        var cleared = 0
        for (j in 0 until arr.size) {
            if (arr.loadAt(j) != null && !keep(base + j)) {
                arr.storeAt(j, null)
                cleared++
            }
        }
        return cleared
    }

    /** 升序遍历**已物化**的条目（释放原文一类批处理；不再白扫 171 万个空槽）。 */
    fun forEachActive(block: (T) -> Unit) {
        for (i in 0 until blocks.size) {
            val b = blocks.loadAt(i) ?: continue
            val arr = castBlock(b)
            for (j in 0 until arr.size) arr.loadAt(j)?.let(block)
        }
    }


    /**
     * 该块是否「没有条目可清」：未分配（背衬已弃）与已清空都算。
     *
     * 按槽回收用它一处判两件事 —— 未分配块直接跳过语义等同，已清空的块要连背衬一并弃；
     * 判据不看 LRU 戳（戳在武装之前填的块上恒 0，按戳判会把它们整片跳过）。
     */
    fun isEmptyBlock(blockIndex: Int): Boolean {
        val arr = blocks.loadAt(blockIndex)?.let { castBlock(it) }
        var empty = true
        if (arr != null) for (j in 0 until arr.size) if (arr.loadAt(j) != null) {
            empty = false
            break
        }
        return empty
    }

    /** 已分配的块数（perf 装置按「块数 × 块宽」算常驻）。 */
    fun allocatedBlocks(): Int {
        var n = 0
        for (i in 0 until blocks.size) if (blocks.loadAt(i) != null) n++
        return n
    }

    /** 第 [blockIndex] 块的槽数（末块可能不足一块）。 */
    fun blockLength(blockIndex: Int): Int =
        minOf(BLOCK.toLong(), size.toLong() - blockIndex.toLong() * BLOCK).toInt()

    @Suppress("UNCHECKED_CAST")
    fun castBlock(b: Any): AtomicArray<T?> = b as AtomicArray<T?>

    internal companion object {
        /** 块宽 4,096 槽 = 16 KiB 背衬：全量语料三张表各 202～419 个块位，块表本体 ≤ 2 KiB。 */
        const val BLOCK_SHIFT = 12
        const val BLOCK = 1 shl BLOCK_SHIFT
        const val BLOCK_MASK = BLOCK - 1

        /**
         * 一块背衬的字节数：4,096 槽 × 4 B（压缩引用）+ 16 B 数组头 = **16,400 B**。
         *
         * 这个数就是真机报告 B 里 `Failed to allocate a 16400 byte allocation` 的那一发 ——
         * 堆准入（[CacheAdmission.admitBlock]）按它判「还长不长得了一块」。
         */
        const val BLOCK_BYTES = BLOCK * 4 + 16
    }
}

/**
 * 稀疏 u32 索引表（MEM7 刀 C/刀 D；契约里写作「BlockInts」，落地名沿用 `BlockU32s` ——
 * 它装的是产物里那一段段小端 u32，与 [BlockRefs] 的「引用槽」不是一回事）：
 * `size` 个**从映射页取出的 u32**，块（[IBLOCK] = 4,096 项）在被第一次取到时一次性灌满
 * （一次批量读 + 堆内小端解释），之后取值就是「块定位 + `IntArray` 直取」。
 *
 * ## 为什么不是「每次都读映射页」
 *
 * 同一份真产物上的窄基准（`perf/SkeletonFetchBenchTest`，2 轮取最小）：
 * 逐次 `SectionWindow.u32At` 的形态把 `functions[i].name` 从 292.8 ns/op 拖到 464.9、
 * `expr(k)` 从 949.3 拖到 1,390.9 —— 一次 u32 读要走一遍区间判定 + 4 次带界的
 * `ByteBuffer.get`，而一张偏移表每取一条字符串要读**相邻两个** u32。
 * 分块灌满之后取用面回到数组直读，而装载期常驻仍然只有块位表
 * （全量语料五张表合计 543 个块位 ≈ 2.2 KiB）。
 *
 * ## 块宽为什么与 [BlockRefs] 同取 4,096
 *
 * 常驻只在「这一块被取到过」时付，块宽只改变付的**粒度**：段 3 偏移表 1,680,720 项在
 * 4,096 项/块下是 411 个块位（块位表本体 ≈ 1.7 KiB），一块 16 KiB。取用面每次灌块只发生
 * 在**首次**碰这一块时，灌满后与整张 `IntArray` 同一读数。
 *
 * ## 语义边界
 *
 * - 值与「整张 IntArray」逐位相同：灌块走的就是那 `[from, from + 4×size)` 个字节的小端解释，
 *   与 `StreamCursor.u32Array` 同一条换算；
 * - 判界仍在**取数之前**：调用方（[StreamStringTable.get] / [MappedExprSource.node]）
 *   先按下标判界，本类的 `[index]` 只接合法下标；越界就是 [IndexOutOfBoundsException]，
 *   与旧的 `IntArray` 同一形态，绝不允许把越界读吞成 0；
 * - 块的安装走 `compareAndSet`，且**每次灌块自带一份窗口游标**（[fill] 里 `win.fork()`）：
 *   `SectionWindow.readInto` 走的是实例私有的 `duplicate()` 游标，两条线程共用一份游标时
 *   「置位 + 批量取」会交错 ⇒ 灌出来的块内容错位。fork 一份就各走各的游标，共享的只有
 *   那份只读映射 ⇒ 并发首次灌同一块时两边算出的内容逐字节相同，谁胜出都不影响取值。
 * - 块内容是从映射页**拷进堆**的 `IntArray`，之后与映射生命周期解耦：通道关掉、窗口换掉
 *   都不影响已灌的那一块（判据用例见 `ProgramMmapReleaseTest` 的「稀疏块与映射生命周期解耦」）。
 */
@OptIn(ExperimentalAtomicApi::class)
internal class BlockU32s(
    private val win: SectionWindow,
    private val from: Int,
    val size: Int,
) {
    // 块表本体：每个槽装一块已灌满的 IntArray；JVM actual = JDK AtomicReferenceArray。
    private val blocks = atomicArrayOfNulls<IntArray>(if (size <= 0) 0 else ((size - 1) shr IBLOCK_SHIFT) + 1)

    /** 块位数（perf 装置按「块位数 × 4 B」算块表本体常驻）。 */
    val blockCount: Int get() = blocks.size

    /** 已灌满的块数（装载后 = 0；每条被取到的项只给自己那一块付一次 16 KiB）。 */
    fun filledBlocks(): Int {
        var n = 0
        for (i in 0 until blocks.size) if (blocks.loadAt(i) != null) n++
        return n
    }

    /** 第 [blockIndex] 块的项数（末块可能不足一块）。 */
    fun blockLength(blockIndex: Int): Int =
        minOf(IBLOCK.toLong(), size.toLong() - blockIndex.toLong() * IBLOCK).toInt()

    operator fun get(index: Int): Int {
        val bi = index shr IBLOCK_SHIFT
        val existing = blocks.loadAt(bi)
        val b: IntArray = if (existing == null) {
            val fresh = fill(bi)
            // CAS 发布：null → fresh；竞争失败取赢家块，仍为空时回退 fresh（与旧实现同口径）。
            if (blocks.compareAndSetAt(bi, null, fresh)) fresh else blocks.loadAt(bi) ?: fresh
        } else {
            existing
        }
        return b[index and IBLOCK_MASK]
    }

    /**
     * 一次性把一块灌满：整块字节一次批量读，再按小端逐字解释（与 `u32Array` 同一换算）。
     *
     * 游标用的是 `win.fork()` 出来的**这一份**：[SectionWindow.readInto] 的批量读要走实例私有的
     * `duplicate()` 游标，多线程共用同一个窗口时「置位 + 批量取」会交错，把灌出来的块内容错位；
     * fork 只拷一个缓冲游标（整段 pin 时连映射都不重建），代价落在「每块一次」上。
     */
    private fun fill(blockIndex: Int): IntArray {
        val n = blockLength(blockIndex)
        val bytes = n * 4
        val raw = ByteArray(bytes)
        win.fork().readInto(from + blockIndex * IBLOCK * 4, bytes, raw)
        val out = IntArray(n)
        var j = 0
        var i = 0
        while (i < n) {
            out[i] = (raw[j].toInt() and 0xFF) or
                ((raw[j + 1].toInt() and 0xFF) shl 8) or
                ((raw[j + 2].toInt() and 0xFF) shl 16) or
                ((raw[j + 3].toInt() and 0xFF) shl 24)
            j += 4
            i++
        }
        return out
    }

    private companion object {
        /** 块宽 4,096 项 = 16 KiB 背衬（与 [BlockRefs] 同一条）：段 3 偏移表 411 个块位。 */
        const val IBLOCK_SHIFT = 12
        const val IBLOCK = 1 shl IBLOCK_SHIFT
        const val IBLOCK_MASK = IBLOCK - 1
    }
}

/**
 * 段 3 的**惰性语句池**（M10-MEM：函数体/语句记录按需解码）。
 *
 * ## 它换掉了什么
 *
 * 改造前 `decodeProgram` 把段 3 的全部记录一次解进堆：全量产物 1,716,637 条语句
 * （perf-report §2：外壳 62.6 MiB + args 子树 + 原文 131.0 MiB），装载完就常驻，
 * 真机 512 MiB 挡位在解码中途 OOM。现在装载只付三样：
 *
 * 1. **记录偏移表** `IntArray(recordCount)`（4 B/条 ≈ 6.7 MiB）—— 由 [RecordSource.buildRecordOffsets]
 *    的索引趟产出，那一趟按原顺序把每条记录解出来**当场丢弃**，所以畸形产物仍在
 *    装载期、仍在同一个字节位置抛出同一句话；
 * 2. **条目缓存**（MEM7 刀 2 起是分块表，只有被物化到的块才占槽 ≈ 6.7 MiB → 装载后 1.7 KiB）
 *    —— 同一个下标恒返回同一实例，
 *    契约 C2 的身份表口径不变（数据节仍以语句实例为键）；
 * 3. 节点表本身也是**扫出来的**（M-MEM1，口径同段 2 的 M12-EXPRLAZY）：工作线程只留「每条
 *    节点记录的起始偏移」，装载期回放摸到的少数节点在收尾一并弃掉
 *    （[RecordSource.discardBuiltNodes]）；之后每条语句只补
 *    **它自己引用到的那些节点**：节点表也带一张「每条节点记录的起始偏移」索引（稀疏索引），
 *    [RecordSource.lazyEnsure] 按那个偏移重放一条节点记录，子节点没建就按后序性递归补。
 *    前缀形态（[RecordSource.buildPrefixThrough]）只留作递归超深的退路 —— 2026-10-21 实测
 *    取用 1,000 条高下标语句，前缀形态要 +138.5 MiB 常驻，稀疏索引形态只要 +0.2 MiB
 *    （`LazyStatementDecodeTest.真实产物：取用 1000 条语句只付 1000 条的内存` 钉住 ≤ 24 MiB）。
 *
 * 于是「开局常驻」与**真跑到的语句数**成正比，与语料规模无关。
 *
 * ## 为什么语义不会变
 *
 * 取值走的是**同一个** [RecordSource.readStatement]、同一个段窗口、同一条记录起始偏移，
 * 读序与改造前的顺序解码逐字段相同；`remaining` 类判界用「到文件尾」的同一口径
 * （[StreamCursor]），所以同一条记录在哪个位置解都得到同样的结果与同样的报错。
 * 规范化去重（[ArgInterner]）推迟到每条物化时按条做，表是同一张、种子同一个
 * （[seedInterning] 灌表达式池根，与 [com.eratw.port.core.code.Program.internStatementArgs]
 * 的种子段同口径）⇒ **按下标升序整池取用**（`.erbc` 再编码、对拍装置）时代表实例的
 * 选中次序与改造前逐条相同。
 *
 * ## 生命周期
 *
 * 本类持有段 3 的**整段只读映射**（[SectionWindow] 的 pinned 形态，堆内 0 常驻），
 * 与 `Program` 同寿：文件通道可以在装载返回前关掉（关通道不 unmap，M8-COD-EMAP 同一口径），
 * 但产物文件在 Program 存活期间不能替换/删除。
 *
 * TODO(verify)：真机（ART）上这份整段映射的地址空间占用与 RSS 回落时机 ——
 * 全量语料语句段 196,193,040 B ≈ 187 MiB 的地址空间窗口；64 位 APK 无压力，
 * **32 位进程**（地址空间约 3 GiB，同一条产物还要给 CODE 段 73 MiB 与串池留位）
 * 是否装得下需要组长在 32 位机型上取一次数；如果不行，退路是回到按 [WINDOW_BYTES]
 * 换块的窗口（语义不变，只是每次跳下标多一次 mmap）。
 *
 * ## 波次 C：压扁即弃（T2-64）
 *
 * 波次 B 在 proc 桥构建期把整池物化一遍再压成扁平流（[FlatStatements]）：装载多付 ~7.8 s
 * 解码 + ~1.9 s 压扁，**且语句树整池常驻 ≈390 MB**（CONTRACT-T2-64 §9.5）。波次 C 把这一步
 * 前移进装载链、并换成 [buildFlatStatements] 的流式形态：逐条记录「解码 → 规范化 → 写入 →
 * 弃树」，条目**不进** [cached]，所以 `materializedCount` 装载后仍是 0、语句树不再整池驻留。
 *
 * 读面契约不变：[statementAt] 仍是「同一下标恒同一实例」（首次取用解码并缓存），
 * 因为数据节以语句实例为键（`ProcessRuntime.DataSectionSource`，契约 C2）、`Vm` 的 L1 备忘
 * 与探针实现都按实例认语句；「压扁即弃」只让**装载趟**绕过这份缓存，不改变诊断/兜底路径
 * 的语义。装载趟之后的节点引用（[RecordSource] 的节点表）反而全在，重解码一条语句不必
 * 再碰映射里的节点字节。
 *
 * ## 并发口径（CMP-56）
 *
 * `Program.statement()` 是 public：任何第二线程接进来都会与 VM 线程抢同一条惰性解码路径。
 * 取用面因此分成两层 —— 条目槽是 `AtomicReferenceArray`（锁外命中的元素读有 volatile
 * 语义），未命中才进 [materializeLock] 串行解码；共享的 `RecordSource.nodes`/ensureDepth、
 * 段 3 窗口与串表 `scratch` 全在锁内，保证「同一下标恒同一实例」且不会把两条记录的
 * 串字节混成一条。三个生产事实不变：单线程 VM 下锁接近零竞争、装载期仍然零物化、
 * 按升序整池取用时的代表实例次序与整池档逐条相同。
 */

/**
 * 运行期交接门（stab-b 修复批，2026-11-18）：装载/诊断路径与**运行期物化**的分界。
 *
 * 移植自有面（ADR-005 判词，原版无锚）：erbc 是移植自研产物格式，原版 ERB 装载期
 * 一次性解析、没有「惰性物化」对应面 —— 坏脚本 = 装载期红字/拒载，顶层
 * `catch (Exception)`（Process.cs:462-476）红字继续。移植侧的惰性池把同一类损坏
 * 推迟到「首次取用才解码」，如果此刻把装载层异常（ErbcFormatException 一族）裸抛进
 * VM 执行栈，`ProcessRuntime.executeCore` 只盖章 CodeEE / ExprEvalException
 * （ProcessRuntime.kt:1598-1608）⇒ 非 CodeEE 直穿 → VM 线程死 → 停机失败屏，
 * 结局比原版重且无「红字后继续」的退路。裁定（组长 2026-11-18）：**运行期**物化失败
 * 转 CodeEE（损坏原因 + 位置，玩家可见）走红字、该语句失败、会话继续；
 * 禁止吞异常、禁止静默；同节点首个失败即收敛（后续请求重抛同一收敛实例，
 * 不重复解码、不新建错误对象）。
 *
 * 「运行期」的判定就是本门：`LazyStatementRecords.releaseRaws` 翻位 —— 它由
 * `Program.releaseStatementRaws`（ProcessRuntime 构造期，Program.kt:1003-1020）调用，
 * 是「装载/装配结束、VM 开始执行」的既有交接点。门关着（装载趟、诊断快照、
 * 变异差分测试、`loadMappedEager` 对照档）一切异常形状**逐字保留**：装载期失败
 * 仍由 ProgramLoader 的四类 catch 收口成 ErbcLoadException/失败屏，惰性档与整池档
 * 的「异常类型与消息逐字相同」对拍（ErbcStreamEquivalenceTest / LazyStatementDecodeTest）
 * 靠的正是这条不变量；门开着（VM 执行期）物化失败才收敛成 CodeEE 走红字。
 *
 * [source] = 产物标识（与装载层 withSource 同口径的路径），收敛文案带上它，
 * 多产物（主程序 + mod 补丁段）场景能指认是哪份产物坏了。
 */
internal class RuntimeMaterializationGate(
    /** 产物标识：收敛文案的「哪份产物」维度（`file.path.toString()`，同 [MappedExprSource] 的 source）。 */
    val source: String,
) {
    /** true = 已越过装载/装配交接（`releaseRaws` 翻位）；此后惰性物化失败按运行期口径收敛 CodeEE。 */
    @Volatile
    var runtimeEntered: Boolean = false
        private set

    /** 运行期交接（仅 `LazyStatementRecords.releaseRaws` 调用 —— 装配链与执行链的既有分界点）。 */
    fun enter() {
        runtimeEntered = true
    }
}

/**
 * 运行期物化失败的**收敛备忘**（stab-b 修复批）：下标 → 首个失败收敛出的 [CodeEE]。
 *
 * 四个惰性物化面（语句 / 表达式 / 函数 / 形参名）各持一份实例；条目数 ≤ 实际坏记录数，
 * 正常产物恒空，只在失败路径读写，热路径零成本。「同节点不重复抛」的落点：同一下标的
 * 后续失败在备忘命中后**重抛同一实例**（首个失败即收敛：不重复解码产生新错误对象）。
 */
internal class MaterializationFailures(private val gate: RuntimeMaterializationGate) {

    private val map = HashMap<Int, CodeEE>()

    /**
     * 收敛本体（调用方已判门开）：同 key 已有收敛实例 → 原样返回；否则新建带位置与
     * 损坏原因的 [CodeEE]、挂 [cause] 进因果链并记入备忘。[line] 为 best-effort 取行
     * （记录头自身损坏/窗口不可读时折 -1 走「无位置」口径，[CodeEE.displayLine] 对负数
     * 原样返回）—— 取行失败不影响收敛本身的形状。
     */
    fun converged(key: Int, what: String, cause: Throwable, line: () -> Int = { -1 }): CodeEE =
        synchronized(map) {
            map[key] ?: CodeEE(
                "产物损坏：$what $key 物化失败（${gate.source}）：${cause.message ?: cause.typeSimpleName()}",
                line = runCatching(line).getOrDefault(-1),
            )
                .apply { initCause(cause) }
                .also { map[key] = it }
        }

    /**
     * 内存不足的**收敛**（OOM-B2，2026-12-01）：仍是 [CodeEE]（VM 只认这一族，理由同
     * [convergeOrRethrow]），但**不进** [map]、文案也不写「产物损坏」。
     *
     * 备忘的设计前提是「同一下标的失败是**确定性**的」—— 产物字节坏了，重读一万次还是坏的，
     * 所以首个失败即收敛、后续同下标重抛同一实例（见类头）。`OutOfMemoryError` 不满足这个
     * 前提：它是**分配那一刻**的瞬时状态。真机报告 B 的形状正是踩在这条错误前提上 ——
     * 语句 1195043 在堆贴顶时解不出来（16,400 B 的块背衬分配失败），被记成「产物损坏」；
     * 此后哪怕堆早已回落，同一条**健康**记录每次取用都重抛同一个「产物损坏」：把一个内存
     * 事件钉成永久的数据损坏，还把归因（`program.erbc` 坏了）指错方向。
     *
     * 所以这一族走单独一条：文案写「内存不足」+ 根因原文（ART 的 `Failed to allocate …`
     * 自带 free / target 读数，是判断保留线够不够的第一手数据），[line] 照旧 best-effort，
     * **不备忘** —— 下一次取用重新判，堆回落即恢复正常物化。
     *
     * **本函数自己也可能分配**（拼一段几百字节的文案 + 一个 `CodeEE`）。ART 在「回收后空闲
     * < 堆上限 1%」时对**任何**分配都直接放弃，所以这一发有反噬的风险：贴顶时刻连这段文案都
     * 建不出来，就会在 OOM 处理器里再抛一个 OOM。此时唯一能做的动作是**不分配** —— 原样上抛
     * 原始 [cause]（形状退回改造前，但绝不在处理器里制造第二个失败点）。
     */
    fun outOfMemory(key: Int, what: String, cause: Throwable, line: () -> Int = { -1 }): CodeEE =
        try {
            CodeEE(
                "内存不足：$what $key 物化中断（${gate.source}）：${cause.message ?: cause.typeSimpleName()}",
                line = runCatching(line).getOrDefault(-1),
            ).apply { initCause(cause) }
        } catch (_: OutOfMemoryError) {
            // 文案都建不出来 ⇒ 认命：不再分配任何东西，把原始 OOM 原样交出去。
            throw cause
        }

    /**
     * 口径分派：门关（装载/诊断）原样上抛 [cause] —— 惰性档与整池档的「异常类型与消息
     * 逐字相同」对拍（ErbcStreamEquivalenceTest / LazyStatementDecodeTest）和 ProgramLoader
     * 的四类 catch 收口都靠这条不变量；[CodeEE] 原样透传（已是受控错误，不二次包装）。
     * 门开（运行期首次物化失败，产物磁盘损坏 / 补丁窗口被改）：裸抛非 CodeEE 会直穿
     * `ProcessRuntime.executeCore` 的 CodeEE 盖章点 → VM 线程死 → 停机；收敛成 CodeEE
     * 走红字、该语句失败、会话继续（组长裁定 2026-11-18，移植自有面 ADR-005 判词，
     * 原版无惰性物化对应面、无锚，判据自立）。
     *
     * `OutOfMemoryError` 单列一条（[outOfMemory]）：收敛成 CodeEE 是同一个「不把 VM 线程
     * 带走」的理由，但**不许**归到「产物损坏」、也不许进备忘 —— 那不是数据问题，是堆问题。
     */
    fun convergeOrRethrow(key: Int, what: String, cause: Throwable, line: () -> Int = { -1 }): Nothing {
        if (cause is CodeEE || !gate.runtimeEntered) throw cause
        if (cause is OutOfMemoryError) throw outOfMemory(key, what, cause, line)
        throw converged(key, what, cause, line)
    }
}

/**
 * 运行期缓存的**堆准入**（OOM-B2，2026-12-01）：惰性解码路径上「先还、再降级」的两段判式。
 *
 * ## 它接在哪一发的后面
 *
 * 真机报告 B 死在 `LazyStatementRecords.statementAt` 的块填充上：条目缓存的第 N 块要
 * 16,400 B 背衬，此时 ART 只剩 4.5 MiB 且「回收后空闲 < 1%」⇒ 直接放弃分配 ⇒ 一条健康
 * 语句被报成「产物损坏」。堆不是这一块吃满的（那一块只占 16 KiB），它是被**长寿命结构**
 * 一路顶到悬崖边的；此前的处置只有两种：接着长（并死）或整表清（`RELEASE_*` 水位，
 * 挂在回合/页中检查点上，两次检查点之间的指令里根本来不及）。
 *
 * ## 两段判式分别管什么
 *
 * - [beforeDecode]（解码**前**）：堆已进保留线（[HeapReserve.reserveBytes]）⇒ 先还一次
 *   运行期代码缓存（[release]，与宿主 `releaseCodeCachesIfHeapHigh` 同一动作），还完仍
 *   不够就**停缓存**（`suspended`）。停缓存期间不再反复还 —— 每 250 ms 检查点扫一遍块表
 *   换不回几百 KB，却是贴顶时刻最不该制造的垃圾。
 * - [admitBlock]（写缓存**前**，只在块未分配时问）：解码本身会吃掉一些余量，所以块要不要
 *   新分配必须**解码后**再判一次；不够就让这一条直通（返回 false），绝不硬分配。
 *
 * ## 降级的语义代价（写清楚，不许悄悄发生）
 *
 * 直通的语句**照常返回**、钉住表（CALLSHARP 候选 / 数据节）照常写 —— 只有「条目缓存」这一层
 * 加速面被关掉，所以停缓存期间同一下标重复物化会解出逐字段相同的新实例。这不破坏任何契约：
 * 类头承诺的是「未被逐出的**块内**下标恒同一实例」，而直通的条目从来就不在块里。
 * 换来的是一条底线：堆贴顶时游戏继续跑，而不是把本回合中止在一条假「产物损坏」上。
 *
 * ## 可测性
 *
 * 四个读数（`release` / `enabled` / `freeBytes` / `maxBytes`）全是注入的，单测直接喂数值序列，
 * 不依赖测试 JVM 的实际挡位（dev 机 `maxMemory` 往往几十 GiB）。
 *
 * ## 两条不许越的边界
 *
 * - **回收失败不许改解码出口**：[release] 在宿主那一侧本来就是 `runCatching` 兜的
 *   （`GameHost.releaseCodeCachesIfHeapHigh` 的「回收失败（游戏照常）」，逐出回调接的是 VM 的
 *   语句备忘失效，任何一环都可能抛）。本类同样整段兜住：回收炸了就按「没还回来」处理
 *   （停缓存 + 直通），异常绝不穿进 [LazyStatementRecords.statementAt] 的语句取用面 ——
 *   那里是 VM 的执行路径，非 `CodeEE` 会直穿 `executeCore` 的盖章点把 VM 线程带走。
 * - **未武装（装载趟 / 编译器档）不参与准入**：[enabled] 关着时两段判式全放行，行为与改造前
 *   逐字相同 —— 装载期那条 `BlockRefs` 上没有运行期上界，整表清会破坏「同一下标恒同一实例」
 *   的装载期承诺；装载是否装得下由装载侧的 tight 预检负责，不归这里。
 *
 * 线程口径：只由持 `materializeLock` 的那一个线程调（`release` 会再次取同一把锁，重入安全）。
 */
internal class CacheAdmission(
    private val release: () -> Unit,
    private val enabled: () -> Boolean = { true },
    private val freeBytes: () -> Long = { HeapReserve.freeBytes() },
    private val maxBytes: () -> Long = { HeapReserve.maxBytes() },
    private val clockMs: () -> Long = { System.nanoTime() / NANOS_PER_MILLI },
) {

    /**
     * 停缓存计数面（W4，契约 §1.2 第 5 条）。
     *
     * 改造前这里是一处**静默降级**：回收异常被 `runCatching` 吞掉、`suspended` 一置位就再没人知道
     * 「这台设备已经关掉条目缓存加速面多久、关了几次、为什么关」。玩家侧只表现为「越玩越卡」，
     * 取证时无从判定。本计数面把四件事记成可读账：进入停摆次数、累计停摆时长、
     * 回收异常次数、最近一次停摆原因。
     *
     * 热路径口径：`beforeDecode` 每次语句物化都进，这里只做 `Long` 自增与一次时钟读，
     * 不分配、不拼串；串只在 [describe] 里拼（诊断口径，非热路径）。
     */
    /** 进入停摆的累计次数（只在 false → true 的转变点 +1，停摆期间不重复计）。 */
    private var suspendEntries = 0L

    /** 累计停摆毫秒数（每次解除时把「本次停摆时长」加上去；未解除的那一段不在账上）。 */
    private var suspendedTotalMs = 0L

    /** 回收回调抛异常的次数（这是 `runCatching` 原来完全吞掉的那一类）。 */
    private var releaseFailures = 0L

    /** 最近一次进入停摆的原因：`RELEASE_FAILED` / `NO_HEADROOM`，`null` = 从未停过。 */
    private var lastSuspendReason: String? = null

    /** 本次停摆的起点（毫秒；0 = 未停摆）。 */
    private var suspendSinceMs = 0L

    /** 是否已停缓存：进保留线且还不回来时置位，回到保留线之上自动解除。 */
    private var suspended = false

    /** 解码前判式：true = 本条**不写条目缓存**（直通）。 */
    fun beforeDecode(): Boolean {
        if (!enabled()) return false
        val max = maxBytes()
        if (suspended) {
            if (!HeapReserve.admit(freeBytes(), max, 0L)) return true
            resume()
            return false
        }
        if (HeapReserve.admit(freeBytes(), max, 0L)) return false
        // 回收是尽力而为：炸了等于没还回来（见类头第二条边界），异常不上抛——但**要记账**
        // （原先这一行是纯 `runCatching`，失败与「还了但没还够」在账上无法区分）。
        val released = runCatching { release() }.isSuccess
        if (!released) releaseFailures++
        if (HeapReserve.admit(freeBytes(), max, 0L)) return false
        suspend(if (released) REASON_NO_HEADROOM else REASON_RELEASE_FAILED)
        return true
    }

    /** 置停摆态并记一笔进入（[reason] 进 [lastSuspendReason]）。 */
    private fun suspend(reason: String) {
        suspended = true
        suspendEntries++
        suspendSinceMs = clockMs()
        lastSuspendReason = reason
    }

    /** 解除停摆并把本次时长并入累计（时钟回拨时按 0 计，不让负数污染账）。 */
    private fun resume() {
        val since = suspendSinceMs
        if (since != 0L) {
            val elapsed = clockMs() - since
            if (elapsed > 0L) suspendedTotalMs += elapsed
        }
        suspended = false
        suspendSinceMs = 0L
    }

    /** 进入停摆的累计次数（W4 读数；装载趟与 [enabled] 关闭时不参与）。 */
    fun suspendEntryCount(): Long = suspendEntries

    /** 累计停摆毫秒数（不含正在进行的这一段）。 */
    fun suspendedMillis(): Long = suspendedTotalMs

    /** 回收回调抛异常的次数（「按没还回来处理」的真实发生次数）。 */
    fun releaseFailureCount(): Long = releaseFailures

    /** 当前是否在停摆态。 */
    fun isSuspended(): Boolean = suspended

    /** 最近一次进入停摆的原因；从未停过为 `null`。 */
    fun lastSuspendReasonOrNull(): String? = lastSuspendReason

    /**
     * 诊断行：`cache susp=3 totalMs=4120 relFail=1 now=0 reason=NO_HEADROOM`。
     *
     * 进 `mem.txt` 的六相位快照（契约 §2.4 口径：观测量进 mem，不塞 trail）。
     * 未停过时 `reason=-`，不写假读数。
     */
    fun describe(): String {
        val now = if (suspended) 1 else 0
        return "cache susp=$suspendEntries totalMs=$suspendedTotalMs " +
            "relFail=$releaseFailures now=$now reason=${lastSuspendReason ?: "-"}"
    }

    /** 写缓存前判式：块已分配（不再新增背衬）恒放行；要新分配时按 [blockBytes] 过保留线。 */
    fun admitBlock(blockAllocated: Boolean, blockBytes: Long): Boolean {
        if (!enabled()) return true
        if (suspended) return false
        if (blockAllocated) return true
        return HeapReserve.admit(freeBytes(), maxBytes(), blockBytes)
    }

    companion object {
        private const val NANOS_PER_MILLI: Long = 1_000_000L

        /** 停摆原因：还过一次仍不够（回收正常但没还够）。 */
        private const val REASON_NO_HEADROOM: String = "NO_HEADROOM"

        /** 停摆原因：回收回调本身抛了（与「还了但没还够」区分开，这是 W4 要暴露的那一类）。 */
        private const val REASON_RELEASE_FAILED: String = "RELEASE_FAILED"
    }
}

internal class LazyStatementRecords(
    private val arena: RecordSource,
    private val window: SectionWindow,
    private val fileSize: Int,
    private val recordOffsets: RecordOffsets,
    private val gate: RuntimeMaterializationGate,
) : LazyStatementPool {
    /**
     * 条目槽（CMP-56 + MEM7 刀 2）：分块引用表，**只有被物化到的块才分配**。
     *
     * 取用面是 public（`Program.statement`），任何第二线程接进来都和 VM 线程抢同一条
     * 惰性解码路径；元素读取要具备 volatile 语义（发布）才能走锁外快路径 —— 块内元素仍是
     * `AtomicReferenceArray`，与改造前逐槽等价，只是 1,716,636 个「永远空着的槽」不再常驻。
     */
    private val cached = BlockRefs<Statement>(recordOffsets.size)

    // ---- 运行期条目缓存的块级 LRU 上界（2026-11-17；取值口径见 RUNTIME_STMT_ENTRY_BUDGET）----
    //
    // 与 [RecordSource] 节点表同形：上界按**块**计（4,096 槽/块），超预算逐出戳最冷的
    // 那一块，热块（正在跑的循环与最近访问的代码）按访问戳天然幸存。整表重置型收缩被
    // 否决过（见 RUNTIME_NODE_ENTRY_BUDGET 的实测：引导 3 分钟拖到 28 分钟）。
    // 状态与算法见 [StatementBlockLru]；线程口径：填块/逐出全在 [materializeLock] 内
    // （= VM 线程 + 诊断线程串行解码），快路径的 touch 是锁外一次 LongArray 写
    // （与节点表 nodeAt 同口径：最坏只是戳略旧）。

    /** 条目缓存的块级 LRU（未武装 = 无界，装载趟与编译器档口径）。 */
    private val blockLru = StatementBlockLru { cached.clearBlock(it) }

    /**
     * 物化慢路径的实例锁（CMP-56）。锁住的不只是条目表，还有三样**共享可变状态**：
     * [RecordSource.nodes]（惰性节点表 + ensureDepth）、段 3 的 [window]（`SectionWindow`
     * 的 buf/view 是实例字段）、串表的 `scratch` 复用缓冲。任一并发访问都会让同一下标
     * 解出两个实例、或把两条记录的串字节混成一条 ⇒ 必须整段串行。
     *
     * 快路径（[cached] 命中）不拿锁；生产 VM 单线程时锁只在首次物化时短暂竞争。
     * 钉住表的写入共用这一把（传给 [StatementPins] 的构造参数），两表必须互斥，
     * 否则声明钉住与同下标的并发物化会各写一份实例。
     */
    private val materializeLock = Any()

    /**
     * 钉住表（[StatementPins]；空表 = 未声明钉住）。
     *
     * 四个身份契约成员（[pinStatementIdentities] / [pinnedStatements] / [statementPinOverflow] /
     * [setStatementEvictionSink]）**不**由它委托：[setStatementEvictionSink] 必须落在
     * [blockLru]（纪元回调接的是条目缓存逐出侧），委托会把回调接到钉住表的空实现上，
     * 逐出后 Vm 的 64 槽 L1 备忘就再也收不到失效信号（实测该委托让纪元用例转红）。
     */
    private val pins = StatementPins(recordOffsets.size, { cached.get(it) }, materializeLock)

    /** 运行期块逐出次数（诊断读数；装载趟不计）。委托读 [StatementBlockLru.evictions]。 */
    override val statementCacheEvictions: Int
        get() = blockLru.evictions
    private val interner = ArgInterner()

    /**
     * 运行期逐条 interning 开关（见 [LazyStatementPool.setRuntimeInternForDiag]）。
     *
     * **默认关**（2026-12-11 实测改定，`StmtMaterializeProbeTest` 无界预算档）：
     * 开 536µs/条 vs 关 222µs/条（真产物 2,051,238 条语句、evi=0、GC 两次 34ms）——
     * 反射结构化哈希 + 整棵参数子树遍历占单条物化成本 ~59%，而它在这条路径上几乎不产生
     * 去重收益：`.erbc` 的表达式池按 node 下标共享实例（`RecordSource.nodeAt` 的缓存 +
     * 节点记录本身的池序），同一形态结点本就同一下标；`ErbcWriter.RecordSink.memo` 按
     * `Expr` 值相等去重，所以「语句侧是否让位给代表」不改变再编码字节。
     *
     * 语句实例身份由池下标（[statementAt] 的条目缓存）钉住，不依赖 interner。
     * 装载期的整池一次性 interning（`Program.internStatementArgs` 的种子段）不受影响。
     */
    @Volatile
    private var runtimeInternEnabled = false

    override fun setRuntimeInternForDiag(enabled: Boolean) {
        runtimeInternEnabled = enabled
    }

    /** 诊断 / A-B：转发到记源串表的短串备忘上界（PERF-STRMEMO）。 */
    override fun setRuntimeShortMemoLimitForDiag(limit: Int) {
        arena.setRuntimeShortMemoLimitForDiag(limit)
    }

    /** 诊断 / A-B：转发到记源串表的直接映射短串缓存槽数（PERF-STRMEMO）。 */
    override fun setRuntimeShortMemoDirectSlotsForDiag(slots: Int) {
        arena.setRuntimeShortMemoDirectSlotsForDiag(slots)
    }

    /** 诊断 / A-B：物化时跳过源码行解码（PERF-RAW-LAZY）。 */
    override fun setRuntimeSkipRawForDiag(skip: Boolean) {
        arena.setRuntimeSkipRawForDiag(skip)
    }

    /**
     * 本回合**触及过**的语句块位图（PERF-TURN-PROFILE 第二轮，2026-12-11）。
     *
     * 回答问题：一个日结算回合到底踩到多少不同块。它与驻留块数、逐出数的三角关系直接
     * 决定下一刀的处方 ——
     * - 触及块数 ≈ 驻留块数（预算内）⇒ 工作集本来就装得下，瓶颈在单价（已由 interning 默认关削掉一半）；
     * - 触及块数 ≫ 预算块数、且每块填充稀疏 ⇒ 是**块粒度**问题（4,096 条的块在跨文件取指下
     *   每块只落地几条，预算按块折等于极大浪费），该改按条记账或细块；
     * - 触及块数 ≫ 预算块数、且每块填充接近满块 ⇒ 纯容量问题，抬预算或分档。
     *
     * 成本：每次取指/填充一次数组读 + 位或（≈1 ns）；回合边界由宿主清零。并发写
     * （VM 线程 + 诊断线程）非原子，最坏丢一位 —— 诊断读数可接受（与 `touch` 的戳口径一致）。
     */
    private val touchedBlocks = LongArray((cached.blockCount + TOUCH_WORD_MASK) ushr TOUCH_WORD_SHIFT)

    /** 标记一块被取指触及（[touchedBlocks] 的位或；见该字段 KDoc）。 */
    private fun markTouched(bi: Int) {
        val w = bi ushr TOUCH_WORD_SHIFT
        touchedBlocks[w] = touchedBlocks[w] or (1L shl (bi and TOUCH_WORD_MASK))
    }

    override fun statementTouchedBlocks(): Int {
        var n = 0
        for (v in touchedBlocks) n += java.lang.Long.bitCount(v)
        return n
    }

    override fun resetStatementTouch() {
        java.util.Arrays.fill(touchedBlocks, 0L)
    }

    /**
     * 运行期物化失败的收敛备忘（stab-b 修复批，口径见 [MaterializationFailures]）。
     * 访问全部在 [materializeLock] 内（statementAt 的解码段本就在锁内），无热路径成本。
     */
    private val failures = MaterializationFailures(gate)

    /**
     * 堆准入（OOM-B2，口径见 [CacheAdmission]）：`release` 接本池自己的 [runtimeCacheRelease]
     * —— 与宿主 `GameHost.releaseCodeCachesIfHeapHigh` 在页中 / 回合边界拨的是同一个动作，
     * 这里只把触发点补到「分配那一刻」（两次检查点之间的指令里，水位判据根本来不及）。
     */
    private val admission = CacheAdmission(
        release = { runtimeCacheRelease },
        enabled = { blockLru.isArmed },
    )

    /** 原文是否已被释放（`Program.releaseStatementRaws` 转发过来）。 */
    private var rawsReleased = false

    // ---- 诊断计时（PERF-STMT-SPLIT，2026-12-11）----
    //
    // 回答「设备上一条 22 µs 的冷物化花在哪」：解码（readStatement 的参数树递归）与
    // 堆准入 + 写缓存 + 记账各占多少。只在探针打开开关时取时钟，产品路径零成本。
    @Volatile
    private var diagTiming = false
    private var diagDecodeNs = 0L
    private var diagAdmissionNs = 0L
    private var diagStoreNs = 0L
    private var diagPaths = 0L

    override fun setRuntimeProfileForDiag(enabled: Boolean) {
        diagTiming = enabled
        if (enabled) synchronized(materializeLock) {
            diagDecodeNs = 0L
            diagAdmissionNs = 0L
            diagStoreNs = 0L
            diagPaths = 0L
        }
    }

    override fun runtimeProfileForDiag(): LongArray? =
        if (!diagTiming && diagPaths == 0L) {
            null
        } else {
            longArrayOf(diagDecodeNs, diagAdmissionNs, diagStoreNs, diagPaths)
        }
    /** 已物化条数（诊断/perf 装置读数用；不参与任何取值）。 */
    @Volatile
    override var materializedCount: Int = 0
        private set

    /**
     * 回收的分块分母（见 [LazyStatementPool.releaseBlockDivisor]）：1 = 整块还。
     * 只由 [Program.releaseRuntimeCodeCaches] 在调用回收前写、之后归 1。
     */
    override var releaseBlockDivisor: Int = 1

    override val totalCount: Int get() = recordOffsets.size

    @Suppress("TooGenericExceptionCaught")
    override fun statementAt(index: Int): Statement {
        if (index < 0 || index >= recordOffsets.size) {
            // 越界分支（stab-b 修复批）：门关 = 原样 IOOBE（防绕过 VM 判界的调用方，装载期
            // 对拍与 LazyStatementDecodeTest 靠这条形状）；门开 = 运行期口径，同一句文案
            // 收敛成 CodeEE 走红字（VM 调度层自己的判界在 Vm.kt:2338-2340 先行，这里只是
            // 绕过 VM 的直取面——诊断快照、flat 片构建——的运行期兜底）。
            if (gate.runtimeEntered) {
                throw CodeEE("语句池下标越界: $index（共 ${recordOffsets.size} 条）（${gate.source}）")
            }
            throw IndexOutOfBoundsException("语句池下标越界: $index（共 ${recordOffsets.size} 条）")
        }
        cached.get(index)?.let { hit ->
            val bi = index shr BlockRefs.BLOCK_SHIFT
            blockLru.touch(bi)
            markTouched(bi)
            return hit
        }
        // OBS2-L2 探针（**只加探针**，锁的粒度/顺序/语义一字未动）：被观察的还是
        // [materializeLock] 这一把、还是「双检 + 解码 + 去重 + 写回」这一段；把块的值交出来
        // 只为了让记录点落在监视器**外侧**（LockWatch 类 KDoc 的叶锁不变式，形状照
        // `core/loader/MappedErbc.kt:843` 的 program 段）。未挂载时 watch == null ⇒ 不取时钟、
        // 不进 LockWatch、零分配。锁内双检的「别的线程已物化」早退**不记样本**（同 MappedErbc 口径）。
        val watch = LockWatch.handleOrNull()
        val enterNs = if (watch === null) 0L else System.nanoTime()
        val created = synchronized(materializeLock) {
            val acquiredNs = if (watch !== null) System.nanoTime() else 0L
            // 双检：并发的第二个线程在锁外可能也看到 null，这里必须再查一次（CMP-56）。
            // 钉住表也在这条快路上（钉住条目从不进 [cached]，见 [StatementPins] 的 KDoc）。
            val hit = cached.get(index) ?: pins.instanceAt(index)
            // tag = 本段在锁内解码的语句条数（命中路径恒 0；逐条物化恒 1）。
            var decoded = 0L
            val result = if (hit != null) {
                val bi = index shr BlockRefs.BLOCK_SHIFT
                blockLru.touch(bi)
                markTouched(bi)
                hit
            } else {
                decoded = 1L
                val timing = diagTiming
                val admissionStart = if (timing) System.nanoTime() else 0L
                // 堆准入（OOM-B2）：解码前先还一次缓存；堆已进保留线且还不回来 ⇒ 本条直通
                // （不写条目缓存），解码本身照做 —— 见 [CacheAdmission] 的语义代价一节。
                val bypassCache = admission.beforeDecode()
                val decodeStart = if (timing) System.nanoTime() else 0L
                try {
                    val s = arena.readStatement(StreamCursor(window, recordOffsets.get(index), fileSize))
                    val decodeEnd = if (timing) System.nanoTime() else 0L
                    // 按条规范化去重：与改造前整池一次遍历共用同一张表，只是把每条的工作挪到物化时
                    if (runtimeInternEnabled) interner.internOne(s)
                    if (rawsReleased) s.releaseRaw()
                    if (!pins.put(index, s)) {
                        // 写缓存前第二道判式：块未分配时要先问「扣掉保留线还够不够 16,400 B」
                        // （报告 B 就死在这 16,400 B 上）；不够就直通，绝不硬分配。
                        val block = index shr BlockRefs.BLOCK_SHIFT
                        if (!bypassCache &&
                            admission.admitBlock(cached.hasBlock(block), BlockRefs.BLOCK_BYTES.toLong())
                        ) {
                            // MEMBUDGET-1 接线（A 相，2026-12-18）：语句块缓存落块前过门禁
                            // （账本 = MemoryGovernor 唯一实例；cap = 代码缓存档，未接时回落临时档）。
                            // 只有**新分配**一块才算峰值（块已存在 = 复用，0 字节）；未武装时
                            // request 必发票据，行为与接线前逐字相同；武装后拿不到额度抛
                            // ImageLoadFailure —— 在本 try 内被 convergeOrRethrow 收敛（运行期）
                            // 或原样上抛（装载/诊断门关），不会留下半写的块缓存。
                            val newBlock = !cached.hasBlock(block)
                            val ledger = MemoryGovernor.ledger
                            val grant = DecodeGate.acquire(
                                ledger = ledger,
                                resource = "erbc:block:$block",
                                peak = if (newBlock) BlockRefs.BLOCK_BYTES.toLong() else 0L,
                                cap = MemoryGovernor.statementBlockCapBytes(),
                                shed = MemoryGovernor::shed,
                            )
                            try {
                                cached.set(index, s)
                                blockLru.touchOnFill(block)
                                markTouched(block)
                                DecodeGate.settle(
                                    ledger, grant, success = true,
                                    finalBytes = if (newBlock) BlockRefs.BLOCK_BYTES.toLong() else 0L,
                                )
                            } catch (t: Throwable) {
                                DecodeGate.settle(ledger, grant, success = false)
                                throw t
                            }
                        }
                    }
                    materializedCount++
                    if (timing) {
                        diagAdmissionNs += decodeStart - admissionStart
                        diagDecodeNs += decodeEnd - decodeStart
                        diagStoreNs += System.nanoTime() - decodeEnd
                        diagPaths++
                    }
                    s
                } catch (e: Throwable) {
                    // 门关（装载/诊断）原样上抛、门开（运行期首次物化）收敛 CodeEE —— 口径与
                    // 理由见 [MaterializationFailures.convergeOrRethrow]；行取记录头 0 基源行
                    // （与 [scanStatementHeaders] 同源，记录头损坏时折 -1 走「无位置」口径）。
                    // @Suppress 理由：这里**刻意**接住 Throwable（含 Error）—— 收敛口径要求
                    // 「物化失败任何非 CodeEE 异常」都不得直穿 VM（OOM/栈深的运行期物化失败
                    // 同样要走红字面），根因经 initCause 进因果链，不吞不静默。
                    throw failures.convergeOrRethrow(index, "语句", e) {
                        window.u32At(recordOffsets.get(index) + 1).toInt()
                    }
                }
            }
            if (watch !== null) {
                watch.noteSegment(
                    LockWatch.ID_ERBC_MATERIALIZE_LOCK, enterNs, acquiredNs, System.nanoTime(), decoded,
                )
            }
            result
        }
        return created
    }


    /**
     * CALLSHARP 装载趟扫描（CSHARP-WIRE C2）：逐条记录读**首字节**判语句标签
     * （记录布局 `u8 StmtTag + i32 line + u32 raw + u32 codeName + …`，写序
     * `ErbcWriter.stmtHead`、读序 [RecordSource.readStatement] 同源），命中
     * `StmtTag.CALL_SHARP` 的记录下标升序返回。**不物化任何语句** —— 候选的解码、
     * 规范化与身份保证都归 [statementAt]（调用方对候选逐条走它）。
     *
     * 成本：全量语料 1,716,636 条记录的一趟标签字节扫（顺序映射读，语句段窗口
     * 装载期已整段 pin，生产档不换块、不碰通道），语句对象零常驻。持
     * [materializeLock] 是为了与逐条物化共用同一份窗口游标状态（非 pin 档的
     * `byteAt` 会重映射换块）；生产调用点在会话装配段（VM 线程、无竞争），锁零等待。
     */
    override fun sharpStatementIndices(): IntArray = synchronized(materializeLock) {
        val out = ArrayList<Int>()
        for (i in 0 until recordOffsets.size) {
            if (window.byteAt(recordOffsets.get(i)) == StmtTag.CALL_SHARP) out.add(i)
        }
        out.toIntArray()
    }

    /**
     * 命令面审计扫描（ENGC-3 B4）：逐条记录只读两个字段 —— `u32 line`（偏移 +1）与
     * `u32 codeName`（偏移 +9），把代码名与源行号交给 [visit]。记录头布局
     * `u8 StmtTag + i32 line + u32 raw + u32 codeName`，写序 `ErbcWriter.stmtHead`、
     * 读序 [RecordSource.readStatement] 同源；tag 与 raw 引用于审计无用，跳过。
     * **不物化语句、不进 [cached]、不碰 [interner]** —— 走 [statementAt] 会因
     * 「同一下标恒同一实例」的缓存契约把 171.7 万条语句树全拖进堆（≈+390 MB，
     * 与 `buildFlatStatementsRange` KDoc 记的同一量级）。
     *
     * 为什么不逐字段走 [StreamCursor]：全量 171.7 万条 × 13 字节 = 2,200 万次窗口读，
     * 真产物实测 cold 270 ms / hot 177 ms。改成每条记录两次 [SectionWindow.u32At]
     * （各一次换块判定 + 4 次映射读，只取 `line` 与 `codeName`）后实测 cold 196–214 ms /
     * hot 131–136 ms —— 与「整条 13 字节批量 copy」的写法同量级（映射读的瓶颈在次数，
     * 不在字节数），取更简单的这一种。行号按无符号位型读回（i32 的同 4 字节）。
     * 持 [materializeLock] 的理由与 [sharpStatementIndices] 相同 —— 与逐条物化共用
     * 窗口游标状态（非 pin 档会换块）。
     */
    override fun scanStatementHeaders(visit: (codeName: String, line: Int) -> Unit) {
        synchronized(materializeLock) {
            for (i in 0 until recordOffsets.size) {
                val at = recordOffsets.get(i)
                visit(arena.str(window.u32At(at + 9)), window.u32At(at + 1))
            }
        }
    }

    /**
     * T2-64 波次 C：装载期「压扁即弃」—— 逐条「解码 → 规范化去重 → 写入扁平流 → 当场弃树」。
     *
     * 与 [statementAt] 的关系：那条路把结果写进 `cached`（`Program.statement(i)` 的实例身份契约、
     * 数据节/探针要用），装载期要的恰恰相反 —— 条目**只走一趟**：1,716,636 条解完即弃，
     * 不进缓存、不驻留语句树（桥构建期压扁要先把整池拖回堆里，实测 ≈+390 MB）。
     *
     * 为什么压扁结果与 [statementAt] 逐条同：同一个 [RecordSource]、同一个 [window]、同一张
     * 记录偏移表、同一个 [StreamCursor] 游标 ⇒ 解出的对象图一样（`FlatStmtRoundTripTest` 与
     * 整池 encode 逐槽对拍钉住）；规范化去重也走同一个 [interner]，且在写入**之前**完成
     * （`ArgInterner` 就地改写参数结点，晚了会把非规范实例写进流）。
     *
     * 节点重建走**迭代**补链（[RecordSource.setLoadReplayIterative]）：装载线程的栈尺寸
     * 不受 core 控制，递归下降在 128 KiB 小栈上会 StackOverflowError（`StreamEnsureDepthTest`）。
     */
    override fun buildFlatStatementsRange(from: Int, until: Int): FlatStatements {
        // OBS2-L2 探针（**只加探针**）：装载/建片趟整段持 [materializeLock]，是这一把锁**最长**
        // 的一段持有（一整段的语句解码都在里面），与 [statementAt] 的逐条物化共用同一个挂载点 id
        // （`erbc.materialize.lock`，靠线程名分槽：装载工作线程 vs VM 线程）。
        // 锁的粒度/顺序/语义一字未动：块的值就是原来 `return builder.build()` 的那个实例，
        // `try/finally` 的 `setLoadReplayIterative(false)` 复原照旧在锁内、异常路径不变；
        // 只是把记录点挪到监视器**外侧**（LockWatch 类 KDoc 的叶锁不变式）。
        // 抛异常的路径不记样本（与既有四处挂载同口径）。
        val watch = LockWatch.handleOrNull()
        val enterNs = if (watch === null) 0L else System.nanoTime()
        var acquiredNs = 0L
        var builtCount = 0L
        val built = synchronized(materializeLock) {
            if (watch !== null) acquiredNs = System.nanoTime()
            val native = NativeFlatBridge.buildBlock(window.sourcePath, arena, from, until)
            if (native != null) {
                // tag = 本段在锁内构建的语句条数（原生直编路径与外层口径一致）。
                if (watch !== null) builtCount = (until - from).toLong()
                native
            } else {
                val builder = FlatStatements.Builder(initialStatements = until - from)
                // 复用同一个元素表，避免 171.7 万次 List 分配（`interner.run` 只吃 Iterable）
                val one = ArrayList<Statement>(1)
                arena.setLoadReplayIterative(true)
                try {
                    for (i in from until until) {
                        val s = arena.readStatement(StreamCursor(window, recordOffsets.get(i), fileSize))
                        if (rawsReleased) s.releaseRaw()
                        one.clear()
                        one.add(s)
                        interner.run(one)
                        builder.append(s)
                    }
                } finally {
                    arena.setLoadReplayIterative(false)
                }
                // tag = 本段在锁内解码的语句条数（逐条物化恒 1；装载趟压扁段 = 本趟条数）。
                if (watch !== null) builtCount = (until - from).toLong()
                builder.build()
            }
        }
        if (watch !== null) {
            watch.noteSegment(
                LockWatch.ID_ERBC_MATERIALIZE_LOCK, enterNs, acquiredNs, System.nanoTime(), builtCount,
            )
        }
        return built
    }

    /** 见 [StatementCacheHooks.pinStatementIdentities]（锁由 [pins] 自持）。 */
    override fun pinStatementIdentities(indices: IntArray) = pins.pinStatementIdentities(indices)

    override val pinnedStatements: Int get() = pins.pinnedCount

    override val statementPinOverflow: Int get() = pins.overflowCount

    /**
     * 见 [StatementCacheHooks.setStatementEvictionSink]：回调装到 [blockLru]（条目缓存逐出的一侧），
     * **不是**钉住表。安装动作与填块/逐出同锁，保证「块已清」与「纪元已 ++」是同一次发布。
     */
    override fun setStatementEvictionSink(sink: (() -> Unit)?) {
        synchronized(materializeLock) { blockLru.evictionSink = sink }
    }

    /**
     * 堆压回收：条目缓存整块还 + 段 3 节点表整块还（口径见接口 KDoc）。
     *
     * 属性形态 = [LazyStatementPool.releaseRuntimeCache] 的实现位（接口用模板方法把入口留在
     * 函数上；本类函数数已顶到 detekt TooManyFunctions 阈值，实现位因此让给属性，见接口 KDoc）。
     *
     * 三条边界：
     * - **钉住下标恒同一实例**：钉住集（CALLSHARP 候选 ∪ 数据节，约 4,000 条）散布在在用的块上，
     *   整块弃几乎还不出东西 ⇒ 有钉住的块改按槽清（[BlockRefs.clearSlots]），钉住实例留在原下标。
     * - **在 [materializeLock] 内做**：块清空与 [blockLru] 的纪元回调是同一次发布，
     *   否则 VM 的 64 槽语句备忘会拿陈旧实例去执行/比较。
     * - 节点表那一发同锁（[RecordSource] 的共享可变状态与条目缓存同锁，见 [materializeLock] KDoc）。
     */
    override val runtimeCacheRelease: RuntimeCodeRelease get() = synchronized(materializeLock) {
        val shift = BlockRefs.BLOCK_SHIFT
        val divisor = releaseBlockDivisor.coerceAtLeast(1)
        if (divisor > 1) {
            // 分片档（页中还在跑）：只还最冷的 1/divisor 块，且第一趟跳过本窗口内摸过的块。
            // 钉住实例所在块一律不整块弃（它们的身份契约要求原下标恒同一实例）。
            val quota = maxOf(1, blockLru.liveBlockCount / divisor)
            val stmtBlocks = blockLru.dropColdestBlocks(quota) { block ->
                pins.hasPinnedIn(block shl shift, (block + 1) shl shift)
            }
            val nodeBlocks = arena.dropColdestNodeBlocks(maxOf(1, arena.liveNodeBlocks() / divisor))
            RuntimeCodeRelease(statementBlocks = stmtBlocks, nodeBlocks = nodeBlocks)
        } else {
            // 整块弃：块里没有钉住实例才走这条（钉住表 4,000 条量级，散布在用的块上 ⇒ 大多数块
            // 都含钉住实例，只靠整块弃在真机上几乎还不出东西）。
            val stmtBlocks = blockLru.dropAll { block ->
                pins.hasPinnedIn(block shl shift, (block + 1) shl shift)
            }
            // 含钉住的块改成按槽清：只留钉住实例（身份契约要求原下标恒同一实例），其余槽置空。
            // 判据 lambda 提到循环外 —— 每块一个捕获对象在「堆已经吃紧」的时刻没有意义。
            val keepPinned: (Int) -> Boolean = { idx -> pins.isPinned(idx) }
            var stmtEntries = 0
            for (bi in 0 until cached.blockCount) {
                // 非空块才有槽可清；判据不看 LRU 戳（武装之前填的块戳恒 0，按戳判会整片漏清）。
                if (!cached.isEmptyBlock(bi)) {
                    val cleared = cached.clearSlots(bi, keepPinned)
                    stmtEntries += cleared
                    // 按条记账（PERF-STMT-BUDGET-ENTRIES）：按槽清掉的条数要从块与全表的总数里扣，
                    // 否则逐出闸会把「已经还回去的条目」继续算作驻留。
                    blockLru.noteSlotsCleared(bi, cleared)
                }
                // 钉住实例本来就不进块表（pins.put 命中即不入 cached），所以按槽清完的块通常是
                // 空壳：空背衬一并弃掉，既省 16 KiB，也别让 census 把空壳读成「条目缓存还在」。
                if (cached.isEmptyBlock(bi)) {
                    cached.clearBlock(bi)
                    blockLru.dropEmptied(bi)
                }
            }
            blockLru.releaseSlots(stmtEntries)
            val nodeBlocks = arena.dropCachedNodes()
            RuntimeCodeRelease(
                statementBlocks = stmtBlocks,
                nodeBlocks = nodeBlocks,
                statementEntries = stmtEntries,
            )
        }
    }

    /** 已物化的当场释放；未物化的由 [statementAt] 在解出来时立刻释放（口径同整池遍历）。 */
    override fun releaseRaws() {
        synchronized(materializeLock) {
            rawsReleased = true
            // 运行期交接（stab-b 修复批）：本调用来自 Program.releaseStatementRaws ←
            // ProcessRuntime 构造期（Program.kt:1003-1020），是「装配结束、VM 开始执行」
            // 的既有分界点。此后四个惰性物化面（语句 / 表达式 / 函数 / 形参名）的失败
            // 按 [RuntimeMaterializationGate] 的运行期口径收敛 CodeEE；翻位必须在
            // 下方 materializedCount == 0 早退**之前**（早退只省条目扫描，不省交接）。
            gate.enter()
            // 生产装配时惰性池通常尚未物化任何语句（materializedCount == 0）：此时只需立起
            // rawsReleased —— 之后首次 statementAt 解出条目时会在物化路径上当场 releaseRaw，
            // 无需白扫条目槽（2026-10-24 装载提速；MEM7 刀 2 后连「白扫」的那张表本身都不在）。
            // 判据与 cached[index] = s 在同一把 materializeLock 下维护，锁内看到 0 就不可能漏条目。
            if (materializedCount == 0) return
            cached.forEachActive { it.releaseRaw() }
            // 钉住条目不在 cached 里，单独走一遍。
            pins.releaseRaws()
        }
    }

    /**
     * 装载收尾武装（`Program.armRuntimeCodeCacheBudgets` 接线）：四件运行期缓存一起接上界 ——
     * 本池的条目缓存（[blockLru] 的块级 LRU）、[interner]（规范化代表表 + 内建串池）
     * 与本池 [arena]（段 3 节点表）。段 2 表达式池的节点表归 [MappedExprSource] 自己武装
     * （`Program` 门面分别调两边）。幂等：重复武装同值无害（重置戳表与 liveBlocks）。
     */
    override fun armRuntimeBudgets(
        stmtEntries: Int,
        nodeEntries: Int,
        internForms: Int,
        internStrings: Int,
    ) = armCaches.armWith(stmtEntries, nodeEntries, internForms, internStrings)

    override val codeCacheCensus: CodeCacheCensus
        get() = CodeCacheCensus(
            nodeBlocks = arena.cachedNodeBlocks(),
            nodeEvictions = arena.runtimeNodeEvictions,
            internForms = interner.formCount,
            internStrings = interner.strings.distinct,
            stmtBlocks = cached.allocatedBlocks(),
            stmtEvictions = statementCacheEvictions,
            stmtPins = pins.pinnedCount,
            stmtPinOverflow = pins.overflowCount,
        )

    override fun seedInterning(roots: List<Expr?>): ArgInterner.Stats = synchronized(materializeLock) {
        // 种子行：池外临时语句，整段表达式池当作它的 args（与 Program.expressionPoolSeed 同一口径）
        val seed = InstructionStmt(FunctionCode.__NULL__, ExpressionArrayArgument(roots), -1, "")
        val stats = interner.run(listOf(seed))
        // 串池读数必须跟着交出去（`perfBaseline` 的「串池命中率」只有这一个来源）；
        // 惰性池的串表与后续逐条物化共用同一个 `interner.strings`，所以这里是累计值。
        ArgInterner.Stats(
            0, stats.merged, stats.forms, stats.nodes, stats.ms,
            strings = interner.strings.snapshot(),
        )
    }

    /**
     * 释放本池对产物文件的依赖（CMP-19；宿主 `GameSession.close()` → `Program.releaseMmap()`）。
     *
     * ## 为什么这里能关通道
     *
     * 运行期回读只有两条路，两条都必须落在**装载期就 pin 好的映射**上：
     * 1. 语句记录与表达式节点 —— 走 [window]，装载期 `mapWindow(sectionFrom, sectionEnd)`
     *    整段 pin（`ErbcStreamDecoder.decodeProgram` 的段 3 收尾）；
     * 2. 语句段的局部串表 —— 走 [RecordSource] 里那张 [StreamStringTable]，装载期
     *    `readStringTable(pinWhole = true)` 把数据块整块 pin（数据块 ≤ 128 MiB 时）。
     *
     * 第 2 条不成立（>128 MiB 的串池）时**不关通道**：宁可多留 1 fd，也不许把惰性解码
     * 变成「跑到某一条语句才炸」。这条返回 false 的读数由宿主落日志（见 `GameHost` 的
     * TODO(verify)）。
     *
     * 关通道不 unmap（JVM 语义）：已建映射继续有效，所以「回到标题」复用同一会话照常工作。
     */
    override fun releaseMmap(): Boolean = armCaches.releaseMmap()

    /**
     * 武装与释放的落点：四件运行期缓存（条目表 / 规范化代表表 / 内建串池 / 段 3 节点表）与映射通道。
     *
     * 抽成一个私有无名对象，只为把 [armRuntimeBudgets] 与 [releaseMmap] 两个转发体从本类函数表
     * 里挪走（类受 TooManyFunctions = 11 约束）。动作逐字等同原先写在本类里的四行武装 +
     * 两行关通道判断，没有任何语义变化。
     */
    private val armCaches = object {
        fun armWith(stmtEntries: Int, nodeEntries: Int, internForms: Int, internStrings: Int) {
            blockLru.arm(stmtEntries, cached.blockCount)
            interner.armRuntimeBudget(internForms)
            interner.strings.armRuntimeDistinctBudget(internStrings)
            arena.armRuntimeNodeBudget(nodeEntries)
        }

        /**
         * 关映射通道的保护条件见 [releaseMmap] 的 KDoc：串池数据块没整块 pin 时（>128 MiB）
         * 必须留着 fd，宁可多占一个也不许把惰性解码变成「跑到某条语句才炸」。
         */
        fun releaseMmap(): Boolean {
            if (!arena.stringsChannelFree()) return false
            window.closeUnderlying()
            return true
        }
    }

}
/**
 * 语句条目缓存的**块级 LRU**：给「物化过的语句实例」这张表加上界。
 *
 * ## 为什么按块、不按条
 *
 * 上限按**块**计（[BlockRefs.BLOCK] = 4,096 槽/块），超预算就逐出访问戳最冷的那一整块。
 * 逐块的两条理由：① `BlockRefs` 的懒分配块是 16 KiB 背衬，逐块才能整块还回去；
 * ② 按条逐出要把每个槽的戳都记着，而热代码天然是「一段一段」被反复跑 —— 块粒度就把
 * 正在跑的循环、最近访问的代码整段留住。
 *
 * 整表重置型收缩被否决过：见 `RUNTIME_NODE_ENTRY_BUDGET` KDoc 里的实测（引导从 ~3 分钟
 * 拖到 28 分钟）—— 一次全清等于把「刚热起来的代码」全部驱逐，下一轮逐条重解码。
 *
 * ## 与节点表那份的差别
 *
 * 语句条目表**没有「升序构建窗口」**这类驱逐禁区：它只在运行期按需填（装载趟走
 * `buildFlatStatementsRange`，压扁即弃、不进本表），所以 [touchOnFill] 不需要
 * `RecordSource.touchBlockOnFill` 里那个 `ascendingBuild` 判断。
 *
 * ## 线程口径
 *
 * 填块与逐出全在 [LazyStatementRecords.materializeLock] 内；快路径的 [touch] 是**锁外**
 * 一次 `LongArray` 写（与节点表 `nodeAt` 同口径：最坏只是戳略旧一点，不影响上界）。
 * [evictions] 与 [evictionSink] 用 @Volatile 发布，因为 census 读出面可能在别的线程（回调本身由调用方在物化锁内安装）。
 */
internal class StatementBlockLru(
    /** 逐出一块时的回收动作（`BlockRefs.clearBlock`）。 */
    private val clearBlock: (Int) -> Unit,
) {
    /**
     * 条目数上界（0 = 未武装 = 无界；装载趟与编译器档口径）。
     *
     * **按条记账**（2026-12-11，PERF-STMT-BUDGET-ENTRIES）：判据是「本表**实际物化**的语句
     * 条数之和」，不是「已分配块数 × 4,096」。旧口径把条目预算折成块数上界，块内填充稀疏时
     * 有效容量被砍到零头 —— 设备实测一个 30 万条聚簇长页触及 491 块、平均每块只落 609 条
     * （≈15% 填充），于是 131,072 条的账面预算实际只装得下 32×609 ≈ 1.95 万条真条目，
     * 逐出闸被提前触发约 6.7 倍。改按条记账后同样账面预算装同样的真条目，**内存上界不变**。
     */
    private var runtimeEntryBudget = 0

    /** 本表当前实际物化条数（[runtimeEntryBudget] 的被比较量；只在物化锁内写）。 */
    private var liveEntries = 0

    /** 每块已物化条数（按块下标；逐出/按槽清时扣减，与块槽表同源）。 */
    private var filledPerBlock = IntArray(0)

    /** LRU 时钟（每次 touch 自增；Long 不回绕）。 */
    private var blockClock = 0L

    /** 每块最近访问戳（0 = 自武装以来从未碰过 = 未分配）；按块下标索引。 */
    private var blockStamps = LongArray(0)

    /**
     * 第二机会位（每块一位）：摸过即置位，逐出时先清位、把这一块留到下一圈（CLOCK 近似）。
     *
     * 纯整块 LRU 的病是「刚热起来就被踢掉」：一趟填块连撞两次预算时，上一趟刚摸过的块
     * 戳最小、正好被选成最冷。二次机会把「本窗口内摸过」的块至少保一轮，代价只有一次
     * BooleanArray 写（快路径锁外）。
     */
    private var refBits = BooleanArray(0)

    /** CLOCK 游标（块下标）：逐出从上次停下的地方继续扫，不做全表重扫。 */
    private var hand = 0

    /**
     * 是否已武装（= 运行期上界在位）。未武装 = 装载趟 / 编译器档：那张表上没有运行期上界，
     * 堆准入不参与（[CacheAdmission] 类头第二条边界），行为与改造前逐字相同。
     */
    val isArmed: Boolean get() = blockStamps.isNotEmpty()

    /** 自武装以来已分配（有戳）的块数。 */
    private var liveBlocks = 0

    @Volatile
    var evictions: Int = 0

    /** 逐出回调（由 [LazyStatementRecords.setStatementEvictionSink] 在物化锁内安装）。 */
    @Volatile
    var evictionSink: (() -> Unit)? = null

    /**
     * 武装：把 [maxEntries] 条折成块数上界并重建戳表。
     *
     * `coerceAtLeast(2)` 与节点表同口径 —— 至少 2 块，否则「正在跑的那块 + 即将填的那块」
     * 会把彼此顶掉，变成每两次取指重解码一次。
     *
     * @param blockCount 本表的总块数（[BlockRefs.blockCount]）
     */
    fun arm(maxEntries: Int, blockCount: Int) {
        // 条目预算按条记账（见 runtimeEntryBudget 的 KDoc）：maxEntries 直接就是条数上界，
        // 不再折成块数。`coerceAtLeast(2 块)` 的病根（正在跑的块 + 即将填的块互相顶掉）在
        // 按条记账下自然成立，无需再抬。
        runtimeEntryBudget = maxEntries.coerceAtLeast(BlockRefs.BLOCK * 2)
        blockStamps = LongArray(blockCount)
        refBits = BooleanArray(blockCount)
        filledPerBlock = IntArray(blockCount)
        hand = 0
        blockClock = 0L
        liveBlocks = 0
        liveEntries = 0
    }

    /** 摸一块（命中与填块都调）：刷新访问戳并置第二机会位。未武装（戳表未分配）零成本直返。 */
    fun touch(bi: Int) {
        if (blockStamps.isEmpty()) return
        blockStamps[bi] = ++blockClock
        refBits[bi] = true
    }

    /** 填一条进块 [bi]：条数记账 + 刷戳；超条目预算就按二次机会逐出一块。 */
    fun touchOnFill(bi: Int) {
        if (blockStamps.isEmpty()) return
        if (blockStamps[bi] == 0L) liveBlocks++
        filledPerBlock[bi]++
        liveEntries++
        touch(bi)
        if (liveEntries > runtimeEntryBudget) evictSecondChance()
    }

    /**
     * 按槽清空后的记账（[LazyStatementRecords.runtimeCacheRelease] 的分片档/按槽档）：
     * 清掉 [n] 条就从块 [bi] 与本表的总数里扣掉，否则按条记账的上界会虚高。
     */
    fun noteSlotsCleared(bi: Int, n: Int) {
        if (n <= 0 || bi !in filledPerBlock.indices) return
        val drop = minOf(n, filledPerBlock[bi])
        filledPerBlock[bi] -= drop
        liveEntries -= drop
    }

    /** 逐出一块时扣掉它名下记着的条数（[clearBlock] 之前调）。 */
    private fun releaseBlockEntries(bi: Int) {
        val n = filledPerBlock[bi]
        if (n > 0) {
            filledPerBlock[bi] = 0
            liveEntries -= n
        }
    }

    /**
     * 逐出一块：CLOCK 扫描，带第二机会位的块先清位留到下一圈；扫完一圈全带位 ⇒ 退化为最冷块。
     *
     * 与旧实现（单独的「逐出最冷块」函数）的差别只在**选谁**，戳清零、条数扣减、
     * `liveBlocks` 递减、`evictions` 累计、[evictionSink] 触发这几条逐字同源。
     */
    private fun evictSecondChance() {
        val n = blockStamps.size
        var scanned = 0
        var victim = -1
        while (victim < 0 && scanned < n) {
            val i = hand
            hand = if (i + 1 >= n) 0 else i + 1
            scanned++
            if (blockStamps[i] != 0L) {
                if (refBits[i]) {
                    refBits[i] = false
                } else {
                    victim = i
                }
            }
        }
        if (victim < 0) {
            // 退化档：整圈全带二次机会位 ⇒ 直接选最冷块（戳最小者）。
            var coldestStamp = Long.MAX_VALUE
            for (i in blockStamps.indices) {
                val s = blockStamps[i]
                if (s != 0L && s < coldestStamp) {
                    coldestStamp = s
                    victim = i
                }
            }
            if (victim < 0) return
        }
        releaseBlockEntries(victim)
        clearBlock(victim)
        blockStamps[victim] = 0L
        refBits[victim] = false
        liveBlocks--
        evictions++
        // 纪元 ++ 在调用方的物化锁内 ⇒ 「块已清空」与「纪元已变」对别的线程是同一次发布，
        // 不会读到「纪元变了但块还在」的中间态。
        evictionSink?.invoke()
    }

    /**
     * 堆压回收：把**所有**已分配的块整块清掉（[keep] 返回 true 的块留下），返回清掉的块数。
     *
     * 与 [evictSecondChance] 的区别只有触发源（堆水位 vs 超额填块）与粒度（全部 vs 最冷一块）：
     * 戳清零同样成立「有戳 ⟺ 已分配」不变式，[evictions] 同样累计，[evictionSink] 同样在
     * 调用方的物化锁内触发一次（让 VM 的语句备忘整表失效 —— 清的可能不止一块）。
     *
     * 只在堆吃紧时调（宿主两处安全点）：稳态调用等于把热代码整段驱逐，下一轮逐条重解码。
     */
    fun dropAll(keep: (Int) -> Boolean): Int {
        if (blockStamps.isEmpty()) return 0
        var cleared = 0
        for (i in blockStamps.indices) {
            if (blockStamps[i] != 0L && !keep(i)) {
                releaseBlockEntries(i)
                clearBlock(i)
                blockStamps[i] = 0L
                refBits[i] = false
                liveBlocks--
                cleared++
            }
        }
        if (cleared > 0) {
            evictions += cleared
            evictionSink?.invoke()
        }
        return cleared
    }

    /** 当前已分配（有戳）的块数（部分回收取配额用）。 */
    val liveBlockCount: Int get() = liveBlocks

    /**
     * 当前实际驻留条目数（按条记账口径的诊断读数）。
     *
     * 与 [liveBlockCount] 的差别就是这次改造的理由：块宽 4,096，稀疏填充时块数 × 4,096
     * 会高估驻留量数倍 —— 诊断面用这条判断「预算真的用满了，还是被稀疏块账面吃掉了」。
     */
    val liveEntryCount: Int get() = liveEntries

    /**
     * 堆压回收的**分片档**：只清最冷的 [limit] 块（[skip] 返回 true 的块跳过，调用方用来避开
     * 含钉住实例的块），返回清掉的块数。
     *
     * 与 [dropAll] 的差别是**量**而不是语义：戳清零、[liveBlocks] 递减、[evictions] 累计、
     * [evictionSink] 一次性触发，四条同口径。
     *
     * 两趟：第一趟只挑**本窗口没被摸过**（[refBits] 为 false）的块 —— 页中回收时「最近还在用」
     * 的块正是本页后半程要用到的，清掉它等于立刻重物化；第一趟凑不满配额才清掉二次机会位
     * 重来一趟（保命优先，堆真吃紧时不为了省这一点让 OOM 先到）。
     */
    fun dropColdestBlocks(limit: Int, skip: (Int) -> Boolean): Int {
        if (blockStamps.isEmpty() || limit <= 0) return 0
        var cleared = 0
        var pass = 0
        while (cleared < limit && pass < 2) {
            var coldest = -1
            var coldestStamp = Long.MAX_VALUE
            for (i in blockStamps.indices) {
                val s = blockStamps[i]
                val eligible = s != 0L && s < coldestStamp && !(pass == 0 && refBits[i]) && !skip(i)
                if (eligible) {
                    coldest = i
                    coldestStamp = s
                }
            }
            if (coldest < 0) {
                pass++
            } else {
                releaseBlockEntries(coldest)
                clearBlock(coldest)
                blockStamps[coldest] = 0L
                refBits[coldest] = false
                liveBlocks--
                cleared++
            }
        }
        if (cleared > 0) {
            evictions += cleared
            evictionSink?.invoke()
        }
        return cleared
    }

    /**
     * 按槽回收的纪元回调（[dropAll] 之外的另一半）：块里的钉住实例还要留在原下标上，
     * 所以只清槽不弃块 —— 但清掉的槽照样让 VM 的 L1 备忘失效，故触发一次纪元回调。
     *
     * 条数记账由 [noteSlotsCleared] 单点扣减（块内条数与全表总数）；这里**不再**重复减
     * [liveEntries] —— 否则按槽释放的条目会被扣两次，账面驻留偏低、准入闸延迟逐出。
     */
    fun releaseSlots(count: Int) {
        if (count <= 0) return
        evictionSink?.invoke()
    }

    /**
     * 弃掉一个已清空的块：戳清零、[liveBlocks] 递减、[evictions] 累计，与 [evictSecondChance] 同口径。
     * 戳本就 0（武装前就填过 / 已被 [dropAll] 弃掉）时只清戳、不动计数 —— 那种块没有计数可减。
     *
     * 按条记账后块可能「戳在、槽已空」，这里一并把它名下残留条数清零（正常情况下
     * [noteSlotsCleared] 已经扣干净，这一句只是幂等兜底）。
     */
    fun dropEmptied(bi: Int) {
        if (bi in blockStamps.indices && blockStamps[bi] != 0L) {
            releaseBlockEntries(bi)
            blockStamps[bi] = 0L
            refBits[bi] = false
            liveBlocks--
            evictions++
        }
    }
}

/**
 * 语句条目缓存里的**钉住表**：一批下标 → 实例，只增不减、永不逐出。
 *
 * ## 谁需要它
 *
 * 条目缓存上了界以后，「同一个下标恒返回同一实例」这条老契约在**跨逐出**的场合不再自动成立。
 * 但有两处消费者拿实例身份当键或当判据：
 *
 * - `ConstantPool.sharpStatementIndices`：CALLSHARP 候选，装载期扫一遍、调用方对候选逐条
 *   `statementAt`，之后按住那句实例不放（`core/fn/PluginMethods.kt` 的 sharp 链接表）；
 * - `SidecarTables.dataSectionStatementIndex`：数据节下标表，键就是语句实例
 *   （`IdentityHashMap<Statement, Int>`，全量语料 3,874 条）。
 *
 * 这些下标一旦被逐出再解出第二个实例，身份契约当场破 —— 而且破得很安静（表里多的那条
 * 是死键，查不到并不报错）。所以它们必须钉住。
 *
 * ## 为什么按条钉、不按块钉
 *
 * 数据节 3,874 条散在全量池 1,712,420 条里（平均每 442 条一条，而一块 4,096 条）
 * ⇒ 按块钉等于把几乎全部块钉死，上界当场失效。按条进一张独立小表（下标 + 实例）就同时
 * 保住两个目标：身份恒定、上界有效。代价是钉住条目**不进**条目缓存 —— 否则每个块为
 * 一条语句付 16 KiB 背衬，还会「逐出 → 回填」反复抖。
 *
 * ## 上界与 fail-closed
 *
 * 钉住表本身也有上界（[RUNTIME_STMT_PIN_BUDGET] 条，算式见那个常量的 KDoc）。超限的做法是
 * **照旧收进表、只计 [overflow]**：宁可让上界短暂失效，也不许悄悄丢身份 —— 丢掉的那条会在
 * 逐出后变成死键，是查不出来的静默错误，而多占的几 MiB 是看得见的。
 *
 * ## 并发
 *
 * 全部写入都由构造参数 `lock`（= [LazyStatementRecords.materializeLock]，是同一把实例锁）
 * 串起来：[pinStatementIdentities] 与慢路径的 [put] 互斥，所以表内没有额外的同步开销。
 * [pinOverflow] 用 @Volatile 发布，因为 census 读取面可能不在物化线程上。
 */
internal class StatementPins(
    /** 条目总数（丢掉越界下标）。 */
    private val limit: Int,
    /**
     * 取「本下标在条目缓存里已有的实例」（声明钉住时把实例权威转移进本表）。
     *
     * 可变，是因为池与表互相引用：池要先有表才能把表声明成 y 委托目标，表又要能读池的
     * 条目缓存。装载收尾前没人调 [pinStatementIdentities]，所以回填窗口没有并发意义。
     */
    var materialized: (Int) -> Statement? = { null },
    /** 物化锁：钉住表的写入与条目缓存的写入口必须互斥（同一把 [LazyStatementRecords.materializeLock]）。 */
    private val lock: Any = Any(),
) {
    /** 钉住下标（升序、去重；空 = 未声明钉住）。 */
    private var indices: IntArray = IntArray(0)

    /** 钉住下标 → 实例（只增不减；永不逐出）。 */
    private val instances = HashMap<Int, Statement>()

    @Volatile
    private var pinOverflow: Int = 0

    /** 当前钉住条数（= [instances] 的条数；未物化的钉住下标不算 —— 它们还没有实例要保）。 */
    val pinnedCount: Int get() = instances.size

    /** 超预算条数（fail-closed 的可见面）。 */
    val overflowCount: Int get() = pinOverflow

    /**
     * 区间 `[from, until)` 内是否有钉住下标（堆压回收按块判「这块能不能还」用）。
     *
     * 钉住表是升序去重表 ⇒ 二分找第一个 `>= from` 的下标再比一次就够，与 [isPinned] 同量级。
     */
    fun hasPinnedIn(from: Int, until: Int): Boolean {
        if (indices.isEmpty() || until <= from) return false
        var lo = 0
        var hi = indices.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (indices[mid] < from) lo = mid + 1 else hi = mid
        }
        return lo < indices.size && indices[lo] < until
    }

    /** 本下标是否被钉住（升序表二分；钉住集 4,000 条量级 ⇒ ≤ 13 次比较）。 */
    fun isPinned(index: Int): Boolean {
        var lo = 0
        var hi = indices.size - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val v = indices[mid]
            when {
                v < index -> lo = mid + 1
                v > index -> hi = mid - 1
                else -> return true
            }
        }
        return false
    }

    /** 钉住条目的已物化实例；未钉住或尚未物化 ⇒ null（调用方走正常物化路径）。 */
    fun instanceAt(index: Int): Statement? {
        if (indices.isEmpty() || !isPinned(index)) return null
        return instances[index]
    }

    /**
     * 把刚物化出来的 [statement] 收进钉住表。
     *
     * @return true = 本下标被钉住、实例已收进表（调用方**不要**再写条目缓存）；
     *   false = 未钉住，调用方照常写缓存。
     */
    fun put(index: Int, statement: Statement): Boolean {
        if (indices.isEmpty() || !isPinned(index)) return false
        instances[index] = statement
        return true
    }

    /**
     * 声明一批钉住下标（[StatementCacheHooks.pinStatementIdentities] 的实现）。
     *
     * [materialized] 取「本下标在条目缓存里已有的实例」：声明钉住之前就物化过的条目，
     * 实例权威要从条目缓存**转移**到本表，否则那块被逐出后同一下标会解出第二个实例。
     * 取不到（还没物化）也无妨 —— 首次 [instanceAt] 走正常物化路径时 [put] 会补上。
     * 越界下标一律丢弃（池长由构造参数 [limit] 给定）。
     */
    fun pinStatementIdentities(indices: IntArray) {
        if (indices.isEmpty()) return
        synchronized(lock) {
            val inRange = indices.filter { it >= 0 && it < limit }.sorted().toIntArray()
            if (inRange.isEmpty()) return
            this.indices = mergeSorted(this.indices, inRange)
            for (i in inRange) {
                if (instances.containsKey(i)) continue
                materialized(i)?.let { instances[i] = it }
            }
            pinOverflow = (instances.size - RUNTIME_STMT_PIN_BUDGET).coerceAtLeast(0)
        }
    }

    /** 释放已物化钉住条目的原文驻留（`Program.releaseStatementRaws` 转发过来）。 */
    fun releaseRaws() {
        for (s in instances.values) s.releaseRaw()
    }

    /** 两份升序表求并（去重；钉住集只在装载/会话建立期声明，成本可忽略）。 */
    private fun mergeSorted(sorted: IntArray, add: IntArray): IntArray {
        if (sorted.isEmpty()) return add
        val out = IntArray(sorted.size + add.size)
        var i = 0
        var j = 0
        var k = 0
        while (i < sorted.size || j < add.size) {
            when {
                i >= sorted.size -> out[k++] = add[j++]
                j >= add.size -> out[k++] = sorted[i++]
                else -> {
                    val a = sorted[i]
                    val b = add[j]
                    when {
                        a < b -> { out[k++] = a; i++ }
                        b < a -> { out[k++] = b; j++ }
                        else -> { out[k++] = a; i++; j++ }
                    }
                }
            }
        }
        return out.copyOf(k)
    }
}

internal class ErbcStreamDecoder private constructor(
    private val file: MappedErbc,
    private val stages: LoadStageSink?,
    private val mark: LoadStageMark?,
    private val lazyStatements: Boolean,
    /**
     * 段 3 语句记录的**预计算偏移表**（相对记录区起点，来自 `program.stmt.idx` 侧车）。
     *
     * null = 没有侧车（旧产物）⇒ 走原来的逐条扫描。非 null 也会被校验
     * （单调、区间内、末条记录正好收在段尾），任一不成立即回落扫描，绝不静默生效。
     */
    private val stmtRecordOffsetsHint: SidecarOffsets? = null,
    /**
     * 惰性节点重建的递归上限（CMP-21 的可配旋钮）。
     *
     * 默认 [MAX_ENSURE_DEPTH]（ART 安全值）；测试/装置可以在装载时压小它，强制
     * [RecordSource.buildPrefixThrough] 的升序退路，从而在合成样本上验证「超过上限仍
     * 逐字段一致」而不必造几千层深的产物。
     */
    private val maxEnsureDepth: Int = MAX_ENSURE_DEPTH,
    /**
     * 兼容装载档（2026-10-28 群友 512 MiB 机型 OOM）：去重与校验**串行**跑，不再起
     * `erbc-intern-seed` 并行线程。代价是装载变慢（两段原本重叠，真机实测 4.4 s + 1.8 s），
     * 换来的是校验趟期间少一条线程同时分配 —— 低端机上「校验 + 去重 + 并行 meta 解析」
     * 三路叠加正是顶穿堆上限的窗口。语义与并行档逐字段一致（含异常类型/文案/位置），
     * 由宿主失败屏的「兼容模式重试」传入 true。
     */
    private val serialPhases: Boolean = false,
    /**
     * 本段基线（R7-L8 的映射路同步；[ProgramBase.NONE] = 全量产物口径，六个基线全 0，
     * 全部判定与改造前逐位相同）。
     *
     * 非零时本产物是绝对下标空间上的**本段窗口**（补丁产物）：池按基线重灌
     * （`ConstantPool.add*` 返回 `base + 本池序号`、四个 `*Count` 报绝对口径）、
     * [Program] 六基线原样传入、段 7 的站点 pc 合法区间是
     * `[instructionBase, instructionBase + 本段条数)`、[validate] 的指令趟与
     * entryPc/标签 pc 判界同区间、`_CALL` 的 a 按 `functionBase` 折回 —— 判据与
     * `ErbcReader` 的基线装载逐字同源（L8 的 17 处「本段 vs 绝对」口径）。
     * 池/语句/函数表的**惰性视图零改动**：`ConstantPool` 在池内折回
     * （`exprAt`/`statementAt` 的 `index - *Base`），[MappedExprSource] /
     * [LazyStatementRecords] 收到的仍是窗口内下标 ⇒ 带基线装载不物化任何池条目。
     */
    private val base: ProgramBase = ProgramBase.NONE,
) {
    private val header: ErbcHeader = file.header
    private val fileSize: Int = file.byteSize

    /** 计量用的计数器；生产路径（[stages] 为 null）恒为 null，`get` 里只是一次空判。 */
    private val stats: DecodeStats? = if (stages == null) null else DecodeStats()

    companion object {
        /** 表达式下标表每项至少 4 字节（`skipFuncCallNode` 的计数判界口径）。 */
        private const val MIN_EXPR_INDEX_BYTES = 4

        /** FormStringTerm 每部件至少 5 字节（tag 1 + 内联载荷 4 的保守下界）。 */
        private const val MIN_FORM_PART_BYTES = 5

        /** 解码入口：调用方负责先 [MappedErbc.checkSectionLayout]（与 `ProgramLoader.load` 的次序一致）。 */
        fun decode(file: MappedErbc): Program = ErbcStreamDecoder(file, null, null, true).decodeProgram()

        /**
         * 带分阶段钩子的解码入口（**只给装载期分配剖析用**，语义/异常与 [decode] 逐字相同：
         * 钩子只在段边界被调用，不改变任何读取路径）。
         */
        fun decode(
            file: MappedErbc,
            stages: LoadStageSink?,
        ): Program = ErbcStreamDecoder(file, stages, null, true).decodeProgram()

        /**
         * 生产入口（M10-MEM）：除分配剖析钩子外再带一个分段 [mark] 与惰性开关。
         *
         * [lazyStatements] = false 即回到改造前的整池顺序解码 ——
         * `LazyStatementDecodeTest` 用这一档与惰性档做逐条差分，证明惰性化没改任何判定与报错；
         * 生产装载链恒为 true（宿主不需要 opting in）。
         */
        fun decode(
            file: MappedErbc,
            stages: LoadStageSink?,
            mark: LoadStageMark?,
            lazyStatements: Boolean,
        ): Program = ErbcStreamDecoder(file, stages, mark, lazyStatements).decodeProgram()

        /**
         * 生产入口 + **语句偏移表侧车**（2026-10-23 装载提速）。
         *
         * [stmtOffsets] 来自 `program.stmt.idx`（[StmtOffsetSidecar]），是相对段 3 记录区
         * 起点的偏移。给了就跳过「逐条反序列化 171 万条语句只为拿偏移」的索引趟
         * （真机实测 9.5 s → 百毫秒级）；表不可信时自动回落扫描。
         */
        fun decode(
            file: MappedErbc,
            stages: LoadStageSink?,
            mark: LoadStageMark?,
            lazyStatements: Boolean,
            stmtOffsets: SidecarOffsets?,
            maxEnsureDepth: Int = MAX_ENSURE_DEPTH,
            serialPhases: Boolean = false,
            /** 本段基线（[ProgramBase.NONE] = 全量产物口径；见类构造参数 [ErbcStreamDecoder.base]）。 */
            base: ProgramBase = ProgramBase.NONE,
        ): Program =
            ErbcStreamDecoder(file, stages, mark, lazyStatements, stmtOffsets, maxEnsureDepth, serialPhases, base)
                .decodeProgram()
    }

    private fun stage(name: String) {
        mark?.onStage("program.$name")
        val sink = stages ?: return
        val s = stats!!
        sink.onStage(LoadStage(name, s.stringDecodes, s.stringBytes, s.stringHits))
    }

    /** 段内大块的 mark（索引趟/校验趟每 1/8 条带一次；不传 [mark] 时只是一次空判）。 */
    private fun markBlock(
        name: String,
        index: Int,
    ) {
        mark?.onStage("program.$name ${index.coerceAtLeast(1)}/$BLOCK_MARKS")
    }

    /**
     * 段 3 语句偏移表（`program.stmt.idx` 侧车）的可信性校验。
     *
     * CMP-01：旧判据只有「首条为 0 + 严格单调 + 落在记录区内 + **末条**收在段尾」，
     * 中段偏移整体平移 1 字节时四条全成立（末条还对齐）⇒ 按错位边界解出**一条合法但
     * 错位的语句**，`valueOf` 不失败、没有任何日志。现在分两层内容级校验：
     *
     * 1. **产物配对**：侧车头必须是 v2（带 `recordBytes` + 记录区 CRC32），
     *    `recordBytes` 等于解码出来的真实记录区长度，整段记录区 CRC32 等于头里的值
     *    ⇒ 「侧车与产物不是一对」（重编 erbc 忘重写侧车 / 只换其一）在这里被拒；
     * 2. **边界一致性抽查**：首两条、末两条 + 每个 1/8 条带的起点各回放一条记录，
     *    要求它正好收在下一条偏移（末条则正好收在段尾）⇒ 「指纹对得上、但表本身被
     *    平移/改坏」在这里被拒（指纹只覆盖产物字节、不覆盖表，这一层不能省）。
     *
     * 两条都过才返回 true；任一不过就回落逐条扫描。**残留面**：单个中段偏移被改坏、
     * 且正好不落在抽样下标上时，本轮判据发现不了（见 [recordSampleIndices]）；
     * 完整证明必须逐条回放 —— 那就是要省掉的那 9.5 s，所以按契约取「配对 + 抽查」。
     * 代价：第 1 层要顺序读一遍记录区（全量产物 66,015,227 B ≈ 63 MiB；桌面 JDK 17 页缓存
     * 已热时 CRC 实测 62–66 ms、整次加速档装载 2.35–2.51 s / 扫描档 4.06–4.39 s），
     * 第 2 层只解十几条记录；相比回落扫描（真机 9.5 s，`StmtOffsetSidecar` 类 KDoc）
     * 仍是数量级更优。真机上的绝对读数 `TODO(verify)`。
     */
    /**
     * 段 6 行号表（主线程与段 3 预取线程共用**同一份实现**，保证异常类型/文案/位置逐字一致）。
     *
     * @param instructionCount 段 5 声明的指令条数（长度必须与它相等）
     */
    /** 段 4（函数表 + 段 8 形参名）的解码结果（主线程与预取线程共用 [decodeFunctions]）。 */
    private class FunctionsBundle(
        val functions: List<FunctionInfo>,
        val entryFunction: Int,
        val globalSlots: Int,
    )

    /**
     * 段 4 函数表 + 段 8 形参名的解码（主线程与预取线程**共用这一份实现**，异常类型/文案/位置
     * 逐字一致）。预取线程失败时主线程走这里，抛出的错误与串行路径完全相同。
     */
    private fun decodeFunctions(stats: DecodeStats?, gate: RuntimeMaterializationGate): FunctionsBundle {
        if (!header.hasSection(ErbcFormat.SECTION_FUNCTIONS)) {
            throw ErbcDecodeException(0, "函数表缺失：v1 产物必须携带 SECTION_FUNCTIONS")
        }
        // M11-MEM：函数段与形参名段各整段映射一次（堆内 0 常驻、通道可关），
        // 惰性函数表按记录偏移回读；索引趟走完即只留偏移表。
        // 索引趟**不**构造 FunctionInfo，但重复名/标志位/标签计数与标签名字的读取校验全部照做
        //（见 [MappedFunctionTable.index]），所以畸形产物的报错点与整池档逐字相同。
        val funcFrom = header.offsets[ErbcFormat.SECTION_FUNCTIONS]
        val funcEnd = file.endOf(ErbcFormat.SECTION_FUNCTIONS)
        val funcPinned = file.mapWindow(funcFrom, funcEnd)
        val funcCur = StreamCursor(
            SectionWindow(file, funcFrom, funcEnd, funcPinned, funcFrom),
            funcFrom,
            fileSize,
        )
        // 每条函数记录至少 24 字节（name/entryPc/arity/slotCount/flags/labelCount 各 4）。
        val funcCount = funcCur.count("函数个数", 24)
        val entryFunction = funcCur.u32()
        val globalSlots = funcCur.u32()
        if (globalSlots < 0) throw ErbcDecodeException(funcCur.pos - 4, "全局槽数为负: $globalSlots")
        // ---- 段 8：函数头部形参名（v2；缺段 ⇒ 空表 = 声明「不带」，绑定退化为类型桶）----
        val paramNames = if (header.hasSection(ErbcFormat.SECTION_PARAM_NAMES)) {
            val pnFrom = header.offsets[ErbcFormat.SECTION_PARAM_NAMES]
            val pnEnd = file.endOf(ErbcFormat.SECTION_PARAM_NAMES)
            val pnPinned = file.mapWindow(pnFrom, pnEnd)
            readParamNameTable(
                StreamCursor(
                    SectionWindow(file, pnFrom, pnEnd, pnPinned, pnFrom),
                    pnFrom,
                    fileSize,
                ),
                funcCount,
                stats,
                gate,
            )
        } else {
            null
        }
        // 函数名表关掉备忘：索引趟为查重会把每个名字解一遍，备忘会把 110,072 个名字
        // 全钉住，惰性化就白做了（真正的取值只发生在被调到的函数上）。
        val funcStrings = readStringTable(funcCur, stats, memoize = false)
        val functions: List<FunctionInfo> = MappedFunctionTable.index(
            funcCur,
            funcCount,
            funcStrings,
            paramNames,
            FunctionTableContext(fileSize, base.instructionBase, gate),
        )
        return FunctionsBundle(functions, entryFunction, globalSlots)
    }
    /**
     * 段 6 → 行号表。MEM9 刀 2：**稀疏分块**，装载后堆上只剩块位表。
     *
     * 改造前这里逐条 `i32` 压实成一张 `count × 2 B` 的 `ShortArray` 并**永久驻留**
     * （mem7 探针 §1：4,888,249 条指令 ⇒ **9.3 MiB，装载即付、之后永不释放**），
     * 而它的唯一读者是报错定位与 marker 指令的行号（`Vm.kt:1927`）—— 标题页一条都不读。
     *
     * 现在：
     * 1. 段 6 整段 pin 一份只读映射（堆外地址空间 19.5 MiB，形态同段 3/段 4；P5 单列一行）；
     * 2. **仍按旧顺序逐条 `cur.i32()` 读一遍**（[LineTable.ofPaged] 的 `next`）：
     *    溢出表（行号 > 65533 / < -1）要在这一趟建，畸形产物的报错位置与文案也才能逐字不变；
     *    只是这一趟的落点不再是堆内整表，而是「读完即弃」；
     * 3. 第 i 块（4,096 条）第一次被取到时由 [MappedLineBlocks] 从那份 pin 里批量回读原始 i32，
     *    走 [LineTable] 里**同一条**换算压实（`codeOf`）⇒ 取值与整表形态逐位相同。
     *
     * **不许静默把「越界读」吞成 0**：分块形态没有那张天然抛 AIOOBE 的大数组，
     * 越界面全部由 `LineTable.lineOf` 首行的显式判界承担（回落 -1，与旧 `getOrElse` 同口径）；
     * 而「能不能分块」的判据是 [SectionWindow.pinnedCovers] —— 声明的行号区越过本段末
     * （畸形、但旧实现的 `count` 判界放得过去，因为它是按**文件剩余字节**判的）时
     * 整段 pin 覆盖不到，此时**退回整表压实**（与改造前逐字同形态），绝不把取用面接到
     * 一份会换块的窗口上（那等于把 mmap 塞进取指路径，见 [BlockU32s] 的同一判据）。
     * 这条退路有正面钉：`ProgramMmapReleaseTest.段6 分块形态：正常产物走分块、覆盖不到才退回整表`。
     */
    private fun decodeLineTable(instructionCount: Int): LineTable {
        if (!header.hasSection(ErbcFormat.SECTION_LINES)) {
            // -1 = 未知（Program.kt:117 的既有口径）
            return LineTable.ofStreaming(instructionCount) { -1 }
        }
        val linesFrom = header.offsets[ErbcFormat.SECTION_LINES]
        val linesEnd = file.endOf(ErbcFormat.SECTION_LINES)
        val linesPinned = file.mapWindow(linesFrom, linesEnd)
        val cur = StreamCursor(
            SectionWindow(file, linesFrom, linesEnd, linesPinned, linesFrom),
            linesFrom,
            fileSize,
        )
        val fileCount = cur.count("源文件表长度")
        if (fileCount != 0) {
            throw ErbcDecodeException(
                cur.pos - 4,
                "行号表带源文件 id($fileCount)，但 Program.lines 只有行号（规约 §5.7 / §9）",
            )
        }
        val n = cur.count("行号表长度", 4)
        if (n != instructionCount) {
            throw ErbcDecodeException(cur.pos - 4, "行号表长度($n)与指令条数($instructionCount)不符")
        }
        val dataFrom = cur.pos
        val win = cur.window
        if (!win.pinnedCovers(dataFrom, n)) {
            return LineTable.ofStreaming(n) { cur.i32() }
        }
        return LineTable.ofPaged(n, { cur.i32() }, MappedLineBlocks(win.fork(), dataFrom))
    }

    /**
     * 段 6 的块供给（MEM9 刀 2）：第 i 块的原始 i32 从**整段 pin** 里一次批量读
     * （[SectionWindow.readInto] + 手写小端循环，与 [BlockU32s.fill] 同一招、同一换算）。
     *
     * 每次灌块自带一份 [SectionWindow.fork] 的游标：`readInto` 的批量读走实例私有的
     * `duplicate()` 游标，两条线程共用一份游标时「置位 + 批量取」会交错，灌出来的块内容错位
     * （[BlockU32s] 的同一告警，2026-10-27 踩过）；fork 只拷一个游标，共享的只有那份只读映射，
     * 于是并发首次灌同一块时两边算出的内容逐字节相同，谁胜出都不影响取值。
     */
    private class MappedLineBlocks(
        private val win: SectionWindow,
        private val dataFrom: Int,
    ) : LineBlockSource {
        override fun read(blockIndex: Int, out: IntArray, length: Int) {
            val bytes = length * 4
            val raw = ByteArray(bytes)
            win.fork().readInto(dataFrom + blockIndex * LineTable.BLOCK * 4, bytes, raw)
            var j = 0
            var i = 0
            while (i < length) {
                out[i] = (raw[j].toInt() and 0xFF) or
                    ((raw[j + 1].toInt() and 0xFF) shl 8) or
                    ((raw[j + 2].toInt() and 0xFF) shl 16) or
                    ((raw[j + 3].toInt() and 0xFF) shl 24)
                j += 4
                i++
            }
        }
    }


    /**
     * 段 7 调用点实参表（缺段 = 声明「不带」⇒ 空表）。同上：两处共用一份实现。
     *
     * MEM9 刀 1：返回的是 [CallArgIndex]（两张平行数组），不再是 `LinkedHashMap` ——
     * 空段时给 [CallArgIndex.EMPTY]（与 `emptyMap()` 内容相等，`Program.callArgs`
     * 的 `isEmpty()` 读数不变）。
     */
    private fun decodeCallArgsTable(instructionCount: Int, stats: DecodeStats?): CallArgIndex =
        if (header.hasSection(ErbcFormat.SECTION_CALL_ARGS)) {
            readCallArgs(cursorAt(ErbcFormat.SECTION_CALL_ARGS), base.instructionBase, instructionCount, stats)
        } else {
            CallArgIndex.EMPTY
        }

    private fun validateRecordOffsets(
        offsets: SidecarOffsets,
        regionBytes: Int,
        recordRegionFrom: Int,
        sectionEnd: Int,
        arena: RecordSource,
    ): Boolean {
        val header = StmtOffsetSidecar.readHeader(file.path) ?: return false
        // v1 侧车没有产物配对凭证（CMP-01 的真身）⇒ 一律不可信
        if (header.version < StmtOffsetSidecar.VERSION_PAIRED) return false
        if (header.stmtCount != offsets.count) return false
        // 写侧对记录区长度的自述必须等于解码出来的真实长度（A4：真值+1 也必被拒）
        if (header.recordBytes != regionBytes) return false
        if (offsets.count == 0 || offsets.rel(0) != 0) return false
        var prev = 0
        for (i in 1 until offsets.count) {
            val v = offsets.rel(i)
            if (v <= prev || v >= regionBytes) return false
            prev = v
        }
        val lastPos = recordRegionFrom + offsets.rel(offsets.count - 1)
        if (lastPos >= sectionEnd) return false
        // 内容级判据①：整段记录区的 CRC32 与侧车头里的值必须一致
        val crc = try {
            StmtOffsetSidecar.regionCrc32(file, recordRegionFrom, sectionEnd)
        } catch (_: Exception) {
            return false
        }
        if (crc != header.recordCrc32) return false
        // 内容级判据②：确定性抽查回放（边界必须严格落在下一条偏移/段尾上）
        return try {
            for (i in recordSampleIndices(offsets.count)) {
                val pos = recordRegionFrom + offsets.rel(i)
                if (pos < recordRegionFrom || pos >= sectionEnd) return false
                val cur = StreamCursor(SectionWindow(file, pos, sectionEnd), pos, fileSize)
                arena.readStatement(cur)
                val expectedEnd = if (i + 1 < offsets.count) {
                    recordRegionFrom + offsets.rel(i + 1)
                } else {
                    sectionEnd
                }
                if (cur.pos != expectedEnd) return false
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * 抽查回放的样本下标（确定性，不用随机源）：首两条、末两条 + 每个 1/8 条带的起点。
     *
     * 小池（如单测的 8 条）会自动覆盖到全部下标；全量产物（171 万条）解 12 条，
     * 成本可忽略。抽样的残留面见 [validateRecordOffsets] 的 KDoc：单条中段偏移被
     * 改坏且正好落在未抽到的下标上时，本轮判据发现不了（完整证明要逐条回放，
     * 那就是要省掉的那 9.5 s）。
     */
    private fun recordSampleIndices(count: Int): IntArray {
        if (count <= 0) return IntArray(0)
        val picked = LinkedHashSet<Int>(4 + BLOCK_MARKS)
        picked.add(0)
        if (count > 1) picked.add(1)
        if (count > 2) picked.add(count - 2)
        picked.add(count - 1)
        for (k in 1..BLOCK_MARKS) {
            val i = (count.toLong() * k / BLOCK_MARKS).toInt().coerceIn(0, count - 1)
            picked.add(i)
        }
        return picked.toIntArray()
    }

    /** 段游标：段不存在时的消息与 `ErbcReader.cursorAt` 逐字一致。 */
    private fun cursorAt(section: Int): StreamCursor {
        val off = header.offsets[section]
        if (off == 0) throw ErbcDecodeException(0, "段 ${ErbcFormat.SECTION_NAMES[section]} 不存在")
        return StreamCursor(SectionWindow(file, off, file.endOf(section)), off, fileSize)
    }

    // ------------------------------------------------------------------
    // 以下到文件尾是 `core/code/ErbcReader.kt` 的逐字副本（类型名替换见类 KDoc）。
    // 副本顺序：decodeProgram → validate/requirePool → RecordSource。
    // 缩进保持上游原样（那三个成员在 Decoder 里就是 8 空格），这样对上游做逐行 diff 时零噪声。
    // ------------------------------------------------------------------

        fun decodeProgram(): Program {
            val flags = header.flags
            val offsets = header.offsets
            // 运行期交接门（stab-b 修复批）：本产物全部四个惰性物化面共用一扇门，
            // 翻位点在 LazyStatementRecords.releaseRaws（= ProcessRuntime 构造期的
            // Program.releaseStatementRaws 转发）。装载/诊断路径门关，异常形状逐字保留。
            val gate = RuntimeMaterializationGate(file.path.toString())

            // ---- 段 0：字符串池（index 即下标）------------------------------------
            val strings: List<String> = if (offsets[ErbcFormat.SECTION_STRINGS] == 0) {
                emptyList()
            } else {
                // 全局串池是**顺序读一遍**（每项恰好取一次）：备忘表只会白占 count 个引用槽，
                // 命中率恒 0（M11-MEM 的零风险清理）。
                val view = readStringTable(cursorAt(ErbcFormat.SECTION_STRINGS), stats, memoize = false)
                ArrayList<String>(view.count).apply { for (i in 0 until view.count) add(view[i]) }
            }
            stage(LoadStages.STRINGS)

            // ---- 段 1：常量池（i64；f64 位 v1 恒空）------------------------------
            val longs = if (offsets[ErbcFormat.SECTION_CONSTANTS] == 0) {
                LongArray(0)
            } else {
                val cur = cursorAt(ErbcFormat.SECTION_CONSTANTS)
                // 每项是 i64：先按 8 字节/项卡分配上界（与 ErbcReader 同口径）。
                val n = cur.count("常量池长度", 8)
                val doubleCount = cur.count("f64 常量数")
                if (doubleCount != 0) {
                    throw ErbcDecodeException(
                        cur.pos,
                        "f64 常量池未定稿（ConstantPool 只有 Long 池，规约 §5.2 / §9）：文件声明 $doubleCount 个",
                    )
                }
                LongArray(n) { cur.i64() }
            }
            stage(LoadStages.CONSTANTS)

            // ---- 段 3 的「局部串池 + 节点表」先甩到工作线程（与段 2 并行）----------
            //
            // 2026-10-23 装载提速：段 2 与段 3 各自 `cursorAt` + 各自的 `RecordSource`，读的是
            // 不同段、互不依赖；两者的节点表扫描真机上各要 3.2 s / 2.7 s，串行做等于白等一段。
            //
            // 线程安全边界（三处都必须守住）：
            // ① 映射读取每段一个独立 `SectionWindow`（各自 `channel.map`），没有共享游标；
            // ② 统计口径用**线程私有**的 [DecodeStats]，join 后并回主实例 —— 那几个计数器是
            //    非原子的 `++`，两边同时写会丢数；
            // ③ 段 3 的 stage 埋点留到 join 之后由主线程发（见下方），绝不从两条线程同时回调宿主。
            var stmt3Arena: RecordSource? = null
            var stmt3Cur: StreamCursor? = null
            var stmt3NodeOffsets: NodeOffsets? = null
            var stmt3Counts: IntArray? = null
            var stmt3Failure: Throwable? = null
            // 段 4/6/7 预取（独立线程算，主线程 join 后取用；null = 没预取成功，主线程自己解）
            var prefetchedFunctions: FunctionsBundle? = null
            var prefetchFailure: Throwable? = null
            var stmt6Lines: LineTable? = null
            var stmt7CallArgs: Map<Int, List<CallArg>>? = null
            var stmt6Count: Int = -1
            val prefetchStats = DecodeStats()

            val stmt3Stats = DecodeStats()
            val stmt3Thread: Thread? = if (!header.hasSection(ErbcFormat.SECTION_STATEMENTS)) {
                null
            } else {
                Thread(object : Runnable {
                    override fun run() {
                        try {
                            val cur = cursorAt(ErbcFormat.SECTION_STATEMENTS)
                            // 节点记录最短 10 字节；语句记录最短 15 字节（INSTRUCTION + VoidArgument）。
                            val nodeCount = cur.count("语句段节点数", 10)
                            val stmtCount = cur.count("语句池长度", 15)
                            // 惰性档关掉串池备忘：备忘表会把整池原文（131.0 MiB）钉住。
                            // pinWhole（CMP-19）：惰性档要在这场装载里把数据块整块映射好，
                            // 关掉产物通道之后按需解码才不用再 map。
                            val strings3 = readStringTable(
                                cur,
                                stmt3Stats,
                                memoize = !lazyStatements,
                                pinWhole = lazyStatements,
                            )
                            val arena = RecordSource(strings3, nodeCount, maxEnsureDepth)
                            // 段 3 节点表（M-MEM1，与段 2 的边界扫描同型）：惰性档装载期**一个 Expr 都不建**。
                            // 真机装载 trace 里最大的一坨就是这里（`program.段3 局部串池 dalloc=262`，512 MiB
                            // 挡位当场 OOM）：旧写法把 827,992 个节点先整表建进 `nodes[]`、等主线程
                            // `enableLazyNodes` 再清空 —— 引用被表钉着，GC 只能等它们**全部**长住之后才扔，
                            // 峰值正好落在装载中途。扫描趟只留一张 IntArray，节点等首次访问时按偏移重放
                            // （[RecordSource.enableLazyNodes] 的既有路径，段 2 已按同一口径上线）。
                            // 整池对照档仍走 [RecordSource.readNodesIndexed]：那一档的记录**当场**要用建好的节点表。
                            val nodeOffsets = if (lazyStatements) {
                                scanStmtNodeOffsets(cur, strings3, nodeCount, stmtCount)
                            } else {
                                // 整池对照档：索引趟顺手产出的稠密表压成同一形态（节点与记录
                                // 当场要用，压缩只为让两条档的字段类型一致）。
                                NodeOffsets.of(arena.readNodesIndexed(cur))
                            }
                            stmt3Arena = arena
                            stmt3Cur = cur
                            stmt3NodeOffsets = nodeOffsets
                            stmt3Counts = intArrayOf(nodeCount, stmtCount)

                        } catch (t: Throwable) {
                            stmt3Failure = t
                        }
                    }
                }, "erbc-stmt3").apply {
                    isDaemon = true
                    start()
                }
            }

            // 段 4/6/7 的**独立预取线程**（2026-10-24）：主线程段 2 解码要 3.4 s，是装载的主长杆；
            // 段 4（1.4 s）+ 段 6（0.65 s）+ 段 7（1.0 s）与段 2/3/5 互不依赖，整段塞进这个窗口。
            // 之前把段 6/7 挂在段 3 线程上反而没赚：段 3 线程被撑到 4.65 s > 主线程 3.4 s，
            // 主线程在 join 处多等 —— 所以必须**单独一条**线程，且线程内跑满但不超主线程窗口。
            // 异常只记录不抛：错误口径与行号位置归主线程（join 处原样抛出，与串行逐字相同）。
            val prefetchThread = Thread(object : Runnable {
                override fun run() {
                    try {
                        val codeCount = if (header.hasSection(ErbcFormat.SECTION_CODE)) {
                            cursorAt(ErbcFormat.SECTION_CODE).count("指令条数")
                        } else {
                            -1
                        }
                        if (codeCount > 0) {
                            stmt6Lines = decodeLineTable(codeCount)
                            stmt7CallArgs = decodeCallArgsTable(codeCount, prefetchStats)
                            stmt6Count = codeCount
                        }
                        prefetchedFunctions = decodeFunctions(prefetchStats, gate)
                    } catch (t: Throwable) {
                        prefetchFailure = t
                    }
                }
            }, "erbc-prefetch").apply {
                isDaemon = true
                start()
            }
            // ---- 段 2：表达式池（节点表 + 根下标）--------------------------------
            //
            // 失败路径的线程收口（CMP-11）：段 3 的工作线程此刻还活着，而调用方一拿到异常
            // 就 `MappedErbc.close()`。异常绝不许带着活线程离开本方法 —— 见下方 catch。
            var lazyExprSource: LazyExprSource? = null
            val exprRoots: List<Expr> = if (!header.hasSection(ErbcFormat.SECTION_EXPRESSIONS)) {
                emptyList()
            } else {
                try {
                    val cur = cursorAt(ErbcFormat.SECTION_EXPRESSIONS)
                    // 节点记录最短 10 字节（NULL_TERM）；池根每项一个 u32。
                    val nodeCount = cur.count("表达式节点数", 10)
                    val poolCount = cur.count("表达式池长度", 4)
                    // 流池整块 pin（M12-EXPRLAZY：之后按偏移重放不能再换块）。
                    val strings2 = readStringTable(cur, stats, pinWhole = true)
                    stage(LoadStages.EXPR_STRINGS)
                    // ---- 不建对象的边界扫描 ----
                    // 真机实测（2026-10-24）：整池 `readNodes` 在 898,118 个结点上要 5045 ms，
                    // 其中 **2703 ms 是 9 次全量 GC**、分配 351 MiB。而这些结点里约 44%
                    // 是同形重复实例，且运行期真正被 `_EVAL_*` 取到的池根只占少数。
                    // 因此这里只记「每条记录的起始偏移」（不建 Expr、不解 String），
                    // 结点等 `expr(k)` 首次访问时用 [RecordSource.enableLazyNodes] 的同一套重放。
                    val sectionFrom = header.offsets[ErbcFormat.SECTION_EXPRESSIONS]
                    val sectionEnd = file.endOf(ErbcFormat.SECTION_EXPRESSIONS)
                    // 自检：正确的边界扫描必然停在「池根表起点」（= 段尾 - poolCount*4）。
                    // 对不上就说明扫描器与记录格式脱节，当场报出错位点而不是拿一张错表去重放。
                    val rootsStart = sectionEnd - poolCount * 4
                    // 扫描与按需重放共用一张整段 pin 窗口：一次 mapWindow 铺满整个表达式段
                    // （24.4 MB < 128 MB 上限），之后所有读都是 buf.get(pos - sectionFrom)，不再发生换块重映射。
                    val pinned = file.mapWindow(sectionFrom, sectionEnd)
                    val win = SectionWindow(file, sectionFrom, sectionEnd, pinned, sectionFrom)
                    // MEM7 刀 C：这张整段 pin 也铺得住段 2 局部串池的偏移表 ⇒ 就地改映射页直取。
                    strings2.useMappedOffsets(win)
                    val nodeOffsets = scanNodeOffsets(
                        StreamCursor(win, cur.pos, fileSize),
                        strings2,
                        nodeCount,
                        rootsStart,
                    )
                    stage(LoadStages.EXPR_NODES)
                    // 池根下标表紧跟在节点表之后（每项一个 u32）。
                    // 装载期就把池根越界判掉（O(poolCount)，真机 ~2 ms）：
                    // 惰性档不建节点，但「池根指向不存在的节点」是产物坏掉的硬判据，
                    // 不该拖到运行期才爆。
                    // 注意：扫描走的是**另一个**游标（上面新建的），`cur` 仍停在节点表起点；
                    // 池根表必须从算好的 `rootsStart` 读（扫描自检已保证它就是正确边界）。
                    val roots = StreamCursor(win, rootsStart, fileSize).u32Array(poolCount, "表达式池根下标表")
                    for (k in roots.indices) {
                        val r = roots[k]
                        if (r < 0 || r >= nodeCount) {
                            throw ErbcDecodeException(0, "表达式根下标越界: $r（节点表长 $nodeCount）")
                        }
                    }
                    val arena = RecordSource(strings2, nodeCount, maxEnsureDepth)
                    arena.enableLazyNodes(win, nodeOffsets, fileSize)
                    // MEM7 刀 D：上面那张池根表只服务装载期的逐条判界，**不交给运行期** ——
                    // 它本来就是产物里 `[rootsStart, rootsStart + 4×poolCount)` 的一段连续 u32，
                    // 而这段已经在 [win] 的整段 pin 里 ⇒ `expr(k)` 按绝对偏移直取
                    // （328,509 × 4 = 1.3 MiB 常驻 → 0）。
                    lazyExprSource = MappedExprSource(arena, win, rootsStart, poolCount, gate)
                    emptyList()
                } catch (t: Throwable) {
                    // 收口口径（顺序不可换）：
                    // 1. interrupt 只是协作式信号 —— 段 3 的索引趟是纯映射读（`SectionWindow.readInto`），
                    //    不会因中断醒来，但给了将来任何可中断点一个统一的入口；
                    // 2. join **必须无超时**：索引趟是有限步（固定条数的串池 + 节点表循环），
                    //    必然返回；带超时返回后线程仍在读同一份映射，而 close 就在下一帧，
                    //    那就是 CMP-11 的原始缺陷（只是把遗弃推迟了）。宁可让失败屏多等一趟索引；
                    // 3. `stmt3Failure` 不许丢：段 2 与段 3 同时报错时，段 3 的异常挂成 suppressed
                    //    （失败屏仍报段 2 的主异常，但栈里能查到段 3 的那条）。
                    val stmt3 = stmt3Thread
                    if (stmt3 != null) {
                        stmt3.interrupt()
                        stmt3.join()
                    }
                    stmt3Failure?.let { t.addSuppressed(it) }
                    // 4. 段 4/6/7 的预取线程是**同一窗口**里的第二条读者：它读的也是这份映射，
                    //    失败路径同样必须收口（CMP-11）。join 同样不许带超时：段 4 索引趟 +
                    //    段 6/7 逐条读都是固定条数的有限步，必然返回。
                    prefetchThread.interrupt()
                    prefetchThread.join()
                    prefetchFailure?.let { f -> if (f !== t) t.addSuppressed(f) }
                    throw t
                }
            }
            stage(LoadStages.EXPR_ROOTS)

            // ---- 段 3：语句池（身份表：一条记录 = 一个实例，严禁合并）--------------
            //
            // 两条形态（M10-MEM；M-MEM1 起惰性档连节点表也不建）：
            //  - 惰性（生产）：节点表只走无分配边界扫描，记录侧只建「记录起始偏移表」，
            //    条目与节点都等第一次被取用才解；
            //  - 整池（对照档）：改造前的 `repeat(stmtCount) { arena.readStatement(cur) }`，
            //    节点表当场用 [RecordSource.readNodesIndexed] 建好。
            // 两者共用同一个 [RecordSource]、同一个游标、同一个读序，异常与消息逐字相同；
            // `LazyStatementDecodeTest` 拿同一批字节（含变异畸形件）在两条档之间做差分。
            // 段 3 的工作线程在段 2 解码期间已经跑完/在跑：这里 join 收口。
            stmt3Thread?.join()
            stmt3Failure?.let { failure ->
                // 段 3 失败时预取线程还在跑（它的 join 在段 3 之后）：失败路径统一收口（CMP-11），
                // 主异常原样上抛，预取的异常只作 suppressed。
                prefetchThread.interrupt()
                prefetchThread.join()
                prefetchFailure?.let { f -> if (f !== failure) failure.addSuppressed(f) }
                throw failure
            }
            // 线程私有统计并回主口径（两边不同时写 ⇒ 合并等价于串行累加）。
            stats?.let { s ->
                s.stringDecodes += stmt3Stats.stringDecodes
                s.stringBytes += stmt3Stats.stringBytes
                s.stringHits += stmt3Stats.stringHits
            }
            stage(LoadStages.STMT_STRINGS)
            var lazyPool: LazyStatementPool? = null
            val stmts: List<Statement> = if (!header.hasSection(ErbcFormat.SECTION_STATEMENTS)) {
                emptyList()
            } else {
                // 段 3 收尾（侧车校验/回落扫描、整池逐条解码）仍在 `erbc-prefetch` 的窗口内：
                // 任何失败都必须先收口预取线程再上抛 —— 它读的是同一份映射，调用方下一帧就
                // close（CMP-11）。join 不带超时：预取是有限步（段 4 索引趟 + 段 6/7 逐条读）。
                try {
                    val cur = stmt3Cur!!
                    val arena = stmt3Arena!!
                    val nodeOffsets = stmt3NodeOffsets!!
                    val stmtCount = stmt3Counts!![1]
                    stage(LoadStages.STMT_NODES)
                    if (lazyStatements) {
                        val sectionFrom = header.offsets[ErbcFormat.SECTION_STATEMENTS]
                        val sectionEnd = file.endOf(ErbcFormat.SECTION_STATEMENTS)
                        val recordRegionFrom = cur.pos
                        val regionBytes = sectionEnd - recordRegionFrom
                        // 整段一次映射（堆内 0、通道可关）先立起来，随即开启惰性节点重放：
                        // 节点表来自工作线程的边界扫描（M-MEM1），**表是空的** —— 下面两条回放路
                        // 的节点都由 [RecordSource.lazyEnsure] 按偏移现补：侧车档只补抽查 12 条的
                        // 子树，回落档才会扫到全部可达节点（终态在收尾 [RecordSource.discardBuiltNodes] 归零）。
                        val pinned = file.mapWindow(sectionFrom, sectionEnd)
                        val win = SectionWindow(file, recordRegionFrom, sectionEnd, pinned, sectionFrom)
                        arena.enableLazyNodes(win, nodeOffsets, fileSize)
                        // MEM7 刀 C：整段 pin 已经铺好 ⇒ 段 3 局部串池那张 1,680,720 项的偏移表
                        // 就地改接映射页的稀疏分块（6.4 MiB 常驻 → 0），取值路径与数据块同源。
                        arena.mapStringOffsetsFrom(win)
                        val hinted = stmtRecordOffsetsHint
                        // 侧车放行判据（CMP-01/CMP-03）：v2 头配对（recordBytes + 记录区 CRC32）
                        // + 单调/首条为 0/末条收在段尾 + 首尾与 1/8 条带起点的回放抽查。
                        // 任一不成立 ⇒ 回落逐条扫描（错表绝不静默生效），并打「不可信」分段标记。
                        val trusted = hinted != null && hinted.count == stmtCount && stmtCount > 0 &&
                            validateRecordOffsets(hinted, regionBytes, recordRegionFrom, sectionEnd, arena)
                        val recordOffsets = if (trusted) {
                            // 打断点标记照发（8 次几乎零成本），logcat 的分段口径保持不变。
                            for (k in 1..BLOCK_MARKS) markBlock(LoadStages.STMT_RECORDS, k)
                            // M13-MEM10 刀 E：不再把 171 万条偏移拷成 IntArray（6.5 MiB 堆），
                            // 直接持侧车映射 + 记录区起点，取用时一次 4 B 映射读。
                            hinted!!.absolute(recordRegionFrom)
                        } else {
                            if (hinted != null) {
                                mark?.onStage("program.段3 语句偏移表不可信（回落扫描）")
                            }
                            // 回落逐条扫描在**调用线程**上迭代补链（M-MEM1）：装载线程的栈尺寸不由
                            // core 决定，守卫递归在小栈上会先于上限打穿（判据见 loadReplayIterative
                            // 字段 KDoc）。这一档终态会把全部可达节点物化 —— 与改造前 eager 整表同
                            // 形状、不新增峰值；稠密前缀扫描（buildPrefixThrough）把它保持在 O(N)，
                            // 装载收尾统一弃掉。
                            arena.setLoadReplayIterative(true)
                            try {
                                RecordOffsets.heap(
                                    arena.buildRecordOffsets(cur, stmtCount) { index, _, _ ->
                                        markBlock(LoadStages.STMT_RECORDS, index)
                                    },
                                )
                            } finally {
                                arena.setLoadReplayIterative(false)
                            }
                        }
                        // 装载返回前把回放摸过的节点（抽查 12 条 / 回落扫描的全部可达节点）
                        // 从 `nodes[]` 弃掉 —— 终态与改造前「先建全表、enableLazyNodes 清空」一致：
                        // 之后 child() 按节点自己的偏移重放、statementAt() 按记录偏移重放。
                        arena.discardBuiltNodes()
                        lazyPool = LazyStatementRecords(arena, win, fileSize, recordOffsets, gate)
                        emptyList()
                    } else {
                        ArrayList<Statement>(stmtCount).apply {
                            repeat(stmtCount) { add(arena.readStatement(cur)) }
                        }
                    }
                } catch (t: Throwable) {
                    prefetchThread.interrupt()
                    prefetchThread.join()
                    prefetchFailure?.let { f -> if (f !== t) t.addSuppressed(f) }
                    throw t
                }
            }
            stage(LoadStages.STMT_RECORDS)

            // ---- 段 4：函数表 ----------------------------------------------------
            // 预取线程（[prefetchThread]）已经把段 4/6/7 算好了：这里 join 收口，异常在主线程抛出
            // （错误口径与串行路径逐字相同）；预取失败/没起线程则用**同一实现**在本线程再解一遍。
            prefetchThread?.join()
            prefetchFailure?.let { throw it }
            stats?.let { s ->
                s.stringDecodes += prefetchStats.stringDecodes
                s.stringBytes += prefetchStats.stringBytes
                s.stringHits += prefetchStats.stringHits
            }
            // 段 4 的**内容**在 [decodeFunctions] 里（惰性函数表，M11-MEM）；预取线程只负责把它
            // 在后台算出来，主线程这里 join 取结果 —— 两条设计不冲突：预取解决「什么时候算」，
            // 惰性表解决「算完常驻多少」。
            val funcsBundle = prefetchedFunctions ?: decodeFunctions(stats, gate)
            val functions = funcsBundle.functions
            val entryFunction = funcsBundle.entryFunction
            val globalSlots = funcsBundle.globalSlots
            stage(LoadStages.FUNCTIONS)


            // ---- 段 5：指令流 ----------------------------------------------------
            if (!header.hasSection(ErbcFormat.SECTION_CODE)) {
                throw ErbcDecodeException(0, "指令流缺失：v1 产物必须携带 SECTION_CODE")
            }
            val codeCur = cursorAt(ErbcFormat.SECTION_CODE)
            val instructionCount = codeCur.count("指令条数")
            if (instructionCount == 0) throw ErbcDecodeException(codeCur.pos - 4, "空程序：指令条数为 0")
            if (instructionCount > codeCur.remaining / Instruction.WORDS) {
                throw ErbcDecodeException(
                    codeCur.pos - 4,
                    "指令条数($instructionCount)超出本段可用字节(${codeCur.remaining})，文件被截断",
                )
            }
            // 不装配 IntArray（M8-COD-EMAP）：段首 u32 之后是 4 字节小端字流，
            // 把 [off + 4, off + 4 + 16n) 的只读窗口交给 Program（VM 按页取指，堆内 0 常驻）。
            // 段长判定与 readCode 同源（同一句报错），此处不会再放宽/收紧任何边界。
            val codeSource = file.codeSource(instructionCount)
            stage(LoadStages.CODE)

            // ---- 段 6：行号表 --------------------------------------------------
            // 预取命中（段 3 线程已经算好且指令数一致）就直接取，否则本线程按同一实现再解。
            val prefetched = stmt6Count == instructionCount
            val lineTable = if (prefetched && stmt6Lines != null) stmt6Lines!! else decodeLineTable(instructionCount)
            stage(LoadStages.LINES)

            // ---- 段 7：调用点实参表（v2；缺段 ⇒ 空表 = 声明「不带」）----------------
            val callArgs = if (prefetched && stmt7CallArgs != null) {
                stmt7CallArgs!!
            } else {
                decodeCallArgsTable(instructionCount, stats)
            }

            stage(LoadStages.CALL_ARGS)

            // ---- 池重灌 + 下标保真校验 ----------------------------------------
            // 池基线只影响「绝对下标」的起点：`add*` 返回 `base + 本池序号`，`*Count` 报绝对口径。
            // 故漂移校验要比的是**本池序号**（`*Count - base`），比绝对口径会把基线段算成本段条目
            // （与 `ErbcReader.decodeProgram` 的重灌同口径；无基线时折减量恒 0、文案逐字不变）。
            val pool = ConstantPool(
                longBase = base.longBase,
                stringBase = base.stringBase,
                exprBase = base.exprBase,
                statementBase = base.statementBase,
            )
            for (s in strings) pool.addString(s)
            for (l in longs) pool.addLong(l)
            val lazyExprs = lazyExprSource
            if (lazyExprs != null) {
                // 惰性档：整池不物化，直接把「偏移 + 池根」交给常量池。
                pool.attachLazyExpressions(lazyExprs)
            } else {
                for (e in exprRoots) pool.addExpr(e)
            }
            val lazyStmt = lazyPool
            if (lazyStmt != null) {
                // 惰性池不重灌：条目由索引表按下标供给（addStatement 在惰性池上是硬禁的）
                pool.attachLazyStatementPool(lazyStmt)
            } else {
                for (s in stmts) pool.addStatement(s)
            }
            if (pool.stringCount - base.stringBase != strings.size) {
                throw ErbcDecodeException(0, "字符串池重灌后下标漂移（${strings.size} → ${pool.stringCount - base.stringBase}）")
            }
            if (pool.longCount - base.longBase != longs.size) {
                throw ErbcDecodeException(0, "常量池重灌后下标漂移（${longs.size} → ${pool.longCount - base.longBase}）")
            }
            val expectedExprCount = lazyExprs?.nodeCount ?: exprRoots.size
            if (pool.exprCount - base.exprBase != expectedExprCount) {
                throw ErbcDecodeException(
                    0,
                    "表达式池重灌后下标漂移（$expectedExprCount → ${pool.exprCount - base.exprBase}）：文件里有结构相等的重复表达式，" +
                        "v1 的池下标契约要求它们本就同一条目",
                )
            }
            // 惰性档的这条判定恒真（表长就是段头声明的 stmtCount，索引趟逐条解到过），
            // 保留给整池档 —— 两条档共用同一段代码，不另立判据。
            if (lazyStmt == null && pool.statementCount - base.statementBase != stmts.size) {
                throw ErbcDecodeException(0, "语句池重灌后下标漂移（${stmts.size} → ${pool.statementCount - base.statementBase}）")
            }
            stage(LoadStages.POOL_REFILL)

            val program = Program(
                codeSource = codeSource,
                lineTable = lineTable,
                pool = pool,
                functions = functions,
                entryFunction = entryFunction,
                globalSlots = globalSlots,
                callArgs = callArgs,
                callArgSource = if (header.version >= ErbcFormat.VERSION_2) {
                    CallArgSource.ERBC_V2
                } else {
                    CallArgSource.ERBC_V1
                },
                codeBase = base.codeBase,
                statementBase = base.statementBase,
                stringBase = base.stringBase,
                longBase = base.longBase,
                exprBase = base.exprBase,
                functionBase = base.functionBase,
            )
            // ---- 语句实参规范化去重与引用范围校验**重叠**（2026-10-24 装载提速）----
            //
            // 两段互不相交，可以整段并行：
            // - 去重（seedInterning → ArgInterner 的种子段）只读表达式池结点 + 自己新建的
            //   规范表/私有串池，写的是 `LazyStatementRecords.interner`（只有它自己用）；
            // - 校验只读 CODE 段的映射页与函数记录，从不碰语句池（`statementCount` 只读
            //   段头声明的条数）⇒ 不会去抢 `materializeLock`。
            // 于是把去重挪到这条线程，主线程继续跑校验，join 之后才发 INTERN mark。
            // 收益：真机实测这两段原本串行 4.4 s + 1.8 s，重叠后只剩较长的那一段。
            //
            // 异常收口与 Bootstrap 前几段同口径：去重线程只记录不抛，主线程 join 完再原样
            // 抛出（StackOverflowError 由 ProgramLoader.decodeMapped 的「嵌套过深」收口接住）。
            // 绝不带着活线程离开 —— 下一帧调用方就会 close 映射（CMP-11）。
            if (serialPhases) {
                // 兼容装载档：校验与去重**串行**（2026-10-28 低端机兼容）。结果与并行档
                // 逐字段一致，异常也沿同一条路径上抛 —— StackOverflowError 在主线程抛出，
                // 照样落进 decodeMapped 的「嵌套过深」收口；mark 顺序不变，失败屏口径不受影响。
                validate(program, flags)
                stage(LoadStages.VALIDATE)
                program.internStatementArgs()
                stage(LoadStages.INTERN)
            } else {
                var internFailure: Throwable? = null
                val internThread = Thread({
                    try {
                        program.internStatementArgs()
                    } catch (t: Throwable) {
                        internFailure = t
                    }
                }, "erbc-intern-seed")
                internThread.isDaemon = true
                internThread.start()
                try {
                    validate(program, flags)
                } catch (t: Throwable) {
                    // CMP-11（失败路径收口）：校验抛错时去重线程可能还在整池遍历，异常一旦
                    // 离开本方法，调用方（`MappedErbc.toProgram` / `loadMappedHandle`）下一帧
                    // 就 close 映射。与段 2/段 3 同口径：interrupt + **无超时** join
                    // （去重是有限步，必然返回），主异常原样上抛，去重异常只作 suppressed
                    // —— 失败屏的类型与文案逐字不变。
                    internThread.interrupt()
                    internThread.join()
                    internFailure?.let { f -> if (f !== t) t.addSuppressed(f) }
                    throw t
                }
                stage(LoadStages.VALIDATE)
                internThread.join()
                internFailure?.let { throw it }
                stage(LoadStages.INTERN)
            }
            // T2-64 波次 D：装载期**不建**扁平池（分片惰性源，首次执行才建片），故无 FLAT 段。
            return program
        }

        /**
         * 引用范围校验（装载期一次扫完，运行期不再判）。
         *
         * marker 区间（op 29..197）与 `_EVAL_*` 是「缺段即静默失效」的两个入口，
         * 这里给的是**指名道姓**的错误，而不是让 VM 跑到那一行才炸。
         *
         * 取指面：只走 [Program.op]/[Program.a]/[Program.b]/[Program.c] ⇒ `CodeSource.word`
         * ⇒ 页视图，**不碰** [Program.code] 的整段物化（M8-COD-EMAP 后 Program 的指令流
         * 是映射页，物化会把整段拖回堆内，等于把本波的收益吃回去）。
         */
        private fun validate(
            program: Program,
            flags: Int,
        ) {
            if (program.functions.isEmpty()) throw ErbcDecodeException(0, "函数表为空")
            if (program.entryFunction !in program.functions.indices) {
                throw ErbcDecodeException(0, "入口函数下标越界: ${program.entryFunction}（共 ${program.functions.size} 个）")
            }
            val count = program.instructionCount
            // 本段窗口（R7 基线，与 `ErbcReader.validate` 的 pcFrom 同口径）：pc 是**绝对**口径，
            // `0 until count` 会把 base 段也扫进来（越界读）——base 段的字不在本产物的窗口里。
            val pcFrom = program.instructionBase
            val hasExpr = (flags and ErbcFormat.FLAG_HAS_EXPRESSIONS) != 0
            val hasStmt = (flags and ErbcFormat.FLAG_HAS_STATEMENTS) != 0
            // 指令趟保持**串行**（2026-10-24 实测：把它切成 8 条带并行反而没赚 —— 480 万条
            // 指令的取指面主要是 CODE 段映射页的首次触碰/缺页，8 条线程一起抢 8 个核会把
            // 并发跑去重的那条线程（`erbc-intern-seed`）饿到验证结束才跑，净收益为负；
            // 单线程时两者正好一人一核，重叠才是真重叠。函数记录趟仍然并行（见
            // [MappedFunctionTable.validateRecords]，那段是真 CPU 活）。
            // 分段 mark（M10-MEM）：这一趟要过 480 万条指令、把 CODE 段的映射页全部碰一遍，
            // 是装载期最后一个「峰值可能落在这里」的长段；按 1/8 条带报一次，
            // 失败屏的峰值行才说得出到底卡在哪一段（M8-DEVICE-BOOT 的痛点）。
            // 条带按**本段序号**算（`pc - pcFrom` / `count - pcFrom`）：无基线时与旧式
            // `pc >= count*k/8` 逐位相同；带基线时打点均匀落在本段窗口上。
            var nextBlock = 1
            // 跳转归属（CMP-55 映射路）：惰性函数表建一个**无物化**扫描器，随指令趟一起判 ——
            // 不额外多走一遍 480 万条指令，也不把 110,072 条 FunctionInfo 拖进堆。
            // 归属区间端点与跳转目标都是绝对 pc（`jumpScan` 的 `starts/ends` 与 `_JUMP`
            // 的 `pc+1+a` 同处一个空间），带基线时自洽、无需折回。
            val jumpScan = (program.functions as? MappedFunctionTable)?.jumpScan(count)
            for (pc in pcFrom until count) {
                if (nextBlock <= BLOCK_MARKS &&
                    (pc - pcFrom) >= ((count - pcFrom).toLong() * nextBlock / BLOCK_MARKS).toInt()
                ) {
                    markBlock(LoadStages.VALIDATE, nextBlock)
                    nextBlock++
                }
                val op = program.op(pc)
                val a = program.a(pc)
                val b = program.b(pc)
                val c = program.c(pc)
                jumpScan?.observe(pc, op, a, b, c)
                when (op) {
                    Opcode._SET_INT -> requirePool(op, b, program.constantCount, pc, "常量池")
                    Opcode._SET_STR -> requirePool(op, b, program.stringCount, pc, "字符串池")
                    Opcode._PRINT_LITERAL -> requirePool(op, a, program.stringCount, pc, "字符串池")
                    Opcode._EVAL_INT, Opcode._EVAL_STR, Opcode._EVAL_INT_JZ, Opcode._EVAL_FLOAT -> {
                        if (!hasExpr) {
                            throw ErbcDecodeException(
                                0,
                                "本文件声明不含表达式池，但 pc=$pc 的 ${Opcode.nameOf(op)} 需要表达式下标 $a",
                            )
                        }
                        requirePool(op, a, program.exprCount, pc, "表达式池")
                    }

                    // 浮点返回追加段（244）：a 是**表达式池下标**，NONE_REF = 无返回值
                    // （分类见 code.OpcodeRelocation 的 EXPR_NULLABLE）。M2-1 前这里整条漏判：
                    // `isStackOp(244)` 为假、marker 区间只到 197 ⇒ 零基线模块带 `_RETF`
                    // 链接后 a 不平移，运行期就地求值 **base 段**的表达式（返回别人的值，
                    // 装载期零报错）。哨兵不判界也不平移，与 `_RETS` 的 NONE 槽同口径。
                    // 文案与 `ErbcReader.validate` 的逐字副本保持一致（等价性对拍要求同一句）。
                    Opcode._RETF -> {
                        if (a != ErbcFormat.NONE_REF) {
                            if (!hasExpr) {
                                throw ErbcDecodeException(
                                    0,
                                    "本文件声明不含表达式池，但 pc=$pc 的 ${Opcode.nameOf(op)} 需要表达式下标 $a",
                                )
                            }
                            requirePool(op, a, program.exprCount, pc, "表达式池")
                        }
                    }

                    Opcode._CALL -> {
                        // `_CALL` 的 a 是**绝对**函数下标，functions 只持有本段条目 ⇒ 折回判界分两支：
                        // - a < functionBase：base 区段的绝对下标（补丁调用 base 公共函数，R7 主流场景，
                        //   本段产物里没有那条记录可查）⇒ 放行，函数解析落 overlay 拼接后的 base 区段；
                        // - a ≥ functionBase：折回 a - functionBase 查本段 functions，越界才拒。
                        // 负值域判据共用一份（RT2 superfix，哨兵协议 ABI-4）：仅 `CallSentinels`
                        // 两个 super 设计哨兵精确放行、其余一切负值照拒 —— 判据真源 =
                        // `ErbcReader.isRejectedCallNegative`（与 requireStackOpPool 同一共享纪律；
                        // base 编译档不产出哨兵 ⇒ 本闸在 base 语料上是死值放行，与四池闸口径一致）。
                        // 文案与 `ErbcReader.validate` 的逐字副本保持一致（等价性对拍要求同一句），故只
                        // 换判据不换措辞：`functions.size` 是本段条数，无基线时与绝对条数相同、
                        // 非负下标的判定与改造前的 `a !in functions.indices` 逐位相同。
                        if (ErbcReader.isRejectedCallNegative(a) ||
                            (a >= program.functionBase && a - program.functionBase !in program.functions.indices)
                        ) {
                            throw ErbcDecodeException(0, "pc=$pc 的 _CALL 引用函数下标 $a，越界（共 ${program.functions.size} 个）")
                        }
                    }

                    else -> if (Opcode.isStackOp(op)) {
                        // 栈码组：操作数直接是池下标（T2-21），判据只有
                        // ErbcReader.requireStackOpPool 一份（两条装载路必须是同一判据）。
                        ErbcReader.requireStackOpPool(op, a, program.constantCount, program.stringCount, pc)
                    } else if (ErbcReader.needsStatementPool(op)) {
                        if (!hasStmt) {
                            throw ErbcDecodeException(
                                0,
                                "本文件声明不含语句池，但 pc=$pc 的语句 marker ${Opcode.nameOf(op)} 需要语句下标 $a" +
                                    "（数据节以 Statement 实例为键，缺池即静默失效）",
                            )
                        }
                        requirePool(op, a, program.statementCount, pc, "语句池")
                    }
                }
            }
            val fns = program.functions
            if (fns is LazyFunctionTable) {
                // 惰性表：走一遍不缓存的校验趟（与下面整池档共用同一个判界函数）。
                // 下界（pcFrom）由 MappedFunctionTable 自持（接口只带上界，见其构造参数）。
                fns.validateRecords(count)
            } else {
                for (f in fns) validateFunctionRecord(f, count, pcFrom)
                // 整池档：与字节路**同一份**实现（跳转归属）。
                ErbcReader.requireJumpTargets(program)
            }
            // 惰性档的跳转归属已在指令趟里攒成候选（见 [JumpScan]），记录校验过了才抛。
            jumpScan?.throwIfPending()
        }

        /**
         * 表达式节点表的**无分配边界扫描**（M12-EXPRLAZY）：只记每条记录的起始偏移，
         * 不建 `Expr`、不解 `String`。读字节的顺序与 [RecordSource.readNode] **逐字节相同**，
         * 所以截断/未知标签/子下标越界与后序性违例都在**同一字节位置**上抛出同一句话。
         *
         * 差异（已知且可接受）：运算符名的**枚举译码**延到物化时（这里只查串表下标越界），
         * 因此「合法 UTF-8 但不是已知运算符」的畑形产物会在首次 `expr(k)` 时才报错。
         */
        private fun scanNodeOffsets(
            cur: StreamCursor,
            strings: StreamStringTable,
            nodeCount: Int,
            rootsStart: Int,
        ): NodeOffsets {
            // 介质换成 [BulkScanCursor]（整块搬进堆内解释）；读序与报错位置与逐字段版逐字相同，
            // 扫完把原游标推进到同一终点（调用方后续还要接着读池根表）。
            val scan = BulkScanCursor(cur.window, fileSize, cur.pos)
            val offsets = NodeOffsets.Builder(nodeCount)
            for (i in 0 until nodeCount) {
                offsets.add(scan.pos)
                // 这里**不包**诊断前缀：原异常已带字节偏移，而
                // `ErbcStreamEquivalenceTest` 要求「流式 vs 全读两条路径的异常文案逐字相同」。
                skipNode(scan, strings, i, nodeCount)
            }
            if (scan.pos != rootsStart) {
                throw ErbcDecodeException(
                    0,
                    "段 2 边界扫描错位：扫完 $nodeCount 条后 pos=${scan.pos}，期望池根表起点 $rootsStart" +
                        "（差 ${scan.pos - rootsStart} 字节）",
                )
            }
            cur.advanceTo(scan.pos)
            return offsets.build()
        }

        /**
         * 段 3 节点表的**无分配边界扫描**（M-MEM1）：与 [scanNodeOffsets] 共用同一套 [skipNode]，
         * 字节读序与 [RecordSource.readNodesIndexed] 逐字节相同 —— 截断、未知标签、串表下标越界、
         * 子下标越界与后序性违例仍在**同一字节位置**抛出同一句话。
         *
         * 收尾自检与段 2 不同：段 2 扫完后紧跟「池根表起点」（段尾减 poolCount×4，可先验锚定）；
         * 段 3 节点表后面直接是语句记录区，没有可从段头先验算出的锚点 ⇒ 取下界
         * 「记录区剩余字节 ≥ stmtCount×15（一条语句记录的最短编码：INSTRUCTION + VoidArgument）」。
         * 扫描器与记录格式脱节（多吞字节）在全量产物上会按每条 ~23 B 的量级把剩余区压穿，当场爆；
         * 少吞字节这一残留面由记录侧兜底：侧车可信时的 12 条抽样回放与不可信时的逐条回放
         * （都走 [RecordSource.readStatement]，见 [validateRecordOffsets]）。
         *
         * 差异（已知且可接受，口径与 [scanNodeOffsets] 逐字相同）：运算符/变量名的**枚举译码**与
         * String 内容解码延到物化时（这里只查串表下标越界），「合法 UTF-8 但不是已知运算符」的
         * 畑形产物要到首次访问该节点才报错 —— 段 2（M12-EXPRLAZY）已按同一口径上线。
         */
        private fun scanStmtNodeOffsets(
            cur: StreamCursor,
            strings: StreamStringTable,
            nodeCount: Int,
            stmtCount: Int,
        ): NodeOffsets {
            val scan = BulkScanCursor(cur.window, fileSize, cur.pos)
            val offsets = NodeOffsets.Builder(nodeCount)
            for (i in 0 until nodeCount) {
                offsets.add(scan.pos)
                // 与 scanNodeOffsets 同口径：这里**不包**诊断前缀，异常自带字节偏移。
                skipNode(scan, strings, i, nodeCount)
            }
            val recordBytes = file.endOf(ErbcFormat.SECTION_STATEMENTS) - scan.pos.toLong()
            if (recordBytes < stmtCount.toLong() * 15) {
                throw ErbcDecodeException(
                    scan.pos,
                    "段 3 边界扫描错位：扫完 $nodeCount 条节点后记录区只剩 $recordBytes 字节，" +
                        "不足 stmtCount($stmtCount)×15（一条语句记录的最短编码）",
                )
            }
            cur.advanceTo(scan.pos)
            return offsets.build()
        }

        /**
         * 跳过一条节点记录（字节长度与 [RecordSource.readNode] 逐字节对齐）。
         *
         * 只做分派：每种 `ExprTag` 的字段读序拆在同组的小函数里，语义/报错位置逐字不变
         * （当初单个 74 行的 `when` 分支体是为减少函数调用，扫描改成批量介质后这点开销
         * 已可忽略，拆开只为可读性与静态检查）。
         */
        private fun skipNode(
            cur: BulkScanCursor,
            strings: StreamStringTable,
            self: Int,
            nodeCount: Int,
        ) {
            when (val tag = cur.u8()) {
                ExprTag.INT_LITERAL, ExprTag.FLOAT_LITERAL -> skipScalarNode(cur)
                ExprTag.STR_LITERAL -> skipStringLiteralNode(cur, strings)
                ExprTag.NULL_TERM -> skipNullTermNode(cur)
                ExprTag.VAR_REF -> skipVarRefNode(cur, strings, self, nodeCount)
                ExprTag.KEYWORD_INDEX_ARG -> skipKeywordIndexNode(cur, strings, self, nodeCount)
                ExprTag.FUNC_CALL -> skipFuncCallNode(cur, strings, self, nodeCount)
                ExprTag.UNARY, ExprTag.UNARY_AFTER -> skipUnaryNode(cur, strings, self, nodeCount)
                ExprTag.BINARY -> skipBinaryNode(cur, strings, self, nodeCount)
                ExprTag.TERNARY -> skipTernaryNode(cur, self, nodeCount)
                ExprTag.FORM_STRING -> skipFormStringNode(cur, strings, self, nodeCount)
                else -> throw ErbcDecodeException(cur.pos - 1, "未知表达式节点标签: $tag")
            }
        }

        /** INT_LITERAL / FLOAT_LITERAL：`i64` 载荷（浮点是 raw bits，同 [RecordSource.readNode] 的 `f64`）+ 2 个 i32。 */
        private fun skipScalarNode(cur: BulkScanCursor) {
            cur.i64(); cur.i32(); cur.i32()
        }

        /** STR_LITERAL：串表下标 + 2 个 i32。 */
        private fun skipStringLiteralNode(
            cur: BulkScanCursor,
            strings: StreamStringTable,
        ) {
            strings.checkIndex(cur.u32()); cur.i32(); cur.i32()
        }

        /** NULL_TERM：布尔载荷 + 2 个 i32。 */
        private fun skipNullTermNode(cur: BulkScanCursor) {
            cur.bool(); cur.i32(); cur.i32()
        }

        /** VAR_REF：名字下标 + 子键下标 + operandType + flags + 子表 + 2 个 i32。 */
        private fun skipVarRefNode(
            cur: BulkScanCursor,
            strings: StreamStringTable,
            self: Int,
            nodeCount: Int,
        ) {
            strings.checkIndex(cur.u32())
            val subKey = cur.u32()
            if (subKey != NONE_REF) strings.checkIndex(subKey)
            cur.u8() // operandType
            cur.u8() // flags
            skipChildList(cur, strings, self, nodeCount)
            cur.i32(); cur.i32()
        }

        /** KEYWORD_INDEX_ARG：子节点 + 名字下标 + 3 个 i32。 */
        private fun skipKeywordIndexNode(
            cur: BulkScanCursor,
            strings: StreamStringTable,
            self: Int,
            nodeCount: Int,
        ) {
            skipChild(cur, self, nodeCount)
            strings.checkIndex(cur.u32())
            cur.i32(); cur.i32(); cur.i32()
        }

        /** FUNC_CALL：名字下标 + operandType + 参数下标表（允许 `NONE_REF` 空参占位）+ 2 个 i32。 */
        private fun skipFuncCallNode(
            cur: BulkScanCursor,
            strings: StreamStringTable,
            self: Int,
            nodeCount: Int,
        ) {
            strings.checkIndex(cur.u32())
            cur.u8() // operandType
            // 参数表是 `readChildOptList`：允许 NONE_REF 空参占位（`childOpt`）。
            val n = cur.count("表达式下标表", MIN_EXPR_INDEX_BYTES)
            repeat(n) {
                val idx = cur.u32()
                if (idx != NONE_REF) skipChildIndex(idx, self, nodeCount)
            }
            cur.i32(); cur.i32()
        }

        /** UNARY / UNARY_AFTER：算符名下 + 1 个子节点 + 2 个 i32。 */
        private fun skipUnaryNode(
            cur: BulkScanCursor,
            strings: StreamStringTable,
            self: Int,
            nodeCount: Int,
        ) {
            strings.checkIndex(cur.u32()) // operatorName
            skipChild(cur, self, nodeCount)
            cur.i32(); cur.i32()
        }

        /** BINARY：算符名下 + 2 个子节点 + 标志字节 + 2 个 i32。 */
        private fun skipBinaryNode(
            cur: BulkScanCursor,
            strings: StreamStringTable,
            self: Int,
            nodeCount: Int,
        ) {
            strings.checkIndex(cur.u32())
            skipChild(cur, self, nodeCount)
            skipChild(cur, self, nodeCount)
            cur.u8()
            cur.i32(); cur.i32()
        }

        /** TERNARY：3 个子节点 + 标志字节 + 2 个 i32。 */
        private fun skipTernaryNode(
            cur: BulkScanCursor,
            self: Int,
            nodeCount: Int,
        ) {
            skipChild(cur, self, nodeCount)
            skipChild(cur, self, nodeCount)
            skipChild(cur, self, nodeCount)
            cur.u8()
            cur.i32(); cur.i32()
        }

        /** FORM_STRING：部件表（TEXT 只有串下标，EMBEDDED 是子节点 + 转换段）+ 2 个 i32。 */
        private fun skipFormStringNode(
            cur: BulkScanCursor,
            strings: StreamStringTable,
            self: Int,
            nodeCount: Int,
        ) {
            val n = cur.count("FormStringTerm 部件数", MIN_FORM_PART_BYTES)
            repeat(n) { skipFormPart(cur, strings, self, nodeCount) }
            cur.i32(); cur.i32()
        }

        private fun skipFormPart(
            cur: BulkScanCursor,
            strings: StreamStringTable,
            self: Int,
            nodeCount: Int,
        ) {
            when (val partTag = cur.u8()) {
                ErbcFormat.FormPartTag.TEXT -> strings.checkIndex(cur.u32())
                ErbcFormat.FormPartTag.EMBEDDED -> {
                    skipChild(cur, self, nodeCount)
                    skipConversion(cur, strings, self, nodeCount)
                }

                else -> throw ErbcDecodeException(cur.pos - 1, "未知 FormPart 标签: $partTag")
            }
        }

        private fun skipConversion(
            cur: BulkScanCursor,
            strings: StreamStringTable,
            self: Int,
            nodeCount: Int,
        ) {
            when (val tag = cur.u8()) {
                ErbcFormat.FormConversionTag.CURLY, ErbcFormat.FormConversionTag.PERCENT -> {
                    // 宽度下标已由上一句读出，这里**不能**再调 skipChild（那会再读一个 u32，
                    // 每个 CURLY/PERCENT 多吞 4 字节 ⇒ 整个节点表错位；2026-10-24 真机均在第 1108 条爆的就是这个）。
                    val w = cur.u32()
                    if (w != NONE_REF) skipChildIndex(w, self, nodeCount)
                    cur.bool()
                }

                ErbcFormat.FormConversionTag.YEN_AT -> {
                    skipChild(cur, self, nodeCount)
                    skipChild(cur, self, nodeCount)
                }

                else -> throw ErbcDecodeException(cur.pos - 1, "未知 FormConversion 标签: $tag")
            }
        }

        private fun skipChildList(
            cur: BulkScanCursor,
            strings: StreamStringTable,
            self: Int,
            nodeCount: Int,
        ) {
            val n = cur.count("表达式下标表", 4)
            repeat(n) { skipChild(cur, self, nodeCount) }
        }


        /** 与 [RecordSource.child] 同一句判界（越界 + 后序性）。 */
        private fun skipChild(cur: BulkScanCursor, self: Int, nodeCount: Int) {
            skipChildIndex(cur.u32(), self, nodeCount)
        }

        private fun skipChildIndex(index: Int, self: Int, nodeCount: Int) {
            if (index < 0 || index >= nodeCount) {
                throw ErbcDecodeException(0, "节点下标越界: $index（表长 $nodeCount）")
            }
            if (self >= 0 && index >= self) {
                throw ErbcDecodeException(
                    0,
                    "节点 $self 引用了不合法的后继下标 $index（节点表要求 引用下标 < 自身下标）",
                )
            }
        }

        private fun requirePool(
            op: Int,
            index: Int,
            size: Int,
            pc: Int,
            what: String,
        ) {
            if (index < 0 || index >= size) {
                throw ErbcDecodeException(0, "pc=$pc 的 ${Opcode.nameOf(op)} 引用$what 下标 $index，越界（共 $size 条）")
            }
        }
}

// ======================================================================
// 逐字副本：ErbcReader.kt 的 RecordSource（ErbcCursor → StreamCursor，
// ErbcStringView → StreamStringTable；其余一字未改）。
// ======================================================================

/**
 * 表达式池的惰性供给（M12-EXPRLAZY）：只持「记录偏移 + 池根下标」，节点按需重放。
 *
 * 与段 3 语句池同一套机制（[RecordSource.enableLazyNodes] / [RecordSource.nodeAt]）：
 * 节点表的后序性保证「子下标 < 父下标」，重放一条记录时子节点已在表里
 * 或按递归补齐；同一下标在**同一缓存代内**恒同一实例（[RecordSource] 的 `nodes[]` 缓存；
 * 运行期上界重置之后重放解出的是逐字段相同的新实例，语义见 LazyExprSource.node 的 KDoc）。
 */
private class MappedExprSource(
    private val arena: RecordSource,
    /**
     * 段 2 的**整段 pin** 窗口（MEM7 刀 D）：池根下标表就排在段尾
     * `[rootsFrom, rootsFrom + 4 × poolCount)`，所以取一根 = 从这张稀疏分块表里读一个 Int，
     * 块第一次被碰到时从映射页一次灌满，堆上不再留整张 `IntArray`。
     * 判界区间由构造方保证（`decodeProgram` 的 `rootsStart = sectionEnd - poolCount × 4`，
     * 与扫描自检停在同一条边界上）⇒ 灌块恒走 pinned 快路径，不会换块、也不会在通道关掉后再 map。
     */
    win: SectionWindow,
    rootsFrom: Int,
    private val poolCount: Int,
    /**
     * 运行期交接门（stab-b 修复批）：装载/诊断口径与运行期口径的分界 + 产物标识。
     * 原 `source` 构造参（`file.path.toString()`）并进门里，省一份重复持有。
     */
    private val gate: RuntimeMaterializationGate,
) : LazyExprSource {
    private val roots = BlockU32s(win.fork(), rootsFrom, poolCount)

    /** 运行期物化失败的收敛备忘（口径见 [MaterializationFailures]）。 */
    private val failures = MaterializationFailures(gate)

    /**
     * 关通道前的**表达式侧判据**（CMP-19 的补门）：本池运行期只剩两条回读路 ——
     * 池根/节点的记录区（[win]）与段 2 的局部串表（[arena] 里那张 [StreamStringTable]）。
     * 两条都必须是「装载期就 pin 好、之后不再 `channel.map`」的形态，否则
     * `Program.releaseMmap()` 关掉共享通道后，第一次取用某个没物化过的节点就会撞
     * 「映射已关闭」—— 症状是玩到几十分钟后凭空一条 Java 异常，而不是装载期失败。
     *
     * 装载期用的是 `readStringTable(pinWhole = true)`，数据块超过 128 MiB 或映射建不出来时
     * 会静默退成分块窗口（见 [pinnedSibling] 返回 null），[win] 同理可能不是整段 pin；
     * 两条都在这里如实上报，由上层决定「宁可多留 1 fd」。
     */
    override val channelFreeForRuntime: Boolean
        get() = winPinned && arena.stringsChannelFree()

    /** 装载期的 [win] 是否整段 pin（构造期一次读定，运行期零判断）。 */
    private val winPinned: Boolean = win.isPinnedWhole

    override val nodeCount: Int get() = poolCount

    /**
     * 装载收尾武装（`Program.armRuntimeCodeCacheBudgets` 接线）：给段 2 的节点表接运行期上界。
     * 语义与 [RecordSource.armRuntimeNodeBudget] 同源（取值见 [RUNTIME_NODE_ENTRY_BUDGET]）。
     */
    override fun armRuntimeBudgets(nodeEntries: Int) {
        arena.armRuntimeNodeBudget(nodeEntries)
    }

    /**
     * 堆压回收：段 2 的节点表整块还回去（口径见 [LazyExprSource.releaseRuntimeCache]）。
     *
     * 只盖本池自己那张 [RecordSource]（段 2 的结点），与段 3 那张互不相干 —— 两池的 arena
     * 是两份（`ErbcStreamDecoder` 里段 2 / 段 3 各建一张 `RecordSource`）。
     *
     * 线程口径（为什么不加锁）：回收的两个调用点（回合边界 / 页中检查点）都在 VM 线程的
     * 指令边界上，而表达式解码同样只在 VM 线程发生 —— 唯一已知的跨线程取 expr 是
     * `GameHost` 的步数超限现场取证（`p.expr(p.a(pc))`），那时 VM 已抛错停下，与回收
     * 不并发。若将来出现「VM 在跑、别的线程解表达式」的路径，这里必须和 [arena] 的
     * 解码路共享同一把锁，不能只锁回收这一侧。
     */
    override val runtimeCacheRelease: RuntimeCodeRelease
        get() = RuntimeCodeRelease(statementBlocks = 0, nodeBlocks = arena.dropCachedNodes())

    override val codeCacheCensus: CodeCacheCensus
        get() = CodeCacheCensus(
            nodeBlocks = arena.cachedNodeBlocks(),
            nodeEvictions = arena.runtimeNodeEvictions,
            internForms = -1,
            internStrings = -1,
        )

    @Suppress("TooGenericExceptionCaught")
    override fun node(index: Int): Expr {
        // 判界在取数之前（与改造前的 `roots.size` 判定同一条文案），块表读不承担越界语义
        if (index < 0 || index >= poolCount) {
            // 越界分支（stab-b 修复批）：门关 = 原样 ErbcDecodeException（装载期对拍形状）；
            // 门开 = 运行期口径，同一句文案收敛成 CodeEE（VM 的 checkPoolIndex 判界先行，
            // 这里只兜绕过判界的直取面 —— 诊断快照 / exprList 等）。
            if (gate.runtimeEntered) {
                throw CodeEE("表达式池下标越界: $index（共 $poolCount 条）（${gate.source}）")
            }
            throw ErbcDecodeException(0, "表达式池下标越界: $index（共 $poolCount 条）")
        }
        return try {
            arena.nodeAt(roots[index])
        } catch (e: ErbcFormatException) {
            if (!gate.runtimeEntered) {
                // 装载/诊断口径（门关）：惰性档的解码发生在运行期首次访问：在这里补上装载层口径
                // （产物路径 + `ErbcLoadException`），让「装载期就坏」与「首次访问才发现坏」
                // 对外是**同一句话**——`ErbcStreamEquivalenceTest` 的逐字节对拍就靠这一条。
                throw ErbcLoadException("${gate.source}: ${e.message}", e)
            }
            throw failures.converged(index, "表达式", e)
        } catch (e: Throwable) {
            // 门关原样上抛 / 门开收敛 CodeEE —— 口径与理由见
            // [MaterializationFailures.convergeOrRethrow]。
            // @Suppress 理由：这里**刻意**接住 Throwable（含 Error）—— 收敛口径要求
            // 「物化失败任何非 CodeEE 异常」都不得直穿 VM，根因经 initCause 进因果链。
            throw failures.convergeOrRethrow(index, "表达式", e)
        }
    }
}

/**
 * 节点记录起始偏移的紧凑表（M13-MEM10 刀 G）。
 *
 * ## 为什么压缩
 *
 * 段 2 / 段 3 的惰性档只需要回答「第 i 条节点记录从哪个字节开始」。旧形态是整张
 * `IntArray`（898,111 + 827,992 项 = 6.6 MiB 堆常驻），而这张表由**升序边界扫描**产出
 * ——偏移单调不减、平均每条 ~27 B，块内相对偏移必然装得进 u16。
 *
 * 形态：块基偏移 `IntArray` + 块内 u16 相对偏移 `ShortArray`。块宽 [SHIFT] = 9（512 条），
 * 段 2/段 3 平均块跨度 ~14 KiB；块跨度越 65535 的块退化成 [overflow] 里的绝对偏移
 * `IntArray`（语料实测 0 块 —— 判据在装配点，退化路径同样正确）。常驻
 * = count×2 B + count/512×4 B：段 2+段 3 合计 6.6 → 3.3 MiB。
 *
 * 取用 = 两次数组读 + 一次加法（[get]），只在按需重放一条节点记录时调用，
 * 不是表达式求值热路径。
 */
internal class NodeOffsets private constructor(
    val size: Int,
    private val bases: IntArray,
    private val deltas: ShortArray,
    private val overflow: HashMap<Int, IntArray>?,
) {

    fun get(index: Int): Int {
        val c = index ushr SHIFT
        val base = bases[c]
        if (base < 0) return overflow!!.getValue(c)[index and MASK]
        return base + (deltas[index].toInt() and 0xFFFF)
    }

    /** 升序装配器：[add] 必须按 index = 0, 1, … 顺序调用（边界扫描本来就是这个顺序）。 */
    class Builder(private val count: Int) {
        private val bases = IntArray((count + MASK) ushr SHIFT)
        private val deltas = ShortArray(count)
        private var overflow: HashMap<Int, IntArray>? = null
        private val chunk = IntArray(CHUNK)
        private var next = 0
        private var last = -1

        fun add(offset: Int) {
            check(next < count) { "节点偏移装配超出 $count 条" }
            check(offset >= last) { "节点偏移必须单调不减：第 $next 条 $offset < 上一条 $last" }
            chunk[next and MASK] = offset
            last = offset
            next++
            if ((next and MASK) == 0) closeChunk(next - 1, CHUNK)
        }

        fun build(): NodeOffsets {
            val leftover = next and MASK
            if (leftover != 0) closeChunk(next - 1, leftover)
            check(next == count) { "节点偏移装配不足：$next / $count" }
            return NodeOffsets(count, bases, deltas, overflow)
        }

        private fun closeChunk(startIndex: Int, width: Int) {
            val c = startIndex ushr SHIFT
            val base = chunk[0]
            val span = chunk[width - 1] - base
            if (span in 0..0xFFFF) {
                bases[c] = base
                val from = c shl SHIFT
                for (k in 0 until width) deltas[from + k] = (chunk[k] - base).toShort()
            } else {
                bases[c] = -1
                (overflow ?: HashMap<Int, IntArray>(4).also { overflow = it })[c] = chunk.copyOf(width)
            }
        }
    }

    companion object {
        /** 块宽 512 条：段 2/段 3 平均块跨度 ~14 KiB（u16 上限 65535）。 */
        private const val SHIFT = 9
        private const val CHUNK = 1 shl SHIFT
        private const val MASK = CHUNK - 1

        /** 稠密 `IntArray` 的适配（段 3 整池对照档：[RecordSource.readNodesIndexed] 的产物）。 */
        fun of(offsets: IntArray): NodeOffsets {
            val b = Builder(offsets.size)
            for (o in offsets) b.add(o)
            return b.build()
        }
    }
}

/**
 * 记录解码器（节点表 + 语句/参数记录），与 `ErbcWriter.RecordSink` 逐字段互为逆函数。
 *
 * 节点表按「子节点下标 < 父节点下标」的后序性质单遍构建，因此读侧零递归：
 * 深表达式树不会撑爆栈，这是「节点表」相对「内联递归」的实质收益（规约 §5.3）。
 */
internal class RecordSource(
    private val strings: StreamStringTable,
    nodeCount: Int,
    /**
     * 惰性节点重建的递归上限（CMP-21）：超过就走 [buildPrefixThrough] 的升序退路。
     * 默认取 ART 安全值 [MAX_ENSURE_DEPTH]，装载入口可显式覆盖。
     */
    private val maxEnsureDepth: Int = MAX_ENSURE_DEPTH,
) {
    /**
     * 节点表（MEM7 刀 2：分块引用表）。段 3 / 段 2 各一张，条数 827,992 / 898,111，
     * 惰性档装载完**非空槽为 0**（mem56 报告 §1）—— 整表常驻 3.2 / 3.4 MiB 纯白付，
     * 分块后装载期只付块表本体，块等真建出节点时才分配。[size] 就是构造时的 nodeCount，
     * 判界文案里的「表长」读数与改造前逐字相同。
     */
    private val nodes = BlockRefs<Expr>(nodeCount)

    // ---- 运行期节点缓存的块级 LRU（2026-11-14 OOM 根修）--------------------------
    //
    // nodes[] 把解码过的结点按表下标钉住、永不归还，运行期解码面 = 「玩到过的全部代码」，
    // 512 MiB 挡位上就是 OOM 缺口的主力（取值口径见 [RUNTIME_NODE_ENTRY_BUDGET]）。
    // 上界用**块级 LRU**而不是整表重置：整表重置会把当前工作集连同冷数据一起扔掉，
    // 紧随其后的重放是纯 decode 开销（桌面 soak512 实测引导期 ~28 次重置 → 引导 3 分钟
    // 拖到 28 分钟）；块级逐出只弃「最久未碰的那一块」（4,096 槽），热块（正在跑的
    // 语句/循环与热点 `_EVAL_INT` 池根所在块）按访问戳天然幸存，冷块渐进归还。
    // 被逐出块里的实例只要还被已物化语句/扁平片持有就照常活着，之后对该块的读取
    // 走 lazyEnsure 重放，解出逐字段相同的结点 —— 结构语义逐字不变。
    //
    // 线程口径与 nodes[] 既有形状一致（ADR-003）：写（填块/逐出）在 VM 线程；诊断第二线程
    // 的语句解码走 materializeLock，块位表本体是 AtomicReferenceArray，逐出与读的竞态
    // 最坏只是「刚读到的引用转头被逐出」（引用本身仍有效）。

    /** 块数上界（0 = 未武装）；由 [armRuntimeNodeBudget] 按 entries 预算折算。 */
    private var runtimeBlockBudget = 0

    /** LRU 时钟（每次 touch 自增；Long 不回绕）。 */
    private var blockClock = 0L

    /** 每块最近访问戳（0 = 该块自武装以来从未被碰过 = 未分配）；按块下标索引。 */
    private var blockStamps = LongArray(0)

    /** 自武装以来已分配（有戳）的块数。 */
    private var liveBlocks = 0

    /** 运行期块逐出次数（诊断读数；装载趟不计）。 */
    var runtimeNodeEvictions: Int = 0
        private set

    /** 当前已分配（有背衬数组）的块数（census 取数面；O(块位表) 扫描，恒廉价）。 */
    fun cachedNodeBlocks(): Int = nodes.allocatedBlocks()

    /**
     * 诊断 / A-B 专用：切串表短串备忘上界（见 [StreamStringTable.shortMemoLimitForDiag]）。
     * 缺省不调用 ⇒ 生产口径一字不变。
     */
    internal fun setRuntimeShortMemoLimitForDiag(limit: Int) {
        strings.shortMemoLimitForDiag = limit
    }

    /** 诊断 / A-B 专用：切直接映射短串缓存槽数（见 [StreamStringTable.shortMemoDirectSlotsForDiag]）。 */
    internal fun setRuntimeShortMemoDirectSlotsForDiag(slots: Int) {
        strings.shortMemoDirectSlotsForDiag = slots
    }

    /** 诊断 / A-B 专用：物化时跳过源码行解码（见 [skipRawForDiag]）。 */
    internal fun setRuntimeSkipRawForDiag(skip: Boolean) {
        skipRawForDiag = skip
    }

    /** PERF-RAW-LAZY 探针开关，缺省 false（原样解码 `raw`）。 */
    private var skipRawForDiag = false

    /** 装载收尾武装（`armRuntimeBudgets` 接线）；对未武装实例零影响。 */
    fun armRuntimeNodeBudget(maxEntries: Int) {
        val budgetBlocks = ((maxEntries + BlockRefs.BLOCK - 1) / BlockRefs.BLOCK).coerceAtLeast(2)
        runtimeBlockBudget = budgetBlocks
        blockStamps = LongArray(nodes.blockCount)
        blockClock = 0L
        liveBlocks = 0
    }

    /** 摸一块（读路径与填块路径都要调）：刷新访问戳。未武装（戳表未分配）零成本直返。 */
    private fun touchBlock(bi: Int) {
        if (blockStamps.isEmpty()) return
        blockStamps[bi] = ++blockClock
    }

    /** 填块路径：新分配的块计入 [liveBlocks]，超预算就逐出最冷块（升序构建窗口内推迟）。 */
    private fun touchBlockOnFill(bi: Int) {
        if (blockStamps.isEmpty()) return
        if (blockStamps[bi] == 0L) liveBlocks++
        touchBlock(bi)
        // ascendingBuild 窗口的不变式是「被引用的子节点此刻必已就位」——窗口内逐出会把
        // 本轮刚建好的块清掉，收尾的 nodes[index] 与后续 child 读取会撞「尚未构建」。
        // 稠密前缀构建是罕见退路，超额允许暂时越过预算，构建收尾后由后续填块正常逐出。
        if (!ascendingBuild && liveBlocks > runtimeBlockBudget) evictColdest()
    }

    /** 逐出最冷块（戳最小者）；每次填块至多调一次，扫描 O(块数)。 */
    private fun evictColdest() {
        // 稠密前缀区（0..prefixBuiltThrough）不逐出：ascendingBuild 的不变式是
        // 「≤ 游标的节点必已就位」，逐出游标以下的块会让后续稠密构建引用低址节点时
        // 撞「尚未构建」。游标只由罕见的深表达式退路推进，生产语料恒 -1，保护区近似空。
        val protectedThrough = if (prefixBuiltThrough < 0) -1 else prefixBuiltThrough / BlockRefs.BLOCK
        var coldest = -1
        var coldestStamp = Long.MAX_VALUE
        for (i in blockStamps.indices) {
            if (i <= protectedThrough) continue
            val s = blockStamps[i]
            if (s != 0L && s < coldestStamp) {
                coldestStamp = s
                coldest = i
            }
        }
        if (coldest >= 0) {
            nodes.clearBlock(coldest)
            blockStamps[coldest] = 0L
            liveBlocks--
            runtimeNodeEvictions++
        }
    }

    /**
     * 堆压回收：把本表所有已分配的节点块整块清掉（稠密前缀保护区与升序构建窗口内不动），
     * 返回清掉的块数。
     *
     * 三条不变式与 [evictColdest] 逐字同源：戳清零（「有戳 ⟺ 已分配」）、[liveBlocks] 递减、
     * [runtimeNodeEvictions] 累计。清掉的块之后按需重放重建（[lazyEnsure] 走同一条记录字节），
     * 因此解出的结点逐字段相同 —— 与 LRU 逐出的语义后果完全一致，只是触发源换成了堆水位。
     *
     * 升序构建窗口内直返 0：那一窗口的不变式是「≤ 游标的结点必已就位」，整块还回去会把
     * 本轮刚建好的块清空（同 [touchBlockOnFill] 的禁区）。
     */
    fun dropCachedNodes(): Int {
        if (blockStamps.isEmpty() || ascendingBuild) return 0
        val protectedThrough = if (prefixBuiltThrough < 0) -1 else prefixBuiltThrough / BlockRefs.BLOCK
        var cleared = 0
        for (i in blockStamps.indices) {
            if (i > protectedThrough && blockStamps[i] != 0L) {
                nodes.clearBlock(i)
                blockStamps[i] = 0L
                liveBlocks--
                cleared++
            }
        }
        runtimeNodeEvictions += cleared
        return cleared
    }

    /** 当前已分配（有戳）的节点块数（部分回收取配额用；O(块位表)，与 census 同口径）。 */
    fun liveNodeBlocks(): Int = liveBlocks

    /**
     * 部分回收：只清最冷的 [limit] 块（升序构建窗口与稠密前缀保护区不动），返回清掉的块数。
     *
     * 与 [dropCachedNodes] 的差别只有量：戳清零、[liveBlocks] 递减、[runtimeNodeEvictions]
     * 累计三条同口径，清掉的块之后按需重放重建、解出的结点逐字段相同。
     *
     * 页中回收用它替代整表还（node 表没有「本窗口摸过」的位表，这里只按戳选最冷 ——
     * 语句条目表那一侧才有二次机会位可跳过最近用过的块）。
     */
    fun dropColdestNodeBlocks(limit: Int): Int {
        if (blockStamps.isEmpty() || ascendingBuild || limit <= 0) return 0
        val protectedThrough = if (prefixBuiltThrough < 0) -1 else prefixBuiltThrough / BlockRefs.BLOCK
        var cleared = 0
        var exhausted = false
        while (!exhausted && cleared < limit) {
            var coldest = -1
            var coldestStamp = Long.MAX_VALUE
            for (i in blockStamps.indices) {
                val s = blockStamps[i]
                if (i > protectedThrough && s != 0L && s < coldestStamp) {
                    coldestStamp = s
                    coldest = i
                }
            }
            if (coldest < 0) {
                exhausted = true
            } else {
                nodes.clearBlock(coldest)
                blockStamps[coldest] = 0L
                liveBlocks--
                cleared++
            }
        }
        runtimeNodeEvictions += cleared
        return cleared
    }

    // ---- 惰性节点重建（M10-MEM）----------------------------------------------------
    //
    // 索引趟解完语句记录后会把 [nodes] 整表清空（那些 Expr 已经没有任何语句引用了），
    // 之后每条按需解码的语句**只补它自己引用到的那些节点**：节点表有「子下标 < 父下标」的
    // 后序性质，所以补一个节点 = 从它自己的起始偏移重放那一条节点记录，子节点还没建就递归补
    // （递归方向恒为下标递减 ⇒ 一定终止）。重建走的是同一个 [readNode]、同一段字节 ⇒
    // 解出的节点与索引趟逐字段相同（同一批 `String` 会重新解码，因为串池备忘此时已关闭，
    // 见 [StreamStringTable.memoize]）。
    //
    // 为什么不是「顺序补到第 k 个」的前缀形态：真机取语句下标是跨文件跳的，一次跳到位
    // 就会把 0..k 整张节点表拖回堆里 —— 2026-10-21 实测取用 1,000 条高下标语句要
    // +138.5 MiB 常驻，等于把惰性化原样吃回去。前缀只留作**递归超深时的退路**
    // （[buildPrefixThrough]）：退路逐字段同样正确，只是会把没引用的节点也建出来。
    private var lazyWin: SectionWindow? = null
    private var lazyFileSize = 0
    private var nodeOffsets: NodeOffsets? = null
    private var ensureDepth = 0
    private var ascendingBuild = false
    /**
     * 稠密前缀游标（M-MEM1）：`0..prefixBuiltThrough` 保证全部非空，[buildPrefixThrough]
     * 从它后面接着扫 —— 装载侧迭代档每条新引用都走升序补链，不省这一段就是 O(N²)。
     * 只在整表被弃掉的两处归零（[enableLazyNodes] / [discardBuiltNodes]）。
     */
    private var prefixBuiltThrough = -1

    /**
     * 装载侧回放的迭代开关（M-MEM1）。
     *
     * 段 3 的惰性档把「节点在装载期整表物化」换成了「回放摸到哪条补哪条」。不可信回落的
     * **逐条扫描**发生在调用线程上，而调用线程的栈尺寸不由 core 决定（合成装置压到 128 KiB；
     * ART 的后台线程也只有默认栈）—— 深表达式链会在 [maxEnsureDepth] 层守卫递归**先于上限**
     * 打穿小栈（CMP-21 同款事故，只是换了线程）。置 true 后 [lazyEnsure] 不在调用栈上递归，
     * 直接走 [buildPrefixThrough] 的升序迭代（稠密前缀游标 ⇒ 整趟仍 O(N)）。
     * 只在回落扫描外围开、扫完即关：侧车抽查的 12 条回放与**运行期**首次取用仍走
     * 「递归 + 退路」的稀疏形态 —— 迭代档会把 0..抽样下标 的整段前缀物化，
     * 那正是本波要省掉的那一坨（2026-10-21 实测前缀形态取 1,000 条高下标语句 +138.5 MiB）。
     *
     * T2-64 波次 C 起多一个使用点：**装载期的「压扁即弃」趟**（`LazyStatementRecords.buildFlatStatements`）
     * 也开它 —— 那一趟同为装载期回放、且要触碰全部语句，用递归会把「守卫深度 × 栈帧」重新
     * 压到调用线程头上（`StreamEnsureDepthTest` 用 128 KiB 小栈钉这条）；它反正要摸完所有结点，
     * 升序补链的代价与稀疏递归相同。
     */
    private var loadReplayIterative = false

    /** 装载侧回放的迭代开关：解码器在 enableLazyNodes 后开、装载收尾关（见字段 KDoc）。 */
    fun setLoadReplayIterative(on: Boolean) {
        loadReplayIterative = on
    }

    /**
     * 开启惰性节点重建：记下本段窗口与**每条节点记录的起始偏移**，并清空已构建的节点表。
     * [offsets] 两条来源：段 2 / 段 3 惰性档由**无分配边界扫描**产出（表本来就是空的，
     * 这句只做登记 + 空清空）；段 3 整池对照档由 [readNodesIndexed] 的同趟顺序读产出，
     * 这句才真正弃掉建好的整表。
     */
    fun enableLazyNodes(
        win: SectionWindow,
        offsets: NodeOffsets,
        fileSize: Int,
    ) {
        check(offsets.size == nodes.size) { "节点偏移表长 ${offsets.size} 与节点表长 ${nodes.size} 不符" }
        nodes.clear()
        resetRuntimeLruState()
        prefixBuiltThrough = -1
        lazyWin = win
        nodeOffsets = offsets
        lazyFileSize = fileSize
    }

    /**
     * 弃掉装载期回放摸进 `nodes[]` 的节点（M-MEM1，惰性档收尾专用）。
     *
     * 扫描趟不建节点，但侧车抽查的 12 条回放与不可信回落的逐条扫描会经 [lazyEnsure] 把被引用
     * 的节点补进表；终态要与改造前「先建全表、[enableLazyNodes] 清空」一致 —— 装载返回后
     * 表是空的，节点等首次取用再重放（登记字段不动，稠密前缀游标同场归零）。
     */
    fun discardBuiltNodes() {
        nodes.clear()
        resetRuntimeLruState()
        prefixBuiltThrough = -1
    }

    /** LRU 记账随整表清空一并归零（戳清零 = 「有戳 ⟺ 已分配」不变式重新成立）。 */
    private fun resetRuntimeLruState() {
        if (blockStamps.isNotEmpty()) blockStamps.fill(0L)
        liveBlocks = 0
    }

    /**
     * 索引趟的节点区：顺序解出每个节点（子节点必已在表里），同时记下每条记录的起始偏移。
     * 与 [readNodes] 的读序、判界、异常逐字相同，多出来的只有一张 `IntArray`。
     *
     * 现在只剩段 3 **整池对照档**走这里（惰性档改无分配边界扫描，见
     * [ErbcStreamDecoder.scanStmtNodeOffsets]）：对照档的记录当场要用建好的节点表。
     */
    fun readNodesIndexed(cur: StreamCursor): IntArray {
        val offsets = IntArray(nodes.size)
        for (i in 0 until nodes.size) {
            offsets[i] = cur.pos
            nodes[i] = readNode(cur, i)
        }
        return offsets
    }

    /**
     * 取第 [index] 个节点：已构建即返回；惰性模式已开就按记录偏移重放那一条节点记录；
     * 两者都没有 ⇒ 抛出与改造前**逐字相同**的「尚未构建」。
     */
    private fun lazyEnsure(index: Int): Expr {
        val offsets = nodeOffsets ?: throw ErbcDecodeException(0, "节点 $index 尚未构建")
        val win = lazyWin ?: throw ErbcDecodeException(0, "节点 $index 尚未构建")
        // 升序退路正在进行时绝不递归：后序性由索引趟校验过，被引用的子节点此时必已就位
        if (ascendingBuild) return nodes[index] ?: throw ErbcDecodeException(0, "节点 $index 尚未构建")
        // 装载侧回放（M-MEM1）：调用线程栈尺寸不由 core 决定，迭代补链、不递归（见字段 KDoc）
        if (loadReplayIterative || ensureDepth >= maxEnsureDepth) return buildPrefixThrough(index)
        ensureDepth++
        try {
            val built = readNode(StreamCursor(win, offsets.get(index), lazyFileSize), index)
            nodes[index] = built
            touchBlockOnFill(index shr BlockRefs.BLOCK_SHIFT)
            return built
        } finally {
            ensureDepth--
        }
    }

    /**
     * 退路：按下标升序把 0..[index] 补齐（不递归 ⇒ 与栈深无关）。
     *
     * 只有「表达式树嵌套超过 [maxEnsureDepth] 层」的产物才会走到这里，
     * 本仓的编译器产生不出这种节点表（节点由 `ExprCanonicalizer` 的后序折叠生成）。
     */
    private fun buildPrefixThrough(index: Int): Expr {
        val offsets = nodeOffsets ?: throw ErbcDecodeException(0, "节点 $index 尚未构建")
        val win = lazyWin ?: throw ErbcDecodeException(0, "节点 $index 尚未构建")
        ascendingBuild = true
        try {
            // 稠密前缀（M-MEM1）：0..prefixBuiltThrough 必已非空，从游标后接着扫。
            for (j in (prefixBuiltThrough + 1).coerceAtLeast(0)..index) {
                if (nodes[j] != null) continue
                nodes[j] = readNode(StreamCursor(win, offsets.get(j), lazyFileSize), j)
                touchBlockOnFill(j shr BlockRefs.BLOCK_SHIFT)
            }
            if (index > prefixBuiltThrough) prefixBuiltThrough = index
        } finally {
            ascendingBuild = false
        }
        return nodes[index] ?: throw ErbcDecodeException(0, "节点 $index 尚未构建")
    }

    fun str(i: Int): String = strings[i]

    fun strOpt(i: Int): String? = if (i == NONE_REF) null else strings[i]

    /**
     * 本记录源用到的串表是否已经整块 pin 住（CMP-19 的释放前提之一）。
     *
     * 段 3 的记录/节点窗口在装载期就整段 pin，真正决定「能不能关通道」的是这张**局部串表**：
     * 它是运行期随机取值的热路径，没 pin 住就还会 `channel.map`。
     */
    fun stringsChannelFree(): Boolean = strings.channelFree

    /**
     * 把本记录源那张局部串池的**偏移表**改接到 [win] 的整段 pin 上（MEM7 刀 C）。
     *
     * 段 3 的串池偏移表（1,680,720 项 = 6.4 MiB）与记录区在同一段里，而整段 pin 是解码器
     * 在本源建好之后才铺的 ⇒ 只能事后接一次。接不上（pin 覆盖不到）就保持堆上数组，
     * 取值路径逐字不变。
     */
    fun mapStringOffsetsFrom(win: SectionWindow): Boolean = strings.useMappedOffsets(win)

    fun nodeAt(index: Int): Expr {
        if (index < 0 || index >= nodes.size) {
            throw ErbcDecodeException(0, "表达式根下标越界: $index（节点表长 ${nodes.size}）")
        }
        val cached = nodes[index]
        // 已物化的读取刷新访问戳（热点 `_EVAL_INT` 池根的块因此幸存，不被 LRU 逐出）；
        // 未物化走 lazyEnsure（填块路径自带戳与逐出）。戳只在已分配块上更新，
        // 空块不碰戳，保持「有戳 ⟺ 已分配」的不变式。
        if (cached != null) {
            touchBlock(index shr BlockRefs.BLOCK_SHIFT)
            return cached
        }
        return lazyEnsure(index)
    }

    /**
     * 取子节点。
     *
     * [self] >= 0 表示「节点表内部引用」，除越界外还要检查后序性（引用必须早于自身）；
     * [self] < 0 表示「记录作用域」——此时节点表已整体构建完毕，任何已构建节点都可引用。
     *
     * 惰性模式下「尚未构建」不再报错而是把前缀补上（[lazyEnsure]）；判界与后序性检查
     * 一条不动，所以畸形产物抛的还是同一句话。
     */
    private fun child(
        self: Int,
        index: Int,
    ): Expr {
        if (index < 0 || index >= nodes.size) {
            throw ErbcDecodeException(0, "节点下标越界: $index（表长 ${nodes.size}）")
        }
        if (self >= 0 && index >= self) {
            throw ErbcDecodeException(0, "节点 $self 引用了不合法的后继下标 $index（节点表要求 引用下标 < 自身下标）")
        }
        return nodes[index] ?: lazyEnsure(index)
    }

    private fun childOpt(
        self: Int,
        index: Int,
    ): Expr? = if (index == NONE_REF) null else child(self, index)

    private fun varRef(
        self: Int,
        index: Int,
    ): VarRef {
        val e = child(self, index)
        return e as? VarRef
            ?: throw ErbcDecodeException(0, "节点 $index 应为 VarRef，实为 ${e.typeSimpleName()}")
    }

    private fun varRefOpt(
        self: Int,
        index: Int,
    ): VarRef? = if (index == NONE_REF) null else varRef(self, index)

    // ------------------------------------------------------------------
    // 节点表
    // ------------------------------------------------------------------

    fun readNodes(cur: StreamCursor) {
        for (i in 0 until nodes.size) nodes[i] = readNode(cur, i)
    }

    /**
     * 索引趟（M10-MEM）：按**顺序**把 [recordCount] 条语句记录逐条解出来、当场丢弃，
     * 只留下每条记录的起始绝对偏移。
     *
     * 这不是「另一套解码」——读序、判界、抛出的异常类型与消息与改造前的
     * `repeat(stmtCount) { arena.readStatement(cur) }` 逐字相同（同一个 [readStatement]、
     * 同一个游标、同一个窗口），唯一的区别是结果不进池。所以：
     * - 畸形产物仍然在**装载期**、在**同一个字节位置**上抛出；
     * - 记录条数与段头声明不符（截断）时，越界判定仍然由 [StreamCursor.need] 给出同一句话；
     * - 语句对象解完即弃 ⇒ 索引趟的堆峰值只到「节点表 + 一条记录的参数树」，
     *   而不是全池的 62.6 MiB 外壳 + 199.6 MiB 子树 + 131.0 MiB 原文（perf-report §2b）。
     *
     * [blockMark] 每完成 1/8 条带调一次（参数 = 已完成条数、总条数），供装载分段 mark 用。
     */
    fun buildRecordOffsets(
        cur: StreamCursor,
        recordCount: Int,
        blockMark: (index: Int, done: Int, total: Int) -> Unit = { _, _, _ -> },
    ): IntArray {
        val offsets = IntArray(recordCount)
        var nextBlock = 1
        for (i in 0 until recordCount) {
            offsets[i] = cur.pos
            readStatement(cur)
            if (nextBlock <= BLOCK_MARKS && i >= (recordCount.toLong() * nextBlock / BLOCK_MARKS).toInt()) {
                blockMark(nextBlock, i + 1, recordCount)
                nextBlock++
            }
        }
        // 尾块补齐：条带整除时最后一个 1/8 会落在循环外，装载最后一段的峰值就没归属了
        if (recordCount > 0 && nextBlock <= BLOCK_MARKS) blockMark(nextBlock, recordCount, recordCount)
        return offsets
    }

    private fun readNode(
        cur: StreamCursor,
        self: Int,
    ): Expr {
        val tag = cur.u8()
        val e: Expr = when (tag) {
            ExprTag.INT_LITERAL -> IntLiteral(cur.i64(), cur.i32(), cur.i32())
            ExprTag.STR_LITERAL -> StrLiteral(str(cur.u32()), cur.i32(), cur.i32())
            ExprTag.FLOAT_LITERAL -> FloatLiteral(cur.f64(), cur.i32(), cur.i32())
            ExprTag.NULL_TERM -> NullTerm(cur.bool(), cur.i32(), cur.i32())
            ExprTag.VAR_REF -> {
                val name = str(cur.u32())
                val subKey = strOpt(cur.u32())
                val type = operandType(cur.u8())
                val flags = cur.u8()
                val indices = readChildList(cur, self)
                VarRef(
                    name = name,
                    indices = indices,
                    isNoArg = (flags and 1) != 0,
                    operandType = type,
                    isConst = (flags and 2) != 0,
                    subKey = subKey,
                    line = cur.i32(),
                    col = cur.i32(),
                )
            }

            ExprTag.KEYWORD_INDEX_ARG -> KeywordIndexArg(
                child(self, cur.u32()),
                str(cur.u32()),
                cur.i32(),
                cur.i32(),
                cur.i32(),
            )

            ExprTag.FUNC_CALL -> {
                val name = str(cur.u32())
                val type = operandType(cur.u8())
                val args = readChildOptList(cur, self)
                FuncCall(name, args, type, cur.i32(), cur.i32())
            }

            ExprTag.UNARY -> Unary(operatorName(cur.u32()), child(self, cur.u32()), cur.i32(), cur.i32())
            ExprTag.UNARY_AFTER -> UnaryAfter(operatorName(cur.u32()), child(self, cur.u32()), cur.i32(), cur.i32())
            ExprTag.BINARY -> {
                val op = operatorName(cur.u32())
                val left = child(self, cur.u32())
                val right = child(self, cur.u32())
                val type = operandType(cur.u8())
                Binary(op, left, right, type, cur.i32(), cur.i32())
            }

            ExprTag.TERNARY -> {
                val cond = child(self, cur.u32())
                val ifTrue = child(self, cur.u32())
                val ifFalse = child(self, cur.u32())
                val type = operandType(cur.u8())
                Ternary(cond, ifTrue, ifFalse, type, cur.i32(), cur.i32())
            }

            ExprTag.FORM_STRING -> {
                // TEXT 部件最少 5 字节（u8 标签 + u32 串下标）。
                val n = cur.count("FormStringTerm 部件数", 5)
                val parts = ArrayList<FormPart>(n)
                repeat(n) {
                    when (val partTag = cur.u8()) {
                        ErbcFormat.FormPartTag.TEXT -> parts.add(FormPart.Text(str(cur.u32())))
                        ErbcFormat.FormPartTag.EMBEDDED -> {
                            val ast = child(self, cur.u32())
                            parts.add(FormPart.Embedded(ast, readConversion(cur, self)))
                        }

                        else -> throw ErbcDecodeException(cur.pos - 1, "未知 FormPart 标签: $partTag")
                    }
                }
                FormStringTerm(parts, cur.i32(), cur.i32())
            }

            else -> throw ErbcDecodeException(cur.pos - 1, "未知表达式节点标签: $tag")
        }
        return e
    }

    private fun readConversion(
        cur: StreamCursor,
        self: Int,
    ): FormConversion {
        val tag = cur.u8()
        return when (tag) {
            ErbcFormat.FormConversionTag.CURLY -> FormConversion.Curly(childOpt(self, cur.u32()), cur.bool())
            ErbcFormat.FormConversionTag.PERCENT -> FormConversion.Percent(childOpt(self, cur.u32()), cur.bool())
            ErbcFormat.FormConversionTag.YEN_AT -> FormConversion.YenAt(child(self, cur.u32()), child(self, cur.u32()))
            else -> throw ErbcDecodeException(cur.pos - 1, "未知 FormConversion 标签: $tag")
        }
    }

    private fun readChildList(
        cur: StreamCursor,
        self: Int,
    ): List<Expr> {
        val n = cur.count("表达式下标表", 4)
        // 0 项复用全局空表单例：每条空 List 是 24 B，语句段 83 万节点上全是白花；
        // `List` 的读者（Vm / 语义层 / ErbcWriter）只读不写，空表语义与 ArrayList(0) 等价。
        if (n == 0) return emptyList()
        return ArrayList<Expr>(n).apply { repeat(n) { add(child(self, cur.u32())) } }
    }

    private fun readChildOptList(
        cur: StreamCursor,
        self: Int,
    ): List<Expr?> {
        val n = cur.count("表达式下标表", 4)
        if (n == 0) return emptyList()
        return ArrayList<Expr?>(n).apply { repeat(n) { add(childOpt(self, cur.u32())) } }
    }

    private fun operandType(wire: Int): OperandType = when (wire) {
        WireEnum.OPERAND_INT -> OperandType.INT
        WireEnum.OPERAND_STR -> OperandType.STR
        WireEnum.OPERAND_FLOAT -> OperandType.FLOAT
        else -> throw ErbcDecodeException(0, "未知 OperandType 线值: $wire")
    }

    private fun operatorName(index: Int): OperatorCode {
        val name = strings[index]
        return OPERATOR_CODES[name] ?: throw ErbcDecodeException(0, "未知 OperatorCode 名: $name")
    }

    private fun sortOrder(wire: Int): SortOrder = when (wire) {
        WireEnum.SORT_UNDEF -> SortOrder.UNDEF
        WireEnum.SORT_ASCENDING -> SortOrder.ASCENDING
        WireEnum.SORT_DESCENDING -> SortOrder.DESENDING
        else -> throw ErbcDecodeException(0, "未知 SortOrder 线值: $wire")
    }

    private fun argValueType(wire: Int): ArgValueType? = when (wire) {
        WireEnum.TYPE_NULL -> null
        WireEnum.TYPE_INT -> ArgValueType.INT
        WireEnum.TYPE_STR -> ArgValueType.STR
        WireEnum.TYPE_VOID -> ArgValueType.VOID
        else -> throw ErbcDecodeException(0, "未知 ArgValueType 线值: $wire")
    }

    // ------------------------------------------------------------------
    // 参数
    // ------------------------------------------------------------------

    /** 真实参数记录（`NONE` 标签只允许出现在 args 由类推导的三处，由 [derivedArgument] 把关）。 */
    fun argument(cur: StreamCursor): Argument {
        val tag = cur.u8()
        if (tag == ArgTag.NONE) throw ErbcDecodeException(cur.pos - 1, "该语句必须带参数记录，但读到 ArgTag.NONE")
        return readArgument(cur, tag)
    }

    /** args 由类推导的三类（`FuncLabelStmt`/`GotoLabelStmt`/`SharpStmt`）：必须且只能读到 NONE。 */
    fun derivedArgument(cur: StreamCursor) {
        val tag = cur.u8()
        if (tag != ArgTag.NONE) throw ErbcDecodeException(cur.pos - 1, "该语句的 args 由类推导，不该出现参数记录(tag=$tag)")
    }

    private fun readArgument(
        cur: StreamCursor,
        tag: Int,
    ): Argument {
        val header = cur.u8()
        if ((header and 0xFC) != 0) throw ErbcDecodeException(cur.pos - 1, "参数头含未定义位: 0x${header.toString(16)}")
        val constStr = if ((header and 2) != 0) str(cur.u32()) else ""
        val constInt = if ((header and 2) != 0) cur.i64() else 0L
        val a: Argument = when (tag) {
            ArgTag.VOID -> VoidArgument()
            ArgTag.EXPRESSION -> ExpressionArgument(childOpt(-1, cur.u32()))
            ArgTag.EXPRESSION_ARRAY -> ExpressionArrayArgument(readChildOptList(cur, -1))
            ArgTag.EXPRESSIONS -> {
                val n = cur.count("ExpressionsArgument 项数", 5)
                val types = ArrayList<ArgValueType?>(n)
                val terms = ArrayList<Expr?>(n)
                repeat(n) {
                    types.add(argValueType(cur.u8()))
                    terms.add(childOpt(-1, cur.u32()))
                }
                ExpressionsArgument(types, terms)
            }

            ArgTag.INT_ASIGN -> IntAsignArgument(str(cur.u32()), intArray(cur), childOpt(-1, cur.u32()))
            ArgTag.STR_ASIGN -> StrAsignArgument(str(cur.u32()), intArray(cur), strOpt(cur.u32()))
            ArgTag.BIT -> BitArgument(varRef(-1, cur.u32()), readChildList(cur, -1))
            ArgTag.CASE -> CaseArgument(readCaseList(cur))
            ArgTag.METHOD -> MethodArgument(childOpt(-1, cur.u32()))
            ArgTag.PRINT_DATA -> PrintDataArgument(varRefOpt(-1, cur.u32()))
            ArgTag.REF -> RefArgument(str(cur.u32()), strOpt(cur.u32()), childOpt(-1, cur.u32()), cur.bool())
            ArgTag.STR_DATA -> StrDataArgument(varRefOpt(-1, cur.u32()))
            ArgTag.SP_ARRAY_CONTROL -> SpArrayControlArgument(
                varRef(-1, cur.u32()),
                childOpt(-1, cur.u32()),
                childOpt(-1, cur.u32()),
            )

            ArgTag.SP_ARRAY_SHIFT -> SpArrayShiftArgument(
                varRef(-1, cur.u32()),
                childOpt(-1, cur.u32()),
                childOpt(-1, cur.u32()),
                childOpt(-1, cur.u32()),
                childOpt(-1, cur.u32()),
            )

            ArgTag.SP_ARRAY_SORT -> SpArraySortArgument(
                varRef(-1, cur.u32()),
                sortOrder(cur.u8()),
                childOpt(-1, cur.u32()),
                childOpt(-1, cur.u32()),
            )

            ArgTag.SP_BAR -> SpBarArgument(childOpt(-1, cur.u32()), childOpt(-1, cur.u32()), childOpt(-1, cur.u32()))
            ArgTag.SP_BUTTON -> SpButtonArgument(childOpt(-1, cur.u32()), childOpt(-1, cur.u32()))
            ArgTag.SP_CVAR_SET -> SpCVarSetArgument(
                varRef(-1, cur.u32()),
                childOpt(-1, cur.u32()),
                childOpt(-1, cur.u32()),
                childOpt(-1, cur.u32()),
                childOpt(-1, cur.u32()),
            )

            ArgTag.SP_CALL -> SpCallArgument(childOpt(-1, cur.u32()), readChildOptList(cur, -1), readChildOptList(cur, -1))
            ArgTag.SP_CALLF -> SpCallFArgument(childOpt(-1, cur.u32()), readChildOptList(cur, -1), readChildOptList(cur, -1))
            ArgTag.SP_CALL_SHARP -> SpCallSharpArgument(
                childOpt(-1, cur.u32()),
                readChildOptList(cur, -1),
                readChildOptList(cur, -1),
            )

            ArgTag.SP_COLOR -> {
                val r = childOpt(-1, cur.u32())
                val g = childOpt(-1, cur.u32())
                val b = childOpt(-1, cur.u32())
                val rgb = childOpt(-1, cur.u32())
                if (rgb != null) SpColorArgument(rgb) else SpColorArgument(r, g, b)
            }

            ArgTag.SP_COPY_ARRAY -> SpCopyArrayArgument(childOpt(-1, cur.u32()), childOpt(-1, cur.u32()))
            ArgTag.SP_DT_COLUMN_OPTIONS -> {
                val dt = childOpt(-1, cur.u32())
                val column = childOpt(-1, cur.u32())
                val optionCount = cur.count("DTOption 数", 4)
                // minBytesPerItem = 4（CMP-22）：线上每项只有 1 B（u8），但紧跟的分配是
                // `ArrayList<DTOption>(optionCount)`，每个槽是一个 4 B 引用 —— 只按 1 B/项
                // 判界时，畸形计数能把预留放大到剩余字节的 4 倍（全量产物 ≈1.3 GB），
                // 抛 OutOfMemoryError ⇒ 失败屏误报「堆不足」。4 B/项 与分配槽宽同式，
                // 在分配之前就把撒谎计数拒成 ErbcDecodeException（CORRUPT_ARTIFACT）。
                val options = ArrayList<SpDtColumnOptions.DTOption>(optionCount)
                repeat(optionCount) {
                    val wire = cur.u8()
                    options.add(
                        when (wire) {
                            WireEnum.DT_DEFAULT -> SpDtColumnOptions.DTOption.DEFAULT
                            else -> throw ErbcDecodeException(cur.pos - 1, "未知 DTOption 线值: $wire")
                        },
                    )
                }
                SpDtColumnOptions(dt, column, options, readChildOptList(cur, -1))
            }

            ArgTag.SP_FOR_NEXT -> SpForNextArgument(
                varRef(-1, cur.u32()),
                childOpt(-1, cur.u32()),
                childOpt(-1, cur.u32()),
                childOpt(-1, cur.u32()),
            )

            ArgTag.SP_GET_INT -> SpGetIntArgument(varRef(-1, cur.u32()))
            ArgTag.SP_HTML_PRINT -> SpHtmlPrint(childOpt(-1, cur.u32()), childOpt(-1, cur.u32()))
            ArgTag.SP_HTML_SPLIT -> SpHtmlSplitArgument(childOpt(-1, cur.u32()), str(cur.u32()), varRefOpt(-1, cur.u32()))
            ArgTag.SP_INPUTS -> SpInputsArgument(childOpt(-1, cur.u32()), childOpt(-1, cur.u32()), childOpt(-1, cur.u32()))
            ArgTag.SP_POWER -> SpPowerArgument(varRef(-1, cur.u32()), childOpt(-1, cur.u32()), childOpt(-1, cur.u32()))
            ArgTag.SP_PRINT_IMG -> SpPrintImgArgument(
                childOpt(-1, cur.u32()),
                childOpt(-1, cur.u32()),
                childOpt(-1, cur.u32()),
                mixedListOpt(cur),
            )

            ArgTag.SP_PRINT_SHAPE -> SpPrintShapeArgument(mixedList(cur))
            ArgTag.SP_PRINT_V -> SpPrintVArgument(readChildList(cur, -1))
            ArgTag.SP_SAVE_DATA -> SpSaveDataArgument(childOpt(-1, cur.u32()), childOpt(-1, cur.u32()))
            ArgTag.SP_SAVE_VAR -> SpSaveVarArgument(childOpt(-1, cur.u32()), childOpt(-1, cur.u32()), stringList(cur))
            ArgTag.SP_SET -> {
                val dest = varRef(-1, cur.u32())
                val term = childOpt(-1, cur.u32())
                val add = cur.bool()
                SpSetArgument(dest, term).apply { addConst = add }
            }

            ArgTag.SP_SET_ARRAY -> {
                val dest = varRef(-1, cur.u32())
                val terms = readChildOptList(cur, -1)
                val ci = longListOpt(cur)
                val cs = stringListOpt(cur)
                SpSetArrayArgument(dest, terms, ci, cs)
            }

            ArgTag.SP_SORTCHARA -> SpSortcharaArgument(varRef(-1, cur.u32()), sortOrder(cur.u8()))
            ArgTag.SP_SPLIT -> SpSplitArgument(
                childOpt(-1, cur.u32()),
                childOpt(-1, cur.u32()),
                str(cur.u32()),
                varRefOpt(-1, cur.u32()),
            )

            ArgTag.SP_SWAP_CHARA -> SpSwapCharaArgument(childOpt(-1, cur.u32()), childOpt(-1, cur.u32()))
            ArgTag.SP_SWAP_VAR -> SpSwapVarArgument(varRef(-1, cur.u32()), varRef(-1, cur.u32()))
            ArgTag.SP_TINPUTS -> SpTInputsArgument(
                childOpt(-1, cur.u32()),
                childOpt(-1, cur.u32()),
                childOpt(-1, cur.u32()),
                childOpt(-1, cur.u32()),
                childOpt(-1, cur.u32()),
                childOpt(-1, cur.u32()),
            )

            ArgTag.SP_TIMES -> SpTimesArgument(varRef(-1, cur.u32()), cur.f64())
            ArgTag.SP_VAR_SET -> SpVarSetArgument(
                varRef(-1, cur.u32()),
                childOpt(-1, cur.u32()),
                childOpt(-1, cur.u32()),
                childOpt(-1, cur.u32()),
            )

            ArgTag.SP_VARSIZE -> SpVarsizeArgument(str(cur.u32()))
            ArgTag.STR_DOUBLE -> StrDoubleArgument(childOpt(-1, cur.u32()), cur.f64())
            ArgTag.HTML_PRINT_LINE_END -> HtmlPrintArgument(childOpt(-1, cur.u32()), childOpt(-1, cur.u32()))
            else -> throw ErbcDecodeException(cur.pos - 2, "未知参数标签: $tag")
        }
        if ((header and 1) != 0) a.isConst = true
        a.constStr = constStr
        a.constInt = constInt
        return a
    }

    private fun readCaseList(cur: StreamCursor): List<CaseExpression> {
        val n = cur.count("CASE 分支数", 13)
        return ArrayList<CaseExpression>(n).apply {
            repeat(n) {
                val typeWire = cur.u8()
                val type = when (typeWire) {
                    WireEnum.CASE_NORMAL -> CaseExpression.CaseType.NORMAL
                    WireEnum.CASE_TO -> CaseExpression.CaseType.TO
                    WireEnum.CASE_IS -> CaseExpression.CaseType.IS
                    else -> throw ErbcDecodeException(cur.pos - 1, "未知 CaseType 线值: $typeWire")
                }
                val left = childOpt(-1, cur.u32())
                val right = childOpt(-1, cur.u32())
                add(CaseExpression(type, left, right, operatorName(cur.u32())))
            }
        }
    }

    private fun mixedList(cur: StreamCursor): List<MixedIntegerExprTerm> {
        val n = cur.count("px 参数表", 5)
        return ArrayList<MixedIntegerExprTerm>(n).apply {
            repeat(n) { add(MixedIntegerExprTerm(childOpt(-1, cur.u32()), cur.bool())) }
        }
    }

    private fun mixedListOpt(cur: StreamCursor): List<MixedIntegerExprTerm>? {
        val n = cur.u32()
        if (n == NONE_REF) return null
        if (n < 0 || n.toLong() * 5L > cur.remaining) {
            throw ErbcDecodeException(cur.pos - 4, "px 参数表长度 $n 至少需要 ${n.toLong() * 5L} 字节（剩余 ${cur.remaining}）")
        }
        val out = ArrayList<MixedIntegerExprTerm>(n)
        repeat(n) { out.add(MixedIntegerExprTerm(childOpt(-1, cur.u32()), cur.bool())) }
        return out
    }

    private fun intArray(cur: StreamCursor): IntArray {
        val n = cur.count("维度表", 4)
        return IntArray(n) { cur.i32() }
    }

    private fun stringList(cur: StreamCursor): List<String> {
        val n = cur.count("字符串表", 4)
        return ArrayList<String>(n).apply { repeat(n) { add(str(cur.u32())) } }
    }

    private fun stringListOpt(cur: StreamCursor): Array<String>? {
        val n = cur.u32()
        if (n == NONE_REF) return null
        // 与 ErbcFormat.kt 的 count() 同口径：先按「每项 4 字节」卡上界再分配，
        // 否则畸形产物里一个 0x7FFFFFFE 的计数就能让 Array(n) 抛 OutOfMemoryError ——
        // 那是 Error 不是 RuntimeException，越过 ProgramLoader.kt:100 的收口（:67-68 的承诺）。
        if (n < 0 || n.toLong() * 4L > cur.remaining) {
            throw ErbcDecodeException(cur.pos - 4, "常量字符串列表长度 $n 至少需要 ${n.toLong() * 4L} 字节（剩余 ${cur.remaining}）")
        }
        return Array(n) { str(cur.u32()) }
    }

    private fun longListOpt(cur: StreamCursor): LongArray? {
        val n = cur.u32()
        if (n == NONE_REF) return null
        // 同上：计数字段先按每项 8 字节卡上界，再进 LongArray(n)。
        if (n < 0 || n.toLong() * 8L > cur.remaining) {
            throw ErbcDecodeException(cur.pos - 4, "常量整数列表长度 $n 至少需要 ${n.toLong() * 8L} 字节（剩余 ${cur.remaining}）")
        }
        return LongArray(n) { cur.i64() }
    }

    // ------------------------------------------------------------------
    // 语句
    // ------------------------------------------------------------------

    fun readStatement(cur: StreamCursor): Statement {
        val tag = cur.u8()
        val line = cur.i32()
        // PERF-RAW-LAZY 探针开关：`raw` 是整行源码（长串，短路备忘覆盖不到），只在报错面被读。
        // 跳过解码时游标必须照常前进，否则后面所有字段错位。
        val raw = if (skipRawForDiag) {
            cur.u32()
            ""
        } else {
            str(cur.u32())
        }
        val codeName = str(cur.u32())
        val code = functionCode(codeName)
        val s: Statement = when (tag) {
            StmtTag.PRINT -> PrintStmt(readPrintSpec(cur, code), argument(cur), line, raw)
            StmtTag.ASSIGN -> AssignStmt(
                dest = varRef(-1, cur.u32()),
                op = operatorName(cur.u32()),
                args = argument(cur),
                line = line,
                raw = raw,
            )

            StmtTag.JUMP -> JumpStmt(code, strOpt(cur.u32()), argument(cur), line, raw)
            StmtTag.CALL -> CallStmt(code, strOpt(cur.u32()), argument(cur), line, raw)
            StmtTag.CALL_F -> CallFStmt(functionName = strOpt(cur.u32()), args = argument(cur), line = line, raw = raw, code = code)
            StmtTag.CALL_SHARP -> CallSharpStmt(argument(cur), line, raw)
            StmtTag.METHOD -> MethodStmt(str(cur.u32()), argument(cur), line, raw)
            StmtTag.IF -> {
                // 读序必须与写序逐字一致：condition、single、然后才是参数记录
                val condition = child(-1, cur.u32())
                val single = cur.bool()
                IfStmt(condition, argument(cur), line, raw, single)
            }
            StmtTag.ELSE_IF -> ElseIfStmt(child(-1, cur.u32()), argument(cur), line, raw)
            StmtTag.ELSE -> ElseStmt(argument(cur), line, raw)
            StmtTag.END_IF -> EndIfStmt(argument(cur), line, raw)
            StmtTag.SELECT_CASE -> SelectCaseStmt(child(-1, cur.u32()), argument(cur), line, raw)
            StmtTag.CASE -> CaseStmt(readCaseList(cur), argument(cur), line, raw)
            StmtTag.CASE_ELSE -> CaseElseStmt(argument(cur), line, raw)
            StmtTag.END_SELECT -> EndSelectStmt(argument(cur), line, raw)
            StmtTag.WHILE -> WhileStmt(child(-1, cur.u32()), argument(cur), line, raw)
            StmtTag.WEND -> WendStmt(argument(cur), line, raw)
            StmtTag.DO -> DoStmt(argument(cur), line, raw)
            StmtTag.LOOP -> LoopStmt(childOpt(-1, cur.u32()), argument(cur), line, raw)
            StmtTag.CATCH -> CatchStmt(argument(cur), line, raw)
            StmtTag.END_CATCH -> EndCatchStmt(argument(cur), line, raw)
            StmtTag.RETURN -> ReturnStmt(readChildOptList(cur, -1), argument(cur), line, raw)
            StmtTag.RETURN_F -> ReturnFStmt(value = childOpt(-1, cur.u32()), args = argument(cur), line = line, raw = raw, code = code)
            StmtTag.FUNC_LABEL -> {
                val name = str(cur.u32())
                val params = stringList(cur)
                derivedArgument(cur)
                FuncLabelStmt(name, params, line, raw)
            }

            StmtTag.GOTO_LABEL -> {
                val name = str(cur.u32())
                derivedArgument(cur)
                GotoLabelStmt(name, line, raw)
            }

            StmtTag.SHARP -> {
                val keyword = str(cur.u32())
                val values = longList(cur)
                val name = strOpt(cur.u32())
                val isString = cur.bool()
                derivedArgument(cur)
                SharpStmt(keyword = keyword, values = values, name = name, isString = isString, line = line, raw = raw)
            }

            StmtTag.DATA -> DataStmt(code, str(cur.u32()), argument(cur), line, raw)
            StmtTag.PRINT_DATA -> PrintDataStmt(code, argument(cur), line, raw)
            StmtTag.VAR_DECL -> VarDeclStmt(code, argument(cur), line, raw)
            StmtTag.FOR -> ForStmt(code, argument(cur), line, raw)
            StmtTag.NEXT -> NextStmt(argument(cur), line, raw, code)
            StmtTag.REPEAT -> RepeatStmt(argument(cur), line, raw)
            StmtTag.REND -> RendStmt(argument(cur), line, raw)
            StmtTag.DATA_LIST -> DataListStmt(code, argument(cur), line, raw)
            StmtTag.END_BLOCK -> EndBlockStmt(code, argument(cur), line, raw)
            StmtTag.FLOW -> FlowStmt(code, argument(cur), line, raw)
            StmtTag.INSTRUCTION -> InstructionStmt(code, argument(cur), line, raw)
            else -> throw ErbcDecodeException(cur.pos - 1, "未知语句类标签: $tag")
        }
        // 类表与语句身份的一致性校验（派生 code 的类靠这一步兜住）。
        // 引用比较与 `s.code.name != codeName` 等价：枚举是单例，同名必同实例 —— 省掉每条语句
        // 一次字符串比较（`functionCode` 已给出 `code`，这里是同一实例的快路径）。
        if (s.code !== code) {
            throw ErbcDecodeException(0, "语句 ${s.typeSimpleName()} 的 code(${s.code.name}) 与记录里的 $codeName 不符")
        }
        if (s.raw != raw) {
            throw ErbcDecodeException(0, "语句 ${s.typeSimpleName()} 的 raw 与记录不一致")
        }
        return s
    }

    private fun longList(cur: StreamCursor): List<Long> {
        val n = cur.count("#行数值表", 8)
        return ArrayList<Long>(n).apply { repeat(n) { add(cur.i64()) } }
    }

    private fun readPrintSpec(
        cur: StreamCursor,
        code: FunctionCode,
    ): PrintSpec {
        val argTypeName = str(cur.u32())
        val argType = ARG_TYPES[argTypeName]
            ?: throw ErbcDecodeException(0, "未知 ArgType 名: $argTypeName")
        val bits = cur.u16()
        val flag = cur.i32()
        return PrintSpec(
            code = code,
            name = code.name,
            argType = argType,
            isLineEnd = (bits and 0x001) != 0,
            isSingleLine = (bits and 0x002) != 0,
            isPrintV = (bits and 0x004) != 0,
            isS = (bits and 0x008) != 0,
            isForms = (bits and 0x010) != 0,
            isC = (bits and 0x020) != 0,
            isLC = (bits and 0x040) != 0,
            isK = (bits and 0x080) != 0,
            isD = (bits and 0x100) != 0,
            isN = (bits and 0x200) != 0,
            flag = flag,
        )
    }

    private fun functionCode(name: String): FunctionCode =
        FUNCTION_CODES[name] ?: throw ErbcDecodeException(0, "未知 FunctionCode 名: $name")
}

/** 触及位图的字位移（Long 字长 64 位）。 */
private const val TOUCH_WORD_SHIFT = 6

/** 触及位图的字长（[TOUCH_WORD_SHIFT] 的位宽）。 */
private const val TOUCH_WORD_SIZE = 1 shl TOUCH_WORD_SHIFT

/** 触及位图的字内掩码。 */
private const val TOUCH_WORD_MASK = TOUCH_WORD_SIZE - 1

/**
 * 名字 → 枚举的解析表（`FunctionCode` / `ArgType` / `OperatorCode`）。
 *
 * **为什么不用 `valueOf`**：`Enum.valueOf` 是线性扫描（`FunctionCode` 400+ 个常量），每条语句
 * 至少一次 —— 单条物化 222 µs 的读数里这是纯白花的固定成本（字符串 equals × 数百次）。
 * 三张表在类初始化时建一次（各几十~几百项，几十 KiB），此后 O(1)。
 *
 * 语义与 `valueOf` 一致：查不到同样抛 `ErbcDecodeException(0, "未知 … 名: …")`，
 * 文案逐字保留（装载期报错面不许漂移）。
 */
private val FUNCTION_CODES: Map<String, FunctionCode> = FunctionCode.entries.associateBy { it.name }

private val ARG_TYPES: Map<String, ArgType> = ArgType.entries.associateBy { it.name }

private val OPERATOR_CODES: Map<String, OperatorCode> = OperatorCode.entries.associateBy { it.name }

/** 惰性档短串备忘的串长闸（字节）：枚举名 / 变量名 / 运算符名都远小于它（见 `shortCache`）。 */
private const val SHORT_MEMO_MAX_BYTES = 24

/** 惰性档短串备忘的条目下标闸：引用槽至多 1 MiB（256 K 项 × 4 B）。 */
private const val SHORT_MEMO_ENTRY_LIMIT = 1 shl 18

/**
 * 直接映射短串缓存的缺省槽数（PERF-STRMEMO-MIN）：262,144 槽 = key 1 MiB + 值引用 1 MiB，
 * 设备热态实测 avg 8.65 µs/条，比同容量的下标截断档 9.83 省 12%。0 = 退回下标截断档。
 */
private const val SHORT_MEMO_DIRECT_SLOTS = 1 shl 18
