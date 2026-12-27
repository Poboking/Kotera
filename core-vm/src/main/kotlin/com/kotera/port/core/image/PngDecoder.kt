package com.kotera.port.core.image

import com.kotera.port.core.host.GraphicsBuffer
import com.kotera.port.core.proc.defaultCompressionPort
import com.kotera.port.spi.CompressionPort
import com.kotera.port.spi.PortIoException

/**
 * PNG 解码失败的统一异常（签名/结构/不支持的子集/解压失败）。
 *
 * 函数层（`GCREATEFROMFILE` / `GLOAD`）捕获本异常并按原版 `Utils.LoadImage` 的
 * catch-all 口径返回 0（`reference/emuera-cs/MinorShift.Emuera.Runtime.Utils.EvilMask/Utils.cs:502-525`：
 * 任何异常 → null → 函数返回 0），不把解码错误升级成脚本可见的 CodeEE。
 */
class PngDecodeException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * 一次 PNG 解码的产物。
 *
 * @property width  像素宽（> 0 且 <= [GraphicsBuffer.MAX_IMAGE_SIZE]）
 * @property height 像素高（同上）
 * @property pixels 行主序 `0xAARRGGBB` 直通像素，长度 == width * height。
 *   这是 PNG 源像素的**直通** ARGB（直通 alpha，非预乘）；原版 `GraphicsImage.GCreateFromF`
 *   还会把源位图 `DrawImage` 到透明目标（GraphicsImage.cs:119-130），该步的 alpha=0 归零由
 *   函数层按 GDI+ 实测口径补做，不在解码器里。
 */
class PngImage(val width: Int, val height: Int, val pixels: IntArray) {
    override fun toString(): String = "PngImage(${width}x$height, ${pixels.size} px)"
}

/**
 * PNG 解码器（纯 JVM，仅依赖 [CompressionPort] 的 zlib 解压）。**不用** `javax.imageio`：Android 上没有它。
 *
 * ## 支持的子集
 *
 * | 维度 | 支持 | 不支持（抛 [PngDecodeException]） |
 * |---|---|---|
 * | 块 | IHDR / PLTE / tRNS / IDAT（可多块拼接）/ IEND；其余块跳过 | 缺 IHDR / PLTE（色型 3）/ IDAT / IEND |
 * | 位深 | 1 / 2 / 4（仅灰度与调色板）/ 8 / 16 | 与色型不匹配的位深（如 RGB 4 位、调色板 16 位） |
 * | 色型 | 0 灰度 / 2 RGB / 3 调色板 / 4 灰度+α / 6 RGBA | 其余数值 |
 * | 过滤器 | 0 None / 1 Sub / 2 Up / 3 Average / 4 Paeth（Adam7 逐趟独立） | 5..255 |
 * | 隔行 | 非隔行（interlace = 0）与 Adam7（interlace = 1，七趟 (x0,y0,dx,dy) 按规范展开） | 其余 interlace 值 |
 *
 * 语料实测（`resources` 目录下 594 个 PNG，2026-12-18）：全部 8 位非隔行可解；1/2/4/16 位
 * 与 Adam7 语料无实例，由定向合成单测覆盖（低位深灰度按 255 除以 (2^位深 - 1) 拉伸到 8 位；
 * 16 位样本取高字节落 8 位；tRNS 颜色键按**原色深样本值**比较，调色板索引不缩放）。
 *
 * ## 与 C# / GDI+ 的关系
 *
 * - 原版 `GCREATEFROMFILE` 调 `Utils.LoadImage`（FunctionMethodCreator.cs:6850-6927），
 *   `GLOAD` 同（:8135-8200，取图与尺寸判定在 :8172-8181）；`Utils.LoadImage` 先用扩展名分派
 *   .webp（Utils.cs:511-515），其余交 `new Bitmap(path)`（Utils.cs:518）——即 GDI+ 能读
 *   PNG/BMP/JPEG/GIF 等。
 *   本解码器只覆盖 PNG；webp 与其余格式在函数层回落为「返回 0」，见 `GraphicsMethods.kt`
 *   的 KDoc（语料另有 2547 个 webp，另行立卡）。
 * - **CRC 不复验**：GDI+ 实测对本机语料里 CRC 错误的 iCCP（`Xray_source/im_av_chara_yellow.png`）
 *   以及人为破坏的 IDAT CRC 仍然成功解码；本解码器照此容忍，只校验块长度与结构。
 * - 输出直通 ARGB；GDI+ `DrawImage` 到透明目标会把 alpha=0 的像素洗成 0，那一步在函数层做。
 * - 原版单边上限 8192（AbstractImage.cs:8、FunctionMethodCreator.cs:6905-6908）之外，本解码器
 *   另有**像素总数**上限（GraphicsBuffer.MAX_IMAGE_PIXELS）：原版对巨图是 GDI+ 自己 OOM 后被
 *   `Utils.LoadImage` 的空 catch（Utils.cs:521-523）兜成 null → 0，本解码器在分配前显式给
 *   同一结局，避免 `OutOfMemoryError` 炸穿只捕 `Exception` 的函数层（GraphicsMethods.kt:971-975）。
 *
 * ## TODO(verify)
 *
 * - 16 位取高字节（截断）与低位深灰度的全幅拉伸按 PNG 规范与 GDI+ 8bpp 落位口径实现；
 *   语料无这些实例，未在真 Windows GDI+ 上逐像素对拍。
 * - GDI+ 对坏 CRC 的容忍度是在 Windows System.Drawing 上实测的；Android 侧若换成别的
 *   解码实现（本类不依赖 Android），口径需重新确认。
 */
