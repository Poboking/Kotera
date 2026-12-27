package com.kotera.port.core.mod

import com.kotera.port.core.vars.VariableStore
import com.kotera.port.modapi.EntityId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val POSITION_SLOT: Long = 300L
private const val AFFECTION_SLOT: Long = 5L
private const val TRUST_SLOT: Long = 6L
private const val POSITION_STAND: Long = 7L
private const val POSITION_SEAT: Long = 9L
private const val TARGET_CHARA: Long = 3L
private const val MEMBER_LAST: Long = 5L
private const val DAY_VALUE: Long = 12L
private const val TIME_VALUE: Long = 4L
private const val AFFECTION_HIGH: Long = 8L
private const val AFFECTION_LOW: Long = 3L
private const val NEGATIVE_TARGET: Long = -1L
private const val MAX_MEMBERS_ONE: Int = 1
private const val MAX_MEMBERS_DEFAULT: Int = 8
private const val CHARA_COUNT: Int = 6
private const val ACTOR_RAW: Long = 1L

/**
 * 在场者帧读取器测试（FAMILY-READY M4 批次 3）。
 *
 * 钉五件事：① 关态零读取零漂移；② 在场者 = 同位置且非锚点、角色号升序；
 * ③ 锚点无效 / 位置槽不可读一律降级 null（不产半截帧）；④ metadata 形状与键序确定；
 * ⑤ 截断与上下文透传。
 */
class WitnessFrameReaderTest {

    private fun layout(maxMembers: Int = MAX_MEMBERS_DEFAULT): WitnessLayout = WitnessLayout(
        positionSlot = POSITION_SLOT,
        relationSlots = linkedMapOf("affection" to AFFECTION_SLOT, "trust" to TRUST_SLOT),
        maxMembers = maxMembers,
    )

    /** 六个角色：0/1/5 与锚点 3 同位置（STAND），2/4 在 SEAT。 */
    private fun seededStore(): VariableStore {
        val store = VariableStore()
        repeat(CHARA_COUNT) { store.characters.addBare() }
        val positions = listOf(
            POSITION_STAND, POSITION_STAND, POSITION_SEAT,
            POSITION_STAND, POSITION_SEAT, POSITION_STAND,
        )
        positions.forEachIndexed { index, position ->
            store.writeInt("CFLAG", longArrayOf(index.toLong(), POSITION_SLOT), position)
        }
        store.writeInt("TARGET", longArrayOf(0), TARGET_CHARA)
        store.writeInt("DAY", longArrayOf(0), DAY_VALUE)
        store.writeInt("TIME", longArrayOf(0), TIME_VALUE)
        return store
    }

    @Test
    fun `关态零读取且不产帧`() {
        val counting = CountingReader()
        val reader = WitnessFrameReader(counting, WitnessLayout.DISABLED)

        assertFalse(reader.enabled, "关态布局的读取器必须自报关态")
        assertNull(reader.read(), "关态不产帧")
        assertEquals(0, counting.readCalls, "关态不得读任何变量")
        assertEquals(0, counting.countCalls, "关态不得读角色数")
    }

    @Test
    fun `在场者按角色号升序且不含锚点`() {
        val frame = assertNotNull(WitnessFrameReader.of(seededStore(), layout()).read())

        assertEquals(listOf(0L, 1L, MEMBER_LAST), frame.witnessNos)
        assertEquals(TARGET_CHARA, frame.anchor)
        assertEquals(POSITION_STAND, frame.targetPosition)
        assertFalse(frame.truncated)
    }

    @Test
    fun `target 为负即降级 null`() {
        val store = seededStore()
        store.writeInt("TARGET", longArrayOf(0), NEGATIVE_TARGET)

        assertNull(WitnessFrameReader.of(store, layout()).read())
    }

    @Test
    fun `target 越界即降级 null`() {
        val store = seededStore()
        store.writeInt("TARGET", longArrayOf(0), CHARA_COUNT.toLong())

        assertNull(WitnessFrameReader.of(store, layout()).read())
    }

