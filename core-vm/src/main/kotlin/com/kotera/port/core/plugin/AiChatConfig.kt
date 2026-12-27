package com.kotera.port.core.plugin

/**
 * AI 对话插件的宿主配置（core 侧纯值对象，无 Android / 网络依赖）。
 *
 * 字段与 [com.kotera.port.core.compat.NativePluginDescriptor.configFields] 一一对应：
 * [endpoint] / [apiKey] / [model]。app 侧在 UI 线程从加密偏好读出后构造本对象，
 * 经 `GameHost(nativePluginMethods = …)` 注入；VM/装载线程只消费。
 *
 * 编译期语料里烧死的 `模型API` / `模型Key` / `模型名称` 三个 `#DIMS CONST` 已被
 * NativePlugin 装配层的 constOverrides 中和成哨兵（见 [isSentinel]），运行期由本配置
 * 提供真实值 —— 敏感凭据只存在于宿主的安全存储里，不进 .erbc / 清单 / 日志。
 */
data class AiChatConfig(
    val endpoint: String,
    val apiKey: String,
    val model: String,
    /**
     * 玩家自定义提示词（移植版扩展项，语料契约里没有 —— PC 上只能手改 ERB）。
     *
     * 非空时由适配器**追加**到语料拼好的 prompt 末尾（语料 prompt 的结尾是注意事项段，
     * 后置指令的权重最高），玩家用它补人设细节、改文风、加自己的规则。它**不参与**
     * [isComplete] / [hasAnyField] 的凭据裁决：只填提示词、没填端点密钥时不算「已配置」，
     * 不会让适配器拿空凭据去发请求。
     */
    val promptExtra: String = "",
) {
    /** 三个凭据字段是否都非空（ModelSet 判定「已设置」的口径同语料 `模型API == "" || …`）。 */
    val isComplete: Boolean get() = endpoint.isNotBlank() && apiKey.isNotBlank() && model.isNotBlank()

    /**
     * 玩家是否**开始过配置**（任一字段非空）。
     *
     * ModelSet 的凭据优先级用它裁决（2026-12-03 实战反馈）：玩家配置过就**整组**生效，
     * 语料烧死的字面值（官方补丁作者的 DeepSeek 默认 key / 模型名）不许掺进来 —— 否则
     * 「测试连接成功、进游戏报 key 无效/无模型权限」。只有玩家完全没碰过设置时才回落
     * 语料字面值（老包兼容，上游 PC 同形：不配就只能用作者烧死的值）。
     */
    val hasAnyField: Boolean get() = endpoint.isNotBlank() || apiKey.isNotBlank() || model.isNotBlank()

    companion object {
        /** 缺省空配置：凭据三字段都空 ⇒ [isComplete] false，适配器不发起请求。 */
        val EMPTY = AiChatConfig("", "", "")

        /**
         * 常量覆盖哨兵前缀。装配层 `NativePluginData` 的 constOverrides 用 `native:settings`
         * 系列值替换语料里的烧死字面值；适配器见到哨兵就从 [AiChatConfig] 取值，
         * 而不是把哨兵本身当 URL/key 发出去。
         */
        const val SENTINEL_PREFIX = "native:"

        /** 该值是否为「运行期从设置取」哨兵（大小写不敏感）。 */
        fun isSentinel(value: String): Boolean =
            value.trim().startsWith(SENTINEL_PREFIX, ignoreCase = true)
    }
}
