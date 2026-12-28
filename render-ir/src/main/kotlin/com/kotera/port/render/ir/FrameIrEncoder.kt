package com.kotera.port.render.ir

import com.kotera.port.render.GlyphKey
import com.kotera.port.render.displaylist.DrawCmd
import com.kotera.port.render.displaylist.InlineGraphic
import com.kotera.port.render.glyph.CellMetrics
import com.kotera.port.render.glyph.GlyphEntry
import com.kotera.port.render.font.BundledFontFamilies

/**
 * `DisplayList.DrawCmd[] → FrameIR` 的 S0/S1 编码器。
 *
 * ## 几何口径（与老 Canvas 路径逐像素一致）
 *
 * 老路径（`render-jvm/InkPainter`）的坐标全部是**整数截断**的格换算：
 * 列起点 = `CellMetrics.cellsToPixels(colStart)`（`(col * cellPixelWidth).toInt()`），
 * 行顶 = `ScreenComposer.rowTopPx(row)`。本编码器逐式照抄，不引入浮点列宽 ——
 * 半角步进为奇数像素时（如字号 23 ⇒ 11.5 px），浮点累加会与老路径错开 1 px。
 *
 * 字形实例的 `x,y` 是**位图左上角**（`GlyphEntry.bitmap` 的盒顶 = 行顶），
 * 与老路径 `drawBitmap(x, top)` 同义；颜色只带 `0xRRGGBB`，alpha 恒不透明。
 *
 * ## 顺序（v2：命令序 = 画笔序）
 *
 * v2 帧的绘制顺序**只由命令流决定**，`z` 不再参与渲染侧排序。所以这里不能像 v1 那样
 * 「分段直写、让渲染侧按 z 兜底」，而是先**收集**（z + 段 + 发出序 + 载荷），按 v1 渲染侧
 * 的同一排序键稳定排序后再逐条落笔。键 = `(z, 段内全局序)`，而渲染侧的全局序是**段主序**
 * （glyph 段 → quad 段 → rect 段，`crates/canvas/src/lib.rs:731-753`）—— 同 z 时先字形、
 * 再四边形、最后色块。复刻这个键，v2 的像素顺序才与今天的帧逐位一致；将来场景图（真·画笔序）
 * 只要按画笔序收集、z 全相等，就自动走同一条路径。
 *
 * 上传是独立段（按 id 键控、与绘制顺序无关），收集期直接落进 builder，不参与排序。
 *
 * ## 渐变
 *
 * `InlineGraphic.Rect.gradientArgb` 老路径是**逐列 1 px 填充**、按
 * `pos = col * (stops-1) / (widthPx-1)` 取整取样（`InkPainter.drawRectInk:215-222`）。
 * 这里照抄成 `widthPx` 个 1 px 矩形：实例数变多但仍是同一条 draw call，
 * 且**逐像素等价**。真硬件渐变（storage 停点 + 片元插值）留到 S2 与「二游级画面」一起做。
 *
 * ## 不在本类做的事
 *
 * - 不查图集、不分配槽位（id 是纯哈希，图集归 Rust 独占）；
 * - 不做命中判定（铁律 4：命中留 Kotlin `GameHost.submitButton`）；
 * - `InlineGraphic.Image` 走**独立纹理通道**（[FrameImages]：视图侧解析好像素，编码器只发
 *   `upload(..., PERSISTENT)` / `touchTexture` + `quad(TEX_STANDALONE)`），本类不碰 Bitmap。
 */
