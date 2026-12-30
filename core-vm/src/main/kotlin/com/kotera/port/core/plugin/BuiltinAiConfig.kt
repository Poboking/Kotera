package com.kotera.port.core.plugin

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * 上游 `plugins/AiKeyBuiltin.txt` 的解析结果（`AiDefaultConfig` 三个出参）。
 *
 * 语义逐条对齐 `AiKeyProtect.dll` 的 `Builtin` 类：
 * - 文件为 `api=...` / `model=...` / `key=...` 三行（`#` 开头为注释，键名大小写不敏感）；
 * - 文件缺失或字段为空时回落到上游烧死的默认值（API `https://v6api.com/v1/chat/completions`、
 *   模型 `deepseek-v4.1-flash-1017`、key 空串）；
 * - `key` 明文以 `sk-` 开头则直接用；否则按 Base64 解码后逐字节 XOR 0x5A、UTF-8 解码并
 *   trim，结果仍须以 `sk-` 开头，否则按空串处理（防坏文件把垃圾当 key 发出去）。
 *
 * 注意：ERB 的 `@AI_DEFAULT_KEY_FILL` 最终采用的明文 key 来自 ERB 内 `@AI_FREE_KEY()`，
 * 本文件里的 key 只用于对照（文件被回滚时报警）；但 `AiDefaultConfig` 的契约仍是把文件里
 * 的 key 解码后原样交回，不能偷懒省略。
 */
internal data class BuiltinAiConfig(
    val api: String,
    val key: String,
    val model: String,
) {
    companion object {
        const val FALLBACK_API: String = "https://v6api.com/v1/chat/completions"
        const val FALLBACK_MODEL: String = "deepseek-v4.1-flash-1017"

        val FALLBACK: BuiltinAiConfig = BuiltinAiConfig(FALLBACK_API, "", FALLBACK_MODEL)

        private const val KEY_XOR_MASK = 0x5A
        private const val KEY_PREFIX = "sk-"

        fun parse(text: String): BuiltinAiConfig {
            var api = ""
            var model = ""
            var rawKey = ""
            for (line in text.split('\n')) {
                val trimmed = line.trim()
                val eq = trimmed.indexOf('=')
                if (trimmed.isEmpty() || trimmed.startsWith("#") || eq <= 0) continue
                val name = trimmed.substring(0, eq).trim().lowercase()
                val value = trimmed.substring(eq + 1).trim()
                when (name) {
                    "api" -> api = value
                    "model" -> model = value
                    "key" -> rawKey = value
                }
            }
            return BuiltinAiConfig(
                api = api.ifEmpty { FALLBACK_API },
                key = decodeKey(rawKey),
                model = model.ifEmpty { FALLBACK_MODEL },
            )
        }

        /** 混淆 key 解码：明文 `sk-` 直接返回；否则 Base64 → 逐字节 XOR 0x5A → UTF-8。 */
        @OptIn(ExperimentalEncodingApi::class)
        fun decodeKey(raw: String): String {
            if (raw.isEmpty() || raw.startsWith(KEY_PREFIX)) return raw
            val decoded = runCatching { Base64.decode(raw) }.getOrNull()
            val bytes = decoded?.let { src ->
                ByteArray(src.size) { i -> (src[i].toInt() xor KEY_XOR_MASK).toByte() }
            }
            val text = bytes?.let { String(it, Charsets.UTF_8).trim() }.orEmpty()
            return if (text.startsWith(KEY_PREFIX)) text else ""
        }
    }
}
