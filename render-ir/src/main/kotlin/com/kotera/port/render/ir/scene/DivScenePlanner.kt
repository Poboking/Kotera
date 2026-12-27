package com.kotera.port.render.ir.scene

import com.kotera.port.render.GlyphKey
import com.kotera.port.render.adapter.DivOverlayPlanner
import com.kotera.port.render.button.ButtonLayer
import com.kotera.port.render.displaylist.DrawCmd
import com.kotera.port.render.displaylist.InlineGraphic
import com.kotera.port.render.ir.Clip
import com.kotera.port.render.ir.FloatRect
import com.kotera.port.render.view.RunChrome

/**
 * 一颗 div 覆盖块的**几何规划**：把 [DivOverlayPlanner.Block] 摊成一串按画笔序排列的原子项。
 *
 * ## 为什么单独一层
 *
 * div 有两条消费路径：Canvas oracle（`CanvasConsoleView.drawDivBlock` 直接落笔）与 wgpu 场景
 * （[com.kotera.port.render.ir.FrameIrEncoder] 只认实例）。两条路径的**几何必须同源**，否则
 * 「wgpu 与 Canvas 同像素」无从谈起。本类就是那份唯一权威：纯 JVM、不碰 `android.graphics`、
 * 不查位图 —— 颜色、圆角、裁剪盒、落点全在这里算定，视图侧只做两件本层做不了的事：
 * **取帧**（位图句柄）与**落笔**。
 *
 * 顺序即画笔序（[Planned.items] 逐项递增 z）：底色 → 四边框条带 → 每个子行的
 * 「底色 → 按下叠色 → 文本 / 图形」。编码侧 v2 不按 z 重排，所以这里的顺序就是上屏顺序。
 */
object DivScenePlanner {

    /** 一块的几何环境（内容区原点 + 格度量；三个度量与 oracle 同源）。 */
    class Geometry(
        val contentLeft: Float,
        val contentTop: Float,
        val halfCellPx: Float,
        val lineHeightPx: Float,
        val shapeShiftPx: Int,
    )

    /** 本帧命中层的焦点/按下条目（`ConsoleScreen.focusedDiv()` / `pressedDiv()`）。 */
    class Focus(
        val focused: ButtonLayer.DivFocus?,
        val pressed: ButtonLayer.DivFocus?,
    )

    /** 一个项的落点与高亮位（`Picture` 与视图侧的取帧粘合共用）。 */
    class Place(val left: Float, val top: Float, val highlighted: Boolean)

    /** 规划产出的一项。`z` 只服务 v1 帧的渲染侧排序；v2 帧按列表顺序。 */
    sealed interface Item {
        val z: Short
    }

    /**
     * 一块纯色（底色 / 边框条带 / 子行底色 / 按下叠色 / `<shape>` 色块）。
     *
     * @property radiusPx 四角半径（LT/RT/RB/LB，像素）；null = 直角
     * @property gradientArgb 横向渐变停点；null = 纯色（与圆角互斥，见
     *   [com.kotera.port.render.ir.FrameIr.QUAD_FLAG_ROUNDED]）
     * @property clip 内容盒裁剪（块外观不带裁剪）
     */
    class Solid(
        val dst: FloatRect,
        val colorArgb: Int,
        val radiusPx: FloatArray?,
        val gradientArgb: IntArray?,
        val clip: Clip,
        override val z: Short,
    ) : Item

    /** 一段文本（子行 run 或 altText 回落）：字形、落点、颜色、裁剪都定死。 */
    class Text(
        val glyphs: List<GlyphKey>,
        val originX: Float,
        val rowTop: Float,
        val colorArgb: Int,
        val clip: Clip,
        override val z: Short,
        /** 逐字形前进格数（与旧 Canvas `metricOf().advanceCells` 同源；null = 整段整形）。 */
        val advances: FloatArray? = null,
    ) : Item

    /**
     * 一张内联图（子行 `<img>`）：**只有几何与取图意图**，帧由视图侧解析。
     *
     * 帧解析不出来（或缺 `frameSource`）时视图侧退回 [altItem] —— 与原版
     * `ConsoleImagePart.cs:168` 的 `aSprite != null && IsCreated` 守卫同档。
     *
     * @property cmd 本段命令（回落取前景色与字形族，口径同 `drawImageAltText`）
     */
    class Picture(
        val image: InlineGraphic.Image,
        val cmd: DrawCmd,
        val place: Place,
        val clip: Clip,
        override val z: Short,
    ) : Item

