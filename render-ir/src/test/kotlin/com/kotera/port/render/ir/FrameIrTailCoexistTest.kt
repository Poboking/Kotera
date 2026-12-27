package com.kotera.port.render.ir

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * bit0 颜色矩阵块与 bit1 文本 advances 尾段同帧共存测试（CAP-70M × CAP-51/54 合流口径）。
 *
 * 线序约定：基础段（含 dirty）→ bit0 颜色矩阵块 → bit1 text_advances 块；flags 两位按位或。
 * `FrameIrReader` 同时服务桌面 JVM 宿主与 `encodeDecoded` 往返，两种可选段必须互不吞字节。
 */
class FrameIrTailCoexistTest {

    private fun swapRedBlue(): FloatArray = FloatArray(20).apply {
        this[2] = 1f
        this[6] = 1f
        this[8] = 1f
        this[18] = 1f
    }

    private fun quadSpec(matrix: FloatArray?): QuadInstSpec = QuadInstSpec(
        id = 7L,
        dst = FloatRect(0f, 0f, 16f, 16f),
        uv = FloatRect(0f, 0f, 1f, 1f),
        colorArgb = 0xFFFFFFFF.toInt(),
        colorMatrix = matrix,
    )

    private fun buildFrame(
        withMatrix: Boolean,
        withAdvances: Boolean,
        v5: Boolean,
    ): ByteArray {
        val b = if (v5) FrameIrBuilder.v5(64, 32) else FrameIrBuilder(64, 32)
        val style = TextStyleSpec(
            fontId = 0L, sizeQ = 384, weight = 400, letterSpacingQ = 0, lineHeightQ = 0,
            featuresOn = 0, featuresOff = 0, lang = ByteArray(4), script = ByteArray(4),
            flags = 0, align = 0, wrap = 0, maxLines = 0, firstIndentQ = 0, hangingIndentQ = 0,
            outlinePx = 0, glowPx = 0, shadowDx = 0, shadowDy = 0, outlineColor = 0,
            shadowColor = 0, tabStopQ = 0, pad0 = 0, extra = 0, pad1 = 0,
        )
        val sid = b.textStyle(style)
        val (o0, l0) = b.pushText("ABC")
        val r0 = b.textRun(TextRunSpec(floatArrayOf(0f, 0f, 40f, 20f), o0, l0, sid.toLong(), 0xFFFFFFFFL, 0, 0, 0))
        val (o1, l1) = b.pushText("DEFG")
        val r1 = b.textRun(TextRunSpec(floatArrayOf(0f, 20f, 40f, 40f), o1, l1, sid.toLong(), 0xFFFFFFFFL, 0, 0, 0))
        if (withMatrix) {
            b.quad(quadSpec(swapRedBlue()))
        } else {
            b.quad(quadSpec(null))
        }
        b.quad(quadSpec(null))
        if (withAdvances) b.textAdvances(r1, floatArrayOf(13.5f, 27f, 40.25f, 8f))
        b.textAdvances(r0, floatArrayOf()) // 空切片不登记
        return b.encode()
    }

    @Test
    fun both_tails_flags_and_decode_and_reencode_round_trip() {
        for (v5 in listOf(false, true)) {
            for (withMatrix in listOf(false, true)) {
                for (withAdvances in listOf(false, true)) {
                    assertTailCombination(v5, withMatrix, withAdvances)
                }
            }
        }
    }

    private fun assertTailCombination(v5: Boolean, withMatrix: Boolean, withAdvances: Boolean) {
        val bytes = buildFrame(withMatrix, withAdvances, v5)
        val decoded = FrameIrReader.decode(bytes)
        val expectedFlags = (if (withMatrix) FrameIr.MATRIX_FLAG_BIT else 0) or
            (if (withAdvances) FrameIr.HEADER_FLAG_TEXT_ADVANCES else 0)
        assertEquals(expectedFlags, decoded.header.flags, "v5=$v5 m=$withMatrix a=$withAdvances")

        if (withMatrix) {
            assertEquals(1, decoded.colorMatrices.size)
            assertEquals(2, decoded.quadMatrixIndices.size)
            assertContentEquals(swapRedBlue(), decoded.quads[0].colorMatrix!!)
            assertNull(decoded.quads[1].colorMatrix)
        } else {
            assertEquals(0, decoded.colorMatrices.size)
            decoded.quads.forEach { assertNull(it.colorMatrix) }
        }

        if (withAdvances) {
            assertEquals(1, decoded.textAdvances.size)
            assertEquals(1, decoded.textAdvances[0].runIndex)
            assertContentEquals(floatArrayOf(13.5f, 27f, 40.25f, 8f), decoded.textAdvances[0].advances)
        } else {
            assertEquals(0, decoded.textAdvances.size)
        }

        assertContentEquals(bytes, FrameIrEncoder.encodeDecoded(decoded), "encodeDecoded 必须逐字节还原")
    }
}
