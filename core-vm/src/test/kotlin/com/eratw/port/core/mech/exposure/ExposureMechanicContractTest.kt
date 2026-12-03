package com.eratw.port.core.mech.exposure

import com.eratw.port.core.mech.MechanicTier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * 非法输入 fail-closed 与 Mechanic SPI 身份（id / displayKey / 默认档 / 无持久段）。
 */
class ExposureMechanicContractTest {

    @Test
    fun `未beginScene_tick抛IllegalStateException`() {
        val m = newMechanic()
        assertFailsWith<IllegalStateException> { m.tick(ACTOR, INTENSITY) }
    }

    @Test
    fun `非法配置_场所分越界_阈值非正_保留比例越界_默认分越界_均拒绝`() {
        assertFailsWith<IllegalArgumentException> {
            ExposureConfig(privacyScores = mapOf(PLACE to SCORE_OVER_MAX))
        }
        assertFailsWith<IllegalArgumentException> { ExposureConfig(catchThreshold = ZERO) }
        assertFailsWith<IllegalArgumentException> { ExposureConfig(catchRetainRatio = RETAIN_OVER_ONE) }
        assertFailsWith<IllegalArgumentException> { ExposureConfig(defaultPrivacy = SCORE_OVER_MAX) }
    }

    @Test
    fun `beginScene空白场所id_拒绝`() {
        val m = newMechanic()
        assertFailsWith<IllegalArgumentException> { m.beginScene(BLANK_PLACE, listOf(ACTOR), emptyList()) }
    }

    @Test
    fun `intensity为负_拒绝`() {
        val m = newMechanic()
        m.beginScene(PLACE, listOf(ACTOR), emptyList())
        assertFailsWith<IllegalArgumentException> { m.tick(ACTOR, NEGATIVE_INTENSITY) }
    }

    @Test
    fun `Mechanic身份_id_displayKey_默认STANDARD档_无持久段`() {
        val m = newMechanic()
        assertEquals(ExposureMechanic.ID, m.id)
        assertEquals(ExposureMechanic.DISPLAY_KEY, m.displayKey)
        assertEquals(MechanicTier.STANDARD, m.defaultTier)
        assertNull(m.saveSection)
    }
}
