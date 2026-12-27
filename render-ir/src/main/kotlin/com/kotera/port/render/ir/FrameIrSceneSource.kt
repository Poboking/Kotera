package com.kotera.port.render.ir

import com.kotera.port.render.GlyphKey
import com.kotera.port.render.HitTarget
import com.kotera.port.render.adapter.DivOverlayFrame
import com.kotera.port.render.displaylist.DrawCmd
import com.kotera.port.render.glyph.CellMetrics
import com.kotera.port.render.glyph.GlyphEntry
import com.kotera.port.render.view.ConsoleFrame
import com.kotera.port.render.view.ConsoleScreen
import com.kotera.port.render.view.GraphicsLayer
import com.kotera.port.render.view.RowLayout
import com.kotera.port.render.view.ScreenComposer
import com.kotera.port.render.view.ScreenScene

/**
 * 画布像素几何与行顶换算：装配体里唯一一份，避免把「宽/高/行顶」散成三个构造参数。
 */
data class FrameSceneLayout(
    val widthPx: Int,
    val heightPx: Int,
    val rowTopPx: (row: Int, rowCount: Int) -> Int,
)

/** 脚本字号与按钮形变（几何只认像素；这两个值来自宿主设置）。 */
data class SceneTextStyle(
    val fontPixelSize: Int = DEFAULT_FONT_PX,
    val shapeShiftPx: Int = 0,
) {
    private companion object {
        const val DEFAULT_FONT_PX = 18
    }
}

/**
 * 场景来源（立绘 / CBG / 背景层 / div / 图片解析）打包；避免装配口参数爆炸。
 * 缺省全空 = 旧行为（只有字形/色块）。
 */
class FrameSceneProviders(
    val scene: () -> ScreenScene = { ScreenScene() },
    val background: () -> List<GraphicsLayer.BgPlacement> = { emptyList() },
    val div: () -> DivOverlayFrame = { DivOverlayFrame.EMPTY },
    val imageLayers: () -> List<GraphicsLayer.ImageLayerSnapshot> = { emptyList() },
    val images: FrameSceneImageResolver? = null,
    val style: SceneTextStyle = SceneTextStyle(),
    /** 内联 `<img>` 几何缝（S4 §2 P4-5 5a）；null = 老行为，内联图由平台壳层自行补表。 */
    val inline: FrameSceneInline? = null,
    /**
     * 焦点通道（S4 §10.5）：命中链给出的**绘制口径**焦点按钮
     * （`ConsoleScreen.focusedTarget(pointing)` 的产物，与旧 Java2D 路径交给
     * `ScreenComposer.glyphFore` 的是同一个值）。
     *
     * 为什么是「取函数」而不是一个值：焦点随指针逐帧变，装配器构造一次、逐帧复用，
     * 每帧现取才不会把首帧的焦点冻住。缺省 `{ null }` = 老行为（无焦点换色）。
     */
    val focusedButton: () -> HitTarget? = { null },
    /** 平台层覆盖文本缝：每帧现取追加到文本层（桌面输入行回显用；null = 无覆盖文本）。 */
    val overlayText: () -> List<SceneText> = { emptyList() },
)

/** 纯文本/纯色块场景的默认取图口：没有图片输入（测试与纯命令帧用）。 */
private object NoImageResolver : FrameSceneImageResolver {
    override fun image(resource: String, upload: Boolean): FrameImage? = null
}

/**
 * 把一帧已经画过的控制台屏（[ConsoleFrame] + [ConsoleScreen]）装配成 FrameIR 字节。
 * 缺省 [dirty] 关闭时产出 v4（与旧路径逐字节一致）；传入 `FrameIrDirtyConfig(enabled = true)`
 * 才产出带脏矩形的 v5 帧（保守策略见 [FrameIrDirtyConfig]）。
 *
 * 这是桌面与 Android 共用的**装配口**：命令流来自渲染层（`DisplayList.renderInto`），
 * 几何换算沿用同一套 `CellMetrics` / `rowTopPx`，文本只发字形序列（v4 text run），
 * 不发位图 —— 光栅化归 Rust `cosmic-text` 独占。
 *
 * **状态**：调用方保证 [frame] 刚刚以整屏路径画完（`ConsoleFrame.invalidate()` 后的第一帧）；
 * 本类只读命令快照，不重绘、不查图集。
 */
