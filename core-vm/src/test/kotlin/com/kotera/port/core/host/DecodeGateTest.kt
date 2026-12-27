package com.kotera.port.core.host

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * W3 出口反证（MEMBUDGET-1 / 契约 §4）：
 * - **超卖反证**：两线程同时 `request` 同一 cap，必有一拒（防超卖的唯一入口 = 同一把锁）；
 * - **Pin 反证**：护单表内在屏缓冲不进逐出集；
 * - **原子转交**：票据出账与 EVICTABLE 入账在同一次 [MemoryBudget.Ledger.transfer] 完成；
 * - **失败必抛**：拿不到额度抛 [ImageLoadFailure]，不是返回透明图。
 */
class DecodeGateTest {

    private val mib = 1024L * 1024L

    /**
     * 已武装的账本（W3-b 起 `Ledger.enabled` 默认 `false`）。
     *
     * 默认关是安全条件：接线方还没注入 `cap` 就生效的话，`request` 会因 `cap <= 0` 全拒，
     * 四条解码路径一起失败。所以所有「门禁真的会拒」的用例都必须显式武装。
     */
    private fun gated(): MemoryBudget.Ledger = MemoryBudget.Ledger().apply { enabled = true }

    // ------------------------------------------------------------------
    // ① 估峰值：K≥2 是硬下沿
    // ------------------------------------------------------------------

    @Test
    fun `估峰值按K2算且尺寸用长整型承接`() {
        // 122 MiB 级 sheet：K=1 会低估一半，K=2 才是契约下沿。
        val w = 3000
        val h = 2000
        assertEquals(4L * w * h * 2, DecodeGate.estimatePeak(w, h))
        // 6964×6191（契约 §3.1.1 点名的 sheet）必须走 Long 乘法链，逐字节对齐估值。
        val bigW = 6964
        val bigH = 6191
        val expected = 4L * bigW * bigH * 2
        assertEquals(expected, DecodeGate.estimatePeak(bigW, bigH))
        assertEquals(344_912_992L, expected, "约 329 MiB 峰值，K=1 会低估一半")
    }

    @Test
    fun `低估系数被钳到一不静默抬到二`() {
        assertEquals(4L * 10 * 10, DecodeGate.estimatePeak(10, 10, copies = 0.5))
        assertEquals(4L * 10 * 10 * 2, DecodeGate.estimatePeak(10, 10))
        assertEquals(0L, DecodeGate.estimatePeak(0, 10))
    }

    // ------------------------------------------------------------------
    // ② 超卖反证（契约 §4 第一条出口）
    // ------------------------------------------------------------------

    @Test
    fun `两线程同时申请必有一拒`() {
        val ledger = gated()
        val cap = 100L * mib
        val ask = 60L * mib
        val start = CountDownLatch(1)
        val done = CountDownLatch(2)
        val granted = AtomicInteger(0)
        val denied = AtomicInteger(0)

        val threads = (0 until 2).map {
            Thread {
                start.await(5, TimeUnit.SECONDS)
                val g = ledger.request(ask, cap)
                if (g != null) granted.incrementAndGet() else denied.incrementAndGet()
                done.countDown()
            }
        }
        threads.forEach { it.start() }
        start.countDown()
        assertTrue(done.await(5, TimeUnit.SECONDS), "两线程都跑完")

        assertEquals(1, granted.get(), "100 MiB cap 容不下两笔 60 MiB，只能给一张票")
        assertEquals(1, denied.get(), "另一笔必须当场被拒，不能超卖")
        assertEquals(ask, ledger.inFlightBytes())
        assertEquals(1L, ledger.denialCount())
    }

    @Test
    fun `同锁内连续申请累计不越cap`() {
        val ledger = gated()
        val cap = 100L * mib
        assertNotNull(ledger.request(60L * mib, cap))
        assertNull(ledger.request(41L * mib, cap), "60+41>100，必须拒")
        assertNotNull(ledger.request(40L * mib, cap), "60+40=100，恰好给")
        assertNull(ledger.request(1L * mib, cap), "已满，1 MiB 也拒")
        assertEquals(2L, ledger.denialCount(), "41 MiB 那笔和 1 MiB 那笔各拒一次")
    }

