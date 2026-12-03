package com.eratw.port.core.mech.cycle

/**
 * 单个角色的周期 / 妊娠运行期状态（M2 cycle）。
 *
 * 全部状态挂在机制实例上（SPI 纪律：禁静态可变全局）；持久化由 [CycleSaveSection] 负责，
 * 运行期不另走 `MechanicContext.readInt/writeInt`，避免一份状态两个数据源。
 *
 * 用无参构造 + 可变属性而非长构造参数列表：存档解码逐字段赋值，新增字段不触发参数阈值。
 *
 * @property cycleAnchorDay 周期第 1 天对应的全局游戏日；[UNSET_DAY] 表示尚未惰性初始化。
 * @property pregnancyDay 妊娠日（tick 计数）：[NOT_PREGNANT] = 未妊娠；`>= 0` 为受孕后经过的天数（受孕当日 = 0）。
 * @property conceptionDay 受孕当日的全局游戏日，作为 `isDue(chara, day)` 按日历到日判定的锚点。
 * @property adult 成年前置标记，缺省 false（未成年，fail-closed）；只有 `setAdult(chara, true)` 后才放行受孕。
 * @property conceptionCount 受孕成功次数（成年前置之前恒为 0）。
 * @property lastTickGameDay 最近一次已推进妊娠的全局游戏日，用于同一日重复 tick 幂等。
 * @property emittedMilestones 已抛过的里程碑妊娠日，跨 tick / 读档去重，保证每个里程碑只抛一次。
 */
class CycleCharaState {
    var cycleAnchorDay: Int = UNSET_DAY
    var pregnancyDay: Int = NOT_PREGNANT
    var conceptionDay: Int = UNSET_DAY
    var adult: Boolean = false
    var conceptionCount: Int = ZERO_COUNT
    var lastTickGameDay: Int = UNSET_DAY
    var emittedMilestones: MutableSet<Int> = mutableSetOf()

    /** 是否处于妊娠中（[pregnancyDay] >= 0）。 */
    val isPregnant: Boolean get() = pregnancyDay >= PREGNANCY_START_DAY

    companion object {
        const val UNSET_DAY = -1
        const val NOT_PREGNANT = -1
        const val PREGNANCY_START_DAY = 0
        private const val ZERO_COUNT = 0
    }
}

/**
 * 机制私有的角色状态表（运行期唯一数据源）。
 *
 * 用 LinkedHashMap 保证编码顺序稳定；[replaceAll] 供存档解码在本地构建完成后原子替换。
 */
class CycleState {
    private val charas: LinkedHashMap<Int, CycleCharaState> = LinkedHashMap()

    /** 取角色状态，不存在则以缺省（未成年、未妊娠）创建。 */
    fun get(chara: Int): CycleCharaState = charas.getOrPut(chara) { CycleCharaState() }

    /** 取角色状态并确保周期锚点已初始化（首次查询惰性锚到 [day]）。 */
    fun anchor(chara: Int, day: Int): CycleCharaState {
        val entry = get(chara)
        if (entry.cycleAnchorDay == CycleCharaState.UNSET_DAY) {
            entry.cycleAnchorDay = day
        }
        return entry
    }

    /** 取角色状态，未触碰过返回 null（查询类 API 不隐式建状态）。 */
    fun find(chara: Int): CycleCharaState? = charas[chara]

    fun entries(): Set<Map.Entry<Int, CycleCharaState>> = charas.entries

    fun charaIds(): Set<Int> = charas.keys.toSet()

    /** 存档解码：用重建好的表整体替换，避免半解码状态污染运行期。 */
    fun replaceAll(rebuilt: Map<Int, CycleCharaState>) {
        charas.clear()
        charas.putAll(rebuilt)
    }
}
