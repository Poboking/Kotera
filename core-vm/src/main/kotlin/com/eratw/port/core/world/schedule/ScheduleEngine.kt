package com.eratw.port.core.world.schedule

import com.eratw.port.core.mech.Mechanic
import com.eratw.port.core.mech.MechanicContext
import com.eratw.port.core.mech.MechanicTier

/**
 * 某一天的全乡日程表（G1 schedule）。
 *
 * 表体 = `assignments[charaIndex][slot.ordinal]` = 地点在 [ScheduleEngine.places] 中的下标；
 * 构造时一次性建好「地点 × 时段 → 在场角色」倒排索引，[presentAt] 因此是 O(1) 查表。
 *
 * 本对象不可变：换日由 [ScheduleEngine.buildDay] 重建，不就地改表。
 */
class DaySchedule internal constructor(
    val day: Int,
    val charaCount: Int,
    private val places: List<SchedulePlace>,
    private val assignments: Array<IntArray>,
) {
    /** 地点 × 时段倒排索引：key = placeIndex shl 8 or slot.ordinal（六时段，低 8 位足够）。 */
    private val presentIndex: Map<Long, List<CharaRef>> = buildIndex()

    private fun buildIndex(): Map<Long, List<CharaRef>> {
        val index = HashMap<Long, MutableList<CharaRef>>()
        for (chara in 0 until charaCount) {
            for (slot in ScheduleSlot.ALL) {
                val placeIndex = assignments[chara][slot.ordinal]
                val key = indexKey(placeIndex, slot.ordinal)
                index.getOrPut(key) { ArrayList() }.add(CharaRef(chara))
            }
        }
        return index.mapValues { (_, list) -> list.toList() }
    }

    /** 角色在指定时段被分配到的地点。 */
    fun placeOf(chara: CharaRef, slot: ScheduleSlot): SchedulePlace {
        require(chara.index in 0 until charaCount) {
            "角色下标越界：${chara.index}（共 $charaCount 人）"
        }
        return places[assignments[chara.index][slot.ordinal]]
    }

    /** 角色在指定时段的地点下标（引擎内部与定向测试用）。 */
    internal fun placeIndexOf(charaIndex: Int, slot: ScheduleSlot): Int =
        assignments[charaIndex][slot.ordinal]

    /**
     * 某地点在某时段的在场角色列表（O(1) 倒排查询）；无人在场返回空表。
     * 返回不可变列表，调用方不得修改。
     */
    fun presentAt(place: SchedulePlace, slot: ScheduleSlot): List<CharaRef> {
        val placeIndex = places.indexOf(place)
        require(placeIndex >= 0) { "地点不在日程表内：${place.id}" }
        return presentIndex[indexKey(placeIndex, slot.ordinal)] ?: emptyList()
    }

    /** 按地点 id 查询的重载；id 不在表内抛 IllegalArgumentException（fail-closed）。 */
    fun presentAt(placeId: String, slot: ScheduleSlot): List<CharaRef> =
        presentAt(SchedulePlace(placeId), slot)

    /**
     * 两人当日的撞见概率 = 同地点同时段数 / 六时段，取值 [0.0, 1.0]。
     *
     * 纯日程派生：两人在越多时段被分到同一地点，当日撞见机会越高；
     * 不引入随机（同一日程表两次调用结果一致）。a == b 时恒为 1.0。
     */
    fun encounterChance(a: CharaRef, b: CharaRef): Double {
        require(a.index in 0 until charaCount && b.index in 0 until charaCount) {
            "角色下标越界：a=${a.index} b=${b.index}（共 $charaCount 人）"
        }
        var overlap = 0
        for (slot in ScheduleSlot.ALL) {
            if (assignments[a.index][slot.ordinal] == assignments[b.index][slot.ordinal]) overlap++
        }
        return overlap.toDouble() / ScheduleSlot.ALL.size
    }

    /** 表体深比较（换日抖动判据用）。 */
    internal fun sameAssignments(other: DaySchedule): Boolean =
        charaCount == other.charaCount && assignments.contentDeepEquals(other.assignments)

    /** 复制表体并把指定格子改成新地点下标（换日兜底抖动用）。 */
    internal fun withAssignment(charaIndex: Int, slot: ScheduleSlot, newPlaceIndex: Int): DaySchedule {
        val copied = Array(charaCount) { assignments[it].copyOf() }
        copied[charaIndex][slot.ordinal] = newPlaceIndex
        return DaySchedule(day, charaCount, places, copied)
    }

    private fun indexKey(placeIndex: Int, slotOrdinal: Int): Long =
        placeIndex.toLong() shl SLOT_KEY_SHIFT or slotOrdinal.toLong()

    private companion object {
        /** 地点下标占高位，时段序（0..5）占低 8 位，合成倒排索引键。 */
        const val SLOT_KEY_SHIFT: Int = 8
    }
}

/**
 * 全乡日程引擎（G1 schedule，CONTRACT-HIMERA-W2.md §3）。
 *
 * 分配 = 种子派生哈希（[hashPlaceIndex]，**不使用 kotlin.random**）：
 * 同一 (seed, day, chara, slot) 永远落到同一地点，故同一天同一角色的地点稳定；
 * 换日时 day 进入哈希自然重排。[buildDay] 还保证相邻两日的表**不完全相同**
 * （哈希碰撞的理论兜底：若整表相同则强制抖动一格，见 [ensureDifferentDay]）。
 *
 * 纯 JVM：无 Android 依赖、无 kotlin.random、无静态可变全局；状态只挂实例
 * （[currentSchedule] 与上一日表）。本机制无持久态：日程可由 seed + day 重建，
 * 故不提供 MechanicSaveSection。
 */
