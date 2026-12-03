package com.eratw.port.core.lineage.genetics

/**
 * 双亲摘要（L2.1 genetics）：合成 [AppearanceDescriptor] 所需的最小亲本性状集。
 *
 * 纯 JVM 值对象，不含渲染与 Android 依赖；字段口径与 [AppearanceDescriptor] 一一对应，
 * 由装配层（后续波次的族谱 / 角色池）从角色数据投影而来。本 lane 不定义身份字段
 * （id / 姓名归 L0.1 lineage-core），也不读存档。
 *
 * @param hairHue 发色色相 0..359（度，环绕）
 * @param hairSat 发色饱和度 0..100
 * @param hairLight 发色明度 0..100
 * @param eyeHue 瞳色色相 0..359（度，环绕）
 * @param bustPotential 胸围潜力 0..100
 * @param raceParts 种族部件集合，必须全部在 [RaceParts.WHITELIST]
 * @param sensitivityMask 敏感度位掩码，只能含 [SensitivityMask.KNOWN_MASK] 内的位
 */
data class ParentSummary(
    val hairHue: Int,
    val hairSat: Int,
    val hairLight: Int,
    val eyeHue: Int,
    val bustPotential: Int,
    val raceParts: Set<Part>,
    val sensitivityMask: Int,
) {
    init {
        require(hairHue in AppearanceDescriptor.HUE_MIN..AppearanceDescriptor.HUE_MAX) {
            "hairHue 必须在 ${AppearanceDescriptor.HUE_MIN}..${AppearanceDescriptor.HUE_MAX}，实际 $hairHue"
        }
        require(hairSat in AppearanceDescriptor.PERCENT_MIN..AppearanceDescriptor.PERCENT_MAX) {
            "hairSat 必须在 ${AppearanceDescriptor.PERCENT_MIN}..${AppearanceDescriptor.PERCENT_MAX}，实际 $hairSat"
        }
        require(hairLight in AppearanceDescriptor.PERCENT_MIN..AppearanceDescriptor.PERCENT_MAX) {
            "hairLight 必须在 ${AppearanceDescriptor.PERCENT_MIN}..${AppearanceDescriptor.PERCENT_MAX}，实际 $hairLight"
        }
        require(eyeHue in AppearanceDescriptor.HUE_MIN..AppearanceDescriptor.HUE_MAX) {
            "eyeHue 必须在 ${AppearanceDescriptor.HUE_MIN}..${AppearanceDescriptor.HUE_MAX}，实际 $eyeHue"
        }
        require(bustPotential in AppearanceDescriptor.PERCENT_MIN..AppearanceDescriptor.PERCENT_MAX) {
            "bustPotential 必须在 ${AppearanceDescriptor.PERCENT_MIN}.." +
                "${AppearanceDescriptor.PERCENT_MAX}，实际 $bustPotential"
        }
        RaceParts.requireWhitelist(raceParts)
        require(SensitivityMask.isKnown(sensitivityMask)) {
            "sensitivityMask 含未定义位：$sensitivityMask；合法位=${SensitivityMask.KNOWN_MASK}"
        }
    }
}
