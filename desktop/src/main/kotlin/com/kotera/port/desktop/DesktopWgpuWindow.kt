package com.kotera.port.desktop

import com.sun.jna.Native
import com.kotera.port.render.jvm.Framing
import com.kotera.port.render.jvm.HostInput
import java.awt.Color
import java.awt.Component
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseMotionAdapter
import java.awt.event.MouseWheelEvent
import java.awt.event.MouseWheelListener
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import javax.swing.JFrame
import javax.swing.SwingUtilities
import kotlin.math.roundToInt

/** 画布设备像素 → AWT 窗口逻辑像素（Windows 175% 下 2380×1350 画布对应 1360×771 窗口）。 */
internal fun logicalWindowDimension(px: Int, scale: Double): Int {
    val s = if (scale > 0.0) scale else 1.0
    return (px / s).roundToInt().coerceAtLeast(1)
}

/**
 * 桌面薄壳：AWT 顶层窗口 + 一个 heavyweight `java.awt.Canvas` 的 HWND，交给 Rust 宿主
 * 用 `wgpu::rwh::RawWindowHandle::Win32` 建 surface。窗口/句柄生命周期归本类，Rust 只借用。
 *
 * 只做三件事：Surface、生命周期、把 FrameIR 字节喂给 C ABI。没有任何渲染策略。
 *
 * ## 输入回流（W8-c / ABI v2）
 *
 * AWT 事件先装成 `KoteraInputEvent` 经 `kotera_host_dispatch_input` 回送，Rust 侧原样交给
 * JNA 回调，再由本类回译成 [HostInput]：指针按下/移动/抬起 → `click`/`move`/`pointerRelease`
 * （按 [Framing] 逆变换），滚轮 → `wheel`，PageUp/PageDown → `specialKey`，`TEXT` → `keyChar`；
 * `mouseExited` 不经 ABI，直调 `onPointerExit`。其余事件（CANCEL / KEY_UP / FOCUS / BACK）
 * 本路不产语义。
 */
