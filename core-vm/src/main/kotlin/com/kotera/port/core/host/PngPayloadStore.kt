package com.kotera.port.core.host

import com.kotera.port.core.image.PngDecoder
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport

/** [PngPayloadStore.awaitIdle] 的缺省等待上限：一张降级 PNG 写盘是毫秒级，5 s 已是「卡死」判据。 */
private const val DEFAULT_AWAIT_IDLE_MS: Long = 5_000L

/**
 * C 档：mmap-堆外。
 * 为什么不能走端口：本文件用 `FileChannel.map` / `MappedByteBuffer` 把降级 PNG 载荷搬出 Java 堆，
 * 并配 `ThreadPoolExecutor` 异步写盘；mmap 面属 JVM 专有内存映射能力，通用端口无法在不整份拷贝的
 * 前提下等价承载（线程池面另由 `ExecutorPort` 收口，本档按 mmap-堆外登记）。
 * iOS 侧替代 API：`NSData(contentsOfFile:options:.mappedIfSafe)` 内存映射，或 `NSFileHandle`
 * 按偏移位置读；异步写盘改 `DispatchQueue` / `NSOperationQueue`。
 *
 * 降级态 PNG 载荷的**堆外存放通道**（OOM-B 波，2026-11-08）。
 *
 * ## 它解决什么
 *
 * [GraphicsBuffer.demotePixelsToPng] 把画过的合成图压成 PNG 后挂在延迟闭包里 ——
 * 压缩载荷仍是 Java 堆大对象空间里的一份 `ByteArray`。`2c9954df` 起它已进池级账本
 * （[GraphicsBuffer.publishSurfaceLocked] 的 `retainedPayloadBytes`），但账本说真话
 * 不等于堆里没这份字节：长游玩下「每降级一张留一份」的累积压力还在（CONTRACT-OOM-A §5
 * 登记的下一波首项）。本通道把载荷写进临时文件再 `FileChannel.map` READ_ONLY ——
 * 字节搬出 Java 堆，晋升时从映射解码，旧代作废时释放映射并删文件。
 *
 * ## 形状照 [ImageDecoderHost] 的既有宿主通道
 *
 * core 只定义接口与 aux 槽名 [PNG_PAYLOAD_SLOT]；实现由宿主在装配期装入
 * （Android 侧 `GameHost.installGraphics`，目录 = `cacheDir` 子目录）。**未装时**
 * （纯 JVM 闸 / 语料对拍 / 桌面装置）`aux.peek` 为 null，降级行为与今天逐字相同
 * （PNG 留堆内闭包、照旧记账）—— 本波是减量优化，不是行为变更。
 *
 * ## 线程（2026-12-06 改：IO 一律不许压锁）
 *
 * [Payload.decode] 只在缓冲实例监视器内被调（`pixels` 的解码段全程持锁）；
 * [Payload.close] 由换代口在锁内调、由出堆落地没被采用时在锁外直接调、由
 * [MappedPngPayloadStore.close] 在宿主退出清场时调（三条路幂等、只做引用置空 + 删文件）。
 * 而**写盘这一半改走 [spillAsync]**：
 * [spill] 本体要 `Files.write` + `FileChannel.map`，0.2.488 把它放在缓冲监视器里同步调，
 * UI 线程读同一张图的像素就得排队等这段磁盘 IO —— 真机「没玩几分钟就很卡很卡，然后崩」。
 * 现在 [GraphicsBuffer.demotePixelsToPng] 只在锁内编码、发布堆内载荷，IO 交给本接口的
 * 后台车道，落地后短锁换代。
 */
interface PngPayloadStore {
    /**
     * 把 [png] 搬出 Java 堆，返回可解码句柄；**失败返回 null**（目录不可写 / 映射失败），
     * 调用方回落堆内闭包。实现方不得把异常抛给降级路径 —— 那一发的 OOM 捕住口径
     * 写在 [GraphicsBuffer.demotePixelsToPng] 里，本通道再抛一层会把「这张退不了」
     * 升级成「VM 线程炸穿」。
     *
     * 同步形态：调用方是 demote 的第二段（**锁外**），但仍在 VM 线程上 ——
     * 生产路径走 [spillAsync]，本函数留给单测与「自带线程」的实现。
     */
    fun spill(png: ByteArray): Payload?

