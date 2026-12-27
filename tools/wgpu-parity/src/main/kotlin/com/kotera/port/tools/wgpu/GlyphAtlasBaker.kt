package com.kotera.port.tools.wgpu

import com.kotera.port.render.GlyphKey
import com.kotera.port.render.glyph.GlyphEntry
import com.kotera.port.render.ir.FloatRect
import com.kotera.port.render.ir.FrameImage
import com.kotera.port.render.ir.FrameImages
import com.kotera.port.render.ir.FrameIrIds
import com.kotera.port.render.ir.SceneQuad
import com.kotera.port.render.ir.SourceBox
import com.kotera.port.render.ir.TexSize
import com.kotera.port.render.view.ScreenComposer

/**
 * 字形位图旁路（S0「`.fir` 自包含」形态）：把 `GlyphCache` 的 AWT 位图打进**一张覆盖图集**，
 * 随帧以生产 `FrameImage` + `SceneQuad` 上传（`QUAD_FLAG_TEX_STANDALONE`）。
 *
 * ## 为什么是白 RGB + 覆盖率 alpha
 *
 * 渲染侧 `mode::TEXTURE`（独立纹理四边形的唯一通道）算的是
 * `rgb = t.rgb * color.rgb`、`a = t.a * color.a`（`crates/canvas/src/shader.wgsl:116-120`）。
 * 上传 rgb = 255 ⇒ `rgb = color`，于是与 `mode::MASK` 的「只取 alpha、墨色由实例色决定」
 * 逐值同义 —— 也就是老路径 `(a shl 24) or fore` 的口径。位图自带的 RGB 是掩码载体
 * （缺字盒可能是灰），乘进去就会偏暗，所以这里显式丢掉它。
 *
 * ## 几何
 *
 * 落点逐条复刻参考路：`top = rowTopPx(cmd.row)`、`pen = cellsToPixels(colStart)`、
 * 每个字形落在 `pen + lsb`、`pen += advance`。两路共用同一份算术，所以逐像素对拍
 * 只剩下「合成器」这一个变量。
 *
 * 图集尺寸按需生长（货架式打包，字形间留 [GAP_PX] 防线性采样串色），上限 [MAX_ATLAS_PX]。
 */
internal class GlyphAtlasBaker(private val bench: GlyphBench) {

    /** 一个字形在图集里的落点（像素）。 */
    private class Slot(val x: Int, val y: Int, val w: Int, val h: Int)

    private val slots = LinkedHashMap<GlyphKey, Slot>()
    private var cursorX = 0
    private var cursorY = 0
    private var shelfHeight = 0
    private var atlasWidth = 0

    fun bake(frame: ParityFrame): FrameImages {
        val placements = collectPlacements(frame)
        val usable = placements.isNotEmpty() && atlasWidth > 0
        return if (usable) sceneFrom(placements) else FrameImages.EMPTY
    }

    /** 已排好的落点 → 生产 `SceneQuad` 序列（一张图集纹理，逐字形 uv 子矩形）。 */
    private fun sceneFrom(placements: List<Placement>): FrameImages {
        val atlasHeight = cursorY + shelfHeight
        val pixels = renderAtlas(atlasWidth, atlasHeight)
        val textureId = FrameIrIds.textureId(ATLAS_NAME, atlasWidth, atlasHeight)
        val images = HashMap<GlyphKey, FrameImage>()
        var uploaded = false
        val quads = ArrayList<SceneQuad>(placements.size)
        for (p in placements) {
            val slot = slots[p.key] ?: continue
            val image = images.getOrPut(p.key) {
                val first = !uploaded
                uploaded = true
                FrameImage(
                    resource = "$ATLAS_NAME:${p.key.fontName}#${p.key.codePoint}",
                    textureId = textureId,
                    tex = TexSize(atlasWidth, atlasHeight),
                    src = SourceBox(slot.x, slot.y, slot.w, slot.h),
                    pixels = if (first) pixels else null,
                )
            }
            quads.add(
                SceneQuad(
                    image = image,
                    dst = FloatRect(
                        p.x.toFloat(),
                        p.y.toFloat(),
                        slot.w.toFloat(),
                        slot.h.toFloat(),
                    ),
                    // 字形为正文层：压在背景纯色片之上、正文后 CBG（z=500 量级）之下。
                    z = GLYPH_Z,
                    colorArgb = p.fore,
                ),
            )
        }
        return FrameImages(scene = quads)
    }

