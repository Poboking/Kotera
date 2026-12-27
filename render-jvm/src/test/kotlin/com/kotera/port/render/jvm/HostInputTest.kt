package com.kotera.port.render.jvm

import com.kotera.port.render.glyph.CellMetrics
import java.awt.event.KeyEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class HostInputTest {

    private val metrics = CellMetrics.DEFAULT
    private val canvasW = 900
    private val canvasH = 450

    private data class Tap(val x: Int, val y: Int, val button: Int)

    private fun host(
        framing: Framing,
        taps: ArrayList<Tap>? = null,
        pointers: ArrayList<Pair<Int, Int>>? = null,
        scrolls: ArrayList<Int>? = null,
        texts: ArrayList<String>? = null,
        skips: ArrayList<String>? = null,
        edits: ArrayList<Int>? = null,
    ): HostInput = HostInput(
        framing = { framing },
        tap = { x, y, button -> taps?.add(Tap(x, y, button)) },
        text = { value -> texts?.add(value) },
        pointer = { x, y -> pointers?.add(x to y) },
        scroll = { rows -> scrolls?.add(rows) },
        skip = { value -> skips?.add(value) },
        onEdit = { edits?.add(1) },
    )

    @Test
    fun clickInsideButtonMapsToButtonCells() {
        val framing = Framing.fit(1000, 500, canvasW, canvasH)
        val taps = ArrayList<Tap>()
        val input = host(framing, taps = taps)
        // 目标按钮：画布列 20..30、底对齐可见行第 10 行（行高按 metrics 折算）。
        val canvasX = metrics.cellsToPixels(22) + 2
        val canvasY = canvasH - metrics.lineHeight * 5
        val windowX = (framing.offsetX + canvasX * framing.scale).toInt()
        val windowY = (framing.offsetY + canvasY * framing.scale).toInt()

        assertTrue(input.click(windowX, windowY))
        val p = taps.last()
        assertEquals(22, metrics.pixelsToCells(p.x))
        assertTrue(p.y >= 0 && p.y < canvasH)
        assertEquals(HostInput.BUTTON_LEFT, p.button)
    }

    @Test
    fun clickInLetterboxIsBlankNotButton() {
        val framing = Framing.fit(1000, 800, canvasW, canvasH) // 上下 letterbox
        val taps = ArrayList<Tap>()
        val input = host(framing, taps = taps)

        assertFalse(input.click(500, 5))
        assertEquals(-1 to -1, taps.last().x to taps.last().y)
    }

    @Test
    fun resizeKeepsCanvasCoordinatesStable() {
        val before = Framing.fit(1000, 500, canvasW, canvasH)
        val after = Framing.fit(1600, 600, canvasW, canvasH)
        val canvas = Pair(metrics.cellsToPixels(30) + 3, canvasH - metrics.lineHeight * 2)
        val wx1 = (before.offsetX + canvas.first * before.scale).toInt()
        val wy1 = (before.offsetY + canvas.second * before.scale).toInt()
        val wx2 = (after.offsetX + canvas.first * after.scale).toInt()
        val wy2 = (after.offsetY + canvas.second * after.scale).toInt()

        val taps1 = ArrayList<Tap>()
        val taps2 = ArrayList<Tap>()
        host(before, taps = taps1).click(wx1, wy1)
        host(after, taps = taps2).click(wx2, wy2)

        assertEquals(taps1.last(), taps2.last(), "同一画布点在两种窗口尺寸下必须落到同一画布坐标")
        assertEquals(30, metrics.pixelsToCells(taps1.last().x))
        // 反向证明：若 Framing 逆变换被去掉，窗口原值 wx2 直接当画布 x，格列会漂。
        assertNotEquals(30, metrics.pixelsToCells(wx2), "未逆变换的窗口 x 不能恰好命中同一格")
    }

    @Test
    fun clickPassesButtonThroughToTap() {
        val framing = Framing.fit(1000, 500, canvasW, canvasH)
        val taps = ArrayList<Tap>()
        val input = host(framing, taps = taps)

        val canvasX = metrics.cellsToPixels(22) + 2
        val canvasY = canvasH - metrics.lineHeight * 5
        val wx = (framing.offsetX + canvasX * framing.scale).toInt()
        val wy = (framing.offsetY + canvasY * framing.scale).toInt()

        input.click(wx, wy, HostInput.BUTTON_RIGHT)
        assertEquals(HostInput.BUTTON_RIGHT, taps.last().button)
        input.click(wx, wy, HostInput.BUTTON_MIDDLE)
        assertEquals(HostInput.BUTTON_MIDDLE, taps.last().button)
    }

    @Test
    fun moveInsideWritesPointerAndLetterboxSkips() {
        val inside = Framing.fit(1000, 500, canvasW, canvasH)
        val pointers = ArrayList<Pair<Int, Int>>()
        val input = host(inside, pointers = pointers)

        val canvasX = metrics.cellsToPixels(20)
        val canvasY = canvasH - metrics.lineHeight * 3
        val wx = (inside.offsetX + canvasX * inside.scale).toInt()
        val wy = (inside.offsetY + canvasY * inside.scale).toInt()
        input.move(wx, wy)
        assertEquals(1, pointers.size, "画布内移动必须写一次指针现场")
        // 非整数缩放下像素级往返允许舍入，按格列口径断言（与点击用例同一判据）。
        assertEquals(20, metrics.pixelsToCells(pointers.first().first))
        assertTrue(pointers.first().second in 0 until canvasH)

        // 上下 letterbox 条：不写现场（MOUSEB 越界不刷新指向态，MouseState.kt:43-45）。
        val letterbox = Framing.fit(1000, 800, canvasW, canvasH)
        val outside = ArrayList<Pair<Int, Int>>()
        host(letterbox, pointers = outside).move(500, 5)
        assertEquals(0, outside.size, "letterbox 空白移动不得写指针现场")
    }

    @Test
    fun wheelMapsRotationToSignedRows() {
        val framing = Framing.fit(1000, 500, canvasW, canvasH)
        val scrolls = ArrayList<Int>()
        val input = host(framing, scrolls = scrolls)

        input.wheel(1)
        input.wheel(-1)
        input.wheel(0)
        assertEquals(listOf(1, -1), scrolls, "滚轮符号：向下翻为正、向上回看为负；0 不滚")
    }

    @Test
    fun specialKeyMapsPageUpDownToPageScrollRows() {
        val framing = Framing.fit(1000, 500, canvasW, canvasH)
        val scrolls = ArrayList<Int>()
        val skips = ArrayList<String>()
        val input = host(framing, scrolls = scrolls, skips = skips)

        input.specialKey(KeyEvent.VK_PAGE_UP)
        input.specialKey(KeyEvent.VK_PAGE_DOWN)
        // Esc 走 skip 回调，不滚行（MainWindow.cs:1415-1422）。
        input.keyChar('a')
        input.specialKey(KeyEvent.VK_ESCAPE)
        assertEquals(listOf(-HostInput.PAGE_ROWS, HostInput.PAGE_ROWS), scrolls, "PageUp/PageDown = ±10 行")
        assertEquals(listOf("a"), skips, "Esc 把当前输入文本按 mesSkip 交出")
    }

    @Test
    fun escapeSubmitsCurrentTextWithSkipAndClearsBuffer() {
        val framing = Framing.fit(1000, 500, canvasW, canvasH)
        val texts = ArrayList<String>()
        val skips = ArrayList<String>()
        val input = host(framing, texts = texts, skips = skips)
        input.keyChar('1')
        input.keyChar('2')
        input.specialKey(KeyEvent.VK_ESCAPE)
        assertEquals(listOf("12"), skips)
        assertTrue(texts.isEmpty(), "Esc 不是普通回车")
        input.keyChar('3')
        input.keyChar('\n')
        assertEquals(listOf("3"), texts, "Esc 之后输入行清空")
        assertEquals(listOf("12"), skips, "后续输入不重复带 skip")
    }

    @Test
    fun cursorEditingLeftRightHomeEndAndDelete() {
        val framing = Framing.fit(1000, 500, canvasW, canvasH)
        val texts = ArrayList<String>()
        val input = host(framing, texts = texts)
        input.keyChar('a')
        input.keyChar('c')
        input.specialKey(KeyEvent.VK_LEFT)
        input.keyChar('b') // a|b|c
        input.specialKey(KeyEvent.VK_HOME)
        input.keyChar('0') // 0|abc
        input.specialKey(KeyEvent.VK_END)
        input.specialKey(KeyEvent.VK_LEFT)
        input.specialKey(KeyEvent.VK_DELETE) // 删 c
        input.keyChar('\n')
        assertEquals(listOf("0ab"), texts)
    }

    @Test
    fun upDownBrowseInputHistoryAndSelectionReplaces() {
        val framing = Framing.fit(1000, 500, canvasW, canvasH)
        val texts = ArrayList<String>()
        val input = host(framing, texts = texts)
        input.keyChar('1')
        input.keyChar('\n')
        input.keyChar('2')
        input.keyChar('\n')
        input.specialKey(KeyEvent.VK_UP)
        input.keyChar('X') // 原版历史回填后全选，键入即替换
        input.keyChar('\n')
        input.specialKey(KeyEvent.VK_UP)
        input.specialKey(KeyEvent.VK_UP)
        input.specialKey(KeyEvent.VK_DOWN)
        input.specialKey(KeyEvent.VK_DOWN)
        input.keyChar('3')
        input.keyChar('\n')
        assertEquals(listOf("1", "2", "X", "3"), texts)
        input.specialKey(KeyEvent.VK_UP)
        input.keyChar('\n')
        assertEquals("3", texts.last(), "Up 回填上次提交")
        input.specialKey(KeyEvent.VK_UP) // 提交与上次同值时按原版回退一位
        input.specialKey(KeyEvent.VK_UP)
        input.keyChar('\n')
        assertEquals("X", texts.last(), "继续 Up 回填更早的提交")
    }

    @Test
    fun backspaceAndSelectionDelete() {
        val framing = Framing.fit(1000, 500, canvasW, canvasH)
        val texts = ArrayList<String>()
        val input = host(framing, texts = texts)
        input.keyChar('a')
        input.keyChar('b')
        input.keyChar('\b')
        input.keyChar('c')
        input.keyChar('\n')
        assertEquals(listOf("ac"), texts)
    }

    @Test
    fun editCallbackFiresOnBufferAndCursorEditNotOnTap() {
        val framing = Framing.fit(1000, 500, canvasW, canvasH)
        val edits = ArrayList<Int>()
        val taps = ArrayList<Tap>()
        val input = host(framing, taps = taps, edits = edits)

        input.keyChar('a')
        input.specialKey(KeyEvent.VK_LEFT)
        input.specialKey(KeyEvent.VK_BACK_SPACE)
        assertEquals(3, edits.size, "键入/光标/退格各触发一次编辑置脏回调")

        input.click(20, 20)
        assertEquals(3, edits.size, "指针点击不改缓冲，不触发编辑置脏")
    }

    @Test
    fun typedSnapshotPreservesSurrogatePairAndCursor() {
        val framing = Framing.fit(1000, 500, canvasW, canvasH)
        val input = host(framing)
        input.keyChar('测')
        input.keyChar('试')
        input.keyChar('\uD83D')
        input.keyChar('\uDE00')
        // 代理对按 UTF-16 成对保留，不被切断；光标 = UTF-16 单元数 4。
        assertEquals("测试😀", input.typedText)
        assertEquals(4, input.cursorPos)
    }
}
