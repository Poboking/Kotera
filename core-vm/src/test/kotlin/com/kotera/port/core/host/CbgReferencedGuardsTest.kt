package com.kotera.port.core.host

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * CBG 引用面进回收白名单（2026-12-08，映姫 预合成波的同族缺陷）。
 *
 * 病灶与 [CbgPool.addReferencedGuards] 的 KDoc 同一份：宿主的护栏面原先只扫 `cbg.layers`
 * 的 gid，池级字段 `buttonMapGid`（CBG 按钮的取色图）落在名单外 ⇒ 堆 ≥92% 那一发
 * [GraphicsPool.releaseUnused] 会把它 dispose 掉，渲染侧按下态比对从此失效且语料不会重设。
 *
 * 钉三件事：
 * 1. 名单**同时**收图层 gid 与取色图 gid，且按身份去重（同 gid 挂两层只算一条）；
 * 2. 空图层 / 未设取色图不崩、只 `peek` 不建条目（releaseUnused 弧上不许多建空壳）；
 * 3. **行为面**：装过名单后这一档不动这两张，名单外的同类缓冲照旧 dispose ——
 *    这条同时是反证臂的靶子：把 `addReferencedGuards` 里 `buttonMapGid` 那一行删掉，
 *    本用例立刻变红（取色图被 dispose、`isCreated` 转假）。
 */
class CbgReferencedGuardsTest {

    /** 装置尺寸：4×4 像素（16 B 驻留）—— 判据是「够不够 minPixels」，与真图同形。 */
    private val side = 4
    private val layerGid = 101
    private val mapGid = 102
    private val bystanderGid = 103

    private fun GraphicsPool.created(gid: Int): GraphicsBuffer =
        get(gid).also { it.create(side, side) }

    @Test
    fun `图层 gid 与取色图 gid 都进护栏面`() {
        val gfx = GraphicsPool()
        val layerBuffer = gfx.created(layerGid)
        val mapBuffer = gfx.created(mapGid)
        val cbg = CbgPool()
        cbg.add(CbgPool.Layer(depth = 10, gid = layerGid))
        cbg.add(CbgPool.Layer(depth = 5, gid = layerGid)) // 同一个 gid 挂两层
        cbg.buttonMapGid = mapGid

        val guards = SpriteEvictScratch()
        cbg.addReferencedGuards(gfx, guards)

        assertTrue(guards.containsGuard(layerBuffer), "图层 gid 必须在名单里")
        assertTrue(guards.containsGuard(mapBuffer), "取色图 gid 是池级字段，同样必须进名单")
        assertEquals(2, guards.guardCount(), "两张、按身份去重后各一条")
    }

    @Test
    fun `空图层与未设取色图都不崩_且只 peek 不建条目`() {
        val gfx = GraphicsPool()
        val cbg = CbgPool()
        cbg.add(CbgPool.Layer(depth = 1, spriteName = "NOBODY"))
        cbg.add(CbgPool.Layer(depth = 2, gid = 5_000)) // 池里没有这个 gid

        val guards = SpriteEvictScratch()
        cbg.addReferencedGuards(gfx, guards)

        assertEquals(0, guards.guardCount(), "名前层与未创建的 gid 都不产出护栏")
        assertEquals(0, gfx.size(), "peek 不建条目（回收弧上不许多建空壳）")
    }

    @Test
    fun `装过名单之后_这一档不动取色图_名单外的照旧 dispose`() {
        val gfx = GraphicsPool()
        val layerBuffer = gfx.created(layerGid)
        val mapBuffer = gfx.created(mapGid)
        val bystander = gfx.created(bystanderGid)
        val cbg = CbgPool()
        cbg.add(CbgPool.Layer(depth = 5, gid = layerGid))
        cbg.buttonMapGid = mapGid

        val guards = SpriteEvictScratch()
        cbg.addReferencedGuards(gfx, guards)
        // 92% 档的形状：不分预算、minPixels 由宿主给（这里取 0，让「够不够大」不成为干扰项）
        val result = gfx.releaseUnused(guards, minPixels = 0)

        assertTrue(layerBuffer.isCreated, "图层引用的缓冲不许动")
        assertTrue(mapBuffer.isCreated, "取色图不许动（按下态比对靠它，语料不会重设）")
        assertFalse(bystander.isCreated, "名单外的画过的缓冲照旧被这一档 dispose")
        assertEquals(1, result.buffers, "只该释放名单外那一张")
    }
}
