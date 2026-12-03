package com.eratw.port.core.appearance

/**
 * 纸娃娃合成核的输入模型（W3-L2.2，纯 JVM）。
 *
 * 本核只吃调用方给的部件像素与尺寸描述，不接图片解码库、不接渲染层：
 * - [PaperdollPart.gray] 是调用方已解码好的灰阶掩码（row-major，长度 = width*height，值 0..255）；
 * - [PaperdollPart.offsetX] / [PaperdollPart.offsetY] 是部件在画布上的左上角放置坐标（可负，越界像素裁剪）；
 * - [PaperdollPart.layer] 是 Z 槽位（0..11，见 [LayerStack]）。
 *
 * [AppearanceDescriptor] 给全局默认 HSL 着色；部件可用 [PaperdollPart.tint] 覆盖
 * （例如头发 / 皮肤 / 衣服分别着色）。本包不依赖 W3-L2.1 的遗传学描述器（core/lineage 属另一 lane，
 * 本 lane 禁触），调用方在后续接线层把遗传学字段映射成本包类型即可。
 */

/**
 * 全局外观描述器：合成时的默认着色与全局不透明度。
 *
 * @param hue 主色相（任意整数，[HslTint] 内部环绕到 0..359）
 * @param saturation 饱和度百分比 0..100
 * @param lightness 亮度百分比 0..100
 * @param alpha 全局不透明度 0..255，与部件灰阶覆盖度相乘
 */
data class AppearanceDescriptor(
    val hue: Int = 0,
    val saturation: Int = 0,
    val lightness: Int = 0,
    val alpha: Int = CHANNEL_FULL,
) {
    init {
        require(saturation in PERCENT_RANGE) { "饱和度必须在 0..100，实际=$saturation" }
        require(lightness in PERCENT_RANGE) { "亮度必须在 0..100，实际=$lightness" }
        require(alpha in CHANNEL_RANGE) { "全局 alpha 必须在 0..255，实际=$alpha" }
    }

    companion object {
        const val PERCENT_MIN = 0
        const val PERCENT_MAX = 100
        const val CHANNEL_MIN = 0
        const val CHANNEL_MAX = 255
        const val CHANNEL_FULL = 255
        val PERCENT_RANGE = PERCENT_MIN..PERCENT_MAX
        val CHANNEL_RANGE = CHANNEL_MIN..CHANNEL_MAX
    }
}

/** 合成画布尺寸（像素），宽高必须为正。 */
data class PaperdollSize(
    val width: Int,
    val height: Int,
) {
    init {
        require(width > 0 && height > 0) { "画布宽高必须为正，实际=${width}x$height" }
    }

    /** 像素总数（row-major 数组长度）。 */
    val pixelCount: Int get() = width * height
}

/**
 * 部件级 HSL 着色覆盖；缺省（null）时用 [AppearanceDescriptor] 的全局色。
 * 色相任意整数（环绕），饱和度 / 亮度为 0..100 百分比。
 */
data class PartTint(
    val hue: Int,
    val saturation: Int,
    val lightness: Int,
) {
    init {
        require(saturation in AppearanceDescriptor.PERCENT_MIN..AppearanceDescriptor.PERCENT_MAX) {
            "部件饱和度必须在 ${AppearanceDescriptor.PERCENT_MIN}..${AppearanceDescriptor.PERCENT_MAX}，实际=$saturation"
        }
        require(lightness in AppearanceDescriptor.PERCENT_MIN..AppearanceDescriptor.PERCENT_MAX) {
            "部件亮度必须在 ${AppearanceDescriptor.PERCENT_MIN}..${AppearanceDescriptor.PERCENT_MAX}，实际=$lightness"
        }
    }
}

/**
 * 一个纸娃娃部件：灰阶掩码 + 几何 + Z 层 + 可选着色覆盖。
 *
 * 因为 [gray] 是 [IntArray]（引用相等，data class 自动生成的 equals 会失真），
 * 这里显式按像素内容实现 [equals] / [hashCode]，使缓存键能按「同内容不同数组实例」命中。
 * [name] 仅作调用方识别标签，不参与绘制序与像素计算，但参与内容相等（保守入键）。
 */
data class PaperdollPart(
    val layer: Int,
    val width: Int,
    val height: Int,
    val gray: IntArray,
    val offsetX: Int = 0,
    val offsetY: Int = 0,
    val tint: PartTint? = null,
    val name: String = "",
) {
    init {
        LayerStack.requireValidZ(layer)
        require(width > 0 && height > 0) { "部件宽高必须为正，实际=${width}x$height" }
        require(gray.size == width * height) {
            "gray 长度必须等于 width*height=${width * height}，实际=${gray.size}"
        }
        gray.forEach { value ->
            require(value in 0..HslTint.CHANNEL_MAX) { "灰阶值必须在 0..255，实际=$value" }
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PaperdollPart) return false
        return layer == other.layer &&
            width == other.width &&
            height == other.height &&
            offsetX == other.offsetX &&
            offsetY == other.offsetY &&
            tint == other.tint &&
            name == other.name &&
            gray.contentEquals(other.gray)
    }

    override fun hashCode(): Int {
        var result = layer
        result = 31 * result + width
        result = 31 * result + height
        result = 31 * result + offsetX
        result = 31 * result + offsetY
        result = 31 * result + (tint?.hashCode() ?: 0)
        result = 31 * result + name.hashCode()
        result = 31 * result + gray.contentHashCode()
        return result
    }

    override fun toString(): String =
        "PaperdollPart(name='$name', layer=$layer, ${width}x$height, offset=($offsetX,$offsetY), tint=$tint)"
}
