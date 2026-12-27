package com.kotera.port.render.jvm

import java.awt.event.KeyEvent
import kotlin.math.min

/**
 * 窗口内容区 → 画布像素的**唯一**逆变换（Framing）。
 *
 * 产品口径：窗口（客户区）尺寸可以变，画布尺寸（FrameIR canvas）不变；Rust 侧按 surface
 * 拉伸呈现，Kotlin 侧命中必须把窗口像素反算回画布像素，再进 `CellMetrics.pixelsToCells`。
 * 本类只做「等比适配 + 居中 letterbox」这一种缩放，与 `Framing.fit` 是互逆的一对。
 */
data class Framing(
    val contentWidthPx: Int,
    val contentHeightPx: Int,
    val canvasWidthPx: Int,
    val canvasHeightPx: Int,
    val scale: Float,
    val offsetX: Float,
    val offsetY: Float,
) {
    /** 窗口像素 → 画布像素；落在 letterbox 外返回 null（按空白区处理，不猜）。 */
    fun toCanvas(windowX: Float, windowY: Float): CanvasPoint? {
        val x = (windowX - offsetX) / scale
        val y = (windowY - offsetY) / scale
        val insideX = x >= 0f && x < canvasWidthPx.toFloat()
        val insideY = y >= 0f && y < canvasHeightPx.toFloat()
        return if (scale <= 0f || !insideX || !insideY) null else CanvasPoint(x, y)
    }

    companion object {
        /** 等比适配 + 居中：`scale = min(w/cw, h/ch)`，两条 letterbox 轴居中。 */
        fun fit(
            contentWidthPx: Int,
            contentHeightPx: Int,
            canvasWidthPx: Int,
            canvasHeightPx: Int,
        ): Framing {
            require(contentWidthPx > 0 && contentHeightPx > 0 && canvasWidthPx > 0 && canvasHeightPx > 0)
            val scale = min(
                contentWidthPx.toFloat() / canvasWidthPx,
                contentHeightPx.toFloat() / canvasHeightPx,
            )
            val shownW = canvasWidthPx * scale
            val shownH = canvasHeightPx * scale
            return Framing(
                contentWidthPx = contentWidthPx,
                contentHeightPx = contentHeightPx,
                canvasWidthPx = canvasWidthPx,
                canvasHeightPx = canvasHeightPx,
                scale = scale,
                offsetX = (contentWidthPx - shownW) / 2f,
                offsetY = (contentHeightPx - shownH) / 2f,
            )
        }
    }
}

/** 画布像素坐标（浮点；命中侧再量化成格）。 */
data class CanvasPoint(val x: Float, val y: Float) {
    val intX: Int get() = x.toInt()
    val intY: Int get() = y.toInt()
}

/**
 * 桌面窗口输入 → 画布输入 → 会话输入。
 *
 * 这个类是 W8-c 的 Kotlin 落点：窗口事件（经 C ABI 回调回来）只交给它；它按当前
 * [Framing] 做逆变换，再走 [ScreenAssembly.requestTap]/[ScreenAssembly.requestPointer]/
 * [ScreenAssembly.requestScroll]/[ScreenAssembly.requestText]。
 * **命中语义仍在 ScreenAssembly/ConsoleScreen**，这里不复制格列算术。
 *
 * 鼠标按钮口径（与 `QueueInputSink.submitButtonClick` 的 `mouseButton` 同枚举）：
 * 1 左键 / 2 右键 / 3 中键（`QueueInputSink.kt:1086`；WinForms 分派见
 * `MainWindow.cs:824-849`）。原版 `MOUSEB()` 不读按钮位掩码（`MouseState.kt:43-45`）。
 *
 * 输入行编辑/历史与 `MainWindow.cs` 对齐（桌面没有 IME 与 RichTextBox，按同一键义实现）：
 * - Enter = 提交（`MainWindow.cs:1407-1414`）；
 * - Esc = `KillMacro` + `PressEnterKey(mesSkip:true, inputsByMouse:false)`（`:1415-1422`）；
 * - Left/Right/Home/End/Delete = 行内光标编辑（`:1424-1431`；单行框 `Multiline=false`）；
 * - Up/Down = 输入历史前/后翻（`:1432-1447` → `movePrev` `:969-1004`，100 条环形）；
 * - PageUp/PageDown = ±10 行滚动（`:1375-1400`）。
 */
