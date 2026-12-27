package com.kotera.port.render.ir

/**
 * FrameIR 解码失败（fail-closed）：magic / 版本 / 段长越界 / 上传区间 / 命令流任一不合法即整帧拒收。
 *
 * 继承 [IllegalArgumentException]：帧载荷不合法与「调用参数不合法」归同一档，调用方不需要为
 * 格式错误单开 catch 分支；但**绝不静默截断、绝不跳过坏段** —— 半帧上屏比不画更糟。
 */
class FrameIrFormatException(message: String) : IllegalArgumentException(message)

private const val TAG_BYTES = 4
private const val BOX_FLOATS = 4

/**
 * 帧头：`version`/`flags` + 代际键 + [FrameCanvas] + [FrameSectionCounts]。
 *
 * 头里给出的计数是**线格式读数**（u32 域，故用 [Long]）：它既描述段长，也是调用方核对
 * 「解码出的列表长度」的依据；列表本身另行暴露在 [DecodedFrame]。
 */
data class FrameHeader(
    val version: Int,
    val flags: Int,
    val generation: Long,
    val screenKey: Long,
    val canvas: FrameCanvas,
    val counts: FrameSectionCounts,
)

/**
 * 画布 / 相机 / 视口 / 缩放：逻辑坐标 → 设备像素的全部输入。
 *
 * v1 帧由解码器补缺省：`viewport = (0, 0, canvasW, canvasH)`、`contentScale = (1, 1)` ——
 * 与 v1 的「整画布、无缩放」语义逐位等价。
 */
data class FrameCanvas(
    val widthPx: Int,
    val heightPx: Int,
    val backgroundColor: Int,
    val camera: FrameCamera,
    val viewport: FloatRect,
    val contentScale: FrameScale,
)

/** 相机可见矩形（设备空间，`left/top/right/bottom`）。 */
data class FrameCamera(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
)

/** 逻辑 → 设备像素缩放（DPR 档 = 两值相等）。 */
data class FrameScale(val x: Float, val y: Float)

/** 各段元素计数（`uploadBytes` = `upload_data` 段字节数，含 4 B 对齐补齐）。 */
data class FrameSectionCounts(
    val uploads: Long,
    val uploadBytes: Long,
    val fonts: Long,
    val commands: Long,
    val instances: FrameInstanceCounts,
    // —— v3 文本四段计数（§17.1 启用 reserved0..3；v1/v2 恒 0）——
    val textRuns: Long = 0,
    val textStyles: Long = 0,
    val textBytes: Long = 0,
    val rubies: Long = 0,
    // —— v5 脏段（v4 恒 0）——
    val dirtyRects: Long = 0,
    val dirtyFlags: Long = 0,
    val reserved4: Long = 0,
)

/** 实例段计数（v1 的 `gradients` 恒 0，`specs` 两版共用 24 B 布局）。 */
data class FrameInstanceCounts(
    val glyphs: Long,
    val quads: Long,
    val rects: Long,
    val gradients: Long,
    val specs: Long,
)

/** 帧内字节区间 `[offset, offset + length)`（相对所在段的起点）。 */
data class ByteRange(val offset: Int, val length: Int)

/** 上传元数据：`pixels` 指向 [UploadData.blob] 的区间；零长 + PERSISTENT = 仅触摸。 */
data class DecodedUpload(
    val id: Long,
    val width: Int,
    val height: Int,
    val format: Int,
    val flags: Int,
    val pixels: ByteRange,
)

/**
 * 上传段 = 元数据表 + 像素 blob（`upload_data` 原样切片，含条目间 4 B 对齐的 0 填充）。
 *
 * blob 是**一份拷贝**而不是 `ByteArray` 的视图：解码结果要跨线程交给渲染侧，视图会钉住
 * 整帧缓冲；拷贝量 = 本帧上传像素（常态几十 KB 级）。
 */
class UploadData(val entries: List<DecodedUpload>, val blob: ByteArray) {

    /** 取一条上传的像素字节（按 [DecodedUpload.pixels] 切片）。 */
    fun pixelsOf(upload: DecodedUpload): ByteArray =
        blob.copyOfRange(upload.pixels.offset, upload.pixels.offset + upload.pixels.length)
}

/** `rects` 段按序在 `gradients` 段里取 `count` 个停点（`count == 0` 时用纯色）。 */
data class GradientRange(val offset: Int, val count: Int)

/**
 * 矩形实例（`rects` 段）。
 *
 * [flags] 与 [gradient] 是线格式里的原始字段：当前写侧恒 0，读侧仍原样带出，
 * 将来接真硬件渐变时不必再改解码器。
 */
data class DecodedRect(
    val rect: FloatRect,
    val colorArgb: Int,
    val z: Short,
    val flags: Int,
    val gradient: GradientRange,
    val clip: Clip,
)

/** SDF 源规格（`specs` 段）：请渲染核心按 `fontId + codePoint + sizePx` 自建字形。 */
data class DecodedSpec(
    val id: Long,
    val fontId: Int,
    val codePoint: Int,
    val sizePx: Int,
    val styleMask: Int,
    val flags: Int,
)

/**
 * 命令流一条（`cmds` 段，v2）：`draw` 的 [index] 是本段内下标，`PUSH_GROUP` 的 [index] 是组 id
 * （诊断/嵌套回显），[opacity] 只在 `PUSH_GROUP` 上有意义。
 */
