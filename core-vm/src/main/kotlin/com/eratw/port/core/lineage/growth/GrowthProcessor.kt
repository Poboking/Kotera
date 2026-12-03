package com.eratw.port.core.lineage.growth

import com.eratw.port.core.lineage.LineageEventSink
import com.eratw.port.core.lineage.LineageEvents
import com.eratw.port.core.lineage.LineageStage

/**
 * 家族子嗣成长处理器（`CONTRACT-HIMERA-W3` §2-L3.1）。
 *
 * 职责（高内聚：成长语义全部收敛在本包，壳层只做装配转发）：
 * 1. [stageFor]：年龄天数 → L0.1 [LineageStage] 四段映射；
 * 2. 四里程碑（抓周 day7 / 种族觉醒 day30 / 撞见 day44 / 成人礼 day45）经 [LineageEventSink] 各抛一次；
 * 3. 三维向量 `(body, mind, charm)` 按 [GrowthDailyConfig] 逐日推进；
 * 4. [converge]：八原型按 `score = 0.4 × maternal + 0.6 × (100 - distance)` 取最大；
 * 5. [encodePayload] / [decodePayload]：growth 状态真实序列化往返，供 L7.2 嵌进侧车段。
 *
 * 实例状态挂在 [states]（非静态可变全局）；非线程安全，宿主单线程使用。
 * 事件只描述事实（出生 / 阶段跃迁 / 里程碑），不决定演出；`chara` 语义 = 节点 id 的运行期映射，
 * 由装配层负责。
 */
class GrowthProcessor(
    private val sink: LineageEventSink,
    private val config: GrowthDailyConfig = GrowthDailyConfig.DEFAULT,
) {

    /** chara id → 成长状态（插入序，序列化稳定）。 */
    private val states = LinkedHashMap<Int, GrowthState>()

    /**
     * 注册一个子嗣并抛一次 [LineageEvents.BORN]（幂等标记持久化，重放不重复抛）。
     *
     * 初始 `lastDay = birthDay`、向量为零、阶段为婴儿；后续用 [advanceTo] 逐日推进。
     *
     * @throws IllegalArgumentException chara 重复或 birthDay 为负。
     */
    fun register(chara: Int, birthDay: Int): GrowthState {
        require(chara > 0) { "子嗣 id 必须为正数（实际 $chara）" }
        require(birthDay >= 0) { "出生日不能为负（实际 $birthDay）" }
        require(!states.containsKey(chara)) { "子嗣 $chara 已注册，不能重复 register" }
        val state = GrowthState(
            chara = chara,
            birthDay = birthDay,
            lastDay = birthDay,
            vector = GrowthVector.ZERO,
            adult = false,
            bornEmitted = false,
            firedMilestones = LinkedHashSet(),
            stage = GrowthStageRules.stageFor(0),
        )
        states[chara] = state
        if (!state.bornEmitted) {
            state.bornEmitted = true
            sink.emit(LineageEvents.BORN, state.chara, state.birthDay)
        }
        return state
    }

    /**
     * 把子嗣推进到 [targetDay]（游戏内绝对日）。
     *
     * 逐日处理 `lastDay+1..targetDay`：向量推进、阶段跃迁事件、命中里程碑事件。
     * **幂等**：`targetDay <= lastDay`（含重放同一天）直接返回当前状态，不重复抛事件；
     * 跳日推进（如 43→45）会补齐中间每一天，故跨档里程碑不会漏抛。
     */
    fun advanceTo(chara: Int, targetDay: Int): GrowthState {
        val state = requireState(chara)
        if (targetDay <= state.lastDay) return state
        var day = state.lastDay + 1
        while (day <= targetDay) {
            tickDay(state, day)
            day++
        }
        return state
    }

    /** 成人礼是否已完成（day45 事件后置真；之前恒 false，供 M2/M5 成年前置）。 */
    fun isAdult(chara: Int): Boolean = requireState(chara).adult

    /** 当前阶段快照。 */
    fun stageOf(chara: Int): LineageStage = requireState(chara).stage

    /** 当前三维向量快照。 */
    fun vectorOf(chara: Int): GrowthVector = requireState(chara).vector

    /** 八原型收敛（用该子嗣当前向量与给定母系权重）。 */
    fun converge(chara: Int, maternal: Int): ArchetypeMatch =
        ArchetypeConvergence.converge(requireState(chara).vector, maternal)

    /** 序列化全部子嗣成长状态（growth 段 payload，不含容器头；容器归 L7.2）。 */
    fun encodePayload(): ByteArray = GrowthPayload.encode(states.values)

    /** 测试 / 同包装配读取内部状态（只读用途；外部请用上面的查询方法）。 */
    internal fun stateOf(chara: Int): GrowthState = requireState(chara)

    private fun requireState(chara: Int): GrowthState =
        states[chara] ?: throw IllegalArgumentException("子嗣 $chara 未注册成长状态")

    private fun tickDay(state: GrowthState, day: Int) {
        val age = day - state.birthDay
        val stage = GrowthStageRules.stageFor(age)
        state.vector = state.vector.plus(config.deltaFor(stage))

        if (stage != state.stage) {
            state.stage = stage
            sink.emit(LineageEvents.STAGE, state.chara, stage.ordinal)
        }

        val milestone = GrowthStageRules.milestoneAt(age)
        if (milestone != null && !state.hasFired(milestone.day)) {
            state.firedMilestones.add(milestone.day)
            sink.emit(milestone.eventId, state.chara, age)
            if (milestone == GrowthMilestone.COMING_OF_AGE) {
                state.adult = true
            }
        }
        state.lastDay = day
    }

    companion object {
        /** 年龄天数 → 阶段（契约判据①；委托 [GrowthStageRules]，便于 `GrowthProcessor.stageFor` 静态调用）。 */
        fun stageFor(ageDays: Int): LineageStage = GrowthStageRules.stageFor(ageDays)

        /**
         * 从 growth payload 重建处理器（真实反序列化往返）。
         *
         * 恢复的状态**不再重放**出生 / 里程碑事件（标记位与已触发集合一并读回）；
         * 新处理器的事件出口由 [sink] 提供，供读档后的后续推进抛事件。
         */
        fun decodePayload(
            bytes: ByteArray,
            sink: LineageEventSink,
            config: GrowthDailyConfig = GrowthDailyConfig.DEFAULT,
        ): GrowthProcessor {
            val restored = GrowthPayload.decode(bytes)
            val processor = GrowthProcessor(sink, config)
            for (state in restored) {
                processor.states[state.chara] = state
            }
            return processor
        }
    }
}