    @Test
    fun `零额票据永远成功且不占额度`() {
        val ledger = gated()
        ledger.request(100L * mib, 100L * mib)
        val free = ledger.request(0L, 0L)
        assertNotNull(free)
        ledger.release(free)
        ledger.transfer(free, 0L)
        assertEquals(100L * mib, ledger.inFlightBytes(), "零额票据归还/转交不改账")
    }

    // ------------------------------------------------------------------
    // ②-b 武装开关（W3-b 接线前置安全条件）
    // ------------------------------------------------------------------

    /**
     * 反向证明：未武装时 `cap = 0` 也发票、累计超 cap 也发票，但**照常记账**。
     *
     * 这是接线的安全前提：`GraphicsBuffer` / `GraphicsPool` 加字段会顶掉 L3 链常量
     * （`GraphicsBuffer.kt:2093`），四条路径的注入只能由组长在重落链常量那一波做。
     * 在那之前 `Ledger` 必须躺在「只记账、永不拒」的状态里 —— 否则宿主一注入而没配
     * `cap`，全部解码当场被拒。
     */
    @Test
    fun `未武装时永不拒单但仍记账`() {
        val ledger = MemoryBudget.Ledger()
        assertTrue(!ledger.enabled, "默认必须是未武装")
        assertNotNull(ledger.request(200L * mib, 0L), "未武装 ⇒ cap=0 也给票")
        assertNotNull(ledger.request(200L * mib, 0L), "累计超 cap 也不拒")
        assertEquals(0L, ledger.denialCount(), "未武装时拒单计数恒 0")
        assertEquals(400L * mib, ledger.inFlightBytes(), "但仍照常记在飞字节（W5 观测要吃）")
        assertEquals(400L * mib, ledger.peakBytes())
        assertEquals(2L, ledger.enterCount())
    }

    /** 武装后同一 cap 立刻开始拒单；撤销武装即回到放行（双向可逆）。 */
    @Test
    fun `武装后开始拒单且可撤销`() {
        val ledger = gated()
        assertNotNull(ledger.request(60L * mib, 100L * mib))
        assertNull(ledger.request(60L * mib, 100L * mib), "武装后 60+60>100 必须拒")
        assertEquals(1L, ledger.denialCount())
        ledger.enabled = false
        assertNotNull(ledger.request(60L * mib, 100L * mib), "撤销武装 ⇒ 立即回到放行")
    }

    // ------------------------------------------------------------------
    // ③ 原子转交（契约 §3.1.1 闭合方案）
    // ------------------------------------------------------------------

    @Test
    fun `成功转交在同一次调用内出账并入EVICTABLE`() {
        val ledger = gated()
        val grant = ledger.request(64L * mib, 128L * mib)!!
        assertEquals(64L * mib, ledger.inFlightBytes())

        ledger.transfer(grant, 48L * mib)

        assertEquals(0L, ledger.inFlightBytes(), "票据已出账")
        assertEquals(48L * mib, ledger.evictableBytes(), "最终产物已入账")
        assertEquals(1L, ledger.transferredCount())
        // 幂等：同一票据再 release / transfer 都不重复动账。
        ledger.release(grant)
        ledger.transfer(grant, 48L * mib)
        assertEquals(0L, ledger.inFlightBytes())
        assertEquals(48L * mib, ledger.evictableBytes())
        assertEquals(1L, ledger.transferredCount())
        assertTrue(ledger.describe().contains("evict=48 xfer=1"))
    }

    @Test
    fun `失败释放票据且不计入EVICTABLE`() {
        val ledger = gated()
        val grant = ledger.request(64L * mib, 128L * mib)!!
        DecodeGate.settle(ledger, grant, success = false)
        assertEquals(0L, ledger.inFlightBytes())
        assertEquals(0L, ledger.evictableBytes())
        assertEquals(0L, ledger.transferredCount())
        assertEquals(0L, ledger.denialCount(), "拿到票再失败不是拒单")
    }

