package com.kotera.port.desktop

import com.sun.jna.Callback
import com.sun.jna.FunctionMapper
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import com.sun.jna.Structure
import java.lang.reflect.Method

/**
 * `kotera_host.h`（C ABI v2）的 JNA 声明 —— 只做 FFI 桥，不参与任何渲染语义。
 *
 * C ABI 是唯一跨语言边界：iOS 用 cinterop、鸿蒙用 N-API、Android 用 JNI，各自声明同一组符号；
 * 本接口只服务 JVM 桌面壳。库名 `kotera_host_ffi`，可被 `-Dkotera.desktop.ffi` /
 * `KOTERA_DESKTOP_FFI` 覆盖成绝对路径。
 *
 * 三个接口按职责拆开（core / input / texture），与改前一致：同一份 `.dll`，不同关注点。
 */

/** 表面与帧（`kotera_host_create` / `submit_frame` / `read_pixels` / `register_font` 等）。 */
internal interface DesktopCoreFfi : Library {
    fun abiVersion(): Int

    fun create(desc: KoteraSurfaceDesc): Pointer?

    fun destroy(host: Pointer?)

    fun lastError(host: Pointer?): Pointer?

    fun lastErrorLen(host: Pointer?): Int

    fun registerFont(host: Pointer, family: ByteArray, familyLen: Long, ttf: ByteArray, ttfLen: Long): Int

    fun submitFrame(host: Pointer, frameIr: ByteArray, len: Long): Int

    fun requestCapture(host: Pointer): Int

    fun readPixels(host: Pointer, out: ByteArray, outLen: Long): Int

    fun resizeSurface(host: Pointer, width: Int, height: Int): Int

    /** 读最近一帧统计（含淘汰回执尾）；`out` 必须已分配并把 `structSize` 填成本 JVM 的 `size()`。 */
    fun lastStats(host: Pointer, out: KoteraFrameStats): Int

    /** 取最近一帧的分阶段计时探针（C ABI v2 增补；探针关闭时全零）。 */
    fun lastProbe(host: Pointer, out: KoteraHostProbe): Int
}

/** 输入回流：事件结构逐字段对齐 `KoteraInputEvent`，本层不做命中/坐标语义。 */
internal interface DesktopInputFfi : Library {
    fun setInputCallback(host: Pointer, cb: DesktopInputCallback?, user: Pointer?): Int

    fun dispatchInput(host: Pointer, ev: KoteraInputEvent): Int
}

/** 带外纹理上传；句柄即 `FrameIrIds.textureId`，名字只用于日志，不再跨 C ABI。 */
internal interface DesktopTextureFfi : Library {
    fun uploadKtx2(host: Pointer, handle: Long, generation: Int, ktx2: ByteArray, ktx2Len: Long): Int
}

/** C ABI 输入回调的 Kotlin 签名：`void (*)(void *user, const KoteraInputEvent *ev)`。 */
internal fun interface DesktopInputCallback : Callback {
    fun invoke(user: Pointer?, ev: KoteraInputEvent?)
}

// —— v2 常量：与 include/kotera_host.h 同值（漂移由 Rust 侧布局断言与 JNA 往返用例兜住） ——

/** `KOTERA_HOST_ABI_VERSION = (2 << 16) | 0`。 */
internal const val KOTERA_HOST_ABI_VERSION: Int = 0x0002_0000
internal const val KOTERA_HOST_ABI_MAJOR: Int = 2

/** `KoteraSurfaceKind`。 */
internal object KoteraSurface {
    const val OFFSCREEN: Int = 0
    const val WIN32: Int = 1
    const val ANDROID_NATIVE_WINDOW: Int = 2
}

/** `KoteraInputKind`。 */
internal object KoteraInputKind {
    const val POINTER_MOVE: Int = 0
    const val POINTER_DOWN: Int = 1
    const val POINTER_UP: Int = 2
    const val POINTER_CANCEL: Int = 3
    const val WHEEL: Int = 4
    const val KEY_DOWN: Int = 5
    const val KEY_UP: Int = 6
    const val TEXT: Int = 7
    const val FOCUS: Int = 8
    const val BACK: Int = 9
}

