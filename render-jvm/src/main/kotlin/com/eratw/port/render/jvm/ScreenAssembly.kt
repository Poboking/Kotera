package com.eratw.port.render.jvm

import com.eratw.port.core.font.FontSidecarCatalog
import com.eratw.port.core.host.InputRequest
import com.eratw.port.core.proc.GameSession
import com.eratw.port.render.Grid
import com.eratw.port.render.adapter.ConsoleFeed
import com.eratw.port.render.button.ButtonAcceptance
import com.eratw.port.render.glyph.CellMetrics
import com.eratw.port.render.glyph.GlyphCache
import com.eratw.port.render.glyph.GlyphRaster
import com.eratw.port.render.glyph.TextMetrics
import com.eratw.port.render.sprite.Raster
import com.eratw.port.render.sprite.SpriteTable
import com.eratw.port.render.view.ConsoleFrame
import com.eratw.port.render.view.ConsoleScreen
import com.eratw.port.render.view.GraphicsLayer
import com.eratw.port.render.view.ScreenComposer
import com.eratw.port.render.view.ScreenLayout
import com.eratw.port.render.view.ScreenScene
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
) {

    init {
        require(columns >= 1) { "columns 必须至少 1 半角格，实到 $columns" }
        require(screenW >= 1 && screenH >= 1) { "--screen 尺寸必须为正，实到 ${screenW}x$screenH" }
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
    val imageFrames: JvmImageFrames = JvmImageFrames(session.gameRoot, session.store.aux)

    /** 几何与排版换算（画布高精确等于 [screenH]）。 */
    val composer: ScreenComposer = ScreenComposer(
        clientWidthCells = columns,
        heightLines = heightLines,
        metrics = metrics,
        canvasHeightPx = screenH,
        sizeSource = imageFrames,
    )

    private val frame = ConsoleFrame(composer)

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

    private fun sceneOf(): ScreenScene {
        val layers = graphicsLayer.cbgLayers
        if (layers.isEmpty()) return ScreenScene()
        for (layer in layers) {
            registerCbgSprite(layer.spriteName)
            registerCbgSprite(layer.spriteNameB)
        }
        return ScreenScene(cbgLayers = layers)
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

    private val tapQueue = ConcurrentLinkedQueue<Pair<Int, Int>>()
    private val scrollQueue = ConcurrentLinkedQueue<Int>()

    /** 提交一次点击（画布像素坐标；命中与否由泵线程判）。恒受理。 */
    fun requestTap(x: Int, y: Int) {
        tapQueue.add(x to y)
    }

    /** 提交一次滚动：正 = 向下翻（贴底方向），负 = 向上翻历史。 */
    fun requestScroll(rows: Int) {
        if (rows != 0) scrollQueue.add(rows)
    }

    private var scrollDirty = false

    /** 上一次重画时的背景层水位（泵线程独占）。 */
    private var lastPaintedLayerRev = 0L

    /** 是否已经成功产出过一帧（首帧必须画，哪怕没有脏矩形）。 */
    private var hasPublished = false

    private fun drainRequests() {
        while (true) {
            val tap = tapQueue.poll() ?: break
            handleTap(tap.first, tap.second)
        }
        while (true) {
            val rows = scrollQueue.poll() ?: break
            handleScroll(rows)
        }
    }

    /**
     * 命中链（与真机同代码，只有坐标换算是本路的）：
     * 画布像素 → 半角格列（`CellMetrics.pixelsToCells`）→ 底对齐行式
     * （`ScreenComposer.rowTopPx` 的逆）→ 按 `hitRowBase - visibleRowBase` 换到命中口径
     * → `ConsoleScreen.click(row, col, acceptance)`。
     *
     * 命中 → `selectedString` 进 `QueueInputSink.submit(text, false)`；未命中 → 空白点击口径。
     */
    private fun handleTap(x: Int, y: Int) {
        if (x < 0 || y < 0 || y >= composer.canvasHeightPx) {
            blankTap()
            return
        }
        val col = metrics.pixelsToCells(x)
        val rowCount = screen.visibleRows().size
        val fromBottom = composer.canvasHeightPx - y
        val idxFromBottom = ceil(fromBottom / metrics.lineHeight.toDouble()).toInt().coerceAtLeast(1)
        val vRow = rowCount - idxFromBottom
        if (rowCount <= 0 || vRow < 0 || vRow >= rowCount) {
            blankTap()
            return
        }
        val hitRow = vRow - (screen.hitRowBase - screen.visibleRowBase)
        val text = screen.click(hitRow, col, acceptance())
        if (text != null) {
            session.inputSink.submit(text, false)
        } else {
            blankTap()
        }
    }

    /** 空白点击：只有等回车/任意键才补空回车（数值/字符串等待不补）。 */
    private fun blankTap() {
        if (session.inputSink.awaitingAnyKey) {
            session.inputSink.submit("", false)
        }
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
        drainRequests()
        val rects = feed.pump()
        // 背景层换代判脏：feed 只看 console revision 与内联队列，不看 graphicsLayer.revision ——
        // 单独的 SETBGIMAGE/REMOVEBGIMAGE（无文本输出伴随）不会触发，背景垫图会迟到一页。
        val layerRev = graphicsLayer.revision.get()
        val layerChanged = layerRev != lastPaintedLayerRev
        lastPaintedLayerRev = layerRev
        val dirty = rects.isNotEmpty() || scrollDirty || layerChanged
        scrollDirty = false
        if (hasPublished && !dirty) return null
        // 全量重绘：InkPainter 的擦占位/垫背景三趟后处理建立在「画布是本帧合成的完整结果」之上。
        frame.invalidate()
        val raster = frame.draw(screen, rects, sceneOf(), cbgSprites)
        inkPainter.paint(raster, screen, graphicsLayer.background)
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
    }
}
