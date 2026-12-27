package com.kotera.port.tools.wgpu

import com.kotera.port.render.GlyphKey
import com.kotera.port.render.HitTarget
import com.kotera.port.render.displaylist.DrawCmd
import com.kotera.port.render.glyph.CellMetrics
import com.kotera.port.render.glyph.GlyphCache
import com.kotera.port.render.glyph.GlyphEntry
import com.kotera.port.render.glyph.TextMetrics
import com.kotera.port.render.ir.FrameImages
import com.kotera.port.render.ir.FrameIrEncoder
import com.kotera.port.render.ir.SceneQuad
import com.kotera.port.render.ir.SceneSolid
import com.kotera.port.render.ir.applyFocusedFore
import com.kotera.port.render.jvm.AwtGlyphRaster
import com.kotera.port.render.view.ScreenComposer
import java.awt.Color
import java.awt.Graphics2D
import java.awt.LinearGradientPaint
import java.awt.RenderingHints
import java.awt.geom.RoundRectangle2D
import java.awt.image.BufferedImage
import java.io.File
import java.security.MessageDigest
import javax.imageio.ImageIO

/** 一帧对拍的现场：画布 + 命令流 + 行顶表 + 焦点按钮（两条路共用同一份几何与焦点）。 */
internal class ParityFrame(
    val widthPx: Int,
    val heightPx: Int,
    val backgroundArgb: Int,
    val commands: List<DrawCmd>,
    val rowTopPx: (row: Int) -> Int,
    /**
     * 绘制口径的焦点按钮（S4 §10.5）：与生产 `ScreenAssembly` 交给
     * `FrameIrSceneSource.providers.focusedButton` 的是同一个值
     * （`ConsoleScreen.focusedTarget(hitPointingAt(...))` 的产物）。
     * null = 无焦点（未指任何按钮）。
     */
    val focusedButton: HitTarget? = null,
    /**
     * 画面级图片/纯色片（div 圆角、渐变、半透明叠色、缩放位图）。
     * 文字场景为空；原语场景（images/rounded/gradient/divmix）用它给整屏像素对拍提供输入。
     */
    val images: FrameImages = FrameImages.EMPTY,
)

/** 字形现场：`GlyphCache` 只此一份（参考路取位图、bitmap 路打包图集都读它）。 */
internal class GlyphBench(val metrics: CellMetrics) {
    val cache: GlyphCache = GlyphCache(
        GLYPH_CACHE_CAPACITY,
        AwtGlyphRaster(cellMetrics = metrics, metrics = TextMetrics.gridOnly(metrics)),
        metrics,
    )

    fun entry(key: GlyphKey): GlyphEntry = cache.get(key)

    private companion object {
        const val GLYPH_CACHE_CAPACITY = 4096
    }
}

/** 一次对拍的读数（交付消息直接抄这一行 + sha256）。 */
internal data class ParityReading(
    val widthPx: Int,
    val heightPx: Int,
    val drawn: Int,
    val glyphInstances: Int,
    val imageQuads: Int,
    val imageUploads: Int,
    val uploadBytes: Long,
    val firBytes: Int,
    val referenceSha: String,
    val firSha: String,
) {
    fun line(): String =
        "parity: canvas=${widthPx}x$heightPx drawn=$drawn glyphs=$glyphInstances " +
            "image_quads=$imageQuads image_uploads=$imageUploads upload_bytes=$uploadBytes " +
            "fir=${firBytes}B reference_sha256=$referenceSha fir_sha256=$firSha"
}

/**
 * 两路合成的落盘器。
 *
 * 参考路刻意**不**调 `InkPainter`：那条路要整屏 `ConsoleScreen` 与图片源，而这里要的是
 * 「同一批 `DrawCmd` 的 Canvas 语义等价物」。`InkPainter` 的铺墨口径（字色 `cmd.fore`、
 * 位图左上角 = 行顶、`(a shl 24) or fore` 的 alpha 解释）在 [drawRun] 里逐条照抄。
 */