data class DecodedCommand(
    val op: Int,
    val flags: Int,
    val opacity: Int,
    val index: Int,
)

/**
 * 解码产物：一份**只读快照**（列表 + 上传 blob），与编码侧 [FrameIrBuilder] 的写时结构解耦。
 *
 * 实例复用 [GlyphInstSpec] / [QuadInstSpec]：它们就是线格式的语义模型，解码不另造一套
 * 平行类型，往返（decode → builder → encode）也不会因两套类型字段漂移而失真。
 * `glyph` 的 `glow_px` 保留字节不进模型（写侧恒 0），`rect` 的 flags/渐变区间见 [DecodedRect]。
 */
data class DecodedFrame(
    val header: FrameHeader,
    val uploads: UploadData,
    val glyphs: List<GlyphInstSpec>,
    val quads: List<QuadInstSpec>,
    val rects: List<DecodedRect>,
    val specs: List<DecodedSpec>,
    val commands: List<DecodedCommand>,
    val text: DecodedText = DecodedText.EMPTY,
    val dirtyRects: List<FrameIrDirtyRect> = emptyList(),
    /** bit0 颜色矩阵表（20 f32/条）；无矩阵块时为空。 */
    val colorMatrices: List<FloatArray> = emptyList(),
    /** 逐 quad 的矩阵下标（[FrameIr.MATRIX_INDEX_NONE] = 无矩阵），与 [quads] 同序。 */
    val quadMatrixIndices: List<Int> = emptyList(),
    /** bit1 尾段的文本 advances 记录（按帧内原始条目序保留，供 `encodeDecoded` 逐字节往返）。 */
    val textAdvances: List<FrameIrTextAdvance> = emptyList(),
)

/**
 * FrameIR 字节解码器（KMP `commonMain`）。语义权威 = Rust `crates/frame-ir` 的 `Frame::decode`：
 *
 * - 按 `version` 分叉 v1（96 B 头 / glyph 32 / quad 48 / rect 32 / 无 clip / 无命令流）与
 *   v2（128 B 头 / glyph 56 / quad 72 / rect 56 / clip 追加 + 16 B 命令流）；
 * - 段序 `uploads → upload_data → glyphs → quads → rects → gradients → specs → cmds`，
 *   逐段校验「count × stride 不越过帧尾」，读穿即抛 [FrameIrFormatException]；
 * - 上传逐条对账「`offset + length` 不越 `upload_data`」、「非触摸条目的 `w*h*bpp == length`」；
 * - 命令流按 Rust 同口径 fail-closed：未知操作码、下标越界、组未闭合任一即整帧丢弃。
 *
 * 不做的事：不解释像素、不建图集、不排序（v2 顺序就是命令流顺序）—— 那些归渲染核心。
 */
object FrameIrReader {

    /** 解一帧。调用方负责按需把异常转成自己的失败态（正常路径零分配之外的代价只有一次拷贝）。 */
    fun decode(bytes: ByteArray): DecodedFrame = FrameDecoder(bytes).decode()
}

/** 段长/元素尺寸随版本变化的部分（v4/v5 唯一的分叉表）。 */
private class FrameLayout(
    val version: Int,
    val headerSize: Int,
    val glyphSize: Int,
    val quadSize: Int,
    val rectSize: Int,
    val hasCommands: Boolean,
    val hasText: Boolean,
    val hasDirty: Boolean,
)

/** 文本四段的游标暂存：段先按线序切出，校验留到 uploads/dirty/cmds 之后（与 Rust 同序）。 */
private class TextSections(
    val styles: LeReader,
    val runs: LeReader,
    val strings: LeReader,
    val rubies: LeReader,
)

