package com.kotera.port.render.adapter

import com.kotera.port.core.host.HeapReserve
import com.kotera.port.core.host.MemoryGovernor
import com.kotera.port.render.RenderLine

/**
 * 渲染路径的分配准入（OOM-OFFLINE B4/B5）。
 *
 * 展平与折行每次都会按屏幕文本量分配临时对象。本类把「这一笔分配前先问堆保留线」收成
 * 单点判式，[ConsoleFeed] 的展平入口与 [ConsoleAdapter] 的折行入口都只调用 [tryAdmit]：
 *
 * 1. `HeapReserve.admit(free, max, need)` 通过直接放行；
 * 2. 不通过就先调一次已装好的驱逐钩子（生产装配接既有图形/图像缓存出口），再重读余量；
 * 3. 仍不通过就返回 `false` 并累加 [denials] / 记 [lastDeniedStage]，调用方必须走
 *    「不再分配」的回退分支，不靠 catch `OutOfMemoryError`。
 *
 * 默认实例 [shared] 是渲染线程两侧入口共用的计数面：生产为单消费线程，诊断读数可经
 * `ConsoleFeed` / app 侧内存观测读取。需要隔离的测试可自建实例并注入 [freeBytes]、
 * [maxBytes] 与 [evictor]；驱逐钩子用 `installEvictor` 由装配层接线。
 */
class RenderBudget(
    private val freeBytes: () -> Long = { HeapReserve.freeBytes() },
    private val maxBytes: () -> Long = { HeapReserve.maxBytes() },
    evictor: (() -> Unit)? = null,
) {

    /** 已装备的驱逐动作；null = 本进程尚未把图形/图像缓存的释放出口接进来。 */
    @Volatile
    var evictor: (() -> Unit)? = evictor
        private set

    /** 准入被拒的累计次数（受控拒绝；不抛异常、不伪装成成功）。 */
    @Volatile
    var denials: Long = 0L
        private set

    /** 因准入不通过而实际调用驱逐钩子的累计次数。 */
    @Volatile
    var evictions: Long = 0L
        private set

    /** 最近一次拒绝的阶段（[STAGE_FLATTEN] / [STAGE_FOLD]）。 */
    @Volatile
    var lastDeniedStage: String? = null
        private set

    /** 最近一次拒绝时声明的需求量（字节）。 */
    @Volatile
    var lastDeniedNeedBytes: Long = 0L
        private set

    /** 安装/替换驱逐出口；传 null 可摘除。装配期以后调用不影响 [console] 类入口签名。 */
    fun installEvictor(block: (() -> Unit)?) {
        evictor = block
    }

    /** 清空诊断计数（只影响本实例的观测值，不改任何渲染状态）。 */
    fun resetDiagnostics() {
        denials = 0L
        evictions = 0L
        lastDeniedStage = null
        lastDeniedNeedBytes = 0L
    }

    /**
     * 请求 [needBytes] 的分配额度。
     *
     * @param stage 固定阶段常量（[STAGE_FLATTEN] / [STAGE_FOLD]），保存引用不再拼接字符串
     * @param needBytes 预计随后的峰值分配；非正数按 0（只检查保留线）
     * @return true = 可以分配；false = 已记录一次受控拒绝，调用方必须不分配并回退
     */
    fun tryAdmit(stage: String, needBytes: Long): Boolean {
        val need = if (needBytes > 0L) needBytes else 0L
        var admitted = HeapReserve.admit(freeBytes(), maxBytes(), need)
        val reclaim = evictor
        if (!admitted && reclaim != null) {
            evictions++
            reclaim()
            admitted = HeapReserve.admit(freeBytes(), maxBytes(), need)
        }
        if (!admitted) {
            denials++
            lastDeniedStage = stage
            lastDeniedNeedBytes = need
        }
        return admitted
    }

    companion object {
        /** 展平阶段标识（用于 [lastDeniedStage]）。 */
        const val STAGE_FLATTEN: String = "flatten"

        /** 折行阶段标识（用于 [lastDeniedStage]）。 */
        const val STAGE_FOLD: String = "fold"

        /** 每次调用的固定开销底数（Scanner/列表壳等，字节）。 */
        const val ESTIMATE_FLATTEN_BASE: Long = 512L
        const val ESTIMATE_FOLD_BASE: Long = 192L
        const val FLATTEN_BYTES_PER_CHAR: Long = 4L
        const val FOLD_BYTES_PER_RUN: Long = 96L
        const val FOLD_BYTES_PER_CHAR: Long = 2L

        /**
         * 进程级共享准入与计数面。
         *
         * 默认驱逐动作走 [defaultEvictor]：调用进程级逐出入口 [MemoryGovernor.shed]，
         * 由宿主已注册的回收钩子（app 侧 `shedForDecodeGate` → 护单表 + 只逐未在屏缓冲，
         * 自带 VM 线程闸与重入 CAS）执行真实回收；未注册钩子（默认 / 纯 JVM）或不在许可
         * 线程时钩子返回 0 = 零副作用，不再回落 System.gc()。装配层要换更精确的出口时可用
         * `shared.installEvictor { … }` 替换；只在准入被拒时调用，通过后直接放行（不调用）。
         */
        internal fun defaultEvictor(): () -> Unit = { MemoryGovernor.shed(Long.MAX_VALUE) }

        val shared: RenderBudget = RenderBudget(evictor = defaultEvictor())

        /**
         * 一段 HTML 文本展平的预计峰值分配（字节）。纯算术、零分配；偏保守（高于快路实测），
         * 让保留线判定先于真正分配发生。
         */
        fun estimateFlattenBytes(text: String): Long =
            ESTIMATE_FLATTEN_BASE + text.length * FLATTEN_BYTES_PER_CHAR

        /** 一批逻辑行展平的预计峰值分配（字节）：各 run 文本长度的保守求和，不分配中间表。 */
        fun estimateFlattenBytes(lines: List<RenderLine>): Long {
            var bytes = 0L
            for (line in lines) {
                bytes += ESTIMATE_FLATTEN_BASE
                for (run in line.runs) bytes += run.text.length * FLATTEN_BYTES_PER_CHAR
            }
            return bytes
        }

        /** 一条显示行折行的预计峰值分配（字节）：行壳 + 每 run 的部件/输出槽 + 文本。 */
        fun estimateFoldBytes(line: RenderLine): Long {
            var bytes = ESTIMATE_FOLD_BASE + line.runs.size * FOLD_BYTES_PER_RUN
            for (run in line.runs) bytes += run.text.length * FOLD_BYTES_PER_CHAR
            return bytes
        }

        /** 一批显示行折行的预计峰值分配（字节）；与逐行重载同口径，不分配中间表。 */
        fun estimateFoldBytes(lines: List<RenderLine>): Long {
            var bytes = 0L
            for (line in lines) {
                bytes += ESTIMATE_FOLD_BASE + line.runs.size * FOLD_BYTES_PER_RUN
                for (run in line.runs) bytes += run.text.length * FOLD_BYTES_PER_CHAR
            }
            return bytes
        }
    }
}
