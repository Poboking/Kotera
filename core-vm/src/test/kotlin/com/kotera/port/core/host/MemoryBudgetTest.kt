package com.kotera.port.core.host

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 统一账本的纯函数面（MEMBUDGET-1 / W1）。
 *
 * 全部喂入参 —— 本机 `Runtime.maxMemory()` 几十 GiB，拿真读数测 512 MiB 挡的形状只会测到
 * 「保留线被上限夹到 64 MiB」那一支（同 `HeapReserveTest` 的口径）。
 */
class MemoryBudgetTest {

    private val mib = 1024L * 1024L
    private val heap512 = 512L * mib

    private fun limits(
        pixels: Long = 128L * mib,
        code: Long = 67L * mib,
        native: Long = 384L * mib,
    ): MemoryBudget.Limits = MemoryBudget.limitsOf(heap512, pixels, code, native)

    /** 额度镜像：scratch 取 `heap/4`，reserve 与 [HeapReserve] 同源（512 挡 32 MiB）。 */
    @Test
    fun `额度镜像按份额取临时与保留`() {
        val l = limits()
        assertEquals(128L * mib, l.scratch)
        assertEquals(32L * mib, l.reserve)
        assertEquals(128L + 67L + 384L, l.evictableTotal / mib)
        assertEquals(128L + 67L + 384L + 128L + 32L, l.totalCap / mib)
    }

    /** 堆上限不可知（0）= 不设额度，不拿拍出来的绝对值截桌面装置。 */
    @Test
    fun `堆上限不可知时额度为零`() {
        val l = MemoryBudget.limitsOf(heapMax = 0L, pixels = 0L, code = 0L, nativeCaches = 0L)
        assertEquals(0L, l.scratch)
        assertEquals(0L, l.reserve)
    }

    /** 统一指标取两条边界的较大者：Java 堆与 PSS 各能单独把进程判紧。 */
    @Test
    fun `统一指标取堆与PSS的较大者`() {
        val heapHigh = MemoryBudget.Reading(
            heapUsed = 480L * mib, heapMax = heap512,
            pssBytes = 500L * mib, processCeilingBytes = 1024L * mib,
        )
        assertEquals(480.0 / 512.0, MemoryBudget.indexOf(heapHigh), 1e-9)

        val pssHigh = MemoryBudget.Reading(
            heapUsed = 256L * mib, heapMax = heap512,
            pssBytes = 900L * mib, processCeilingBytes = 1024L * mib, pssCalibrated = true,
        )
        assertEquals(900.0 / 1024.0, MemoryBudget.indexOf(pssHigh), 1e-9)
    }

    /** 缺一项只算另一项；两项都缺按 0（未知不硬判紧）。 */
    @Test
    fun `读数缺失只算另一项`() {
        val onlyHeap = MemoryBudget.Reading(heapUsed = 256L * mib, heapMax = heap512)
        assertEquals(0.5, MemoryBudget.indexOf(onlyHeap), 1e-9)
        val onlyPss = MemoryBudget.Reading(
            pssBytes = 512L * mib, processCeilingBytes = 1024L * mib, pssCalibrated = true,
        )
        assertEquals(0.5, MemoryBudget.indexOf(onlyPss), 1e-9)
        assertEquals(0.0, MemoryBudget.indexOf(MemoryBudget.Reading()), 1e-9)
    }

    /** 三档边界取闭区间下沿：0.88 起 TIGHT、0.94 起 CRITICAL。 */
    @Test
    fun `压力三档的边界`() {
        assertEquals(MemoryBudget.Pressure.NORMAL, MemoryBudget.pressureOf(0.0))
        assertEquals(MemoryBudget.Pressure.NORMAL, MemoryBudget.pressureOf(0.8799))
        assertEquals(MemoryBudget.Pressure.TIGHT, MemoryBudget.pressureOf(MemoryBudget.TIGHT_INDEX))
        assertEquals(MemoryBudget.Pressure.TIGHT, MemoryBudget.pressureOf(0.9399))
        assertEquals(MemoryBudget.Pressure.CRITICAL, MemoryBudget.pressureOf(MemoryBudget.CRITICAL_INDEX))
        assertEquals(MemoryBudget.Pressure.CRITICAL, MemoryBudget.pressureOf(1.2))
    }

