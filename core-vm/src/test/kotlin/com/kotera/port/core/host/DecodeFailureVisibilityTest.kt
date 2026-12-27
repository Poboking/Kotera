package com.kotera.port.core.host

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * W4 错误可见性（契约 §3.3 第一类）：CSV 父图整张解不出时**保留原版语义的空白图**，
 * 但必须打 `reason=BASELINE_BLANK` 并记账，不许静默。
 *
 * ## 为什么这条必须有
 *
 * 改造前这条路径是全静默的：延迟源 `load()` 抛的异常在 `pixels` 里被 `catch` 成 null，
 * 随后发出同尺寸全透明图 —— 尺寸不变量满足，所以下游 `GDRAWSPRITE` 的
 * `srcPixels.size != srcW * srcH` 判式**不会**触发，`sourceMisses` 于是一笔都不记。
 * 玩家侧只看到「这里少一块立绘」，取证时既没有计数也没有原因。
 *
 * ## 为什么保留空白图而不是抛
 *
 * 原版装载期就是「解不出 ⇒ 整条 sprite 作废」（`AppContents.cs:274-278`），这是**合法结果**，
 * 与移植侧新增的失败兜底（走 `ImageLoadFailure`）不同类。把它改成抛会把一张坏图的后果
 * 升级成一条 ERB 语句中止，那是改显示语义，不在本契约授权内。
 */
class DecodeFailureVisibilityTest {

    /** 反向证明一：解码抛异常 ⇒ 同尺寸全透明图 + 池级源缺失计数 +1（不再静默）。 */
    @Test
    fun `解码抛异常退同尺寸透明图并记一笔源缺失`() {
        val pool = GraphicsPool()
        val buf = pool.get(1)
        assertTrue(buf.createDeferred(4, 4) { error("读不出这张图") }, "尺寸合法才能建")
        val px = buf.pixels
        assertEquals(4 * 4, px.size, "不变量：像素数必须等于宽×高，否则下游 arraycopy 越界")
        assertTrue(px.all { it == 0 }, "空白图的像素必须全透明（原版语义）")
        assertEquals(1L, pool.stats().sourceMisses, "W4：失败必须可读，不许静默")
    }

    /** 反向证明二：解码返回尺寸不符（半张图）按同一类失败处置，且不污染已发布的一代。 */
    @Test
    fun `解码返回尺寸不符同样记账`() {
        val pool = GraphicsPool()
        val buf = pool.get(2)
        assertTrue(buf.createDeferred(4, 4) { IntArray(9) }, "源给 9 个像素 = 尺寸不符")
        assertEquals(16, buf.pixels.size, "仍按登记尺寸发空白图")
        assertEquals(1L, pool.stats().sourceMisses)
    }

    /** 反向证明三（防误报）：解码成功时这笔账一次都不许动。 */
    @Test
    fun `解码成功时一次都不记`() {
        val pool = GraphicsPool()
        val buf = pool.get(3)
        assertTrue(buf.createDeferred(2, 2) { IntArray(4) { 0x7F00FF00 } })
        assertEquals(0x7F00FF00, buf.pixels[0], "像素按源落地")
        assertEquals(0L, pool.stats().sourceMisses, "成功不许记到失败账上")
    }

    /** 反向证明四：失败结果清掉解码源，不每次访问都重试一次注定失败的解码。 */
    @Test
    fun `失败只解一次不反复重试`() {
        var calls = 0
        val pool = GraphicsPool()
        val buf = pool.get(4)
        assertTrue(buf.createDeferred(2, 2) {
            calls++
            null
        })
        buf.pixels
        buf.pixels
        assertEquals(1, calls, "失败后不得每次访问都重跑一遍解码")
        assertEquals(1L, pool.stats().sourceMisses, "计数也只该一笔")
    }
}
