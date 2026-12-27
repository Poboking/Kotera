package com.kotera.port.core.host

/**
 * 民用日历时间（年月日时分秒毫秒），common 纯 Kotlin 值类型。
 *
 * 由 [PortTime.civilDateTimeFromEpochMillis] 按「epoch 毫秒 + 该瞬间本地偏移秒」折算得到；
 * 字段全部是本地墙上时间，不携带时区标识（偏移由调用方经 ClockPort 取得后传入）。
 */
data class CivilDateTime(
    val year: Int,
    val month: Int,
    val day: Int,
    val hour: Int,
    val minute: Int,
    val second: Int,
    val millisecond: Int,
)

/**
 * 民用时间换算与格式化（K1-P6 时间域族）。
 *
 * 为什么在 commonMain 自写：仓内没有 kotlinx-datetime / kotlin.time 民用日历 API，
 * 而 core-vm 要去 java.time 依赖（iOS klib 编不过）。本对象只用 Kotlin 标准库，
 * 不 import 任何 java 包，也不碰 System 时钟——时刻与偏移都由调用方传入。
 *
 * 算法出处：Howard Hinnant《civil-from-days / days-from-civil》
 * （https://howardhinnant.github.io/date_algorithms.html），以 1970-01-01 为纪元的
 * 连续日序号折算，Gregorian 历。适用范围 1900-01-01 .. 2200-12-31（本移植语料与
 * 崩溃报告都在该区间）；区间外的年份仍按同一公式算，但未做额外历法保证。
 *
 * 1970 之前的负 epoch 毫秒用向负无穷取整的 [floorDiv] / [floorMod]，保证
 * 「本地秒数」先落到正确的日历日，再取日内秒（不能用向零截断的 Long 除法）。
 *
 * 格式化口径必须与既有 JVM 写法逐字节一致：
 * `String.format(Locale.ROOT, "%04d/%02d/%02d %02d:%02d:%02d", y, m, d, h, min, s)`，
 * 即年份 4 宽、其余 2 宽、ASCII 数字、不足补零；本对象用 [Int.toString] + padStart
 * 实现，commonMain 禁止 String.format / Locale（纯度闸判据三）。
 */
object PortTime {

    /**
     * epoch 毫秒 + 该瞬间本地时区偏移秒 → 本地民用日期时间（含毫秒）。
     *
     * @param epochMillis UTC epoch 毫秒（与 BuiltinHost.clockMillis / ClockPort.nowMillis 同口径）。
     * @param zoneOffsetSeconds 该瞬间的本地偏移秒（UTC+8 = 28800），由 ClockPort.zoneOffsetSeconds 给出。
     */
    fun civilDateTimeFromEpochMillis(epochMillis: Long, zoneOffsetSeconds: Int): CivilDateTime {
        val epochSeconds = floorDiv(epochMillis, MILLIS_PER_SECOND)
        val millisOfSecond = (epochMillis - epochSeconds * MILLIS_PER_SECOND).toInt()
        val localSeconds = epochSeconds + zoneOffsetSeconds.toLong()
        val days = floorDiv(localSeconds, SECONDS_PER_DAY)
        val secsOfDay = floorMod(localSeconds, SECONDS_PER_DAY)
        val date = civilFromDays(days)
        return CivilDateTime(
            year = date.year,
            month = date.month,
            day = date.day,
            hour = (secsOfDay / SECONDS_PER_HOUR).toInt(),
            minute = ((secsOfDay % SECONDS_PER_HOUR) / SECONDS_PER_MINUTE).toInt(),
            second = (secsOfDay % SECONDS_PER_MINUTE).toInt(),
            millisecond = millisOfSecond,
        )
    }

    /** 格式化为 `YYYY/MM/DD hh:mm:ss`（年份 4 宽，其余 2 宽，ASCII 补零）。 */
    fun formatYmdHms(dt: CivilDateTime): String =
        "${dt.year.padYear()}/${dt.month.pad2()}/${dt.day.pad2()} " +
            "${dt.hour.pad2()}:${dt.minute.pad2()}:${dt.second.pad2()}"

    /** epoch 毫秒 + 偏移秒 → `YYYY/MM/DD hh:mm:ss`。 */
    fun formatYmdHms(epochMillis: Long, zoneOffsetSeconds: Int): String =
        formatYmdHms(civilDateTimeFromEpochMillis(epochMillis, zoneOffsetSeconds))

