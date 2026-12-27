package com.kotera.port.core.host

import kotlin.text.CharCategory

/**
 * `java.lang.Character` 静态面的 commonMain 等价件（K1-P4 字符域族）。
 *
 * 只收 core-vm 里真实存在的调用点，语义逐条对齐 JDK 实现：
 * - [charCount] / [codePointAt] / [codePointBefore] / [codePointCount]：UTF-16 代理对走查的
 *   纯 Kotlin 版本（`String.codePointAt` 在 common stdlib 里是 internal，见 [CellWidth] 同类说明）；
 * - [getType]：Unicode 类别编号，与 `Character.getType` 的常量值同口径（UNASSIGNED=0，其余 1..18）；
 * - [isWhitespace] / [isSpaceChar]：Java 的两套空白口径（前者含控制字符、排除 NBSP 族）。
 *
 * 与 `java.lang.Character` 的**唯一**口径差异：增补平面（`cp >= 0x10000`）无法从 Kotlin 标准库
 * 取类别（[Char.category] 只覆盖 BMP），[getType] 一律返回 [UNASSIGNED]。语料与状态栏文本里
 * 的编号/组合记号全部落在 BMP（`U+0300`–`U+20D7`），该差异不可达；若将来出现增补平面组合符，
 * 补 UCD 表（TODO(verify)：触发条件 = 语料出现 U+1D165 类 Mark）。
 */
object PortChars {

    /** `Character.UNASSIGNED`。 */
    const val UNASSIGNED = 0

    /** `Character.NON_SPACING_MARK`（Mn）。 */
    const val NON_SPACING_MARK = 6

    /** `Character.ENCLOSING_MARK`（Me）。 */
    const val ENCLOSING_MARK = 7

    /** `Character.DECIMAL_DIGIT_NUMBER`（Nd）。 */
    const val DECIMAL_DIGIT_NUMBER = 9

    /** `Character.LETTER_NUMBER`（Nl）。 */
    const val LETTER_NUMBER = 10

    /** `Character.OTHER_NUMBER`（No）。 */
    const val OTHER_NUMBER = 11

    private const val SUPPLEMENTARY_CODE_POINT = 0x10000
    private const val HIGH_SURROGATE_START = 0xD800
    private const val LOW_SURROGATE_START = 0xDC00
    private const val SURROGATE_BITS = 10

    private const val TAB = 0x09
    private const val LINE_FEED = 0x0A
    private const val VERTICAL_TAB = 0x0B
    private const val FORM_FEED = 0x0C
    private const val CARRIAGE_RETURN = 0x0D
    private const val SEPARATOR_CONTROL = 0x1C
    private const val UNIT_SEPARATOR = 0x1F

    private const val NO_BREAK_SPACE = 0xA0
    private const val FIGURE_SPACE = 0x2007
    private const val NARROW_NO_BREAK_SPACE = 0x202F

    /** 单个码位占几个 UTF-16 码元（等价 `Character.charCount`）：增补平面 2，其余 1。 */
    fun charCount(codePoint: Int): Int = if (codePoint >= SUPPLEMENTARY_CODE_POINT) 2 else 1

    /**
     * [index] 处的码位（等价 `String.codePointAt`）。
     *
     * 高位代理 + 紧随低位代理才合成增补码位；孤立代理按单个码元返回自身值。
     */
    fun codePointAt(text: CharSequence, index: Int): Int {
        val high = text[index]
        if (high.isHighSurrogate() && index + 1 < text.length) {
            val low = text[index + 1]
            if (low.isLowSurrogate()) {
                return SUPPLEMENTARY_CODE_POINT +
                    ((high.code - HIGH_SURROGATE_START) shl SURROGATE_BITS) +
                    (low.code - LOW_SURROGATE_START)
            }
        }
        return high.code
    }

    /**
     * [index] 前一个码位（等价 `Character.codePointBefore`）。
     *
     * [index] 是「码位之后」的位置；低位代理 + 紧邻高位代理才合成增补码位。
     */
    fun codePointBefore(text: CharSequence, index: Int): Int {
        val low = text[index - 1]
        if (low.isLowSurrogate() && index - 2 >= 0) {
            val high = text[index - 2]
            if (high.isHighSurrogate()) {
                return SUPPLEMENTARY_CODE_POINT +
                    ((high.code - HIGH_SURROGATE_START) shl SURROGATE_BITS) +
                    (low.code - LOW_SURROGATE_START)
            }
        }
        return low.code
    }

    /** `[begin, end)` 区间内的码位个数（等价 `Character.codePointCount`）。 */
    fun codePointCount(text: CharSequence, begin: Int, end: Int): Int {
        var count = end - begin
        var i = begin
        while (i < end - 1) {
            if (text[i].isHighSurrogate() && text[i + 1].isLowSurrogate()) {
                count--
                i += 2
            } else {
                i++
            }
        }
        return count
    }

    /**
     * Unicode 类别编号（等价 `Character.getType`）。
     *
     * Kotlin [CharCategory] 的枚举序（`UNASSIGNED` 起、`ordinal` 0..29）与 JDK
     * `Character` 常量值同序，`ordinal` 直接就是常量值；不能再 `+ 1`，否则
     * `OTHER_LETTER`（5）会被误判成 `NON_SPACING_MARK`（6），CJK/假名的步进被归零。
     */
    fun getType(codePoint: Int): Int {
        if (codePoint < 0 || codePoint >= SUPPLEMENTARY_CODE_POINT) return UNASSIGNED
        val category = codePoint.toChar().category
        return if (category == CharCategory.UNASSIGNED) UNASSIGNED else category.ordinal
    }

    /**
     * 等价 `Character.isSpaceChar`：Unicode 的 Zs / Zl / Zp 三类（**包含** NBSP 族）。
     *
     * 与 [PortNumberFormat.isSpaceSeparator] 的区别：后者只收 Zs 且是「数字格式面」的专用
     * 判据；本函数是 JDK 同名函数的完整口径（含 Zl / Zp）。
     */
    fun isSpaceChar(codePoint: Int): Boolean {
        if (codePoint < 0 || codePoint >= SUPPLEMENTARY_CODE_POINT) return false
        return when (codePoint.toChar().category) {
            CharCategory.SPACE_SEPARATOR,
            CharCategory.LINE_SEPARATOR,
            CharCategory.PARAGRAPH_SEPARATOR,
            -> true

            else -> false
        }
    }

    /**
     * 等价 `Character.isWhitespace`：空白分隔符（同 [isSpaceChar]）**排除** NBSP / U+2007 /
     * U+202F，外加 `\t \n \u000B \f \r` 与 `U+001C`–`U+001F`。
     */
    fun isWhitespace(codePoint: Int): Boolean = when (codePoint) {
        TAB, LINE_FEED, VERTICAL_TAB, FORM_FEED, CARRIAGE_RETURN,
        in SEPARATOR_CONTROL..UNIT_SEPARATOR,
        -> true

        NO_BREAK_SPACE, FIGURE_SPACE, NARROW_NO_BREAK_SPACE -> false

        else -> isSpaceChar(codePoint)
    }
}
