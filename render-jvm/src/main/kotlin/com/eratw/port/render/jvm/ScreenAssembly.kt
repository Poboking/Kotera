package com.eratw.port.render.jvm

import com.eratw.port.core.font.FontSidecarCatalog
import com.eratw.port.core.host.IMAGE_DECODER_SLOT
import com.eratw.port.core.host.ImageDecoderHost
import com.eratw.port.core.host.InputRequest
import com.eratw.port.core.host.ResourceContents
import com.eratw.port.core.host.SPRITE_SLOT
import com.eratw.port.core.host.SpritePool
import com.eratw.port.core.host.mouseStateOf
import com.eratw.port.core.mod.EraA3AssetOverlay
import com.eratw.port.core.proc.GameSession
import com.eratw.port.render.Grid
import com.eratw.port.render.HitTarget
import com.eratw.port.render.adapter.ConsoleFeed
import com.eratw.port.render.button.ButtonAcceptance
import com.eratw.port.render.displaylist.DrawCmd
import com.eratw.port.render.displaylist.InlineGraphic
import com.eratw.port.render.glyph.CellMetrics
import com.eratw.port.render.glyph.GlyphCache
import com.eratw.port.render.glyph.GlyphRaster
import com.eratw.port.render.glyph.TextMetrics
import com.eratw.port.render.ir.FloatRect
import com.eratw.port.render.ir.FrameImage
import com.eratw.port.render.ir.FrameIrDirtyConfig
import com.eratw.port.render.ir.FrameIrSceneSource
import com.eratw.port.render.ir.FrameSceneInline
import com.eratw.port.render.ir.FrameSceneLayout
import com.eratw.port.render.ir.FrameSceneProviders
import com.eratw.port.render.ir.SceneQuad
import com.eratw.port.render.ir.SceneTextStyle
import com.eratw.port.render.sprite.Raster
import com.eratw.port.render.sprite.SpriteTable
import com.eratw.port.render.view.ConsoleFrame
import com.eratw.port.render.view.ConsoleScreen
import com.eratw.port.render.view.GraphicGeometry
import com.eratw.port.render.view.GraphicsLayer
import com.eratw.port.render.view.ImageFrame
import com.eratw.port.render.view.RowLayout
import com.eratw.port.render.view.ScreenComposer
import com.eratw.port.render.view.ScreenLayout
import com.eratw.port.render.view.ScreenScene
import com.eratw.port.render.view.ShapePositionShift
import com.eratw.port.render.view.SpritePlacement
import java.nio.file.Path
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.math.ceil

/**
 * 「会话 → 一帧像素」的装配体（CONTRACT-DESKTOP-1 D-2 下沉）。
 *
 * 本节点的职责只有一件事：把 [GameSession] 的 console / graphics 队列按版面合成成一张
 * [Raster]，并把点击 / 滚动换算成入队或直接提交。**它不关心像素最后去哪** ——
 * `:tools:uipreview` 把它编码成 PNG 走 HTTP，`:desktop` 把它贴到窗口。
 *
 * ## 为什么要下沉
 *
 * 这段装配（版面反推 → 合成器 → 帧 → 字形缓存 → 光栅 → 图形层 → 墨迹后处理 → 命中链）
 * 原本整段住在 `PreviewRenderer` 里，而该类所在模块带 Compose/Skiko。桌面产物一旦依赖它，
 * 就把整套 Skiko 拖进包体。按铁律 11（一段语义只落在它归属的那一层），装配归渲染配件层，
 * 各宿主只做「贴到哪」与「事件从哪来」。
 *
 * ## 线程契约（与真机 `CanvasConsoleView` 同构）
 *
 * - **VM 线程（生产者）**：写 console sink（core 内部）与 [graphicsLayer] 队列
 *   （经本类 init 装上的 [JvmGraphicsSink]，与 Android `GameHost.installGraphics` 同一注入点）。
 * - **泵线程（唯一消费者）**：只有它碰 [feed] / [screen] / [glyphCache] / [inkPainter]。
 *   字形缓存与墨迹笔都不是线程安全的，这条独占是硬要求。
 * - **事件线程（提交者）**：只调 [requestTap] / [requestScroll] 入队，或直接
 *   `session.inputSink.submit`（`QueueInputSink` 内部有锁，跨线程提交安全）。
 *
 * @param session 已装配好的纯 JVM 会话
 * @param columns 目标半角格数；必须与 `session.consoleWidth` 同值（[ConsoleFeed] 构造期要求）
 * @param screenW 画布宽（像素）
 * @param screenH 画布高（像素，精确等于合成结果高度）
 * @param densityDpi 设备密度，只进 [ScreenLayout.fixedColumns] 的 18dp 兜底
 * @param wallMs 单次推进墙钟预算（0 = 关）；见 [WallGuard]
 * @param glyphRasterOverride null = 用 [AwtGlyphRaster]（真字形）；测试注 Static 占位
 * @param substituteFontFamily 度量链的替代族（语料自带字体的子集家族名）
 * @param frameIrDirty FrameIR v5 脏矩形生产配置（默认 [FrameIrDirtyConfig.DISABLED] = 产 v4，
 *   字节路径与接入前逐字节一致）；传 `FrameIrDirtyConfig(enabled = true)` 才产 v5 脏帧
 */
