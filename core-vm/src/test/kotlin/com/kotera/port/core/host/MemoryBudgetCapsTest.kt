package com.kotera.port.core.host

import com.kotera.port.core.loader.runtimeCodeCacheBudgetBytes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * W2「上限联动（初值逐值等价）」的对照测试。
 *
 * ## 它钉什么
 *
 * W2 的唯一承诺是「把三个消费面的额度收进 [MemoryBudget.capsFor] 一处供给，**每个数都与改造前
 * 逐字相同**」。所以本类不放「大约」「量级」这类软断言，全部拿改造前的算式/常数逐值比：
 *
 * | 项 | 改造前 | 现在 |
 * |---|---|---|
 * | 像素 | `heapMax / 4`（`GraphicsPool.defaultPixelBudgetBytes`） | `caps.pixelsBytes` |
 * | native | 192 / 384 MiB（`MemoryTier.isGenerous` 判档） | `caps.nativeCacheBytes` |
 * | 临时 | `heapMax / 4` | `caps.scratchBytes` |
 * | 余量 | `HeapReserve.reserveBytes(heapMax)` | `caps.reserveBytes` |
 * | 代码 | 条目硬顶（loader 持有） | `caps.codeCacheBytes`（只收 loader 折算的字节额） |
 *
 * ## 为什么同时钉「不可知堆」这一支
 *
 * 桌面装置与单测的 `maxMemory()` 是自控不了的，改造前两条回落的语义又不一样：
 * 像素返回 `Long.MAX_VALUE`（预算档不生效，绝不拿拍出来的绝对值去截桌面装置），
 * 其余三项返回 0（未设）。这两条只要被「顺手统一」，桌面就会开始按一个假上限逐出，
 * 或者反过来对真机不再设上限 —— 都是静默事故，所以逐条钉住。
 */
class MemoryBudgetCapsTest {

    private val mib: Long = 1024L * 1024L

    @Test
    fun `512MiB挡的像素与临时额度与改造前同值`() {
        val caps = MemoryBudget.capsFor(512L * mib)
        assertEquals(128L * mib, caps.pixelsBytes, "像素档必须仍是 heapMax/4")
        assertEquals(128L * mib, caps.scratchBytes, "临时档必须仍是 heapMax/4")
        assertEquals(HeapReserve.reserveBytes(512L * mib), caps.reserveBytes, "余量必须仍是 HeapReserve 的同一条线")
        assertEquals(32L * mib, caps.reserveBytes, "512 MiB 挡的余量是 max/16 = 32 MiB")
    }

    @Test
    fun `256与1024MiB挡的像素额度按同一分母走`() {
        assertEquals(64L * mib, MemoryBudget.capsFor(256L * mib).pixelsBytes)
        assertEquals(256L * mib, MemoryBudget.capsFor(1024L * mib).pixelsBytes)
    }

    @Test
    fun `native档位仍由MemoryTier判没落性质读保守档`() {
        try {
            System.clearProperty(MemoryTier.SDK_INT_PROPERTY)
            assertEquals(192L * mib, MemoryBudget.capsFor(512L * mib).nativeCacheBytes)
            System.setProperty(MemoryTier.SDK_INT_PROPERTY, "34")
            assertEquals(
                384L * mib,
                MemoryBudget.capsFor(512L * mib).nativeCacheBytes,
                "API 34 + 512 MiB 堆 = 放开档",
            )
            assertEquals(
                192L * mib,
                MemoryBudget.capsFor(256L * mib).nativeCacheBytes,
                "堆不到 512 MiB 仍保守档",
            )
        } finally {
            System.clearProperty(MemoryTier.SDK_INT_PROPERTY)
        }
    }

    @Test
    fun `堆上限不可知时像素档不生效其余三项按未设返回零`() {
        for (unknown in longArrayOf(0L, -1L, Long.MAX_VALUE)) {
            val caps = MemoryBudget.capsFor(unknown)
            assertEquals(Long.MAX_VALUE, caps.pixelsBytes, "未知堆必须回落「档不生效」")
            assertEquals(0L, caps.scratchBytes, "未知堆不编临时额度")
            assertEquals(0L, caps.reserveBytes, "未知堆不编余量")
        }
    }

    @Test
    fun `代码缓存额度收loader折算的字节额且负数被钳到零`() {
        val codeBytes = runtimeCodeCacheBudgetBytes()
        assertEquals(codeBytes, MemoryBudget.capsFor(512L * mib, codeBytes).codeCacheBytes)
        assertEquals(0L, MemoryBudget.capsFor(512L * mib).codeCacheBytes, "没接就记 0，不编数")
        assertEquals(0L, MemoryBudget.capsFor(512L * mib, -1L).codeCacheBytes, "负数不许进账本")
    }

    /**
     * 代码缓存三件的账面字节必须与 KDoc 在册的 67.4 MiB 同量级，且逐项可核：
     * 节点 32 MiB + 语句 `131072 × 277 B` + 钉住 `16384 × 52 B`。
     */
    @Test
    fun `代码缓存账面字节按既有实测口径逐项可核`() {
        val expected = 32L * mib + 131_072L * 277L + 16_384L * 52L
        assertEquals(expected, runtimeCodeCacheBudgetBytes())
        assertTrue(
            runtimeCodeCacheBudgetBytes() in (67L * mib)..(68L * mib),
            "账面合计应落在 67 MiB 量级（实际 ${runtimeCodeCacheBudgetBytes() / mib} MiB）",
        )
    }

    @Test
    fun `caps换成Limits后四类逐值对齐`() {
        val caps = MemoryBudget.capsFor(512L * mib, 12L * mib)
        val limits = caps.toLimits()
        assertEquals(caps.pixelsBytes, limits.pixels)
        assertEquals(caps.codeCacheBytes, limits.code)
        assertEquals(caps.nativeCacheBytes, limits.nativeCaches)
        assertEquals(caps.scratchBytes, limits.scratch)
        assertEquals(caps.reserveBytes, limits.reserve)
        assertEquals(caps.pixelsBytes + 12L * mib + caps.nativeCacheBytes + caps.nativePixelsBytes,
                limits.evictableTotal,)
    }
}