/** `KOTERA_INPUT_TEXT_CAP`：一个 TEXT 事件内联的 UTF-8 字节上限。 */
internal const val KOTERA_INPUT_TEXT_CAP: Int = 32

/**
 * `KoteraSurfaceDesc`：48 B。
 *
 * 只用工厂 [of] 构造：`structSize` 必须是本 JVM 上的 `size()`，不能手抄常量。
 */
@Structure.FieldOrder(
    "structSize",
    "abiVersion",
    "kind",
    "reserved",
    "widthPx",
    "heightPx",
    "scale",
    "window",
    "display",
)
internal class KoteraSurfaceDesc : Structure() {
    @JvmField
    var structSize: Int = 0

    @JvmField
    var abiVersion: Int = 0

    @JvmField
    var kind: Int = 0

    @JvmField
    var reserved: Int = 0

    @JvmField
    var widthPx: Int = 0

    @JvmField
    var heightPx: Int = 0

    @JvmField
    var scale: Float = 1.0f

    @JvmField
    var window: Pointer? = null

    @JvmField
    var display: Pointer? = null

    companion object {
        fun of(kind: Int, width: Int, height: Int, window: Pointer? = null, display: Pointer? = null):
            KoteraSurfaceDesc {
            val desc = KoteraSurfaceDesc()
            desc.kind = kind
            desc.abiVersion = KOTERA_HOST_ABI_VERSION
            desc.widthPx = width
            desc.heightPx = height
            desc.scale = 1.0f
            desc.window = window
            desc.display = display
            // `struct_size` 由调用方填 sizeof：这里必须问 JNA 自己的布局，不许抄 48。
            desc.structSize = desc.size()
            return desc
        }
    }
}

/** `KoteraInputEvent`：76 B，`text` 在偏移 44。工厂负责把 `structSize` 填成本 JVM 的 `size()`。 */
@Structure.FieldOrder(
    "structSize",
    "kind",
    "x",
    "y",
    "deltaX",
    "deltaY",
    "buttons",
    "modifiers",
    "keycode",
    "focused",
    "textLen",
    "text",
)
internal class KoteraInputEvent : Structure() {
    @JvmField
    var structSize: Int = 0

    @JvmField
    var kind: Int = 0

    @JvmField
    var x: Float = 0f

    @JvmField
    var y: Float = 0f

    @JvmField
    var deltaX: Float = 0f

    @JvmField
    var deltaY: Float = 0f

    @JvmField
    var buttons: Int = 0

    @JvmField
    var modifiers: Int = 0

    @JvmField
    var keycode: Int = 0

    @JvmField
    var focused: Int = 0

    @JvmField
    var textLen: Int = 0

    @JvmField
    var text: ByteArray = ByteArray(KOTERA_INPUT_TEXT_CAP)

    companion object {
        /** 指针类事件（MOVE / DOWN / UP / CANCEL）：`buttons` 与 `modifiers` 按位传。 */
        fun pointer(kind: Int, x: Float, y: Float, buttons: Int = 0, modifiers: Int = 0):
            KoteraInputEvent {
            val ev = KoteraInputEvent()
            ev.kind = kind
            ev.x = x
            ev.y = y
            ev.buttons = buttons
            ev.modifiers = modifiers
            ev.structSize = ev.size()
            return ev
        }

        /** 滚轮：`deltaX/deltaY` 是逻辑像素，正 = 右/下。 */
        fun wheel(x: Float, y: Float, deltaX: Float, deltaY: Float, modifiers: Int = 0):
            KoteraInputEvent {
            val ev = pointer(KoteraInputKind.WHEEL, x, y, modifiers = modifiers)
            ev.deltaX = deltaX
            ev.deltaY = deltaY
            return ev
        }

        /** 非文本键（Enter/方向键/Back 等）；字符输入一律走 [text]。 */
        fun key(kind: Int, keycode: Int, modifiers: Int = 0): KoteraInputEvent {
            val ev = pointer(kind, 0f, 0f, modifiers = modifiers)
            ev.keycode = keycode
            return ev
        }

        /** `TEXT` 事件：UTF-8 超过 32 字节时按上限截断（分片是适配层职责）。 */
        fun text(value: String): KoteraInputEvent {
            val ev = pointer(KoteraInputKind.TEXT, 0f, 0f)
            val bytes = value.toByteArray(Charsets.UTF_8)
            val n = minOf(bytes.size, KOTERA_INPUT_TEXT_CAP)
            bytes.copyInto(ev.text, 0, 0, n)
            ev.textLen = n
            return ev
        }
    }
}