/** v5 脏段 fail-closed 校验器：与 Rust `Frame::validate_dirty` 同口径，独立成类避免解码主流程过长。 */
private class DirtyValidator(
    private val uploads: List<DecodedUpload>,
    private val rects: List<FrameIrDirtyRect>,
    private val counts: FrameSectionCounts,
) {
    private val seen = BooleanArray(uploads.size)

    fun validate() {
        validateHeader()
        validateUploadFlags()
        for ((i, rect) in rects.withIndex()) {
            validateRect(i, rect)
        }
        validatePaired()
    }

    private fun validateHeader() {
        if (counts.dirtyFlags != 0L || counts.reserved4 != 0L) {
            failFormat("v5 头保留字段非 0：dirty_flags=${counts.dirtyFlags} reserved4=${counts.reserved4}")
        }
        if (counts.dirtyRects > FrameIr.MAX_DIRTY_RECTS || rects.size.toLong() != counts.dirtyRects) {
            failFormat("n_dirty=${counts.dirtyRects} 非法（上限 ${FrameIr.MAX_DIRTY_RECTS}）")
        }
    }

    private fun validateUploadFlags() {
        for ((i, u) in uploads.withIndex()) {
            if ((u.flags and FrameIr.UPLOAD_FLAG_DIRTY) != 0 &&
                ((u.flags and FrameIr.UPLOAD_FLAG_PERSISTENT) == 0 || u.format != FrameIr.FORMAT_RGBA8)
            ) {
                failFormat("上传 $i 带 DIRTY 但缺少 PERSISTENT 或格式不是 RGBA8")
            }
        }
    }

    private fun validateRect(index: Int, r: FrameIrDirtyRect) {
        if (r.pad != 0) failFormat("脏矩形 $index 的 pad=${r.pad} 必须为 0")
        if ((r.flags and FrameIr.DIRTY_FLAG_MERGE_ADJACENT.inv()) != 0) {
            failFormat("脏矩形 $index 的 flags=${r.flags} 含未定义位")
        }
        if (r.uploadIndex !in uploads.indices) {
            failFormat("脏矩形 $index 的 upload_index=${r.uploadIndex} 越界（共 ${uploads.size} 条上传）")
        }
        if (seen[r.uploadIndex]) {
            failFormat("脏矩形 $index 的 upload_index=${r.uploadIndex} 重复")
        }
        validateRectShape(index, r, uploads[r.uploadIndex])
        seen[r.uploadIndex] = true
    }

    private fun validateRectShape(index: Int, r: FrameIrDirtyRect, u: DecodedUpload) {
        if ((u.flags and FrameIr.UPLOAD_FLAG_DIRTY) == 0 ||
            (u.flags and FrameIr.UPLOAD_FLAG_PERSISTENT) == 0 ||
            u.format != FrameIr.FORMAT_RGBA8
        ) {
            failFormat("脏矩形 $index 的目标上传 ${r.uploadIndex} 必须为 PERSISTENT|DIRTY 的 RGBA8")
        }
        if (r.w <= 0 || r.h <= 0) {
            failFormat("脏矩形 $index 尺寸非法：${r.w}x${r.h}")
        }
        if (r.x + r.w > u.width || r.y + r.h > u.height) {
            failFormat("脏矩形 $index [$r.x,+$r.w) x [$r.y,+$r.h) 超出上传 ${r.uploadIndex} 的 ${u.width}x${u.height}")
        }
        val expect = r.w.toLong() * r.h * BPP_RGBA8
        if (expect != u.pixels.length.toLong()) {
            failFormat("脏矩形 $index 像素长度 ${u.pixels.length} != $expect")
        }
    }

    private fun validatePaired() {
        for ((i, u) in uploads.withIndex()) {
            if ((u.flags and FrameIr.UPLOAD_FLAG_DIRTY) != 0 && !seen[i]) {
                failFormat("DIRTY 上传 $i 缺少对应的脏矩形")
            }
        }
    }
}

/**
 * 一次解码会话：头 → 段表 → 逐段顺序读。
 *
 * 顺序读而不是「按固定偏移随机读」：线格式本来就是段内顺序排布，把偏移算术收进 [LeReader]
 * 一处，各段只剩「读什么」；每段建立独立游标（`end` = 段尾），读穿即 fail-closed，
 * 段长校验与字段读取因此同源，不存在「校验过了但读越界」的缝隙。
 */
private class FrameDecoder(private val bytes: ByteArray) {

