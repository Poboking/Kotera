package com.eratw.port.core.mech.stage

import com.eratw.port.core.mech.MechanicContext
import com.eratw.port.core.mech.MechanicRng

/** 测试角色下标（运行期角色下标，与 SPI 同一整数域）。 */
internal const val TEST_CHARA_A: Int = 1
internal const val TEST_CHARA_B: Int = 2
internal const val TEST_CHARA_C: Int = 3

/** 测试独占伙伴下标。 */
internal const val TEST_PARTNER_7: Int = 7
internal const val TEST_PARTNER_8: Int = 8

/** 喂满双轴与事件计数的测试用量（对齐缺省上限 1000 / 最高阶事件阈值 15）。 */
internal const val TEST_AXIS_FULL: Int = 1000
internal const val TEST_EVENT_FULL: Int = 15

/** 升阶循环的日步进（大于缺省冷却 3 日，保证冷却不挡路）。 */
internal const val TEST_DAY_STEP: Int = 4
internal const val TEST_START_DAY: Int = 1
internal const val TEST_FAR_DAY: Int = 100

/** 重复次数常量（测试字面量统一走常量，避免 MagicNumber 增量闸）。 */
internal const val TEST_REPEAT_THREE: Int = 3

/** 截断存档字节长度（不足一个 int 头，decode 必须 fail-closed）。 */
internal const val TEST_TRUNCATED_LEN: Int = 3

/**
 * 测试用 [MechanicContext]：记录 emit 事件，整数键值存内存 map；stage 机制不消耗 RNG，
 * 但接口要求提供确定性流，这里给恒 0 实现。
 */
internal class FakeStageContext(
    override var day: Int = 0,
    override var turn: Long = 0L,
) : MechanicContext {
    override val rng: MechanicRng = object : MechanicRng {
        override fun nextInt(bound: Int): Int = 0
        override fun nextDouble(): Double = 0.0
    }

    val emitted: MutableList<Triple<String, Int, Int>> = mutableListOf()
    private val ints: MutableMap<String, Int> = HashMap()

    override fun readInt(chara: Int, key: String): Int = ints["$chara:$key"] ?: 0

    override fun writeInt(chara: Int, key: String, value: Int) {
        ints["$chara:$key"] = value
    }

    override fun emit(eventId: String, chara: Int, arg: Int) {
        emitted.add(Triple(eventId, chara, arg))
    }
}

/** 把双轴与事件计数喂到缺省阈值之上（事件计数 15 覆盖最高阶 BONDED 的 15 次门槛）。 */
internal fun feedAxes(mech: StageMechanic, chara: Int) {
    mech.store.addAxis(chara, StageAxis.AFFECTION, TEST_AXIS_FULL, mech.config.maxAxis)
    mech.store.addAxis(chara, StageAxis.INTIMACY, TEST_AXIS_FULL, mech.config.maxAxis)
    repeat(TEST_EVENT_FULL) { mech.store.recordEvent(chara, TEST_START_DAY) }
}

/**
 * 从 STRANGER 逐级升到 [target]（每步日步进 [TEST_DAY_STEP] 越过冷却）。
 * 任一步被拒即抛错（测试前置构造失败，不允许静默带着失败继续）。
 * @return 最后一次升阶循环使用的游戏日
 */
internal fun feedTo(
    mech: StageMechanic,
    chara: Int,
    target: RelationStage,
    partner: Int = NO_PARTNER,
): Int {
    feedAxes(mech, chara)
    var day = TEST_START_DAY
    while (mech.stage(chara).ordinal < target.ordinal) {
        val result = mech.advance(chara, "feed", day = day, partner = partner)
        check(result.ok) { "feed advance failed at day $day: $result" }
        day += TEST_DAY_STEP
    }
    return day
}
