package com.kotera.port.render.ir

private const val BYTE_MASK = 0xFF
private const val RGBA_BPP = 4
private const val R8_BPP = 1
private const val MSDF_BPP = 3

/** 段间对齐（upload_data 之后按 4 字节补齐）。 */
private const val SECTION_ALIGN = 4

/** bit1 文本 advances 尾段：`u32 n` 字段字节数。 */
private const val ADV_COUNT_FIELD_BYTES = 4

/** bit1 条目头：`u32 run_index` + `u32 count`。 */
private const val ADV_ENTRY_HEADER_BYTES = 8

/** 单个 f32 目标前进宽所占字节数。 */
private const val ADV_F32_BYTES = 4

/**
 * 帧布局：默认写 **v4**；[V5] 显式启用 144 B 头与尾部脏矩形段。
 *
 * V1/V2/V3 常量只为解码器 fail-closed 与历史金标取证保留，不再有构建入口。
 */
internal enum class FrameIrLayout {
    V4,
    V5,
    ;

    val headerSize: Int
        get() = when (this) {
            V4 -> FrameIr.HEADER_SIZE_V4
            V5 -> FrameIr.HEADER_SIZE
        }

    val glyphSize: Int get() = FrameIr.GLYPH_INST_SIZE

    val quadSize: Int get() = FrameIr.QUAD_INST_SIZE

    val rectSize: Int get() = FrameIr.RECT_INST_SIZE

    /** v4/v5 有命令流（组语义 + 绘制序）。 */
    val hasCmds: Boolean get() = true

    /** v4/v5 有尾部文本四段；文本段是一等公民。 */
    val hasText: Boolean get() = true

    /** v5 追加 `DirtyRect[n_dirty]` 尾部脏段（16 B/条）；v4 的默认路径没有该段。 */
    val hasDirty: Boolean get() = this == V5
}

/**
 * v2 命令流（唯一写者 = 编码线程；16 B/条，顺序即绘制序）。
 *
 * 顺序权威：v2 的绘制顺序 = 本流顺序（含组嵌套），`z` 不参与 v2 排序 ——
 * 编码器按画笔序调用 builder，渲染侧因此不再排序（省掉每帧一次 O(n log n)）。
 * 组是**命令流概念**，不进实例缓冲：`PUSH_GROUP` 之后的实例乘 `opacity/255`，
 * `ADDITIVE` 时片元输出 alpha = 0（`dst' = c + dst`）—— 「整组加光」不必改每一行 quad。
 *
 * `enabled = false`（v1 帧）时所有写入是 no-op：v1 布局里根本没有这一段。
 */
internal class FrameIrCommandStream(private val enabled: Boolean) {

    private val buf = ByteBuf()

    val count: Int get() = buf.size / FrameIr.CMD_SIZE

    /** 画一条实例（`index` 是**本段**内下标）。 */
    fun draw(op: Int, index: Int) {
        if (enabled) write(op, 0, 0, index)
    }

    /** 开组（`groupId` 仅诊断/嵌套回显）。 */
    fun push(opacity: Int, flags: Int, groupId: Int) {
        if (enabled) write(FrameIr.CMD_OP_PUSH_GROUP, flags, opacity, groupId)
    }

    /** 关组。 */
    fun pop() {
        if (enabled) write(FrameIr.CMD_OP_POP_GROUP, 0, 0, 0)
    }

    fun appendTo(out: ByteBuf) {
        buf.appendTo(out)
    }

    private fun write(op: Int, flags: Int, opacity: Int, index: Int) {
        buf.write(op and BYTE_MASK)
        buf.write(flags and BYTE_MASK)
        buf.write(opacity and BYTE_MASK)
        buf.write(0)
        buf.le32(index)
        buf.le32(0)
        buf.le32(0)
    }
}

/**
 * FrameIR 扁平帧构建器（唯一写者 = 泵线程）。默认写 **v4**；[v5] 工厂显式写 v5。
 *
 * 字节布局与 Rust `crates/frame-ir` 逐字节同源（权威 = CONTRACT-WGPU-RENDER §13）；
 * 改字段必须双端同改并升 [FrameIr.VERSION]。
 *
 * ```
 * Header v2 = 128 B（0..95 与 v1 逐字段同位）
 *   0  u32 magic 0x46524757   4 u16 version 2   6 u16 flags
 *   8  u64 generation        16 u64 screen_key
 *   24 u32 canvas_w          28 u32 canvas_h    32 u32 bg_color(ARGB)
 *   36 f32 cam_l  40 cam_t   44 cam_r          48 cam_b   （设备空间可见矩形）
 *   52 n_uploads 56 n_glyphs 60 n_quads 64 n_rects 68 n_gradients
 *   72 upload_bytes 76 n_specs 80 n_fonts 84/88/92 reserved
 *   96 f32 viewport_x 100 viewport_y 104 viewport_w 108 viewport_h
 *   112 f32 content_scale_x 116 content_scale_y
 *   120 u32 n_cmds 124 u32 reserved3
 * Sections: uploads(24B) → upload_data → glyphs(56B) → quads(72B)
 *           → rects(56B) → gradients(8B) → specs(24B) → cmds(16B, v2)
 * ```
 *
 * 实例几何的 `z` 在 v2 里**只是诊断字段**（顺序由命令流定）；v1 仍按 `(z, 段内序)` 稳定排序。
 * 坐标口径：`device = (logical - viewport.xy) * content_scale`，viewport = 整画布、scale = 1 时与 v1 逐位等价。
 */
