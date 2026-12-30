package com.kotera.port.core.plugin

/**
 * 插件 JSON 域的最小值模型 + 解析/编码器（core 纯 JVM，无第三方依赖）。
 *
 * 覆盖 `ChatCallSharp` 的 `JsonEncode` / `JsonGet` / `JsonCount` 与 `Chat` 的响应
 * 提取（`choices[0].message.content`）所需的全部能力：
 * - 严格 JSON 解析（字符串转义含 `\uXXXX`、数字原文保留、对象成员序保留）；
 * - 紧凑序列化（对象/数组回读为原文文本）；
 * - JSON 字符串字面量编码（`JsonEncode` 出参）；
 * - 路径解析（`data[0].id` 形态，与上游 `JsonTools.TryResolve` 同口径）。
 *
 * 不追求 RFC 全特性（如超大指数、NaN），但拒绝非法输入并给出可读错误。
 */
internal sealed interface PluginJson {
    data object Null : PluginJson
    data class Bool(val value: Boolean) : PluginJson
    data class Num(val raw: String) : PluginJson
    data class Str(val value: String) : PluginJson
    data class Arr(val items: List<PluginJson>) : PluginJson
    data class Obj(val members: Map<String, PluginJson>) : PluginJson
}

/** JSON 解析失败（带偏移量，便于定位上游返回体）。 */
internal class PluginJsonParseException(message: String) : Exception(message)

/** 路径解析失败（上游文案：`找不到 JSON 路径：<path>`）。 */
internal class PluginJsonPathException(path: String) : Exception("找不到 JSON 路径：$path")

/** 紧凑 JSON 编解码 + 路径解析（无状态对象，线程安全）。 */
internal object PluginJsonCodec {

    private const val MAX_DEPTH = 128
    private const val UNICODE_HEX_LEN = 4
    private const val HEX_RADIX = 16

    fun parse(text: String): PluginJson {
        val parser = Parser(text)
        val value = parser.parseValue(0)
        parser.skipWhitespace()
        if (!parser.atEnd()) parser.fail("JSON 末尾存在多余字符")
        return value
    }

    /** 序列化为紧凑 JSON（对象成员按插入序输出）。 */
    fun stringify(value: PluginJson): String = when (value) {
        is PluginJson.Null -> "null"
        is PluginJson.Bool -> if (value.value) "true" else "false"
        is PluginJson.Num -> value.raw
        is PluginJson.Str -> encodeString(value.value)
        is PluginJson.Arr -> value.items.joinToString(",", "[", "]") { stringify(it) }
        is PluginJson.Obj -> value.members.entries.joinToString(",", "{", "}") { (k, v) ->
            encodeString(k) + ":" + stringify(v)
        }
    }

