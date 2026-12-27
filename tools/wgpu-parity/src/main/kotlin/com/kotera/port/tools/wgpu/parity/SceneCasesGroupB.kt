package com.kotera.port.tools.wgpu.parity

import com.kotera.port.render.ir.FloatRect
import com.kotera.port.render.ir.FrameImages
import com.kotera.port.render.ir.SceneQuad
import com.kotera.port.render.ir.SceneSolid
import com.kotera.port.tools.wgpu.CANVAS_BG
import java.awt.Rectangle

// ---- s8：帧动画半幅 src ----
private const val S8_QUAD_Y = 40f
private const val S8_DST = 48f
private const val S8_FRAME0_X = 24f
private const val S8_FRAME1_X = 120f
private const val S8_CP0_X = 26
private const val S8_CP1_X = 130
private const val S8_CP_Y = 42

// ---- s9：子矩形 UV ----
private const val S9_QUAD_X = 48f
private const val S9_QUAD_Y = 48f
private const val S9_DST = 48f
private const val S9_CP_X = 66
private const val S9_CP_Y = 66

// ---- s10：圆角 + 渐变 + 竖带 ----
private const val S10_ROUND_X = 16f
private const val S10_ROUND_Y = 16f
private const val S10_ROUND_W = 110f
private const val S10_ROUND_H = 56f
private const val S10_ROUND_R = 10f
private const val S10_GRAD_X = 16f
private const val S10_GRAD_Y = 88f
private const val S10_GRAD_W = 110f
private const val S10_GRAD_H = 40f
private const val S10_BAND_X = 150f
private const val S10_BAND_A_Y = 24f
private const val S10_BAND_B_Y = 44f
private const val S10_BAND_W = 40f
private const val S10_BAND_H = 20f
private const val S10_BLOCK_X = 30
private const val S10_BLOCK_Y = 30
private const val S10_BAND_CP_X = 170
private const val S10_BAND_A_CP_Y = 32
private const val S10_BAND_B_CP_Y = 52

// ---- s11：多字体混排 ----
private const val S11_BG2_X = 200
private const val S11_BG2_Y = 180
private const val BG_PT_X = 10
private const val BG_PT_Y = 10
private const val STYLE_BOLD = 1
private const val STYLE_ITALIC = 2
private const val STYLE_BOLD_ITALIC = 3

// ---- 场景 8：CBG 帧动画 + 源矩形裁切（两帧并排图集，逐帧 src 子矩形）----
internal fun s8AnimationSrcRect(): SceneCase {
    val frame0 = SceneQuad(
        animFrameImage(right = false),
        FloatRect(S8_FRAME0_X, S8_QUAD_Y, S8_DST, S8_DST),
        z = 1,
    )
    val frame1 = SceneQuad(
        animFrameImage(right = true),
        FloatRect(S8_FRAME1_X, S8_QUAD_Y, S8_DST, S8_DST),
        z = 2,
    )
    val frame = parityFrame(images = FrameImages(scene = listOf(frame0, frame1)))
    return SceneCase(
        name = "s8_animation_src_rect",
        frame = frame,
        gate = GateKind.IMAGE,
        checkpoints = listOf(
            Checkpoint(S8_CP0_X, S8_CP_Y, TEX_RED, "帧0 左上纹素"),
            Checkpoint(S8_CP1_X, S8_CP_Y, TEX_GREEN, "帧1 内部纹素（避开 src 半幅边界采样缝）"),
        ),
        note = "图集 8×8：左半帧0 纯红、右半帧1 纯绿；src=SourceBox(0,0,4,8) 与 (4,0,4,8)。",
    )
}

// ---- 场景 9：子矩形 UV 源图（整幅图集 + 非整图 src 子矩形，验证不整图拉伸）----
internal fun s9SubrectUvAtlas(): SceneCase {
    val atlas = atlas8x8Ramp()
    val quad = SceneQuad(
        atlas,
        FloatRect(S9_QUAD_X, S9_QUAD_Y, S9_DST, S9_DST),
        z = 1,
    )
    val frame = parityFrame(images = FrameImages(scene = listOf(quad)))
    return SceneCase(
        name = "s9_subrect_uv_atlas",
        frame = frame,
        gate = GateKind.IMAGE,
        checkpoints = listOf(
            // dst 内 src(3,3) 纹素中心：ramp 理论值 (84,84,128)；AWT/wgpu 双侧 8-bit 取整同为 (85,85,128)。
            Checkpoint(S9_CP_X, S9_CP_Y, RAMP_CENTER, "dst 纹素中心 ↔ src(3,3)"),
        ),
        note = "src=SourceBox(2,2,4,4) 缩放到 48×48；KTX2 压缩纹理解码等价性 BLOCKED(无设备)。",
    )
}

