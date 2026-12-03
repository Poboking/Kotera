package com.eratw.port.core.mech.desire

import com.eratw.port.core.mech.MechanicContext
import com.eratw.port.core.mech.MechanicRng
import com.eratw.port.core.mech.MechanicTier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * M1 desire 判据闸（CONTRACT-HIMERA-W2.md §3-M1）。
 *
 * 逐条对应：
 * ① [边界钳制_0与1000双向越界]
 * ② [日衰减_逐日表_独立系数_向下取整] / [日衰减_四轴系数各自独立] / [onDayTick_遍历已知角色]
 * ③ [来源账_只留最近16条_顺序与序号] / [来源账_按角色隔离]
 * ④ [同输入两实例逐值同]
 * ⑤ [NONE档_读写no-op_零回调_零持久段]
 * 另钉档位缩放、交叉峰值边沿触发、配置 fail-closed。
 */
class DesireMechanicTest {

    /** 记录 emit 与 readInt/writeInt 的测试上下文；desire 不使用 rng，但 SPI 要求提供。 */
    private class RecordingContext(
        override val day: Int = DAY_ZERO,
        override val turn: Long = TURN_ZERO,
    ) : MechanicContext {
        val emits = mutableListOf<Emission>()
        val intCalls = mutableListOf<IntCall>()
        override val rng: MechanicRng = object : MechanicRng {
            override fun nextInt(bound: Int): Int = RNG_ZERO
            override fun nextDouble(): Double = ZERO_RATE
        }

        override fun readInt(chara: Int, key: String): Int {
            intCalls.add(IntCall(chara, key, WRITE_FALSE, 0))
            return INT_ZERO
        }

        override fun writeInt(chara: Int, key: String, value: Int) {
            intCalls.add(IntCall(chara, key, WRITE_TRUE, value))
        }

        override fun emit(eventId: String, chara: Int, arg: Int) {
            emits.add(Emission(eventId, chara, arg))
        }

        data class Emission(val eventId: String, val chara: Int, val arg: Int)
        data class IntCall(val chara: Int, val key: String, val isWrite: Boolean, val value: Int)
    }

    private fun mechanic(
        tier: MechanicTier = MechanicTier.STANDARD,
        config: DesireConfig = DesireConfig.DEFAULT,
        ctx: RecordingContext? = null,
    ): DesireMechanic {
        val m = DesireMechanic(tier, config)
        if (ctx != null) m.onSessionStart(ctx)
        return m
    }

    // ---- 判据① 边界钳制 -------------------------------------------------

    @Test
    fun `判据① 边界钳制 0与1000 双向越界`() {
        val up = mechanic()
        up.add(CHARA_A, DesireAxis.DESIRE, AXIS_MAX + OVER_DELTA, SRC)
        assertEquals(AXIS_MAX, up.value(CHARA_A, DesireAxis.DESIRE))
        up.add(CHARA_A, DesireAxis.DESIRE, ONE, SRC)
        assertEquals(AXIS_MAX, up.value(CHARA_A, DesireAxis.DESIRE), "已在上限，正增量不得溢出")

        val down = mechanic()
        down.add(CHARA_A, DesireAxis.SHAME, -AXIS_MAX - OVER_DELTA, SRC)
        assertEquals(AXIS_MIN, down.value(CHARA_A, DesireAxis.SHAME))
        down.add(CHARA_A, DesireAxis.SHAME, -ONE, SRC)
        assertEquals(AXIS_MIN, down.value(CHARA_A, DesireAxis.SHAME), "已在下限，负增量不得下溢")

        down.add(CHARA_A, DesireAxis.DESIRE, MID_VALUE, SRC)
        down.add(CHARA_A, DesireAxis.DESIRE, -AXIS_MAX, SRC)
        assertEquals(AXIS_MIN, down.value(CHARA_A, DesireAxis.DESIRE), "中途大幅负增量也钳到 0")
    }

    // ---- 判据② 日衰减 ----------------------------------------------------

