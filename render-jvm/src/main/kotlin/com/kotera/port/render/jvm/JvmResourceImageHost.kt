package com.kotera.port.render.jvm

import com.kotera.port.core.host.ImageDecoderHost
import com.kotera.port.core.host.ResourceFileHost
import com.kotera.port.core.image.PngImage
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO

/** 裁图矩形：`(x, y)` 起点与 `w × h` 目标尺寸（允许越界，越界部分补透明）。 */
internal data class RegionRect(val x: Int, val y: Int, val w: Int, val h: Int)

/**
 * 桌面侧图片解码的唯一实现：ImageIO（SPI 含 TwelveMonkeys WebP，见 `:render-jvm` 依赖）。
 *
 * 只做「字节/文件 → 尺寸 or ARGB 像素」，不掺 CSV 语义；[JvmResourceFileHost] 与
 * [JvmImageDecoderHost] 共用这一份，避免两处各写一套 ImageIO 差异（有损 WebP 与索引 PNG
 * 由同一个 reader 解通）。
 */
internal object JvmImageDecode {

    fun size(bytes: ByteArray): IntArray? = runCatching {
        ImageIO.createImageInputStream(ByteArrayInputStream(bytes)).use { input ->
            readSize(input)
        }
    }.getOrNull()

    fun size(path: Path): IntArray? = runCatching {
        if (!Files.isRegularFile(path)) return null
        ImageIO.createImageInputStream(path.toFile()).use { input ->
            readSize(input)
        }
    }.getOrNull()

    private fun readSize(input: javax.imageio.stream.ImageInputStream?): IntArray? =
        input?.let { stream ->
            val readers = ImageIO.getImageReaders(stream)
            if (!readers.hasNext()) {
                null
            } else {
                val reader = readers.next()
                try {
                    reader.input = stream
                    intArrayOf(reader.getWidth(0), reader.getHeight(0))
                } finally {
                    reader.dispose()
                }
            }
        }

    /** 字节 → 整图（ARGB `TYPE_INT_ARGB` 口径以 [toPng] 的 `getRGB` 为准）。 */
    fun decodeBuffered(bytes: ByteArray): BufferedImage? = runCatching {
        ImageIO.read(ByteArrayInputStream(bytes))
    }.getOrNull()

    /** 文件 → 整图；`decodeRegion` 直接走文件流，避免先把整份压缩字节拷进堆。 */
    fun decodeFileBuffered(path: Path): BufferedImage? = runCatching {
        if (!Files.isRegularFile(path)) return null
        ImageIO.read(path.toFile())
    }.getOrNull()

    /** BufferedImage → 非预乘 ARGB 像素（与原版 `GetPixel`/桌面既有 `ImageIO` 路径同口径）。 */
    fun toPng(img: BufferedImage): PngImage? {
        val w = img.width
        val h = img.height
        if (w <= 0 || h <= 0) return null
        val pixels = IntArray(w * h)
        img.getRGB(0, 0, w, h, pixels, 0, w)
        return PngImage(w, h, pixels)
    }

    /**
     * 从整图按 `(x, y, w, h)` 裁出 ARGB：越界补透明、多出的行列丢弃（契约见
     * [ResourceFileHost.decodeRegion]）。
     *
     * 直接 `BufferedImage.getRGB(x, y, rw, rh, out, offset, w)` 写进目标数组，**不再**像
     * 旧实现那样先分配一整张 `sw × sh` 的 `all` 数组再二次拷——大 sheet（6962×6189 约
     * 164 MiB）每次区域取样都会多占一份整图 ARGB 堆，是桌面 `decodeRegion` 的峰值来源。
     *
     * 本方法保持「无缓存直算」口径，是 [RegionSheetCache] 命中路径的对照 oracle（单测逐像素对拍）；
     * 生产路径走 [RegionSheetCache]。坐标/和用 Long 运算避免极端入参溢出。
     */
    fun crop(img: BufferedImage, x: Int, y: Int, w: Int, h: Int): PngImage? {
        if (w <= 0 || h <= 0) return null
        val sw = img.width
        val sh = img.height
        val out = IntArray(w * h)
        val sx0 = maxOf(0L, x.toLong())
        val sy0 = maxOf(0L, y.toLong())
        val sx1 = minOf(sw.toLong(), x.toLong() + w.toLong())
        val sy1 = minOf(sh.toLong(), y.toLong() + h.toLong())
        if (sx0 < sx1 && sy0 < sy1) {
            val dstOffset = ((sy0 - y.toLong()) * w.toLong() + (sx0 - x.toLong())).toInt()
            img.getRGB(
                sx0.toInt(),
                sy0.toInt(),
                (sx1 - sx0).toInt(),
                (sy1 - sy0).toInt(),
                out,
                dstOffset,
                w,
            )
        }
        return PngImage(w, h, out)
    }

