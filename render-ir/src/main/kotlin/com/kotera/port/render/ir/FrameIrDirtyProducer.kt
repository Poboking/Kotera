package com.kotera.port.render.ir

private const val DIRTY_RGBA_BPP = 4
private const val DIRTY_TEX_MAX = 0xFFFF
private const val DIRTY_DEFAULT_MAX_CACHE_BYTES = 32L * 1024L * 1024L

/**
 * FrameIR v5 脏矩形生产配置（**默认关闭**）。
 *
 * - [enabled] = false 时编码器走原来的整幅上传路径并写 v4 帧（与旧字节逐位相同）。
 * - [enabled] = true 时编码器写 v5 帧，并对「同 id、同尺寸、像素有缓存」的独立纹理
 *   自动比对出脏行带，发 [FrameIr.UPLOAD_FLAG_DIRTY] 补丁 + 脏矩形。
 * - [maxRectsPerFrame] 是本帧脏矩形总预算（≤ [FrameIr.MAX_DIRTY_RECTS]）；超出预算的图
 *   直接退回整幅上传，保证帧内不超过协议上限。
 * - [maxCachedBytes] 是像素快照缓存上限（RGBA8 整幅副本）。超限的图退回逐帧整幅上传，
 *   不会为了省字节把内存吃光。
 *
 * 这个开关是**保守生产**：任何无法证明覆盖的场景（首帧、尺寸/长度变化、像素为 null、
 * 补丁总字节不小于整幅、脏带数超预算）都退回整幅上传或仅触摸，不丢像素。
 */
data class FrameIrDirtyConfig(
    val enabled: Boolean = false,
    val maxRectsPerFrame: Int = FrameIr.MAX_DIRTY_RECTS,
    val maxCachedBytes: Long = DIRTY_DEFAULT_MAX_CACHE_BYTES,
) {
    init {
        require(maxRectsPerFrame in 1..FrameIr.MAX_DIRTY_RECTS) {
            "maxRectsPerFrame=$maxRectsPerFrame 非法（1..${FrameIr.MAX_DIRTY_RECTS}）"
        }
        require(maxCachedBytes >= 0L) { "maxCachedBytes 必须 >= 0（收到 $maxCachedBytes）" }
    }

    companion object {
        const val DEFAULT_MAX_CACHED_BYTES: Long = DIRTY_DEFAULT_MAX_CACHE_BYTES
        val DISABLED: FrameIrDirtyConfig = FrameIrDirtyConfig()
    }
}

/** 一条按行带合并后的脏矩形（纹理像素坐标，右/下为开区间）。 */
internal data class FrameDirtyBand(val x: Int, val y: Int, val w: Int, val h: Int)

/** 一张独立纹理在本帧的上传计划（提交前不改任何状态）。 */
internal sealed class FrameTextureUpload {
    abstract val id: Long

    class Full(
        override val id: Long,
        val width: Int,
        val height: Int,
        val pixels: ByteArray,
        val snapshot: ByteArray?,
    ) : FrameTextureUpload()

    class Touch(override val id: Long) : FrameTextureUpload()

    class Patch(
        override val id: Long,
        val texWidth: Int,
        val texHeight: Int,
        val bands: List<FrameDirtyBand>,
        val snapshot: ByteArray,
    ) : FrameTextureUpload()
}

/**
 * 独立纹理的脏行带规划器。
 *
 * ## 语义
 *
 * - 缓存按 `textureId` 键控，保存「上一帧已成功提交到渲染核心」的整幅像素快照；
 *   [plan] 只读缓存、[commit] 只在整帧编码成功后调用。
 * - 行带 = 连续的有变化行合并为一带，每带取「本带所有变化行的最小/最大变化列」的横向包络。
 *   同一带内的静止像素也会被一起重传（保守），不同带之间不合并，避免把大片静止区卷进来。
 * - 变化行为 0 且缓存有效 → [FrameTextureUpload.Touch]（零字节，保留缓存）。
 * - 任何保守性不成立的条件 → [FrameTextureUpload.Full]（整幅回退），由编码器写回旧式
 *   PERSISTENT 上传。
 */
internal class FrameIrDirtyProducer(private val config: FrameIrDirtyConfig) {

    private class Cached(val width: Int, val height: Int, val pixels: ByteArray)

    private val cache = HashMap<Long, Cached>()
    private var cachedBytes = 0L

    /** 上一帧实际发出的脏矩形条数（诊断用）。 */
    var lastDirtyRects: Int = 0
        private set

    /** 当前帧已规划的脏矩形条数（[plan] 累加，[beginFrame] 清零）。 */
    private var plannedRects = 0

    fun beginFrame() {
        plannedRects = 0
        lastDirtyRects = 0
    }

