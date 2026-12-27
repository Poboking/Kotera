package com.kotera.port.render.jvm

import com.kotera.port.core.image.PngImage
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.LinkedHashMap
import java.util.concurrent.atomic.AtomicLong

/** 负缓存/拒收集合的条数上限：超出按插入顺序丢最旧。 */
private const val MAX_NEGATIVE_ENTRIES = 1024

/**
 * 桌面侧整图/区域解码缓存（对应 Android `ResourceCsvHost.kt:135-209` 的 regionCache +
 * wholeSheets + 负缓存语义，桌面独立实现）。
 *
 * 背景：桌面没有 Android 的 `BitmapRegionDecoder`，[JvmImageDecode.decodeRegion] 每次都要
 * `ImageIO.read` 整张图 + 全幅 `getRGB` 后再裁；CSV 拼图一屏 20+ 层引用同一张表就是 20+ 次
 * 全解。本缓存做两件事：
 * 1. **L1 区域结果 LRU**（默认 64 MiB）：同一 `(path, gen, x, y, w, h)` 二次请求不再解码；
 * 2. **L2 整表 LRU**（默认 192 MiB）：仅对整张 ARGB 像素落在 `[128 MiB, 192 MiB]` 的大表
 *    缓存在整幅像素，之后不同子矩形只做行拷贝（同 Android wholeSheets 的接管门槛）；
 *    低于 128 MiB 的表不驻留整幅，避免与 `JvmImageFrames.FileFrameCache` 双份常驻；
 *    高于 192 MiB 的单张放弃整表缓存（宁慢不 OOM），只留 L1 区域结果。
 *
 * ## 不变量
 * - 键都带 [Generation]（文件 size + mtime）；同一路径换代时清掉该路径旧代次的所有条目，
 *   不靠碰撞自然淘汰。
 * - 交给调用方的像素数组永远是新的副本：L1 命中 `copyOf()`，L2 命中按行拷到新数组；
 *   缓存内数组从不外泄，调用方改写自己的数组不会污染缓存。
 * - 临界区只包查/放/裁/清理，整图解码在锁外；并发同 key miss 允许各解一次（同 Android
 *   「锁外解码」口径）。所有统计用 [AtomicLong]，读写线程可见。
 * - 解码失败按 `(path, gen)` 进负缓存，同代次后续请求直接 null；换 generation 自动清掉。
 */