class FrameIrBuilder private constructor(
    val widthPx: Int,
    val heightPx: Int,
    private val layout: FrameIrLayout,
) {

    /** v4 帧（默认出厂形态，与历史 golden 逐字节一致）。 */
    constructor(widthPx: Int, heightPx: Int) : this(widthPx, heightPx, FrameIrLayout.V4)

    var generation: Long = 0
    var screenKey: Long = 0
    var backgroundColor: Int = 0xFF000000.toInt()
    var camLeft: Float = 0f
    var camTop: Float = 0f
    var camRight: Float = widthPx.toFloat()
    var camBottom: Float = heightPx.toFloat()

    /** 内容矩形在**逻辑画布**中的原点（逻辑 → 设备映射的起点）。缺省 = 整画布。 */
    var viewportX: Float = 0f
    var viewportY: Float = 0f

    /** 内容矩形尺寸（逻辑单位）。缺省 = 画布尺寸。 */
    var viewportW: Float = widthPx.toFloat()
    var viewportH: Float = heightPx.toFloat()

    /** 逻辑 → 设备像素缩放（DPR 档 = (dpr, dpr)）。缺省 1。 */
    var contentScaleX: Float = 1f
    var contentScaleY: Float = 1f

    /** 上传段（资源池，按 id 键控）：`b.uploads.add(...)` / `addPersistent(...)` / `touch(...)`。 */
    internal val uploads = UploadSection()
    private val quads = ByteBuf()
    private val rects = ByteBuf()
    private val gradients = ByteBuf()
    private val specs = ByteBuf()
    private val textStyles = ByteBuf()
    private val textRuns = ByteBuf()
    private val textStrings = ByteBuf()
    private val rubies = ByteBuf()
    private val commands = FrameIrCommandStream(layout.hasCmds)
    private val dirtyRects = ArrayList<FrameIrDirtyRect>()
    // —— bit0 颜色矩阵块（CAP-70M）——
    private val colorMatrices = ArrayList<FloatArray>()
    private val quadMatrixIndex = ArrayList<Int>()

    /** bit1 尾段：每条带逐格目标前进宽的文本 run（按下标关联；空 = 不写尾段、flags bit1=0）。 */
    private val textAdvances = ArrayList<FrameIrTextAdvance>()

    private var quadCount = 0
    private var rectCount = 0
    private var gradientCount = 0
    private var specCount = 0
    private var textStyleCount = 0
    private var textRunCount = 0
    private var rubyCount = 0

    /**
     * 上传段（`uploads` 元数据 + `upload_data` 像素）：**唯一**拥有上传字节流的对象。
     *
     * 独立成类而不是挂在 builder 上：上传是「按 id 键控的资源池」，与「按画笔序排实例」是
     * 两套完全不同的关注点；把三处上传入口（图集块 / 独立纹理 / 只触摸）收在一起，
     * builder 只负责段序装配，调用方也不需要知道偏移与对齐。
     */
    internal class UploadSection {

        private class Meta(
            val id: Long,
            val w: Int,
            val h: Int,
            val format: Int,
            val span: Span,
            val flags: Int = 0,
        )

        /** 上传数据在 upload_data 段里的偏移与长度。 */
        private class Span(val off: Int, val len: Int)

        private val metas = ArrayList<Meta>()

        /**
         * 上传像素块：**只持调用方像素数组的引用**，不在这里再拷一份 `data` 流。
         *
         * 旧实现先把每个 `pixels` 写进 `ByteBuf data`（翻倍扩容 + 整份复制），编码时再
         * `data.appendTo(out)`、最后 `out.toByteArray()` 又拷一遍 ⇒ 单帧上传数据峰值约 3×。
         * 帧编码在泵线程一次调用内同步完成（`FrameIrPump` 的 encoder 回调），数组在
         * `writeTo` 读完前不会变；调用方（视图帧图缓存 / 脏补丁生产者）都按只读数组传递。
         */
        private val chunks = ArrayList<ByteArray>()

        /** `upload_data` 段累计字节数（每块按 [SECTION_ALIGN] 对齐后计）。 */
        private var dataBytes: Int = 0

        val metaCount: Int get() = metas.size
        val dataSize: Int get() = dataBytes

        /** 图集块（R8 覆盖度 / MSDF / RGBA8 直通）。 */
        fun add(id: Long, w: Int, h: Int, format: Int, pixels: ByteArray) {
            require(w > 0 && h > 0) { "上传尺寸非法：${w}x$h" }
            val bpp = bppOf(format)
            require(pixels.size == w * h * bpp) { "像素长度 ${pixels.size} != $w*$h*$bpp" }
            metas += Meta(id, w, h, format, append(pixels))
        }

        /**
         * **独立纹理**（RGBA8 直通 alpha，不进图集）—— `PRINT_IMG` / 立绘 / CBG 走这条。
         *
         * `id` 用 [FrameIrIds.textureId]（资源名 + 尺寸）；同 id 重传 = 覆盖显存里那张。
         */
        fun addPersistent(id: Long, w: Int, h: Int, pixels: ByteArray) {
            require(w > 0 && h > 0) { "纹理尺寸非法：${w}x$h" }
            require(pixels.size == w * h * RGBA_BPP) { "像素长度 ${pixels.size} != $w*$h*$RGBA_BPP" }
            metas += Meta(id, w, h, FrameIr.FORMAT_RGBA8, append(pixels), FrameIr.UPLOAD_FLAG_PERSISTENT)
        }

        /**
         * 只**触摸**一张已在显存里的独立纹理（零字节，LRU 刷新）。
         *
         * 不触摸的纹理在预算紧张时会被渲染核心按 LRU 淘汰，下次用就得重传整张图。
         */
        fun touch(id: Long) {
            metas += Meta(id, 0, 0, FrameIr.FORMAT_RGBA8, Span(dataBytes, 0), FrameIr.UPLOAD_FLAG_PERSISTENT)
        }

        /**
         * v5 脏补丁上传：元数据记目标纹理全尺寸，像素只装 `x,y,w,h` 矩形。
         *
         * 返回上传下标（供 `DirtyRect.upload_index` 配对）；flags 恒为
         * `PERSISTENT | DIRTY`，目标纹理格式恒 RGBA8（与 Rust `upload_dirty_rgba8` 同源）。
         */
        fun addDirty(patch: FrameIrDirtyPatch): Int {
            require(
                patch.textureWidth > 0 && patch.textureHeight > 0 &&
                    patch.textureWidth <= U16_MAX && patch.textureHeight <= U16_MAX,
            ) {
                "脏补丁目标纹理尺寸非法：${patch.textureWidth}x${patch.textureHeight}"
            }
            require(patch.x >= 0 && patch.y >= 0 && patch.w > 0 && patch.h > 0) {
                "脏补丁矩形非法：x=${patch.x} y=${patch.y} w=${patch.w} h=${patch.h}"
            }
            require(
                patch.x <= U16_MAX && patch.y <= U16_MAX &&
                    patch.w <= U16_MAX && patch.h <= U16_MAX,
            ) {
                "脏补丁矩形超出 u16：x=${patch.x} y=${patch.y} w=${patch.w} h=${patch.h}"
            }
            require(patch.x + patch.w <= patch.textureWidth && patch.y + patch.h <= patch.textureHeight) {
                "脏补丁矩形超出纹理 ${patch.textureWidth}x${patch.textureHeight}"
            }
            require((patch.flags and FrameIr.DIRTY_FLAG_MERGE_ADJACENT.inv()) == 0) {
                "脏矩形 flags=${patch.flags} 含未定义位"
            }
            require(patch.pixels.size.toLong() == patch.w.toLong() * patch.h * RGBA_BPP) {
                "脏补丁像素长度 ${patch.pixels.size} != ${patch.w}*${patch.h}*$RGBA_BPP"
            }
            val index = metas.size
            metas += Meta(
                id = patch.id,
                w = patch.textureWidth,
                h = patch.textureHeight,
                format = FrameIr.FORMAT_RGBA8,
                span = append(patch.pixels),
                flags = FrameIr.UPLOAD_FLAG_PERSISTENT or FrameIr.UPLOAD_FLAG_DIRTY,
            )
            return index
        }

        /** 编码前校验：每条脏矩形与一条 DIRTY 上传 1:1 配对，且区间/像素长度合法。 */
        fun validateDirty(rects: List<FrameIrDirtyRect>) {
            val seen = BooleanArray(metas.size)
            for ((i, r) in rects.withIndex()) {
                require(r.uploadIndex in metas.indices) {
                    "脏矩形 $i 的 upload_index=${r.uploadIndex} 越界（共 ${metas.size} 条上传）"
                }
                require(!seen[r.uploadIndex]) { "脏矩形 $i 的 upload_index=${r.uploadIndex} 重复" }
                require(r.pad == 0) { "脏矩形 $i 的 pad=${r.pad} 必须为 0" }
                require((r.flags and FrameIr.DIRTY_FLAG_MERGE_ADJACENT.inv()) == 0) {
                    "脏矩形 $i 的 flags=${r.flags} 含未定义位"
                }
                require(r.w > 0 && r.h > 0) { "脏矩形 $i 尺寸非法：${r.w}x${r.h}" }
                val meta = metas[r.uploadIndex]
                val isDirty = (meta.flags and FrameIr.UPLOAD_FLAG_DIRTY) != 0
                require(
                    isDirty &&
                        (meta.flags and FrameIr.UPLOAD_FLAG_PERSISTENT) != 0 &&
                        meta.format == FrameIr.FORMAT_RGBA8,
                ) { "脏矩形 $i 的目标上传 ${r.uploadIndex} 必须为 PERSISTENT|DIRTY 的 RGBA8" }
                require(r.x + r.w <= meta.w && r.y + r.h <= meta.h) {
                    "脏矩形 $i [$r.x,+$r.w) x [$r.y,+$r.h) 超出上传 ${r.uploadIndex} 的 ${meta.w}x${meta.h}"
                }
                require(meta.span.len.toLong() == r.w.toLong() * r.h * RGBA_BPP) {
                    "脏矩形 $i 像素长度 ${meta.span.len} != ${r.w}*${r.h}*$RGBA_BPP"
                }
                seen[r.uploadIndex] = true
            }
            for ((i, meta) in metas.withIndex()) {
                if ((meta.flags and FrameIr.UPLOAD_FLAG_DIRTY) != 0) {
                    require(seen[i]) { "DIRTY 上传 $i 缺少对应的脏矩形" }
                }
            }
        }

        /** 先写全部元数据，再写像素区（段序由 [FrameIrBuilder.encode] 装配）。 */
        fun writeTo(out: ByteBuf) {
            for (m in metas) {
                out.le64(m.id)
                out.le16(m.w)
                out.le16(m.h)
                out.write(m.format)
                out.write(m.flags and BYTE_MASK)
                out.le16(0)
                out.le32(m.span.off)
                out.le32(m.span.len)
            }
            for (c in chunks) {
                out.write(c)
                var pad = c.size % SECTION_ALIGN
                if (pad != 0) {
                    pad = SECTION_ALIGN - pad
                    for (i in 0 until pad) out.write(0)
                }
            }
        }

        /** 记下像素数组的引用与对齐后的段内偏移（不复制字节；段内布局与旧 `data` 流逐字节相同）。 */
        private fun append(pixels: ByteArray): Span {
            val off = dataBytes
            val pad = (SECTION_ALIGN - pixels.size % SECTION_ALIGN) % SECTION_ALIGN
            dataBytes += pixels.size + pad
            chunks += pixels
            return Span(off, pixels.size)
        }
    }

    /** 纹理四边形实例。`flags` 见 [FrameIr.QUAD_FLAG_TEX_STANDALONE] / [FrameIr.QUAD_FLAG_GRADIENT]。 */
    fun quad(spec: QuadInstSpec): FrameIrBuilder {
        val index = quadCount
        quads.le64(spec.id)
        quads.le32(spec.dst.x.toRawBits())
        quads.le32(spec.dst.y.toRawBits())
        quads.le32(spec.dst.w.toRawBits())
        quads.le32(spec.dst.h.toRawBits())
        quads.le32(spec.uv.x.toRawBits())
        quads.le32(spec.uv.y.toRawBits())
        quads.le32(spec.uv.w.toRawBits())
        quads.le32(spec.uv.h.toRawBits())
        quads.le32(spec.colorArgb)
        quads.le16(spec.z.toInt())
        quads.write(spec.flags and BYTE_MASK)
        quads.write(spec.blend and BYTE_MASK)
        writeClip(quads, layout, spec.clip)
        quadMatrixIndex += registerColorMatrix(spec.colorMatrix)
        quadCount++
        commands.draw(FrameIr.CMD_OP_QUAD, index)
        return this
    }

    /**
     * 登记一条颜色矩阵并返回表内下标；恒等 / null / 长度非 20 返回 [FrameIr.MATRIX_INDEX_NONE]。
     * 位模式全等的矩阵按首次出现顺序去重。
     */
    private fun registerColorMatrix(matrix: FloatArray?): Int {
        val slot = when {
            matrix == null || matrix.size != FrameIr.COLOR_MATRIX_FLOATS || isIdentityMatrix(matrix) ->
                FrameIr.MATRIX_INDEX_NONE
            else -> {
                val existing = colorMatrices.indexOfFirst { it.contentEquals(matrix) }
                if (existing >= 0) {
                    existing
                } else {
                    require(colorMatrices.size < FrameIr.MAX_COLOR_MATRICES) {
                        "颜色矩阵条数超过上限 ${FrameIr.MAX_COLOR_MATRICES}"
                    }
                    colorMatrices += matrix.copyOf()
                    colorMatrices.size - 1
                }
            }
        }
        return slot
    }

    private fun isIdentityMatrix(m: FloatArray): Boolean =
        FrameIr.IDENTITY_DIAGONAL.all { m[it] == FrameIr.IDENTITY_SCALE } &&
            m.indices.all { k -> k in FrameIr.IDENTITY_DIAGONAL || m[k] == 0f }

    /** 纯色矩形实例。`clip` 是画布空间圆角盒（[Clip.NONE] = 不裁剪）。 */
    fun rect(r: FloatRect, colorArgb: Int, z: Short = 0, clip: Clip = Clip.NONE): FrameIrBuilder {
        val index = rectCount
        rects.le32(r.x.toRawBits())
        rects.le32(r.y.toRawBits())
        rects.le32(r.w.toRawBits())
        rects.le32(r.h.toRawBits())
        rects.le32(colorArgb)
        rects.le16(z.toInt())
        rects.write(0)
        rects.write(0)
        rects.le32(0) // gradient_off
        rects.le32(0) // gradient_count
        writeClip(rects, layout, clip)
        rectCount++
        commands.draw(FrameIr.CMD_OP_RECT, index)
        return this
    }

    /** 追加一条 v4 文本样式（64 B），返回 style_id。 */
    fun textStyle(spec: TextStyleSpec): Int {
        val index = textStyleCount
        textStyles.le32(spec.fontId.toInt())
        textStyles.le16(spec.sizeQ)
        textStyles.le16(spec.weight)
        textStyles.le16(spec.letterSpacingQ)
        textStyles.le16(spec.lineHeightQ)
        textStyles.le32(spec.featuresOn.toInt())
        textStyles.le32(spec.featuresOff.toInt())
        textStyles.write(spec.lang)
        textStyles.write(spec.script)
        textStyles.le32(spec.flags.toInt())
        textStyles.write(spec.align)
        textStyles.write(spec.wrap)
        textStyles.le16(spec.maxLines)
        textStyles.le16(spec.firstIndentQ)
        textStyles.le16(spec.hangingIndentQ)
        textStyles.write(spec.outlinePx)
        textStyles.write(spec.glowPx)
        textStyles.write(spec.shadowDx and BYTE_MASK)
        textStyles.write(spec.shadowDy and BYTE_MASK)
        textStyles.le32(spec.outlineColor.toInt())
        textStyles.le32(spec.shadowColor.toInt())
        textStyles.le16(spec.tabStopQ)
        textStyles.le16(spec.pad0)
        textStyles.le32(spec.extra.toInt())
        textStyles.le32(spec.pad1.toInt())
        textStyleCount++
        return index
    }

    /** 追加一条 v4 文本 run（60 B，尾部 clip），返回 run 下标；同步写 `CMD_OP_TEXT` 命令。 */
    fun textRun(spec: TextRunSpec): Int {
        val index = textRunCount
        for (v in spec.box) textRuns.le32(v.toRawBits())
        textRuns.le32(spec.strOff.toInt())
        textRuns.le32(spec.strLen.toInt())
        textRuns.le32(spec.styleId.toInt())
        textRuns.le32(spec.colorArgb.toInt())
        textRuns.le16(spec.flags)
        textRuns.le16(spec.pad)
        textRuns.le32(spec.pad2.toInt())
        writeTextClip(textRuns, spec.clip)
        textRunCount++
        commands.draw(FrameIr.CMD_OP_TEXT, index)
        return index
    }

    /**
     * 登记一条文本 run 的逐格目标前进宽（物理 px，码点序与该 run 文本一致；CAP-51/54）。
     *
     * 非空登记时编码器才置头部 `flags` bit1 并在既有段之后追加自描述尾段；空切片等价未登记。
     * `runIndex` 必须是 [`textRun`] 刚返回的下标。
     */
    fun textAdvances(runIndex: Int, advances: FloatArray) {
        require(runIndex in 0 until textRunCount) { "textAdvances runIndex=$runIndex 越界" }
        require(advances.size <= FrameIr.MAX_TEXT_ADV_PER_RUN) {
            "单条 run advances 个数 ${advances.size} 超过上限 ${FrameIr.MAX_TEXT_ADV_PER_RUN}"
        }
        require(textAdvances.size < FrameIr.MAX_TEXT_ADV_RUNS) {
            "带 advances 的 run 条数超过上限 ${FrameIr.MAX_TEXT_ADV_RUNS}"
        }
        if (advances.isNotEmpty()) textAdvances += FrameIrTextAdvance(runIndex, advances)
    }

    /** 把一段 UTF-8 追加进字符串池，返回 `(off, len)`。 */
    fun pushText(text: String): Pair<Long, Long> {
        val bytes = text.encodeToByteArray()
        val off = textStrings.size.toLong()
        textStrings.write(bytes)
        return off to bytes.size.toLong()
    }

    /** 追加一条注音（24 B）。本轮 ruby 不实现，保留线格式。 */
    fun ruby(spec: RubySpec): Int {
        val index = rubyCount
        rubies.le32(spec.runIndex.toInt())
        rubies.le32(spec.baseOff.toInt())
        rubies.le32(spec.baseLen.toInt())
        rubies.le32(spec.annoOff.toInt())
        rubies.le32(spec.annoLen.toInt())
        rubies.le16(spec.sizePermille)
        rubies.le16(spec.pad)
        rubyCount++
        return index
    }

    /**
     * 开一个组：直到对应 [endLayer] 的实例都乘上 `opacity/255`，`flags` 带
     * [FrameIr.GROUP_FLAG_ADDITIVE] 时整组按加色叠加（片元输出 alpha = 0）；带
     * [FrameIr.GROUP_FLAG_SRC_PREMULTIPLIED] 时声明的 rgb 已预乘（渲染侧只透传）。
     *
     * 组是命令流概念，不进实例缓冲 —— 「整组加光」不需要改每一行 quad。
     * v1 没有命令流：调用即失败（不静默丢弃）。
     */
    fun beginLayer(opacity: Int, flags: Int = 0, groupId: Int = 0): FrameIrBuilder {
        require(layout.hasCmds) { "FrameIR v1 没有命令流：组只能出现在 v2 帧" }
        commands.push(opacity, flags, groupId)
        return this
    }

    /** 关一个组（与 [beginLayer] 成对；渲染侧读到未闭合即整帧丢弃）。 */
    fun endLayer(): FrameIrBuilder {
        require(layout.hasCmds) { "FrameIR v1 没有命令流：组只能出现在 v2 帧" }
        commands.pop()
        return this
    }

    /**
     * v5：追加一条 RGBA8 脏补丁上传及对应脏矩形，返回上传下标。
     *
     * 仅 [v5] 构建器可用；v4 构建器调用即失败（默认路径不接受脏段）。
     */
    fun uploadDirtyRgba8(patch: FrameIrDirtyPatch): Int {
        require(layout.hasDirty) { "脏段只在 FrameIR v5 帧有效（用 FrameIrBuilder.v5）" }
        require(dirtyRects.size < FrameIr.MAX_DIRTY_RECTS) {
            "脏矩形条数超过上限 ${FrameIr.MAX_DIRTY_RECTS}"
        }
        val uploadIndex = uploads.addDirty(patch)
        dirtyRects += FrameIrDirtyRect(uploadIndex, patch.x, patch.y, patch.w, patch.h, patch.flags)
        return uploadIndex
    }

    /** v5：追加一条显式脏矩形（`upload_index` 必须与一条 DIRTY 上传配对）。 */
    fun dirtyRect(rect: FrameIrDirtyRect): FrameIrBuilder {
        require(layout.hasDirty) { "脏段只在 FrameIR v5 帧有效（用 FrameIrBuilder.v5）" }
        require(dirtyRects.size < FrameIr.MAX_DIRTY_RECTS) {
            "脏矩形条数超过上限 ${FrameIr.MAX_DIRTY_RECTS}"
        }
        require(rect.uploadIndex >= 0) { "脏矩形 upload_index 非法：${rect.uploadIndex}" }
        require(
            rect.x in 0..U16_MAX && rect.y in 0..U16_MAX && rect.w in 1..U16_MAX && rect.h in 1..U16_MAX,
        ) { "脏矩形字段超出 u16：$rect" }
        require(rect.pad == 0) { "脏矩形 pad=${rect.pad} 必须为 0" }
        require((rect.flags and FrameIr.DIRTY_FLAG_MERGE_ADJACENT.inv()) == 0) {
            "脏矩形 flags=${rect.flags} 含未定义位"
        }
        dirtyRects += rect
        return this
    }

    fun totalBytes(): Int {
        val pre = layout.headerSize + uploads.metaCount * FrameIr.UPLOAD_META_SIZE + uploads.dataSize +
            quadCount * layout.quadSize + rectCount * layout.rectSize +
            gradientCount * FrameIr.GRADIENT_STOP_SIZE + specCount * FrameIr.SPEC_SIZE +
            commands.count * FrameIr.CMD_SIZE +
            textStyleCount * FrameIr.TEXT_STYLE_SIZE + textRunCount * FrameIr.TEXT_RUN_SIZE +
            textStrings.size + rubyCount * FrameIr.RUBY_SIZE +
            if (layout.hasDirty) dirtyRects.size * FrameIr.DIRTY_RECT_SIZE else 0
        val afterMatrix = pre + colorMatrixTailBytes(pre, colorMatrices.size, quadMatrixIndex.size)
        return afterMatrix + textAdvancesTailBytes(afterMatrix, textAdvances)
    }

    fun encode(): ByteArray {
        if (layout.hasDirty) uploads.validateDirty(dirtyRects)
        val cmdCount = commands.count
        val out = ByteBuf(totalBytes(), exactCapacity = true)
        out.le32(FrameIr.MAGIC)
        out.le16(version)
        out.le16(
            (if (colorMatrices.isNotEmpty()) FrameIr.MATRIX_FLAG_BIT else 0) or
                (if (textAdvances.isNotEmpty()) FrameIr.HEADER_FLAG_TEXT_ADVANCES else 0),
        )
        out.le64(generation)
        out.le64(screenKey)
        out.le32(widthPx)
        out.le32(heightPx)
        out.le32(backgroundColor)
        out.le32(camLeft.toRawBits())
        out.le32(camTop.toRawBits())
        out.le32(camRight.toRawBits())
        out.le32(camBottom.toRawBits())
        out.le32(uploads.metaCount)
        out.le32(0) // n_glyphs：v4 恒 0（字形是渲染内部产物）
        out.le32(quadCount)
        out.le32(rectCount)
        out.le32(gradientCount)
        out.le32(uploads.dataSize)
        out.le32(specCount)
        out.le32(0) // n_fonts
        out.le32(textRunCount) // reserved0 = n_text_runs
        out.le32(textStyleCount) // reserved1 = n_text_styles
        out.le32(textStrings.size) // reserved2 = text_bytes
        if (layout.hasCmds) {
            out.le32(viewportX.toRawBits())
            out.le32(viewportY.toRawBits())
            out.le32(viewportW.toRawBits())
            out.le32(viewportH.toRawBits())
            out.le32(contentScaleX.toRawBits())
            out.le32(contentScaleY.toRawBits())
            out.le32(cmdCount)
            out.le32(rubyCount) // reserved3 = n_ruby
        }
        if (layout.hasDirty) {
            out.le32(dirtyRects.size) // n_dirty
            out.le32(0) // dirty_flags（当前写入恒 0）
            out.le64(0L) // reserved4（必须为 0）
        }
        check(out.size == layout.headerSize) { "header ${out.size} != ${layout.headerSize}" }

        uploads.writeTo(out)
        quads.appendTo(out)
        rects.appendTo(out)
        gradients.appendTo(out)
        specs.appendTo(out)
        commands.appendTo(out)
        textStyles.appendTo(out)
        textRuns.appendTo(out)
        textStrings.appendTo(out)
        rubies.appendTo(out)
        if (layout.hasDirty) {
            for (r in dirtyRects) {
                out.le32(r.uploadIndex)
                out.le16(r.x)
                out.le16(r.y)
                out.le16(r.w)
                out.le16(r.h)
                out.le16(r.flags)
                out.le16(r.pad)
            }
        }
        // 可选尾段统一顺序：bit0 颜色矩阵块在前，bit1 文本 advances 尾段在后。
        writeColorMatrixTail(out, colorMatrices, quadMatrixIndex)
        writeTextAdvancesTail(out, textAdvances)
        check(out.size == totalBytes()) { "frame ${out.size} != ${totalBytes()}" }
        // 精确分配时容量 == 有效长度：直接交出底层数组，不再整帧再拷一份（见 ByteBuf.releaseArray）。
        return out.releaseArray()
    }

    private val version: Int
        get() = when (layout) {
            FrameIrLayout.V4 -> FrameIr.VERSION_V4
            FrameIrLayout.V5 -> FrameIr.VERSION
        }

    companion object {
        private const val BYTE_MASK = 0xFF
        private const val U16_MAX = 0xFFFF

        /** 显式构建 v5 帧（144 B 头 + 尾部脏矩形段）。 */
        fun v5(widthPx: Int, heightPx: Int): FrameIrBuilder =
            FrameIrBuilder(widthPx, heightPx, FrameIrLayout.V5)
    }
}

