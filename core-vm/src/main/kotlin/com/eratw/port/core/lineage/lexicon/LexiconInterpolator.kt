package com.eratw.port.core.lineage.lexicon

/**
 * `$L(name)` 字符串插值原语（L4.2 薄层第三片）：模板 + 参数表 → 纯字符串。
 *
 * **只出字符串，不接字节码**（接字节码归 W2.5）；不查词库、不消费随机流——词库抽取由调用方
 * 先用 [LexiconDraw] 取好值放进 [args]，本类只做替换。职责单一，避免抽取/插值两套语义耦合。
 *
 * 语法：`$L(name)`，`name` = `[A-Za-z0-9_]+`；`$` 后非 `L(` 视为普通字符原样保留（与既有
 * 语料里的其他 `$` 用法共存，不误伤）。缺 `)` / 空 name / [args] 无此键 ⇒ [IllegalArgumentException]
 * fail-closed，**不静默留空、不吐原文**——静默会把缺参藏进看似正常的字符串。
 */
object LexiconInterpolator {
    private const val START = "\$L("
    private const val END = ')'
    private const val PREFIX_LENGTH = 3 // "$L(" 三字符

    /**
     * 把模板中的 `$L(name)` 替换为 [args][name]。
     *
     * @return 插值结果；模板无任何 `$L(` 时**返回入参同一引用**（关态零分配，判据⑤）。
     * @throws IllegalArgumentException 原语语法残缺或参数缺失。
     */
    fun interpolate(template: String, args: Map<String, String>): String {
        if (!template.contains(START)) return template // 关态零分配：无原语直接复用原串
        val out = StringBuilder(template.length)
        var cursor = 0
        while (cursor < template.length) {
            val found = template.indexOf(START, cursor)
            if (found < 0) {
                out.append(template, cursor, template.length)
                break
            }
            out.append(template, cursor, found)
            val close = template.indexOf(END, found + PREFIX_LENGTH)
            require(close > found + PREFIX_LENGTH) {
                "词库插值原语未闭合：位置 $found（缺 `)` 或空 name）"
            }
            val name = template.substring(found + PREFIX_LENGTH, close)
            require(name.isNotEmpty() && name.all(::isNameChar)) {
                "词库插值原语 name 非法：`$name`（只许 [A-Za-z0-9_]）"
            }
            val value = args[name] ?: throw IllegalArgumentException(
                "词库插值缺参：`$name`（模板位置 $found；args 未提供，fail-closed 不留空）",
            )
            out.append(value)
            cursor = close + 1
        }
        return out.toString()
    }

    private fun isNameChar(c: Char): Boolean =
        c == '_' || c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9'
}
