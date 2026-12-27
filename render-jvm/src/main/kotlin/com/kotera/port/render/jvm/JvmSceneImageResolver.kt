package com.kotera.port.render.jvm

import com.kotera.port.render.ir.FrameImage
import com.kotera.port.render.ir.FrameImagePlacement
import com.kotera.port.render.ir.FrameIrEncoder
import com.kotera.port.render.ir.FrameIrIds
import com.kotera.port.render.ir.FrameSceneImageResolver
import com.kotera.port.render.ir.SourceBox
import com.kotera.port.render.ir.TexSize
import com.kotera.port.render.view.GraphicGeometry

/** KTX2 上传缝：桌面实现调 C ABI `kotera_host_upload_ktx2`；测试可注入假实现。 */
fun interface Ktx2Uploader {
    fun upload(handle: Long, generation: Int, bytes: ByteArray): Boolean
}

/**
 * 桌面图片源：`JvmImageFrames`（ImageIO/WebP 解码）→ [FrameImage]。
 *
 * 图片优先走阶段 2 的 **KTX2 + Basis Universal** 链路：同名 `foo.ktx2` 侧车存在时，
 * 调 [ktx2] 把压缩包交给 Rust 转码上显存，帧里只给 `pixels=null` 的 touch。
 * 侧车不存在才回退 RGBA8（旧素材的兼容面，不作为新资源口径）。
 *
 * 几何不在这里：`FrameIrSceneAssembler` 拿 `FrameImage.src*` / `tex*` 自己算落点。
 */