// 装配体：形参就是它的全部输入（收成配置对象只是换个地方摊开）；成员数是装配线本身的条数
// （场景/请求/泵/命中各一组），拆类会把「泵线程独占」这份状态拆散到多个对象。
@Suppress("LongParameterList", "TooManyFunctions")
class ScreenAssembly(
    val session: GameSession,
    val columns: Int,
    val screenW: Int,
    val screenH: Int,
    densityDpi: Int = ScreenLayout.DENSITY_BASE_DPI,
    wallMs: Long = DEFAULT_WALL_MS,
    glyphRasterOverride: GlyphRaster? = null,
    substituteFontFamily: String = DEFAULT_SUBSTITUTE_FONT_FAMILY,
    /**
     * true = 保留参考渲染（InkPainter/AwtGlyphRaster，测试 oracle）；
     * false = 产品路径只产 FrameIR，不跑任何参考光栅。
     */
    private val referenceRender: Boolean = true,
    /** 阶段 2 的 KTX2 上传口；null = 仅测试环境，回退 RGBA8。 */
    private val ktx2Uploader: Ktx2Uploader? = null,
    /** FrameIR v5 脏矩形生产配置；默认关闭 = v4 字节路径逐字节不变。 */
    val frameIrDirty: FrameIrDirtyConfig = FrameIrDirtyConfig.DISABLED,
) {

    /**
     * 生效图片资源根：`<gameRoot>/resources` 为空镜像时按 `resources.lock` 的 `path_hint`
     * 解析到素材分仓（如 `../eratw-resources`），见 [GameResourceRoot.resolve]。
     * 资源表装载与文件层兜底共用这一根；声明在 init 之前，装配期按声明顺序先算好。
     */
    val resourcesRoot: Path = GameResourceRoot.resolve(Path.of(session.gameRoot))

    init {
        require(columns >= 1) { "columns 必须至少 1 半角格，实到 $columns" }
        require(screenW >= 1 && screenH >= 1) { "--screen 尺寸必须为正，实到 ${screenW}x$screenH" }
        installResourceContents()
    }

    /**
     * 桌面装配的图片宿主接线：CSV 资源表 + `GCREATEFROMFILE` 宿主解码通道。
     *
     * 不装表时 `SPRITECREATED`/`SPRITEWIDTH` 恒 0，语料里的立绘、背景（`@背景图片打印` 先查
     * `SPRITEWIDTH(图片名)`）全部画不出来；不装解码通道时 core 自带解码器对有损 WebP 与
     * 索引 PNG 返回 0。与 Android `GameHost.installGraphics` 同两个槽、同 `ResourceContents` 语义。
     * 测试/无 `resources` 的游戏根：扫到空表，不产生副作用。
     */
    private fun installResourceContents() {
        val aux = session.store.aux
        aux.slot<ImageDecoderHost>(IMAGE_DECODER_SLOT) { JvmImageDecoderHost() }
        val pool = aux.slot<SpritePool>(SPRITE_SLOT) { SpritePool() }
        val host = JvmResourceFileHost(Path.of(session.gameRoot), resourcesRoot)
        ResourceContents.load(
            pool,
            host,
            session.assetOverlay ?: EraA3AssetOverlay.AssetMap.EMPTY,
        )
    }

    /** 生效版面：字号 / 行高 / 列宽的唯一权威。 */
    val layout: ScreenLayout = ScreenLayout.fixedColumns(screenW, densityDpi, columns)

    /** 反推出的生效字号（像素）。 */
    val fontPixelSize: Int = layout.fontPixelSize

    /** 生效度量（必须与 [feed] 的 metrics 同一实例，`ConsoleFeed` 构造期要求）。 */
    val metrics: CellMetrics = layout.metrics

    /** 命中窗口行数。 */
    val heightLines: Int = layout.heightLinesFor(screenH)

    /** 渲染侧屏幕（消费侧装配体）。 */
    val screen: ConsoleScreen = ConsoleScreen(
        clientWidth = columns,
        maxLog = Grid.MAX_LOG_DEFAULT,
        heightLines = heightLines,
    )

    /**
     * 按名取图口（sprite 表 → 文件兜底；同时喂 [feed] 的展平询宽与 [InkPainter]）。
     *
     * 声明在 [composer] 之前：合成器的 div 子行展平器要拿同一份尺寸源
     * （图元缺宽推宽 + miss 判定的唯一入口），属性初始化按声明顺序执行。
     */
    val imageFrames: JvmImageFrames = JvmImageFrames(
        java.nio.file.Path.of(session.gameRoot),
        session.store.aux,
        resourcesRoot = resourcesRoot,
    )

    init {
        // 把文件图尺寸查询登记进 aux：控制台折行的 `<img src>` 折宽要按**文件图**算（原版走
        // GameImageFiles），只接 SpritePool 会让「图能画出来、文本层却仍打 AltText」两套答案打架。
        session.store.aux.slot(com.eratw.port.core.host.IMAGE_SIZE_QUERY_SLOT) {
            com.eratw.port.core.host.ImageSizeQuery { name ->
                imageFrames.frame(name)?.let {
                    com.eratw.port.core.host.ImageSizePx(it.srcW, it.srcH)
                }
            }
        }
    }

    /** 几何与排版换算（画布高精确等于 [screenH]）。 */
    val composer: ScreenComposer = ScreenComposer(
        clientWidthCells = columns,
        heightLines = heightLines,
        metrics = metrics,
        canvasHeightPx = screenH,
        sizeSource = imageFrames,
        // 脚本 px 的两把尺（字号 / 行高）：与 [feed] 的 `scriptFontPixelSize` 同一来源
        // （会话生效 `Config`）。div 覆盖块的锚点、margin/border/padding、面板高与子行推进
        // 全在脚本像素单位上（`ConsoleDivPart.cs:178/:202`），漏接这两项就会与同屏的
        // `<img>` 尺寸分叉（语料 `神签.ERB:64/80` 的图文并排实测压边 37px）。
        scriptFontPixelSize = session.scriptFontPixelSize,
        scriptLineHeightPx = session.scriptLineHeightPx,
    )

    private val frame = ConsoleFrame(composer)

    /** 场景取图口：背景/CBG/立绘/图层/内联图共用**同一个**实例（同代次缓存，不各建一份）。 */
    private val sceneImages: JvmSceneImageResolver =
        JvmSceneImageResolver(imageFrames, ktx2 = ktx2Uploader)

    /**
     * 形状位移（`Config.DrawingParam_ShapePositionShift`）：与 Android `CanvasConsoleView.shapeShiftPx`
     * 同源 [ShapePositionShift.of]（`max(2, FontSize/6)`）。桌面此前恒 0，导致：
     * - div 子行图形/内联 `<img>` 比 Android/原版少 shift；
     * - 语料 `Flan_UI.ERB:165` 按 `L_SHAPE_SHIFT` 反扣 xpos 的 `SETIMAGELAYERL` 在桌面多偏 3px
     *   （帧可见内容与 div 对不齐）。
     * 会话生效字号是 `session.scriptFontPixelSize`（构造期固定，与 `feed`/装配同一尺）。
     */
    private val shapeShiftPx: Int = ShapePositionShift.of(session.scriptFontPixelSize)

    /**
     * 同一份 `ConsoleFrame → FrameIR` 装配口（阶段 3 W8-a；v5 脏帧由 [frameIrDirty] 开关）。
     *
     * 只由泵线程使用；`pump()` 内部每帧先 `frame.invalidate()`，所以 `frame.copyLastCommandsInto`
     * 拿到的是**完整场景**的画笔序，而不是脏区片段。
     */
    private val frameIrSource: FrameIrSceneSource by lazy {
        FrameIrSceneSource(
            frame = frame,
            screen = screen,
            metrics = metrics,
            layout = FrameSceneLayout(
                widthPx = composer.canvasWidthPx,
                heightPx = screenH,
                rowTopPx = { row, rowCount -> composer.rowTopPx(row, rowCount) },
            ),
            entryOf = { key, _ -> glyphCache.get(key) },
            providers = FrameSceneProviders(
                scene = { sceneOf() },
                background = { graphicsLayer.background },
                div = { frame.lastDivOverlay },
                imageLayers = { graphicsLayer.imageLayers },
                images = sceneImages,
                style = SceneTextStyle(
                    fontPixelSize = session.scriptFontPixelSize,
                    shapeShiftPx = shapeShiftPx,
                ),
                // 内联 `<img>`（S4 §2 P4-5 5a）：几何在桌面这一侧（要 DecodedPixels 与帧元数据），
                // 落表/z 序归共享装配器。此前桌面这条路径恒空 —— 语料里 24 处 PRINT_IMG 与
                // HTML_PRINT 的 `<img>`（TITLE.ERB:60 的标题图、立绘都走它）全都不上屏。
                inline = FrameSceneInline { commands, plan -> inlineSceneQuads(commands, plan) },
                // 焦点通道（S4 §10.5）：命中链的「被指着按钮」→ 场景装配层换字色。
                // 此前桌面 v4 装配没有这条，指针下的选项永远不换 `ButtonColor`（默认 0xFFFF00）。
                focusedButton = { focusedButtonNow() },
            ),
            dirty = frameIrDirty,
        )
    }

    /** 帧号：只增；给 wgpu 泵的 generation fail-closed 用。 */
    private var frameIrGeneration = 0L

    /**
     * 产出本帧 FrameIR 字节（必须在 [pump] 返回非 null 后、泵线程内调用）。
     *
     * 缺省（[frameIrDirty] 关闭）产 v4；开启时产 v5（144 B 头 + 脏矩形段 + 脏补丁上传）。
     * 这是桌面 wgpu 路径的**唯一**帧出口；Android 的 `CanvasConsoleView.installFrameSink` 走
     * 同一个 `FrameIrEncoder`，两边命令流/几何换算同源。
     */
    fun encodeFrameIr(): ByteArray {
        frameIrGeneration += 1
        return frameIrSource.encode(frameIrGeneration)
    }

    /**
     * wgpu 淘汰回执：把宿主上一帧 `last_stats` 里 touch 失败的独立纹理 id 喂给场景图源
     *（清 sent/gidSent），下一帧 [encodeFrameIr] 自动把这些纹理带整幅字节重传。
     */
    fun onWgpuUploadReceipt(missingTextureIds: LongArray, truncated: Boolean = false) {
        sceneImages.onFrameStats(missingTextureIds, truncated)
    }

    // ------------------------------------------------------------------
    // 内联 `<img>`（S4 §2 P4-5 5a）
    // ------------------------------------------------------------------

    /**
     * 内联图（`<img>` / 竖带块）→ 场景四边形（正文之下，[INLINE_Z_SCENE]）。
     *
     * 与 Android `CanvasConsoleView.inlineQuads`（`CanvasConsoleView.kt:5745`）逐式同源：
     * `inlineSize` 定框、`artRowScale` 只在**纯图行**被 `RowLayout` 压过时缩、
     * `spriteDestRect` 吃 `DestBaseSize`/`BasePosition`/动画 `Offset`。表序 = 命令序，
     * 同 z 时渲染核心按 z 稳定排序 ⇒ 上屏序 = Canvas 逐命令落笔序。
     *
     * 与 Android 的两处**已知差异**（都登记在此，不是疏漏）：
     * 1. ~~**按下图不换**~~ ⇒ 已接（S4 §10.5）：焦点通道到位后，`srcb` 换图判式与旧路径
     *    `ScreenComposer.drawInlineImage` 共用同一个 `InlineGraphic.graphicPressed`
     *    （行相等 + 列区间半开相交，kind 无关）；按下图查不到时退主图（`ConsoleImagePart.cs:164`）。
     *    仍**不换**的只剩竖带块（[bandInlineQuads]）：旧路径同样整块不回落 altText、不换图
     *    （`drawInlineBandStack` 早退），两边同口径。
     * 2. 内容原点 = 画布原点（桌面没有内容留白/内边距），故原点只加列游标与 `shapeShift`
     *    （桌面 `shapeShiftPx = ShapePositionShift.of(fontPixelSize)`，与 `SceneTextStyle` 同值）。
     */
    private fun inlineSceneQuads(commands: List<DrawCmd>, plan: RowLayout.Plan?): List<SceneQuad> {
        if (plan == null) return emptyList()
        val focused = focusedButtonNow()
        val out = ArrayList<SceneQuad>()
        for (cmd in commands) addInlineQuads(cmd.graphic as? InlineGraphic.Image, cmd, focused, plan, out)
        return out
    }

    /** 一条命令的内联图 → 四边形（非图形段 / 行号越界 ⇒ 什么都不加）。 */
    private fun addInlineQuads(
        image: InlineGraphic.Image?,
        cmd: DrawCmd,
        focused: HitTarget?,
        plan: RowLayout.Plan,
        out: MutableList<SceneQuad>,
    ) {
        val row = cmd.row
        if (image == null || row < 0 || row >= plan.tops.size) return
        val originLeft = cmd.colStart * metrics.cellPixelWidth + shapeShiftPx
        val bands = image.bandResources
        if (bands.isNullOrEmpty()) {
            // 焦点/按下换图（`ConsoleImagePart.cs:163-167`）：与旧路径同一个判式（行相等 +
            // 列区间半开相交、kind 无关），见 [InlineGraphic.graphicPressed]。
            val emphasized = focused != null &&
                InlineGraphic.graphicPressed(cmd, focused.row, focused.colStart, focused.colEnd)
            singleInlineQuad(image, emphasized, originLeft, row, plan)?.let { out.add(it) }
        } else {
            bandInlineQuads(image, bands, originLeft, row, plan, out)
        }
    }

    /** 单张内联图（缺帧 / 尺寸非正 / 源矩形被裁空 ⇒ null：交给缺帧回落，不在场景里造项）。 */
    private fun singleInlineQuad(
        image: InlineGraphic.Image,
        emphasized: Boolean,
        originLeft: Float,
        row: Int,
        plan: RowLayout.Plan,
    ): SceneQuad? {
        val (frameImage, frame) = inlineFrame(image, emphasized)
            ?.let { (resource, frame) -> sceneImages.image(resource, upload = true)?.let { it to frame } }
            ?: return null
        return inlineQuad(frameImage, frame, image, originLeft, row, plan)
    }

    /** 内联图四边形：目标尺寸 + art 行的纵缩 k + `DestBaseSize` 摆位（尺寸非正 ⇒ null）。 */
    private fun inlineQuad(
        frameImage: FrameImage,
        frame: ImageFrame,
        image: InlineGraphic.Image,
        originLeft: Float,
        row: Int,
        plan: RowLayout.Plan,
    ): SceneQuad? {
        val w = GraphicGeometry.inlineSize(image.widthPx, frame.width)
        val h = GraphicGeometry.inlineSize(image.heightPx, frame.height)
        return if (w <= 0 || h <= 0) {
            null
        } else {
            val k = if (plan.artOnly[row]) {
                GraphicGeometry.artRowScale(
                    h.toFloat(),
                    plan.heights[row],
                    metrics.lineHeight.toFloat(),
                    image.rowSpan,
                )
            } else {
                1f
            }
            val place = GraphicGeometry.spriteDestRect(
                w, h, frame.destW, frame.destH,
                frame.basePosX, frame.basePosY, frame.offsetX, frame.offsetY,
                frame.srcW, frame.srcH, frame.anime,
            )
            val left = originLeft + place[GraphicGeometry.PLACE_X] * k
            val top = plan.tops[row] + image.yOffsetPx + place[GraphicGeometry.PLACE_Y] * k
            SceneQuad(
                frameImage,
                FloatRect(
                    left,
                    top,
                    place[GraphicGeometry.PLACE_W] * k,
                    place[GraphicGeometry.PLACE_H] * k,
                ),
                INLINE_Z_SCENE,
                flipX = image.flipX,
                flipY = image.flipY,
            )
        }
    }

    /**
     * 焦点/按下换图后的实际取图口：返回 (资源名, 帧)。
     *
     * `srcb` 换图（`ConsoleImagePart.cs:163-167`）先取 [InlineGraphic.Image.drawResource]；
     * 按下图没注册时退主图（`:164` 的 `cImageB == null` 判式），与旧路径 `drawInlineImage`
     * 同一两步。两张都没有 = null（交给缺帧回落）。
     */
    private fun inlineFrame(image: InlineGraphic.Image, emphasized: Boolean): Pair<String, ImageFrame>? {
        val requested = image.drawResource(emphasized)
        val frame = imageFrames.frame(requested)
        if (frame != null) return requested to frame
        return if (requested == image.resource) {
            null
        } else {
            imageFrames.frame(image.resource)?.let { image.resource to it }
        }
    }

    /**
     * 竖带块：把 [InlineGraphic.Image.bandResources] 的切片锚定在首行上沿，**自上而下逐片堆叠**
     * 到 [InlineGraphic.Image.widthPx]×[InlineGraphic.Image.heightPx] 的目标矩形里，每片目标高
     * 按源高占比分配（`CanvasConsoleView.bandQuads`，`CanvasConsoleView.kt:5839`）。
     *
     * 为什么不能只画首片：eraTW 标题图是 `SPRITECREATE "TW_titleNNN", RM_TITLE, 0, N*16, 1041, 16`
     * 切出的 35 张 16px 切片，只画首片就只剩最上面一条（2026-10-25 真机实测）。
     */
    private fun bandInlineQuads(
        image: InlineGraphic.Image,
        bands: List<String>,
        originLeft: Float,
        row: Int,
        plan: RowLayout.Plan,
        out: MutableList<SceneQuad>,
    ) {
        if (image.widthPx <= 0 || image.heightPx <= 0) return
        val frames = bands.map { imageFrames.frame(it) }
        val totalSrcH = frames.sumOf { it?.srcH?.coerceAtLeast(1) ?: 0 }
        if (totalSrcH <= 0) return
        var y = plan.tops[row] + image.yOffsetPx
        for ((i, frame) in frames.withIndex()) {
            val frameImage = if (frame == null) null else sceneImages.image(bands[i], upload = true)
            if (frame == null || frameImage == null) continue
            // 目标高按源高占比分配（`CanvasConsoleView.bandQuad:5872` 的 Float 式，别改成整除）
            val height = image.heightPx.toFloat() * frame.srcH.coerceAtLeast(1) / totalSrcH
            out.add(
                SceneQuad(
                    frameImage,
                    FloatRect(originLeft, y, image.widthPx.toFloat(), height),
                    INLINE_Z_SCENE,
                ),
            )
            y += height
        }
    }


    /** 度量旁表（真字体 advance 的唯一来源；字形只出墨）。 */
    val textMetrics: TextMetrics = TextMetrics(
        FontSidecarCatalog(defaultFamily = CellMetrics.DEFAULT_FONT_NAME).apply {
            reader = TextMetrics.classpathReader()
            substituteFamily = substituteFontFamily
        },
        metrics,
    )

    /** 字形光栅器（真字形；测试可经 [glyphRasterOverride] 注 Static 占位）。 */
    val glyphRaster: GlyphRaster =
        glyphRasterOverride ?: AwtGlyphRaster(cellMetrics = metrics, metrics = textMetrics)

    /** 字形缓存：归泵线程独占（非线程安全）。 */
    val glyphCache: GlyphCache = GlyphCache(DEFAULT_GLYPH_CACHE_ENTRIES, glyphRaster, metrics)

    /** 图形层：内联段并发队列 + 背景层快照；准入判据 = 整幅基图。 */
    val graphicsLayer: GraphicsLayer = GraphicsLayer(backgroundAdmissible = imageFrames::backgroundAdmissible)

    /** 帧后处理真墨迹（擦占位 / 垫背景 / 字形与图形段铺墨）。 */
    private val inkPainter: InkPainter = InkPainter(composer, metrics, glyphCache, imageFrames)

    /** CBG 图层的名字 → [Raster] 面（泵线程独占）。 */
    private val cbgSprites: SpriteTable = SpriteTable()

    /** 已登记进 [cbgSprites] 的名字（图后来才就绪时不重试）。 */
    private val cbgSpriteNames: MutableSet<String> = HashSet()

    /** 核心层行缓冲 → 渲染层屏幕的桥（唯一消费者 = 泵线程）。 */
    val feed: ConsoleFeed = ConsoleFeed(
        session.console,
        screen,
        graphicsLayer,
        metrics,
        imageFrames,
        scriptFontPixelSize = session.scriptFontPixelSize,
    )

    /** 墙钟预算：VM 循环记进度，[GuardTimerSink] 在 AWAIT 检查。 */
    val wallGuard: WallGuard = WallGuard(wallMs)

    init {
        // 两个构造期注入点（与 Android 同款）：图形 sink 与 AWAIT 墙钟闸。
        session.runtime.execContext.graphics = JvmGraphicsSink(
            graphicsLayer,
            metrics,
            sizeSource = imageFrames,
        )
        session.runtime.execContext.timer = GuardTimerSink(wallGuard)
    }

    // ------------------------------------------------------------------
    // 场景（CBG 图层）
    // ------------------------------------------------------------------

    /** 立绘摆位（M3b 余项由宿主注入；本类不伪造摆位，空表 = 与接入前同像素）。 */
    var spritePlacements: List<SpritePlacement> = emptyList()

    private fun sceneOf(): ScreenScene {
        val layers = graphicsLayer.cbgLayers
        if (layers.isEmpty() && spritePlacements.isEmpty()) return ScreenScene()
        for (layer in layers) {
            registerCbgSprite(layer.spriteName)
            registerCbgSprite(layer.spriteNameB)
        }
        return ScreenScene(cbgLayers = layers, sprites = spritePlacements)
    }

    /** 按名登记一张 CBG 位图（重复名字只裁一次）。 */
    private fun registerCbgSprite(name: String?) {
        if (name == null || !cbgSpriteNames.add(name)) return
        val raster = imageFrames.frame(name)?.let { shot ->
            (shot.handle as? DecodedPixels)
                ?.let { cropFrame(it, shot.srcX, shot.srcY, shot.srcW, shot.srcH) }
        } ?: return
        cbgSprites.add(name, raster)
    }

    /** 从整幅解码像素里裁出帧矩形（越界夹取；宽高非正 = 整幅）。 */
    private fun cropFrame(decoded: DecodedPixels, srcX: Int, srcY: Int, srcW: Int, srcH: Int): Raster? {
        if (decoded.width <= 0 || decoded.height <= 0) return null
        val x = srcX.coerceIn(0, decoded.width - 1)
        val y = srcY.coerceIn(0, decoded.height - 1)
        val w = (if (srcW > 0) srcW else decoded.width).coerceIn(1, decoded.width - x)
        val h = (if (srcH > 0) srcH else decoded.height).coerceIn(1, decoded.height - y)
        val raster = Raster(w, h)
        for (row in 0 until h) {
            System.arraycopy(decoded.pixels, (y + row) * decoded.width + x, raster.pixels, row * w, w)
        }
        return raster
    }

    // ------------------------------------------------------------------
    // 请求队列（事件线程生产 → 泵线程消费）
    // ------------------------------------------------------------------

    private val requestQueues = ScreenRequestQueues()

    /** 提交一次点击（画布像素坐标 + 按钮位；命中与否由泵线程判）。恒受理。 */
    fun requestTap(x: Int, y: Int, button: Int = MOUSE_BUTTON_LEFT) {
        requestQueues.tap(x, y, button)
    }

    /**
     * 提交一次指针移动（画布像素坐标；鼠标悬停 / 拖动）。
     *
     * 只写鼠标现场（`MouseState` 的 `MOUSEX()`/`MOUSEY()`/`MOUSEB()` 读数源），不产点击；
     * 口径对齐 Android `GameHost.updatePointer`（`GameHost.kt:3320-3331`）。
     */
    fun requestPointer(x: Int, y: Int) {
        requestQueues.pointer(x, y)
    }

    /** 提交一次文本（桌面键盘 Enter / Esc；`mesSkip=true` 对应 Esc 的跳过提交）。 */
    fun requestText(text: String, mesSkip: Boolean = false) {
        session.inputSink.submit(text, mesSkip)
    }

    /** 提交一次滚动：正 = 向下翻（贴底方向），负 = 向上翻历史。 */
    fun requestScroll(rows: Int) {
        requestQueues.scroll(rows)
    }

    private var scrollDirty = false

    /** 上一次重画时的背景层水位（泵线程独占）。 */
    private var lastPaintedLayerRev = 0L

    /** 是否已经成功产出过一帧（首帧必须画，哪怕没有脏矩形）。 */
    private var hasPublished = false

    /**
     * 可选的泵阶段探针（`ERATW_WGPU_PROBE=1` 时由桌面宿主挂上；缺省 null = 热路径只多一次判空）。
     *
     * 回调参数 = 阶段名 + 纳秒；只在泵线程调用。阶段：`pump.drain` / `pump.feed` /
     * `pump.draw`（FrameIR 装配或参考光栅，按 referenceRender 定）/ `pump.ink`（参考着色，仅测试路）。
     */
    @Volatile
    var stageProbe: ((String, Long) -> Unit)? = null

    private fun drainRequests() {
        requestQueues.drain(::handleTap, ::handlePointer, ::handleScroll)
    }

    /**
     * 命中链（与真机同代码，只有坐标换算是本路的）：
     * 画布像素 → 半角格列（`CellMetrics.pixelsToCells`）→ 底对齐行式
     * （`ScreenComposer.rowTopPx` 的逆）→ 按 `hitRowBase - visibleRowBase` 换到命中口径
     * → `ConsoleScreen.click(row, col, acceptance)`。
     *
     * 命中 → `selectedString` 进 `QueueInputSink.submit(text, false)`；未命中 → 空白点击口径。
     */
    private fun handleTap(x: Int, y: Int, button: Int) {
        if (x < 0 || y < 0 || y >= composer.canvasHeightPx) {
            blankTap(button)
            return
        }
        pointerAt(x, y)
// 像素 → 命中口径（行, 列）：与焦点/悬停链、对拍夹具同一份换算。
        val pointing = screen.hitPointingAt(x, y, metrics, composer.canvasHeightPx)
        if (pointing == null) {
            blankTap(button)
            return
        }
        val text = screen.click(pointing.first, pointing.second, acceptance())
        if (text != null) {
            // 与 GameHost.submitButton 的下半程同一条按钮通道：鼠标命中走 submitButtonClick
            // （含按钮语义），不是普通文本 submit。提交前先按 Android 的口径把指针**回写到
            // 该选项中心**（GameHost.kt:3093 的 updatePointerToOption）：脚本侧弹窗普遍锚在
            // MOUSEX()/MOUSEY() 上（QOL_USERCOM.ERB:260-261 的 X_POS=MOUSEX()+20），
            // 只留在点击落点会让「点按钮边缘 → 弹窗偏半个按钮」。屏上没有同值按钮时保留点击现场。
            updatePointerToOption(text)
            // 按钮位照原版分派：右键 = mesSkip（`MainWindow.cs:814-817`、`:840-843`），
            // 左键/中键不跳（`:835-839`、`:845-848`）。
            session.inputSink.submitButtonClick(
                text,
                mouseButton = button,
                mesSkip = button == MOUSE_BUTTON_RIGHT,
            )
        } else {
            blankTap(button)
        }
    }

    /**
     * 指针现场 → **命中口径**（行, 列）；无指针 / 越界 = null。
     *
     * 这是「点击命中」与「焦点/悬停」共用的唯一入口：两条链的输入是同一个指针，
     * 换算（底对齐行式的逆 + 半角格列）只许有一份，否则高亮与命中必然差一格。
     */
    private fun pointingNow(): Pair<Int, Int>? {
        val mouse = mouseStateOf(session.store.aux)
        if (!mouse.windowCreated || !mouse.isPointerInClientArea()) return null
        return screen.hitPointingAt(mouse.positionX, mouse.positionY, metrics, composer.canvasHeightPx)
    }

    /**
     * 本帧焦点按钮（**绘制口径**）：指针现场 → 命中口径 → [ConsoleScreen.focusedTarget]。
     *
     * 与点击命中同一条换算，只是不提交输入 —— 旧 Java2D 路径把这个值当
     * `ScreenComposer` 的 `focusedButton`，FrameIR 装配（S4 §10.5）现在吃同一个值。
     *
     * 指针来源 = [MouseState]（宿主写、泵线程读）。桌面壳当前只在**点击/写回选项中心**时
     * 写指针（[pointerAt]），所以「点过的按钮保持高亮」；真·悬停要桌面侧补
     * `mouseMoved → setPointerPosition`（`desktop` 模块不在本 lane 文件面）。
     */
    private fun focusedButtonNow(): HitTarget? = screen.focusedTarget(pointingNow())

    /**
     * 把指针指到屏上同值按钮的**中心**（[pointerAt] 同一写入口径）。
     *
     * 与 Android `GameHost.updatePointerToOption`（`GameHost.kt:3344`）→
     * `CanvasConsoleView.buttonCenterClientForValue`（`CanvasConsoleView.kt:1954`）同一条口径：
     * div 覆盖块按钮优先（同值取**最后**一条 = 命中栈顶），文本行按钮次之，两者都按**画布像素**
     * 落点。桌面没有内容留白与内边距（画布原点即客户区原点），所以取到的坐标就是鼠标现场坐标，
     * 不需要再减 `contentLeftPx` / `paddingTop`。
     *
     * @return true = 找到并已写回；false = 屏上没有同值按钮（现场原样保留，同 Android）
     */
    fun updatePointerToOption(value: String): Boolean {
        val center = optionCenterPx(value) ?: return false
        pointerAt(center.first, center.second)
        return true
    }

    /** 屏上同值按钮的中心像素（画布坐标）；null = 没有同值按钮。口径见 [buttonCenterOf]。 */
    fun optionCenterPx(value: String): Pair<Int, Int>? = screen.buttonCenterOf(
        value,
        cellPixelWidth = metrics.cellPixelWidth,
        rowTopPx = composer::rowTopPx,
        canvasHeightPx = composer.canvasHeightPx,
    )

    /** 指针移动的现场写入：与 [handleTap] 的点击位置同一口径（客户区 + 画布像素）。 */
    private fun handlePointer(x: Int, y: Int) {
        pointerAt(x, y)
    }

    /** 桌面点击的指针现场：与 Android `updatePointer` 同一写入口径（客户区 + 画布像素）。 */
    private fun pointerAt(x: Int, y: Int) {
        val mouse = mouseStateOf(session.store.aux)
        mouse.setClientSize(composer.canvasWidthPx, composer.canvasHeightPx)
        mouse.setPointerPosition(x, y)
        mouse.windowCreated = true
    }

    /**
     * 空白点击：只有等回车/任意键才补空回车（数值/字符串等待不补）。
     *
     * 原版 `mainPicBox_MouseDown` 的 `IsWaitingEnterKey` 支（`MainWindow.cs:806-823`）：
     * 左键 `mesSkip:false`、右键 `mesSkip:true`（`:814-820`），**中键不在此支，什么都不做**；
     * 不是等任意键时空白点击同样不产生提交。之前中键也走空白回车，会误推进 WAIT 页。
     */
    private fun blankTap(button: Int) {
        val mesSkip = blankTapMesSkip(session.inputSink.awaitingAnyKey, button) ?: return
        session.inputSink.submit("", mesSkip)
    }

    /** 等待类型 → 按钮可点性。 */
    private fun acceptance(): ButtonAcceptance {
        val sink = session.inputSink
        if (sink.awaitingAnyKey) return ButtonAcceptance.ANY
        return when (sink.awaiting?.type) {
            InputRequest.InputType.INT -> ButtonAcceptance.INT
            InputRequest.InputType.STR -> ButtonAcceptance.STR
            null -> ButtonAcceptance.ANY
        }
    }

    /** 滚动：视口挪动 + 整屏重画（视口不 revision，靠 [scrollDirty] 置脏）。 */
    private fun handleScroll(rows: Int) {
        val vp = screen.viewport
        if (rows > 0) vp.scrollDown(rows) else vp.scrollUp(-rows)
        screen.refresh()
        scrollDirty = true
    }

    // ------------------------------------------------------------------
    // 泵
    // ------------------------------------------------------------------

    /** VM 循环记一次墙钟进度。 */
    fun progress() {
        wallGuard.progress()
    }

    /**
     * 泵一次：排空请求 → [feed] 取脏矩形 → 有变化（或首帧）才整屏重绘。
     *
     * 必须只在泵线程调（[glyphCache] / [inkPainter] 独占）。
     *
     * @return 本帧画布；null = 无变化或画布非法（宿主不必重绘）
     */
    fun pump(): Raster? {
        val probe = stageProbe
        val tDrain0 = if (probe != null) System.nanoTime() else 0L
        drainRequests()
        val tFeed0 = if (probe != null) System.nanoTime() else 0L
        val rects = feed.pump()
        // 背景层换代判脏：feed 只看 console revision 与内联队列，不看 graphicsLayer.revision ——
        // 单独的 SETBGIMAGE/REMOVEBGIMAGE（无文本输出伴随）不会触发，背景垫图会迟到一页。
        val layerRev = graphicsLayer.revision.get()
        val layerChanged = layerRev != lastPaintedLayerRev
        lastPaintedLayerRev = layerRev
        val dirty = rects.isNotEmpty() || scrollDirty || layerChanged
        scrollDirty = false
        if (hasPublished && !dirty) {
            if (probe != null) {
                val now = System.nanoTime()
                probe("pump.drain", tFeed0 - tDrain0)
                probe("pump.feed", now - tFeed0)
            }
            return null
        }
        // 全量重绘：产品路径只取命令（FrameIR），参考光栅只在测试/显式 oracle 模式启用。
        // 指（按）位置一并交给参考路：旧 Java2D 的焦点换色（`ScreenComposer.glyphFore`）与
        // FrameIR 场景装配（`providers.focusedButton`）从此吃同一份指针现场 —— 两边分叉
        // 时「参考图没有焦点、wgpu 有」这类对拍噪声才不会再出现。
        val pointing = pointingNow()
        val tDraw0 = if (probe != null) System.nanoTime() else 0L
        frame.invalidate()
        val raster = frame.draw(
            screen,
            rects,
            sceneOf(),
            cbgSprites,
            pointing = pointing,
            paint = referenceRender,
        )
        val tDraw1 = if (probe != null) System.nanoTime() else 0L
        if (referenceRender) inkPainter.paint(raster, screen, graphicsLayer.background)
        if (probe != null) {
            val end = System.nanoTime()
            probe("pump.drain", tFeed0 - tDrain0)
            probe("pump.feed", tDraw0 - tFeed0)
            probe("pump.draw", tDraw1 - tDraw0)
            if (referenceRender) probe("pump.ink", end - tDraw1)
        }
        return raster.takeIf { it.width > 0 && it.height > 0 }?.also { hasPublished = true }
    }

    /** 关会话（关闭输入队列，阻塞中的 VM 线程按 `InputSinkClosedException` 收敛）。 */
    fun close() {
        runCatching { session.close() }
    }

    companion object {
        /** 度量链的替代族：语料自带字体的随包子集家族名（与 [AwtGlyphRaster] 的兜底同源）。 */
        const val DEFAULT_SUBSTITUTE_FONT_FAMILY = "Saitamaar"

        /** 字形缓存条目上限：一屏字形几百个，1024 够整屏常驻。 */
        const val DEFAULT_GLYPH_CACHE_ENTRIES = 1024

        /** 墙钟预算缺省（毫秒）：单次推进内的 AWAIT 风暴兜底。 */
        const val DEFAULT_WALL_MS = 120_000L

        /**
         * 内联 `<img>` 的场景 z：与 Android `CanvasConsoleView.Z_INLINE_IMAGE` 同值。
         *
         * 位置判据是「背景（`Short.MIN_VALUE+1`）之**上**、正文（0）之**下**」：内联图是正文的
         * 一部分，但字形压在图上面（`ConsoleImagePart` 只是正文里的一段，行内色块/下划线要在图
         * 上方可见）。CBG/div 覆盖块的递减档（-2000 起）因此永远在内联图下面。
         */
        const val INLINE_Z_SCENE: Short = -100

        /** 鼠标按钮位：左键（`QueueInputSink.kt:1086`；`MainWindow.cs:845-848`）。 */
        const val MOUSE_BUTTON_LEFT: Int = 1

        /** 鼠标按钮位：右键（`MainWindow.cs:814-817`、`:840-843`；提交 = mesSkip）。 */
        const val MOUSE_BUTTON_RIGHT: Int = 2

        /** 鼠标按钮位：中键（`MainWindow.cs:835-839`）。 */
        const val MOUSE_BUTTON_MIDDLE: Int = 3
    }
}

