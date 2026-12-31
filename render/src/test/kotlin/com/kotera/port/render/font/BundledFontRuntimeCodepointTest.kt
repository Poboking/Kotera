package com.kotera.port.render.font

import com.kotera.port.core.font.FontAdvanceTable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 「数值进度条变空心小方框」回归守卫（wgpu 与 Android Canvas 两条渲染路径共用同一批随包子集）。
 *
 * 现象：PALAM 的快V / 快C / 快M 等数值条用 `PRINT_COLORBAR ..., UNICODE(0x2584), ...` 画
 * ▄ U+2584（`INFO.ERB` 的 PALAM 段；`COLOR.ERB` 的 `@PRINT_COLORBAR` 逐格 `CALL MSG_CODE, ARGS`），
 * 而闭包扫描原先只看字面文本 ⇒ `UNICODE(0x2584)` 里的码点不进 `required-codepoints.txt` ⇒
 * 随包子集没有它 ⇒ 缺字回退链（选中族 -> Sarasa -> Unifont）全落空，最后画 `.notdef` 空心方框。
 *
 * 修复分两步，本测试钉死第二步的产物：
 * 1. `tools/fontsubset/scan_codepoints.py` 把 `UNICODE(常量)` 实参折成码点并入闭包（+7 码点）；
 * 2. Sarasa Mono SC 与 Unifont 按新闭包重出子集与 advance sidecar。
 *
 * 判据只读 sidecar（`:render` 的 classpath 资源 `fonts/<slug>-advance.txt`，§3 格式）：
 * 有行 = cmap 有字形，缺行 = 缺字。不回读 TTF，避免测试依赖字体二进制解析。
 */
class BundledFontRuntimeCodepointTest {

    /** `UNICODE(常量)` 折出来的 7 个 runtime-only 码点（4.981 出货语料与 4.980 语料实测同集）。 */
    private val runtimeCodepoints = listOf(
        0x208D, // ₍ 下标左括号
        0x208E, // ₎ 下标右括号
        0x2580, // ▀ 上半块（CASINO_SLOT_UTIL 老虎机图案）
        0x2584, // ▄ 下半块（PALAM 数值条；本次 bug 的主角）
        0x2593, // ▓ 深阴影块（ColorBar / DLC 面板）
        0x2611, // ☑ 带勾方框（DLC 事件）
        0x26A1, // ⚡ 高压闪电（INFO.ERB）
    )

    private fun sidecar(resource: String): FontAdvanceTable {
        val stream = requireNotNull(javaClass.classLoader.getResourceAsStream(resource)) {
            "缺少 classpath 资源 $resource：随包字体 sidecar 没打进 :render"
        }
        val text = stream.use { it.readBytes().toString(Charsets.UTF_8) }
        return FontAdvanceTable.parse(text, resource)
    }

    @Test
    fun `UNICODE内建折出的运行时码点在缺字回退链上有字形`() {
        val sarasa = sidecar("fonts/sarasa-mono-sc-advance.txt")
        val unifont = sidecar("fonts/unifont-advance.txt")
        for (cp in runtimeCodepoints) {
            assertTrue(
                sarasa.covers(cp) || unifont.covers(cp),
                "U+%04X 在 Sarasa/Unifont 两档都缺字形：缺字回退链末端只能画 .notdef 方框".format(cp),
            )
        }
    }

    @Test
    fun `进度条块元素U2584在Sarasa有字形且与同族块元素同宽`() {
        val sarasa = sidecar("fonts/sarasa-mono-sc-advance.txt")
        assertTrue(sarasa.covers(0x2584), "▄ U+2584 必须在默认族 Sarasa 的 sidecar 里有行")
        assertEquals(
            sarasa.advanceDesign(0x2585),
            sarasa.advanceDesign(0x2584),
            "▄ 的 advance 必须与同族块元素 ▅ U+2585 一致（半角 500 设计单元 = 1 格），否则进度条宽度会变",
        )
    }
}
