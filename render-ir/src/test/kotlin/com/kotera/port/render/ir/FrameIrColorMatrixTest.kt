package com.kotera.port.render.ir

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * bit0 颜色矩阵扩展块的定向往返用例：编码去重 / 恒等与 null / 非 20 长度剔除、解码回填与
 * 下标侧表。线格式口径与 Rust `crates/frame-ir` 的 `FrameBuilder` / `Frame::decode` 同表。
 */
class FrameIrColorMatrixTest {

    /** 4×5 恒等矩阵（对角 1、其余 0、偏移列 0）。 */
    private fun identityMatrix(): FloatArray = FloatArray(20) { 0f }.apply {
        this[0] = 1f
        this[6] = 1f
        this[12] = 1f
        this[18] = 1f
    }

    /** R↔B 互换矩阵（行优先 4×5，第 5 列偏移全 0）。 */
    private fun swapRedBlue(): FloatArray = FloatArray(20) { 0f }.apply {
        this[0] = 0f; this[1] = 0f; this[2] = 1f; this[3] = 0f; this[4] = 0f
        this[5] = 0f; this[6] = 1f; this[7] = 0f; this[8] = 0f; this[9] = 0f
        this[10] = 1f; this[11] = 0f; this[12] = 0f; this[13] = 0f; this[14] = 0f
        this[15] = 0f; this[16] = 0f; this[17] = 0f; this[18] = 1f; this[19] = 0f
    }

    /** alpha 减半矩阵（直通 RGB，alpha 行乘 0.5）。 */
    private fun alphaHalf(): FloatArray = FloatArray(20) { 0f }.apply {
        this[0] = 1f
        this[6] = 1f
        this[12] = 1f
        this[18] = 0.5f
    }

    private fun spec(matrix: FloatArray?): QuadInstSpec = QuadInstSpec(
        id = 1L,
        dst = FloatRect(0f, 0f, 16f, 16f),
        uv = FloatRect(0f, 0f, 1f, 1f),
        colorArgb = 0xFFFFFFFF.toInt(),
        colorMatrix = matrix,
    )

    @Test
    fun matrices_dedup_and_round_trip() {
        val swap = swapRedBlue()
        val alpha = alphaHalf()
        val builder = FrameIrBuilder.v5(16, 16)
        builder.quad(spec(swap))
        builder.quad(spec(swap)) // 位模式全等 → 同一下标
        builder.quad(spec(alpha))
        val frame = FrameIrReader.decode(builder.encode())

        assertEquals(2, frame.colorMatrices.size, "两条不同矩阵入表")
        assertEquals(listOf(0, 0, 1), frame.quadMatrixIndices)
        assertContentEquals(swap, frame.quads[0].colorMatrix!!)
        assertContentEquals(swap, frame.quads[1].colorMatrix!!)
        assertContentEquals(alpha, frame.quads[2].colorMatrix!!)
    }

    @Test
    fun identity_null_and_wrong_length_map_to_none() {
        val builder = FrameIrBuilder.v5(16, 16)
        builder.quad(spec(identityMatrix())) // 恒等 → 不进表
        builder.quad(spec(null))
        builder.quad(spec(FloatArray(19))) // 非 20 → 不进表
        val frame = FrameIrReader.decode(builder.encode())

        assertEquals(0, frame.colorMatrices.size)
        // 无矩阵块时不发出下标侧表，逐 quad 由读取侧回填 NONE。
        assertEquals(0, frame.quadMatrixIndices.size)
        frame.quads.forEach { assertNull(it.colorMatrix) }
    }

    @Test
    fun null_matrix_frame_carries_no_matrix_block() {
        val builder = FrameIrBuilder.v5(16, 16)
        builder.quad(spec(null))
        val frame = FrameIrReader.decode(builder.encode())
        assertEquals(0, frame.colorMatrices.size)
        assertEquals(0, frame.quadMatrixIndices.size)
        assertNull(frame.quads.single().colorMatrix)
    }
}
