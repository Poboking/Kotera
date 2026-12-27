package com.kotera.port.render.ir

import com.kotera.port.render.GlyphKey
import com.kotera.port.render.RunKind
import com.kotera.port.render.displaylist.DrawCmd
import com.kotera.port.render.glyph.CellMetrics
import com.kotera.port.render.glyph.GlyphEntry
import com.kotera.port.render.glyph.GlyphSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * CAP-51/54：带逐格 advances 的文本连续同样式合并成一条 run，目标前进宽随 bit1 尾段写出。
 *
 * 线格式（与 Rust `crates/frame-ir` 同源）：既有段之后 0..3 个 0x00 对齐 pad →
 * `u32 n` → 条目 `[u32 run_index, u32 count, count×f32 目标前进宽 px]`。
 * 本类用本地 LE 切片解析核对，不依赖解码器（解码器归另一 lane）。
 */
class FrameIrTextLineSubmissionTest {

    private val cellW = CellMetrics(24, 31).cellPixelWidth

    private fun encoder() = FrameIrEncoder(
        widthPx = 320,
        heightPx = 100,
        metrics = CellMetrics(24, 31),
        rowTopPx = { 10 },
        entryOf = { _, _ -> glyphEntry() },
    )

    private fun glyphs(count: Int, styleMask: Int, codePoint: Int = 'A'.code) =
        List(count) { GlyphKey("ＭＳ ゴシック", styleMask, codePoint) }

    private fun cmd(
        glyphs: List<GlyphKey>,
        advances: FloatArray,
        colEnd: Int,
        fore: Int = 0x112233,
    ) = DrawCmd(
        row = 0,
        colStart = 0,
        colEnd = colEnd,
        fore = fore,
        back = null,
        styleMask = 0,
        kind = RunKind.TEXT,
        glyphs = glyphs,
        glyphAdvancesCells = advances,
    )

    /** 80 个同字体 / 同颜色 / 同 styleMask 字形 → 合并成 1 条 run，advances 整组进 bit1 尾段。 */
    @Test
    fun console_text_eighty_same_style_merges_into_one_run() {
        val n = 80
        val advances = FloatArray(n) { 1f }
        val bytes = encoder().encode(
            commands = listOf(cmd(glyphs(n, 0), advances, n)),
            generation = 1,
            backgroundColor = 0xFF000000.toInt(),
            contentLeftPx = 5f,
        )
        val decoded = FrameIrReader.decode(bytes)
        assertEquals(1, decoded.text.runs.size, "连续同样式必须合并成一条 run")
        assertEquals(1, decoded.text.styles.size)

        val block = parseAdvances(bytes)
        assertEquals(1, block.size, "尾段 1 条 advances 记录")
        val (runIndex, vals) = block.single()
        assertEquals(0, runIndex)
        assertEquals(n, vals.size)
        vals.forEachIndexed { i, v -> assertEquals(cellW, v, 0.001f, "第 $i 格 advances = 1 格 × 格宽") }

        val run = decoded.text.runs.single()
        assertEquals(5f, run.box[0], 0.001f, "组起点 = contentLeft + 首格列位")
        assertEquals(n * cellW, run.box[2], 0.001f, "盒宽 = 整组目标前进宽")
        // 格位路径不再打 FIT_BOX 整盒拉伸。
        assertEquals(0L, decoded.text.styles.single().extra and FrameIr.TEXT_STYLE_EXTRA_FIT_BOX.toLong())
    }

    /** 中途换 styleMask：正确分段，后段起点 x = 前段格宽累加；各段 advances 子数组分别入尾段。 */
    @Test
    fun console_text_style_change_splits_with_prefixed_origin() {
        val n1 = 30
        val n2 = 20
        val g1 = glyphs(n1, 0)
        val g2 = glyphs(n2, 1)
        val advances = FloatArray(n1 + n2) { 1f }
        val bytes = encoder().encode(
            commands = listOf(cmd(g1 + g2, advances, n1 + n2)),
            generation = 1,
            backgroundColor = 0xFF000000.toInt(),
            contentLeftPx = 5f,
        )
        val decoded = FrameIrReader.decode(bytes)
        assertEquals(2, decoded.text.runs.size, "styleMask 变化必须分成两段")

        val block = parseAdvances(bytes)
        assertEquals(2, block.size)
        assertEquals(n1, block[0].second.size)
        assertEquals(n2, block[1].second.size)
        block[1].second.forEach { assertEquals(cellW, it, 0.001f) }

        val r0 = decoded.text.runs[0]
        val r1 = decoded.text.runs[1]
        assertEquals(5f, r0.box[0], 0.001f)
        assertEquals(n1 * cellW, r0.box[2], 0.001f)
        assertEquals(5f + n1 * cellW, r1.box[0], 0.001f, "后段起点 = 前段格宽累加")
        assertEquals(n2 * cellW, r1.box[2], 0.001f)
    }

