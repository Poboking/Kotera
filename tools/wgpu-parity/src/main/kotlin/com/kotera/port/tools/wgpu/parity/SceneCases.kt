package com.kotera.port.tools.wgpu.parity

import com.kotera.port.render.GlyphKey
import com.kotera.port.render.RunKind
import com.kotera.port.render.displaylist.DrawCmd
import com.kotera.port.render.ir.FrameImage
import com.kotera.port.render.ir.FrameImages
import com.kotera.port.render.ir.FrameIrEncoder
import com.kotera.port.render.ir.FrameIrIds
import com.kotera.port.render.ir.SourceBox
import com.kotera.port.render.ir.TexSize
import com.kotera.port.tools.wgpu.CANVAS_BG
import com.kotera.port.tools.wgpu.ParityFrame
import java.awt.Rectangle

/** 一条对拍场景：现场帧 + 闸种类 + 硬检查点 +（可选）ROI 与台账条目。 */
internal data class SceneCase(
    val name: String,
    val frame: ParityFrame,
    val gate: GateKind,
    val checkpoints: List<Checkpoint>,
    val roi: Rectangle? = null,
    val note: String = "",
)

// ---- 画布与度量（与既有原语场景同口径）----
internal const val CANVAS_W = 256
internal const val CANVAS_H = 192
private const val MARGIN = 8
private const val LINE_HEIGHT = 31
internal const val CBG_Z: Short = 500
private const val SHIFT_A = 24
private const val SHIFT_R = 16
private const val SHIFT_G = 8
private const val ALPHA_BYTE = 0xFF
private const val RAMP_BLUE = 0x80
private const val CHANNEL_MAX = 255

// ---- 配色 ----
internal const val WHITE = 0xFFE8E8E8.toInt()
internal const val BLUE = 0xFF3A7BD5.toInt()
internal const val RED = 0xFFC0392B.toInt()
internal const val GREEN = 0xFF30C060.toInt()
internal const val PURPLE = 0xFF7A4FD0.toInt()
internal const val DARK = 0xFF20242C.toInt()
internal const val YELLOW = 0xFFE8C830.toInt()
internal const val TEX_RED = 0xFFFF3030.toInt()
internal const val TEX_GREEN = 0xFF30FF30.toInt()
internal const val TEX_BLUE = 0xFF3030FF.toInt()
internal const val TEX_WHITE = 0xFFFFFFFF.toInt()
internal const val CBG_BODY = 0xFF181C22.toInt()
internal const val GRAD_YELLOW = 0xFFFFFF00.toInt()
internal const val GRAD_GREEN = 0xFF30CC44.toInt()
internal const val GRAD_CYAN = 0xFF00AAFF.toInt()
internal const val BAND_A = 0xFF88AADD.toInt()
internal const val BAND_B = 0xFFCC88AA.toInt()
internal const val RAMP_CENTER = 0xFF555580.toInt()
private const val RAMP_CHANNEL_STEP = 28

// ---- 图集几何 ----
internal const val ATLAS4 = 4
internal const val ANIM8 = 8
internal const val ANIM_HALF_W = 4
internal const val RAMP8 = 8
internal const val RAMP_SRC_X = 2
internal const val RAMP_SRC_Y = 2
internal const val RAMP_SRC_W = 4
internal const val RAMP_SRC_H = 4

// ---- 字形 styleMask 缺省值 ----
private const val STYLE_NORMAL = 0

// ---- 图集展开槽位 ----
private const val COLORS_SINGLE = 1
private const val COLORS_QUAD = 4
private const val COLORS_HEX = ATLAS4 * ATLAS4
private const val SLOT_HALF = 2
private const val SLOT_TL = 0
private const val SLOT_TR = 1
private const val SLOT_BL = 2
private const val SLOT_BR = 3

/** 场景矩阵（CAP-01M）。画布统一 256×192，底色与既有原语场景同值 [CANVAS_BG]。 */
internal object SceneMatrix {
    /** 全部场景（顺序即报告表顺序）。 */
    fun cases(): List<SceneCase> = listOf(
        s1BlockUnderText(),
        s2TextUnderBlock(),
        s3ImageOverBgBlock(),
        s4AfterTextCbgOverBody(),
        s5FlipMirrorOpacity(),
        s6aCbgReleasedBase(),
        s6bCbgPressedSpriteB(),
        s7CbgFocusChannel(),
        s8AnimationSrcRect(),
        s9SubrectUvAtlas(),
        s10DivRoundedGradientBand(),
        s11MultiFontBoldItalic(),
    )
}

// ---- 构造辅助 ----

