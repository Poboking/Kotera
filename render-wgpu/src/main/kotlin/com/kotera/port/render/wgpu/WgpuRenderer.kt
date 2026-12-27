package com.kotera.port.render.wgpu

/** 画布边长下限（像素）：`0` 会让原生侧建出零尺寸 surface。 */
private const val MIN_DIM: Int = 1

/** 原生面返回的每条文本几何：`runIndex, x0, y0, x1, y1` 共 5 个 float。 */
private const val TEXT_RUN_GEOMETRY_STRIDE: Int = 5

/**
 * wgpu 渲染会话的**跨端门面**（R14：本类在 `commonMain`，三端同一份）。
 *
 * 它持有 [WgpuHandle] 的不透明句柄，把 FrameIR 字节交给平台端口（[WgpuNativePort] →
 * Rust 渲染核心）。本类**不解析** FrameIR（解码在 Rust `crates/frame-ir`，Kotlin 侧的共享
 * 解码器 [com.kotera.port.render.ir.FrameIrReader] 只服务工具与对拍）、**不做**命中判定
 * （留在 `GameHost.submitButton`）、**不依赖** `:render`（Java2D 栈）。它吃的是
 * [com.kotera.port.render.ir.FrameIrPump] 经 [com.kotera.port.render.ir.FrameIrSink] 交下来的
 * **已编码字节**（见 [WgpuFrameSink]）。
 *
 * ## 各端只剩「surface 从哪来」
 *
 * [attach] 收的是 [WgpuSurface]（平台不透明引用），各端壳层各自实现：Android = `android.view.Surface`、
 * iOS = `CAMetalLayer`、桌面 = 窗口句柄。本类不认识任何一个平台类型，因此同一份会话语义
 * （attach/detach 幂等、重建后重放会话级参数、显存为空时要求重投资源带）在三端一致。
 *
 * ## 句柄生命周期归 [WgpuHandle]
 *
 * 裸指针「读出来到用出去之间不许被释放」的互斥、以及原生异常收敛，全部由 [handle] 承担；
 * 本类只描述调用意图。attach / detach 改句柄，submit 每帧借句柄 —— 两类变化率不同，
 * 分开后本类不必自己维护锁的边界，也不会顶到类的函数上限。
 *
 * 线程分工：[attach] / [detach] / [resize] 来自壳层的主线程回调（SurfaceHolder / CAMetalLayer 代理），
 * [submit] 来自 [com.kotera.port.render.ir.FrameIrPump] 的泵线程（经 [WgpuFrameSink]）；
 * 两者由 [handle] 的锁串行化（Rust 侧会话另有自己的锁，两层锁不嵌套获取，不会死锁）。
 *
 * 代价：每次提交一次无竞争取锁（几十纳秒），相对一帧几百微秒的原生提交可忽略。
 */