/**
 * IDAT 压缩数据的纯 Kotlin 累加器（替代 java.io.ByteArrayOutputStream）：
 * 按块追加、按需倍增扩容，[toByteArray] 给出紧凑副本。
 */
private const val DEFAULT_IDAT_ACCUMULATOR_CAPACITY = 64 * 1024

private class IdatAccumulator(initialCapacity: Int = DEFAULT_IDAT_ACCUMULATOR_CAPACITY) {
    private var buf = ByteArray(initialCapacity)
    private var pos = 0

    fun write(data: ByteArray, offset: Int, length: Int) {
        if (length <= 0) return
        ensureCapacity(pos + length)
        data.copyInto(buf, pos, offset, offset + length)
        pos += length
    }

    fun size(): Int = pos

    fun toByteArray(): ByteArray = buf.copyOf(pos)

    private fun ensureCapacity(needed: Int) {
        if (needed <= buf.size) return
        var grown = buf.size
        while (grown < needed) grown = grown shl 1
        buf = buf.copyOf(grown)
    }
}

object PngDecoder {

    /** PNG 签名：89 50 4E 47 0D 0A 1A 0A。 */
    private val SIGNATURE = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
    )

    private const val CHUNK_HEADER_BYTES = 12
    private const val CHUNK_LENGTH_BYTES = 4
    private const val CHUNK_TYPE_BYTES = 4
    private const val CHUNK_DATA_OFFSET = 8
    private const val CHUNK_TRAILER_BYTES = 4
    private const val IHDR_LENGTH = 13
    private const val PLTE_STRIDE = 3
    private const val PLTE_MAX_BYTES = 768

    // 色型 / 通道 / 位深（PNG 规范 §11.2.2）
    private const val COLOR_GRAY = 0
    private const val COLOR_RGB = 2
    private const val COLOR_PALETTE = 3
    private const val COLOR_GRAY_ALPHA = 4
    private const val COLOR_RGBA = 6
    private const val CHANNELS_RGB = 3
    private const val CHANNELS_GRAY_ALPHA = 2
    private const val CHANNELS_RGBA = 4
    private const val DEPTH_4 = 4
    private const val DEPTH_8 = 8
    private const val DEPTH_16 = 16
    private const val BYTES_PER_SHORT = 2
    private const val TRNS_GRAY_BYTES = 2
    private const val TRNS_RGB_BYTES = 6

    // 字节 / 通道移位
    private const val BITS_PER_BYTE = 8
    private const val BYTE_MASK = 0xFF
    private const val FULL_BYTE = 255
    private const val RGB_MASK = 0x00FFFFFF
    private const val OPAQUE_ALPHA = -0x1000000
    private const val SHIFT_RED = 16
    private const val SHIFT_ALPHA = 24
    private const val RGBA_ALPHA_INDEX = 3

    // 过滤器类型（PNG 规范 §9）
    private const val FILTER_NONE = 0
    private const val FILTER_SUB = 1
    private const val FILTER_UP = 2
    private const val FILTER_AVERAGE = 3
    private const val FILTER_PAETH = 4

    // Adam7（PNG 规范 §8.2）
    private const val ADAM7_PASS_COUNT = 7
    private const val ADAM7_Y_INDEX = 1
    private const val ADAM7_DX_INDEX = 2
    private const val ADAM7_DY_INDEX = 3
    private const val ADAM7_STEP_4 = 4
    private const val ADAM7_STEP_8 = 8

    private val GRAY_DEPTHS = intArrayOf(1, 2, DEPTH_4, DEPTH_8, DEPTH_16)
    private val PALETTE_DEPTHS = intArrayOf(1, 2, DEPTH_4, DEPTH_8)
    private val WIDE_DEPTHS = intArrayOf(DEPTH_8, DEPTH_16)

    /** 文件头是否匹配 PNG 签名（只验前 8 字节，不保证可解码）。 */
    fun isPng(bytes: ByteArray): Boolean {
        if (bytes.size < SIGNATURE.size) return false
        for (i in SIGNATURE.indices) {
            if (bytes[i] != SIGNATURE[i]) return false
        }
        return true
    }

    /**
     * 解码一张 PNG。
     *
     * @throws PngDecodeException 签名不匹配、结构截断、位深/色型/隔行不在子集、IDAT 解压失败、
     *   调色板索引越界等。函数层捕获后按原版返回 0。
     */
    fun decode(
        bytes: ByteArray,
        compression: CompressionPort = defaultCompressionPort(),
    ): PngImage {
        if (!isPng(bytes)) throw PngDecodeException("PNG 签名不匹配：文件头不是 PNG")
        val state = parseChunks(bytes)
        requireIend(state)
        val header = requireHeader(state)
        requireIdat(state)
        return decodePixels(header, state.palette, state.transparency, state.idat.toByteArray(), compression)
    }

    /** 块解析的可变状态（IHDR/PLTE/tRNS/IDAT/IEND 累积）。 */
    private class ChunkState {
        var header: Header? = null
        var palette: ByteArray? = null
        var transparency: ByteArray? = null
        val idat = IdatAccumulator()
        var sawIdat = false
        var sawIend = false
    }

    /** 一个 PNG 块的定位信息（类型 + 数据区间 + 下一块偏移）。 */
    private class ChunkHeader(
        val type: String,
        val dataStart: Int,
        val dataEnd: Int,
        val nextPos: Int,
    )

    private fun parseChunks(bytes: ByteArray): ChunkState {
        val state = ChunkState()
        var pos = SIGNATURE.size
        while (pos < bytes.size) {
            if (bytes.size - pos < CHUNK_HEADER_BYTES) {
                throw PngDecodeException("PNG 截断：偏移 $pos 处不足一个块（至少 12 字节）")
            }
            val chunk = readChunkHeader(bytes, pos)
            handleChunk(state, chunk, bytes)
            pos = chunk.nextPos
            if (state.sawIend) break
        }
        return state
    }

    private fun readChunkHeader(bytes: ByteArray, pos: Int): ChunkHeader {
        val length = readInt(bytes, pos)
        if (length < 0) throw PngDecodeException("PNG 块长度非法：$length（偏移 $pos）")
        val typeStart = pos + CHUNK_LENGTH_BYTES
        val type = String(bytes, typeStart, CHUNK_TYPE_BYTES, Charsets.US_ASCII)
        val dataStart = pos + CHUNK_DATA_OFFSET
        val dataEndLong = dataStart.toLong() + length.toLong()
        if (dataEndLong + CHUNK_TRAILER_BYTES.toLong() > bytes.size.toLong()) {
            throw PngDecodeException("PNG 截断：块 $type 声明 $length 字节，文件剩余不足（偏移 $pos）")
        }
        val dataEnd = dataEndLong.toInt()
        return ChunkHeader(type, dataStart, dataEnd, dataEnd + CHUNK_TRAILER_BYTES)
    }

    private fun handleChunk(state: ChunkState, chunk: ChunkHeader, bytes: ByteArray) {
        if (state.header == null && chunk.type != "IHDR") {
            throw PngDecodeException("PNG 结构非法：首块必须是 IHDR，实际是 ${chunk.type}")
        }
        when (chunk.type) {
            "IHDR" -> handleIhdr(state, chunk, bytes)
            "PLTE" -> handlePlte(state, chunk, bytes)
            "tRNS" -> state.transparency = bytes.copyOfRange(chunk.dataStart, chunk.dataEnd)
            "IDAT" -> handleIdat(state, chunk, bytes)
            "IEND" -> {
                handleIend(chunk)
                state.sawIend = true
            }
            // 其余块（pHYs / tEXt / iTXt / zTXt / sRGB / gAMA / iCCP / bKGD / tIME / eXIf 等）跳过。
            else -> Unit
        }
    }

    private fun handleIhdr(state: ChunkState, chunk: ChunkHeader, bytes: ByteArray) {
        if (state.header != null) throw PngDecodeException("PNG 结构非法：出现多个 IHDR")
        if (chunk.dataEnd - chunk.dataStart != IHDR_LENGTH) {
            throw PngDecodeException("PNG 结构非法：IHDR 长度应为 13，实际 ${chunk.dataEnd - chunk.dataStart}")
        }
        state.header = parseHeader(bytes, chunk.dataStart)
    }

    private fun handlePlte(state: ChunkState, chunk: ChunkHeader, bytes: ByteArray) {
        val length = chunk.dataEnd - chunk.dataStart
        if (length == 0 || length % PLTE_STRIDE != 0 || length > PLTE_MAX_BYTES) {
            throw PngDecodeException("PNG 结构非法：PLTE 长度 $length 不是 3..768 的 3 的倍数")
        }
        state.palette = bytes.copyOfRange(chunk.dataStart, chunk.dataEnd)
    }

    private fun handleIdat(state: ChunkState, chunk: ChunkHeader, bytes: ByteArray) {
        if (state.header == null) throw PngDecodeException("PNG 结构非法：IDAT 出现在 IHDR 之前")
        state.idat.write(bytes, chunk.dataStart, chunk.dataEnd - chunk.dataStart)
        state.sawIdat = true
    }

    private fun handleIend(chunk: ChunkHeader) {
        if (chunk.dataEnd - chunk.dataStart != 0) {
            throw PngDecodeException("PNG 结构非法：IEND 长度应为 0，实际 ${chunk.dataEnd - chunk.dataStart}")
        }
    }

    private fun requireIend(state: ChunkState) {
        if (!state.sawIend) throw PngDecodeException("PNG 截断：缺少 IEND 块")
    }

    private fun requireHeader(state: ChunkState): Header =
        state.header ?: throw PngDecodeException("PNG 结构非法：缺少 IHDR 块")

    private fun requireIdat(state: ChunkState) {
        if (!state.sawIdat || state.idat.size() == 0) {
            throw PngDecodeException("PNG 结构非法：缺少 IDAT 块")
        }
    }

    // ------------------------------------------------------------------
    // IHDR
    // ------------------------------------------------------------------

    /** 校验后的 IHDR（只保留解码要用的字段）。 */
    private class Header(
        val width: Int,
        val height: Int,
        val bitDepth: Int,
        val colorType: Int,
        /** 通道数：0→1 灰度、2→3 RGB、3→1 索引、4→2 灰度+α、6→4 RGBA。 */
        val channels: Int,
        val interlaced: Boolean,
    ) {
        /** 每像素比特数（过滤器 bpp 与扫描线字节数都从它推）。 */
        val bitsPerPixel: Int get() = channels * bitDepth
    }

    private fun parseHeader(bytes: ByteArray, at: Int): Header {
        val width = readInt(bytes, at)
        val height = readInt(bytes, at + 4)
        val bitDepth = bytes[at + 8].toInt() and 0xFF
        val colorType = bytes[at + 9].toInt() and 0xFF
        val compression = bytes[at + 10].toInt() and 0xFF
        val filter = bytes[at + 11].toInt() and 0xFF
        val interlace = bytes[at + 12].toInt() and 0xFF

        if (width <= 0 || width > GraphicsBuffer.MAX_IMAGE_SIZE) {
            throw PngDecodeException(
                "PNG 尺寸不受支持：宽 $width（允许 1..${GraphicsBuffer.MAX_IMAGE_SIZE}）",
            )
        }
        if (height <= 0 || height > GraphicsBuffer.MAX_IMAGE_SIZE) {
            throw PngDecodeException(
                "PNG 尺寸不受支持：高 $height（允许 1..${GraphicsBuffer.MAX_IMAGE_SIZE}）",
            )
        }
        // 像素总数守卫：原版只限单边 8192（FunctionMethodCreator.cs:6905-6908），不限像素数；
        // 但 8192×8192 级别的巨图会让本解码器分配数亿字节的解压缓冲 + 像素数组，在真机堆上
        // 抛 OutOfMemoryError——而函数层只捕 Exception（GraphicsMethods.kt:971-975），Error
        // 会炸穿 VM 线程。GDI+ 在内存受限宿主上对这种图抛 OutOfMemoryException，被
        // Utils.LoadImage 的空 catch（Utils.cs:521-523）折成 null → 函数返回 0；这里在
        // 分配之前显式给同一结局（上限口径见 GraphicsBuffer.MAX_IMAGE_PIXELS）。
        if (width.toLong() * height.toLong() > GraphicsBuffer.MAX_IMAGE_PIXELS) {
            throw PngDecodeException(
                "PNG 像素总数超限：${width}x$height = ${width.toLong() * height.toLong()}" +
                    " px（上限 ${GraphicsBuffer.MAX_IMAGE_PIXELS}）",
            )
        }
        if (compression != 0) {
            throw PngDecodeException("PNG 压缩方法 $compression 不受支持（规范仅定义 0）")
        }
        if (filter != 0) {
            throw PngDecodeException("PNG 过滤方法 $filter 不受支持（规范仅定义 0）")
        }
        if (interlace != 0 && interlace != 1) {
            throw PngDecodeException("PNG 隔行方式 $interlace 非法（规范只有 0 非隔行 / 1 Adam7）")
        }
        // PNG 规范 §11.2.2：允许的位深随色型收窄——RGB / 带 α 只有 8/16，调色板只有 1/2/4/8。
        val channels: Int
        val allowedDepths: IntArray
        when (colorType) {
            COLOR_GRAY -> {
                channels = 1
                allowedDepths = GRAY_DEPTHS
            }
            COLOR_RGB -> {
                channels = CHANNELS_RGB
                allowedDepths = WIDE_DEPTHS
            }
            COLOR_PALETTE -> {
                channels = 1
                allowedDepths = PALETTE_DEPTHS
            }
            COLOR_GRAY_ALPHA -> {
                channels = CHANNELS_GRAY_ALPHA
                allowedDepths = WIDE_DEPTHS
            }
            COLOR_RGBA -> {
                channels = CHANNELS_RGBA
                allowedDepths = WIDE_DEPTHS
            }
            else -> throw PngDecodeException("PNG 色型 $colorType 不受支持（支持 0/2/3/4/6）")
        }
        if (allowedDepths.none { it == bitDepth }) {
            throw PngDecodeException(
                "PNG 色型 $colorType 位深 $bitDepth 非法（允许 ${allowedDepths.joinToString("/")}）",
            )
        }
        return Header(width, height, bitDepth, colorType, channels, interlace == 1)
    }

    // ------------------------------------------------------------------
    // IDAT + 过滤器 + 像素转换
    // ------------------------------------------------------------------

    private fun decodePixels(
        h: Header,
        paletteBytes: ByteArray?,
        transparency: ByteArray?,
        zlib: ByteArray,
        compression: CompressionPort,
    ): PngImage {
        val paletteCount = paletteBytes?.size?.div(3) ?: 0
        if (h.colorType == 3 && paletteCount == 0) {
            throw PngDecodeException("PNG 调色板色型（3）缺少 PLTE 块")
        }

        val passes = passSpecs(h)
        var rawSizeLong = 0L
        for (pass in passes) {
            rawSizeLong += (1L + rowBytes(pass.width, h.bitsPerPixel)) * pass.height.toLong()
        }
        if (rawSizeLong > Int.MAX_VALUE.toLong()) {
            throw PngDecodeException("PNG 解压后过大：$rawSizeLong 字节")
        }
        val raw = inflate(zlib, rawSizeLong.toInt(), compression)

        // 调色板：ARGB，alpha 暂按 255（tRNS 在取像素时覆盖）。
        val palette = IntArray(paletteCount)
        if (paletteBytes != null) {
            for (i in 0 until paletteCount) {
                val o = i * 3
                val r = paletteBytes[o].toInt() and 0xFF
                val g = paletteBytes[o + 1].toInt() and 0xFF
                val b = paletteBytes[o + 2].toInt() and 0xFF
                palette[i] = 0xFF000000.toInt() or (r shl 16) or (g shl 8) or b
            }
        }

        // tRNS：色型 3 = 每索引 1 字节 alpha；色型 0 = 2 字节灰度键；色型 2 = 6 字节 RGB 键。
        // 色型 0/2 的键是 16 位大端字段，与**原色深样本值**比较（8 位文件键的高字节应为 0，低位即值）。
        val paletteAlpha = IntArray(paletteCount) { FULL_BYTE }
        var grayKey = -1
        var redKey = -1
        var greenKey = -1
        var blueKey = -1
        if (transparency != null) {
            when (h.colorType) {
                COLOR_PALETTE -> {
                    val n = minOf(paletteCount, transparency.size)
                    for (i in 0 until n) paletteAlpha[i] = transparency[i].toInt() and BYTE_MASK
                }
                COLOR_GRAY -> {
                    if (transparency.size >= TRNS_GRAY_BYTES) grayKey = readU16(transparency, 0)
                }
                COLOR_RGB -> {
                    if (transparency.size >= TRNS_RGB_BYTES) {
                        redKey = readU16(transparency, 0)
                        greenKey = readU16(transparency, BYTES_PER_SHORT)
                        blueKey = readU16(transparency, BYTES_PER_SHORT * 2)
                    }
                }
                // 色型 4/6 的 alpha 在扫描线里，tRNS 无意义，忽略。
                else -> Unit
            }
        }

        val pixels = IntArray(h.width * h.height)
        val filterBpp = maxOf(1, (h.bitsPerPixel + BITS_PER_BYTE - 1) / BITS_PER_BYTE)
        val sink = RowSink(
            h, pixels, palette, paletteAlpha, paletteCount,
            TrnsKey(grayKey, redKey, greenKey, blueKey),
        )
        var p = 0
        for (pass in passes) {
            val rb = rowBytes(pass.width, h.bitsPerPixel)
            val prev = ByteArray(rb)
            val cur = ByteArray(rb)
            for (row in 0 until pass.height) {
                val filterType = raw[p].toInt() and BYTE_MASK
                p++
                System.arraycopy(raw, p, cur, 0, rb)
                p += rb
                val y = pass.y0 + row * pass.dy
                unfilterRow(cur, prev, filterBpp, filterType, y)
                sink.writeRow(cur, pass, y)
                System.arraycopy(cur, 0, prev, 0, rb)
            }
        }
        return PngImage(h.width, h.height, pixels)
    }

    /** Adam7 一趟在整图上的有效区域：(x0,y0) 起点 + (dx,dy) 步长 + 趟尺寸。 */
    private class PassSpec(
        val x0: Int,
        val y0: Int,
        val dx: Int,
        val dy: Int,
        val width: Int,
        val height: Int,
    )

    /** Adam7 七趟的 (x0, y0, dx, dy)，PNG 规范 §8.2。 */
    private val ADAM7_PASSES = arrayOf(
        intArrayOf(0, 0, ADAM7_STEP_8, ADAM7_STEP_8),
        intArrayOf(ADAM7_STEP_4, 0, ADAM7_STEP_8, ADAM7_STEP_8),
        intArrayOf(0, ADAM7_STEP_4, ADAM7_STEP_4, ADAM7_STEP_8),
        intArrayOf(2, 0, ADAM7_STEP_4, ADAM7_STEP_4),
        intArrayOf(0, 2, 2, ADAM7_STEP_4),
        intArrayOf(1, 0, 2, 2),
        intArrayOf(0, 1, 1, 2),
    )

    private fun passSpecs(h: Header): List<PassSpec> {
        if (!h.interlaced) return listOf(PassSpec(0, 0, 1, 1, h.width, h.height))
        val list = ArrayList<PassSpec>(ADAM7_PASS_COUNT)
        for (p in ADAM7_PASSES) {
            val x0 = p[0]
            val y0 = p[ADAM7_Y_INDEX]
            val dx = p[ADAM7_DX_INDEX]
            val dy = p[ADAM7_DY_INDEX]
            if (h.width <= x0 || h.height <= y0) continue
            val pw = (h.width - x0 + dx - 1) / dx
            val ph = (h.height - y0 + dy - 1) / dy
            list.add(PassSpec(x0, y0, dx, dy, pw, ph))
        }
        return list
    }

    /** 扫描线字节数：ceil(passWidth * bitsPerPixel / 8)，每行末尾补齐到字节边界。 */
    private fun rowBytes(passWidth: Int, bitsPerPixel: Int): Int {
        val bits = passWidth.toLong() * bitsPerPixel.toLong()
        val byteBits = BITS_PER_BYTE.toLong()
        return ((bits + byteBits - 1) / byteBits).toInt()
    }

    /** 原地逆过滤一行；prev 是该趟上一行（趟首全 0），bpp 为过滤用的每像素字节数。 */
    private fun unfilterRow(cur: ByteArray, prev: ByteArray, bpp: Int, filterType: Int, y: Int) {
        for (x in cur.indices) {
            val a = if (x >= bpp) cur[x - bpp].toInt() and BYTE_MASK else 0
            val b = prev[x].toInt() and BYTE_MASK
            val c = if (x >= bpp) prev[x - bpp].toInt() and BYTE_MASK else 0
            val encoded = cur[x].toInt() and BYTE_MASK
            val value = when (filterType) {
                FILTER_NONE -> encoded
                FILTER_SUB -> encoded + a
                FILTER_UP -> encoded + b
                FILTER_AVERAGE -> encoded + ((a + b) ushr 1)
                FILTER_PAETH -> encoded + paeth(a, b, c)
                else -> throw PngDecodeException(
                    "PNG 第 $y 行过滤器类型 $filterType 非法（仅支持 0..4）",
                )
            }
            cur[x] = (value and BYTE_MASK).toByte()
        }
    }

    /** tRNS 颜色键（色型 0 灰度键；色型 2 RGB 键；与原色深样本值比较，-1 = 无键）。 */
    private class TrnsKey(val gray: Int, val red: Int, val green: Int, val blue: Int)

    /**
     * 一趟扫描线 → 目标像素的落位器（原 writePassRow 的同一口径，拆成按色型分派的小函数）。
     *
     * 位深口径：1/2/4 位灰度按 255 / (2^位深 - 1) 倍数拉伸到 8 位（0/85/170·17… 全幅）；
     * 16 位样本每个通道取高字节落 8 位；tRNS 键与原位深样本值比较；调色板索引不缩放。
     */
    private class RowSink(
        private val h: Header,
        private val pixels: IntArray,
        private val palette: IntArray,
        private val paletteAlpha: IntArray,
        private val paletteCount: Int,
        private val key: TrnsKey,
    ) {
        fun writeRow(row: ByteArray, pass: PassSpec, y: Int) {
            when (h.colorType) {
                COLOR_GRAY -> writeGray(row, pass, y)
                COLOR_RGB -> writeRgb(row, pass, y)
                COLOR_PALETTE -> writePalette(row, pass, y)
                COLOR_GRAY_ALPHA -> writeGrayAlpha(row, pass, y)
                else -> writeRgba(row, pass, y)
            }
        }

        private fun put(pass: PassSpec, y: Int, i: Int, argb: Int) {
            pixels[y * h.width + pass.x0 + i * pass.dx] = argb
        }

        private fun readU16(row: ByteArray, at: Int): Int =
            ((row[at].toInt() and BYTE_MASK) shl BITS_PER_BYTE) or (row[at + 1].toInt() and BYTE_MASK)

        private fun writeGray(row: ByteArray, pass: PassSpec, y: Int) {
            val depth = h.bitDepth
            val maxVal = (1 shl depth) - 1
            for (i in 0 until pass.width) {
                val native: Int
                val g8: Int
                when (depth) {
                    DEPTH_16 -> {
                        val o = i * BYTES_PER_SHORT
                        native = readU16(row, o)
                        g8 = row[o].toInt() and BYTE_MASK
                    }
                    DEPTH_8 -> {
                        native = row[i].toInt() and BYTE_MASK
                        g8 = native
                    }
                    else -> {
                        native = lowDepthSample(row, i, depth, maxVal)
                        g8 = native * (FULL_BYTE / maxVal)
                    }
                }
                val rgb = (g8 shl SHIFT_RED) or (g8 shl BITS_PER_BYTE) or g8
                val alpha = if (native == key.gray) 0 else OPAQUE_ALPHA
                put(pass, y, i, alpha or rgb)
            }
        }

        private fun writeRgb(row: ByteArray, pass: PassSpec, y: Int) {
            val depth = h.bitDepth
            val sampleBytes = depth / BITS_PER_BYTE
            for (i in 0 until pass.width) {
                val o = i * h.channels * sampleBytes
                val r8 = row[o].toInt() and BYTE_MASK
                val g8 = row[o + sampleBytes].toInt() and BYTE_MASK
                val b8 = row[o + sampleBytes * 2].toInt() and BYTE_MASK
                val r = if (depth == DEPTH_16) readU16(row, o) else r8
                val g = if (depth == DEPTH_16) readU16(row, o + sampleBytes) else g8
                val b = if (depth == DEPTH_16) readU16(row, o + sampleBytes * 2) else b8
                val rgb = (r8 shl SHIFT_RED) or (g8 shl BITS_PER_BYTE) or b8
                val keyed = r == key.red && g == key.green && b == key.blue
                put(pass, y, i, (if (keyed) 0 else OPAQUE_ALPHA) or rgb)
            }
        }

        private fun writePalette(row: ByteArray, pass: PassSpec, y: Int) {
            val depth = h.bitDepth
            val maxVal = (1 shl depth) - 1
            for (i in 0 until pass.width) {
                val idx = if (depth == DEPTH_8) {
                    row[i].toInt() and BYTE_MASK
                } else {
                    lowDepthSample(row, i, depth, maxVal)
                }
                if (idx >= paletteCount) {
                    val col = pass.x0 + i * pass.dx
                    throw PngDecodeException(
                        "PNG 调色板索引 $idx 越界（PLTE 只有 $paletteCount 项，行 $y 列 $col）",
                    )
                }
                put(pass, y, i, (paletteAlpha[idx] shl SHIFT_ALPHA) or (palette[idx] and RGB_MASK))
            }
        }

        private fun writeGrayAlpha(row: ByteArray, pass: PassSpec, y: Int) {
            val sampleBytes = h.bitDepth / BITS_PER_BYTE
            val step = sampleBytes * 2
            for (i in 0 until pass.width) {
                val o = i * step
                // 16 位采样两字节大端：灰度高字节在 o、alpha 高字节在 o + sampleBytes。
                val g8 = row[o].toInt() and BYTE_MASK
                val a8 = row[o + sampleBytes].toInt() and BYTE_MASK
                put(
                    pass, y, i,
                    (a8 shl SHIFT_ALPHA) or (g8 shl SHIFT_RED) or (g8 shl BITS_PER_BYTE) or g8,
                )
            }
        }

        private fun writeRgba(row: ByteArray, pass: PassSpec, y: Int) {
            val sampleBytes = h.bitDepth / BITS_PER_BYTE
            val step = h.channels * sampleBytes
            for (i in 0 until pass.width) {
                val o = i * step
                val r8 = row[o].toInt() and BYTE_MASK
                val g8 = row[o + sampleBytes].toInt() and BYTE_MASK
                val b8 = row[o + sampleBytes * 2].toInt() and BYTE_MASK
                val a8 = row[o + sampleBytes * RGBA_ALPHA_INDEX].toInt() and BYTE_MASK
                put(
                    pass, y, i,
                    (a8 shl SHIFT_ALPHA) or (r8 shl SHIFT_RED) or (g8 shl BITS_PER_BYTE) or b8,
                )
            }
        }

        /** 1/2/4 位深字节内 MSB-first 打包取样（行末补零位在样本之后，不影响取样）。 */
        private fun lowDepthSample(row: ByteArray, i: Int, depth: Int, mask: Int): Int {
            val bit = i * depth
            val shift = BITS_PER_BYTE - depth - (bit % BITS_PER_BYTE)
            return ((row[bit / BITS_PER_BYTE].toInt() and BYTE_MASK) ushr shift) and mask
        }
    }

    /**
     * zlib 解压 IDAT 载荷到**恰好** [expected] 字节。
     *
     * 多块 IDAT 在调用前已按规范首尾拼接（PNG 规定 zlib 流跨块连续）。
     * 解压不足（流截断 / 需要字典）→ [PngDecodeException]；多余字节忽略（GDI+ 同样容忍）。
     */
    private fun inflate(zlib: ByteArray, expected: Int, compression: CompressionPort): ByteArray =
        try {
            compression.zlibInflateExact(zlib, expected)
        } catch (e: PortIoException) {
            // 端口已复刻旧 Inflater 的三类失败文案（DataFormat / 停滞 / 不足），这里只换异常类型。
            throw PngDecodeException(e.message ?: "PNG IDAT 解压失败", e)
        }

    /** PNG 规范的 Paeth 预测器（过滤器 4）。 */
    private fun paeth(a: Int, b: Int, c: Int): Int {
        val p = a + b - c
        val pa = kotlin.math.abs(p - a)
        val pb = kotlin.math.abs(p - b)
        val pc = kotlin.math.abs(p - c)
        return if (pa <= pb && pa <= pc) a else if (pb <= pc) b else c
    }

    /** 大端 32 位；长度字段为负即非法（调用方判）。 */
    private fun readInt(bytes: ByteArray, at: Int): Int =
        ((bytes[at].toInt() and 0xFF) shl 24) or
            ((bytes[at + 1].toInt() and 0xFF) shl 16) or
            ((bytes[at + 2].toInt() and 0xFF) shl 8) or
            (bytes[at + 3].toInt() and 0xFF)

    /** 大端 16 位样本（tRNS 颜色键用）。 */
    private fun readU16(bytes: ByteArray, at: Int): Int =
        ((bytes[at].toInt() and BYTE_MASK) shl BITS_PER_BYTE) or (bytes[at + 1].toInt() and BYTE_MASK)
}

