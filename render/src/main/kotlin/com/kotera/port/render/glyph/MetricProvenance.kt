package com.kotera.port.render.glyph

/** commonMain：由 jvmMain 同包拆出的纯显示模型声明（零 JVM-only 用法、依赖闭包全在 commonMain）；jvmMain 可见 commonMain，调用点零改动。 */

/**
 * 一次串级文本测量的**出处**（契约 §0.5：等宽网格与真实字体度量是两条口径，不许互相冒充，
 * 所以每条读数都必须自己说清是哪一条）。
 *
 * - [ADVANCE_TABLE]：整串每个码位都从 §3 的 advance 表取到了前进量 —— 这是真实度量那条线。
 * - [DEGRADED_GRID]：一条表都没有（成品未接入 / 宿主没给读取口），整串按 [CellMetrics.cellsOf]
 *   的等宽网格给读数 —— 这是**退化**，不是真实度量，[TextMeasurement.reason] 必须带上原因。
 * - [MIXED_TABLE_GRID]：有表但个别码位缺行（§3：cmap 没有的码点不出行），缺的那些按
 *   [CellMetrics.fallbackClassOf] 的缺字分档给确定性 advance（GFX-12）——同样是退化，
 *   计数在 [TextMeasurement.degradedCodePoints]。
 */
enum class MetricProvenance {
    ADVANCE_TABLE,
    MIXED_TABLE_GRID,
    DEGRADED_GRID,
}
