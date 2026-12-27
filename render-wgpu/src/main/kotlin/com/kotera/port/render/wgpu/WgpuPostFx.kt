package com.kotera.port.render.wgpu

/**
 * 整帧染色乘子（1,1,1 = 不染）。三个分量可 >1（提亮），原生侧不做 8 位打包。
 */
data class WgpuTint(val r: Float = 1f, val g: Float = 1f, val b: Float = 1f) {
    companion object {
        /** 恒等（不染）。 */
        val NONE: WgpuTint = WgpuTint()
    }
}

/**
 * wgpu 渲染核心的后处理参数（M4：`bloom → grade(LUT) → tint/vignette`）。
 *
 * 缺省全部关闭 = 原生侧 `PostFx::is_off()` 成立，走**原来那条直接上屏路径**，逐字节与
 * 没有后处理时相同（`tests/post_fx.rs` 钉住）。任何一项非缺省才切到「场景纹理 + 链」。
 *
 * 与 Rust `canvas::post::PostFx` 的字段一一对应；线上格式见 [toFloats]（长度必须等于
 * [FLOAT_COUNT]，顺序即 ABI）。
 *
 * @param bloom bloom 强度（0 = 关）。线性加性权重。
 * @param grade 调色强度（0 = 关，1 = 完全按 LUT；LUT 缺省恒等）。
 * @param vignette 暗角强度（0 = 关，1 = 四角压黑）。
 * @param threshold bloom 亮部阈值（线性亮度，0..1）。
 * @param tint 整帧染色乘子。
 */
data class WgpuPostFx(
    val bloom: Float = 0f,
    val grade: Float = 0f,
    val vignette: Float = 0f,
    val threshold: Float = DEFAULT_THRESHOLD,
    val tint: WgpuTint = WgpuTint.NONE,
) {

    /** 是否等价于「全关」：原生侧据此会走原路径，不必下发。 */
    val isOff: Boolean
        get() = bloom <= 0f && grade <= 0f && vignette <= 0f && tint == WgpuTint.NONE

    /** 打包成原生 `setPost` 吃的一维数组：`[bloom, grade, tintR, tintG, tintB, vignette, threshold]`。 */
    fun toFloats(): FloatArray = floatArrayOf(
        bloom,
        grade,
        tint.r,
        tint.g,
        tint.b,
        vignette,
        threshold,
    )

    companion object {
        /** 原生 `PostFx::SLICE_LEN`：`toFloats()` 的长度必须正好是这个数。 */
        const val FLOAT_COUNT: Int = 7

        /** 与 Rust `PostFx::default().threshold` 同值。 */
        const val DEFAULT_THRESHOLD: Float = 0.75f

        /** 全关（默认）。 */
        val OFF: WgpuPostFx = WgpuPostFx()
    }
}