    /**
     * 从整幅 `sw × sh` 像素里裁 `(x, y, w, h)`：返回新数组，尺寸恒为 `w × h`；
     * 源矩形越界部分补透明（值 0），多出的行列丢弃。坐标/和用 Long 运算避免极端入参溢出。
     */
    internal fun cropRegion(all: IntArray, sw: Int, sh: Int, rect: RegionRect): IntArray {
        val w = rect.w
        val h = rect.h
        if (w <= 0 || h <= 0) return IntArray(0)
        val x = rect.x.toLong()
        val y = rect.y.toLong()
        val out = IntArray(w * h)
        val sx0 = maxOf(0L, x)
        val sy0 = maxOf(0L, y)
        val sx1 = minOf(sw.toLong(), x + w.toLong())
        val sy1 = minOf(sh.toLong(), y + h.toLong())
        if (sx0 < sx1 && sy0 < sy1) {
            val rows = (sy1 - sy0).toInt()
            val cols = (sx1 - sx0).toInt()
            val dstOffset = ((sy0 - y) * w.toLong() + (sx0 - x)).toInt()
            for (row in 0 until rows) {
                val srcOffset = ((sy0 + row) * sw.toLong() + sx0).toInt()
                System.arraycopy(all, srcOffset, out, dstOffset + row * w, cols)
            }
        }
        return out
    }

    fun decode(bytes: ByteArray): PngImage? =
        decodeBuffered(bytes)?.let(::toPng)

    /** 字节 → 区域（不常驻缓存：`GCREATEFROMFILE` 的路；保留旧行为供 [JvmImageDecoderHost] 用）。 */
    fun decodeRegion(bytes: ByteArray, x: Int, y: Int, w: Int, h: Int): PngImage? =
        if (w <= 0 || h <= 0) null else decodeBuffered(bytes)?.let { crop(it, x, y, w, h) }
}

/** 桌面解码 sheet 缓存的计数（仅诊断/单测用；不参与渲染语义）。 */
internal data class SheetCacheStats(
    val hits: Long,
    val misses: Long,
    val evictions: Long,
    val cachedBytes: Long,
    val cachedEntries: Int,
)

/**
 * 桌面 `ResourceFileHost.decodeRegion` 的旧版**有界**整图 LRU 缓存（S7 口径保留为常量来源；
 * 生产路径已并入 [RegionSheetCache] 的 L2 整表缓存，默认预算同 [DEFAULT_BUDGET_BYTES]）。
 */
internal class ImageSheetCache(private val maxBytes: Long) {

    private data class Entry(val image: BufferedImage, val bytes: Long)

    private val lru = LinkedHashMap<Path, Entry>(INITIAL_CAPACITY, LOAD_FACTOR, true)
    private var bytes = 0L
    private var hits = 0L
    private var misses = 0L
    private var evictions = 0L

    fun get(path: Path): BufferedImage? {
        val e = lru[path]
        if (e != null) {
            hits += 1
            return e.image
        }
        misses += 1
        return null
    }

    fun put(path: Path, image: BufferedImage) {
        val weight = image.width.toLong() * image.height * BYTES_PER_PIXEL
        if (weight <= 0L || weight > maxBytes) return
        lru.remove(path)?.let { bytes -= it.bytes }
        lru[path] = Entry(image, weight)
        bytes += weight
        val it = lru.entries.iterator()
        while (bytes > maxBytes && it.hasNext()) {
            val eldest = it.next()
            it.remove()
            bytes -= eldest.value.bytes
            evictions += 1
        }
    }

    fun clear() {
        lru.clear()
        bytes = 0L
    }

    fun stats(): SheetCacheStats = SheetCacheStats(hits, misses, evictions, bytes, lru.size)

    companion object {
        private const val INITIAL_CAPACITY = 16
        private const val LOAD_FACTOR = 0.75f
        private const val BYTES_PER_PIXEL = 4L

        /** 桌面默认预算：128 MiB（4 GiB 桌面堆下可控；超大 sheet 不缓存只直解）。 */
        const val DEFAULT_BUDGET_BYTES: Long = 128L * 1024L * 1024L
    }
}

/**
 * 桌面侧的 CSV 资源宿主：把 `<game>/resources` 下的 csv 与图片接到 core 的 `ResourceContents`。
 *
 * 原住 `:tools:vmdbg`，S6-E 下沉到 `:render-jvm`：`:desktop` 与 `:tools:vmdbg` 的桌面装配都要
 * 同一份表（不装表时 `SPRITECREATED` 恒 0、立绘/背景全空），且两边都要 WebP 解码能力。
 * 口径与迁移前逐项一致：路径相对 `resources/`、`/` 分隔，只读不写游戏根。
 *
 * @param gameRoot 游戏根（锁文件与相对路径的锚点）
 * @param resourcesRoot 生效资源根；缺省 `<gameRoot>/resources`，素材分仓布局由
 *   [GameResourceRoot.resolve] 解析后传入（空镜像根会让 sprite 表恒空）
 */