    @Test
    fun `判据② 日衰减 逐日表 独立系数 向下取整`() {
        val config = DesireConfig(
            desireDecayRate = HALF_RATE,
            frustrationDecayRate = ZERO_RATE,
            dependenceDecayRate = ZERO_RATE,
            shameDecayRate = ZERO_RATE,
        )
        val m = mechanic(config = config)
        m.add(CHARA_A, DesireAxis.DESIRE, AXIS_MAX, SRC)

        val table = ArrayList<Int>()
        table.add(m.value(CHARA_A, DesireAxis.DESIRE))
        repeat(DECAY_DAYS) {
            m.applyDailyDecay(CHARA_A)
            table.add(m.value(CHARA_A, DesireAxis.DESIRE))
        }
        assertEquals(EXPECTED_DESIRE_TABLE, table)

        // 其余三轴系数为 0：衰减后保持满值
        m.add(CHARA_A, DesireAxis.FRUSTRATION, AXIS_MAX, SRC)
        m.add(CHARA_A, DesireAxis.DEPENDENCE, AXIS_MAX, SRC)
        m.add(CHARA_A, DesireAxis.SHAME, AXIS_MAX, SRC)
        m.applyDailyDecay(CHARA_A)
        assertEquals(AXIS_MAX, m.value(CHARA_A, DesireAxis.FRUSTRATION))
        assertEquals(AXIS_MAX, m.value(CHARA_A, DesireAxis.DEPENDENCE))
        assertEquals(AXIS_MAX, m.value(CHARA_A, DesireAxis.SHAME))
    }

    @Test
    fun `判据②补充 四轴系数各自独立 不互相牵连`() {
        val config = DesireConfig(
            desireDecayRate = HALF_RATE,
            frustrationDecayRate = QUARTER_RATE,
            dependenceDecayRate = ZERO_RATE,
            shameDecayRate = ZERO_RATE,
        )
        val m = mechanic(config = config)
        m.add(CHARA_A, DesireAxis.DESIRE, AXIS_MAX, SRC)
        m.add(CHARA_A, DesireAxis.FRUSTRATION, AXIS_MAX, SRC)
        m.add(CHARA_A, DesireAxis.DEPENDENCE, AXIS_MAX, SRC)
        m.add(CHARA_A, DesireAxis.SHAME, AXIS_MAX, SRC)

        m.applyDailyDecay(CHARA_A)

        assertEquals(HALF_DECAY_RESULT, m.value(CHARA_A, DesireAxis.DESIRE))
        // rate=0.25 ⇒ 保留系数 0.75：1000 * 0.75 = 750
        assertEquals(QUARTER_RATE_RESULT, m.value(CHARA_A, DesireAxis.FRUSTRATION))
        assertEquals(AXIS_MAX, m.value(CHARA_A, DesireAxis.DEPENDENCE))
        assertEquals(AXIS_MAX, m.value(CHARA_A, DesireAxis.SHAME))
    }

    @Test
    fun `判据②补充 onDayTick 遍历已知角色执行衰减 且不产生峰值事件`() {
        val ctx = RecordingContext()
        val config = DesireConfig(desireDecayRate = HALF_RATE)
        val m = mechanic(config = config, ctx = ctx)
        m.add(CHARA_A, DesireAxis.DESIRE, AXIS_MAX, SRC)
        m.add(CHARA_B, DesireAxis.DESIRE, AXIS_MAX, SRC)

        m.onDayTick(ctx, DAY)

        assertEquals(HALF_DECAY_RESULT, m.value(CHARA_A, DesireAxis.DESIRE))
        assertEquals(HALF_DECAY_RESULT, m.value(CHARA_B, DesireAxis.DESIRE))
        assertTrue(ctx.emits.isEmpty(), "纯衰减只减不增，不应抛峰值事件")
    }

    // ---- 判据③ 来源账 ----------------------------------------------------

    @Test
    fun `判据③ 来源账 只留最近16条 顺序与序号`() {
        val m = mechanic()
        repeat(LEDGER_CAPACITY + EXTRA_CALLS) { i ->
            m.add(CHARA_A, DesireAxis.DESIRE, ONE, "src-$i")
        }

        val ledger = m.ledger(CHARA_A)
        assertEquals(LEDGER_CAPACITY, ledger.size)
        val firstKept = EXTRA_CALLS
        ledger.forEachIndexed { idx, entry ->
            assertEquals("src-${firstKept + idx}", entry.source)
            assertEquals((firstKept + idx).toLong(), entry.seq)
            assertEquals(ONE, entry.appliedDelta)
            assertEquals(DesireAxis.DESIRE, entry.axis)
        }
    }

    @Test
    fun `判据③补充 来源账按角色隔离`() {
        val m = mechanic()
        m.add(CHARA_A, DesireAxis.DESIRE, ONE, "a1")
        m.add(CHARA_B, DesireAxis.DESIRE, ONE, "b1")

        assertEquals(ONE, m.ledger(CHARA_A).size)
        assertEquals(ONE, m.ledger(CHARA_B).size)
        assertEquals("a1", m.ledger(CHARA_A).single().source)
        assertEquals("b1", m.ledger(CHARA_B).single().source)
    }

    // ---- 判据④ 确定性 ----------------------------------------------------