/**
 * 空白点击在等待任意键时的提交决策（`MainWindow.cs:806-823`）：
 * 左键 = mesSkip:false，右键 = mesSkip:true，中键 = 不提交（null）；非任意键等待 = 不提交。
 */
internal fun blankTapMesSkip(awaitingAnyKey: Boolean, button: Int): Boolean? = when {
    !awaitingAnyKey -> null
    button == ScreenAssembly.MOUSE_BUTTON_MIDDLE -> null
    button == ScreenAssembly.MOUSE_BUTTON_RIGHT -> true
    else -> false
}

/**
 * 事件线程 → 泵线程的三条请求队列（点击 / 指针 / 滚动）。
 *
 * 队列语义独立成可测单元，避免「指针/滚动队列排空」只能靠整套真实会话夹具间接验证；
 * 泵线程每帧调 [drain]，顺序与旧内联实现逐字一致：先点击、再指针、最后滚动，
 * 且每条队列排空到空（回调里新入队的条目也会在本轮被消费）。
 */
internal class ScreenRequestQueues {
    private val tapQueue = ConcurrentLinkedQueue<Triple<Int, Int, Int>>()
    private val pointerQueue = ConcurrentLinkedQueue<Pair<Int, Int>>()
    private val scrollQueue = ConcurrentLinkedQueue<Int>()

