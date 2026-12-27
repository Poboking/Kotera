package com.kotera.port.render.wgpu

/**
 * 一帧的渲染统计：前 15 项与 [WgpuNativePort.lastStats] 的旧前缀逐位对应；其后追加淘汰回执
 *（缺纹理 id 表 + 截断位），末尾追加文字效果读数。旧原生库只返回短数组时缺失项取默认值，不越界。
 *
 * @param atlasFill 图集填充率 `0..1`，由原生定点值 `atlasFillBits / 10000f` 还原。
 * @param imageBytes 独立纹理显存占用（**含 mip 链**，即真实占用，不是 base 一层）。
 * @param imagePeakBytes 会话内显存峰值（R13 的「峰值显存 −60%」验收读数就是它）。
 * @param imageFallbacks 因本端缺压缩档而解码回 RGBA8 的条目数（会话累计）。
 * @param imageRgba8/imageEtc2/imageAstc/imageBc7 驻留纹理按存储类的张数。
 * @param missingTextureIds 上一帧 `ImageStore::touch` 失败的独立纹理 id（去重、按首次出现序，最多 32 条）。
 * @param missingTextureIdsTruncated 为 true 表示回执溢出 32 条，编码侧应保守清空全部 sent/gidSent。
 * @param effectRuns 本帧带效果字段（描边/发光/投影）的文本 run 数。
 * @param effectFallbacks 本帧真实退化的效果次数（半径超限截断、掩码零尺寸、图集耗尽被跳过）。
 */
data class WgpuStats(
    val instances: Long,
    val drawCalls: Long,
    val instanceBytes: Long,
    val cpuPrepareUs: Long,
    val gpuFrameUs: Long,
    val glyphUploads: Long,
    val atlasFill: Float,
    val imageBytes: Long = 0,
    val imageBaseBytes: Long = 0,
    val imagePeakBytes: Long = 0,
    val imageFallbacks: Long = 0,
    val imageRgba8: Long = 0,
    val imageEtc2: Long = 0,
    val imageAstc: Long = 0,
    val imageBc7: Long = 0,
    val missingTextureIds: List<Long> = emptyList(),
    val missingTextureIdsTruncated: Boolean = false,
    val effectRuns: Long = 0,
    val effectFallbacks: Long = 0,
) {
    companion object {
        /** 旧 15-long 前缀的长度（`lastStats` 当前线长 = 15 + 2 回执头 + 32 条 id 上限 + 2 效果尾）。 */
        const val COUNT: Int = 15

        /** 原生定点化的分母：`atlasFillBits` 是 `round(atlasFill * 该值)`。 */
        private const val ATLAS_FILL_SCALE: Float = 10_000f

        // 原生 15-long 的位置即 ABI（Rust `lastStats` 的写入顺序）。写成常量而不是散落字面量：
        // 这十五个位置一旦错位，画面统计会静默串味而不会报错，是双端最容易漂的地方。
        private const val I_INSTANCES = 0
        private const val I_DRAW_CALLS = 1
        private const val I_INSTANCE_BYTES = 2
        private const val I_CPU_PREPARE_US = 3
        private const val I_GPU_FRAME_US = 4
        private const val I_GLYPH_UPLOADS = 5
        private const val I_ATLAS_FILL_BITS = 6
        private const val I_IMAGE_BYTES = 7
        private const val I_IMAGE_BASE_BYTES = 8
        private const val I_IMAGE_PEAK_BYTES = 9
        private const val I_IMAGE_FALLBACKS = 10
        private const val I_FMT_RGBA8 = 11
        private const val I_FMT_ETC2 = 12
        private const val I_FMT_ASTC = 13
        private const val I_FMT_BC7 = 14
        private const val I_MISSING_COUNT = 15
        private const val I_MISSING_TRUNCATED = 16
        private const val I_MISSING_IDS = 17
        private const val MAX_MISSING_TEXTURE_IDS = 32
        private const val I_EFFECT_RUNS = I_MISSING_IDS + MAX_MISSING_TEXTURE_IDS
        private const val I_EFFECT_FALLBACKS = I_EFFECT_RUNS + 1

        /** 未就绪 / 原生异常时的全零读数。 */
        val ZERO: WgpuStats = WgpuStats(0, 0, 0, 0, 0, 0, 0f)

        /** 把原生数组（旧 15 项前缀 + 可选回执追加段 + 效果尾）映射成 [WgpuStats]；为空或过短时缺失项按 `0` 处理，避免越界。 */
        fun from(raw: LongArray?): WgpuStats {
            if (raw == null || raw.isEmpty()) return ZERO
            fun at(index: Int): Long = raw.getOrElse(index) { 0L }
            return WgpuStats(
                instances = at(I_INSTANCES),
                drawCalls = at(I_DRAW_CALLS),
                instanceBytes = at(I_INSTANCE_BYTES),
                cpuPrepareUs = at(I_CPU_PREPARE_US),
                gpuFrameUs = at(I_GPU_FRAME_US),
                glyphUploads = at(I_GLYPH_UPLOADS),
                atlasFill = at(I_ATLAS_FILL_BITS) / ATLAS_FILL_SCALE,
                imageBytes = at(I_IMAGE_BYTES),
                imageBaseBytes = at(I_IMAGE_BASE_BYTES),
                imagePeakBytes = at(I_IMAGE_PEAK_BYTES),
                imageFallbacks = at(I_IMAGE_FALLBACKS),
                imageRgba8 = at(I_FMT_RGBA8),
                imageEtc2 = at(I_FMT_ETC2),
                imageAstc = at(I_FMT_ASTC),
                imageBc7 = at(I_FMT_BC7),
                missingTextureIds = missingTextureIds(raw),
                missingTextureIdsTruncated = at(I_MISSING_TRUNCATED) != 0L,
                effectRuns = at(I_EFFECT_RUNS),
                effectFallbacks = at(I_EFFECT_FALLBACKS),
            )
        }

        /** 追加段（索引 15 起）：索引 15 = count，16 = truncated，17..48 为 id 表，49/50 为效果尾。 */
        private fun missingTextureIds(raw: LongArray): List<Long> {
            if (raw.size <= I_MISSING_COUNT) return emptyList()
            val count = raw[I_MISSING_COUNT].coerceIn(0L, MAX_MISSING_TEXTURE_IDS.toLong()).toInt()
            val available = (raw.size - I_MISSING_IDS).coerceAtLeast(0)
            val n = minOf(count, available)
            if (n == 0) return emptyList()
            return List(n) { raw[I_MISSING_IDS + it] }
        }
    }
}