    @Test
    fun `判据④ 同输入两实例逐值同`() {
        val config = DesireConfig(
            desireDecayRate = HALF_RATE,
            frustrationDecayRate = QUARTER_RATE,
        )
        val a = mechanic(tier = MechanicTier.INTENSE, config = config)
        val b = mechanic(tier = MechanicTier.INTENSE, config = config)

        val script: (DesireMechanic) -> Unit = { m ->
            m.add(CHARA_A, DesireAxis.DESIRE, THREE_HUNDRED, "e1")
            m.add(CHARA_A, DesireAxis.FRUSTRATION, TWO_HUNDRED, "e2")
            m.add(CHARA_A, DesireAxis.DEPENDENCE, NEG_FIFTY, "e3")
            m.add(CHARA_B, DesireAxis.SHAME, FOUR_HUNDRED, "e4")
            m.applyDailyDecay(CHARA_A)
            m.applyDailyDecay(CHARA_B)
            m.add(CHARA_A, DesireAxis.DESIRE, NINE_HUNDRED, "e5")
            m.applyDailyDecay(CHARA_A)
        }
        script(a)
        script(b)

        for (chara in listOf(CHARA_A, CHARA_B)) {
            for (axis in DesireAxis.entries) {
                assertEquals(
                    a.value(chara, axis),
                    b.value(chara, axis),
                    "chara=$chara axis=$axis 两实例必须逐值同",
                )
            }
            assertEquals(a.ledger(chara), b.ledger(chara), "来源账也必须逐值同")
            assertEquals(a.peakActive(chara), b.peakActive(chara))
        }
    }

    // ---- 判据⑤ NONE 档 ---------------------------------------------------

    @Test
    fun `判据⑤ NONE档 读写no-op 零回调 零持久段`() {
        val ctx = RecordingContext()
        val m = mechanic(tier = MechanicTier.NONE, ctx = ctx)
        m.onSessionStart(ctx)

        m.add(CHARA_A, DesireAxis.DESIRE, AXIS_MAX, SRC)
        m.add(CHARA_A, DesireAxis.FRUSTRATION, -AXIS_MAX, SRC)
        m.applyDailyDecay(CHARA_A)
        m.onDayTick(ctx, DAY)
        m.onTurnTick(ctx)
        m.onCharaEvent(ctx, CHARA_A, "anything")

        for (axis in DesireAxis.entries) {
            assertEquals(AXIS_MIN, m.value(CHARA_A, axis), "NONE 档读必须恒 0")
        }
        assertTrue(m.ledger(CHARA_A).isEmpty(), "NONE 档不得写来源账")
        assertFalse(m.peakActive(CHARA_A))
        assertNull(m.saveSection, "NONE 档不得分配持久段")
        assertTrue(ctx.emits.isEmpty(), "NONE 档零 emit 回调")
        assertTrue(ctx.intCalls.isEmpty(), "NONE 档零 readInt/writeInt 回调")
    }

    // ---- 档位缩放 --------------------------------------------------------

    @Test
    fun `档位缩放 LIGHT STANDARD INTENSE 作用于add增量`() {
        val light = mechanic(tier = MechanicTier.LIGHT)
        light.add(CHARA_A, DesireAxis.DESIRE, SCALE_BASE, SRC)
        assertEquals(LIGHT_SCALED, light.value(CHARA_A, DesireAxis.DESIRE))

        val standard = mechanic(tier = MechanicTier.STANDARD)
        standard.add(CHARA_A, DesireAxis.DESIRE, SCALE_BASE, SRC)
        assertEquals(SCALE_BASE, standard.value(CHARA_A, DesireAxis.DESIRE))

        val intense = mechanic(tier = MechanicTier.INTENSE)
        intense.add(CHARA_A, DesireAxis.DESIRE, SCALE_BASE, SRC)
        assertEquals(INTENSE_SCALED, intense.value(CHARA_A, DesireAxis.DESIRE))

        val neg = mechanic(tier = MechanicTier.INTENSE)
        neg.add(CHARA_A, DesireAxis.DESIRE, SCALE_BASE, SRC)
        neg.add(CHARA_A, DesireAxis.DESIRE, -SCALE_BASE, SRC)
        assertEquals(AXIS_MIN, neg.value(CHARA_A, DesireAxis.DESIRE), "负增量同样按档位缩放")
    }

    // ---- 交叉峰值边沿触发 ------------------------------------------------

