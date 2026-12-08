package com.eratw.port.core.host

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 合成图像素的**堆外住所**（direct buffer / native 字节）：把「画过的」像素整幅搬出 Java 堆，
 * 换成一个可直接拷回的句柄 —— 与「压成 PNG 留在堆里」是同一件事的两条实现，区别只在**代价形状**。
 *
 * ## 这是哪条欠账（2026-12-08 玩家报告 `eratw-report-20261208-105841-trail`）
 *
 * 映姫 的「別絵映姫」差し替え包让 `@COMPOSE_SPRITE_30`（`ERB/リソース作成.ERB:404`）一次性预合成
 * **514 张 270×270**（素体 14 组 + 変Ｔ 52 + 通常 420 + 立ち 48 动画帧），每张 291 600 B
 * ⇒ **149 MiB**。真机（vivo V2520A / 512 MiB 挡）现场：装载期基线就已 465 MiB（GC 后地板
 * 468 MiB），这批图一落地堆必然贴顶，于是 `GraphicsPool.get` 的每语句像素闸
 * （[GraphicsPool.evictWithinHeapHeadroom]）把预算压到 0，逐条语句把刚合成出来的图
 * **压成 PNG** 再退出去。
 *
 * 桌面定向实测（514 张同形状，`-Xmx` 不受限）：纯合成 2 367 ms / 驻留 149 MiB；同一批发
 * 每张后过一发堆压力闸（used=470/512）⇒ **7 655 ms**、末态 1 050 张全部降级、驻留 0 MiB
 * ⇒ 闸本身吃掉的 **5.3 s** 全是 PNG 编码。真机 11 835 ms 的 `@COMPOSE_SPRITE_30` 与之同形。
 *
 * ## 为什么不能只靠 PNG（三条，逐条对应真机读数）
 *
 * 1. **编码产物要在堆里落一份**：[GraphicsBuffer.demotePixelsToPng] 的准入
 *    （[DemoteAdmission]）按「3× 载荷 + 工作集」要额度，而现场 `free` 只剩 1–42 MiB
 *    （`spendableBytes` = `free − 32 MiB` 或 `free/4`）⇒ 额度几十至几百 KB，一张真画的
 *    270×270 PNG 就要 80–150 KB，**时灵时不灵**；灵的时候付 5 ms/张的 deflate，不灵的时候
 *    这张退不了，驻留继续压着上限；
 * 2. **deflate 是纯 CPU 税**：这批图的下一站是**马上要画**（映姫 的页面每页都要读其中几张），
 *    压下去的字节马上又被 `pixels` 解回来 —— 每页一次 decode + 一次 encode；
 * 3. **压在堆里的载荷仍然占着救援链的视野**：`retainedBytes` 把 PNG 字节算进池账本
 *    （`publishSurfaceLocked` 的 KDoc 逐条列过），于是「账上说真话」之后第三档
 *    （`SpritePool.evictCompositedSpritesWithinBudget`）会按账本去 **dispose 并摘掉 Sprite 名**。
 *    映姫 这 514 张只有**一个**创建闸（`COMPOSE_SPRITE_30` 的 `SPRITECREATED("別顔_裸_通常_30")`，
 *    `リソース作成.ERB:439`），摘掉最旧那一个名字 ⇒ 下一屏整批 514 张全部重算
 *    ⇒ 玩家读数「感觉每次见映姬后游戏就会变卡」。
 *
 * 本类给的是**第四条路**：`IntArray → direct buffer` 是一次 `IntBuffer.put`（291 600 B 约
 * 0.1–0.3 ms，无 deflate），**一个字节都不落 Java 堆**；解回同样是一次 `get`。
 * 于是「堆贴顶时把刚合成的图搬出去」不再需要额度、不再付 CPU 税、也不会把
 * `retainedBytes` 撑到让第三档去摘名字。
 *
 * ## 为什么不是「挪到 native 就完事」
 *
 * native 字节不在 Java 账本里（[GraphicsBuffer.retainedBytes] 的口径是 **Java 堆**字节，
 * 见它的 KDoc），所以本类只作为 [GraphicsBuffer.demotePixelsToPng] **额度不够时的兜底**：
 * 正常（堆还宽裕）仍走 PNG，通道、上限、第三档的既有收敛一个都不改；只有「PNG 根本落不下」
 * 这个真机现场才用 native 顶上。这样 native 的增长被两件事同时限住 ——
 * 只在 Java 已经付不出 PNG 时发生，且图片张数由语料自己的 sprite 表上限兜着
 * （`THROW 图像过多`，`GraphicsMiscMethods.kt` 的同源闸）。
 * TODO(verify)：native 侧还没有独立的额度闸（[GraphicsPool] 的账本只量 Java 字节）。
 * 卡点 = 需要一份「长游玩 + 大量 差し替え 包」的真机报告看 native 峰值；
 * 桌面装置造不出 512 MiB 挡的分配形状（`PIXEL_BUDGET_DIVISOR` 的 KDoc 在册 TODO 同源）。
 *
 * ## 线程
 *
 * [allocate] 只在 **VM 线程、且持着目标 [GraphicsBuffer] 的监视器** 时被调（与
 * `demoteLocked` 同侧）；[decode] 由 [GraphicsBuffer.pixels] 的延迟解码支在**同一把缓冲锁内**
 * 调用（UI 线程读图也走那条，锁内只做一次 `get`）。写一次读多次，读侧各用各的 `duplicate`
 * ⇒ 位置游标互不串位。
 *
 * 无静态可变状态（铁律 4）：本 object 不带字段，句柄随 [GraphicsBuffer] 的一代 Surface 走。
 */
