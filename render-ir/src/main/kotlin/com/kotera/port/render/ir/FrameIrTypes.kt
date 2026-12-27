package com.kotera.port.render.ir

/**
 * 实例几何（像素，画布坐标，原点左上、y 向下）。
 *
 * 单独成类是为了让 `glyph/quad/rect` 的参数表保持可读（detekt `LongParameterList`），
 * 同时把「4 个 f32 一组」的布局语义显式化 —— 它正是实例缓冲里 `rect` 那 16 字节。
 */
data class FloatRect(val x: Float, val y: Float, val w: Float, val h: Float)

/**
 * bit1 尾段的一条文本 advances 记录（CAP-51/54）。
 *
 * 普通类而非 data class：避免 `FloatArray` 按引用比较误导相等语义。
 * `runIndex` 指向 `text_runs[runIndex]`，`advances` 为码点序目标前进宽（物理 px）。
 */
class FrameIrTextAdvance(val runIndex: Int, val advances: FloatArray)

/**
 * v5 脏矩形（16 B）：`upload_index` 指向一条 `PERSISTENT | DIRTY` 的 RGBA8 上传，
 * `(x, y, w, h)` 是补丁在目标纹理内（u16 像素）的落点。
 *
 * [flags] 仅允许 [FrameIr.DIRTY_FLAG_MERGE_ADJACENT]；[pad] 必须为 0。
 */
data class FrameIrDirtyRect(
    val uploadIndex: Int,
    val x: Int,
    val y: Int,
    val w: Int,
    val h: Int,
    val flags: Int = 0,
    val pad: Int = 0,
)

/**
 * v5 脏补丁上传的入参：`id` + 目标纹理全尺寸 + 补丁矩形 + 像素 + 脏矩形 flags。
 *
 * 供 [FrameIrBuilder.uploadDirtyRgba8] 使用；上传下标由构建器分配，不在入参里。
 * 字段按语义独立成类，避免把 8 个标量塞进函数签名。
 */
data class FrameIrDirtyPatch(
    val id: Long,
    val textureWidth: Int,
    val textureHeight: Int,
    val x: Int,
    val y: Int,
    val w: Int,
    val h: Int,
    val pixels: ByteArray,
    val flags: Int = 0,
)

/**
 * 每实例裁剪（v2）：**画布空间**的圆角盒 + 圆角半径（画布 px）。
 *
 * 为什么在画布空间而不是局部空间：裁剪是父容器（滚动区/卡片）的属性，父容器活在画布空间；
 * 片元拿到的是插值后的画布坐标，于是「不依赖 scissor」「圆角」「实例将来带旋转/斜切」
 * 三件事同时成立。`x1 <= x0 ∨ y1 <= y0` = 不裁剪（[NONE] 即全零）。
 *
 * 嵌套裁剪由编码侧求交（FrameIR 是扁平线，树在 Kotlin）：`effective = ∩(祖先 clip, 自身 clip)`，
 * 盒求交、半径取 `min`（两层圆角嵌套不同半径时按更紧的一侧收敛 —— 保守不失真）。
 */
data class Clip(
    val x0: Float,
    val y0: Float,
    val x1: Float,
    val y1: Float,
    val radius: Float,
) {
    /** 是否真的裁剪（空盒 = 不裁剪）。 */
    val isActive: Boolean get() = x1 > x0 && y1 > y0

    /** 求交：盒求交、半径取 min；空盒是单位元（不能把裁剪吃掉）。 */
    fun intersect(other: Clip): Clip = when {
        !isActive -> other
        !other.isActive -> this
        else -> Clip(
            maxOf(x0, other.x0),
            maxOf(y0, other.y0),
            minOf(x1, other.x1),
            minOf(y1, other.y1),
            minOf(radius, other.radius),
        )
    }

    companion object {
        /** 不裁剪（哨兵）。缺省构造的实例天然就是它。 */
        val NONE = Clip(0f, 0f, 0f, 0f, 0f)

        /** 直角裁剪盒（半径 0）。 */
        fun rect(x0: Float, y0: Float, x1: Float, y1: Float): Clip = Clip(x0, y0, x1, y1, 0f)
    }
}

