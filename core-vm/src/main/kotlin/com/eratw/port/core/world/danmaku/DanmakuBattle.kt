package com.eratw.port.core.world.danmaku

/**
 * 家族双打战斗结算（G3 danmaku，HIMERA-W2 契约 §3）。
 *
 * 纯 JVM、无渲染、无 Android 依赖；同一种子 + 同一输入必然得到逐回合相同的结果。
 * 战斗模型：
 * 1. 每回合先由 A 方存活选手依次普攻 B 方随机存活目标，再由 B 方反击（死者跳过）；
 * 2. 普攻结束后双方依次尝试合体技（条件见 [DanmakuComboRules]），合体技打向敌方当前血量最低者；
 * 3. 一方全灭立即结束；打到 [DanmakuBattleConfig.maxRounds] 仍未分胜负则按剩余总血量判胜，相等平局。
 *
 * 所有伤害 / 血量 / 能量均在 [Long] 域结算并钳制非负，`Int.MAX_VALUE` 级输入也不会溢出或产生负数。
 */
object DanmakuBattle {

    /** 合体技事件 id（只描述事实，演出与文案归 W2.5 / 文案表）。 */
    const val COMBO_ID = "danmaku.combo.double"

    /**
     * 执行一场双打战斗。
     *
     * @param teamA A 方选手列表（非空）。
     * @param teamB B 方选手列表（非空）。
     * @param seed 确定性随机种子；同 seed 同结果。
     * @param config 战斗参数，缺省见 [DanmakuBattleConfig]。
     */
    fun battle(
        teamA: List<DanmakuFighter>,
        teamB: List<DanmakuFighter>,
        seed: Long,
        config: DanmakuBattleConfig = DanmakuBattleConfig(),
    ): DanmakuBattleResult {
        require(teamA.isNotEmpty() && teamB.isNotEmpty()) { "双打队伍不能为空" }

        val state = BattleState(config, teamA, teamB, seed)
        var winner: DanmakuSide? = null
        for (round in 1..state.config.maxRounds) {
            winner = runRound(state, round)
            if (winner != null) break
        }
        val maxRoundsReached = winner == null
        if (maxRoundsReached) winner = winnerByHp(state.sideA, state.sideB)

        return DanmakuBattleResult(
            seed = seed,
            winner = winner,
            rounds = state.rounds,
            teamARemainingHp = state.sideA.totalHp(),
            teamBRemainingHp = state.sideB.totalHp(),
            teamAEnergy = state.sideA.energy,
            teamBEnergy = state.sideB.energy,
            comboTriggers = state.allCombos,
            maxRoundsReached = maxRoundsReached,
        )
    }

    /** 一回合的四个相位：A 普攻 → B 普攻 → A 合体 → B 合体，任一相位打空即定胜并收尾。 */
    private fun runRound(state: BattleState, round: Int): DanmakuSide? {
        val actions = ArrayList<DanmakuFighterAction>()
        val combos = ArrayList<DanmakuComboTrigger>()
        var winner: DanmakuSide? = null

        if (winner == null) {
            attackPhase(state, state.sideA, state.sideB, round, actions)
            winner = defeated(state.sideB, DanmakuSide.A)
        }
        if (winner == null) {
            attackPhase(state, state.sideB, state.sideA, round, actions)
            winner = defeated(state.sideA, DanmakuSide.B)
        }
        if (winner == null) {
            recordCombo(state, tryCombo(state, state.sideA, state.sideB, round), combos)
            winner = defeated(state.sideB, DanmakuSide.A)
        }
        if (winner == null) {
            recordCombo(state, tryCombo(state, state.sideB, state.sideA, round), combos)
            winner = defeated(state.sideA, DanmakuSide.B)
        }

        state.rounds += buildRound(round, actions, combos, state.sideA, state.sideB)
        return winner
    }

    private fun defeated(team: RuntimeTeam, side: DanmakuSide): DanmakuSide? =
        if (team.hasAlive()) null else side

    private fun winnerByHp(sideA: RuntimeTeam, sideB: RuntimeTeam): DanmakuSide? {
        val hpA = sideA.totalHp()
        val hpB = sideB.totalHp()
        return when {
            hpA > hpB -> DanmakuSide.A
            hpB > hpA -> DanmakuSide.B
            else -> null
        }
    }

    private fun recordCombo(
        state: BattleState,
        trigger: DanmakuComboTrigger?,
        combos: MutableList<DanmakuComboTrigger>,
    ) {
        if (trigger != null) {
            combos += trigger
            state.allCombos += trigger
        }
    }

    private fun buildRound(
        round: Int,
        actions: List<DanmakuFighterAction>,
        combos: List<DanmakuComboTrigger>,
        sideA: RuntimeTeam,
        sideB: RuntimeTeam,
    ): DanmakuRound = DanmakuRound(
        round = round,
        actions = actions,
        combos = combos,
        teamAHp = sideA.totalHp(),
        teamBHp = sideB.totalHp(),
        teamAEnergy = sideA.energy,
        teamBEnergy = sideB.energy,
    )