class WgpuRenderer(
    widthPx: Int,
    heightPx: Int,
    private val port: WgpuNativePort = defaultWgpuNativePort(),
) {

    private val handle = WgpuHandle()

    private var widthPx: Int = widthPx.coerceAtLeast(MIN_DIM)

    private var heightPx: Int = heightPx.coerceAtLeast(MIN_DIM)

    /**
     * 待生效的后处理参数（会话级）。存一份而不是只在下发时用一次：
     * [detach] 之后重新 [attach] 的会话也必须拿到同一套参数，否则 Surface 重建会静默丢效果。
     */
    private var postFx: WgpuPostFx = WgpuPostFx.OFF

    /**
     * 纹理选档（会话级）。同 [postFx] 的理由存一份：Surface 重建后新会话必须有同一档位，
     * 否则「压缩档」会在重建后静默退回自动档。
     */
    private var texturePolicy: Int = WgpuTexFormat.AUTO

    /** 会话是否已就绪（[attach] 成功且未 [detach]）。 */
    val isReady: Boolean
        get() = handle.isOpen

    /**
     * 绑定平台 surface 并创建原生会话。重复调用会先销毁旧会话（防御 Surface 重建 / 重复回调）。
     * 失败时 [isReady] 为 `false`，原因经 [lastError] 读取。
     */
    fun attach(surface: WgpuSurface) {
        val old = handle.clear()
        if (old != 0L) {
            runCatching { port.destroy(old) }
        }
        // create 也可能抛 LinkageError（.so 未随包）：收敛成 0 = 失败，不向调用方放异常。
        val created = runCatching { port.create(surface, widthPx, heightPx) }
            .getOrElse { e ->
                handle.noteError("WgpuNative.create 失败：${e.message ?: "unknown"}")
                0L
            }
        if (created == 0L) {
            // create 失败时无句柄，原生侧把原因挂在 create-error 槽上，经 lastError(0) 取。
            if (handle.error.isEmpty()) {
                handle.noteError(
                    runCatching { port.lastError(0L) }.getOrNull().orEmpty().ifEmpty { "wgpu create 返回 0" }
                )
            }
            return
        }
        handle.replace(created)
        handle.noteError("")
        // 新会话的显存是空的：资源带必须由上层重新投递，这里只负责把「该喂资源了」标出来。
        assetsLoaded = false
        // 会话重建后重放会话级参数（全关 / 自动档则不下发，原生侧本来就在原路径上）。
        if (!postFx.isOff) {
            runCatching { port.setPost(created, postFx.toFloats()) }
        }
        if (texturePolicy != WgpuTexFormat.AUTO) {
            runCatching { port.setTexturePolicy(created, texturePolicy) }
        }
    }

    /** 销毁原生会话；幂等（句柄先置零再释放，重复调用不会二次释放）。 */
    fun detach() {
        val old = handle.clear()
        if (old != 0L) {
            runCatching { port.destroy(old) }
        }
    }

    /** 画布尺寸变化；未就绪时只记录尺寸，下次 [attach] 时生效。 */
    fun resize(widthPx: Int, heightPx: Int) {
        this.widthPx = widthPx.coerceAtLeast(MIN_DIM)
        this.heightPx = heightPx.coerceAtLeast(MIN_DIM)
        handle.borrow(Unit, "resize") { h ->
            port.resize(h, this.widthPx, this.heightPx)
        }
    }

    /**
     * 注册字体字节。
     *
     * @return font_id（`>= 0`）；未就绪或原生失败返回 `-1`。
     */
    fun registerFont(family: String, ttf: ByteArray): Int =
        handle.borrow(-1, "registerFont") { h -> port.registerFont(h, family, ttf) }

    /** 提交已编码的 FrameIR 字节；未就绪、原生返回非 0 或原生抛异常均返回 `false`。 */
    fun submit(frameIr: ByteArray): Boolean =
        handle.borrow(false, "submitFrame") { h -> port.submitFrame(h, frameIr) == 0 }

    /** 读回 RGBA8 像素；未就绪或失败返回空数组（契约：readPixels 失败返回空数组）。 */
    fun readPixels(): ByteArray = handle.borrow(ByteArray(0), "readPixels") { h ->
        port.readPixels(h) ?: ByteArray(0)
    }

    /**
     * CAP-00 诊断/测试：显式回读 presenter 源纹理 RGBA8（Android surface 档也可用）。
     * 会做一次 GPU 同步等待，仅限调试通道与测试 helper 调用，不要放进每帧路径。
     */
    fun readPresentedSourceRgba(): ByteArray =
        handle.borrow(ByteArray(0), "readPresentedSourceRgba") { h ->
            port.readPresentedSourceRgba(h) ?: ByteArray(0)
        }

    /**
     * 设置后处理参数（整帧 bloom / grade / LUT 强度 / tint / vignette）。
     *
     * 未就绪时只记录，下次 [attach] 生效；参数非法（NaN / 负强度）由原生拒收并写 [lastError]。
     *
     * @return 是否已下发成功（未就绪或原生拒收时 `false`，但参数仍被记住）。
     */
    fun setPost(fx: WgpuPostFx): Boolean {
        postFx = fx
        return handle.borrow(false, "setPost") { h -> port.setPost(h, fx.toFloats()) == 0 }
    }

    /**
     * 本会话是否已投递过资源带。[attach] 会重置它 —— 新会话的显存是空的，上一轮的资源带
     * 不在里面；上层（资产装载器）应以它为「该喂资源了」的信号。
     */
    var assetsLoaded: Boolean = false
        private set

    /**
     * 投递资源带（`.watb` 字节），加载期一次调用。
     *
     * 逐帧 [submit] 只带句柄，因此本方法**不是**每帧路径：它是「一局一次」的装载入口。
     * 未就绪返回 [AssetUpload.FAILED]（不缓存字节，资源带是几十 MB 级，不该常驻 Kotlin 堆；
     * 正因如此，[attach] 之后要由上层重新投递一次，[assetsLoaded] 即该信号）。
     */
    fun uploadAssets(bundle: ByteArray): AssetUpload {
        val r = handle.borrow(AssetUpload.FAILED, "uploadAssets") { h ->
            AssetUpload.of(port.uploadAssets(h, bundle))
        }
        assetsLoaded = r.ok
        return r
    }

    /** 上传一张 KTX2 贴图（带外载荷，非每帧路径）。未就绪或原生失败返回 `false`，调用方回落 RGBA8。 */
    fun uploadKtx2(textureId: Long, generation: Int, ktx2: ByteArray): Boolean =
        handle.borrow(false, "uploadKtx2") { h -> port.uploadKtx2(h, textureId, generation, ktx2) == 0 }

    /**
     * 设置纹理选档策略（会话级）：[WgpuTexFormat.AUTO] 或强制某档。
     *
     * 强制档本端不支持时回落解码成 RGBA8（统计的 `imageFallbacks` 可观测），不抛异常。
     *
     * @return 是否下发成功（未就绪或档位非法时 `false`）。
     */
    fun setTexturePolicy(format: Int): Boolean {
        texturePolicy = format
        return handle.borrow(false, "setTexturePolicy") { h -> port.setTexturePolicy(h, format) == 0 }
    }

    /**
     * 只读诊断面（帧统计 / 适配器摘要 / 错误串）。与渲染动作分开成 [WgpuDiagnostics]：
     * 三者每小时都可能被读、但从不改变会话，混进本类只会把函数额度花在旁路上。
     */
    val diagnostics: WgpuDiagnostics = WgpuDiagnostics(handle, port)
}

