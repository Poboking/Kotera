package com.kotera.port.render.wgpu

/**
 * `libkotera_wgpu.so` 的装载点：**只装一次、失败可读**。
 *
 * 为什么不在 `object` 的 `init` 里直接 `System.loadLibrary`：那会在「.so 没随包 / ABI 不匹配」
 * 时抛 `ExceptionInInitializerError`，而类初始化错误会把该类永久钉在 error 状态（后续所有
 * 调用都炸 UninitializedError），排查面从「一句可读的 lastError」退化成崩溃。
 * 这里把失败收敛成一句字符串，由 [JniWgpuPort.lastError] 交给上层读。
 */
private object WgpuLibrary {

    @Volatile
    private var state: LoadState = LoadState.NotAttempted

    /** 返回装载失败原因；`null` = 已装载（或本次刚装载成功）。 */
    @Synchronized
    fun load(): String? {
        val before = state
        if (before !is LoadState.NotAttempted) return before.reasonOrNull()
        state = try {
            System.loadLibrary(LIBRARY_NAME)
            LoadState.Loaded
        } catch (e: UnsatisfiedLinkError) {
            LoadState.Failed(
                "装载 $LIBRARY_NAME.so 失败（ABI 不匹配或 .so 未随包）：${e.message ?: "no detail"}"
            )
        }
        return state.reasonOrNull()
    }

    private fun LoadState.reasonOrNull(): String? = (this as? LoadState.Failed)?.reason

    private const val LIBRARY_NAME = "kotera_wgpu"

    private sealed interface LoadState {
        data object NotAttempted : LoadState
        data object Loaded : LoadState
        data class Failed(val reason: String) : LoadState
    }
}

/**
 * wgpu 渲染核心的 JNI 出口（cdylib `libkotera_wgpu.so`）。
 *
 * 本对象是 Kotlin 侧唯一的 JNI ABI 真源，与 Rust `crates/android-jni` 导出的
 * `Java_com_kotera_port_render_wgpu_WgpuNative_*` 符号逐字符对应；改方法名/参数必须双端同改
 * （JNI 按「类名 + 方法名」做短名解析，非重载方法不校验描述符 —— 这也是 R14 能把
 * `create` 的 surface 形参从 `android.view.Surface` 放宽成 `Any` 而符号不变的原因）。
 *
 * 十二个方法全部标注 [JvmStatic]：Rust 侧导出符号的第二参是 `JClass`（静态 native 方法），
 * 而 Kotlin `object` 的成员默认编译成单例实例方法，不加 [JvmStatic] 会让 JNI 描述符与
 * Rust 静态符号不一致。
 *
 * 句柄约定：[create] 返回非 0 不透明句柄，`0` = 失败；其余方法的 `handle` 必须是
 * [create] 返回且尚未 [destroy] 的值。句柄是**裸指针**：「读句柄 → 调原生」必须与 [destroy]
 * 互斥 —— 这条互斥由 [WgpuHandle] 统一持有，**不要绕过 [WgpuRenderer] 直接调本对象**。
 */
internal object WgpuNative {

    /**
     * 用 [surface] 建立渲染会话（Rust 侧经 `ANativeWindow_fromSurface` 取窗口指针）。
     *
     * @param surface 平台 surface 的**不透明引用**（Android = `android.view.Surface`）。
     *   声明成 `Any` 而不是 `Surface`：本文件属 jvm 家族源集（桌面共用），不认识 `android.*`；
     *   JNI 侧拿到的都是 `jobject`，语义不变。
     * @param widthPx 初始画布宽（像素）
     * @param heightPx 初始画布高（像素）
     * @return 非 0 = 不透明句柄；`0` = 失败，原因经 [lastError]`(0)` 读取。
     */
    @JvmStatic
    external fun create(surface: Any, widthPx: Int, heightPx: Int): Long

    /**
     * 释放会话。`handle == 0` 是 no-op；**同一非零句柄只能释放一次** —— 重复释放是双重释放，
     * Rust 侧不判重（它只存一个裸指针）。调用方释放后必须把句柄置零，[WgpuHandle] 已这么做。
     */
    @JvmStatic
    external fun destroy(handle: Long)

    /**
     * 注册字体字节（TTF/OTF），字体身份由 [family] 与字节共同确定。
     *
     * @return `font_id >= 0`；`-1` 字体解码/注册失败；`-2` 句柄无效。
     */
    @JvmStatic
    external fun registerFont(handle: Long, family: String, ttf: ByteArray): Int

    /**
     * 提交一帧 FrameIR v2 字节（解码在 Rust，Kotlin 侧逐帧路径不解析）。
     *
     * @return `0` 成功；`-1` FrameIR 解码失败；`-2` 句柄无效。
     */
    @JvmStatic
    external fun submitFrame(handle: Long, frameIr: ByteArray): Int

