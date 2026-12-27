package com.kotera.port.tools.wgpu.parity

import com.kotera.port.render.ir.FloatRect
import com.kotera.port.render.ir.FrameImages
import com.kotera.port.render.ir.SceneQuad
import com.kotera.port.render.ir.SceneSolid
import com.kotera.port.tools.wgpu.CANVAS_BG

// ---- s1：先 RECT 后文字 ----
private const val S1_BLOCK_X = 24f
private const val S1_BLOCK_Y = 40f
private const val S1_BLOCK_W = 120f
private const val S1_BLOCK_H = 48f
private const val S1_BODY_X = 30
private const val S1_BODY_Y = 80
private const val BG_PT_X = 10
private const val BG_PT_Y = 10

// ---- s2：先文字后 RECT ----
private const val S2_BLOCK_X = 24f
private const val S2_BLOCK_Y = 40f
private const val S2_BLOCK_W = 120f
private const val S2_BLOCK_H = 48f
private const val S2_BODY_X = 30
private const val S2_BODY_Y = 46

// ---- s3：内联图压背景块 ----
private const val S3_BLOCK_X = 16f
private const val S3_BLOCK_Y = 16f
private const val S3_BLOCK_W = 120f
private const val S3_BLOCK_H = 80f
private const val S3_QUAD_X = 32f
private const val S3_QUAD_Y = 32f
private const val S3_QUAD_W = 48f
private const val S3_QUAD_H = 36f
private const val S3_CP_TL_X = 34
private const val S3_CP_TL_Y = 34
private const val S3_CP_TR_X = 76
private const val S3_CP_BL_X = 34
private const val S3_CP_BR_X = 76
private const val S3_CP_BR_Y = 64
private const val S3_CP_BG_X = 120
private const val S3_CP_BG_Y = 88

// ---- s4：正文后 CBG ----
private const val S4_CBG_X = 40f
private const val S4_CBG_Y = 60f
private const val S4_CBG_W = 120f
private const val S4_CBG_H = 56f
private const val S4_BODY_X = 100
private const val S4_BODY_Y = 88

// ---- s5：镜像 + 透明度 ----
private const val S5_DST = 48f
private const val S5_ROW1_Y = 20f
private const val S5_ROW2_Y = 100f
private const val S5_COL0_X = 16f
private const val S5_COL1_X = 80f
private const val S5_COL2_X = 144f
private const val S5_OPACITY = 128
private const val S5_CP_Y = 22
private const val S5_CP_TL_X = 18
private const val S5_CP_TR_X = 82
private const val S5_CP_BL_X = 146

// ---- s6/s7：释放/按下/焦点主图 ----
private const val S6_QUAD_X = 24f
private const val S6_QUAD_Y = 40f
private const val S6_QUAD_W = 56f
private const val S6_QUAD_H = 56f
private const val S6_BODY_X = 30
private const val S6_BODY_Y = 46

// ---- 场景 1：先 RECT 后文字（块垫底，文字压在块上；命令序：块 → 字形）----
internal fun s1BlockUnderText(): SceneCase {
    val solids = listOf(
        SceneSolid(FloatRect(S1_BLOCK_X, S1_BLOCK_Y, S1_BLOCK_W, S1_BLOCK_H), BLUE, z = 1),
    )
    val cmd = textCommand(row = 1, colStart = 2, fore = WHITE, keys = hiragana("あいうえお"))
    val frame = parityFrame(images = FrameImages(solids = solids), commands = listOf(cmd))
    return SceneCase(
        name = "s1_block_under_text",
        frame = frame,
        gate = GateKind.TEXT,
        checkpoints = listOf(
            Checkpoint(S1_BODY_X, S1_BODY_Y, BLUE, "块内底部条带（避开字形）"),
            Checkpoint(BG_PT_X, BG_PT_Y, CANVAS_BG, "块外背景"),
        ),
        note = "先 RECT 后文字：块垫底，字形段压在块上；同 z 命令序由编码器 DRAW_ORDER 决胜。",
    )
}

