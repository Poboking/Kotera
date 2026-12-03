package com.eratw.port.core.mech.jealousy

import com.eratw.port.core.mech.MechanicContext
import com.eratw.port.core.mech.MechanicRng
import com.eratw.port.core.mech.MechanicTier
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * M8 jealousy 定向单测（CONTRACT-HIMERA-W2.md §3 判据①-④）。
 *
 * ① 三人组合穷举；② 导演节流计数（pair 冷却 + 全图上限）；
 * ③ 负值/自环拒绝；④ 存档往返只存非零。另钉阈值上升沿、稀疏存储与 SPI 桥接。
 */
class JealousyMechanicTest {

    private class RecordingEmitter {
        val events = mutableListOf<Triple<String, Int, Int>>()
        val lambda: (String, Int, Int) -> Unit = { id, a, b -> events.add(Triple(id, a, b)) }
    }

    private fun newMechanic(
        threshold: Int = 700,
        cooldown: Int = 3,
        maxPerTurn: Int = 2,
        emitter: (String, Int, Int) -> Unit = { _, _, _ -> },
    ): JealousyMechanic = JealousyMechanic(threshold, cooldown, maxPerTurn, emitter)

    private fun intBytes(value: Int): ByteArray =
        ByteArrayOutputStream().also { DataOutputStream(it).use { d -> d.writeInt(value) } }.toByteArray()

    @Test
    fun `稀疏矩阵只存非零且有向`() {
        val m = newMechanic()
        m.addPossessiveness(0, 1, 100)
        m.addAwareness(1, 0, 30)
        assertEquals(1, m.possessivenessEntryCount)
        assertEquals(1, m.awarenessEntryCount)
        assertEquals(100, m.possessiveness(0, 1))
        assertEquals(30, m.awareness(1, 0))
        // 有向：反向无条目
        assertEquals(0, m.possessiveness(1, 0))
        assertEquals(0, m.awareness(0, 1))
        // 衰减到 0 删条目
        m.decayPossessiveness(0, 1, 100)
        assertEquals(0, m.possessivenessEntryCount)
        assertEquals(0, m.possessiveness(0, 1))
        m.decayAwareness(1, 0, 30)
        assertEquals(0, m.awarenessEntryCount)
    }

    @Test
    fun `占有度越阈值上升沿发射且不重复触发`() {
        val rec = RecordingEmitter()
        val m = newMechanic(threshold = 700, emitter = rec.lambda)
        m.addPossessiveness(0, 1, 600)
        assertEquals(0, rec.events.size)
        m.addPossessiveness(0, 1, 100) // 600 → 700 上升沿
        assertEquals(1, rec.events.size)
        assertEquals(Triple(JealousyMechanic.EVENT_SPIKE, 0, 1), rec.events.first())
        assertEquals(1, m.totalEmitted)
        // 阈值以上继续加不重复触发（无新上升沿）
        m.addPossessiveness(0, 1, 50)
        assertEquals(1, rec.events.size)
        // 衰减到阈值下、冷却过后再升回 → 重新武装
        m.decayPossessiveness(0, 1, 200) // 750 → 550
        m.advanceTurn(5)
        m.addPossessiveness(0, 1, 150) // 550 → 700
        assertEquals(2, rec.events.size)
        assertEquals(2, m.totalEmitted)
    }

    @Test
    fun `未达阈值不发射`() {
        val rec = RecordingEmitter()
        val m = newMechanic(threshold = 700, emitter = rec.lambda)
        m.setPossessiveness(0, 1, 699)
        assertEquals(0, rec.events.size)
        assertFalse(m.requestSpike(0, 1))
    }

    @Test
    fun `同pair冷却N回合内不重复发射`() {
        val rec = RecordingEmitter()
        val m = newMechanic(threshold = 100, cooldown = 3, maxPerTurn = 10, emitter = rec.lambda)
        m.addPossessiveness(0, 1, 100) // turn 0 发射
        assertEquals(1, rec.events.size)
        m.advanceTurn(1)
        assertFalse(m.requestSpike(0, 1))
        m.advanceTurn(2)
        assertFalse(m.requestSpike(0, 1))
        m.advanceTurn(3)
        assertTrue(m.requestSpike(0, 1)) // 距上次 3 回合，冷却放行
        assertEquals(2, rec.events.size)
        assertEquals(3L, m.lastSpikeTurn(0, 1))
    }