    // ------------------------------------------------------------------
    // ④ 失败必抛（契约 §3.1 第 5 步，不许静默透明图）
    // ------------------------------------------------------------------

    @Test
    fun `拿不到额度抛带诊断的ImageLoadFailure`() {
        val ledger = gated()
        val failure = assertFailsWith<ImageLoadFailure> {
            DecodeGate.acquire(
                ledger = ledger,
                resource = "sheet-6964x6191",
                peak = 344L * mib,
                cap = 128L * mib,
                shed = { 0L }, // 逐不出更多
            )
        }
        assertEquals("SCRATCH_QUOTA", failure.reason)
        assertEquals("sheet-6964x6191", failure.resource)
        assertEquals(344L * mib, failure.peak)
        assertEquals(128L * mib, failure.available)
        assertEquals(0L, failure.shedBytes)
        assertEquals(1L, ledger.denialCount(), "两轮重申请各记一次拒单")
    }

    @Test
    fun `逐出后重申请成功则不再抛`() {
        val ledger = gated()
        var shedCalls = 0
        val grant = DecodeGate.acquire(
            ledger = ledger,
            resource = "sheet-a",
            peak = 80L * mib,
            cap = 100L * mib,
            shed = { shedCalls++; 40L * mib },
        )
        // 首笔就能拿到 ⇒ 不触发逐出（逐出只在拒单后发生）
        assertEquals(0, shedCalls)
        assertEquals(80L * mib, ledger.inFlightBytes())
        ledger.release(grant)
    }

    @Test
    fun `首申请被拒后逐出两轮仍失败则抛`() {
        val ledger = gated()
        ledger.enter(90L * mib) // 先占住额度，逼首笔拒单（W1 免票口保留）
        var shedCalls = 0
        val failure = assertFailsWith<ImageLoadFailure> {
            DecodeGate.acquire(
                ledger = ledger,
                resource = "sheet-b",
                peak = 80L * mib,
                cap = 100L * mib,
                shed = { shedCalls++; 0L }, // 逐不出 ⇒ 第一轮就 break
            )
        }
        assertEquals(1, shedCalls, "逐不出更多时立即放弃，不做无意义的第二轮")
        assertEquals("SCRATCH_QUOTA", failure.reason)
    }

    // ------------------------------------------------------------------
    // ⑤ Pin 反证（契约 §4 第二条出口：在屏图不被逐出）
    // ------------------------------------------------------------------

    @Test
    fun `护单表内在屏缓冲不进逐出集`() {
        // 用 SpriteEvictScratch 的真实护单语义做反证：宿主逐出前先问 containsGuard。
        val scratch = SpriteEvictScratch()
        val b0 = GraphicsBuffer(10)
        val b1 = GraphicsBuffer(11)
        scratch.addCandidate(b0)
        scratch.addCandidate(b1)
        scratch.addGuard(b0) // b0 在屏

        val evicted = mutableListOf<GraphicsBuffer>()
        for (i in 0 until scratch.candidateCount()) {
            val candidate = scratch.candidateAt(i)
            if (!scratch.containsGuard(candidate)) evicted += candidate
        }

        assertEquals(listOf(b1), evicted, "在屏的 b0 被护住，只有 b1 可逐")
        assertTrue(scratch.containsGuard(b0))
    }

    @Test
    fun `护单表逐出计划不受登记顺序影响`() {
        val scratch = SpriteEvictScratch()
        val buffers = (0 until 6).map { GraphicsBuffer(it + 20) }
        buffers.forEach { scratch.addCandidate(it) }
        scratch.addGuard(buffers[0])
        scratch.addGuard(buffers[3])

        val evicted = (0 until scratch.candidateCount())
            .map { scratch.candidateAt(it) }
            .filterNot { scratch.containsGuard(it) }

        assertEquals(4, evicted.size)
        assertTrue(buffers[0] !in evicted && buffers[3] !in evicted)
    }
}