/** 每像素字节数：与 Rust `AtlasFormat::bpp()` 同表（RGBA8 4 / R8 1 / MSDF 3）。 */
private fun bppOf(format: Int): Int = when (format) {
    FrameIr.FORMAT_RGBA8 -> RGBA_BPP
    FrameIr.FORMAT_R8 -> R8_BPP
    FrameIr.FORMAT_MSDF -> MSDF_BPP
    else -> throw IllegalArgumentException("未知上传格式：$format")
}

/**
 * v2 实例尾部：clip 四边 + 半径（5×f32）+ u32 补齐。
 *
 * v1 布局没有这段（Rust 解码侧对 v1 填 [Clip.NONE]，编码侧写不到字节），所以**唯一**按版本
 * 分叉的地方就在这里：v1 直接不出字节，三个实例写入点无条件调用本函数。
 */
private fun writeClip(buf: ByteBuf, layout: FrameIrLayout, clip: Clip) {
    if (!layout.hasCmds) return
    buf.le32(clip.x0.toRawBits())
    buf.le32(clip.y0.toRawBits())
    buf.le32(clip.x1.toRawBits())
    buf.le32(clip.y1.toRawBits())
    buf.le32(clip.radius.toRawBits())
    buf.le32(0)
}

/** v4 文本 run 尾部 20 B：`x0,y0,x1,y1,radius` 五个 f32（与实例 clip 同口径）。 */
private fun writeTextClip(buf: ByteBuf, clip: Clip) {
    buf.le32(clip.x0.toRawBits())
    buf.le32(clip.y0.toRawBits())
    buf.le32(clip.x1.toRawBits())
    buf.le32(clip.y1.toRawBits())
    buf.le32(clip.radius.toRawBits())
}

