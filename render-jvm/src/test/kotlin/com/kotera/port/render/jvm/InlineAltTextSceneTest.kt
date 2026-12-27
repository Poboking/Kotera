package com.kotera.port.render.jvm

import com.kotera.port.render.GlyphKey
import com.kotera.port.render.RunKind
import com.kotera.port.render.displaylist.DrawCmd
import com.kotera.port.render.displaylist.InlineGraphic
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * R9 正文 `<img>` 缺帧回落 altText 构件定点用例（与 div `DivScenePlanner.altItem`、
 * Canvas `drawImageAltText` 同口径，spec `ConsoleImagePart.cs:168,177,181`）。
 */
class InlineAltTextSceneTest {

    private fun cmd(fore: Int): DrawCmd = DrawCmd(
        row = 2,
        colStart = 3,
        colEnd = 6,
        fore = fore,
        back = null,
        styleMask = 0,
        kind = RunKind.TEXT,
        glyphs = listOf(GlyphKey("Saitamaar", 0, 27979)),
    )

    private fun layout() = InlineAltTextScene.AltTextLayout(
        originLeft = 100f,
        rowTop = 48f,
        shapeShiftPx = 8f,
        z = ScreenAssembly.INLINE_Z_SCENE,
    )

    @Test
    fun alttext_splits_codepoints_including_surrogate_pair_and_uses_bare_cursor() {
        val image = InlineGraphic.Image(
            resource = "missing.png",
            widthPx = 32,
            heightPx = 16,
            yOffsetPx = 0,
            widthCells = 3,
            altText = "测试😀",
        )
        val scene = assertNotNull(
            InlineAltTextScene.sceneText(cmd(0xC0C0C0), image, layout()),
        )

        // 代理对 😀 = 单码位 128512，不被切成两个代理单元。
        assertEquals(listOf(27979, 35797, 128512), scene.glyphs.map { it.codePoint })
        assertEquals("Saitamaar", scene.glyphs.first().fontName)
        // 裸列游标 = originLeft - shapeShiftPx；y = 行顶。
        assertEquals(92f, scene.originX)
        assertEquals(48f, scene.rowTopPx)
        assertEquals(0xFF000000.toInt() or 0xC0C0C0, scene.colorArgb)
        assertEquals(ScreenAssembly.INLINE_Z_SCENE, scene.z)
    }

    @Test
    fun null_alttext_stays_silent() {
        val image = InlineGraphic.Image(
            resource = "missing.png",
            widthPx = 32,
            heightPx = 16,
            yOffsetPx = 0,
            widthCells = 3,
            altText = null,
        )
        assertNull(InlineAltTextScene.sceneText(cmd(0xC0C0C0), image, layout()))
    }

    @Test
    fun empty_alttext_stays_silent() {
        val image = InlineGraphic.Image(
            resource = "missing.png",
            widthPx = 32,
            heightPx = 16,
            yOffsetPx = 0,
            widthCells = 3,
            altText = "",
        )
        assertNull(InlineAltTextScene.sceneText(cmd(0xC0C0C0), image, layout()))
    }
}