    /** 一方存活选手依次普攻；目标在敌方存活者中均匀随机，伤害与能量全部钳制非负。 */
    private fun attackPhase(
        state: BattleState,
        attacker: RuntimeTeam,
        defender: RuntimeTeam,
        round: Int,
        out: MutableList<DanmakuFighterAction>,
    ) {
        for (fighter in attacker.fighters) {
            if (fighter.alive) {
                val targets = defender.aliveFighters()
                if (targets.isEmpty()) break

                val target = targets[state.rng.nextInt(targets.size)]
                val config = state.config
                val permille = config.variancePermilleMin +
                    state.rng.nextInt(config.variancePermilleMax - config.variancePermilleMin + 1)
                val rawDamage = fighter.def.attack.toLong() * permille / PERMILLE_BASE -
                    target.def.defense.toLong() * config.defenseFactorPermille / PERMILLE_BASE
                // 零攻击不造成伤害；正攻击即使被高防压到负数也保底 minDamage（擦伤）。
                val damage = if (fighter.def.attack <= 0) {
                    0L
                } else {
                    maxOf(config.minDamage, rawDamage)
                }

                target.hp = (target.hp - damage).coerceAtLeast(0L)
                val gainedEnergy = (damage / config.energyPerDamageDivisor).toInt()
                attacker.energy = (attacker.energy + gainedEnergy).coerceAtMost(config.comboEnergyRequired)

                out += DanmakuFighterAction(
                    round = round,
                    side = attacker.side,
                    attackerId = fighter.def.id,
                    targetId = target.def.id,
                    damage = damage,
                    targetHpAfter = target.hp,
                )
            }
        }
    }

    /** 按 [DanmakuComboRules] 判定并释放合体技；不满足返回 null。 */
    private fun tryCombo(
        state: BattleState,
        team: RuntimeTeam,
        enemy: RuntimeTeam,
        round: Int,
    ): DanmakuComboTrigger? {
        val config = state.config
        val evaluation = DanmakuComboRules.evaluate(
            state = DanmakuComboState(
                aliveCount = team.aliveFighters().size,
                energy = team.energy,
                synergy = team.synergy(),
                lastTriggerRound = team.lastComboRound,
            ),
            enemyAlive = enemy.hasAlive(),
            round = round,
            config = config,
        )
        // 目标 = 敌方当前血量最低者；同血取选手列表靠前（minByOrNull 保证首个最小），确定性。
        val target = if (evaluation.eligible) enemy.aliveFighters().minByOrNull { it.hp } else null
        if (target == null) return null

        val attackSum = team.aliveFighters().sumOf { it.def.attack.toLong() }
        val synergyBonus = team.synergy().toLong()
        val damage = maxOf(
            config.minDamage,
            attackSum * config.comboDamageMultiplierPermille / PERMILLE_BASE + synergyBonus,
        )

        target.hp = (target.hp - damage).coerceAtLeast(0L)
        val energyBefore = team.energy
        team.energy = 0
        team.lastComboRound = round

        return DanmakuComboTrigger(
            round = round,
            side = team.side,
            comboId = COMBO_ID,
            targetId = target.def.id,
            damage = damage,
            energyBefore = energyBefore,
        )
    }

    private const val PERMILLE_BASE = 1000L

    /** 一场战斗的全部可变状态：读档无关，仅存活在本次调用内（无静态全局）。 */
    private class BattleState(
        config: DanmakuBattleConfig,
        teamA: List<DanmakuFighter>,
        teamB: List<DanmakuFighter>,
        seed: Long,
    ) {
        val config: DanmakuBattleConfig = config
        val rng = DanmakuRng(seed)
        val sideA = RuntimeTeam(DanmakuSide.A, teamA.map { RuntimeFighter(it, it.hp.toLong()) })
        val sideB = RuntimeTeam(DanmakuSide.B, teamB.map { RuntimeFighter(it, it.hp.toLong()) })
        val rounds = ArrayList<DanmakuRound>()
        val allCombos = ArrayList<DanmakuComboTrigger>()
    }

    /** 战斗运行期队伍：选手血量可变，能量与合体冷却挂在实例上（无静态全局）。 */
    private class RuntimeTeam(
        val side: DanmakuSide,
        val fighters: List<RuntimeFighter>,
    ) {
        var energy: Int = 0
        var lastComboRound: Int? = null

        fun hasAlive(): Boolean = fighters.any { it.alive }

        fun aliveFighters(): List<RuntimeFighter> = fighters.filter { it.alive }

        fun totalHp(): Long = fighters.sumOf { it.hp.coerceAtLeast(0L) }

        fun synergy(): Int = aliveFighters().sumOf { it.def.comboAffinity }
    }

    private class RuntimeFighter(
        val def: DanmakuFighter,
        var hp: Long,
    ) {
        val alive: Boolean get() = hp > 0L
    }
}

/**
 * 顶层便捷入口：`battle(teamA, teamB, seed)`。
 * 语义与 [DanmakuBattle.battle] 完全一致，供 W2.5 装配或测试按契约签名直接调用。
 */
fun battle(
    teamA: List<DanmakuFighter>,
    teamB: List<DanmakuFighter>,
    seed: Long,
    config: DanmakuBattleConfig = DanmakuBattleConfig(),
): DanmakuBattleResult = DanmakuBattle.battle(teamA, teamB, seed, config)
