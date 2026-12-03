package com.eratw.port.core.mech.host

import com.eratw.port.core.mech.Mechanic
import com.eratw.port.core.mech.MechanicContext
import com.eratw.port.core.mech.MechanicSaveSection
import com.eratw.port.core.mech.MechanicTier

/**
 * 波次测试用的假机制：计数每个相位、可指定某相位抛异常、可挂一段假侧车。
 *
 * 放独立文件是为了让「分发序」「隔离」「档位」三组用例共用同一形态，避免各写一份计数逻辑
 * 导致读数口径不一。
 */
class FakeMechanic(
    override val id: String,
    override val defaultTier: MechanicTier = MechanicTier.STANDARD,
    private val section: FakeSection? = null,
) : Mechanic {
    override val displayKey: String get() = "mech.$id.name"

    override val saveSection: MechanicSaveSection? get() = section

    var sessionStarts: Int = 0
        private set
    var dayTicks: Int = 0
        private set
    var turnTicks: Int = 0
        private set
    var charaEvents: Int = 0
        private set
    var lastDay: Int = -1
        private set
    var lastTurn: Long = -1L
        private set
    var lastCtx: MechanicContext? = null
        private set

    /** 让哪个相位抛异常：`start` / `day` / `turn` / `event`；null = 不抛。 */
    var failOn: String? = null

    /** 回调序取样：非 null 时每次回调用 `"<相位>:<id>"` 追加一条。 */
    var orderSink: MutableList<String>? = null

    fun totalCalls(): Int = sessionStarts + dayTicks + turnTicks + charaEvents

    override fun onSessionStart(ctx: MechanicContext) {
        note("start")
        sessionStarts++
        lastCtx = ctx
        if (failOn == "start") error("boom-start-$id")
    }

    override fun onDayTick(ctx: MechanicContext, day: Int) {
        note("day")
        dayTicks++
        lastCtx = ctx
        lastDay = day
        if (failOn == "day") error("boom-day-$id")
    }

    override fun onTurnTick(ctx: MechanicContext) {
        note("turn")
        turnTicks++
        lastCtx = ctx
        lastTurn = ctx.turn
        if (failOn == "turn") error("boom-turn-$id")
    }

    override fun onCharaEvent(ctx: MechanicContext, chara: Int, event: String) {
        note("event")
        charaEvents++
        lastCtx = ctx
        if (failOn == "event") error("boom-event-$id")
    }

    private fun note(phase: String) {
        orderSink?.add("$phase:$id")
    }
}

/** 假段：payload 就是它的态；可指定 encode / decode 抛异常。 */
class FakeSection(
    override val sectionId: String,
    override val version: Int = 1,
    var payload: ByteArray = ByteArray(0),
) : MechanicSaveSection {
    var decodeCalls: Int = 0
        private set
    var encodeCalls: Int = 0
        private set
    var throwOnEncode: Boolean = false
    var throwOnDecode: Boolean = false

    override fun encode(): ByteArray {
        encodeCalls++
        if (throwOnEncode) error("encode-boom-$sectionId")
        return payload.copyOf()
    }

    override fun decode(bytes: ByteArray) {
        decodeCalls++
        if (throwOnDecode) error("decode-boom-$sectionId")
        payload = bytes.copyOf()
    }
}

/** 计数的上下文工厂：把「关态是否构造 context」变成可断言的读数。 */
class CountingContextFactory(
    private val delegate: MechContextFactory = DefaultMechContextFactory(),
) : MechContextFactory {
    var created: Int = 0
        private set
    val createdIds: MutableList<String> = mutableListOf()

    override fun create(mechanic: Mechanic, tier: MechanicTier, clock: MechClock): MechanicContext {
        created++
        createdIds.add(mechanic.id)
        return delegate.create(mechanic, tier, clock)
    }
}