    /**
     * 异步出堆：写盘 + mmap 交给实现方的后台车道，落地后回调（[done] 可能就在调用线程
     * 同步回调，也可能在后台线程回调）。
     *
     * ## 为什么要拆这一步（2026-12-06，「0.2.488 一进游戏就卡死」）
     *
     * 降级的发起点是 [GraphicsPool.get]（**每条 G 语句取图**）与预算闸，两处都持着池锁；
     * 而 [spill] 的 `Files.write` + `FileChannel.map` 0.2.488 是同步做的。于是取一次图
     * 可能要付一次磁盘 IO，且全程压着池锁与缓冲锁，UI 线程读像素（同一把缓冲锁）排队
     * 等 IO。玩家读数「装载期就在卡、一页脚本都没跑」与这条热路径吻合。
     *
     * 契约三条，缺一条都会退化成 0.2.488：
     * - **回调非 null 时不许持调用方的锁**：调用方是锁外发起的，实现方也不许把
     *   「已落地」的载荷回调塞进它缓存的锁里（`done(null)` 无此约束 —— 那个分支不改任何状态，
     *   允许在调用线程、任何锁内同步发生，生产实现正是用它处理「通道满额 / 已关门」）；
     * - **落地不保证**：通道满额 / 后台线程不可用 ⇒ 回调 `null`，调用方保持堆内闭包
     *   （0.2.487 的形态），语义不变、不排队不阻塞；
     * - **不得抛**：任何异常都要吞掉换成 `done(null)`，理由同 [spill]。
     *
     * 缺省实现直接同步 [spill]（纯 JVM 装置 / 测试替身不必造线程）。
     */
    fun spillAsync(png: ByteArray, done: (Payload?) -> Unit) {
        done(spill(png))
    }

    /**
     * 等后台车道把已提交的出堆任务跑完（装配期 / 单测对拍「载荷真的出堆了」用）。
     * 返回值 = 在 [timeoutMs] 内跑完。缺省实现没有队列，恒 true。
     */
    fun awaitIdle(timeoutMs: Long = DEFAULT_AWAIT_IDLE_MS): Boolean = true

    /** 一份已出堆的载荷。 */
    interface Payload : AutoCloseable {
        /**
         * 从堆外载荷解回像素；解不出返回 null（调用方按 [GraphicsBuffer.pixels] 的
         * 失败支退化成透明图）。已 [close] 后调用同样返回 null，不读悬空内存。
         */
        fun decode(): IntArray?

        /**
         * 一次性读出载荷的 PNG 字节（瞬时拷贝，只在调用栈里活一瞬）；读不出 / 已 [close]
         * 返回 null。这是渲染侧只读取图口（[GraphicsBuffer.demotedPngBytes]）对堆外载荷的
         * 取材路：平台拿字节去 `BitmapFactory` 直解 native 位图，**不经** [decode] ——
         * 那会解回整幅 `IntArray`（1.44 MiB 级）落进调用栈，正是渲染取图要拆的那条晋升回路。
         * 缺省 null：非字节形态的实现不装支持，调用方按缺图支兜住。
         * 实现方每次调用都该是新拷贝（映射没有堆内正本可还）；调用方按凭据缓存解码结果、
         * 只在缓存 miss 时读一次，别每帧读。
         */
        fun readBytes(): ByteArray? = null

        /**
         * 释放句柄 + 删文件（幂等）。`MappedByteBuffer` 没有公开 unmap（ART 无 Cleaner
         * 反射入口，见 `MappedErbc` 类末 TODO(verify)）⇒ 丢弃引用后映射活到 GC；删文件是
         * 独立的 best-effort 一步 —— Linux 与 Windows（JDK 以 share-delete 打开映射）实测
         * 都能立即删掉，删不掉的（进程崩溃等）由宿主启动期的 `sweepStale` 清扫。
         */
        override fun close()
    }

    /**
     * 把「堆外载荷的 decode」包成 [GraphicsBuffer] 延迟源要的 `() -> IntArray?`，
     * 同时 implements AutoCloseable —— 换代口（publishSurfaceLocked）按 AutoCloseable
     * 收旧载荷。**lambda 做不到这件事**：Kotlin 函数类型不接额外接口，裸闭包捕获句柄
     * 时换代口认不出它，映射与文件就漏到宿主退出才收（本波第一版实测漏在晋升/dispose）。
     */
    class DecodeClosure(private val payload: Payload) : (() -> IntArray?), AutoCloseable {
        override fun invoke(): IntArray? = payload.decode()

        /** 渲染侧只读字节口；本对象本身即「降级代凭据」（见 [GraphicsBuffer.demotedCredential]）。 */
        fun readBytes(): ByteArray? = payload.readBytes()

        override fun close() = payload.close()
    }
}

