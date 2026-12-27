package com.kotera.port.render.api

import com.kotera.port.render.frame.FragmentKind

/**
 * 片段语义角色的闭集。
 *
 * wire 名与 :render 侧既有 FragmentCategory 采用的六个标记逐一对应，
 * 屏声明、诊断面与设置页共用这一份拼写，避免同一角色出现两种叫法。
 */
enum class FragmentRole(val wireName: String) {
    STATUS("status"),
    PANEL("panel"),
    HEADER("header"),
    STEPPER("stepper"),
    BUTTONS("buttons"),
    TEXT("text"),
    ;

    /** 该角色是否承认对应提取器产出的片段类型。 */
    fun matches(kind: FragmentKind): Boolean = expectedKind == kind

    /** 该角色对应的提取器片段类型，用于诊断与声明期可读性校验。 */
    val expectedKind: FragmentKind
        get() = when (this) {
            STATUS -> FragmentKind.STATUS_BAR
            PANEL -> FragmentKind.PANEL
            HEADER -> FragmentKind.HEADER
            STEPPER -> FragmentKind.STEPPER
            BUTTONS -> FragmentKind.BUTTON_GROUP
            TEXT -> FragmentKind.TEXT_BLOCK
        }

    companion object {
        /** 按 wire 名解析；未知返回 null，由调用方 fail-closed。 */
        fun fromWire(value: String): FragmentRole? = entries.firstOrNull { it.wireName == value }

        /** 把提取器的片段类型收敛回唯一角色；无对应角色返回 null。 */
        fun of(kind: FragmentKind): FragmentRole? = entries.firstOrNull { it.expectedKind == kind }
    }
}
