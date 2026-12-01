package com.eratw.port.core.loader

import com.eratw.port.core.host.HeapReserve
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 惰性解码路径上的堆准入（OOM-B2，2026-12-01）：先还、再降级的两段判式。
 *
 * 读数全注入（`release` / `enabled` / `freeBytes` / `maxBytes`），装置直喂 512 MiB 挡的形状 ——
 * 本机 `maxMemory` 是几十 GiB，真读数根本走不到保留线分支。
 */
class CacheAdmissionTest {

    private val max = 512L * 1024L * 1024L

    /** 保留线之上：不回收、不降级，块照写。 */
    @Test
    fun `保留线之上直接放行`() {
        var released = 0
        val free = max - HeapReserve.reserveBytes(max) - 1L
        val admission = CacheAdmission(release = { released++ }, freeBytes = { free }, maxBytes = { max })
        assertFalse(admission.beforeDecode(), "还够 ⇒ 不需要停缓存")
        assertEquals(0, released, "还够 ⇒ 一次都不该扫块表")
        assertTrue(admission.admitBlock(blockAllocated = false, blockBytes = 16_400L))
    }

    /** 进保留线、但回收之后够：还一次就继续缓存（不降级）。 */
    @Test
    fun `回收救得回来就继续缓存`() {
        var free = HeapReserve.reserveBytes(max) - 1L
        var released = 0
        val admission = CacheAdmission(
            release = {
                released++
                free = max - HeapReserve.reserveBytes(max) - 1L
            },
            freeBytes = { free },
            maxBytes = { max },
        )
        assertFalse(admission.beforeDecode())
        assertEquals(1, released)
    }

    /** 回收也救不回来：停缓存，且**不再反复回收**（贴顶时刻最不该制造垃圾）。 */
    @Test
    fun `回收救不回来就停缓存且不反复回收`() {
        val free = HeapReserve.reserveBytes(max) - 1L
        var released = 0
        val admission = CacheAdmission(release = { released++ }, freeBytes = { free }, maxBytes = { max })
        assertTrue(admission.beforeDecode(), "还不动 ⇒ 本条直通")
        assertEquals(1, released)
        assertTrue(admission.beforeDecode(), "停缓存期间继续直通")
        assertEquals(1, released, "停缓存期间不得每句都扫一遍块表")
        assertFalse(admission.admitBlock(blockAllocated = false, blockBytes = 16_400L))
    }

    /**
     * 回收**自己抛**（逐出回调 / 节点表释放任一环炸）：按「没还回来」处理，异常不上抛。
     *
     * 这条边界是硬要求：`beforeDecode` 跑在 `statementAt` 的语句取用面上，非 `CodeEE` 的异常
     * 会直穿 `ProcessRuntime.executeCore` 的盖章点把 VM 线程带走 —— 回收失败绝不能升级成停机。
     */
    @Test
    fun `回收抛异常也停在直通而不是上抛`() {
        val free = HeapReserve.reserveBytes(max) - 1L
        val admission = CacheAdmission(
            release = { error("逐出回调炸了") },
            freeBytes = { free },
            maxBytes = { max },
        )
        assertTrue(admission.beforeDecode(), "回收失败 ⇒ 按没还回来处理（直通）")
        assertTrue(admission.beforeDecode(), "且已停缓存，不再重试那一发")
    }

    /**
     * 未武装（装载趟 / 编译器档）：两段判式全放行、一次回收都不调。
     *
     * 装载期那张表上没有运行期上界，整表清会破坏「同一下标恒同一实例」的装载期承诺；
     * 装不装得下由装载侧 tight 预检负责。
     */
    @Test
    fun `未武装时完全不参与准入`() {
        var released = 0
        val free = HeapReserve.reserveBytes(max) - 1L
        val admission = CacheAdmission(
            release = { released++ },
            enabled = { false },
            freeBytes = { free },
            maxBytes = { max },
        )
        assertFalse(admission.beforeDecode(), "未武装 ⇒ 照常缓存")
        assertEquals(0, released, "未武装 ⇒ 一次都不该扫块表")
        assertTrue(admission.admitBlock(blockAllocated = false, blockBytes = 16_400L))
    }

    /** 堆回落后自动解除停缓存（不需要重启、不需要别的线程来喊）。 */
    @Test
    fun `堆回落后自动恢复缓存`() {
        var free = HeapReserve.reserveBytes(max) - 1L
        val admission = CacheAdmission(release = { }, freeBytes = { free }, maxBytes = { max })
        assertTrue(admission.beforeDecode())
        free = max - HeapReserve.reserveBytes(max) - 1L
        assertFalse(admission.beforeDecode(), "回到保留线之上 ⇒ 恢复缓存")
    }

    /** 块已分配时只改元素、不再分配背衬 ⇒ 不再按块字节判（否则贴顶时热块也写不进去）。 */
    @Test
    fun `块已分配时不按块字节判`() {
        val free = HeapReserve.reserveBytes(max) + 100L
        val admission = CacheAdmission(release = { }, freeBytes = { free }, maxBytes = { max })
        assertFalse(admission.beforeDecode())
        assertTrue(admission.admitBlock(blockAllocated = true, blockBytes = 16_400L))
        assertFalse(
            admission.admitBlock(blockAllocated = false, blockBytes = 16_400L),
            "只剩 100 B 余量 ⇒ 新块（16,400 B）不得硬分配",
        )
    }
}
