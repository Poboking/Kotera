package com.eratw.port.core.expr

import java.math.BigDecimal
import java.math.BigInteger
import kotlin.math.abs

/**
 * .NET 无参 `double.ToString()`（默认 "G" 最短回环）的 Kotlin/JVM 实现 —— core-vm
 * 浮点字符串化出口的唯一口径。
 *
 * ## C# 语义锚
 * - `Emuera/Program.cs:57-58`：进程启动即把 `CultureInfo.CurrentCulture` 与
 *   `CultureInfo.DefaultThreadCurrentCulture` 设为 `InvariantCulture` ⇒ 4.981 运行期
 *   所有无参 `double.ToString()` 都按 Invariant 数字规则输出（小数点 `.`、负号 `-`、
 *   `NaN`、`Infinity` / `-Infinity`），即 [DotNetDoubleCulture.INVARIANT]。
 * - `Emuera/Runtime/Script/Data/StrForm.cs:236-237`：`FormatCurlyBrace` 对
 *   `EraType.Float` 调 `GetFloatValue(exm).ToString()`（PRINTFORM 的 `{}`）。
 * - `Emuera/Runtime/Script/Statements/Expression/Term.cs:139`：`SingleFloatTerm.ToString()`
 *   的 `fValue.ToString()`。
 *
 * ## 输出布局
 * 与 Rust 侧 `crates/eratw-vm-exec/src/real_format.rs` 及 .NET "G" 一致：最短可回环有效
 * 数字；十进制指数在 -4..16 用定点，否则科学计数 `d[.ddd]E±NN`（指数至少两位）；
 * `-0.0` → `-0`。oracle `crates/eratw-vm-exec/tests/oracle/double_fmt_vectors.tsv`
 * （2749 例 × 4 culture）逐字节对拍。
 *
 * ## 算法
 * 1. 非有限值与 ±0 单独处理；NaN 与 ±Inf 的符号名跟随 [DotNetDoubleCulture]。
 * 2. 有限非零值取 `BigDecimal(value)` 的**精确**十进制展开（二进制 double 的十进制展开
 *    有限），从 1 位有效数字起逐位试：每位数取精确值前 n 位的下界/上界两个候选，
 *    用 `Double.parseDouble`（IEEE 正确舍入）回读，判定是否仍等于原 double。
 * 3. 上下界同时回读成功时取离精确值更近者；等距时取末位为偶数的候选（.NET/Ryu 的
 *    tie-break；oracle `rand_0797` 钉死：`785902906929085.75` → `785902906929085.8`）。
 * 4. 选中的有效数字与指数按 .NET "G" 布局渲染；小数点按 culture 的 decimalSeparator 替换。
 *
 * 注：JVM `Double.toString()`（JDK 17）在 2749 例 oracle 上有 9 例数字位不同
 * （`5E-324` 写成 `4.9E-324`、`1e23` 写成 `9.999999999999999E22`、5 例多一位尾数），
 * 故不能解析 JVM 规范串取数字，只能逐位回读判定。
 */
data class DotNetDoubleCulture(
    val decimalSeparator: Char,
    val nanSymbol: String,
    val positiveInfinitySymbol: String,
    val negativeInfinitySymbol: String,
) {
    /** 只替换小数点符号，其余符号保持原文化（供宿主当前文化的 decimal 分隔符接入）。 */
    fun withDecimalSeparator(separator: Char): DotNetDoubleCulture = copy(decimalSeparator = separator)

    companion object {
        /** 4.981 进程级 InvariantCulture（`Program.cs:57-58`）下的 `double.ToString()` 输出。 */
        val INVARIANT = DotNetDoubleCulture('.', "NaN", "Infinity", "-Infinity")

        /** oracle `double_fmt_vectors.tsv` 的 en_us 行实测：±Inf 为 `∞`/`-∞`。 */
        val EN_US = DotNetDoubleCulture('.', "NaN", "∞", "-∞")

        /** oracle ja_jp 行（与 en_us 同形）。 */
        val JA_JP = DotNetDoubleCulture('.', "NaN", "∞", "-∞")

        /** oracle zh_cn 行（与 en_us 同形）。 */
        val ZH_CN = DotNetDoubleCulture('.', "NaN", "∞", "-∞")
    }
}

object DotNetDoubleFormat {
    private const val MAX_SIGNIFICANT_DIGITS = 17
    private const val FIXED_MIN_EXPONENT = -4
    private const val FIXED_MAX_EXPONENT = 16
    private const val EXPONENT_MIN_DIGITS = 2
    private const val ZERO = 0.0
    private const val DECIMAL_POINT = '.'
    private const val NEGATIVE_SIGN = "-"
    private const val EXPONENT_MARK = 'E'
    private const val DIGIT_ZERO = '0'

