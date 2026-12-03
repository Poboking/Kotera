package com.eratw.port.core.world.ecology

/**
 * 生态事件选取器（G5 ecology，CONTRACT-HIMERA-W2.md §3）。
 *
 * 选取流水线：**过滤 → 冷却 → 加权抽样 → 记录冷却**。
 * - 过滤：[EventDef.filter] 对 [EcologyContext] 判 true；过滤器抛异常按该事件不满足处理（fail-closed）。
 * - 冷却：距上次选中不足 [EventDef.cooldownTurns] 回合的事件出局；`cooldownTurns = 0` 恒就绪。
 * - 加权：候选权重之和为 0（空池 / 全被过滤 / 全冷却 / 全零权重）时返回 null，不抛异常。
 *
 * 冷却状态是选取器实例上的可变状态（无静态全局）；同一种子 + 同一上下文序列可复现同一选取序列。
 * 纯 JVM，无渲染、无 Android 依赖。
 */
class EcologyPicker(
    events: List<EventDef>,
    seed: Long = DEFAULT_SEED,
) {
    private val events: List<EventDef> = events.toList()
    private val rng = EcologyRng(seed)
    private val lastPickedTurn = HashMap<String, Long>()

    /**
     * 按当前上下文选取一个事件；无可用事件时返回 null。
     * 选中后立即把该事件的冷却时钟记为 [EcologyContext.turn]。
     */
    fun pick(context: EcologyContext): EventDef? {
        val eligible = eligibleEvents(context)
        val totalWeight = eligible.sumOf { it.weight }
        if (eligible.isEmpty() || totalWeight <= 0.0) return null

        var roll = rng.nextDouble() * totalWeight
        // 浮点累计误差兜底：循环未命中时取最后一个候选（理论上不会发生）。
        var selected = eligible.last()
        for (event in eligible) {
            roll -= event.weight
            if (roll < 0.0) {
                selected = event
                break
            }
        }
        lastPickedTurn[selected.id] = context.turn
        return selected
    }

    /**
     * 当前上下文下通过过滤与冷却、且权重为正的候选事件（按构造顺序）。
     * 暴露给测试与 W2.5 装配做逐条核验；[pick] 内部复用同一口径。
     */
    fun eligibleEvents(context: EcologyContext): List<EventDef> = events.filter { event ->
        event.weight > 0.0 && passesFilter(event, context) && cooldownReady(event, context.turn)
    }

    /** 清空全部冷却记录（读档续算 / 新会话重置用）。 */
    fun resetCooldowns() {
        lastPickedTurn.clear()
    }

    private fun passesFilter(event: EventDef, context: EcologyContext): Boolean =
        try {
            event.filter.matches(context)
        } catch (_: RuntimeException) {
            // 过滤器自身出错不得炸掉整个事件池：该事件本轮按不满足跳过。
            false
        }

    private fun cooldownReady(event: EventDef, turn: Long): Boolean {
        val last = lastPickedTurn[event.id] ?: return true
        // 时钟回退（读档后 turn 从 0 重启）视为新会话，冷却重新就绪。
        return if (turn < last) true else turn - last >= event.cooldownTurns
    }

    companion object {
        /** 缺省随机种子（固定值，保证权重拟合测试可复现）。 */
        const val DEFAULT_SEED = 0xEC0L
    }
}
