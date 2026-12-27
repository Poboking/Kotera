package com.kotera.port.core.fn

import com.kotera.port.core.host.NativeUiBridge
import com.kotera.port.core.host.NativeUiRequest
import com.kotera.port.core.host.NativeUiResult

/**
 * C 档 `CALLSHARP "ANDROID_UI"` 的 core 侧方法体：把语句实参打包成 [NativeUiRequest]，
 * 同步交给宿主 [bridge]，再把结果写回出参槽。
 *
 * ## 与既有 CALLSHARP 通道的关系
 * 本类实现 [NativeMethod]，由宿主注册进 [NativeMethodRegistry]（名字 `ANDROID_UI`），
 * 语句层照常走 `StatementExecutor.callSharpRows` 的实参转换与变量回写。因此这里**只**负责
 * 一次 await 与出参槽赋值，不重复做类型转换、不碰 VarRef。
 *
 * ## 语义（契约）
 * - params 数组**不含方法名**：args[0] = screenId、args[1] = intArg、args[2..] = 后续实参，
 *   **出参索引恒为 args.size - 1**（与 `CALLSHARP "ANDROID_UI", "SHOP", 1001, RESULT` 对齐）。
 *   实参不足时按缺省处理：screenId = ""、intArg = 0；出参索引越界则不写。
 * - **阻塞在 VM 线程**：只调一次 [NativeUiBridge.await]，不自旋、不轮询；等待原语由 bridge 实现。
 * - **C 档严禁复用 FragmentSurface 的 800ms 单拍熔断**：等待时限 = 宿主注入的 [timeoutMs]。
 * - **只有真等过才上报让出**：[NativeUiResult.waited] == true（桥确实阻塞等待过）时调用一次
 *   [onYieldBoundary] —— 「等待即进展」，VM 段落计数归零。waited == false（关态 NOT_ENABLED、
 *   BUSY 拒接、参数错误等立刻返回）**不上报**：否则死循环 ERB 反复 CALLSHARP 会在关态下把
 *   段落计数无限归零、绕开死循环保护。
 * - 出参：OK 写 result.intValue，其余一律 -1。TIMEOUT 额外经 [onDiagnostic] 打一行文案
 *   （宿主接到 printError）；NOT_ENABLED / BUSY / CLOSED 保持安静。
 * - **绝不抛异常出 [execute]**（ValueError / CodeEE 都不行）：CALLSHARP 既有策略是
 *   「不抛不中断」，脚本继续往下跑。
 *
 * @property bridge 宿主 UI 桥；关态用 [com.kotera.port.core.host.NoNativeUiBridge]。
 * @property packageId 发起调用的包标识，原样塞进 [NativeUiRequest]。
 * @property timeoutMs 宿主注入的等待上限（毫秒），原样交给 bridge；core 不自行判定超时。
 * @property onYieldBoundary 让出边界回调（宿主接 `ProcessRuntime.noteYieldBoundary`）。
 * @property onDiagnostic 单行诊断回调（宿主接 printError）。
 */
class NativeUiMethod(
    private val bridge: NativeUiBridge,
    private val packageId: String = "",
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    private val onYieldBoundary: () -> Unit = {},
    private val onDiagnostic: (String) -> Unit = {},
) : NativeMethod {

    override fun execute(args: Array<NativeParam>) {
        val outIndex = args.size - 1
        val screenId = args.getOrNull(0)?.strValue ?: ""
        val intArg = args.getOrNull(1)?.intValue ?: 0L
        val request = NativeUiRequest(packageId = packageId, screenId = screenId, intArg = intArg)
        val result = runCatching { bridge.await(request, timeoutMs) }
            .getOrElse { NativeUiResult(NativeUiResult.FAILED) }
        // 只有桥如实报告「真阻塞过」才算跨过让出边界；立刻返回的结果不算进展。
        if (result.waited) {
            runCatching { onYieldBoundary() }
        }
        if (result.code == NativeUiResult.TIMEOUT) {
            runCatching {
                onDiagnostic("CALLSHARP ANDROID_UI 超时（" + timeoutMs + "ms），继续执行")
            }
        }
        if (outIndex >= 0 && outIndex < args.size) {
            args[outIndex].intValue =
                if (result.code == NativeUiResult.OK) result.intValue else -1L
        }
    }

    companion object {
        /** 缺省等待上限（毫秒）；宿主可按包 / 屏幕另行注入。 */
        const val DEFAULT_TIMEOUT_MS = 30_000L
    }
}