    fun decode(): DecodedFrame {
        val layout = readPrefix(bytes)
        val head = LeReader(bytes, OFF_FLAGS, layout.headerSize)
        val header = readHeader(head, layout)
        val counts = header.counts

        var cursor = layout.headerSize.toLong()
        fun nextSection(count: Long, item: Int, name: String): LeReader {
            val end = cursor + count * item.toLong()
            if (end > bytes.size) {
                failFormat("段 $name 越界：$count × $item B 到 $end，帧长 ${bytes.size}")
            }
            val reader = LeReader(bytes, cursor.toInt(), end.toInt())
            cursor = end
            return reader
        }

        val uploads = nextSection(counts.uploads, FrameIr.UPLOAD_META_SIZE, "uploads")
        val data = nextSection(counts.uploadBytes, 1, "upload_data")
        if (counts.instances.glyphs != 0L) {
            failFormat("FrameIR v4 禁止帧内字形段（n_glyphs=${counts.instances.glyphs}，必须为 0）")
        }
        val glyphs = nextSection(0, layout.glyphSize, "glyphs")
        val quads = nextSection(counts.instances.quads, layout.quadSize, "quads")
        val rects = nextSection(counts.instances.rects, layout.rectSize, "rects")
        nextSection(counts.instances.gradients, FrameIr.GRADIENT_STOP_SIZE, "gradients")
        val specs = nextSection(counts.instances.specs, FrameIr.SPEC_SIZE, "specs")
        val commands = if (layout.hasCommands) {
            nextSection(counts.commands, FrameIr.CMD_SIZE, "cmds")
        } else {
            null
        }

        // §17.2 尾部四段：text_styles → text_runs → text_strings → ruby。
        // 计数为 0 时 nextSection 返回空游标；text_strings 是裸字节流（item=1）。
        val textSections = if (layout.hasText) {
            val styles = nextSection(counts.textStyles, FrameIr.TEXT_STYLE_SIZE, "text_styles")
            val runs = nextSection(counts.textRuns, FrameIr.TEXT_RUN_SIZE, "text_runs")
            val strings = nextSection(counts.textBytes, 1, "text_strings")
            val rubies = nextSection(counts.rubies, FrameIr.RUBY_SIZE, "ruby")
            TextSections(styles, runs, strings, rubies)
        } else {
            null
        }

        val dirty = if (layout.hasDirty) {
            nextSection(counts.dirtyRects, FrameIr.DIRTY_RECT_SIZE, "dirty_rects")
        } else {
            null
        }

        // 可选尾段统一顺序：基础段（含 dirty）→ bit0 颜色矩阵块 → bit1 文本 advances 块。
        val hasMatrices = (header.flags and FrameIr.MATRIX_FLAG_BIT) != 0
        val tailReader = LeReader(bytes, cursor.toInt(), bytes.size)
        val colorMatrices: List<FloatArray>
        val quadMatrixIndices: List<Int>
        if (hasMatrices) {
            val pad = (FrameIr.MATRIX_BLOCK_ALIGN - tailReader.position() % FrameIr.MATRIX_BLOCK_ALIGN) %
                FrameIr.MATRIX_BLOCK_ALIGN
            repeat(pad) {
                if (tailReader.u8() != 0) failFormat("颜色矩阵块对齐填充非 0")
            }
            val count = tailReader.u32u()
            if (count == 0L) failFormat("颜色矩阵块 flag 置位但矩阵条数为 0")
            if (count > FrameIr.MAX_COLOR_MATRICES) {
                failFormat("颜色矩阵条数 $count 超过上限 ${FrameIr.MAX_COLOR_MATRICES}")
            }
            val mats = ArrayList<FloatArray>(count.toInt())
            repeat(count.toInt()) {
                val m = FloatArray(FrameIr.COLOR_MATRIX_FLOATS)
                for (k in m.indices) m[k] = tailReader.f32()
                mats += m
            }
            val nQuads = counts.instances.quads.toInt()
            val indices = ArrayList<Int>(nQuads)
            val noneRaw = FrameIr.MATRIX_INDEX_NONE.toUInt().toLong()
            repeat(nQuads) {
                val raw = tailReader.u32u()
                indices += if (raw == noneRaw) {
                    FrameIr.MATRIX_INDEX_NONE
                } else {
                    if (raw >= count) failFormat("quad $it 矩阵下标 $raw 越界（共 $count 条矩阵）")
                    raw.toInt()
                }
            }
            colorMatrices = mats
            quadMatrixIndices = indices
        } else {
            colorMatrices = emptyList()
            quadMatrixIndices = emptyList()
        }

        val textAdvances: List<FrameIrTextAdvance>
        if ((header.flags and FrameIr.HEADER_FLAG_TEXT_ADVANCES) != 0) {
            val pad = (FrameIr.MATRIX_BLOCK_ALIGN - tailReader.position() % FrameIr.MATRIX_BLOCK_ALIGN) %
                FrameIr.MATRIX_BLOCK_ALIGN
            repeat(pad) {
                if (tailReader.u8() != 0) failFormat("文本 advances 尾段对齐填充非 0")
            }
            val n = tailReader.u32u()
            if (n > FrameIr.MAX_TEXT_ADV_RUNS) {
                failFormat("文本 advances 条数 $n 超过上限 ${FrameIr.MAX_TEXT_ADV_RUNS}")
            }
            val entries = ArrayList<FrameIrTextAdvance>(n.toInt())
            repeat(n.toInt()) {
                val runIndex = tailReader.u32u()
                val count = tailReader.u32u()
                if (runIndex >= counts.textRuns) {
                    failFormat("文本 advances runIndex=$runIndex 越界（共 ${counts.textRuns} 条 run）")
                }
                if (count > FrameIr.MAX_TEXT_ADV_PER_RUN) {
                    failFormat("单条 run advances 个数 $count 超过上限 ${FrameIr.MAX_TEXT_ADV_PER_RUN}")
                }
                val arr = FloatArray(count.toInt())
                for (k in arr.indices) arr[k] = tailReader.f32()
                entries += FrameIrTextAdvance(runIndex.toInt(), arr)
            }
            textAdvances = entries
        } else {
            textAdvances = emptyList()
        }
        if (tailReader.position() != bytes.size) {
            failFormat("帧尾有 ${bytes.size - tailReader.position()} B 未消费")
        }

        val uploadList = readUploads(uploads, counts.uploads.toInt(), counts.uploadBytes.toInt())
        val dirtyList = if (dirty == null) {
            emptyList()
        } else {
            readDirtyRects(dirty, counts.dirtyRects.toInt())
        }
        validateUploads(uploadList, layout)
        if (layout.hasDirty) {
            DirtyValidator(uploadList, dirtyList, counts).validate()
        }

        val quadList = readQuads(quads, counts.instances.quads.toInt(), layout, colorMatrices, quadMatrixIndices)
        val rectList = readRects(rects, counts.instances.rects.toInt(), layout, counts.instances.gradients)
        val specList = readSpecs(specs, counts.instances.specs.toInt())
        val commandList = if (commands == null) {
            emptyList()
        } else {
            readCommands(commands, counts.commands.toInt(), counts.instances, counts.textRuns)
        }
        val text = if (textSections == null) {
            DecodedText.EMPTY
        } else {
            readText(
                styles = textSections.styles,
                runs = textSections.runs,
                strings = textSections.strings.rest(),
                rubies = textSections.rubies,
                counts = counts,
            )
        }

        return DecodedFrame(
            header = header,
            uploads = UploadData(
                uploadList,
                data.rest(),
            ),
            glyphs = emptyList(),
            quads = quadList,
            rects = rectList,
            specs = specList,
            commands = commandList,
            text = text,
            dirtyRects = dirtyList,
            colorMatrices = colorMatrices,
            quadMatrixIndices = quadMatrixIndices,
            textAdvances = textAdvances,
        )
    }

