package com.kotera.port.modgen

/**
 * 声明调用的**文本扫描面**：从 `<kind>(...)` 的左括号处取出实参列表。
 *
 * 只做括号/字符串/顶层逗号这三件事，不认识任何设置语义——语义在 [PackErbmSettingDecls]。
 * 字符串里的逗号与括号不算分隔符（`strSetting("a,b")` 是一个实参），转义反斜杠不终止字符串。
 */
internal object PackErbmSettingText {

    private const val STRING_DELIMITER = '"'

    private const val OPENING = '('

    private const val CLOSING = ')'

    /** 转义跳过的字符数（反斜杠 + 被转义字符）。 */
    private const val ESCAPED_STEP = 2

    /** 取左括号之后到配对右括号之间的实参列表；括号不配对 ⇒ null。 */
    fun argumentsOf(text: String, openIndex: Int): List<String>? {
        val inner = innerOf(text, openIndex) ?: return null
        return splitArguments(inner)
    }

    /** 顶层逗号切分（跳过字符串与嵌套括号/方括号）；不配对 ⇒ null。 */
    fun splitArguments(inner: String): List<String>? = ArgumentsScanner().split(inner)

    /** 左括号之内到配对右括号之间的原文；不配对 ⇒ null。 */
    private fun innerOf(text: String, openIndex: Int): String? {
        var depth = 0
        var index = openIndex
        while (index < text.length) {
            val ch = text[index]
            when {
                ch == STRING_DELIMITER -> index = endOfString(text, index)
                ch == OPENING -> depth += 1
                ch == CLOSING -> {
                    depth -= 1
                    if (depth == 0) return text.substring(openIndex + 1, index)
                }
            }
            index += 1
        }
        return null
    }

    /** 字符串字面量的结束引号下标（越过转义）；到结尾仍未闭合 ⇒ 返回末尾下标。 */
    private fun endOfString(text: String, start: Int): Int {
        var index = start + 1
        while (index < text.length && text[index] != STRING_DELIMITER) {
            index += if (text[index] == '\\') ESCAPED_STEP else 1
        }
        return index
    }

    /** 逐字符推进的切分器：状态全在字段上（每段都短，复杂度不堆在一个函数里）。 */
    private class ArgumentsScanner {

        private val parts = mutableListOf<String>()

        private val part = StringBuilder()

        private var depth = 0

        private var inString = false

        private var index = 0

        fun split(inner: String): List<String>? {
            while (index < inner.length) consume(inner)
            return finish()
        }

        private fun consume(inner: String) {
            val ch = inner[index]
            if (inString) {
                consumeInString(inner, ch)
            } else {
                consumeOutside(ch)
            }
            index += 1
        }

        /** 字符串内：整段原样抄进当前实参，转义对一起抄（否则反斜杠引号会被当成结束引号）。 */
        private fun consumeInString(inner: String, ch: Char) {
            part.append(ch)
            when {
                ch == '\\' && index + 1 < inner.length -> {
                    part.append(inner[index + 1])
                    index += 1
                }
                ch == STRING_DELIMITER -> inString = false
            }
        }

        private fun consumeOutside(ch: Char) {
            when (ch) {
                STRING_DELIMITER -> {
                    inString = true
                    part.append(ch)
                }
                OPENING, '[' -> {
                    depth += 1
                    part.append(ch)
                }
                CLOSING, ']' -> {
                    depth -= 1
                    part.append(ch)
                }
                ',' -> if (depth == 0) cutPart() else part.append(ch)
                else -> part.append(ch)
            }
        }

        private fun cutPart() {
            parts += part.toString().trim()
            part.clear()
        }

        private fun finish(): List<String>? {
            if (inString || depth != 0) return null
            val tail = part.toString().trim()
            if (tail.isNotEmpty() || parts.isNotEmpty()) parts += tail
            return parts.filter { it.isNotEmpty() }
        }
    }
}
