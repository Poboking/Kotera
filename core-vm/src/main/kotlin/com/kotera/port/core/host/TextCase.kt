package com.kotera.port.core.host

/**
 * ROOT 大小写归一的公共薄封装（KMP commonMain；K1-P1a/P1b 的 Locale 族统一入口）。
 *
 * Kotlin 标准库的 [String.lowercase] / [String.uppercase]（不带 locale 参）在所有目标平台上
 * 都按 Unicode 根区域（ROOT）做全映射，逐字符等价于 JVM 的 `toLowerCase(Locale.ROOT)` /
 * `toUpperCase(Locale.ROOT)`。commonMain 因此不需要、也不能引用 JVM 的 Locale 类型
 * （纯度闸判据三零容忍）。
 *
 * 本对象只把「锁 ROOT」这一语义决策收敛成具名入口，不做额外变换；直接用 stdlib 无参版本
 * 同样正确。迁移后的调用点统一经此，避免旧写法在各文件里散落残留。
 */
object TextCase {
    /** 等价 ROOT 小写归一（对应旧 `s.lowercase(Locale.ROOT)`）。 */
    fun lower(s: String): String = s.lowercase()

    /** 等价 ROOT 大写归一（对应旧 `s.uppercase(Locale.ROOT)`）。 */
    fun upper(s: String): String = s.uppercase()
}
