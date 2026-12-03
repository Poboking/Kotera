package com.eratw.port.core.mech.desire

import com.eratw.port.core.mech.MechanicTier
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * M1 desire 持久段闸：走 SPI [com.eratw.port.core.mech.MechanicSaveSection]，
 * 段内字节往返、空态、坏魔数/坏版本 fail-closed。容器侧车 `mech.bin` 归 M0，本路不碰。
 */
class DesireSaveSectionTest {

    @Test
    fun `存档往返 四轴 来源账 峰值标记 序号逐值恢复`() {
        val config = DesireConfig(desireDecayRate = HALF_RATE)
        val original = DesireMechanic(MechanicTier.STANDARD, config)
        original.onSessionStart(RecordingContextStub())
        original.add(CHARA_A, DesireAxis.DESIRE, EIGHT_HUNDRED, "event:来源甲")
        original.add(CHARA_A, DesireAxis.FRUSTRATION, PEAK_THRESHOLD, "event:不满")
        original.add(CHARA_B, DesireAxis.SHAME, THREE_HUNDRED, "event:羞耻")
        // 第三次 add 时欲情 800 + 不满 700 已交叉，峰值边沿置位
        assertTrue(original.peakActive(CHARA_A))

        val bytes = original.saveSection!!.encode()

        val restored = DesireMechanic(MechanicTier.STANDARD, config)
        restored.saveSection!!.decode(bytes)

        for (chara in listOf(CHARA_A, CHARA_B)) {
            for (axis in DesireAxis.entries) {
                assertEquals(
                    original.value(chara, axis),
                    restored.value(chara, axis),
                    "chara=$chara axis=$axis 存档往返必须一致",
                )
            }
            assertEquals(original.ledger(chara), restored.ledger(chara), "来源账必须逐值恢复")
            assertEquals(original.peakActive(chara), restored.peakActive(chara), "峰值边沿标记必须恢复")
        }
    }

    @Test
    fun `空态编码解码不报错 且读回为空`() {
        val empty = DesireMechanic(MechanicTier.STANDARD)
        val bytes = empty.saveSection!!.encode()

        val restored = DesireMechanic(MechanicTier.STANDARD)
        restored.saveSection!!.decode(bytes)

        assertEquals(AXIS_MIN, restored.value(CHARA_A, DesireAxis.DESIRE))
        assertTrue(restored.ledger(CHARA_A).isEmpty())
        assertFalse(restored.peakActive(CHARA_A))
    }

    @Test
    fun `段id与版本符合SPI约定`() {
        val m = DesireMechanic(MechanicTier.STANDARD)
        assertEquals(DesireMechanic.ID, m.saveSection!!.sectionId)
        assertEquals(FORMAT_VERSION, m.saveSection!!.version)
    }

    @Test
    fun `坏魔数 fail-closed 不吞旧档`() {
        val m = DesireMechanic(MechanicTier.STANDARD)
        val bad = byteArrayOf(BAD_BYTE.toByte(), BAD_BYTE.toByte(), BAD_BYTE.toByte(), BAD_BYTE.toByte())
        assertFails { m.saveSection!!.decode(bad) }
    }

    @Test
    fun `未知版本 fail-closed`() {
        val m = DesireMechanic(MechanicTier.STANDARD)
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { d ->
            d.writeInt(MAGIC_DSE1)
            d.writeInt(UNKNOWN_VERSION)
        }
        assertFails { m.saveSection!!.decode(out.toByteArray()) }
    }

    /** 最小上下文桩：存档往返不依赖 emit，但 onSessionStart 需要一个非空 ctx。 */
    private class RecordingContextStub : com.eratw.port.core.mech.MechanicContext {
        override val day: Int = DAY_ZERO
        override val turn: Long = TURN_ZERO
        override val rng: com.eratw.port.core.mech.MechanicRng = object : com.eratw.port.core.mech.MechanicRng {
            override fun nextInt(bound: Int): Int = RNG_ZERO
            override fun nextDouble(): Double = ZERO_RATE
        }

        override fun readInt(chara: Int, key: String): Int = INT_ZERO
        override fun writeInt(chara: Int, key: String, value: Int) = Unit
        override fun emit(eventId: String, chara: Int, arg: Int) = Unit
    }

    companion object {
        private const val CHARA_A = 1
        private const val CHARA_B = 2
        private const val AXIS_MIN = 0
        private const val HALF_RATE = 0.5
        private const val EIGHT_HUNDRED = 800
        private const val THREE_HUNDRED = 300
        private const val PEAK_THRESHOLD = 700
        private const val FORMAT_VERSION = 1
        private const val MAGIC_DSE1 = 0x44534531
        private const val UNKNOWN_VERSION = 99
        private const val BAD_BYTE = 1
        private const val DAY_ZERO = 0
        private const val TURN_ZERO = 0L
        private const val RNG_ZERO = 0
        private const val INT_ZERO = 0
        private const val ZERO_RATE = 0.0
    }
}
