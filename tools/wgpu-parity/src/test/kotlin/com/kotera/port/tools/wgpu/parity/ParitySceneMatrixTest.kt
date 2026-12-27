package com.kotera.port.tools.wgpu.parity

import com.kotera.port.tools.wgpu.FontSidecars
import com.kotera.port.tools.wgpu.GlyphBench
import com.kotera.port.tools.wgpu.GlyphMode
import com.kotera.port.tools.wgpu.ParityOptions
import com.kotera.port.tools.wgpu.ParityWriter
import com.kotera.port.tools.wgpu.SceneKind
import org.junit.jupiter.api.Assumptions
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * CAP-01M 基准/测试 lane：10+ 场景双路像素对拍矩阵。
 *
 * 两路：
 *   A) 参考路 Java2D/AWT（旧 Canvas 语义等价物，`ParityWriter.writeReference`）；
 *   B) 被测路 FrameIR 编码 → `fir-render` headless wgpu 离屏 → `rendered.png`。
 *
 * 每条场景输出 `sceneName, maxChannelDiff, diffRatio, ...`；硬检查点做精确 ARGB 比对
 * （位置/层序不错位不允许被文字 AA 容差掩盖）；像素闸未达严格绿灯时按 [KnownBaselines]
 * 台账区间断言，不放宽阈值洗绿。
 *
 * 本测试不修改任何生产代码；`fir-render` 不可用时像素路按假设跳过，参考路硬检查仍在 JVM 内跑。
 */
class ParitySceneMatrixTest {

    private val outRoot = File("build/tmp/cap01m")

    @Test
    fun pixel_parity_matrix() {
        Assumptions.assumeTrue(
            FirRenderDriver.available,
            "BLOCKED(无适配器/无二进制)：fir-render 不可用，跳过 wgpu 像素路；${FirRenderDriver.describe()}",
        )
        requirePublicFont()
        val failures = ArrayList<String>()
        var adapter = "<未取到>"
        for (case in SceneMatrix.cases()) {
            val outcome = runCase(case)
            println(outcome.reportLine)
            if (outcome.reportLine.startsWith("adapter=")) adapter = outcome.reportLine
            if (!outcome.ok) failures += "${case.name}: ${outcome.gateMessage}"
        }
        println("fir-render: ${FirRenderDriver.describe()} | $adapter")
        assertTrue(failures.isEmpty(), "场景对拍未达标：\n" + failures.joinToString("\n"))
    }

    /** 参考路硬检查点 + 结构不变量（不依赖 wgpu 二进制，JVM 内必跑）。 */
    @Test
    fun reference_hard_checkpoints_and_geometry() {
        requirePublicFont()
        val failures = ArrayList<String>()
        for (case in SceneMatrix.cases()) {
            val prepared = prepareCase(case)
            val ref = ImageIO.read(prepared.reference)
            for (cp in case.checkpoints) {
                val diff = PixelComparator.checkpointDiff(ref, cp)
                if (diff.any { it != 0 }) {
                    failures += "${case.name} 检查点 ${cp.label}@(${cp.x},${cp.y}) 参考路不符：diff=${diff.toList()}"
                }
            }
            val zOrder = case.frame.images.scene.map { it.z.toInt() }
            if (zOrder != zOrder.sorted()) failures += "${case.name} 场景 quad z 序非递增"
            val solidZ = case.frame.images.solids.map { it.z.toInt() }
            if (solidZ != solidZ.sorted()) failures += "${case.name} 场景 solid z 序非递增"
        }
        assertTrue(failures.isEmpty(), "参考路硬检查未过：\n" + failures.joinToString("\n"))
    }

    private data class CaseOutcome(
        val ok: Boolean,
        val gateMessage: String,
        val reportLine: String,
        val metrics: PixelMetrics?,
    )

    private fun runCase(case: SceneCase): CaseOutcome {
        val prepared = prepareCase(case)
        val ref = ImageIO.read(prepared.reference)
        val rendered = FirRenderDriver.render(prepared.fir, prepared.shot, case.frame.widthPx, case.frame.heightPx)
        val metrics = PixelComparator.compare(ref, rendered.image, GateDefaults.of(case.gate).tolerance, case.roi)

        val checkpointIssues = ArrayList<String>()
        for (cp in case.checkpoints) {
            val refDiff = PixelComparator.checkpointDiff(ref, cp)
            val gotDiff = PixelComparator.checkpointDiff(rendered.image, cp)
            if (refDiff.any { it != 0 }) {
                checkpointIssues += "参考路 ${cp.label}@(${cp.x},${cp.y}) diff=${refDiff.toList()}"
            }
            if (gotDiff.any { it != 0 }) {
                checkpointIssues += "被测路 ${cp.label}@(${cp.x},${cp.y}) diff=${gotDiff.toList()}"
            }
        }
        val (_, withinBaseline, ledgerMessage) = KnownBaselines.evaluate(case.name, case.gate, metrics)
        val strict = GateDefaults.of(case.gate)
        val strictGreen = metrics.maxChannelDiff <= strict.maxDiff && metrics.diffRatio <= strict.ratioUpper
        val gateOk = checkpointIssues.isEmpty() && (strictGreen || withinBaseline)
        val gateMessage = buildString {
            append(ledgerMessage)
            if (checkpointIssues.isNotEmpty()) append("；检查点问题: ").append(checkpointIssues.joinToString("; "))
        }
        val reportLine = buildString {
            append(metrics.line(case.name))
            append(" gate=").append(case.gate)
            append(" checkpoints=").append(case.checkpoints.size)
            append(" strictGreen=").append(strictGreen)
            append(" baseline=").append(if (KnownBaselines[case.name] != null) "在册" else "无")
            append(" adapter=").append(rendered.reportLine.substringBefore('\n'))
        }
        return CaseOutcome(gateOk, gateMessage, reportLine, metrics)
    }

    private fun requirePublicFont() {
        val opt = ParityOptions(
            outDir = outRoot,
            scene = SceneKind.IMAGES,
            glyphs = GlyphMode.BITMAP,
            cols = 40,
            rows = 6,
            sizePx = 24,
            fontName = "Saitamaar",
            start = 0,
            fontFile = null,
        )
        Assumptions.assumeTrue(
            FontSidecars.resolve(opt) != null,
            "BLOCKED(公开仓无随包字体)：缺 Saitamaar；用 --font-file 或 KOTERA_FONT_DIR 提供后运行",
        )
    }

    private class Prepared(val fir: File, val reference: File, val shot: File)

    private fun prepareCase(case: SceneCase): Prepared {
        val dir = File(outRoot, case.name)
        dir.mkdirs()
        val opt = ParityOptions(
            outDir = dir,
            scene = SceneKind.IMAGES,
            glyphs = GlyphMode.BITMAP,
            cols = 40,
            rows = 6,
            sizePx = 24,
            fontName = "Saitamaar",
            start = 0,
            fontFile = null,
        )
        val bench = GlyphBench(opt.metrics)
        ParityWriter(opt, bench, case.frame).write()
        return Prepared(
            fir = File(dir, "parity.fir"),
            reference = File(dir, "reference.png"),
            shot = File(dir, "rendered.png"),
        )
    }
}