class HostInput(
    private val framing: () -> Framing,
    private val tap: (canvasX: Int, canvasY: Int, button: Int) -> Unit,
    private val text: (String) -> Unit,
    private val pointer: (canvasX: Int, canvasY: Int) -> Unit = { _, _ -> },
    private val scroll: (rows: Int) -> Unit = {},
    /** Esc 取消提交：文本按 `PressEnterKey(mesSkip:true, inputsByMouse:false)` 交出。 */
    private val skip: (String) -> Unit = {},
    /** 指针抬起（`POINTER_UP`）：按下态在装配层清回 hover；缺省空操作，不破坏既有构造点。 */
    private val pointerUp: (canvasX: Int, canvasY: Int) -> Unit = { _, _ -> },
    /** 指针离开客户区：清 div 指针与 MouseState 客户区标记；缺省空操作。 */
    private val pointerExit: () -> Unit = {},
    /** 行缓冲/光标变更回调：编辑落点后通知装配层置脏，触发一次回显重绘；缺省空操作。 */
    private val onEdit: () -> Unit = {},
) {
    /** 窗口点击；返回是否落在画布内容区（false = letterbox/空白，按空白点击处理）。 */
    fun click(windowX: Int, windowY: Int, button: Int = BUTTON_LEFT): Boolean {
        val p = framing().toCanvas(windowX.toFloat(), windowY.toFloat()) ?: run {
            tap(-1, -1, button)
            return false
        }
        tap(p.intX, p.intY, button)
        return true
    }

    /**
     * 鼠标移动 / 拖动（AWT `mouseMoved` / `mouseDragged`）：逆变换后写指针现场。
     *
     * letterbox 外不写现场：原版 `MOUSEB` 先用 `ClientRectangle.Contains` 判越界，
     * 越界时不刷新指向态（`MouseState.kt:43-45`；`FunctionMethodCreator.cs:7879-7883`）；
     * 指针悬停在空白条上也不该把 MOUSEX/MOUSEY 钉到陈旧坐标。
     */
    fun move(windowX: Int, windowY: Int) {
        val p = framing().toCanvas(windowX.toFloat(), windowY.toFloat()) ?: return
        pointer(p.intX, p.intY)
    }

    /**
     * 指针抬起（AWT `mouseReleased` → `POINTER_UP`）：逆变换后交装配层清按下态。
     * letterbox 外不回调：与 [move] 同一越界口径，不把陈旧坐标写进指针现场。
     */
    fun pointerRelease(windowX: Int, windowY: Int) {
        val p = framing().toCanvas(windowX.toFloat(), windowY.toFloat()) ?: return
        pointerUp(p.intX, p.intY)
    }

    /** 指针离开客户区（AWT `mouseExited`）：清 div 指针与 MouseState 的客户区标记。 */
    fun exitPointer() = pointerExit()

    /**
     * 滚轮：每格折 [WHEEL_ROWS_PER_NOTCH] 行，方向照原版符号式。
     *
     * 原版 `num = -Math.Sign(e.Delta) * vScrollBar.SmallChange * Config.ScrollHeight`
     * （`MainWindow.cs:1262`）；`SmallChange` 缺省 1，`Config.ScrollHeight` 缺省 1 行
     * （`ConfigData.cs:74`「スクロール行数」默认值 1）。AWT `wheelRotation` 符号与 WinForms
     * `Delta` 相反（正值 = 向用户/下滚），故此处直接取 `Sign(rotation)`：正值 → 向下翻，
     * 负值 → 向上回看，与 [ScreenAssembly.requestScroll] 的正负口径一致。
     */
    fun wheel(rotation: Int) {
        if (rotation == 0) return
        scroll(if (rotation > 0) WHEEL_ROWS_PER_NOTCH else -WHEEL_ROWS_PER_NOTCH)
    }

    /**
     * 特殊键：PageUp / PageDown 翻页滚动；Esc 取消；光标/历史键编辑输入行。
     *
     * 原版 `Keys.Prior`(PageUp) → `-10`、`Keys.Next`(PageDown) → `+10` 行
     * （`MainWindow.cs:1375-1382`）。Enter / Backspace 走字符通道（[keyChar]）；
     * Up/Down 只翻输入历史（`:1432-1447` 的 `movePrev`），不是滚动。
     */
    fun specialKey(awtKeyCode: Int) {
        when (awtKeyCode) {
            KeyEvent.VK_PAGE_UP -> scroll(-PAGE_ROWS)
            KeyEvent.VK_PAGE_DOWN -> scroll(PAGE_ROWS)
            KeyEvent.VK_ESCAPE -> {
                val value = typed.toString()
                skip(value)
                recordInput(value)
            }
            KeyEvent.VK_LEFT -> collapseSelectionTo(0)
            KeyEvent.VK_RIGHT -> collapseSelectionTo(typed.length)
            KeyEvent.VK_HOME -> {
                selectionAll = false
                cursor = 0
            }
            KeyEvent.VK_END -> {
                selectionAll = false
                cursor = typed.length
            }
            KeyEvent.VK_UP -> movePrev(-1)
            KeyEvent.VK_DOWN -> movePrev(1)
            KeyEvent.VK_DELETE -> deleteForward()
            // Insert：原版只 SuppressKeyPress（MainWindow.cs:1448-1451），无插入/覆盖语义要搬。
            KeyEvent.VK_INSERT -> Unit
        }
        onEdit()
    }

    /** 输入缓冲（单行，`Multiline=false`；`MainWindow.cs:1923`）。 */
    private val typed = StringBuilder()

    /** 光标：0..[typed].length。 */
    private var cursor = 0

    /** 当前键入缓冲的只读快照（供桌面壳层输入行回显；不暴露可变缓冲）。 */
    val typedText: String get() = typed.toString()

    /** 光标位置（0..[typed].length）。 */
    val cursorPos: Int get() = cursor

    /** 历史回填后原版全选（`MainWindow.cs:1000-1001`）：下一次可编辑键整体替换。 */
    private var selectionAll = false

    /** 原版 `prevInputs[100]` / `selectedInputs` / `lastSelected`（`MainWindow.cs:52-56`）。 */
    private val prevInputs = arrayOfNulls<String>(HISTORY_CAPACITY)
    private var selectedInputs = HISTORY_CAPACITY
    private var lastSelected = HISTORY_CAPACITY

    /**
     * 键盘字符（窗口 keyTyped 经 C ABI 回送）：Enter 提交整行，Backspace 退一格，余按光标插入。
     *
     * 增补字符（代理对）经 AWT 拆成两个 surrogate 事件先后到达，缓冲按 UTF-16 原样保留成对；
     * 本路不做归一化、不补全代理对，IME 组合串的整段提交由窗口侧 `TEXT` 事件成串带回
     * （`KoteraInputEvent.text` 走 UTF-8 往返，代理对不解体）。
     */
    fun keyChar(ch: Char) {
        when (ch) {
            '\n', '\r' -> {
                val value = typed.toString()
                text(value)
                recordInput(value)
            }
            '\b' -> deleteBackward()
            else -> if (!ch.isISOControl()) insertChar(ch)
        }
    }

    /** 键盘提交（窗口侧在 Enter 时把整行缓冲交进来）。 */
    fun submitText(value: String) {
        text(value)
        recordInput(value)
    }

    private fun insertChar(ch: Char) {
        if (selectionAll) {
            typed.setLength(0)
            cursor = 0
            selectionAll = false
        }
        typed.insert(cursor, ch)
        cursor += 1
        onEdit()
    }

    private fun deleteBackward() {
        if (selectionAll) {
            typed.setLength(0)
            cursor = 0
            selectionAll = false
            return
        }
        if (cursor > 0) {
            typed.deleteCharAt(cursor - 1)
            cursor -= 1
            onEdit()
        }
    }

    private fun deleteForward() {
        if (selectionAll) {
            typed.setLength(0)
            cursor = 0
            selectionAll = false
            return
        }
        if (cursor < typed.length) {
            typed.deleteCharAt(cursor)
            onEdit()
        }
    }

    private fun collapseSelectionTo(edge: Int) {
        if (selectionAll) {
            selectionAll = false
            cursor = edge
        } else {
            cursor = if (edge == 0) (cursor - 1).coerceAtLeast(0) else (cursor + 1).coerceAtMost(typed.length)
        }
    }

    /**
     * 输入历史提交（`MainWindow.cs:938-967` 的 `updateInputs`）。
     *
     * 空串只清框、不记历史；非空串进 100 条环形并清框；若提交值正好是当前浏览到的
     * 上一条历史则回退选中位（原版 `:952-954`）。
     */
    private fun recordInput(cur: String) {
        if (cur.isEmpty()) {
            clearTyped()
            return
        }
        if (selectedInputs == HISTORY_CAPACITY || cur != prevInputs[HISTORY_CAPACITY - 1]) {
            for (i in 0 until HISTORY_CAPACITY - 1) prevInputs[i] = prevInputs[i + 1]
            prevInputs[HISTORY_CAPACITY - 1] = cur
            if (selectedInputs > 0 && selectedInputs != HISTORY_CAPACITY &&
                cur == prevInputs[selectedInputs - 1]
            ) {
                lastSelected = --selectedInputs
            } else {
                lastSelected = HISTORY_CAPACITY
            }
        } else {
            lastSelected = selectedInputs
        }
        clearTyped()
        selectedInputs = HISTORY_CAPACITY
    }

    private fun clearTyped() {
        typed.setLength(0)
        cursor = 0
        selectionAll = false
    }

    private fun setTyped(value: String) {
        typed.setLength(0)
        typed.append(value)
        cursor = 0
        selectionAll = true
    }

    /** 输入历史前/后翻（`MainWindow.cs:969-1004` 的 `movePrev` 逐式对齐）。 */
    private fun movePrev(move: Int) {
        if (move == 0) return
        var delta = move
        val num: Int
        if (lastSelected != HISTORY_CAPACITY && selectedInputs == HISTORY_CAPACITY) {
            if (delta == -1) delta = 0
            num = lastSelected + delta
            lastSelected = HISTORY_CAPACITY
        } else {
            num = selectedInputs + delta
        }
        if (num !in 0..HISTORY_CAPACITY) return
        applyHistoryIndex(num)
    }

    private fun applyHistoryIndex(num: Int) {
        if (num == HISTORY_CAPACITY) {
            selectedInputs = num
            clearTyped()
            return
        }
        var slot = num
        val value = prevInputs[slot]
        if (value.isNullOrEmpty()) {
            slot += 1
            if (slot != HISTORY_CAPACITY) {
                selectedInputs = slot
                setTyped(prevInputs[slot].orEmpty())
            }
        } else {
            selectedInputs = slot
            setTyped(value)
        }
    }

    companion object {
        /** 左键按钮位（WinForms `MouseButtons.Left`；`QueueInputSink.kt:1086`）。 */
        const val BUTTON_LEFT: Int = 1

        /** 右键按钮位（`MainWindow.cs:814-817`、`:840-843`；右键提交 = mesSkip）。 */
        const val BUTTON_RIGHT: Int = 2

        /** 中键按钮位（`MainWindow.cs:835-839`）。 */
        const val BUTTON_MIDDLE: Int = 3

        /** 滚轮每格行数：原版 `ScrollHeight` 缺省 1（`ConfigData.cs:74`）。 */
        const val WHEEL_ROWS_PER_NOTCH: Int = 1

        /** PageUp / PageDown 翻页行数：原版固定 10（`MainWindow.cs:1378-1382`）。 */
        const val PAGE_ROWS: Int = 10

        /** 输入历史容量：原版 `prevInputs = new string[100]`（`MainWindow.cs:52`）。 */
        const val HISTORY_CAPACITY: Int = 100
    }
}
