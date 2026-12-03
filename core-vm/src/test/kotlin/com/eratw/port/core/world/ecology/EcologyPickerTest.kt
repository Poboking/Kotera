package com.eratw.port.core.world.ecology

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * G5 ecology 事件池判据（CONTRACT-HIMERA-W2.md §3 G5）：
 * ① 权重拟合；② 冷却期内不出；③ 过滤条件逐条；④ 空池返回 null 不炸。
 */
class EcologyPickerTest {

    private val forestContext = EcologyContext(place = "forest", timeSlot = "night", present = listOf("hero"))

    @Test
    fun `空事件池返回 null 不炸`() {
        val picker = EcologyPicker(emptyList(), seed = 1L)
        assertNull(picker.pick(forestContext))
        assertNull(picker.pick(EcologyContext()))
    }

    @Test
    fun `全部被过滤器排除时返回 null`() {
        val picker = EcologyPicker(
            listOf(EventDef("e1", weight = 1.0, filter = { false })),
            seed = 1L,
        )
        assertNull(picker.pick(forestContext))
    }

    @Test
    fun `全部零权重时返回 null`() {
        val picker = EcologyPicker(
            listOf(EventDef("z1", weight = 0.0), EventDef("z2", weight = 0.0)),
            seed = 1L,
        )
        assertNull(picker.pick(forestContext))
    }

    @Test
    fun `零权重事件永不被选中且不参与总权重`() {
        val picker = EcologyPicker(
            listOf(
                EventDef("zero", weight = 0.0),
                EventDef("one", weight = 1.0),
            ),
            seed = 42L,
        )
        repeat(200) { i ->
            val picked = picker.pick(EcologyContext(turn = i.toLong()))
            assertEquals("one", picked?.id)
        }
    }

    @Test
    fun `权重拟合 1比3比1 在两万次抽样内落在容差带`() {
        val events = listOf(
            EventDef("w1", weight = 1.0),
            EventDef("w3", weight = 3.0),
            EventDef("w1b", weight = 1.0),
        )
        val picker = EcologyPicker(events, seed = 20261202L)
        val counts = HashMap<String, Int>()
        val samples = 20_000
        for (i in 0 until samples) {
            val picked = picker.pick(EcologyContext(turn = i.toLong()))
            checkNotNull(picked)
            counts[picked.id] = (counts[picked.id] ?: 0) + 1
        }
        val p1 = (counts["w1"] ?: 0).toDouble() / samples
        val p3 = (counts["w3"] ?: 0).toDouble() / samples
        val p1b = (counts["w1b"] ?: 0).toDouble() / samples
        assertTrue(kotlin.math.abs(p1 - 0.2) <= WEIGHT_TOLERANCE, "w1 频率=$p1 偏离 0.2")
        assertTrue(kotlin.math.abs(p3 - 0.6) <= WEIGHT_TOLERANCE, "w3 频率=$p3 偏离 0.6")
        assertTrue(kotlin.math.abs(p1b - 0.2) <= WEIGHT_TOLERANCE, "w1b 频率=$p1b 偏离 0.2")
        assertTrue((counts["w3"] ?: 0) > 2 * (counts["w1"] ?: 0), "3 权重事件应约为 1 权重的 3 倍")
    }

    @Test
    fun `冷却期内不出 且到回合边界恢复`() {
        val picker = EcologyPicker(
            listOf(EventDef("cd", weight = 1.0, cooldownTurns = 5)),
            seed = 7L,
        )
        assertEquals("cd", picker.pick(EcologyContext(turn = 0L))?.id)
        // 第 1..4 回合处于冷却（差 1..4 < 5），唯一事件不可选 ⇒ null。
        for (turn in 1L..4L) {
            assertNull(picker.pick(EcologyContext(turn = turn)), "第 $turn 回合不应选出冷却中的事件")
        }
        // 第 5 回合差 5 >= 5，冷却结束。
        assertEquals("cd", picker.pick(EcologyContext(turn = 5L))?.id)
    }

    @Test
    fun `冷却窗口内其他事件可补位 窗口外恢复主事件`() {
        // F 只在第 1..4 回合可被过滤放行：t0 只有 E 可选；t1..4 E 冷却、F 补位；t5 F 被过滤、E 恢复。
        val picker = EcologyPicker(
            listOf(
                EventDef("E", weight = 1.0, cooldownTurns = 5),
                EventDef("F", weight = 1.0, cooldownTurns = 0, filter = { it.turn in 1L..4L }),
            ),
            seed = 11L,
        )
        val sequence = (0L..5L).map { turn -> picker.pick(EcologyContext(turn = turn))?.id }
        assertEquals(listOf("E", "F", "F", "F", "F", "E"), sequence)
    }

