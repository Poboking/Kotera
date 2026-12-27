package com.kotera.port.core.debug

/**
 * 调试原语（DEBUG-API v1）的**值类型与接口单源**。
 *
 * 本包只放「宿主/桥能看见的形状」：没有任何一个类型持有 VM 内部对象
 * （[com.kotera.port.core.proc.ProcessRuntime] 的帧栈、`VariableStore` 的存储数组、
 * `Program` 的语句池都只在采集瞬间读写，出包即拷贝成这里的不可变值）。
 *
 * ## 为什么是一条独立契约而不是往既有探针上塞方法
 *
 * 既有 `statementProbe` / `functionProbe` / `VarWriteProbe` 是**执行后**的观测口，
 * 断点、单步、Run to Cursor 需要的却是「执行**前**拦一下、拦住了还能问状态」——
 * 这是一个控制面，不是一个计数面。把它做成独立契约，宿主才能按
 * [DebugCapabilities] 逐能力降级，而不是靠版本字符串猜。
 *
 * ## 线程口径（全包统一）
 *
 * - [BeforeStatementProbe.beforeStatement] / [TraceSink.onTrace] / [VarWriteProbe] 链
 *   一律在 **VM 线程同步调用**，实现不得阻塞、不得抛（引擎侧已 runCatching 兜底）。
 * - [PauseState] / `frames()` / `locals()` 是**任意线程可读**的快照；写入方永远是 VM 线程。
 * - 装拆钩子（`beforeStatementProbe =` / `traceSink =`）由宿主线程做，@Volatile 单写多读，
 *   与既有 `statementProbe` 同口径（ADR-003 单线程 VM）。
 */

/**
 * 调试 API 版本：**整数、只增不改**。加能力就 +1，旧字段语义不动；
 * 宿主拿 [DebugCapabilities.apiVersion] 判断自己那套调用是否在该引擎上存在。
 */
const val DEBUG_API_VERSION: Int = 1

/**
 * 一次「源码位置」的完整读数（文件 + 行 + 函数 + pc）。
 *
 * [file] 一律**相对游戏根目录**（与 `program.meta` 的 `position` 同口径），大小写
 * 比较走 `Config.StrComper` 口径（`OrdinalIgnoreCase`）。
 * [line] 是**0 基**源码行（物理行 = [line] + 1），与 `CodeEE.line` / `ErbFrame.line` 同源；
 * -1 = 未知。[pc] = 绝对指令 pc；-1 = 无 pc 维度（例如回合事件）。
 */
data class SourceSite(
    val file: String?,
    val line: Int,
    val function: String?,
    val pc: Int,
) {
    companion object {
        /** 无位置（回合事件、无帧时）。 */
        val NONE: SourceSite = SourceSite(null, -1, null, -1)
    }
}

/**
 * 语句执行**前**的边界闸（DEBUG-API v1 第 1 项）。
 *
 * 引擎在 `ctx.pc` 指向的语句**执行之前**同步调一次；返回 true = 在此暂停，
 * false = 继续执行。暂停发生在执行前、恢复后**执行同一条语句**（不跳过、不重复），
 * 且不消耗步数、不推进计时、不改 RNG 消耗与输出顺序。
 *
 * 回调里**不得做阻塞 IO**：它跑在 VM 线程上，阻塞等于把整局冻住（要等待就用
 * [PauseState]/`awaitPaused` 的宿主通道，别在这里 `Thread.sleep`）。
 *
 * 实现抛错一律按「不暂停」吞掉（观测口故障不得反噬执行流，同 `StatementProbe` 的吞口口径）。
 */
fun interface BeforeStatementProbe {
    fun beforeStatement(ctx: StatementBoundary): Boolean
}

/**
 * 一次语句边界的现场（[BeforeStatementProbe] 的入参）。
 *
 * [pc] = marker 指令的绝对 pc；[functionIndex] = `Program.functions` 下标（读不出 = -1）；
 * [function] = 源码书写名（读不出 = null）；[depth] = 当前帧深（0 = 最外层）；
 * [line] = 0 基源码行（-1 = 未知）。
 *
 * 本对象**每次回调新建一个**（只在装了探针时才有分配；探针缺席时引擎一条语句都不建）。
 */
data class StatementBoundary(
    val pc: Int,
    val functionIndex: Int,
    val function: String?,
    val depth: Int,
    val line: Int,
)

/** 暂停原因。宿主的 UI 据此决定是「断点命中」还是「切后台冻结」。 */
enum class PauseReason {
    /** 宿主显式请求（`setBackgroundPaused(true)` / 调试器暂停键）。 */
    HOST_REQUEST,

    /** [BeforeStatementProbe] 在断点上返回 true。 */
    BREAKPOINT,

    /** 单步（宿主在探针里判定「下一条就是要停的那条」后请求）。 */
    STEP,

    /** 错误后停住（P2：为错误快照预留；v1 不主动产生）。 */
    ERROR,
}

