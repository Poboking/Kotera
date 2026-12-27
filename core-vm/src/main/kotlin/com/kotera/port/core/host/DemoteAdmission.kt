package com.kotera.port.core.host

/**
 * 「压 PNG 降级」这一笔的**堆准入**（2026-12-02 OOM 波，图形状态机层）。
 *
 * ## 它治的是哪一笔
 *
 * 2026-12-02 的真机报告（app 0.2.487 / 构建 `ba5671b`，HONOR LGN-NX1，512 MiB 档）里，
 * 读档路径上的两条栈帧都落在**降级编码**里：
 *
 * - ERB 栈段的 java 段：`GraphicsPool.evictWithinHeapHeadroom:2118` →
 *   `evictDeferredPixelsWithinBudget:2049` → `demotePixelsToPng:857` →
 *   `toSavePng:1431` → `ByteArrayOutputStream.write:156` → `ensureCapacity:95` →
 *   `grow:120` → `Arrays.copyOf:4275`；
 * - 冻结哨兵抓到的脚本线程栈：`GraphicsPool.get:1924` →
 *   `evictWithinHeapHeadroom:2129` → `demotePixelsToPng:857` →
 *   `toSavePng:1436` → `ByteArrayOutputStream.toByteArray:211` → `Arrays.copyOf:4275`。
 *
 * 两条栈帧说的是同一件事：**「为了省堆而压 PNG」这一笔，自己要在 Java 堆里落一份编码产物。**
 * 报告现场堆已用 511/512 MiB、GC 后只剩 201 824 B（ART 的 `<1% of heap free after GC`
 * 放弃线），此刻任何一次编码分配都是在**用新分配去换旧分配**，而且换的那一笔比它省下的更致命：
 * UI 主线程就是在这段时间里连 24 字节都拿不到而崩的
 * （`HwViewRootImpl$JankDetector.newCheckSkippedFrame`，报告 `[错误]` 段）。
 *
 * ## 口径：这一笔最多能动多少空闲
 *
 * 用 [HeapReserve.spendableBytes] 那一把尺 —— 它把 ART 的放弃线与本工程的保留线合成一条：
 * 空闲在保留线之上时只许花保留线以外那一段；已经掉进保留线时只许花剩下空闲的四分之一
 * （再挖穿就是「还剩 4 MiB 能撑一帧」变成「0 MiB 谁都活不了」）。
 *
 * 准入的**单位是这一笔的瞬时占用**，不是像素大小：
 *
 * - 工作集 = deflate 输出缓冲 + 一行像素（`1 + 宽×4`）+ PNG 容器开销；
 * - 产物 = 编码出来的 PNG 字节，峰值上**最多物化三份**（倍增扩容的容量 `C < 2×成品`，
 *   加上最后一次精确分配的那一份）⇒ 产物预算取可支配额度的三分之一
 *   （算式与推导见 [maxEncodedBytes]）；
 * - 额度扣不掉工作集 ⇒ **一张都不许发起**（返回 0，**一次分配都不做**）。
 *
 * ## 为什么额度不足时「不降级」是对的
 *
 * 降级的目的是**把像素搬出 Java 堆**。堆已经贴顶时这笔交易的前提（有一块地方放得下编码产物）
 * 本身就不成立：硬做只会把「像素没搬走 + 堆又紧一格」两头都亏。所以本类的返回值不是
 * 「要不要省这一格像素」，而是「这一笔**能不能做**」—— 不能做就老实不做，让零分配的
 * 「退回可重解」那一档（[GraphicsBuffer.evictDeferred]）去承担减压。
 *
 * ## 与既有单测的关系
 *
 * 本类只提供**纯函数**（算式），单测直喂入参；生产读数由 [currentHeap] 现取，不缓存
 * （core 层禁静态可变，AGENTS.md 铁律 4）。
 */