    @Test
    fun `过滤器逐条 地点时段在场者最近事件`() {
        // 地点
        val placePicker = EcologyPicker(
            listOf(EventDef("forest-only", 1.0, filter = { it.place == "forest" })),
            seed = 1L,
        )
        assertEquals("forest-only", placePicker.pick(EcologyContext(place = "forest"))?.id)
        assertNull(placePicker.pick(EcologyContext(place = "town")))

        // 时段
        val slotPicker = EcologyPicker(
            listOf(EventDef("night-only", 1.0, filter = { it.timeSlot == "night" })),
            seed = 1L,
        )
        assertEquals("night-only", slotPicker.pick(EcologyContext(timeSlot = "night"))?.id)
        assertNull(slotPicker.pick(EcologyContext(timeSlot = "morning")))

        // 在场者
        val presentPicker = EcologyPicker(
            listOf(EventDef("hero-present", 1.0, filter = { "hero" in it.present })),
            seed = 1L,
        )
        assertEquals("hero-present", presentPicker.pick(EcologyContext(present = listOf("hero", "npc")))?.id)
        assertNull(presentPicker.pick(EcologyContext(present = listOf("npc"))))

        // 最近事件防重复：最近一次就是自己时排除；无历史或最近是别的事件时放行。
        val recentPicker = EcologyPicker(
            listOf(EventDef("repeat-guard", 1.0, filter = { it.recentEvents.firstOrNull() != "repeat-guard" })),
            seed = 1L,
        )
        assertNull(recentPicker.pick(EcologyContext(recentEvents = listOf("repeat-guard", "other"))))
        assertEquals("repeat-guard", recentPicker.pick(EcologyContext(recentEvents = emptyList()))?.id)
        assertEquals("repeat-guard", recentPicker.pick(EcologyContext(recentEvents = listOf("other")))?.id)
    }

    @Test
    fun `组合过滤为 AND 任一条件违反即排除`() {
        val picker = EcologyPicker(
            listOf(
                EventDef(
                    "combo",
                    weight = 1.0,
                    filter = { ctx ->
                        ctx.place == "forest" &&
                            ctx.timeSlot == "night" &&
                            "hero" in ctx.present &&
                            ctx.recentEvents.firstOrNull() != "combo"
                    },
                ),
            ),
            seed = 1L,
        )
        assertEquals("combo", picker.pick(forestContext)?.id)
        assertNull(picker.pick(forestContext.copy(place = "town")))
        assertNull(picker.pick(forestContext.copy(timeSlot = "day")))
        assertNull(picker.pick(forestContext.copy(present = listOf("nobody"))))
        assertNull(picker.pick(forestContext.copy(recentEvents = listOf("combo"))))
    }

    @Test
    fun `同 seed 同上下文序列产生相同选取序列`() {
        val events = listOf(
            EventDef("a", weight = 2.0, cooldownTurns = 1),
            EventDef("b", weight = 1.0, cooldownTurns = 0),
            EventDef("c", weight = 3.0, filter = { it.place == "forest" }),
        )
        val contexts = (0L..30L).map { turn ->
            EcologyContext(
                place = if (turn % 2 == 0L) "forest" else "town",
                timeSlot = if (turn % 3 == 0L) "night" else "day",
                present = listOf("hero"),
                recentEvents = if (turn > 0L) listOf("a") else emptyList(),
                turn = turn,
            )
        }
        val first = EcologyPicker(events, seed = 999L).let { p -> contexts.map { p.pick(it)?.id } }
        val second = EcologyPicker(events, seed = 999L).let { p -> contexts.map { p.pick(it)?.id } }
        assertEquals(first, second)
    }

    @Test
    fun `resetCooldowns 后冷却立即清空`() {
        val picker = EcologyPicker(listOf(EventDef("cd", weight = 1.0, cooldownTurns = 5)), seed = 3L)
        assertEquals("cd", picker.pick(EcologyContext(turn = 0L))?.id)
        assertNull(picker.pick(EcologyContext(turn = 1L)))
        picker.resetCooldowns()
        assertEquals("cd", picker.pick(EcologyContext(turn = 1L))?.id)
    }

    @Test
    fun `非法事件定义在构造期拒绝`() {
        assertFailsWith<IllegalArgumentException> { EventDef("", weight = 1.0) }
        assertFailsWith<IllegalArgumentException> { EventDef("neg", weight = -0.1) }
        assertFailsWith<IllegalArgumentException> { EventDef("nan", weight = Double.NaN) }
        assertFailsWith<IllegalArgumentException> { EventDef("cd", weight = 1.0, cooldownTurns = -1) }
    }

    @Test
    fun `过滤器抛异常时该事件跳过且不炸整池`() {
        val picker = EcologyPicker(
            listOf(
                EventDef("broken", weight = 1.0, filter = { throw IllegalStateException("boom") }),
                EventDef("ok", weight = 1.0),
            ),
            seed = 5L,
        )
        repeat(50) { i ->
            assertEquals("ok", picker.pick(EcologyContext(turn = i.toLong()))?.id)
        }
    }

    private companion object {
        /** 权重拟合绝对频率容差（20k 样本下 0.03 约为 8 倍标准误，留足 CI 余量）。 */
        const val WEIGHT_TOLERANCE = 0.03
    }
}