internal class ParityWriter(
    private val opt: ParityOptions,
    private val bench: GlyphBench,
    private val frame: ParityFrame,
) {

    fun write(): ParityReading {
        val drawn = writeReference()
        val encoder = FrameIrEncoder(
            widthPx = frame.widthPx,
            heightPx = frame.heightPx,
            metrics = bench.metrics,
            rowTopPx = frame.rowTopPx,
            entryOf = { key, _ -> bench.entry(key) },
        )
        val baked = when (opt.glyphs) {
            GlyphMode.TEXT -> FrameImages.EMPTY
            GlyphMode.BITMAP -> GlyphAtlasBaker(bench).bake(frame)
        }
        // 场景原语（图片缩放 / 圆角 / 渐变 / div 混合）与字形图集可以共存：scene 合并，solids 原样。
        val sceneQuads = frame.images.scene + baked.scene
        val images = FrameImages(
            scene = sceneQuads,
            solids = frame.images.solids,
            texts = frame.images.texts,
        )
        // text 档：命令流原样进编码器（生产 v4 文本段）；bitmap 档：字形已经进 images，
        // 命令流不再重复发文本 run（否则一份字会被两路各画一次）。
        // 焦点换色走生产同一条路（`applyFocusedFore`）—— 参考路在下面对每条命令调同一个
        // `ScreenComposer.focusForeRgb`，两路字色因此不可能分叉。
        val commands = if (opt.glyphs == GlyphMode.TEXT) {
            frame.commands.toMutableList().also { applyFocusedFore(it, frame.focusedButton) }
        } else {
            emptyList()
        }
        val bytes = encoder.encode(
            commands = commands,
            generation = GENERATION,
            backgroundColor = frame.backgroundArgb,
            images = images,
        )
        val fir = File(opt.outDir, FIR_NAME)
        fir.writeBytes(bytes)
        File(opt.outDir, "$FIR_NAME.meta").writeText(
            "${opt.fontName}\n${opt.sizePx}\n${frame.widthPx}\n${frame.heightPx}\n",
        )
        writeFontSidecar()
        if (opt.glyphs == GlyphMode.TEXT) writeExpectedGeometry()
        return ParityReading(
            widthPx = frame.widthPx,
            heightPx = frame.heightPx,
            drawn = drawn,
            glyphInstances = encoder.lastGlyphInstances,
            imageQuads = encoder.lastImageStats.first,
            imageUploads = encoder.lastImageStats.second,
            uploadBytes = encoder.lastUploadBytes,
            firBytes = bytes.size,
            referenceSha = sha256(File(opt.outDir, REFERENCE_NAME)),
            firSha = sha256(fir),
        )
    }

    /** A：Canvas 语义的参考图，返回实际落笔的字形数。 */
    private fun writeReference(): Int {
        if (!frame.images.isEmpty && frame.images.scene.isEmpty() && frame.commands.isEmpty()) {
            writeReferenceSupersampled()
            return 0
        }
        val ref = BufferedImage(frame.widthPx, frame.heightPx, BufferedImage.TYPE_INT_ARGB)
        val g2 = ref.createGraphics()
        var drawn = 0
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_OFF)
            if (!frame.images.isEmpty) {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.setRenderingHint(
                    RenderingHints.KEY_INTERPOLATION,
                    RenderingHints.VALUE_INTERPOLATION_BILINEAR,
                )
            }
            g2.color = Color(frame.backgroundArgb, true)
            g2.fillRect(0, 0, frame.widthPx, frame.heightPx)
            drawSceneImages(g2)
            for (cmd in frame.commands) drawn += drawRun(g2, cmd)
        } finally {
            g2.dispose()
        }
        ImageIO.write(ref, "png", File(opt.outDir, REFERENCE_NAME))
        return drawn
    }

    /**
     * 纯原语（无图片采样/无文本）参考路：4× 超采样后盒式降采样，得到该像素的真实面积覆盖率。
     * Java2D 的 1× 路径抗锯齿在圆角切点附近与解析面积差可达 17/255；超采样把「光栅器 AA 实现差」
     * 从判据里剔除，留下的是几何与混合语义的对拍。
     */
    private fun writeReferenceSupersampled() {
        val ss = SUPERSAMPLE
        val hi = BufferedImage(
            frame.widthPx * ss,
            frame.heightPx * ss,
            BufferedImage.TYPE_INT_ARGB,
        )
        val g = hi.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.color = Color(frame.backgroundArgb, true)
            g.fillRect(0, 0, frame.widthPx * ss, frame.heightPx * ss)
            g.scale(ss.toDouble(), ss.toDouble())
            drawSceneImages(g)
        } finally {
            g.dispose()
        }
        val ref = BufferedImage(frame.widthPx, frame.heightPx, BufferedImage.TYPE_INT_ARGB)
        for (y in 0 until frame.heightPx) {
            for (x in 0 until frame.widthPx) {
                ref.setRGB(x, y, averageBlockArgb(hi, x, y, ss))
            }
        }
        ImageIO.write(ref, "png", File(opt.outDir, REFERENCE_NAME))
    }

    /** 取 `ss×ss` 超采样块的平均 ARGB（四通道独立平均后四舍五入）。 */
    private fun averageBlockArgb(hi: BufferedImage, x: Int, y: Int, ss: Int): Int {
        var a = 0
        var r = 0
        var gr = 0
        var b = 0
        for (dy in 0 until ss) {
            for (dx in 0 until ss) {
                val p = hi.getRGB(x * ss + dx, y * ss + dy)
                a += (p ushr SHIFT_24) and BYTE_MASK
                r += (p ushr SHIFT_RED) and BYTE_MASK
                gr += (p ushr SHIFT_GREEN) and BYTE_MASK
                b += p and BYTE_MASK
            }
        }
        val n = ss * ss
        return (((a + n / 2) / n) shl SHIFT_24) or
            (((r + n / 2) / n) shl SHIFT_RED) or
            (((gr + n / 2) / n) shl SHIFT_GREEN) or
            ((b + n / 2) / n)
    }

    private fun drawRun(g2: Graphics2D, cmd: DrawCmd): Int {
        val top = frame.rowTopPx(cmd.row)
        var pen = bench.metrics.cellsToPixels(cmd.colStart)
        // 焦点字色：与生产装配（`applyFocusedFore` / 旧 Java2D `glyphFore`）同一个函数。
        val fore = ScreenComposer.focusForeRgb(cmd, frame.focusedButton)
        var drawn = 0
        for (key in cmd.glyphs) {
            val e = bench.entry(key)
            if (e.bitmapWidth > 0 && e.bitmapHeight > 0) {
                g2.drawImage(tinted(e, fore), pen + e.lsbPixels, top, null)
                pen += e.advancePixels
                drawn++
            }
        }
        return drawn
    }

    private fun drawSceneImages(g2: Graphics2D) {
        // 与编码器同一条 z 序：z 小先画；同 z 按 solid 优先再 quad（原语场景各元素 z 互异）。
        val layers = ArrayList<Pair<Short, () -> Unit>>()
        for (s in frame.images.solids) layers += s.z to { drawSolid(g2, s) }
        for (q in frame.images.scene) layers += q.z to { drawQuad(g2, q) }
        layers.sortBy { it.first }
        for ((_, draw) in layers) draw()
    }

    private fun drawSolid(g2: Graphics2D, s: SceneSolid) {
        val r = s.radiusPx
        val stops = s.gradientArgb
        when {
            r != null -> {
                g2.color = Color(s.colorArgb, true)
                // radiusPx 序 TL/TR/BR/BL；四角独立圆弧（三阶贝塞尔 kappa 近似）。
                g2.fill(roundedPath(s.dst.x, s.dst.y, s.dst.w, s.dst.h, r))
            }
            stops != null && stops.size >= 2 -> {
                val fractions = FloatArray(stops.size) { it / (stops.size - 1f) }
                val colors = Array(stops.size) { Color(stops[it], true) }
                val paint = LinearGradientPaint(
                    s.dst.x, s.dst.y, s.dst.x + s.dst.w, s.dst.y, fractions, colors,
                )
                g2.paint = paint
                g2.fillRect(
                    s.dst.x.toInt(), s.dst.y.toInt(),
                    s.dst.w.toInt(), s.dst.h.toInt(),
                )
            }
            else -> {
                g2.color = Color(s.colorArgb, true)
                g2.fillRect(
                    s.dst.x.toInt(), s.dst.y.toInt(),
                    s.dst.w.toInt(), s.dst.h.toInt(),
                )
            }
        }
    }

    private fun roundedPath(x: Float, y: Float, w: Float, h: Float, r: FloatArray): java.awt.Shape {
        val tl = r.getOrElse(0) { 0f }.coerceAtLeast(0f)
        val tr = r.getOrElse(1) { 0f }.coerceAtLeast(0f)
        val br = r.getOrElse(2) { 0f }.coerceAtLeast(0f)
        val bl = r.lastOrNull()?.coerceAtLeast(0f) ?: 0f
        val k = KAPPA
        val p = java.awt.geom.Path2D.Float()
        p.moveTo(x + tl, y)
        p.lineTo(x + w - tr, y)
        p.curveTo(x + w - tr + k * tr, y, x + w, y + tr - k * tr, x + w, y + tr)
        p.lineTo(x + w, y + h - br)
        p.curveTo(x + w, y + h - br + k * br, x + w - br + k * br, y + h, x + w - br, y + h)
        p.lineTo(x + bl, y + h)
        p.curveTo(x + bl - k * bl, y + h, x, y + h - bl + k * bl, x, y + h - bl)
        p.lineTo(x, y + tl)
        p.curveTo(x, y + tl - k * tl, x + tl - k * tl, y, x + tl, y)
        p.closePath()
        return p
    }

    private fun drawQuad(g2: Graphics2D, q: SceneQuad) {
        val pixels = q.image.pixels ?: return
        val tw = q.image.texWidthPx
        val th = q.image.texHeightPx
        val argb = IntArray(tw * th)
        for (i in argb.indices) {
            val o = i * RGBA_BYTES
            val r = pixels[o].toInt() and BYTE_MASK
            val g = pixels[o + 1].toInt() and BYTE_MASK
            val b = pixels[o + 2].toInt() and BYTE_MASK
            val a = pixels[o + RGBA_ALPHA_OFFSET].toInt() and BYTE_MASK
            argb[i] = (a shl SHIFT_24) or (r shl SHIFT_RED) or (g shl SHIFT_GREEN) or b
        }
        val img = BufferedImage(tw, th, BufferedImage.TYPE_INT_ARGB)
        img.setRGB(0, 0, tw, th, argb, 0, tw)
        val sx0 = q.image.srcX
        val sy0 = q.image.srcY
        val sx1 = sx0 + q.image.srcWidthPx
        val sy1 = sy0 + q.image.srcHeightPx
        val dx0 = q.dst.x.toInt()
        val dy0 = q.dst.y.toInt()
        val dx1 = (q.dst.x + q.dst.w).toInt()
        val dy1 = (q.dst.y + q.dst.h).toInt()
        val transform = java.awt.geom.AffineTransform()
        if (q.flipX || q.flipY) {
            // CAP-01：镜像口径与编码器一致——绕目标矩形中心镜像（UV 交换）。
            val cx = (dx0 + dx1) / 2.0
            val cy = (dy0 + dy1) / 2.0
            transform.translate(cx, cy)
            if (q.flipX) transform.scale(-1.0, 1.0)
            if (q.flipY) transform.scale(1.0, -1.0)
            transform.translate(-cx, -cy)
        }
        val oldTransform = g2.transform
        val oldComposite = g2.composite
        g2.transform = transform
        if (q.opacity < BYTE_MASK) {
            g2.composite = java.awt.AlphaComposite.getInstance(
                java.awt.AlphaComposite.SRC_OVER,
                (q.opacity.coerceIn(0, BYTE_MASK)) / BYTE_MASK.toFloat(),
            )
        }
        try {
            g2.drawImage(img, dx0, dy0, dx1, dy1, sx0, sy0, sx1, sy1, null)
        } finally {
            g2.transform = oldTransform
            g2.composite = oldComposite
        }
    }

    /**
     * 字体旁路：把本场景家族的随包字体写成 `<fir>.font` sidecar。
     *
     * `desktop::Scene::load` 读它并 `canvas.register_font(family, bytes)`（与生产
     * `registerBundledFonts` 同一条 `kotera_host_register_font` 通道）；没有它，v4 文本段
     * 在 Rust 侧 `no_font` 直接 break，帧里只剩底色。
     */
    private fun writeFontSidecar() {
        // fail-closed：缺字体不是「降级为空帧」，而是夹具缺件。静默产出会让 text 档的
        // 结构化断言看到一屏空几何、被误读成渲染实现缺陷 —— 直接非零退出。
        val font = FontSidecars.resolve(opt)
            ?: error("parity: 缺字体 ${opt.fontName}（用 --font-file 或 KOTERA_FONT_DIR 指定）")
        File(opt.outDir, "$FIR_NAME.font").writeBytes(font.readBytes())
    }

    /**
     * `text` 档的结构化期望几何（闸门用，不判像素）：每个文本 run 一行
     * `run_index  x0  y0  x1  y1`（逻辑画布坐标）。
     *
     * 口径与参考路 [drawRun] 逐字相同：`x0 = 列游标`、`y0 = 行顶`、`x1 = 游标 + Σ advance`；
     * run 切分同生产编码器 `collectGlyphRunAt`：同一命令内按连续同族字体分段，
     * 空字形命令不进 run（与编码器 `t.glyphs.isEmpty() return` 同）。
     */
    private fun writeExpectedGeometry() {
        val sb = StringBuilder()
        var ri = 0
        val m = bench.metrics
        for (cmd in frame.commands) {
            if (cmd.graphic != null || cmd.glyphs.isEmpty()) continue
            val top = frame.rowTopPx(cmd.row).toFloat()
            var group = 0
            while (group < cmd.glyphs.size) {
                val font = cmd.glyphs[group].fontName
                var pen = m.cellsToPixels(cmd.colStart)
                for (i in 0 until group) {
                    val e = bench.entry(cmd.glyphs[i])
                    if (e.bitmapWidth > 0 && e.bitmapHeight > 0) pen += e.advancePixels
                }
                val x0 = pen.toFloat()
                var end = group
                while (end < cmd.glyphs.size && cmd.glyphs[end].fontName == font) {
                    val e = bench.entry(cmd.glyphs[end])
                    if (e.bitmapWidth > 0 && e.bitmapHeight > 0) pen += e.advancePixels
                    end++
                }
                sb.append(ri++).append('\t').append(x0).append('\t').append(top)
                    .append('\t').append(pen.toFloat()).append('\t').append(top + m.lineHeight).append('\n')
                group = end
            }
        }
        File(opt.outDir, EXPECTED_GEOM_NAME).writeText(sb.toString())
    }

    private companion object {
        const val FIR_NAME = "parity.fir"
        const val REFERENCE_NAME = "reference.png"
        const val EXPECTED_GEOM_NAME = "expected-geom.tsv"
        const val GENERATION = 1L
    }
}