    /**
     * 规划一张图本帧的上传方式。只读缓存；不修改状态，除了本帧的 [plannedRects] 预算计数。
     */
    fun plan(image: FrameImage): FrameTextureUpload {
        val id = image.textureId
        val px = image.pixels ?: return FrameTextureUpload.Touch(id)
        val w = image.texWidthPx
        val h = image.texHeightPx
        val expected = w.toLong() * h.toLong() * DIRTY_RGBA_BPP
        if (w <= 0 || h <= 0 || w > DIRTY_TEX_MAX || h > DIRTY_TEX_MAX || px.size.toLong() != expected) {
            return full(id, w, h, px)
        }
        val prev = cache[id]
        if (prev == null || prev.width != w || prev.height != h) {
            return full(id, w, h, px)
        }
        val remaining = config.maxRectsPerFrame - plannedRects
        if (remaining <= 0) return full(id, w, h, px)
        val bands = diffBands(prev.pixels, px, w, h, remaining) ?: return full(id, w, h, px)
        if (bands.isEmpty()) return FrameTextureUpload.Touch(id)
        var patchBytes = 0L
        for (band in bands) patchBytes += band.w.toLong() * band.h * DIRTY_RGBA_BPP
        if (patchBytes >= expected) return full(id, w, h, px)
        plannedRects += bands.size
        return FrameTextureUpload.Patch(id, w, h, bands, px.copyOf())
    }

    /** 整帧编码成功后提交：把缓存更新为本帧提交的像素。 */
    fun commit(plans: List<FrameTextureUpload>) {
        var rects = 0
        for (p in plans) {
            when (p) {
                is FrameTextureUpload.Full -> {
                    remove(p.id)
                    val snap = p.snapshot
                    if (snap != null) {
                        cache[p.id] = Cached(p.width, p.height, snap)
                        cachedBytes += snap.size.toLong()
                    }
                }
                is FrameTextureUpload.Touch -> Unit
                is FrameTextureUpload.Patch -> {
                    remove(p.id)
                    cache[p.id] = Cached(p.texWidth, p.texHeight, p.snapshot)
                    cachedBytes += p.snapshot.size.toLong()
                    rects += p.bands.size
                }
            }
        }
        lastDirtyRects = rects
    }

    private fun full(id: Long, w: Int, h: Int, px: ByteArray): FrameTextureUpload.Full {
        val old = cache[id]
        val oldSize = old?.pixels?.size?.toLong() ?: 0L
        val after = cachedBytes - oldSize + px.size.toLong()
        return FrameTextureUpload.Full(id, w, h, px, if (after <= config.maxCachedBytes) px.copyOf() else null)
    }

    private fun remove(id: Long) {
        val old = cache.remove(id) ?: return
        cachedBytes -= old.pixels.size.toLong()
    }

    /**
     * 按行带求脏矩形。超过 [limit] 条直接返回 null（调用方回退整幅，避免半途超预算）。
     */
    private fun diffBands(prev: ByteArray, next: ByteArray, w: Int, h: Int, limit: Int): List<FrameDirtyBand>? {
        val out = ArrayList<FrameDirtyBand>()
        val rowBytes = w * DIRTY_RGBA_BPP
        var y = 0
        while (y < h) {
            val firstSpan = changedSpan(prev, next, y * rowBytes, w)
            if (firstSpan < 0L) {
                y++
                continue
            }
            if (out.size >= limit) return null
            var x0 = (firstSpan ushr 32).toInt()
            var x1 = firstSpan.toInt()
            val y0 = y
            y++
            while (y < h) {
                val span = changedSpan(prev, next, y * rowBytes, w)
                if (span < 0L) break
                val sx0 = (span ushr 32).toInt()
                val sx1 = span.toInt()
                if (sx0 < x0) x0 = sx0
                if (sx1 > x1) x1 = sx1
                y++
            }
            out.add(FrameDirtyBand(x0, y0, x1 - x0, y - y0))
        }
        return out
    }

    /**
     * 一行的变化列包络：返回值 `(x0 shl 32) or x1`（x1 为开区间），无变化返回 -1。
     */
    private fun changedSpan(prev: ByteArray, next: ByteArray, rowStart: Int, w: Int): Long {
        var first = -1
        var end = 0
        var o = rowStart
        for (x in 0 until w) {
            if (prev[o] != next[o] || prev[o + 1] != next[o + 1] ||
                prev[o + 2] != next[o + 2] || prev[o + 3] != next[o + 3]
            ) {
                if (first < 0) first = x
                end = x + 1
            }
            o += DIRTY_RGBA_BPP
        }
        return if (first < 0) -1L else (first.toLong() shl 32) or (end.toLong() and 0xFFFFFFFFL)
    }
}
