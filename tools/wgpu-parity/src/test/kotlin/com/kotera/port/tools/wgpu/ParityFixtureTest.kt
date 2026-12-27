package com.kotera.port.tools.wgpu

import com.kotera.port.render.ir.applyFocusedFore
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 夹具自身的结构性判据（不碰 wgpu：位图打包与按钮场景都是纯 JVM 侧产物）。
 *
 * 逐像素对拍由 `tools/wgpu-parity/parity.py` 跑（要真 Vulkan 适配器），这里只钉三件事：
 * ① 位图旁路真的把**每个**字形都变成了一条 quad，且共用**一张**图集纹理；
 * ② 同一现场两次打包逐值相同（重放 sha 不漂）；
 * ③ 按钮场景的命令流确实来自生产 DisplayList（含按钮字色，不是「多色文本」摆拍）。
 */
class ParityFixtureTest {

    private fun options(scene: SceneKind, glyphs: GlyphMode, rows: Int = 12, cols: Int = 20): ParityOptions =
        ParityOptions(
            outDir = File("build/tmp/parity-test"),
            scene = scene,
            glyphs = glyphs,
            cols = cols,
            rows = rows,
            sizePx = SIZE_PX,
            fontName = FONT,
            start = 0,
            fontFile = null,
        )

    @Test
    fun bitmap_bypass_turns_every_glyph_into_one_quad_on_one_atlas() {
        val opt = options(SceneKind.TEXT, GlyphMode.BITMAP)
        val bench = GlyphBench(opt.metrics)
        val frame = TextGridScene(opt).build()
        val images = GlyphAtlasBaker(bench).bake(frame)

        val glyphs = frame.commands.sumOf { it.glyphs.size }
        assertTrue(glyphs > 0, "文字网格场景不该是空的")
        assertEquals(glyphs, images.scene.size, "每个落笔字形必须对应一条 quad")
        assertEquals(1, images.scene.map { it.image.textureId }.distinct().size, "图集必须只有一张纹理")
        val first = images.scene.first().image
        assertTrue(first.pixels != null, "首次出现的条目必须带像素字节（后续只 touch）")
        assertTrue(images.scene.count { it.image.pixels != null } == 1, "同一张图集只许上传一次")
        assertTrue(first.texWidthPx in 1..MAX_ATLAS && first.texHeightPx in 1..MAX_ATLAS, "图集尺寸越界")
    }

    @Test
    fun bitmap_bake_is_replay_stable() {
        val opt = options(SceneKind.TEXT, GlyphMode.BITMAP)
        val bench = GlyphBench(opt.metrics)
        val frame = TextGridScene(opt).build()
        val a = GlyphAtlasBaker(bench).bake(frame)
        val b = GlyphAtlasBaker(bench).bake(frame)
        assertEquals(
            a.scene.map { listOf(it.dst.x, it.dst.y, it.dst.w, it.dst.h, it.image.srcX, it.image.srcY) },
            b.scene.map { listOf(it.dst.x, it.dst.y, it.dst.w, it.dst.h, it.image.srcX, it.image.srcY) },
            "同一现场两次打包必须逐值相同（位集落点不许随 HashMap 序漂）",
        )
    }

    @Test
    fun bitmap_quad_geometry_matches_reference_pen() {
        val opt = options(SceneKind.TEXT, GlyphMode.BITMAP, rows = 2, cols = 4)
        val bench = GlyphBench(opt.metrics)
        val frame = TextGridScene(opt).build()
        val quads = GlyphAtlasBaker(bench).bake(frame).scene
        // 参考路的落点：pen = cellsToPixels(colStart) + lsb，top = rowTop(row)。
        var i = 0
        for (cmd in frame.commands) {
            var pen = bench.metrics.cellsToPixels(cmd.colStart)
            for (key in cmd.glyphs) {
                val e = bench.entry(key)
                val q = quads[i++]
                assertEquals((pen + e.lsbPixels).toFloat(), q.dst.x, "列落点与参考路不一致")
                assertEquals(frame.rowTopPx(cmd.row).toFloat(), q.dst.y, "行顶与参考路不一致")
                pen += e.advancePixels
            }
        }
    }

    @Test
    fun button_scene_commands_come_from_production_display_list() {
        val opt = options(SceneKind.BUTTONS, GlyphMode.TEXT, rows = 23, cols = 40)
        val frame = ButtonScene(opt).build()
        assertTrue(frame.commands.size >= BUTTON_RUNS, "按钮场景命令数过少：${frame.commands.size}")
        val colors = frame.commands.map { it.fore }.distinct()
        assertTrue(colors.size >= 2, "按钮段与正文段必须有不同的字色（实到 $colors）")
        // 生产排版会按 1.3 倍行高把 23 行铺满画布：首行顶 = 0，末行不越界。
        assertTrue(frame.heightPx >= opt.metrics.lineHeight * opt.rows, "画布高不够铺满行窗口")
        assertTrue(frame.commands.all { it.row in 0 until opt.rows }, "行号越出窗口")
    }

    /**
     * 焦点场景的结构判据（S4 §10.5）：`--focus 5` 经**生产命中链**落在 [5] ステータス 上，
     * 且换色只覆盖那一段（同行 [4] 持ち物 不动）。
     *
     * 为什么钉在这里：逐像素 ≤1 由 `parity.py` 在真 Vulkan 上跑，这里只判「指针 → 焦点按钮 →
     * 换色段数」这条链没断 —— 链断了 `parity.py` 只会给出「两边都是普通字色」的假绿。
     */
    @Test
    fun focused_button_scene_marks_exactly_one_run() {
        val opt = options(SceneKind.BUTTONS, GlyphMode.TEXT, rows = 23, cols = 40).copy(focus = "5")
        val frame = ButtonScene(opt).build()
        val focus = assertNotNull(frame.focusedButton, "命中链没算出焦点按钮（--focus 5 应落在 [5] 上）")
        assertEquals("5", focus.value.toString(), "焦点落错按钮：${focus.value}")
        val touched = applyFocusedFore(frame.commands.toMutableList(), focus)
        assertEquals(1, touched, "焦点只许换一段（[5] ステータス），实到 $touched")
    }

    /** 反向证明：同一现场不给 `--focus` ⇒ 一个焦点都没有（否则上面的用例判不出东西）。 */
    @Test
    fun button_scene_without_focus_has_no_focused_button() {
        val opt = options(SceneKind.BUTTONS, GlyphMode.TEXT, rows = 23, cols = 40)
        assertEquals(null, ButtonScene(opt).build().focusedButton, "没给 --focus 却算出了焦点")
    }

    private companion object {
        const val SIZE_PX = 24
        const val FONT = "Saitamaar"
        const val MAX_ATLAS = 4096
        const val BUTTON_RUNS = 5
    }
}