/** 墨色由绘制侧着色（`AwtGlyphRaster` 只给覆盖率掩码），与 `InkPainter` 的 `(a shl 24) or fore` 同义。 */
internal fun tinted(e: GlyphEntry, fore: Int): BufferedImage {
    val pixels = IntArray(e.bitmap.size) { n ->
        val a = (e.bitmap[n] ushr SHIFT_24) and BYTE_MASK
        (a shl SHIFT_24) or (fore and RGB_MASK)
    }
    val bi = BufferedImage(e.bitmapWidth, e.bitmapHeight, BufferedImage.TYPE_INT_ARGB)
    bi.setRGB(0, 0, e.bitmapWidth, e.bitmapHeight, pixels, 0, e.bitmapWidth)
    return bi
}

/** 随包字体定位：显式 `--font-file` > `KOTERA_FONT_DIR` > 从工作目录上溯找 `assets/fonts`。 */
internal object FontSidecars {
    /** 族名 → 随包文件名（唯一权威 = 生产 `registerBundledFonts`，`DesktopWgpuWindow.kt:212-223`）。 */
    private val BUNDLED = mapOf(
        "Saitamaar" to "kotera-aa-subset.ttf",
        "MS Gothic" to "kotera-gothic-subset.ttf",
        "Noto Sans SC" to "kotera-han-subset.otf",
    )

