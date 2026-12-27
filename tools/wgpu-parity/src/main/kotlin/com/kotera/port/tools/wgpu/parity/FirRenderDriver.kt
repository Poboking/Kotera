package com.kotera.port.tools.wgpu.parity

import java.awt.image.BufferedImage
import java.io.File
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO

/**
 * `fir-render` 离屏渲染子进程驱动（与 `parity.py` 同一链路）。
 *
 * 被测路：Kotlin 编码器产出 `.fir` + sidecar → Rust `kotera-tools` bin `fir-render`
 * （`Canvas::headless`，无窗口 wgpu adapter）→ `rendered.png` 回读比对。
 *
 * 二进制查找顺序：环境变量 `KOTERA_DESKTOP_EXE` / `KOTERA_FIR_RENDER_EXE` →
 * 本 worktree `crates/target/{release,debug}/fir-render(.exe)`。找不到时 [available] 为 false，
 * 测试按假设跳过（BLOCKED 记录在交付回执），不在 JVM 内伪造 wgpu 像素。
 */
internal object FirRenderDriver {
    private const val EXE_NAME = "fir-render"
    private const val FRAMES = 3
    private const val WAIT_SECONDS = 60L
    private const val REPORT_TAIL = 2000
    private const val ROOT_PARENT_DEPTH = 6

    /** 解析到的可执行文件；null = 本机链路不可用。 */
    val binary: File? = resolveBinary()

    val available: Boolean get() = binary != null

    /** 二进制来源描述（写进报告）。 */
    fun describe(): String = binary?.absolutePath ?: "fir-render 未找到（需 cargo build -p kotera-tools --bin fir-render）"

    /**
     * 渲染一帧离屏 PNG。
     *
     * @param fir  `.fir` 文件（同目录 `.meta` / `.font` sidecar 由夹具写出）
     * @param shot 输出 PNG 路径
     * @param width 画布物理宽
     * @param height 画布物理高
     */
    fun render(fir: File, shot: File, width: Int, height: Int): RenderOutcome {
        val exe = checkNotNull(binary) { "fir-render 不可用" }
        val assets = resolveAssetsDir()
        val argv = listOf(
            exe.absolutePath,
            "--fir", fir.absolutePath,
            "--offscreen",
            "--frames", FRAMES.toString(),
            "--shot", shot.absolutePath,
            "--size", "${width}x${height}",
        ) + (assets?.let { listOf("--assets", it.absolutePath) } ?: emptyList())
        val pb = ProcessBuilder(argv)
        pb.redirectErrorStream(true)
        val proc = pb.start()
        val stdout = proc.inputStream.bufferedReader().readText()
        val finished = proc.waitFor(WAIT_SECONDS, TimeUnit.SECONDS)
        check(finished) { "fir-render 超时 ${WAIT_SECONDS}s 未退出，已强制终止" }
        val code = proc.exitValue()
        check(code == 0) { "fir-render 退出码 $code：${stdout.trimEnd().take(REPORT_TAIL)}" }
        val image = ImageIO.read(shot) ?: error("rendered.png 读不回：${shot.absolutePath}")
        return RenderOutcome(image, stdout.trimEnd())
    }

    /** 渲染结果：回读位图 + 子进程 stdout（adapter 报告行）。 */
    internal data class RenderOutcome(val image: BufferedImage, val reportLine: String)

    private fun resolveBinary(): File? {
        val env = listOfNotNull(System.getenv("KOTERA_DESKTOP_EXE"), System.getenv("KOTERA_FIR_RENDER_EXE"))
            .map(::File)
            .firstOrNull { it.isFile }
        if (env != null) return env
        return resolveRoot()?.let { root ->
            val profiles = listOf("release", "debug")
            val exts = listOf(".exe", "")
            profiles.flatMap { profile -> exts.map { File(root, "crates/target/$profile/$EXE_NAME$it") } }
                .firstOrNull { it.isFile }
        }
    }

    /** 从工作目录上溯找 `kotera-android` 工程根（含 `crates/` 与 `tools/`）。 */
    private fun resolveRoot(): File? {
        var cur: File? = File(System.getProperty("user.dir")).absoluteFile
        repeat(ROOT_PARENT_DEPTH) {
            if (File(cur, "crates").isDirectory && File(cur, "tools").isDirectory) return cur
            cur = cur?.parentFile
        }
        return null
    }

    private fun resolveAssetsDir(): File? {
        val root = resolveRoot() ?: return null
        val assets = File(root, "assets/fonts")
        return if (assets.isDirectory) assets else null
    }
}