/** 字形实例（位图左上角 + 位图尺寸）。`flags` 见 [FrameIr] 的 `GLYPH_FLAG_*`。 */
data class GlyphInstSpec(
    val id: Long,
    val rect: FloatRect,
    val colorArgb: Int,
    val z: Short = 0,
    val flags: Int = 0,
    val clip: Clip = Clip.NONE,
)

/** 纹理四边形实例（目标矩形 + UV 矩形）。`flags` 见 [FrameIr.QUAD_FLAG_TEX_STANDALONE]。 */
data class QuadInstSpec(
    val id: Long,
    val dst: FloatRect,
    val uv: FloatRect,
    val colorArgb: Int,
    val z: Short = 0,
    val flags: Int = 0,
    val blend: Int = 0,
    val clip: Clip = Clip.NONE,
    /** 4×5 颜色矩阵（20 f32）；null/非 20/恒等 → 不进矩阵表。口径见 [SceneQuad.colorMatrix]。 */
    val colorMatrix: FloatArray? = null,
)

/**
 * v3 文本样式（§17.3，64 B 定长）。字段顺序与 Rust `frame_ir::TextStyle` 一一对应。
 *
 * 长度类字段（[sizeQ] / [letterSpacingQ] / [lineHeightQ] / [firstIndentQ] /
 * [hangingIndentQ] / [tabStopQ]）都是 1/16 px 定点；[sizeQ] 为 0 整帧丢弃。
 * [pad0]/[pad1] 是线格式保留字节，写侧恒 0，仍建模以保证 decode→encode 逐字节还原。
 */
data class TextStyleSpec(
    val fontId: Long,
    val sizeQ: Int,
    val weight: Int,
    val letterSpacingQ: Int,
    val lineHeightQ: Int,
    val featuresOn: Long,
    val featuresOff: Long,
    val lang: ByteArray,
    val script: ByteArray,
    val flags: Long,
    val align: Int,
    val wrap: Int,
    val maxLines: Int,
    val firstIndentQ: Int,
    val hangingIndentQ: Int,
    val outlinePx: Int,
    val glowPx: Int,
    val shadowDx: Int,
    val shadowDy: Int,
    val outlineColor: Long,
    val shadowColor: Long,
    val tabStopQ: Int,
    val pad0: Int,
    val extra: Long,
    val pad1: Long,
)

/**
 * v4 文本 run（60 B 定长）。[box] 是 `[x, y, w, h]`，`w <= 0` 表示水平不约束；
 * [strOff]/[strLen] 指向 `text_strings` 池，[strLen] 必须落在 UTF-8 字符边界。
 * [clip] 是画布空间圆角裁剪盒（尾部 20 B，[Clip.NONE] = 不裁剪）。
 */
data class TextRunSpec(
    val box: FloatArray,
    val strOff: Long,
    val strLen: Long,
    val styleId: Long,
    val colorArgb: Long,
    val flags: Int,
    val pad: Int,
    val pad2: Long,
    val clip: Clip = Clip.NONE,
)

/**
 * v3 注音条目（§17.5，24 B 定长）。[baseOff]/[baseLen] 是 run 内相对偏移，
 * [annoOff]/[annoLen] 是 `text_strings` 池绝对偏移。
 */
data class RubySpec(
    val runIndex: Long,
    val baseOff: Long,
    val baseLen: Long,
    val annoOff: Long,
    val annoLen: Long,
    val sizePermille: Int,
    val pad: Int,
)

/** v3 文本四段解码产物（§17.2 尾部四段）；v1/v2 为 [EMPTY]。 */
data class DecodedText(
    val styles: List<TextStyleSpec>,
    val runs: List<TextRunSpec>,
    val strings: ByteArray,
    val rubies: List<RubySpec>,
) {
    companion object {
        val EMPTY: DecodedText = DecodedText(emptyList(), emptyList(), ByteArray(0), emptyList())
    }
}
