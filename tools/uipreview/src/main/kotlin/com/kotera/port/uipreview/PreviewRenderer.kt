package com.kotera.port.uipreview

import com.kotera.port.core.proc.GameSession
import com.kotera.port.render.adapter.ConsoleFeed
import com.kotera.port.render.button.ButtonLayer
import com.kotera.port.render.glyph.CellMetrics
import com.kotera.port.render.glyph.GlyphCache
import com.kotera.port.render.glyph.GlyphRaster
import com.kotera.port.render.glyph.TextMetrics
import com.kotera.port.render.sprite.Raster
import com.kotera.port.render.view.ConsoleScreen
import com.kotera.port.render.view.GraphicsLayer
import com.kotera.port.render.view.ScreenComposer
import com.kotera.port.render.view.ScreenLayout
import com.kotera.port.render.jvm.JvmImageFrames
import com.kotera.port.render.jvm.ScreenAssembly
import com.kotera.port.render.jvm.WallGuard
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.imageio.ImageIO

/**
 * 桌面预览的渲染外壳（CONTRACT-UP1 §4.3-4.5）。
 *
 * **装配本身已下沉**：会话 → 一帧 [Raster] 的全链路（版面反推 / 合成器 / 帧 / 字形缓存 /
 * 光栅 / 图形层 / 墨迹后处理 / 命中链 / 请求队列）现在住在
 * [com.kotera.port.render.jvm.ScreenAssembly]，与桌面产物共用一份（CONTRACT-DESKTOP-1 D-2）。
 * 本类只剩两件预览专有的事：
 *
 * 1. **发布面**：把 [ScreenAssembly.pump] 出的 [Raster] 编码成 PNG，连同按钮/div 命中快照
 *    塞进两个 `AtomicReference`，供 HTTP 线程只读（`/frame.png`、`/state`）。
 * 2. **泵线程**：[startPump] 的守护线程，周期调 [pumpOnce]。
 *
 * 线程契约（与真机 `CanvasConsoleView` 同构）：VM 线程生产（console sink + graphics 队列）、
 * 泵线程唯一消费（合成与字形缓存）、HTTP 线程只读已发布快照 + 经请求队列提交点击/滚动。
 * 详见 [ScreenAssembly] 的类文档。
 *
 * @param rasterOverride 字形光栅器覆盖；null = 真字形（[com.kotera.port.render.jvm.AwtGlyphRaster]）
 */
