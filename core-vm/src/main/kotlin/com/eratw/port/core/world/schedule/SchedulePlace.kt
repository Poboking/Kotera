package com.eratw.port.core.world.schedule

/**
 * 日程地点表条目（G1 schedule）。
 *
 * [id] 是地点的稳定短标识（如 home / school / town），由装配侧注入；
 * 本层不内置具体地点名（地点内容归语料与三语文案表，W2 只写机制）。
 */
data class SchedulePlace(val id: String) {
    init {
        require(id.isNotBlank()) { "地点 id 不能为空" }
    }
}