    fun tap(x: Int, y: Int, button: Int) {
        tapQueue.add(Triple(x, y, button))
    }

    fun pointer(x: Int, y: Int) {
        pointerQueue.add(x to y)
    }

    fun scroll(rows: Int) {
        if (rows != 0) scrollQueue.add(rows)
    }

    fun drain(
        onTap: (Int, Int, Int) -> Unit,
        onPointer: (Int, Int) -> Unit,
        onScroll: (Int) -> Unit,
    ) {
        while (true) {
            val tap = tapQueue.poll() ?: break
            onTap(tap.first, tap.second, tap.third)
        }
        while (true) {
            val p = pointerQueue.poll() ?: break
            onPointer(p.first, p.second)
        }
        while (true) {
            val rows = scrollQueue.poll() ?: break
            onScroll(rows)
        }
    }
}

/**
 * 屏上同值按钮的**中心像素**（画布坐标）—— 桌面点击写回的唯一几何口径。
 *
 * 与 Android `CanvasConsoleView.buttonCenterClientForValue`（`CanvasConsoleView.kt:1954`）同形：
 * div 覆盖块按钮优先（同值取**最后**一条 = 命中栈顶），文本行按钮次之。
 * 两处口径差异都只在坐标原点上，不是语义差异：
 *
 * - 桌面画布原点即客户区原点（无内容留白与内边距）⇒ 不必再减 `contentLeftPx` / `paddingTop`；
 * - 行几何走调用方给的 [rowTopPx]（桌面 = `ScreenComposer.rowTopPx`，与命中链同一份换算），
 *   行高取**相邻行顶之差**（末行到画布底）：底对齐行式里每行都是连续一段，这样中心点必然
 *   落在该行的命中带内，不会因为 art 行比 `lineHeight` 高而偏到上一行。
 *
 * @param value 按钮值（Long 或 String 的 `toString`，与 `HitTarget.value` / `DivHit.value` 同源）
 * @param cellPixelWidth 一个半角格的像素宽（`CellMetrics.cellPixelWidth`）
 * @param rowTopPx `(行下标, 行数) -> 行顶像素`，必须是**绘制口径**的行下标
 * @param canvasHeightPx 画布高（末行行底）
 * @return null = 屏上没有同值按钮（调用方保持指针现场不动，同 Android）
 */