    /** 读回 RGBA8 行主序像素；失败或当前 surface 档没有 CPU 可读目标时返回空数组。 */
    @JvmStatic
    external fun readPixels(handle: Long): ByteArray

    /**
     * CAP-00 诊断：显式回读 presenter 源纹理 RGBA8（surface 档可用，调用做一次 GPU 同步等待）。
     * 尚未提交过帧或失败返回空数组。
     */
    @JvmStatic
    external fun readPresentedSourceRgba(handle: Long): ByteArray

    /**
     * 下发后处理参数（会话级，不是逐帧）：[WgpuPostFx.toFloats] 的 7 个 float。
     *
     * @return `0` 成功；`-1` 参数被拒（长度/NaN/负强度，原因进 [lastError]）；`-2` 句柄无效。
     */
    @JvmStatic
    external fun setPost(handle: Long, fx: FloatArray): Int

    /** 调整画布尺寸；幂等，句柄无效时无操作。 */
    @JvmStatic
    external fun resize(handle: Long, widthPx: Int, heightPx: Int)

    /**
     * 帧统计，恒返回 15 个 long：
     * `[instances, drawCalls, instanceBytes, cpuPrepareUs, gpuFrameUs, glyphUploads, atlasFillBits,
     * imageBytes, imageBaseBytes, imagePeakBytes, imageFallbacks,
     * fmtRgba8, fmtEtc2, fmtAstc, fmtBc7]`，
     * 其中 `atlasFillBits = round(atlasFill * 10000)`（定点化，避免额外 float 通道）。
     * 前 7 项是 R13 之前的 ABI，后 8 项只追加（旧调用方按前缀读仍然正确）。
     */
    @JvmStatic
    external fun lastStats(handle: Long): LongArray

    /**
     * 最近一帧每条文本 run 的几何，恒 5 项一组：`runIndex, x0, y0, x1, y1`（逻辑画布坐标）。
     *
     * 命中判定仍留 Kotlin（[com.kotera.port.render.button.ButtonLayer]），这里只回传排版结果。
     */
    @JvmStatic
    external fun lastTextGeometry(handle: Long): FloatArray

    /** 最近一次错误串；句柄无效（含 [create] 失败后的 `0`）时回落到最近一次 create 失败原因。 */
    @JvmStatic
    external fun lastError(handle: Long): String

    /** 后端 / 适配器 / 驱动摘要（冷路径诊断信息）。 */
    @JvmStatic
    external fun adapterSummary(handle: Long): String
}

/**
 * 资源带的 JNI 出口：与 [WgpuNative] 同一份 `libkotera_wgpu.so`，但**单独成组**。
 *
 * 为什么拆：资源是带外载荷（加载期一次、几十 MB 级），与「每帧提交」的生命周期完全不同；
 * 放同一对象里既让它顶到 `TooManyFunctions`，也会诱导后来者以为它属于逐帧路径。
 */
internal object WgpuNativeAssets {

    /**
     * 加载期一次性投递资源带（`frame_ir::AssetBundle` 字节，即 `.watb` 文件内容）。
     *
     * 同句柄同 `generation` 幂等（重复投同一份不会重复占显存，只进 `skipped`）。
     *
     * @return 恒 3 项 `[uploaded, skipped, rejected]`；失败时三项全 `-1`（原因进 `lastError`）。
     */
    @JvmStatic
    external fun uploadAssets(handle: Long, bundle: ByteArray): IntArray

    /**
     * 选档策略：`-1` 自动（按本端能力走阶梯），`0..3` 强制 `[RGBA8, BC7, ETC2, ASTC]`。
     *
     * 强制档在本端不支持不报错：回落解码成 RGBA8 并计入统计的 `imageFallbacks`。
     *
     * @return `0` 成功；`-1` 档位非法；`-2` 句柄无效。
     */
    @JvmStatic
    external fun setTexturePolicy(handle: Long, format: Int): Int

    /**
     * 上传 KTX2 贴图（Basis UASTC 4×4）：Rust 侧转码成本端原生格式并替换 `textureId` 的内容。
     * 同 `textureId` 幂等；返回 `0` 成功，负数失败（原因进 `lastError`）。
     */
    @JvmStatic
    external fun uploadKtx2(handle: Long, textureId: Long, generation: Int, ktx2: ByteArray): Int
}

/**
 * [WgpuAssetPort] 的 JVM 实现：资源面（注册字体 / 投递资源带 / 选档）。
 *
 * 与 [JniWgpuPort] 分开的理由同接口侧的拆分：这是加载期一次的面，每帧路径不碰它。
 * 做成 `object` 是为了让 [JniWgpuPort] 能用 `by` 委托，而不是把三个方法再抄一遍
 * （抄一遍就顶到 detekt 的类函数数上限，而且两处实现必然漂）。
 */
internal object JniWgpuAssetPort : WgpuAssetPort {

    private const val FAILED: Int = -1

