package com.kotera.port.core.plugin

/**
 * `ChatCallSharp.dll` 的响应提取（`ExtractReply`），从独立类承载以控制类复杂度。
 *
 * 上游顺序：根 `content` → 根 `response` → `choices[0].message.content`
 * （空则退 `reasoning_content`）→ `choices[0].text`。
 */
internal object ChatReplyParser {

    fun extract(root: PluginJson): String? = when {
        root !is PluginJson.Obj -> null
        root.members["content"] != null -> PluginJsonCodec.toText(root.members.getValue("content"))
        root.members["response"] != null -> PluginJsonCodec.toText(root.members.getValue("response"))
        else -> extractFromChoice(root.members["choices"] as? PluginJson.Arr)
    }

    /** 从 `choices[0]` 提取 `message.content` → `reasoning_content` → `text`。 */
    private fun extractFromChoice(choices: PluginJson.Arr?): String? {
        val first = choices?.items?.firstOrNull() as? PluginJson.Obj ?: return null
        val message = first.members["message"] as? PluginJson.Obj
        val content = message?.members?.get("content")
        val reasoning = message?.members?.get("reasoning_content")
        return when {
            content != null && content !is PluginJson.Null &&
                PluginJsonCodec.toText(content).isNotEmpty() -> PluginJsonCodec.toText(content)
            reasoning is PluginJson.Str && reasoning.value.isNotEmpty() -> reasoning.value
            first.members["text"] != null -> PluginJsonCodec.toText(first.members.getValue("text"))
            else -> null
        }
    }
}