class JvmSceneImageResolver(
    private val frames: JvmImageFrames,
    /**
     * 上传淘汰回执开关（默认开）。开：渲染核心报告 touch 失败的纹理后清掉 [sent]/[gidSent]，
     * 下一帧整幅重传；关：回到旧逻辑（不回执清理），留作排障回滚口。
     */
    private val evictionFeedback: Boolean = true,
    // 保持在末位：调用点可继续用尾随 lambda 传 KTX2 上传缝。
    private val ktx2: Ktx2Uploader? = null,
) : FrameSceneImageResolver {

    private val sent = HashSet<Long>()
    private val ktx2Cache = HashMap<String, ByteArray?>()

    /**
     * gid 图层已上传的解码帧（键 = 纹理 id）：同一 `DecodedPixels` 实例（数组引用与写代数都没变）
     * 才只 touch；原地重写会因 `pixelRevision` 换代产出新实例并重传。按名/按 gid 两条路互不干扰。
     */
    private val gidSent = HashMap<Long, DecodedPixels>()

    /**
     * 渲染核心回执：[missingIds] 是本帧 `ImageStore::touch` 失败的独立纹理 id（已被 LRU 淘汰或
     * 从未上传）。清掉这些 id 的 [sent]/[gidSent] 记录，下一帧 [image]/[imageByGid] 会重新带
     * 整幅像素（有 KTX2 侧车时重走 `uploadKtx2`）；[ktx2Cache] 保留不动。[truncated] 为 true
     * 表示回执溢出 32 条上限，保守清空全部已发送记录，避免上限之外的纹理永久缺图。
     */
    fun onFrameStats(missingIds: LongArray, truncated: Boolean = false) {
        if (!evictionFeedback) return
        if (truncated) {
            sent.clear()
            gidSent.clear()
            return
        }
        for (id in missingIds) {
            sent.remove(id)
            gidSent.remove(id)
        }
    }

    override fun image(resource: String, upload: Boolean): FrameImage? {
        val frame = frames.frame(resource)
        val decoded = frame?.handle as? DecodedPixels
        val result = if (frame == null || decoded == null) {
            null
        } else if (decoded.width <= 0 || decoded.height <= 0) {
            null
        } else {
            val rect = GraphicGeometry.sourceRectClipped(
                frame.srcX,
                frame.srcY,
                frame.srcW,
                frame.srcH,
                decoded.width,
                decoded.height,
            )
            if (rect == null) {
                null
            } else {
                val texId = FrameIrIds.textureId(resource, decoded.width, decoded.height)
                val base = FrameImage(
                    resource = resource,
                    textureId = texId,
                    tex = TexSize(decoded.width, decoded.height),
                    src = SourceBox(
                        rect[GraphicGeometry.RECT_LEFT],
                        rect[GraphicGeometry.RECT_TOP],
                        rect[GraphicGeometry.RECT_RIGHT] - rect[GraphicGeometry.RECT_LEFT],
                        rect[GraphicGeometry.RECT_BOTTOM] - rect[GraphicGeometry.RECT_TOP],
                    ),
                    pixels = null,
                )
                val uploader = ktx2
                // 源矩形裁剪产物（DecodedPixels.region）不是整幅基图：KTX2 侧车描述整张 sheet，
                // 尺寸与裁剪纹理对不上 ⇒ 跳过侧车，直接传裁剪后的 RGBA8。
                val compressed = if (decoded.region) {
                    null
                } else {
                    uploader?.let {
                        ktx2Cache.getOrPut(resource) { frames.ktx2File(resource)?.readBytes() }
                    }
                }
                when {
                    uploader == null -> uploadRgba(resource, upload, decoded, texId, base.src)
                    compressed == null -> uploadRgba(resource, upload, decoded, texId, base.src)
                    !sent.contains(texId) && !uploader.upload(texId, KTX2_GENERATION, compressed) ->
                        // KTX2 上传失败：退回 RGBA8，避免「图静默消失」比坏纹理更糟的假通过。
                        uploadRgba(resource, upload, decoded, texId, base.src)
                    else -> {
                        sent.add(texId)
                        base
                    }
                }
            }
        }
        return result
    }

    /**
     * 带落位元数据的取图：div 子行 `<img>` 的 DestBaseSize / DestBasePosition / 动画偏移。
     * 帧源仍是 [JvmImageFrames.frame]（与 Canvas / 内联图同一份解析），纹理按名路
     * [image] 走 KTX2 侧车或 RGBA8 回退。
     */
    override fun placedImage(resource: String, upload: Boolean): FrameImagePlacement? {
        val frame = frames.frame(resource)
        val image = if (frame != null) image(resource, upload) else null
        return if (frame != null && image != null) FrameImagePlacement(image, frame) else null
    }

    /**
     * gid 图层取图：key 用 `#gid<gid>`（与 Android 侧 `BitmapQuad` 身份键同式），纹理 id 走
     * [FrameIrIds.textureId]；首帧或像素数组换代带 RGBA8，未变只 touch（`pixels = null`）。
     */
    override fun imageByGid(gid: Int, upload: Boolean): FrameImage? {
        val decoded = if (gid < 0) null else frames.frameByGid(gid)?.handle as? DecodedPixels
        val size = if (decoded != null && decoded.width > 0 && decoded.height > 0) {
            decoded.width to decoded.height
        } else {
            null
        }
        val key = "#gid$gid"
        val texId = size?.let { FrameIrIds.textureId(key, it.first, it.second) } ?: 0L
        val previous = gidSent[texId]
        return if (decoded == null || size == null) {
            null
        } else if (!upload && previous == null) {
            null
        } else {
            val pixels = if (previous === decoded) {
                null
            } else {
                gidSent[texId] = decoded
                FrameIrEncoder.argbToRgba(decoded.pixels)
            }
            FrameImage(
                resource = key,
                textureId = texId,
                tex = TexSize(size.first, size.second),
                src = SourceBox(0, 0, size.first, size.second),
                pixels = pixels,
            )
        }
    }

    private fun uploadRgba(
        resource: String,
        upload: Boolean,
        decoded: DecodedPixels,
        texId: Long,
        src: SourceBox,
    ): FrameImage? {
        if (!upload && !sent.contains(texId)) return null
        val pixels = if (upload && sent.add(texId)) {
            FrameIrEncoder.argbToRgba(decoded.pixels)
        } else {
            null
        }
        return FrameImage(
            resource = resource,
            textureId = texId,
            tex = TexSize(decoded.width, decoded.height),
            src = src,
            pixels = pixels,
        )
    }

    private companion object {
        /** 同名同尺寸、像素换代才 +1；本轮静态资源固定 1。 */
        const val KTX2_GENERATION = 1
    }
}
