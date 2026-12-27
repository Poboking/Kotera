package com.kotera.port.tools.wgpu.parity

import java.awt.Rectangle
import java.awt.image.BufferedImage

/**
 * 对拍闸种类：决定默认通道容差与差异像素占比上限。
 *
 * - [SOLID]：纯色/几何块内部，逐像素 Δ ≤ 1，不允许差异像素；
 * - [IMAGE]：独立纹理四边形（缩放/镜像/透明度/子矩形），允许线性采样边缘的少量 Δ；
 * - [TEXT]：含字形段，字形 AA 边缘按覆盖率容差，另由检查点硬位置/层序断言兜底。
 */
internal enum class GateKind { SOLID, IMAGE, TEXT }

/**
 * 一个硬检查点：画布坐标上的期望 ARGB。检查点取块内部/背景等不参与 AA 融合的位置，
 * 做**精确**比对（不套文字 AA 容差）——层序或位置错位会在这里直接显形，不允许被宽松容差掩盖。
 *
 * @property label 检查点语义（写进失败信息，便于定位是哪一层/哪一块）
 */
internal data class Checkpoint(val x: Int, val y: Int, val expectedArgb: Int, val label: String)

/** 一次像素对拍的读数（整条场景一行上报：场景名 / 最大通道差 / 差异占比 / 差异像素 / 总像素）。 */
internal data class PixelMetrics(
    val maxChannelDiff: Int,
    val diffRatio: Double,
    val diffPixelCount: Int,
    val totalPixelCount: Int,
    val channelMax: IntArray,
    val roiLabel: String,
) {
    /** 上报行（与 `parity.py` 既有口径对齐：`sceneName, maxChannelDiff, diffRatio, ...`）。 */
    fun line(sceneName: String): String =
        "$sceneName, maxChannelDiff=$maxChannelDiff, diffRatio=${"%.6f".format(diffRatio)}, " +
            "diffPx=$diffPixelCount, totalPx=$totalPixelCount, roi=$roiLabel"
}

/** 两张图逐通道比对；ROI 为空 = 整幅。容差按闸种类由调用方给。 */
internal object PixelComparator {
    private const val SHIFT_A = 24
    private const val SHIFT_R = 16
    private const val SHIFT_G = 8
    private const val MASK = 0xFF
    private const val CHANNELS = 4

    /**
     * 比对 [a]（参考路）与 [b]（wgpu 路）。
     *
     * @param tolerance 任一通道绝对差 ≤ 该值视为一致；超过才算差异像素
     * @param roi 只统计的矩形；null = 整幅
     */
    fun compare(a: BufferedImage, b: BufferedImage, tolerance: Int, roi: Rectangle?): PixelMetrics {
        val w = minOf(a.width, b.width)
        val h = minOf(a.height, b.height)
        val rect = roi?.let { Rectangle(it.x, it.y, minOf(it.width, w - it.x), minOf(it.height, h - it.y)) }
            ?: Rectangle(0, 0, w, h)
        val channelMax = IntArray(CHANNELS)
        var diffPx = 0
        var totalPx = 0
        for (y in rect.y until rect.y + rect.height) {
            for (x in rect.x until rect.x + rect.width) {
                totalPx++
                val diffs = channelDiffs(a.getRGB(x, y), b.getRGB(x, y))
                accumulateMax(channelMax, diffs)
                if (diffs.any { it > tolerance }) diffPx++
            }
        }
        val ratio = if (totalPx == 0) 0.0 else diffPx.toDouble() / totalPx
        return PixelMetrics(
            maxChannelDiff = channelMax.maxOrNull() ?: 0,
            diffRatio = ratio,
            diffPixelCount = diffPx,
            totalPixelCount = totalPx,
            channelMax = channelMax,
            roiLabel = roi?.let { "${it.x},${it.y},${it.width}x${it.height}" } ?: "full",
        )
    }

    private fun accumulateMax(channelMax: IntArray, diffs: IntArray) {
        for (ch in 0 until CHANNELS) channelMax[ch] = maxOf(channelMax[ch], diffs[ch])
    }

    /** 检查点精确比对：四通道都必须等于期望色（容差 0）。返回逐通道差清单供失败信息用。 */
    fun checkpointDiff(img: BufferedImage, cp: Checkpoint): IntArray {
        val actual = img.getRGB(cp.x, cp.y)
        return channelDiffs(actual, cp.expectedArgb)
    }

    private fun channelDiffs(a: Int, b: Int): IntArray = intArrayOf(
        kotlin.math.abs(((a ushr SHIFT_A) and MASK) - ((b ushr SHIFT_A) and MASK)),
        kotlin.math.abs(((a ushr SHIFT_R) and MASK) - ((b ushr SHIFT_R) and MASK)),
        kotlin.math.abs(((a ushr SHIFT_G) and MASK) - ((b ushr SHIFT_G) and MASK)),
        kotlin.math.abs((a and MASK) - (b and MASK)),
    )
}
