package com.eratw.port.core.world.danmaku

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * G3 danmaku 双打结算判据（CONTRACT-HIMERA-W2.md §3 G3）：
 * ① 同 seed 同结果；② 强弱关系单调（全面压制胜率 > 阈值，阈值写在本文件）；
 * ③ 合体技触发条件逐条（见 [DanmakuComboRulesTest] 与本类集成用例）；④ 不产生负数/溢出。
 */
class DanmakuBattleTest {

    private val strongA = listOf(
        DanmakuFighter("a1", hp = 200, attack = 120, defense = 80, speed = 60, comboAffinity = 80),
        DanmakuFighter("a2", hp = 200, attack = 120, defense = 80, speed = 60, comboAffinity = 80),
    )

    private val weakB = listOf(
        DanmakuFighter("b1", hp = 80, attack = 40, defense = 20, speed = 30, comboAffinity = 20),
        DanmakuFighter("b2", hp = 80, attack = 40, defense = 20, speed = 30, comboAffinity = 20),
    )

    @Test
    fun `同 seed 同输入逐回合结果完全一致`() {
        val first = DanmakuBattle.battle(strongA, weakB, 12345L)
        val second = DanmakuBattle.battle(strongA, weakB, 12345L)
        assertEquals(first, second)
        assertEquals(12345L, first.seed)
        assertTrue(first.rounds.isNotEmpty())
    }

    @Test
    fun `不同 seed 在均势对阵下产生不同序列`() {
        val balanced = listOf(
            DanmakuFighter("x1", hp = 120, attack = 70, defense = 40, speed = 50, comboAffinity = 50),
            DanmakuFighter("x2", hp = 120, attack = 70, defense = 40, speed = 50, comboAffinity = 50),
        )
        val results = (0..49).map { DanmakuBattle.battle(balanced, balanced, it.toLong()) }
        val distinctSignatures = results.map { it.rounds.size to it.winner }.toSet().size
        assertTrue(distinctSignatures > 1, "50 个 seed 的回合数/胜方完全相同，确定性随机流可能失效")
    }

    @Test
    fun `A 全面压制 B 时胜率超过阈值`() {
        var aWins = 0
        val seeds = 2000
        for (seed in 0 until seeds) {
            if (DanmakuBattle.battle(strongA, weakB, seed.toLong()).winner == DanmakuSide.A) aWins++
        }
        val winRate = aWins.toDouble() / seeds
        assertTrue(
            winRate > MIN_DOMINANT_WIN_RATE,
            "A 全面压制胜率=$winRate 未过阈值 $MIN_DOMINANT_WIN_RATE（$aWins/$seeds）",
        )
    }

    @Test
    fun `反向对阵时弱队胜率对称地低于阈值`() {
        var weakWins = 0
        val seeds = 2000
        for (seed in 0 until seeds) {
            // teamA=弱队、teamB=强队；winner==A 即弱队爆冷。
            if (DanmakuBattle.battle(weakB, strongA, seed.toLong()).winner == DanmakuSide.A) weakWins++
        }
        val upsetRate = weakWins.toDouble() / seeds
        assertTrue(
            upsetRate < 1.0 - MIN_DOMINANT_WIN_RATE,
            "弱队反向胜率=$upsetRate 应低于 ${1.0 - MIN_DOMINANT_WIN_RATE}",
        )
    }

    @Test
    fun `高契合强队在多场战斗中触发合体技且记录字段完整`() {
        // 高血量靶子拉长战斗回合，给能量与冷却留出窗口；能量获取加快以便稳定触发。
        val tankB = listOf(
            DanmakuFighter("b1", hp = 2000, attack = 40, defense = 0, speed = 30, comboAffinity = 20),
            DanmakuFighter("b2", hp = 2000, attack = 40, defense = 0, speed = 30, comboAffinity = 20),
        )
        val config = DanmakuBattleConfig(energyPerDamageDivisor = 4L, comboCooldownRounds = 2)
        var battlesWithCombo = 0
        for (seed in 0..99) {
            val result = DanmakuBattle.battle(strongA, tankB, seed.toLong(), config)
            if (result.comboTriggers.isNotEmpty()) battlesWithCombo++
            result.comboTriggers.forEach { trigger ->
                assertEquals(DanmakuSide.A, trigger.side)
                assertEquals(DanmakuBattle.COMBO_ID, trigger.comboId)
                assertTrue(trigger.round >= 1)
                assertTrue(trigger.targetId.isNotBlank())
                assertTrue(trigger.damage > 0, "合体技伤害必须为正：$trigger")
                assertTrue(trigger.energyBefore >= config.comboEnergyRequired)
            }
        }
        assertTrue(battlesWithCombo >= 50, "100 场中仅 $battlesWithCombo 场触发合体技，触发链可能失效")
    }

    @Test
    fun `超大数值输入不产生负数或溢出且战斗正常终止`() {
        val huge = listOf(
            DanmakuFighter(
                "h1",
                hp = Int.MAX_VALUE,
                attack = Int.MAX_VALUE,
                defense = Int.MAX_VALUE,
                comboAffinity = Int.MAX_VALUE,
            ),
        )
        val result = DanmakuBattle.battle(huge, huge, 7L, DanmakuBattleConfig(maxRounds = 5))
        assertTrue(result.rounds.isNotEmpty())
        result.rounds.forEach { round ->
            round.actions.forEach { action ->
                assertTrue(action.damage >= 0, "普攻伤害为负：$action")
                assertTrue(action.targetHpAfter >= 0, "目标血量为负：$action")
            }
            assertTrue(round.teamAHp >= 0 && round.teamBHp >= 0)
            assertTrue(round.teamAEnergy in 0..100 && round.teamBEnergy in 0..100)
        }
        assertTrue(result.teamARemainingHp >= 0 && result.teamBRemainingHp >= 0)
        assertTrue(result.comboTriggers.all { it.damage >= 0 })
    }

    @Test
    fun `零攻击双方打到回合上限判平局且不炸`() {
        val zeroAttack = listOf(
            DanmakuFighter("z1", hp = 100, attack = 0, defense = 0),
            DanmakuFighter("z2", hp = 100, attack = 0, defense = 0),
        )
        val result = DanmakuBattle.battle(zeroAttack, zeroAttack, 1L, DanmakuBattleConfig(maxRounds = 3))
        assertEquals(3, result.rounds.size)
        assertEquals(null, result.winner)
        assertTrue(result.maxRoundsReached)
        // 每队 2 名 100 血选手，队伍剩余总血 = 200（字段是队伍总和，不是单人血量）。
        assertEquals(200L, result.teamARemainingHp)
        assertEquals(200L, result.teamBRemainingHp)
        assertTrue(result.comboTriggers.isEmpty())
    }

    @Test
    fun `空队伍与非法选手被拒绝`() {
        assertFailsWith<IllegalArgumentException> { DanmakuBattle.battle(emptyList(), strongA, 1L) }
        assertFailsWith<IllegalArgumentException> { DanmakuBattle.battle(strongA, emptyList(), 1L) }
        assertFailsWith<IllegalArgumentException> {
            DanmakuBattle.battle(listOf(DanmakuFighter("x", hp = 0, attack = 1)), strongA, 1L)
        }
        assertFailsWith<IllegalArgumentException> {
            DanmakuBattle.battle(listOf(DanmakuFighter("x", hp = 1, attack = -1)), strongA, 1L)
        }
    }

    private companion object {
        /** 全面压制场景下 A 方胜率下限（契约要求阈值写进测试）。 */
        const val MIN_DOMINANT_WIN_RATE = 0.95
    }
}
