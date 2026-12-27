package com.kotera.port.render.glyph

/** commonMain：由 jvmMain 同包拆出的纯显示模型声明（零 JVM-only 用法、依赖闭包全在 commonMain）；jvmMain 可见 commonMain，调用点零改动。 */

/**
 * 一个字体在本波假光栅化器里的覆盖范围。
 *
 * @property name 字体名（序号口径比较，见 [GlyphRaster] 契约第 2 条）
 * @property coversAllCodePoints 是否覆盖全部码位（默认真字体用它近似"装了就能画"）
 * @property codePoints 精确覆盖集（[coversAllCodePoints] 为 false 时生效）
 * @property unsupportedCodePoints 显式缺字集：**优先级最高**，用来构造回退链用例
 */
data class FontCoverage(
    val name: String,
    val coversAllCodePoints: Boolean = false,
    val codePoints: Set<Int> = emptySet(),
    val unsupportedCodePoints: Set<Int> = emptySet(),
) {

    /** 该字体能否画出 [codePoint]（缺字集优先于全覆盖集）。 */
    fun covers(codePoint: Int): Boolean = when {
        unsupportedCodePoints.contains(codePoint) -> false
        coversAllCodePoints -> true
        else -> codePoints.contains(codePoint)
    }
}
