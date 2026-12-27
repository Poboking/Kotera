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

/**
 * 行表单源的装配侧不变量（CONTRACT-DESK-W8-2 §2.6.1，Lane E）。
 *
 * 钉住 [FrameIrSceneAssembler] 与行表的两条接线：
 *
 * 1. 显式传 [RowLayout.Plan] 时，内联图四边形的 y 取 `plan.tops[row] + yOffsetPx`；
 * 2. `layout == null` 的回退路径，与显式传同一份 `RowLayout.plan(...)` 的结果逐值相同
 *    （四边形位置、资源名一一对应），回退出行表与显式行表结构相等。
 *
 * 本测试不生产行表：plan 由调用方构造，装配器只消费；B 收单行表后生产侧也必须走
 * `build(request, layout = plan)` 这一条路（`FrameIrSceneAssembly.kt:186-194` 的第二源待 B 消）。
 */
class RowTableInvariantTest {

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

    private fun assembler(plans: MutableList<RowLayout.Plan?> = ArrayList()) =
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
            inline = FrameSceneInline { commands, layout ->
                plans.add(layout)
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

    private fun request(commands: List<DrawCmd>) = FrameSceneRequest(
        scene = com.kotera.port.render.view.ScreenScene(),
        background = emptyList(),
        div = DivOverlayFrame.EMPTY,
        imageLayers = emptyList(),
        commands = commands,
        screen = screenWithImageRow(),
    )

    @Test
    fun explicit_plan_anchors_inline_quad_y_to_plan_tops() {
        val screen = screenWithImageRow()
        val plan = RowLayout.plan(
            cmds = listOf(cmd),
            windowRows = screen.visibleRows().size,
            contentTop = 0f,
            contentBottom = 72f,
            lineHeightPx = metrics.lineHeight.toFloat(),
            minArtRowHeightPx = 6f,
        )
        val seen = ArrayList<RowLayout.Plan?>()
        val images = assembler(seen).build(request(listOf(cmd)), layout = plan)

        val quad = assertNotNull(
            images.scene.singleOrNull { it.image.resource == image.resource },
            "内联图四边形没进 FrameImages.scene",
        )
        assertEquals(plan, seen.single(), "装配器应把显式 plan 原样交给平台缝")
        assertEquals(plan.tops[cmd.row] + image.yOffsetPx, quad.dst.y, "quad y 必须取自显式 plan 的行顶")
    }

    @Test
    fun fallback_plan_matches_explicit_plan_value_by_value() {
        val screen = screenWithImageRow()
        val plan = RowLayout.plan(
            cmds = listOf(cmd),
            windowRows = screen.visibleRows().size,
            contentTop = 0f,
            contentBottom = 72f,
            lineHeightPx = metrics.lineHeight.toFloat(),
            minArtRowHeightPx = 6f,
        )

        val explicitPlans = ArrayList<RowLayout.Plan?>()
        val fallbackPlans = ArrayList<RowLayout.Plan?>()
        val explicit = assembler(explicitPlans).build(request(listOf(cmd)), layout = plan)
        val fallback = assembler(fallbackPlans).build(request(listOf(cmd)), layout = null)

        // Plan 是持数组的普通类（无结构 equals），逐数组元素比对。
        val fallbackPlan = assertNotNull(fallbackPlans.single())
        assertEquals(plan.tops.toList(), fallbackPlan.tops.toList(), "回退行顶应与显式 plan 逐值相同")
        assertEquals(plan.heights.toList(), fallbackPlan.heights.toList(), "回退行高应与显式 plan 逐值相同")
        assertEquals(plan.artOnly.toList(), fallbackPlan.artOnly.toList(), "回退纯图标记应与显式 plan 逐值相同")
        assertEquals(explicit.scene.size, fallback.scene.size, "两路径四边形条数应相同")
        explicit.scene.zip(fallback.scene) { a, b ->
            assertEquals(a.image.resource, b.image.resource)
            assertEquals(a.dst, b.dst, "回退 plan 与显式 plan 的四边形落点必须逐值相同")
        }
    }
}
