package com.kotera.port.desktop

import java.util.Locale

/**
 * 桌面 wgpu 链的分阶段计时探针（默认关闭）。
 *
 * 开关：环境变量 `KOTERA_WGPU_PROBE=1|true|yes|on` 时由 [createIfEnabled] 构造；关闭时连对象都
 * 不建，热路径只多一次 null 判断。前 `KOTERA_WGPU_PROBE_WARMUP`（缺省 5）帧只计数不入账，
 * 避免启动瞬时噪声污染基线。
 *
 * 阶段：
 * - Kotlin 帧：`frame.wall`（泵帧总）、`frame.pump`、`frame.encode`、`frame.present`、
 *   `frame.interval`（上一帧结束到本帧开始的等待，含输入节拍）
 * - C ABI：`c.wall`（JNA 调用墙钟）、`c.abi`（`c.wall - ffi.total`，含 JNA 拷贝与取回执）
 * - Rust/GPU（`kotera_host_last_probe` 回执）：`ffi.*`
 * - VM/泵：`vm.step`、`pump.drain`、`pump.feed`、`pump.draw`、`pump.ink`、`input.wait`
 *
 * 所有数值单位纳秒，报告换毫秒保留三位小数。
 */
internal class DesktopPerfProbe(
    val warmup: Int = WARMUP,
) {
    private val lock = Any()
    private val stages = LinkedHashMap<String, ArrayList<Long>>()
    private var frames = 0

    /** 当前帧是否入账（前 [warmup] 帧为 false）。 */
    @Volatile
    private var watching = true

    /** 压测热身穿透闸：true 时无论帧号一律不收账。 */
    @Volatile
    private var skipForced = false

    val active: Boolean get() = watching

    /** 强制不收账（压测开头的热身帧用）；关掉后下一帧起恢复按 [warmup] 判定。 */
    fun forceSkip(on: Boolean) {
        skipForced = on
        if (on) watching = false
    }

    /** 新一帧开始：计数并决定本帧是否入账。 */
    fun onFrame() {
        synchronized(lock) {
            frames += 1
            watching = frames > warmup && !skipForced
        }
    }

    /** 记一段纳秒；未入账窗口直接丢弃。 */
    fun stage(name: String, ns: Long) {
        if (!watching) return
        synchronized(lock) { stages.getOrPut(name) { ArrayList() }.add(ns) }
    }

    /** 记一次 C ABI 呈现的 Rust 侧分段；[abiWallNs] 是 Kotlin 侧 `presentFrame` 的墙钟。 */
    fun native(abiWallNs: Long, p: KoteraHostProbe) {
        if (!watching) return
        stage("c.wall", abiWallNs)
        stage("c.abi", (abiWallNs - p.totalNs).coerceAtLeast(0L))
        stage("ffi.decode", p.decodeNs)
        stage("ffi.lock", p.lockNs)
        stage("ffi.submit", p.submitNs)
        stage("ffi.total", p.totalNs)
        stage("ffi.upload", p.uploadNs)
        stage("ffi.build", p.buildNs)
        stage("ffi.target", p.targetNs)
        stage("ffi.render", p.renderNs)
        stage("ffi.present", p.presentNs)
        stage("ffi.capture", p.captureNs)
        stage("ffi.capture_copy", p.captureCopyNs)
        stage("ffi.capture_wait", p.captureWaitNs)
        stage("ffi.capture_swizzle", p.captureSwizzleNs)
        stage("ffi.gpu_wait", p.gpuWaitNs)
    }

    /** 汇总读数：首行 `frames=… warmup=…`，其后每阶段一行 `name n=… avg=… p50=… p95=… max=…`（毫秒）。 */
    fun report(): String {
        synchronized(lock) {
            val header = "frames=$frames warmup=$warmup"
            val order = STAGE_ORDER.filter { stages.containsKey(it) } +
                stages.keys.filter { it !in STAGE_ORDER }
            if (order.isEmpty()) return "$header stages=none"
            return (listOf(header) + order.map { name -> line(name, stages.getValue(name)) }).joinToString("\n")
        }
    }

    private fun line(name: String, samples: List<Long>): String {
        val sorted = samples.sorted()
        val n = sorted.size
        val avg = sorted.sumOf { it.toDouble() } / n
        val p50 = sorted[nearestRank(n, 50)]
        val p95 = sorted[nearestRank(n, 95)]
        return "$name n=$n avg=${fmtMs(avg)} p50=${fmtMs(p50.toDouble())} " +
            "p95=${fmtMs(p95.toDouble())} max=${fmtMs(sorted.last().toDouble())}"
    }

    private fun fmtMs(ns: Double): String = String.format(Locale.ROOT, "%.3f", ns / NS_PER_MS)

    /** 最近秩百分位下标：第 p 百分位 = 升序第 ceil(n·p/100) 个（1 起）。 */
    private fun nearestRank(n: Int, p: Int): Int =
        (((n * p + 99) / 100) - 1).coerceIn(0, n - 1)

    companion object {
        /** 总开关环境变量名。 */
        const val ENV_SWITCH = "KOTERA_WGPU_PROBE"

        /** 热身后计数的帧数（跳过热身的帧数）环境变量名。 */
        const val ENV_WARMUP = "KOTERA_WGPU_PROBE_WARMUP"

        /** 缺省热身穿透帧数。 */
        const val DEFAULT_WARMUP = 5

        private const val NS_PER_MS = 1_000_000.0

        /** 开关真值集合：必须排在 [ENABLED] 之前（companion 初始化按声明序）。 */
        private val SWITCH_ON = setOf("1", "true", "yes", "on")

        /** 进程级开关（类加载时读一次；默认关）。 */
        val ENABLED: Boolean = switch(System.getenv(ENV_SWITCH))

        /** 热身后跳过帧数。 */
        val WARMUP: Int = System.getenv(ENV_WARMUP)?.trim()?.toIntOrNull()?.coerceAtLeast(0) ?: DEFAULT_WARMUP

        /** 显式开关解析（纯函数，单测锚点）。 */
        fun switch(raw: String?): Boolean =
            raw != null && raw.trim().lowercase(Locale.ROOT) in SWITCH_ON

        /** 开关开启时建探针，否则 null。 */
        fun createIfEnabled(): DesktopPerfProbe? = if (ENABLED) DesktopPerfProbe(WARMUP) else null

        /** 报告行的固定顺序（未出现的阶段省略）。 */
        private val STAGE_ORDER = listOf(
            "frame.wall",
            "frame.pump",
            "frame.encode",
            "frame.present",
            "frame.interval",
            "c.wall",
            "c.abi",
            "ffi.total",
            "ffi.decode",
            "ffi.lock",
            "ffi.submit",
            "ffi.upload",
            "ffi.build",
            "ffi.target",
            "ffi.render",
            "ffi.present",
            "ffi.capture",
            "ffi.capture_copy",
            "ffi.capture_wait",
            "ffi.capture_swizzle",
            "ffi.gpu_wait",
            "vm.step",
            "pump.drain",
            "pump.feed",
            "pump.draw",
            "pump.ink",
            "input.wait",
        )
    }
}