    /** 一条待落笔的字形实例（已算好绝对落点与字色）。 */
    private class Placement(val key: GlyphKey, val x: Int, val y: Int, val fore: Int)

    private fun collectPlacements(frame: ParityFrame): List<Placement> {
        val out = ArrayList<Placement>()
        for (cmd in frame.commands) {
            val top = frame.rowTopPx(cmd.row)
            var pen = bench.metrics.cellsToPixels(cmd.colStart)
            // 字色与参考路/生产同一条焦点规则（S4 §10.5）：焦点段换 `focusFore`。
            val fore = ScreenComposer.focusForeRgb(cmd, frame.focusedButton)
            for (key in cmd.glyphs) {
                val e = bench.entry(key)
                if (e.bitmapWidth <= 0 || e.bitmapHeight <= 0) continue
                if (pack(key, e)) out.add(Placement(key, pen + e.lsbPixels, top, fore))
                pen += e.advancePixels
            }
        }
        return out
    }

    /** 货架式入图集；同一字形只占一格。返回 false = 图集放不下（超上限）。 */
    private fun pack(key: GlyphKey, e: GlyphEntry): Boolean {
        val w = e.bitmapWidth
        val h = e.bitmapHeight
        val fits = w in 1..MAX_ATLAS_PX && h in 1..MAX_ATLAS_PX
        if (slots.containsKey(key)) return true
        if (fits) {
            if (cursorX + w > MAX_ATLAS_PX) {
                cursorX = 0
                cursorY += shelfHeight + GAP_PX
                shelfHeight = 0
            }
            slots[key] = Slot(cursorX, cursorY, w, h)
            cursorX += w + GAP_PX
            atlasWidth = maxOf(atlasWidth, cursorX)
            shelfHeight = maxOf(shelfHeight, h + GAP_PX)
        }
        return fits
    }

    /** 图集像素：白 RGB + 覆盖率 alpha（RGBA8 行主序，与 `FrameImage.pixels` 同格式）。 */
    private fun renderAtlas(width: Int, height: Int): ByteArray {
        val out = ByteArray(width * height * RGBA_BPP)
        for (i in out.indices step RGBA_BPP) {
            out[i + CH_R] = OPAQUE_BYTE
            out[i + CH_G] = OPAQUE_BYTE
            out[i + CH_B] = OPAQUE_BYTE
            out[i + CH_A] = 0
        }
        for ((key, slot) in slots) blitSlot(out, width, key, slot)
        return out
    }

    /** 把一个字形位图的覆盖率按 alpha 通道拷进图集。 */
    private fun blitSlot(out: ByteArray, width: Int, key: GlyphKey, slot: Slot) {
        val bitmap = bench.entry(key).bitmap
        for (row in 0 until slot.h) {
            val lineBase = (slot.y + row) * width + slot.x
            for (col in 0 until slot.w) {
                val a = (bitmap[row * slot.w + col] ushr SHIFT_24) and BYTE_MASK
                if (a != 0) out[(lineBase + col) * RGBA_BPP + CH_A] = a.toByte()
            }
        }
    }

    private companion object {
        const val ATLAS_NAME = "parity-glyph-atlas"
        const val GLYPH_Z: Short = 100
        const val GAP_PX = 1
        const val MAX_ATLAS_PX = 4096
        const val RGBA_BPP = 4
        const val CH_R = 0
        const val CH_G = 1
        const val CH_B = 2
        const val CH_A = 3
        const val OPAQUE_BYTE: Byte = 0xFF.toByte()
    }
}
