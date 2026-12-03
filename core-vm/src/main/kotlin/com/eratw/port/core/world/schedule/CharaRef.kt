package com.eratw.port.core.world.schedule

/**
 * 日程层自用的角色引用（CONTRACT-HIMERA-W2.md §3 G1：CharaRef 本层自定）。
 *
 * 只承载运行期角色下标：W2 不发明跨存档身份（跨存档稳定引用归 W3 EntityId / 虚拟 NO，
 * 见 MechanicSpi.kt 中 MechanicContext 的 KDoc）。日程表是种子派生的可重建态，
 * 不持久化 CharaRef，因此这里不挂名字或存档 id。
 */
data class CharaRef(val index: Int) {
    init {
        require(index >= 0) { "角色下标不能为负：$index" }
    }
}