    @Test
    fun `target 变量未声明即降级 null`() {
        assertNull(WitnessFrameReader.of(seededStore(), layout().copy(targetVar = "NO_SUCH_VAR")).read())
    }

    @Test
    fun `位置槽不可读即降级 null`() {
        assertNull(WitnessFrameReader.of(seededStore(), layout().copy(cflagVar = "NO_SUCH_VAR")).read())
    }

    @Test
    fun `角色数为零即降级 null`() {
        val store = VariableStore()
        store.writeInt("TARGET", longArrayOf(0), TARGET_CHARA)

        assertNull(WitnessFrameReader.of(store, layout()).read())
    }

    @Test
    fun `day 与 time 进 metadata`() {
        val meta = assertNotNull(WitnessFrameReader.of(seededStore(), layout()).read()).metadata()

        assertEquals(DAY_VALUE.toString(), meta[WitnessFrame.META_DAY])
        assertEquals(TIME_VALUE.toString(), meta[WitnessFrame.META_TIME])
    }

    @Test
    fun `metadata 键序固定 关系槽未灌也出键`() {
        val store = seededStore()
        store.writeInt("CFLAG", longArrayOf(0L, AFFECTION_SLOT), AFFECTION_HIGH)
        store.writeInt("CFLAG", longArrayOf(1L, AFFECTION_SLOT), AFFECTION_LOW)

        val meta = assertNotNull(WitnessFrameReader.of(store, layout()).read()).metadata()

        assertEquals(
            listOf(
                "witness", "witnessCount", "target", "targetPos", "day", "time",
                "witness.affection", "witness.trust",
            ),
            meta.keys.toList(),
        )
        // 值 = 全在场者原样搬数（未灌过的读数是 0，引擎不解释 0 的含义，故不筛零）
        assertEquals("0:$AFFECTION_HIGH,1:$AFFECTION_LOW,5:0", meta["witness.affection"])
        assertEquals("0:0,1:0,5:0", meta["witness.trust"], "空槽也出键（键集由布局决定）")
    }

    @Test
    fun `超过上限截断取最小角色号`() {
        val frame = assertNotNull(
            WitnessFrameReader.of(seededStore(), layout(maxMembers = MAX_MEMBERS_ONE)).read(),
        )

        assertEquals(listOf(0L), frame.witnessNos, "截断保留角色号最小的成员")
        assertTrue(frame.truncated, "被截断必须置位")
    }

    @Test
    fun `同状态两次读数逐字节相等`() {
        val reader = WitnessFrameReader.of(seededStore(), layout())

        val first = assertNotNull(reader.read()).metadata().toList()
        val second = assertNotNull(reader.read()).metadata().toList()

        assertEquals(first, second, "键序与值都必须确定")
    }

    @Test
    fun `interactionContext 原样透传 metadata`() {
        val frame = assertNotNull(WitnessFrameReader.of(seededStore(), layout()).read())

        val context = frame.interactionContext(
            interactionId = "test.interaction",
            actor = EntityId(ACTOR_RAW),
            targets = listOf(EntityId(TARGET_CHARA)),
        )

        assertEquals(frame.metadata(), context.metadata)
        assertEquals("test.interaction", context.interactionId)
        assertEquals(EntityId(ACTOR_RAW), context.actor)
        assertEquals(listOf(EntityId(TARGET_CHARA)), context.targets)
    }

    @Test
    fun `非法布局立即拒建`() {
        assertFailsWith<IllegalArgumentException> {
            WitnessLayout(positionSlot = POSITION_SLOT, relationSlots = mapOf("bad name" to AFFECTION_SLOT))
        }
        assertFailsWith<IllegalArgumentException> {
            WitnessLayout(positionSlot = POSITION_SLOT, maxMembers = 0)
        }
    }
}

/** 计数替身：只为证明关态下引擎零调用，读数一律 null / 0。 */
private class CountingReader : WitnessStoreReader {
    var readCalls = 0
    var countCalls = 0

    override fun readInt(varName: String, indices: LongArray): Long? {
        readCalls++
        return null
    }

    override fun charaCount(): Int? {
        countCalls++
        return 0
    }
}
