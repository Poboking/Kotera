package com.eratw.port.core.appearance

/**
 * appearance 包测试共享夹具（仅测试源集）：构造最小合法 [PaperdollPart]。
 * 全部确定性、无随机数；灰阶由调用方给定或按坐标算术生成。
 */

/** 夹具可选参数：着色 / 名称 / 偏移，用尾随配置块传入以避开超长参数列表。 */
internal data class PartFixtureOptions(
    var tint: PartTint? = null,
    var name: String = "",
    var offsetX: Int = 0,
    var offsetY: Int = 0,
)

/** 生成一块宽高 [width]x[height]、灰阶恒为 [grayValue] 的不透明/覆盖部件。 */
internal fun solidPart(
    layer: Int,
    width: Int,
    height: Int,
    grayValue: Int,
    configure: PartFixtureOptions.() -> Unit = {},
): PaperdollPart {
    val options = PartFixtureOptions().apply(configure)
    return PaperdollPart(
        layer = layer,
        width = width,
        height = height,
        gray = IntArray(width * height) { grayValue },
        offsetX = options.offsetX,
        offsetY = options.offsetY,
        tint = options.tint,
        name = options.name,
    )
}

/** 生成一块满画布、灰阶按坐标与层号算术渐变的部件（性能测试用，确定性）。 */
internal fun gradientPart(
    layer: Int,
    width: Int,
    height: Int,
    tint: PartTint,
    configure: PartFixtureOptions.() -> Unit = {},
): PaperdollPart {
    val options = PartFixtureOptions().apply(configure)
    val gray = IntArray(width * height) { index ->
        val x = index % width
        val y = index / width
        (x * GRADIENT_X_WEIGHT + y * GRADIENT_Y_WEIGHT + layer * GRADIENT_LAYER_WEIGHT) % GRAY_MOD
    }
    return PaperdollPart(
        layer = layer,
        width = width,
        height = height,
        gray = gray,
        offsetX = options.offsetX,
        offsetY = options.offsetY,
        tint = tint,
        name = options.name,
    )
}

private const val GRADIENT_X_WEIGHT = 7
private const val GRADIENT_Y_WEIGHT = 13
private const val GRADIENT_LAYER_WEIGHT = 31
private const val GRAY_MOD = HslTint.CHANNEL_MAX + 1
