package com.kotera.port.render.jvm

import com.kotera.port.core.code.CodeBuilder
import com.kotera.port.core.code.Opcode
import com.kotera.port.core.loader.BootMetadata
import com.kotera.port.core.proc.FuncMeta
import com.kotera.port.core.proc.GameSession
import com.kotera.port.core.proc.SessionIdentity
import com.kotera.port.core.proc.SessionRuntime
import com.kotera.port.core.proc.SessionUi
import com.kotera.port.render.RunKind
import com.kotera.port.render.displaylist.DrawCmd
import com.kotera.port.render.displaylist.InlineGraphic
import com.kotera.port.render.view.RowLayout
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * CAP-15：竖带块（`InlineGraphic.Image.bandResources`）在 `ScreenAssembly.inlineSceneQuads`
 * 这个公开驱动入口的回归矩阵 —— 与旧 Canvas `inlineQuads` / `bandQuads`
 *（`CanvasConsoleView.kt:6193-6327`）逐条对齐：
 * 1. 正常：按源高占比逐片堆叠；
 * 2. 缺帧：跳过且不塌缩（后续片从上一片底继续）；
 * 3. 全缺：**不回落 altText**（返回空表而非 null，文字表不得出现）；
 * 4. 不 flip：竖带切片不吃 `flipX/flipY`（Canvas `bandQuad` 的 BitmapQuad 也不传翻转）；
 * 5. 多行 span：非首行上的竖带块按该行 `plan.tops[row]` 起算并跨多片累加总高 = `heightPx`。
 */
class DivBandResourcesRegressionTest {

    private companion object {
        const val COLUMNS = 80
    }

    private fun png(dir: Path, name: String, w: Int, h: Int): Path {
        Files.createDirectories(dir)
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
        val file = dir.resolve(name)
        ImageIO.write(img, "png", file.toFile())
        return file
    }

    private fun newAssembly(root: Path): ScreenAssembly {
        val b = CodeBuilder()
        val entry = b.declareFunction("ENTRY", b.here(), arity = 0, slotCount = 2)
        b.emit(Opcode._RET, 0, 0, 0, 1)
        val session = GameSession(
            sessionIdentity = SessionIdentity(
                gameRoot = root,
                program = b.build(entry),
                metadata = BootMetadata(functions = listOf(FuncMeta(index = 0, key = "ENTRY"))),
            ),
            sessionRuntime = SessionRuntime(),
            sessionUi = SessionUi(consoleWidth = COLUMNS),
        )
        return ScreenAssembly(
            session = session,
            columns = COLUMNS,
            screenW = 2400,
            screenH = 1350,
            densityDpi = 160,
            referenceRender = false,
        )
    }

    private fun cmd(row: Int, colStart: Int, image: InlineGraphic.Image, colEnd: Int = colStart + 4): DrawCmd =
        DrawCmd(
            row = row,
            colStart = colStart,
            colEnd = colEnd,
            fore = 0xFFFFFF,
            back = null,
            styleMask = 0,
            kind = RunKind.IMAGE,
            glyphs = emptyList(),
            graphic = image,
        )

    private data class BandGeom(
        val widthPx: Int = 100,
        val heightPx: Int = 30,
        val yOffsetPx: Int = 0,
        val altText: String? = null,
        val flipX: Boolean = false,
        val flipY: Boolean = false,
    )

    private fun bandImage(
        bands: List<String>,
        geom: BandGeom = BandGeom(),
    ) = InlineGraphic.Image(
        resource = bands.firstOrNull() ?: "band_a",
        widthPx = geom.widthPx,
        heightPx = geom.heightPx,
        yOffsetPx = geom.yOffsetPx,
        widthCells = 4,
        altText = geom.altText,
        bandResources = bands,
        flipX = geom.flipX,
        flipY = geom.flipY,
    )

