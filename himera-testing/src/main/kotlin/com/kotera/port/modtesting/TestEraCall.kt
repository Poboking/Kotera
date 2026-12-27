package com.kotera.port.modtesting

import com.kotera.port.modapi.EraCallApi
import com.kotera.port.modapi.ModValue

/**
 * [EraCallApi] 的台架镜像（v34 / REQ-4）：字面键 → 返回值的预设表，未预设即抛。
 *
 * 台架没有链接期符号目录、没有 ERB 可执行体，做不出「函数真的跑了一遍」的语义——
 * 所以这里**不模拟 VM 重入**（那属于 core-vm `EraCallReentrantTest` 的职责），只给作者
 * 一个可控的「调用发生了、参数对不对、返回被消费」观察面。假绿风险见 [UnsupportedFaces]：
 * 台架绿不等于真机绿，验证 ERB 语义请在 core-vm 真夹具上跑。
 *
 * 失败口径与生产对齐：**未预设的键抛 [IllegalArgumentException]**，不返回静默 null
 * —— 后者会让作者把「台架没 arrange」误判成「ERB 函数返回空」，正是生产 fail-closed 要治的病。
 */
class TestEraCall : EraCallApi {
    private val returns = LinkedHashMap<String, ModValue>()
    /** 每次 [call] 的实参快照（键大写归一后），供断言「调了谁、传了什么」。 */
    val calls = ArrayList<Pair<String, List<ModValue>>>()

    /**
     * arrange：预设一个键的返回值。键按大写归一，与引擎 `FuncMeta.key` 同口径。
     *
     * F-M2-06：生产 `ProcessRuntimeEraCall.call` 恒返 [ModValue.IntValue]（参数仅做 Int/Str 转换），
     * 台架旧形允许预置任意 [ModValue] 造成「台架绿、真机恒整数通道」的伪绿；这里在 arrange 期
     * 直接拒绝非整型预设。要验非整型返回语义请走 core-vm 真夹具。
     */
    fun preset(key: String, value: ModValue) {
        require(value is ModValue.IntValue) {
            "TestEraCall 只模拟生产整数返回通道（恒返 IntValue）；非整型预设请在 core-vm 真夹具验证"
        }
        returns[key.trim().uppercase()] = value
    }

    override fun call(functionKey: String, args: List<ModValue>): ModValue {
        val key = functionKey.trim().uppercase()
        calls += key to args.toList()
        return returns[key] ?: throw IllegalArgumentException(
            "TestEraCall 未预设函数键「$key」：请先 preset(key, value)（台架不猜 ERB 函数返回值）",
        )
    }
}