/** `KOTERA_MISSING_TEXTURE_IDS_CAP = 32`：`lastStats` 单帧回执最多带多少条缺纹理 id。 */
internal const val KOTERA_MISSING_TEXTURE_IDS_CAP: Int = 32

/**
 * `KoteraFrameStats`：416 B。前 128 B 是旧 v2 前缀（2 个 u32 + 15 个 u64 统计），
 * 之后是淘汰回执：`missing_texture_count`(u64) + 32×u64 id 表 + `missing_texture_ids_truncated`(u64)，
 * 末尾追加 `effect_runs` / `effect_fallbacks` 两个 u64 文字效果读数。
 * 工厂负责把 `structSize` 填成本 JVM 的 `size()`。
 */
@Structure.FieldOrder(
    "structSize",
    "abiVersion",
    "instances",
    "drawCalls",
    "instanceBytes",
    "cpuPrepareUs",
    "gpuFrameUs",
    "glyphUploads",
    "atlasFillBits",
    "imageBytes",
    "imageBaseBytes",
    "imagePeakBytes",
    "imageFallbacks",
    "fmtRgba8",
    "fmtEtc2",
    "fmtAstc",
    "fmtBc7",
    "missingTextureCount",
    "missingTextureIds",
    "missingTextureIdsTruncated",
    "effectRuns",
    "effectFallbacks",
)
internal class KoteraFrameStats : Structure() {

    @JvmField
    var structSize: Int = 0

    @JvmField
    var abiVersion: Int = 0

    @JvmField
    var instances: Long = 0

    @JvmField
    var drawCalls: Long = 0

    @JvmField
    var instanceBytes: Long = 0

    @JvmField
    var cpuPrepareUs: Long = 0

    @JvmField
    var gpuFrameUs: Long = 0

    @JvmField
    var glyphUploads: Long = 0

    @JvmField
    var atlasFillBits: Long = 0

    @JvmField
    var imageBytes: Long = 0

    @JvmField
    var imageBaseBytes: Long = 0

    @JvmField
    var imagePeakBytes: Long = 0

    @JvmField
    var imageFallbacks: Long = 0

    @JvmField
    var fmtRgba8: Long = 0

    @JvmField
    var fmtEtc2: Long = 0

    @JvmField
    var fmtAstc: Long = 0

    @JvmField
    var fmtBc7: Long = 0

    @JvmField
    var missingTextureCount: Long = 0

    @JvmField
    var missingTextureIds: LongArray = LongArray(KOTERA_MISSING_TEXTURE_IDS_CAP)

    @JvmField
    var missingTextureIdsTruncated: Long = 0

    @JvmField
    var effectRuns: Long = 0

    @JvmField
    var effectFallbacks: Long = 0

    companion object {
        /** 构造并把 `structSize` 设为本 JVM 上的结构尺寸。 */
        fun create(): KoteraFrameStats {
            val st = KoteraFrameStats()
            st.structSize = st.size()
            st.abiVersion = KOTERA_HOST_ABI_VERSION
            return st
        }
    }
}

/**
 * `KoteraHostProbe`：120 B，分阶段纳秒计时（`KOTERA_WGPU_PROBE=1` 才有非零值）。
 *
 * 字段序与 `crates/host-ffi/include/kotera_host.h` 一致；`structSize` 必须用 [of] 填本 JVM 的 `size()`。
 */
