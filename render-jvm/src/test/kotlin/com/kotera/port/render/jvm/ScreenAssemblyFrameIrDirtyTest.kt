package com.kotera.port.render.jvm

import com.kotera.port.core.code.CodeBuilder
import com.kotera.port.core.code.Opcode
import com.kotera.port.core.host.CbgLayerSnapshot
import com.kotera.port.core.host.GRAPHICS_SLOT
import com.kotera.port.core.host.GraphicsBuffer
import com.kotera.port.core.host.GraphicsPool
import com.kotera.port.core.loader.BootMetadata
import com.kotera.port.core.proc.FuncMeta
import com.kotera.port.core.proc.GameSession
import com.kotera.port.core.proc.SessionIdentity
import com.kotera.port.core.proc.SessionRuntime
import com.kotera.port.core.proc.SessionUi
import com.kotera.port.render.ir.FrameIr
import com.kotera.port.render.ir.FrameIrDirtyConfig
import com.kotera.port.render.ir.FrameIrDirtyRect
import com.kotera.port.render.ir.FrameIrEncoder
import com.kotera.port.render.ir.FrameIrReader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * ScreenAssembly → FrameIR v5 脏矩形生产接线（WAVE-18 frameir-v5-wire）。
 *
 * 直测生产装配口（真实 [ScreenAssembly] + 最小 [GameSession] + `GraphicsPool` 的 CBG gid 图层）：
 * - 默认配置仍产 v4（128 B 头、无脏段），与显式 `FrameIrDirtyConfig.DISABLED` 逐字节一致；
 * - `enabled = true` 首帧为 v5 + 整幅 PERSISTENT 上传；
 * - 同纹理像素变化后的帧产出 DIRTY 补丁上传 + 脏矩形；
 * - 同纹理未变化只 touch（保守：不伪造脏矩形）；
 * - 关闭态即便像素变化也绝不产 v5 / DIRTY。
 */
class ScreenAssemblyFrameIrDirtyTest {

    private val gid = 5
    private val texW = 4
    private val texH = 4

    private fun defaultPixels(): IntArray = IntArray(texW * texH) { 0xFF102030.toInt() }

    private fun newSession(): GameSession {
        val root = Files.createTempDirectory("screen-assembly-frameir-dirty-")
        val b = CodeBuilder()
        val entry = b.declareFunction("ENTRY", b.here(), arity = 0, slotCount = 2)
        b.emit(Opcode._RET, 0, 0, 0, 1)
        return GameSession(
            sessionIdentity = SessionIdentity(
                gameRoot = root,
                program = b.build(entry),
                metadata = BootMetadata(functions = listOf(FuncMeta(index = 0, key = "ENTRY"))),
            ),
            sessionRuntime = SessionRuntime(),
            sessionUi = SessionUi(consoleWidth = COLUMNS),
        )
    }

    /**
     * 装配一份真实 ScreenAssembly：[dirty] == null 时不传 `frameIrDirty`（走缺省参数，验证默认零变化）。
     * CBG gid 图层直接经 [GraphicsLayer.setCbgLayers] 注入（与 `CBGSETG` 的宿主落点同一方法）。
     */
    private fun assemble(dirty: FrameIrDirtyConfig?, pixels: IntArray = defaultPixels()): Pair<ScreenAssembly, GraphicsBuffer> {
        val session = newSession()
        val pool = session.store.aux.slot(GRAPHICS_SLOT) { GraphicsPool() }
        val buffer = pool.get(gid)
        buffer.createFrom(texW, texH, pixels)
        val assembly = if (dirty == null) {
            ScreenAssembly(
                session = session,
                columns = COLUMNS,
                screenW = 2400,
                screenH = 1350,
                densityDpi = 160,
                referenceRender = false,
            )
        } else {
            ScreenAssembly(
                session = session,
                columns = COLUMNS,
                screenW = 2400,
                screenH = 1350,
                densityDpi = 160,
                referenceRender = false,
                frameIrDirty = dirty,
            )
        }
        pushLayer(assembly)
        return assembly to buffer
    }