class FrameIrEncoder(
    private val widthPx: Int,
    private val heightPx: Int,
    private val metrics: CellMetrics,
    private val rowTopPx: (row: Int) -> Int,
    private val entryOf: (GlyphKey, Int) -> GlyphEntry?,
    private val sizePx: Int = metrics.fontPixelSize,
    private val dirty: FrameIrDirtyConfig = FrameIrDirtyConfig.DISABLED,
) {

    /**
     * 一条待发实例：收集完成后按 [DRAW_ORDER] 排序，再按序写进 builder。
     *
     * 同 z 决胜键 = 收集单调序号（CAP-10）：同层内文字/矩形/渐变严格按命令流出现顺序交错，
     * 不再按类型分 rank（旧 rank 会把后画色块盖字/先画色块永远垫底）。
     */
    private sealed class Pending(val z: Short, val seq: Int) {
        class Quad(val spec: QuadInstSpec, seq: Int) : Pending(spec.z, seq)

        class Rect(val dst: FloatRect, val colorArgb: Int, z: Short, val clip: Clip, seq: Int) :
            Pending(z, seq)

        class Text(
            val text: SceneText,
            val wrap: Boolean,
            val font: String,
            val str: String,
            val vertical: Boolean,
            val styleMask: Int,
            seq: Int,
            /** >0 = 单字形按此像素宽横向贴合（旧 `textScaleX` 的 wgpu 等价）。 */
            val fitBoxWidth: Float = 0f,
            /** 本组盒左沿（CAP-12：无 advances 分段时按前组前进宽累进，不再复用原点）。 */
            val boxX: Float = text.originX,
            /** CAP-53：本 run 是否启用 LCD 亚像素（仅「整屏已知不透明纯底色 + 本段无自带底色」）。 */
            val lcdSubpixel: Boolean = false,
            /**
             * 本组逐格前进格数（码点序与 `str` 一致；null = 非格位路径）。CAP-51/54：
             * 非空时整段一次性整形，格位目标前进宽随 run 写进 bit1 尾段。
             */
            val advancesCells: FloatArray? = null,
            /** 本组目标前进宽（px，= advancesCells 之和 × 半角格宽）；供 `box_[2]` 参考宽。 */
            val groupAdvancePx: Float = 0f,
        ) : Pending(text.z, seq)
    }

    private val pending = ArrayList<Pending>()
    private var seq = 0

    /** 本帧几何（[encode] 入口一次定值的不可变快照，供泵线程编码期间读取）。 */
    private var frameContentLeftPx: Float = 0f
    private var frameShapeShiftPx: Int = 0
    private var frameClip: Clip = Clip.NONE

    /** 本帧行顶快照（[encode] 入口定值；null = 老回调路径）。 */
    private var frameRowTops: FloatArray? = null

    /** 主正文/主内联图形所在 z 档（场景装配末端紧凑重编号后由 [FrameImages.mainTextZ] 给出）。 */
    private var frameMainTextZ: Short = 0

    /**
     * CAP-53：本帧主正文背后是否是**已知不透明纯色**（无背景图 / CBG / 立绘 / div / 图层覆盖）。
     * 由 [encode] 的 `lcdPlainBackground` 入口定值；只有为真且该段 `DrawCmd.back == null` 时
     * 才给文本 run 打 `LCD_SUBPIXEL`，其余一律灰度 AA（避免彩边与 LCD 混合前提被破坏）。
     */
    private var frameTextLcdAllowed: Boolean = false

    private val uploaded = HashSet<Long>()
    private val uploadedTextures = HashSet<Long>()
    private val textureRequests = ArrayList<FrameImage>()
    private val uploadPlans = ArrayList<FrameTextureUpload>()
    private val dirtyProducer = if (dirty.enabled) FrameIrDirtyProducer(dirty) else null
    private var uploadBytes = 0L

    /** 上一帧读数（诊断用）。 */
    var lastGlyphInstances: Int = 0
        private set
    var lastRectInstances: Int = 0
        private set
    var lastUploads: Int = 0
        private set
    var lastRejectedGlyphs: Int = 0
        private set
    var lastImageInstances: Int = 0
        private set
    var lastImageUploads: Int = 0
        private set
    /** 上一帧实际发出的脏矩形条数（v5 脏生产开启时才有非零值）。 */
    var lastDirtyRects: Int = 0
        private set
    /** 上一帧发出的脏补丁上传条数（= [lastDirtyRects]；DIRTY 上传与脏矩形 1:1）。 */
    var lastDirtyUploads: Int = 0
        private set
    /** 上一帧脏补丁携带的像素字节数。 */
    var lastDirtyBytes: Long = 0
        private set

    /**
     * 编码一帧。
     *
     * @param images 本帧场景图（落点 + z 全由视图侧定）；缺省空集 = 只画字形与色块
     * @param frameVersion 写出的 FrameIR 版本；缺省 [FrameIr.VERSION_V4]（默认路径逐字节不变），
     *   显式传 [FrameIr.VERSION] 才写 v5 头
     * @param dirty 未直接传 `dirty` 配置时由构造参数决定；构造时 `dirty.enabled = true`
     *   会把本次编码的写出帧强制为 v5 并按缓存发脏补丁（保守回退整幅，见 [FrameIrDirtyConfig]）
     */
    fun encode(
        commands: List<DrawCmd>,
        generation: Long,
        backgroundColor: Int,
        images: FrameImages = FrameImages.EMPTY,
        frameVersion: Int = FrameIr.VERSION_V4,
        /** 内容区左沿（主正文/主内联图形的列原点；全屏底色不受它影响）。 */
        contentLeftPx: Float = 0f,
        /** `ShapePositionShift`（只作用于主内联图形，主文本不沾）。 */
        shapeShiftPx: Int = 0,
        /** 整帧内容区裁剪（内容区外的背景/图形/正文/内联图统一裁掉；全屏底色不裁）。 */
        frameClip: Clip = Clip.NONE,
        /**
         * 本帧不可变行顶快照（CAP-11）：非空时所有行顶一律读 `rowTops[row]`（Float，0 截断），
         * 越界行（负 / ≥ size）直接跳过该命令，不再回落到构造回调或 `?: 0`。
         */
        rowTops: FloatArray? = null,
        /**
         * CAP-53：本帧正文背后是否为「已知不透明纯底色」（无 CBG/背景图/立绘/div/图片层覆盖）。
         * 缺省 `false`（保留既有灰度 AA 口径）；生产由场景源按实际场景判定。
         */
        lcdPlainBackground: Boolean = false,
    ): ByteArray {
        frameContentLeftPx = contentLeftPx
        frameShapeShiftPx = shapeShiftPx
        this.frameClip = frameClip
        frameRowTops = rowTops?.takeIf { it.isNotEmpty() }
        frameMainTextZ = images.mainTextZ
        frameTextLcdAllowed = lcdPlainBackground &&
            ((backgroundColor ushr SHIFT_24) and BYTE_MASK) == BYTE_MASK
        val effectiveVersion = if (dirtyProducer != null) FrameIr.VERSION else frameVersion
        val b = when (effectiveVersion) {
            FrameIr.VERSION_V4 -> FrameIrBuilder(widthPx, heightPx)
            FrameIr.VERSION -> FrameIrBuilder.v5(widthPx, heightPx)
            else -> throw IllegalArgumentException("encode 仅支持 v4/v5（收到 version=$effectiveVersion）")
        }
        b.generation = generation
        b.backgroundColor = backgroundColor
        uploaded.clear()
        uploadedTextures.clear()
        textureRequests.clear()
        uploadPlans.clear()
        uploadBytes = 0
        pending.clear()
        seq = 0
        lastGlyphInstances = 0
        lastRectInstances = 0
        lastUploads = 0
        lastRejectedGlyphs = 0
        lastImageInstances = 0
        lastImageUploads = 0
        lastDirtyRects = 0
        lastDirtyUploads = 0
        lastDirtyBytes = 0

        // 整屏底色：z 最小，排完序仍是第一条
        collectRect(FloatRect(0f, 0f, widthPx.toFloat(), heightPx.toFloat()), backgroundColor, Short.MIN_VALUE)
        // 全部图片（CBG / 图层 / div / 内联图 / 竖带块）：落点与 z 已由视图侧算好，这里只收
        for (q in images.scene) collectSceneQuad(q)
        if (dirtyProducer != null) emitDirtyUploads(b, dirtyProducer) else emitPersistentUploads(b)
        // div 覆盖块：纯色片（底色/边框/子行色块/按下叠色）与子行字形段，落点、圆角、裁剪、颜色全在视图侧
        for (s in images.solids) collectSolid(s)
        for (t in images.texts) collectGlyphRunAt(t, wrap = true)
        for (cmd in commands) {
            when (val graphic = cmd.graphic) {
                is InlineGraphic.Rect -> collectInlineRect(cmd, graphic)
                // 图片段**不在这里画**：它的几何由视图侧（行顶 + 列游标 + 竖带切分）算进场景表，
                // 编码器再算一遍就是第二份权威（见 [FrameImages]）。
                is InlineGraphic.Image -> Unit
                is InlineGraphic.Space -> Unit
                null -> rowTopOf(cmd.row)?.let { top ->
                    collectConsoleText(cmd, frameContentLeftPx, top)
                }
            }
        }

        pending.sortWith(DRAW_ORDER)
        for (p in pending) {
            when (p) {
                is Pending.Quad -> b.quad(p.spec)
                is Pending.Rect -> b.rect(p.dst, p.colorArgb, p.z, p.clip)
                is Pending.Text -> writeTextRun(b, p)
            }
        }
        val out = b.encode()
        if (dirtyProducer != null) dirtyProducer.commit(uploadPlans)
        return out
    }

    /** 纯色片（整屏底色 / div 覆盖块）：只登记顺序，落笔在排序之后。 */
    private fun collectRect(dst: FloatRect, colorArgb: Int, z: Short, clip: Clip = Clip.NONE) {
        pending.add(Pending.Rect(dst, colorArgb, z, clip, seq++))
        lastRectInstances++
    }

    /**
     * 一块场景纯色 → 三条通道之一（**形状决定通道，不是调用点决定**）：
     * - 有圆角 ⇒ `QUAD_FLAG_ROUNDED`（片元距离场，四角半径走 `uv`，线序 TL/TR/BL/BR）；
     * - 有渐变停点 ⇒ 相邻停点一段的 `QUAD_FLAG_GRADIENT`；
     * - 都没有 ⇒ 直角矩形（`rect` 段，最便宜）。
     */
    private fun collectSolid(s: SceneSolid) {
        val effectiveClip = s.clip.intersect(frameClip)
        val radius = s.radiusPx
        if (radius != null && radius.size >= RADIUS_SLOTS) {
            pending.add(
                Pending.Quad(
                    QuadInstSpec(
                        id = 0L,
                        dst = s.dst,
                        // 线序 TL, TR, BL, BR（着色器 mode 6 的取法，见 canvas shader.wgsl）
                        uv = FloatRect(radius[LT], radius[RT], radius[LB], radius[RB]),
                        // SceneSolid.colorArgb 已是 ARGB（div 半透明底色/边框、按下叠色都靠它）
                        colorArgb = s.colorArgb,
                        z = s.z,
                        flags = FrameIr.QUAD_FLAG_ROUNDED,
                        clip = effectiveClip,
                    ),
                    seq++,
                ),
            )
            lastRectInstances++
            return
        }
        val stops = s.gradientArgb
        if (stops != null && stops.size >= MIN_GRADIENT_STOPS && s.dst.w > 0f) {
            collectGradientStops(s.dst, stops, s.z, effectiveClip)
            return
        }
        collectRect(s.dst, s.colorArgb, s.z, effectiveClip)
    }

    /** 一块渐变（等间距停点）→ 相邻停点一段的两停点四边形，共用 [SceneSolid] 的落点与 z。 */
    private fun collectGradientStops(dst: FloatRect, stops: IntArray, z: Short, clip: Clip) {
        val last = stops.size - 1
        for (i in 0 until last) {
            val x0 = dst.x + dst.w * i / last
            val x1 = dst.x + dst.w * (i + 1) / last
            if (x1 <= x0) continue
            pending.add(
                Pending.Quad(
                    QuadInstSpec(
                        id = 0L,
                        dst = FloatRect(x0, dst.y, x1 - x0, dst.h),
                        uv = stopUv(stops[i + 1]),
                        colorArgb = stops[i],
                        z = z,
                        flags = FrameIr.QUAD_FLAG_GRADIENT,
                        // 终点 alpha 走 blend 字节（v1 布局的预留字节，见 QUAD_FLAG_GRADIENT）
                        blend = (stops[i + 1] ushr SHIFT_24) and BYTE_MASK,
                        clip = clip,
                    ),
                    seq++,
                ),
            )
            lastRectInstances++
        }
    }

    /**
     * 一张图 → 一条 quad + （需要时）一条上传/触摸。同 id 在一帧内只传一次。
     *
     * `FrameImage.pixels == null` ⇒ 只触摸：字节已在显存，重传一张立绘是 MB 级浪费。
     * 上传的实际写出在场景收集之后由 [emitPersistentUploads] / [emitDirtyUploads] 统一负责，
     * 以保持 v4 字节顺序不变并让 v5 脏规划能看到完整的本帧图集。
     */
    private fun collectSceneQuad(q: SceneQuad) {
        val image = q.image
        val clip = q.clip.intersect(frameClip)
        if (isClippedOut(q.dst, q.clip, frameClip, clip)) return
        if (uploadedTextures.add(image.textureId)) textureRequests.add(image)
        var u0 = image.srcX.toFloat() / image.texWidthPx
        var u1 = (image.srcX + image.srcWidthPx).toFloat() / image.texWidthPx
        var v0 = image.srcY.toFloat() / image.texHeightPx
        var v1 = (image.srcY + image.srcHeightPx).toFloat() / image.texHeightPx
        if (q.flipX) { val t = u0; u0 = u1; u1 = t }
        if (q.flipY) { val t = v0; v0 = v1; v1 = t }
        pending.add(
            Pending.Quad(
                QuadInstSpec(
                    id = image.textureId,
                    dst = q.dst,
                    uv = FloatRect(u0, v0, u1, v1),
                    // colorArgb 按 RGB 语义，alpha 由显式 [SceneQuad.opacity] 决定（0 = 真透明）
                    colorArgb = ((q.opacity.coerceIn(0, SceneQuad.OPAQUE_ALPHA) shl SHIFT_24) or
                        (q.colorArgb and 0x00FFFFFF)),
                    z = q.z,
                    flags = FrameIr.QUAD_FLAG_TEX_STANDALONE,
                    clip = clip,
                    colorMatrix = q.colorMatrix,
                ),
                seq++,
            ),
        )
        lastImageInstances++
    }

    /**
     * 裁剪后完全落在可见范围之外的 quad 直接丢弃：既不进场景，也不触发首帧像素上传。
     * 注意空交（两盒不相交）的 `intersect` 结果也满足 `x1 <= x0`，不能只靠 `Clip.isActive` 判。
     */
    private fun isClippedOut(dst: FloatRect, own: Clip, frame: Clip, effective: Clip): Boolean {
        val clipped = own.isActive || frame.isActive
        return clipped && (
            effective.x1 <= effective.x0 || effective.y1 <= effective.y0 ||
                dst.x >= effective.x1 || dst.x + dst.w <= effective.x0 ||
                dst.y >= effective.y1 || dst.y + dst.h <= effective.y0
        )
    }

    /** v4 / 脏生产关闭：按首次出现顺序写整幅上传或触摸（旧字节路径原样保留）。 */
    private fun emitPersistentUploads(b: FrameIrBuilder) {
        for (image in textureRequests) {
            val px = image.pixels
            if (px != null) {
                b.uploads.addPersistent(image.textureId, image.texWidthPx, image.texHeightPx, px)
                uploadBytes += px.size.toLong()
                lastImageUploads++
            } else {
                b.uploads.touch(image.textureId)
            }
        }
    }

    /** v5 脏生产：规划全部独立纹理的上传，只有全帧 [FrameIrBuilder.encode] 成功后才提交缓存。 */
    private fun emitDirtyUploads(b: FrameIrBuilder, producer: FrameIrDirtyProducer) {
        producer.beginFrame()
        for (image in textureRequests) uploadPlans.add(producer.plan(image))
        for (plan in uploadPlans) {
            when (plan) {
                is FrameTextureUpload.Full -> {
                    b.uploads.addPersistent(plan.id, plan.width, plan.height, plan.pixels)
                    uploadBytes += plan.pixels.size.toLong()
                    lastImageUploads++
                }
                is FrameTextureUpload.Touch -> b.uploads.touch(plan.id)
                is FrameTextureUpload.Patch -> {
                    for (band in plan.bands) {
                        val patchBytes = copyRegion(plan.snapshot, plan.texWidth, band)
                        b.uploadDirtyRgba8(
                            FrameIrDirtyPatch(
                                id = plan.id,
                                textureWidth = plan.texWidth,
                                textureHeight = plan.texHeight,
                                x = band.x,
                                y = band.y,
                                w = band.w,
                                h = band.h,
                                pixels = patchBytes,
                            ),
                        )
                        uploadBytes += patchBytes.size.toLong()
                        lastImageUploads++
                        lastDirtyRects++
                        lastDirtyUploads++
                        lastDirtyBytes += patchBytes.size.toLong()
                    }
                }
            }
        }
    }

    /** 把整幅像素里的一条行带按行拷成紧凑的 `w*h*4` 补丁载荷。 */
    private fun copyRegion(pixels: ByteArray, texWidth: Int, band: FrameDirtyBand): ByteArray {
        val out = ByteArray(band.w * band.h * RGBA_BPP)
        val srcRowBytes = texWidth * RGBA_BPP
        val dstRowBytes = band.w * RGBA_BPP
        for (row in 0 until band.h) {
            val srcOff = (band.y + row) * srcRowBytes + band.x * RGBA_BPP
            pixels.copyInto(out, row * dstRowBytes, srcOff, srcOff + dstRowBytes)
        }
        return out
    }

    /**
     * 行顶唯一取值口（CAP-11）：快照非空时只读快照并做越界闸（负 / ≥ size ⇒ null = 整条
     * 命令跳过）；只有无快照的老直连调用方才回落到构造回调（且同样拒负行）。
     */
    private fun rowTopOf(row: Int): Float? {
        val tops = frameRowTops
        return if (tops != null) {
            tops.getOrNull(row)
        } else {
            rowTopPx(row).toFloat().takeIf { row >= 0 }
        }
    }

    private fun collectInlineRect(cmd: DrawCmd, rect: InlineGraphic.Rect) {
        val top = rowTopOf(cmd.row) ?: return
        val x = frameContentLeftPx + cmd.colStart * metrics.cellPixelWidth + frameShapeShiftPx +
            rect.xOffsetPx
        val y = top + rect.yOffsetPx
        val stops = rect.gradientArgb
        if (stops == null || stops.isEmpty()) {
            collectRect(
                FloatRect(x, y, rect.widthPx.toFloat(), rect.heightPx.toFloat()),
                rect.colorArgb or ALPHA_OPAQUE,
                frameMainTextZ,
                frameClip,
            )
            return
        }
        collectGradient(rect, x, y)
    }

    /**
     * 渐变矩形 → **相邻停点一段**的两停点四边形（见 [FrameIr.QUAD_FLAG_GRADIENT]）。
     *
     * 停点等间距铺满段宽（位置 `i/(n-1)`，与 Canvas 侧 `LinearGradient` 同口径），
     * 所以相邻两段在分界处取到同一个颜色、不会出现接缝。1 个停点 = 纯色。
     */
    private fun collectGradient(rect: InlineGraphic.Rect, x: Float, y: Float) {
        val stops = rect.gradientArgb ?: return
        val w = rect.widthPx
        val h = rect.heightPx.toFloat()
        if (stops.size < MIN_GRADIENT_STOPS || w <= 1) {
            // 旧 Canvas 只有 stops.size >= 2 才建 LinearGradient；否则回落实色 graphic.colorArgb
            collectRect(
                FloatRect(x, y, w.toFloat().coerceAtLeast(1f), h),
                rect.colorArgb or ALPHA_OPAQUE,
                frameMainTextZ,
                frameClip,
            )
            return
        }
        val last = stops.size - 1
        for (i in 0 until last) {
            val x0 = x + w.toFloat() * i / last
            val x1 = x + w.toFloat() * (i + 1) / last
            if (x1 <= x0) continue
            pending.add(
                Pending.Quad(
                    QuadInstSpec(
                        id = 0L,
                        dst = FloatRect(x0, y, x1 - x0, h),
                        uv = stopUv(stops[i + 1]),
                        colorArgb = stops[i],
                        z = frameMainTextZ,
                        flags = FrameIr.QUAD_FLAG_GRADIENT,
                        // 终点 alpha 走 blend 字节（v1 布局的预留字节，见 QUAD_FLAG_GRADIENT）
                        blend = (stops[i + 1] ushr SHIFT_24) and BYTE_MASK,
                        clip = frameClip,
                    ),
                    seq++,
                ),
            )
            lastRectInstances++
        }
    }

    /**
     * 主控制台命令文字：有逐字形前进格数时逐字形铺装（旧 Canvas 的逐字 `drawText` +
     * `textScaleX = advance*halfCell / measured`），否则退回整段整形。
     */
    private fun collectConsoleText(cmd: DrawCmd, contentLeft: Float, rowTop: Float) {
        val cellW = metrics.cellPixelWidth
        val advances = cmd.glyphAdvancesCells
        // CAP-53：行自带底色块（cmd.back）会垫在字下、且可能是半透明/任意色 ⇒ 该段强制灰度 AA。
        val lcd = frameTextLcdAllowed && cmd.back == null
        if (advances == null || advances.size != cmd.glyphs.size) {
            collectGlyphRunAt(
                SceneText.of(cmd, contentLeft + cmd.colStart * cellW, rowTop, frameMainTextZ),
                wrap = false,
                lcdSubpixel = lcd,
            )
            return
        }
        val fore = cmd.fore or ALPHA_OPAQUE
        var col = cmd.colStart.toFloat()
        var i = 0
        while (i < cmd.glyphs.size && col < cmd.colEnd) {
            val advance = advances[i]
            if (advance <= 0f) { i++; continue }
            // 起组：连续同（解析后族 / styleMask / 颜色）且 advance>0 的字形合并成一条 run。
            val g0 = cmd.glyphs[i]
            val font = BundledFontFamilies.resolve(g0.fontName).family
            val styleMask = g0.styleMask
            val startCol = col
            val groupGlyphs = ArrayList<GlyphKey>()
            val advList = ArrayList<Float>()
            var j = i
            var groupCol = col
            while (j < cmd.glyphs.size && groupCol < cmd.colEnd) {
                val a = advances[j]
                val gj = cmd.glyphs[j]
                val sameStyle = BundledFontFamilies.resolve(gj.fontName).family == font &&
                    gj.styleMask == styleMask
                if (a > 0f && sameStyle) {
                    groupGlyphs += gj
                    advList += a
                    groupCol += a
                    j++
                } else if (a <= 0f) {
                    j++
                } else {
                    break
                }
            }
            val sb = StringBuilder()
            for (g in groupGlyphs) appendCodePoint(sb, g.codePoint)
            val groupAdvancePx = advList.sum() * cellW
            pending.add(
                Pending.Text(
                    SceneText(groupGlyphs, contentLeft + startCol * cellW, rowTop, fore, frameMainTextZ),
                    wrap = false,
                    font = font,
                    str = sb.toString(),
                    vertical = false,
                    styleMask = styleMask,
                    seq = seq++,
                    advancesCells = advList.toFloatArray(),
                    groupAdvancePx = groupAdvancePx,
                    lcdSubpixel = lcd,
                ),
            )
            lastGlyphInstances += groupGlyphs.size
            col = groupCol
            i = j
        }
    }

    /**
     * 一段文本进待发队列：**只登记字符串与版面**，不取字形位图（v4 字形由 Rust 光栅）。
     *
     * 控制台文本 `wrap=false`（PRINTBUTTON 的半角格列坐标仍是命中权威，编码侧已断行）；
     * 自由排版 `wrap=true`，由 Rust 按盒宽断行并回传几何。
     */
    private fun collectGlyphRunAt(t: SceneText, wrap: Boolean, lcdSubpixel: Boolean = false) {
        if (t.glyphs.isEmpty()) return
        val advances = t.glyphAdvancesCells
        if (advances != null && advances.size == t.glyphs.size) {
            collectAdvanceGlyphs(t, advances, lcdSubpixel)
            return
        }
        // CAP-12：无逐字 advances 时拆出多个 (font, styleMask) 分组，各组的盒起点必须按前组
        // 前进宽累进（旧实现全复用 t.originX ⇒ 各段叠在同一原点）；宽框随之按新起点扣减。
        var cursorX = t.originX
        var groupStart = 0
        while (groupStart < t.glyphs.size) {
            val styleMask = t.glyphs[groupStart].styleMask
            val font = BundledFontFamilies.resolve(t.glyphs[groupStart].fontName).family
            var end = groupStart
            val sb = StringBuilder()
            while (end < t.glyphs.size &&
                t.glyphs[end].styleMask == styleMask &&
                BundledFontFamilies.resolve(t.glyphs[end].fontName).family == font
            ) {
                appendCodePoint(sb, t.glyphs[end].codePoint)
                end++
            }
            if (sb.isNotEmpty()) {
                pending.add(
                    Pending.Text(
                        t, wrap, font, sb.toString(), t.vertical, styleMask, seq++,
                        boxX = cursorX,
                        lcdSubpixel = lcdSubpixel,
                    ),
                )
                lastGlyphInstances += end - groupStart
                cursorX += estimatedAdvancePx(t.glyphs, groupStart, end)
            }
            groupStart = end
        }
    }

    /**
     * 无 advances 分段的前进宽估算（CAP-12）：按 [CellMetrics.cellsOf] 的半角格数 × 半角格宽，
     * 与布局/命中同一把宽度尺（全角 2 格、ASCII 1 格），保号不留缝也不重叠。
     */
    private fun estimatedAdvancePx(glyphs: List<GlyphKey>, start: Int, end: Int): Float {
        var cells = 0
        for (i in start until end) cells += metrics.cellsOf(glyphs[i].codePoint)
        return cells * metrics.cellPixelWidth
    }

    /** 逐字形前进铺装（div 子行 / 自由排版）：连续同样式合并成一条 run，落点按 advance 累进。 */
    private fun collectAdvanceGlyphs(t: SceneText, advances: FloatArray, lcdSubpixel: Boolean = false) {
        val cellW = metrics.cellPixelWidth
        var prefixCol = 0f
        var i = 0
        while (i < t.glyphs.size) {
            val advance = advances[i]
            if (advance <= 0f) { i++; continue }
            val g0 = t.glyphs[i]
            val font = BundledFontFamilies.resolve(g0.fontName).family
            val styleMask = g0.styleMask
            val groupGlyphs = ArrayList<GlyphKey>()
            val advList = ArrayList<Float>()
            var j = i
            var groupCol = prefixCol
            while (j < t.glyphs.size) {
                val a = advances[j]
                val gj = t.glyphs[j]
                val sameStyle = BundledFontFamilies.resolve(gj.fontName).family == font &&
                    gj.styleMask == styleMask
                if (a > 0f && sameStyle) {
                    groupGlyphs += gj
                    advList += a
                    groupCol += a
                    j++
                } else if (a <= 0f) {
                    j++
                } else {
                    break
                }
            }
            val sb = StringBuilder()
            for (g in groupGlyphs) appendCodePoint(sb, g.codePoint)
            val groupAdvancePx = advList.sum() * cellW
            val glyphScene = SceneText(
                groupGlyphs, t.originX + prefixCol * cellW, t.rowTopPx, t.colorArgb, t.z, t.clip,
            )
            pending.add(
                Pending.Text(
                    glyphScene,
                    wrap = false,
                    font = font,
                    str = sb.toString(),
                    vertical = t.vertical,
                    styleMask = styleMask,
                    seq = seq++,
                    advancesCells = advList.toFloatArray(),
                    groupAdvancePx = groupAdvancePx,
                    lcdSubpixel = lcdSubpixel,
                ),
            )
            lastGlyphInstances += groupGlyphs.size
            prefixCol = groupCol
            i = j
        }
    }

    /** 按排序后的画笔序写一条文本 run（样式 + 字符串 + run，命令流由 builder 同步落 TEXT）。 */
    private fun writeTextRun(b: FrameIrBuilder, p: Pending.Text) {
        val t = p.text
        // 格位路径：不再打 FIT_BOX 整盒拉伸；盒宽 = 本组目标前进宽（裁剪/参考用）。
        val hasAdvances = p.advancesCells != null
        val fitBox = !hasAdvances && p.fitBoxWidth > 0f
        val styleId = b.textStyle(
            textStyleSpec(p.font, p.wrap, p.vertical, p.styleMask, fitBox, p.lcdSubpixel),
        )
        val (off, len) = b.pushText(p.str)
        // 文字色带 alpha（busy 横带呼吸）；脚本 RGB-only 色（alpha=0）仍补不透明位
        val textArgb = if ((t.colorArgb ushr SHIFT_24) == 0) {
            t.colorArgb or ALPHA_OPAQUE
        } else {
            t.colorArgb
        }
        val boxX = p.boxX
        // 线格式 advances = 目标前进宽 px（码点序）；格数 × 半角格宽换算在编码侧完成。
        val advPx = p.advancesCells
            ?.map { it * metrics.cellPixelWidth }
            ?.toFloatArray()
        val runIndex = b.textRun(
            TextRunSpec(
                box = floatArrayOf(
                    boxX,
                    t.rowTopPx,
                    when {
                        p.wrap -> (widthPx - boxX).coerceAtLeast(1f)
                        hasAdvances -> p.groupAdvancePx
                        fitBox -> p.fitBoxWidth
                        else -> 0f
                    },
                    sizePx.toFloat() * TEXT_LINE_HEIGHT,
                ),
                strOff = off,
                strLen = len,
                styleId = styleId.toLong(),
                // 文字色带 alpha（busy 横带呼吸）；脚本 RGB-only 色（alpha=0）仍补不透明位
                colorArgb = textArgb.toLong(),
                flags = if (p.wrap) FrameIr.TEXT_RUN_FLAG_WRAP else 0,
                pad = 0,
                pad2 = 0,
                clip = t.clip.intersect(frameClip),
            ),
        )
        advPx?.let { b.textAdvances(runIndex, it) }
    }

    private fun textStyleSpec(
        font: String,
        wrap: Boolean,
        vertical: Boolean,
        styleMask: Int = 0,
        fitBox: Boolean = false,
        lcdSubpixel: Boolean = false,
    ): TextStyleSpec {
        var flags = 0L
        if (vertical) flags = flags or FrameIr.TEXT_STYLE_FLAG_VERTICAL.toLong()
        if (styleMask and STYLE_MASK_ITALIC != 0) flags = flags or FrameIr.TEXT_STYLE_FLAG_ITALIC.toLong()
        if (styleMask and STYLE_MASK_UNDERLINE != 0) flags = flags or FrameIr.TEXT_STYLE_FLAG_UNDERLINE.toLong()
        if (styleMask and STYLE_MASK_STRIKE != 0) flags = flags or FrameIr.TEXT_STYLE_FLAG_STRIKETHROUGH.toLong()
        val weight = if (styleMask and STYLE_MASK_BOLD != 0) FONT_WEIGHT_BOLD else FONT_WEIGHT_NORMAL
        var extra = 0L
        if (fitBox) extra = extra or FrameIr.TEXT_STYLE_EXTRA_FIT_BOX.toLong()
        if (lcdSubpixel) extra = extra or FrameIr.TEXT_STYLE_EXTRA_LCD_SUBPIXEL.toLong()
        return TextStyleSpec(
        fontId = FrameIrIds.fontId(font).toLong(),
        sizeQ = sizePx * FIXED_Q,
        weight = weight,
        letterSpacingQ = 0,
        // 行高 q16：与旧 Canvas `baselineOffsetOf` 的 `lineHeightPx` 同源（Rust 缺省 size×1.25）
        lineHeightQ = metrics.lineHeight * FIXED_Q,
        featuresOn = 0,
        featuresOff = 0,
        lang = ByteArray(TEXT_TAG_BYTES),
        script = ByteArray(TEXT_TAG_BYTES),
        flags = flags,
        align = 0,
        wrap = if (wrap) 0 else 2,
        maxLines = 0,
        firstIndentQ = 0,
        hangingIndentQ = 0,
        outlinePx = 0,
        glowPx = 0,
        shadowDx = 0,
        shadowDy = 0,
        outlineColor = 0,
        shadowColor = 0,
        tabStopQ = 0,
        pad0 = 0,
        extra = extra,
        pad1 = 0,
        )
    }

    /** 本帧上传字节数（诊断）。 */
    val lastUploadBytes: Long get() = uploadBytes

    /** (图片实例数, 图片上传数) —— 泵线程写、诊断线程读，弱一致即可。 */
    val lastImageStats: Pair<Int, Int> get() = lastImageInstances to lastImageUploads

    companion object {
        const val ALPHA_OPAQUE: Int = 0xFF000000.toInt()
        private const val FONT_WEIGHT_NORMAL = 400
        private const val FONT_WEIGHT_BOLD = 700
        private const val STYLE_MASK_BOLD = 1
        private const val STYLE_MASK_ITALIC = 2
        private const val STYLE_MASK_STRIKE = 4
        private const val STYLE_MASK_UNDERLINE = 8

        private const val BYTE_MASK = 0xFF
        private const val BYTE_MAX = 255f
        private const val SHIFT_8 = 8
        private const val SHIFT_16 = 16
        private const val SHIFT_24 = 24
        private const val RGBA_BPP = 4
        private const val CH_R = 0
        private const val CH_G = 1
        private const val CH_B = 2
        private const val CH_A = 3

        /** 圆角四边形要四个角半径（`uv` 四槽）才有完整形状；序 = CSS 的 LT/RT/RB/LB。 */
        private const val LT = 0
        private const val RT = 1
        private const val RB = 2
        private const val LB = 3

        private const val RADIUS_SLOTS = 4

        /** 文本 run 的盒高（逻辑 px）；字号 × 1.25 = 控制台缺省行高。 */
        private const val TEXT_LINE_HEIGHT = 1.25f

        /** 1/16 px 定点。 */
        private const val FIXED_Q = 16

        /** 样式里的语言/脚本 tag 固定 4 B（ASCII + NUL）。 */
        private const val TEXT_TAG_BYTES = 4

        private const val MIN_GRADIENT_STOPS = 2

        /** 收集序排序键：`(z, 收集单调序)`；同 z 内按命令流出现顺序交错（CAP-10），稳定排序。 */
        private val DRAW_ORDER = Comparator<Pending> { a, b ->
            var c = a.z.compareTo(b.z)
            if (c == 0) c = a.seq.compareTo(b.seq)
            c
        }

        fun argbToRgba(argb: IntArray): ByteArray {
            val out = ByteArray(argb.size * RGBA_BPP)
            for (i in argb.indices) {
                val v = argb[i]
                val base = i * RGBA_BPP
                out[base + CH_R] = ((v ushr SHIFT_16) and BYTE_MASK).toByte()
                out[base + CH_G] = ((v ushr SHIFT_8) and BYTE_MASK).toByte()
                out[base + CH_B] = (v and BYTE_MASK).toByte()
                out[base + CH_A] = ((v ushr SHIFT_24) and BYTE_MASK).toByte()
            }
            return out
        }

        /**
         * 把 [FrameIrReader] 解出的 v4/v5 帧结构**逐字节重编码**回线格式（decode → encode 往返）。
         *
         * 字段序/补齐/浮点位模式与 Rust `frame_ir::FrameBuilder::encode` 严格同源；
         * v5 追加 144 B 头与尾部 `DirtyRect[n_dirty]`，v4 保持 128 B 头且没有脏段。
         * `gradients` 停点段在 Kotlin 解码器里尚未建模（写侧恒 0），故带渐变停点的帧显式拒绝。
         */
        fun encodeDecoded(frame: DecodedFrame): ByteArray {
            val version = frame.header.version
            if (version != FrameIr.VERSION_V4 && version != FrameIr.VERSION) {
                throw FrameIrFormatException(
                    "encodeDecoded 仅支持 v4/v5（收到 version=$version）",
                )
            }
            val hasDirty = version == FrameIr.VERSION
            val h = frame.header
            val c = h.counts
            if (c.instances.glyphs != 0L || frame.glyphs.isNotEmpty()) {
                throw FrameIrFormatException("帧内字形段必须为空（n_glyphs=${c.instances.glyphs}）")
            }
            if (c.instances.gradients != 0L) {
                throw FrameIrFormatException("encodeDecoded 暂不支持 gradients 停点段（count=${c.instances.gradients}）")
            }
            validateDirtyCounts(frame, hasDirty)
            val out = ByteBuf(estimateSize(frame))

            // —— 128 B v4 头；v5 追加 16 B（n_dirty / dirty_flags / reserved4）——
            out.le32(FrameIr.MAGIC)
            out.le16(h.version)
            val tailFlags = (if (frame.colorMatrices.isNotEmpty()) FrameIr.MATRIX_FLAG_BIT else 0) or
                (if (frame.textAdvances.isNotEmpty()) FrameIr.HEADER_FLAG_TEXT_ADVANCES else 0)
            out.le16((h.flags and (FrameIr.MATRIX_FLAG_BIT or FrameIr.HEADER_FLAG_TEXT_ADVANCES).inv()) or tailFlags)
            out.le64(h.generation)
            out.le64(h.screenKey)
            out.le32(h.canvas.widthPx)
            out.le32(h.canvas.heightPx)
            out.le32(h.canvas.backgroundColor)
            writeF32(out, h.canvas.camera.left)
            writeF32(out, h.canvas.camera.top)
            writeF32(out, h.canvas.camera.right)
            writeF32(out, h.canvas.camera.bottom)
            out.le32(c.uploads.toInt())
            out.le32(c.instances.glyphs.toInt())
            out.le32(c.instances.quads.toInt())
            out.le32(c.instances.rects.toInt())
            out.le32(c.instances.gradients.toInt())
            out.le32(c.uploadBytes.toInt())
            out.le32(c.instances.specs.toInt())
            out.le32(c.fonts.toInt())
            out.le32(c.textRuns.toInt())
            out.le32(c.textStyles.toInt())
            out.le32(c.textBytes.toInt())
            writeF32(out, h.canvas.viewport.x)
            writeF32(out, h.canvas.viewport.y)
            writeF32(out, h.canvas.viewport.w)
            writeF32(out, h.canvas.viewport.h)
            writeF32(out, h.canvas.contentScale.x)
            writeF32(out, h.canvas.contentScale.y)
            out.le32(c.commands.toInt())
            out.le32(c.rubies.toInt())
            if (hasDirty) {
                out.le32(c.dirtyRects.toInt())
                out.le32(c.dirtyFlags.toInt())
                out.le64(c.reserved4)
            }

            // —— uploads 元数据 + 原样 blob（含条目间 4B 对齐填充）——
            for (u in frame.uploads.entries) {
                out.le64(u.id)
                out.le16(u.width)
                out.le16(u.height)
                out.write(u.format)
                out.write(u.flags)
                out.le16(0) // pad
                out.le32(u.pixels.offset)
                out.le32(u.pixels.length)
            }
            out.write(frame.uploads.blob)

            // —— quads（72 B）——
            for (q in frame.quads) {
                out.le64(q.id)
                writeRect(out, q.dst)
                writeRect(out, q.uv)
                out.le32(q.colorArgb)
                out.le16(q.z.toInt())
                out.write(q.flags)
                out.write(q.blend)
                writeClip(out, q.clip)
            }
            // —— rects（56 B）——
            for (r in frame.rects) {
                writeRect(out, r.rect)
                out.le32(r.colorArgb)
                out.le16(r.z.toInt())
                out.write(r.flags)
                out.write(0) // 保留
                out.le32(r.gradient.offset)
                out.le32(r.gradient.count)
                writeClip(out, r.clip)
            }
            // gradients 段：count 已在上面断言为 0，零字节。
            // —— specs（24 B）——
            for (s in frame.specs) {
                out.le64(s.id)
                out.le32(s.fontId)
                out.le32(s.codePoint)
                out.le32(s.sizePx)
                out.write(s.styleMask)
                out.write(s.flags)
                out.le16(0) // reserved
            }
            // —— cmds（16 B）——
            for (cmd in frame.commands) {
                out.write(cmd.op)
                out.write(cmd.flags)
                out.write(cmd.opacity)
                out.write(0) // 保留
                out.le32(cmd.index)
                out.le32(0)
                out.le32(0)
            }

            // —— §17.2 尾部四段：text_styles → text_runs → text_strings → ruby ——
            for (s in frame.text.styles) writeTextStyle(out, s)
            for (r in frame.text.runs) writeTextRun(out, r)
            out.write(frame.text.strings)
            for (rb in frame.text.rubies) writeRuby(out, rb)

            // —— v5 尾部脏矩形段（在全部 v4 段之后）——
            if (hasDirty) {
                for (r in frame.dirtyRects) {
                    out.le32(r.uploadIndex)
                    out.le16(r.x)
                    out.le16(r.y)
                    out.le16(r.w)
                    out.le16(r.h)
                    out.le16(r.flags)
                    out.le16(r.pad)
                }
            }

            // 可选尾段往返保留：bit0 颜色矩阵块在前、bit1 文本 advances 尾段在后，与 builder 共用同一写出实现。
            writeColorMatrixTail(out, frame.colorMatrices, frame.quadMatrixIndices)
            writeTextAdvancesTail(out, frame.textAdvances)

            return out.toByteArray()
        }

        private fun writeF32(out: ByteBuf, v: Float) = out.le32(v.toRawBits())

        private fun writeRect(out: ByteBuf, r: FloatRect) {
            writeF32(out, r.x)
            writeF32(out, r.y)
            writeF32(out, r.w)
            writeF32(out, r.h)
        }

        /** v2/v3 实例尾部 clip：5×f32 + u32 pad（与 Rust `Clip::encode` 同源）。 */
        private fun writeClip(out: ByteBuf, clip: Clip) {
            writeF32(out, clip.x0)
            writeF32(out, clip.y0)
            writeF32(out, clip.x1)
            writeF32(out, clip.y1)
            writeF32(out, clip.radius)
            out.le32(0)
        }

        private fun writeTextStyle(out: ByteBuf, s: TextStyleSpec) {
            out.le32(s.fontId.toInt())
            out.le16(s.sizeQ)
            out.le16(s.weight)
            out.le16(s.letterSpacingQ)
            out.le16(s.lineHeightQ)
            out.le32(s.featuresOn.toInt())
            out.le32(s.featuresOff.toInt())
            out.write(s.lang)
            out.write(s.script)
            out.le32(s.flags.toInt())
            out.write(s.align)
            out.write(s.wrap)
            out.le16(s.maxLines)
            out.le16(s.firstIndentQ)
            out.le16(s.hangingIndentQ)
            out.write(s.outlinePx)
            out.write(s.glowPx)
            out.write(s.shadowDx and BYTE_MASK)
            out.write(s.shadowDy and BYTE_MASK)
            out.le32(s.outlineColor.toInt())
            out.le32(s.shadowColor.toInt())
            out.le16(s.tabStopQ)
            out.le16(s.pad0)
            out.le32(s.extra.toInt())
            out.le32(s.pad1.toInt())
        }

        private fun writeTextRun(out: ByteBuf, r: TextRunSpec) {
            for (v in r.box) writeF32(out, v)
            out.le32(r.strOff.toInt())
            out.le32(r.strLen.toInt())
            out.le32(r.styleId.toInt())
            out.le32(r.colorArgb.toInt())
            out.le16(r.flags)
            out.le16(r.pad)
            out.le32(r.pad2.toInt())
            writeF32(out, r.clip.x0)
            writeF32(out, r.clip.y0)
            writeF32(out, r.clip.x1)
            writeF32(out, r.clip.y1)
            writeF32(out, r.clip.radius)
        }

        private fun writeRuby(out: ByteBuf, rb: RubySpec) {
            out.le32(rb.runIndex.toInt())
            out.le32(rb.baseOff.toInt())
            out.le32(rb.baseLen.toInt())
            out.le32(rb.annoOff.toInt())
            out.le32(rb.annoLen.toInt())
            out.le16(rb.sizePermille)
            out.le16(rb.pad)
        }

        /** 预分配容量估计（仅性能，不影响正确性；ByteBuf 会自动扩容）。 */
        private fun estimateSize(frame: DecodedFrame): Int {
            val c = frame.header.counts
            val headerBytes = if (frame.header.version == FrameIr.VERSION) {
                FrameIr.HEADER_SIZE
            } else {
                FrameIr.HEADER_SIZE_V4
            }
            val dirtyBytes = if (frame.header.version == FrameIr.VERSION) {
                frame.dirtyRects.size * FrameIr.DIRTY_RECT_SIZE
            } else {
                0
            }
            val matrixBytes = frame.colorMatrices.size * FrameIr.COLOR_MATRIX_SIZE +
                frame.quadMatrixIndices.size * FrameIr.U32_BYTES + FrameIr.U32_BYTES
            return headerBytes +
                c.uploads.toInt() * FrameIr.UPLOAD_META_SIZE + c.uploadBytes.toInt() +
                c.instances.quads.toInt() * FrameIr.QUAD_INST_SIZE +
                c.instances.rects.toInt() * FrameIr.RECT_INST_SIZE +
                c.instances.specs.toInt() * FrameIr.SPEC_SIZE +
                c.commands.toInt() * FrameIr.CMD_SIZE +
                c.textStyles.toInt() * FrameIr.TEXT_STYLE_SIZE +
                c.textRuns.toInt() * FrameIr.TEXT_RUN_SIZE +
                c.textBytes.toInt() +
                c.rubies.toInt() * FrameIr.RUBY_SIZE +
                dirtyBytes + matrixBytes
        }
    }
}