    /** 规划结果：按画笔序的项 + 下一颗块的 z 起点。 */
    class Planned(val items: List<Item>, val nextZ: Int)

    /**
     * 一颗块 → 原子项列表；返回下一颗块可用的 z（本块已连续占位）。
     *
     * 逐条对应 `drawDivBlock`：外观 → 四边框 → 内容盒裁剪内逐子行；细则见 [Painter]。
     */
    fun planBlock(
        block: DivOverlayPlanner.Block,
        blockIndex: Int,
        focus: Focus,
        g: Geometry,
        zStart: Int,
    ): Planned {
        val items = ArrayList<Item>(INITIAL_ITEMS)
        return Painter(g, focus, blockIndex, items).plan(block, zStart)
    }

    /** 缺帧回落项：把 altText 拆成字形（同段族、同段前景色），落点退掉 `ShapePositionShift`。 */
    fun altItem(picture: Picture, altText: String, g: Geometry): Text? {
        if (altText.isEmpty()) return null
        val fontName = picture.cmd.glyphs.firstOrNull()?.fontName ?: ALT_FONT_NAME
        val glyphs = ArrayList<GlyphKey>(altText.length)
        var i = 0
        while (i < altText.length) {
            val codePoint = altText.codePointAt(i)
            i += Character.charCount(codePoint)
            glyphs.add(GlyphKey(fontName, 0, codePoint))
        }
        return Text(
            glyphs,
            picture.place.left - g.shapeShiftPx,
            picture.place.top,
            picture.cmd.fore or OPAQUE,
            picture.clip,
            picture.z,
        )
    }

    /** 命中判据：块号 + 子行号相等、格区间相交（左闭右开，同 oracle 的 `divFocusCovers`）。 */
    fun covers(
        focus: ButtonLayer.DivFocus?,
        blockIndex: Int,
        childRow: Int,
        colStart: Int,
        colEnd: Int,
    ): Boolean = focus != null && focus.blockIndex == blockIndex &&
        focus.childRow == childRow && colStart < focus.colEnd && focus.colStart < colEnd

    /** 图形段原点 = 列游标 + `ShapePositionShift`（`MappingColorGeometry` 的同式，随本层下沉）。 */
    private fun graphicOriginLeftPx(
        contentLeftPx: Float,
        colStart: Int,
        halfCellPx: Float,
        shapeShiftPx: Int,
    ): Float = contentLeftPx + colStart * halfCellPx + shapeShiftPx

    /**
     * 逐角半径收敛（LT/RT/RB/LB）；空表/全 0 ⇒ null（直角）。半径压到半短边内
     * （GDI `GraphicsPath` 对超半径同样内切）。
     */
    fun cornerRadii(radiusPx: List<Int>, rect: DivOverlayPlanner.Rect): FloatArray? {
        val limit = minOf(rect.width, rect.height) / HALF_DIVISOR
        fun r(i: Int): Float = radiusPx[i].toFloat().coerceAtMost(limit)
        val rounded = radiusPx.size >= CORNER_COUNT && radiusPx.take(CORNER_COUNT).any { it > 0 }
        return if (rounded) {
            floatArrayOf(r(CORNER_LT), r(CORNER_RT), r(CORNER_RB), r(CORNER_LB))
        } else {
            null
        }
    }