    /** 下划线/删除线样式随段下发：同一段内不重复多条装饰矩形（装饰几何由 Rust 按行度量画）。 */
    @Test
    fun underline_mask_group_emits_one_run_with_style_flag() {
        val n = 24
        val advances = FloatArray(n) { 1f }
        val underlineMask = 8
        val bytes = encoder().encode(
            commands = listOf(cmd(glyphs(n, underlineMask), advances, n)),
            generation = 1,
            backgroundColor = 0xFF000000.toInt(),
        )
        val decoded = FrameIrReader.decode(bytes)
        assertEquals(1, decoded.text.runs.size)
        val style = decoded.text.styles.single()
        assertTrue(
            (style.flags and FrameIr.TEXT_STYLE_FLAG_UNDERLINE.toLong()) != 0L,
            "下划线样式位必须随段进样式表",
        )
        // 唯一矩形是整屏底色；下划线/删除线等装饰几何由 Rust 行度量侧画，编码器不另发装饰矩形。
        assertEquals(1, decoded.rects.size, "仅整屏底色，装饰几何不在编码器发矩形")
    }

    /** 场景文本（div / 自由排版）带 advances：同样合并成段，尾段 advances 为 px 目标宽。 */
    @Test
    fun scene_text_advances_merge_into_one_run() {
        val n = 30
        val scene = SceneText(
            glyphs = glyphs(n, 0),
            originX = 7f,
            rowTopPx = 3f,
            colorArgb = 0xFF112233.toInt(),
            z = 4,
            glyphAdvancesCells = FloatArray(n) { 1f },
        )
        val bytes = encoder().encode(
            commands = emptyList(),
            generation = 1,
            backgroundColor = 0xFF000000.toInt(),
            images = FrameImages(texts = listOf(scene)),
        )
        val decoded = FrameIrReader.decode(bytes)
        assertEquals(1, decoded.text.runs.size)
        val block = parseAdvances(bytes)
        assertEquals(1, block.size)
        assertEquals(n, block.single().second.size)
        assertEquals(7f, decoded.text.runs.single().box[0], 0.001f)
    }

    private fun parseAdvances(bytes: ByteArray): List<Pair<Int, FloatArray>> {
        assertTrue(bytes[6].toInt() and FrameIr.HEADER_FLAG_TEXT_ADVANCES != 0, "flags bit1 必须置位")
        // 头部计数偏移（编码器线序：MAGIC@0 / version@4 / flags@6 / generation@8 /
        // screenKey@16 ……）：uploads@52 / quads@60 / rects@64 / gradients@68 /
        // upload_data@72 / specs@76 / runs@84 / styles@88 / text_bytes@92 /
        // commands@120 / ruby@124。
        val nUploads = le32(bytes, 52)
        val uploadData = le32(bytes, 72)
        val nQuads = le32(bytes, 60)
        val nRects = le32(bytes, 64)
        val nGrad = le32(bytes, 68)
        val nSpecs = le32(bytes, 76)
        val nRuns = le32(bytes, 84)
        val nStyles = le32(bytes, 88)
        val textBytes = le32(bytes, 92)
        val nCmds = le32(bytes, 120)
        val nRuby = le32(bytes, 124)
        var off = 128 + nUploads * FrameIr.UPLOAD_META_SIZE + uploadData +
            nQuads * FrameIr.QUAD_INST_SIZE + nRects * FrameIr.RECT_INST_SIZE +
            nGrad * FrameIr.GRADIENT_STOP_SIZE + nSpecs * FrameIr.SPEC_SIZE +
            nCmds * FrameIr.CMD_SIZE + nStyles * FrameIr.TEXT_STYLE_SIZE +
            nRuns * FrameIr.TEXT_RUN_SIZE + textBytes + nRuby * FrameIr.RUBY_SIZE
        val pad = off % 4
        if (pad != 0) off += 4 - pad
        val out = ArrayList<Pair<Int, FloatArray>>()
        val n = le32(bytes, off)
        off += 4
        repeat(n) {
            val runIndex = le32(bytes, off)
            off += 4
            val count = le32(bytes, off)
            off += 4
            val vals = FloatArray(count) { leF32(bytes, off + it * 4) }
            off += count * 4
            out += runIndex to vals
        }
        return out
    }

    private fun glyphEntry(): GlyphEntry = GlyphEntry(
        key = GlyphKey("Saitamaar", 0, 0x3042),
        servedFont = "Saitamaar",
        servedBy = GlyphSource.REQUESTED,
        sizePx = 24,
        advanceCells = 1,
        advancePixels = 12,
        lsbPixels = 1,
        ascentPixels = 18,
        descentPixels = 6,
        bitmapWidth = 8,
        bitmapHeight = 8,
        bitmap = IntArray(64) { 0xFFFFFFFF.toInt() },
    )

    private fun le32(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8) or
            ((b[o + 2].toInt() and 0xFF) shl 16) or ((b[o + 3].toInt() and 0xFF) shl 24)

    private fun leF32(b: ByteArray, o: Int): Float = Float.fromBits(le32(b, o))
}
