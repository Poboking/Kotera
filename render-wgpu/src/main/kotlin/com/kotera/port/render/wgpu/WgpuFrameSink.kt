package com.kotera.port.render.wgpu

import com.kotera.port.render.ir.FrameIrSink
import com.kotera.port.render.ir.FrameSnapshot
import com.kotera.port.render.ir.PlatformLock
import com.kotera.port.render.ir.platformLock

/**
 * FrameIR 字节的**出口**：把 `:render-ir` 的 `FrameIrPump` 编好的帧接到 [WgpuRenderer]。
 *
 * **这里不重造线程模型**。「最新帧覆盖旧帧、编码串行、丢帧计数」全部由
 * [com.kotera.port.render.ir.FrameIrPump] 承担（commonMain、有单测、可脱离 Android 验证）；
 * 本类只做一次转发。`onFrame` 由泵线程调用，[WgpuRenderer.submit] 自身对线程安全，
 * 因此这里既不需要 `HandlerThread`，也不需要第二层邮箱。
 *
 * 接线形态：`FrameIrPump(encoder::encode, WgpuFrameSink(renderer)).start()` —— 泵负责
 * 「DrawCmd 快照 → FrameIR 字节」，本类负责「字节 → wgpu surface」。
 *
 * ## 计数为什么走锁而不是原子类
 *
 * `java.util.concurrent.atomic.AtomicLong` 与 `@Volatile` 都是 JVM-only：前者 commonMain 编不过，
 * 后者被 `devtools/check_common_purity.py` 判据三直接判红。这里三个计数都是「泵线程写、
 * 诊断线程读」的低频量，用同一把 [PlatformLock] 把写与快照读串起来即可 —— 跨端可移植，
 * 且 [snapshot] 能一次取齐三个值（不会读到「已提交 100 帧但 generation 还是上一代」的裂口）。
 */
class WgpuFrameSink(private val renderer: WgpuRenderer) : FrameIrSink {

    private val lock: PlatformLock = platformLock()

    private var submittedCount: Long = 0L

    private var rejectedCount: Long = 0L

    private var lastGenerationValue: Long = 0L

    /**
     * 上一次成功交给原生的帧内容指纹（长度 + 64 位 FNV-1a，忽略帧头 generation）；
     * 用于跳过「内容未变、只有 generation 前进」的空转帧。
     *
     * 旧实现长期持有上一帧整份字节（含上传像素，大帧数十 MB）；改存定长指纹后这份常驻
     * Java 堆开销归零。碰撞概率 2^-64（另有长度校验），命中碰撞只会多跳过一帧、内容再变即恢复。
     */
    private var lastPresentedSize: Int = -1

    private var lastPresentedDigest: Long = 0L

    private var dedupedCount: Long = 0L

    /** 已成功交给原生的帧数。 */
    val submitted: Long get() = snapshot().submitted

    /** 原生拒绝的帧数（未 attach、FrameIR 解码失败、句柄失效）。 */
    val rejected: Long get() = snapshot().rejected

    /** 内容与上屏帧逐字节相同（忽略帧头 generation）而被跳过的重绘次数。 */
    val deduped: Long get() = snapshot().deduped

    /**
     * 最近一帧的 `generation`（取自 [FrameSnapshot]）。
     *
     * 用途是把「画面停在某帧」这类现象对到具体代数上：泵的 `droppedFrames` 说丢了多少，
     * 这里说最后成功上屏的是哪一代。
     */
    val lastGeneration: Long get() = snapshot().lastGeneration

    /** 会话重建（surface 销毁/重建、attach 失败）时调用：新 surface 是空画面，旧字节不能再当已上屏。 */
    fun resetDedup() {
        lock.lock()
        try {
            lastPresentedSize = -1
            lastPresentedDigest = 0L
        } finally {
            lock.unlock()
        }
    }

    /** 四个计数一次取齐。 */
    fun snapshot(): WgpuFrameSinkStats = lock.lock().let {
        try {
            WgpuFrameSinkStats(submittedCount, rejectedCount, lastGenerationValue, dedupedCount)
        } finally {
            lock.unlock()
        }
    }

    override fun onFrame(bytes: ByteArray, snapshot: FrameSnapshot) {
        val digest = frameContentDigest(bytes)
        val sameAsPresented = lock.lock().let {
            try {
                lastPresentedSize == bytes.size && lastPresentedDigest == digest
            } finally {
                lock.unlock()
            }
        }
        if (sameAsPresented) {
            lock.lock()
            try {
                lastGenerationValue = snapshot.generation
                dedupedCount++
            } finally {
                lock.unlock()
            }
            return
        }
        val accepted = renderer.submit(bytes)
        lock.lock()
        try {
            lastGenerationValue = snapshot.generation
            if (accepted) {
                submittedCount++
                lastPresentedSize = bytes.size
                lastPresentedDigest = digest
            } else {
                rejectedCount++
                // 拒绝后原生屏上没有这帧（或 surface 已重建）：下一帧必须重新提交。
                lastPresentedSize = -1
                lastPresentedDigest = 0L
            }
        } finally {
            lock.unlock()
        }
    }

    private companion object {
        /** FrameIR 帧头：u32 magic + u16 version + u16 flags 之后是 u64 generation（FrameIr.kt:98）。 */
        const val GENERATION_START = 8
        const val GENERATION_END = 16
        const val FNV64_OFFSET = -0x340d631b7bdddcdbL // 0xcbf29ce484222325
        const val FNV64_PRIME = 0x100000001b3L
        const val BYTE_MASK_L = 0xFFL

        /** 内容指纹：FNV-1a 64，跳过帧头 generation 的 8 字节（与旧逐字节比对的忽略口径相同）。 */
        fun frameContentDigest(bytes: ByteArray): Long {
            var h = FNV64_OFFSET
            for (i in bytes.indices) {
                if (i in GENERATION_START until GENERATION_END) continue
                h = h xor (bytes[i].toLong() and BYTE_MASK_L)
                h *= FNV64_PRIME
            }
            return h
        }
    }
}

/** [WgpuFrameSink] 的只读计数快照。 */
data class WgpuFrameSinkStats(
    val submitted: Long,
    val rejected: Long,
    val lastGeneration: Long,
    val deduped: Long = 0L,
)