class ScheduleEngine(
    val places: List<SchedulePlace>,
    private val seed: Long = DEFAULT_SEED,
) : Mechanic {

    init {
        require(places.isNotEmpty()) { "地点表不能为空" }
        require(places.size >= 2) { "地点表至少 2 个地点：换日抖动需要可切换的第二地点" }
        require(places.map { it.id }.distinct().size == places.size) { "地点 id 不能重复" }
    }

    override val id: String = "world.schedule"
    override val displayKey: String = "world.schedule.display"
    override val defaultTier: MechanicTier = MechanicTier.STANDARD

    /** 最近一次 [buildDay] 产出的日程；尚未构建为 null。 */
    var currentSchedule: DaySchedule? = null
        private set

    private var lastBuiltDay: Int? = null
    private var lastSchedule: DaySchedule? = null

    /**
     * 构建某日全乡日程表（O(charaCount × 6)，判据①）。
     *
     * 同一天重复调用（同 day、同 charaCount）返回逐值相同的表（判据②）；
     * 换日（day 变化）时若与上一构建日整表相同，强制抖动保证不完全一致（判据③）。
     */
    fun buildDay(day: Int, charaCount: Int): DaySchedule {
        require(day >= 0) { "天数不能为负：$day" }
        require(charaCount >= 0) { "角色数不能为负：$charaCount" }
        val raw = Array(charaCount) { chara ->
            IntArray(ScheduleSlot.ALL.size) { slot ->
                hashPlaceIndex(day, chara, slot)
            }
        }
        var schedule = DaySchedule(day, charaCount, places, raw)
        val prev = lastSchedule
        if (prev != null && lastBuiltDay != null && lastBuiltDay != day) {
            schedule = ensureDifferentDay(schedule, prev, day, charaCount)
        }
        lastBuiltDay = day
        lastSchedule = schedule
        currentSchedule = schedule
        return schedule
    }

    /**
     * 换日抖动兜底：候选表与上一日完全相同（全部角色 × 六时段格全同）时，
     * 把 (day 派生角色, 朝时段) 一格切到相邻地点，保证两日表至少一格不同。
     * 地点表 ≥2 个（init 已保证），故切换后必不同。charaCount = 0 时无格可改，原样返回。
     */
    internal fun ensureDifferentDay(
        candidate: DaySchedule,
        previous: DaySchedule,
        day: Int,
        charaCount: Int,
    ): DaySchedule {
        if (!candidate.sameAssignments(previous) || charaCount == 0) return candidate
        val charaIndex = ((day % charaCount) + charaCount) % charaCount
        val slot = ScheduleSlot.MORNING
        val current = candidate.placeIndexOf(charaIndex, slot)
        val next = (current + 1) % places.size
        return candidate.withAssignment(charaIndex, slot, next)
    }

    /** 种子派生地点下标：SplitMix64 风格混合，纯函数、无随机状态、不消耗游戏 RNG。 */
    private fun hashPlaceIndex(day: Int, chara: Int, slotOrdinal: Int): Int {
        var h = seed
        h = mix64(h xor day.toLong() * HASH_DAY_SALT)
        h = mix64(h xor chara.toLong() * HASH_CHARA_SALT)
        h = mix64(h xor slotOrdinal.toLong() * HASH_SLOT_SALT)
        val unsigned = h and Long.MAX_VALUE
        return (unsigned % places.size.toLong()).toInt()
    }

    private fun mix64(x: Long): Long {
        var z = x
        z = z xor (z ushr MIX_SHIFT_A) * MIX_MUL_A
        z = z xor (z ushr MIX_SHIFT_B) * MIX_MUL_B
        z = z xor (z ushr MIX_SHIFT_C)
        return z
    }

    /** 当前日程中某地点某时段的在场角色（未构建日抛 IllegalStateException）。 */
    fun presentAt(place: SchedulePlace, slot: ScheduleSlot): List<CharaRef> =
        currentSchedule?.presentAt(place, slot)
            ?: error("尚未 buildDay，无法查询在场表")

    /** 当前日程中两人的撞见概率（未构建日抛 IllegalStateException）。 */
    fun encounterChance(a: CharaRef, b: CharaRef): Double =
        currentSchedule?.encounterChance(a, b)
            ?: error("尚未 buildDay，无法计算撞见概率")

    /**
     * Mechanic 节拍：G1 日程由装配侧在日边界显式调 [buildDay]（需要角色数，
     * 而 SPI 上下文不携带角色表），故本方法默认 no-op；W2.5 装配时接线。
     */
    override fun onDayTick(ctx: MechanicContext, day: Int) {
        // 显式不实现：角色数由装配侧注入，W2.5 调 buildDay(day, charaCount)。
    }

    companion object {
        /** 缺省种子：固定常量，保证同版本同 seed 跨设备逐值一致。 */
        const val DEFAULT_SEED: Long = 20261202L

        /** SplitMix64 风格混合的日/角色/时段盐值（纯常量，不参与存档语义）。 */
        private val HASH_DAY_SALT: Long = 0x9E3779B97F4A7C15uL.toLong()
        private val HASH_CHARA_SALT: Long = 0xC2B2AE3D27D4EB4FuL.toLong()
        private val HASH_SLOT_SALT: Long = 0x165667B19E3779F9uL.toLong()

        /** mix64 的两级乘数与三段移位量。 */
        private val MIX_MUL_A: Long = 0xBF58476D1CE4E5B9uL.toLong()
        private val MIX_MUL_B: Long = 0x94D049BB133111EBuL.toLong()
        private const val MIX_SHIFT_A: Int = 30
        private const val MIX_SHIFT_B: Int = 27
        private const val MIX_SHIFT_C: Int = 31
    }
}