internal class DesktopWgpuWindow(
    private val width: Int,
    private val height: Int,
    title: String = "kotera",
    private val callbacks: DesktopInputCallbacks? = null,
    /** 落首帧 FrameIR 的路径（`--fir-dump`）：真游戏现场可离线复算，只写一次。 */
    private val firDump: java.nio.file.Path? = null,
) : AutoCloseable {

    internal val frame = JFrame(title)
    private val surface = java.awt.Canvas()
    private val shown = CountDownLatch(1)
    private val lifecycle = Any()
    private var closed = false
    private val host: DesktopWgpuHost
    private val input: HostInput? = callbacks?.onTap?.let { tap ->
        HostInput(
            framing = { currentFraming() },
            tap = tap,
            text = callbacks.onText ?: {},
            pointer = callbacks.onPointer ?: { _, _ -> },
            scroll = callbacks.onScroll ?: {},
            skip = callbacks.onSkip ?: {},
            pointerUp = callbacks.onPointerUp ?: { _, _ -> },
            pointerExit = callbacks.onPointerExit ?: {},
            onEdit = callbacks.onInputEdit ?: {},
        )
    }

    /** 桌面输入缓冲（回显只读）；无回调窗口为 null。 */
    internal val hostInput: HostInput? get() = input

    init {
        // WAVE-18 w18-wgpu-present：环境开关策略解析 + stderr 记录（未设置 = AutoVsync / 2，零行为变化）。
        // 实际写入 surface config 在 Rust canvas 完成，由 canvas 另印 `[canvas] present_mode=...`。
        val presentPolicy = desktopWgpuPresentPolicyFromEnv(System.getenv())
        System.err.println(formatDesktopWgpuPresentLog(presentPolicy, resolution = null))
        // 画布尺寸是**设备像素**；AWT 的窗口尺寸是**用户空间逻辑像素**（Windows 200% 缩放
        // 下 1 逻辑像素 = 2 物理像素）。两者不分开时 surface 只按逻辑尺寸配置，DXGI 会被
        // 系统按缩放比拉伸，FrameIR 坐标与窗口客户区不一致（下半屏被裁）。窗口按逻辑单位
        // 包住画布，surface 按画布物理像素配置。
        val (scaleX, scaleY) = displayScale()
        val logicalW = logicalWindowDimension(width, scaleX)
        val logicalH = logicalWindowDimension(height, scaleY)
        SwingUtilities.invokeAndWait {
            surface.background = Color.BLACK
            surface.ignoreRepaint = true
            surface.preferredSize = java.awt.Dimension(logicalW, logicalH)
            frame.defaultCloseOperation = JFrame.DO_NOTHING_ON_CLOSE
            frame.addWindowListener(object : WindowAdapter() {
                override fun windowClosing(e: WindowEvent) {
                    // 用户点 X 也走本类 close：先释放借用 HWND 的 Rust surface，再 dispose AWT 窗口。
                    close()
                }
            })
            frame.contentPane.add(surface)
            frame.isResizable = true
            frame.pack()
            frame.setLocationRelativeTo(null)
            frame.isVisible = true
            shown.countDown()
        }
        shown.await()
        val hwnd = hwndOf(surface)
        host = DesktopWgpuHost.win32(hwnd, width, height)
        println(
            "[desktop-wgpu] canvas=${width}x$height logicalWindow=${logicalW}x$logicalH " +
                "scale=${displayScale()} frame=${frame.bounds} surface=${surface.bounds} " +
                "frameScale=${frame.graphicsConfiguration?.defaultTransform}",
        )
        registerBundledFonts(host)
        installInput()
    }

    /** 当前显示缩放（AWT 用户空间 → 设备像素；无图形环境时回退 1×）。 */
    private fun displayScale(): Pair<Double, Double> {
        val cfg = runCatching {
            java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment()
                .defaultScreenDevice.defaultConfiguration
        }.getOrNull()
        val tx = cfg?.defaultTransform?.scaleX ?: 1.0
        val ty = cfg?.defaultTransform?.scaleY ?: 1.0
        return (if (tx > 0.0) tx else 1.0) to (if (ty > 0.0) ty else 1.0)
    }

    /** 当前客户区尺寸（输入逆变换用；不得用窗口外框尺寸）。 */
    private fun currentFraming(): Framing = Framing.fit(surface.width, surface.height, width, height)

    /** `KOTERA_DESK_INPUT_PROBE=1` 时打开 AWT 层键 / 指针进出探针；缺省关闭，热路径只多一次环境变量读取。 */
    private fun deskInputProbeEnabled(): Boolean = System.getenv("KOTERA_DESK_INPUT_PROBE") == "1"

    private fun installInput() {
        val inp = input ?: return
        host.setInputCallback { _, ev ->
            val e = ev ?: return@setInputCallback
            // JNA 已按 `KoteraInputEvent` 读好结构；这里只做「结构体 → HostInput」的映射。
            e.read()
            if (deskInputProbeEnabled()) {
                val t = runCatching { String(e.text, 0, e.textLen, Charsets.UTF_8) }.getOrDefault("")
                println("[desk-in] kind=${e.kind} textLen=${e.textLen} text=$t")
                System.out.flush()
            }
            when (e.kind) {
                KoteraInputKind.POINTER_DOWN ->
                    inp.click(e.x.toInt(), e.y.toInt(), hostButton(e.buttons))
                KoteraInputKind.POINTER_MOVE -> inp.move(e.x.toInt(), e.y.toInt())
                KoteraInputKind.POINTER_UP -> inp.pointerRelease(e.x.toInt(), e.y.toInt())
                KoteraInputKind.WHEEL -> inp.wheel(e.deltaY.toInt())
                KoteraInputKind.KEY_DOWN -> inp.specialKey(e.keycode)
                KoteraInputKind.TEXT -> {
                    val text = String(e.text, 0, e.textLen, Charsets.UTF_8)
                    for (ch in text) inp.keyChar(ch)
                    if (deskInputProbeEnabled()) {
                        val id = System.identityHashCode(inp)
                        println("[desk-in] id=$id after typed=[${inp.typedText}] cursor=${inp.cursorPos}")
                        System.out.flush()
                    }
                }
                // CANCEL / KEY_UP / FOCUS / BACK：本路不产语义。
                else -> Unit
            }
        }
        surface.addMouseListener(object : MouseAdapter() {
            override fun mouseEntered(e: MouseEvent) {
                // 进入客户区：与 mouseExited 成对留痕（AWT 层），供真窗口取证指针进出配对。
                if (deskInputProbeEnabled()) {
                    println("[desk-mouse] entered x=${e.x} y=${e.y}")
                    System.out.flush()
                }
            }

            override fun mousePressed(e: MouseEvent) {
                // 真窗口点击是键盘输入的入口：先把焦点钉到 Canvas，否则 IME/字符事件可能落空或被
                // 顶层 JFrame 抢走（头一次点击只给键焦点、不送来键事件）。
                surface.requestFocusInWindow()
                host.dispatchInput(
                    KoteraInputEvent.pointer(
                        KoteraInputKind.POINTER_DOWN,
                        e.x.toFloat(),
                        e.y.toFloat(),
                        buttons = buttonsOf(e),
                    ),
                )
            }

            override fun mouseReleased(e: MouseEvent) {
                // 抬起也照实回送：装配层据此把 div/按钮按下态清回 hover，事件流不丢形状。
                host.dispatchInput(
                    KoteraInputEvent.pointer(
                        KoteraInputKind.POINTER_UP,
                        e.x.toFloat(),
                        e.y.toFloat(),
                        buttons = buttonsOf(e),
                    ),
                )
            }

            override fun mouseExited(e: MouseEvent) {
                // 指针离开客户区：清 div 指针与 MouseState 客户区标记（不经 C ABI 事件类型，
                // ABI 未定义 POINTER_EXITED；窗口壳直调装配层可选回调）。
                if (deskInputProbeEnabled()) {
                    println("[desk-mouse] exited x=${e.x} y=${e.y}")
                    System.out.flush()
                }
                inp.exitPointer()
            }
        })
        surface.addMouseMotionListener(object : MouseMotionAdapter() {
            override fun mouseMoved(e: MouseEvent) {
                host.dispatchInput(
                    KoteraInputEvent.pointer(KoteraInputKind.POINTER_MOVE, e.x.toFloat(), e.y.toFloat()),
                )
            }

            override fun mouseDragged(e: MouseEvent) {
                host.dispatchInput(
                    KoteraInputEvent.pointer(KoteraInputKind.POINTER_MOVE, e.x.toFloat(), e.y.toFloat()),
                )
            }
        })
        surface.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                // 语义键（翻页/取消/光标/历史/删除）走特殊键通道；文本与 Enter/Backspace 走 keyTyped。
                if (deskInputProbeEnabled()) {
                    println("[desk-key] pressed code=${e.keyCode} char=${e.keyChar.code}")
                }
                if (e.keyCode in SPECIAL_KEY_CODES) {
                    host.dispatchInput(KoteraInputEvent.key(KoteraInputKind.KEY_DOWN, e.keyCode))
                }
            }

            override fun keyTyped(e: KeyEvent) {
                // 每个字符都经 C ABI 回送；行缓冲与 Enter 语义在 HostInput，不在窗口壳。
                // 增补字符（代理对）拆成两个 surrogate 事件先后到达，TEXT 走 UTF-8 往返，
                // 缓冲按 UTF-16 成对保留；本路不做归一化，IME 整段提交由文本事件成串带回。
                if (deskInputProbeEnabled()) {
                    println("[desk-key] typed code=${e.keyCode} char=${e.keyChar.code}")
                }
                host.dispatchInput(KoteraInputEvent.text(e.keyChar.toString()))
            }
        })
        surface.addMouseWheelListener(MouseWheelListener { e: MouseWheelEvent ->
            host.dispatchInput(
                KoteraInputEvent.wheel(e.x.toFloat(), e.y.toFloat(), 0f, e.wheelRotation.toFloat()),
            )
        })
        surface.addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent) {
                // AWT 组件尺寸是逻辑单位，surface 配置要的是设备像素。
                val (sx, sy) = displayScale()
                host.resize(
                    (surface.width * sx).roundToInt().coerceAtLeast(1),
                    (surface.height * sy).roundToInt().coerceAtLeast(1),
                )
            }
        })
        surface.isFocusable = true
        surface.requestFocusInWindow()
    }

    /** 当前 surface 尺寸（截图/对照用；窗口缩放后与帧头画布尺寸不同）。 */
    val surfaceWidth: Int get() = host.width
    val surfaceHeight: Int get() = host.height

    /** 窗口是否已关闭（用户点 X 走 [close]）；帧泵据此收摊。 */
    val isClosed: Boolean get() = synchronized(lifecycle) { closed }

    /** C ABI 宿主引用（ScreenAssembly 的 KTX2 上传口用；生命周期仍归本窗口）。 */
    val backend: DesktopWgpuHost get() = host

    // —— 自动化输入验收缝（仅测试用；产品事件走 AWT listener） ——

    internal fun dispatchTestClick(x: Int, y: Int) {
        val ok = host.dispatchInput(
            KoteraInputEvent.pointer(KoteraInputKind.POINTER_DOWN, x.toFloat(), y.toFloat(), buttons = 1),
        )
        check(ok) { "input dispatch failed: $lastError" }
    }

    /** 测试缝：投递一条任意输入事件（与用户事件同走 C ABI 回送路径）；移动/滚轮/翻页键各取对应工厂。 */
    internal fun dispatchTestEvent(ev: KoteraInputEvent) {
        check(host.dispatchInput(ev)) { "input dispatch failed: $lastError" }
    }

    internal fun dispatchTestText(text: String) {
        for (ch in text) {
            check(host.dispatchInput(KoteraInputEvent.text(ch.toString()))) {
                "input dispatch failed: $lastError"
            }
        }
    }

    internal fun surfaceSizeForTest(): Pair<Int, Int> = surface.width to surface.height

    internal fun resizeForTest(contentW: Int, contentH: Int) {
        SwingUtilities.invokeAndWait {
            surface.preferredSize = java.awt.Dimension(contentW, contentH)
            frame.pack()
        }
        // AWT 的 componentResized 在 EDT 队列里；等它跑完再返回，测试才能读新尺寸。
        SwingUtilities.invokeAndWait { }
    }

    /** 提交一帧（FrameIR v4 字节）。返回 false 时 [lastError] 带 C 侧错误。 */
    fun present(frameIr: ByteArray): Boolean {
        // 真游戏现场的 `.fir` 逐帧覆盖写（留最后一帧）：`kotera-desktop --fir <dump> --offscreen`
        // 能离线复算同一帧并与 `--screenshot` 的 surface 抓屏逐字节比 —— 无 Android 读回时
        // 这是 P4-3 唯一还能走通的「真游戏取证」面。只写首帧会拿到连接期的空帧。
        firDump?.let { Files.write(it, frameIr) }
        return host.render(frameIr)
    }

    /** 带外 KTX2（阶段 2 链路）；帧里只带句柄。 */
    fun uploadKtx2(handle: Long, generation: Int, ktx2: ByteArray): Boolean =
        host.uploadKtx2(handle, generation, ktx2)

    /** 显式截图请求：下一次 [present] 抓取一帧，之后 [readRgba] 可取走。 */
    fun requestCapture(): Boolean = host.requestCapture()

    /**
     * 最近一帧统计（含淘汰回执尾）：`missingTextureCount > 0` 表示上一帧有独立纹理 touch 失败
     *（已被 ImageStore 淘汰）。读失败返回 null，错误见 [lastError]；下一次呈现后重试即可。
     */
    fun lastStats(): KoteraFrameStats? = host.lastStats()

    val lastError: String? get() = host.lastError

    /** 读回上一帧（RGBA8；窗口档来自 surface capture）。 */
    fun readRgba(): ByteArray = host.readRgba()

    override fun close() {
        // 幂等且只释放一次；锁覆盖 host.close，保证第二个调用者不会抢先把窗口 dispose 在释放之前。
        val first = synchronized(lifecycle) {
            if (closed) {
                false
            } else {
                try {
                    runCatching { host.close() }
                } finally {
                    closed = true
                }
                true
            }
        }
        // 即使在 EDT 上也要延后到下一轮事件循环再 dispose：windowClosing 可能正由 WM_CLOSE 的
        // WndProc 派发，在回调栈里同步 dispose 会让 DestroyWindow 与当前消息处理互相等待，
        // EDT 卡死 → AWT-Shutdown 钩子永远等不到 EDT 退出（日志 RESULT=OK 后进程不退、E2E_END EXIT=-1）。
        if (first) {
            SwingUtilities.invokeLater { frame.dispose() }
        }
    }

    private companion object {
        /** AWT 特殊键集：`HostInput.specialKey` 的全部语义键（Enter/Backspace 不在此，走 keyTyped）。 */
        val SPECIAL_KEY_CODES: Set<Int> = setOf(
            KeyEvent.VK_PAGE_UP,
            KeyEvent.VK_PAGE_DOWN,
            KeyEvent.VK_ESCAPE,
            KeyEvent.VK_LEFT,
            KeyEvent.VK_RIGHT,
            KeyEvent.VK_UP,
            KeyEvent.VK_DOWN,
            KeyEvent.VK_HOME,
            KeyEvent.VK_END,
            KeyEvent.VK_DELETE,
            KeyEvent.VK_INSERT,
        )

        /** `buttons` 位：bit0=左, bit1=右, bit2=中（与 `KoteraInputEvent.buttons` 同义）。 */
        private const val BTN_LEFT = 1
        private const val BTN_RIGHT = 2
        private const val BTN_MIDDLE = 4

        fun buttonsOf(e: MouseEvent): Int {
            var bits = 0
            if (SwingUtilities.isLeftMouseButton(e)) bits = bits or BTN_LEFT
            if (SwingUtilities.isRightMouseButton(e)) bits = bits or BTN_RIGHT
            if (SwingUtilities.isMiddleMouseButton(e)) bits = bits or BTN_MIDDLE
            return bits
        }

        /**
         * v2 `buttons` 位掩码 → HostInput 按钮枚举（1 左 / 2 右 / 3 中，
         * `QueueInputSink.kt:1086`）。位掩码里多个位同时按下时按 左 → 右 → 中 取首个。
         */
        fun hostButton(buttons: Int): Int = when {
            buttons and BTN_LEFT != 0 -> HostInput.BUTTON_LEFT
            buttons and BTN_RIGHT != 0 -> HostInput.BUTTON_RIGHT
            buttons and BTN_MIDDLE != 0 -> HostInput.BUTTON_MIDDLE
            else -> HostInput.BUTTON_LEFT
        }

        /**
         * AWT heavyweight 组件的 HWND。JNA 的 `Native.getComponentID` 是唯一稳定入口；
         * 用反射拿是为了不把一个 `int`/`long` 的平台差异钉进编译面。
         */
        fun hwndOf(component: Component): Long {
            val m = Native::class.java.getMethod("getComponentID", Component::class.java)
            return (m.invoke(null, component) as Number).toLong()
        }
    }
}

