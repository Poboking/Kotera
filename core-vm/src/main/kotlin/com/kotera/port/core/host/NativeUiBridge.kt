package com.kotera.port.core.host

/**
 * C 档宿主 UI 调用的一次请求（`CALLSHARP "ANDROID_UI"` 的参数载荷）。
 *
 * 语句侧 params 数组**不含方法名**：`CALLSHARP "ANDROID_UI", "SHOP", 1001, RESULT`
 * 在 core 侧对应 args[0] = screenId("SHOP")、args[1] = intArg(1001)、args[2] = 出参槽；
 * [NativeUiMethod] 只把前两槽搬进本 DTO，出参回写由语句层负责。
 *
 * @property packageId 发起调用的包标识（宿主装配时注入，缺省空串 = 内核/主包）。
 * @property screenId 目标屏幕/节点标识，来自 CALLSHARP 第一个字符串实参；取不到为空串。
 * @property intArg 数值实参，来自 CALLSHARP 第二个实参；取不到为 0。
 * @property strArg 可选字符串载荷，为将来的双字符串口预留（当前语料不传）。
 */
data class NativeUiRequest(
    val packageId: String,
    val screenId: String,
    val intArg: Long,
    val strArg: String = "",
)

/**
 * C 档宿主 UI 调用的返回（[NativeUiBridge.await] 的结果）。
 *
 * 状态码语义：只有 [OK] 会把 [intValue] 回写进出参变量；其余（含 [TIMEOUT] / [BUSY] /
 * [CLOSED] / [NOT_ENABLED] / [FAILED]）一律按失败写 -1。这是 CALLSHARP「不抛不中断」的
 * 既有策略：[NativeUiMethod] 绝不把异常/错误码抛给 VM，脚本继续往下跑。
 *
 * [waited] 是**让出语义的唯一判据**，由**桥实现**填写（桥自己知道有没有真阻塞）：
 * - true = 本次调用确实阻塞等待过（玩家交互、锁/条件变量上真的等过），
 *   返回后算跨过一次让出边界，VM 段落计数归零；
 * - false = 立刻返回（关态 NOT_ENABLED、BUSY 拒接、参数错误等），**不算让出**。
 *
 * 为什么必须区分：关态下死循环 ERB 反复 `CALLSHARP "ANDROID_UI"` 会每次立刻拿
 * NOT_ENABLED；若无条件上报让出，段落计数每轮被归零 ⇒ 死循环保护永远攒不满 ⇒ 绕开保护。
 * 只有真等过才算「等待即进展」。
 *
 * @property code 状态码，取伴生常量之一。
 * @property intValue [OK] 时的整型出参值。
 * @property strValue 字符串出参（当前语句层只回写整型槽，保留给后续扩展）。
 * @property waited 本次调用是否真发生过阻塞等待；决定是否上报让出边界。默认 false。
 */
data class NativeUiResult(
    val code: Int,
    val intValue: Long = 0L,
    val strValue: String = "",
    val waited: Boolean = false,
) {
    companion object {
        /** 成功：出参 = [intValue]。 */
        const val OK = 0

        /** 宿主侧失败（窗口异常 / 节点不存在等）。 */
        const val FAILED = 1

        /** 宿主注入的等待时限内未就绪。 */
        const val TIMEOUT = 2

        /** 宿主未启用 UI 桥（关态 [NoNativeUiBridge] 直接返回此码，零节点）。 */
        const val NOT_ENABLED = 3

        /** 宿主正忙（已有一次 UI 交互在跑）。 */
        const val BUSY = 4

        /** 会话 / 界面已关闭，等待方被唤醒。 */
        const val CLOSED = 5
    }
}

/**
 * C 档 `CALLSHARP "ANDROID_UI"` 的阻塞桥（宿主实现，core 只做**一次**调用）。
 *
 * 语义边界：
 * - **阻塞在 VM 线程，不许自旋**：等待原语（锁 / 条件变量 / 信号量 / 队列）由宿主实现，
 *   core 只调一次 [await] 然后等它返回。对应原版 CALLSHARP 在脚本线程里同步取结果的形态。
 * - **严禁复用 FragmentSurface 的 800ms 单拍熔断**：那是图形面「一帧内拿不到就放弃」的短拍
 *   语义；C 档 UI 是玩家可见的交互（可能需要玩家点一下），时限必须由宿主注入
 *   （见 [com.kotera.port.core.fn.NativeUiMethod.timeoutMs]），不由 core 猜。
 * - **关态 = [NoNativeUiBridge]**：立刻返回 [NativeUiResult.NOT_ENABLED]，不建节点、不等待。
 * - **会话关闭**：宿主在关闭时返回 [NativeUiResult.CLOSED]（或 signal 唤醒等待线程）即可让
 *   阻塞中的 [await] 返回，VM 线程不会挂死。
 * - **[NativeUiResult.waited] 由实现方如实填写**：真阻塞过才置 true；立刻拒绝/关态必须
 *   false，否则会把 VM 的死循环保护刷掉（见 [NativeUiResult.waited] 的说明）。
 *
 * 实现约束：宿主实现不应抛异常（语句侧会兜底，但那是最后一道闸）；超时应返回
 * [NativeUiResult.TIMEOUT] 而不是把 [InterruptedException] 抛给 VM 线程。
 */
fun interface NativeUiBridge {
    fun await(request: NativeUiRequest, timeoutMs: Long): NativeUiResult
}

/**
 * 关态桥：宿主未接线 C 档 UI（或该包未声明 UI 能力）时的唯一实例。
 *
 * 立刻返回 [NativeUiResult.NOT_ENABLED]（`waited = false`），零等待、零节点、零日志 ——
 * [com.kotera.port.core.fn.NativeUiMethod] 据此写 -1、保持安静，且**不上报让出**
 * （否则关态下的死循环 ERB 会每轮刷掉段落计数）。
 */
object NoNativeUiBridge : NativeUiBridge {
    override fun await(request: NativeUiRequest, timeoutMs: Long): NativeUiResult =
        NativeUiResult(NativeUiResult.NOT_ENABLED, waited = false)
}
