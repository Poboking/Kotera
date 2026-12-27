package com.kotera.port.core.host

/**
 * 长页忙碌指示器的**纯显示态**载荷（`EVENTTRAIN` 这类上百秒的日始长段用）。
 *
 * ## 它是什么、不是什么
 *
 * - 只是一份「宿主想让我在屏上显示忙碌」的瞬时读数：`elapsedMs` = 本页已经跑了多久。
 * - **不进任何缓冲**：不打印行、不改 `displayLines` / 不碰 [LineBufferConsoleSink.revision] /
 *   `frameSnapshot()` / `publishedOptions()`；因此它与金标哈希链（E2EGolden / L3HashChain）
 *   以及语料自己的 `CLEARLINE` 完全无关。
 * - 谁读它：渲染层的 `ConsoleFeed.busyIndicator()` 与 `CanvasConsoleView` 的横带绘制；
 *   纯几何/形态层在 render-canvas 的 `BusyIndicatorBand`。两者都只画像素，不做语义。
 *
 * ## 两种读法（为什么要起点戳）
 *
 * 1. **检查点读数**（[startedAtNanos] = 0）：`elapsedMs` 就是全部 —— 宿主每拍重发一次，
 *    横带的呼吸/动点随每一次重发前进。这是长页检查点（`GameHost` 页中 pump）用的形态。
 * 2. **运行中读数**（[startedNow]）：`elapsedMs` 是起点读数，[startedAtNanos] 是本机单调
 *    时钟的起点。读的一方用 [elapsedAt] 按**自己的时钟**推进 —— 用在「VM 线程原地阻塞、
 *    再也回不来发检查点」的场合（同步 `CALLSHARP` 打网络）。否则横带会连同 VM 线程一起
 *    冻在最后一拍，玩家看到的仍是「卡死」，只是多了一行不再动的字。
 *
 * 线程口径：VM 线程写（宿主检查点 / 阻塞型本机方法前后）、UI 线程读（每帧绘制）。
 * [LineBufferConsoleSink] 用 `@Volatile` 单字段发布，只装不可变实例。
 *
 * @property elapsedMs 本页已消耗的墙钟毫秒（检查点形态）或起点读数（运行中形态，恒 0）
 * @property startedAtNanos 运行中形态的 `System.nanoTime()` 起点；0 = 没有起点戳，只读 [elapsedMs]
 */
data class BusyIndicator(
    val elapsedMs: Long,
    val startedAtNanos: Long = 0L,
) {

    /**
     * 读这一刻的已跑毫秒：没有起点戳时原样返回 [elapsedMs]；有起点戳时按 [nowNanos] 推进。
     *
     * 传入 `nowNanos` 只为可测（纯函数），生产侧缺省取本机单调时钟。
     */
    fun elapsedAt(nowNanos: Long = System.nanoTime()): Long {
        if (startedAtNanos == 0L) return elapsedMs
        return elapsedMs + (nowNanos - startedAtNanos).coerceAtLeast(0L) / 1_000_000L
    }

    companion object {
        /**
         * 指示器开始上屏的最小页时长（毫秒）。
         *
         * 这是**唯一**的阈值定义：`app` 侧推点（`RunTrail.BUSY_INDICATOR_MIN_MS` 是它的别名）
         * 与绘制闸（render-canvas 的 `BusyIndicatorBand`）同读这一个常量。
         * 1 s 以内的页本来就快到玩家察觉不到，不该闪一下横带。
         */
        const val MIN_ELAPSED_MS: Long = 1_000L

        /**
         * 运行中形态的起点：已跑 0 ms、起点 = 本机单调时钟。
         *
         * 用在「调用方知道从现在开始会阻塞，但不知道会阻塞多久」的场合；读的一方每帧
         * 用 [elapsedAt] 推进，阈值 [MIN_ELAPSED_MS] 照旧生效（快调用不会闪一下横带）。
         */
        fun startedNow(nowNanos: Long = System.nanoTime()): BusyIndicator =
            BusyIndicator(elapsedMs = 0L, startedAtNanos = nowNanos)
    }
}
