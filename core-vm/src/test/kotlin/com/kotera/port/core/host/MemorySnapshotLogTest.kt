package com.kotera.port.core.host

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 六相位快照的纯形态与滚动账（MEMBUDGET-1 / W1 第二批）。
 *
 * 断的是「写出来的形状」与「节流/去重/裁剪三条纪律」，不涉及 Android 采样本身
 * （那一路在 `:app` 的 `PssSampler`，JVM 侧只验它的纯格式化）。
 */
class MemorySnapshotLogTest {

    private val mib = 1024L * 1024L

    private fun snap(phase: String = "boot", heap: Long = 312L * mib, pss: Long = 690L * mib) =
        MemorySnapshot(
            phase = phase,
            elapsedMs = 1_234L,
            heapUsed = heap,
            heapMax = 512L * mib,
            pssTotal = pss,
            pssDalvik = 437L * mib,
            pssNative = 99L * mib,
            pssOther = 154L * mib,
            pssCalibrated = false,
            nativeHeapAllocated = 121L * mib,
            nativeCacheBytes = 64L * mib,
            scratchInFlight = 12L * mib,
        )

    /** 未标定的分母必须显式写 `(uncal)`：不许把「拍的数」装成填充率。 */
    @Test
    fun `未校准的分母写成uncal`() {
        val line = snap().format()
        assertTrue(line.contains("pss=690MiB(uncal)"), line)
        assertTrue(line.contains("dv=437 nat=99 oth=154"), line)
        assertTrue(line.contains("heap=312/512MiB"), line)
        assertTrue(line.contains("scr=12MiB"), line)
    }

    /** 校准后不再带 uncal 标记（快照只报读数；百分比在 `MemoryBudget.describe` 那侧算）。 */
    @Test
    fun `校准后不再标uncal`() {
        val line = snap().copy(pssCalibrated = true, pssTotal = 512L * mib).format()
        assertTrue(line.contains("pss=512MiB "), line)
        assertTrue(!line.contains("uncal"), line)
    }

    /** 未知字段整段消失，不写 `?MiB` 占位（占位会被下游读成 0）。 */
    @Test
    fun `未知字段不占位`() {
        val line = MemorySnapshot(phase = "boot", elapsedMs = 0L).format()
        assertEquals("snap t=0ms phase=boot heap=?/?MiB pss=?", line)
    }

    /** 相邻重复读数在间隔内被去重；`force` 无视去重。 */
    @Test
    fun `相邻重复被去重而force穿透`() {
        val log = MemorySnapshotLog(minIntervalMs = 1_000L)
        assertNotNull(log.maybeAppend(0L, snap()))
        assertNull(log.maybeAppend(200L, snap()), "同相位同读数 200ms 内重复 ⇒ 丢弃")
        assertNotNull(log.maybeAppend(200L, snap(), force = true), "force 必须落")
        assertNotNull(log.maybeAppend(1_500L, snap()), "过了间隔就重新落")
        assertEquals(3, log.size())
    }

    /** 换相位即使读数一样也要落：场景切换的增量正是靠这一条读出来的。 */
    @Test
    fun `换相位不去重`() {
        val log = MemorySnapshotLog(minIntervalMs = 1_000L)
        assertNotNull(log.maybeAppend(0L, snap(phase = "scene.enter")))
        assertNotNull(log.maybeAppend(100L, snap(phase = "scene.leave")))
        assertEquals(2, log.size())
    }

    /** 环形表只留最后 maxLines 行，返回的全文与表同构。 */
    @Test
    fun `环形表只留最后若干行`() {
        val log = MemorySnapshotLog(maxLines = 3, minIntervalMs = 0L)
        repeat(5) { i ->
            log.maybeAppend(i.toLong() * 10L, snap(phase = "day.$i"))
        }
        val lines = log.lines()
        assertEquals(3, lines.size)
        assertTrue(lines.last().contains("phase=day.4"), lines.last())
        assertTrue(lines.first().contains("phase=day.2"), lines.first())
    }

    /** 参数非法当场炸（构造期），不许静默跑成零行账。 */
    @Test
    fun `非法参数在构造期就炸`() {
        var threw = false
        runCatching { MemorySnapshotLog(maxLines = 0) }.onFailure { threw = true }
        assertTrue(threw, "maxLines=0 必须拒绝")
    }
}