// ---- 场景 10：div 圆角 + 多段渐变 + bandResources 竖带堆叠 ----
internal fun s10DivRoundedGradientBand(): SceneCase {
    val rounded = SceneSolid(
        FloatRect(S10_ROUND_X, S10_ROUND_Y, S10_ROUND_W, S10_ROUND_H),
        BLUE,
        z = 1,
        radiusPx = floatArrayOf(S10_ROUND_R, S10_ROUND_R, S10_ROUND_R, S10_ROUND_R),
    )
    val gradient = SceneSolid(
        FloatRect(S10_GRAD_X, S10_GRAD_Y, S10_GRAD_W, S10_GRAD_H),
        GRAD_YELLOW,
        z = 2,
        gradientArgb = intArrayOf(GRAD_YELLOW, GRAD_GREEN, GRAD_CYAN),
    )
    val bandA = SceneQuad(
        atlas4x4(BAND_A, resource = "cap01m-band-a"),
        FloatRect(S10_BAND_X, S10_BAND_A_Y, S10_BAND_W, S10_BAND_H),
        z = 3,
    )
    val bandB = SceneQuad(
        atlas4x4(BAND_B, resource = "cap01m-band-b"),
        FloatRect(S10_BAND_X, S10_BAND_B_Y, S10_BAND_W, S10_BAND_H),
        z = 4,
    )
    val frame = parityFrame(images = FrameImages(scene = listOf(bandA, bandB), solids = listOf(rounded, gradient)))
    return SceneCase(
        name = "s10_div_rounded_gradient_band",
        frame = frame,
        gate = GateKind.SOLID,
        checkpoints = listOf(
            Checkpoint(S10_BLOCK_X, S10_BLOCK_Y, BLUE, "圆角块内部"),
            Checkpoint(S10_BAND_CP_X, S10_BAND_A_CP_Y, BAND_A, "竖带上片 band_a"),
            Checkpoint(S10_BAND_CP_X, S10_BAND_B_CP_Y, BAND_B, "竖带下片 band_b"),
        ),
        note = "bandResources 竖带块：上片/下片按目标块自上而下堆叠；圆角与渐变互斥（wire 无圆角+渐变表达）。" +
            "渐变条带在两路线性插值下逐像素差 1–2 级，不设单点精确检查点，残差见台账 s10。",
    )
}

// ---- 场景 11：多字体混排粗/斜体（family × styleMask 组合）----
internal fun s11MultiFontBoldItalic(): SceneCase {
    val rows = listOf(
        Triple("Saitamaar", 0, "ABC123"),
        Triple("MS Gothic", STYLE_BOLD, "DEF456"),
        Triple("Saitamaar", STYLE_ITALIC, "GHI789"),
        Triple("MS Gothic", STYLE_BOLD_ITALIC, "JKL012"),
    )
    val commands = rows.mapIndexed { row, (font, mask, text) ->
        textCommand(
            row = row,
            colStart = 2,
            fore = WHITE,
            keys = ascii(text, font, mask),
            styleMask = mask,
        )
    }
    val frame = parityFrame(images = FrameImages.EMPTY, commands = commands)
    return SceneCase(
        name = "s11_multi_font_bold_italic",
        frame = frame,
        gate = GateKind.TEXT,
        checkpoints = listOf(
            Checkpoint(BG_PT_X, BG_PT_Y, CANVAS_BG, "字形外背景"),
            Checkpoint(S11_BG2_X, S11_BG2_Y, CANVAS_BG, "右下角背景"),
        ),
        roi = Rectangle(0, 0, CANVAS_W, CANVAS_H),
        note = "styleMask：1=粗体 2=斜体 3=粗斜；字形走位图旁路（AWT 位图随帧上传），AA 容差见 TEXT 闸。",
    )
}
