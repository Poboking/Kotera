package com.kotera.port.render.glyph

/** commonMain：由 jvmMain 同包拆出的纯显示模型声明（零 JVM-only 用法、依赖闭包全在 commonMain）；jvmMain 可见 commonMain，调用点零改动。 */

/**
 * 缺字形时的宽度档位（GFX-12）—— 半角格数就是全部语义，判定式只有 [CellMetrics.fallbackClassOf] 一处。
 *
 * `tools/fontsubset/probe_fallback.py` 里有一份逐值同表的 Python 转写（用来出可复跑的缺字读数），
 * 两处改一处就会漂：改档位必须同批改脚本，并让 `FallbackWidthTest` 的逐档断言跟着走。
 */
enum class FallbackWidthClass(val cells: Int) {
    /** 组合附加符号 / 变体选择符：并进基字簇，不另占位。 */
    ZERO(0),

    /** CP932 单字节档：C0/DEL/`U+0080`、ASCII 可打印、`U+00A5`、半角假名。 */
    HALF(1),

    /** 其余一律全角：东亚宽字符区、假名、CJK、私用区、增补平面 emoji、非法码位。 */
    FULL(2),
}