internal fun ConsoleScreen.buttonCenterOf(
    value: String,
    cellPixelWidth: Float,
    rowTopPx: (Int, Int) -> Int,
    canvasHeightPx: Int,
): Pair<Int, Int>? {
    val div = divTargets().lastOrNull { it.value.toString() == value }
    return if (div != null) {
        (div.xPx + div.widthPx / 2f).toInt() to (div.yPx + div.heightPx / 2f).toInt()
    } else {
        textButtonCenterOf(value, cellPixelWidth, rowTopPx, canvasHeightPx)
    }
}

/**
 * 画布像素 → **命中口径**（行, 列）：命中链与焦点/悬停链的唯一换算。
 *
 * 行 = 底对齐行式的逆（`ScreenComposer.rowTopPx` 的反解：从画布底往上数第几行），
 * 再按 `hitRowBase - visibleRowBase` 折进命中表口径 —— 绘制窗口比命中窗口多一排被画布
 * 裁掉的溢出行（见 [ConsoleScreen.hitRowToSnapshotRow] 的类文档，两个口径不许混成一个）。
 * 列 = `CellMetrics.pixelsToCells` 的半角格。
 *
 * 为什么要公开这一份：桌面命中（[ScreenAssembly.handleTap]）、焦点/悬停
 * （`ScreenAssembly.focusedButtonNow`）与对拍夹具（`tools/wgpu-parity` 把「指针落在按钮
 * 中心」变成同一份命中输入）三处必须给出同一个答案，各写一遍必然差一格。
 *
 * @param xPx 画布内像素列（0 = 内容区左沿；桌面内容区原点即画布原点）
 * @param yPx 画布内像素行（0 = 画布顶）
 * @param metrics 与绘制侧同一份度量（列宽 / 行高的唯一来源）
 * @param canvasHeightPx 画布高（行顶公式基准，与 `ScreenComposer.canvasHeightPx` 同值）
 * @return null = 画布外 / 空视口 / 行落在可见区之外（调用方按「没点到东西」处理）
 */
