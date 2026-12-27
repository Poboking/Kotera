package com.kotera.port.core.host

/**
 * 数字展示面的 commonMain 辅助件（K1-P1a）。
 *
 * 只收清单里真实存在的调用点，不预设通用用途：
 * - [hexUpper6]：HtmlMethods 的 `String.format(Locale.ROOT, "%06X", rgb and 0xFFFFFF)`；
 * - [NumberCulture] + [NumberCulture.ROOT]：FloatConversion 对 `DecimalFormatSymbols`
 *   （小数点 / 分组分隔 / 负号 / NaN / 无穷符号）的文化符号读取；
 * - [isSpaceSeparator]：FloatConversion 对 `Character.isSpaceChar`（Unicode Zs 空格分隔符）的判定；
 * - [PortDecimal]：PureMethods 自定义数字格式里 `BigDecimal` / `BigInteger` 的缩放与 HALF_UP 舍入面。
 *
 * 本文件全部纯 Kotlin，不引用任何 JVM 类型（纯度闸判据三）。
 */
object PortNumberFormat {

    /** 24 位 RGB 掩码（0xRRGGBB），hex 展示前先与它按位与。 */
    const val RGB_24BIT_MASK: Int = 0xFFFFFF

    /** 十六进制基数（Integer.toString 的 radix）。 */
    const val HEX_RADIX: Int = 16

    private const val HEX_WIDTH = 6

    /**
     * 0xRRGGBB → 6 位大写十六进制，不足前补零；等价
     * `String.format(Locale.ROOT, "%06X", rgb and 0xFFFFFF)`。
     *
     * 入参先按 24 位掩码（`and RGB_24BIT_MASK`），故负数/超宽值也只取低 24 位；结果恒为 6 个
     * 大写十六进制字符（值 ≥ 0x1000000 时掩码后不可能发生）。
     */
    fun hexUpper6(rgb: Int): String {
        val raw = (rgb and RGB_24BIT_MASK).toString(HEX_RADIX).uppercase()
        return if (raw.length >= HEX_WIDTH) raw else "0".repeat(HEX_WIDTH - raw.length) + raw
    }

    /**
     * Unicode Zs 类别空格分隔符判定，替代 JVM `Character.isSpaceChar`。
     *
     * 覆盖 Zs 全部码点：U+0020、U+00A0、U+1680、U+2000..U+200A、U+202F、U+205F、U+3000。
     * 这些字符在 commonMain 没有 `Character.getType` 可取，故按码点区间精确枚举。
     */
    private const val ZS_SPACE = 0x20
    private const val ZS_NO_BREAK_SPACE = 0xA0
    private const val ZS_OGHAM_SPACE = 0x1680
    private const val ZS_NARROW_NO_BREAK_SPACE = 0x202F
    private const val ZS_MEDIUM_MATHEMATICAL_SPACE = 0x205F
    private const val ZS_IDEOGRAPHIC_SPACE = 0x3000

    private val zsCodePoints: IntArray = intArrayOf(
        ZS_SPACE, ZS_NO_BREAK_SPACE, ZS_OGHAM_SPACE,
        ZS_NARROW_NO_BREAK_SPACE, ZS_MEDIUM_MATHEMATICAL_SPACE, ZS_IDEOGRAPHIC_SPACE,
    )

    private const val ZS_RANGE_START = 0x2000
    private const val ZS_RANGE_END = 0x200A

    fun isSpaceSeparator(c: Char): Boolean =
        c.code in zsCodePoints || c.code in ZS_RANGE_START..ZS_RANGE_END
}

/**
 * 数字解析用的文化符号集（commonMain 替代 `java.text.DecimalFormatSymbols`）。
 *
 * commonMain 没有 `Locale` / `DecimalFormatSymbols`；当前只落 ROOT/Invariant 一套符号
 * （`.` / `,` / `-` / `NaN` / `∞`）。FloatConversion 原按 `Locale.getDefault()` 取符号，
 * 语料侧该解析函数 0 调用、无测试；非 ROOT 文化的注入待后续端口化（见 K1-P1a 交付报告）。
 */
data class NumberCulture(
    val decimalSeparator: Char,
    val groupingSeparator: Char,
    val minusSign: Char,
    val nanSymbol: String,
    val infinitySymbol: String,
) {
    companion object {
        /** JVM `Locale.ROOT` / .NET InvariantCulture 的数字符号。 */
        val ROOT: NumberCulture = NumberCulture(
            decimalSeparator = '.',
            groupingSeparator = ',',
            minusSign = '-',
            nanSymbol = "NaN",
            infinitySymbol = "∞",
        )
    }
}

/**
 * 纯 Kotlin 非负十进制值，替代 `java.math.BigDecimal` / `java.math.BigInteger` 在
 * PureMethods 自定义数字格式（TOSTR 自定义段）里的缩放 / 舍入面。
 *
 * 输入只来自 Long 绝对值；所有乘除都是 10 的幂（百分/千分放大、千分逗号左移、小数点移动），
 * 故用「规范数字串 + 小数位 scale」精确表示，全程不经过 Double，避免长整数精度损失。
 * 仅覆盖 PureMethods 实际用到的运算，不做通用十进制库。
 *
 * 表示不变量：[digits] 为无前导零（"0" 除外）的非负整数数字串；[scale] 恒 ≥ 0，
 * 值 = digits / 10^scale。
 */