    /**
     * 按 .NET `double.ToString()`（无参 "G"）渲染 [value]。
     * 默认 [DotNetDoubleCulture.INVARIANT]（4.981 运行期实际口径）。
     */
    fun format(value: Double, culture: DotNetDoubleCulture = DotNetDoubleCulture.INVARIANT): String {
        if (value.isNaN()) return culture.nanSymbol
        if (value == Double.POSITIVE_INFINITY) return culture.positiveInfinitySymbol
        if (value == Double.NEGATIVE_INFINITY) return culture.negativeInfinitySymbol
        val bits = value.toRawBits()
        if (value == ZERO) return if (bits < 0L) "-0" else "0"
        val negative = bits < 0L
        val magnitude = if (negative) -value else value
        val (digits, exponent) = shortestDecimal(magnitude)
        val body = render(digits, exponent, culture.decimalSeparator)
        return if (negative) NEGATIVE_SIGN + body else body
    }

    private data class ShortestDecimal(val digits: String, val exponent: Int)

    private fun shortestDecimal(value: Double): ShortestDecimal {
        val exact = BigDecimal(value)
        val stripped = exact.stripTrailingZeros()
        val exactDigits = stripped.unscaledValue().toString()
        val adjusted = exactDigits.length - 1 - stripped.scale()
        val targetBits = value.toRawBits()
        for (n in 1..MAX_SIGNIFICANT_DIGITS) {
            val take = minOf(n, exactDigits.length)
            val floorInt = BigInteger(exactDigits.substring(0, take))
            val scaleExp = adjusted - take + 1
            val exactFit = take == exactDigits.length
            val chosen = chooseCandidate(exact, floorInt, scaleExp, exactFit, targetBits)
            if (chosen != null) {
                val text = chosen.toString()
                return ShortestDecimal(text.trimEnd(DIGIT_ZERO), text.length - 1 + scaleExp)
            }
        }
        error("double $value 在 $MAX_SIGNIFICANT_DIGITS 位有效数字内找不到可回环的十进制表示")
    }

    private fun chooseCandidate(
        exact: BigDecimal,
        floorInt: BigInteger,
        scaleExp: Int,
        exactFit: Boolean,
        targetBits: Long,
    ): BigInteger? {
        val floorValid = roundTrips(floorInt, scaleExp, targetBits)
        if (exactFit) return if (floorValid) floorInt else null
        val ceilInt = floorInt.add(BigInteger.ONE)
        val ceilValid = roundTrips(ceilInt, scaleExp, targetBits)
        return when {
            floorValid && ceilValid -> closer(exact, floorInt, ceilInt, scaleExp)
            floorValid -> floorInt
            ceilValid -> ceilInt
            else -> null
        }
    }

    private fun roundTrips(candidate: BigInteger, scaleExp: Int, targetBits: Long): Boolean =
        java.lang.Double.parseDouble("${candidate}E$scaleExp").toRawBits() == targetBits

    private fun closer(exact: BigDecimal, floorInt: BigInteger, ceilInt: BigInteger, scaleExp: Int): BigInteger {
        val floorDist = exact.subtract(BigDecimal(floorInt, -scaleExp))
        val ceilDist = BigDecimal(ceilInt, -scaleExp).subtract(exact)
        val cmp = floorDist.compareTo(ceilDist)
        return when {
            cmp < 0 -> floorInt
            cmp > 0 -> ceilInt
            floorInt.testBit(0) -> ceilInt // 等距取末位偶数（.NET/Ryu tie-break）
            else -> floorInt
        }
    }

    private fun render(digits: String, exponent: Int, decimalSeparator: Char): String {
        val raw = when {
            exponent < FIXED_MIN_EXPONENT || exponent > FIXED_MAX_EXPONENT -> scientific(digits, exponent)
            exponent >= 0 -> fixedInteger(digits, exponent)
            else -> "0." + "0".repeat(-exponent - 1) + digits
        }
        return if (decimalSeparator == DECIMAL_POINT) raw else raw.replace(DECIMAL_POINT, decimalSeparator)
    }

    private fun scientific(digits: String, exponent: Int): String {
        val mantissa = if (digits.length == 1) digits else digits[0] + "." + digits.substring(1)
        val sign = if (exponent < 0) NEGATIVE_SIGN else "+"
        val magnitude = abs(exponent).toString().padStart(EXPONENT_MIN_DIGITS, DIGIT_ZERO)
        return "$mantissa$EXPONENT_MARK$sign$magnitude"
    }

    private fun fixedInteger(digits: String, exponent: Int): String {
        val intLength = exponent + 1
        return if (digits.length <= intLength) {
            digits + "0".repeat(intLength - digits.length)
        } else {
            digits.substring(0, intLength) + "." + digits.substring(intLength)
        }
    }
}