internal class RegionSheetCache(
    private val regionBudgetBytes: Long = REGION_CACHE_BYTES,
    private val sheetMinBytes: Long = WHOLE_SHEET_MIN_BYTES,
    private val sheetMaxBytes: Long = WHOLE_SHEET_SINGLE_MAX_BYTES,
    private val sheetBudgetBytes: Long = WHOLE_SHEET_CACHE_BYTES,
    private val enabled: Boolean = true,
    private val decodeFull: (ByteArray) -> PngImage? = { JvmImageDecode.decode(it) },
) {

    /** 文件代次：大小 + 修改时间毫秒（两者任一变化即换代）。 */
    data class Generation(val sizeBytes: Long, val modifiedMillis: Long)

    data class SheetKey(val path: String, val generation: Generation)

    data class RegionKey(val path: String, val generation: Generation, val rect: RegionRect)

    /** 一次区域请求的完整键（不含读字节回调）。 */
    data class RegionRequest(val path: String, val generation: Generation, val rect: RegionRect)

    private sealed interface SheetLookup {
        object Miss : SheetLookup

        object Negative : SheetLookup

        class Hit(val sheet: PngImage) : SheetLookup
    }

    private val lock = Any()

    /** L1：区域结果（像素数组）LRU，权重 = 像素数 × 4。 */
    private val regions = WeightedLru<RegionKey, IntArray>(
        regionBudgetBytes,
        { it.size.toLong() * BYTES_PER_PIXEL },
    )

    /** L2：大表整幅像素 LRU，权重 = 像素数 × 4。 */
    private val sheets = WeightedLru<SheetKey, PngImage>(
        sheetBudgetBytes,
        { it.pixels.size.toLong() * BYTES_PER_PIXEL },
        onEvict = { sheetEvictions.incrementAndGet() },
    )

    /** > sheetMaxBytes 的表：放弃 L2（仍有 L1），按代次清理。 */
    private val refusedSheets = LinkedHashSet<SheetKey>()

    /** 整图解码失败的负缓存（按 SheetKey，换 generation 清）。 */
    private val failedSheets = LinkedHashSet<SheetKey>()

    /** 每个路径最近见过的代次；换代时据此清理旧键。 */
    private val knownGeneration = HashMap<String, Generation>()

    private val requests = AtomicLong()
    private val hits = AtomicLong()
    private val decodeWorkCount = AtomicLong()
    private val decodeWorkNanos = AtomicLong()
    private val sheetDecodeCount = AtomicLong()
    private val negativeHits = AtomicLong()
    private val sheetEvictions = AtomicLong()

    /** 区域请求总数（含命中/未命中）。 */
    val requestCount: Long get() = requests.get()

    /** L1 + L2 命中次数。 */
    val hitCount: Long get() = hits.get()

    /** 命中率（0.0..1.0）；无请求时为 0。 */
    val hitRate: Double
        get() {
            val total = requests.get()
            return if (total == 0L) 0.0 else hits.get().toDouble() / total
        }

    /** 走了解码/裁剪工作的区域次数（命中不计；对齐 Android regionDecodeCount 口径）。 */
    val regionDecodeCount: Long get() = decodeWorkCount.get()

    /** 解码/裁剪工作累计耗时（纳秒）。 */
    val regionDecodeNanos: Long get() = decodeWorkNanos.get()

    /** 实际发生的整图 `ImageIO.read` 解码次数（L2 接管后不同区域只解一次）。 */
    val fullDecodeCount: Long get() = sheetDecodeCount.get()

    /** L2 整表 LRU 因预算逐出的次数（换代/显式失效不计）。 */
    val sheetEvictionCount: Long get() = sheetEvictions.get()

    /** 负缓存命中次数。 */
    val negativeHitCount: Long get() = negativeHits.get()

    val regionCacheBytes: Long get() = synchronized(lock) { regions.usedBytes }
    val sheetCacheBytes: Long get() = synchronized(lock) { sheets.usedBytes }
    val regionEntryCount: Int get() = synchronized(lock) { regions.size }
    val sheetEntryCount: Int get() = synchronized(lock) { sheets.size }
    val failedSheetCount: Int get() = synchronized(lock) { failedSheets.size }
    val refusedSheetCount: Int get() = synchronized(lock) { refusedSheets.size }

    fun resetStats() {
        requests.set(0)
        hits.set(0)
        decodeWorkCount.set(0)
        decodeWorkNanos.set(0)
        sheetDecodeCount.set(0)
        negativeHits.set(0)
    }

    /**
     * 解 [request] 指定的子矩形，返回尺寸恒为 `w × h` 的 [PngImage]（越界补透明、多出行列丢弃）。
     *
     * @param request 逻辑路径 + 文件代次 + 矩形（代次由宿主用 [generationOf] 读取）
     * @param readBytes 锁外读文件；返回 null（文件消失/读失败）时直接 null，不写负缓存
     */
    fun decodeRegion(request: RegionRequest, readBytes: () -> ByteArray?): PngImage? {
        val rect = request.rect
        return when {
            rect.w <= 0 || rect.h <= 0 -> null
            enabled -> decodeCached(request, readBytes)
            else -> runCatching { readBytes() }.getOrNull()?.let {
                JvmImageDecode.decodeRegion(it, rect.x, rect.y, rect.w, rect.h)
            }
        }
    }

    /**
     * 整图解码并尽量写入 L2 整表缓存（供宿主 `decode(path, bytes)` 与区域解码共用同一缓存）。
     *
     * [generation] 为 null（文件不在/读不到属性）时仍解码返回，只是不入表。
     */
    fun decodeWhole(path: String, generation: Generation?, bytes: () -> ByteArray?): PngImage? {
        if (!enabled) return bytes()?.let { JvmImageDecode.decode(it) }
        val started = System.nanoTime()
        val data = runCatching { bytes() }.getOrNull()
        val decoded = if (data != null) runCatching { decodeFull(data) }.getOrNull() else null
        decodeWorkCount.incrementAndGet()
        decodeWorkNanos.addAndGet(System.nanoTime() - started)
        sheetDecodeCount.incrementAndGet()
        if (decoded != null && generation != null) {
            val sheetKey = SheetKey(path, generation)
            val pixelBytes = decoded.pixels.size.toLong() * BYTES_PER_PIXEL
            synchronized(lock) {
                retireStaleLocked(path, generation)
                when {
                    pixelBytes in sheetMinBytes..sheetMaxBytes -> sheets.put(sheetKey, decoded)
                    pixelBytes > sheetMaxBytes -> addBounded(refusedSheets, sheetKey)
                }
            }
        }
        return decoded
    }

    private fun decodeCached(request: RegionRequest, readBytes: () -> ByteArray?): PngImage? {
        requests.incrementAndGet()
        val regionKey = RegionKey(request.path, request.generation, request.rect)

        // 1) L1 命中：返回副本，调用方可任意改写。
        val cachedRegion = synchronized(lock) {
            retireStaleLocked(request.path, request.generation)
            regions.get(regionKey)
        }
        if (cachedRegion != null) {
            hits.incrementAndGet()
            return PngImage(request.rect.w, request.rect.h, cachedRegion.copyOf())
        }
        return when (val lookup = lookupSheet(request)) {
            SheetLookup.Negative -> {
                negativeHits.incrementAndGet()
                null
            }
            is SheetLookup.Hit -> cropCachedSheet(request, regionKey, lookup.sheet)
            SheetLookup.Miss -> decodeFresh(request, regionKey, readBytes)
        }
    }

    private fun lookupSheet(request: RegionRequest): SheetLookup {
        val sheetKey = SheetKey(request.path, request.generation)
        return synchronized(lock) {
            when {
                failedSheets.contains(sheetKey) -> SheetLookup.Negative
                else -> sheets.get(sheetKey)?.let { SheetLookup.Hit(it) } ?: SheetLookup.Miss
            }
        }
    }

    private fun cropCachedSheet(request: RegionRequest, regionKey: RegionKey, sheet: PngImage): PngImage {
        val rect = request.rect
        val out = JvmImageDecode.cropRegion(sheet.pixels, sheet.width, sheet.height, rect)
        synchronized(lock) {
            if (knownGeneration[request.path] == request.generation) {
                regions.put(regionKey, out.copyOf())
            }
        }
        hits.incrementAndGet()
        return PngImage(rect.w, rect.h, out)
    }

    private fun decodeFresh(
        request: RegionRequest,
        regionKey: RegionKey,
        readBytes: () -> ByteArray?,
    ): PngImage? {
        val started = System.nanoTime()
        val bytes = runCatching { readBytes() }.getOrNull()
        val result = if (bytes != null) decodeFreshBytes(request, regionKey, bytes) else null
        decodeWorkCount.incrementAndGet()
        decodeWorkNanos.addAndGet(System.nanoTime() - started)
        return result
    }

    private fun decodeFreshBytes(request: RegionRequest, regionKey: RegionKey, bytes: ByteArray): PngImage? {
        val decoded = runCatching { decodeFull(bytes) }.getOrNull()
        sheetDecodeCount.incrementAndGet()
        if (decoded == null) {
            val failedKey = SheetKey(request.path, request.generation)
            synchronized(lock) {
                if (knownGeneration[request.path] == request.generation) {
                    addBounded(failedSheets, failedKey)
                }
            }
            return null
        }
        val rect = request.rect
        val out = JvmImageDecode.cropRegion(decoded.pixels, decoded.width, decoded.height, rect)
        val sheetKey = SheetKey(request.path, request.generation)
        val pixelBytes = decoded.pixels.size.toLong() * BYTES_PER_PIXEL
        synchronized(lock) {
            // 解码期间可能已有别的线程换代：只在代次仍是当前代时入表。
            if (knownGeneration[request.path] == request.generation) {
                when {
                    pixelBytes in sheetMinBytes..sheetMaxBytes -> sheets.put(sheetKey, decoded)
                    pixelBytes > sheetMaxBytes -> addBounded(refusedSheets, sheetKey)
                }
                regions.put(regionKey, out.copyOf())
            }
        }
        return PngImage(rect.w, rect.h, out)
    }

    /** 显式失效某路径的全部代次条目（供 `JvmImageFrames.invalidate` 等上层同点触发）。 */
    fun invalidate(path: String) {
        synchronized(lock) {
            knownGeneration.remove(path)
            regions.removeWhere { it.path == path }
            sheets.removeWhere { it.path == path }
            refusedSheets.removeAll { it.path == path }
            failedSheets.removeAll { it.path == path }
        }
    }

    /** 清空全部缓存与代次记录。 */
    fun invalidateAll() {
        synchronized(lock) {
            knownGeneration.clear()
            regions.clear()
            sheets.clear()
            refusedSheets.clear()
            failedSheets.clear()
        }
    }

    /** 换代清理：同一路径上次代次 != 本次代次时删掉旧代次的所有键与负缓存。 */
    private fun retireStaleLocked(path: String, generation: Generation) {
        val previous = knownGeneration.put(path, generation)
        if (previous == generation) return
        regions.removeWhere { it.path == path && it.generation != generation }
        sheets.removeWhere { it.path == path && it.generation != generation }
        refusedSheets.removeAll { it.path == path && it.generation != generation }
        failedSheets.removeAll { it.path == path && it.generation != generation }
    }

    companion object {
        /** 区域结果缓存预算：64 MiB（对齐 Android `REGION_CACHE_BYTES`）。 */
        const val REGION_CACHE_BYTES = 64L shl 20

        /** 整表 L2 接管下限：128 MiB（对齐 Android `REGION_WHOLE_SHEET_MIN_BYTES`）。 */
        const val WHOLE_SHEET_MIN_BYTES = 128L shl 20

        /** 整表单张上限：192 MiB，超过只留 L1（对齐 Android `WHOLE_SHEET_SINGLE_MAX_BYTES`）。 */
        const val WHOLE_SHEET_SINGLE_MAX_BYTES = 192L shl 20

        /** 整表 L2 预算：192 MiB（对齐 Android `WHOLE_SHEET_CACHE_BYTES`）。 */
        const val WHOLE_SHEET_CACHE_BYTES = 192L shl 20

        /** 每像素字节数（ARGB 直通像素）。 */
        const val BYTES_PER_PIXEL = 4L

        /**
         * 读文件代次：size + mtimeMillis；不是普通文件/读不到属性返回 null。
         * 每次 decodeRegion 都 stat 一次（约几十微秒，远低于全图解码）。
         */
        fun generationOf(file: Path?): Generation? {
            if (file == null) return null
            return runCatching {
                val attrs = Files.readAttributes(file, BasicFileAttributes::class.java)
                if (attrs.isRegularFile) Generation(attrs.size(), attrs.lastModifiedTime().toMillis()) else null
            }.getOrNull()
        }
    }
}

