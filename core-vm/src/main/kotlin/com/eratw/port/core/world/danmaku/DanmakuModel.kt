package com.eratw.port.core.world.danmaku

/** 千分比单位：1000 = 1.0 倍。 */
private const val PERMILLE_UNIT = 1000

/** 攻击波动倍率合法上界：10000 = 10 倍封顶（默认上限 1150 = 1.15 倍刻意高于 1.0）。 */
private const val VARIANCE_BOUND = 10000

/** 双打阵营。 */
enum class DanmakuSide {
    A,
    B,
}

/**
 * 双打选手的纯数值描述（无渲染、无 Android 依赖）。
 *
 * 所有战斗数值以 [Int] 入参、内部转 [Long] 结算，避免 `Int.MAX_VALUE` 级输入在乘算时溢出；
 * 构造期拒绝负值与零血选手（零血不允许进场，避免「死人出手」的歧义）。
 *
 * @param comboAffinity 合体契合度（0..100 量级），存活选手之和参与合体技门槛与伤害加成。
 */
data class DanmakuFighter(
    val id: String,
    val hp: Int,
    val attack: Int,
    val defense: Int = 0,
    val speed: Int = 0,
    val comboAffinity: Int = 0,
) {
    init {
        require(id.isNotBlank()) { "选手 id 不能为空" }
        require(hp > 0) { "选手 hp 必须为正：$id" }
        require(attack >= 0 && defense >= 0 && speed >= 0 && comboAffinity >= 0) {
            "选手数值不得为负：$id"
        }
    }
}

/**
 * 战斗参数表（全部带缺省值，测试可逐项覆盖）。
 *
 * @param maxRounds 回合上限；到上限仍未分胜负时按剩余总血量判胜，相等为平局。
 * @param variancePermilleMin 攻击波动下限（千分比，850 = 0.85）。
 * @param variancePermilleMax 攻击波动上限（千分比，1150 = 1.15）。
 * @param defenseFactorPermille 防御折算系数（千分比，500 = 防御的一半抵伤）。
 * @param minDamage 攻击大于 0 时的保底伤害（擦伤），保证高防目标也会被磨血。
 * @param energyPerDamageDivisor 每造成多少点伤害积累 1 点合体能量（默认 10）。
 * @param comboEnergyRequired 合体技能量门槛（默认 100）。
 * @param comboSynergyRequired 合体技存活选手契合度之和门槛（默认 60）。
 * @param comboCooldownRounds 同一阵营两次合体技之间的最小回合间隔（默认 3）。
 * @param comboMinParticipants 合体技所需最少存活人数（双打默认 2）。
 * @param comboDamageMultiplierPermille 合体技伤害相对存活攻击总和的倍率（千分比，1800 = 1.8 倍）。
 * @param comboEnabled 合体技总开关；关闭时 [DanmakuComboRules] 恒判 [DanmakuComboCondition.DISABLED]。
 */
data class DanmakuBattleConfig(
    val maxRounds: Int = 80,
    val variancePermilleMin: Int = 850,
    val variancePermilleMax: Int = 1150,
    val defenseFactorPermille: Int = 500,
    val minDamage: Long = 1L,
    val energyPerDamageDivisor: Long = 10L,
    val comboEnergyRequired: Int = 100,
    val comboSynergyRequired: Int = 60,
    val comboCooldownRounds: Int = 3,
    val comboMinParticipants: Int = 2,
    val comboDamageMultiplierPermille: Int = 1800,
    val comboEnabled: Boolean = true,
) {
    init {
        require(maxRounds >= 1) { "maxRounds 必须 >= 1" }
        require(variancePermilleMin in 0..VARIANCE_BOUND && variancePermilleMax in 0..VARIANCE_BOUND) {
            "攻击波动千分比必须在 0..$VARIANCE_BOUND"
        }
        require(variancePermilleMin <= variancePermilleMax) { "波动下限不得大于上限" }
        require(defenseFactorPermille in 0..PERMILLE_UNIT) {
            "防御折算千分比必须在 0..$PERMILLE_UNIT"
        }
        require(minDamage >= 0) { "保底伤害不得为负" }
        require(energyPerDamageDivisor >= 1) { "能量除数必须 >= 1" }
        require(comboEnergyRequired >= 1) { "合体能量门槛必须 >= 1" }
        require(comboSynergyRequired >= 0) { "合体契合门槛不得为负" }
        require(comboCooldownRounds >= 0) { "合体冷却不得为负" }
        require(comboMinParticipants >= 1) { "合体最少人数必须 >= 1" }
        require(comboDamageMultiplierPermille >= 0) { "合体倍率不得为负" }
    }
}

/** 合体技不满足的条件枚举（逐条对应 [DanmakuComboRules.evaluate] 的失败原因）。 */
enum class DanmakuComboCondition {
    /** 合体技总开关关闭。 */
    DISABLED,

    /** 存活人数不足（双打合体需要两人在场）。 */
    MIN_PARTICIPANTS,

    /** 合体能量不足。 */
    ENERGY,

    /** 存活选手契合度之和不足。 */
    SYNERGY,

    /** 处于合体冷却回合内。 */
    COOLDOWN,

    /** 场上没有存活敌方目标。 */
    TARGET_AVAILABLE,
}

/**
 * 合体技判定用的阵营瞬时状态（由战斗引擎每回合组装，测试也可直接构造）。
 *
 * @param lastTriggerRound 本阵营上一次合体技所在回合；null = 从未释放。
 */
data class DanmakuComboState(
    val aliveCount: Int,
    val energy: Int,
    val synergy: Int,
    val lastTriggerRound: Int?,
)

/** 合体技判定结果：[eligible] 为 true 时 [failedConditions] 必为空。 */
data class DanmakuComboEvaluation(
    val eligible: Boolean,
    val failedConditions: List<DanmakuComboCondition>,
)

/** 一次普通攻击动作的回合记录。 */
data class DanmakuFighterAction(
    val round: Int,
    val side: DanmakuSide,
    val attackerId: String,
    val targetId: String,
    val damage: Long,
    val targetHpAfter: Long,
)

/** 一次合体技释放记录。 */
data class DanmakuComboTrigger(
    val round: Int,
    val side: DanmakuSide,
    val comboId: String,
    val targetId: String,
    val damage: Long,
    val energyBefore: Int,
)

/** 一个回合的完整序列：双方普攻动作 + 本回合合体技（每侧至多一次）+ 回合末双方血量/能量。 */
data class DanmakuRound(
    val round: Int,
    val actions: List<DanmakuFighterAction>,
    val combos: List<DanmakuComboTrigger>,
    val teamAHp: Long,
    val teamBHp: Long,
    val teamAEnergy: Int,
    val teamBEnergy: Int,
)

/**
 * 一场双打战斗的确定性结算结果。
 *
 * @param winner 胜方；null 表示打到回合上限且剩余总血量相等的平局。
 * @param maxRoundsReached 是否因回合上限终止（而非一方被全歼）。
 */
data class DanmakuBattleResult(
    val seed: Long,
    val winner: DanmakuSide?,
    val rounds: List<DanmakuRound>,
    val teamARemainingHp: Long,
    val teamBRemainingHp: Long,
    val teamAEnergy: Int,
    val teamBEnergy: Int,
    val comboTriggers: List<DanmakuComboTrigger>,
    val maxRoundsReached: Boolean,
)
