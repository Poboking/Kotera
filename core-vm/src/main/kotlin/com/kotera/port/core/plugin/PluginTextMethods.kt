package com.kotera.port.core.plugin

import com.kotera.port.core.fn.NativeMethod
import com.kotera.port.core.fn.NativeParam

/**
 * `ChatCallSharp.dll` 的纯文本 / JSON 工具方法（`RegexGet` / `Replace` / `JsonEncode` /
 * `JsonGet` / `JsonCount`），与 `Chat` 请求逻辑解耦，状态回写经 [setResult] 回调交给拥有
 * `lastStatus` / `lastError` 的 [AiChatNativeMethods]。
 *
 * 语义对齐上游 `ChatClient` 同名方法：
 * - `RegexGet(text, pattern, group, output)`：`Regex.Match`，组越界或无匹配输出空串；
 *   模式先经 [normalizeDotNetRegex] 抹平 .NET / JVM 字符类差异；
 * - `Replace(text, old, new, output)`：Ordinal 字面量替换；空 `old` 置状态 2（.NET 抛异常）；
 * - `JsonEncode(text, output)`：JSON 字符串字面量（含首尾引号）；
 * - `JsonGet(json, path, output)`：路径取值并转文本，失败置状态 2、出参空串；
 * - `JsonCount(json, path, output)`：数组长度或对象成员数，失败置状态 2、出参 0。
 */
internal class PluginTextMethods(private val setResult: (Long, String) -> Unit) {

    fun methods(): Map<String, NativeMethod> = linkedMapOf(
        AiChatNativeMethods.METHOD_REGEX_GET to NativeMethod(::regexGet),
        AiChatNativeMethods.METHOD_REPLACE to NativeMethod(::replace),
        AiChatNativeMethods.METHOD_JSON_ENCODE to NativeMethod(::jsonEncode),
        AiChatNativeMethods.METHOD_JSON_GET to NativeMethod(::jsonGet),
        AiChatNativeMethods.METHOD_JSON_COUNT to NativeMethod(::jsonCount),
    )

    private fun regexGet(args: Array<NativeParam>) {
        if (args.size < REGEX_GET_ARGS) return
        val matched = runCatching {
            val match = Regex(normalizeDotNetRegex(args[1].strValue)).find(args[0].strValue)
            val group = args[2].intValue
            if (match != null && group >= 0L && group < match.groups.size.toLong()) {
                match.groups[group.toInt()]?.value.orEmpty()
            } else {
                ""
            }
        }
        args[REGEX_OUTPUT_INDEX].strValue = matched.getOrElse {
            setResult(STATUS_ARG_ERROR, "RegexGet: ${it.message.orEmpty()}")
            ""
        }
    }

    private fun replace(args: Array<NativeParam>) {
        if (args.size < REPLACE_ARGS) return
        val text = args[0].strValue
        val old = args[1].strValue
        val new = args[2].strValue
        if (old.isEmpty()) {
            setResult(STATUS_ARG_ERROR, "Replace: 查找文本不能为空")
            args[REPLACE_OUTPUT_INDEX].strValue = ""
            return
        }
        args[REPLACE_OUTPUT_INDEX].strValue = text.replace(old, new)
    }

    private fun jsonEncode(args: Array<NativeParam>) {
        if (args.size < JSON_ENCODE_ARGS) return
        args[JSON_ENCODE_OUTPUT_INDEX].strValue = PluginJsonCodec.encodeString(args[0].strValue)
        setResult(STATUS_OK, "")
    }

    private fun jsonGet(args: Array<NativeParam>) {
        if (args.size < JSON_GET_ARGS) return
        val result = runCatching {
            val root = PluginJsonCodec.parse(args[0].strValue)
            val value = PluginJsonCodec.resolvePath(root, args[1].strValue)
                ?: throw PluginJsonPathException(args[1].strValue)
            PluginJsonCodec.toText(value)
        }
        args[JSON_GET_OUTPUT_INDEX].strValue = result.getOrElse {
            setResult(STATUS_ARG_ERROR, "JsonGet: ${it.message.orEmpty()}")
            ""
        }
        if (result.isSuccess) setResult(STATUS_OK, "")
    }

    private fun jsonCount(args: Array<NativeParam>) {
        if (args.size < JSON_COUNT_ARGS) return
        val result = runCatching {
            val root = PluginJsonCodec.parse(args[0].strValue)
            val value = PluginJsonCodec.resolvePath(root, args[1].strValue)
                ?: throw PluginJsonPathException(args[1].strValue)
            when (value) {
                is PluginJson.Arr -> value.items.size.toLong()
                is PluginJson.Obj -> value.members.size.toLong()
                else -> error("目标值不是数组或对象")
            }
        }
        args[JSON_COUNT_OUTPUT_INDEX].intValue = result.getOrElse {
            setResult(STATUS_ARG_ERROR, "JsonCount: ${it.message.orEmpty()}")
            0L
        }
        if (result.isSuccess) setResult(STATUS_OK, "")
    }

    internal companion object {
        const val STATUS_OK = 0L
        const val STATUS_ARG_ERROR = 2L
        const val REGEX_GET_ARGS = 4
        const val REGEX_OUTPUT_INDEX = 3
        const val REPLACE_ARGS = 4
        const val REPLACE_OUTPUT_INDEX = 3
        const val JSON_ENCODE_ARGS = 2
        const val JSON_ENCODE_OUTPUT_INDEX = 1
        const val JSON_GET_ARGS = 3
        const val JSON_GET_OUTPUT_INDEX = 2
        const val JSON_COUNT_ARGS = 3
        const val JSON_COUNT_OUTPUT_INDEX = 2

        /** 供 `Chat` 7+ 参旧格式回填附加字段。 */
        fun legacyFieldText(root: PluginJson.Obj, name: String): String =
            root.members[name]?.let { PluginJsonCodec.toText(it) }.orEmpty()
    }
}
