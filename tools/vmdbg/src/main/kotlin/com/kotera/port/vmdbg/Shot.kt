package com.kotera.port.vmdbg

import com.kotera.port.render.jvm.ScreenAssembly
import com.kotera.port.render.sprite.Raster
import java.awt.image.BufferedImage
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO

/**
 * `--shot <png>`：把**当前会话的控制台**渲染成一帧 PNG（原版版面，非重绘）。
 *
 * 复用 `:render-jvm` 的 [ScreenAssembly]（与 `:desktop` / `:tools:uipreview` 同一份装配），
 * 因此出图与真机/桌面预览是**同一条渲染链**：同一份版面反推、同一份字形光栅、同一份墨迹后处理。
 *
 * 用法（call 之后立刻渲染当前屏）：
 * ```
 * vmdbg call SHOW_SHOP_BODY --sets "DAY=37;MONEY=12480" --shot shop.png --screen 2400x1080 --columns 199
 * ```
 *
 * 口径：
 * - `--screen WxH` 缺省 2400x1080；`--columns` 缺省 199（PC 基准 199 列）；
 * - `--dpi` 只进 ScreenLayout.fixedColumns 的 18dp 兜底，缺省 160；
 * - 泵 4 帧（首帧常是空屏/半屏，多泵几帧拿稳定画面）；全无脏帧时如实报 `shot=none`；
 * - 渲染失败不掩盖调用本身的退出码：本类只打印 `shot=...`，返回值不参与退出码。
 */
object Shot {

    fun render(assembled: Assembler.Assembled, a: Args, path: Path, out: PrintStream): Boolean {
        val (w, h) = parseScreen(a.valueOr("--screen", "2400x1080"))
        val columns = a.value("--columns")?.toIntOrNull() ?: DEFAULT_COLUMNS
        val dpi = a.value("--dpi")?.toIntOrNull() ?: DEFAULT_DPI
        if (columns < 1) throw CliError("--columns 必须 >= 1，实到 " + columns)
        val assembly = ScreenAssembly(
            session = assembled.session,
            columns = columns,
            screenW = w,
            screenH = h,
            densityDpi = dpi,
            wallMs = 0L,
        )
        try {
            var raster: Raster? = null
            repeat(PUMP_FRAMES) {
                val r = assembly.pump()
                if (r != null) raster = r
            }
            val last = raster
            if (last == null) {
                out.println("shot=none reason=no-dirty-frame")
                return false
            }
            writePng(last, path)
            out.println("shot=" + path + " " + last.width + "x" + last.height + " columns=" + columns + " dpi=" + dpi)
            return true
        } finally {
            runCatching { assembly.close() }
        }
    }


    /** 全局前置链（`--pre "QOL_DB_INIT"`）：同一会话里先跑真实初始化入口。
     *
     * 页面读 SQL（TR_DB / QOL_DISH_DB 等）时，连接只活在本进程会话里 —— 不先跑
     * `QOL_DB_INIT`，`BASE_TR` 这类翻译查表会当场报「数据库连接不存在」（2026-12-12 实测）。
     */
    fun runPrelude(assembled: Assembler.Assembled, a: Args, out: PrintStream) {
        val raw = a.value("--pre")?.takeIf { it.isNotBlank() } ?: return
        val names = raw.split(';').map { it.trim() }.filter { it.isNotEmpty() }
        names.forEachIndexed { index, name ->
            val meta = assembled.metadata.functions.firstOrNull { it.key == name.uppercase() }
            if (meta == null) {
                out.println("pre[$index]=$name status=NOT_FOUND")
                return@forEachIndexed
            }
            val t = System.nanoTime()
            val err = runCatching { assembled.session.runtime.callFunction(meta.key) }.exceptionOrNull()
            val status = if (err == null) "PASS" else Status.classify(err)
            out.println("pre[$index]=$name status=" + status + " ms=" + ((System.nanoTime() - t) / NS_PER_MS))
        }
        if (a.flag("--debug-sql")) dumpSqlConnections(assembled, out)
    }

    /** 诊断：打印 aux 里 SQL 会话的连接名（`--debug-sql`；反射读 SqlSession.connections）。 */
    private fun dumpSqlConnections(assembled: Assembler.Assembled, out: PrintStream) {
        val slot = runCatching { assembled.session.store.aux.peek<Any>("sql") }.getOrNull()
        if (slot == null) {
            out.println("sql-session=none")
            return
        }
        val keys = runCatching {
            val f = slot.javaClass.getDeclaredField("connections").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            (f.get(slot) as Map<*, *>).keys.toList()
        }.getOrElse { listOf("<reflect-failed:" + it.javaClass.simpleName + ">") }
        out.println("sql-session connections=" + keys)
    }

    private fun writePng(raster: Raster, path: Path) {
        val abs = path.toAbsolutePath()
        abs.parent?.let { Files.createDirectories(it) }
        val img = BufferedImage(raster.width, raster.height, BufferedImage.TYPE_INT_ARGB)
        img.setRGB(0, 0, raster.width, raster.height, raster.pixels, 0, raster.width)
        ImageIO.write(img, "png", abs.toFile())
    }

    /** WxH → (w, h)；非法折成用法错误。 */
    private fun parseScreen(raw: String): Pair<Int, Int> {
        val parts = raw.lowercase().split('x')
        if (parts.size != 2) throw CliError("--screen 要 WxH 形式（如 2400x1080），实到: " + raw)
        val w = parts[0].trim().toIntOrNull()
        val h = parts[1].trim().toIntOrNull()
        val ok = w != null && h != null && w >= 1 && h >= 1
        if (!ok) throw CliError("--screen 宽高必须是正整数: " + raw)
        return requireNotNull(w) to requireNotNull(h)
    }

    /** 与 :desktop / uipreview 同口径的缺省列数（PC 基准 199 格）。 */
    const val DEFAULT_COLUMNS = 199

    const val DEFAULT_DPI = 160

    private const val NS_PER_MS = 1_000_000L

    /** 多泵几帧：首帧常是空屏，脏矩形按行增量发布。 */
    const val PUMP_FRAMES = 4
}
