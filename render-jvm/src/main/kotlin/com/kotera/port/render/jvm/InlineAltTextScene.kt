package com.kotera.port.render.jvm

import com.kotera.port.render.GlyphKey
import com.kotera.port.render.displaylist.DrawCmd
import com.kotera.port.render.displaylist.InlineGraphic
import com.kotera.port.render.ir.SceneText

/**
 * 正文 `<img>` 缺帧回落的 FrameIR 文本构件（R9）。
 *
 * 与 `ScreenComposer.drawInlineImageAltText`、div 子行 `DivScenePlanner.altItem`、Canvas
 * `drawImageAltText` 同一条官方语义（spec: `ConsoleImagePart.cs:168` 守卫不成立 ⇒
 * `:177,181,181` 的 `DrawString(AltText, …, new Point(PointX, pointY))`）：
 * - x = 裸列游标（退掉 `ShapePositionShift`，原版那句用裸 `PointX`，shift 只在命中支加）；
 * - y = 行顶（不加 `ypos`：官方 `pointY` 是行顶）；
 * - 色 = 该段前景色快照（焦点/按下不换色，这一支在换图判式 `:163-167` 之外）；
 * - 整串一次按码位拆成字形（代理对正确切分）。
 *
 * `altText == null` / 空 ⇒ null（生产侧没给，保持接入前静默）。
 */
internal object InlineAltTextScene {

    /** 不透明前景色的 alpha 位（`SceneText.of` 同口径；`cmd.fore` 出厂不带 alpha）。 */
    const val OPAQUE_ALPHA: Int = 0xFF000000.toInt()

    /** 缺帧回落文本的几何落点（行顶 / 裸列游标 / 形变位移 / 落表层）。 */
    internal data class AltTextLayout(
        val originLeft: Float,
        val rowTop: Float,
        val shapeShiftPx: Float,
        val z: Short,
    )

    /**
     * @param cmd 所在正文段（取字形族名与前景色快照）
     * @param image 内联图（取 altText）
     * @param layout 几何落点
     */
    fun sceneText(
        cmd: DrawCmd,
        image: InlineGraphic.Image,
        layout: AltTextLayout,
    ): SceneText? {
        val alt = image.altText
        if (alt.isNullOrEmpty()) return null
        val fontName = cmd.glyphs.firstOrNull()?.fontName ?: ""
        val glyphs = ArrayList<GlyphKey>(alt.length)
        var i = 0
        while (i < alt.length) {
            val codePoint = alt.codePointAt(i)
            i += Character.charCount(codePoint)
            glyphs.add(GlyphKey(fontName, 0, codePoint))
        }
        return SceneText(
            glyphs,
            layout.originLeft - layout.shapeShiftPx,
            layout.rowTop,
            cmd.fore or OPAQUE_ALPHA,
            layout.z,
        )
    }
}