    @Test
    fun `交叉峰值 上升沿只抛一次 回落复位 再交叉再抛`() {
        val ctx = RecordingContext()
        val m = mechanic(ctx = ctx)

        // 欲情未达阈值：不抛
        m.add(CHARA_A, DesireAxis.DESIRE, BELOW_THRESHOLD, SRC)
        m.add(CHARA_A, DesireAxis.FRUSTRATION, AXIS_MAX, SRC)
        assertTrue(ctx.emits.isEmpty())
        assertFalse(m.peakActive(CHARA_A))

        // 欲情补到阈值：上升沿抛一次，arg = 当前欲情值
        m.add(CHARA_A, DesireAxis.DESIRE, ONE, SRC)
        assertEquals(ONE, ctx.emits.size)
        val emission = ctx.emits.single()
        assertEquals(DesireMechanic.EVENT_PEAK, emission.eventId)
        assertEquals(CHARA_A, emission.chara)
        assertEquals(PEAK_THRESHOLD, emission.arg)
        assertTrue(m.peakActive(CHARA_A))

        // 高位重复 add：不重复抛
        m.add(CHARA_A, DesireAxis.DESIRE, TEN, SRC)
        m.add(CHARA_A, DesireAxis.FRUSTRATION, TEN, SRC)
        assertEquals(ONE, ctx.emits.size)

        // 不满跌破阈值：边沿复位
        m.add(CHARA_A, DesireAxis.FRUSTRATION, -AXIS_MAX, SRC)
        assertFalse(m.peakActive(CHARA_A))

        // 再次交叉：再抛一次
        m.add(CHARA_A, DesireAxis.FRUSTRATION, PEAK_THRESHOLD, SRC)
        assertEquals(TWO, ctx.emits.size)
        assertEquals(DesireMechanic.EVENT_PEAK, ctx.emits.last().eventId)
        assertTrue(ctx.emits.all { it.eventId == DesireMechanic.EVENT_PEAK }, "只允许峰值事件")
    }

    @Test
    fun `峰值阈值可配置 低于阈值不触发`() {
        val config = DesireConfig(
            peakDesireThreshold = HIGH_THRESHOLD,
            peakFrustrationThreshold = HIGH_THRESHOLD,
        )
        val ctx = RecordingContext()
        val m = mechanic(config = config, ctx = ctx)

        m.add(CHARA_A, DesireAxis.DESIRE, PEAK_THRESHOLD, SRC)
        m.add(CHARA_A, DesireAxis.FRUSTRATION, PEAK_THRESHOLD, SRC)

        assertTrue(ctx.emits.isEmpty())
        assertFalse(m.peakActive(CHARA_A))
    }

    // ---- 配置校验 --------------------------------------------------------

    @Test
    fun `配置非法值 fail-closed`() {
        assertFails { DesireConfig(desireDecayRate = OVER_ONE_RATE) }
        assertFails { DesireConfig(desireDecayRate = NEG_RATE) }
        assertFails { DesireConfig(peakDesireThreshold = AXIS_MAX + ONE) }
        assertFails { DesireConfig(ledgerCapacity = ZERO) }
    }

    companion object {
        private const val CHARA_A = 1
        private const val CHARA_B = 2
        private const val AXIS_MIN = 0
        private const val AXIS_MAX = 1000
        private const val OVER_DELTA = 500
        private const val MID_VALUE = 500
        private const val ONE = 1
        private const val TWO = 2
        private const val TEN = 10
        private const val ZERO = 0

        private const val HALF_RATE = 0.5
        private const val QUARTER_RATE = 0.25
        private const val ZERO_RATE = 0.0
        private const val OVER_ONE_RATE = 1.5
        private const val NEG_RATE = -0.1

        private const val HALF_DECAY_RESULT = 500
        private const val QUARTER_RATE_RESULT = 750
        private const val DECAY_DAYS = 10
        private val EXPECTED_DESIRE_TABLE =
            listOf(1000, 500, 250, 125, 62, 31, 15, 7, 3, 1, 0)

        private const val LEDGER_CAPACITY = 16
        private const val EXTRA_CALLS = 4

        private const val SCALE_BASE = 100
        private const val LIGHT_SCALED = 45
        private const val INTENSE_SCALED = 160

        private const val PEAK_THRESHOLD = 700
        private const val BELOW_THRESHOLD = 699
        private const val HIGH_THRESHOLD = 800

        private const val THREE_HUNDRED = 300
        private const val TWO_HUNDRED = 200
        private const val NEG_FIFTY = -50
        private const val FOUR_HUNDRED = 400
        private const val NINE_HUNDRED = 900

        private const val DAY = 1
        private const val DAY_ZERO = 0
        private const val TURN_ZERO = 0L
        private const val RNG_ZERO = 0
        private const val INT_ZERO = 0
        private const val WRITE_FALSE = false
        private const val WRITE_TRUE = true

        private const val SRC = "src"
    }
}