    /** 头字段严格按线序读：0..95 两版同位，v2 再从 96 起追加 viewport/scale/cmds。 */
    private fun readHeader(head: LeReader, layout: FrameLayout): FrameHeader {
        val flags = head.u16()
        val generation = head.u64()
        val screenKey = head.u64()
        val widthPx = head.u32()
        val heightPx = head.u32()
        val backgroundColor = head.u32()
        val camera = FrameCamera(head.f32(), head.f32(), head.f32(), head.f32())
        val uploads = head.u32u()
        val glyphs = head.u32u()
        val quads = head.u32u()
        val rects = head.u32u()
        val gradients = head.u32u()
        val uploadBytes = head.u32u()
        val specs = head.u32u()
        val fonts = head.u32u()
        // §17.1：v3 启用 reserved0..2 = n_text_runs / n_text_styles / text_bytes；v1/v2 恒 0。
        val reserved0 = head.u32u()
        val reserved1 = head.u32u()
        val reserved2 = head.u32u()

        val viewport: FloatRect
        val contentScale: FrameScale
        val commands: Long
        val reserved3: Long
        if (layout.hasCommands) {
            viewport = readRect(head)
            contentScale = FrameScale(head.f32(), head.f32())
            commands = head.u32u()
            reserved3 = head.u32u() // v3 = n_ruby；v2 恒 0
        } else {
            viewport = FloatRect(0f, 0f, widthPx.toFloat(), heightPx.toFloat())
            contentScale = FrameScale(1f, 1f)
            commands = 0L
            reserved3 = 0L
        }
        val dirtyRects: Long
        val dirtyFlags: Long
        val reserved4: Long
        if (layout.hasDirty) {
            dirtyRects = head.u32u()
            if (dirtyRects > FrameIr.MAX_DIRTY_RECTS) {
                failFormat("n_dirty=$dirtyRects 超过上限 ${FrameIr.MAX_DIRTY_RECTS}")
            }
            dirtyFlags = head.u32u()
            reserved4 = head.u64()
        } else {
            dirtyRects = 0L
            dirtyFlags = 0L
            reserved4 = 0L
        }

        return FrameHeader(
            version = layout.version,
            flags = flags,
            generation = generation,
            screenKey = screenKey,
            canvas = FrameCanvas(widthPx, heightPx, backgroundColor, camera, viewport, contentScale),
            counts = FrameSectionCounts(
                uploads = uploads,
                uploadBytes = uploadBytes,
                fonts = fonts,
                commands = commands,
                instances = FrameInstanceCounts(glyphs, quads, rects, gradients, specs),
                textRuns = reserved0,
                textStyles = reserved1,
                textBytes = reserved2,
                rubies = reserved3,
                dirtyRects = dirtyRects,
                dirtyFlags = dirtyFlags,
                reserved4 = reserved4,
            ),
        )
    }

    private fun readUploads(reader: LeReader, count: Int, dataBytes: Int): List<DecodedUpload> {
        val out = ArrayList<DecodedUpload>(count)
        repeat(count) {
            val id = reader.u64()
            val width = reader.u16()
            val height = reader.u16()
            val format = reader.u8()
            val flags = reader.u8()
            reader.u16() // pad（编码侧恒 0）
            val offset = reader.u32u()
            val length = reader.u32u()
            if (offset + length > dataBytes) {
                failFormat("上传 ${id} 的像素区间 [$offset, +$length) 超出 upload_data（$dataBytes B）")
            }
            out += DecodedUpload(id, width, height, format, flags, ByteRange(offset.toInt(), length.toInt()))
        }
        return out
    }

    /**
     * 与 Rust `Frame::validate_uploads` 同口径：
     * - 格式必须为 RGBA8/R8/MSDF（未知格式不再按 RGBA8 兜底）；
     * - v5 DIRTY 条目由 [validateDirty] 按补丁尺寸校验，这里跳过全尺寸检查；
     * - PERSISTENT 零字节 = 仅触摸，其余按 `w*h*bpp` 严格对账。
     */
    private fun validateUploads(uploads: List<DecodedUpload>, layout: FrameLayout) {
        for (upload in uploads) {
            val bpp = bppOf(upload.format)
            val dirty = layout.hasDirty && (upload.flags and FrameIr.UPLOAD_FLAG_DIRTY) != 0
            val persistent = (upload.flags and FrameIr.UPLOAD_FLAG_PERSISTENT) != 0
            val touch = !dirty && persistent && upload.pixels.length == 0
            if (dirty || touch) continue
            val expect = upload.width.toLong() * upload.height * bpp
            if (expect != upload.pixels.length.toLong()) {
                failFormat(
                    "上传 ${upload.id} ${upload.width}x${upload.height} 格式 ${upload.format} " +
                        "需要 $expect B，实际 ${upload.pixels.length} B",
                )
            }
        }
    }

    private fun readDirtyRects(reader: LeReader, count: Int): List<FrameIrDirtyRect> {
        val out = ArrayList<FrameIrDirtyRect>(count)
        repeat(count) {
            val rawIndex = reader.u32u()
            if (rawIndex > Int.MAX_VALUE) {
                failFormat("脏矩形 upload_index=$rawIndex 越界")
            }
            out += FrameIrDirtyRect(
                uploadIndex = rawIndex.toInt(),
                x = reader.u16(),
                y = reader.u16(),
                w = reader.u16(),
                h = reader.u16(),
                flags = reader.u16(),
                pad = reader.u16(),
            )
        }
        return out
    }