/**
 * 桌面窗口输入回调束：按下/指针/文本/滚动统一挂在窗口壳上，避免构造器参数清单逐项膨胀。
 * 任一回调缺省即按「不消费」处理；窗口本身不持有领域语义。
 */
internal class DesktopInputCallbacks(
    val onTap: ((Int, Int, Int) -> Unit)? = null,
    val onPointer: ((Int, Int) -> Unit)? = null,
    val onText: ((String) -> Unit)? = null,
    val onScroll: ((Int) -> Unit)? = null,
    /** Esc 取消提交（`mesSkip=true`，文本取自输入行当前值；`MainWindow.cs:1415-1422`）。 */
    val onSkip: ((String) -> Unit)? = null,
    /** 指针抬起（`POINTER_UP`）：清按下态；缺省空操作。 */
    val onPointerUp: ((Int, Int) -> Unit)? = null,
    /** 指针离开客户区（`mouseExited`）：清 div 指针与 MouseState 客户区标记；缺省空操作。 */
    val onPointerExit: (() -> Unit)? = null,
    /** 输入行缓冲/光标变更：通知装配层置脏回显重绘；缺省空操作。 */
    val onInputEdit: (() -> Unit)? = null,
)

/** 仅测试用：投递一次与用户点 X 同路径的 WINDOW_CLOSING 事件（EDT 同步跑完），返回 (宿主已关, 窗口仍可显示)。 */
internal fun triggerWindowClosingForTest(win: DesktopWgpuWindow): Pair<Boolean, Boolean> {
    SwingUtilities.invokeAndWait {
        win.frame.dispatchEvent(WindowEvent(win.frame, WindowEvent.WINDOW_CLOSING))
    }
    // dispose 已延后到下一轮 EDT 事件；再投一个空任务把已排队的 dispose 跑完，语义仍是「关窗后窗口立即不可显示」。
    SwingUtilities.invokeAndWait { }
    return win.backend.isClosed to win.frame.isDisplayable
}

