package com.kotera.port.render.ir

import com.kotera.port.render.GlyphKey
import com.kotera.port.render.displaylist.DrawCmd

/**
 * 一帧里**已解析好**的图片：显存键 + 源子矩形 +（像素变了才带的）RGBA8 字节。
 *
 * ## 为什么不直接传 Bitmap
 *
 * 编码跑在泵线程上（`FrameIrPump`），而位图的所有权在主线程的 `SpriteBitmapSource`
 * 缓存里（解码、回收、清缓存都在那边）。**跨线程传 Bitmap 就是传一份会被别人回收的可变对象**
 * —— 泵线程读的时候它可能已经 `recycle()`。所以解析（查 sprite / 取像素）一律发生在
 * 视图侧，交给编码器的只有本类这种**只读快照**：`pixels` 已经是脱离 Bitmap 的字节。
 *
 * ## `pixels == null` 的语义
 *
 * 「这张图的字节已经在显存里了，别重传，只触摸一下 LRU」。
 * 立绘/CBG 这类 MB 级大图靠它做到**一变才传**：视图侧按位图对象身份判定有没有换过图，
 * 没换就只给 null。
 *
 * @property resource 资源名（诊断 / 内联图按名解析的键）
 * @property textureId 显存键，见 [FrameIrIds.textureId] / [FrameIrIds.textureRegionId]（资源名 + 纹理尺寸/源矩形）
 * @property tex 纹理的像素尺寸（UV 的分母）
 * @property src 源子矩形（位图像素；整张图时 = 0,0,W,H）
 * @property pixels 整张纹理的 RGBA8 行主序字节；null = 仅触摸
 * @property naturalWidthPx 裁切前源图的自然宽（背景 coverBox / 图片层缺省尺寸吃它，不吃纹理尺寸）
 * @property naturalHeightPx 裁切前源图的自然高
 */
class FrameImage(
    val resource: String,
    val textureId: Long,
    val tex: TexSize,
    val src: SourceBox,
    val pixels: ByteArray?,
    val naturalWidthPx: Int = tex.width,
    val naturalHeightPx: Int = tex.height,
) {
    val texWidthPx: Int get() = tex.width
    val texHeightPx: Int get() = tex.height
    val srcX: Int get() = src.left
    val srcY: Int get() = src.top
    val srcWidthPx: Int get() = src.width
    val srcHeightPx: Int get() = src.height

    init {
        require(tex.width > 0 && tex.height > 0) { "纹理尺寸非法：${tex.width}x${tex.height}（$resource）" }
        require(src.width > 0 && src.height > 0) { "源矩形非法：${src.width}x${src.height}（$resource）" }
        require(src.left >= 0 && src.top >= 0) { "源矩形原点为负：(${src.left},${src.top})（$resource）" }
        require(src.left + src.width <= tex.width && src.top + src.height <= tex.height) {
            "源矩形越界：(${src.left},${src.top}) ${src.width}x${src.height} 超出 ${tex.width} x ${tex.height}（$resource）"
        }
        require(naturalWidthPx > 0 && naturalHeightPx > 0) {
            "自然尺寸非法：${naturalWidthPx}x$naturalHeightPx（$resource）"
        }
        if (pixels != null) {
            require(pixels.size == tex.width * tex.height * RGBA_BPP) {
                "像素字节 ${pixels.size} != ${tex.width}*${tex.height}*$RGBA_BPP（$resource）"
            }
        }
    }

    private companion object {
        const val RGBA_BPP = 4
    }
}

/** 纹理像素尺寸。 */
class TexSize(val width: Int, val height: Int)

/** 位图内的源子矩形（像素，左上角 + 宽高，已裁到纹理边界内）。 */
class SourceBox(val left: Int, val top: Int, val width: Int, val height: Int)

