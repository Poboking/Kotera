package com.kotera.port.render.ir

import com.kotera.port.render.displaylist.DrawCmd

/** 一帧的不可变快照：UI/泵线程交接只允许传它，禁止传可变 DisplayList。 */
data class FrameSnapshot(
    val commands: List<DrawCmd>,
    val generation: Long,
    val backgroundColor: Int,
    /** 本帧图片/场景（不可变；像素字节是脱离 Bitmap 的副本）。 */
    val images: FrameImages = FrameImages.EMPTY,
    /** 内容区左沿（主正文/主内联图形原点）。 */
    val contentLeftPx: Float = 0f,
    /** 主内联图形的 `ShapePositionShift`。 */
    val shapeShiftPx: Int = 0,
    /** 整帧内容区裁剪盒（[Clip.NONE] = 不裁剪）。 */
    val frameClip: Clip = Clip.NONE,
    /**
     * 本帧行顶快照（不可变副本，元素 = 绘制口径行顶像素，Float 保精度）。
     *
     * CAP-11：编码器只读这份快照，禁止在泵线程回查 View 字段（跨线程竞态 + `.toInt()`
     * 截断）。空数组 = 老路径（测试/桌面直连编码器的构造回调）。
     */
    val rowTops: FloatArray = FloatArray(0),
    /**
     * CAP-53：本帧正文背后是否已知为不透明纯底色（无背景图/CBG/立绘/div/图层/内联色块/
     * 按下叠色/TEXT_BGC 等覆盖）。由发布方按当帧场景计算，泵线程原样交给编码器。
     */
    val lcdPlainBackground: Boolean = false,
)

/** 编码结果的消费者（S1 = JNI 上传给 Rust 核心；测试 = 记数/阻塞）。 */
fun interface FrameIrSink {
    fun onFrame(bytes: ByteArray, snapshot: FrameSnapshot)
}

/** 泵的只读读数快照（一次取齐，避免三个 getter 之间画面漂移）。 */
data class FrameIrPumpStats(
    val encodedFrames: Int,
    val droppedFrames: Int,
    val lastEncodeNanos: Long,
)

/**
 * 帧泵：把「DrawCmd 快照 → FrameIR 字节」搬出渲染线程，且**只保留最新一帧**。
 *
 * 语义（性能至上）：
 * - `publish` 永不阻塞渲染线程；若上一帧还没被取走，直接覆盖并计 `droppedFrames`。
 *   画面只关心最新状态，积压旧帧只会增加延迟。
 * - 编码在线程内串行；`onFrame` 与编码同线程，消费者不许反向阻塞泵线程。
 * - `lastEncodeNanos` 只记最近一次编码墙钟，用于定位「Kotlin 侧编码是否成为瓶颈」
 *   （Rust 侧 p99 已经 0.9 ms 量级，编码器一旦超过 1 ms 就该优化而不是加线程）。
 *
 * ## 跨端（R14）
 *
 * 锁与线程都是**平台缝**（[PlatformLock] / [startDaemonPump]）：本类只描述状态机，
 * 因此同一份「覆盖旧帧 / 串行编码 / 丢帧计数」在 Android / 桌面 / iOS 上是同一份代码。
 * 计数不用裸字段跨线程读，而是全在锁里写、经 [stats] 一次取齐 —— 既跨端可移植，
 * 也顺手消掉「诊断线程读到半更新」的口子。
 */
class FrameIrPump(
    private val encode: (FrameSnapshot) -> ByteArray,
    private val sink: FrameIrSink,
    private val clockNanos: () -> Long = ::monotonicNanos,
    private val threadName: String = DEFAULT_THREAD_NAME,
) {

    private val lock = platformLock()
    private var pending: FrameSnapshot? = null
    private var worker: PumpWorker? = null
    private var running = false

    private var encoded = 0
    private var dropped = 0
    private var lastEncode = 0L

    /** 已成功编码并交给 sink 的帧数。 */
    val encodedFrames: Int get() = stats().encodedFrames

    /** 因「新帧覆盖旧帧」而丢掉的帧数。 */
    val droppedFrames: Int get() = stats().droppedFrames

    /** 最近一次编码耗时（ns）。 */
    val lastEncodeNanos: Long get() = stats().lastEncodeNanos

    /** 三个计数器一次取齐（同一把锁内），供诊断面使用。 */
    fun stats(): FrameIrPumpStats {
        lock.lock()
        return try {
            FrameIrPumpStats(encoded, dropped, lastEncode)
        } finally {
            lock.unlock()
        }
    }

    fun start() {
        lock.lock()
        try {
            if (running) return
            running = true
        } finally {
            lock.unlock()
        }
        worker = startDaemonPump(threadName) { loop() }
    }

    /** 停泵：丢弃未编码帧，等线程退出（最多 [STOP_JOIN_MS]）。 */
    fun stop() {
        lock.lock()
        val w: PumpWorker?
        try {
            running = false
            pending = null
            lock.signalAll()
            w = worker
            worker = null
        } finally {
            lock.unlock()
        }
        w?.join(STOP_JOIN_MS)
    }

    /** 发布新帧（非阻塞）。返回是否丢弃了上一帧。 */
    fun publish(snapshot: FrameSnapshot): Boolean {
        lock.lock()
        return try {
            val wasDropped = pending != null
            if (wasDropped) dropped++
            pending = snapshot
            lock.signalAll()
            wasDropped
        } finally {
            lock.unlock()
        }
    }

    private fun loop() {
        while (true) {
            val snapshot = take() ?: break
            val t0 = clockNanos()
            val bytes = encode(snapshot)
            val elapsed = clockNanos() - t0
            lock.lock()
            try {
                lastEncode = elapsed
                encoded++
            } finally {
                lock.unlock()
            }
            sink.onFrame(bytes, snapshot)
        }
    }

    /**
     * 取走当前 pending（阻塞到有帧或停泵）。
     *
     * 等待用 [PlatformLock.awaitNanos] 的**分片超时**而不是无限等：Apple 侧没有中断位，
     * 唯一的唤醒手段是 `stop()` 里的 `signalAll`；分片兜底保证「信号丢了」也不会永久卡死。
     * `awaitNanos` 返回 `false`（线程被中断）时立刻跳出 —— 那是关泵路径。
     */
    private fun take(): FrameSnapshot? {
        lock.lock()
        return try {
            awaitSnapshot()
        } finally {
            lock.unlock()
        }
    }

    /** [take] 的持锁体：单返回值，`null` = 停泵或中断。 */
    private fun awaitSnapshot(): FrameSnapshot? {
        var frame: FrameSnapshot? = null
        while (running && frame == null) {
            frame = pending
            pending = null
            if (frame == null && !lock.awaitNanos(WAIT_SLICE_NANOS)) break
        }
        return frame
    }

    private companion object {
        const val DEFAULT_THREAD_NAME = "frame-ir-pump"
        const val STOP_JOIN_MS = 1000L

        /** 单次等待切片（100 ms）：只作兜底，正常路径由 publish/stop 的 signal 唤醒。 */
        const val WAIT_SLICE_NANOS = 100_000_000L
    }
}
