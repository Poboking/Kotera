package com.kotera.port.tools.wgpu

import com.kotera.port.render.ir.FloatRect
import com.kotera.port.render.ir.FrameImage
import com.kotera.port.render.ir.FrameImages
import com.kotera.port.render.ir.FrameIrEncoder
import com.kotera.port.render.ir.FrameIrIds
import com.kotera.port.render.ir.SceneQuad
import com.kotera.port.render.ir.SceneSolid
import com.kotera.port.render.ir.SourceBox
import com.kotera.port.render.ir.TexSize

/** 原语场景统一画布（比文字网格小，整屏逐像素对拍足够快）。 */
private const val PRIM_W = 256
private const val PRIM_H = 192

// ImagesScene：透明边棋盘 / 非整数缩放四色块 / 半透明叠色。
private const val EDGE_SIDE = 8
private const val EDGE_TRANSPARENT_WHITE = 0x00FFFFFF
private const val EDGE_LAST = EDGE_SIDE - 1
private const val EDGE_DST_X = 16f
private const val EDGE_DST_Y = 16f
private const val EDGE_DST = 48f
private const val QUAD_SIDE = 4
private const val QUAD_DST_X = 84f
private const val QUAD_DST_Y = 20f
private const val QUAD_DST_W = 40f
private const val QUAD_DST_H = 28f
private const val ALPHA_CELLS = 16
private const val ALPHA_SIDE = 4
private const val ALPHA_DST_X = 148f
private const val ALPHA_DST_Y = 24f
private const val ALPHA_DST = 40f

// RoundedScene：均匀圆角 / 半透明圆角 / 非均匀四角。
private const val ROUND_PLAIN_X = 20f
private const val ROUND_PLAIN_Y = 20f
private const val ROUND_PLAIN_W = 120f
private const val ROUND_PLAIN_H = 64f
private const val ROUND_PLAIN_R = 14f
private const val ROUND_ALPHA_X = 40f
private const val ROUND_ALPHA_Y = 100f
private const val ROUND_ALPHA_W = 96f
private const val ROUND_ALPHA_H = 36f
private const val ROUND_ALPHA_R = 18f
private const val ROUND_MIXED_X = 160f
private const val ROUND_MIXED_Y = 72f
private const val ROUND_MIXED_W = 72f
private const val ROUND_MIXED_H = 72f
private const val ROUND_MIXED_BIG = 24f
private const val ROUND_MIXED_SMALL = 6f

// GradientScene：两停点 / 三停点。
private const val GRAD_A_X = 20f
private const val GRAD_A_Y = 20f
private const val GRAD_A_W = 180f
private const val GRAD_A_H = 50f
private const val GRAD_B_Y = 92f
private const val GRAD_B_H = 40f

// DivMixScene：多层半透明叠加 + 圆角。
private const val DIV_BACK_X = 24f
private const val DIV_BACK_Y = 24f
private const val DIV_BACK_W = 180f
private const val DIV_BACK_H = 110f
private const val DIV_MID_X = 54f
private const val DIV_MID_Y = 44f
private const val DIV_MID_W = 120f
private const val DIV_MID_H = 60f
private const val DIV_TOP_X = 120f
private const val DIV_TOP_Y = 100f
private const val DIV_TOP_W = 60f
private const val DIV_TOP_H = 40f
private const val DIV_ROUND_X = 60f
private const val DIV_ROUND_Y = 120f
private const val DIV_ROUND_W = 90f
private const val DIV_ROUND_H = 30f
private const val DIV_ROUND_R = 8f
private const val DIV_TOP_WHITE = 0x66FFFFFF

/** 空帧（无 DrawCmd 文本；只靠 [ParityFrame.images] 喂画面级原语）。 */
private fun primitiveFrame(images: FrameImages): ParityFrame = ParityFrame(
    widthPx = PRIM_W,
    heightPx = PRIM_H,
    backgroundArgb = CANVAS_BG,
    commands = emptyList(),
    rowTopPx = { 0 },
    images = images,
)

/** 生成 `w×h` 的 FrameImage（ARGB 像素 → RGBA8 字节，走生产编码器的同一转换口）。 */
private fun frameImage(name: String, w: Int, h: Int, argb: IntArray): FrameImage {
    val textureId = FrameIrIds.textureId(name, w, h)
    return FrameImage(
        resource = name,
        textureId = textureId,
        tex = TexSize(w, h),
        src = SourceBox(0, 0, w, h),
        pixels = FrameIrEncoder.argbToRgba(argb),
    )
}