fun ConsoleScreen.hitPointingAt(
    xPx: Int,
    yPx: Int,
    metrics: CellMetrics,
    canvasHeightPx: Int,
): Pair<Int, Int>? {
    val rowCount = visibleRows().size
    val inside = xPx >= 0 && yPx >= 0 && yPx < canvasHeightPx
    val drawRow = if (inside && rowCount > 0 && metrics.lineHeight > 0) {
        val fromBottom = canvasHeightPx - yPx
        val idxFromBottom = ceil(fromBottom / metrics.lineHeight.toDouble()).toInt().coerceAtLeast(1)
        rowCount - idxFromBottom
    } else {
        -1
    }
    return if (drawRow >= 0 && drawRow < rowCount) {
        (drawRow - (hitRowBase - visibleRowBase)) to metrics.pixelsToCells(xPx)
    } else {
        null
    }
}

/** 文本行按钮的中心（[buttonCenterOf] 的第二档：div 里没有同值按钮时才轮到它）。 */
private fun ConsoleScreen.textButtonCenterOf(
    value: String,
    cellPixelWidth: Float,
    rowTopPx: (Int, Int) -> Int,
    canvasHeightPx: Int,
): Pair<Int, Int>? {
    val target = buttons.all().lastOrNull { it.value.toString() == value } ?: return null
    val rowCount = visibleRows().size
    // 命中行 → 绘制行：绘制窗口比命中窗口多一排被裁掉的溢出行。
    val row = target.row + (hitRowBase - visibleRowBase)
    return if (rowCount <= 0 || row < 0 || row >= rowCount) {
        null
    } else {
        val top = rowTopPx(row, rowCount)
        val bottom = if (row + 1 < rowCount) rowTopPx(row + 1, rowCount) else canvasHeightPx
        ((target.colStart + target.colEnd) / 2f * cellPixelWidth).toInt() to ((top + bottom) / 2f).toInt()
    }
}
