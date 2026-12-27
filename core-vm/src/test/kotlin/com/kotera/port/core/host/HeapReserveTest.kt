package com.kotera.port.core.host

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 堆保留线的取值与准入判式（OOM-B2，2026-12-01）。
 *
 * 装置全部喂入参 —— 本机的 `Runtime.maxMemory()` 是几十 GiB，拿真读数测 512 MiB 挡的形状
 * 只会测到「保留线被上限夹到 64 MiB」那一支，测不到真机上那一支。
 */
class HeapReserveTest {

    private val mib = 1024L * 1024L

    /** 512 MiB 挡（真机报告 A / B 的那台机）：`max/16` = 32 MiB，两条边都没碰到。 */
    @Test
    fun `512MiB挡的保留线是32MiB`() {
        assertEquals(32L * mib, HeapReserve.reserveBytes(512L * mib))
    }

    /** 小堆挡位：`max/16` 低于 24 MiB 的下限时抬到下限（一帧合成 + 一次打印的观测临时量）。 */
    @Test
    fun `小堆挡位抬到24MiB下限`() {
        assertEquals(24L * mib, HeapReserve.reserveBytes(256L * mib))
        assertEquals(24L * mib, HeapReserve.reserveBytes(384L * mib))
    }

    /** 大堆挡位：`max/16` 超过 64 MiB 时夹到上限（保留线是从缓存预算里划走的，不能无限大）。 */
    @Test
    fun `大堆挡位夹到64MiB上限`() {
        assertEquals(64L * mib, HeapReserve.reserveBytes(2L * 1024L * mib))
    }

    /** 读数失败 / 未知装置：宁可多留 —— 判不出的时刻正是最该保守的时刻。 */
    @Test
    fun `堆上限不可知时取24MiB下限`() {
        assertEquals(24L * mib, HeapReserve.reserveBytes(0L))
        assertEquals(24L * mib, HeapReserve.reserveBytes(-1L))
    }

    /** 准入边界取闭区间：`free == need + reserve` 放行，少 1 字节就不放（保留线是不可侵入的下沿）。 */
    @Test
    fun `准入边界是闭区间`() {
        val max = 512L * mib
        val reserve = HeapReserve.reserveBytes(max)
        val need = 16_400L
        assertTrue(HeapReserve.admit(reserve + need, max, need))
        assertFalse(HeapReserve.admit(reserve + need - 1L, max, need))
    }

    /** `need <= 0` 只判保留线本身（热路径那一句 `aboveReserve`）；负数按 0 处理。 */
    @Test
    fun `零需求只判保留线`() {
        val max = 512L * mib
        val reserve = HeapReserve.reserveBytes(max)
        assertTrue(HeapReserve.admit(reserve, max, 0L))
        assertFalse(HeapReserve.admit(reserve - 1L, max, 0L))
        assertFalse(HeapReserve.admit(reserve - 1L, max, -4096L))
    }

    /**
     * 真机报告 B 的现场：`free = 4,527,184 B`、`max = 512 MiB`。
     *
     * 旧判式（`headroom >= need`）会放行一块 16,400 B —— 放行之后 ART 只剩 4.5 MiB、
     * 「回收后空闲 < 1%」⇒ 放弃分配。新判式必须拒绝，让调用方去走「先还、再降级」。
     */
    @Test
    fun `报告B的现场必须拒绝`() {
        val max = 512L * mib
        assertFalse(HeapReserve.admit(4_527_184L, max, 16_400L))
    }

    /** 同一份现场放宽到「刚好还留够 32 MiB」就该放行 —— 拒绝不是永久的。 */
    @Test
    fun `留够保留线就放行`() {
        val max = 512L * mib
        assertTrue(HeapReserve.admit(32L * mib + 16_400L, max, 16_400L))
    }

    /**
     * 可花额度（像素那一路的口径）：线外全可花（保留线不可花），线内只花四分之一。
     *
     * 与 [HeapReserve.admit] 的分工：代码缓存是纯加速面 ⇒ 线内一块不长；像素是不花就缺画面
     * ⇒ 线内还能挤四分之一，但不许挤穿（挤穿就是「还剩 4 MiB 能撑一帧」变「0 MiB」）。
     */
    @Test
    fun `可花额度线上与线内两种口径`() {
        val max = 512L * mib
        val reserve = HeapReserve.reserveBytes(max)
        // 线外：只花保留线以外那一段。
        assertEquals(reserve * 3L, HeapReserve.spendableBytes(reserve * 4L, max))
        // 恰好等于保留线：按「已在线内」算（保留线不可花，一字节都不许让它变负）。
        assertEquals(reserve / HeapReserve.INSIDE_RESERVE_DIVISOR, HeapReserve.spendableBytes(reserve, max))
        // 报告 084134 的现场：free 974,768 ⇒ 线内额度 243,692 B
        // （1 KiB 的小件在额度内，1.44 MiB 的立绘在外 —— 与 PixelPreflight 那条反面钉子同数）。
        assertEquals(243_692L, HeapReserve.spendableBytes(974_768L, max))
        // 无空闲 / 超报：额度为 0，任何一笔都拒（不绕成负数）。
        assertEquals(0L, HeapReserve.spendableBytes(0L, max))
        assertEquals(0L, HeapReserve.spendableBytes(-1L, max))
    }
}
