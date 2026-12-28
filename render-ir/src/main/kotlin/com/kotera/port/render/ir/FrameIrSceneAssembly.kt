package com.kotera.port.render.ir

import com.kotera.port.core.host.CbgLayerSnapshot
import com.kotera.port.render.adapter.DivOverlayFrame
import com.kotera.port.render.displaylist.DrawCmd
import com.kotera.port.render.displaylist.InlineGraphic
import com.kotera.port.render.glyph.CellMetrics
import com.kotera.port.render.ir.scene.DivScenePlanner
import com.kotera.port.core.host.CbgFrameGeometry
import com.kotera.port.render.view.CbgDrawOrder
import com.kotera.port.render.view.GraphicGeometry
import com.kotera.port.render.view.GraphicsLayer
import com.kotera.port.render.view.ImageFrame
import com.kotera.port.render.view.ImageLayerGeometry
import com.kotera.port.render.view.RowLayout
import com.kotera.port.render.view.ScreenScene
import com.kotera.port.render.view.SpritePlacement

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
    /**
     * 客户区像素高（CAP-14）：CBG/立绘的下沿锚点基准（旧 Canvas `cbgQuad` 与 C# `CBG`
     * destRect 的 `window.RenderHeight - destH` 都吃客户区高，而非 View 物理高）。
     * 缺省 = [heightPx]，不破坏既有测试构造；Android `CanvasConsoleView` 传 `clientHeightPx()`。
     */
    val clientHeightPx: Int = heightPx,
)

/** 一帧的输入；把 8 个来源收成一个请求对象，避免装配函数参数膨胀。 */
class FrameSceneRequest(
    val scene: ScreenScene,
    val background: List<GraphicsLayer.BgPlacement>,
    val div: DivOverlayFrame,
    val imageLayers: List<GraphicsLayer.ImageLayerSnapshot>,
    val commands: List<DrawCmd>,
    val screen: com.kotera.port.render.view.ConsoleScreen,
    /** 主控制台每命令 chrome（按钮按下/非按钮 back/TEXT_BGC）；null = 旧行为（只画字形）。 */
    val mainChrome: FrameMainChrome? = null,
)

/**
 * 主控制台正文的逐命令 chrome 输入：与 Canvas `drawCmd` 同一份语义
 * （[com.kotera.port.render.view.RunChrome.backgroundFill] + `ImageLayerGeometry.textBackground*`）。
 */