/**
 * 图片缩放整屏像素参考：透明边 + 不透明棋盘（检验预乘过滤不渗白边）、
 * 非整数倍缩放四色块（检验双线性采样/UV 方向）、半透明图叠加（检验预乘混合）。
 */
internal class ImagesScene {
    fun build(): ParityFrame {
        val a = IntArray(EDGE_SIDE * EDGE_SIDE) { i ->
            val x = i % EDGE_SIDE
            val y = i / EDGE_SIDE
            when {
                // 边框全透明**白**：直通 alpha 过滤会把 rgb=1 混进边缘（泛白边）。
                x == 0 || y == 0 || x == EDGE_LAST || y == EDGE_LAST -> EDGE_TRANSPARENT_WHITE
                (x + y) % 2 == 0 -> 0xFFFF3030.toInt()
                else -> 0xFF30C060.toInt()
            }
        }
        val b = intArrayOf(
            0xFFFF0000.toInt(), 0xFF00FF00.toInt(),
            0xFF0000FF.toInt(), 0xFFFFFFFF.toInt(),
            0xFFFF0000.toInt(), 0xFF00FF00.toInt(),
            0xFF0000FF.toInt(), 0xFFFFFFFF.toInt(),
            0xFFFF0000.toInt(), 0xFF00FF00.toInt(),
            0xFF0000FF.toInt(), 0xFFFFFFFF.toInt(),
            0xFFFF0000.toInt(), 0xFF00FF00.toInt(),
            0xFF0000FF.toInt(), 0xFFFFFFFF.toInt(),
        )
        val c = IntArray(ALPHA_CELLS) { 0x80FF00FF.toInt() }
        val qa = SceneQuad(
            frameImage("prim-edge", EDGE_SIDE, EDGE_SIDE, a),
            FloatRect(EDGE_DST_X, EDGE_DST_Y, EDGE_DST, EDGE_DST),
            z = 1,
        )
        val qb = SceneQuad(
            frameImage("prim-quad", QUAD_SIDE, QUAD_SIDE, b),
            FloatRect(QUAD_DST_X, QUAD_DST_Y, QUAD_DST_W, QUAD_DST_H),
            z = 2,
        )
        val qc = SceneQuad(
            frameImage("prim-alpha", ALPHA_SIDE, ALPHA_SIDE, c),
            FloatRect(ALPHA_DST_X, ALPHA_DST_Y, ALPHA_DST, ALPHA_DST),
            z = 3,
        )
        return primitiveFrame(FrameImages(scene = listOf(qa, qb, qc)))
    }
}

/** 圆角纯色块整屏像素参考：均匀圆角 + 半透明圆角 + 非均匀四角半径（TL/TR/BR/BL）。 */
internal class RoundedScene {
    fun build(): ParityFrame {
        val solids = listOf(
            SceneSolid(
                FloatRect(ROUND_PLAIN_X, ROUND_PLAIN_Y, ROUND_PLAIN_W, ROUND_PLAIN_H),
                colorArgb = 0xFF3A7BD5.toInt(),
                z = 1,
                radiusPx = floatArrayOf(ROUND_PLAIN_R, ROUND_PLAIN_R, ROUND_PLAIN_R, ROUND_PLAIN_R),
            ),
            SceneSolid(
                FloatRect(ROUND_ALPHA_X, ROUND_ALPHA_Y, ROUND_ALPHA_W, ROUND_ALPHA_H),
                colorArgb = 0xCCFF8844.toInt(),
                z = 2,
                radiusPx = floatArrayOf(ROUND_ALPHA_R, ROUND_ALPHA_R, ROUND_ALPHA_R, ROUND_ALPHA_R),
            ),
            SceneSolid(
                FloatRect(ROUND_MIXED_X, ROUND_MIXED_Y, ROUND_MIXED_W, ROUND_MIXED_H),
                colorArgb = 0xFF66CC99.toInt(),
                z = 3,
                radiusPx = floatArrayOf(
                    ROUND_MIXED_BIG,
                    ROUND_MIXED_SMALL,
                    ROUND_MIXED_BIG,
                    ROUND_MIXED_SMALL,
                ),
            ),
        )
        return primitiveFrame(FrameImages(solids = solids))
    }
}

