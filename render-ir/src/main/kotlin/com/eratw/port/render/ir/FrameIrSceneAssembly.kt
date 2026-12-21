package com.eratw.port.render.ir

import com.eratw.port.core.host.CbgLayerSnapshot
import com.eratw.port.render.adapter.DivOverlayFrame
import com.eratw.port.render.displaylist.DrawCmd
import com.eratw.port.render.displaylist.InlineGraphic
import com.eratw.port.render.glyph.CellMetrics
import com.eratw.port.render.ir.scene.DivScenePlanner
import com.eratw.port.core.host.CbgFrameGeometry
import com.eratw.port.render.view.CbgDrawOrder
import com.eratw.port.render.view.GraphicGeometry
import com.eratw.port.render.view.GraphicsLayer
import com.eratw.port.render.view.ImageFrame
import com.eratw.port.render.view.ImageLayerGeometry
import com.eratw.port.render.view.RowLayout
import com.eratw.port.render.view.ScreenScene
import com.eratw.port.render.view.SpritePlacement

/**
 * 场景图源：把「资源名 / 图号」解析成 [FrameImage]。
 *
 * 这是装配层唯一的平台缝。几何、z 序、裁剪全在 [FrameIrSceneAssembler]；Android 用
 * `Bitmap` 转 RGBA，桌面用 `DecodedPixels` 转 RGBA，但**同一份装配代码**只认这个接口。
 */
interface FrameSceneImageResolver {
    /**
     * 按资源名取图。
     *
     * @param upload true = 首次/换代，[FrameImage.pixels] 必须给整张纹理的 RGBA8；
     *   false = 只 touch（字节已在显存）。实现方按自己的资源代次决定。
     */
    fun image(resource: String, upload: Boolean): FrameImage?

    /**
     * 带落位元数据的取图：div 子行 `<img>` 要 `DestBaseSize` / `DestBasePosition` / 动画偏移
     * 才能算出与 Canvas `drawDivImage` 同式的落点框（[GraphicGeometry.spriteDestRect]）。
     *
     * 默认 null = 平台未接这条通道（装配器按缺帧口径退 ALT 文本，老行为不变）。
     */
    fun placedImage(resource: String, upload: Boolean): FrameImagePlacement? = null

    /**
     * 按图形缓冲编号（`GCREATE` 系列语句建的 gid）取图：`CBGSETG` 的 gid 图层走这里。
     *
     * core 侧快照只登记 gid 与宽高（`CbgLayerSnapshot.gid >= 0, spriteName == null`），像素
     * 住在平台侧的 `GraphicsPool` / 图形缓冲里，只能按编号现取（见
     * `ImageFrameSource.frameByGid` 的契约与 `specs/verify-notes.md:2711-2714`）。
     * 查不到（不存在 / 未创建 / 已 dispose）返回 null ⇒ 该层不画。
     *
     * @param gid 图形缓冲编号；< 0 一律 null（快照用 -1 表示「无 gid」）
     * @param upload 语义同 [image]：true = 首次/换代带上 RGBA8，false = 只 touch
     */
    fun imageByGid(gid: Int, upload: Boolean): FrameImage? = null
}

/**
 * 一张图的「纹理帧 + 平台帧元数据」：子行 `<img>` 落位框与 Canvas `drawDivImage`
 * （`CanvasConsoleView.kt:4525-4595`，`ASpriteSingle.cs:79-85` / `SpriteAnime.cs:153-156`）同式。
 *
 * @property image 纹理帧（像素/源矩形已在平台解析器裁好）
 * @property frame 平台取图层的原始帧（`DestBaseSize` / `DestBasePosition` / 动画偏移 / 有效宽高）
 */
class FrameImagePlacement(
    val image: FrameImage,
    val frame: ImageFrame,
)

