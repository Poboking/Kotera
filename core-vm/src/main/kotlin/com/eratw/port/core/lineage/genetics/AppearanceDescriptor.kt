package com.eratw.port.core.lineage.genetics

/**
 * 子代外观描述器（L2.1 genetics，CONTRACT-HIMERA-W3.md §2-L2.1）。
 *
 * 纯 JVM 不可变值对象：只描述合成结果，不做任何渲染（纸娃娃合成核归 L2.2 appearance 包）。
 * 所有数值字段在构造期 fail-closed 校验，越界即抛 [IllegalArgumentException]。
 *
 * @param hairHue 发色色相 0..359（度，环绕）
 * @param hairSat 发色饱和度 0..100
 * @param hairLight 发色明度 0..100
 * @param eyeHue 瞳色色相 0..359（度，环绕）
 * @param bustPotential 胸围潜力 0..100
 * @param raceParts 种族部件集合，只能取自 [RaceParts.WHITELIST]
 * @param sensitivityMask 敏感度位掩码，只能含 [SensitivityMask.KNOWN_MASK] 内的位
 */
data class AppearanceDescriptor(
    val hairHue: Int,
    val hairSat: Int,
    val hairLight: Int,
    val eyeHue: Int,
    val bustPotential: Int,
    val raceParts: Set<Part>,
    val sensitivityMask: Int,
) {
    init {
        require(hairHue in HUE_MIN..HUE_MAX) { "hairHue 必须在 $HUE_MIN..$HUE_MAX，实际 $hairHue" }
        require(hairSat in PERCENT_MIN..PERCENT_MAX) { "hairSat 必须在 $PERCENT_MIN..$PERCENT_MAX，实际 $hairSat" }
        require(hairLight in PERCENT_MIN..PERCENT_MAX) {
            "hairLight 必须在 $PERCENT_MIN..$PERCENT_MAX，实际 $hairLight"
        }
        require(eyeHue in HUE_MIN..HUE_MAX) { "eyeHue 必须在 $HUE_MIN..$HUE_MAX，实际 $eyeHue" }
        require(bustPotential in PERCENT_MIN..PERCENT_MAX) {
            "bustPotential 必须在 $PERCENT_MIN..$PERCENT_MAX，实际 $bustPotential"
        }
        RaceParts.requireWhitelist(raceParts)
        require(SensitivityMask.isKnown(sensitivityMask)) {
            "sensitivityMask 含未定义位：$sensitivityMask；合法位=${SensitivityMask.KNOWN_MASK}"
        }
    }

    companion object {
        /** 色相下界（含）。 */
        const val HUE_MIN: Int = 0

        /** 色相上界（含）。 */
        const val HUE_MAX: Int = 359

        /** 百分位性状下界（含）。 */
        const val PERCENT_MIN: Int = 0

        /** 百分位性状上界（含）。 */
        const val PERCENT_MAX: Int = 100
    }
}
