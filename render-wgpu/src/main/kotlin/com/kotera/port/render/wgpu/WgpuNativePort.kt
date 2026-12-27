package com.kotera.port.render.wgpu

/**
 * 平台 surface 的**不透明引用**：本模块只把它原样交给 [WgpuNativePort.create]，从不解释。
 *
 * 各端各自实现（都在壳层，不在本模块）：
 * - Android：`android.view.Surface`（SurfaceHolder 给的；跨包直接转 `ANativeWindow`）
 * - iOS：`CAMetalLayer`
 * - 桌面：`winit` 的窗口句柄（HWND / NSView / X11 window）
 *
 * 为什么是标记接口而不是 `Any`：`Any` 会让「传错一个 Activity / Bitmap」在编译期完全合法，
 * 到原生侧才炸 `ANativeWindow_fromSurface` 空指针；一个空接口就够把这类错误挡在编译期，
 * 且不把任何平台类型引进 commonMain。
 */
interface WgpuSurface

/**
 * 资源面的平台端口：注册字体、投递资源带、选纹理档。
 *
 * 与 [WgpuNativePort] 分开的理由不是凑数：这三件事是**加载期一次**（几十 MB、一局一次），
 * 而逐帧面的方法每帧都调。合成一个接口会让「每帧路径」与「装载路径」在同一张锁里相互影响，
 * 也正是 Rust 侧把 `WgpuNativeAssets` 单独成组的理由（两侧对称）。
 */
interface WgpuAssetPort {

    /** 注册字体字节；返回 `font_id >= 0`，负数 = 失败。 */
    fun registerFont(handle: Long, family: String, ttf: ByteArray): Int

    /** 投递资源带（`.watb` 字节）：恒 3 项 `[uploaded, skipped, rejected]`；失败三项全 `-1`。 */
    fun uploadAssets(handle: Long, bundle: ByteArray): IntArray?

    /** 纹理选档策略：`-1` 自动 / `0..3` 强制；`0` = 成功。 */
    fun setTexturePolicy(handle: Long, format: Int): Int

    /**
     * 上传一张 KTX2（Basis UASTC 4×4，含 mip）替代该纹理的 RGBA 字节，按设备能力
     * 转码成 BC7 / ASTC / ETC2 / RGBA8。与资源带同属「带外纹理载荷」，同 `textureId` 幂等；
     * 返回 `0` = 成功，负数 = 失败（原因进 `lastError`；上层此时回落 RGBA8 帧图）。
     */
    fun uploadKtx2(handle: Long, textureId: Long, generation: Int, ktx2: ByteArray): Int
}

/**
 * wgpu 渲染核心的**逐帧平台端口**（唯一的 ABI 缝）。
 *
 * `commonMain` 的门面（[WgpuRenderer]）只描述调用意图与失败收敛；真正的 JNI / cinterop 调用
 * 在平台源集里实现（JVM = `JniWgpuPort`，iOS = 未接时的 fail-closed 实现）。
 *
 * ## 返回值约定（与 Rust `crates/android-jni` 逐项对应）
 *
 * - [create]：非 0 = 不透明句柄；`0` = 失败（原因经 [lastError]`(0)` 读）。
 * - [submitFrame] / [setPost]：`0` 成功；负数 = 失败码。
 * - [readPixels]：失败可返回 `null`（门面兜成空数组）。
 * - [lastError] / [adapterSummary]：可返回 `null`（门面兜成空串）。
 *
 * ## 地址稳定性
 *
 * 句柄是**裸指针**：释放后任何在途调用都是 use-after-free。故「读句柄 → 调原生」这两步
 * 必须与 [destroy] 互斥 —— 这条互斥由 [WgpuHandle] 统一持有，
 * **不要绕过 [WgpuRenderer] 直接调本接口**。
 */
interface WgpuNativePort : WgpuAssetPort {

    /** 用 [surface] 建立渲染会话；返回非 0 句柄，`0` = 失败。 */
    fun create(surface: WgpuSurface, widthPx: Int, heightPx: Int): Long

