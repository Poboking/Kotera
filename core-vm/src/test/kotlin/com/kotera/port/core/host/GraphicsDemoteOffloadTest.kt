package com.kotera.port.core.host

import com.kotera.port.core.image.DemotedPngPixels
import com.kotera.port.core.image.PngDecoder
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 降级载荷「两段式出堆」（2026-12-06，0.2.488「一进游戏就卡死」的根修）。
 *
 * ## 被钉住的那条欠账
 *
 * 0.2.488 起 [GraphicsBuffer.demotePixelsToPng] 在 `synchronized(this)` 内同步做
 * `PngPayloadStore.spill`（`Files.write` + `FileChannel.map`）。降级的发起点是
 * [GraphicsPool.get]（每条 G 语句取图，**还持着池锁**）与预算闸 ⇒ 取一张图就可能付一次
 * 磁盘 IO，全程压着池锁 + 缓冲锁；UI 线程读同一张图的像素（同一把缓冲锁）排队等那段 IO。
 * 玩家读数「没玩几分钟就很卡很卡，然后崩」正对着这条热路径。
 *
 * ## 现在的契约（每条一个用例）
 *
 * 1. **锁内零 IO**：编码与发布在锁内，`spill` 必须在锁外（[RecordingStore] 用
 *    `Thread.holdsLock` 现场取证）；
 * 2. **落地前按堆内载荷记账**：换代是异步的，落地前那一代是 `DemotedPngPixels`，
 *    账本按 `png.size` 记 —— 预算闸必须看得见这份驻留（2026-11-06「账本归零」不许复发）；
 * 3. **落地后归零**：换成 `DecodeClosure`，像素逐字复原；
 * 4. **落地前被晋升 ⇒ 产物当场 close**：迟到的那一份没人要，不关就是孤儿映射 + 孤儿文件；
 * 5. **通道拒收 ⇒ 保持堆内闭包**：与 0.2.487 逐字同形，不出堆不算错。
 */
class GraphicsDemoteOffloadTest {

    private val side = 64
    private val sheetPixels = side * side.toLong()          // 4096
    private val sheetBytes = sheetPixels * 4L               // 16384

    /** 一张「脚本画过」的缓冲：无重解源、fileSource 为空 —— 降级档的典型候选。 */
    private fun painted(pool: GraphicsPool, id: Int): GraphicsBuffer {
        val buffer = pool.get(id)
        assertTrue(buffer.createFromArgb(side, side, IntArray(side * side) { idx -> SEED + idx }))
        return buffer
    }

    @Test
    fun `出堆不持缓冲监视器`() {
        val pool = GraphicsPool()
        val buffer = painted(pool, 1)
        val store = RecordingStore(buffer)
        assertEquals(sheetPixels, buffer.demotePixelsToPng(store))

        assertEquals(1, store.calls, "降级必须真的发起一次出堆")
        assertEquals(false, store.heldMonitor, "spill 不许在缓冲监视器内被调：UI 线程读像素要等这把锁")
        assertEquals(0L, buffer.retainedBytes, "替身同步落地 ⇒ 当代已是堆外闭包")
        assertTrue(buffer.demotedCredential() is PngPayloadStore.DecodeClosure, "凭据换成闭包本体")
    }

    @Test
    fun `出堆落地前按堆内载荷记账_落地后归零`() {
        val pool = GraphicsPool()
        val buffer = painted(pool, 1)
        val png = buffer.toSavePng()
        val store = GatedStore()
        assertEquals(sheetPixels, buffer.demotePixelsToPng(store))
        val done = assertNotNull(store.pending, "降级必须把出堆提交给通道")

        // 落地前：堆内闭包那一代，账本按真实字节记（预算闸看得见）
        assertTrue(buffer.demotedCredential() is DemotedPngPixels, "落地前当代是堆内载荷")
        assertEquals(png.size.toLong(), buffer.retainedBytes, "落地前不许把载荷记成 0")
        assertEquals(png.size.toLong(), pool.residentBytes(), "池级账本与分项同源")

        done(FakePayload(png))
        assertEquals(0L, buffer.retainedBytes, "载荷出堆后账本归零")
        assertTrue(buffer.demotedCredential() is PngPayloadStore.DecodeClosure, "当代换成堆外闭包")
        val restored = buffer.pixels
        assertEquals(side * side, restored.size)
        for (idx in restored.indices) assertEquals(SEED + idx, restored[idx], "第 $idx 格必须逐字复原")
    }