/**
 * 内联 `<img>` 的**几何缝**（S4 §2 P4-5 5a）。
 *
 * 为什么几何留在平台侧：单张内联图的落点要 `DestBaseSize` / `BasePosition` / 动画
 * `Offset` / 源子矩形与**位图句柄**（`ConsoleImagePart.cs:159-174`），这些东西只在
 * `ImageFrameSource` 的实现里（Android `Bitmap`、桌面 `DecodedPixels`）；而**落表、z 序、
 * 与文本/图层的叠放关系**必须同源，所以那部分留在 [FrameIrSceneAssembler]。
 *
 * 契约：
 * - 按 `commands` 序返回四边形（同 z 稳定序 ⇒ 上屏次序 = 命令序，与 Canvas 逐命令落笔同序）；
 * - 行号越界 / 图未就绪的段：四边形不返回；缺帧且带 altText 时由 [FrameInlineScene.texts]
 *   回落（与 div 子行 `<img>` 同一条官方语义，`ConsoleImagePart.cs:168,177,181`）；
 * - `layout` 是本帧行表（可能为 null：装配器只在真出现内联图命令时出行表）。
 */
fun interface FrameSceneInline {
    fun inlineScene(commands: List<DrawCmd>, layout: RowLayout.Plan?): FrameInlineScene
}

/**
 * 内联 `<img>` 一帧的落表结果：四边形 + 缺帧回落的 altText 文本。
 *
 * 与 div 子行 `<img>` 同一回落口径：帧解析不出来（或缺注册/尺寸非正/源矩形裁空）时，
 * 视图侧把 altText 整串拆成字形序列交给 [FrameImages.texts]，编码器按同一套笔位铺装。
 */
data class FrameInlineScene(
    val quads: List<SceneQuad> = emptyList(),
    val texts: List<SceneText> = emptyList(),
)

/** 客户端像素内容区；桌面通常整画面，Android 由 ContentArea 给出。 */
data class PixelArea(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    val width: Float get() = (right - left).coerceAtLeast(1f)
    val height: Float get() = (bottom - top).coerceAtLeast(1f)
}

/** 装配所需的固定度量；构造一次、逐帧复用。 */
data class FrameSceneGeometry(
    val widthPx: Int,
    val heightPx: Int,
    val metrics: CellMetrics,
    val scriptFontPixelSize: Int,
    val shapeShiftPx: Int,
    val area: PixelArea,
)

/** 一帧的输入；把 8 个来源收成一个请求对象，避免装配函数参数膨胀。 */
class FrameSceneRequest(
    val scene: ScreenScene,
    val background: List<GraphicsLayer.BgPlacement>,
    val div: DivOverlayFrame,
    val imageLayers: List<GraphicsLayer.ImageLayerSnapshot>,
    val commands: List<DrawCmd>,
    val screen: com.eratw.port.render.view.ConsoleScreen,
)

/**
 * `ScreenScene + 背景层 + div 覆盖块 + SETIMAGELAYERL → FrameImages` 的唯一装配器。
 *
 * Android 与桌面共用这一份几何：背景 coverBox、CBG 下沿锚定、div 的
 * [DivScenePlanner]、图层锚行公式全部在这里；平台只提供 [FrameSceneImageResolver]。
 *
 * 说明：`ScreenScene.sprites` 是立绘摆位（`SpritePlacement`），与 CBG 同走
 * [CbgDrawOrder.merge]，下沿锚定 `canvasHeight + yPx - height`，与
 * `ScreenComposer.drawSprite` 同一式。
 */