    /** 释放会话。`handle == 0` 是 no-op；同一非零句柄只能释放一次。 */
    fun destroy(handle: Long)

    /** 提交一帧 FrameIR 字节（解码在 Rust）；`0` = 成功。 */
    fun submitFrame(handle: Long, frameIr: ByteArray): Int

    /** 读回 RGBA8 行主序像素；失败返回 `null`。 */
    fun readPixels(handle: Long): ByteArray?

    /**
     * CAP-00 诊断：显式回读 presenter 源纹理的 RGBA8 像素（surface 档同样可用；调用做一次
     * GPU 同步等待，**禁止**在生产每帧路径调用）。不支持或失败返回 `null`。
     */
    fun readPresentedSourceRgba(handle: Long): ByteArray? = null

    /** 下发后处理参数（会话级，`WgpuPostFx.toFloats()` 的 7 个 float）；`0` = 成功。 */
    fun setPost(handle: Long, fx: FloatArray): Int

    /** 调整画布尺寸；幂等，句柄无效时无操作。 */
    fun resize(handle: Long, widthPx: Int, heightPx: Int)

    /** 帧统计：恒 15 个 long（顺序见 [WgpuStats]）；失败返回 `null`。 */
    fun lastStats(handle: Long): LongArray?

    /**
     * 最近一帧文本 run 的几何：每 5 项 `runIndex, x0, y0, x1, y1`（逻辑画布坐标）。
     * 无帧/失败返回 `null`；空数组 = 本帧没有文本。
     */
    fun lastTextGeometry(handle: Long): FloatArray?

    /** 最近一次错误串；`null` = 无（门面兜成空串）。 */
    fun lastError(handle: Long): String?

    /** 后端 / 适配器 / 驱动摘要；`null` = 无。 */
    fun adapterSummary(handle: Long): String?
}


/**
 * **没有后端**的资产面：每次都失败（`-1` = 「这个端没有后端」，不是参数错）。
 */
internal object UnavailableAssetPort : WgpuAssetPort {

    private const val FAILED: Int = -1

    override fun registerFont(handle: Long, family: String, ttf: ByteArray): Int = FAILED

    override fun uploadAssets(handle: Long, bundle: ByteArray): IntArray =
        intArrayOf(FAILED, FAILED, FAILED)

    override fun setTexturePolicy(handle: Long, format: Int): Int = FAILED

    override fun uploadKtx2(handle: Long, textureId: Long, generation: Int, ktx2: ByteArray): Int = FAILED
}

/**
 * **没有后端**的端口：每一次会话建立都失败，且失败原因写在 [lastError] 里。
 *
 * 用途是「诚实的空档」：iOS 的 Metal 绑定、桌面 FFI 尚未接线时，门面仍然可构造、
 * 可 attach（得到 `isReady == false` + 可读的 lastError），**绝不**伪造成功让上层以为在上屏。
 * 这类「静默黑屏」比拒绝启动难查一个数量级（同 `WgpuConsoleMount` 拒装 FrameLayout 的理由）。
 *
 * 资产面用**委托**而不是再抄三份：本类的职责是「会话必失败」，不是再实现一遍资产语义。
 */
internal class UnavailableWgpuNativePort(private val reason: String) :
    WgpuNativePort,
    WgpuAssetPort by UnavailableAssetPort {

    private companion object {
        const val FAILED: Int = -1
    }

    override fun create(surface: WgpuSurface, widthPx: Int, heightPx: Int): Long = 0L

    override fun destroy(handle: Long) = Unit

    override fun submitFrame(handle: Long, frameIr: ByteArray): Int = FAILED

    override fun readPixels(handle: Long): ByteArray? = null

    override fun setPost(handle: Long, fx: FloatArray): Int = FAILED

    override fun resize(handle: Long, widthPx: Int, heightPx: Int) = Unit

    override fun lastStats(handle: Long): LongArray? = null

    override fun lastTextGeometry(handle: Long): FloatArray? = null

    override fun lastError(handle: Long): String = reason

    override fun adapterSummary(handle: Long): String = ""
}


