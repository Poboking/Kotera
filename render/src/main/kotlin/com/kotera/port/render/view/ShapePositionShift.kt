package com.kotera.port.render.view

/**
 * `Config.DrawingParam_ShapePositionShift` 的**唯一算式**（原版 `Config.cs:461-466`）：
 * `shift = max(2, FontSize / 6)`（WINAPI 分支置 0；移植侧只有 TEXTRENDERER 语义）。
 *
 * 放在 `:render` commonMain 是刻意的：Android `CanvasConsoleView`（`:render-canvas`）与
 * 桌面会话装配（`:render-jvm` 的 `SceneTextStyle.shapeShiftPx` / 内联图原点）各自都要
 * 这个读数，算式的唯一归宿是共享渲染层 —— 两边任何一处引用它都不会再漂移。
 * 语料 `Flan_UI.ERB:165` 的 `L_SHAPE_SHIFT = MAX(2, L_FONT_SIZE / 6)` 是同一式，脚本侧
 * 主动扣 `-L_SHAPE_SHIFT` 对齐 div 的前提就是引擎这一项生效。
 */
object ShapePositionShift {

    private const val FONT_DIVISOR = 6
    private const val MIN_SHIFT = 2

    /** 生效字号（像素）→ 形状位移量。字号换代调用方必须随之重算。 */
    fun of(fontPixelSize: Int): Int = (fontPixelSize / FONT_DIVISOR).coerceAtLeast(MIN_SHIFT)
}
