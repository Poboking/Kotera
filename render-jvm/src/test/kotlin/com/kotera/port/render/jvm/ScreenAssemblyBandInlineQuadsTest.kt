package com.kotera.port.render.jvm

import com.kotera.port.core.code.CodeBuilder
import com.kotera.port.core.code.Opcode
import com.kotera.port.core.loader.BootMetadata
import com.kotera.port.core.proc.FuncMeta
import com.kotera.port.core.proc.GameSession
import com.kotera.port.core.proc.SessionIdentity
import com.kotera.port.core.proc.SessionRuntime
import com.kotera.port.core.proc.SessionUi
import com.kotera.port.render.displaylist.InlineGraphic
import com.kotera.port.render.view.RowLayout
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 竖带块（`InlineGraphic.Image.bandResources`）在桌面 `ScreenAssembly.bandInlineQuads` 的独立回归：
 * - 逐片按源高占比分配目标高（Float 比例，不整除）；
 * - 缺片跳过但不塌缩（后续切片仍从上一片底部继续堆叠）；
 * - 整块自首行上沿 + `yOffsetPx` 起算，总高 = `heightPx`；
 * - 全缺 / 尺寸非正返回空。
 *
 * 用真实临时 PNG 走 `JvmImageFrames` 解码，不 mock 帧源。
 */
class ScreenAssemblyBandInlineQuadsTest {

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

    private fun bandImage(widthPx: Int, heightPx: Int, yOffsetPx: Int = 0) = InlineGraphic.Image(
        resource = "band_a",
        widthPx = widthPx,
        heightPx = heightPx,
        yOffsetPx = yOffsetPx,
        widthCells = 1,
        bandResources = listOf("band_a", "band_missing", "band_b"),
    )

    @Test
    fun bands_stack_proportionally_and_skip_missing_without_collapse() {
        val root = Files.createTempDirectory("band-inline-quads-")
        png(root.resolve("resources"), "band_a.png", 16, 16)
        png(root.resolve("resources"), "band_b.png", 16, 8)
        val assembly = newAssembly(root)
        val plan = RowLayout.Plan(
            tops = floatArrayOf(40f),
            heights = floatArrayOf(20f),
            artOnly = booleanArrayOf(false),
        )
        val out = ArrayList<com.kotera.port.render.ir.SceneQuad>()
        assembly.bandInlineQuads(
            image = bandImage(widthPx = 100, heightPx = 30, yOffsetPx = 2),
            bands = listOf("band_a", "band_missing", "band_b"),
            originLeft = 12f,
            row = 0,
            plan = plan,
            out = out,
        )

        assertEquals(2, out.size, "两片命中、一片缺失 ⇒ 只出两个四边形")
        // 总源高只算命中片：16 + 8 = 24 ⇒ 高 30 按 2:1 分 → 20 / 10。
        val first = out[0].dst
        assertEquals(12f, first.x, 0.001f)
        assertEquals(42f, first.y, 0.001f, "首片锚在行顶 + yOffset")
        assertEquals(100f, first.w, 0.001f)
        assertEquals(20f, first.h, 0.001f, "16/24 × 30 = 20")
        val second = out[1].dst
        assertEquals(12f, second.x, 0.001f)
        assertEquals(62f, second.y, 0.001f, "缺片跳过后不塌缩：从上一片底边继续")
        assertEquals(100f, second.w, 0.001f)
        assertEquals(10f, second.h, 0.001f, "8/24 × 30 = 10")
        assertNotNull(out[0].image)
        assertNotNull(out[1].image)
        assertEquals(
            72f,
            out.last().dst.y + out.last().dst.h,
            0.001f,
            "堆叠总高 = heightPx（42..72）",
        )
    }

    @Test
    fun non_positive_size_and_all_missing_emit_nothing() {
        val root = Files.createTempDirectory("band-inline-quads-empty-")
        png(root.resolve("resources"), "band_a.png", 16, 16)
        val assembly = newAssembly(root)
        val plan = RowLayout.Plan(floatArrayOf(0f), floatArrayOf(20f), booleanArrayOf(false))
        val out = ArrayList<com.kotera.port.render.ir.SceneQuad>()
        assembly.bandInlineQuads(bandImage(0, 30), listOf("band_a"), 0f, 0, plan, out)
        assembly.bandInlineQuads(bandImage(100, 0), listOf("band_a"), 0f, 0, plan, out)
        assembly.bandInlineQuads(
            bandImage(100, 30),
            listOf("nope_a", "nope_b"),
            0f,
            0,
            plan,
            out,
        )
        assertTrue(out.isEmpty(), "尺寸非正或全部缺片不得产出任何四边形：$out")
    }
}
