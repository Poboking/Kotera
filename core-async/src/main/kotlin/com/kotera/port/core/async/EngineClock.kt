package com.kotera.port.core.async

/**
 * 引擎时钟：**所有**超时、延迟、预算、心跳都只读它。
 *
 * 为什么要抽出来：超时与延迟任务如果直接读 `System.nanoTime()`，单测就只能靠真睡；
 * 有了虚拟时钟，`withTimeout`/定时器/重试退避都能在毫秒内确定性验证（ASYNC-PLAN D8）。
 */
interface EngineClock {
    fun nowMs(): Long
    fun nowNanos(): Long

    /** 帧序号：由帧泵推进，用于"每 N 帧让一次"这类节流。 */
    val frameIndex: Long
}

/** 生产时钟：单调纳秒，帧号由帧泵 `tick()`。 */
class SystemEngineClock : EngineClock {

    @Volatile
    private var frames: Long = 0L

    override fun nowMs(): Long = System.nanoTime() / 1_000_000L

    override fun nowNanos(): Long = System.nanoTime()

    override val frameIndex: Long get() = frames

    /** 帧泵每帧调用一次（单线程写）。 */
    fun tick() {
        frames++
    }
}

/**
 * 虚拟时钟：测试与预览用。
 *
 * `advance` 同时推进帧号 —— 让"每帧预算""延迟任务"这类逻辑不需要真实帧循环。
 */
class VirtualClock(startMs: Long = 0L) : EngineClock {

    private var currentMs: Long = startMs
    private var frames: Long = 0L

    override fun nowMs(): Long = currentMs

    override fun nowNanos(): Long = currentMs * 1_000_000L

    override val frameIndex: Long get() = frames

    fun advance(deltaMs: Long) {
        require(deltaMs >= 0) { "虚拟时钟只能向前：deltaMs=$deltaMs" }
        currentMs += deltaMs
        frames++
    }
}