    private fun pushLayer(assembly: ScreenAssembly) {
        assembly.graphicsLayer.setCbgLayers(
            listOf(
                CbgLayerSnapshot(
                    depth = 0,
                    x = 0,
                    y = 0,
                    spriteName = null,
                    gid = gid,
                    widthPx = 0,
                    heightPx = 0,
                ),
            ),
        )
    }

    /** 重推图层推高 `graphicsLayer.revision` 让 pump 认定为脏帧并重画命令快照。 */
    private fun pumpRedraw(assembly: ScreenAssembly) {
        pushLayer(assembly)
        assertNotNull(assembly.pump(), "图层换代后 pump 必须产出一帧")
    }

    @Test
    fun default_config_keeps_v4_wire_path_byte_for_byte() {
        val (defaultAssembly, _) = assemble(null)
        val (disabledAssembly, _) = assemble(FrameIrDirtyConfig.DISABLED)

        assertEquals(FrameIrDirtyConfig.DISABLED, defaultAssembly.frameIrDirty, "缺省必须是 DISABLED")
        assertNotNull(defaultAssembly.pump())
        assertNotNull(disabledAssembly.pump())
        val bytes = defaultAssembly.encodeFrameIr()
        val disabledBytes = disabledAssembly.encodeFrameIr()

        assertContentEquals(disabledBytes, bytes, "缺省与显式 DISABLED 必须逐字节一致")
        assertEquals(FrameIr.VERSION_V4, le16(bytes, OFF_VERSION), "默认配置必须写 v4")
        val frame = FrameIrReader.decode(bytes)
        assertEquals(FrameIr.VERSION_V4, frame.header.version)
        assertEquals(0L, frame.header.counts.dirtyRects)
        assertTrue(frame.dirtyRects.isEmpty())
        val upload = frame.uploads.entries.single()
        assertEquals(FrameIr.UPLOAD_FLAG_PERSISTENT, upload.flags)
        assertEquals(texW * texH * 4, upload.pixels.length)
        assertContentEquals(bytes, FrameIrEncoder.encodeDecoded(frame), "v4 线格式往返必须逐字节还原")
    }

    @Test
    fun dirty_enabled_first_frame_is_v5_with_full_persistent_upload() {
        val (assembly, _) = assemble(FrameIrDirtyConfig(enabled = true))
        assertTrue(assembly.frameIrDirty.enabled)
        assertNotNull(assembly.pump())
        val bytes = assembly.encodeFrameIr()

        assertEquals(FrameIr.VERSION, le16(bytes, OFF_VERSION), "开启脏生产首帧必须是 v5")
        val frame = FrameIrReader.decode(bytes)
        assertEquals(FrameIr.VERSION, frame.header.version)
        assertEquals(0L, frame.header.counts.dirtyRects, "首帧无缓存，不得伪造脏矩形")
        assertTrue(frame.dirtyRects.isEmpty())
        val upload = frame.uploads.entries.single()
        assertEquals(0, upload.flags and FrameIr.UPLOAD_FLAG_DIRTY, "首帧必须是整幅上传而非 DIRTY 补丁")
        assertEquals(FrameIr.UPLOAD_FLAG_PERSISTENT, upload.flags)
        assertEquals(texW, upload.width)
        assertEquals(texH, upload.height)
        assertEquals(texW * texH * 4, upload.pixels.length)
        assertContentEquals(bytes, FrameIrEncoder.encodeDecoded(frame), "v5 线格式往返必须逐字节还原")
    }