internal class PortDecimal private constructor(
    private val digits: String,
    private val scale: Int,
) {
    init {
        require(scale >= 0) { "scale 不能为负：$scale" }
    }

    /** 非负值的符号：零为 0，否则 1（对应 BigDecimal.signum）。 */
    val signum: Int get() = if (digits == "0") 0 else 1

    /** 有效数字位数（对应 BigDecimal.precision；零为 1）。 */
    val precision: Int get() = digits.length

    /** 小数位数（对应 BigDecimal.scale）。 */
    val decimalScale: Int get() = scale

    /** 乘 10^[power]（对应 `multiply(BigDecimal(100).pow(p))` 一类 10 的幂放大）。 */
    fun multiplyPowerOf10(power: Int): PortDecimal {
        require(power >= 0)
        if (digits == "0" || power == 0) return this
        return PortDecimal(digits + "0".repeat(power), scale)
    }

    /** 小数点左移 [places] 位（对应 movePointLeft；scale 增大）。 */
    fun movePointLeft(places: Int): PortDecimal {
        require(places >= 0)
        return if (places == 0) this else PortDecimal(digits, scale + places)
    }

    /**
     * 小数点右移 [places] 位（对应 movePointRight；scale 减小）。
     * [places] 为负时等价左移（指数段 `intDigits - point` 可能为负）。
     */
    fun movePointRight(places: Int): PortDecimal = when {
        places >= 0 -> {
            if (places == 0) return this
            val newScale = scale - places
            if (newScale >= 0) PortDecimal(digits, newScale)
            else PortDecimal(digits + "0".repeat(-newScale), 0)
        }
        else -> movePointLeft(-places)
    }

    /**
     * 舍入到 [newScale] 位小数，非负值按 HALF_UP（第 newScale+1 位 ≥ 5 进位）。
     * [newScale] 大于当前 scale 时补零（对应 setScale 补尾零，保留显示宽度）。
     */
    fun setScaleHalfUp(newScale: Int): PortDecimal {
        require(newScale >= 0)
        val result = when {
            newScale == scale -> this
            newScale > scale -> PortDecimal(digits + "0".repeat(newScale - scale), newScale)
            else -> {
                // newScale < scale：把数字串补前导零到至少 1 位整数，再按小数位切分。
                val padded = digits.padStart(scale + 1, '0')
                val intLen = padded.length - scale
                val intPart = padded.substring(0, intLen)
                val fracPart = padded.substring(intLen)
                val kept = intPart + fracPart.substring(0, newScale)
                val roundDigit = fracPart[newScale]
                val incremented = if (roundDigit >= '5') addOne(kept) else kept
                PortDecimal(normalizeLeadingZeros(incremented), newScale)
            }
        }
        return result
    }

    /** 按数值比较（对齐到同一 scale 后比数字串长度与字典序）。 */
    fun compareTo(other: PortDecimal): Int {
        val commonScale = maxOf(scale, other.scale)
        val a = if (scale < commonScale) digits + "0".repeat(commonScale - scale) else digits
        val b = if (other.scale < commonScale) other.digits + "0".repeat(commonScale - other.scale) else other.digits
        return when {
            a.length != b.length -> a.length.compareTo(b.length)
            else -> a.compareTo(b)
        }
    }

    /** 无指数十进制串（对应 toPlainString；scale=0 时即整数串）。 */
    fun toPlainString(): String = when {
        scale == 0 -> digits
        scale >= digits.length -> "0." + "0".repeat(scale - digits.length) + digits
        else -> {
            val cut = digits.length - scale
            digits.substring(0, cut) + "." + digits.substring(cut)
        }
    }

    companion object {
        val ZERO: PortDecimal = PortDecimal("0", 0)

        /** 从 Long 绝对值构造（安全处理 Long.MIN_VALUE，其 abs 会溢出）。 */
        fun fromAbsLong(value: Long): PortDecimal {
            val absDigits = if (value == Long.MIN_VALUE) {
                "9223372036854775808"
            } else {
                kotlin.math.abs(value).toString()
            }
            return PortDecimal(absDigits, 0)
        }

        /** 10^[power]（对应 `BigDecimal.ONE.movePointRight(power)` 的进位上限）。 */
        fun onePowerOf10(power: Int): PortDecimal =
            PortDecimal("1" + "0".repeat(power), 0)
    }
}

/** 十进制数字串加一（含全 9 进位），返回可能多一位的结果。 */
private fun addOne(s: String): String {
    val chars = s.toCharArray()
    var i = chars.size - 1
    while (i >= 0 && chars[i] == '9') {
        chars[i] = '0'
        i--
    }
    if (i >= 0) {
        chars[i] = (chars[i] + 1).toChar()
        return chars.concatToString()
    }
    return "1" + chars.concatToString()
}

/** 去掉前导零但至少保留一个 "0"（舍入结果规范化，尾零由 scale 保留）。 */
private fun normalizeLeadingZeros(s: String): String {
    val trimmed = s.trimStart('0')
    return if (trimmed.isEmpty()) "0" else trimmed
}
