package com.eratw.port.core.mech.bodystate

/**
 * 身体状态枚举（M6 bodystate，`CONTRACT-HIMERA-W2.md` §3-M6）。
 *
 * 每个状态占一个持久化状态位（[bit]），状态位掩码与互斥表、存档段共用同一套位定义。
 * 状态本身只描述「身体/衣物层」事实，不实现任何玩法演出；恢复曲线见 [BodyStateMachine]。
 */
enum class BodyState {
    /** 醉酒：强度随回合自然回落（默认每回合 -10）。 */
    DRUNK,

    /** 疲劳：强度随回合自然回落（默认每回合 -6）。 */
    FATIGUE,

    /** 束缚：默认不随回合自然恢复（rate=0），只能由上层解除。 */
    BOUND,

    /** 眩晕：强度随回合较快回落（默认每回合 -18）。 */
    DAZED,

    /** 衣物暴露：由衣物层位掩码驱动（掩码非零即激活），不随回合自然恢复。 */
    EXPOSED_CLOTH,
    ;

    /** 状态位（`1 shl ordinal`）；枚举声明序即状态位序，避免在构造参数里写魔法数字。 */
    val bit: Int get() = 1 shl ordinal
}

/**
 * 衣物层位枚举：掩码中某位置 1 表示该层处于「暴露/被脱去」状态。
 *
 * 位定义供渲染层（W3 接线，本路不碰 render）只读取用；本包只负责置位/清位/查询与持久化。
 */
enum class ClothingLayer {
    /** 上衣。 */
    TOP,

    /** 下装。 */
    BOTTOM,

    /** 内衣。 */
    UNDERWEAR,

    /** 鞋袜。 */
    SOCKS,

    /** 配饰（帽/饰件等）。 */
    ACCESSORY,
    ;

    /** 层位（`1 shl ordinal`）；枚举声明序即位序，与 [ClothingMask.VALID_LAYER_MASK] 同源。 */
    val bit: Int get() = 1 shl ordinal
}

/**
 * 身体状态互斥表（写死在代码里，逐对测试见 `BodyMutexTableTest`）。
 *
 * 表为对称的「不可并存状态对」集合：[areExclusive] 对任意顺序返回同一结论。
 *
 * 当前在册规则（契约 §3-M6 点名）：
 * - `DRUNK` 与 `BOUND` **互斥**：醉酒与束缚不允许同时激活；
 * - `BOUND` 与 `DAZED` **可并存**（契约点名的正向例）；
 * - 其余状态对默认允许并存（含 `DRUNK` 与 `FATIGUE`、`DRUNK` 与 `DAZED`、
 *   `EXPOSED_CLOTH` 与任意身体状态）。
 *
 * W2 只落原语与契约点名的表；后续若要新增互斥对，只改本对象的 [EXCLUSIVE_PAIRS]，
 * 并在 `BodyMutexTableTest` 补对应逐对断言，不在调用方散落判断。
 */
object BodyMutexTable {
    /** 互斥对集合；每对用无序集合存储，查询时不关心参数顺序。 */
    private val EXCLUSIVE_PAIRS: Set<Set<BodyState>> = setOf(
        setOf(BodyState.DRUNK, BodyState.BOUND),
    )

    /** 两个状态是否互斥（自身与自身不算互斥）。 */
    fun areExclusive(a: BodyState, b: BodyState): Boolean =
        a != b && EXCLUSIVE_PAIRS.any { pair -> a in pair && b in pair }

    /**
     * 返回 [state] 与当前已激活状态中第一个互斥的状态；无冲突返回 null。
     * 激活路径统一走这里，避免每个调用点自己记得查表（高内聚，AGENTS §2 铁律 11）。
     */
    fun conflictWith(state: BodyState, active: Collection<BodyState>): BodyState? =
        active.firstOrNull { other -> areExclusive(state, other) }

    /**
     * 存档读入后的一致性校验：已激活状态集合里若出现互斥对则 fail-closed 抛异常，
     * 不静默丢弃其中一个状态。
     */
    fun validateConsistency(active: Collection<BodyState>) {
        val activeSet = active.toSet()
        EXCLUSIVE_PAIRS.forEach { pair ->
            if (pair.all { it in activeSet }) {
                error("存档身体状态互斥冲突：$pair 不可并存")
            }
        }
    }
}