/**
 * 无损降级档的**压缩载荷载体**：一份 PNG 字节，同时充当「解回像素」的延迟闭包。
 *
 * [com.kotera.port.core.host.GraphicsBuffer.demotePixelsToPng] 把画过的合成缓冲压成 PNG 后，
 * 把字节藏在 `pendingPixels` 闭包里；core 侧 [com.kotera.port.core.host.GraphicsBuffer.pixels]
 * 是有状态读：一旦有人读，就把 PNG 解回 `IntArray(w*h)` 并发布新的一代 Surface（透明晋升）。
 * 渲染侧本该是纯消费者，却借这个读口取图 ⇒ 每遇一次位图缓存 miss 就把刚压下去的 1.44 MiB
 * 重新钉回 Dalvik 堆（2026-11-08 玩家 0.2.43「查看其他人的位置」OOM 的根因）。
 *
 * 修法 = 让渲染侧拿到**字节本身**、由平台侧直接解成 native 位图，全程不碰 `pixels`。
 * 于是 `pendingPixels` 的载体必须同时可被查询 `bytes`；匿名 lambda 做不到这一点。
 *
 * 放在 `core.image` 而不是 `core.host`：[com.kotera.port.core.host.GraphicsBuffer] 的实例字段
 * 会被 L3 `StateHash` 按字段名反射混入 aux:gfx 簇，加字段就要重落链常量；本载体不新增字段，
 * 只顶替原 lambda 在 `pendingPixels` 槽里的位置，且 `core.image` 不在 StateHash 的包白名单里
 * （按 opaque 只混类名），既不会把 PNG 字节灌进链，也不会让链值随对象布局漂移。
 *
 * 解码失败一律折成 null：调用方 `pixels` 的延迟解码路径本就 `catch (t: Throwable)` 并按
 * 「读不出这张图」退化成同尺寸全透明，口径逐字一致。
 */
class DemotedPngPixels(val bytes: ByteArray) : () -> IntArray? {
    override fun invoke(): IntArray? = try {
        PngDecoder.decode(bytes).pixels
    } catch (t: Throwable) {
        null
    }
}