@Structure.FieldOrder(
    "structSize",
    "abiVersion",
    "decodeNs",
    "lockNs",
    "submitNs",
    "totalNs",
    "uploadNs",
    "buildNs",
    "targetNs",
    "renderNs",
    "presentNs",
    "captureNs",
    "captureCopyNs",
    "captureWaitNs",
    "captureSwizzleNs",
    "gpuWaitNs",
)
internal class KoteraHostProbe : Structure() {

    @JvmField
    var structSize: Int = 0

    @JvmField
    var abiVersion: Int = 0

    @JvmField
    var decodeNs: Long = 0

    @JvmField
    var lockNs: Long = 0

    @JvmField
    var submitNs: Long = 0

    @JvmField
    var totalNs: Long = 0

    @JvmField
    var uploadNs: Long = 0

    @JvmField
    var buildNs: Long = 0

    @JvmField
    var targetNs: Long = 0

    @JvmField
    var renderNs: Long = 0

    @JvmField
    var presentNs: Long = 0

    @JvmField
    var captureNs: Long = 0

    @JvmField
    var captureCopyNs: Long = 0

    @JvmField
    var captureWaitNs: Long = 0

    @JvmField
    var captureSwizzleNs: Long = 0

    @JvmField
    var gpuWaitNs: Long = 0

    companion object {
        /** 构造并把 `structSize` 设为本 JVM 上的结构尺寸（120 B 与 C 侧断言同值）。 */
        fun of(): KoteraHostProbe = KoteraHostProbe().apply { structSize = size() }
    }
}

/** Kotlin 方法名 → C 符号名的唯一映射；JNA 反射按 JVM 名查符号，C ABI 名不进 Kotlin 命名面。 */
private object DesktopFfiNames : FunctionMapper {
    private val names = mapOf(
        "abiVersion" to "kotera_host_abi_version",
        "create" to "kotera_host_create",
        "destroy" to "kotera_host_destroy",
        "lastError" to "kotera_host_last_error",
        "lastErrorLen" to "kotera_host_last_error_len",
        "registerFont" to "kotera_host_register_font",
        "submitFrame" to "kotera_host_submit_frame",
        "requestCapture" to "kotera_host_request_capture",
        "readPixels" to "kotera_host_read_pixels",
        "resizeSurface" to "kotera_host_resize_surface",
        "lastStats" to "kotera_host_last_stats",
        "uploadAssets" to "kotera_host_upload_assets",
        "uploadKtx2" to "kotera_host_upload_ktx2",
        "setInputCallback" to "kotera_host_set_input_callback",
        "dispatchInput" to "kotera_host_dispatch_input",
        "adapterSummary" to "kotera_host_adapter_summary",
        "lastProbe" to "kotera_host_last_probe",
    )

    override fun getFunctionName(library: NativeLibrary, method: Method): String =
        names[method.name] ?: method.name
}

/** 三个 JNA 接口共用同一库；调用方只拿 bundle，不关心拆组。 */
internal class DesktopFfiBundle(
    val core: DesktopCoreFfi,
    val input: DesktopInputFfi,
    val texture: DesktopTextureFfi,
) {
    /** ABI 版本（`0x00020000`）：库名对了但 ABI 时代不对时能当场判红。 */
    fun abiVersion(): Int = core.abiVersion()

    /** 最近一次错误文本；`host == null` 读 C 侧线程局部的创建/静态错误。 */
    fun errorOf(host: Pointer? = null): String {
        val p = core.lastError(host) ?: return "FFI 未给出错误"
        val n = core.lastErrorLen(host)
        return if (n <= 0) "FFI 未给出错误" else String(p.getByteArray(0, n), Charsets.UTF_8)
    }
}

