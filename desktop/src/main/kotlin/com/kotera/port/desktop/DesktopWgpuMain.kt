package com.kotera.port.desktop

import com.kotera.port.render.ir.FrameIrIds
import com.kotera.port.render.ir.FrameIrReader
import java.awt.image.BufferedImage
import java.nio.file.Path
import java.nio.file.Paths
import javax.imageio.ImageIO

/**
 * 阶段 3 桌面 wgpu 壳入口：进程内 C ABI，无 stdin/stdout 管道。
 *
 * 两种档：
 * - `--fir <file> --offscreen --shot <png>`：离屏宿主渲染 FrameIR v4，落 PNG（像素对拍）；
 * - `--fir <file> [--frames N]`：建 Win32 窗口，逐帧 present（窗口档截图用 `--shot`）。
 *
 * 真实游戏画面走 `DesktopBootMain --pump --wgpu`（同一 `ScreenAssembly` 产 FrameIR）。
 */
fun main(args: Array<String>) {
    val opts = WgpuCli.parse(args)
    if (opts.help) {
        println(
            """
            usage: kotera-wgpu --fir <frame.fir> [--width N --height N] [--frames N]
                              [--offscreen] [--shot <png>] [--ktx2 <file.ktx2>]
            """.trimIndent(),
        )
        return
    }
    val fir = Paths.get(opts.fir ?: error("--fir 必填"))
    val bytes = java.nio.file.Files.readAllBytes(fir)
    // 帧头是画布尺寸的唯一权威：不传 --width/--height 时自动取；显式值与帧头不一致直接报错，
    // 不再把 1862x450 的帧塞进 128x64 宿主、落到「读回尺寸错」这种二段式错误。
    val headerCanvas = FrameIrReader.decode(bytes).header.canvas
    val width = opts.width ?: headerCanvas.widthPx
    val height = opts.height ?: headerCanvas.heightPx
    require(width == headerCanvas.widthPx && height == headerCanvas.heightPx) {
        "宿主尺寸 ${width}x${height} 与帧头 ${headerCanvas.widthPx}x${headerCanvas.heightPx} 不一致；" +
            "去掉 --width/--height 即自动取帧头"
    }
    if (opts.offscreen) {
        DesktopWgpuHost.offscreen(width, height).use { host ->
            registerBundledFonts(host)
            opts.ktx2?.let { uploadKtx2(it, host::uploadKtx2) }
            check(host.render(bytes)) { "离屏渲染失败：${host.lastError}" }
            val rgba = host.readRgba()
            check(rgba.isNotEmpty()) { "读回为空：${host.lastError}" }
            opts.shot?.let { writePng(Paths.get(it), rgba, width, height) }
            println("[wgpu] offscreen ${width}x${height} bytes=${rgba.size}")
        }
        return
    }
    DesktopWgpuWindow(width, height, "kotera wgpu").use { win ->
        opts.ktx2?.let { uploadKtx2(it, win::uploadKtx2) }
        val captureFrame = if (opts.shot != null) opts.frames - 1 else -1
        repeat(opts.frames) { index ->
            if (index == captureFrame) {
                check(win.requestCapture()) { "请求抓帧失败：${win.lastError}" }
            }
            check(win.present(bytes)) { "窗口渲染失败：${win.lastError}" }
        }
        opts.shot?.let {
            val rgba = win.readRgba()
            check(rgba.isNotEmpty()) { "窗口读回为空：${win.lastError}" }
            writePng(Paths.get(it), rgba, win.surfaceWidth, win.surfaceHeight)
        }
        println("[wgpu] window ${win.surfaceWidth}x${win.surfaceHeight} frames=${opts.frames}")
    }
}

private class WgpuCli {
    var fir: String? = null
    var width: Int? = null
    var height: Int? = null
    var frames: Int = DEFAULT_FRAMES
    var offscreen: Boolean = false
    var shot: String? = null
    var ktx2: String? = null
    var help: Boolean = false