// ---- 场景 2：先文字后 RECT（块压住文字；命令序：字形 → 块）----
internal fun s2TextUnderBlock(): SceneCase {
    val cmd = textCommand(row = 1, colStart = 2, fore = WHITE, keys = hiragana("かきくけこ"))
    val solids = listOf(
        SceneSolid(FloatRect(S2_BLOCK_X, S2_BLOCK_Y, S2_BLOCK_W, S2_BLOCK_H), RED, z = 2),
    )
    val frame = parityFrame(images = FrameImages(solids = solids), commands = listOf(cmd))
    return SceneCase(
        name = "s2_text_under_block",
        frame = frame,
        gate = GateKind.SOLID,
        checkpoints = listOf(
            Checkpoint(S2_BODY_X, S2_BODY_Y, RED, "块内（文字被覆盖）"),
            Checkpoint(BG_PT_X, BG_PT_Y, CANVAS_BG, "块外背景"),
        ),
        note = "先文字后 RECT：块在文字之上，块内像素必须是块色，文字不得透出。",
    )
}

// ---- 场景 3：非逃逸内联图与背景块重叠（图压在深色背景块上）----
internal fun s3ImageOverBgBlock(): SceneCase {
    val solids = listOf(
        SceneSolid(FloatRect(S3_BLOCK_X, S3_BLOCK_Y, S3_BLOCK_W, S3_BLOCK_H), DARK, z = 1),
    )
    val quad = SceneQuad(
        atlas4x4(TEX_RED, TEX_GREEN, TEX_BLUE, TEX_WHITE),
        FloatRect(S3_QUAD_X, S3_QUAD_Y, S3_QUAD_W, S3_QUAD_H),
        z = 2,
    )
    val frame = parityFrame(images = FrameImages(scene = listOf(quad), solids = solids))
    return SceneCase(
        name = "s3_inline_image_over_bg_block",
        frame = frame,
        gate = GateKind.IMAGE,
        checkpoints = listOf(
            Checkpoint(S3_CP_TL_X, S3_CP_TL_Y, TEX_RED, "四边形左上纹素"),
            Checkpoint(S3_CP_TR_X, S3_CP_TL_Y, TEX_GREEN, "四边形右上纹素"),
            Checkpoint(S3_CP_BL_X, S3_CP_BR_Y, TEX_BLUE, "四边形左下纹素"),
            Checkpoint(S3_CP_BR_X, S3_CP_BR_Y, TEX_WHITE, "四边形右下纹素"),
            Checkpoint(S3_CP_BG_X, S3_CP_BG_Y, DARK, "背景块外露区"),
        ),
        note = "非逃逸内联图压背景块：图区四角纹素与背景块外露区分别核对。",
    )
}

// ---- 场景 4：逃逸图与正文后 CBG 遮挡（depth<0 的 CBG 在正文之后落笔压住正文）----
internal fun s4AfterTextCbgOverBody(): SceneCase {
    val bg = SceneSolid(FloatRect(0f, 0f, CANVAS_W.toFloat(), CANVAS_H.toFloat()), CBG_BODY, z = 0)
    val cmd = textCommand(row = 2, colStart = 2, fore = WHITE, keys = hiragana("たちつてと"))
    val cbg = SceneQuad(
        atlas4x4(PURPLE, PURPLE, PURPLE, PURPLE),
        FloatRect(S4_CBG_X, S4_CBG_Y, S4_CBG_W, S4_CBG_H),
        z = CBG_Z,
    )
    val frame = parityFrame(images = FrameImages(scene = listOf(cbg), solids = listOf(bg)), commands = listOf(cmd))
    return SceneCase(
        name = "s4_after_text_cbg_over_body",
        frame = frame,
        gate = GateKind.IMAGE,
        checkpoints = listOf(
            Checkpoint(S4_BODY_X, S4_BODY_Y, PURPLE, "正文后 CBG 区内"),
            Checkpoint(BG_PT_X, BG_PT_Y, CBG_BODY, "CBG 外背景"),
        ),
        note = "CAP-71 depth 语义：正文 depth=0；depth<0 的 CBG 在正文之后落笔（EmueraConsole.cs:1850-1857），压住正文。",
    )
}

