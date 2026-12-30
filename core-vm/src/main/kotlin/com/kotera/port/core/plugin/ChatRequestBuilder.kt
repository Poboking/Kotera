package com.kotera.port.core.plugin

/**
 * `ChatCallSharp` 请求体组装与端点解析（纯函数，无状态，便于单测）。
 *
 * 对齐上游 `ChatClient.SendJson` / `ResolveEndpoint`：
 * - 端点含 `/chat/completions`（忽略大小写）即视为 OpenAI 兼容模式，请求体带
 *   `model` / `messages`；否则为自定义协议，请求体只带 `message`；
 * - 选项透传，但剔除 `show_reasoning` / `stream`（非流式请求不接受这两个字段）；
 * - 自定义端点若以 `/v1` 结尾则补 `/chat/completions`。
 */
internal object ChatRequestBuilder {

    fun buildBody(
        message: String,
        endpoint: String,
        model: String,
        options: Map<String, PluginJson>,
    ): String {
        val body = LinkedHashMap<String, PluginJson>()
        for ((key, value) in options) {
            if (key == KEY_SHOW_REASONING || key == KEY_STREAM) continue
            body[key] = value
        }
        if (isOpenAiEndpoint(endpoint)) {
            appendOpenAiFields(body, message, model)
        } else {
            body[KEY_MESSAGE] = PluginJson.Str(message)
        }
        return PluginJsonCodec.stringify(PluginJson.Obj(body))
    }

    /**
     * 上游 `ResolveEndpoint`：OpenAI 端点原样用；否则去掉尾部 `/` 后若以 `/v1` 结尾则
     * 补 `/chat/completions`，其余（自定义协议端点）原样返回。
     */
    fun resolveEndpoint(endpoint: String): String {
        if (isOpenAiEndpoint(endpoint)) return endpoint
        val trimmed = endpoint.trimEnd('/')
        return if (trimmed.endsWith(SUFFIX_V1, ignoreCase = true)) "$trimmed$SUFFIX_CHAT_COMPLETIONS" else endpoint
    }

    /** 端点判定：URL 含 `/chat/completions`（忽略大小写）即 OpenAI 兼容模式。 */
    private fun isOpenAiEndpoint(endpoint: String): Boolean =
        endpoint.contains(SUFFIX_CHAT_COMPLETIONS, ignoreCase = true)

    private fun appendOpenAiFields(
        body: LinkedHashMap<String, PluginJson>,
        message: String,
        model: String,
    ) {
        if (!body.containsKey(KEY_MODEL) && model.isNotBlank()) {
            body[KEY_MODEL] = PluginJson.Str(model)
        }
        val userMessage = PluginJson.Obj(
            linkedMapOf(
                KEY_ROLE to PluginJson.Str(ROLE_USER),
                KEY_CONTENT to PluginJson.Str(message),
            ),
        )
        body[KEY_MESSAGES] = PluginJson.Arr(listOf(userMessage))
    }

    private const val SUFFIX_CHAT_COMPLETIONS = "/chat/completions"
    private const val SUFFIX_V1 = "/v1"
    private const val KEY_SHOW_REASONING = "show_reasoning"
    private const val KEY_STREAM = "stream"
    private const val KEY_MESSAGE = "message"
    private const val KEY_MODEL = "model"
    private const val KEY_ROLE = "role"
    private const val KEY_CONTENT = "content"
    private const val KEY_MESSAGES = "messages"
    private const val ROLE_USER = "user"
}
