package com.eratw.port.core.mech.host

import com.eratw.port.core.mech.MechanicCatalog
import com.eratw.port.core.mech.MechanicTier
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

/**
 * 宿主门禁（契约 `CONTRACT-HIMERA-W2` 的 §3-M0 判据 ② / ③ / ④ / ⑤ / ⑥ 的宿主侧）。
 *
 * ④ 的「零分配」在这里被钉成三条可读的计数器：工厂调用数 0、机制回调数 0、整表全关时报告是
 * 共享实例（`assertSame`，即该路径没有 new）。
 */
class MechanicHostTest {
    private val sidecar = MechSaveSidecar()

    @Test
    fun `判据四 NONE 档零回调零分配`() {
        val first = FakeMechanic("mech.a")
        val second = FakeMechanic("mech.b")
        val catalog = MechanicCatalog.of(first, second)
        val gate = MechTierGate.fromCatalog(catalog)
            .withOverride("mech.a", MechanicTier.NONE)
            .withOverride("mech.b", MechanicTier.NONE)
        val factory = CountingContextFactory()
        val host = MechanicHost(catalog, gate, factory)

        val report = host.sessionStart()
        assertSame(MechDispatchReport.NONE, report, "整表全关必须走共享报告（零分配）")
        assertEquals(0, report.called)

        host.dayTick(3)
        host.turnTick(1L)
        host.charaEvent(0, "any")
        assertEquals(0, first.totalCalls(), "NONE 档不得被回调")
        assertEquals(0, second.totalCalls(), "NONE 档不得被回调")
        assertEquals(0, factory.created, "NONE 档不得构造 context")
        assertTrue(host.diagnostics.isEmpty())

        // 跳过数只在非共享报告上有意义（共享实例不区分「跳过了几个」）：混档另起一套实例再断言。
        val mixedFirst = FakeMechanic("mech.a")
        val mixedSecond = FakeMechanic("mech.b")
        val mixedCatalog = MechanicCatalog.of(mixedFirst, mixedSecond)
        val mixedGate = MechTierGate.fromCatalog(mixedCatalog).withOverride("mech.a", MechanicTier.NONE)
        val mixedReport = MechanicHost(mixedCatalog, mixedGate, CountingContextFactory()).turnTick(1L)
        assertEquals(1, mixedReport.called)
        assertEquals(1, mixedReport.skippedNone)
        assertEquals(0, mixedFirst.turnTicks)
        assertEquals(1, mixedSecond.turnTicks)
    }

    @Test
    fun `判据五 单机制抛异常不影响其它且下一轮照常`() {
        val bad = FakeMechanic("mech.bad").also { it.failOn = "day" }
        val good = FakeMechanic("mech.good")
        val catalog = MechanicCatalog.of(bad, good)
        val host = MechanicHost(catalog, MechTierGate.fromCatalog(catalog), CountingContextFactory())

        val report = host.dayTick(5)
        assertEquals(1, good.dayTicks, "好机制必须照常跑完")
        assertEquals(5, good.lastDay)
        assertEquals(1, report.called, "called 只统计成功的回调（失败进 failures）")
        assertEquals(1, report.failures.size)
        assertEquals("mech.bad", report.failures.single().mechanicId)
        assertEquals(MechPhase.DAY_TICK, report.failures.single().phase)
        assertTrue(report.failures.single().message.contains("IllegalStateException"))
        assertEquals(1, host.failuresOf("mech.bad"))
        assertEquals(0, host.failuresOf("mech.good"))

        bad.failOn = null
        val next = host.dayTick(6)
        assertTrue(next.isClean, "隔离只停本轮，下一轮必须照常")
        assertEquals(2, bad.dayTicks)
        assertEquals(2, good.dayTicks)
    }

    @Test
    fun `注册序即分发序`() {
        val sink = mutableListOf<String>()
        val one = FakeMechanic("mech.one").also { it.orderSink = sink }
        val two = FakeMechanic("mech.two").also { it.orderSink = sink }
        val three = FakeMechanic("mech.three").also { it.orderSink = sink }
        val catalog = MechanicCatalog.of(three, one, two)
        val host = MechanicHost(catalog, MechTierGate.fromCatalog(catalog), CountingContextFactory())

        host.turnTick(1L)
        assertEquals(listOf("turn:mech.three", "turn:mech.one", "turn:mech.two"), sink)
    }

    @Test
    fun `时钟从宿主写进上下文`() {
        val mechanic = FakeMechanic("mech.a")
        val catalog = MechanicCatalog.of(mechanic)
        val host = MechanicHost(catalog, MechTierGate.fromCatalog(catalog), CountingContextFactory())

        host.dayTick(42)
        assertEquals(42, mechanic.lastCtx?.day)
        host.turnTick(7L)
        assertEquals(7L, mechanic.lastCtx?.turn)
    }

    @Test
    fun `判据三 坏容器 fail-closed 且不吞旧档`(@TempDir dir: Path) {
        val section = FakeSection("mech.a", payload = byteArrayOf(0x11, 0x22, 0x33, 0x44))
        val catalog = MechanicCatalog.of(FakeMechanic("mech.a", section = section))
        val path = dir.resolve(MechSaveSidecar.FILE_NAME)
        val host = MechanicHost(catalog, MechTierGate.fromCatalog(catalog), CountingContextFactory())

        assertTrue(host.saveSidecar(path) is MechSaveResult.Written)
        val good = Files.readAllBytes(path)
        val marker = byteArrayOf(0x11, 0x22, 0x33, 0x44)
        val position = indexOf(good, marker)
        assertTrue(position >= 0, "测试装置必须能定位 payload")
        good[position] = 0x7F
        Files.write(path, good)
        val corrupted = Files.readAllBytes(path)

        val load = host.loadSidecar(path)
        assertTrue(load is MechLoadResult.Corrupt, "坏 CRC 必须 fail-closed，实际=$load")
        assertTrue(host.saveBlockedReason.orEmpty().contains("CRC"))

        val save = host.saveSidecar(path)
        assertTrue(save is MechSaveResult.Blocked, "save-blocked 期间必须拒绝写，实际=$save")
        assertContentEquals(corrupted, Files.readAllBytes(path), "旧档一个字节都不许被覆盖")
    }

