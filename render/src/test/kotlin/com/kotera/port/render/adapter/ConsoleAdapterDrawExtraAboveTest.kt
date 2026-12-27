package com.kotera.port.render.adapter

import com.kotera.port.render.DisplayRow
import com.kotera.port.render.RunKind
import com.kotera.port.render.TextRun
import com.kotera.port.render.displaylist.InlineGraphic
import com.kotera.port.render.scroll.LogBuffer
import com.kotera.port.render.scroll.Viewport
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * [ConsoleAdapter.drawExtraAbove] 的行为锁死（eratk 标题页背景图的根修）。
 *
 * 判据是「锚行在窗口外时，图形身体有没有溢进可视区」：
 * `yOffsetPx + heightPx > (hitTop - r) × lineHeightPx`（`r` = 锚行的保留区下标）。
 * 缺省口径（没有图形 / 图形够不着 / 行高未接线）恒为官方 [ConsoleAdapter.DRAW_EXTRA_ABOVE] = 1。
 *
 * 缺省尺：窗口 5 行、行高 43px（真机 41/43 档）。`hitTop = size - 5`（贴底、窗口未夹到 0）。
 */
class ConsoleAdapterDrawExtraAboveTest {

    private val lineH = 43

    private fun textRow() = DisplayRow(
        runs = listOf(TextRun("A", 0xFFFFFF, null, 0, "")),
        cells = 1,
        isLogicalLine = true,
        isLineEnd = true,
    )

    private fun imageRow(heightPx: Int, yOffsetPx: Int = 0) = DisplayRow(
        runs = listOf(
            TextRun(
                "", 0xFFFFFF, null, 0, "", kind = RunKind.IMAGE,
                graphic = InlineGraphic.Image("bg", 100, heightPx, yOffsetPx, 5),
            ),
        ),
        cells = 5,
        isLogicalLine = true,
        isLineEnd = true,
    )

    /** 日志：`before` 条文字行 → 一条图行（锚行下标 `before`）→ `after` 条文字行。 */
    private fun logWithImage(before: Int, after: Int, heightPx: Int, yOffsetPx: Int = 0): LogBuffer {
        val log = LogBuffer(160)
        repeat(before) { log.append(textRow()) }
        log.append(imageRow(heightPx, yOffsetPx))
        repeat(after) { log.append(textRow()) }
        return log
    }

    /** 全部是文字行的长日志：窗口贴着尾巴，绘制窗口不需要上扩。 */
    @Test
    fun `没有图形就保持官方口径的一排`() {
        val log = LogBuffer(64)
        repeat(12) { log.append(textRow()) }
        val vp = Viewport(heightLines = 5)
        vp.sync(log)
        assertEquals(1, ConsoleAdapter.drawExtraAbove(vp, log, lineH))
        assertEquals(
            ConsoleAdapter.DRAW_EXTRA_ABOVE,
            ConsoleAdapter.rowsForDraw(vp, log).size - ConsoleAdapter.rowsForHit(vp, log).size,
            "取行宽度与上扩行数同一口径",
        )
    }

    /**
     * 锚行在窗口上方 3 排、图高 1722px：`3 × 43 = 129 < 1722` ⇒ 图体溢进可视区，
     * 绘制窗口上扩到那一排。日志 12 行 ⇒ `hitTop = 7`，锚行 = 4（`7 - 4 = 3`）。
     */
    @Test
    fun `窗口上方的超高图把绘制窗口上扩到锚行`() {
        val log = logWithImage(before = 4, after = 7, heightPx = 1722)
        val vp = Viewport(heightLines = 5)
        vp.sync(log)

        val hitTop = ConsoleAdapter.topRowForHit(vp)
        assertEquals(7, hitTop, "12 行日志的命中窗口是第 7..11 行")
        val extra = ConsoleAdapter.drawExtraAbove(vp, log, lineH)
        assertEquals(3, extra, "上扩到锚行那一排（距可见顶行 3 排）")

        val rows = ConsoleAdapter.rowsForDraw(vp, log, extra)
        assertEquals(5 + 3, rows.size, "取行 = 可见 5 行 + 上扩 3 排")
        assertEquals(4, ConsoleAdapter.topRowForDraw(vp, extraAbove = extra), "绘制窗口顶行就是锚行")
        assertEquals(
            ConsoleAdapter.rowsForHit(vp, log),
            rows.drop(3),
            "上扩后两支窗口的可见行逐行相同",
        )
    }

    /** 图高只有 100px 且锚在窗口上方 3 排：`129 >= 100` ⇒ 身体够不着可视区，不上扩。 */
    @Test
    fun `够不着可视区的图不上扩`() {
        val log = logWithImage(before = 4, after = 7, heightPx = 100)
        val vp = Viewport(heightLines = 5)
        vp.sync(log)
        assertEquals(1, ConsoleAdapter.drawExtraAbove(vp, log, lineH))
    }

    /** 负 `ypos` 只是把图往上摆：`yOffset + height` 才是身体下沿，不能只看 `heightPx`。 */
    @Test
    fun `负 ypos 的身子下沿按 ypos 加图高算`() {
        // 锚行距可见顶行 4 排 = 172px
        val shallow = logWithImage(before = 3, after = 8, heightPx = 200, yOffsetPx = -120)
        val vp = Viewport(heightLines = 5)
        vp.sync(shallow)
        assertEquals(1, ConsoleAdapter.drawExtraAbove(vp, shallow, lineH), "下沿 80 < 172，够不着")

        val deep = logWithImage(before = 3, after = 8, heightPx = 400, yOffsetPx = -120)
        val vp2 = Viewport(heightLines = 5)
        vp2.sync(deep)
        assertEquals(4, ConsoleAdapter.drawExtraAbove(vp2, deep, lineH), "下沿 280 > 172 ⇒ 上扩 4 排")
    }

    /**
     * 上界就是扫描上界：锚行距可见顶行 64 排时还能收回来（63..64 的边界逐值），
     * 65 排及更远不再上扩（原版就是「锚行不在窗口里 ⇒ 不画」，这里只补最近 64 排）。
     */
    @Test
    fun `上扩行数封顶在 MAX_DRAW_EXTRA_ABOVE`() {
        // size 69 ⇒ hitTop = 64，锚行 0 ⇒ 距离 64
        val atCap = logWithImage(before = 0, after = 68, heightPx = 10_000)
        val vp = Viewport(heightLines = 5)
        vp.sync(atCap)
        assertEquals(
            ConsoleAdapter.MAX_DRAW_EXTRA_ABOVE,
            ConsoleAdapter.drawExtraAbove(vp, atCap, lineH),
        )

        // size 70 ⇒ hitTop = 65，锚行 0 ⇒ 距离 65，超出上界 ⇒ 不上扩
        val beyond = logWithImage(before = 0, after = 69, heightPx = 10_000)
        val vp2 = Viewport(heightLines = 5)
        vp2.sync(beyond)
        assertEquals(1, ConsoleAdapter.drawExtraAbove(vp2, beyond, lineH))
    }

    /** 行高没接线（0，纯 JVM 单测的缺省态）⇒ 保持官方口径 1，不猜像素。 */
    @Test
    fun `行高未接线时不上扩`() {
        val log = logWithImage(before = 4, after = 7, heightPx = 1722)
        val vp = Viewport(heightLines = 5)
        vp.sync(log)
        assertEquals(1, ConsoleAdapter.drawExtraAbove(vp, log, 0))
    }
}