    @Test
    fun dirty_enabled_changed_pixels_emit_dirty_patch_and_rect() {
        val (assembly, buffer) = assemble(FrameIrDirtyConfig(enabled = true))
        assertNotNull(assembly.pump())
        assembly.encodeFrameIr() // 首帧：建立缓存（整幅 PERSISTENT）

        // 改动相邻两行各一像素：行 1 的 x=1、行 2 的 x=2 ⇒ 一个合并行带 (1,1,2,2)。
        buffer.setPixel(1, 1, RED)
        buffer.setPixel(2, 2, GREEN)
        pumpRedraw(assembly)
        val bytes = assembly.encodeFrameIr()

        assertEquals(FrameIr.VERSION, le16(bytes, OFF_VERSION))
        val frame = FrameIrReader.decode(bytes)
        assertEquals(1L, frame.header.counts.dirtyRects)
        assertEquals(listOf(FrameIrDirtyRect(0, 1, 1, 2, 2)), frame.dirtyRects)
        val upload = frame.uploads.entries.single()
        assertEquals(FrameIr.UPLOAD_FLAG_PERSISTENT or FrameIr.UPLOAD_FLAG_DIRTY, upload.flags)
        assertEquals(texW, upload.width)
        assertEquals(texH, upload.height)
        assertEquals(2 * 2 * 4, upload.pixels.length, "补丁载荷 = w*h*4")
        val patch = frame.uploads.pixelsOf(upload)
        // 局部 (0,0) = 纹理 (1,1) → RED；局部 (1,1) = 纹理 (2,2) → GREEN（RGBA 字节序）。
        assertContentEquals(byteArrayOf(0xFF.toByte(), 0, 0, 0xFF.toByte()), patch.copyOfRange(0, 4))
        assertContentEquals(byteArrayOf(0, 0xFF.toByte(), 0, 0xFF.toByte()), patch.copyOfRange(12, 16))
        assertContentEquals(bytes, FrameIrEncoder.encodeDecoded(frame), "v5 脏帧往返必须逐字节还原")
    }

    @Test
    fun dirty_enabled_unchanged_scene_touches_without_dirty_rect() {
        val (assembly, _) = assemble(FrameIrDirtyConfig(enabled = true))
        assertNotNull(assembly.pump())
        assembly.encodeFrameIr() // 首帧：整幅上传

        pumpRedraw(assembly)
        val bytes = assembly.encodeFrameIr()

        val frame = FrameIrReader.decode(bytes)
        assertEquals(FrameIr.VERSION, frame.header.version)
        assertTrue(frame.dirtyRects.isEmpty(), "像素未变不得发脏矩形")
        val upload = frame.uploads.entries.single()
        assertEquals(
            FrameIr.UPLOAD_FLAG_PERSISTENT,
            upload.flags,
            "未变化纹理只能 touch（PERSISTENT 零字节），不得退化为整幅重传或 DIRTY",
        )
        assertEquals(0, upload.pixels.length)
    }

    @Test
    fun dirty_disabled_never_emits_v5_or_dirty_even_after_pixel_change() {
        val (assembly, buffer) = assemble(FrameIrDirtyConfig.DISABLED)
        assertNotNull(assembly.pump())
        assembly.encodeFrameIr()

        buffer.setPixel(1, 1, RED)
        pumpRedraw(assembly)
        val bytes = assembly.encodeFrameIr()

        assertEquals(FrameIr.VERSION_V4, le16(bytes, OFF_VERSION), "关闭态永远写 v4")
        val frame = FrameIrReader.decode(bytes)
        assertEquals(FrameIr.VERSION_V4, frame.header.version)
        assertTrue(frame.dirtyRects.isEmpty())
        for (upload in frame.uploads.entries) {
            assertEquals(0, upload.flags and FrameIr.UPLOAD_FLAG_DIRTY, "关闭态不得出现 DIRTY 上传")
        }
    }

    @Test
    fun markInputDirty_makes_otherwise_clean_pump_produce_frame() {
        val (assembly, _) = assemble(null)
        assertNotNull(assembly.pump())
        assembly.encodeFrameIr()

        assertNull(assembly.pump(), "无变化的二泵不产帧（脏值闸门）")
        assembly.markInputDirty()
        assertNotNull(assembly.pump(), "输入缓冲编辑置脏后必须产出一帧（回显覆盖层重绘）")
    }

    private companion object {
        const val COLUMNS = 199
        const val OFF_VERSION = 4
        const val RED = 0xFFFF0000.toInt()
        const val GREEN = 0xFF00FF00.toInt()

        fun le16(bytes: ByteArray, offset: Int): Int =
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getShort(offset).toInt() and 0xFFFF
    }
}