    @Test
    fun `判据二 未知段经宿主往返逐字节保留`(@TempDir dir: Path) {
        val section = FakeSection("mech.a", payload = byteArrayOf(1, 2, 3))
        val catalog = MechanicCatalog.of(FakeMechanic("mech.a", section = section))
        val path = dir.resolve(MechSaveSidecar.FILE_NAME)
        val unknownPayload = ByteArray(24) { (it * 3).toByte() }
        sidecar.save(
            path,
            listOf(
                MechSection("mech.a", 1, byteArrayOf(9)),
                MechSection("mech.future", 3, unknownPayload),
            ),
        )
        val host = MechanicHost(catalog, MechTierGate.fromCatalog(catalog), CountingContextFactory())

        val load = host.loadSidecar(path)
        assertTrue(load is MechLoadResult.Loaded)
        assertEquals(1, (load as MechLoadResult.Loaded).decodedSections)
        assertEquals(1, load.preservedSections)
        assertEquals(listOf("mech.future"), host.preservedSectionIds)
        assertContentEquals(byteArrayOf(9), section.payload, "解码要覆盖机制自己的段")

        assertTrue(host.saveSidecar(path) is MechSaveResult.Written)
        val reread = (sidecar.load(path) as MechSidecarLoad.Loaded).sections
        assertEquals(listOf("mech.a", "mech.future"), reread.map { it.id })
        assertEquals(3, reread[1].version)
        assertContentEquals(unknownPayload, reread[1].payload, "未知段必须写回原字节")
        assertEquals(1, reread[0].version)
        assertContentEquals(byteArrayOf(9), reread[0].payload, "机制段应由 encode 重新产出")
    }

    @Test
    fun `判据六 段缺失是空态不报错`(@TempDir dir: Path) {
        val catalog = MechanicCatalog.of(FakeMechanic("mech.a", section = FakeSection("mech.a")))
        val host = MechanicHost(catalog, MechTierGate.fromCatalog(catalog), CountingContextFactory())
        val path = dir.resolve(MechSaveSidecar.FILE_NAME)

        assertEquals(MechLoadResult.Empty, host.loadSidecar(path))
        assertNull(host.saveBlockedReason)
        assertEquals(0, host.loadedSectionCount)
        assertTrue(host.diagnostics.isEmpty(), "缺席不是事件，不许留诊断")
        assertTrue(host.saveSidecar(path) is MechSaveResult.Written, "空态之后必须能正常写")
    }

    @Test
    fun `编码失败整份不写`(@TempDir dir: Path) {
        val broken = FakeSection("mech.broken", payload = byteArrayOf(1))
        val healthy = FakeSection("mech.healthy", payload = byteArrayOf(2, 2))
        val catalog = MechanicCatalog.of(
            FakeMechanic("mech.broken", section = broken),
            FakeMechanic("mech.healthy", section = healthy),
        )
        val path = dir.resolve(MechSaveSidecar.FILE_NAME)
        val host = MechanicHost(catalog, MechTierGate.fromCatalog(catalog), CountingContextFactory())
        assertTrue(host.saveSidecar(path) is MechSaveResult.Written)
        val before = Files.readAllBytes(path)

        broken.throwOnEncode = true
        val result = host.saveSidecar(path)
        assertTrue(result is MechSaveResult.Failed, "半份侧车比没有更坏，必须整份不写")
        assertEquals(MechPhase.SAVE_ENCODE, (result as MechSaveResult.Failed).diagnostic?.phase)
        assertContentEquals(before, Files.readAllBytes(path))
    }

    @Test
    fun `关了档的机制其段按未知段原样保留`(@TempDir dir: Path) {
        val section = FakeSection("mech.a", payload = byteArrayOf(4, 5, 6))
        val catalog = MechanicCatalog.of(FakeMechanic("mech.a", section = section))
        val gate = MechTierGate.fromCatalog(catalog).withOverride("mech.a", MechanicTier.NONE)
        val path = dir.resolve(MechSaveSidecar.FILE_NAME)
        sidecar.save(path, listOf(MechSection("mech.a", 1, byteArrayOf(4, 5, 6))))
        val host = MechanicHost(catalog, gate, CountingContextFactory())

        val load = host.loadSidecar(path)
        assertEquals(0, (load as MechLoadResult.Loaded).decodedSections, "NONE 档不参与解码")
        assertEquals(listOf("mech.a"), host.preservedSectionIds)

        assertTrue(host.saveSidecar(path) is MechSaveResult.Written)
        val reread = (sidecar.load(path) as MechSidecarLoad.Loaded).sections
        assertEquals(listOf("mech.a"), reread.map { it.id })
        assertContentEquals(byteArrayOf(4, 5, 6), reread[0].payload, "关档不丢数据：原字节带回")
    }

    private fun indexOf(haystack: ByteArray, needle: ByteArray): Int {
        if (needle.isEmpty() || haystack.size < needle.size) return -1
        val limit = haystack.size - needle.size
        return (0..limit).firstOrNull { start ->
            needle.indices.all { offset -> haystack[start + offset] == needle[offset] }
        } ?: -1
    }
}