/**
 * 随包字体：与旧渲染层 `BundledFontFamilies` 九族同源（族名 = 归一后的登记族名）。
 * 顺序：Sarasa 在首位当默认族，Unifont 紧随作全码位兜底，其余展示族在后。
 */
internal fun registerBundledFonts(host: DesktopWgpuHost) {
    val fonts = listOf(
        "Sarasa Mono SC" to "/fonts/sarasa-mono-sc-subset.ttf",
        "Unifont" to "/fonts/unifont-subset.ttf",
        "Kotera WenKai Mono" to "/fonts/lxgw-wenkai-mono-subset.ttf",
        "Maple Mono CN" to "/fonts/maple-mono-cn-subset.ttf",
        "Kotera Xiaolai Mono" to "/fonts/xiaolai-mono-subset.ttf",
        "Saitamaar" to "/fonts/saitamaar-subset.ttf",
        "MisakiGothic" to "/fonts/misaki-gothic.ttf",
        "Fusion Pixel 12px" to "/fonts/fusion-pixel-12px-subset.ttf",
        "Ark Pixel 12px" to "/fonts/ark-pixel-12px-subset.ttf",
    )
    for ((family, path) in fonts) {
        val bytes = DesktopWgpuWindow::class.java.getResourceAsStream(path)?.use { it.readBytes() } ?: continue
        check(host.registerFont(family, bytes)) { "注册字体 $family 失败：${host.lastError}" }
    }
}

