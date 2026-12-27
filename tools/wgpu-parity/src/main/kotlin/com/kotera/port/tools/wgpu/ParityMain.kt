package com.kotera.port.tools.wgpu

import java.io.File

/**
 * WGPU 对拍夹具（P4-3 取证工具）：同一批命令流分两路合成。
 *
 * A) 参考路：老 Canvas 语义的逐字形 SrcOver（`InkPainter.paint` 的同口径：字色 = `cmd.fore`，
 *    位图左上角落在 `(列游标 + lsb, 行顶)`）→ `reference.png`
 * B) 被测路：生产编码器 `FrameIrEncoder` → `.fir` → wgpu（`kotera-desktop --fir --offscreen`）→ `rendered.png`
 *
 * 两路的行数/列数/字号/字体全同源；唯一变量是合成器。
 *
 * ## 字形从哪来（P4-3 的根因，2026-12-15）
 *
 * v4 帧里**只有字符串**（`FrameIr` 文本段），字形由 Rust `text_engine` 用**注册进来的随包字体**
 * 自己光栅（`crates/canvas/src/text_engine/mod.rs`），`uploads=0` 是 v4 的正常形态 —— 字形位图
 * 从来不进 `.fir`，也不进 `AssetBundle`（那是**纹理**资源带，见 `crates/frame-ir/src/asset.rs`）。
 * 所以 `kotera-desktop --fir` 想画出文字，缺的**不是 atlas 上传**，而是**字体注册**
 * （`kotera_host_register_font`）；本工具因此额外落 `<out>/parity.fir.font` 旁路
 * （`desktop::Scene::load` 早已认这个 sidecar，与生产 `registerBundledFonts` 同映射）。
 *
 * ## 两种字形来源（`--glyphs`）
 *
 * - `text`（缺省）：走生产 v4 文本段，字形由 Rust/swash 光栅 —— 与参考路的 AWT 光栅**不同源**，
 *   逐像素必然有差（那是「两个光栅器」的差，不是合成器的差）；
 * - `bitmap`：把 `GlyphCache` 的 AWT 位图打进**一张 R8 语义的覆盖图集**（白 RGB + 覆盖率 alpha），
 *   以生产 `FrameImage`/`SceneQuad` 形式随帧上传（`QUAD_FLAG_TEX_STANDALONE`）——
 *   这就是 S0 的「`.fir` 自包含」形态，合成器与几何因此可与参考路逐像素对拍。
 *
 * 用法：
 * ```
 * ParityMainKt --out <dir> [--scene text|buttons] [--glyphs text|bitmap]
 *              [--cols 40] [--rows 23] [--size 24] [--font Saitamaar] [--start 0]
 *              [--focus <按钮值>] [--font-file <ttf>]
 * ```
 *
 * `--focus` = 「指针停在哪个按钮上」（按按钮值选）：按钮场景据此走生产命中链反查落点、
 * 算出焦点按钮，参考路与编码路各自按 `ScreenComposer.focusForeRgb` 换 `ButtonColor`（S4 §10.5）。
 */
fun main(args: Array<String>) {
    val opt = ParityOptions.parse(args)
    opt.outDir.mkdirs()
    val bench = GlyphBench(opt.metrics)
    val frame = when (opt.scene) {
        SceneKind.TEXT -> TextGridScene(opt).build()
        SceneKind.BUTTONS -> ButtonScene(opt).build()
        SceneKind.IMAGES -> ImagesScene().build()
        SceneKind.ROUNDED -> RoundedScene().build()
        SceneKind.GRADIENT -> GradientScene().build()
        SceneKind.DIVMIX -> DivMixScene().build()
        SceneKind.FLIP -> FlipScene().build()
    }
    val reading = ParityWriter(opt, bench, frame).write()
    println(reading.line())
}

/** 场景种类：text/buttons 是生产文本场景；images/rounded/gradient/divmix 是渲染原语整屏像素参考。 */
internal enum class SceneKind { TEXT, BUTTONS, IMAGES, ROUNDED, GRADIENT, DIVMIX, FLIP }

/** 字形来源：`text` = v4 文本段（Rust 光栅）；`bitmap` = AWT 位图随帧上传（S0 自包含）。 */
internal enum class GlyphMode { TEXT, BITMAP }

/** 一次对拍的全部参数。 */
internal data class ParityOptions(
    val outDir: File,
    val scene: SceneKind,
    val glyphs: GlyphMode,
    val cols: Int,
    val rows: Int,
    val sizePx: Int,
    val fontName: String,
    val start: Int,
    val fontFile: File?,
    /** 焦点按钮的值（指针停在这个按钮上）；null = 无焦点（不指任何按钮）。 */
    val focus: String? = null,
) {
    /** 与老路径同源的格子度量：行高 = 字号 × 1.3（截断）。 */
    val metrics: com.kotera.port.render.glyph.CellMetrics
        get() = com.kotera.port.render.glyph.CellMetrics(
            sizePx,
            kotlin.math.round(sizePx * LINE_HEIGHT_RATIO).toInt(),
        )

    /** 画布宽：左右各留 [MARGIN_PX] 的边（与老路径的取景留白同值）。 */
    val widthPx: Int get() = MARGIN_PX * 2 + metrics.cellsToPixels(cols)

    /** 画布高：上下留边 + 满屏行数。 */
    val heightPx: Int get() = MARGIN_PX * 2 + metrics.lineHeight * rows

    /** 行顶：老路径的整数行步进（不做浮点累加）。 */
    fun rowTop(row: Int): Int = MARGIN_PX + row * metrics.lineHeight

    companion object {
        private const val LINE_HEIGHT_RATIO = 1.3f
        private const val MARGIN_PX = 8

        fun parse(args: Array<String>): ParityOptions {
            var outDir = File(".")
            var scene = SceneKind.TEXT
            var glyphs = GlyphMode.TEXT
            var cols = DEFAULT_COLS
            var rows = DEFAULT_ROWS
            var sizePx = DEFAULT_SIZE_PX
            var fontName = DEFAULT_FONT
            var start = DEFAULT_START
            var fontFile: File? = null
            var focus: String? = null
            var i = 0
            while (i < args.size) {
                when (args[i]) {
                    "--out" -> outDir = File(need(args, i))
                    "--scene" -> scene = enumOf(need(args, i))
                    "--glyphs" -> glyphs = enumOf(need(args, i))
                    "--cols" -> cols = need(args, i).toInt()
                    "--rows" -> rows = need(args, i).toInt()
                    "--size" -> sizePx = need(args, i).toInt()
                    "--font" -> fontName = need(args, i)
                    "--start" -> start = need(args, i).toInt()
                    "--focus" -> focus = need(args, i)
                    "--font-file" -> fontFile = File(need(args, i))
                    else -> error("未知参数 ${args[i]}")
                }
                i += 2
            }
            return ParityOptions(outDir, scene, glyphs, cols, rows, sizePx, fontName, start, fontFile, focus)
        }

        private fun need(args: Array<String>, i: Int): String =
            args.getOrNull(i + 1) ?: error("${args[i]} 缺少取值")

        private inline fun <reified T : Enum<T>> enumOf(v: String): T =
            enumValues<T>().firstOrNull { it.name.equals(v, ignoreCase = true) }
                ?: error("未知取值 $v（可选：${enumValues<T>().joinToString("/")}）")

        private const val DEFAULT_COLS = 40
        private const val DEFAULT_ROWS = 23
        private const val DEFAULT_SIZE_PX = 24
        private const val DEFAULT_FONT = "Saitamaar"
        private const val DEFAULT_START = 0
    }
}