    /**
     * PSS 换不成可花额度：同一份 Java 堆读数下，PSS 从 300 MiB 涨到 1000 MiB，
     * `spendableBytes` 一字节都不变（它能判「紧」，不能判「还能要多少」）。
     */
    @Test
    fun `PSS不参与可花额度`() {
        val used = 400L * mib
        val spendable = MemoryBudget.spendableBytes(used, heap512)
        assertEquals(HeapReserve.spendableBytes(heap512 - used, heap512), spendable)
        // 反证：把 PSS 打满只改压力档，不改可花额度（分母须已校准，否则 PSS 不参与，见下一例）。
        val lowPss = MemoryBudget.Reading(
            used, heap512, pssBytes = 300L * mib, processCeilingBytes = 1024L * mib, pssCalibrated = true,
        )
        val highPss = MemoryBudget.Reading(
            used, heap512, pssBytes = 1000L * mib, processCeilingBytes = 1024L * mib, pssCalibrated = true,
        )
        assertEquals(MemoryBudget.Pressure.NORMAL, MemoryBudget.pressureOf(MemoryBudget.indexOf(lowPss)))
        assertEquals(MemoryBudget.Pressure.CRITICAL, MemoryBudget.pressureOf(MemoryBudget.indexOf(highPss)))
        assertEquals(spendable, MemoryBudget.spendableBytes(highPss.heapUsed, highPss.heapMax))
    }

    /**
     * 未校准的分母不参与压力判定（主人 2026-12-01）：同一份读数，标 `pssCalibrated=false`
     * 时 PSS 分支必须整段失效 —— 只按 Java 堆算；标 true 才吃 max。
     */
    @Test
    fun `未校准的PSS分支不参与压力`() {
        val uncalibrated = MemoryBudget.Reading(
            heapUsed = 100L * mib, heapMax = heap512,
            pssBytes = 1000L * mib, processCeilingBytes = 1024L * mib,
        )
        assertEquals(100.0 / 512.0, MemoryBudget.indexOf(uncalibrated), 1e-9, "未校准 ⇒ 只算堆")
        assertEquals(
            MemoryBudget.Pressure.NORMAL,
            MemoryBudget.pressureOf(MemoryBudget.indexOf(uncalibrated)),
        )
        val calibrated = uncalibrated.copy(pssCalibrated = true)
        assertEquals(1000.0 / 1024.0, MemoryBudget.indexOf(calibrated), 1e-9, "校准后才取 max")
        // 分母缺失同理：校准了但分母是 -1 也不参与。
        val noCeiling = calibrated.copy(processCeilingBytes = -1L)
        assertEquals(100.0 / 512.0, MemoryBudget.indexOf(noCeiling), 1e-9)
    }

    /** 临时额度记账：在飞与峰值分别记，多还钳到 0（不抛）。 */
    @Test
    fun `临时额度记账的在飞与峰值`() {
        val ledger = MemoryBudget.Ledger()
        ledger.enter(64L * mib)
        ledger.enter(32L * mib)
        assertEquals(96L * mib, ledger.inFlightBytes())
        assertEquals(96L * mib, ledger.peakBytes())
        ledger.exit(64L * mib)
        assertEquals(32L * mib, ledger.inFlightBytes())
        assertEquals(96L * mib, ledger.peakBytes(), "峰值不随归还回落")
        ledger.exit(64L * mib)
        assertEquals(0L, ledger.inFlightBytes(), "多还钳到 0")
        assertEquals(2L, ledger.enterCount(), "只有两次进入")
        assertEquals(0L, ledger.denialCount())
        assertTrue(ledger.describe().contains("peak=96"))
    }

