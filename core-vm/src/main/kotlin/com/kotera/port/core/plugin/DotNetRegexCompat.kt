package com.kotera.port.core.plugin

/**
 * 把 .NET 正则的字符类写法改写成 JVM `Pattern` 语义等价的形状。
 *
 * 261220 上游 `AI_TTS.ERB:85` 的 `RegexGet` 用 `(?s)[[]JA[]](.*?)[[]/JA[]]` 抽日文段：
 * .NET `Regex` 里字符类不嵌套，`[` 与紧跟 `[` 的 `]` 在类内都是字面量；而 JVM `Pattern`
 * 支持嵌套字符类（`[[a-z][0-9]]`），于是 `[[]` 被读成「外层类里嵌一个类」、`[]]` 直接
 * 报 `PatternSyntaxException: Unclosed character class`，`RegexGet` 变成状态 2 输出空串。
 *
 * 本函数按 .NET 的字符类边界（`[` 或 `[^` 之后的首个 `]` 仍是字面量，其后首个 `]` 收尾）
 * 重写类内字符：类内 `[` 一律写成 `\[`，类首 `]` 写成 `\]`，转义序列与其余字符原样保留。
 */
internal fun normalizeDotNetRegex(pattern: String): String {
    val out = StringBuilder(pattern.length + EXTRA_CAPACITY)
    var i = 0
    while (i < pattern.length) {
        val c = pattern[i]
        if (c == '\\' && i + 1 < pattern.length) {
            out.append(c).append(pattern[i + 1])
            i += 2
        } else if (c == '[') {
            i = appendCharClass(pattern, i, out)
        } else {
            out.append(c)
            i++
        }
    }
    return out.toString()
}

/** 从下标 [start] 的 `[` 起，按 .NET 口径重写一个字符类，返回类结束后的下一个下标。 */
private fun appendCharClass(pattern: String, start: Int, out: StringBuilder): Int {
    out.append('[')
    var i = start + 1
    if (i < pattern.length && pattern[i] == '^') {
        out.append('^')
        i++
    }
    if (i < pattern.length && pattern[i] == ']') {
        out.append("\\]")
        i++
    }
    while (i < pattern.length) {
        val ch = pattern[i]
        if (ch == '\\' && i + 1 < pattern.length) {
            out.append(ch).append(pattern[i + 1])
            i += 2
        } else if (ch == ']') {
            out.append(ch)
            return i + 1
        } else {
            out.append(if (ch == '[') "\\[" else ch.toString())
            i++
        }
    }
    return i
}

private const val EXTRA_CAPACITY = 8