/**
 * WAVE-18 `w18-wgpu-present` 实验开关：wgpu 帧呈现节拍策略（默认零变化）。
 *
 * 环境变量只在显式设置时改变策略；未设置 / 空串 / `auto` / `autovsync` 都归一到
 * [DesktopPresentMode.AUTO_VSYNC]，`KOTERA_WGPU_MAX_LATENCY` 为空归一到 2 —— 即原行为
 * （`crates/canvas/src/lib.rs:651-671` 的 `present_mode: AutoVsync` +
 * `desired_maximum_frame_latency: 2`）。非法值回退默认并收进
 * [DesktopWgpuPresentPolicy.warnings]（由窗口构造时写 stderr）。
 *
 * 本段是纯函数，不依赖 wgpu：surface capabilities 由调用方（Rust canvas
 * `Surface::get_capabilities(&adapter).present_modes`）给出。实际写入 surface config
 * 由 Rust canvas `from_window` / `from_raw_handle` 完成（同一套 env 解析与 caps 回退），
 * 并向 stderr 打印最终生效的 `[canvas] present_mode=<最终值> max_latency=<n>`。
 */
internal enum class DesktopPresentMode(val token: String, val wgpuName: String) {
    AUTO_VSYNC("autovsync", "AutoVsync"),
    AUTO_NO_VSYNC("autonovsync", "AutoNoVsync"),
    FIFO("fifo", "Fifo"),
    FIFO_RELAXED("fiforelaxed", "FifoRelaxed"),
    IMMEDIATE("immediate", "Immediate"),
    MAILBOX("mailbox", "Mailbox"),
    ;