/** [PngPayloadStore] 在 `store.aux` 里的槽名（每 VM 一份，随存档/重启作废）。 */
const val PNG_PAYLOAD_SLOT: String = "pngPayload"

/**
 * [PngPayloadStore] 的 mmap 实现：载荷写临时文件 → 只读映射 → 关通道。
 *
 * 文件生命周期：创建在 [dir]（宿主给的是 cacheDir 子目录，系统可随时清），名字
 * `payload-<序号>.png`；[Payload.close] best-effort 删除（Linux / Windows 实测立即可删），
 * 删不掉的（进程崩溃等）由 [sweepStale] 在下次装配时清扫 —— 与 `MappedErbc` 的
 * 「映射活到 GC」同一口径。
 *
 * 无静态可变状态：序号与存活集都挂实例（AGENTS §2 铁律 4）；实例由宿主每会话一份，
 * 随 `store.aux` 同生命周期。
 */
class MappedPngPayloadStore(
    private val dir: Path,
    private val maxLiveMappings: Int = DEFAULT_MAX_LIVE_MAPPINGS,
) : PngPayloadStore, AutoCloseable {

    private val seq = AtomicLong(0L)

    /** 满额被拒的 spill 次数；满额不是错误，是「回落堆内闭包」的正常分支。 */
    private val rejected = AtomicLong(0L)

    /** 历史活跃峰值；只写于 [live] 监视器内。 */
    @Volatile
    private var peakLive = 0

    /** 存活载荷集（close 时逐个收尾）；只在缓冲监视器或本实例监视器内被摸。 */
    private val live = HashSet<MappedPayload>()

    @Volatile
    private var closed = false

    /** 出堆车道（本实例私有：单线程 + 有界队列）。本体见 [OffloadLane]。 */
    private val lane = OffloadLane()

    /**
     * 出堆不再在 demote 的锁内做：提交进 [lane]，写盘 + mmap 在后台线程，落地回调换代。
     * 队列满 / 进程正在收场 ⇒ 当次不出堆（回调 null，调用方保持堆内闭包）。
     */
    override fun spillAsync(png: ByteArray, done: (PngPayloadStore.Payload?) -> Unit) {
        if (closed || png.isEmpty()) {
            done(null)
            return
        }
        val accepted = lane.submit {
            runCatching { spill(png) }
                .getOrNull()
                .also { payload -> runCatching { done(payload) } }
        }
        // 车道拒收不是错误：0.2.488 之前本来就是「不出堆、PNG 留堆内闭包」。
        if (!accepted) done(null)
    }

    override fun awaitIdle(timeoutMs: Long): Boolean = lane.awaitIdle(timeoutMs)

    override fun spill(png: ByteArray): PngPayloadStore.Payload? {
        if (closed || png.isEmpty()) return null
        val path = dir.resolve("payload-${seq.incrementAndGet()}.png")
        return try {
            Files.createDirectories(dir)
            Files.write(path, png)
            FileChannel.open(path, StandardOpenOption.READ).use { ch ->
                val mapped = ch.map(FileChannel.MapMode.READ_ONLY, 0L, png.size.toLong())
                val payload = MappedPayload(path, mapped, png.size)
                if (admit(payload)) payload else null
            }
        } catch (_: IOException) {
            runCatching { Files.deleteIfExists(path) }
            null
        } catch (_: RuntimeException) {
            runCatching { Files.deleteIfExists(path) }
            null
        } catch (_: OutOfMemoryError) {
            // FileChannel.map 在直接内存贴顶时抛 OOM。接口契约要求不得抛给降级路径，
            // 否则「这张退不了」会升级成 VM 线程炸穿；回落堆内闭包即可。
            runCatching { Files.deleteIfExists(path) }
            null
        }
    }

    /**
     * 满额 / 已关门 ⇒ 当场 `close()` 这一发载荷（连刚写的文件一起删）并返回 false，
     * 调用方回落堆内闭包；收下才进 `live` 并更新峰值。
     *
     * 映射没有公开 unmap（ART 无 Cleaner 入口），丢弃引用后要活到 GC ⇒ 活跃映射数必须
     * **有界**，不许随游玩时长线性爬（满额回落是本通道的正常分支，不是错误）。
     */
    private fun admit(payload: MappedPayload): Boolean = synchronized(live) {
        if (closed || live.size >= maxLiveMappings) {
            rejected.incrementAndGet()
            payload.close()
            false
        } else {
            live.add(payload)
            if (live.size > peakLive) peakLive = live.size
            true
        }
    }

    /**
     * 收掉本实例还活着的载荷（宿主退出清场调；幂等）。已走 [Payload.close] 的不在这里。
     * 不收 [dir] 本身 —— 目录是宿主的 cacheDir 子目录，下次装配还要用。
     */
    override fun close() {
        closed = true
        // 先停车道（不再接新任务、丢掉没跑的），再收已有映射：顺序反了会让后台线程
        // 往已经清空的 live 里塞新载荷，那些映射就没人收了。
        lane.shutdown()
        val remaining = synchronized(live) {
            val copy = live.toList()
            live.clear()
            copy
        }
        for (payload in remaining) runCatching { payload.close() }
    }

    /**
     * 清扫上次进程残留（进程崩溃 / 映射未及收尾）：只删本目录里名字符合
     * `payload-<数字>.png` 的文件，别的一个字节不动。装配期调一次，失败静默
     * （cacheDir 不可写时本通道整体回落堆内闭包，清扫失败不挡装配）。
     */
    fun sweepStale() {
        runCatching {
            Files.newDirectoryStream(dir, "payload-*.png").use { stream ->
                for (p in stream) {
                    val name = p.fileName.toString()
                    val num = name.removePrefix("payload-").removeSuffix(".png")
                    if (num.isNotEmpty() && num.all { it in '0'..'9' }) {
                        runCatching { Files.deleteIfExists(p) }
                    }
                }
            }
        }
    }

    private inner class MappedPayload(
        private val path: Path,
        mapping: MappedByteBuffer,
        private val size: Int,
    ) : PngPayloadStore.Payload {
        // 映射引用只此一份；close 置 null 后 decode 走「已关闭」支，不读悬空内存。
        @Volatile
        private var mapping: ByteBuffer? = mapping

        override fun decode(): IntArray? {
            val m = mapping ?: return null
            return try {
                // duplicate：位置游标各自独立，多次 decode / 并发读互不串位。
                val dup = m.duplicate()
                val bytes = ByteArray(size)
                dup.get(bytes)
                PngDecoder.decode(bytes).pixels
            } catch (_: Throwable) {
                null
            }
        }

        override fun readBytes(): ByteArray? {
            val m = mapping ?: return null
            return try {
                // 与 decode 同一条 duplicate 纪律；这份拷贝只在调用栈里活一瞬，
                // 渲染侧解完 native 位图就丢，不能拿它当缓存键（见接口 KDoc）。
                val dup = m.duplicate()
                ByteArray(size).also { dup.get(it) }
            } catch (_: Throwable) {
                null
            }
        }

        override fun close() {
            if (mapping == null) return
            mapping = null
            synchronized(live) { live.remove(this) }
            // 丢弃引用 ⇒ 映射活到 GC（无公开 unmap）；删文件不依赖 unmap 成功
            // （Linux / Windows 实测立即可删），删不掉的残留由 sweepStale 收。
            runCatching { Files.deleteIfExists(path) }
        }
    }

    /**
     * 堆外载荷的读数快照（进错误报告，真机 A/B 用）：活跃 / 峰值 / 上界 / 满额回落次数。
     * 纯读，不碰文件系统、不改状态；[live] 只在监视器内取 size，与 spill 的满额判定同源。
     */
    fun stats(): Stats {
        val current = synchronized(live) { live.size }
        return Stats(current, peakLive, maxLiveMappings, rejected.get())
    }

    /** [stats] 的读数；字段全是标量，纯 JVM 单测可直接对拍。 */
    data class Stats(
        val live: Int,
        val peak: Int,
        val maxLiveMappings: Int,
        val rejected: Long,
    ) {
        /** 报告正文的一行（取证面，不是玩家可见 UI 文案）。 */
        fun line(): String =
            "堆外载荷：活跃 $live / 峰值 $peak / 上界 $maxLiveMappings 张，满额回落 $rejected 次"
    }

    /**
     * 出堆车道：单线程 + **有界**队列，满即拒。
     *
     * ## 为什么有界、且满即拒
     *
     * 降级在堆贴顶时才发起，一次预算闸可能连降十几张。队列不设界就等于把「省堆」做成
     * 「把还没跑的那几份 PNG 攒在队列里」—— 它们在跑之前仍在 Java 堆，队列又强引用着，
     * 账本外再压一层，正好复现 2026-11-06 判死的形态。上界 32 够吸收一次预算闸的量，
     * 超出的直接回落堆内闭包（0.2.487 的既有路径，语义逐字不变）。
     *
     * ## 为什么每条 store 一条线程，不是全局单例
     *
     * 项目铁律「无静态可变状态」：线程与队列随 store（= 每会话一份）生灭，
     * [shutdown] 由 [MappedPngPayloadStore.close] 收尾。daemon 线程，不挡进程退出。
     */
    private class OffloadLane {
        private val executor = ThreadPoolExecutor(
            1,
            1,
            LANE_KEEP_ALIVE_SECONDS,
            TimeUnit.SECONDS,
            ArrayBlockingQueue<Runnable>(LANE_QUEUE_CAPACITY),
            { runnable ->
                Thread(runnable, LANE_THREAD_NAME).apply {
                    isDaemon = true
                    // 比 UI / VM 低一档：写盘不该跟游戏循环抢 CPU（同 ChatExecutors 口径）。
                    priority = Thread.NORM_PRIORITY - 1
                }
            },
            ThreadPoolExecutor.AbortPolicy(),
        )

        /** true = 已入队；false = 队列满 / 已停车 ⇒ 调用方回落堆内闭包，**不许**在这里等。 */
        fun submit(task: () -> Unit): Boolean = try {
            executor.execute(task)
            true
        } catch (_: RejectedExecutionException) {
            // 队列满 / 已 shutdown：正常分支。
            false
        } catch (_: OutOfMemoryError) {
            // 连线程都起不来（Android 上 `pthread_create failed` 就是这个 Error）。
            // 本方法的返回类型已经把「不出堆」表达清楚了，绝不许把 Error 抛回降级路径。
            false
        }

        /**
         * 哨兵任务法：往队尾塞一个空任务再等它跑完 —— 单线程 FIFO，它跑完就意味着排在
         * 它前面的都跑完了。队列满时哨兵自己会被拒，按 1 ms 退避重试到超时为止。
         */
        fun awaitIdle(timeoutMs: Long): Boolean {
            if (executor.isShutdown) return true
            val budget = timeoutMs.coerceAtLeast(1L)
            val deadline = System.nanoTime() + budget * NANOS_PER_MILLI
            var queued = false
            var settled = true
            while (!queued && System.nanoTime() < deadline) {
                val sentinel = runCatching { executor.submit(Runnable {}) }.getOrNull()
                if (sentinel == null) {
                    LockSupport.parkNanos(RETRY_BACKOFF_NS)   // 队列满：退避后再试
                } else {
                    queued = true
                    // 队列满重试已消耗部分 budget：哨兵 get 必须用剩余 deadline，
                    // 否则提交成功后仍按原始 budget 等，最坏总阻塞 ≈ 重试耗时 + 完整 budget（约 2×timeout）。
                    val remainingMs = (deadline - System.nanoTime()) / NANOS_PER_MILLI
                    settled = if (remainingMs <= 0L) {
                        false
                    } else {
                        runCatching {
                            sentinel.get(remainingMs, TimeUnit.MILLISECONDS)
                            true
                        }.getOrDefault(false)
                    }
                }
            }
            return queued && settled
        }

        fun shutdown() {
            executor.shutdownNow()
        }
    }

    private companion object {
        /**
         * 活跃映射上界。单张降级 PNG 是几十至几百 KiB，256 张的映射与文件都在可控量级；
         * 超过就回落堆内闭包 —— 堆内那一份至少还进池级账本、还能被预算闸看见，
         * 而活到 GC 的无界映射谁也收不掉。取值可用构造参数覆写（测试用小数验证边界）。
         */
        const val DEFAULT_MAX_LIVE_MAPPINGS: Int = 256

        /** 出堆队列上界：一次预算闸的量级，够用且不攒载荷。 */
        const val LANE_QUEUE_CAPACITY: Int = 32

        /** 出堆线程名（真机线程 dump 里能一眼认出是谁在写盘）。 */
        const val LANE_THREAD_NAME: String = "kotera-png-offload"

        /**
         * 非核心线程的保活上限。本车道 `core == max == 1` 且**不**开 core 超时 ⇒ 线程随 store
         * 常驻（每会话一条 daemon；Android 上一个闲线程只是几十 KB 栈，比「出堆时现建线程」
         * 的可预测性更划算），由 [MappedPngPayloadStore.close] 的 [shutdown] 停车。
         * 这个值是池的通用参数，不是「闲置就退」的承诺 —— 别按后者理解。
         */
        const val LANE_KEEP_ALIVE_SECONDS: Long = 30L

        const val NANOS_PER_MILLI: Long = 1_000_000L

        /** 队列满时等哨兵的退避间隔。 */
        const val RETRY_BACKOFF_NS: Long = 1_000_000L
    }
}
