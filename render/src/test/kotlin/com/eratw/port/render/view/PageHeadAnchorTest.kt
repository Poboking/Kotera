package com.eratw.port.render.view

import com.eratw.port.core.host.LineBufferConsoleSink
import com.eratw.port.render.adapter.ConsoleFeed
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 整页一次落尾时从**页首**看起（2026-11-28 真机反馈：打开背包一片黑）。
 *
 * ## 现场
 *
 * 道具菜单 `ERB/fromEN/QOL/QoL_COM490_ITEMMENU.ERB:2-139` 是整页重印的排版：页头 2 行 +
 * `DRAWLINE` → 列表区被 `CALL EQUATE_LINE, LOCAL:7 + nPageSize` 恒定垫到 40 行（`:6`、`:77`）
 * → 翻页行、7 个筛选项、若干可选按钮（`:79-108`），约 53 行一次落尾。PC 窗口 54 行恰好
 * 一屏装完，手机 28~34 行装不下 ⇒ 贴底跟随只取到页尾那一堆空垫行与指令区，
 * 道具行全在窗口上方（玩家：物品存在但看不见；换成「查看」条目多到占满垫行区就又看得见）。
 *
 * ## 这一路走的正是生产三件套
 *
 * 真 [LineBufferConsoleSink]（`:core-vm` 的生产 sink）→ [ConsoleFeed]（发布口）→
 * [ConsoleScreen] → `Viewport`，每拍收在让出边界上（一拍只发布一帧），与真机同形态。
 *
 * ## 钉子（六条）
 *
 * 整页落尾且提交前贴底 ⇒ 窗口顶行 = 这一页的第一行；增量不足一屏仍贴底跟随；
 * 上翻中的读者不被拽回（2026-10-29 纪律）；换页（按键先回尾 + `CLEARLINE` + 重印）按新页页首重锚；
 * **首帧**（装载既有历史 / 换屏）照旧贴底 —— 锚到页首会把玩家丢回日志最老一行；
 * 页恰好一屏时与贴底逐行等价（偏移两头都夹到 0，无观感跳变）。
 */
class PageHeadAnchorTest {

    private val clientWidth = 20
    private val heightLines = 28

    /** 页头 2 行（`QoL_COM490_ITEMMENU.ERB:16-20`）。 */
    private val headRows = 2

    /** 列表区被 `EQUATE_LINE` 垫到的固定高度（`:6` 的 `nPageSize = 40`，取 42 带两条分隔线）。 */
    private val pageBodyRows = 42

    /** 页尾：翻页行 + 筛选项 + `[9001]/[9000]/[9998]/[9999]`（`:79-108`）。 */
    private val commandRows = 35

    private fun feed(): ConsoleFeed = ConsoleFeed(
        LineBufferConsoleSink(clientWidth = clientWidth, maxLines = 400),
        ConsoleScreen(clientWidth = clientWidth, maxLog = 400, heightLines = heightLines),
    )

    /** 印一页道具菜单（`tag` 区分换页前后的内容），收在让出边界上。 */
    private fun printPage(feed: ConsoleFeed, tag: String) {
        val sink = feed.sink
        repeat(headRows) { i -> sink.printLine("页头$tag$i") }
        repeat(pageBodyRows) { i -> sink.printLine("道具$tag${i.toString().padStart(2, '0')}") }
        repeat(commandRows) { i -> sink.printLine("指令$tag$i") }
    }

    private fun frame(feed: ConsoleFeed, block: () -> Unit) {
        block()
        feed.sink.publishFrame()
        feed.pump()
    }

    /** 屏上真正画出来的行：绘制口径多要的那一排被画布裁掉（顶行夹到 0 时两支相同、不裁）。 */
    private fun visibleText(feed: ConsoleFeed): List<String> {
        val screen = feed.screen
        val clipped = screen.visibleRows().size - screen.hitRows().size
        return screen.snapshotText().drop(clipped)
    }

    @Test
    fun `整页落尾时首屏从页头看起且道具行可见`() {
        val feed = feed()
        val viewport = feed.screen.viewport
        frame(feed) { repeat(5) { i -> feed.sink.printLine("前置$i") } }
        assertTrue(viewport.atBottom, "开局贴底")

        frame(feed) { printPage(feed, "A") }

        val visible = visibleText(feed)
        assertEquals(heightLines, visible.size, "窗口行数 = 28")
        assertEquals("页头A0", visible.first(), "窗口顶行必须是这一页的第一行")
        assertTrue(visible.any { it.startsWith("道具A00") }, "首屏必须看得见列表区的前几条道具")
        assertFalse(visible.any { it.startsWith("指令A") }, "首屏不该是页尾指令区")
    }

    @Test
    fun `增量不足一屏仍贴底跟随`() {
        val feed = feed()
        val viewport = feed.screen.viewport
        frame(feed) { repeat(5) { i -> feed.sink.printLine("前置$i") } }

        frame(feed) {
            repeat(3) { i -> feed.sink.printLine("追加$i") }
        }

        assertEquals(0, viewport.offsetFromEnd, "只多 3 行 < 28 行 ⇒ 不许锚，照旧贴底")
        assertEquals("追加2", visibleText(feed).last(), "贴底 = 最新行在窗口末行")
    }

