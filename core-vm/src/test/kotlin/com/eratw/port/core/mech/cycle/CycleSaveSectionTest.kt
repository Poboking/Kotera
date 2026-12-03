package com.eratw.port.core.mech.cycle

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * 判据③：读档续算相位不错位；存档段往返、成年标记持久化、坏档 fail-closed。
 */
class CycleSaveSectionTest {

    @Test
    fun `encode decode preserves phase pregnancy and conception count`() {
        val mechanicA = pregnantMechanicA()
        val bytes = mechanicA.saveSection.encode()

        val mechanicB = CycleMechanic()
        mechanicB.saveSection.decode(bytes)

        for (day in PHASE_FROM..PHASE_TO) {
            assertEquals(
                mechanicA.phase(CHARA, day),
                mechanicB.phase(CHARA, day),
                "读档后第 $day 天相位错位",
            )
        }
        assertEquals(EXPECTED_PREGNANCY_DAY, mechanicB.pregnancyDay(CHARA))
        assertEquals(ONE_CONCEPTION, mechanicB.conceptionCount(CHARA))
    }

    @Test
    fun `loaded pregnancy continues and does not re emit persisted milestone`() {
        val mechanicA = pregnantMechanicA()
        val bytes = mechanicA.saveSection.encode()

        val mechanicB = CycleMechanic()
        mechanicB.saveSection.decode(bytes)
        val ctxB = FakeMechanicContext(rng = FakeMechanicRng(seed = CONTINUE_SEED))
        mechanicB.onSessionStart(ctxB)

        for (day in CONTINUE_START..CONTINUE_END) {
            mechanicB.onDayTick(ctxB, day)
        }

        // 存档前已抛过 30（持久化去重），续算到 60 只抛 60。
        assertEquals(listOf(NEXT_MILESTONE), ctxB.milestoneArgs())
        assertEquals(CONTINUE_PREGNANCY_DAY, mechanicB.pregnancyDay(CHARA))
    }

    @Test
    fun `adult flag survives save load`() {
        val mechanicA = CycleMechanic()
        mechanicA.onSessionStart(FakeMechanicContext(rng = FakeMechanicRng(fixedDouble = ALWAYS_BELOW)))
        mechanicA.setAdult(CHARA, true)
        val bytes = mechanicA.saveSection.encode()

        val mechanicB = CycleMechanic()
        mechanicB.saveSection.decode(bytes)
        val ctxB = FakeMechanicContext(rng = FakeMechanicRng(fixedDouble = ALWAYS_BELOW))
        mechanicB.onSessionStart(ctxB)
        mechanicB.phase(CHARA, ANCHOR_DAY)

        assertTrue(mechanicB.conceive(CHARA, OVULATION_DAY))
    }

    @Test
    fun `encode is deterministic and empty state roundtrips`() {
        val mechanic = CycleMechanic()
        val first = mechanic.saveSection.encode()
        val second = mechanic.saveSection.encode()
        assertTrue(first.contentEquals(second))

        val emptyBytes = CycleMechanic().saveSection.encode()
        val target = CycleMechanic()
        target.saveSection.decode(emptyBytes)
        assertEquals(CycleCharaState.NOT_PREGNANT, target.pregnancyDay(CHARA))
    }

    @Test
    fun `unsupported version and truncated payload fail closed`() {
        val mechanic = CycleMechanic()
        val badVersion = ByteArrayOutputStream().also { out ->
            DataOutputStream(out).use { it.writeInt(UNSUPPORTED_VERSION) }
        }.toByteArray()
        assertFailsWith<IllegalArgumentException> { mechanic.saveSection.decode(badVersion) }
        assertFailsWith<Exception> { mechanic.saveSection.decode(ByteArray(TRUNCATED_LENGTH)) }
    }

    /** 成年 + 受孕 + 推进到妊娠第 39 天（已跨里程碑 30）。 */
    private fun pregnantMechanicA(): CycleMechanic {
        val ctxA = FakeMechanicContext(rng = FakeMechanicRng(fixedDouble = ALWAYS_BELOW))
        val mechanic = CycleMechanic()
        mechanic.onSessionStart(ctxA)
        mechanic.setAdult(CHARA, true)
        mechanic.phase(CHARA, ANCHOR_DAY)
        assertTrue(mechanic.conceive(CHARA, ANCHOR_DAY))
        for (day in TICK_START..SAVE_TICK_END) {
            mechanic.onDayTick(ctxA, day)
        }
        return mechanic
    }

    private companion object {
        const val CHARA = 9
        const val ANCHOR_DAY = 1
        const val OVULATION_DAY = 14
        const val TICK_START = 2
        const val SAVE_TICK_END = 40
        const val EXPECTED_PREGNANCY_DAY = 39
        const val CONTINUE_START = 41
        const val CONTINUE_END = 61
        const val CONTINUE_PREGNANCY_DAY = 60
        const val NEXT_MILESTONE = 60
        const val PHASE_FROM = 1
        const val PHASE_TO = 60
        const val ONE_CONCEPTION = 1
        const val CONTINUE_SEED = 777L
        const val ALWAYS_BELOW = 0.0
        const val UNSUPPORTED_VERSION = 99
        const val TRUNCATED_LENGTH = 3
    }
}