    @Test
    fun `全图每回合最多M次且同回合不超额`() {
        // 用 decode 播种达阈值 pair，避免写入上升沿与导演扫掠混在一起
        val seed = newMechanic(threshold = 100, maxPerTurn = 100)
        for (b in 1..5) seed.setPossessiveness(0, b, 100)
        val bytes = seed.encode()

        val rec = RecordingEmitter()
        val m = newMechanic(threshold = 100, cooldown = 99, maxPerTurn = 2, emitter = rec.lambda)
        m.decode(bytes)
        m.advanceTurn(0)
        assertEquals(2, m.evaluateDueSpikes(6))
        assertEquals(2, m.spikeCountThisTurn)
        // 同回合再扫：全图上限已满，不再发射
        assertEquals(0, m.evaluateDueSpikes(6))
        assertEquals(2, rec.events.size)
    }

    @Test
    fun `pair冷却期内全图扫掠也被压制`() {
        val seed = newMechanic(threshold = 100, maxPerTurn = 100)
        for (b in 1..5) seed.setPossessiveness(0, b, 100)
        val bytes = seed.encode()

        val rec = RecordingEmitter()
        val m = newMechanic(threshold = 100, cooldown = 99, maxPerTurn = 100, emitter = rec.lambda)
        m.decode(bytes)
        m.advanceTurn(0)
        assertEquals(5, m.evaluateDueSpikes(6))
        assertEquals(5, rec.events.size)
        m.advanceTurn(1)
        // 全部 pair 距上次发射仅 1 回合 < 冷却 99，全被压制
        assertEquals(0, m.evaluateDueSpikes(6))
        assertEquals(5, rec.events.size)
    }

    @Test
    fun `回合推进后全图计数重置且冷却放行`() {
        val seed = newMechanic(threshold = 100, maxPerTurn = 100)
        seed.setPossessiveness(0, 1, 100)
        seed.setPossessiveness(0, 2, 100)
        val bytes = seed.encode()

        val rec = RecordingEmitter()
        val m = newMechanic(threshold = 100, cooldown = 1, maxPerTurn = 2, emitter = rec.lambda)
        m.decode(bytes)
        m.advanceTurn(0)
        assertEquals(2, m.evaluateDueSpikes(3))
        assertEquals(2, m.spikeCountThisTurn)
        m.advanceTurn(1)
        assertEquals(2, m.evaluateDueSpikes(3)) // 冷却已过 + 全图计数重置
        assertEquals(4, rec.events.size)
    }

    @Test
    fun `负值与自环拒绝`() {
        val m = newMechanic()
        assertFailsWith<IllegalArgumentException> { m.addPossessiveness(0, 1, -1) }
        assertFailsWith<IllegalArgumentException> { m.setPossessiveness(0, 1, -1) }
        assertFailsWith<IllegalArgumentException> { m.decayPossessiveness(0, 1, -1) }
        assertFailsWith<IllegalArgumentException> { m.addAwareness(0, 1, -1) }
        assertFailsWith<IllegalArgumentException> { m.setAwareness(0, 1, -1) }
        assertFailsWith<IllegalArgumentException> { m.decayAwareness(0, 1, -1) }
        assertFailsWith<IllegalArgumentException> { m.addPossessiveness(0, 0, 10) }
        assertFailsWith<IllegalArgumentException> { m.addAwareness(0, 0, 10) }
        assertFailsWith<IllegalArgumentException> { m.setPossessiveness(0, 0, 10) }
        assertFailsWith<IllegalArgumentException> { m.possessiveness(0, 0) }
        assertFailsWith<IllegalArgumentException> { m.awareness(0, 0) }
        assertFailsWith<IllegalArgumentException> { m.requestSpike(0, 0) }
        assertFailsWith<IllegalArgumentException> { m.addPossessiveness(-1, 1, 10) }
        assertFailsWith<IllegalArgumentException> { m.addPossessiveness(0, -1, 10) }
    }

    @Test
    fun `三人组合穷举不变量成立`() {
        // 判据①：0..2 三人的全部有序三元组 (a,b,c) 穷举
        val m = newMechanic(threshold = 100, cooldown = 1, maxPerTurn = 10)
        for (a in 0..2) {
            for (b in 0..2) {
                for (c in 0..2) exerciseTriple(m, a, b, c)
            }
        }
        // 三人三角：6 个有序 pair 全部达阈值，导演扫掠穷举发射
        val rec = RecordingEmitter()
        val triangle = newMechanic(threshold = 100, cooldown = 1, maxPerTurn = 100, emitter = rec.lambda)
        for (a in 0..2) {
            for (b in 0..2) {
                if (a != b) triangle.addPossessiveness(a, b, 100)
            }
        }
        assertEquals(6, triangle.totalEmitted)
        assertTrue(rec.events.all {
            it.first == JealousyMechanic.EVENT_SPIKE &&
                it.second != it.third &&
                it.second in 0..2 && it.third in 0..2
        })
        // 同回合再扫被 pair 冷却压制
        assertEquals(0, triangle.evaluateDueSpikes(3))
    }