/** bit0 颜色矩阵块字节数（无矩阵 = 0；含对齐填充 + `u32 count` + 矩阵表 + quad 下标表）。 */
internal fun colorMatrixTailBytes(base: Int, matrixCount: Int, quadCount: Int): Int {
    if (matrixCount == 0) return 0
    val pad = (FrameIr.MATRIX_BLOCK_ALIGN - base % FrameIr.MATRIX_BLOCK_ALIGN) % FrameIr.MATRIX_BLOCK_ALIGN
    return pad + FrameIr.U32_BYTES + matrixCount * FrameIr.COLOR_MATRIX_SIZE +
        quadCount * FrameIr.U32_BYTES
}

/** bit0 颜色矩阵块写出：与 [colorMatrixTailBytes] 同源，供 builder 与 `encodeDecoded` 共用。 */
internal fun writeColorMatrixTail(
    out: ByteBuf,
    matrices: List<FloatArray>,
    quadMatrixIndices: List<Int>,
) {
    if (matrices.isEmpty()) return
    val pad = (FrameIr.MATRIX_BLOCK_ALIGN - out.size % FrameIr.MATRIX_BLOCK_ALIGN) % FrameIr.MATRIX_BLOCK_ALIGN
    repeat(pad) { out.write(0) }
    out.le32(matrices.size)
    for (m in matrices) {
        for (v in m) out.le32(v.toRawBits())
    }
    for (idx in quadMatrixIndices) out.le32(idx)
}

