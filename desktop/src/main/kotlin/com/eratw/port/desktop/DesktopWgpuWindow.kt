package com.eratw.port.desktop

import com.sun.jna.Native
import com.eratw.port.render.jvm.Framing
import com.eratw.port.render.jvm.HostInput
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

/**
 * 桌面薄壳：AWT 顶层窗口 + 一个 heavyweight `java.awt.Canvas` 的 HWND，交给 Rust 宿主
 * 用 `wgpu::rwh::RawWindowHandle::Win32` 建 surface。窗口/句柄生命周期归本类，Rust 只借用。
 *
 * 只做三件事：Surface、生命周期、把 FrameIR 字节喂给 C ABI。没有任何渲染策略。
 *
 * ## 输入回流（W8-c / ABI v2）
 *
 * AWT 事件先装成 `EratwInputEvent` 经 `eratw_host_dispatch_input` 回送，Rust 侧原样交给
 * JNA 回调，再由本类回译成 [HostInput]：指针按下/移动 → `click`/`move`（按 [Framing]
 * 逆变换），滚轮 → `wheel`，PageUp/PageDown → `specialKey`，`TEXT` → `keyChar`。
 * 其余事件（UP / CANCEL / KEY_UP / FOCUS / BACK）本路不产语义。
 */
internal class DesktopWgpuWindow(
    private val width: Int,
    private val height: Int,
    title: String = "eratw",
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
        )
    }

    init {
        // WAVE-18 w18-wgpu-present：环境开关策略解析 + stderr 记录（未设置 = AutoVsync / 2，零行为变化）。
        // 实际写入 surface config 在 Rust canvas 完成，由 canvas 另印 `[canvas] present_mode=...`。
        val presentPolicy = desktopWgpuPresentPolicyFromEnv(System.getenv())
        System.err.println(formatDesktopWgpuPresentLog(presentPolicy, resolution = null))
        SwingUtilities.invokeAndWait {
            surface.background = Color.BLACK
            surface.ignoreRepaint = true
            surface.preferredSize = java.awt.Dimension(width, height)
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
        registerBundledFonts(host)
        installInput()
    }

    /** 当前客户区尺寸（输入逆变换用；不得用窗口外框尺寸）。 */
    private fun currentFraming(): Framing = Framing.fit(surface.width, surface.height, width, height)

    private fun installInput() {
        val inp = input ?: return
        host.setInputCallback { _, ev ->
            val e = ev ?: return@setInputCallback
            // JNA 已按 `EratwInputEvent` 读好结构；这里只做「结构体 → HostInput」的映射。
            e.read()
            when (e.kind) {
                EratwInputKind.POINTER_DOWN ->
                    inp.click(e.x.toInt(), e.y.toInt(), hostButton(e.buttons))
                EratwInputKind.POINTER_MOVE -> inp.move(e.x.toInt(), e.y.toInt())
                EratwInputKind.WHEEL -> inp.wheel(e.deltaY.toInt())
                EratwInputKind.KEY_DOWN -> inp.specialKey(e.keycode)
                EratwInputKind.TEXT -> {
                    val text = String(e.text, 0, e.textLen, Charsets.UTF_8)
                    for (ch in text) inp.keyChar(ch)
                }
                // UP / CANCEL / KEY_UP / FOCUS / BACK：本路不产语义。
                else -> Unit
            }
        }
        surface.addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                host.dispatchInput(
                    EratwInputEvent.pointer(
                        EratwInputKind.POINTER_DOWN,
                        e.x.toFloat(),
                        e.y.toFloat(),
                        buttons = buttonsOf(e),
                    ),
                )
            }

            override fun mouseReleased(e: MouseEvent) {
                // 抬起也照实回送（桌面侧当前只用按下），保证事件流不丢形状。
                host.dispatchInput(
                    EratwInputEvent.pointer(
                        EratwInputKind.POINTER_UP,
                        e.x.toFloat(),
                        e.y.toFloat(),
                        buttons = buttonsOf(e),
                    ),
                )
            }
        })
        surface.addMouseMotionListener(object : MouseMotionAdapter() {
            override fun mouseMoved(e: MouseEvent) {
                host.dispatchInput(
                    EratwInputEvent.pointer(EratwInputKind.POINTER_MOVE, e.x.toFloat(), e.y.toFloat()),
                )
            }

            override fun mouseDragged(e: MouseEvent) {
                host.dispatchInput(
                    EratwInputEvent.pointer(EratwInputKind.POINTER_MOVE, e.x.toFloat(), e.y.toFloat()),
                )
            }
        })
        surface.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                // 语义键（翻页/取消/光标/历史/删除）走特殊键通道；文本与 Enter/Backspace 走 keyTyped。
                if (e.keyCode in SPECIAL_KEY_CODES) {
                    host.dispatchInput(EratwInputEvent.key(EratwInputKind.KEY_DOWN, e.keyCode))
                }
            }

            override fun keyTyped(e: KeyEvent) {
                // 每个字符都经 C ABI 回送；行缓冲与 Enter 语义在 HostInput，不在窗口壳。
                host.dispatchInput(EratwInputEvent.text(e.keyChar.toString()))
            }
        })
        surface.addMouseWheelListener(MouseWheelListener { e: MouseWheelEvent ->
            host.dispatchInput(
                EratwInputEvent.wheel(e.x.toFloat(), e.y.toFloat(), 0f, e.wheelRotation.toFloat()),
            )
        })
        surface.addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent) {
                host.resize(surface.width.coerceAtLeast(1), surface.height.coerceAtLeast(1))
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
            EratwInputEvent.pointer(EratwInputKind.POINTER_DOWN, x.toFloat(), y.toFloat(), buttons = 1),
        )
        check(ok) { "input dispatch failed: $lastError" }
    }

    /** 测试缝：投递一条任意输入事件（与用户事件同走 C ABI 回送路径）；移动/滚轮/翻页键各取对应工厂。 */
    internal fun dispatchTestEvent(ev: EratwInputEvent) {
        check(host.dispatchInput(ev)) { "input dispatch failed: $lastError" }
    }

    internal fun dispatchTestText(text: String) {
        for (ch in text) {
            check(host.dispatchInput(EratwInputEvent.text(ch.toString()))) {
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
        // 真游戏现场的 `.fir` 逐帧覆盖写（留最后一帧）：`eratw-desktop --fir <dump> --offscreen`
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
    fun lastStats(): EratwFrameStats? = host.lastStats()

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
        if (first) {
            if (SwingUtilities.isEventDispatchThread()) {
                frame.dispose()
            } else {
                SwingUtilities.invokeLater { frame.dispose() }
            }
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

        /** `buttons` 位：bit0=左, bit1=右, bit2=中（与 `EratwInputEvent.buttons` 同义）。 */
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
)

/** 仅测试用：投递一次与用户点 X 同路径的 WINDOW_CLOSING 事件（EDT 同步跑完），返回 (宿主已关, 窗口仍可显示)。 */
internal fun triggerWindowClosingForTest(win: DesktopWgpuWindow): Pair<Boolean, Boolean> {
    SwingUtilities.invokeAndWait {
        win.frame.dispatchEvent(WindowEvent(win.frame, WindowEvent.WINDOW_CLOSING))
    }
    return win.backend.isClosed to win.frame.isDisplayable
}

/** 随包字体：族名是 `GlyphKey.fontName` 的原名，必须与绘制侧一致。 */
internal fun registerBundledFonts(host: DesktopWgpuHost) {
    val fonts = listOf(
        "Saitamaar" to "/fonts/eratw-aa-subset.ttf",
        "MS Gothic" to "/fonts/eratw-gothic-subset.ttf",
        // 中文翻译用字不在两款日文字体里；OFL 简体中文回退只裁缺口码位。
        "Noto Sans SC" to "/fonts/eratw-han-subset.otf",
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
 * [DesktopPresentMode.AUTO_VSYNC]，`ERATW_WGPU_MAX_LATENCY` 为空归一到 2 —— 即原行为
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

/** `ERATW_WGPU_MAX_LATENCY` 允许范围（wgpu 语义 1..3）。 */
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
        rawMode = env["ERATW_WGPU_PRESENT_MODE"],
        rawLatency = env["ERATW_WGPU_MAX_LATENCY"],
    )

/** 解析两个环境变量原始串；非法值一律回退默认并记 warning，不抛异常。 */
internal fun parseDesktopWgpuPresentPolicy(
    rawMode: String?,
    rawLatency: String?,
): DesktopWgpuPresentPolicy {
    val warnings = ArrayList<String>()
    val modeText = rawMode?.trim()
    val mode = DesktopPresentMode.fromToken(modeText) ?: run {
        warnings += "ERATW_WGPU_PRESENT_MODE='${modeText ?: ""}' 非法（允许 auto|autovsync|autonovsync|" +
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
            warnings += "ERATW_WGPU_MAX_LATENCY='$latencyText' 非法（允许 1..3），" +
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