    companion object {
        /** 缺省档：wgpu `AutoVsync`（内部优先 FifoRelaxed，再 Fifo）。 */
        val DEFAULT: DesktopPresentMode = AUTO_VSYNC

        /** 解析 env token；空 / `auto` 都落 AutoVsync；不认识返回 null。大小写与首尾空白容忍。 */
        fun fromToken(raw: String?): DesktopPresentMode? = when (raw?.trim()?.lowercase()) {
            null, "", "auto", "autovsync" -> AUTO_VSYNC
            "autonovsync" -> AUTO_NO_VSYNC
            "fifo" -> FIFO
            "fiforelaxed" -> FIFO_RELAXED
            "immediate" -> IMMEDIATE
            "mailbox" -> MAILBOX
            else -> null
        }
    }
}

/** 期望最大在途帧数缺省值（与 canvas 原值 `desired_maximum_frame_latency: 2` 一致）。 */
internal const val DESKTOP_WGPU_DEFAULT_MAX_LATENCY: Int = 2

/** `KOTERA_WGPU_MAX_LATENCY` 允许范围（wgpu 语义 1..3）。 */
internal val DESKTOP_WGPU_MAX_LATENCY_RANGE: IntRange = 1..3

/** 解析后的实验开关（默认档 = AutoVsync + 2）。 */
internal data class DesktopWgpuPresentPolicy(
    val mode: DesktopPresentMode,
    val maxLatency: Int,
    val warnings: List<String>,
)

/** 从环境变量表解析（纯函数；窗口在 init 传 `System.getenv()`，测试传字面 map）。 */
internal fun desktopWgpuPresentPolicyFromEnv(env: Map<String, String>): DesktopWgpuPresentPolicy =
    parseDesktopWgpuPresentPolicy(
        rawMode = env["KOTERA_WGPU_PRESENT_MODE"],
        rawLatency = env["KOTERA_WGPU_MAX_LATENCY"],
    )