    private fun readQuads(
        reader: LeReader,
        count: Int,
        layout: FrameLayout,
        matrices: List<FloatArray>,
        matrixIndices: List<Int>,
    ): List<QuadInstSpec> {
        val out = ArrayList<QuadInstSpec>(count)
        repeat(count) {
            val id = reader.u64()
            val dst = readRect(reader)
            val uv = readRect(reader)
            val colorArgb = reader.u32()
            val z = reader.i16()
            val flags = reader.u8()
            val blend = reader.u8()
            val clip = readClip(reader, layout)
            val matrixIndex = matrixIndices.getOrElse(it) { FrameIr.MATRIX_INDEX_NONE }
            val colorMatrix = if (matrixIndex == FrameIr.MATRIX_INDEX_NONE) {
                null
            } else {
                matrices[matrixIndex]
            }
            out += QuadInstSpec(id, dst, uv, colorArgb, z, flags, blend, clip, colorMatrix)
        }
        return out
    }

    private fun readRects(
        reader: LeReader,
        count: Int,
        layout: FrameLayout,
        gradientTotal: Long,
    ): List<DecodedRect> {
        val out = ArrayList<DecodedRect>(count)
        repeat(count) {
            val rect = readRect(reader)
            val colorArgb = reader.u32()
            val z = reader.i16()
            val flags = reader.u8()
            reader.u8() // 保留
            val gradientOffset = reader.u32u()
            val gradientCount = reader.u32u()
            if (gradientOffset + gradientCount > gradientTotal) {
                failFormat("矩形渐变区间 [$gradientOffset, +$gradientCount) 超出 gradients 段（$gradientTotal）")
            }
            val clip = readClip(reader, layout)
            out += DecodedRect(
                rect = rect,
                colorArgb = colorArgb,
                z = z,
                flags = flags,
                gradient = GradientRange(gradientOffset.toInt(), gradientCount.toInt()),
                clip = clip,
            )
        }
        return out
    }

    private fun readSpecs(reader: LeReader, count: Int): List<DecodedSpec> {
        val out = ArrayList<DecodedSpec>(count)
        repeat(count) {
            val id = reader.u64()
            val fontId = reader.u32()
            val codePoint = reader.u32()
            val sizePx = reader.u32()
            val styleMask = reader.u8()
            val flags = reader.u8()
            reader.u16() // reserved
            out += DecodedSpec(id, fontId, codePoint, sizePx, styleMask, flags)
        }
        return out
    }

    /** 命令流 fail-closed（Rust `Frame::validate_cmds` 同口径）。 */
    private fun readCommands(
        reader: LeReader,
        count: Int,
        instances: FrameInstanceCounts,
        textRuns: Long,
    ): List<DecodedCommand> {
        val out = ArrayList<DecodedCommand>(count)
        var depth = 0
        repeat(count) {
            val op = reader.u8()
            val flags = reader.u8()
            val opacity = reader.u8()
            reader.u8() // 保留
            val index = reader.u32u()
            reader.u32()
            reader.u32() // 两条保留 u32
            when (op) {
                FrameIr.CMD_OP_GLYPH -> failFormat("FrameIR v4 禁止 GLYPH 命令（文本只经 text_runs）")
                FrameIr.CMD_OP_QUAD -> requireIndex(op, index, instances.quads)
                FrameIr.CMD_OP_RECT -> requireIndex(op, index, instances.rects)
                FrameIr.CMD_OP_TEXT -> requireIndex(op, index, textRuns)
                FrameIr.CMD_OP_PUSH_GROUP -> depth++
                FrameIr.CMD_OP_POP_GROUP -> depth = (depth - 1).coerceAtLeast(0)
                else -> failFormat("命令操作码 $op 未知（只认 0..5）")
            }
            out += DecodedCommand(op, flags, opacity, index.toInt())
        }
        if (depth != 0) failFormat("命令流以 $depth 个未闭合组结尾")
        return out
    }

    private fun requireIndex(op: Int, index: Long, count: Long) {
        if (index >= count) failFormat("命令 $op 引用实例 $index，超出 0..$count")
    }

    /** 读 v3 文本四段（§17.3/§17.4/§17.5）并做与 Rust `Frame::validate_text` 同口径的校验。 */
    private fun readText(
        styles: LeReader,
        runs: LeReader,
        strings: ByteArray,
        rubies: LeReader,
        counts: FrameSectionCounts,
    ): DecodedText {
        val styleList = ArrayList<TextStyleSpec>(counts.textStyles.toInt())
        repeat(counts.textStyles.toInt()) {
            styleList += TextStyleSpec(
                fontId = styles.u32u(),
                sizeQ = styles.u16(),
                weight = styles.u16(),
                letterSpacingQ = styles.i16().toInt(),
                lineHeightQ = styles.u16(),
                featuresOn = styles.u32u(),
                featuresOff = styles.u32u(),
                lang = ByteArray(TAG_BYTES) { styles.u8().toByte() },
                script = ByteArray(TAG_BYTES) { styles.u8().toByte() },
                flags = styles.u32u(),
                align = styles.u8(),
                wrap = styles.u8(),
                maxLines = styles.u16(),
                firstIndentQ = styles.i16().toInt(),
                hangingIndentQ = styles.i16().toInt(),
                outlinePx = styles.u8(),
                glowPx = styles.u8(),
                shadowDx = styles.u8().toByte().toInt(),
                shadowDy = styles.u8().toByte().toInt(),
                outlineColor = styles.u32u(),
                shadowColor = styles.u32u(),
                tabStopQ = styles.u16(),
                pad0 = styles.u16(),
                extra = styles.u32u(),
                pad1 = styles.u32u(),
            )
        }
        val runList = ArrayList<TextRunSpec>(counts.textRuns.toInt())
        repeat(counts.textRuns.toInt()) {
            runList += TextRunSpec(
                box = FloatArray(BOX_FLOATS) { runs.f32() },
                strOff = runs.u32u(),
                strLen = runs.u32u(),
                styleId = runs.u32u(),
                colorArgb = runs.u32u(),
                flags = runs.u16(),
                pad = runs.u16(),
                pad2 = runs.u32u(),
                clip = Clip(runs.f32(), runs.f32(), runs.f32(), runs.f32(), runs.f32()),
            )
        }
        val rubyList = ArrayList<RubySpec>(counts.rubies.toInt())
        repeat(counts.rubies.toInt()) {
            rubyList += RubySpec(
                runIndex = rubies.u32u(),
                baseOff = rubies.u32u(),
                baseLen = rubies.u32u(),
                annoOff = rubies.u32u(),
                annoLen = rubies.u32u(),
                sizePermille = rubies.u16(),
                pad = rubies.u16(),
            )
        }
        validateText(styleList, runList, strings, rubyList)
        return DecodedText(styleList, runList, strings, rubyList)
    }