/** bit1 尾段字节数：块起点对齐 4 B（pad 取决于尾段前总长度 [base]）+ `u32 n` + 条目体。 */
internal fun textAdvancesTailBytes(base: Int, entries: List<FrameIrTextAdvance>): Int {
    if (entries.isEmpty()) return 0
    val body = ADV_COUNT_FIELD_BYTES +
        entries.sumOf { ADV_ENTRY_HEADER_BYTES + it.advances.size * ADV_F32_BYTES }
    val pad = (SECTION_ALIGN - base % SECTION_ALIGN) % SECTION_ALIGN
    return pad + body
}

/** bit1 尾段写出：与 [textAdvancesTailBytes] 同源，供 builder 与 `encodeDecoded` 共用。 */
internal fun writeTextAdvancesTail(out: ByteBuf, entries: List<FrameIrTextAdvance>) {
    if (entries.isEmpty()) return
    val pad = (SECTION_ALIGN - out.size % SECTION_ALIGN) % SECTION_ALIGN
    repeat(pad) { out.write(0) }
    out.le32(entries.size)
    for (entry in entries) {
        out.le32(entry.runIndex)
        out.le32(entry.advances.size)
        for (v in entry.advances) out.le32(v.toRawBits())
    }
}

object FrameIr {
    const val MAGIC: Int = 0x46524757

