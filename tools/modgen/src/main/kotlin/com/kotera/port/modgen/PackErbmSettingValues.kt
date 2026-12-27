package com.kotera.port.modgen

/** 模块源里能查到真值的 `const val` 常量表（字符串一张、整数一张）；同名冲突的不进表。 */
internal class PackErbmConstants(val strings: Map<String, String>, val numbers: Map<String, Long>)

/** 一个 SourceFile 的全部代码行拼成一份文本（与 ModCheckSettings 的取法同形）。 */
internal fun sourceCodeText(source: SourceFile): String = source.code.joinToString("\n") { line -> line.text }

/**
 * 取值面：把实参表达式解析成真值（字符串 / 整数 / 布尔 / 候选表 / 区间）。
 *
 * 认两种来源：**纯字面量**，和**同包源码里的 `const val` 常量引用**。后者是作者惯例（骨架工程就是
 * `Keys.SETTING_*` 形态），不认它会让 --with-erbm 出来的设置页永远空表；认它只需在扫到的常量表里
 * 按末段名查（`Keys.SETTING_VOLUME` → `SETTING_VOLUME`）。
 *
 * 同名常量在一份源里出现两次及以上且取值不同 ⇒ 该名字整体不可用（不猜哪一份对）。
 * 其余形态（函数调用、条件表达式、字符串模板、运行时属性）一律返回 null，由上层判「整段设置面放弃」。
 */
internal object PackErbmSettingValues {

    /** `const val NAME: String = "…"`（无插值、无转义）。 */
    private val STRING_CONST =
        Regex("\\bconst\\s+val\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*(?::\\s*String\\s*)?=\\s*\"([^\"\\\\$]*)\"")

    /** `const val NAME: Int = 50` / `= 50L`（也接受显式 Long）。 */
    private val NUMBER_CONST =
        Regex("\\bconst\\s+val\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*(?::\\s*(?:Int|Long)\\s*)?=\\s*(-?\\d+L?)")

    /** 合法的常量引用形态（可带点号前缀，如 `Keys.SETTING_VOLUME`）。 */
    private val REFERENCE = Regex("[A-Za-z_][A-Za-z0-9_.]*")

    private const val QUOTE = '"'

    private const val QUOTE_PAIR = 2

    private const val ESCAPED_STEP = 2

    private const val LIST_PREFIX = "listOf("

    private const val RANGE_DELIMITER = ".."

    private const val RANGE_PARTS = 2

    /** 扫出整份模块的常量表（只看 `const val`；普通 val 是运行时求值，解不出）。 */
    fun constantsOf(sources: List<SourceFile>): PackErbmConstants {
        val strings = mutableMapOf<String, String>()
        val numbers = mutableMapOf<String, Long>()
        val conflicted = mutableSetOf<String>()
        for (source in sources) {
            val text = sourceCodeText(source)
            for (match in STRING_CONST.findAll(text)) {
                seat(strings, conflicted, match.groupValues[1], match.groupValues[2])
            }
            for (match in NUMBER_CONST.findAll(text)) {
                val value = match.groupValues[2].removeSuffix("L").removeSuffix("l").toLongOrNull()
                if (value != null) seat(numbers, conflicted, match.groupValues[1], value)
            }
        }
        return PackErbmConstants(strings.filterKeys { it !in conflicted }, numbers.filterKeys { it !in conflicted })
    }

    /** 常量表登记：首次录入，取值不同则整名作废（不猜哪一份对）。 */
    private fun <T> seat(map: MutableMap<String, T>, conflicted: MutableSet<String>, name: String, value: T) {
        val existing = map[name]
        when {
            name in conflicted -> Unit
            existing == null -> map[name] = value
            existing != value -> {
                conflicted += name
                map.remove(name)
            }
        }
    }

    /** 常量引用名：`a.b.C` → `C`；不是纯标识符（含运算符/括号/模板）⇒ null。 */
    fun constantName(expression: String): String? {
        val text = expression.trim()
        if (!text.matches(REFERENCE)) return null
        return text.substringAfterLast('.')
    }

    /** 字符串实参：字面量优先，其次 `const val` 字符串表。 */
    fun stringOf(expression: String, constants: PackErbmConstants): String? =
        literalString(expression) ?: constantName(expression)?.let { constants.strings[it] }

    /** 双引号字面量 → 去转义后的文本；不是字面量 / 含插值 / 含不认识的转义 ⇒ null。 */
    fun literalString(expression: String): String? {
        val text = expression.trim()
        val quoted = text.length >= QUOTE_PAIR && text.first() == QUOTE && text.last() == QUOTE
        return if (quoted) unescape(text.substring(1, text.length - 1)) else null
    }

    /** 解转义：只认反斜杠与引号两种；遇 `$`（插值）或其它转义 ⇒ null。 */
    private fun unescape(body: String): String? {
        val decoded = StringBuilder()
        var index = 0
        var failed = false
        while (index < body.length && !failed) {
            val ch = body[index]
            if (ch == '$') {
                failed = true
            } else if (ch != '\\') {
                decoded.append(ch)
                index += 1
            } else if (index + 1 >= body.length) {
                failed = true
            } else {
                val escaped = body[index + 1]
                failed = escaped != '\\' && escaped != QUOTE
                if (!failed) {
                    decoded.append(escaped)
                    index += ESCAPED_STEP
                }
            }
        }
        return if (failed) null else decoded.toString()
    }

    /** 整数实参：字面量（可带 L 后缀）优先，其次 `const val` 整数表。 */
    fun longOf(expression: String, constants: PackErbmConstants): Long? {
        val text = expression.trim().removeSuffix("L").removeSuffix("l")
        return text.toLongOrNull() ?: constantName(expression)?.let { constants.numbers[it] }
    }

    /** 布尔实参：裸 true/false 优先，其次整数常量（非 0 为真，作者惯例写法）。 */
    fun booleanOf(expression: String, constants: PackErbmConstants): Boolean? {
        val fromConstant = constantName(expression)?.let { constants.numbers[it] }
        return when (expression.trim()) {
            "true" -> true
            "false" -> false
            else -> fromConstant?.let { it != 0L }
        }
    }

    /** 枚举候选字面量：只认 `listOf("a", "b")`（元素也要能解出，空表交给 mod-api 判）。 */
    fun candidatesOf(expression: String, constants: PackErbmConstants): List<String>? {
        val text = expression.trim()
        val inner = if (text.startsWith(LIST_PREFIX) && text.endsWith(")")) {
            text.substring(LIST_PREFIX.length, text.length - 1)
        } else {
            null
        }
        val parts = inner?.let { PackErbmSettingText.splitArguments(it) } ?: return null
        val values = parts.map { stringOf(it, constants) }
        return if (values.any { it == null }) null else values.filterNotNull()
    }

    /** 区间字面量：`-5L..5L`（两半都要能解出）。 */
    fun rangeOf(expression: String, constants: PackErbmConstants): Pair<Long, Long>? {
        val halves = expression.trim().split(RANGE_DELIMITER)
        val wellFormed = halves.size == RANGE_PARTS
        val start = if (wellFormed) longOf(halves[0], constants) else null
        val end = if (wellFormed) longOf(halves[1], constants) else null
        return if (start != null && end != null) start to end else null
    }
}
