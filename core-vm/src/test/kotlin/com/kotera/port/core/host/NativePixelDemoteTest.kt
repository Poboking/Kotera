package com.kotera.port.core.host

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 合成图像素**搬 native** 这一档（2026-12-08，映姫 差し替え包的真机现场）。
 *
 * ## 现场（`kotera-report-20261208-105841-trail`，app 0.2.488 / 512 MiB 挡 / vivo V2520A）
 *
 * 装载期基线就已 465 MiB（GC 后地板 468 MiB），`@COMPOSE_SPRITE_30`
 * （`ERB/リソース作成.ERB:404`，玩家装了「別絵映姫」差し替え包）一次预合成 **514 张 270×270**
 * = 149 MiB ⇒ 每语句像素闸（[GraphicsPool.evictWithinHeapHeadroom]）的预算被压到 0，
 * 于是真机 11 835 ms 的 `@COMPOSE_SPRITE_30` 与 16 705 ms 的整回合，末尾 Java 堆 511/512。
 *
 * 桌面读数（本文件的 [映姫形状] 与已删的临时探针同形）：纯合成 2 367 ms / 驻留 149 MiB；
 * 逐张再过一发「used=470/512 ⇒ 预算 0」的闸，**旧写法**（压 PNG）另付 5 300 ms 且末态
 * 1 050 张全部留在堆内载荷上；**搬到 native** 之后同样的闸几乎不占时间，Java 驻留归 0。
 *
 * ## 钉的五件事
 *
 * 1. 搬 native 的无损性：像素逐字节还原、`isCreated`/宽高/写代数不动、记账成对归 0；
 * 2. 幂等：已经在延迟态 ⇒ 收 0，不重复搬；
 * 3. **不碰可重解的那一批**（`fileSource` 在 ⇒ 归 evictDeferred，搬 native 纯亏）；
 * 4. 渲染侧两个只读口对它给 null ⇒ 平台回落 [GraphicsBuffer.pixels]（memcpy 级），
 *    不会走「降级代 + 字节口为空 ⇒ 画空白」那条支；
 * 5. 映姫 形状：514 张逐张过预算 0 的闸 ⇒ Java 驻留 0、**每个名字都还在**
 *    （语料的单闸 `SPRITECREATED("別顔_裸_通常_30")` 恒真 ⇒ 下一屏不整批重算）。
 */
class NativePixelDemoteTest {

    private val side = 270
    private val sheetPixels = side.toLong() * side
    private val sheetBytes = sheetPixels * 4L

    /** 一张「脚本合成出来」的缓冲（`@画像合成` 的形状：GCREATE + 画过 + 无文件源）。 */
    private fun composited(pool: GraphicsPool, gid: Int, argb: Int = 0xFF336699.toInt()): GraphicsBuffer {
        val buffer = pool.get(gid)
        buffer.create(side, side)
        buffer.fillRect(0, 0, side, side, argb, false)
        return buffer
    }

    @Test
    fun `搬 native 无损_像素逐字节还原且记账归零`() {
        val pool = GraphicsPool()
        val canvas = composited(pool, 1)
        // 留几笔可辨识的像素：全幅纯色之外再点两个（半透明 + 全透明）
        canvas.setPixel(3, 7, 0x80ABCDEF.toInt())
        canvas.setPixel(side - 1, side - 1, 0)
        val expected = canvas.pixels.copyOf()
        assertEquals(sheetBytes, pool.residentBytes(), "前置：整幅驻留")

        val freed = canvas.demotePixelsToNative()

        assertEquals(sheetPixels, freed, "按像素条数计（与 evictDeferred / demotePixelsToPng 同口径）")
        assertTrue(canvas.isPixelsDemoted, "处在降级态")
        assertEquals(0L, canvas.pixelBytes, "像素阵列让位")
        assertEquals(0L, canvas.retainedBytes, "native 载荷不进 Java 堆账本")
        assertEquals(sheetBytes, canvas.nativePixelBytes, "native 单列读数 = 整幅字节")
        assertEquals(0L, pool.residentBytes(), "池级 Java 驻留成对扣回")
        assertTrue(canvas.isCreated, "isCreated 只看宽高（ASpriteSingle.cs:24-34）⇒ 不许掉")
        assertEquals(side, canvas.width)
        assertEquals(side, canvas.height)
        assertEquals(0L, canvas.demotePixelsToNative(), "幂等：已在延迟态 ⇒ 第二发收 0")

        val px = canvas.pixels
        assertEquals(expected.size, px.size)
        for (i in expected.indices) assertEquals(expected[i], px[i], "首读晋升必须逐字节相同（第 $i 条）")
        assertEquals(sheetBytes, pool.residentBytes(), "晋升后像素重新入账（记账成对）")
        assertEquals(0L, canvas.nativePixelBytes, "晋升那一代不再是 native 代")
    }

