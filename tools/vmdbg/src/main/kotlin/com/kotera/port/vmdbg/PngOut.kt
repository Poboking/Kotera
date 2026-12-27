package com.kotera.port.vmdbg

import com.kotera.port.render.sprite.Raster
import java.awt.image.BufferedImage
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO

/**
 * 出图落盘（PNG）：默认 JVM ImageIO，给了 `--png-encoder` 就走常驻 Rust 编码器。
 *
 * 为什么单独一个对象：`CmdShots` 已经到 detekt 的函数数阈值，且编码器进程的生存期
 * （整批一次启动、收尾销毁）与逐页逻辑无关，分开后两边的状态都更干净。
 *
 * Rust 常驻协议见 `tools/erbcc-rs/src/cmd/png_encode.rs`：
 * `[u32 w][u32 h][u32 pathLen][path][w*h*4 ARGB]` → 回 1 字节状态。
 * 实测 IO 段从 ~180 ms/页降到 27–50 ms/页（2380×1080）。
 */
object PngOut {

    private const val BYTES_PER_PIXEL = 4
    private const val HEADER_BYTES = 12

    /** 常驻编码器进程（整批一次）。 */
    private var encoderProc: Process? = null

    /** 写一帧：`encoder` 非空 = Rust 常驻编码器，空 = JVM ImageIO。 */
    fun write(raster: Raster, path: Path, encoder: String?) {
        if (encoder != null) writeRust(raster, path, encoder) else writeJvm(raster, path)
    }

    /** 收尾：销毁常驻编码器。 */
    fun close() {
        encoderProc?.let { runCatching { it.destroy() } }
        encoderProc = null
    }

    private fun writeJvm(raster: Raster, path: Path) {
        path.parent?.let { Files.createDirectories(it) }
        val img = BufferedImage(raster.width, raster.height, BufferedImage.TYPE_INT_ARGB)
        img.setRGB(0, 0, raster.width, raster.height, raster.pixels, 0, raster.width)
        ImageIO.write(img, "png", path.toFile())
    }

    private fun writeRust(raster: Raster, path: Path, encoder: String) {
        val proc = encoderProc ?: ProcessBuilder(encoder, "--serve")
            .redirectErrorStream(true)
            .start()
            .also { encoderProc = it }
        val pathBytes = path.toString().toByteArray(Charsets.UTF_8)
        val head = ByteBuffer.allocate(HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(raster.width)
            .putInt(raster.height)
            .putInt(pathBytes.size)
            .array()
        val pixels = ByteBuffer.allocate(raster.pixels.size * BYTES_PER_PIXEL)
            .order(ByteOrder.LITTLE_ENDIAN)
        raster.pixels.forEach { pixels.putInt(it) }
        val out = proc.outputStream
        out.write(head)
        out.write(pathBytes)
        out.write(pixels.array())
        out.flush()
        val code = proc.inputStream.read()
        if (code != 0) {
            val text = proc.inputStream.readBytes().toString(Charsets.UTF_8)
            error("png-encoder 失败: " + text)
        }
    }
}
