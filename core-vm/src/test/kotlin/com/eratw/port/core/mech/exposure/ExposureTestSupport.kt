package com.eratw.port.core.mech.exposure

import com.eratw.port.core.mech.MechanicContext
import com.eratw.port.core.mech.MechanicRng

/**
 * M5 exposure 测试共享夹具：固定噪声 RNG、记录事件的 MechanicContext、机制工厂与常量。
 * 拆成独立文件以控制每个测试类的函数数（detekt TooManyFunctions 增量闸）。
 */

internal class FixedRng(private val value: Double = ZERO) : MechanicRng {
    override fun nextInt(bound: Int): Int = ZERO_INT
    override fun nextDouble(): Double = value
}

internal class RecordingContext(
    override val day: Int = DAY,
    override var turn: Long = TURN_ZERO,
    override val rng: MechanicRng = FixedRng(),
) : MechanicContext {
    val emits: MutableList<Emission> = mutableListOf()
    val ints: MutableMap<String, Int> = mutableMapOf()

    data class Emission(val eventId: String, val chara: Int, val arg: Int)

    override fun readInt(chara: Int, key: String): Int = ints[key] ?: ZERO_INT

    override fun writeInt(chara: Int, key: String, value: Int) {
        ints[key] = value
    }

    override fun emit(eventId: String, chara: Int, arg: Int) {
        emits.add(Emission(eventId, chara, arg))
    }
}

/** 测试用角色取值器：自控制与潜行各为一个非负标量，合并成单参以控制夹具参数数。 */
internal data class ActorStats(
    val selfControl: Double = ZERO,
    val stealth: Double = ZERO,
)

internal fun newMechanic(
    awake: (Int) -> Boolean = { true },
    config: ExposureConfig = ExposureConfig(),
    statsOf: (Int) -> ActorStats = { ActorStats() },
    rng: MechanicRng? = null,
    ctx: RecordingContext? = null,
): ExposureMechanic {
    val m = ExposureMechanic(
        config = config,
        awake = awake,
        selfControlOf = { statsOf(it).selfControl },
        stealthOf = { statsOf(it).stealth },
        rngOverride = rng,
    )
    if (ctx != null) m.onSessionStart(ctx)
    return m
}

internal const val ZERO = 0.0
internal const val ZERO_INT = 0
internal const val ONE = 1.0
internal const val ONE_INT = 1
internal const val TWO_INT = 2
internal const val DAY = 1
internal const val TURN_ZERO = 0L

internal const val ACTOR = 1
internal const val WITNESS_A = 2
internal const val WITNESS_B = 3
internal const val WITNESS_C = 4
internal const val WITNESS_D = 5
internal const val WITNESS_E = 6

internal const val PLACE = "room"
internal const val PLACE_HIGH = "private-room"
internal const val BLANK_PLACE = "  "
internal const val SCORE_HIGH = 80
internal const val SCORE_FULL = 100
internal const val SCORE_OVER_MAX = 101

internal const val CATCH_THRESHOLD = 100.0
internal const val CATCH_THRESHOLD_HIGH = 100_000.0
internal const val CATCH_BEFORE = 130.0
internal const val CATCH_RETAINED = 65.0
internal const val SECOND_CATCH_RETAINED = 845.0

internal const val TICK_ID = 1L
internal const val TICK_ID_2 = 2L
internal const val TICK_ID_3 = 3L
internal const val INTENSITY = 1.0
internal const val HALF_INTENSITY = 0.5
internal const val NEGATIVE_INTENSITY = -1.0

internal const val FIRST_TICK_FLOOR = 5.0
internal const val SECOND_TICK_GROWTH = 105.0
internal const val SELF_CONTROL_TICK2 = 55.0
internal const val HALF_INTENSITY_TICK2 = 55.0
internal const val SECOND_TICK_GROWTH_DEFAULT = 10.0
internal const val STEALTH_HIGH = 100.0
internal const val RETAIN_OVER_ONE = 1.5

internal const val TURN_SEVEN = 7L
internal const val TURN_EIGHT = 8L