class FrameIrSceneSource(
    private val frame: ConsoleFrame,
    private val screen: ConsoleScreen,
    private val metrics: CellMetrics,
    private val layout: FrameSceneLayout,
    private val entryOf: (GlyphKey, Int) -> GlyphEntry? = { _, _ -> null },
    private val providers: FrameSceneProviders = FrameSceneProviders(),
    dirty: FrameIrDirtyConfig = FrameIrDirtyConfig.DISABLED,
) {
    private val commands = ArrayList<DrawCmd>(COMMAND_CAPACITY)
    private val encoder: FrameIrEncoder
    private val assembler: FrameIrSceneAssembler = FrameIrSceneAssembler(
        geometry = FrameSceneGeometry(
            widthPx = layout.widthPx,
            heightPx = layout.heightPx,
            metrics = metrics,
            scriptFontPixelSize = providers.style.fontPixelSize,
            shapeShiftPx = providers.style.shapeShiftPx,
            area = PixelArea(0f, 0f, layout.widthPx.toFloat(), layout.heightPx.toFloat()),
        ),
        images = providers.images ?: NoImageResolver,
        inline = providers.inline,
        overlayText = providers.overlayText,
    )

    /** 最近一次 [encode] 构造的行表；null 只可能在首次 encode 之前。 */
    private var lastRowPlanBacking: RowLayout.Plan? = null

    /**
     * 最近一帧的行表（文本 run y、div/图形/图层行顶、内联图四边共用这一份）。
     * 供组长在 `ScreenAssembly` 接线命中纵门与 `buttonCenterOf`：命中与绘制必须吃同一份 plan。
     */
    val lastRowPlan: RowLayout.Plan? get() = lastRowPlanBacking

    init {
        encoder = FrameIrEncoder(
            widthPx = layout.widthPx,
            heightPx = layout.heightPx,
            metrics = metrics,
            rowTopPx = { row ->
                lastRowPlanBacking?.topOf(row)?.toInt() ?: layout.rowTopPx(row, screen.visibleRows().size)
            },
            entryOf = entryOf,
            dirty = dirty,
        )
    }

    /** 当前屏幕尺寸（像素）。 */
    val surfaceWidthPx: Int get() = layout.widthPx
    val surfaceHeightPx: Int get() = layout.heightPx

    /**
     * 产出本帧 FrameIR 字节（缺省 v4；脏生产开关打开时为 v5）。
     *
     * @param generation 单调帧号（泵的 generation fail-closed 用）
     */
    fun encode(generation: Long): ByteArray {
        frame.copyLastCommandsInto(commands)
        // 焦点换色发生在**装配层**（v4 文本 run 自带颜色，编码器不回查命中表）：
        // 与旧 Java2D 路径 `ScreenComposer.glyphFore` 共用同一条规则。
        applyFocusedFore(commands, providers.focusedButton())
        // 一帧只构造一份行表：ConsoleFrame.draw 已按同一组参数算出并挂到 frame.lastRowPlan，
        // 这里直接复用（唯一构建点），文本 run、div 块、图形段、图层与内联图四边全部吃这一份。
        // 只有调用方没走 ConsoleFrame.draw 的纯编码测试（lastRowPlan=null）才临时补一份。
        val plan = frame.lastRowPlan ?: RowLayout.plan(
            cmds = commands,
            windowRows = screen.visibleRows().size,
            contentTop = 0f,
            contentBottom = layout.heightPx.toFloat(),
            lineHeightPx = metrics.lineHeight.toFloat(),
            minArtRowHeightPx = RowLayout.MIN_ART_ROW_HEIGHT_PX,
        )
        lastRowPlanBacking = plan
        val scene = providers.scene()
        val background = providers.background()
        val div = providers.div()
        val imageLayers = providers.imageLayers()
        val frameImages = assembler.build(
            FrameSceneRequest(
                scene = scene,
                background = background,
                div = div,
                imageLayers = imageLayers,
                commands = commands,
                screen = screen,
            ),
            layout = plan,
        )
        // CAP-53：仅当正文背后是「已知不透明纯底色」——
        // 无背景图、无 CBG/立绘、无 div 覆盖块、无图片层（这些都可能覆盖/垫在文字下面，
        // 半透明或非纯色底会破坏 LCD 三通道混合前提 ⇒ 强制灰度 AA）。
        val plainBackground = background.isEmpty() &&
            scene.cbgLayers.isEmpty() &&
            scene.sprites.isEmpty() &&
            div.behind.isEmpty() &&
            div.front.isEmpty() &&
            imageLayers.isEmpty()
        return encoder.encode(
            commands = commands,
            generation = generation,
            backgroundColor = screen.backgroundArgb or OPAQUE_ALPHA,
            images = frameImages,
            shapeShiftPx = providers.style.shapeShiftPx,
            // CAP-11：行顶走当帧行表快照（Float，不截断），编码器不再回查可变状态。
            rowTops = plan.tops,
            lcdPlainBackground = plainBackground,
        )
    }


    private companion object {
        const val OPAQUE_ALPHA: Int = 0xFF000000.toInt()
        const val COMMAND_CAPACITY: Int = 512
    }
}

/**
 * 焦点换色：把**被指着按钮覆盖的正文段**字色换成 `cmd.focusFore`（S4 §10.5）。
 *
 * 规则唯一来源 = [ScreenComposer.focusForeRgb]（旧 Java2D 路径 `glyphFore` 同一条）：
 * 「行相等 + 列区间半开相交 + `kind == BUTTON`」。这里只做「换一份命令表」，
 * 不碰几何、不碰 z 序，也不改命中表 —— 命中层的知识留在命中层。
 *
 * 为什么必须在装配层：v4 文本 run 只带字符串与颜色（`SceneText.colorArgb`），
 * 编码器按「画什么色」落笔、**不回查命中表**；焦点色属于视图侧决策
 * （`FrameIrImage.kt` 的 `SceneText` 条）。
 *
 * @param commands 本帧命令表（就地改写：命中段换成 `copy(fore = focusFore)`）
 * @param focusedButton 绘制口径的焦点按钮；null = 无焦点（表原样返回）
 * @return 换过色的段数（诊断/测试读数，正常是 0 或 1）
 */
fun applyFocusedFore(commands: MutableList<DrawCmd>, focusedButton: HitTarget?): Int {
    if (focusedButton == null) return 0
    var changed = 0
    for (i in commands.indices) {
        val cmd = commands[i]
        val fore = ScreenComposer.focusForeRgb(cmd, focusedButton)
        if (fore != cmd.fore) {
            commands[i] = cmd.copy(fore = fore)
            changed++
        }
    }
    return changed
}
