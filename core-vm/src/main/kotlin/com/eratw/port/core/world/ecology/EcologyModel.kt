package com.eratw.port.core.world.ecology

/**
 * 生态事件选取上下文（G5 ecology，CONTRACT-HIMERA-W2.md §3）。
 *
 * 上下文只描述事实，不持有引擎引用：
 * - [place] 地点 id（如 `forest` / `town`）；
 * - [timeSlot] 时段 id（如 `morning` / `night`）；
 * - [present] 在场者 id 列表；
 * - [recentEvents] 最近发生的事件 id，**index 0 = 最近一次**（供过滤器做防重复）；
 * - [turn] 会话内回合计数，冷却时钟；读档后时钟回退时选取器按「新会话」处理冷却；
 * - [day] 游戏内天数，供需要按日过滤的事件使用。
 */
data class EcologyContext(
    val place: String = "",
    val timeSlot: String = "",
    val present: List<String> = emptyList(),
    val recentEvents: List<String> = emptyList(),
    val turn: Long = 0L,
    val day: Int = 0,
)

/** 事件过滤器：返回 true 表示该事件在当前上下文下允许进入候选池。 */
fun interface EcologyFilter {
    fun matches(context: EcologyContext): Boolean
}

/**
 * 生态事件定义。
 *
 * @param id 事件唯一 id（非空）。
 * @param weight 加权抽样权重，必须为非负有限数；0 权重永不被选中（也不参与总权重）。
 * @param cooldownTurns 选中后的冷却回合数；冷却期内 [EcologyPicker.pick] 不会再选它（0 = 无冷却）。
 * @param filter 上下文过滤器；缺省恒 true。过滤器抛异常时该事件按「不满足」跳过（fail-closed，不炸整池）。
 */
data class EventDef(
    val id: String,
    val weight: Double,
    val cooldownTurns: Int = 0,
    val filter: EcologyFilter = EcologyFilter { true },
) {
    init {
        require(id.isNotBlank()) { "事件 id 不能为空" }
        require(weight >= 0.0 && weight.isFinite()) { "事件权重必须为非负有限数：$id" }
        require(cooldownTurns >= 0) { "事件冷却回合数不得为负：$id" }
    }
}