/**
 * 会话的只读诊断面：帧统计、后端摘要、最近错误串。
 *
 * 全部经 [WgpuHandle.borrow] 借句柄，因此与 [WgpuRenderer] 的 attach / detach / submit
 * 共享同一把锁 —— 诊断永远不会读到已释放的句柄。
 */
class WgpuDiagnostics internal constructor(
    private val handle: WgpuHandle,
    private val port: WgpuNativePort,
) {

    /** 最近一帧统计；未就绪返回全零 [WgpuStats]。 */
    fun stats(): WgpuStats =
        handle.borrow(WgpuStats.ZERO, "lastStats") { h -> WgpuStats.from(port.lastStats(h)) }

    /** 最近一帧文本 run 的几何；未就绪或没有文本返回空表。 */
    fun textGeometry(): List<TextRunBounds> =
        handle.borrow(emptyList(), "lastTextGeometry") { h ->
            val raw = port.lastTextGeometry(h) ?: return@borrow emptyList()
            if (raw.size % TEXT_RUN_GEOMETRY_STRIDE != 0) return@borrow emptyList()
            List(raw.size / TEXT_RUN_GEOMETRY_STRIDE) { i ->
                val o = i * TEXT_RUN_GEOMETRY_STRIDE
                TextRunBounds(
                    runIndex = raw[o].toInt(),
                    x0 = raw[o + 1],
                    y0 = raw[o + 2],
                    x1 = raw[o + 3],
                    y1 = raw[o + 4],
                )
            }
        }

    /** 后端 / 适配器摘要；未就绪返回空串。 */
    fun adapterSummary(): String = handle.borrow("", "adapterSummary") { h ->
        port.adapterSummary(h) ?: ""
    }

    /** 最近错误串：会话就绪时读原生；未就绪时返回 attach 失败原因（可能为空串）。 */
    fun lastError(): String {
        // 先把 fallback 求出来再 borrow：handle.error 自己会取锁，
        // 放进 borrow 的调用里就是「持锁再取锁」（Apple 的 NSCondition 会死锁）。
        val fallback = handle.error
        return handle.borrow(fallback, "lastError") { h -> port.lastError(h) ?: fallback }
    }
}
