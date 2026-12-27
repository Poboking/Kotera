package com.kotera.port.render.ir

private const val BYTE_MASK = 0xFF
private const val BYTE_MASK_L = 0xFFL
private const val SHIFT_8 = 8
private const val U32_BYTES = 4
private const val FNV64_OFFSET = -0x340d631b7bdddcdbL // 0xcbf29ce484222325
private const val FNV64_PRIME = 0x100000001b3L
private const val FNV32_OFFSET = -0x7ee3623b // 0x811c9dc5
private const val FNV32_PRIME = 0x01000193

/**
 * FrameIR v1 的**常量与标识哈希** —— 与 Rust `crates/frame-ir` 逐字节同源。
 *
 * ## 为什么标识是哈希而不是自增 id
 *
 * 帧合同不携带图集布局：Kotlin 只说「我要这个字形」，图集分配（槽位、UV、淘汰）
 * 全部归渲染核心独占。因此字形的身份必须**双端独立可算**：
 * `(字体名, styleMask, 码位, 字号)` 的 FNV-1a 64。任何一侧改了哈希函数，
 * 另一侧就会静默查不到图集 —— 所以 `glyphId("Saitamaar", 0, 0x3042, 24)` 的金标值
 * `0x42d89919d782a568` 写死在两边的单测里。
 */
object FrameIrIds {

    /** 字形槽位 id：FNV-1a 64 over `fontName(utf8) || 0x00 || styleMask || cp(LE32) || size(LE32)`。 */
    fun glyphId(fontName: String, styleMask: Int, codePoint: Int, sizePx: Int): Long {
        var h = FNV64_OFFSET
        for (b in fontName.toByteArray(Charsets.UTF_8)) {
            h = h xor (b.toLong() and BYTE_MASK_L)
            h *= FNV64_PRIME
        }
        h = h xor 0L // 字段分隔符
        h *= FNV64_PRIME
        h = h xor (styleMask.toLong() and BYTE_MASK_L)
        h *= FNV64_PRIME
        for (b in u32Le(codePoint)) {
            h = h xor (b.toLong() and BYTE_MASK_L)
            h *= FNV64_PRIME
        }
        for (b in u32Le(sizePx)) {
            h = h xor (b.toLong() and BYTE_MASK_L)
            h *= FNV64_PRIME
        }
        return h
    }

    /** 字体族 id：FNV-1a 32 over 族名 UTF-8。字体字节走带外 `registerFont`，帧内只出现本 id。 */
    fun fontId(family: String): Int {
        var h = FNV32_OFFSET
        for (b in family.toByteArray(Charsets.UTF_8)) {
            h = h xor (b.toInt() and BYTE_MASK)
            h *= FNV32_PRIME
        }
        return h
    }

    /**
     * 独立纹理 id：FNV-1a 64 over `"tex\0"(utf8) || resource(utf8) || w(LE32) || h(LE32)`。
     *
     * 与 Rust [`texture_id`] 逐字节同源（金标：`textureId("Saitamaar", 0x3042, 24)` =
     * `0x84573ee4deb3b999`）。尺寸并进哈希 = 「同名换图（尺寸变了）必换 id」，
     * 渲染核心因此不需要任何失效通知。
     */
    fun textureId(resource: String, widthPx: Int, heightPx: Int): Long {
        var h = FNV64_OFFSET
        for (b in TEXTURE_DOMAIN) {
            h = h xor (b.toLong() and BYTE_MASK_L)
            h *= FNV64_PRIME
        }
        for (b in resource.toByteArray(Charsets.UTF_8)) {
            h = h xor (b.toLong() and BYTE_MASK_L)
            h *= FNV64_PRIME
        }
        for (b in u32Le(widthPx)) {
            h = h xor (b.toLong() and BYTE_MASK_L)
            h *= FNV64_PRIME
        }
        for (b in u32Le(heightPx)) {
            h = h xor (b.toLong() and BYTE_MASK_L)
            h *= FNV64_PRIME
        }
        return h
    }

    /**
     * 带**源矩形**的独立纹理 id（RGBA8 路只上传 sprite 的 src 子矩形时用）：
     * FNV-1a 64 over `"texr\0" || resource(utf8) || srcX(LE32) || srcY(LE32) || w(LE32) || h(LE32)`。
     *
     * 同一资源名的不同子矩形（动画 sprite 逐帧换 `srcX/srcY`、同尺寸不同帧）必须拿到不同显存键，
     * 否则后一帧会被当成「同一张纹理只 touch」而卡在第一帧。与整图 [textureId] 用不同域前缀，
     * 64 位哈希不会与整图 id 撞（渲染核心只把 id 当不透明键）。
     */
    fun textureRegionId(resource: String, srcX: Int, srcY: Int, widthPx: Int, heightPx: Int): Long {
        var h = FNV64_OFFSET
        for (b in TEXTURE_REGION_DOMAIN) {
            h = h xor (b.toLong() and BYTE_MASK_L)
            h *= FNV64_PRIME
        }
        for (b in resource.toByteArray(Charsets.UTF_8)) {
            h = h xor (b.toLong() and BYTE_MASK_L)
            h *= FNV64_PRIME
        }
        for (v in intArrayOf(srcX, srcY, widthPx, heightPx)) {
            for (b in u32Le(v)) {
                h = h xor (b.toLong() and BYTE_MASK_L)
                h *= FNV64_PRIME
            }
        }
        return h
    }

    private fun u32Le(v: Int): ByteArray {
        val out = ByteArray(U32_BYTES)
        for (i in 0 until U32_BYTES) out[i] = ((v ushr (i * SHIFT_8)) and BYTE_MASK).toByte()
        return out
    }

    /** `"tex\0"` —— 独立纹理的哈希域前缀，与字形（字体名开头）天然不撞。 */
    private val TEXTURE_DOMAIN = byteArrayOf('t'.code.toByte(), 'e'.code.toByte(), 'x'.code.toByte(), 0)

    /** `"texr\0"` —— 带源矩形的独立纹理域前缀（与整图 [TEXTURE_DOMAIN] 分开）。 */
    private val TEXTURE_REGION_DOMAIN =
        byteArrayOf('t'.code.toByte(), 'e'.code.toByte(), 'x'.code.toByte(), 'r'.code.toByte(), 0)
}