/** 解析两个环境变量原始串；非法值一律回退默认并记 warning，不抛异常。 */
internal fun parseDesktopWgpuPresentPolicy(
    rawMode: String?,
    rawLatency: String?,
): DesktopWgpuPresentPolicy {
    val warnings = ArrayList<String>()
    val modeText = rawMode?.trim()
    val mode = DesktopPresentMode.fromToken(modeText) ?: run {
        warnings += "KOTERA_WGPU_PRESENT_MODE='${modeText ?: ""}' 非法（允许 auto|autovsync|autonovsync|" +
            "fifo|fiforelaxed|immediate|mailbox），回退 AutoVsync"
        DesktopPresentMode.DEFAULT
    }
    val latencyText = rawLatency?.trim()
    val latency = if (latencyText.isNullOrEmpty()) {
        DESKTOP_WGPU_DEFAULT_MAX_LATENCY
    } else {
        val parsed = latencyText.toIntOrNull()
        if (parsed != null && parsed in DESKTOP_WGPU_MAX_LATENCY_RANGE) {
            parsed
        } else {
            warnings += "KOTERA_WGPU_MAX_LATENCY='$latencyText' 非法（允许 1..3），" +
                "回退 $DESKTOP_WGPU_DEFAULT_MAX_LATENCY"
            DESKTOP_WGPU_DEFAULT_MAX_LATENCY
        }
    }
    return DesktopWgpuPresentPolicy(mode = mode, maxLatency = latency, warnings = warnings)
}

/** capabilities 回退决策结果（effective 即最终应写入 surface config 的 present_mode）。 */
internal data class DesktopPresentResolution(
    val requested: DesktopPresentMode,
    val effective: DesktopPresentMode,
    val fallback: Boolean,
    val caps: Set<DesktopPresentMode>,
    val note: String?,
)

/**
 * 按 surface capabilities 选择最终 present mode：
 * - `AutoVsync` / `AutoNoVsync` 在 wgpu 里恒可用（wgpu 自身回退），不查 caps；
 * - 其余模式必须出现在 caps 里，否则回退 `AutoVsync`（不是 Fifo：AutoVsync 让 wgpu 在
 *   FifoRelaxed / Fifo 间自选，与默认路径完全一致），并带 note 供 stderr 标明。
 */
internal fun resolveDesktopPresentMode(
    requested: DesktopPresentMode,
    capabilities: Collection<DesktopPresentMode>,
): DesktopPresentResolution {
    val caps = capabilities.toSet()
    val autoMode = requested == DesktopPresentMode.AUTO_VSYNC || requested == DesktopPresentMode.AUTO_NO_VSYNC
    if (autoMode || requested in caps) {
        return DesktopPresentResolution(
            requested = requested,
            effective = requested,
            fallback = false,
            caps = caps,
            note = null,
        )
    }
    return DesktopPresentResolution(
        requested = requested,
        effective = DesktopPresentMode.AUTO_VSYNC,
        fallback = true,
        caps = caps,
        note = "${requested.wgpuName} 不在 surface caps ${caps.map { it.wgpuName }}，回退 AutoVsync",
    )
}

/**
 * stderr 单行格式（stdout 不动）。`resolution == null` 表示当前 Kotlin 壳拿不到 caps，
 * 此时字段名用 `present_mode_requested` / `max_latency_requested` 并附
 * `actual_selection=canvas-stderr`，如实区分「请求值」与 Rust canvas 打印的「最终值」；
 * 上层拿到 capabilities 时传 [resolveDesktopPresentMode] 的结果即可输出
 * `present_mode=<最终值>`。
 */
internal fun formatDesktopWgpuPresentLog(
    policy: DesktopWgpuPresentPolicy,
    resolution: DesktopPresentResolution?,
): String = buildString {
    append("[desktop-wgpu] ")
    if (resolution == null) {
        append("present_mode_requested=").append(policy.mode.wgpuName)
        append(" max_latency_requested=").append(policy.maxLatency)
        append(" actual_selection=canvas-stderr")
    } else {
        append("present_mode=").append(resolution.effective.wgpuName)
        append(" max_latency=").append(policy.maxLatency)
        append(" requested=").append(policy.mode.wgpuName)
        append(" caps_fallback=").append(if (resolution.fallback) "yes" else "no")
        if (resolution.note != null) append(" note=").append(resolution.note)
    }
    for (w in policy.warnings) append(" warning=").append(w)
}