    override fun registerFont(handle: Long, family: String, ttf: ByteArray): Int =
        if (WgpuLibrary.load() != null) FAILED else WgpuNative.registerFont(handle, family, ttf)

    override fun uploadAssets(handle: Long, bundle: ByteArray): IntArray? =
        if (WgpuLibrary.load() != null) null else WgpuNativeAssets.uploadAssets(handle, bundle)

    override fun setTexturePolicy(handle: Long, format: Int): Int =
        if (WgpuLibrary.load() != null) FAILED else WgpuNativeAssets.setTexturePolicy(handle, format)

    override fun uploadKtx2(handle: Long, textureId: Long, generation: Int, ktx2: ByteArray): Int =
        if (WgpuLibrary.load() != null) FAILED else WgpuNativeAssets.uploadKtx2(handle, textureId, generation, ktx2)
}

/**
 * [WgpuNativePort] 的 JVM 实现：把逐帧端口契约转给 JNI 出口。
 *
 * 只做转发与类型收敛（`ByteArray` ↔ `ByteArray?`），**不做**任何互斥 ——
 * 互斥在 [WgpuHandle]，重复一层只会制造两把锁的嵌套风险。
 *
 * 资产面走委托（[JniWgpuAssetPort]）：加载期面与逐帧面各自一个类，
 * 单类函数数也自然落在 detekt 的 11 条线以下。
 */
internal class JniWgpuPort : WgpuNativePort, WgpuAssetPort by JniWgpuAssetPort {

    /** 上一次 `loadLibrary` 失败的原因（装载成功恒为 `null`）；`lastError(0)` 会优先报它。 */
    private var loadError: String? = null

    @Synchronized
    private fun ensureLoaded(): Boolean {
        val reason = WgpuLibrary.load()
        loadError = reason
        return reason == null
    }

    override fun create(surface: WgpuSurface, widthPx: Int, heightPx: Int): Long {
        if (!ensureLoaded()) return 0L
        // 平台 surface 是「不透明引用」，JNI 侧只要是 jobject 即可（Rust 自己解 ANativeWindow）。
        val raw = (surface as? JvmSurfaceRef)?.nativeRef ?: surface
        return WgpuNative.create(raw, widthPx, heightPx)
    }

    override fun destroy(handle: Long) {
        if (!ensureLoaded()) return
        WgpuNative.destroy(handle)
    }

    override fun submitFrame(handle: Long, frameIr: ByteArray): Int =
        if (!ensureLoaded()) FAILED else WgpuNative.submitFrame(handle, frameIr)

    override fun readPixels(handle: Long): ByteArray? =
        if (!ensureLoaded()) null else WgpuNative.readPixels(handle).takeIf { it.isNotEmpty() }

    override fun readPresentedSourceRgba(handle: Long): ByteArray? =
        if (!ensureLoaded()) {
            null
        } else {
            WgpuNative.readPresentedSourceRgba(handle).takeIf { it.isNotEmpty() }
        }

    override fun setPost(handle: Long, fx: FloatArray): Int =
        if (!ensureLoaded()) FAILED else WgpuNative.setPost(handle, fx)

    override fun resize(handle: Long, widthPx: Int, heightPx: Int) {
        if (!ensureLoaded()) return
        WgpuNative.resize(handle, widthPx, heightPx)
    }

    override fun lastStats(handle: Long): LongArray? =
        if (!ensureLoaded()) null else WgpuNative.lastStats(handle)

    override fun lastTextGeometry(handle: Long): FloatArray? =
        if (!ensureLoaded()) null else WgpuNative.lastTextGeometry(handle)

    override fun lastError(handle: Long): String? =
        if (!ensureLoaded()) loadError ?: UNKNOWN_LOAD_FAILURE else WgpuNative.lastError(handle)

    override fun adapterSummary(handle: Long): String? =
        if (!ensureLoaded()) null else WgpuNative.adapterSummary(handle)

    private companion object {
        /** 与 Rust 的失败码同值。 */
        const val FAILED: Int = -1

        /** 装载失败但拿不到异常文本时的兜底（不应出现，只有 `UnsatisfiedLinkError.message == null`）。 */
        const val UNKNOWN_LOAD_FAILURE: String = "libkotera_wgpu.so 装载失败"
    }
}

/**
 * 供平台壳层把「原生表面对象」交给 [JniWgpuPort] 的桥：壳层实现本接口即可，
 * 不必让本模块认识 `android.view.Surface`。
 *
 * Android 侧的实现只有一行（`override val nativeRef: Any get() = surface`），
 * 见 `:app` 的 `AndroidWgpuSurface`。
 */
interface JvmSurfaceRef : WgpuSurface {

    /** 真正交给 JNI 的 `jobject`（Android = `android.view.Surface`）。 */
    val nativeRef: Any
}

/** JVM 家族的默认端口。 */
fun defaultWgpuNativePort(): WgpuNativePort = JniWgpuPort()