internal fun parityFrame(images: FrameImages, commands: List<DrawCmd> = emptyList()): ParityFrame = ParityFrame(
    widthPx = CANVAS_W,
    heightPx = CANVAS_H,
    backgroundArgb = CANVAS_BG,
    commands = commands,
    rowTopPx = { row -> MARGIN + row * LINE_HEIGHT },
    images = images,
)

internal fun textCommand(
    row: Int,
    colStart: Int,
    fore: Int,
    keys: List<GlyphKey>,
    styleMask: Int = STYLE_NORMAL,
): DrawCmd = DrawCmd(
    row = row,
    colStart = colStart,
    colEnd = colStart + keys.size,
    fore = fore,
    back = null,
    styleMask = styleMask,
    kind = RunKind.TEXT,
    glyphs = keys,
)

internal fun hiragana(text: String): List<GlyphKey> =
    text.map { GlyphKey("Saitamaar", STYLE_NORMAL, it.code) }

internal fun ascii(text: String, fontName: String, styleMask: Int): List<GlyphKey> =
    text.map { GlyphKey(fontName, styleMask, it.code) }

internal fun atlas4x4(vararg colors: Int, resource: String = "cap01m-4x4"): FrameImage {
    val expanded = when (colors.size) {
        COLORS_SINGLE -> IntArray(COLORS_HEX) { colors[SLOT_TL] }
        COLORS_QUAD -> IntArray(COLORS_HEX) { i ->
            // 2×2 四色各占 2×2 纹素：行0/列0=tl, 行0/列1=tr, 行1/列0=bl, 行1/列1=br。
            val row = i / ATLAS4
            val col = i % ATLAS4
            val slot = if (row < SLOT_HALF) (if (col < SLOT_HALF) SLOT_TL else SLOT_TR) else {
                if (col < SLOT_HALF) SLOT_BL else SLOT_BR
            }
            colors[slot]
        }
        COLORS_HEX -> colors
        else -> error("4×4 图集需要 1/4/16 个色，收到 ${colors.size}")
    }
    val id = FrameIrIds.textureId(resource, ATLAS4, ATLAS4)
    return FrameImage(
        resource = resource,
        textureId = id,
        tex = TexSize(ATLAS4, ATLAS4),
        src = SourceBox(0, 0, ATLAS4, ATLAS4),
        pixels = FrameIrEncoder.argbToRgba(expanded),
    )
}

/** 动画图集 8×8：左半帧0 纯红、右半帧1 纯绿；左右帧各取半幅 src 子矩形。 */
internal fun animFrameImage(right: Boolean): FrameImage {
    val argb = IntArray(ANIM8 * ANIM8)
    for (y in 0 until ANIM8) {
        for (x in 0 until ANIM8) {
            argb[y * ANIM8 + x] = if (x < ANIM_HALF_W) TEX_RED else TEX_GREEN
        }
    }
    val src = if (right) SourceBox(ANIM_HALF_W, 0, ANIM_HALF_W, ANIM8) else SourceBox(0, 0, ANIM_HALF_W, ANIM8)
    val resource = if (right) "cap01m-anim8x8-r" else "cap01m-anim8x8-l"
    val id = FrameIrIds.textureId(resource, ANIM8, ANIM8)
    return FrameImage(
        resource = resource,
        textureId = id,
        tex = TexSize(ANIM8, ANIM8),
        src = src,
        pixels = FrameIrEncoder.argbToRgba(argb),
    )
}

/** 子矩形 ramp 图集：每纹素 (x*28, y*28, 128)，便于核对 UV 落点不拉伸。 */
internal fun atlas8x8Ramp(): FrameImage {
    val argb = IntArray(RAMP8 * RAMP8)
    for (y in 0 until RAMP8) {
        for (x in 0 until RAMP8) {
            val r = (x * RAMP_CHANNEL_STEP).coerceAtMost(CHANNEL_MAX)
            val g = (y * RAMP_CHANNEL_STEP).coerceAtMost(CHANNEL_MAX)
            argb[y * RAMP8 + x] = (ALPHA_BYTE shl SHIFT_A) or (r shl SHIFT_R) or (g shl SHIFT_G) or RAMP_BLUE
        }
    }
    val id = FrameIrIds.textureId("cap01m-ramp8x8", RAMP8, RAMP8)
    return FrameImage(
        resource = "cap01m-ramp8x8",
        textureId = id,
        tex = TexSize(RAMP8, RAMP8),
        src = SourceBox(RAMP_SRC_X, RAMP_SRC_Y, RAMP_SRC_W, RAMP_SRC_H),
        pixels = FrameIrEncoder.argbToRgba(argb),
    )
}