    /** 紧凑文件名形态 `YYYYMMDD-HHMMSS`（对齐旧 DateTimeFormatter pattern `yyyyMMdd-HHmmss`）。 */
    fun formatYmdHmsCompact(dt: CivilDateTime): String =
        "${dt.year.padYear()}${dt.month.pad2()}${dt.day.pad2()}-" +
            "${dt.hour.pad2()}${dt.minute.pad2()}${dt.second.pad2()}"

    /** epoch 毫秒 + 偏移秒 → `YYYYMMDD-HHMMSS`。 */
    fun formatYmdHmsCompact(epochMillis: Long, zoneOffsetSeconds: Int): String =
        formatYmdHmsCompact(civilDateTimeFromEpochMillis(epochMillis, zoneOffsetSeconds))

    private fun Int.pad2(): String = toString().padStart(2, '0')

    private fun Int.padYear(): String = toString().padStart(YEAR_PAD_WIDTH, '0')

    /** 向负无穷取整的除法（Kotlin Long 除法向零截断，负余数需补回）。 */
    private fun floorDiv(x: Long, y: Long): Long {
        val q = x / y
        return if (x % y != 0L && x < 0L) q - 1L else q
    }

    /** 向负无穷取整的模，结果恒在 [0, y)。 */
    private fun floorMod(x: Long, y: Long): Long {
        val r = x % y
        return if (r < 0L) r + y else r
    }

    /**
     * Hinnant civil-from-days：自 1970-01-01 起的连续日序号 → (年, 月, 日)。
     * 入参为负（1970 前）也成立，调用方已用 [floorDiv] 保证日序号是 floor。
     */
    private fun civilFromDays(z: Long): CivilDate {
        val shifted = z + DAYS_FROM_0000_TO_1970
        val era = if (shifted >= 0L) shifted / DAYS_PER_400_YEARS
        else (shifted - DAYS_PER_400_YEARS_MINUS_ONE) / DAYS_PER_400_YEARS
        val dayOfEra = shifted - era * DAYS_PER_400_YEARS
        val yearOfEra = (
            dayOfEra - dayOfEra / DAYS_PER_4_YEARS + dayOfEra / DAYS_PER_100_YEARS -
                dayOfEra / DAYS_PER_400_YEARS_MINUS_ONE
            ) / DAYS_PER_YEAR
        val year = yearOfEra + era * YEARS_PER_ERA
        val dayOfYear = dayOfEra - (
            DAYS_PER_YEAR * yearOfEra + yearOfEra / LEAP_YEAR_DIVISOR -
                yearOfEra / CENTURY_DIVISOR
            )
        val monthPrime = (MONTH_CYCLE_FACTOR * dayOfYear + MONTH_CYCLE_OFFSET) / DAYS_PER_5_MONTHS
        val day = dayOfYear -
            (DAYS_PER_5_MONTHS * monthPrime + MONTH_CYCLE_OFFSET) / MONTH_CYCLE_FACTOR + 1L
        val month = if (monthPrime < MONTH_PRIME_MARCH_THRESHOLD) {
            monthPrime + MONTH_OFFSET_MARCH
        } else {
            monthPrime - MONTH_OFFSET_JANUARY
        }
        val civilYear = year + if (month <= 2L) 1L else 0L
        return CivilDate(civilYear.toInt(), month.toInt(), day.toInt())
    }

    private data class CivilDate(val year: Int, val month: Int, val day: Int)

    private const val MILLIS_PER_SECOND = 1000L
    private const val SECONDS_PER_MINUTE = 60L
    private const val SECONDS_PER_HOUR = 3600L
    private const val SECONDS_PER_DAY = 86_400L

    // Hinnant 算法常数（见类 KDoc 出处）。
    private const val DAYS_FROM_0000_TO_1970 = 719_468L
    private const val DAYS_PER_YEAR = 365L
    private const val YEARS_PER_ERA = 400L
    private const val DAYS_PER_4_YEARS = 1460L
    private const val DAYS_PER_100_YEARS = 36_524L
    private const val DAYS_PER_400_YEARS = 146_097L
    private const val DAYS_PER_400_YEARS_MINUS_ONE = 146_096L
    private const val DAYS_PER_5_MONTHS = 153L

    // Hinnant 公式里的民用历法常数（提为命名常量，避免函数体裸数字触发 MagicNumber）。
    private const val YEAR_PAD_WIDTH = 4
    private const val LEAP_YEAR_DIVISOR = 4L
    private const val CENTURY_DIVISOR = 100L
    private const val MONTH_CYCLE_FACTOR = 5L
    private const val MONTH_CYCLE_OFFSET = 2L
    private const val MONTH_PRIME_MARCH_THRESHOLD = 10L
    private const val MONTH_OFFSET_MARCH = 3L
    private const val MONTH_OFFSET_JANUARY = 9L
}