    /** 当前协议版本：v5（脏矩形段）；默认写路径仍是 [VERSION_V4]。 */
    const val VERSION: Int = 5

    /** v4：历史 golden 与默认写路径的版本号（128 B 头，无脏段）。 */
    const val VERSION_V4: Int = 4

    /** 历史版本常量：解码器只用于 fail-closed 报错。 */
    const val VERSION_V1: Int = 1
    const val VERSION_V2: Int = 2
    const val VERSION_V3: Int = 3

    const val HEADER_SIZE_V1: Int = 96
    const val HEADER_SIZE_V4: Int = 128
    const val HEADER_SIZE: Int = 144
    const val UPLOAD_META_SIZE: Int = 24
    const val DIRTY_RECT_SIZE: Int = 16

    /** v5 脏矩形条数上限（与 Rust `MAX_DIRTY_RECTS` 同值）。 */
    const val MAX_DIRTY_RECTS: Int = 4096

    /** 帧头 `flags` bit0：quad 颜色矩阵扩展块存在位（与 Rust `MATRIX_FLAG_BIT` 同位）。 */
    const val MATRIX_FLAG_BIT: Int = 1

    /** 一条颜色矩阵的 f32 个数（4 行 × 5 列）。 */
    const val COLOR_MATRIX_FLOATS: Int = 20

