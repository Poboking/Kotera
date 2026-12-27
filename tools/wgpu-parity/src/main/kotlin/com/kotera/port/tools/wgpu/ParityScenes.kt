package com.kotera.port.tools.wgpu

import com.kotera.port.render.GlyphKey
import com.kotera.port.render.HitTarget
import com.kotera.port.render.RenderLine
import com.kotera.port.render.RunKind
import com.kotera.port.render.TextRun
import com.kotera.port.render.displaylist.DrawCmd
import com.kotera.port.render.jvm.hitPointingAt
import com.kotera.port.render.view.ConsoleScreen
import com.kotera.port.render.view.ScreenComposer

/** 画布底色（与老路径 `SETBGCOLOR` 的深灰同值；两条路共用，颜色进帧头）。 */
internal const val CANVAS_BG: Int = 0xFF101218.toInt()

/** 正文色。 */
private const val FG_BODY: Int = 0xFFE8E8E8.toInt()

/** 纯文字网格场景（REPORT §4.1 的 s1/s2/s3 就是它）。 */
internal class TextGridScene(private val opt: ParityOptions) {
    fun build(): ParityFrame {
        val metrics = opt.metrics
        val commands = ArrayList<DrawCmd>(opt.rows)
        for (row in 0 until opt.rows) {
            val keys = ArrayList<GlyphKey>(opt.cols)
            for (col in 0 until opt.cols) {
                keys += GlyphKey(opt.fontName, 0, TextPool.codePointAt(opt.start + row * opt.cols + col))
            }
            commands += DrawCmd(
                row = row,
                colStart = 0,
                colEnd = opt.cols,
                fore = FG_BODY,
                back = null,
                styleMask = 0,
                kind = com.kotera.port.render.RunKind.TEXT,
                glyphs = keys,
            )
        }
        return ParityFrame(
            widthPx = opt.widthPx,
            heightPx = opt.heightPx,
            backgroundArgb = CANVAS_BG,
            commands = commands,
            rowTopPx = { row -> opt.rowTop(row) },
        )
    }
}

/**
 * 按钮场景：**生产链路**产出的控制台一屏（`ConsoleScreen.submitSnapshot` → `DisplayList.render`）。
 *
 * 为什么不用手搓 `DrawCmd`：按钮行与正文行的差别全在**核心/适配层**（`TextRun.buttonValue`
 * 命中间隔、逐段字色、折行与列坐标），手搓就只是「多色文本」，测不到生产语义。
 *
 * 焦点/悬停（S4 §10.5）：`--focus <按钮值>` 选「指针停在哪个按钮上」，本场景按**生产的**
 * 命中链反查它的落点（逐格取像素中心 → `hitPointingAt` → `focusedTarget`），与桌面泵喂给
 * `FrameIrSceneSource.providers.focusedButton` 的是同一个值。字色由
 * `ScreenComposer.focusForeRgb` 在两路各自取一次（参考路 / 编码路），因此对拍判的是
 * 「焦点色有没有原样落到 wgpu 上」，不是两套实现互相比对。
 *
 * 为什么按值而不是按行号：绘制窗口比提交行数可能多一排溢出行（`DRAW_EXTRA_ABOVE`），
 * 硬编码行号会在窗口偏移时指到空行 —— 而这个夹具正是用来抓「指针 → 焦点」那条链的。
 *
 * 桌面**没有独立按下带**（`PressBand` 是 Android 触摸链的状态）：按下时指针就在按钮上，
 * 高亮与悬停同一个 `focusedButton`（旧路径 `ConsoleFrame.previousFocus` 同口径）。
 */
internal class ButtonScene(private val opt: ParityOptions) {

    fun build(): ParityFrame {
        val metrics = opt.metrics
        val screen = ConsoleScreen(clientWidth = opt.cols, maxLog = MAX_LOG, heightLines = opt.rows)
        screen.submitSnapshot(scriptLines())
        val rowCount = screen.visibleRows().size
        val composer = ScreenComposer(
            clientWidthCells = opt.cols,
            heightLines = opt.rows,
            metrics = metrics,
            canvasHeightPx = opt.rows * metrics.lineHeight,
        )
        return ParityFrame(
            widthPx = composer.canvasWidthPx,
            heightPx = composer.canvasHeightPx,
            backgroundArgb = CANVAS_BG,
            commands = screen.list.render(),
            rowTopPx = { row -> composer.rowTopPx(row, rowCount) },
            focusedButton = opt.focus?.let { value -> focusedAt(screen, composer.canvasHeightPx, value) },
        )
    }

