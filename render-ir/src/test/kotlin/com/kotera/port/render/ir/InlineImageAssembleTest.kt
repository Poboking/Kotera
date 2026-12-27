package com.kotera.port.render.ir

import com.kotera.port.render.GlyphKey
import com.kotera.port.render.adapter.DivOverlayFrame
import com.kotera.port.render.displaylist.DrawCmd
import com.kotera.port.render.displaylist.InlineGraphic
import com.kotera.port.render.glyph.CellMetrics
import com.kotera.port.render.view.ConsoleScreen
import com.kotera.port.render.view.RowLayout
import com.kotera.port.render.view.ScreenRows
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 内联 `<img>` 的**装配契约**（S4 §2 P4-5 5a）。
 *
 * 钉三件事，都是「桌面看不见图」那个缺陷的判据：
 *
 * 1. 平台缝给出的内联四边形**真的落进 FrameImages.scene**，并带 [INLINE_Z]（正文之下、
 *    CBG 之上的那一档）——也就是说「图在不在帧里」由本装配器决定，不再是各宿主自己补表；
 * 2. 只有真出现内联图命令时才向行表要几何（纯文本帧不多算一遍 `RowLayout.plan`）；
 * 3. 没有平台缝（`inline = null`）⇒ 老行为：四边形列表里一个内联图都没有。
 *    这是**反向证明**：本用例红的时候，要么缝没接上，要么装配器把它丢了。
 */
class InlineImageAssembleTest {

    private val metrics = CellMetrics(requestedFontPixelSize = 18, requestedLineHeight = 18)

    /** 内联图 z：与 Android `CanvasConsoleView.Z_INLINE_IMAGE` / 桌面 `ScreenAssembly.INLINE_Z_SCENE` 同值。 */
    private val inlineZ: Short = -100

    private val image = InlineGraphic.Image(
        resource = "TW_title",
        widthPx = 40,
        heightPx = 20,
        yOffsetPx = 3,
        widthCells = 5,
        buttonResource = null,
        mappingResource = null,
        altText = null,
    )

    private val cmd = DrawCmd(
        row = 0,
        colStart = 2,
        colEnd = 7,
        fore = 0xC0C0C0,
        back = null,
        styleMask = 0,
        kind = com.kotera.port.render.RunKind.TEXT,
        glyphs = listOf(GlyphKey("Saitamaar", 0, 'あ'.code)),
        graphic = image,
    )

    private fun screenWithImageRow(): ConsoleScreen =
        ConsoleScreen(clientWidth = 40, maxLog = 64, heightLines = 4).also {
            it.submitSnapshot(listOf(ScreenRows.line(ScreenRows.run("あ"))))
        }

    private fun frameImage(): FrameImage {
        val tex = TexSize(40, 20)
        return FrameImage(
            resource = image.resource,
            textureId = FrameIrIds.textureId(image.resource, 40, 20),
            tex = tex,
            src = SourceBox(0, 0, 40, 20),
            pixels = null,
        )
    }

    private fun assembler(planSeen: MutableList<RowLayout.Plan?> = ArrayList(), inline: Boolean = true) =
        FrameIrSceneAssembler(
            geometry = FrameSceneGeometry(
                widthPx = 200,
                heightPx = 72,
                metrics = metrics,
                scriptFontPixelSize = 18,
                shapeShiftPx = 0,
                area = PixelArea(0f, 0f, 200f, 72f),
            ),
            images = object : FrameSceneImageResolver {
                override fun image(resource: String, upload: Boolean): FrameImage? =
                    if (resource == image.resource) frameImage() else null
            },
            inline = if (inline) {
                FrameSceneInline { commands, layout ->
                    planSeen.add(layout)
                    val plan = layout ?: return@FrameSceneInline FrameInlineScene(emptyList())
                    val quads = commands.mapNotNull { c ->
                        val img = c.graphic as? InlineGraphic.Image ?: return@mapNotNull null
                        val img0 = frameImage()
                        SceneQuad(
                            img0,
                            FloatRect(
                                c.colStart * metrics.cellPixelWidth,
                                plan.tops[c.row] + img.yOffsetPx,
                                img.widthPx.toFloat(),
                                img.heightPx.toFloat(),
                            ),
                            inlineZ,
                        )
                    }
                    FrameInlineScene(quads = quads)
                }
            } else {
                null
            },
        )

    private fun request(commands: List<DrawCmd>) = FrameSceneRequest(
        scene = com.kotera.port.render.view.ScreenScene(),
        background = emptyList(),
        div = DivOverlayFrame.EMPTY,
        imageLayers = emptyList(),
        commands = commands,
        screen = screenWithImageRow(),
    )

