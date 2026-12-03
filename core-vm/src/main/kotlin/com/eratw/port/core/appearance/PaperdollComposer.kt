package com.eratw.port.core.appearance

/**
 * 纸娃娃合成器（W3-L2.2）：把若干 [PaperdollPart] 按 [LayerStack] 的 Z 序合成成 ARGB 像素数组。
 *
 * 语义出处：CONTRACT-HIMERA-W3.md §2-L2.2「compose(descriptor, parts, size): IntArray（ARGB，row-major）；
 * 缓存键 = (descriptor hash, parts, size)」。
 *
 * 纯数学：不接渲染层、不接图片解码库；输出 IntArray 为 row-major ARGB（索引 = y*width + x），
 * 透明背景（初始全 0），调用方负责把结果交给渲染层。
 *
 * 缓存：实例级 [cache]（非静态可变全局，状态挂在合成器实例上），键 =
 * (descriptor.hashCode, parts 内容, size)；命中直接返回缓存数组引用。parts 走内容相等
 * （[PaperdollPart.equals] 对像素数组做 contentEquals），因此「同内容但不同数组实例」也命中；
 * parts 列表顺序参与键（顺序敏感，与 Z 序证明配合）。
 *
 * 绘制：按 Z 升序、同 Z 按输入稳定序逐部件 source-over alpha 混合；部件越界像素裁剪，不抛异常。
 */
class PaperdollComposer {
    private val cache = LinkedHashMap<ComposeCacheKey, IntArray>()

    /** 缓存命中次数（测试取证用，internal 仅同包测试可读）。 */
    internal var cacheHits: Int = 0
        private set

    /** 缓存未命中（实际合成）次数。 */
    internal var cacheMisses: Int = 0
        private set

    /** 当前缓存条目数。 */
    internal fun cacheSize(): Int = cache.size

    /**
     * 合成一张纸娃娃画布。
     *
     * @param descriptor 全局默认 HSL 着色与全局 alpha
     * @param parts 部件列表（顺序不决定最终 Z 序，Z 由 [PaperdollPart.layer] 决定；同 Z 稳定序）
     * @param size 画布尺寸
     * @return row-major ARGB IntArray，长度 = size.width * size.height
     */
    fun compose(
        descriptor: AppearanceDescriptor,
        parts: List<PaperdollPart>,
        size: PaperdollSize,
    ): IntArray {
        val key = ComposeCacheKey(descriptor.hashCode(), parts, size)
        val cached = cache[key]
        if (cached != null) {
            cacheHits++
            return cached
        }
        cacheMisses++
        val result = render(descriptor, parts, size)
        cache[key] = result
        return result
    }

    private fun render(
        descriptor: AppearanceDescriptor,
        parts: List<PaperdollPart>,
        size: PaperdollSize,
    ): IntArray {
        val canvas = IntArray(size.pixelCount) // 透明黑背景
        if (parts.isEmpty()) return canvas

        val defaultLut = buildTintLut(descriptor.hue, descriptor.saturation, descriptor.lightness)
        val blit = BlitContext(canvas, size.width, size.height, descriptor.alpha)
        val order = LayerStack.paintOrder(parts)
        for (index in order) {
            val part = parts[index]
            val lut = if (part.tint == null) {
                defaultLut
            } else {
                val tint = part.tint
                buildTintLut(tint.hue, tint.saturation, tint.lightness)
            }
            paintPart(blit, part, lut)
        }
        return canvas
    }

    /** 预计算 256 级灰阶 → ARGB 查找表，内层像素循环只做查表 + 混合。 */
    private fun buildTintLut(hue: Int, saturation: Int, lightness: Int): IntArray =
        IntArray(GRAY_LEVELS) { gray -> HslTint.tint(gray, hue, saturation, lightness) }

    /** 单次合成的画布上下文，收拢绘制参数以避免 paintPart 超参。 */
    private class BlitContext(
        val canvas: IntArray,
        val width: Int,
        val height: Int,
        val globalAlpha: Int,
    )

    private fun paintPart(blit: BlitContext, part: PaperdollPart, lut: IntArray) {
        val partWidth = part.width
        val partHeight = part.height
        val offsetX = part.offsetX
        val offsetY = part.offsetY
        val gray = part.gray

        for (py in 0 until partHeight) {
            val destY = offsetY + py
            if (destY < 0 || destY >= blit.height) continue
            val partRowBase = py * partWidth
            val destRowBase = destY * blit.width
            for (px in 0 until partWidth) {
                val destX = offsetX + px
                if (destX < 0 || destX >= blit.width) continue
                blendPixel(blit, lut, gray[partRowBase + px], destRowBase + destX)
            }
        }
    }

    /** 单像素着色 + source-over；灰阶 0 或合成 alpha 为 0 时跳过。 */
    private fun blendPixel(blit: BlitContext, lut: IntArray, grayValue: Int, destIndex: Int) {
        if (grayValue == 0) return
        val source = lut[grayValue]
        val sourceAlpha = ((source ushr HslTint.ALPHA_SHIFT) and CHANNEL_MASK) *
            blit.globalAlpha / HslTint.CHANNEL_MAX
        if (sourceAlpha == 0) return
        blendSourceOver(blit.canvas, destIndex, source, sourceAlpha)
    }

    /** 整数 source-over：outA = srcA + dstA*(255-srcA)/255；outRGB 按 outA 反预乘。 */
    private fun blendSourceOver(canvas: IntArray, index: Int, source: Int, sourceAlpha: Int) {
        if (sourceAlpha == HslTint.CHANNEL_MAX) {
            canvas[index] = source
            return
        }
        val destination = canvas[index]
        val destAlpha = (destination ushr HslTint.ALPHA_SHIFT) and CHANNEL_MASK

        val srcR = (source ushr HslTint.RED_SHIFT) and CHANNEL_MASK
        val srcG = (source ushr HslTint.GREEN_SHIFT) and CHANNEL_MASK
        val srcB = source and CHANNEL_MASK
        val dstR = (destination ushr HslTint.RED_SHIFT) and CHANNEL_MASK
        val dstG = (destination ushr HslTint.GREEN_SHIFT) and CHANNEL_MASK
        val dstB = destination and CHANNEL_MASK

        val invSrcAlpha = HslTint.CHANNEL_MAX - sourceAlpha
        val outAlpha = sourceAlpha + destAlpha * invSrcAlpha / HslTint.CHANNEL_MAX
        if (outAlpha == 0) {
            canvas[index] = 0
            return
        }
        val outR = (srcR * sourceAlpha + dstR * destAlpha * invSrcAlpha / HslTint.CHANNEL_MAX) / outAlpha
        val outG = (srcG * sourceAlpha + dstG * destAlpha * invSrcAlpha / HslTint.CHANNEL_MAX) / outAlpha
        val outB = (srcB * sourceAlpha + dstB * destAlpha * invSrcAlpha / HslTint.CHANNEL_MAX) / outAlpha
        canvas[index] = (outAlpha shl HslTint.ALPHA_SHIFT) or
            (outR shl HslTint.RED_SHIFT) or
            (outG shl HslTint.GREEN_SHIFT) or
            outB
    }

    /** 缓存键：契约规定的三元组（descriptor hash、parts 内容、size）。 */
    private data class ComposeCacheKey(
        val descriptorHash: Int,
        val parts: List<PaperdollPart>,
        val size: PaperdollSize,
    )

    private companion object {
        const val GRAY_LEVELS: Int = 256
        const val CHANNEL_MASK: Int = 0xFF
    }
}