/**
 * 一张**画面级**图片四边形：绝对画布坐标、自带 z（CBG / `SETIMAGELAYERL` / div 覆盖块都走它）。
 *
 * 与内联图（`InlineGraphic.Image`）的分工：内联图的位置由行顶表 + 列游标算（编码器自己算），
 * 画面级图的落点是视图侧按归并序（`CbgDrawOrder.merge`）定好的 —— 后者把「谁压谁」
 * 的知识留在拥有它的那一层（视图），编码器只照着画。
 *
 * @property colorArgb 顶点色 RGB（脚本色可能只带 `0xRRGGBB`；alpha 走 [opacity]）
 * @property opacity 顶点色 alpha（0..255；0 = 显式全透明，255 = 不透明缺省），由编码器写进顶点色高 8 位
 * @property flipX 水平镜像（脚本给负宽）
 * @property flipY 垂直镜像（脚本给负高）
 */
class SceneQuad(
    val image: FrameImage,
    val dst: FloatRect,
    /** 绘制 z（装配器末端紧凑重编号会改写，见 CAP-13）。 */
    var z: Short,
    val colorArgb: Int = OPAQUE_WHITE,
    val flipX: Boolean = false,
    val flipY: Boolean = false,
    /** 父容器裁剪（v2 每实例 clip，编解码见 [Clip]）；[Clip.NONE] = 不裁剪。 */
    val clip: Clip = Clip.NONE,
    val opacity: Int = OPAQUE_ALPHA,
    /**
     * 4×5 颜色矩阵（20 个 f32，行优先；第 5 列为 0..255 刻度偏移，shader 内除 255 归一）。
     *
     * null / 长度非 20 / 恒等矩阵 → 该 quad 走普通 alpha 路径，不进矩阵表；非空有效矩阵时
     * 装配层已把 [opacity] 置为不透明（矩阵分支不再叠 opacity / 顶点 tint，见 C#
     * `EmueraConsole.cs:1977-1980`、`ImageLayerManager.cs:129-138` 矩阵优先于 Opacity）。
     */
    val colorMatrix: FloatArray? = null,
) {
    companion object {
        const val OPAQUE_WHITE: Int = 0xFFFFFFFF.toInt()
        const val OPAQUE_ALPHA: Int = 255
    }
}

/**
 * 场景里的一块**纯色**（div 覆盖块的底色、四边框条带、子行色块与按下叠色）。
 *
 * 归属理由与 [SceneQuad] 相同：块几何由视图侧 `DivOverlayPlanner` 算好（圆角、边框宽、内容盒），
 * 编码器不该自己再推一遍。
 *
 * @property radiusArgb 四角半径（像素，**TL/TR/BR/BL** 序，与 `Block.radiusPx` 同序）；
 *   null = 直角。非 null 时编码器发一条 `QUAD_FLAG_ROUNDED`（片元距离场），
 *   不逐角拆三角形 —— 二游卡片/弹窗的圆角形状就靠这一条
 * @property gradientArgb 横向渐变停点（ARGB，等间距铺满 [dst]）；null = 用 [colorArgb] 纯色。
 *   只有 `radiusArgb == null` 时才走渐变（圆角 + 渐变没有 wire 表达，见 [FrameIr.QUAD_FLAG_ROUNDED]）
 * @property clip 父容器裁剪（内容盒）
 */
class SceneSolid(
    val dst: FloatRect,
    val colorArgb: Int,
    var z: Short,
    val radiusPx: FloatArray? = null,
    val gradientArgb: IntArray? = null,
    val clip: Clip = Clip.NONE,
)