/** 渐变整屏像素参考：两停点横向渐变 + 三停点等距渐变（全不透明，判插值空间）。 */
internal class GradientScene {
    fun build(): ParityFrame {
        val solids = listOf(
            SceneSolid(
                FloatRect(GRAD_A_X, GRAD_A_Y, GRAD_A_W, GRAD_A_H),
                colorArgb = 0xFFFF2020.toInt(),
                z = 1,
                gradientArgb = intArrayOf(0xFFFF2020.toInt(), 0xFF2040FF.toInt()),
            ),
            SceneSolid(
                FloatRect(GRAD_A_X, GRAD_B_Y, GRAD_A_W, GRAD_B_H),
                colorArgb = 0xFFFFFF00.toInt(),
                z = 2,
                gradientArgb = intArrayOf(
                    0xFFFFFF00.toInt(),
                    0xFF00CC44.toInt(),
                    0xFF00AAFF.toInt(),
                ),
            ),
        )
        return primitiveFrame(FrameImages(solids = solids))
    }
}

/** div 混合整屏像素参考：多层半透明纯色/圆角块按 z 叠放（SrcOver 预乘混合）。 */
internal class DivMixScene {
    fun build(): ParityFrame {
        val solids = listOf(
            SceneSolid(
                FloatRect(DIV_BACK_X, DIV_BACK_Y, DIV_BACK_W, DIV_BACK_H),
                0xCC203040.toInt(),
                z = 1,
            ),
            SceneSolid(
                FloatRect(DIV_MID_X, DIV_MID_Y, DIV_MID_W, DIV_MID_H),
                0x80FFAA00.toInt(),
                z = 2,
            ),
            SceneSolid(
                FloatRect(DIV_TOP_X, DIV_TOP_Y, DIV_TOP_W, DIV_TOP_H),
                DIV_TOP_WHITE,
                z = 3,
            ),
            SceneSolid(
                FloatRect(DIV_ROUND_X, DIV_ROUND_Y, DIV_ROUND_W, DIV_ROUND_H),
                0x99FF3355.toInt(),
                z = 4,
                radiusPx = floatArrayOf(
                    DIV_ROUND_R,
                    DIV_ROUND_R,
                    DIV_ROUND_R,
                    DIV_ROUND_R,
                ),
            ),
        )
        return primitiveFrame(FrameImages(solids = solids))
    }
}

// FlipScene：非对称四色块做水平/垂直/双向镜像 + 半透明顶点不透明度。
private const val FLIP_SIDE = 4
private const val FLIP_DST = 48f
private const val FLIP_ROW1_Y = 20f
private const val FLIP_ROW2_Y = 100f
private const val FLIP_COL0_X = 16f
private const val FLIP_COL1_X = 80f
private const val FLIP_COL2_X = 144f
private const val FLIP_ALPHA = 128

/** 镜像与顶点透明度整屏像素参考：正常 / flipX / flipY / flipXY + opacity=128 叠底。 */
internal class FlipScene {
    fun build(): ParityFrame {
        // 左上红、右上绿、左下蓝、右下白：任何镜像方向一眼可辨。
        val argb = intArrayOf(
            0xFFFF0000.toInt(), 0xFF00FF00.toInt(), 0xFF00FF00.toInt(), 0xFFFFFFFF.toInt(),
            0xFF00FF00.toInt(), 0xFFFFFFFF.toInt(), 0xFFFFFFFF.toInt(), 0xFF00FF00.toInt(),
            0xFF0000FF.toInt(), 0xFFFFFFFF.toInt(), 0xFFFFFFFF.toInt(), 0xFF00FF00.toInt(),
            0xFF0000FF.toInt(), 0xFF00FF00.toInt(), 0xFF00FF00.toInt(), 0xFFFF0000.toInt(),
        )
        val img = frameImage("prim-flip", FLIP_SIDE, FLIP_SIDE, argb)
        val quads = listOf(
            SceneQuad(img, FloatRect(FLIP_COL0_X, FLIP_ROW1_Y, FLIP_DST, FLIP_DST), z = 1),
            SceneQuad(img, FloatRect(FLIP_COL1_X, FLIP_ROW1_Y, FLIP_DST, FLIP_DST), z = 2, flipX = true),
            SceneQuad(img, FloatRect(FLIP_COL2_X, FLIP_ROW1_Y, FLIP_DST, FLIP_DST), z = 3, flipY = true),
            SceneQuad(img, FloatRect(FLIP_COL0_X, FLIP_ROW2_Y, FLIP_DST, FLIP_DST), z = 4, flipX = true, flipY = true),
            SceneQuad(
                img,
                FloatRect(FLIP_COL1_X, FLIP_ROW2_Y, FLIP_DST, FLIP_DST),
                z = 5,
                opacity = FLIP_ALPHA,
            ),
        )
        return primitiveFrame(FrameImages(scene = quads))
    }
}
