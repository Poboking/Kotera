package com.eratw.port.core.appearance

/**
 * 灰阶部件 → HSL 着色的纯整数工具（W3-L2.2）。
 *
 * 语义出处：CONTRACT-HIMERA-W3.md §2-L2.2「HslTint（灰阶 → HSL 着色，整数运算，色相环绕）」。
 *
 * 输入形态（本路自定，调用方负责把部件像素/尺寸描述喂进来）：
 * - 灰阶值 gray ∈ 0..255，作为**覆盖度（alpha 掩码）**：0 = 全透明，255 = 不透明着色；
 * - 色相 hue 为任意整数，内部按 360 环绕（0 与 360 等价，负值归一到 0..359）；
 * - 饱和度 saturation、亮度 lightness ∈ 0..100（百分比），越界钳制到区间端点。
 *
 * 输出为打包 ARGB Int（row-major 合成时由 [PaperdollComposer] 逐像素 source-over 混合）。
 * 全部运算只用整数定点（百分比 + 移位），不使用浮点，保证跨 JVM 逐位一致。
 */
object HslTint {
    /** 色相环绕周期（度）。 */
    const val HUE_MOD: Int = 360

    /** 百分比满量程。 */
    const val PERCENT: Int = 100

    /** 单通道满量程。 */
    const val CHANNEL_MAX: Int = 255

    /** ARGB 打包移位。 */
    const val ALPHA_SHIFT: Int = 24
    const val RED_SHIFT: Int = 16
    const val GREEN_SHIFT: Int = 8
    const val BLUE_SHIFT: Int = 0

    /** HSL 六扇区每扇区 60 度（HUE_MOD / 6）。 */
    const val HUE_SECTOR_DEGREES: Int = HUE_MOD / 6

    /** 色相三分之一 120 度（HUE_MOD / 3）。 */
    private const val HUE_THIRD_DEGREES: Int = HUE_MOD / 3

    private const val HALF_DIVISOR = 2
    private const val DOUBLE_MULTIPLIER = 2
    private const val SECTOR_THREE = 3
    private const val SECTOR_FOUR = 4

    /** 色相环绕到 0..359；360 → 0，-1 → 359，-360 → 0。 */
    fun wrapHue(hue: Int): Int {
        val mod = hue % HUE_MOD
        return if (mod < 0) mod + HUE_MOD else mod
    }

    /** 百分比分量钳制到 0..100。 */
    private fun clampPercent(value: Int): Int = when {
        value < 0 -> 0
        value > PERCENT -> PERCENT
        else -> value
    }

    /** 通道钳制到 0..255。 */
    private fun clampChannel(value: Int): Int = when {
        value < 0 -> 0
        value > CHANNEL_MAX -> CHANNEL_MAX
        else -> value
    }

    private fun absInt(value: Int): Int = if (value < 0) -value else value

    /**
     * HSL → 打包 RGB（高 8 位为 0）。hue 经 [wrapHue] 环绕；s/l 钳制到 0..100。
     *
     * 标准 HSL 公式的整数定点实现：色度 C = (1 - |2L-1|) · S；
     * 中间值 X = C · (1 - |H'/60 mod 2 - 1|)；m = L - C/2。
     * 全部以百分比整数运算，最后乘 255/100 落到 0..255。
     */
    fun hslToRgb(hue: Int, saturation: Int, lightness: Int): Int {
        val h = wrapHue(hue)
        val s = clampPercent(saturation)
        val l = clampPercent(lightness)

        // 色度 C（百分比单位 0..100）
        val chroma = (PERCENT - absInt(DOUBLE_MULTIPLIER * l - PERCENT)) * s / PERCENT

        // 中间值 X（百分比单位）：h 对 120 取模，[0,60) 段因子=t，[60,120) 段因子=120-t
        val t = h % HUE_THIRD_DEGREES
        val factorNum = if (t < HUE_SECTOR_DEGREES) t else HUE_THIRD_DEGREES - t
        val x = chroma * factorNum / HUE_SECTOR_DEGREES
        val m = l - chroma / HALF_DIVISOR

        val sector = h / HUE_SECTOR_DEGREES // 0..5
        val (r1, g1, b1) = when (sector) {
            0 -> Triple(chroma, x, 0)
            1 -> Triple(x, chroma, 0)
            2 -> Triple(0, chroma, x)
            SECTOR_THREE -> Triple(0, x, chroma)
            SECTOR_FOUR -> Triple(x, 0, chroma)
            else -> Triple(chroma, 0, x)
        }

        val r = clampChannel((r1 + m) * CHANNEL_MAX / PERCENT)
        val g = clampChannel((g1 + m) * CHANNEL_MAX / PERCENT)
        val b = clampChannel((b1 + m) * CHANNEL_MAX / PERCENT)
        return (r shl RED_SHIFT) or (g shl GREEN_SHIFT) or (b shl BLUE_SHIFT)
    }

    /**
     * 灰阶覆盖度 → 着色 ARGB：RGB 取 [hslToRgb]，alpha = clamp(gray, 0, 255)。
     * 灰阶只决定该像素的覆盖度，颜色由 HSL 决定（灰阶剪影着色模型）；
     * gray=0 输出全透明像素，gray=255 输出不透明 HSL 色。
     */
    fun tint(gray: Int, hue: Int, saturation: Int, lightness: Int): Int {
        val alpha = clampChannel(gray)
        val rgb = hslToRgb(hue, saturation, lightness)
        return (alpha shl ALPHA_SHIFT) or rgb
    }
}