    /** 4×5 颜色矩阵的行数与列数。 */
    const val COLOR_MATRIX_ROWS: Int = 4
    const val COLOR_MATRIX_COLS: Int = 5

    /** 一条颜色矩阵在帧内的字节长度（20 × f32 LE）。 */
    const val COLOR_MATRIX_SIZE: Int = COLOR_MATRIX_FLOATS * 4

    /** 单帧颜色矩阵条数硬上限（与 Rust `MAX_COLOR_MATRICES` 同值）。 */
    const val MAX_COLOR_MATRICES: Int = 4096

    /** 颜色矩阵块的段间对齐字节数。 */
    const val MATRIX_BLOCK_ALIGN: Int = 4

    /** 一个 u32 计数 / 下标表项的字节宽度。 */
    const val U32_BYTES: Int = 4

    /** quad 矩阵下标侧表的「无矩阵」哨兵值（u32 全 1，与 Rust `MATRIX_INDEX_NONE` 同值）。 */
    const val MATRIX_INDEX_NONE: Int = 0xFFFFFFFF.toInt()

    /** 4×5 恒等矩阵对角元在 20 元扁平数组中的下标。 */
    val IDENTITY_DIAGONAL = IntArray(COLOR_MATRIX_ROWS) { it * (COLOR_MATRIX_COLS + 1) }

    /** 恒等矩阵对角元取值。 */
    const val IDENTITY_SCALE: Float = 1f
    const val GLYPH_INST_SIZE_V1: Int = 32
    const val QUAD_INST_SIZE_V1: Int = 48
    const val RECT_INST_SIZE_V1: Int = 32
    const val GLYPH_INST_SIZE: Int = 56
    const val QUAD_INST_SIZE: Int = 72
    const val RECT_INST_SIZE: Int = 56
    const val GRADIENT_STOP_SIZE: Int = 8
    const val SPEC_SIZE: Int = 24
    const val CMD_SIZE: Int = 16

    /** §17.3 文本样式表条目定长 64 B。 */
    const val TEXT_STYLE_SIZE: Int = 64

    /** §17.4 文本 run 定长 60 B（v3 的 40 B + 尾部 20 B clip）。 */
    const val TEXT_RUN_SIZE: Int = 60

    /** §17.5 注音条目定长 24 B。 */
    const val RUBY_SIZE: Int = 24

    /** 头部 `flags` bit1：文本逐格目标前进宽可选尾段存在（CAP-51/54）；bit0 归另一 lane。 */
    const val HEADER_FLAG_TEXT_ADVANCES: Int = 1 shl 1

    /** 单帧带 advances 的文本 run 条数上限（与 Rust `MAX_TEXT_ADV_RUNS` 同值）。 */
    const val MAX_TEXT_ADV_RUNS: Int = 4096

    /** 单条 run advances 个数上限（与 Rust `MAX_TEXT_ADV_PER_RUN` 同值）。 */
    const val MAX_TEXT_ADV_PER_RUN: Int = 4096

    /** v3 文本样式 flags（§17.3，位次冻结）。 */
    const val TEXT_STYLE_FLAG_ITALIC: Int = 1 shl 0
    const val TEXT_STYLE_FLAG_UNDERLINE: Int = 1 shl 1
    const val TEXT_STYLE_FLAG_STRIKETHROUGH: Int = 1 shl 2
    const val TEXT_STYLE_FLAG_OVERLINE: Int = 1 shl 3
    const val TEXT_STYLE_FLAG_ELLIPSIS: Int = 1 shl 4
    const val TEXT_STYLE_FLAG_VERTICAL: Int = 1 shl 5
    const val TEXT_STYLE_FLAG_RTL: Int = 1 shl 6
    const val TEXT_STYLE_FLAG_JUSTIFY: Int = 1 shl 7
    const val TEXT_STYLE_FLAG_BALANCE: Int = 1 shl 8
    const val TEXT_STYLE_FLAG_PRETTY: Int = 1 shl 9
    /**
     * `TextStyle.extra` 保留字段 bit0：把单字形 run 的覆盖图横向缩放到文本盒宽
     * （等价旧 Canvas `textScaleX`；`box.w` 是目标前进像素宽）。
     */
    const val TEXT_STYLE_EXTRA_FIT_BOX: Int = 1 shl 0