object OffHeapPixels {

    /** ARGB 一像素的字节数（[GraphicsBuffer] 的私有同名常量同口径）。 */
    private const val BYTES_PER_PIXEL: Int = 4

    /** 一张图的字节数：`像素条数 × 4`（ARGB_8888）。 */
    fun bytesOf(pixelCount: Int): Long = pixelCount.toLong() * BYTES_PER_PIXEL

    /**
     * 把一整幅像素搬进 direct buffer；分配不出来（native 贴顶）返回 null ——
     * 调用方按「这张搬不走」处理，退回 PNG 那条既有路，绝不上抛。
     *
     * 为什么 catch `OutOfMemoryError`：`ByteBuffer.allocateDirect` 在 native 挤不出时抛的是
     * Error 而非 Exception，与 `demoteLocked` 里对编码产物的口径一致 ——
     * Error 一旦穿出 [GraphicsPool.get] 就是真机闪退。
     */
    fun allocate(pixels: IntArray): ByteBuffer? {
        if (pixels.isEmpty()) return null
        return try {
            val buffer = ByteBuffer.allocateDirect(pixels.size * BYTES_PER_PIXEL)
                .order(ByteOrder.nativeOrder())
            buffer.asIntBuffer().put(pixels)
            buffer
        } catch (_: OutOfMemoryError) {
            null
        }
    }

    /**
     * 从 direct buffer 解回整幅像素；条数不符 / 分配不出返回 null（调用方按「读不出这张图」
     * 走 [GraphicsBuffer.pixels] 的既有缺图支，与 PNG 解码失败同一条路）。
     */
    fun decode(buffer: ByteBuffer, pixelCount: Int): IntArray? {
        if (pixelCount <= 0) return null
        return try {
            val out = IntArray(pixelCount)
            // 只读一个视图：`asIntBuffer()` 会改调用方游标，`duplicate()` 保住原 buffer，
            // 读侧因此可以并发、可以重复读。
            buffer.duplicate().order(ByteOrder.nativeOrder()).asIntBuffer().get(out)
            out
        } catch (_: OutOfMemoryError) {
            null
        } catch (_: java.nio.BufferUnderflowException) {
            null
        }
    }

    /**
     * 一代表针：`Surface.pendingPixels` 上挂的就是它（[GraphicsBuffer.demotePixelsToNative] 发布）。
     *
     * 形状刻意做成 `() -> IntArray?` —— [GraphicsBuffer.pixels] 的延迟解码支与
     * `publishSurfaceLocked` 的换代收尾都按这个函数类型取值，**不需要为 native 再开一条解码路**。
     *
     * 与 [PngPayloadStore.DecodeClosure] 的差别只有一处，且是**刻意**的：本类**不**给
     * 渲染侧字节口（`demotedPngBytes` 读不出来）⇒ `GraphicsBuffer.demotedCredential()` 对它
     * 返回 null（它的判据只认两个具名载荷类）⇒ 平台侧 `SpriteBitmapSource.bitmapOf` 走
     * 「像素落地」那一支由 [GraphicsBuffer.pixels] 解回来。这是可接受的：解回是 0.1–0.3 ms 的
     * memcpy（PNG 是 3–8 ms 的 inflate），而且 `pixels` 的换代会立刻把这一代换掉、
     * 池账本跟着动（下一发语句的闸照常判）。真要零拷贝，得给平台侧加一条
     * `Bitmap.copyPixelsFromBuffer` 的取图口，而那条路涉及**预乘/直通**存底口径
     * （0.2.44 的 `setPremultiplied` 谎报过一次，见 `SpriteBitmapSource.bitmapOf` 的正文），
     * 没有真机对拍不进这一波。
     */
    class Closure internal constructor(
        private val buffer: ByteBuffer,
        /** 像素条数（`width × height`）。 */
        val pixelCount: Int,
    ) : (() -> IntArray?) {

        /** 这一代压在 native 的字节数（报告读数用；不是 Java 堆账本）。 */
        val bytes: Long get() = bytesOf(pixelCount)

        override fun invoke(): IntArray? = decode(buffer, pixelCount)
    }
}