/**
 * 暂停状态快照（DEBUG-API v1 第 2 项）。
 *
 * [paused] = true **只在 VM 真的停在语句边界之后**成立 —— 不是「请求已收到」。
 * [generation] 每次真正 parked 自增（1 起），宿主用它丢掉排队里的过期事件；
 * resume 后 [paused] = false，下一次 park 再自增。
 * [pc] / [site] = 停住的那条语句（没有 = -1 / null）。
 */
data class PauseState(
    val paused: Boolean,
    val reason: PauseReason?,
    val pc: Int,
    val site: SourceSite?,
    val generation: Long,
) {
    companion object {
        /** 未暂停、无历史的初始态（generation = 0）。 */
        val IDLE: PauseState = PauseState(false, null, -1, null, 0L)
    }
}

/**
 * 实时帧栈的一帧（DEBUG-API v1 第 3 项）。
 *
 * [index] 0 = 最外层（与 `erbFrameStack` 的**倒序**不同：那边首位是最内帧）。
 * [pc] = 该帧当前挂起指令；[line] = 0 基行；[callSitePc]/[callSiteLine] = 本帧的建帧调用点
 * （最外层为 -1）。读不出的字段一律降级成 null / -1，不抛。
 */
data class FrameView(
    val index: Int,
    val function: String?,
    val pc: Int,
    val line: Int,
    val callSitePc: Int,
    val callSiteLine: Int,
)

/** 局部变量类型（DEBUG-API v1 第 5 项）。与 `VarType` 同构，只是去掉「存储形态」维度。 */
enum class LocalKind { INT, STR, FLOAT }

/**
 * 局部变量**元信息**（不含任何元素值：取值走 [LocalElemPage] 分页，不会一次深拷贝整张数组）。
 *
 * [dims] 是各维长度（[total] = 各维乘积）；[total] 与 [dims] 由同一份声明算出，
 * 宿主画变量树时只用这两个读数，不碰存储。
 */
data class LocalVarView(
    val name: String,
    val kind: LocalKind,
    val dims: IntArray,
    val total: Int,
)

/**
 * 一帧局部变量名册的一页（DEBUG-API v1 第 5 项）。
 *
 * [offset]/[limit] 是**变量条数**上的分页（不是元素分页）；[total] = 该帧变量总条数。
 * 非暂停时 [error] = [DebugErrorCode.NOT_PAUSED] 且 [vars] 为空 —— **不要**把这种空表
 * 当成「这一帧没有变量」。
 */
data class LocalPage(
    val frameIndex: Int,
    val offset: Int,
    val limit: Int,
    val total: Int,
    val vars: List<LocalVarView>,
    val error: String? = null,
)

/**
 * 一个局部变量的**元素页**（大数组只返回当前页，不复制整个底层数组）。
 *
 * 三个通道按 [LocalKind] 只会有一个非 null：INT → [ints]、STR → [strs]、FLOAT → [floats]。
 * [total] = 该变量元素总数；越界/读不出走 [error]。
 *
 * 回包不重复回显「哪一帧、哪个变量」：那是调用方刚传进去的两个参数（异步场景自己配对），
 * 回显一份只会让 DTO 变胖 —— 这里只给**取值三件套 + 起点 + 总长 + 错误码**。
 * 页长不另给：`ints`/`strs`/`floats` 的 `size` 就是实际给出的条数（请求的 limit 可能被
 * 尾端截断），`offset` 才是唯一必须回显的定位信息。
 */
class LocalElemPage(
    val offset: Int,
    val total: Int,
    val ints: LongArray?,
    val strs: List<String>?,
    val floats: DoubleArray?,
    val error: String? = null,
)

/**
 * 调试调用的错误码（DEBUG-API v1 第 7 项：**不支持的调用给明确错误码，不静默 no-op**）。
 */
object DebugErrorCode {
    /** 只在 paused 时有效的调用发生在非暂停态。 */
    const val NOT_PAUSED: String = "E_NOT_PAUSED"

    /** 引擎没有该能力（宿主应按 [DebugCapabilities] 先禁用入口）。 */
    const val UNSUPPORTED: String = "E_UNSUPPORTED"

    /** 帧下标越界 / 该帧已不在栈上。 */
    const val BAD_FRAME: String = "E_BAD_FRAME"

    /** offset/limit 非法（负数、或 limit 超过单页硬上限）。 */
    const val BAD_RANGE: String = "E_BAD_RANGE"

    /** 该帧没有这个名字的局部变量。 */
    const val BAD_NAME: String = "E_BAD_NAME"
}

/** trace 事件种类（等价于 `TraceEvent` 的判别式，宿主 ring buffer 里可直接当枚举用）。 */
enum class TraceKind { STATEMENT, FUNCTION, VAR_WRITE, TURN, ERROR }

/**
 * 结构化 trace 事件（DEBUG-API v1 第 6 项）。
 *
 * [seq] 由引擎**单调发号**（1 起，跨事件种类同一个号）；[turnId] 在回合边界自增
 * （口径 = `QueueInputSink` 的等待点计数：每进一次输入等待就是新的一回合）。
 *
 * 事件是**纯 Kotlin 值类型**，没有 JSON/HTTP 依赖；引擎只负责同步调 [TraceSink]，
 * 缓冲、丢弃、背压全归宿主（sink 慢 = VM 慢，这是宿主责任，但语句语义/RNG/回合数不变）。
 */