    /** 一块的落笔器：持几何/焦点/块号，逐项追加（避免每个 helper 都背一长串参数）。 */
    private class Painter(
        private val g: Geometry,
        private val focus: Focus,
        private val blockIndex: Int,
        private val items: MutableList<Item>,
    ) {
        private var clip: Clip = Clip.NONE

        fun plan(block: DivOverlayPlanner.Block, zStart: Int): Planned {
            var z = zStart
            val rect = block.borderRectPx
            if (rect.width > 0 && rect.height > 0) {
                z = background(block, rect, z)
                z = borders(block, rect, z)
            }
            val box = block.contentBoxPx
            if (box.width <= 0 || box.height <= 0) return Planned(items, z)
            clip = Clip.rect(
                g.contentLeft + box.x,
                g.contentTop + box.y,
                g.contentLeft + box.x + box.width,
                g.contentTop + box.y + box.height,
            )
            for ((childRow, child) in block.children.withIndex()) {
                // 内容盒底以下不画（原版 SetClip 到内容盒，ConsoleDivPart.cs:195；y 升序可断）
                if (child.yPx >= box.y + box.height) break
                val originX = g.contentLeft + child.xPx + child.alignOffsetCells * g.halfCellPx
                val rowTop = g.contentTop + child.yPx
                for (cmd in child.cmds) z = childCmd(cmd, originX, rowTop, childRow, z)
            }
            return Planned(items, z)
        }

        /** 块底色（null = Transparent，不占项）；圆角走 [cornerRadii]。 */
        private fun background(
            block: DivOverlayPlanner.Block,
            rect: DivOverlayPlanner.Rect,
            z: Int,
        ): Int {
            val argb = block.backgroundArgb ?: return z
            items.add(
                Solid(
                    FloatRect(
                        g.contentLeft + rect.x,
                        g.contentTop + rect.y,
                        rect.width.toFloat(),
                        rect.height.toFloat(),
                    ),
                    argb,
                    cornerRadii(block.radiusPx, rect),
                    null,
                    Clip.NONE,
                    z.toShort(),
                ),
            )
            return z + 1
        }

        /** 四边框条带（宽 0 不画；缺色回落出厂前景色；直角近似见 verify-notes §33）。 */
        private fun borders(
            block: DivOverlayPlanner.Block,
            rect: DivOverlayPlanner.Rect,
            zStart: Int,
        ): Int {
            val widths = block.borderWidthsPx
            if (widths.size < BORDER_EDGES) return zStart
            val colors = block.borderColorArgb
            val left = g.contentLeft + rect.x
            val top = g.contentTop + rect.y
            var z = zStart
            for (edge in 0 until BORDER_EDGES) {
                val w = widths[edge]
                if (w <= 0) continue
                val argb = if (edge < colors.size) colors[edge] else BORDER_FALLBACK_ARGB
                items.add(
                    Solid(strip(edge, rect, left, top, w), argb, null, null, Clip.NONE, z.toShort()),
                )
                z++
            }
            return z
        }

        /** 子行一段命令 → 图形项或「底色 → 按下叠色 → 文字」。 */
        private fun childCmd(cmd: DrawCmd, originX: Float, rowTop: Float, childRow: Int, z: Int): Int {
            val highlighted = covers(focus.focused, blockIndex, childRow, cmd.colStart, cmd.colEnd) ||
                covers(focus.pressed, blockIndex, childRow, cmd.colStart, cmd.colEnd)
            val graphic = cmd.graphic
            val run = Run(cmd, originX, rowTop, highlighted, childRow)
            return if (graphic != null) graphic(cmd, graphic, run, z) else textRun(run, z)
        }

        /** 图形段：原点 = 列游标 + `ShapePositionShift`（`ConsoleImagePart.cs:171`）。 */
        private fun graphic(cmd: DrawCmd, graphic: InlineGraphic, run: Run, z: Int): Int {
            val originLeft = graphicOriginLeftPx(
                run.originX, cmd.colStart, g.halfCellPx, g.shapeShiftPx,
            )
            return when (graphic) {
                is InlineGraphic.Space -> z
                is InlineGraphic.Rect -> rect(cmd, graphic, originLeft, run, z)
                is InlineGraphic.Image -> {
                    items.add(
                        Picture(
                            graphic,
                            cmd,
                            Place(originLeft, run.rowTop, run.highlighted),
                            clip,
                            z.toShort(),
                        ),
                    )
                    z + 1
                }
            }
        }

        /** `<shape>` 色块：高亮换 `focusFore` 且**不画渐变**（`ConsoleRectangleShapePart` 无渐变形态）。 */
        private fun rect(
            cmd: DrawCmd,
            shape: InlineGraphic.Rect,
            originLeft: Float,
            run: Run,
            z: Int,
        ): Int {
            val top = run.rowTop + shape.yOffsetPx
            if (shape.widthPx <= 0 || shape.heightPx <= 0) return z
            val stops = shape.gradientArgb
            val gradient = if (!run.highlighted && stops != null && stops.size >= MIN_GRADIENT_STOPS) {
                stops
            } else {
                null
            }
            val color = if (run.highlighted) cmd.focusFore or OPAQUE else shape.colorArgb
            items.add(
                Solid(
                    FloatRect(originLeft + shape.xOffsetPx, top, shape.widthPx.toFloat(), shape.heightPx.toFloat()),
                    color, null, gradient, clip, z.toShort(),
                ),
            )
            return z + 1
        }

        /** 文本段：底色 → 按下叠色 → 文字（高亮换 `focusFore`）。 */
        private fun textRun(run: Run, zStart: Int): Int {
            val cmd = run.cmd
            val left = run.originX + cmd.colStart * g.halfCellPx
            val right = run.originX + cmd.colEnd * g.halfCellPx
            var z = zStart
            val back = cmd.back
            if (back != null) {
                items.add(
                    Solid(
                        FloatRect(left, run.rowTop, right - left, g.lineHeightPx),
                        back or OPAQUE, null, null, clip, z.toShort(),
                    ),
                )
                z++
            }
            if (covers(focus.pressed, blockIndex, run.childRow, cmd.colStart, cmd.colEnd)) {
                items.add(
                    Solid(
                        FloatRect(left, run.rowTop, right - left, g.lineHeightPx),
                        RunChrome.PRESSED_BACK, null, null, clip, z.toShort(),
                    ),
                )
                z++
            }
            val color = if (run.highlighted) cmd.focusFore else cmd.fore
            // 旧 Canvas 的 drawCmdText 从 `originX + colStart*halfCell` 起逐字落笔。
            val textOriginX = run.originX + cmd.colStart * g.halfCellPx
            items.add(
                Text(
                    cmd.glyphs,
                    textOriginX,
                    run.rowTop,
                    color or OPAQUE,
                    clip,
                    z.toShort(),
                    cmd.glyphAdvancesCells,
                ),
            )
            return z + 1
        }

        /** 一条边框条带的落点（CSS 序 0=top 1=right 2=bottom 3=left）。 */
        private fun strip(edge: Int, rect: DivOverlayPlanner.Rect, left: Float, top: Float, w: Int): FloatRect {
            val r = rect.width.toFloat()
            val b = rect.height.toFloat()
            val ww = w.toFloat()
            return when (edge) {
                EDGE_TOP -> FloatRect(left, top, r, ww)
                EDGE_RIGHT -> FloatRect(left + r - ww, top, ww, b)
                EDGE_BOTTOM -> FloatRect(left, top + b - ww, r, ww)
                else -> FloatRect(left, top, ww, b)
            }
        }
    }

