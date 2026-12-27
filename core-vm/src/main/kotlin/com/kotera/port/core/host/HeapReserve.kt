package com.kotera.port.core.host

/**
 * Java 堆的**保留线**（OOM-B2，2026-12-01）：按需长内存在分配一块之前要过的那一条判式。
 *
 * ## 两份真机报告，一个根因
 *
 * 0.2.486（build 30、产物 `d0b9950d…`）同一台机上的两条 OOM，形状不同、死法同一个：
 * - **报告 A（应用崩溃，UI 线程）**：`Failed to allocate a 48 byte allocation with 3839088
 *   free bytes and 3749KB until OOM`，栈落在 `Choreographer$FrameDisplayEventReceiver.onVsync`
 *   —— 一帧里的几十字节都拿不到，界面线程就此没了；
 * - **报告 B（脚本中止，VM 线程）**：`脚本错误中止本回合：产物损坏：语句 1195043 物化失败 …
 *   Failed to allocate a 16400 byte allocation with 4527184 free bytes`。16,400 B 恰好是
 *   语句条目缓存**一块的背衬**（4,096 槽 × 4 B + 16 B 数组头，[com.kotera.port.core.loader]
 *   里的 `BlockRefs.BLOCK`）—— 缓存想长一块，长不出来。
 *
 * 两条的共同读数：**GC 之后仍只剩 4.5 MiB 空闲**。ART 在「回收后空闲 < 堆上限的 1%」时
 * 直接放弃分配（512 MiB 挡 = 5.12 MiB，见两条异常文案里的 `<1% of heap free after GC`），
 * 即堆已经被长寿命结构顶到**不可回收的悬崖边**：此后谁先分配谁死，死在哪个栈帧与那个
 * 栈帧有没有错无关 —— 这正是「应用崩溃」和「产物损坏」两顶帽子都戴错的原因。
 *
 * ## 为什么必须是「准入」而不是再抬一道水位
 *
 * 既有水位判据（`RunTrail.RELEASE_AT_PERCENT` = 80、`RELEASE_UNUSED_AT_PERCENT` = 92、
 * `RELEASE_PANIC_PERCENT` = 95）只挂在**回合边界 / 页中检查点**上：它们回答「什么时候收」，
 * 不回答「还能不能长」。而 A、B 两发分配都落在两次检查点**之间**的指令里 —— 缓存到了
 * 上界仍在长、像素仍在解，等下一拍检查点到来，堆已经进不了可回收区（92% 上逐出的像素
 * 只是把自己腾出来的那一块又让给了下一次贴顶）。
 *
 * 所以本类补的是**准入**：任何按需长缓存要新分配一块之前，先问一句「扣掉保留线还够不够」；
 * 不够就先还（调用方自己的那条回收路），仍不够就让这一步**降级** —— 降级到什么程度由各调用方
 * 的语义决定（语句条目缓存是「照常解码、只是不再往缓存里长」，像素是「判不足就不解」），
 * 本类只给判式与读数，绝不许它们去撞 ART 的最后一发。
 *
 * ## 保留线取多少
 *
 * `max / 16`（512 MiB 挡 = 32 MiB），夹在 [RESERVE_MIN_BYTES] 与 [RESERVE_MAX_BYTES] 之间。
 * 三条依据：
 * - **下界**：ART 的放弃线是 1%（512 MiB 挡 = 5.12 MiB）。保留线必须显著高于它 —— 否则
 *   「判够了」到真正分配之间被别的线程吃掉几 MiB，就又贴死在放弃线上；
 * - **用途**：报告 A 死在 UI 线程的一帧里（合成 + 布局 + 文本测量 + 行缓冲的一次打印）。
 *   那一档真机临时分配在几 MiB 量级，32 MiB 给到 10 倍余量，界面线程不再为引擎缓存陪葬；
 * - **代价**：保留线是从缓存预算里划走的，不能无限大。512 MiB 挡上 32 MiB 恰是
 *   `GraphicsPool` 像素预算（`max/4` = 128 MiB）的四分之一 —— 图形侧仍装得下一屏立绘，
 *   而 `max/16` 的份额随堆线性走，没有在三档机型上各写一个魔数。
 *
 * ## 纪律（与 `MemoryTier` 同款）
 *
 * 每读现取 `Runtime`，**不在进程里缓存** —— 缓存就需要静态可变，而 core 层禁止（AGENTS.md
 * 铁律 4）。本 object 无任何字段，全部是纯函数；单测直接喂入参，不依赖测试 JVM 的挡位。
 */
object HeapReserve {

