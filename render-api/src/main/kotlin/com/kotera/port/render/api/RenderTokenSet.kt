package com.kotera.port.render.api

/**
 * 语义颜色档位：只挑调色板角色，不接受 ARGB 字面量。
 *
 * 具体色值由宿主令牌决定，暗色与高对比皮肤自动适配。
 */
enum class RenderColorTone {
    NEUTRAL,
    ACCENT,
    POSITIVE,
    WARNING,
    NEGATIVE,
    MUTED,
}

private const val SPACE_STEP_NONE = 0
private const val SPACE_STEP_XS = 1
private const val SPACE_STEP_S = 2
private const val SPACE_STEP_M = 3
private const val SPACE_STEP_L = 4
private const val SPACE_STEP_XL = 5

/** 间距档位，映射到宿主令牌里的 0 / 4 / 8 / 12 / 16 / 24 六档。 */
enum class RenderSpaceScale(val step: Int) {
    NONE(SPACE_STEP_NONE),
    XS(SPACE_STEP_XS),
    S(SPACE_STEP_S),
    M(SPACE_STEP_M),
    L(SPACE_STEP_L),
    XL(SPACE_STEP_XL),
}

/** 字号缩放档位，映射到 0.85 / 1.0 / 1.15 三档。 */
enum class RenderTypeScale {
    COMPACT,
    BASE,
    EMPHASIZED,
}

/** 圆角档位，映射到宿主令牌里的 4 / 9 / 14 / 24 四档。 */
enum class RenderShapeScale {
    NONE,
    CHIP,
    CARD,
    SHEET,
}

/**
 * Mod 作者可选的语义令牌集合。
 *
 * 全部字段都是闭集枚举，没有裸色与绝对像素；壳层经 sanitize 映射成自家
 * 设计令牌。越界在本类型上不可能出现，因此不需要夹取。
 */
data class RenderTokenSet(
    val text: RenderColorTone = RenderColorTone.NEUTRAL,
    val accent: RenderColorTone = RenderColorTone.ACCENT,
    val surface: RenderColorTone = RenderColorTone.NEUTRAL,
    val space: RenderSpaceScale = RenderSpaceScale.M,
    val gap: RenderSpaceScale = RenderSpaceScale.S,
    val type: RenderTypeScale = RenderTypeScale.BASE,
    val shape: RenderShapeScale = RenderShapeScale.CARD,
) {
    companion object {
        val DEFAULT: RenderTokenSet = RenderTokenSet()
    }
}