    @Test
    fun inline_quad_lands_in_frame_images_with_inline_z() {
        val images = assembler().build(request(listOf(cmd)))
        val quad = assertNotNull(
            images.scene.singleOrNull { it.image.resource == image.resource },
            "内联图四边形没进 FrameImages.scene（装配器把平台缝丢了）",
        )
        assertTrue(
            quad.z < images.mainTextZ,
            "平台缝给的 z 只作层标签：装配后仍落在正文层之下（紧凑重编号后的 LAYER_INLINE 档，CAP-13）",
        )
        assertEquals(2 * metrics.cellPixelWidth, quad.dst.x, "落点从列游标的图形原点起算")
        assertEquals(image.widthPx.toFloat(), quad.dst.w)
        assertEquals(image.heightPx.toFloat(), quad.dst.h)
    }

    @Test
    fun encoder_emits_the_inline_instance() {
        // 「节点在 FrameIR 里」的编码侧判据：quad 段里出现该内联图的 dst。
        // 段序 = 头(128) → uploads(24/条) → upload_data → glyphs(56/条) → quads(72/条)，
        // 所以 quad 起点由头里的计数推出来（`pixels = null` 的「仅触摸」也占一条 upload meta）。
        // 命令传空表：四边形来自 images，不来自命令。
        val images = assembler().build(request(listOf(cmd)))
        val bytes = FrameIrEncoder(
            widthPx = 200,
            heightPx = 72,
            metrics = metrics,
            rowTopPx = { it * 18 },
            entryOf = { _, _ -> null },
        ).encode(commands = emptyList(), generation = 1L, backgroundColor = 0xFF000000.toInt(), images = images)
        val quadAt = QUAD_SECTION + u32(bytes, 52) * 24 + u32(bytes, 72) + u32(bytes, 56) * GLYPH_INST
        assertEquals(2 * metrics.cellPixelWidth, f32(bytes, quadAt + 8), "编码后第一条 quad 的 x 应是内联图落点")
        assertEquals(image.widthPx.toFloat(), f32(bytes, quadAt + 16), "编码后第一条 quad 的宽应是内联图宽")
    }

    @Test
    fun pure_text_frames_never_ask_for_the_row_layout() {
        val plans = ArrayList<RowLayout.Plan?>()
        val textCmd = cmd.copy(graphic = null)
        val images = assembler(plans).build(request(listOf(textCmd)))
        assertTrue(images.scene.isEmpty(), "纯文本帧不该产出 quad")
        assertTrue(plans.isEmpty(), "没有内联图命令时不该算行表（纯浪费）")
    }

    @Test
    fun without_provider_inline_quads_stay_absent() {
        // 反向证明：拆掉平台缝，同一份命令 + 屏幕就一个内联图四边形都没有（= 5a 之前的行为）。
        val images = assembler(inline = false).build(request(listOf(cmd)))
        assertTrue(
            images.scene.none { it.image.resource == image.resource },
            "没有平台缝却出了内联图四边形 —— 说明用例前提失效",
        )
    }

    @Test
    fun inline_missing_frame_alttext_falls_back_into_frame_texts() {
        // R9：缺帧的内联 `<img>` 不造四边形，平台缝把 altText 拆成字形序列交回装配器；
        // 装配器必须把它落进 FrameImages.texts（与 div 子行 `<img>` 同一条回落口径）。
        val altGlyph = GlyphKey("Saitamaar", 0, '画'.code)
        val alt = SceneText(
            listOf(altGlyph),
            2f,
            18f,
            0xC0C0C0 or 0xFF000000.toInt(),
            inlineZ,
        )
        val altAssembler = FrameIrSceneAssembler(
            geometry = FrameSceneGeometry(
                widthPx = 200,
                heightPx = 72,
                metrics = metrics,
                scriptFontPixelSize = 18,
                shapeShiftPx = 0,
                area = PixelArea(0f, 0f, 200f, 72f),
            ),
            images = object : FrameSceneImageResolver {
                override fun image(resource: String, upload: Boolean): FrameImage? =
                    if (resource == image.resource) frameImage() else null
            },
            inline = FrameSceneInline { _, _ ->
                FrameInlineScene(quads = emptyList(), texts = listOf(alt))
            },
        )
        val images = altAssembler.build(request(listOf(cmd)))
        assertTrue(images.scene.isEmpty(), "缺帧不得造内联四边形")
        assertEquals(1, images.texts.size, "altText 回落文本必须进 FrameImages.texts")
        assertEquals(altGlyph, images.texts.single().glyphs.single())
        assertEquals(altGlyph.codePoint, images.texts.single().glyphs.single().codePoint)
    }

    private fun f32(b: ByteArray, at: Int): Float = Float.fromBits(
        (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8) or
            ((b[at + 2].toInt() and 0xFF) shl 16) or ((b[at + 3].toInt() and 0xFF) shl 24),
    )

    private fun u32(b: ByteArray, at: Int): Int = f32(b, at).toRawBits()

    private companion object {
        /** v4 头 128 B（`FrameIr.HEADER_SIZE`）。 */
        const val QUAD_SECTION = 128

        /** glyph 实例 56 B（`FrameIr.GLYPH_INST_SIZE`）。 */
        const val GLYPH_INST = 56
    }
}