    fun resolve(opt: ParityOptions): File? =
        opt.fontFile?.takeIf(File::isFile)
            ?: BUNDLED[opt.fontName]?.let { name -> fromEnv(name) ?: walkUp(name) }

    private fun fromEnv(name: String): File? =
        System.getenv("KOTERA_FONT_DIR")?.let { File(File(it), name) }?.takeIf(File::isFile)

    private fun walkUp(name: String): File? {
        var cur: File? = File(System.getProperty("user.dir")).absoluteFile
        repeat(MAX_UP + 1) {
            val hit = cur?.let { File(File(File(it, "assets"), "fonts"), name) }
            if (hit?.isFile == true) return hit
            cur = cur?.parentFile
        }
        return null
    }

    private const val MAX_UP = 4
}

internal fun sha256(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val bytes = digest.digest(file.readBytes())
    return bytes.joinToString("") { "%02x".format(it) }
}

internal const val BYTE_MASK = 0xFF
internal const val SHIFT_24 = 24
internal const val RGB_MASK = 0x00FFFFFF
internal const val SHIFT_RED = 16
internal const val SHIFT_GREEN = 8
internal const val RGBA_BYTES = 4
internal const val RGBA_ALPHA_OFFSET = 3
internal const val SUPERSAMPLE = 8
internal const val KAPPA = 0.5522848f
