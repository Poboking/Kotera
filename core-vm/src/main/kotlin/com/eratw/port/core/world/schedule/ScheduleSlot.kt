package com.eratw.port.core.world.schedule

/**
 * 一日六时段（CONTRACT-HIMERA-W2.md §3 G1 schedule）。
 *
 * 顺序即日程表列序：朝 → 午 → 夕 → 夜 → 深夜 → 凌晨。
 * 用枚举自带的 [Enum.ordinal]（0..5，按声明序）作哈希派生与表体列位用的稳定序号；
 * 新增时段只能追加在末尾，不得重排既有枚举顺序（旧种子派生表的列位与存档语义依赖它）。
 *
 * [displayKey] 只是三语文案表键（W2 不写玩家可见文案，AGENTS §6）。
 */
enum class ScheduleSlot(val displayKey: String) {
    /** 朝（早晨）。 */
    MORNING("world.schedule.slot.morning"),

    /** 午（正午）。 */
    NOON("world.schedule.slot.noon"),

    /** 夕（傍晚）。 */
    EVENING("world.schedule.slot.evening"),

    /** 夜（入夜）。 */
    NIGHT("world.schedule.slot.night"),

    /** 深夜。 */
    LATE_NIGHT("world.schedule.slot.late_night"),

    /** 凌晨（次日破晓前，作为日程日的最后一列）。 */
    DAWN("world.schedule.slot.dawn"),
    ;

    companion object {
        /** 六时段固定表；日程引擎按此遍历，契约钉死六时段，不允许外部增删。 */
        val ALL: List<ScheduleSlot> = entries
    }
}