    /**
     * v3 文本 fail-closed（Rust `Frame::validate_text` 同口径）：
     * 样式 `size_q != 0`；run 的 style_id 不越界、字符串区间在池内且两端在 UTF-8 边界、
     * 切片合法 UTF-8；ruby 的 run_index 合法、注音区间在池内且在边界、基文区间落在该 run 串内。
     */
    private fun validateText(
        styles: List<TextStyleSpec>,
        runs: List<TextRunSpec>,
        pool: ByteArray,
        rubies: List<RubySpec>,
    ) {
        for ((i, s) in styles.withIndex()) {
            if (s.sizeQ == 0) failFormat("文本样式 $i 的 size_q=0 非法（§17.3，整帧丢弃）")
        }
        for ((i, run) in runs.withIndex()) {
            if (run.styleId >= styles.size) {
                failFormat("文本 run $i 的 style_id=${run.styleId} 越界（共 ${styles.size} 个样式）")
            }
            val start = run.strOff.toInt()
            val len = run.strLen.toInt()
            val end = start + len
            if (start < 0 || end > pool.size ||
                !isUtf8Boundary(pool, start) || !isUtf8Boundary(pool, end)
            ) {
                failFormat("文本 run $i 字符串区间越界或未落在 UTF-8 字符边界：off=$start len=$len")
            }
            if (!isValidUtf8(pool, start, len)) {
                failFormat("文本 run $i 字符串不是合法 UTF-8（off=$start len=$len）")
            }
        }
        for ((i, ruby) in rubies.withIndex()) {
            if (ruby.runIndex >= runs.size) {
                failFormat("ruby $i 的 run_index=${ruby.runIndex} 越界（共 ${runs.size} 条 run）")
            }
            val run = runs[ruby.runIndex.toInt()]
            val anno0 = ruby.annoOff.toInt()
            val anno1 = anno0 + ruby.annoLen.toInt()
            if (anno0 < 0 || anno1 > pool.size ||
                !isUtf8Boundary(pool, anno0) || !isUtf8Boundary(pool, anno1)
            ) {
                failFormat("ruby $i 注音区间越界或未落在 UTF-8 字符边界")
            }
            val runStart = run.strOff.toInt()
            val runLen = run.strLen.toInt()
            val runBytes = pool.copyOfRange(runStart, runStart + runLen)
            val base0 = ruby.baseOff.toInt()
            val base1 = base0 + ruby.baseLen.toInt()
            if (base0 < 0 || base1 > runLen ||
                !isUtf8Boundary(runBytes, base0) || !isUtf8Boundary(runBytes, base1)
            ) {
                failFormat("ruby $i 基文区间越界或未落在该 run 的 UTF-8 字符边界")
            }
        }
    }
}

/**
 * 小端顺序读游标（纯 Kotlin，KMP 三端同源）。
 *
 * `end` 由所在段长给定；任何一次读取越过段尾都抛 [FrameIrFormatException] —— 因此
 * 「段长合法」与「字段读得到」是同一个判据，不存在两套算术。
 */
private class LeReader(
    private val bytes: ByteArray,
    start: Int,
    private val end: Int,
) {

    private var position: Int = start

    /** 当前游标偏移（帧内绝对位置，供尾部块对齐与帧尾对账）。 */
    fun position(): Int = position

    /** 本游标尚未消费的字节（`upload_data` 段整体切片用）。 */
    fun rest(): ByteArray = bytes.copyOfRange(position, end)

    fun u8(): Int {
        need(1)
        return bytes[position++].toInt() and BYTE_MASK
    }

    fun u16(): Int = leUnsigned(SHORT_BYTES).toInt()

    fun i16(): Short = u16().toShort()

    fun u32(): Int = leUnsigned(BYTES_U32).toInt()

    /** u32 的无符号值（计数/偏移/长度用，避免 `>= 2^31` 时变负数）。 */
    fun u32u(): Long = leUnsigned(BYTES_U32)

    fun u64(): Long = leUnsigned(LONG_BYTES)

    fun f32(): Float = Float.fromBits(u32())

    private fun leUnsigned(width: Int): Long {
        need(width)
        var value = 0L
        var shift = 0
        repeat(width) {
            value = value or (u8().toLong() shl shift)
            shift += SHIFT_8
        }
        return value
    }

    private fun need(count: Int) {
        if (position + count > end) failFormat("帧被截断：偏移 $position 处要读 $count B，段尾 $end")
    }
}