class PreviewRenderer(
    val session: GameSession,
    /** 目标列数（半角格）。 */
    val columns: Int,
    /** `--screen` 宽（像素）。 */
    val screenW: Int,
    /** `--screen` 高（像素）；同时是画布的精确高度。 */
    val screenH: Int,
    /**
     * 设备密度（`DisplayMetrics.densityDpi` 口径，设备档案经 serve 贯通进来）：
     * 只进 [ScreenLayout.fixedColumns] 的 18dp 兜底。裸 `--screen`（无档案）缺省 160。
     */
    densityDpi: Int = ScreenLayout.DENSITY_BASE_DPI,
    /** 单次 `resumeSystem` 的墙钟预算（毫秒，0=关）；见 [WallGuard]。 */
    wallMs: Long = DEFAULT_WALL_MS,
    /**
     * 字形光栅器覆盖（CONTRACT-UP2 §4.2）：null（缺省）= 用真字形；布局对拍测试注
     * [com.kotera.port.render.glyph.StaticGlyphRaster] 进来。两实例共享同一 [textMetrics]。
     */
    rasterOverride: GlyphRaster? = null,
) {

    /** 会话 → 像素的装配体（与 `:desktop` 共用同一份实现）。 */
    val assembly: ScreenAssembly = ScreenAssembly(
        session = session,
        columns = columns,
        screenW = screenW,
        screenH = screenH,
        densityDpi = densityDpi,
        wallMs = wallMs,
        glyphRasterOverride = rasterOverride,
        substituteFontFamily = SUBSTITUTE_FONT_FAMILY,
    )

    /** 生效版面：字号 / 行高 / 列宽的**唯一权威**。 */
    val layout: ScreenLayout get() = assembly.layout

    /** 反推出的生效字号（像素）。 */
    val fontPixelSize: Int get() = assembly.fontPixelSize

    /** 生效度量（与 [feed] 的 metrics 同一实例）。 */
    val metrics: CellMetrics get() = assembly.metrics

    /** 命中窗口行数。 */
    val heightLines: Int get() = assembly.heightLines

    /** 渲染侧屏幕。 */
    val screen: ConsoleScreen get() = assembly.screen

    /** 按名取图口（sprite 表 → 文件兜底）。 */
    val imageFrames: JvmImageFrames get() = assembly.imageFrames

    /** 几何与排版换算。 */
    val composer: ScreenComposer get() = assembly.composer

    /** 度量旁表（真字体 advance 的唯一来源）。 */
    val textMetrics: TextMetrics get() = assembly.textMetrics

    /** 字形光栅器（真字形）。 */
    val glyphRaster: GlyphRaster get() = assembly.glyphRaster

    /** 字形缓存（归泵线程独占）。 */
    val glyphCache: GlyphCache get() = assembly.glyphCache

    /** 图形层（内联段队列 + 背景层快照）。 */
    val graphicsLayer: GraphicsLayer get() = assembly.graphicsLayer

    /** 核心层行缓冲 → 渲染层屏幕的桥。 */
    val feed: ConsoleFeed get() = assembly.feed

    /** 墙钟预算：VM 循环记进度，[com.kotera.port.render.jvm.GuardTimerSink] 在 AWAIT 检查。 */
    val guard: WallGuard get() = assembly.wallGuard

    // ------------------------------------------------------------------
    // 发布面（HTTP 线程只读）
    // ------------------------------------------------------------------

    /** 已发布的一帧：PNG 字节 + 帧序号（`/frame.png?rev=` 的 rev 就是它，单调递增）。 */
    class FrameShot(val frameRev: Long, val width: Int, val height: Int, val png: ByteArray)

    /** 一颗按钮的命中信息快照（泵线程算好，HTTP 线程直接读；坐标是画布像素）。 */
    class UiButton(
        val hitRow: Int,
        val colStart: Int,
        val colEnd: Int,
        val label: String,
        val value: Any?,
        val xPx: Int,
        val yPx: Int,
    )

    /**
     * 一颗 div 子行按钮的 `/state` 快照（DIV-WIRE-2 余项④）。
     *
     * 几何口径 = **命中 geometry**：直接搬命中层条目自带的设备像素，序列化侧原样输出，
     * 不再查 `composer.rowTopPx` / `metrics.cellsToPixels` 折算 —— 保证「报出来的点 = 点得中的点」。
     */
    class UiDivButton(
        val blockIndex: Int,
        val childRow: Int,
        val depth: Int,
        val colStart: Int,
        val colEnd: Int,
        val xPx: Float,
        val yPx: Float,
        val widthPx: Float,
        val heightPx: Float,
        val value: Any?,
        val label: String,
    )

    /** `/state` 的按钮面快照：sink 版本 + 按钮表 + 行数读数 + div 子行按钮。 */
    class UiSnapshot(
        val sinkRev: Long,
        val buttons: List<UiButton>,
        val hitRows: Int,
        val visibleRows: Int,
        /** div 子行里的可点条目；缺省空表：没有 div 按钮的帧与接线前逐字节相同。 */
        val divButtons: List<UiDivButton> = emptyList(),
    )

    private val frameSeq = AtomicLong(0L)
    private val publishedFrame = AtomicReference<FrameShot?>(null)
    private val publishedUi = AtomicReference<UiSnapshot?>(null)

    /** 当前已发布的帧；null = 还没有出过帧。 */
    val currentFrame: FrameShot? get() = publishedFrame.get()

    /** 当前按钮/行数快照；null = 泵还没跑过。 */
    val currentUi: UiSnapshot? get() = publishedUi.get()

    /** VM 循环落进去的失败描述（BLOCKED / FAILED / 异常终局）；null = 没有失败。 */
    @Volatile
    var failure: String? = null
        private set

    /** VM 循环是否已结束（QUIT 或终局）。 */
    @Volatile
    var vmEnded: Boolean = false
        private set

    /** VM 循环记一次墙钟进度。 */
    fun progress() {
        assembly.progress()
    }

    /** VM 循环落失败终局。 */
    internal fun noteFailure(message: String) {
        failure = message
        vmEnded = true
    }

    /** VM 循环落 QUIT 终局。 */
    internal fun noteQuit() {
        vmEnded = true
    }

    /** 提交一次点击（画布像素坐标；命中与否由泵线程判）。恒受理。 */
    fun requestTap(x: Int, y: Int) {
        assembly.requestTap(x, y)
    }

    /** 提交一次滚动：正 = 向下翻（贴底方向），负 = 向上翻历史。 */
    fun requestScroll(rows: Int) {
        assembly.requestScroll(rows)
    }

    // ------------------------------------------------------------------
    // 泵循环
    // ------------------------------------------------------------------

    /**
     * 泵一次：[ScreenAssembly.pump]（排空请求 → 取脏矩形 → 有变化才重绘）→ 发布按钮快照
     * → PNG 编码 → 发布帧。返回是否发布了新帧。必须只在泵线程调。
     */
    fun pumpOnce(): Boolean {
        val raster = assembly.pump()
        publishUi()
        if (raster == null) return false
        publishedFrame.set(
            FrameShot(frameSeq.incrementAndGet(), raster.width, raster.height, encodePng(raster)),
        )
        return true
    }

    /** 按钮表/行数快照（泵线程读 `ButtonLayer`/`ConsoleScreen`，HTTP 线程只读结果）。 */
    private fun publishUi() {
        val rowCount = screen.visibleRows().size
        val buttons = screen.buttons.all().map { t ->
            val snapRow = screen.hitRowToSnapshotRow(t.row)
            val y = if (snapRow != null) composer.rowTopPx(snapRow, rowCount) + metrics.lineHeight / 2 else -1
            UiButton(
                hitRow = t.row,
                colStart = t.colStart,
                colEnd = t.colEnd,
                label = t.label,
                value = t.value,
                xPx = metrics.cellsToPixels((t.colStart + t.colEnd) / 2),
                yPx = y,
            )
        }
        publishedUi.set(
            UiSnapshot(
                sinkRev = session.console.revision,
                buttons = buttons,
                hitRows = screen.hitRows().size,
                visibleRows = rowCount,
                divButtons = buildUiDivButtons(screen.divTargets()),
            ),
        )
    }

    /** 起泵线程（守护线程，[pollMs] 周期；`stopped` 置位后退出）。 */
    fun startPump(pollMs: Long = 30L): Thread {
        val t = Thread({
            while (!stopped) {
                try {
                    pumpOnce()
                } catch (t: Throwable) {
                    pumpError = "${t.javaClass.simpleName}: ${t.message}"
                    System.err.println("uipreview pump error: $pumpError")
                }
                try {
                    Thread.sleep(pollMs)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "uipreview-pump")
        t.isDaemon = true
        t.start()
        return t
    }

    /** 最近一次泵循环异常（诊断面；null = 没有异常）。 */
    @Volatile
    var pumpError: String? = null
        private set

    @Volatile
    private var stopped = false

    /** 停泵并关会话（关闭输入队列，阻塞中的 VM 线程按 `InputSinkClosedException` 收敛）。 */
    fun close() {
        stopped = true
        assembly.close()
    }

    companion object {
        /**
         * 度量链的替代族：语料自带字体（`font/Saitamaar.ttf`）的随包子集家族名，
         * 与字形光栅的 fallback 同源 —— 墨迹家族 = advance 家族的硬约束。
         */
        const val SUBSTITUTE_FONT_FAMILY = ScreenAssembly.DEFAULT_SUBSTITUTE_FONT_FAMILY

        /** 字形缓存条目上限。 */
        const val DEFAULT_GLYPH_CACHE_ENTRIES = ScreenAssembly.DEFAULT_GLYPH_CACHE_ENTRIES

        /** serve 的墙钟预算缺省（毫秒）。误杀长装载时用 `--wall-ms 0` 关闭。 */
        const val DEFAULT_WALL_MS = ScreenAssembly.DEFAULT_WALL_MS

        /** 字号反推（= [ScreenLayout.fixedColumns] 的同式委托）。 */
        fun deriveFont(screenW: Int, columns: Int, densityDpi: Int = ScreenLayout.DENSITY_BASE_DPI): Int =
            ScreenLayout.fixedColumns(screenW, densityDpi, columns).fontPixelSize

        /**
         * 命中层的 div 条目 → `/state` 的 divButtons 快照（**纯函数**：不碰渲染器状态，便于单测）。
         * 几何**原样搬** [ButtonLayer.DivHit] 的 Float 像素，不取整也不折算。
         */
        internal fun buildUiDivButtons(targets: List<ButtonLayer.DivHit>): List<UiDivButton> {
            if (targets.isEmpty()) {
                return emptyList()
            }
            val out = ArrayList<UiDivButton>(targets.size)
            for (hit in targets) {
                out.add(
                    UiDivButton(
                        blockIndex = hit.blockIndex,
                        childRow = hit.childRow,
                        depth = hit.depth,
                        colStart = hit.colStart,
                        colEnd = hit.colEnd,
                        xPx = hit.xPx,
                        yPx = hit.yPx,
                        widthPx = hit.widthPx,
                        heightPx = hit.heightPx,
                        value = hit.value,
                        label = hit.label,
                    ),
                )
            }
            return out
        }
    }
}

/**
 * `Raster`（`0xAARRGGBB` 行主序 IntArray）→ PNG 字节。
 * `BufferedImage.setRGB` 的 int 数组语义就是 ARGB 打包，与 `Raster.pixels` 同构，零转换。
 */
internal fun encodePng(raster: Raster): ByteArray {
    val img = BufferedImage(raster.width, raster.height, BufferedImage.TYPE_INT_ARGB)
    img.setRGB(0, 0, raster.width, raster.height, raster.pixels, 0, raster.width)
    val out = ByteArrayOutputStream()
    ImageIO.write(img, "png", out)
    return out.toByteArray()
}

/** VM 循环的终局分类（语义权威 = [com.kotera.port.render.jvm.TerminalKind]）。 */
typealias TerminalKind = com.kotera.port.render.jvm.TerminalKind

/** VM 循环终局（语义权威 = [com.kotera.port.render.jvm.Terminal]）。 */
typealias Terminal = com.kotera.port.render.jvm.Terminal

/**
 * VM 循环（预览侧薄委托）：把 [renderer] 的回调面接成
 * [com.kotera.port.render.jvm.SessionHooks]，终局判据与失败串全部在 render-jvm 的
 * runSessionLoop —— 三个宿主（Android / 预览 / 桌面）共用一份，
 * 不再各写一套「哪些 outcome 算终局」。
 *
 * 只能在 VM 线程调一次；[renderer] 可为 null（纯会话装置，无渲染面）。
 */
fun runSessionLoop(session: GameSession, renderer: PreviewRenderer?): Terminal =
    com.kotera.port.render.jvm.runSessionLoop(
        session,
        com.kotera.port.render.jvm.SessionHooks(
            progress = { renderer?.progress() },
            failure = { renderer?.noteFailure(it) },
            quit = { renderer?.noteQuit() },
        ),
    )
