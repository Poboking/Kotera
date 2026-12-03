package com.eratw.port.core.mech.bodystate

import java.util.Collections
import java.util.EnumMap

/**
 * 单个角色的身体状态机（M6 bodystate）。
 *
 * 职责边界（AGENTS §2 铁律 11）：
 * - 四个可恢复身体状态（[BodyState.DRUNK]/[BodyState.FATIGUE]/[BodyState.BOUND]/[BodyState.DAZED]）
 *   的强度账本、互斥激活、逐回合恢复；
 * - [BodyState.EXPOSED_CLOTH] 不存独立强度，由 [clothing] 衣物掩码派生（掩码非零即激活）；
 * - 衣物掩码的位操作委托 [ClothingMask]，互斥判定经其 guard 回调回到本类的 [checkClothingMutex]。
 *
 * 本类是纯 JVM 状态对象：不碰 Android、不碰 `kotlin.random`、不持有静态可变全局；
 * 本机制不需要随机流。所有越界输入一律抛异常 fail-closed，不做静默钳制。
 *
 * @param config 恢复曲线与强度上限配置，缺省见 [BodyStateConfig.DEFAULT_RECOVERY]。
 */
class BodyStateMachine(
    private val config: BodyStateConfig = BodyStateConfig(),
) {
    /** 四个由强度账本管理的身体状态；EXPOSED_CLOTH 走衣物掩码派生。 */
    private val strengths = EnumMap<BodyState, Int>(BodyState::class.java)

    /** 衣物层位掩码；落值前经 [checkClothingMutex] 做互斥校验。 */
    val clothing: ClothingMask = ClothingMask { candidate -> checkClothingMutex(candidate) }

    /** 本机器的强度上限（读档校验用）。 */
    val maxStrength: Int get() = config.maxStrength

    /**
     * 激活（或刷新）一个身体状态。
     *
     * @param state 目标状态；[BodyState.EXPOSED_CLOTH] 不允许直接激活（它由衣物掩码驱动）。
     * @param strength 强度，必须在 `1..config.maxStrength`；0 请走 [deactivate]。
     * @throws IllegalArgumentException 状态非法或强度越界。
     * @throws IllegalStateException 与已激活状态命中互斥表。
     */
    fun activate(state: BodyState, strength: Int) {
        require(state != BodyState.EXPOSED_CLOTH) {
            "EXPOSED_CLOTH 由衣物掩码驱动，请用 clothing.setLayer/setRaw"
        }
        require(strength in ACTIVATE_MIN..config.maxStrength) {
            "身体状态强度越界：$state=$strength（允许 $ACTIVATE_MIN..${config.maxStrength}）"
        }
        val conflict = BodyMutexTable.conflictWith(state, activeStates())
        if (conflict != null) {
            error("状态互斥：$state 与已激活的 $conflict 不可并存")
        }
        strengths[state] = strength
    }

    /** 解除状态：身体状态清强度；[BodyState.EXPOSED_CLOTH] 等价于全部穿衣（清衣物掩码）。 */
    fun deactivate(state: BodyState) {
        if (state == BodyState.EXPOSED_CLOTH) {
            clothing.clear()
        } else {
            strengths.remove(state)
        }
    }

    /** 取状态当前强度；未激活返回 0。EXPOSED_CLOTH 在掩码非零时返回配置上限。 */
    fun strength(state: BodyState): Int = when (state) {
        BodyState.EXPOSED_CLOTH -> if (clothing.raw() != 0) config.maxStrength else 0
        else -> strengths[state] ?: 0
    }

    /** 状态是否激活（强度 > 0；EXPOSED_CLOTH 看掩码）。 */
    fun isActive(state: BodyState): Boolean = strength(state) > 0

    /** 当前全部激活状态（含由掩码派生的 EXPOSED_CLOTH），返回只读集合。 */
    fun activeStates(): Set<BodyState> {
        val result = LinkedHashSet<BodyState>()
        strengths.forEach { (state, value) -> if (value > 0) result.add(state) }
        if (clothing.raw() != 0) result.add(BodyState.EXPOSED_CLOTH)
        return Collections.unmodifiableSet(result)
    }

    /**
     * 推进 [turns] 个回合的恢复曲线（默认 1 回合）。
     *
     * 对四个身体状态按 `rate * turns` 线性衰减，归零即移除；BOUND 等 rate=0 的状态不变；
     * 衣物掩码不随回合变化（只能由穿衣/脱衣动作改变）。
     *
     * @throws IllegalArgumentException turns 为负。
     */
    fun tickTurn(turns: Int = DEFAULT_TURN_STEPS) {
        require(turns >= 0) { "回合计数不能为负：$turns" }
        if (turns == 0) return
        BODILY_STATES.forEach { state ->
            val current = strengths[state] ?: return@forEach
            if (current <= 0) return@forEach
            val rate = config.recoveryPerTurn[state] ?: 0
            val remaining = if (rate <= 0) {
                current
            } else {
                maxOf(0L, current.toLong() - rate.toLong() * turns.toLong()).toInt()
            }
            if (remaining <= 0) strengths.remove(state) else strengths[state] = remaining
        }
    }

    /**
     * 纯函数预览：当前状态经过 [turns] 回合后的强度（不修改本机）。
     * EXPOSED_CLOTH 不随回合恢复，恒返回当前派生强度。
     *
     * @throws IllegalArgumentException turns 为负。
     */
    fun strengthAfter(state: BodyState, turns: Int): Int {
        require(turns >= 0) { "回合计数不能为负：$turns" }
        return when {
            state == BodyState.EXPOSED_CLOTH -> strength(state)
            else -> {
                val current = strengths[state] ?: 0
                val rate = config.recoveryPerTurn[state] ?: 0
                if (rate <= 0) {
                    current
                } else {
                    maxOf(0L, current.toLong() - rate.toLong() * turns.toLong()).toInt()
                }
            }
        }
    }

    /** 衣物掩码落值前的互斥校验（候选掩码非零时查 EXPOSED_CLOTH 与身体状态的冲突）。 */
    private fun checkClothingMutex(candidateMask: Int) {
        if (candidateMask == 0) return
        val conflict = BodyMutexTable.conflictWith(BodyState.EXPOSED_CLOTH, bodilyActiveStates())
        if (conflict != null) {
            error("状态互斥：EXPOSED_CLOTH 与已激活的 $conflict 不可并存")
        }
    }

    /** 仅四个身体状态的当前激活集合（衣物互斥校验用，不含派生的 EXPOSED_CLOTH）。 */
    private fun bodilyActiveStates(): Set<BodyState> {
        val result = LinkedHashSet<BodyState>()
        strengths.forEach { (state, value) -> if (value > 0) result.add(state) }
        return result
    }

    companion object {
        /** 激活强度下限（0 不是合法激活值）。 */
        const val ACTIVATE_MIN = 1

        /** [tickTurn] 缺省推进回合数。 */
        const val DEFAULT_TURN_STEPS = 1

        /** 四个由强度账本管理的状态（枚举声明序即编码序）。 */
        val BODILY_STATES: List<BodyState> = listOf(
            BodyState.DRUNK,
            BodyState.FATIGUE,
            BodyState.BOUND,
            BodyState.DAZED,
        )
    }
}
