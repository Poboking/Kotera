package com.eratw.port.core.mech.host

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

/**
 * 侧车容器门禁（契约 `CONTRACT-HIMERA-W2` 的 §3-M0 判据 ① / ② / ③ / ⑥）。
 *
 * 这一组只测**容器本身**：字节往返、未知段、坏 CRC、空态。宿主侧的 save-blocked 编排在
 * `MechanicHostTest` 里测（同一判据的两半，别把两件事混在一个文件里看读数）。
 */
class MechSaveSidecarTest {
    private val sidecar = MechSaveSidecar()

    @Test
    fun `判据一 十三段容器往返逐字节`() {
        val sections = (0 until 13).map { index ->
            MechSection(
                id = "mech.s$index",
                version = (index % 3) + 1,
                payload = ByteArray(index * 7 + 1) { (it + index).toByte() },
            )
        }
        val first = sidecar.encode(sections)
        val decoded = sidecar.decode(first)
        assertEquals(13, decoded.size, "解出的段数必须等于写入的 13 段")
        decoded.forEachIndexed { index, section ->
            assertEquals(sections[index].id, section.id)
            assertEquals(sections[index].version, section.version)
            assertContentEquals(sections[index].payload, section.payload)
        }
        val second = sidecar.encode(decoded)
        assertContentEquals(first, second, "13 段容器必须往返逐字节相同")
    }

    @Test
    fun `判据二 未知段按原字节保留且顺序不变`() {
        val sections = listOf(
            MechSection("mech.known", 1, byteArrayOf(9, 9, 9)),
            MechSection("mech.unknown.from.future", 7, byteArrayOf(1, 2, 3, 4, 5)),
            MechSection("mech.known2", 2, ByteArray(0)),
        )
        val decoded = sidecar.decode(sidecar.encode(sections))
        assertEquals(listOf("mech.known", "mech.unknown.from.future", "mech.known2"), decoded.map { it.id })
        val unknown = decoded[1]
        assertEquals(7, unknown.version)
        assertContentEquals(byteArrayOf(1, 2, 3, 4, 5), unknown.payload)
        assertContentEquals(sidecar.encode(sections), sidecar.encode(decoded), "未知段写回必须逐字节相同")
    }

    @Test
    fun `判据三 坏 CRC 判坏而不是静默通过`() {
        val marker = byteArrayOf(0x5A, 0x5A, 0x5A, 0x5A, 0x5A)
        val bytes = sidecar.encode(listOf(MechSection("mech.a", 1, marker.copyOf())))
        val position = indexOf(bytes, marker)
        assertTrue(position >= 0, "测试装置必须能在容器里定位 payload（否则本用例没有判定力）")
        bytes[position + 2] = (bytes[position + 2].toInt() xor 0x01).toByte()
        val error = assertFailsWith<MechSidecarException> { sidecar.decode(bytes) }
        assertTrue(error.message.orEmpty().contains("CRC"), "必须是 CRC 判坏，实际=${error.message}")
    }

    @Test
    fun `判据六 零段容器是空态且往返相同`() {
        val bytes = sidecar.encode(emptyList())
        assertEquals(emptyList(), sidecar.decode(bytes))
        assertContentEquals(bytes, sidecar.encode(emptyList()))
    }

    @Test
    fun `文件缺席与零字节都算空态`(@TempDir dir: Path) {
        val missing = dir.resolve("mech.bin")
        assertEquals(MechSidecarLoad.Missing, sidecar.load(missing))
        Files.write(missing, ByteArray(0))
        assertEquals(MechSidecarLoad.Missing, sidecar.load(missing))
    }

    @Test
    fun `写读回环且原子落盘`(@TempDir dir: Path) {
        val target = dir.resolve("slot").resolve(MechSaveSidecar.FILE_NAME)
        val sections = listOf(
            MechSection("mech.a", 1, byteArrayOf(1, 2, 3)),
            MechSection("mech.b", 2, ByteArray(64) { 7 }),
        )
        val written = sidecar.save(target, sections)
        assertTrue(Files.exists(target))
        val loaded = sidecar.load(target)
        assertTrue(loaded is MechSidecarLoad.Loaded, "写入后必须能读回，实际=$loaded")
        val decoded = (loaded as MechSidecarLoad.Loaded).sections
        assertEquals(2, decoded.size)
        assertContentEquals(sections[0].payload, decoded[0].payload)
        assertEquals(written, Files.size(target).toInt())
        assertTrue(Files.list(dir.resolve("slot")).noneMatch { it.fileName.toString().endsWith(".tmp") })
    }

    @Test
    fun `魔数不符判坏`() {
        val bytes = sidecar.encode(listOf(MechSection("mech.a", 1, byteArrayOf(1))))
        bytes[0] = 'X'.code.toByte()
        assertFailsWith<MechSidecarException> { sidecar.decode(bytes) }
    }

    @Test
    fun `截断判坏`() {
        val bytes = sidecar.encode(listOf(MechSection("mech.a", 1, ByteArray(32) { 1 })))
        assertFailsWith<MechSidecarException> { sidecar.decode(bytes.copyOf(bytes.size - 4)) }
    }

    @Test
    fun `尾部多余字节判坏`() {
        val bytes = sidecar.encode(listOf(MechSection("mech.a", 1, byteArrayOf(1))))
        assertFailsWith<MechSidecarException> { sidecar.decode(bytes + byteArrayOf(0)) }
    }

    @Test
    fun `重复段 id 既不许写也不许读`() {
        assertFailsWith<IllegalArgumentException> {
            sidecar.encode(listOf(MechSection("mech.a", 1, byteArrayOf(1)), MechSection("mech.a", 2, byteArrayOf(2))))
        }
    }

    private fun indexOf(haystack: ByteArray, needle: ByteArray): Int {
        if (needle.isEmpty() || haystack.size < needle.size) return -1
        val limit = haystack.size - needle.size
        return (0..limit).firstOrNull { start ->
            needle.indices.all { offset -> haystack[start + offset] == needle[offset] }
        } ?: -1
    }
}