    /**
     * 按钮值 → 生产命中链算出的焦点按钮：「指针停在该按钮某一格的中心」。
     *
     * 扫描面 = **整块画布**（画布行 × 列，一屏几百次命中查询，夹具里可忽略），每次都用生产换算
     * `hitPointingAt`（`render-jvm` 唯一一份）把像素折成命中口径、再 `focusedTarget`
     * 折回绘制口径；值匹配即为焦点。
     *
     * 为什么按画布扫而不是按提交行扫：空行（`runs` 为空的 `RenderLine`）不会产出显示行，
     * 行窗因此**贴底**缩到内容行数；按提交行号算像素会整体偏掉（场景就见过「指到空行」）。
     * null = 画布上找不到该值按钮（参数写错时宁可无焦点，也不要伪造 `HitTarget`）。
     */
    private fun focusedAt(screen: ConsoleScreen, canvasHeightPx: Int, value: String): HitTarget? {
        val metrics = opt.metrics
        val canvasRows = canvasHeightPx / metrics.lineHeight
        return (0 until canvasRows).asSequence()
            .flatMap { row -> (0 until opt.cols).asSequence().map { col -> col to row } }
            .mapNotNull { (col, row) -> focusAtCell(screen, canvasHeightPx, col, row) }
            .firstOrNull { it.value.toString() == value }
    }

    /** 一格的中心像素 → 生产命中链的焦点按钮；格子不在任何按钮上 = null。 */
    private fun focusAtCell(
        screen: ConsoleScreen,
        canvasHeightPx: Int,
        col: Int,
        row: Int,
    ): HitTarget? {
        val metrics = opt.metrics
        val y = row * metrics.lineHeight + metrics.lineHeight / 2
        val x = metrics.cellsToPixels(col) + (metrics.cellPixelWidth / 2f).toInt().coerceAtLeast(1)
        val pointing = screen.hitPointingAt(x, y, metrics, canvasHeightPx)
        return screen.focusedTarget(pointing)
    }

    /** 一屏 23 行：抬头 / 地文 / 四个按钮 / 双按钮同行，其余补空行（贴底排版要满屏）。 */
    private fun scriptLines(): List<RenderLine> {
        val lines = ArrayList<RenderLine>(opt.rows)
        lines += text("【自室】", FG_BODY)
        lines += text("あなたは自室にいる。", FG_BODY)
        lines += text("何をしますか？", FG_BODY)
        lines += empty()
        val buttons = listOf("[0] 話しかける", "[1] 一緒に寝る", "[2] 何もしない", "[3] 調べる")
        buttons.forEachIndexed { i, label -> lines += button(label, i) }
        lines += empty()
        lines += RenderLine(
            runs = listOf(
                run("[4] 持ち物", BUTTON_FORE, kind = RunKind.BUTTON, buttonValue = 4),
                TextRun("   ", FG_BODY, null, NO_STYLE, opt.fontName),
                run("[5] ステータス", BUTTON_FORE, kind = RunKind.BUTTON, buttonValue = 5),
            ),
            isLogicalLine = true,
            isLineEnd = true,
        )
        while (lines.size < opt.rows) lines += empty()
        return lines
    }

    private fun text(s: String, fore: Int): RenderLine = RenderLine(
        runs = listOf(TextRun(s, fore, null, NO_STYLE, opt.fontName)),
        isLogicalLine = true,
        isLineEnd = true,
    )

    private fun button(label: String, value: Int): RenderLine = RenderLine(
        runs = listOf(run(label, BUTTON_FORE, kind = RunKind.BUTTON, buttonValue = value)),
        isLogicalLine = true,
        isLineEnd = true,
    )

    /**
     * 按钮段：`kind = BUTTON` 是**命中表的唯一入口**（`ButtonLayer.attach` 只收按钮段）——
     * 只给 `buttonValue` 而不给 kind 是一个字都不会命中，焦点场景会因此静默空手。
     */
    private fun run(label: String, fore: Int, kind: RunKind, buttonValue: Any): TextRun =
        TextRun(label, fore, null, NO_STYLE, opt.fontName, kind = kind, buttonValue = buttonValue)

    private fun empty(): RenderLine = RenderLine(emptyList(), isLogicalLine = true, isLineEnd = true)

    private companion object {
        const val MAX_LOG = 200
        const val NO_STYLE = 0

        /** 按钮字色：取一个与正文/底色都可辨的值，逐通道对拍才抓得到「按钮段被当正文画」。 */
        const val BUTTON_FORE = 0xFF9CDCFE.toInt()
    }
}

/** 与 Rust demo 同一批码位池（ASCII + 平假名 + 常用汉字），保证两端覆盖可比。 */
internal object TextPool {
    private const val HIRAGANA_START = 0x3042
    private const val HIRAGANA_END = 0x3096
    private const val KANJI_FIRST_START = 0x4E00
    private const val KANJI_FIRST_END = 0x4E80
    private const val ASCII_START = 0x0020
    private const val ASCII_END = 0x007E
    private const val NIPPON_START = 0x65E5
    private const val NIPPON_END = 0x672C
    private const val KUGIRI = 0x3002

    private val flat: IntArray = run {
        val out = ArrayList<Int>()
        for (r in listOf(
            HIRAGANA_START..HIRAGANA_END,
            KANJI_FIRST_START..KANJI_FIRST_END,
            ASCII_START..ASCII_END,
            NIPPON_START..NIPPON_END,
            KUGIRI..KUGIRI,
        )) {
            for (c in r) out.add(c)
        }
        out.toIntArray()
    }

    fun codePointAt(i: Int): Int = flat[i % flat.size]
}