    @Test
    fun `上翻中的读者不被页首锚拽回`() {
        val feed = feed()
        val viewport = feed.screen.viewport
        frame(feed) { repeat(5) { i -> feed.sink.printLine("前置$i") } }
        frame(feed) { printPage(feed, "A") }
        val anchored = viewport.offsetFromEnd

        viewport.scrollUp(5)
        feed.screen.refresh()
        val scrolled = viewport.offsetFromEnd
        assertEquals(anchored + 5, scrolled, "上翻 5 行")

        frame(feed) { printPage(feed, "B") }

        assertEquals(scrolled, viewport.offsetFromEnd, "提交前不贴底 ⇒ 整页落尾也不许把读者拽回页首")
        assertFalse(viewport.atBottom)
    }

    /**
     * 换页 = 玩家按翻页键 ⇒ 原版先 `Value = Maximum`（`MainWindow.cs:1402-1406`，
     * 手机侧 `CanvasConsoleView.snapToBottomForSubmit`）⇒ 再 `CLEARLINE` 撤掉上一页 +
     * 重印下一页（`QoL_COM490_ITEMMENU.ERB` 的翻页支）。这一帧提交前**是**贴底态，
     * 所以要按新一页的页首重新锚 —— 且新页行数与旧页**不同**，钉子按
     * `log.size - 本帧落尾行数` 现算，不吃旧偏移。
     */
    @Test
    fun `换页后仍从页首看起`() {
        val feed = feed()
        val viewport = feed.screen.viewport
        frame(feed) { repeat(5) { i -> feed.sink.printLine("前置$i") } }
        frame(feed) { printPage(feed, "A") }

        // 翻页键的贴底半边（提交前回尾），与 `CanvasConsoleView.snapToBottomForSubmit` 同路径。
        viewport.snapToBottomForTap()
        feed.screen.refresh()
        assertTrue(viewport.atBottom, "按键提交前已贴底")

        // 新一页比上一页多 3 行指令区：几何不再相等，锚点必须按新页现算。
        frame(feed) {
            feed.sink.deleteLine(headRows + pageBodyRows + commandRows)
            printPage(feed, "B")
            repeat(3) { i -> feed.sink.printLine("指令B多$i") }
        }

        val visible = visibleText(feed)
        assertEquals("页头B0", visible.first(), "换页后窗口顶行 = 新一页的第一行")
        assertTrue(visible.any { it.startsWith("道具B00") }, "新一页的道具行可见")
        assertFalse(visible.any { it.startsWith("道具A") }, "旧一页的行不许还留在首屏")
    }

    /**
     * **首帧整页不锚，照旧贴底** —— 首帧装的是 sink 保留的既有历史（换屏
     * `ConsoleFeed.swapScreen` 新建 `ConsoleScreen` 后把整段历史一次交进来、开局第一屏同形），
     * 那正是原版「贴底看最新」的场景；锚到页首会把玩家丢回日志最老一行。
     *
     * 判据在 `ConsoleScreen.hasSubmitted`（首帧之后的整页落尾才按页首），本条钉住这个边界。
     */
    @Test
    fun `首帧整页照旧贴底`() {
        val feed = feed()
        val viewport = feed.screen.viewport
        frame(feed) { printPage(feed, "A") }

        assertTrue(viewport.atBottom, "首帧 = 装载历史 ⇒ 贴底（原版 Value = Maximum）")
        assertEquals(
            "指令A${headRows + pageBodyRows + commandRows - heightLines - headRows - pageBodyRows}",
            visibleText(feed).first(),
            "窗口顶行是页尾那一屏的第一行",
        )
        assertEquals("指令A${commandRows - 1}", visibleText(feed).last(), "末行 = 最新一行")
    }

    /** 页**恰好**一屏时，页首对齐与贴底逐行等价（偏移两头都夹到 0）—— 不许出现观感跳变。 */
    @Test
    fun `页恰好一屏时与贴底等价`() {
        val feed = feed()
        val viewport = feed.screen.viewport
        frame(feed) { repeat(5) { i -> feed.sink.printLine("前置$i") } }
        frame(feed) { repeat(heightLines) { i -> feed.sink.printLine("整屏$i") } }

        assertEquals(0, viewport.offsetFromEnd, "页 = 一屏 ⇒ 偏移夹到 0，即贴底")
        assertTrue(viewport.atBottom)
        assertEquals("整屏0", visibleText(feed).first(), "一屏内所有行都在窗口里")
    }

    /**
     * 空的提交（内容没变 ⇒ `appended` 为空）**不消耗**首帧豁免：开局先落一帧空快照之后，
     * 真正的第一屏仍是「装载历史」形态，照旧贴底。
     */
    @Test
    fun `开局空帧不消耗首帧豁免`() {
        val feed = feed()
        val viewport = feed.screen.viewport
        feed.screen.submitSnapshot(emptyList())

        frame(feed) { printPage(feed, "A") }

        assertTrue(viewport.atBottom, "空帧不算首帧 ⇒ 真正的第一屏照旧贴底")
        assertEquals("指令A${commandRows - 1}", visibleText(feed).last(), "末行 = 最新一行")
    }
}