    /** 一段 run 的绘制上下文（落点 + 高亮位 + 子行号；`Painter` 的短参数载体）。 */
    private class Run(
        val cmd: DrawCmd,
        val originX: Float,
        val rowTop: Float,
        val highlighted: Boolean,
        val childRow: Int,
    )

    /** 不透明位（`opaque()` 的等价物）。 */
    private const val OPAQUE = 0xFF000000.toInt()

    /** altText 归一族名用的空串（→ 默认族，同 `InkPainter.ALT_FONT_NAME`）。 */
    private const val ALT_FONT_NAME = ""

    /** 四边框回落 `Config.ForeColor` 出厂值（192,192,192，`DrawBorder :94/:111`）。 */
    private const val BORDER_FALLBACK_ARGB = 0xFFC0C0C0.toInt()

    private const val BORDER_EDGES = 4
    private const val EDGE_TOP = 0
    private const val EDGE_RIGHT = 1
    private const val EDGE_BOTTOM = 2

    private const val CORNER_COUNT = 4
    private const val CORNER_LT = 0
    private const val CORNER_RT = 1
    private const val CORNER_RB = 2
    private const val CORNER_LB = 3

    private const val MIN_GRADIENT_STOPS = 2
    private const val HALF_DIVISOR = 2f
    private const val INITIAL_ITEMS = 8
}