    companion object {
        private const val DEFAULT_FRAMES: Int = 1

        fun parse(args: Array<String>): WgpuCli {
            val out = WgpuCli()
            var i = 0
            while (i < args.size) {
                when (val a = args[i]) {
                    "--fir" -> { i++; out.fir = args.getOrNull(i) }
                    "--width" -> { i++; out.width = args.getOrNull(i)?.toIntOrNull() ?: out.width }
                    "--height" -> { i++; out.height = args.getOrNull(i)?.toIntOrNull() ?: out.height }
                    "--frames" -> {
                        i++
                        out.frames = args.getOrNull(i)?.toIntOrNull()?.coerceAtLeast(1) ?: DEFAULT_FRAMES
                    }
                    "--offscreen" -> out.offscreen = true
                    "--shot" -> { i++; out.shot = args.getOrNull(i) }
                    "--ktx2" -> { i++; out.ktx2 = args.getOrNull(i) }
                    "--help", "-h" -> out.help = true
                    else -> parseEquals(a, out)
                }
                i++
            }
            return out
        }

        private fun parseEquals(a: String, out: WgpuCli) {
            when {
                a.startsWith("--fir=") -> out.fir = a.substringAfter('=')
                a.startsWith("--ktx2=") -> out.ktx2 = a.substringAfter('=')
                else -> println("[wgpu][WARN] 未知参数 $a")
            }
        }
    }
}

/** KTX2 头：identifier 12 B + vkFormat 4 + typeSize 4 + pixelWidth（偏移 20）/pixelHeight（24）。 */
private fun uploadKtx2(
    raw: String,
    upload: (handle: Long, generation: Int, ktx2: ByteArray) -> Boolean,
) {
    val path = Paths.get(raw)
    val bytes = java.nio.file.Files.readAllBytes(path)
    require(bytes.size >= KTX2_HEADER_MIN && bytes[0] == KTX2_MAGIC.toByte()) { "不是 KTX2 文件：$raw" }
    val w = readLeU32(bytes, KTX2_WIDTH_OFFSET)
    val h = readLeU32(bytes, KTX2_HEIGHT_OFFSET)
    require(w > 0 && h > 0) { "KTX2 尺寸非法：${w}x$h" }
    val name = path.fileName.toString().removeSuffix(".ktx2")
    check(upload(FrameIrIds.textureId(name, w, h), 1, bytes)) { "KTX2 上传失败：$raw" }
    println("[wgpu] ktx2 $name ${w}x$h")
}

private fun readLeU32(bytes: ByteArray, off: Int): Int =
    (bytes[off].toInt() and BYTE_MASK) or
        ((bytes[off + BYTE_1].toInt() and BYTE_MASK) shl SHIFT_8) or
        ((bytes[off + BYTE_2].toInt() and BYTE_MASK) shl SHIFT_16) or
        ((bytes[off + BYTE_3].toInt() and BYTE_MASK) shl SHIFT_24)

private const val KTX2_HEADER_MIN: Int = 28
private const val KTX2_MAGIC: Int = 0xAB
private const val KTX2_WIDTH_OFFSET: Int = 20
private const val KTX2_HEIGHT_OFFSET: Int = 24
private const val BYTE_1: Int = 1
private const val BYTE_2: Int = 2
private const val BYTE_3: Int = 3
private const val SHIFT_8: Int = 8
private const val SHIFT_16: Int = 16
private const val SHIFT_24: Int = 24

/** RGBA8 → PNG（PNG 走 ARGB，alpha 原样保留）。 */
internal fun writePng(path: Path, rgba: ByteArray, width: Int, height: Int) {
    val img = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
    var p = 0
    for (y in 0 until height) {
        for (x in 0 until width) {
            val r = rgba[p].toInt() and BYTE_MASK
            val g = rgba[p + GREEN_OFFSET].toInt() and BYTE_MASK
            val b = rgba[p + BLUE_OFFSET].toInt() and BYTE_MASK
            val a = rgba[p + ALPHA_OFFSET].toInt() and BYTE_MASK
            img.setRGB(x, y, (a shl ALPHA_SHIFT) or (r shl RED_SHIFT) or (g shl GREEN_SHIFT) or b)
            p += RGBA_BPP
        }
    }
    path.parent?.let { java.nio.file.Files.createDirectories(it) }
    ImageIO.write(img, "png", path.toFile())
}

private const val BYTE_MASK: Int = 0xFF
private const val RGBA_BPP: Int = 4
private const val GREEN_OFFSET: Int = 1
private const val BLUE_OFFSET: Int = 2
private const val ALPHA_OFFSET: Int = 3
private const val ALPHA_SHIFT: Int = 24
private const val RED_SHIFT: Int = 16
private const val GREEN_SHIFT: Int = 8