    @Test
    fun `出堆落地前已晋升则产物当场关闭`() {
        val pool = GraphicsPool()
        val buffer = painted(pool, 1)
        val store = GatedStore()
        buffer.demotePixelsToPng(store)
        val done = assertNotNull(store.pending)

        buffer.pixels // 晋升 ⇒ 换代：出堆那一代的凭据已经不是当代了
        val late = FakePayload(byteArrayOf(1, 2, 3))
        done(late)

        assertTrue(late.closed, "迟到产物没人要，不 close 就是孤儿映射 + 孤儿临时文件")
        assertEquals(sheetBytes, buffer.retainedBytes, "迟到的出堆不许改写晋升后的账本")
    }

    @Test
    fun `通道拒收保持堆内闭包`() {
        val pool = GraphicsPool()
        val buffer = painted(pool, 1)
        val png = buffer.toSavePng()
        assertEquals(sheetPixels, buffer.demotePixelsToPng(RejectingStore()))

        assertTrue(buffer.demotedCredential() is DemotedPngPixels, "拒收 ⇒ 与 0.2.487 同形")
        assertEquals(png.size.toLong(), buffer.retainedBytes, "不出堆就按 png.size 记账")
    }

    @Test
    fun `被拒的载荷在下一趟零编码补投出堆`() {
        val pool = GraphicsPool()
        val buffer = painted(pool, 1)
        val png = buffer.toSavePng()
        assertEquals(sheetPixels, buffer.demotePixelsToPng(FlakyStore(accept = false)))
        assertEquals(png.size.toLong(), buffer.retainedBytes, "前置：这一发被拒，载荷压在堆里")

        // 下一趟通道放行：补投拿的是现成 PNG（不重编），像素收 0 只是「这一趟没新退图」。
        assertEquals(0L, buffer.demotePixelsToPng(FlakyStore(accept = true)), "已在降级态 ⇒ 不再计释放")
        assertTrue(buffer.demotedCredential() is PngPayloadStore.DecodeClosure, "补投后载荷真的出堆了")
        assertEquals(0L, buffer.retainedBytes, "账本随换代归零")
        val restored = buffer.pixels
        for (idx in restored.indices) assertEquals(SEED + idx, restored[idx], "补投的载荷逐字复原")
    }

    @Test
    fun `生产车道落地后归零且像素逐字复原`() {
        val dir: Path = Files.createTempDirectory("kotera-gfx-offload")
        val store = MappedPngPayloadStore(dir)
        try {
            val pool = GraphicsPool()
            val buffer = painted(pool, 1)
            assertEquals(sheetPixels, buffer.demotePixelsToPng(store))
            assertTrue(store.awaitIdle(5_000L), "后台车道必须在超时内把出堆跑完")

            assertEquals(0L, buffer.retainedBytes, "载荷在 mmap 文件里 ⇒ 不占 Java 堆字节")
            val restored = buffer.pixels
            for (idx in restored.indices) assertEquals(SEED + idx, restored[idx], "mmap 往返逐字一致")
        } finally {
            store.close()
            runCatching { dir.toFile().deleteRecursively() }
        }
    }

    /** 降级一发起就记下「spill 那一刻」是否有人持着目标缓冲的监视器；同步回调。 */
    private class RecordingStore(private val watched: GraphicsBuffer) : PngPayloadStore {
        var calls = 0
        var heldMonitor: Boolean? = null

        override fun spill(png: ByteArray): PngPayloadStore.Payload {
            calls++
            heldMonitor = Thread.holdsLock(watched)
            return FakePayload(png)
        }
    }

    /** 把出堆回调扣在手里，由用例决定「何时落地」「落地成什么」，用来钉竞态两支。 */
    private class GatedStore : PngPayloadStore {
        var pending: ((PngPayloadStore.Payload?) -> Unit)? = null

        override fun spill(png: ByteArray): PngPayloadStore.Payload = FakePayload(png)

        override fun spillAsync(png: ByteArray, done: (PngPayloadStore.Payload?) -> Unit) {
            pending = done
        }
    }

    /** 通道不可用的形状（满额 / 目录不可写 / 已关闭都走这一支）。 */
    private class RejectingStore : PngPayloadStore {
        override fun spill(png: ByteArray): PngPayloadStore.Payload? = null
    }

    /** 按开关放行：用来钉「这一趟被拒、下一趟补投」那条支（补投不许沉底）。 */
    private class FlakyStore(private val accept: Boolean) : PngPayloadStore {
        override fun spill(png: ByteArray): PngPayloadStore.Payload? =
            if (accept) FakePayload(png) else null
    }

    private class FakePayload(private val bytes: ByteArray) : PngPayloadStore.Payload {
        var closed = false
            private set

        override fun decode(): IntArray? = PngDecoder.decode(bytes).pixels

        override fun readBytes(): ByteArray? = bytes

        override fun close() {
            closed = true
        }
    }

    private companion object {
        const val SEED = 0x7F000001
    }
}