    /** JSON 字符串字面量（含首尾双引号）：`JsonEncode` 的语义。 */
    fun encodeString(value: String): String = buildString(value.length + 2) {
        append('"')
        for (ch in value) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch < ' ') {
                    append("\\u")
                    append(ch.code.toString(HEX_RADIX).padStart(UNICODE_HEX_LEN, '0'))
                } else {
                    append(ch)
                }
            }
        }
        append('"')
    }

    /** 值 → 文本：字符串取原值，其余取 JSON 原文（上游 `JsonTools.ToText` 同口径）。 */
    fun toText(value: PluginJson): String = when (value) {
        is PluginJson.Str -> value.value
        else -> stringify(value)
    }

    /**
     * 路径解析：支持 `data[0].id`、`choices[0].message.content`、空串 / `$` / `.`（根）。
     *
     * 与上游正则 `(?:^|\.)([^\.\[\]]+)` 与 `\[(\d+)\]` 的消费方式等价：
     * 段与段之间用 `.` 或紧邻的 `[n]` 分隔，任何未消费完或语法不对的路径一律判失败。
     */
    fun resolvePath(root: PluginJson, path: String): PluginJson? {
        if (path.isBlank() || path == "$" || path == ".") return root
        var current: PluginJson? = root
        var i = 0
        while (i < path.length && current != null) {
            val step = if (path[i] == '[') {
                resolveBracket(current, path, i)
            } else {
                resolveKey(current, path, i)
            }
            current = step?.value
            i = step?.nextIndex ?: path.length
        }
        return current
    }

    private data class Step(val value: PluginJson, val nextIndex: Int)

    /** 解析 `[n]` 下标段，返回新值与消费后的下标。 */
    private fun resolveBracket(current: PluginJson, path: String, start: Int): Step? {
        val close = path.indexOf(']', start + 1)
        val digits = if (close > start + 1) path.substring(start + 1, close) else ""
        val valid = digits.isNotEmpty() && digits.all { it in '0'..'9' }
        val index = if (valid) digits.toIntOrNull() else null
        val item = index?.let { (current as? PluginJson.Arr)?.items?.getOrNull(it) }
        return item?.let { Step(it, close + 1) }
    }

    /** 解析 `.key` 或首段 `key`，返回新值与消费后的下标。 */
    private fun resolveKey(current: PluginJson, path: String, start: Int): Step? {
        var i = start
        if (path[i] == '.') i++
        val keyStart = i
        while (i < path.length && !isPathSeparator(path[i])) i++
        val obj = current as? PluginJson.Obj
        val value = if (i > keyStart && obj != null) obj.members[path.substring(keyStart, i)] else null
        return value?.let { Step(it, i) }
    }

    private fun isPathSeparator(ch: Char): Boolean = ch == '.' || ch == '[' || ch == ']'

    /** 递归下降解析器（单次解析一个实例，不共享状态）。 */
    private class Parser(private val src: String) {
        private var pos = 0

        fun atEnd(): Boolean = pos >= src.length

        fun fail(message: String): Nothing {
            throw PluginJsonParseException("$message（偏移 $pos）")
        }

        fun skipWhitespace() {
            while (pos < src.length && src[pos] in WHITESPACE) pos++
        }

        fun parseValue(depth: Int): PluginJson {
            if (depth > MAX_DEPTH) fail("JSON 嵌套过深")
            skipWhitespace()
            if (pos >= src.length) fail("JSON 意外结束")
            return when (val ch = src[pos]) {
                '{' -> parseObject(depth)
                '[' -> parseArray(depth)
                '"' -> PluginJson.Str(parseString())
                't' -> parseLiteral("true", PluginJson.Bool(true))
                'f' -> parseLiteral("false", PluginJson.Bool(false))
                'n' -> parseLiteral("null", PluginJson.Null)
                '-', in '0'..'9' -> {
                    val (raw, next) = JsonNumber.parse(src, pos)
                    pos = next
                    PluginJson.Num(raw)
                }
                else -> fail("非法字符 '$ch'")
            }
        }

        private fun parseLiteral(word: String, value: PluginJson): PluginJson {
            if (!src.startsWith(word, pos)) fail("非法字面量")
            pos += word.length
            return value
        }

        private fun parseObject(depth: Int): PluginJson {
            pos++ // '{'
            val members = LinkedHashMap<String, PluginJson>()
            skipWhitespace()
            if (pos < src.length && src[pos] == '}') {
                pos++
                return PluginJson.Obj(members)
            }
            while (true) {
                skipWhitespace()
                if (pos >= src.length || src[pos] != '"') fail("对象键必须是字符串")
                val key = parseString()
                skipWhitespace()
                if (pos >= src.length || src[pos] != ':') fail("对象键后缺少 ':'")
                pos++
                members[key] = parseValue(depth + 1)
                skipWhitespace()
                if (pos >= src.length) fail("对象未闭合")
                when (src[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return PluginJson.Obj(members)
                    }
                    else -> fail("对象成员之间缺少 ',' 或 '}'")
                }
            }
        }

        private fun parseArray(depth: Int): PluginJson {
            pos++ // '['
            val items = ArrayList<PluginJson>()
            skipWhitespace()
            if (pos < src.length && src[pos] == ']') {
                pos++
                return PluginJson.Arr(items)
            }
            while (true) {
                items.add(parseValue(depth + 1))
                skipWhitespace()
                if (pos >= src.length) fail("数组未闭合")
                when (src[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return PluginJson.Arr(items)
                    }
                    else -> fail("数组元素之间缺少 ',' 或 ']'")
                }
            }
        }

        private fun parseString(): String {
            pos++ // 起始引号
            val out = StringBuilder()
            while (pos < src.length) {
                val ch = src[pos++]
                when {
                    ch == '"' -> return out.toString()
                    ch == '\\' -> appendEscape(out)
                    ch < ' ' -> fail("字符串中存在未转义控制字符")
                    else -> out.append(ch)
                }
            }
            fail("字符串未闭合")
        }

        private fun appendEscape(out: StringBuilder) {
            if (pos >= src.length) fail("字符串转义未结束")
            when (val esc = src[pos++]) {
                '"' -> out.append('"')
                '\\' -> out.append('\\')
                '/' -> out.append('/')
                'b' -> out.append('\b')
                'f' -> out.append('\u000C')
                'n' -> out.append('\n')
                'r' -> out.append('\r')
                't' -> out.append('\t')
                'u' -> out.append(parseUnicodeEscape())
                else -> fail("非法转义 \\$esc")
            }
        }

        private fun parseUnicodeEscape(): Char {
            if (pos + UNICODE_HEX_LEN > src.length) fail("\\u 转义不足 $UNICODE_HEX_LEN 位")
            val hex = src.substring(pos, pos + UNICODE_HEX_LEN)
            val code = hex.toIntOrNull(HEX_RADIX) ?: fail("非法 \\u 转义：$hex")
            pos += UNICODE_HEX_LEN
            return code.toChar()
        }

        private companion object {
            const val WHITESPACE = " \t\n\r"
        }
    }
}

/** 无状态数字扫描：返回数字原文与消费后的下标，失败带偏移报错。 */
private object JsonNumber {

    fun parse(src: String, start: Int): Pair<String, Int> {
        var pos = start
        if (pos < src.length && src[pos] == '-') pos++
        pos = integerPart(src, pos)
        pos = fraction(src, pos)
        pos = exponent(src, pos)
        return src.substring(start, pos) to pos
    }

    private fun integerPart(src: String, pos: Int): Int {
        if (pos >= src.length) fail("数字不完整", pos)
        return when (src[pos]) {
            '0' -> pos + 1
            in '1'..'9' -> digits(src, pos)
            else -> fail("非法数字", pos)
        }
    }

    private fun fraction(src: String, pos: Int): Int =
        if (pos < src.length && src[pos] == '.') {
            val afterDot = pos + 1
            if (afterDot >= src.length || src[afterDot] !in '0'..'9') fail("小数点后缺少数字", afterDot)
            digits(src, afterDot)
        } else {
            pos
        }

    private fun exponent(src: String, pos: Int): Int =
        if (pos < src.length && (src[pos] == 'e' || src[pos] == 'E')) {
            var next = pos + 1
            if (next < src.length && (src[next] == '+' || src[next] == '-')) next++
            if (next >= src.length || src[next] !in '0'..'9') fail("指数部分缺少数字", next)
            digits(src, next)
        } else {
            pos
        }

    private fun digits(src: String, pos: Int): Int {
        var next = pos
        while (next < src.length && src[next] in '0'..'9') next++
        return next
    }

    private fun fail(message: String, pos: Int): Nothing =
        throw PluginJsonParseException("$message（偏移 $pos）")
}
