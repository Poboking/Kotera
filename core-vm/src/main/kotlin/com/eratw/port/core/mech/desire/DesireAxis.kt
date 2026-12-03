package com.eratw.port.core.mech.desire

/**
 * 欲望四轴（CONTRACT-HIMERA-W2.md §3-M1，lane M1 desire）。
 *
 * 四轴内部取值统一为 0..1000 的整数；[wireName] 是持久化与取证账本使用的稳定短名，
 * 不随枚举常量名的重构漂移。
 */
enum class DesireAxis {
    /** 欲情：趋近亲密接触的强度。 */
    DESIRE,

    /** 不满：对现状或对方的积压怨气。 */
    FRUSTRATION,

    /** 依存：对角色的情感依赖程度。 */
    DEPENDENCE,

    /** 羞耻：相关行为带来的羞怯与顾忌。 */
    SHAME,
    ;

    /** 持久化与取证账本使用的稳定短名。 */
    val wireName: String
        get() = when (this) {
            DESIRE -> WIRE_DESIRE
            FRUSTRATION -> WIRE_FRUSTRATION
            DEPENDENCE -> WIRE_DEPENDENCE
            SHAME -> WIRE_SHAME
        }

    companion object {
        const val WIRE_DESIRE = "desire"
        const val WIRE_FRUSTRATION = "frustration"
        const val WIRE_DEPENDENCE = "dependence"
        const val WIRE_SHAME = "shame"

        /** 按稳定短名反查轴；未知名字返回 null（decode 侧据此 fail-closed）。 */
        fun fromWire(name: String): DesireAxis? =
            entries.firstOrNull { it.wireName == name }
    }
}