class JvmResourceFileHost(
    gameRoot: Path,
    private val resourcesRoot: Path = gameRoot.resolve(RESOURCES_DIR),
    cacheBudgetBytes: Long = ImageSheetCache.DEFAULT_BUDGET_BYTES,
    regionCacheEnabled: Boolean = defaultRegionCacheEnabled(),
) : ResourceFileHost {

    /**
     * 唯一解码缓存（S7 整表缓存与 decache 的 L1/L2/负缓存/代次合流口径）：
     * L1 区域结果 64 MiB；L2 整表 LRU 预算 = [cacheBudgetBytes]、下限 0（host 口径下小表也入
     * L2，保留 S7 的「同路径一次整图解码」行为）；上限 = [cacheBudgetBytes]，超限整表只留 L1。
     */
    private val regionCache = RegionSheetCache(
        sheetMinBytes = 0L,
        sheetMaxBytes = cacheBudgetBytes,
        sheetBudgetBytes = cacheBudgetBytes,
        enabled = regionCacheEnabled,
    )

    override fun listCsvFiles(): List<String> {
        if (!Files.isDirectory(resourcesRoot)) return emptyList()
        Files.walk(resourcesRoot).use { stream ->
            return stream
                .filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".csv", ignoreCase = true) }
                .map { resourcesRoot.relativize(it).toString().replace('\\', '/') }
                .toList()
        }
    }

    override fun readBytes(path: String): ByteArray? =
        runCatching { Files.readAllBytes(resourcesRoot.resolve(path)) }.getOrNull()

    override fun imageSize(path: String, bytes: ByteArray?): IntArray? =
        if (bytes != null) JvmImageDecode.size(bytes) else JvmImageDecode.size(resourcesRoot.resolve(path))

    override fun decode(path: String, bytes: ByteArray): PngImage? {
        val file = resourcesRoot.resolve(path)
        return regionCache.decodeWhole(path, RegionSheetCache.generationOf(file)) { bytes }
    }

    override fun decodeRegion(path: String, x: Int, y: Int, w: Int, h: Int): PngImage? {
        return if (w <= 0 || h <= 0) {
            null
        } else {
            val file = resourcesRoot.resolve(path)
            val generation = RegionSheetCache.generationOf(file)
            if (generation == null) {
                null
            } else {
                regionCache.decodeRegion(
                    RegionSheetCache.RegionRequest(path, generation, RegionRect(x, y, w, h)),
                ) {
                    runCatching { Files.readAllBytes(file) }.getOrNull()
                }
            }
        }
    }

    /** 区域解码实际工作次数（命中不计；对齐 Android regionDecodeCount 口径）。 */
    val regionDecodeCount: Long get() = regionCache.regionDecodeCount

    /** 区域解码/裁剪工作累计耗时（纳秒）。 */
    val regionDecodeNanos: Long get() = regionCache.regionDecodeNanos

    /** 实际整图 ImageIO 解码次数（L2 表接管后不同子矩形只解一次）。 */
    val regionFullDecodeCount: Long get() = regionCache.fullDecodeCount

    val regionCacheHits: Long get() = regionCache.hitCount
    val regionCacheRequests: Long get() = regionCache.requestCount
    val regionCacheHitRate: Double get() = regionCache.hitRate

    fun resetRegionDecodeStats() = regionCache.resetStats()

    /** 显式失效解码缓存；[path] 为 null 时清空全部。内容换代也能由 size+mtime 自动失效。 */
    fun invalidateDecodeCache(path: String? = null) {
        if (path == null) regionCache.invalidateAll() else regionCache.invalidate(path)
    }

    /** 仅诊断/单测：缓存命中、逐出与当前常驻字节（S7 测试口径映射到统一缓存）。 */
    internal fun sheetCacheStats(): SheetCacheStats =
        SheetCacheStats(
            hits = regionCache.hitCount,
            misses = regionCache.fullDecodeCount,
            evictions = regionCache.sheetEvictionCount,
            cachedBytes = regionCache.sheetCacheBytes,
            cachedEntries = regionCache.sheetEntryCount,
        )

    /** 仅单测：清空缓存（验证冷/热路径）。 */
    internal fun clearSheetCache() = regionCache.invalidateAll()

    private companion object {
        const val RESOURCES_DIR = "resources"

        /** 总开关：系统属性 `kotera.regionCache` 或环境变量 `KOTERA_REGION_CACHE` 为 0/false 时关闭。 */
        fun defaultRegionCacheEnabled(): Boolean {
            val raw = System.getProperty("kotera.regionCache")
                ?: System.getenv("KOTERA_REGION_CACHE")
                ?: return true
            return raw != "0" && !raw.equals("false", ignoreCase = true)
        }
    }
}

/**
 * 桌面侧 `GCREATEFROMFILE` / `GLOAD` 的宿主解码通道（[ImageDecoderHost]）。
 *
 * 不装时 core 只跑纯 Kotlin 的 PngDecoder/WebpDecoder：有损 WebP（语料 1893 个）与
 * 索引 PNG（ImageMagick 缺省产物等）解不出，`GCREATEFROMFILE` 按原版空 catch 折成 0。
 * 桌面装配在 [ScreenAssembly] 注入本实现后，与 Android `BitmapImageDecoder` 同口径。
 */
class JvmImageDecoderHost : ImageDecoderHost {

    override fun decode(path: String, bytes: ByteArray): PngImage? = JvmImageDecode.decode(bytes)

    override fun probe(path: String, bytes: ByteArray): IntArray? = JvmImageDecode.size(bytes)
}