/** 有界集合插入：超上限先丢最旧（插入顺序）再放新键。 */
private fun addBounded(set: LinkedHashSet<RegionSheetCache.SheetKey>, key: RegionSheetCache.SheetKey) {
    if (set.size >= MAX_NEGATIVE_ENTRIES && !set.contains(key)) {
        val eldest = set.iterator()
        eldest.next()
        eldest.remove()
    }
    set.add(key)
}

/**
 * 按像素字节权重封顶的 access-order LRU。所有访问由宿主锁保护（本身不做同步）。
 * 单条权重超过预算时直接拒绝入表（宁缺不抖动）。
 */
private class WeightedLru<K : Any, V : Any>(
    private val budgetBytes: Long,
    private val weigh: (V) -> Long,
    private val onEvict: (() -> Unit)? = null,
) {
    private val map = LinkedHashMap<K, V>(INITIAL_CAPACITY, LOAD_FACTOR, true)

    var usedBytes: Long = 0L
        private set

    val size: Int get() = map.size

    fun get(key: K): V? = map[key]

    fun put(key: K, value: V) {
        val weight = weigh(value)
        if (weight > budgetBytes) return
        val previous = map.put(key, value)
        if (previous != null) usedBytes -= weigh(previous)
        usedBytes += weight
        trim()
    }

    private fun trim() {
        val iterator = map.entries.iterator()
        while (usedBytes > budgetBytes && iterator.hasNext()) {
            val entry = iterator.next()
            usedBytes -= weigh(entry.value)
            iterator.remove()
            onEvict?.invoke()
        }
    }

    fun removeWhere(predicate: (K) -> Boolean) {
        val iterator = map.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (predicate(entry.key)) {
                usedBytes -= weigh(entry.value)
                iterator.remove()
            }
        }
    }

    fun clear() {
        map.clear()
        usedBytes = 0L
    }

    private companion object {
        const val INITIAL_CAPACITY = 16
        const val LOAD_FACTOR = 0.75f
    }
}