    /** 保留线占堆上限的份额（分母）：512 MiB 挡 = 32 MiB。 */
    const val RESERVE_DIVISOR: Long = 16L

    /**
     * 保留线下限（字节）：24 MiB。
     *
     * 小堆挡位（256 MiB）上 `max/16` 只有 16 MiB，低于「一帧合成 + 一次打印」的观测临时量，
     * 所以抬到 24 MiB —— 这类挡位本就贴着装载预检的下界，抬保留线只会让它们更早进降级档，
     * 不改任何语义；384 / 512 MiB 挡落在 `max/16` 那一支，读数不受本下限影响。
     */
    const val RESERVE_MIN_BYTES: Long = 24L * 1024L * 1024L

    /** 保留线上限（字节）：64 MiB —— 再大就是从图形预算里硬抢，而 512 MiB 以上挡位不缺余量。 */
    const val RESERVE_MAX_BYTES: Long = 64L * 1024L * 1024L

    /** 已经掉进保留线之后，一笔最多能动剩余空闲的几分之一（见 [spendableBytes]）。 */
    const val INSIDE_RESERVE_DIVISOR: Long = 4L

    /**
     * 该堆上限的保留线（字节）：`max/16` 夹到 `[24 MiB, 64 MiB]`。
     *
     * `maxBytes <= 0`（读数失败 / 未知装置）取 [RESERVE_MIN_BYTES]：宁可多留，不可少留 ——
     * 判不出的时刻正是最该保守的时刻。
     */
    fun reserveBytes(maxBytes: Long): Long {
        if (maxBytes <= 0L) return RESERVE_MIN_BYTES
        return (maxBytes / RESERVE_DIVISOR).coerceIn(RESERVE_MIN_BYTES, RESERVE_MAX_BYTES)
    }

    /**
     * 准入判式（纯函数，单测直喂）：`needBytes` 之后**仍**要留够保留线才算够。
     *
     * 边界取闭区间（`free >= need + reserve` 才放行）：正好等于保留线时放行，少一个字节就落
     * 到保留线以下 —— 语义上「保留线是不可侵入的下沿」，不是「大致保住」。
     */
    fun admit(freeBytes: Long, maxBytes: Long, needBytes: Long): Boolean {
        val need = if (needBytes < 0L) 0L else needBytes
        return freeBytes - need >= reserveBytes(maxBytes)
    }

    /**
     * **可花额度**（纯函数）：这一笔最多能动多少空闲。给「非花不可」的分配用（像素落地），
     * 与 [admit] 是同一根保留线的两种口径：
     *
     * - 空闲在保留线**之上**：只许花保留线以外那一段 —— 保留线不可花；
     * - 空闲已经**掉进**保留线（回收没救回来）：只许花剩下空闲的四分之一。
     *   此时已经贴到 ART 的死线附近，再让一笔把剩下的挖穿，就是把「还剩 4 MiB 能撑一帧」
     *   变成「0 MiB 谁都活不了」；而一律拒又会让屏上白缺一块（见 `PixelPreflight.fits`
     *   里那条「小件不许误拦」的反面钉子）—— 四分之一是两者之间唯一站得住的刻度。
     *
     * 与 [admit] 的分工要写清：
     * - 代码/语句缓存这类**纯加速面**走 [admit]（进了保留线就一块都不长，代价只是重复解码）；
     * - 像素这类**不花就缺画面**的分配走本函数（还能挤一点，但不许挤穿）。
     */
    fun spendableBytes(headroomBytes: Long, maxBytes: Long): Long {
        if (headroomBytes <= 0L) return 0L
        val reserve = reserveBytes(maxBytes)
        return if (headroomBytes > reserve) {
            headroomBytes - reserve
        } else {
            headroomBytes / INSIDE_RESERVE_DIVISOR
        }
    }

    /** 当前空闲字节（`max - (total - free)`，与 `MemoryGovernor` 的 used 读数同源同分母）。 */
    fun freeBytes(): Long {
        val rt = Runtime.getRuntime()
        return rt.maxMemory() - (rt.totalMemory() - rt.freeMemory())
    }

    /** 当前堆上限（`Runtime.maxMemory()`；`largeHeap` 已开，见 `MemoryTier` 的类头）。 */
    fun maxBytes(): Long = Runtime.getRuntime().maxMemory()

    /** 现在是否仍在保留线之上（等价 `admit(free, max, 0)`；热路径的 O(1) 判式）。 */
    fun aboveReserve(): Boolean = admit(freeBytes(), maxBytes(), 0L)
}