/** 库定位：`-Dkotera.desktop.ffi=<绝对路径>` 优先，否则按 `kotera_host_ffi` 查 `java.library.path`。 */
internal object DesktopFfiLoader {
    private val loaded: DesktopFfiBundle by lazy {
        val explicit = System.getProperty("kotera.desktop.ffi")?.takeIf { it.isNotBlank() }
            ?: System.getenv("KOTERA_DESKTOP_FFI")?.takeIf { it.isNotBlank() }
        val name = explicit ?: LIB_NAME
        val core = Native.load(name, DesktopCoreFfi::class.java, LIB_OPTIONS)
        val input = Native.load(name, DesktopInputFfi::class.java, LIB_OPTIONS)
        val texture = Native.load(name, DesktopTextureFfi::class.java, LIB_OPTIONS)
        DesktopFfiBundle(core, input, texture)
    }

    /** 唯一默认库名：与 `crates/host-ffi/Cargo.toml` 的 `[lib] name` 同值。 */
    private const val LIB_NAME: String = "kotera_host_ffi"

    private val LIB_OPTIONS: Map<String, Any> =
        mapOf(Library.OPTION_FUNCTION_MAPPER to DesktopFfiNames)

    fun get(): DesktopFfiBundle = loaded
}

/**
 * 一个进程内宿主句柄。
 *
 * 所有权：`close` 只释放一次（C ABI 对同句柄二次 destroy 是 UB）；Win32 的 HWND 生命周期归
 * 窗口壳，宿主只借用。表面尺寸随 [resize] 更新 —— `read_pixels` 的长度判据就是它。
 *
 * 生命期契约：所有跨 FFI 的调用与 [close] 在同一把锁上串行；[close] 幂等且恰好
 * `destroy` 一次。关闭后任何调用都只返回失败/空结果并写 [lastError]，不再触碰裸指针。
 */
