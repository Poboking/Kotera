package com.eratw.port.core.world.danmaku

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * G3 合体技触发条件逐条钉（CONTRACT-HIMERA-W2.md §3 G3 判据③）。
 * 每条失败条件都要有一个「只违反它」的构造，且全部满足时 eligible。
 */
class DanmakuComboRulesTest {

    private val config = DanmakuBattleConfig()

    private fun state(
        aliveCount: Int = 2,
        energy: Int = 100,
        synergy: Int = 80,
        lastTriggerRound: Int? = null,
    ) = DanmakuComboState(aliveCount, energy, synergy, lastTriggerRound)

    @Test
    fun `全部条件满足时可释放`() {
        val evaluation = DanmakuComboRules.evaluate(state(), enemyAlive = true, round = 1, config)
        assertTrue(evaluation.eligible)
        assertTrue(evaluation.failedConditions.isEmpty())
    }

    @Test
    fun `总开关关闭时判 DISABLED`() {
        val evaluation = DanmakuComboRules.evaluate(
            state(), enemyAlive = true, round = 1, config.copy(comboEnabled = false),
        )
        assertEquals(listOf(DanmakuComboCondition.DISABLED), evaluation.failedConditions)
    }

    @Test
    fun `存活人数不足时判 MIN_PARTICIPANTS`() {
        val evaluation = DanmakuComboRules.evaluate(
            state(aliveCount = 1), enemyAlive = true, round = 1, config,
        )
        assertEquals(listOf(DanmakuComboCondition.MIN_PARTICIPANTS), evaluation.failedConditions)
    }

    @Test
    fun `能量门槛边界：99 不足 100 满足`() {
        val blocked = DanmakuComboRules.evaluate(
            state(energy = 99), enemyAlive = true, round = 1, config,
        )
        assertEquals(listOf(DanmakuComboCondition.ENERGY), blocked.failedConditions)

        val ready = DanmakuComboRules.evaluate(
            state(energy = 100), enemyAlive = true, round = 1, config,
        )
        assertTrue(ready.eligible)
    }

    @Test
    fun `契合门槛边界：59 不足 60 满足`() {
        val blocked = DanmakuComboRules.evaluate(
            state(synergy = 59), enemyAlive = true, round = 1, config,
        )
        assertEquals(listOf(DanmakuComboCondition.SYNERGY), blocked.failedConditions)

        val ready = DanmakuComboRules.evaluate(
            state(synergy = 60), enemyAlive = true, round = 1, config,
        )
        assertTrue(ready.eligible)
    }

    @Test
    fun `冷却边界：间隔 2 回合被挡 间隔 3 回合放行`() {
        // 上一次在第 5 回合，冷却 3：第 7 回合差 2 < 3，第 8 回合差 3 >= 3。
        val cooling = DanmakuComboRules.evaluate(
            state(lastTriggerRound = 5), enemyAlive = true, round = 7, config,
        )
        assertEquals(listOf(DanmakuComboCondition.COOLDOWN), cooling.failedConditions)

        val ready = DanmakuComboRules.evaluate(
            state(lastTriggerRound = 5), enemyAlive = true, round = 8, config,
        )
        assertTrue(ready.eligible)
    }

    @Test
    fun `无敌方目标时判 TARGET_AVAILABLE`() {
        val evaluation = DanmakuComboRules.evaluate(
            state(), enemyAlive = false, round = 1, config,
        )
        assertEquals(listOf(DanmakuComboCondition.TARGET_AVAILABLE), evaluation.failedConditions)
    }

    @Test
    fun `多个条件同时失败时逐条累积不遗漏`() {
        val evaluation = DanmakuComboRules.evaluate(
            state(aliveCount = 1, energy = 0, synergy = 0),
            enemyAlive = false,
            round = 1,
            config,
        )
        assertTrue(DanmakuComboCondition.MIN_PARTICIPANTS in evaluation.failedConditions)
        assertTrue(DanmakuComboCondition.ENERGY in evaluation.failedConditions)
        assertTrue(DanmakuComboCondition.SYNERGY in evaluation.failedConditions)
        assertTrue(DanmakuComboCondition.TARGET_AVAILABLE in evaluation.failedConditions)
        // 从未释放过 ⇒ 不应报冷却。
        assertTrue(DanmakuComboCondition.COOLDOWN !in evaluation.failedConditions)
        assertEquals(4, evaluation.failedConditions.size)
    }
}
