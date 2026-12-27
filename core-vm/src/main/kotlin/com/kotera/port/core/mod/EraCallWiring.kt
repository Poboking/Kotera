package com.kotera.port.core.mod

import com.kotera.port.core.expr.Value
import com.kotera.port.core.proc.ProcessRuntime
import com.kotera.port.modapi.EraCallApi
import com.kotera.port.modapi.ModValue

/**
 * [EraCallApi] 的生产实现：薄转换层，`ModValue` ⇄ 引擎 [Value]，真读数全在
 * [ProcessRuntime.callFromMod]（REQ-MODAPI-RW-MOTIVE REQ-4，v34）。
 *
 * 为什么适配层放在 core-vm 而不是 app：壳层只做装配转发（铁律 3），不允许持有 `Value` /
 * `ProcessRuntime` 的执行细节；但类型的归属又要求 `Value` 不穿越到 mod-api。于是本类在
 * core-vm 里把两侧接起来，app 只从 `store.aux` 取本实例注入宿主。
 *
 * 不做的事：不缓存函数键、不猜拼写、不把失败折成 null —— 那三样都归 [ProcessRuntime]
 * 解析与 fail-closed，本类只做逐位类型转换。
 */
class ProcessRuntimeEraCall(
    private val runtime: ProcessRuntime,
) : EraCallApi {
    override fun call(functionKey: String, args: List<ModValue>): ModValue = ModValue.IntValue(
        runtime.callFromMod(functionKey, args.map { arg ->
            when (arg) {
                is ModValue.IntValue -> Value.IntV(arg.value)
                is ModValue.StrValue -> Value.StrV(arg.value)
            }
        }),
    )
}

/**
 * 未装配时的显式 fail-closed 桩：[ModContext.eraCall] 的缺省值。
 *
 * 抛 UOE 并点名 packageId，不返回静默 null —— 后者会被作者当成「ERB 函数成功返回空结果」，
 * 把「没接线」伪装成游戏行为，正是本面要消除的软故障类型。
 */
internal class FailClosedEraCallApi(
    private val packageId: String,
) : EraCallApi {
    override fun call(functionKey: String, args: List<ModValue>): ModValue? = throw UnsupportedOperationException(
        "eraCall 未装配：$packageId（宿主未注入 ProcessRuntimeEraCall；本会话/旧装配路径" +
            "不提供 Kotlin→ERB 调用面）。意图调用的函数键：$functionKey",
    )
}