class FrameMainChrome(
    val pressRow: Int = -1,
    val pressLo: Int = 0,
    val pressHi: Int = 0,
    val textBackground: GraphicsLayer.TextBgSnapshot? = null,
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
    private val metrics: CellMetrics get() = geometry.metrics
    private val scriptFontPixelSize: Int get() = geometry.scriptFontPixelSize
    private val shapeShiftPx: Int get() = geometry.shapeShiftPx
    private val areaLeft: Float get() = geometry.area.left
    private val areaTop: Float get() = geometry.area.top
    private val areaWidthPx: Float get() = geometry.area.width
    private val areaHeightPx: Float get() = geometry.area.height
    private val areaBottom: Float get() = geometry.area.bottom
    private val areaRight: Float get() = areaLeft + areaWidthPx

    /**
     * 装配暂存：三类实例 + 一份全局画笔槽表。
     *
     * 槽表记录 `(逻辑层, 追加序)`，[finish] 末端按 `(层, 序)` 稳定排序并连续重编号 z
     * （CAP-13）：所有调用点只打**逻辑层标签**，不再各自拿魔法起始数累加 —— 任意规模
     * （>40000 子项）都不回绕、不撞层，正文层边界值经 [FrameImages.mainTextZ] 交编码器。
     */
    private class Sink {
        val quads = ArrayList<SceneQuad>()
        val solids = ArrayList<SceneSolid>()
        val texts = ArrayList<SceneText>()
        private class Slot(val layer: Int, val order: Long, val kind: Int, val index: Int)

        private val slots = ArrayList<Slot>()
        private var order = 0L

        fun addQuad(layer: Int, item: SceneQuad) {
            quads.add(item)
            slots.add(Slot(layer, order++, KIND_QUAD, quads.size - 1))
        }

        fun addSolid(layer: Int, item: SceneSolid) {
            solids.add(item)
            slots.add(Slot(layer, order++, KIND_SOLID, solids.size - 1))
        }

        fun addText(layer: Int, item: SceneText) {
            texts.add(item)
            slots.add(Slot(layer, order++, KIND_TEXT, texts.size - 1))
        }

        fun finish(): FrameImages {
            if (slots.isEmpty()) return FrameImages.EMPTY
            slots.sortWith(Comparator { a, b ->
                var c = a.layer.compareTo(b.layer)
                if (c == 0) c = a.order.compareTo(b.order)
                c
            })
            // 正文层边界 = 所有「正文层之前」的槽数，且**永久预留一个 z 槽**给编码器发的主正文/
        // 内联 rect（正文层之后的首个装配项顺延一格），避免正文与正文后首项撞 z。
            val beforeText = slots.count { it.layer < LAYER_MAIN_TEXT }
            val mainTextZ = compactZ(beforeText)
            for (i in slots.indices) {
                val z = compactZ(i + if (slots[i].layer >= LAYER_MAIN_TEXT) 1 else 0)
                val s = slots[i]
                when (s.kind) {
                    KIND_QUAD -> quads[s.index].z = z
                    KIND_SOLID -> solids[s.index].z = z
                    else -> texts[s.index].z = z
                }
            }
            return FrameImages(quads, solids, texts, mainTextZ)
        }

        private fun compactZ(index: Int): Short =
            (Z_START + index).coerceAtMost(Z_MAX).toShort()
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
        addBackground(sink, request.background)
        addSceneLayers(sink, request, layout, nowMs)
        addInline(sink, request, layout)
        addMainChrome(sink, request, layout)
        overlayText?.invoke()?.let { list -> for (t in list) sink.addText(LAYER_OVERLAY, t) }
        return sink.finish()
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
        // 平台缝用 z 提示层：逃逸段（旧 Z_INLINE_ESCAPED=500）在正文之后，其余内联图在正文之下。
        for (q in scene.quads) {
            sink.addQuad(if (q.z.toInt() >= ESCAPED_Z_HINT) LAYER_ESCAPED else LAYER_INLINE, q)
        }
        for (t in scene.texts) {
            sink.addText(if (t.z.toInt() >= ESCAPED_Z_HINT) LAYER_ESCAPED else LAYER_INLINE, t)
        }
    }

    /**
     * 主控制台逐命令 chrome：按下高亮/非按钮 back 底色 + TEXT_BGC 文字衬底。
     *
     * z 取 [MAIN_CHROME_Z]（正文 z=0 之下、内联图 z=-100 之上），顺序与旧 `drawCmd`
     * 一致：先底色、再文字衬底；两者都不含整帧裁剪，由编码器套上内容区 clip。
     */
    private fun addMainChrome(sink: Sink, request: FrameSceneRequest, layout: RowLayout.Plan?) {
        val chrome = request.mainChrome ?: return
        val plan = layout ?: return
        for (cmd in request.commands) {
            if (cmd.graphic == null && cmd.row in plan.tops.indices) {
                addMainChromeForCmd(sink, cmd, plan, chrome)
            }
        }
    }

    /** 单条主控制台命令的底色 + TEXT_BGC 衬底（无有效矩形时什么都不铺）。 */
    private fun addMainChromeForCmd(
        sink: Sink,
        cmd: DrawCmd,
        plan: RowLayout.Plan,
        chrome: FrameMainChrome,
    ) {
        val row = cmd.row
        val rowTop = plan.tops[row]
        val rowHeight = plan.heights.getOrNull(row) ?: metrics.lineHeight.toFloat()
        val left = areaLeft + cmd.colStart * metrics.cellPixelWidth
        val right = areaLeft + cmd.colEnd * metrics.cellPixelWidth
        if (right <= left || rowHeight <= 0f) return
        val pressed = cmd.kind == com.kotera.port.render.RunKind.BUTTON &&
            row == chrome.pressRow && cmd.colStart < chrome.pressHi && chrome.pressLo < cmd.colEnd
        com.kotera.port.render.view.RunChrome.backgroundFill(cmd, pressed)?.let { argb ->
            sink.addSolid(
                LAYER_CHROME,
                SceneSolid(
                    FloatRect(left, rowTop, right - left, rowHeight),
                    argb,
                    0,
                ),
            )
        }
        chrome.textBackground?.let { textBg ->
            val rect = ImageLayerGeometry.textBackgroundRect(left, rowTop, right, rowTop + rowHeight)
            val argb = ImageLayerGeometry.textBackgroundArgb(textBg.rgb, textBg.opacityPercent)
            sink.addSolid(
                LAYER_CHROME,
                SceneSolid(
                    FloatRect(
                        rect[RECT_LEFT],
                        rect[RECT_TOP],
                        rect[RECT_RIGHT] - rect[RECT_LEFT],
                        rect[RECT_BOTTOM] - rect[RECT_TOP],
                    ),
                    argb,
                    0,
                ),
            )
        }
    }

    /** 背景层：清屏色之上、一切之下；逐层 alpha 叠，与 Canvas `bakedBackground` 同序。 */
    private fun addBackground(sink: Sink, layers: List<GraphicsLayer.BgPlacement>) {
        for (i in layers.indices) {
            val placement = layers[i]
            val image = images.image(placement.resource, upload = i == 0) ?: continue
            val box = GraphicGeometry.coverBox(
                areaWidthPx,
                areaHeightPx,
                image.naturalWidthPx.toFloat(),
                image.naturalHeightPx.toFloat(),
            )
            sink.addQuad(
                LAYER_BG,
                SceneQuad(
                    image = image,
                    dst = FloatRect(
                        areaLeft + box[GraphicGeometry.PLACE_X],
                        areaTop + box[GraphicGeometry.PLACE_Y],
                        box[GraphicGeometry.PLACE_W],
                        box[GraphicGeometry.PLACE_H],
                    ),
                    z = 0,
                    colorArgb = WHITE_RGB,
                    opacity = placement.opacity,
                ),
            )
        }
    }

    /**
     * CBG / 立绘 / div / SETIMAGELAYERL 图层：共用一张 depth 序（CAP-71）。
     *
     * 权威 = 蛇版 4.981 `EmueraConsole.cs:1939-2028` 的 `allDepths`：
     * 每个 depth 档先画 ImageLayer、再画 CBG（同档 CBG 先于 div/正文），
     * depth 0 档画正文（正文后同一档的 escaped/div），depth < 0 档统一落到正文之后。
     * 旧实现把 ImageLayer 一律压到最顶（`LAYER_IMAGE_LAYERS`），depth 与 CBG/正文无交集；
     * 现在 imageLayer 按自己的 `depth` 插进 [CbgDrawOrder.merge] 的步骤流里。
     */
    private fun addSceneLayers(
        sink: Sink,
        request: FrameSceneRequest,
        layout: RowLayout.Plan?,
        nowMs: Long,
    ) {
        val groups = listOf(
            request.scene.cbgLayers,
            request.scene.sprites,
            request.div.behind,
            request.div.front,
        )
        val hasImageLayers = request.imageLayers.isNotEmpty()
        if (groups.all { it.isEmpty() } && !hasImageLayers) return
        val imageEntries = if (hasImageLayers) {
            imageLayerEntries(request.imageLayers, request.screen, layout, request.commands)
        } else {
            emptyList()
        }
        val steps = CbgDrawOrder.merge(
            cbgLayers = request.scene.cbgLayers,
            divBehind = request.div.behind,
            divFront = request.div.front,
            textDepth = 0,
            sprites = request.scene.sprites,
        )
        var pending = 0
        var textSeen = false
        fun layerNow(): Int = if (textSeen) LAYER_AFTER_TEXT else LAYER_BEFORE_TEXT
        fun emitImageLayers(minDepth: Long) {
            while (pending < imageEntries.size && imageEntries[pending].depth >= minDepth) {
                sink.addQuad(layerNow(), imageEntries[pending].quad)
                pending++
            }
        }
        for (step in steps) {
            emitImageLayers(step.depth.toLong())
            val layer = layerNow()
            if (step is CbgDrawOrder.Step.Text) {
                textSeen = true
            } else {
                addDepthStep(sink, request, step, layer, nowMs)
            }
        }
        // 归并步骤走完仍未消费的图层（depth 低于所有步骤）一律在正文之后。
        emitImageLayers(Long.MIN_VALUE)
    }

    private fun addDepthStep(
        sink: Sink,
        request: FrameSceneRequest,
        step: CbgDrawOrder.Step,
        layer: Int,
        nowMs: Long,
    ) {
        when (step) {
            is CbgDrawOrder.Step.Cbg -> cbgQuad(request.scene, step.layer, nowMs)?.let {
                sink.addQuad(layer, it)
            }
            is CbgDrawOrder.Step.Sprite -> addSprite(sink, step.placement, layer)
            is CbgDrawOrder.Step.Div -> addDiv(sink, step, request.screen, layer)
            is CbgDrawOrder.Step.Text -> Unit
        }
    }

    private fun cbgQuad(
        scene: ScreenScene,
        layer: CbgLayerSnapshot,
        nowMs: Long,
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
        return image?.let { cbgQuadFor(it, layer, frame) }
    }

    private fun cbgQuadFor(
        image: FrameImage,
        layer: CbgLayerSnapshot,
        frame: CbgFrameGeometry?,
    ): SceneQuad? {
        val widthScript = layer.width.takeIf { it > 0 }
            ?: frame?.widthPx ?: layer.widthPx.takeIf { it > 0 } ?: image.srcWidthPx
        val heightScript = layer.height.takeIf { it > 0 }
            ?: frame?.heightPx ?: layer.heightPx.takeIf { it > 0 } ?: image.srcHeightPx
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
                geometry.clientHeightPx - metrics.scriptPixels(anchorScript, scriptFontPixelSize).toFloat()
            SceneQuad(
                image,
                FloatRect(
                    dx,
                    dy,
                    metrics.scriptPixels(widthScript, scriptFontPixelSize).toFloat(),
                    metrics.scriptPixels(heightScript, scriptFontPixelSize).toFloat(),
                ),
                0,
                opacity = layer.opacity,
                colorMatrix = layer.colorMatrix,
            )
        }
    }

    /** 立绘：`ScreenComposer.drawSprite` 的下沿锚定同式（`canvasHeightPx + y - h`）；客户区高口径见 CAP-14。 */
    private fun addSprite(sink: Sink, placement: SpritePlacement, layer: Int) {
        val image = images.image(placement.name, upload = true) ?: return
        val h = image.srcHeightPx
        val w = image.srcWidthPx
        if (w <= 0 || h <= 0) return
        sink.addQuad(
            layer,
            SceneQuad(
                image,
                FloatRect(
                    areaLeft + placement.xPx.toFloat(),
                    areaTop + (geometry.clientHeightPx + placement.yPx - h).toFloat(),
                    w.toFloat(),
                    h.toFloat(),
                ),
                0,
            ),
        )
    }

    /** div 覆盖块：几何全交 [DivScenePlanner]；这里只做取帧 + 落表。 */
    private fun addDiv(
        sink: Sink,
        step: CbgDrawOrder.Step.Div,
        screen: com.kotera.port.render.view.ConsoleScreen,
        layer: Int,
    ) {
        val geometry = DivScenePlanner.Geometry(
            areaLeft,
            areaTop,
            metrics.cellPixelWidth,
            metrics.lineHeight.toFloat(),
            shapeShiftPx,
        )
        // 块内相对序由规划器给（0 起）；全局 z 由 Sink 末端紧凑重编号统一落（CAP-13），
        // 这里只按规划器的输出顺序追加，不再从魔法起始数累加、也不会 Short 回绕。
        val planned = DivScenePlanner.planBlock(
            block = step.block,
            blockIndex = step.blockIndex,
            focus = DivScenePlanner.Focus(screen.focusedDiv(), screen.pressedDiv()),
            g = geometry,
            zStart = 0,
        )
        for (item in planned.items) {
            when (item) {
                is DivScenePlanner.Solid -> sink.addSolid(
                    layer,
                    SceneSolid(item.dst, item.colorArgb, item.z, item.radiusPx, item.gradientArgb, item.clip),
                )
                is DivScenePlanner.Text -> sink.addText(
                    layer,
                    SceneText(
                        item.glyphs,
                        item.originX,
                        item.rowTop,
                        item.colorArgb,
                        item.z,
                        item.clip,
                        glyphAdvancesCells = item.advances,
                    ),
                )
                is DivScenePlanner.Picture -> {
                    // 屏外 div 子行图在取帧前就裁掉：divOverlayScan 为容错会多扫一屏 margin，
                    // 若先把 margin 里的 <img> 全部走了 `placedImage(upload=true)`，它们会在
                    // 本帧快照里各持一份像素并全部进帧上传（0.2.494 `ff814464` FrameIR 编码
                    // OOM 的同型放大源）。裁剪盒与可见内容区无交 ⇒ 这图最终一个像素都不可见。
                    if (!intersectsVisibleArea(item.clip)) continue
                    // 子行 <img>：与 Canvas `drawDivImage` 同式取帧 + 落位；缺帧才退 ALT 文本。
                    val placed = addDivPicture(sink, layer, item)
                    if (!placed) {
                        val alt = DivScenePlanner.altItem(item, item.image.altText.orEmpty(), geometry)
                        if (alt != null) {
                            sink.addText(
                                layer,
                                SceneText(alt.glyphs, alt.originX, alt.rowTop, alt.colorArgb, alt.z, alt.clip),
                            )
                        }
                    }
                }
            }
        }
    }

    /** 裁剪盒与可见内容区是否有交；未激活的裁剪盒不知道范围，保守视为可见。 */
    private fun intersectsVisibleArea(clip: Clip): Boolean {
        if (!clip.isActive) return true
        return clip.x1 > areaLeft && clip.x0 < areaRight && clip.y1 > areaTop && clip.y0 < areaBottom
    }

    /**
     * div 子行 `<img>` → 一条 [SceneQuad]；缺帧 / 尺寸非正 / 源矩形被裁空返回 false（交调用方退 ALT）。
     *
     * 取图名走 `drawResource(highlighted)`（按下换图），缺按下图退主图（同 Android `drawDivImage`）。
     * 落位与 Canvas 同式：`inlineSize` 定框 → `spriteDestRect` 吃 DestBase/动画偏移；div 子行不缩
     * （缩放系数恒 1）；内容盒裁剪走 [DivScenePlanner.Picture.clip]。
     */
    private fun addDivPicture(sink: Sink, layer: Int, picture: DivScenePlanner.Picture): Boolean {
        val quad = divPictureQuad(picture)
        if (quad != null) sink.addQuad(layer, quad)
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

    /** 一条已定位的 ImageLayer 图层：depth + 待落场景四边形（CAP-71）。 */
    private data class ImageLayerEntry(val depth: Long, val quad: SceneQuad)

    /**
     * `SETIMAGELAYERL` 图层：按 [GraphicsLayer.ImageLayerSnapshot.depth] 稳定降序给出条目，
     * 几何公式见 [ImageLayerGeometry.layerBoxPxExact]。
     */
    private fun imageLayerEntries(
        layers: List<GraphicsLayer.ImageLayerSnapshot>,
        screen: com.kotera.port.render.view.ConsoleScreen,
        layout: RowLayout.Plan?,
        commands: List<DrawCmd>,
    ): List<ImageLayerEntry> {
        val plan = layout ?: RowLayout.plan(
            cmds = commands,
            windowRows = screen.visibleRows().size,
            contentTop = areaTop,
            contentBottom = areaBottom,
            lineHeightPx = metrics.lineHeight.toFloat(),
            minArtRowHeightPx = RowLayout.MIN_ART_ROW_HEIGHT_PX,
        )
        val out = ArrayList<ImageLayerEntry>(layers.size)
        for (i in layers.indices) {
            val snap = layers[i]
            if (snap.lineNo !in plan.tops.indices) continue
            val quad = imageLayerQuad(snap, plan, screen) ?: continue
            out.add(ImageLayerEntry(snap.depth, quad))
        }
        // 同 depth 保持入参序（稳定降序）：C# `GetDepths` 同档按管理器序逐个画。
        return if (out.size <= 1) out else out.sortedByDescending { it.depth }
    }

    private fun imageLayerQuad(
        snap: GraphicsLayer.ImageLayerSnapshot,
        plan: RowLayout.Plan,
        screen: com.kotera.port.render.view.ConsoleScreen,
    ): SceneQuad? {
        val image = images.image(snap.spriteName, upload = true) ?: return null
        // SETIMAGELAYERL 的 xpos/ypos/width/height 与 CBG/HTML img 同为脚本 px，
        // 场景四边形吃设备 px：统一经 CellMetrics.scriptPixels 折算（与 cbgQuadFor 同尺）。
        val widthScript = GraphicGeometry.inlineSize(snap.width, image.naturalWidthPx)
        val heightScript = GraphicGeometry.inlineSize(snap.height, image.naturalHeightPx)
        val targetW = metrics.scriptPixels(widthScript, scriptFontPixelSize).toFloat()
        val targetH = metrics.scriptPixels(heightScript, scriptFontPixelSize).toFloat()
        return if (targetW <= 0f || targetH <= 0f) {
            null
        } else {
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
            SceneQuad(
                image,
                FloatRect(
                    box[GraphicGeometry.PLACE_X],
                    box[GraphicGeometry.PLACE_Y],
                    box[GraphicGeometry.PLACE_W],
                    box[GraphicGeometry.PLACE_H],
                ),
                0,
                colorArgb = WHITE_RGB,
                opacity = snap.opacity,
                colorMatrix = snap.colorMatrix,
            )
        }
    }

    private companion object {
        const val NANOS_PER_MILLI = 1_000_000L
        const val WHITE_RGB = 0xFFFFFF

        /** 逻辑层（CAP-13）：层序严格按旧 Canvas `drawScreen`/`drawTextPasses` 的画笔序。 */
        const val LAYER_BG = 0
        const val LAYER_BEFORE_TEXT = 1
        const val LAYER_INLINE = 2
        const val LAYER_CHROME = 3

        /** 主正文/主内联图形层（编码器按 [FrameImages.mainTextZ] 发）。 */
        const val LAYER_MAIN_TEXT = 4
        const val LAYER_OVERLAY = 5
        const val LAYER_ESCAPED = 6
        const val LAYER_AFTER_TEXT = 7

        /** 紧凑 z 编号起点与上限：顶部 `Short.MAX_VALUE-2/-1` 留给 busy 横带。 */
        const val Z_START = Short.MIN_VALUE + 1
        const val Z_MAX = Short.MAX_VALUE - 3

        /** 平台内联缝用该 z 提示逃逸段（旧 `Z_INLINE_ESCAPED=500`）。 */
        const val ESCAPED_Z_HINT = 500

        const val KIND_QUAD = 0
        const val KIND_SOLID = 1
        const val KIND_TEXT = 2
        private const val RECT_LEFT: Int = 0
        private const val RECT_TOP: Int = 1
        private const val RECT_RIGHT: Int = 2
        private const val RECT_BOTTOM: Int = 3
    }
}
