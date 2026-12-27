package com.kotera.port.render.glyph

/** commonMain：由 jvmMain 同包拆出的纯显示模型声明（零 JVM-only 用法、依赖闭包全在 commonMain）；jvmMain 可见 commonMain，调用点零改动。 */

/**
 * 单**码位**的度量读数，显式区分「随包字体有字形」与「无字形，按宽度档给确定性 advance」。
 *
 * 这就是 GFX-12 的那条分界线：`hasGlyph == true` 时 [advancePixels] 来自 §3 度量表；
 * `false` 时来自 [CellMetrics.fallbackAdvancePixels]，**与设备上有没有系统回退字无关**
 * （度量层从不查系统字体，所以 A 设备与 B 设备读到同一序列）。
 *
 * @property codePoint 完整码位（增补平面是一个码位，不是两个代理项）
 * @property hasGlyph 随包字体的回退链里是否有该码位的行（§3：cmap 没有即缺行）
 * @property advancePixels 该码位的前进量（像素，**逐码位**向零截断一次）
 * @property cells 该码位占的半角格（有字形时由 [advancePixels] 量化；缺字形时是档位值）
 * @property fallbackClass 缺字形时命中的档位；有字形时为 null
 */
class CodePointMetric(
    val codePoint: Int,
    val hasGlyph: Boolean,
    val advancePixels: Int,
    val cells: Int,
    val fallbackClass: FallbackWidthClass?,
)
