package com.kotera.port.render.view

/**
 * 一张 KTX2 压缩纹理（Basis UASTC 4×4 + mip 链）：带外纹理载荷，运行时按设备能力
 * 转码成 BC7 / ASTC / ETC2 / RGBA8（Rust `ImageStore` 负责转码与上传）。
 *
 * 与 RGBA8 [com.kotera.port.render.ir.FrameImage] 的分工：KTX2 走 [Ktx2UploadSink] 单独传
 * （带外、按 textureId 幂等），帧里只给 `pixels = null` 的 touch；转码/上传失败由调用方
 * 回落 RGBA8 帧图（不静默丢图）。
 *
 * @property width KTX2 头里的 `pixelWidth`（= 源图宽）
 * @property height KTX2 头里的 `pixelHeight`（= 源图高）
 * @property bytes 整份 `.ktx2` 文件字节
 */
class Ktx2Texture(
    val width: Int,
    val height: Int,
    val bytes: ByteArray,
) {
    companion object {
        /** KTX 2.0 标识符（12 字节）：`AB 4B 54 58 20 32 30 BB 0D 0A 1A 0A`。 */
        private val MAGIC = byteArrayOf(
            0xAB.toByte(), 0x4B, 0x54, 0x58, 0x20, 0x32, 0x30, 0xBB.toByte(), 0x0D, 0x0A, 0x1A, 0x0A,
        )

        /** 头最少 48 字节（`vkFormat` 起连续 9 个 u32 + 索引段）；只读 `pixelWidth/pixelHeight` 要前 28 字节。 */
        private const val HEADER_MIN = 28
        private const val OFFSET_WIDTH = 20
        private const val OFFSET_HEIGHT = 24

        /**
         * 从整份 `.ktx2` 字节读头和尺寸（只解析 12 字节魔数 + 两个 LE u32，不解压不转码）。
         * 魔数不符 / 尺寸非正 / 字节不足一律 `null`（调用方按「无侧车」回落 RGBA8）。
         */
        fun ofBytes(bytes: ByteArray): Ktx2Texture? {
            if (bytes.size < HEADER_MIN) return null
            for (i in MAGIC.indices) {
                if (bytes[i] != MAGIC[i]) return null
            }
            val w = le32(bytes, OFFSET_WIDTH)
            val h = le32(bytes, OFFSET_HEIGHT)
            if (w <= 0 || h <= 0) return null
            return Ktx2Texture(w, h, bytes)
        }

        private fun le32(b: ByteArray, off: Int): Int =
            (b[off].toInt() and 0xFF) or
                ((b[off + 1].toInt() and 0xFF) shl 8) or
                ((b[off + 2].toInt() and 0xFF) shl 16) or
                ((b[off + 3].toInt() and 0xFF) shl 24)
    }
}

/**
 * 资源名 → KTX2 侧车。实现方：Android `SpriteBitmapSource`（按名索引 → `<gameRoot>/ktx2/<相对路径>.ktx2`）。
 *
 * 契约：
 * - 只认**文件层**图片（sprite 表未命中的按名文件）；sprite / gid 缓冲的像素是动态 RGBA，返回 `null`；
 * - 返回 `null` = 没有侧车（老素材/未打包）⇒ 调用方回落既有 RGBA8 位图路，语义不变。
 */
interface Ktx2FrameSource {
    fun ktx2(resource: String): Ktx2Texture?
}

/** KTX2 上传缝：壳层把 `WgpuRenderer.uploadKtx2` 包进来；返回 `false` = 上传失败（调用方回落 RGBA8）。 */
fun interface Ktx2UploadSink {
    fun uploadKtx2(textureId: Long, generation: Int, bytes: ByteArray): Boolean
}