/**
 * 资源带的投递结果：`[uploaded, skipped, rejected]`。
 *
 * 失败（解码失败 / 句柄无效）时 [uploaded] 为 `-1`（见 [FAILED]）；`rejected` 非 0 表示
 * bundle 里某个变体与本端能力不符，上层应换档重编，而不是当成功往下走。
 */
data class AssetUpload(val uploaded: Int, val skipped: Int, val rejected: Int) {
    val ok: Boolean get() = uploaded >= 0

    companion object {
        /** 三元组的项数（`[uploaded, skipped, rejected]`）。 */
        private const val FIELD_COUNT: Int = 3

        val FAILED: AssetUpload = AssetUpload(-1, -1, -1)

        internal fun of(raw: IntArray?): AssetUpload =
            if (raw == null || raw.size < FIELD_COUNT) FAILED
            else AssetUpload(raw[0], raw[1], raw[2])
    }
}

/** 纹理选档常量（与 `frame_ir::TexFormat` 判别值逐项对应，[AUTO] 是 `FormatPolicy::Auto`）。 */
object WgpuTexFormat {
    const val AUTO = -1
    const val RGBA8 = 0
    const val BC7 = 1
    const val ETC2 = 2
    const val ASTC = 3
}

/** 一条文本 run 的排版几何（逻辑画布坐标，Rust 回传；命中判定仍留 Kotlin）。 */
data class TextRunBounds(
    val runIndex: Int,
    val x0: Float,
    val y0: Float,
    val x1: Float,
    val y1: Float,
)