class FrameIrSceneAssembler(
    private val geometry: FrameSceneGeometry,
    private val images: FrameSceneImageResolver,
    /** 内联 `<img>` 几何缝（null = 老行为：内联图只由平台壳层自己补）。 */
    private val inline: FrameSceneInline? = null,
    /**
     * 平台层覆盖文本缝（null = 无覆盖文本）：每帧现取一组 SceneText 追加到文本层。
     * 桌面输入行回显（等待输入时把当前键入缓冲 + 光标画到帧底）走这条；与正文命令流、
     * div/内联回落分层落表，不在平台壳层散副本。
     */
    private val overlayText: (() -> List<SceneText>)? = null,
) {
    private val widthPx: Int get() = geometry.widthPx
    private val heightPx: Int get() = geometry.heightPx
    private val metrics: CellMetrics get() = geometry.metrics
    private val scriptFontPixelSize: Int get() = geometry.scriptFontPixelSize
    private val shapeShiftPx: Int get() = geometry.shapeShiftPx
    private val areaLeft: Float get() = geometry.area.left
    private val areaTop: Float get() = geometry.area.top
    private val areaWidthPx: Float get() = geometry.area.width
    private val areaHeightPx: Float get() = geometry.area.height
    private val areaBottom: Float get() = geometry.area.bottom

    private class Sink {
        val quads = ArrayList<SceneQuad>()
        val solids = ArrayList<SceneSolid>()
        val texts = ArrayList<SceneText>()
    }

    /**
     * 装配本帧场景。
     *
     * @param request 一帧的来源（场景/背景/div/图层/命令/行表）
     */
    fun build(
        request: FrameSceneRequest,
        layout: RowLayout.Plan? = null,
        nowMs: Long = System.nanoTime() / NANOS_PER_MILLI,
    ): FrameImages {
        val sink = Sink()
        addBackground(sink.quads, request.background)
        addSceneLayers(sink, request, nowMs)
        addImageLayers(sink.quads, request.imageLayers, request.screen, layout, request.commands)
        addInline(sink, request, layout)
        overlayText?.invoke()?.let { sink.texts.addAll(it) }
        return if (sink.quads.isEmpty() && sink.solids.isEmpty() && sink.texts.isEmpty()) {
            FrameImages.EMPTY
        } else {
            FrameImages(sink.quads, sink.solids, sink.texts)
        }
    }

    /**
     * 内联 `<img>`：几何来自 [FrameSceneInline]（平台缝），**落表在此**所以与文本、图层的
     * 叠放同源。表序 = 命令序（同 z 稳定序 ⇒ 上屏序），与 Canvas 的逐命令落笔同序。
     *
     * 行表只在**真有内联图命令**时才出（纯文本帧多算一遍 `RowLayout.plan` 是纯浪费）。
     */
    private fun addInline(
        sink: Sink,
        request: FrameSceneRequest,
        layout: RowLayout.Plan?,
    ) {
        val provider = inline ?: return
        if (request.commands.none { it.graphic is InlineGraphic.Image }) {
            return
        }
        val plan = layout ?: RowLayout.plan(
            cmds = request.commands,
            windowRows = request.screen.visibleRows().size,
            contentTop = areaTop,
            contentBottom = areaBottom,
            lineHeightPx = metrics.lineHeight.toFloat(),
            minArtRowHeightPx = RowLayout.MIN_ART_ROW_HEIGHT_PX,
        )
        val scene = provider.inlineScene(request.commands, plan)
        sink.quads.addAll(scene.quads)
        sink.texts.addAll(scene.texts)
    }

    /** 背景层：清屏色之上、一切之下；逐层 alpha 叠，与 Canvas `bakedBackground` 同序。 */
    private fun addBackground(quads: MutableList<SceneQuad>, layers: List<GraphicsLayer.BgPlacement>) {
        for (i in layers.indices) {
            val placement = layers[i]
            val image = images.image(placement.resource, upload = i == 0) ?: continue
            val box = GraphicGeometry.coverBox(
                areaWidthPx,
                areaHeightPx,
                image.texWidthPx.toFloat(),
                image.texHeightPx.toFloat(),
            )
            quads.add(
                SceneQuad(
                    image = image,
                    dst = FloatRect(
                        areaLeft + box[GraphicGeometry.PLACE_X],
                        areaTop + box[GraphicGeometry.PLACE_Y],
                        box[GraphicGeometry.PLACE_W],
                        box[GraphicGeometry.PLACE_H],
                    ),
                    z = (Short.MIN_VALUE + 1 + i).toShort(),
                    colorArgb = withAlpha(WHITE_RGB, placement.opacity),
                ),
            )
        }
    }

    /** CBG / 立绘 / div 覆盖块：共用 [CbgDrawOrder.merge] 的归并序。 */
    private fun addSceneLayers(sink: Sink, request: FrameSceneRequest, nowMs: Long) {
        val groups = listOf(
            request.scene.cbgLayers,
            request.scene.sprites,
            request.div.behind,
            request.div.front,
        )
        if (groups.all { it.isEmpty() }) return
        val z = SceneZ()
        for (step in CbgDrawOrder.merge(
            cbgLayers = request.scene.cbgLayers,
            divBehind = request.div.behind,
            divFront = request.div.front,
            textDepth = 0,
            sprites = request.scene.sprites,
        )) {
            when (step) {
                is CbgDrawOrder.Step.Text -> z.textSeen = true
                is CbgDrawOrder.Step.Cbg -> cbgQuad(request.scene, step.layer, nowMs, z)?.let {
                    sink.quads.add(it)
                }
                is CbgDrawOrder.Step.Sprite -> addSprite(sink.quads, step.placement, z)
                is CbgDrawOrder.Step.Div -> addDiv(sink, step, request.screen, z)
            }
        }
    }

    private fun cbgQuad(
        scene: ScreenScene,
        layer: CbgLayerSnapshot,
        nowMs: Long,
        z: SceneZ,
    ): SceneQuad? {
        val frame = CbgDrawOrder.frameGeometry(layer, if (layer.frames.isEmpty()) null else nowMs)
        val noFrame = layer.frameIndex == CbgLayerSnapshot.NO_FRAME
        val missingFrame = frame == null && layer.frames.isNotEmpty()
        if (noFrame || missingFrame) return null
        val pressed = scene.pressedCbgButtons.contains(layer.buttonValue)
        val name = if (pressed && layer.isButton && layer.spriteNameB != null) {
            layer.spriteNameB
        } else {
            layer.spriteName
        }
        val image = if (name != null) {
            images.image(name, upload = true)
        } else if (layer.gid >= 0) {
            images.imageByGid(layer.gid, upload = true)
        } else {
            null
        }
        return image?.let { cbgQuadFor(it, layer, frame, z) }
    }

    private fun cbgQuadFor(
        image: FrameImage,
        layer: CbgLayerSnapshot,
        frame: CbgFrameGeometry?,
        z: SceneZ,
    ): SceneQuad? {
        val widthScript = frame?.widthPx ?: layer.widthPx.takeIf { it > 0 } ?: image.srcWidthPx
        val heightScript = frame?.heightPx ?: layer.heightPx.takeIf { it > 0 } ?: image.srcHeightPx
        val anchorScript = layer.baseHeightPx.takeIf { it > 0 }
            ?: layer.heightPx.takeIf { it > 0 }
            ?: heightScript
        return if (widthScript <= 0 || heightScript <= 0) {
            null
        } else {
            val dx = areaLeft + metrics.scriptPixels(
                layer.x + (frame?.offsetX ?: 0),
                scriptFontPixelSize,
            ).toFloat()
            val dy = areaTop +
                metrics.scriptPixels(layer.y + (frame?.offsetY ?: 0), scriptFontPixelSize).toFloat() +
                heightPx - metrics.scriptPixels(anchorScript, scriptFontPixelSize).toFloat()
            SceneQuad(
                image,
                FloatRect(
                    dx,
                    dy,
                    metrics.scriptPixels(widthScript, scriptFontPixelSize).toFloat(),
                    metrics.scriptPixels(heightScript, scriptFontPixelSize).toFloat(),
                ),
                z.next().toShort(),
            )
        }
    }

    /** 立绘：`ScreenComposer.drawSprite` 的下沿锚定同式；像素源走同一取图口。 */
    private fun addSprite(quads: MutableList<SceneQuad>, placement: SpritePlacement, z: SceneZ) {
        val image = images.image(placement.name, upload = true) ?: return
        val h = image.srcHeightPx
        val w = image.srcWidthPx
        if (w <= 0 || h <= 0) return
        quads.add(
            SceneQuad(
                image,
                FloatRect(
                    areaLeft + placement.xPx.toFloat(),
                    areaTop + (heightPx + placement.yPx - h).toFloat(),
                    w.toFloat(),
                    h.toFloat(),
                ),
                z.next().toShort(),
            ),
        )
    }

    /** div 覆盖块：几何全交 [DivScenePlanner]；这里只做取帧 + 落表。 */
    private fun addDiv(
        sink: Sink,
        step: CbgDrawOrder.Step.Div,
        screen: com.eratw.port.render.view.ConsoleScreen,
        z: SceneZ,
    ) {
        val geometry = DivScenePlanner.Geometry(
            areaLeft,
            areaTop,
            metrics.cellPixelWidth,
            metrics.lineHeight.toFloat(),
            shapeShiftPx,
        )
        val planned = DivScenePlanner.planBlock(
            block = step.block,
            blockIndex = step.blockIndex,
            focus = DivScenePlanner.Focus(screen.focusedDiv(), screen.pressedDiv()),
            g = geometry,
            zStart = z.next() - 1,
        )
        for (item in planned.items) {
            when (item) {
                is DivScenePlanner.Solid -> sink.solids.add(
                    SceneSolid(item.dst, item.colorArgb, item.z, item.radiusPx, item.gradientArgb, item.clip),
                )
                is DivScenePlanner.Text -> sink.texts.add(
                    SceneText(item.glyphs, item.originX, item.rowTop, item.colorArgb, item.z, item.clip),
                )
                is DivScenePlanner.Picture -> {
                    // 子行 <img>：与 Canvas `drawDivImage` 同式取帧 + 落位；缺帧才退 ALT 文本。
                    val placed = addDivPicture(sink.quads, item)
                    if (!placed) {
                        val alt = DivScenePlanner.altItem(item, item.image.altText.orEmpty(), geometry)
                        if (alt != null) {
                            sink.texts.add(
                                SceneText(alt.glyphs, alt.originX, alt.rowTop, alt.colorArgb, alt.z, alt.clip),
                            )
                        }
                    }
                }
            }
        }
        z.advanceTo(planned.nextZ)
    }

    /**
     * div 子行 `<img>` → 一条 [SceneQuad]；缺帧 / 尺寸非正 / 源矩形被裁空返回 false（交调用方退 ALT）。
     *
     * 取图名走 `drawResource(highlighted)`（按下换图），缺按下图退主图（同 Android `drawDivImage`）。
     * 落位与 Canvas 同式：`inlineSize` 定框 → `spriteDestRect` 吃 DestBase/动画偏移；div 子行不缩
     * （缩放系数恒 1）；内容盒裁剪走 [DivScenePlanner.Picture.clip]。
     */
    private fun addDivPicture(quads: MutableList<SceneQuad>, picture: DivScenePlanner.Picture): Boolean {
        val quad = divPictureQuad(picture)
        if (quad != null) quads.add(quad)
        return quad != null
    }

    /** 取帧 + 落位：缺帧返回 null（交调用方退 ALT）。 */
    private fun divPictureQuad(picture: DivScenePlanner.Picture): SceneQuad? {
        val requested = picture.image.drawResource(picture.place.highlighted)
        val placed = images.placedImage(requested, upload = true)
            ?: if (requested != picture.image.resource) {
                images.placedImage(picture.image.resource, upload = true)
            } else {
                null
            }
        return placed?.let { divQuadOf(picture, it) }
    }

    /** 与 Android `drawDivImage` 同式的落位：inlineSize 定框 → spriteDestRect → 加内容区/行顶/偏移。 */
    private fun divQuadOf(picture: DivScenePlanner.Picture, placed: FrameImagePlacement): SceneQuad? {
        val frame = placed.frame
        val image = placed.image
        val w = GraphicGeometry.inlineSize(picture.image.widthPx, frame.width)
        val h = GraphicGeometry.inlineSize(picture.image.heightPx, frame.height)
        val src = GraphicGeometry.sourceRectClipped(
            image.srcX,
            image.srcY,
            image.srcWidthPx,
            image.srcHeightPx,
            image.texWidthPx,
            image.texHeightPx,
        )
        val place = if (w > 0 && h > 0 && src != null) {
            GraphicGeometry.spriteDestRect(
                w,
                h,
                frame.destW,
                frame.destH,
                frame.basePosX,
                frame.basePosY,
                frame.offsetX,
                frame.offsetY,
                frame.srcW,
                frame.srcH,
                frame.anime,
            )
        } else {
            null
        }
        return if (place != null) {
            SceneQuad(
                image = image,
                dst = FloatRect(
                    picture.place.left + place[GraphicGeometry.PLACE_X],
                    picture.place.top + picture.image.yOffsetPx + place[GraphicGeometry.PLACE_Y],
                    place[GraphicGeometry.PLACE_W].toFloat(),
                    place[GraphicGeometry.PLACE_H].toFloat(),
                ),
                z = picture.z,
                flipX = picture.image.flipX,
                flipY = picture.image.flipY,
                clip = picture.clip,
            )
        } else {
            null
        }
    }

    /** `SETIMAGELAYERL` 图层：正文之后，公式见 [ImageLayerGeometry.layerBoxPxExact]。 */
    private fun addImageLayers(
        quads: MutableList<SceneQuad>,
        layers: List<GraphicsLayer.ImageLayerSnapshot>,
        screen: com.eratw.port.render.view.ConsoleScreen,
        layout: RowLayout.Plan?,
        commands: List<DrawCmd>,
    ) {
        if (layers.isEmpty()) return
        val plan = layout ?: RowLayout.plan(
            cmds = commands,
            windowRows = screen.visibleRows().size,
            contentTop = areaTop,
            contentBottom = areaBottom,
            lineHeightPx = metrics.lineHeight.toFloat(),
            minArtRowHeightPx = RowLayout.MIN_ART_ROW_HEIGHT_PX,
        )
        for (i in layers.indices) {
            val snap = layers[i]
            if (snap.lineNo in plan.tops.indices) {
                addOneImageLayer(quads, snap, plan, screen, i)
            }
        }
    }

    private fun addOneImageLayer(
        quads: MutableList<SceneQuad>,
        snap: GraphicsLayer.ImageLayerSnapshot,
        plan: RowLayout.Plan,
        screen: com.eratw.port.render.view.ConsoleScreen,
        index: Int,
    ) {
        val image = images.image(snap.spriteName, upload = true) ?: return
        // SETIMAGELAYERL 的 xpos/ypos/width/height 与 CBG/HTML img 同为脚本 px，
        // 场景四边形吃设备 px：统一经 CellMetrics.scriptPixels 折算（与 cbgQuadFor 同尺）。
        val widthScript = GraphicGeometry.inlineSize(snap.width, image.texWidthPx)
        val heightScript = GraphicGeometry.inlineSize(snap.height, image.texHeightPx)
        val targetW = metrics.scriptPixels(widthScript, scriptFontPixelSize).toFloat()
        val targetH = metrics.scriptPixels(heightScript, scriptFontPixelSize).toFloat()
        if (targetW <= 0f || targetH <= 0f) return
        val droppedHeadRows = (screen.visibleRows().size - plan.tops.size).coerceAtLeast(0)
        val anchorRing = screen.visibleRowBase + droppedHeadRows + snap.lineNo
        val box = ImageLayerGeometry.layerBoxPxExact(
            contentLeftPx = areaLeft,
            imageHeightPx = targetH,
            lineHeightPx = metrics.lineHeight.toFloat(),
            linesBelowAnchor = ImageLayerGeometry.linesBelowAnchor(
                screen.viewport.bottomRingIndex(),
                anchorRing,
            ),
            shapeShiftPx = shapeShiftPx,
            xpos = metrics.scriptPixels(snap.xpos, scriptFontPixelSize),
            ypos = metrics.scriptPixels(snap.ypos, scriptFontPixelSize),
            targetWidthPx = targetW,
            targetHeightPx = targetH,
        )
        quads.add(
            SceneQuad(
                image,
                FloatRect(
                    box[GraphicGeometry.PLACE_X],
                    box[GraphicGeometry.PLACE_Y],
                    box[GraphicGeometry.PLACE_W],
                    box[GraphicGeometry.PLACE_H],
                ),
                (IMAGE_LAYER_Z_START + index).toShort(),
                colorArgb = withAlpha(WHITE_RGB, snap.opacity),
            ),
        )
    }

    /** 归并序的 z 游标：正文前递减档 / 正文后递增档。 */
    private class SceneZ {
        var under = UNDER_START
        var over = OVER_START
        var textSeen = false

        fun next(): Int = if (textSeen) over++ else under++

        fun advanceTo(next: Int) {
            if (textSeen) over = next else under = next
        }
    }

    private companion object {
        const val NANOS_PER_MILLI = 1_000_000L
        const val WHITE_RGB = 0xFFFFFF
        const val UNDER_START = -2000
        const val OVER_START = 1000
        const val IMAGE_LAYER_Z_START = 2000
        const val ALPHA_MIN = 0
        const val ALPHA_MAX = 255
        const val ALPHA_SHIFT = 24

        fun withAlpha(rgb: Int, opacity: Int): Int =
            ((opacity.coerceIn(ALPHA_MIN, ALPHA_MAX) shl ALPHA_SHIFT) or rgb)
    }
}
