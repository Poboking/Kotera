package com.kotera.port.render.jvm

import com.kotera.port.core.host.InputRequest
import com.kotera.port.core.host.InputRequest.InputType
import com.kotera.port.render.GlyphKey
import com.kotera.port.render.ir.SceneText

/**
 * 桌面输入行回显的 FrameIR 文本构件（W13）。
 *
 * 原版 TextBox 在等待数值/字符串输入时把当前键入缓冲显示在控制台下方（`MainWindow.cs:1923`
 * 单行缓冲）；桌面 wgpu 呈现链此前只把键事件落到 [HostInput]，没有任何壳层渲染，屏上看不到
 * 缓冲。本构件把缓冲 + 光标拆成一条 [SceneText] 叠到帧底：
 * - 前缀（光标左侧）+ 光标 `|` + 后缀（光标右侧）；
 * - 字形按码位拆分（代理对不被切断，emoji 与中文逐字落键）；
 * - 色 = 出厂 `Config.ForeColor` 192,192,192（ConfigData.cs:68）+ 不透明位；
 * - 仅在等待 `INT`/`STR` 时产出；任意键 / 纯按钮等待返回空表。
 *
 * 与 [InlineAltTextScene] 同一条口径：视图侧算好落点与 z，编码器只按表绘制。
 */
internal object InputEchoScene {

    /** 回显前景色：出厂 `Config.ForeColor` 192,192,192 + 不透明位。 */
    const val ECHO_FORE: Int = 0xFF000000.toInt() or 0xC0C0C0

    /** 回显落表层（压在正文 0 之上、焦点按钮换色层之下）。 */
    internal const val ECHO_Z: Short = 50

    /**
     * @param typed 当前键入缓冲（UTF-16）
     * @param cursor 光标位置（0..typed.length）
     * @param awaiting 当前等待请求；null 或任意键/纯按钮 ⇒ 空表
     * @param fontFamily 字形族名（回退替代族）
     * @param rowTop 回显行顶 Y
     */
    fun sceneTexts(
        typed: String,
        cursor: Int,
        awaiting: InputRequest?,
        fontFamily: String,
        rowTop: Float,
    ): List<SceneText> {
        if (awaiting == null || (awaiting.type != InputType.INT && awaiting.type != InputType.STR)) {
            return emptyList()
        }
        val clamped = cursor.coerceIn(0, typed.length)
        val prefix = typed.substring(0, clamped)
        val suffix = typed.substring(clamped)
        val glyphs = ArrayList<GlyphKey>(typed.length + 1)
        appendCodepoints(glyphs, prefix, fontFamily)
        glyphs.add(GlyphKey(fontFamily, 0, '|'.code))
        appendCodepoints(glyphs, suffix, fontFamily)
        return listOf(SceneText(glyphs, 0f, rowTop, ECHO_FORE, ECHO_Z))
    }

    private fun appendCodepoints(out: ArrayList<GlyphKey>, s: String, fontFamily: String) {
        var i = 0
        while (i < s.length) {
            val codePoint = s.codePointAt(i)
            i += Character.charCount(codePoint)
            out.add(GlyphKey(fontFamily, 0, codePoint))
        }
    }
}
