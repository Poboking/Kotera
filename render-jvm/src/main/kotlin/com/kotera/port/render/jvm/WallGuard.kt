package com.kotera.port.render.jvm

import com.kotera.port.core.host.TimerSink

/**
 * 墙钟防卡死的预算（CONTRACT-DESKTOP-1 D-2 下沉）。
 *
 * 口径 = **单次 `resumeSystem()` 调用内**的墙钟上限。VM 线程每从
 * `GameSession.resumeSystem()` 返回一次就调 [progress] 重置起点（回到输入等待是期望态，
 * 不该算挂死）；AWAIT 族是让出边界（步数闸在此重算）又不经输入 sink —— 挂在
 * [GuardTimerSink] 的 [TimerSink.delay] 上补这个缺口。
 *
 * 超限抛 [WallLimitExceeded]（非 CodeEE：不能被脚本 TRYC 捕获吞掉），宿主折叠成失败终局。
 * `wallMs <= 0` = 关闭检查。纯 CPU 死循环不经过检查点，由步数闸兜住。
 *
 * 归属：原住 `:tools:uipreview` 的 Assembler.kt，桌面宿主要用同一份判据，故随
 * [ScreenAssembly] 一起下沉到本模块；预览侧改为 import 本类，语义一字未动。
 */
class WallGuard(private val wallMs: Long) {

    @Volatile
    private var lastProgressNs = System.nanoTime()

    /** 记一次进度（VM 线程在每次 `resumeSystem` 返回后调）。 */
    fun progress() {
        lastProgressNs = System.nanoTime()
    }

    /** 超预算抛 [WallLimitExceeded]；`wallMs <= 0` = 关闭。 */
    fun check() {
        if (wallMs <= 0) return
        val elapsedMs = (System.nanoTime() - lastProgressNs) / NS_PER_MS
        if (elapsedMs > wallMs) throw WallLimitExceeded(wallMs, elapsedMs)
    }

    private companion object {
        /** 纳秒 → 毫秒。 */
        const val NS_PER_MS = 1_000_000L
    }
}

/** 墙钟预算超限（非 CodeEE：不能被脚本 TRYC 捕获吞掉）。 */
class WallLimitExceeded(val wallMs: Long, val elapsedMs: Long) :
    RuntimeException("函数挂起保护：单次推进墙钟 ${elapsedMs}ms 超过预算 ${wallMs}ms")

/**
 * [TimerSink] 实现：AWAIT 语句走 `TimerSink.delay`，是让出边界又不经输入 sink ——
 * 预算检查挂在这里。装配点 = `session.runtime.execContext.timer`。
 */
class GuardTimerSink(private val guard: WallGuard) : TimerSink {
    override fun delay(millis: Long) {
        guard.check()
    }
}
