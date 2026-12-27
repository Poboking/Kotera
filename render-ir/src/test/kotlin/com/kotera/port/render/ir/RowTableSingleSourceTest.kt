package com.kotera.port.render.ir

import com.kotera.port.render.GlyphKey
import com.kotera.port.render.RunKind
import com.kotera.port.render.adapter.DivOverlayFrame
import com.kotera.port.render.displaylist.DrawCmd
import com.kotera.port.render.displaylist.InlineGraphic
import com.kotera.port.render.glyph.CellMetrics
import com.kotera.port.render.view.ConsoleFrame
import com.kotera.port.render.view.ConsoleScreen
import com.kotera.port.render.view.RowLayout
import com.kotera.port.render.view.ScreenComposer
import com.kotera.port.render.view.ScreenRows
import com.kotera.port.render.view.ScreenScene
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * 行表在 FrameIR 装配层的单源不变量（CONTRACT-DESK-W8-2 §2.3 #7）。
 *
 * 钉三件事：
 * 1. 装配器显式收到 plan 时，内联图四边形的 y 取这份 plan（不再自建第二份 `RowLayout.plan`）；
 * 2. 不传 plan 的 fallback 与显式传同一 plan 逐值相同（单测直调装配器仍可用）；
 * 3. [FrameIrSceneSource] 编码出的文本 run y 与本帧 plan 同源（编码器行顶 lambda 吃 plan）。
 */
class RowTableSingleSourceTest {

    private val metrics = CellMetrics(requestedFontPixelSize = 18, requestedLineHeight = 18)
    private val lineHeight = metrics.lineHeight.toFloat()
    private val font = ScreenRows.DEFAULT_FONT

    /** 内联图 z：与 Android `CanvasConsoleView.Z_INLINE_IMAGE` / 桌面 `ScreenAssembly.INLINE_Z_SCENE` 同值。 */
    private val inlineZ: Short = -100

    private val image = InlineGraphic.Image(
        resource = "TW_title",
        widthPx = 40,
        heightPx = 16,
        yOffsetPx = 3,
        widthCells = 5,
        buttonResource = null,
        mappingResource = null,
        altText = null,
    )

    private fun textCmd(row: Int): DrawCmd = DrawCmd(
        row = row,
        colStart = 0,
        colEnd = 1,
        fore = 0xE8E8E8,
        back = null,
        styleMask = 0,
        kind = RunKind.TEXT,
        glyphs = listOf(GlyphKey(font, 0, 'あ'.code)),
        graphic = null,
    )

    private fun imageCmd(row: Int): DrawCmd = DrawCmd(
        row = row,
        colStart = 0,
        colEnd = 5,
        fore = 0xC0C0C0,
        back = null,
        styleMask = 0,
        kind = RunKind.TEXT,
        glyphs = emptyList(),
        graphic = image,
    )

    private fun frameImage(): FrameImage {
        val tex = TexSize(40, 16)
        return FrameImage(
            resource = image.resource,
            textureId = FrameIrIds.textureId(image.resource, 40, 16),
            tex = tex,
            src = SourceBox(0, 0, 40, 16),
            pixels = null,
        )
    }

    private fun assembler(seen: MutableList<RowLayout.Plan?>) = FrameIrSceneAssembler(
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
        inline = FrameSceneInline { commands, layout ->
            seen.add(layout)
            val plan = layout ?: return@FrameSceneInline FrameInlineScene(emptyList())
            val quads = commands.mapNotNull { c ->
                val img = c.graphic as? InlineGraphic.Image ?: return@mapNotNull null
                SceneQuad(
                    frameImage(),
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
        },
    )

    private fun request(commands: List<DrawCmd>, screen: ConsoleScreen) = FrameSceneRequest(
        scene = ScreenScene(),
        background = emptyList(),
        div = DivOverlayFrame.EMPTY,
        imageLayers = emptyList(),
        commands = commands,
        screen = screen,
    )

    private fun screen(): ConsoleScreen =
        ConsoleScreen(clientWidth = 40, maxLog = 64, heightLines = 6).also {
            // 装配器 fallback 按 `screen.visibleRows().size` 定窗口行表：屏幕必须是 6 行，
            // 与直传 commands 的行号对齐。
            it.submitSnapshot(List(6) { ScreenRows.line(ScreenRows.run(" ")) })
        }

    @Test
    fun assembler_inline_quad_y_comes_from_explicit_plan() {
        val commands = listOf(textCmd(0), imageCmd(2), textCmd(3))
        val explicit = RowLayout.plan(
            cmds = commands,
            windowRows = 6,
            contentTop = 0f,
            contentBottom = 72f,
            lineHeightPx = lineHeight,
            minArtRowHeightPx = RowLayout.MIN_ART_ROW_HEIGHT_PX,
        )
        val seen = ArrayList<RowLayout.Plan?>()
        val images = assembler(seen).build(request(commands, screen()), layout = explicit)
        assertEquals(explicit, seen.single(), "装配器必须把显式 plan 透传给内联图缝")
        val quad = images.scene.single { it.image.resource == image.resource }
        assertEquals(explicit.tops[2] + image.yOffsetPx, quad.dst.y, 1e-4f)
    }

    @Test
    fun fallback_plan_matches_explicit_plan_value_by_value() {
        val commands = listOf(textCmd(0), imageCmd(2), textCmd(3))
        val explicit = RowLayout.plan(
            cmds = commands,
            windowRows = 6,
            contentTop = 0f,
            contentBottom = 72f,
            lineHeightPx = lineHeight,
            minArtRowHeightPx = RowLayout.MIN_ART_ROW_HEIGHT_PX,
        )
        val fallbackSeen = ArrayList<RowLayout.Plan?>()
        assembler(fallbackSeen).build(request(commands, screen()), layout = null)
        val fallback = assertNotNull(fallbackSeen.single(), "fallback 必须在装配层补一份 plan")
        assertEquals(explicit.tops.size, fallback.tops.size)
        for (i in explicit.tops.indices) {
            assertEquals(explicit.tops[i], fallback.tops[i], 1e-4f, "tops[$i]")
            assertEquals(explicit.heights[i], fallback.heights[i], 1e-4f, "heights[$i]")
        }
        assertContentEquals(explicit.artOnly, fallback.artOnly)
    }

    @Test
    fun source_text_run_y_uses_shared_plan() {
        val screen = screen()
        val composer = ScreenComposer(
            clientWidthCells = 40,
            heightLines = 6,
            metrics = metrics,
            canvasHeightPx = 72,
        )
        val frame = ConsoleFrame(composer)
        frame.draw(screen, emptyList(), paint = false)
        val source = FrameIrSceneSource(
            frame = frame,
            screen = screen,
            metrics = metrics,
            layout = FrameSceneLayout(
                widthPx = composer.canvasWidthPx,
                heightPx = composer.canvasHeightPx,
                rowTopPx = { row, rowCount -> composer.rowTopPx(row, rowCount) },
            ),
            providers = FrameSceneProviders(focusedButton = { null }),
        )
        val bytes = source.encode(1L)
        val plan = assertNotNull(source.lastRowPlan, "encode 后必须暴露本帧 plan")
        assertEquals(screen.visibleRows().size, plan.tops.size)
        val decoded = FrameIrReader.decode(bytes)
        val run = decoded.text.runs.first()
        assertEquals(plan.tops[0], run.box[1], 1e-4f, "文本 run 行顶必须取本帧 plan")
        val mid = run.box[1] + plan.heights[0] / 2f
        assertEquals(0, plan.rowIndex(mid), "run 中点必须逆推回第 0 行")
    }
}