/**
 * 场景里的一段**文本**（div 子行 / 正文行）：字形序列 + 绝对落点 + **已定好的**颜色。
 *
 * 颜色为什么在视图侧定：同一段字形在焦点/按下时要换 `ButtonColor`（`ConsoleStyledString.cs:105-112`），
 * 那是命中层的知识；编码器只认「画什么色」，不去查命中表 —— 否则每个调用点都得记得问一次。
 *
 * @property glyphs 逐字形（[com.kotera.port.render.GlyphKey]）；缺帧回落的 altText 也走这里
 *   （视图侧把字符串拆成字形键，编码器按同一套笔位累进铺装）
 * @property colorArgb 前景色（含不透明位；焦点态已换成 `ButtonColor`）
 * @property clip 父容器裁剪（div 内容盒）
 * @property vertical 竖排意图（§17.3 `flags.bit5`）：true 时编码器把 `TEXT_STYLE_FLAG_VERTICAL`
 *   写进样式 flags，渲染侧纵列推进。当前视图/装配侧尚无竖排来源，缺省 false；该字段是视图→编码器
 *   的唯一透传缝，后续竖排入口在 [SceneText] 上置位即可。
 */
class SceneText(
    val glyphs: List<GlyphKey>,
    val originX: Float,
    val rowTopPx: Float,
    val colorArgb: Int,
    var z: Short,
    val clip: Clip = Clip.NONE,
    val vertical: Boolean = false,
    /** 逐字形前进格数（旧 Canvas 逐字 `drawText + textScaleX` 的输入；null = 整段整形）。 */
    val glyphAdvancesCells: FloatArray? = null,
) {
    companion object {
        /** 一条显示列表命令 → 字形段（正文路径的缺省口径：前景色 + 不裁剪 + 横排）。 */
        fun of(cmd: DrawCmd, originX: Float, rowTopPx: Float, z: Short): SceneText = SceneText(
            cmd.glyphs,
            originX,
            rowTopPx,
            cmd.fore or 0xFF000000.toInt(),
            z,
        )
    }
}

/**
 * 本帧的图片集合：**只有一条通道** —— 视图侧算好落点与 z 的 [SceneQuad] 序列，
 * 外加 div 覆盖块的纯色片 [solids] 与子行文本 [texts]（三者共用同一条 z 序）。
 *
 * 内联图（`PRINT_IMG` / 竖带块）与画面级图（CBG / 图层 / div）都从 [scene] 出：
 * 几何的权威在视图侧（[com.kotera.port.render.canvas.CanvasConsoleView] 的 `inlineQuads` /
 * `cbgGeometry`，与 Canvas oracle 共用同一份算术），编码器只按 z 与序画 —— 两条路径
 * 各自算一遍位置，就是「wgpu 偏半格」这类漂移的来源。
 *
 * 空集合 = 旧行为（只有字形/色块）。
 */
class FrameImages(
    val scene: List<SceneQuad> = emptyList(),
    val solids: List<SceneSolid> = emptyList(),
    val texts: List<SceneText> = emptyList(),
    /**
     * 主正文/主内联图形所在 z 档（CAP-13）：场景装配末端把各逻辑层紧凑重编号后，正文层
     * 的边界值由装配器给出。直接构造 `FrameImages` 的手工夹具缺省 0 = 老口径。
     */
    val mainTextZ: Short = 0,
) {
    val isEmpty: Boolean get() = scene.isEmpty() && solids.isEmpty() && texts.isEmpty()

    companion object {
        val EMPTY = FrameImages()
    }
}

/**
 * 一条图片 quad 的**外观**（顶点色 + 翻转位），与几何分开成一组。
 *
 * 拆出来的理由：翻转位的语义是「UV 交换」，属于采样而不是位置；把它和 `dst` 混在同一张
 * 参数表里，调用点很容易漏传（负宽脚本给的是镜像，不是零宽）。
 *
 * @property colorArgb 顶点色（ARGB；alpha 在编码时补 `0xFF`）
 * @property flipX 水平镜像（脚本给负宽）
 * @property flipY 垂直镜像（脚本给负高）
 */
class QuadLook(
    val colorArgb: Int = OPAQUE_WHITE,
    val flipX: Boolean = false,
    val flipY: Boolean = false,
) {
    companion object {
        const val OPAQUE_WHITE: Int = 0xFFFFFFFF.toInt()

        /** 默认外观：白色、不翻转。 */
        val PLAIN = QuadLook()
    }
}