    /**
     * `TextStyle.extra` bit1：请求 LCD RGB 亚像素字形。
     *
     * 打开后 Rust 文本引擎用 swash `Format::Subpixel` 生成三通道覆盖率，渲染端走独立
     * LCD 混合管线（逐通道 `dst * (1 - cov) + color * cov`）。默认关闭，保持与旧 Canvas
     * 灰度抗锯齿逐像素同口径；只在需要更高横向文字清晰度的界面显式开启。
     */
    const val TEXT_STYLE_EXTRA_LCD_SUBPIXEL: Int = 1 shl 1

    /** v3 文本 run flags（§17.4）：bit0 = 渲染侧负责断行；0 = 编码侧已断好。 */
    const val TEXT_RUN_FLAG_WRAP: Int = 1 shl 0

    /** 实例 flags：`x,y` 是笔位/基线而非位图左上角。 */
    const val GLYPH_FLAG_BASELINE: Int = 1 shl 3

    /** 实例 flags：该字形来自 SDF 生成（描边/发光阈值分支）。 */
    const val GLYPH_FLAG_SDF: Int = 1 shl 1

    /** 上传 flags：独立纹理（图片/立绘/CBG），不进图集；零字节条目 = 仅触摸。 */
    const val UPLOAD_FLAG_PERSISTENT: Int = 1

    /** v5 上传 flags：脏补丁（必须同时带 PERSISTENT，格式为 RGBA8）。 */
    const val UPLOAD_FLAG_DIRTY: Int = 1 shl 1

    /** v5 脏矩形 flags：相邻矩形可合并提示（协议层不合并，只允许此位）。 */
    const val DIRTY_FLAG_MERGE_ADJACENT: Int = 1 shl 0

    /** 四边形 flags：`id` 指独立纹理而非图集块。 */
    const val QUAD_FLAG_TEX_STANDALONE: Int = 1

    /**
     * 四边形 flags：**两停点线性渐变**，不采样任何纹理（`id` 无意义）。
     *
     * 字段借用口径（容器布局不变，只加语义）：
     * - `colorArgb` = 起点色（alpha 即该段起点的不透明度）；
     * - `uv.x/.y/.z` = 终点色 R/G/B（0..1）；`uv.w` = 轴（0 = 左→右，1 = 上→下）；
     * - `blend` 字节 = 终点 alpha（0..255）—— v1 四边形布局里的预留字节，渐变之外恒 0。
     *
     * 为什么用四边形而不是 `rects` 段里预留的 gradient 段：渐变条在语料里是
     * 「上百个 1 单位小矩形」折成的一条带、停点 ≤16（`HtmlRunFlatten.GRADIENT_STOPS`），
     * 按「相邻停点一段」拆成 ≤15 个两停点四边形，既复用现成的 z 排序 / 批次 / 纹理 run，
     * 又不需要为可变长停点表引入 storage buffer；逐列 1px 填充（老路径）在上百列时
     * 是上百个实例，反而最贵。
     */
    const val QUAD_FLAG_GRADIENT: Int = 2

    /**
     * 四边形 flags：**圆角纯色块**，不采样任何纹理（`id` 无意义）。
     *
     * 字段借用口径（容器布局不变）：
     * - `colorArgb` = 填充色；
     * - `uv` = 四角半径（像素），线序 **(TL, TR, BL, BR)** —— 与 `shader.wgsl` mode 6 的取法一致
     *   （`lr = select(vec2(stop.x, stop.z), vec2(stop.y, axis), lpos.x > .5)`，
     *   `rad = select(lr.x, lr.y, lpos.y > .5)`）。注意 `DivOverlayPlanner` 的
     *   `radiusPx` 是 CSS 序 **LT/RT/RB/LB**，发射时必须重排为 TL/TR/BL/BR。
     *
     * 渲染核心按「局部坐标 → 盒距离场」做 1 px 抗锯齿，不逐角拆三角形：二游 UI 的
     * 圆角卡片 / 弹窗 / 按钮底都靠这一条（见 `crates/canvas/src/shader.wgsl` mode 6）。
     */
    const val QUAD_FLAG_ROUNDED: Int = 4

    /**
     * 绕矩形中心旋转：`blend` 字节编码 0..255 → 0..2π（0 = 不旋转）。
     * 与 `GRADIENT` 互斥（后者占用 `blend` 存终点 alpha）；可用于纯色/圆角/纹理四边形。
     */
    const val QUAD_FLAG_ROTATE: Int = 8

    /**
     * CAP-42：独立纹理按最近邻采样（像素风 / 1:1 贴图档）；未置位仍走双线性 + 三线性 mip。
     * 只对 [QUAD_FLAG_TEX_STANDALONE] 有意义。
     */
    const val QUAD_FLAG_NEAREST: Int = 16

    /** 上传格式。 */
    const val FORMAT_RGBA8: Int = 0
    const val FORMAT_R8: Int = 1

    /**
     * MSDF（多通道距离场）：RGB 三通道各带一组边的距离，**无 alpha**（3 B/px）。
     *
     * 解码必须在着色器里取**三通道中值**再用屏幕空间导数归一（mode::MSDF）—— 只取单通道
     * 会在笔画交接处塌角。3 B/px 与 RGBA8 的 4 B/px 不同，上传校验按 [FORMAT_MSDF] 分档。
     */
    const val FORMAT_MSDF: Int = 2

    /** 命令流操作码（16 B/条，v2）。 */
    const val CMD_OP_GLYPH: Int = 0
    const val CMD_OP_QUAD: Int = 1
    const val CMD_OP_RECT: Int = 2
    const val CMD_OP_PUSH_GROUP: Int = 3
    const val CMD_OP_POP_GROUP: Int = 4

    /** v4 文本段：`text_runs[index]`（§17.6 z 序交错，文本纳入命令流画笔序）。 */
    const val CMD_OP_TEXT: Int = 5

    /** `PUSH_GROUP` flags：加色混合（片元输出 alpha = 0 ⇒ `dst' = c + dst`）。 */
    const val GROUP_FLAG_ADDITIVE: Int = 1 shl 0

    /** `PUSH_GROUP` flags：编码侧已把 rgb 乘过 alpha（离屏预合成好的整层），渲染侧只透传。 */
    const val GROUP_FLAG_SRC_PREMULTIPLIED: Int = 1 shl 1
}
