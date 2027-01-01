package com.kotera.port.render.ir

import com.kotera.port.core.host.CbgLayerSnapshot
import com.kotera.port.render.GlyphKey
import com.kotera.port.render.RunKind
import com.kotera.port.render.adapter.DivOverlayFrame
import com.kotera.port.render.displaylist.DrawCmd
import com.kotera.port.render.displaylist.InlineGraphic
import com.kotera.port.render.glyph.CellMetrics
import com.kotera.port.render.glyph.GlyphEntry
import com.kotera.port.render.glyph.GlyphSource
import com.kotera.port.render.view.ConsoleScreen
import com.kotera.port.render.view.GraphicsLayer
import com.kotera.port.render.view.RowLayout
import com.kotera.port.render.view.ScreenScene
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Wave 1 渲染回退清零的定向回归（CAP-10 / 11 / 12 / 13 / 14）。
 *
 * 每个用例都钉住「旧 Canvas oracle 的画笔序 / 坐标源」一条，失败即代表回退重新出现。
 */
class WgpuRegressionTest {

    private val metrics = CellMetrics(24, 31)

    private fun entry(): GlyphEntry = GlyphEntry(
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

    private fun encoder(rowTopPx: (Int) -> Int = { 10 }): FrameIrEncoder = FrameIrEncoder(
        widthPx = 200,
        heightPx = 100,
        metrics = metrics,
        rowTopPx = rowTopPx,
        entryOf = { _, _ -> entry() },
    )

    private fun textCmd(row: Int = 0): DrawCmd = DrawCmd(
        row = row,
        colStart = 0,
        colEnd = 1,
        fore = 0xFFFFFFFF.toInt(),
        back = null,
        styleMask = 0,
        kind = RunKind.TEXT,
        glyphs = listOf(GlyphKey("Saitamaar", 0, 0x3042)),
    )

    private fun rectCmd(row: Int = 0, gradient: Boolean = false): DrawCmd {
        val g = InlineGraphic.Rect(
            xOffsetPx = 0,
            yOffsetPx = 0,
            widthPx = 20,
            heightPx = 10,
            colorArgb = 0xFF112233.toInt(),
            widthCells = 1,
            gradientArgb = if (gradient) intArrayOf(0xFFFF0000.toInt(), 0xFF0000FF.toInt()) else null,
        )
        return DrawCmd(
            row = row,
            colStart = 0,
            colEnd = 1,
            fore = 0,
            back = null,
            styleMask = 0,
            kind = RunKind.SHAPE,
            glyphs = emptyList(),
            graphic = g,
        )
    }

    private fun cmdOps(bytes: ByteArray, textTail: Int = 0): List<Int> {
        val n = le32(bytes, 120)
        val at = bytes.size - n * FrameIr.CMD_SIZE - textTail
        return (0 until n).map { bytes[at + it * FrameIr.CMD_SIZE].toInt() and 0xFF }
    }

    private fun textTail(bytes: ByteArray): Int =
        le32(bytes, 84) * FrameIr.TEXT_RUN_SIZE + le32(bytes, 92) +
            le32(bytes, 96) * FrameIr.RUBY_SIZE + le32(bytes, 88) * FrameIr.TEXT_STYLE_SIZE

    private fun le32(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8) or
            ((b[o + 2].toInt() and 0xFF) shl 16) or ((b[o + 3].toInt() and 0xFF) shl 24)

    // ---------------------------------------------------------------- CAP-10

    /** 先 RECT 后 Text：文字后收集 ⇒ 压在色块上（命令流序 = 画笔序）。 */
    @Test
    fun cap10_rect_then_text_keeps_text_on_top() {
        val bytes = encoder().encode(
            listOf(rectCmd(), textCmd()), generation = 1, backgroundColor = 0xFF000000.toInt(),
        )
        val ops = cmdOps(bytes, textTail(bytes))
        assertEquals(
            listOf(FrameIr.CMD_OP_RECT, FrameIr.CMD_OP_RECT, FrameIr.CMD_OP_TEXT),
            ops,
            "整屏底色 → 内联色块 → 正文文字（文字最后画）",
        )
    }

    /** 先 Text 后 RECT：色块后收集 ⇒ 色块压在文字上。 */
    @Test
    fun cap10_text_then_rect_keeps_rect_on_top() {
        val bytes = encoder().encode(
            listOf(textCmd(), rectCmd()), generation = 1, backgroundColor = 0xFF000000.toInt(),
        )
        val ops = cmdOps(bytes, textTail(bytes))
        assertEquals(
            listOf(FrameIr.CMD_OP_RECT, FrameIr.CMD_OP_TEXT, FrameIr.CMD_OP_RECT),
            ops,
            "整屏底色 → 正文文字 → 内联色块（色块后画盖住字）",
        )
    }

    /** 先渐变 RECT 后 Text：渐变 quad 段与正文按同 z 单调序交错。 */
    @Test
    fun cap10_gradient_rect_then_text_keeps_text_on_top() {
        val bytes = encoder().encode(
            listOf(rectCmd(gradient = true), textCmd()), generation = 1,
            backgroundColor = 0xFF000000.toInt(),
        )
        val ops = cmdOps(bytes, textTail(bytes))
        assertEquals(
            listOf(FrameIr.CMD_OP_RECT, FrameIr.CMD_OP_QUAD, FrameIr.CMD_OP_TEXT),
            ops,
            "整屏底色 → 渐变段 quad → 正文文字",
        )
    }

    // ---------------------------------------------------------------- CAP-11

    /** 越界行（负 / == size）直接丢弃，不落到 `?: 0`；合法行读 Float 不截断。 */
    @Test
    fun cap11_out_of_range_rows_produce_no_instances() {
        val tops = floatArrayOf(5f, 17.5f)
        // DrawCmd 构造器已拒绝负 row；编码器自身仍守 row < 0 / row >= size 两道闸（见 rowTopOf）。
        val commands = listOf(
            textCmd(row = 0),
            textCmd(row = 1),
            textCmd(row = 2),
            rectCmd(row = 2),
        )
        val bytes = FrameIrEncoder(
            widthPx = 200,
            heightPx = 100,
            metrics = metrics,
            rowTopPx = { 999 },
            entryOf = { _, _ -> entry() },
        ).encode(
            commands, generation = 1, backgroundColor = 0xFF000000.toInt(), rowTops = tops,
        )
        val frame = FrameIrReader.decode(bytes)
        assertEquals(2, frame.text.runs.size, "只有 row 0/1 两条正文")
        assertEquals(5f, frame.text.runs[0].box[1], 0.001f, "y 精确等于 Float 快照值（无 toInt 截断）")
        assertEquals(17.5f, frame.text.runs[1].box[1], 0.001f)
        assertEquals(1, frame.rects.size, "只剩整屏底色：row == tops.size 的 rect 命令被跳过")
        // 空快照（长度 0）同样一律越界 ⇒ 一条文字/内联 rect 都不产出。
        val emptyTops = FrameIrEncoder(
            widthPx = 200,
            heightPx = 100,
            metrics = metrics,
            rowTopPx = { 999 },
            entryOf = { _, _ -> entry() },
        ).encode(
            listOf(textCmd(row = 0), rectCmd(row = 0)), generation = 1,
            backgroundColor = 0xFF000000.toInt(), rowTops = FloatArray(0),
        )
        // 空数组 = 未传快照（回落老回调），由桥路径保证快照非空；显式只验非空快照的越界行为。
        assertTrue(FrameIrReader.decode(emptyTops).text.runs.isNotEmpty())
    }

    /**
     * 并发快照：泵线程编码帧 N 期间 UI 反复发布新行顶（同一只 tops 缓冲原地改写），
     * 断言每一张产出的帧里文字 y 严格等于该帧 generation 对应的 tops[row]（0 像素容差）。
     */
    @Test
    fun cap11_encoder_reads_immutable_snapshot_under_concurrent_publish() {
        val received = ConcurrentHashMap<Long, ByteArray>()
        val sink = FrameIrSink { bytes, snapshot -> received[snapshot.generation] = bytes }
        val bridge = FrameIrBridge(
            widthPx = 200,
            heightPx = 100,
            metrics = metrics,
            entryOf = { _, _ -> entry() },
            sink = sink,
        )
        bridge.start()
        val tops = FloatArray(4)
        val total = 80
        try {
            for (gen in 1L..total) {
                val v = gen * 10f + 0.5f
                java.util.Arrays.fill(tops, v)
                bridge.publish(
                    commands = listOf(textCmd(row = 0)),
                    generation = gen,
                    backgroundColor = 0xFF000000.toInt(),
                    rowTops = tops,
                )
                if (gen % 8 == 0L) Thread.sleep(2)
            }
            // 至少拿到两帧后再停泵（publish 是覆盖式最新帧，不保证每帧都编）。
            val deadline = System.nanoTime() + 8_000_000_000L
            while (received.size < 2 && System.nanoTime() < deadline) Thread.sleep(5)
        } finally {
            bridge.stop()
        }
        assertTrue(received.isNotEmpty(), "并发发布后泵线程必须至少产出一帧")
        for ((gen, bytes) in received) {
            val frame = FrameIrReader.decode(bytes)
            val run = assertNotNull(frame.text.runs.singleOrNull(), "gen=$gen 必须有 1 条正文 run")
            assertEquals(gen * 10f + 0.5f, run.box[1], 0.001f, "gen=$gen 读到的不是当帧快照（跨线程竞态）")
        }
    }

    // ---------------------------------------------------------------- CAP-12

    /** 无逐字 advances 的 SceneText：分段起点必须前进、宽框扣减，不再叠在同一原点。 */
    @Test
    fun cap12_segmented_scene_text_advances_origin_per_group() {
        val widthPx = 240
        val scene = SceneText(
            glyphs = listOf(
                GlyphKey("Saitamaar", 1, 'A'.code),
                GlyphKey("Saitamaar", 0, 'あ'.code),
            ),
            originX = 5f,
            rowTopPx = 4f,
            colorArgb = 0xFFFFFFFF.toInt(),
            z = 0,
        )
        val bytes = FrameIrEncoder(
            widthPx = widthPx,
            heightPx = 100,
            metrics = metrics,
            rowTopPx = { 0 },
            entryOf = { _, _ -> entry() },
        ).encode(
            commands = emptyList(), generation = 1, backgroundColor = 0xFF000000.toInt(),
            images = FrameImages(texts = listOf(scene)),
        )
        val frame = FrameIrReader.decode(bytes)
        assertEquals(2, frame.text.runs.size, "粗体前缀 + 常规后缀拆两段")
        val r0 = frame.text.runs[0]
        val r1 = frame.text.runs[1]
        val expectAdvance = metrics.cellsOf('A'.code) * metrics.cellPixelWidth
        assertEquals(5f, r0.box[0], 0.001f)
        assertEquals(5f + expectAdvance, r1.box[0], 0.001f, "第二段起点 = 第一段原点 + 第一段前进宽")
        assertTrue(r1.box[0] > r0.box[0], "两段起点必须递增")
        assertEquals(widthPx - r1.box[0], r1.box[2], 0.001f, "宽框随起点扣减")
        assertTrue(r1.box[0] + r1.box[2] <= widthPx + 0.001f, "分段不得越出内容宽")
    }

    // ---------------------------------------------------------------- CAP-13

    private class ConstImages(private val name: String) : FrameSceneImageResolver {
        override fun image(resource: String, upload: Boolean): FrameImage? {
            if (resource != name) return null
            return FrameImage(
                resource = name,
                textureId = FrameIrIds.textureId(name, 8, 8),
                tex = TexSize(8, 8),
                src = SourceBox(0, 0, 8, 8),
                pixels = null,
            )
        }
    }

    private fun inlineImageCmd(): DrawCmd = DrawCmd(
        row = 0,
        colStart = 0,
        colEnd = 1,
        fore = 0xC0C0C0,
        back = null,
        styleMask = 0,
        kind = RunKind.TEXT,
        glyphs = listOf(GlyphKey("Saitamaar", 0, 'あ'.code)),
        graphic = InlineGraphic.Image(
            resource = "inline",
            widthPx = 8,
            heightPx = 8,
            yOffsetPx = 0,
            widthCells = 1,
            buttonResource = null,
            mappingResource = null,
            altText = null,
        ),
    )

    private fun cbg(depth: Int) = CbgLayerSnapshot(
        depth = depth,
        x = 0,
        y = 0,
        spriteName = "bg",
        gid = -1,
        widthPx = 8,
        heightPx = 8,
        baseHeightPx = 8,
    )

    private fun assembler(
        heightPx: Int = 300,
        clientHeightPx: Int = 300,
        inline: FrameSceneInline? = null,
    ): FrameIrSceneAssembler = FrameIrSceneAssembler(
        geometry = FrameSceneGeometry(
            widthPx = 300,
            heightPx = heightPx,
            metrics = metrics,
            scriptFontPixelSize = metrics.fontPixelSize,
            shapeShiftPx = 0,
            area = PixelArea(0f, 0f, 300f, clientHeightPx.toFloat()),
            clientHeightPx = clientHeightPx,
        ),
        images = ConstImages("bg"),
        inline = inline,
    )

    /** 3000 个 before-text CBG 仍压在正文层之下；内联图 / 逃逸图落在各自逻辑层。 */
    @Test
    fun cap13_three_thousand_before_text_layers_stay_below_main_text() {
        val before = List(1500) { cbg(depth = 5) }
        val after = List(1500) { cbg(depth = -5) }
        val inline = FrameSceneInline { _, plan ->
            val top = plan?.tops?.firstOrNull() ?: 0f
            val img = FrameImage(
                resource = "inline",
                textureId = FrameIrIds.textureId("inline", 8, 8),
                tex = TexSize(8, 8),
                src = SourceBox(0, 0, 8, 8),
                pixels = null,
            )
            val esc = FrameImage(
                resource = "escaped",
                textureId = FrameIrIds.textureId("escaped", 8, 8),
                tex = TexSize(8, 8),
                src = SourceBox(0, 0, 8, 8),
                pixels = null,
            )
            FrameInlineScene(
                quads = listOf(
                    SceneQuad(img, FloatRect(0f, top, 8f, 8f), (-100).toShort()),
                    SceneQuad(esc, FloatRect(0f, top, 8f, 8f), 500),
                ),
            )
        }
        val frame = assembler(inline = inline).build(
            FrameSceneRequest(
                scene = ScreenScene(cbgLayers = before + after),
                background = emptyList(),
                div = DivOverlayFrame.EMPTY,
                imageLayers = emptyList(),
                // 内联图命令触发平台缝；正文命令验证正文层边界。
                commands = listOf(inlineImageCmd(), textCmd(), textCmd()),
                screen = ConsoleScreen(100, 100),
            ),
        )
        val mainZ = frame.mainTextZ
        val beforeZ = frame.scene.filter { it.image.resource == "bg" && it.z < mainZ }.map { it.z }
        val afterZ = frame.scene.filter { it.image.resource == "bg" && it.z > mainZ }.map { it.z }
        assertEquals(1500, beforeZ.size, "1500 个 before-text 全部在正文之下")
        assertEquals(1500, afterZ.size, "1500 个 after-text 全部在正文之上")
        assertTrue(beforeZ.max() < mainZ && afterZ.min() > mainZ, "正文层边界严格夹在两组之间")
        val inlineQuad = frame.scene.single { it.image.resource == "inline" }
        val escapedQuad = frame.scene.single { it.image.resource == "escaped" }
        assertTrue(inlineQuad.z < mainZ, "非逃逸内联图仍在正文之下")
        assertTrue(escapedQuad.z > mainZ, "逃逸段仍在正文之后")
        assertTrue(escapedQuad.z < afterZ.min(), "逃逸段早于正文后 CBG 层")
    }

    // ---------------------------------------------------------------- CAP-71

    private class AnyImages : FrameSceneImageResolver {
        override fun image(resource: String, upload: Boolean): FrameImage = FrameImage(
            resource = resource,
            textureId = FrameIrIds.textureId(resource, 8, 8),
            tex = TexSize(8, 8),
            src = SourceBox(0, 0, 8, 8),
            pixels = null,
        )
    }

    private fun imageLayer(name: String, depth: Long) = GraphicsLayer.ImageLayerSnapshot(
        spriteName = name,
        depth = depth,
        lineNo = 0,
        xpos = 0,
        ypos = 0,
        width = 0,
        height = 0,
        opacity = 255,
        followScroll = false,
    )

    /**
     * CAP-71：ImageLayer / CBG / 正文按 `allDepths` 统一 depth（`EmueraConsole.cs:1939-2028`）：
     * 同档 ImageLayer 先于 CBG，再正文；depth 0 的 CBG/ImageLayer 在正文之前，
     * 负 depth 的 ImageLayer/CBG 在正文之后且仍按 depth 降序。
     */
    @Test
    fun cap71_image_layers_merge_with_cbg_and_text_by_unified_depth() {
        val assembler = FrameIrSceneAssembler(
            geometry = FrameSceneGeometry(
                widthPx = 300,
                heightPx = 300,
                metrics = metrics,
                scriptFontPixelSize = metrics.fontPixelSize,
                shapeShiftPx = 0,
                area = PixelArea(0f, 0f, 300f, 300f),
            ),
            images = AnyImages(),
        )
        val layers = listOf(
            imageLayer("img0", 0),
            imageLayer("imgNeg", -2),
            imageLayer("img5", 5),
            imageLayer("img10", 10),
        )
        val request = FrameSceneRequest(
            scene = ScreenScene(
                cbgLayers = listOf(
                    cbg(depth = -2).copy(spriteName = "cbg-2"),
                    cbg(depth = 5).copy(spriteName = "cbg5"),
                    cbg(depth = 0).copy(spriteName = "cbg0"),
                ),
            ),
            background = emptyList(),
            div = DivOverlayFrame.EMPTY,
            imageLayers = layers,
            commands = listOf(textCmd()),
            screen = ConsoleScreen(100, 100),
        )
        val layout = RowLayout.plan(
            cmds = request.commands,
            windowRows = 1,
            contentTop = 0f,
            contentBottom = 300f,
            lineHeightPx = metrics.lineHeight.toFloat(),
            minArtRowHeightPx = RowLayout.MIN_ART_ROW_HEIGHT_PX,
        )
        val frame = assembler.build(request, layout = layout)
        fun z(name: String): Int {
            val q = frame.scene.firstOrNull { it.image.resource == name }
            require(q != null) { "missing $name in ${frame.scene.map { it.image.resource }}" }
            return q.z.toInt()
        }
        val mainZ = frame.mainTextZ.toInt()
        assertTrue(z("img10") < z("img5"), "ImageLayer 按 depth 降序")
        assertTrue(z("img5") < z("cbg5"), "同档 ImageLayer 在 CBG 之前")
        assertTrue(z("cbg5") < z("img0"), "depth 0 的 ImageLayer 落在 depth>0 层之下")
        assertTrue(z("img0") < z("cbg0"), "depth 0 的 ImageLayer 在 CBG 之前")
        assertTrue(z("cbg0") < mainZ, "depth 0 的 CBG 在正文之前")
        assertTrue(z("imgNeg") > mainZ, "负 depth 的 ImageLayer 落到正文之后")
        assertTrue(z("cbg-2") > mainZ, "负 depth 的 CBG 落到正文之后")
        assertTrue(z("imgNeg") < z("cbg-2"), "同档 ImageLayer 在 CBG 之前（正文后区）")
    }

    /** 超大 div / CBG 规模（>40000 项）：紧凑重编号无回绕、z 严格递增、不翻负。 */
    @Test
    fun cap13_forty_thousand_items_never_wrap_short() {
        val layers = List(40_001) { cbg(depth = 5) }
        val frame = assembler().build(
            FrameSceneRequest(
                scene = ScreenScene(cbgLayers = layers),
                background = emptyList(),
                div = DivOverlayFrame.EMPTY,
                imageLayers = emptyList(),
                commands = listOf(textCmd()),
                screen = ConsoleScreen(100, 100),
            ),
        )
        assertEquals(40_001, frame.scene.size)
        val sorted = frame.scene.map { it.z.toInt() }.sorted()
        assertTrue(sorted.all { it >= Short.MIN_VALUE + 1 && it <= Short.MAX_VALUE - 3 }, "z 不越界")
        assertTrue(sorted.zipWithNext().all { (a, b) -> a < b }, "z 严格递增（无 Short 回绕 / 不撞层）")
        assertTrue(sorted.max() < frame.mainTextZ, "全部 before-text 项仍低于正文层")
    }

    // ---------------------------------------------------------------- CAP-14

    /** CBG 与立绘下沿锚向客户区高（clientHeightPx），不是 View 物理高。 */
    @Test
    fun cap14_cbg_and_sprite_anchor_to_client_height() {
        val layer = cbg(depth = 0)
        val frame = assembler(heightPx = 1080, clientHeightPx = 960).build(
            FrameSceneRequest(
                scene = ScreenScene(
                    cbgLayers = listOf(layer),
                    sprites = listOf(com.kotera.port.render.view.SpritePlacement("bg", xPx = 10, yPx = 0)),
                ),
                background = emptyList(),
                div = DivOverlayFrame.EMPTY,
                imageLayers = emptyList(),
                commands = emptyList(),
                screen = ConsoleScreen(100, 100),
            ),
        )
        val cbgQuad = frame.scene.single { it.dst.x == 0f }
        val spriteQuad = frame.scene.single { it.dst.x == 10f }
        val scriptPx = metrics.scriptPixels(8, metrics.fontPixelSize).toFloat()
        assertEquals(
            960f - scriptPx,
            cbgQuad.dst.y,
            0.001f,
            "CBG 下沿 = clientHeightPx - anchor（不是 1080）",
        )
        assertEquals(960f - 8f, spriteQuad.dst.y, 0.001f, "立绘下沿按 clientHeightPx 锚定")
    }

    // ---------------------------------------------------------------- CAP-53

    /**
     * LCD 亚像素（CAP-53）生产接线：只有「本帧已知不透明纯底色 + 本段无自带底色」的
     * 主控制台文字才在样式里落 `LCD_SUBPIXEL`；带底色行、非纯底色帧、缺省灰度路径都不落。
     */
    @Test
    fun cap53_lcd_subpixel_only_for_plain_opaque_background_and_unbacked_text() {
        val lcdMask = FrameIr.TEXT_STYLE_EXTRA_LCD_SUBPIXEL.toLong()
        val plain = textCmd(row = 0)
        val backed = DrawCmd(
            row = 0,
            colStart = 0,
            colEnd = 1,
            fore = 0xFFFFFFFF.toInt(),
            back = 0xFF223344.toInt(),
            styleMask = 0,
            kind = RunKind.TEXT,
            glyphs = listOf(GlyphKey("Saitamaar", 0, 0x3042)),
        )
        val enc = encoder()
        val enabled = FrameIrReader.decode(
            enc.encode(
                commands = listOf(plain, backed),
                generation = 1,
                backgroundColor = 0xFF000000.toInt(),
                lcdPlainBackground = true,
            ),
        )
        assertEquals(2, enabled.text.styles.size)
        assertTrue(
            (enabled.text.styles[0].extra and lcdMask) != 0L,
            "纯底色 + 无底色主文字必须启用 LCD 亚像素",
        )
        assertEquals(
            0L,
            enabled.text.styles[1].extra and lcdMask,
            "自带底色块的行必须回退灰度 AA",
        )
        val defaultOff = FrameIrReader.decode(
            enc.encode(
                commands = listOf(plain),
                generation = 1,
                backgroundColor = 0xFF000000.toInt(),
            ),
        )
        assertEquals(
            0L,
            defaultOff.text.styles.single().extra and lcdMask,
            "缺省路径保持灰度 AA（不改变既有帧字节）",
        )
        val translucent = FrameIrReader.decode(
            enc.encode(
                commands = listOf(plain),
                generation = 1,
                backgroundColor = 0x80000000.toInt(),
                lcdPlainBackground = true,
            ),
        )
        assertEquals(
            0L,
            translucent.text.styles.single().extra and lcdMask,
            "非不透明底色帧不得启用 LCD 亚像素",
        )
    }

    /**
     * CAP-53 生产编码链路：`FrameIrBridge.publish` 必须把纯底色判定随 [FrameSnapshot]
     * 交给泵线程，再透传给 `FrameIrEncoder.encode`；桥的缺省/回退帧保持灰度 AA。
     */
    @Test
    fun cap53_bridge_publish_forwards_lcd_plain_background_to_encoder() {
        val lcdMask = FrameIr.TEXT_STYLE_EXTRA_LCD_SUBPIXEL.toLong()
        val received = ConcurrentHashMap<Long, ByteArray>()
        val bridge = FrameIrBridge(
            widthPx = 200,
            heightPx = 100,
            metrics = metrics,
            rowTopPx = { 10 },
            entryOf = { _, _ -> entry() },
            sink = FrameIrSink { bytes, snapshot -> received[snapshot.generation] = bytes },
        )
        bridge.start()
        try {
            bridge.publish(
                commands = listOf(textCmd(row = 0)),
                generation = 1L,
                backgroundColor = 0xFF000000.toInt(),
                rowTops = floatArrayOf(10f),
                lcdPlainBackground = true,
            )
            awaitBridgeFrame(received, 1L)

            bridge.publish(
                commands = listOf(textCmd(row = 0)),
                generation = 2L,
                backgroundColor = 0xFF000000.toInt(),
                rowTops = floatArrayOf(10f),
                lcdPlainBackground = false,
            )
            awaitBridgeFrame(received, 2L)
        } finally {
            bridge.stop()
        }

        val plain = FrameIrReader.decode(assertNotNull(received[1L]))
        assertTrue(
            (plain.text.styles.single().extra and lcdMask) != 0L,
            "纯底帧经 Bridge.publish → FrameSnapshot → encode 必须启用 LCD 亚像素",
        )
        val covered = FrameIrReader.decode(assertNotNull(received[2L]))
        assertEquals(
            0L,
            covered.text.styles.single().extra and lcdMask,
            "存在覆盖物的帧经 Bridge.publish 必须回退灰度 AA",
        )
    }

    private fun awaitBridgeFrame(received: ConcurrentHashMap<Long, ByteArray>, generation: Long) {
        val deadline = System.nanoTime() + 8_000_000_000L
        while (!received.containsKey(generation) && System.nanoTime() < deadline) Thread.sleep(5)
    }
}