    /** 诊断行的 -1 写 `?`：没读到不许装成零占用。 */
    @Test
    fun `诊断行不把缺失读数写成零`() {
        val line = MemoryBudget.describe(limits(), MemoryBudget.Reading())
        assertTrue(line.contains("heap ?/?"), line)
        assertTrue(line.contains("pss ?/?"), line)
        assertTrue(line.contains("cap px128 code67 nat384 natpx0 scr128 rsv32"), line)
    }

    /** 有读数时，诊断行给百分比与档位，且**额度与读数分列**（不许拿额度冒充占用）。 */
    @Test
    fun `诊断行分列额度与读数`() {
        val r = MemoryBudget.Reading(
            heapUsed = 480L * mib, heapMax = heap512,
            pssBytes = 690L * mib, processCeilingBytes = 768L * mib, pssCalibrated = true,
            nativeCacheBytes = 90L * mib,
        )
        val line = MemoryBudget.describe(limits(), r, nativeLabel = "90")
        assertTrue(line.contains("heap 480/512 (93%)"), line)
        assertTrue(line.contains("pss 690/768 (89%)"), line)
        assertTrue(line.contains("tight"), line)
        assertTrue(line.contains("nat-live 90"), line)
    }

    /** 未校准的诊断行写 `(uncal)` 且不把 PSS 折算成档位（堆 93% 那档自己就 tight，PSS 不冒充）。 */
    @Test
    fun `未校准诊断行写uncal`() {
        val r = MemoryBudget.Reading(
            heapUsed = 100L * mib, heapMax = heap512,
            pssBytes = 690L * mib, processCeilingBytes = 768L * mib,
            dalvikPssBytes = 437L * mib, nativePssBytes = 99L * mib, otherPssBytes = 154L * mib,
        )
        val line = MemoryBudget.describe(limits(), r)
        assertTrue(line.contains("pss 690/768 (uncal)"), line)
        assertTrue(line.contains("dv=437 nat=99 oth=154"), line)
        assertTrue(line.contains(" ok "), "PSS 未校准 ⇒ 不得把进程级 89% 算成 tight：$line")
    }

    /**
     * 内存紧张恢复的**装置面**（契约 §5-6 的纯 JVM 那一半）。
     *
     * 真机读数真值仍 `BLOCKED(无设备)`；这里交付的是可复跑判据：同一份读数口径下，
     * 档位随堆填充率单调升降，且回落即回 NORMAL —— **不许黏住**（黏住就等于一次紧张
     * 之后永久降档，玩家再也拿不回缓存加速面）。
     */
    @Test
    fun `紧张档位随读数升降且回落可逆`() {
        fun band(used: Long): MemoryBudget.Pressure = MemoryBudget.pressureOf(
            MemoryBudget.indexOf(MemoryBudget.Reading(heapUsed = used, heapMax = heap512)),
        )

        assertEquals(MemoryBudget.Pressure.NORMAL, band(256L * mib), "50% = ok")
        assertEquals(MemoryBudget.Pressure.TIGHT, band(455L * mib), "88.9% = tight")
        assertEquals(MemoryBudget.Pressure.CRITICAL, band(490L * mib), "95.7% = crit")
        assertEquals(MemoryBudget.Pressure.TIGHT, band(455L * mib), "回落一档 ⇒ tight")
        assertEquals(MemoryBudget.Pressure.NORMAL, band(256L * mib), "回到 NORMAL，不得黏住")

        // 同一条恢复路：可花额度必须跟着回升，否则「回 NORMAL」只是标签变了。
        assertTrue(
            MemoryBudget.spendableBytes(256L * mib, heap512) >
                MemoryBudget.spendableBytes(490L * mib, heap512),
            "回落之后可花额度必须回升",
        )
    }
}