sealed interface TraceEvent {
    val seq: Long
    val turnId: Long
    val site: SourceSite?
    val pc: Int
    val function: String?
    val depth: Int
    val kind: TraceKind
}

/** 一条真实 ERB 语句执行完毕。 */
data class StatementTrace(
    override val seq: Long,
    override val turnId: Long,
    override val site: SourceSite?,
    override val pc: Int,
    override val function: String?,
    override val depth: Int,
    val line: Int,
    /** `Normal` / `Transfer` / `Stop` / `Unwind`；失败时 = `ERROR`。 */
    val outcome: String,
) : TraceEvent {
    override val kind: TraceKind get() = TraceKind.STATEMENT
}

/** 一次函数帧进出（[enter] = true 进入 / false 退出）。 */
data class FunctionTrace(
    override val seq: Long,
    override val turnId: Long,
    override val site: SourceSite?,
    override val pc: Int,
    override val function: String?,
    override val depth: Int,
    val functionIndex: Int,
    val enter: Boolean,
) : TraceEvent {
    override val kind: TraceKind get() = TraceKind.FUNCTION
}

/**
 * 一次变量写。[name] = 变量名（大写口径原样），[indices] = 下标（标量为 null），
 * [old]/[new] = **有界字符串**（整数十进制 / 浮点 `toString` / 字符串原文截断到
 * [MAX_VALUE_CHARS]；读不出 = null）。
 */
data class VarWriteTrace(
    override val seq: Long,
    override val turnId: Long,
    override val site: SourceSite?,
    override val pc: Int,
    override val function: String?,
    override val depth: Int,
    val name: String,
    val indices: LongArray?,
    val old: String?,
    val new: String?,
) : TraceEvent {
    override val kind: TraceKind get() = TraceKind.VAR_WRITE

    companion object {
        /** 单值字符串上限（防止把整段台词塞进 trace 环形缓冲）。 */
        const val MAX_VALUE_CHARS: Int = 96
    }
}

/** 回合边界（[turnId] 已自增，[previousTurnId] = 上一回合号）。 */
data class TurnTrace(
    override val seq: Long,
    override val turnId: Long,
    val previousTurnId: Long,
    val wallMs: Long,
) : TraceEvent {
    override val site: SourceSite? get() = null
    override val pc: Int get() = -1
    override val function: String? get() = null
    override val depth: Int get() = 0
    override val kind: TraceKind get() = TraceKind.TURN
}

/** 一次脚本错误（CodeEE 与运行时异常统一形状，只带位置不带变量值）。 */
data class ErrorTrace(
    override val seq: Long,
    override val turnId: Long,
    override val site: SourceSite?,
    override val pc: Int,
    override val function: String?,
    override val depth: Int,
    val code: String,
    val message: String,
) : TraceEvent {
    override val kind: TraceKind get() = TraceKind.ERROR
}

/**
 * trace 出口（DEBUG-API v1 第 6 项）。**VM 线程同步调用；实现必须非阻塞。**
 *
 * 引擎不缓冲、不丢、不做背压：sink 慢会直接拖慢 VM（宿主自己开 ring buffer 就在
 * 自己的线程池里搬，别在回调里写盘）。
 */
fun interface TraceSink {
    fun onTrace(event: TraceEvent)
}

/**
 * 当前引擎支持什么（DEBUG-API v1 第 7 项）。
 *
 * 能力位只用来**禁用 UI 入口**，绝不用来改变引擎语义：调用不支持的能力一律给
 * [DebugErrorCode.UNSUPPORTED]，不静默 no-op。
 */
data class DebugCapabilities(
    val apiVersion: Int,
    val beforeStatement: Boolean,
    val pauseAck: Boolean,
    val liveFrames: Boolean,
    val locals: Boolean,
    val trace: Boolean,
    val sourceMap: Boolean,
)

/**
 * 统一的不可变错误快照（DEBUG-API v1 的 P2 第 8 项）。
 *
 * [code] 是稳定错误码（`E_CODE_EE` / `E_RUNTIME` / `E_STEP_LIMIT` …），[message] 已脱敏
 * （只留异常 message 首行），[frames] 是最内帧在前的位置链，**不含任何变量取值**。
 * CodeEE 与运行时异常走同一个形状，宿主不必按异常类型分叉渲染。
 */
data class ErrorSnapshot(
    val code: String,
    val message: String,
    val site: SourceSite?,
    val frames: List<FrameView>,
    val turnId: Long,
)

/** [ErrorSnapshot.code] 的取值（与异常家族的映射单源）。 */
object ErrorCode {
    const val CODE_EE: String = "E_CODE_EE"
    const val RUNTIME: String = "E_RUNTIME"
    const val STEP_LIMIT: String = "E_STEP_LIMIT"
    const val INTERRUPTED: String = "E_INTERRUPTED"
    const val UNKNOWN: String = "E_UNKNOWN"
}