internal class DesktopWgpuHost private constructor(
    private val ffi: DesktopFfiBundle,
    private val ptr: Pointer,
    width: Int,
    height: Int,
    private val kind: Int,
) : AutoCloseable {

    private val lock = Any()
    private var closed = false

    @Volatile
    var width: Int = width
        private set

    @Volatile
    var height: Int = height
        private set

    /** 回调生命周期由本对象钉住（JNA 不接管 GC）。 */
    private var callbackRef: DesktopInputCallback? = null

    /** 仅供测试观察：宿主是否已释放。 */
    val isClosed: Boolean get() = synchronized(lock) { closed }

    @Volatile
    var lastError: String? = null
        private set

    /** 持锁执行一次 FFI 调用；已关闭时只写错误并返回 `fallback`，绝不碰裸指针。 */
    private inline fun <T> live(fallback: T, block: () -> T): T = synchronized(lock) {
        if (closed) {
            lastError = CLOSED_ERROR
            fallback
        } else {
            block()
        }
    }

    fun render(frameIr: ByteArray): Boolean = live(false) {
        val rc = ffi.core.submitFrame(ptr, frameIr, frameIr.size.toLong())
        if (rc == 0) {
            true
        } else {
            lastError = errorText()
            false
        }
    }

    /** 请求在下一次 [render] 时抓取一帧 Win32 上屏帧供 [readRgba] 读取（一次有效）。 */
    fun requestCapture(): Boolean = live(false) {
        val rc = ffi.core.requestCapture(ptr)
        if (rc == 0) {
            true
        } else {
            lastError = errorText()
            false
        }
    }

    /**
     * 读最近一帧统计（含淘汰回执尾）。失败（含已关闭）返回 null 并写 [lastError]。
     * 调用方在提交完当前帧后读它，把 `missingTextureIds` 喂回编码侧清 sent/gidSent。
     */
    fun lastStats(): KoteraFrameStats? = live(null) {
        val st = KoteraFrameStats.create()
        val rc = ffi.core.lastStats(ptr, st)
        if (rc == 0) {
            st
        } else {
            lastError = errorText()
            null
        }
    }

    /**
     * 取最近一帧的分阶段计时探针；探针关闭时 C 侧回全零结构。
     *
     * 走同一把 [lock]：与 [render] 串行，拿到的回执必属于本 host 最近一次提交。
     * 失败（已关闭/ABI 拒绝）返回 null 并写 [lastError]。
     */
    fun lastProbe(): KoteraHostProbe? = live(null) {
        val out = KoteraHostProbe.of()
        val rc = ffi.core.lastProbe(ptr, out)
        if (rc == 0) {
            out.read()
            out
        } else {
            lastError = errorText()
            null
        }
    }

    fun readRgba(): ByteArray = live(ByteArray(0)) {
        val out = ByteArray(width * height * RGBA_BPP)
        val rc = ffi.core.readPixels(ptr, out, out.size.toLong())
        if (rc != 0) {
            lastError = errorText()
            ByteArray(0)
        } else {
            out
        }
    }

    fun resize(width: Int, height: Int): Boolean = live(false) {
        val rc = if (width <= 0 || height <= 0) -1 else ffi.core.resizeSurface(ptr, width, height)
        if (rc != 0) {
            lastError = errorText()
            false
        } else {
            this.width = width
            this.height = height
            true
        }
    }

    /** 注册随包字体（family 是帧内 `TextStyle.font_id` 的原名；如 `kotera-gothic`）。 */
    fun registerFont(family: String, ttf: ByteArray): Boolean = live(false) {
        val fam = family.toByteArray(Charsets.UTF_8)
        // v2 返回字体 id（>= 0 即成功），不再是旧的「0 = 成功」。
        val rc = ffi.core.registerFont(ptr, fam, fam.size.toLong(), ttf, ttf.size.toLong())
        if (rc >= 0) {
            true
        } else {
            lastError = errorText()
            false
        }
    }

    /** 带外 KTX2；句柄必须是帧内 `texture_id`，语义按贴图默认 Linear/Clamp。 */
    fun uploadKtx2(handle: Long, generation: Int, ktx2: ByteArray): Boolean = live(false) {
        val rc = ffi.texture.uploadKtx2(ptr, handle, generation, ktx2, ktx2.size.toLong())
        if (rc == 0) {
            true
        } else {
            lastError = errorText()
            false
        }
    }

    /** 注册 C ABI 输入回调；`null` 清除（此后 dispatch 是空操作）。 */
    fun setInputCallback(cb: DesktopInputCallback?): Boolean = live(false) {
        callbackRef = cb
        val rc = ffi.input.setInputCallback(ptr, cb, null)
        if (rc != 0) {
            lastError = errorText()
            false
        } else {
            true
        }
    }

    /** 把一次输入事件经 C ABI 回送（Rust 侧原样交给已注册回调）。 */
    fun dispatchInput(ev: KoteraInputEvent): Boolean = live(false) {
        val rc = ffi.input.dispatchInput(ptr, ev)
        if (rc == 0) {
            true
        } else {
            lastError = errorText()
            false
        }
    }

    override fun close() {
        synchronized(lock) {
            if (!closed) {
                // 先置关闭态再释放：destroy 期间若回调反向调用本对象也会被安全拒绝，且不会二次 destroy。
                closed = true
                try {
                    ffi.core.destroy(ptr)
                } finally {
                    callbackRef = null
                }
            }
        }
    }

    private fun errorText(): String = ffi.errorOf(ptr)

    companion object {
        private const val RGBA_BPP: Int = 4
        private const val CLOSED_ERROR: String = "宿主已关闭"

        fun offscreen(width: Int, height: Int): DesktopWgpuHost =
            create(KoteraSurface.OFFSCREEN, null, width, height)

        /** `hwnd` 是 Win32 原生句柄（AWT heavyweight 组件的 HWND）；所有权仍归窗口壳。 */
        fun win32(hwnd: Long, width: Int, height: Int): DesktopWgpuHost =
            create(KoteraSurface.WIN32, Pointer.createConstant(hwnd), width, height)

        private fun create(
            kind: Int,
            window: Pointer?,
            width: Int,
            height: Int,
        ): DesktopWgpuHost {
            val ffi = DesktopFfiLoader.get()
            val desc = KoteraSurfaceDesc.of(kind, width, height, window)
            val p = ffi.core.create(desc)
                ?: error("建 surface 宿主失败（kind=$kind ${width}x$height）：${ffi.errorOf()}")
            return DesktopWgpuHost(ffi, p, width, height, kind)
        }
    }
}
