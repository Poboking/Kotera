package com.kotera.port.desktop

import com.kotera.port.render.GlyphKey
import com.kotera.port.render.glyph.CellMetrics
import com.kotera.port.render.ir.FrameImages
import com.kotera.port.render.ir.FrameIrEncoder
import com.kotera.port.render.ir.SceneText
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.security.MessageDigest
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 桌面进程内 C ABI v2（`kotera_host_ffi`）的验收用例：
 * 1. 同一帧重放两次，离屏读回 sha256 必须相同；
 * 2. 离屏底色像素 = 帧里的背景色（证明 FrameIR 真的到了 Rust canvas）；
 * 3. ABI 版本与 JNA 结构体尺寸（48 / 76）与 `kotera_host.h` 一致；
 * 4. 输入事件逐字段往返（含 TEXT 的 UTF-8）；
 * 5. 窗口档仅在 `-Dkotera.window.test=1` 且有桌面时跑（CI 无显示器不误报）。
 */
class DesktopFfiTest {

    private fun sha(rgba: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(rgba).joinToString("") { "%02x".format(it) }

    /** 原生 C ABI 库未随公开仓提供时跳过 FFI 用例，避免 CI 因缺少本机 DLL 误报。 */
    private fun requireFfi() {
        val available = try {
            DesktopFfiLoader.get()
            true
        } catch (_: Throwable) {
            false
        }
        assumeTrue(available, "kotera_host_ffi native library unavailable")
    }

    @Test
    fun ffiIsAbiV2WithExpectedStructSizes() {
        requireFfi()
        assertEquals(0x00020000, KOTERA_HOST_ABI_VERSION)
        assertEquals(KOTERA_HOST_ABI_VERSION, DesktopFfiLoader.get().abiVersion(), "库不是 ABI v2")
        // JNA 自己算出的布局必须与 C 头文件一致（头文件里有同名 _Static_assert）。
        assertEquals(48, KoteraSurfaceDesc().size(), "KoteraSurfaceDesc 尺寸漂移")
        assertEquals(76, KoteraInputEvent().size(), "KoteraInputEvent 尺寸漂移")
        assertEquals(76, KoteraInputEvent.pointer(KoteraInputKind.POINTER_DOWN, 0f, 0f).structSize)
        assertEquals(
            416,
            KoteraFrameStats.create().size(),
            "KoteraFrameStats 尺寸漂移（128 旧前缀 + 淘汰回执 272 + 文字效果尾 16）",
        )
    }

    private fun redFrame(w: Int, h: Int): ByteArray {
        val metrics = CellMetrics(requestedFontPixelSize = 16, requestedLineHeight = 16)
        return FrameIrEncoder(w, h, metrics, { 0 }, { _, _ -> null })
            .encode(emptyList(), generation = 1, backgroundColor = 0xFFFF0000.toInt())
    }

    @Test
    fun offscreenReplayIsDeterministic() {
        requireFfi()
        val w = 32
        val h = 16
        val frame = redFrame(w, h)
        val a: ByteArray
        val b: ByteArray
        DesktopWgpuHost.offscreen(w, h).use { host ->
            assertTrue(host.render(frame), "首次渲染：${host.lastError}")
            a = host.readRgba()
            assertTrue(host.render(frame), "重放渲染：${host.lastError}")
            b = host.readRgba()
        }
        assertEquals(a.size, w * h * 4)
        assertEquals(sha(a), sha(b), "同帧两次读回不一致")
        // 中心像素 = 背景红（FrameIR 的整屏底色命令确实到了 GPU）
        val p = (h / 2 * w + w / 2) * 4
        assertEquals(255, a[p].toInt() and 0xFF, "R")
        assertEquals(0, a[p + 1].toInt() and 0xFF, "G")
        assertEquals(0, a[p + 2].toInt() and 0xFF, "B")
        assertEquals(255, a[p + 3].toInt() and 0xFF, "A")
    }

    @Test
    fun textReplayIsDeterministic() {
        requireFfi()
        val w = 128
        val h = 64
        val metrics = CellMetrics(requestedFontPixelSize = 18, requestedLineHeight = 18)
        val run = SceneText(
            glyphs = "eraTW 中文".map { GlyphKey("MS Gothic", 0, it.code, 18) },
            originX = 4f,
            rowTopPx = 8f,
            colorArgb = 0xFFFFFFFF.toInt(),
            z = 0,
        )
        val frame = FrameIrEncoder(w, h, metrics, { 0 }, { _, _ -> null }).encode(
            commands = emptyList(),
            generation = 1,
            backgroundColor = 0xFF000000.toInt(),
            images = FrameImages(texts = listOf(run)),
        )
        val a: ByteArray
        val b: ByteArray
        DesktopWgpuHost.offscreen(w, h).use { host ->
            registerBundledFonts(host)
            assertTrue(host.render(frame), "文本帧首次渲染：${host.lastError}")
            a = host.readRgba()
            assertTrue(host.render(frame), "文本帧重放：${host.lastError}")
            b = host.readRgba()
        }
        assertEquals(sha(a), sha(b), "文本同帧两次读回不一致")
        assertTrue(a.any { (it.toInt() and 0xFF) != 0 }, "文本帧必须至少画出非黑像素")
    }

    @Test
    fun inputCallbackRoundTripThroughCApi() {
        requireFfi()
        val w = 32
        val h = 16
        DesktopWgpuHost.offscreen(w, h).use { host ->
            val seen = ArrayList<Triple<Float, Float, Int>>()
            assertTrue(
                host.setInputCallback { _, ev ->
                    if (ev != null) {
                        ev.read()
                        seen.add(Triple(ev.x, ev.y, ev.buttons))
                    }
                },
                "注册输入回调失败：${host.lastError}",
            )
            val ev = KoteraInputEvent.pointer(KoteraInputKind.POINTER_DOWN, 7f, 9f, buttons = 1)
            assertTrue(host.dispatchInput(ev), "派发输入失败：${host.lastError}")
            assertEquals(listOf(Triple(7f, 9f, 1)), seen, "C ABI 输入回调没有按原值回来")
        }
    }

    @Test
    fun textEventCarriesUtf8ThroughCApi() {
        requireFfi()
        val w = 16
        val h = 8
        DesktopWgpuHost.offscreen(w, h).use { host ->
            val texts = ArrayList<String>()
            assertTrue(
                host.setInputCallback { _, ev ->
                    if (ev != null) {
                        ev.read()
                        if (ev.kind == KoteraInputKind.TEXT) {
                            texts.add(String(ev.text, 0, ev.textLen, Charsets.UTF_8))
                        }
                    }
                },
                "注册输入回调失败：${host.lastError}",
            )
            for (ch in "中文\n") {
                assertTrue(host.dispatchInput(KoteraInputEvent.text(ch.toString())), "${host.lastError}")
            }
            assertEquals(listOf("中", "文", "\n"), texts, "TEXT 事件的 UTF-8 字节没有原样回来")
        }
    }

    @Test
    fun hostCloseIsIdempotentAndRejectsPostCloseCalls() {
        requireFfi()
        val w = 32
        val h = 16
        val frame = redFrame(w, h)
        val host = DesktopWgpuHost.offscreen(w, h)
        assertTrue(host.render(frame), "首次渲染：${host.lastError}")
        host.close()
        host.close() // 第二次关闭必须无副作用，不能再 free 同一句柄
        assertTrue(host.isClosed, "关闭后 isClosed 应为 true")
        assertFalse(host.render(frame), "关闭后 render 必须失败")
        assertTrue(host.lastError?.contains("已关闭") == true, "关闭后错误文案应说明已关闭：${host.lastError}")
        assertTrue(host.readRgba().isEmpty(), "关闭后 readRgba 必须返回空")
        assertFalse(host.resize(64, 64), "关闭后 resize 必须失败")
        assertFalse(host.uploadKtx2(1L, 1, ByteArray(0)), "关闭后 uploadKtx2 必须失败")
        assertFalse(host.dispatchInput(KoteraInputEvent.pointer(KoteraInputKind.POINTER_DOWN, 1f, 2f)), "关闭后 dispatchInput 必须失败")
        assertFalse(host.registerFont("x", ByteArray(0)), "关闭后 registerFont 必须失败")
        assertFalse(host.setInputCallback { _, _ -> }, "关闭后 setInputCallback 必须失败")
    }

    @Test
    fun concurrentRenderAndCloseNeverTouchFreedHandle() {
        requireFfi()
        val w = 32
        val h = 16
        val frame = redFrame(w, h)
        repeat(10) { round ->
            val host = DesktopWgpuHost.offscreen(w, h)
            val start = CountDownLatch(1)
            val stop = AtomicBoolean(false)
            val errors = ConcurrentLinkedQueue<Throwable>()
            val workers = (1..2).map {
                Thread {
                    try {
                        start.await()
                        while (!stop.get()) {
                            val rendered = host.render(frame)
                            if (!rendered && host.lastError?.contains("已关闭") != true) {
                                errors.add(AssertionError("round=$round render 失败但非已关闭：${host.lastError}"))
                            }
                            val px = host.readRgba()
                            if (px.isNotEmpty() && px.size != w * h * 4) {
                                errors.add(AssertionError("round=$round 读回字节数异常：${px.size}"))
                            }
                            if (px.isEmpty() && host.lastError?.contains("已关闭") != true) {
                                errors.add(AssertionError("round=$round readRgba 空但非已关闭：${host.lastError}"))
                            }
                        }
                    } catch (t: Throwable) {
                        errors.add(t)
                    }
                }.also { it.start() }
            }
            val closer = Thread {
                try {
                    start.await()
                    host.close()
                    host.close()
                } catch (t: Throwable) {
                    errors.add(t)
                }
            }.also { it.start() }
            start.countDown()
            closer.join(5000)
            stop.set(true)
            workers.forEach { it.join(5000) }
            assertFalse(closer.isAlive, "round=$round close 超时未返回")
            workers.forEach { assertFalse(it.isAlive, "round=$round 渲染/读回线程超时未退出") }
            assertTrue(errors.isEmpty(), "round=$round 并发关闭出现异常：${errors.toList()}")
            assertFalse(host.render(frame), "round=$round 关闭后 render 必须失败")
            assertTrue(host.readRgba().isEmpty(), "round=$round 关闭后 readRgba 必须为空")
            assertTrue(host.isClosed, "round=$round 关闭后 isClosed 应为 true")
        }
    }

    @Test
    fun windowCloseEventReleasesHostBeforeDispose() {
        val enabled = System.getProperty("kotera.window.test") ?: System.getenv("KOTERA_WINDOW_TEST")
        assumeTrue(enabled == "1", "无桌面/未显式开启窗口用例")
        val w = 64
        val h = 32
        val frame = redFrame(w, h)
        val win = DesktopWgpuWindow(w, h, "kotera-close-race-test")
        try {
            assertTrue(win.present(frame), "窗口 present：${win.lastError}")
            val stop = AtomicBoolean(false)
            val errors = ConcurrentLinkedQueue<Throwable>()
            val pump = Thread {
                try {
                    while (!stop.get()) {
                        val requested = win.requestCapture()
                        if (!requested && win.lastError?.contains("已关闭") != true) {
                            errors.add(AssertionError("关闭窗口期间 requestCapture 失败但非已关闭：${win.lastError}"))
                        }
                        val rendered = win.present(frame)
                        if (!rendered && win.lastError?.contains("已关闭") != true) {
                            errors.add(AssertionError("关闭窗口期间 present 失败但非已关闭：${win.lastError}"))
                        }
                        val px = win.readRgba()
                        if (px.isNotEmpty() && px.size != w * h * 4) {
                            errors.add(AssertionError("窗口读回字节数异常：${px.size}"))
                        }
                    }
                } catch (t: Throwable) {
                    errors.add(t)
                }
            }
            pump.start()
            Thread.sleep(30)
            val (closed, displayable) = triggerWindowClosingForTest(win)
            stop.set(true)
            pump.join(5000)
            assertFalse(pump.isAlive, "窗口关闭后泵线程超时未退出")
            assertTrue(errors.isEmpty(), "窗口关闭竞态出现异常：${errors.toList()}")
            assertTrue(closed, "windowClosing 未释放宿主")
            assertFalse(displayable, "windowClosing 后窗口未 dispose")
            assertFalse(win.present(frame), "关闭后 present 必须失败")
            assertTrue(win.lastError?.contains("已关闭") == true, "关闭后错误文案应说明已关闭：${win.lastError}")
            assertTrue(win.readRgba().isEmpty(), "关闭后 readRgba 必须为空")
            win.close()
            win.close()
        } finally {
            win.close()
        }
    }

    @Test
    fun windowClickAndResizeKeepCanvasHitStable() {
        val enabled = System.getProperty("kotera.window.test") ?: System.getenv("KOTERA_WINDOW_TEST")
        assumeTrue(enabled == "1", "无桌面/未显式开启窗口用例")
        val taps = ArrayList<Triple<Int, Int, Int>>()
        DesktopWgpuWindow(
            64, 32, "kotera-hit-test",
            callbacks = DesktopInputCallbacks(onTap = { x, y, _ -> taps.add(Triple(x, y, 1)) }, onText = {}),
        )
            .use { win ->
                val canvas = 32 to 16
                fun clickCanvas(): Pair<Int, Int> {
                    val (sw, sh) = win.surfaceSizeForTest()
                    val f = com.kotera.port.render.jvm.Framing.fit(sw, sh, 64, 32)
                    val wx = (f.offsetX + (canvas.first + 0.5f) * f.scale).toInt()
                    val wy = (f.offsetY + (canvas.second + 0.5f) * f.scale).toInt()
                    win.dispatchTestClick(wx, wy)
                    // 非 100% 缩放：整数逻辑窗像素反解后的画布坐标为期望值。
                    val p = f.toCanvas(wx.toFloat(), wy.toFloat())!!
                    return p.intX to p.intY
                }
                val first = clickCanvas()
                assertTrue(
                    kotlin.math.abs(first.first - canvas.first) <= 1 &&
                        kotlin.math.abs(first.second - canvas.second) <= 1,
                    "窗口点击没有落到画布坐标：expected=$canvas actual=$first",
                )
                assertEquals(first, taps.last().first to taps.last().second, "窗口点击回调与 Framing 反解不一致")

                win.resizeForTest(128, 128)
                val after = clickCanvas()
                assertTrue(
                    kotlin.math.abs(after.first - first.first) <= 1 &&
                        kotlin.math.abs(after.second - first.second) <= 1,
                    "缩放后同一画布点必须仍命中同一坐标（±1 像素取整）：before=$first after=$after",
                )
                assertEquals(after, taps.last().first to taps.last().second, "缩放后回调坐标必须一致")

                val (sw, sh) = win.surfaceSizeForTest()
                val f = com.kotera.port.render.jvm.Framing.fit(sw, sh, 64, 32)
                if (f.offsetY > 2f) {
                    win.dispatchTestClick(sw / 2, 0)
                    assertEquals(-1 to -1, taps.last().first to taps.last().second, "letterbox 空白必须按空白处理")
                }
            }
    }

    @Test
    fun keyboardInputReachesWindowHostInput() {
        val enabled = System.getProperty("kotera.window.test") ?: System.getenv("KOTERA_WINDOW_TEST")
        assumeTrue(enabled == "1", "无桌面/未显式开启窗口用例")
        val texts = ArrayList<String>()
        DesktopWgpuWindow(
            64, 32, "kotera-input-test",
            callbacks = DesktopInputCallbacks(onTap = { _, _, _ -> }, onText = { texts.add(it) }),
        )
            .use { win ->
                win.dispatchTestText("abc\n")
                assertEquals(listOf("abc"), texts, "键盘文本没有经 C ABI 回到 HostInput")
            }
    }

    @Test
    fun windowPointerMoveWheelAndPageKeysReachHostInput() {
        val enabled = System.getProperty("kotera.window.test") ?: System.getenv("KOTERA_WINDOW_TEST")
        assumeTrue(enabled == "1", "无桌面/未显式开启窗口用例")
        val pointers = ArrayList<Pair<Int, Int>>()
        val scrolls = ArrayList<Int>()
        val skips = ArrayList<String>()
        val texts = ArrayList<String>()
        DesktopWgpuWindow(
            64, 32, "kotera-wheel-test",
            callbacks = DesktopInputCallbacks(
                onTap = { _, _, _ -> },
                onPointer = { x, y -> pointers.add(x to y) },
                onScroll = { rows -> scrolls.add(rows) },
                onText = { text -> texts.add(text) },
                onSkip = { text -> skips.add(text) },
            ),
        )
            .use { win ->
                val (sw, sh) = win.surfaceSizeForTest()
                val f = com.kotera.port.render.jvm.Framing.fit(sw, sh, 64, 32)
                val wx = (f.offsetX + 20.5f * f.scale).toInt()
                val wy = (f.offsetY + 10.5f * f.scale).toInt()
                win.dispatchTestEvent(KoteraInputEvent.pointer(KoteraInputKind.POINTER_MOVE, wx.toFloat(), wy.toFloat()))
                val exp = f.toCanvas(wx.toFloat(), wy.toFloat())!!
                assertEquals(exp.intX to exp.intY, pointers.last(), "鼠标移动必须逆变换到画布坐标")
                win.dispatchTestEvent(KoteraInputEvent.wheel(wx.toFloat(), wy.toFloat(), 0f, 1f))
                assertEquals(listOf(1), scrolls, "滚轮下滚一格 = +1 行")
                win.dispatchTestEvent(KoteraInputEvent.wheel(wx.toFloat(), wy.toFloat(), 0f, -2f))
                assertEquals(listOf(1, -1), scrolls, "滚轮上滚一格 = -1 行")
                win.dispatchTestEvent(KoteraInputEvent.wheel(wx.toFloat(), wy.toFloat(), 0f, 0f))
                assertEquals(listOf(1, -1), scrolls, "滚轮 0 不滚")
                val pageDown = KoteraInputEvent.key(KoteraInputKind.KEY_DOWN, java.awt.event.KeyEvent.VK_PAGE_DOWN)
                win.dispatchTestEvent(pageDown)
                val pageUp = KoteraInputEvent.key(KoteraInputKind.KEY_DOWN, java.awt.event.KeyEvent.VK_PAGE_UP)
                win.dispatchTestEvent(pageUp)
                val esc = KoteraInputEvent.key(KoteraInputKind.KEY_DOWN, java.awt.event.KeyEvent.VK_ESCAPE)
                win.dispatchTestEvent(esc)
                assertEquals(listOf(1, -1, 10, -10), scrolls, "PageDown/PageUp = ±10 行，其余键不滚")
                assertEquals(listOf(""), skips, "Esc 必须经 C ABI 回到 skip 回调")
                // 特殊键光标编辑也须经窗口壳到 HostInput：ab + Left + X + Enter = aXb。
                win.dispatchTestText("ab")
                win.dispatchTestEvent(KoteraInputEvent.key(KoteraInputKind.KEY_DOWN, java.awt.event.KeyEvent.VK_LEFT))
                win.dispatchTestText("X\n")
                assertEquals(listOf("aXb"), texts, "方向键必须把光标传给 HostInput")
            }
    }

    @Test
    fun windowPresentAndCapture() {
        val enabled = System.getProperty("kotera.window.test") ?: System.getenv("KOTERA_WINDOW_TEST")
        assumeTrue(enabled == "1", "无桌面/未显式开启窗口用例")
        val w = 64
        val h = 32
        val frame = redFrame(w, h)
        val offRgba: ByteArray
        DesktopWgpuHost.offscreen(w, h).use { off ->
            assertTrue(off.render(frame), "离屏渲染：${off.lastError}")
            offRgba = off.readRgba()
        }
        DesktopWgpuWindow(w, h, "kotera-ffi-test").use { win ->
            assertTrue(win.present(frame), "窗口 present：${win.lastError}")
            assertTrue(win.readRgba().isEmpty(), "未显式请求 capture 时不应有读回帧")
            assertTrue(win.requestCapture(), "请求抓帧失败：${win.lastError}")
            assertTrue(win.present(frame), "带 capture 的窗口 present：${win.lastError}")
            val rgba = win.readRgba()
            assertFalse(rgba.isEmpty(), "窗口 capture 为空：${win.lastError}")
            assertEquals(w * h * 4, rgba.size)
            assertEquals(sha(offRgba), sha(rgba), "窗口档与离屏档像素不一致")
            assertTrue(win.present(frame), "无 capture 的后续 present：${win.lastError}")
            assertTrue(win.readRgba().isEmpty(), "capture 请求只应对下一次提交生效")
        }
    }
}