private const val BYTE_MASK = 0xFF
private const val SHORT_BYTES = 2
private const val BYTES_U32 = 4
private const val LONG_BYTES = 8
private const val SHIFT_8 = 8
private const val OFF_FLAGS = 6
private const val HEX32_WIDTH = 8
private const val HEX_RADIX = 16
private const val BPP_RGBA8 = 4
private const val BPP_R8 = 1
private const val BPP_MSDF = 3

/** 统一出口：所有格式缺陷都从这里抛出，调用方只需 catch 一个类型。 */
private fun failFormat(message: String): Nothing = throw FrameIrFormatException(message)

/** `0x` + 8 位小写十六进制（报错用；不用平台格式化 API，保持 common 纯度）。 */
private fun hex32(value: Int): String =
    "0x" + value.toUInt().toString(HEX_RADIX).padStart(HEX32_WIDTH, '0')

/** 读 4 个 f32 组成矩形（f32 小端位模式，与 `FloatRect` 字段序同源）。 */
private fun readRect(reader: LeReader): FloatRect =
    FloatRect(reader.f32(), reader.f32(), reader.f32(), reader.f32())

/** v2 实例尾部：clip 五值 + u32 补齐；v1 布局没有这段（解码填 [Clip.NONE]）。 */
private fun readClip(reader: LeReader, layout: FrameLayout): Clip {
    if (!layout.hasCommands) return Clip.NONE
    val clip = Clip(reader.f32(), reader.f32(), reader.f32(), reader.f32(), reader.f32())
    reader.u32() // pad
    return clip
}

/** 版本 → 段尺寸表；只认 v4/v5，v1/v2/v3 与未知版本一律 fail-closed。 */
private fun layoutOf(version: Int): FrameLayout = when (version) {
    FrameIr.VERSION_V4 -> FrameLayout(
        version = FrameIr.VERSION_V4,
        headerSize = FrameIr.HEADER_SIZE_V4,
        glyphSize = FrameIr.GLYPH_INST_SIZE,
        quadSize = FrameIr.QUAD_INST_SIZE,
        rectSize = FrameIr.RECT_INST_SIZE,
        hasCommands = true,
        hasText = true,
        hasDirty = false,
    )
    FrameIr.VERSION -> FrameLayout(
        version = FrameIr.VERSION,
        headerSize = FrameIr.HEADER_SIZE,
        glyphSize = FrameIr.GLYPH_INST_SIZE,
        quadSize = FrameIr.QUAD_INST_SIZE,
        rectSize = FrameIr.RECT_INST_SIZE,
        hasCommands = true,
        hasText = true,
        hasDirty = true,
    )
    else -> failFormat(
        "不支持的 FrameIR 版本：$version（只认 v4=${FrameIr.VERSION_V4} / v5=${FrameIr.VERSION}）",
    )
}

/** 字节偏移是否落在 UTF-8 字符边界（`i == len` 也算；续字节 `0x80..=0xBF` 不是边界）。 */
private fun isUtf8Boundary(b: ByteArray, i: Int): Boolean =
    i == b.size || (b[i].toInt() and BYTE_MASK) < 0x80 || (b[i].toInt() and BYTE_MASK) >= 0xC0

/**
 * 严格 UTF-8 校验（与 Rust `std::str::from_utf8` 同口径）：解码再编码必须逐字节还原。
 * `decodeToString()` 对非法序列用 U+FFFD 替换，重编码必然不等，从而 fail-closed。
 */
private fun isValidUtf8(b: ByteArray, off: Int, len: Int): Boolean {
    if (len == 0) return true
    val slice = b.copyOfRange(off, off + len)
    val reencoded = slice.decodeToString().encodeToByteArray()
    return reencoded.size == slice.size && reencoded.contentEquals(slice)
}

/** 前缀：最短长度 → magic → 版本 → 该版本头长（顺序即错误优先级）。 */
private fun readPrefix(bytes: ByteArray): FrameLayout {
    if (bytes.size < FrameIr.HEADER_SIZE_V1) {
        failFormat("帧长 ${bytes.size} < v1 头 ${FrameIr.HEADER_SIZE_V1}，不是 FrameIR")
    }
    val head = LeReader(bytes, 0, bytes.size)
    val magic = head.u32()
    if (magic != FrameIr.MAGIC) failFormat("magic 不符：${hex32(magic)}（期望 ${hex32(FrameIr.MAGIC)}）")
    val layout = layoutOf(head.u16())
    if (bytes.size < layout.headerSize) {
        failFormat("帧长 ${bytes.size} < ${layout.version} 版头 ${layout.headerSize}")
    }
    return layout
}

/** 每像素字节数：RGBA8 4 / R8 1 / MSDF 3；未知格式 fail-closed（与 Rust 同口径）。 */
private fun bppOf(format: Int): Int = when (format) {
    FrameIr.FORMAT_RGBA8 -> BPP_RGBA8
    FrameIr.FORMAT_R8 -> BPP_R8
    FrameIr.FORMAT_MSDF -> BPP_MSDF
    else -> failFormat("未知上传格式：$format")
}
