package com.kotera.port.modapi

/**
 * Kotlin → ERB 函数调用面（REQ-MODAPI-RW-MOTIVE REQ-4，v34）。
 *
 * 让 mod 按**函数键**复用已装载的 ERB 函数并取回其 RESULT 投影——例如整体接管
 * `自由行動処理` 时调 `自由行動内容_N(ARG,"発生")` 做可行性判定、`KOJO_ACTIVE_INFO`
 * 取口上信息、`FISHER_YATES_SHAFFLE` 洗牌。没有本面时这些 mod 只能二次实现 ERB 语义，
 * 与「复刻语义零漂移」直接冲突。
 *
 * ## 允许调用什么（fail-closed 的三道闸）
 *
 * 仅**链接期符号目录内的非事件函数**：未装载键、事件名、`#FUNCTION` 字符串方法一律抛
 * [IllegalArgumentException]（与 `FunctionApi.register` 的拼错闸同口径：拼错的名字当场红，
 * 不静默变空调用）。事件请用 [EventApi]；`#FUNCTIONF` 等表达式位方法请用 ERB `CALLF`。
 *
 * ## 实参按**位置**绑定，不按类型桶
 *
 * [args] 与 ERB `CALL 函数(实参…)` 写作顺序逐位对应；整数 / 字符串**混排不重排**
 * （`call("自由行動内容_N", listOf(IntValue(0), StrValue("発生")))` 与 ERB
 * `CALL 自由行動内容_N(ARG,"発生")` 同形）。这条刻意区别于 hook 的「整数桶在前、字符串桶在后」：
 * hook 拿到的是引擎两桶投影，而本面从作者给的有序值列表直接走位置绑定通道。
 * 实参多于形参不报错（蛇版 4.981 `ConvertArg` 口径：多余位静默丢弃），
 * 缺省形参由引擎按声明默认值补位。
 *
 * ## 重入与深度
 *
 * 本面**可以在 VM 执行中调用**（hook 处理器里调 ERB 函数是最典型用例）：引擎借派生 VM
 * （共享全局槽、独立帧栈）执行被调函数，不撞 `ProcessRuntime.callFunction` 的 "inRun" 闸。
 * 同时每层调用计独立深度，上限 8，越界抛 `DispatchDepthExceededException(domain="eraCall")`
 * ——防止坏处理器把调用链递归到压穿 JVM 栈。
 *
 * 本面**不经过函数 hook 桶**：mod 主动调用是确定性的复用，若再过 hook 会让否决器 / 覆盖 mod
 * 在自身调用链里递归触发；需要拦截时用 ERB 侧 `CALL` 或显式在 mod handler 里做。
 * 链接期的覆盖胜者仍然生效（走 `executionEntry` 分派入口）。
 *
 * ## 返回与异常
 *
 * 返回被调函数的 RESULT 投影（整数通道 → [ModValue.IntValue]）。本面恒整数通道；
 * 被调函数 `THROW` / 引擎 `CodeEE` **原样透传**，不包装、不吞、不折成 0——
 * 只有「解析不到函数」才转成 [IllegalArgumentException]。
 *
 * 装配状态：未注入时 [ModContext.eraCall] 是显式 fail-closed 桩
 * （抛 [UnsupportedOperationException] 并点名 packageId），不返回静默 null。
 */
interface EraCallApi {
    /**
     * 按函数键调用已装载的非事件 ERB 函数，返回其 RESULT 投影。
     *
     * 未装载 / 事件名 / 方法名 ⇒ [IllegalArgumentException]；被调函数自身异常 ⇒ 原样透传；
     * 重入深度越界 ⇒ `DispatchDepthExceededException`；未装配 ⇒ [UnsupportedOperationException]。
     */
    fun call(functionKey: String, args: List<ModValue>): ModValue?
}