    @Test
    fun band_stack_is_proportional_and_skips_missing_without_collapse() {
        val root = Files.createTempDirectory("div-band-normal-")
        png(root.resolve("resources"), "b1.png", 16, 16)
        png(root.resolve("resources"), "b2.png", 16, 8)
        val assembly = newAssembly(root)
        val plan = RowLayout.Plan(floatArrayOf(40f), floatArrayOf(20f), booleanArrayOf(false))
        val out = assembly.inlineSceneQuads(
            listOf(cmd(0, 2, bandImage(listOf("b1", "missing", "b2"), BandGeom(yOffsetPx = 2)))),
            plan,
        )
        assertEquals(2, out.quads.size, "两片命中、一片缺失 ⇒ 两个四边形")
        val q0 = out.quads[0]
        // originLeft = colStart × cellPixelWidth + ShapePositionShift（shift 很小，按区间断言）。
        val cellW = assembly.metrics.cellPixelWidth
        assertTrue(
            q0.dst.x >= 2f * cellW && q0.dst.x <= 2f * cellW + 8f,
            "列游标应从 colStart×cellWidth 附近起：x=${q0.dst.x}, cellW=$cellW",
        )
        assertEquals(out.quads[1].dst.x, q0.dst.x, 0.01f, "同一块切片共享同一 x")
        assertEquals(42f, q0.dst.y, 0.01f, "首片锚在行顶 + yOffset")
        assertEquals(100f, q0.dst.w, 0.01f)
        assertEquals(20f, q0.dst.h, 0.01f, "16/24 × 30 = 20")
        val q1 = out.quads[1]
        assertEquals(62f, q1.dst.y, 0.01f, "缺片跳过后不塌缩：从上一片底边继续")
        assertEquals(10f, q1.dst.h, 0.01f, "8/24 × 30 = 10")
        assertEquals(72f, out.quads.last().dst.y + out.quads.last().dst.h, 0.01f, "总高 = heightPx")
    }

    @Test
    fun all_missing_bands_do_not_fall_back_to_alt_text() {
        val root = Files.createTempDirectory("div-band-missing-")
        png(root.resolve("resources"), "b1.png", 16, 16)
        val assembly = newAssembly(root)
        val plan = RowLayout.Plan(floatArrayOf(40f), floatArrayOf(20f), booleanArrayOf(false))
        val alt = "<img src='missing'>"
        val out = assembly.inlineSceneQuads(
            listOf(cmd(0, 0, bandImage(listOf("nope_a", "nope_b"), BandGeom(altText = alt)))),
            plan,
        )
        assertTrue(out.quads.isEmpty(), "全缺片不得产出四边形")
        assertTrue(out.texts.isEmpty(), "竖带块全缺片不得回落 altText（Canvas drawInlineBandStack 早退同口径）")
        // 非竖带单张缺帧才是 altText 回落路径（对照）。
        val single = assembly.inlineSceneQuads(
            listOf(cmd(0, 0, InlineGraphic.Image("nope_c", 100, 30, 0, 4, altText = alt))),
            plan,
        )
        assertTrue(single.quads.isEmpty())
        assertEquals(1, single.texts.size, "普通单张图缺帧才回落 altText")
    }

    @Test
    fun band_quads_ignore_flip_flags() {
        val root = Files.createTempDirectory("div-band-flip-")
        png(root.resolve("resources"), "b1.png", 16, 16)
        val assembly = newAssembly(root)
        val plan = RowLayout.Plan(floatArrayOf(0f), floatArrayOf(20f), booleanArrayOf(false))
        val out = assembly.inlineSceneQuads(
            listOf(cmd(0, 0, bandImage(listOf("b1"), BandGeom(flipX = true, flipY = true)))),
            plan,
        )
        assertEquals(1, out.quads.size)
        assertFalse(out.quads[0].flipX, "竖带切片不水平翻转（Canvas bandQuad 不传翻转）")
        assertFalse(out.quads[0].flipY, "竖带切片不垂直翻转")
    }

    @Test
    fun band_on_later_row_stacks_against_that_row_top_and_spans_all_bands() {
        val root = Files.createTempDirectory("div-band-span-")
        val h = 10
        val dir = root.resolve("resources")
        Files.createDirectories(dir)
        val bands = (0 until 5).map { "band$it" }
        for (name in bands) {
            val img = BufferedImage(16, h, BufferedImage.TYPE_INT_ARGB)
            ImageIO.write(img, "png", dir.resolve("$name.png").toFile())
        }
        val assembly = newAssembly(root)
        // 第 1 行行顶 100（第 0 行 0），高 40；artOnly = true 验证竖带不按行高纵缩（不塌缩）。
        val plan = RowLayout.Plan(
            tops = floatArrayOf(0f, 100f),
            heights = floatArrayOf(20f, 40f),
            artOnly = booleanArrayOf(false, true),
        )
        val out = assembly.inlineSceneQuads(
            listOf(cmd(1, 1, bandImage(bands, BandGeom(heightPx = 50, yOffsetPx = 3)))),
            plan,
        )
        assertEquals(5, out.quads.size, "5 片全命中")
        var expectedY = 103f
        for ((i, q) in out.quads.withIndex()) {
            assertEquals(expectedY, q.dst.y, 0.01f, "第 $i 片起点 = 上一片底边累加")
            assertEquals(10f, q.dst.h, 0.01f, "五片等高：50/5 = 10")
            expectedY += 10f
        }
        assertEquals(153f, expectedY, 0.01f, "跨度累加总高 = heightPx = 50")
        assertEquals(1, out.quads.map { it.z }.distinct().size, "同块切片共享同一内联 z")
    }
}
