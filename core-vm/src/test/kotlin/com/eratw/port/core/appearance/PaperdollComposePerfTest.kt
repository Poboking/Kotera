package com.eratw.port.core.appearance

import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * 180x180 合成性能测试（W3-L2.2 判据④）。
 *
 * 口径：冷合成（每次新建 [PaperdollComposer]，缓存未命中，真实走 LUT 构建 + 逐像素混合），
 * 先 [WARMUP_ROUNDS] 轮预热，再 [SAMPLE_COUNT] 次采样取中位 / 最小 / 最大；
 * 另附缓存命中的补充读数（仅打印，不作阈值断言）。本机实测读数写进测试 stdout（XML system-out）。
 */
class PaperdollComposePerfTest {

    @Test
    fun `判据4 180x180 冷合成中位耗时低于 8ms`() {
        val size = PaperdollSize(CANVAS_W, CANVAS_H)
        val descriptor = AppearanceDescriptor(hue = HUE_BASE, saturation = SAT, lightness = LIGHT)
        val parts = (LAYER_FIRST..LAYER_LAST).map { layer ->
            gradientPart(layer, CANVAS_W, CANVAS_H, TINTS[layer]) { name = "layer-$layer" }
        }

        // 预热：冷合成路径（新建合成器），让 JIT 编译 LUT 与混合循环
        repeat(WARMUP_ROUNDS) { PaperdollComposer().compose(descriptor, parts, size) }

        val sampleNanos = LongArray(SAMPLE_COUNT) {
            val composer = PaperdollComposer()
            val start = System.nanoTime()
            val output = composer.compose(descriptor, parts, size)
            val elapsed = System.nanoTime() - start
            check(output.size == size.pixelCount)
            elapsed
        }
        val sampleMs = sampleNanos.map { it / NANOS_PER_MS.toDouble() }.sorted()
        val medianMs = sampleMs[SAMPLE_COUNT / INDEX_HALF]
        val minMs = sampleMs.first()
        val maxMs = sampleMs.last()

        // 补充：缓存命中路径（同一合成器重复），仅读数
        val warmComposer = PaperdollComposer()
        warmComposer.compose(descriptor, parts, size)
        val warmNanos = LongArray(WARM_SAMPLE_COUNT) {
            val start = System.nanoTime()
            warmComposer.compose(descriptor, parts, size)
            System.nanoTime() - start
        }
        val warmMedianMs = warmNanos.map { it / NANOS_PER_MS.toDouble() }.sorted()[WARM_SAMPLE_COUNT / INDEX_HALF]

        println(
            "APPEARANCE_PERF 180x180 cold-compose warmup=$WARMUP_ROUNDS samples=$SAMPLE_COUNT " +
                "median=${"%.3f".format(medianMs)}ms min=${"%.3f".format(minMs)}ms max=${"%.3f".format(maxMs)}ms " +
                "warm-cache-median=${"%.4f".format(warmMedianMs)}ms",
        )

        assertTrue(
            medianMs < THRESHOLD_MS,
            "180x180 冷合成中位 ${"%.3f".format(medianMs)} ms ≥ 阈值 $THRESHOLD_MS ms；" +
                "min=${"%.3f".format(minMs)} max=${"%.3f".format(maxMs)} n=$SAMPLE_COUNT warmup=$WARMUP_ROUNDS；" +
                "缓存命中中位=${"%.4f".format(warmMedianMs)} ms",
        )
    }

    private companion object {
        const val CANVAS_W = 180
        const val CANVAS_H = 180
        const val LAYER_FIRST = 0
        const val LAYER_LAST = 5
        const val HUE_BASE = 210
        const val SAT = 80
        const val LIGHT = 55
        const val WARMUP_ROUNDS = 20
        const val SAMPLE_COUNT = 50
        const val WARM_SAMPLE_COUNT = 200
        const val INDEX_HALF = 2
        const val THRESHOLD_MS = 8.0
        const val NANOS_PER_MS = 1_000_000L

        val TINTS = listOf(
            PartTint(0, SAT, LIGHT),
            PartTint(60, SAT, LIGHT),
            PartTint(120, SAT, LIGHT),
            PartTint(180, SAT, LIGHT),
            PartTint(240, SAT, LIGHT),
            PartTint(300, SAT, LIGHT),
        )
    }
}