/** v4 禁止携带 v5 脏头/脏矩形；v5 的 n_dirty 必须与列表一致，两条保留字段必须为 0。 */
private fun validateDirtyCounts(frame: DecodedFrame, hasDirty: Boolean) {
    val c = frame.header.counts
    val reservedNonZero = c.dirtyFlags != 0L || c.reserved4 != 0L
    if (!hasDirty) {
        val carriesDirty = frame.dirtyRects.isNotEmpty() || c.dirtyRects != 0L
        if (carriesDirty || reservedNonZero) {
            throw FrameIrFormatException("v4 帧不能携带 v5 脏段头/脏矩形")
        }
        return
    }
    if (c.dirtyRects != frame.dirtyRects.size.toLong() || reservedNonZero) {
        throw FrameIrFormatException(
            "v5 脏段计数不一致或头保留字段非 0：n_dirty=${c.dirtyRects} " +
                "rects=${frame.dirtyRects.size} dirty_flags=${c.dirtyFlags} reserved4=${c.reserved4}",
        )
    }
}

private const val UNICODE_BMP_MAX = 0xFFFF
private const val SUPPLEMENTARY_BASE = 0x10000
private const val HIGH_SURROGATE_BASE = 0xD800
private const val LOW_SURROGATE_BASE = 0xDC00
private const val SURROGATE_SHIFT = 10
private const val SURROGATE_MASK = 0x3FF
private const val BYTE_MASK_TOP = 0xFF
private const val BYTE_MAX_TOP = 255f
private const val SHIFT_16_TOP = 16
private const val SHIFT_8_TOP = 8

/** 码点 → UTF-16（KMP common 没有 appendCodePoint）。 */
private fun appendCodePoint(sb: StringBuilder, cp: Int) {
    if (cp <= UNICODE_BMP_MAX) {
        sb.append(cp.toChar())
    } else {
        val v = cp - SUPPLEMENTARY_BASE
        sb.append((HIGH_SURROGATE_BASE + (v shr SURROGATE_SHIFT)).toChar())
        sb.append((LOW_SURROGATE_BASE + (v and SURROGATE_MASK)).toChar())
    }
}

/** 渐变终点色塞进 `uv`（rgb 0..1，w = 轴：0 水平）。 */
private fun stopUv(argb: Int): FloatRect = FloatRect(
    ((argb ushr SHIFT_16_TOP) and BYTE_MASK_TOP) / BYTE_MAX_TOP,
    ((argb ushr SHIFT_8_TOP) and BYTE_MASK_TOP) / BYTE_MAX_TOP,
    (argb and BYTE_MASK_TOP) / BYTE_MAX_TOP,
    0f,
)
