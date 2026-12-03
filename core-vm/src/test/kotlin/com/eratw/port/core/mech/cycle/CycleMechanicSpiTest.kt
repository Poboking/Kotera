package com.eratw.port.core.mech.cycle

import com.eratw.port.core.mech.MechanicTier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * SPI 装配面冒烟：id / 文案键 / 缺省档位 / 持久段，以及会话与日 tick 回调不炸。
 * 宿主装配（M0）与三语文案表归 W2.5，本路只保证机制本体对得上唯一接缝。
 */
class CycleMechanicSpiTest {

    @Test
    fun `spi identity and save section`() {
        val mechanic = CycleMechanic()
        assertEquals(CycleMechanic.ID, mechanic.id)
        assertTrue(mechanic.displayKey.isNotBlank())
        assertEquals(MechanicTier.STANDARD, mechanic.defaultTier)

        val section = mechanic.saveSection
        assertNotNull(section)
        assertEquals(CycleMechanic.ID, section.sectionId)
        assertEquals(CycleSaveSection.SAVE_VERSION, section.version)
    }

    @Test
    fun `session start and day tick drive a milestone emit`() {
        val ctx = FakeMechanicContext(rng = FakeMechanicRng(fixedDouble = ALWAYS_BELOW))
        val mechanic = CycleMechanic()
        mechanic.onSessionStart(ctx)
        mechanic.setAdult(CHARA, true)
        mechanic.phase(CHARA, ANCHOR_DAY)
        assertTrue(mechanic.conceive(CHARA, ANCHOR_DAY))

        for (day in TICK_START..FIRST_MILESTONE_GLOBAL_DAY) {
            mechanic.onDayTick(ctx, day)
        }

        assertTrue(ctx.milestoneArgs().contains(FIRST_MILESTONE))
    }

    @Test
    fun `unknown chara event is ignored without throwing`() {
        val mechanic = CycleMechanic()
        mechanic.onSessionStart(FakeMechanicContext())
        mechanic.onCharaEvent(FakeMechanicContext(), CHARA, "mech.cycle.unknown")
        assertEquals(CycleCharaState.NOT_PREGNANT, mechanic.pregnancyDay(CHARA))
    }

    private companion object {
        const val CHARA = 11
        const val ANCHOR_DAY = 1
        const val TICK_START = 2
        const val FIRST_MILESTONE = 30
        const val FIRST_MILESTONE_GLOBAL_DAY = FIRST_MILESTONE + ANCHOR_DAY
        const val ALWAYS_BELOW = 0.0
    }
}