class DemoteAdmission(
    /** 这一笔最多能动多少空闲字节（[HeapReserve.spendableBytes] 的口径）。 */
    val spendableBytes: Long,
) {

    /**
     * 单张降级 PNG 的**字节上限**（产物总长，含 PNG 容器开销）；0 = 不许发起这一笔。
     *
     * @param rowBytes 一行像素的字节数（`1 + 宽×4`）；宽 8192 的工作表是 32 768 B。
     * @return 产物上限。**峰值上产物最多物化三份**（见下），故上限取
     *   「可支配额度 − 工作集」的三分之一；额度扣不掉工作集时返回 0（不许发起）。
     *
     * ## 为什么是三份而不是两份（2026-12-02 复审订正）
     *
     * 攒字节的那块（[GraphicsBuffer] 内部的 `PngByteSink`）按**倍增**扩容，容量是 2 的幂，
     * 于是最终容量 `C` 满足 `C/2 < 成品长度 S ≤ C`，即 `C < 2S`；最后那次精确分配再要一份
     * `S`。两者同时活着 ⇒ 瞬时 `C + S < 3S`。按「两份」算（除以 2）会**低估 50%**，
     * 让准入在死线附近放进一笔本就放不下的分配 —— 正是这一层要治的形状。
     *
     * 取三分之一是**偏保守**的方向：额度只够压小图时宁可这张不退（交给零分配的
     * [GraphicsBuffer.evictDeferred] 档），也不在死线上多开一笔。
     */
    fun maxEncodedBytes(rowBytes: Long): Long {
        val working = DEFLATE_OUTPUT_BUFFER_BYTES + rowBytes + PNG_CONTAINER_BYTES
        if (spendableBytes <= working) return 0L
        return (spendableBytes - working) / MATERIALIZATIONS
    }

    companion object {
        /**
         * deflate 的输出缓冲（字节）。16 KiB：比旧写法的 64 KiB 小四倍（每张图少一份
         * 64 KiB 的垃圾），而压缩产物与缓冲大小无关（zlib 的输出流与 `avail_out` 无关，
         * 只是切块不同）⇒ **PNG 字节逐字不变**。
         */
        const val DEFLATE_OUTPUT_BUFFER_BYTES: Long = 1L shl 14

        /**
         * PNG 容器开销（字节）：签名 8 + IHDR 块 25 + IDAT 头 8 + IDAT CRC 4 + IEND 块 12 = 57。
         * 各段的来历见 PNG 规范 5.2（签名）与 5.3（块结构）；与 [PNG_TAIL_BYTES] 合起来
         * 正好是一整张「零数据」PNG 的长度（57 + 0 = 57，另加压缩尾巴 16 也只是判上限用）。
         */
        const val PNG_CONTAINER_BYTES: Long = 57L

        /**
         * 压缩数据之后还要追加的字节数（IDAT 的 CRC 4 + IEND 块 12）：编码中途判上限时
         * 要把这截尾巴算进去，否则会放行一张**成品**超限的图。
         */
        const val PNG_TAIL_BYTES: Long = 16L

        /**
         * 编码产物的最大**同时存活份数**：攒字节那块按倍增扩容（容量 `C < 2×成品`），
         * 最后再精确分配一份成品 ⇒ `C + 成品 < 3×成品`。推导见 [maxEncodedBytes]。
         */
        const val MATERIALIZATIONS: Long = 3L

        /**
         * 「不设上限」的额度取一个不可能被触到的值。
         *
         * 取 [Long.MAX_VALUE] 的四分之一：`spendableBytes - working` 与随后的
         * `/ [MATERIALIZATIONS]` 都要有足够余量 —— 取 `Long.MAX_VALUE` 本身做减法虽不溢出，
         * 但后续任何一处加减都会，四分之一把这条路径整段抬到不可能被触到的量级之外。
         */
        const val UNLIMITED_SPENDABLE: Long = Long.MAX_VALUE / 4

        /**
         * 生产口径：按**真实**堆读数现算（[HeapReserve.spendableBytes] 的入参）。
         *
         * `Runtime` 一次取三个读数（`maxMemory` / `totalMemory` / `freeMemory`）——
         * 与 [GraphicsBuffer.heapUsedBytes] 那两发同量级；每条 G 语句多付这几发的成本
         * 未实测，已并入 [GraphicsPool.evictWithinHeapHeadroom] KDoc 里那条既存的
         * 「热路径代价实测」待办。
         */
        fun currentHeap(): DemoteAdmission {
            val rt = Runtime.getRuntime()
            val max = rt.maxMemory()
            val free = max - (rt.totalMemory() - rt.freeMemory())
            return DemoteAdmission(HeapReserve.spendableBytes(free, max))
        }

        /**
         * 不设上限（额度取一个不可能被触到的值）。
         *
         * 只给**不涉及堆压力**的场合用（例如定向单测里只想验编码语义、不想被本机堆读数
         * 干扰）。生产降级路径一律走 [currentHeap]。
         */
        fun unlimited(): DemoteAdmission = DemoteAdmission(UNLIMITED_SPENDABLE)
    }
}