// ---- 场景 5：FLIP_X / FLIP_Y 组合 + 透明度 opacity ----
internal fun s5FlipMirrorOpacity(): SceneCase {
    val atlas = atlas4x4(
        TEX_RED, TEX_GREEN, TEX_GREEN, TEX_WHITE,
        TEX_GREEN, TEX_WHITE, TEX_WHITE, TEX_GREEN,
        TEX_BLUE, TEX_WHITE, TEX_WHITE, TEX_GREEN,
        TEX_BLUE, TEX_GREEN, TEX_GREEN, TEX_RED,
    )
    val quads = listOf(
        SceneQuad(atlas, FloatRect(S5_COL0_X, S5_ROW1_Y, S5_DST, S5_DST), z = 1),
        SceneQuad(atlas, FloatRect(S5_COL1_X, S5_ROW1_Y, S5_DST, S5_DST), z = 2, flipX = true),
        SceneQuad(atlas, FloatRect(S5_COL2_X, S5_ROW1_Y, S5_DST, S5_DST), z = 3, flipY = true),
        SceneQuad(atlas, FloatRect(S5_COL0_X, S5_ROW2_Y, S5_DST, S5_DST), z = 4, flipX = true, flipY = true),
        SceneQuad(atlas, FloatRect(S5_COL1_X, S5_ROW2_Y, S5_DST, S5_DST), z = 5, opacity = S5_OPACITY),
    )
    val frame = parityFrame(images = FrameImages(scene = quads))
    return SceneCase(
        name = "s5_flip_mirror_opacity",
        frame = frame,
        gate = GateKind.IMAGE,
        checkpoints = listOf(
            Checkpoint(S5_CP_TL_X, S5_CP_Y, TEX_RED, "原图左上=红"),
            Checkpoint(S5_CP_TR_X, S5_CP_Y, TEX_WHITE, "flipX 左上=原图右上=白"),
            Checkpoint(S5_CP_BL_X, S5_CP_Y, TEX_BLUE, "flipY 左上=原图左下=蓝"),
        ),
        note = "镜像绕目标矩形中心（UV 交换）；第五块 opacity=128 半透明叠底。",
    )
}

// ---- 场景 6a：CBG 释放态主图（spriteName）----
internal fun s6aCbgReleasedBase(): SceneCase {
    val quad = SceneQuad(
        atlas4x4(RED, RED, RED, RED),
        FloatRect(S6_QUAD_X, S6_QUAD_Y, S6_QUAD_W, S6_QUAD_H),
        z = 1,
    )
    val frame = parityFrame(images = FrameImages(scene = listOf(quad)))
    return SceneCase(
        name = "s6a_cbg_released_sprite_a",
        frame = frame,
        gate = GateKind.IMAGE,
        checkpoints = listOf(Checkpoint(S6_BODY_X, S6_BODY_Y, RED, "释放态主图纹素")),
        note = "CBG 按钮释放态取 spriteName；按下换图选择契约见 CbgButtonStateTest（结构化），本场景量像素。",
    )
}

// ---- 场景 6b：CBG 按下态换图（spriteNameB）----
internal fun s6bCbgPressedSpriteB(): SceneCase {
    val quad = SceneQuad(
        atlas4x4(GREEN, GREEN, GREEN, GREEN),
        FloatRect(S6_QUAD_X, S6_QUAD_Y, S6_QUAD_W, S6_QUAD_H),
        z = 1,
    )
    val frame = parityFrame(images = FrameImages(scene = listOf(quad)))
    return SceneCase(
        name = "s6b_cbg_pressed_sprite_b",
        frame = frame,
        gate = GateKind.IMAGE,
        checkpoints = listOf(Checkpoint(S6_BODY_X, S6_BODY_Y, GREEN, "按下态 spriteNameB 纹素")),
        note = "pressedCbgButtons 命中后同值按钮层换 spriteNameB（CbgLayerSnapshot.spriteNameB）。",
    )
}

// ---- 场景 7：CBG 按钮焦点态（焦点通道未接线，在册台账）----
internal fun s7CbgFocusChannel(): SceneCase {
    val quad = SceneQuad(
        atlas4x4(YELLOW, YELLOW, YELLOW, YELLOW),
        FloatRect(S6_QUAD_X, S6_QUAD_Y, S6_QUAD_W, S6_QUAD_H),
        z = 1,
    )
    val frame = parityFrame(images = FrameImages(scene = listOf(quad)))
    return SceneCase(
        name = "s7_cbg_focus_channel",
        frame = frame,
        gate = GateKind.IMAGE,
        checkpoints = listOf(Checkpoint(S6_BODY_X, S6_BODY_Y, YELLOW, "释放态主图纹素")),
        note = "焦点/悬停态暂无独立通道（按下与焦点同走 pressedCbgButtons）；本帧只验释放态主图。",
    )
}
