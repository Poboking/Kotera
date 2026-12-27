package com.kotera.port.buildlogic

/**
 * 花括号增量的词法扫描：给「声明跨度」用，只关心一行里的真实 `{` / `}` 个数。
 *
 * 行注释、块注释、字符串（`"…"`）、字符字面量（`'…'`）里的花括号必须扣掉，
 * 否则一个 `val s = "{"` 就能把深度算歪。这里不追求完整 Kotlin 词法（跨行块注释、
 * 原始字符串 `"""` 都不处理）——数不齐的后果只是闸门退回保守档，不会造假红。
 */

/** 去掉行注释 / 块注释 / 字符串 / 字符字面量后，这一行的 (开, 闭) 花括号增量。 */
internal fun braceDelta(line: String): Pair<Int, Int> {
    var open = 0
    var close = 0
    var i = 0
    while (i < line.length) {
        i = when {
            line.startsWith("//", i) -> line.length
            line.startsWith("/*", i) -> skipBlockComment(line, i)
            line[i] == '"' -> skipQuoted(line, i, '"')
            line[i] == '\'' -> skipQuoted(line, i, '\'')
            line[i] == '{' -> {
                open++
                i + 1
            }
            line[i] == '}' -> {
                close++
                i + 1
            }
            else -> i + 1
        }
    }
    return open to close
}

/** 跳过多行注释（斜杠星号开头、星号斜杠收尾，同一行内）；行内不闭合就吃到行尾。 */
private fun skipBlockComment(line: String, from: Int): Int {
    val end = line.indexOf("*/", from + 2)
    return if (end < 0) line.length else end + 2
}

/** 跳过引号字面量（处理反斜杠转义），返回闭合引号之后的下标。 */
private fun skipQuoted(line: String, from: Int, quote: Char): Int {
    var i = from + 1
    while (i < line.length) {
        when {
            line[i] == '\\' -> i += 2
            line[i] == quote -> return i + 1
            else -> i++
        }
    }
    return i
}