    /** 单个有序三元组 (a,b,c) 的不变量：自环拒绝、其余读写与第三人观察不炸。 */
    private fun exerciseTriple(m: JealousyMechanic, a: Int, b: Int, c: Int) {
        if (a == b) {
            assertFailsWith<IllegalArgumentException> { m.addPossessiveness(a, b, 10) }
            return
        }
        m.addPossessiveness(a, b, 10)
        m.addAwareness(a, b, 5)
        // 第三人 c 作为观察者查询/衰减不炸
        m.possessiveness(a, b)
        m.awareness(a, b)
        m.decayAwareness(a, b, 1)
        assertTrue(c in 0..2)
    }

    @Test
    fun `存档往返只存非零且读档覆盖旧态`() {
        val m = newMechanic()
        m.addPossessiveness(0, 1, 120)
        m.addPossessiveness(2, 1, 0) // 0 增量不落盘
        m.addAwareness(1, 0, 30)
        m.addAwareness(2, 0, 0)
        val bytes = m.encode()
        assertTrue(bytes.isNotEmpty())

        val loaded = newMechanic()
        loaded.decode(bytes)
        assertEquals(120, loaded.possessiveness(0, 1))
        assertEquals(30, loaded.awareness(1, 0))
        assertEquals(0, loaded.possessiveness(2, 1))
        assertEquals(0, loaded.awareness(2, 0))
        assertEquals(1, loaded.possessivenessEntryCount)
        assertEquals(1, loaded.awarenessEntryCount)

        // decode 覆盖实例既有状态（不是合并）
        val stale = newMechanic()
        stale.addPossessiveness(9, 8, 50)
        stale.decode(bytes)
        assertEquals(0, stale.possessiveness(9, 8))
        assertEquals(120, stale.possessiveness(0, 1))
    }

    @Test
    fun `坏段failClosed`() {
        val m = newMechanic()
        // 截断字节
        assertFailsWith<Exception> { m.decode(byteArrayOf(1, 2, 3)) }
        // 版本不兼容
        assertFailsWith<IllegalArgumentException> { m.decode(intBytes(99)) }
        // 条目数为负
        val badCount = ByteArrayOutputStream().also {
            DataOutputStream(it).use { d ->
                d.writeInt(1)
                d.writeInt(-1)
                d.writeInt(0)
            }
        }.toByteArray()
        assertFailsWith<IllegalArgumentException> { m.decode(badCount) }
    }

    @Test
    fun `Mechanic接缝与ctx发射桥接`() {
        val rec = RecordingEmitter()
        val m = newMechanic(threshold = 100, emitter = rec.lambda)
        assertEquals("mech.jealousy", m.id)
        assertEquals("mech.jealousy.display", m.displayKey)
        assertEquals(MechanicTier.STANDARD, m.defaultTier)
        assertEquals(m, m.saveSection)
        assertEquals(1, m.version)
        assertEquals("mech.jealousy", m.sectionId)

        val ctx = FakeContext(turn = 0L)
        m.onSessionStart(ctx)
        m.addPossessiveness(0, 1, 100)
        // 绑定 ctx 后走宿主 emit（b 走 arg 位），构造期 emitter 不再被调用
        assertEquals(1, ctx.emitted.size)
        assertEquals(Triple(JealousyMechanic.EVENT_SPIKE, 0, 1), ctx.emitted.first())
        assertEquals(0, rec.events.size)

        // onTurnTick 推进回合：冷却过后可再发
        m.onTurnTick(FakeContext(turn = 5L))
        m.requestSpike(0, 1)
        assertEquals(2, ctx.emitted.size)
    }

    @Test
    fun `构造参数非法failClosed`() {
        assertFailsWith<IllegalArgumentException> { newMechanic(threshold = 0) }
        assertFailsWith<IllegalArgumentException> { newMechanic(threshold = 1001) }
        assertFailsWith<IllegalArgumentException> { newMechanic(cooldown = 0) }
        assertFailsWith<IllegalArgumentException> { newMechanic(maxPerTurn = 0) }
    }

    private class FakeContext(override val day: Int = 1, override val turn: Long = 0L) : MechanicContext {
        val emitted = mutableListOf<Triple<String, Int, Int>>()
        val writes = mutableMapOf<String, Int>()
        override val rng: MechanicRng = object : MechanicRng {
            override fun nextInt(bound: Int): Int = 0
            override fun nextDouble(): Double = 0.0
        }

        override fun readInt(chara: Int, key: String): Int = 0
        override fun writeInt(chara: Int, key: String, value: Int) {
            writes["$chara/$key"] = value
        }
        override fun emit(eventId: String, chara: Int, arg: Int) {
            emitted.add(Triple(eventId, chara, arg))
        }
    }
}