    @Test
    fun `带文件源的缓冲归上一档_搬 native 收 0`() {
        val pool = GraphicsPool()
        val sheet = pool.get(2)
        assertTrue(sheet.createDeferredFromFile(side, side, "resources/as06mark-iv.webp") { IntArray(side * side) })
        sheet.pixels   // 首读落地（延迟解码那一代）

        assertEquals(0L, sheet.demotePixelsToNative(), "fileSource 还在 ⇒ 交给 evictDeferred（零分配）")
        assertTrue(sheet.nativePixelBytes == 0L)
    }

    @Test
    fun `渲染侧两个只读口对 native 代给 null`() {
        val pool = GraphicsPool()
        val canvas = composited(pool, 3)
        assertEquals(sheetPixels, canvas.demotePixelsToNative())

        // 平台侧 `SpriteBitmapSource.bitmapOf` 的判据：两个口都 null ⇒ 不进「降级代 + 字节口」
        // 那条（那条读出 null 是**画空白**），而是回落 `pixels`（这里是 0.1–0.3 ms 的 memcpy）。
        assertTrue(canvas.isPixelsDemoted, "语义上确实是降级代")
        assertNull(canvas.demotedCredential(), "native 代不给字节口凭据 ⇒ 平台回落 pixels")
        assertNull(canvas.demotedPngBytes(), "也没有 PNG 字节可读")
        assertNull(canvas.pixelsIfResident(), "降级中：驻留探测给 null")
    }

    @Test
    fun `池级预算闸在预算为零时把整池搬到 native`() {
        val pool = GraphicsPool()
        val canvases = (0 until 6).map { composited(pool, 10 + it) }
        assertEquals(sheetBytes * 6, pool.residentBytes(), "前置：六张都驻留")

        // 真机现场形状：安全线 80% 已越、非像素占用已经把 headroom 压到 0
        // ⇒ budget = 0；准入同样给 0（PNG 放不下编码产物）⇒ 只剩 native 这条路。
        pool.evictWithinHeapHeadroom(
            usedHeapBytes = 470L * 1024 * 1024,
            maxMemoryBytes = 512L * 1024 * 1024,
            admission = DemoteAdmission(spendableBytes = 0L),
        )

        assertEquals(0L, pool.residentBytes(), "整池 Java 驻留归 0（旧写法在这里一张也退不了）")
        assertTrue(canvases.all { it.nativePixelBytes == sheetBytes }, "每一张整幅都在 native")
        assertTrue(canvases.all { it.retainedBytes == 0L }, "没有一张把 PNG 载荷留在堆里")
        assertTrue(canvases.all { it.isCreated }, "GCREATED 全真 ⇒ 语料不会以为图没了")
    }

    /**
     * 映姫 形状：514 张 270×270（149 MiB），每张之后过一发「预算 0 + 准入 0」的闸。
     *
     * 断言的是**末态**而不是墙钟（时钟断言在不同机器上必然抖）：Java 驻留 0、每张都在
     * native、名字一个不丢。旧写法在这一形状下末态是「1 050 张全部压成 PNG 留在堆里」，
     * 而第三档随后就会按账本去摘名字 ⇒ 下一屏整批重算。
     */
    @Test
    fun `映姫形状_514 张预合成逐张过预算零的闸后全部在 native 且名字不丢`() {
        val pool = GraphicsPool()
        val sprites = SpritePool()
        val base = composited(pool, 900001, 0xFF6688AA.toInt())
        val face = composited(pool, 900002, 0x80FF0000.toInt())
        val count = 514
        val startedNs = System.nanoTime()
        repeat(count) { idx ->
            val g = pool.get(1000 + idx)
            g.create(side, side)
            g.blitFrom(base, 0, 0, side, side, 0, 0, side, side)
            g.blitFrom(face, 0, 0, side, side, 0, 0, side, side)
            sprites.put(SpritePool.Sprite("別顔_裸_通常_$idx", side, side, buffer = g))
            pool.evictWithinHeapHeadroom(
                usedHeapBytes = 470L * 1024 * 1024,
                maxMemoryBytes = 512L * 1024 * 1024,
                admission = DemoteAdmission(spendableBytes = 0L),
            )
        }
        val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000

        val stats = pool.stats()
        println(
            "[native] $count 张 270x270：${elapsedMs} ms；entries=${stats.entries} " +
                "created=${stats.created} residentJava=${stats.pixelBytes / 1024} KiB demoted=${stats.demoted}",
        )
        assertEquals(0L, pool.residentBytes(), "Java 驻留 0：149 MiB 一个字节都不在堆里")
        assertEquals(count + 2, stats.created, "两张采集源 + 514 张全部已创建（没有一张被 dispose）")
        repeat(count) { idx ->
            val name = "別顔_裸_通常_$idx"
            val sprite = sprites.find(name)
            assertNotNull(sprite, "$name 必须还在（摘一个名字 = 整批 514 张重算）")
            assertTrue(sprite.isCreated, "$name 的 SPRITECREATED 必须恒真")
            assertEquals(0L, sprite.buffer!!.retainedBytes, "$name 不许留 PNG 载荷在堆里")
        }
    }
}
