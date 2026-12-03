package com.eratw.port.core.world.schedule

import com.eratw.port.core.mech.MechanicTier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * G1 schedule 定向单测（CONTRACT-HIMERA-W2.md §3 判据①-④）。
 *
 * ① 168 角色 × 6 时段表 O(N) 且地点合法；② 同 seed 两次相同；
 * ③ 换日重排且不与上一日完全一致（含兜底抖动）；④ presentAt 倒排索引 O(1) 正确性。
 */
class ScheduleEngineTest {

    private val placeIds = listOf("home", "school", "town", "park", "shrine", "market", "station", "harbor")
    private val places = placeIds.map { SchedulePlace(it) }

    private fun engine(seed: Long = 20261202L, placeCount: Int = places.size): ScheduleEngine =
        ScheduleEngine(places.take(placeCount), seed)

    @Test
    fun `168角色乘6时段表完整且地点合法`() {
        val day = engine().buildDay(day = 1, charaCount = 168)
        assertEquals(168, day.charaCount)
        for (chara in 0 until 168) {
            for (slot in ScheduleSlot.ALL) {
                val place = day.placeOf(CharaRef(chara), slot)
                assertTrue(place in places, "chara=$chara slot=$slot 地点越界：$place")
            }
        }
        // 倒排索引与暴力扫描逐格一致（判据④的正确性面）
        for (place in places) {
            for (slot in ScheduleSlot.ALL) {
                val indexed = day.presentAt(place, slot).map { it.index }.toSet()
                val brute = (0 until 168)
                    .filter { day.placeOf(CharaRef(it), slot) == place }
                    .toSet()
                assertEquals(brute, indexed, "presentAt 不一致：place=${place.id} slot=${slot}")
            }
        }
    }

    @Test
    fun `同seed两次构建逐值相同`() {
        val a = engine(seed = 42L).buildDay(day = 7, charaCount = 168)
        val b = engine(seed = 42L).buildDay(day = 7, charaCount = 168)
        assertTrue(a.sameAssignments(b), "同 seed 两次构建表体必须相同")
        assertEquals(a.day, b.day)
        assertEquals(a.charaCount, b.charaCount)
    }

    @Test
    fun `同一引擎同日重复构建稳定`() {
        val e = engine()
        val d1 = e.buildDay(day = 5, charaCount = 20)
        val d2 = e.buildDay(day = 5, charaCount = 20)
        assertTrue(d1.sameAssignments(d2))
        for (c in 0 until 20) {
            for (s in ScheduleSlot.ALL) {
                assertEquals(d1.placeOf(CharaRef(c), s), d2.placeOf(CharaRef(c), s))
            }
        }
    }

    @Test
    fun `同一天同一角色地点稳定`() {
        val e = engine()
        e.buildDay(day = 9, charaCount = 30)
        val first = e.currentSchedule!!
        e.buildDay(day = 9, charaCount = 30)
        val second = e.currentSchedule!!
        for (c in 0 until 30) {
            for (s in ScheduleSlot.ALL) {
                assertEquals(first.placeOf(CharaRef(c), s), second.placeOf(CharaRef(c), s))
            }
        }
    }

    @Test
    fun `换日重排且相邻两日不完全一致`() {
        val e = engine()
        var prev = e.buildDay(day = 0, charaCount = 168)
        for (day in 1..12) {
            val cur = e.buildDay(day = day, charaCount = 168)
            assertFalse(prev.sameAssignments(cur), "day=$day 与前一日整表相同，违反抖动判据③")
            prev = cur
        }
    }

    @Test
    fun `兜底抖动在整表相同时强制改一格且索引重建`() {
        val e = engine()
        val base = e.buildDay(day = 0, charaCount = 4)
        // 手工构造与 base 表体完全相同的候选（模拟哈希碰撞的理论情形）
        val identical = DaySchedule(
            day = 0,
            charaCount = 4,
            places = places,
            assignments = Array(4) { c ->
                IntArray(ScheduleSlot.ALL.size) { s -> base.placeIndexOf(c, ScheduleSlot.ALL[s]) }
            },
        )
        val forced = e.ensureDifferentDay(identical, base, day = 1, charaCount = 4)
        assertFalse(forced.sameAssignments(base), "兜底抖动后必须与上一日不同")
        // 抖动后倒排索引与新表体一致
        for (place in places) {
            for (slot in ScheduleSlot.ALL) {
                val indexed = forced.presentAt(place, slot).map { it.index }.toSet()
                val brute = (0 until 4)
                    .filter { forced.placeOf(CharaRef(it), slot) == place }
                    .toSet()
                assertEquals(brute, indexed, "抖动后索引不一致：place=${place.id} slot=$slot")
            }
        }
    }

    @Test
    fun `无人在场的地点时段返回空表且未知地点拒绝`() {
        val day = engine(placeCount = 8).buildDay(day = 0, charaCount = 1)
        val assignedPlaces = ScheduleSlot.ALL
            .map { day.placeOf(CharaRef(0), it) }
            .toSet()
        val unused = places.first { it !in assignedPlaces }
        for (slot in ScheduleSlot.ALL) {
            assertEquals(emptyList<CharaRef>(), day.presentAt(unused, slot))
        }
        assertFailsWith<IllegalArgumentException> {
            day.presentAt(SchedulePlace("not-in-table"), ScheduleSlot.NOON)
        }
        assertFailsWith<IllegalArgumentException> {
            day.presentAt("not-in-table", ScheduleSlot.NOON)
        }
    }

    @Test
    fun `撞见概率等于同地点时段占比`() {
        val twoPlaces = listOf(SchedulePlace("a"), SchedulePlace("b"))
        // 角色0 全在 a；角色1 前三时段在 a、后三在 b → 重叠 3/6 = 0.5
        val half = DaySchedule(
            day = 0,
            charaCount = 2,
            places = twoPlaces,
            assignments = Array(2) { c ->
                IntArray(6) { slot ->
                    when {
                        c == 0 -> 0
                        slot < 3 -> 0
                        else -> 1
                    }
                }
            },
        )
        assertEquals(0.5, half.encounterChance(CharaRef(0), CharaRef(1)), 1e-9)

        val allSame = DaySchedule(
            day = 0,
            charaCount = 2,
            places = twoPlaces,
            assignments = Array(2) { IntArray(6) { 0 } },
        )
        assertEquals(1.0, allSame.encounterChance(CharaRef(0), CharaRef(1)), 1e-9)

        val allDiff = DaySchedule(
            day = 0,
            charaCount = 2,
            places = twoPlaces,
            assignments = Array(2) { c -> IntArray(6) { c } },
        )
        assertEquals(0.0, allDiff.encounterChance(CharaRef(0), CharaRef(1)), 1e-9)

        // 自环恒为 1.0
        assertEquals(1.0, half.encounterChance(CharaRef(0), CharaRef(0)), 1e-9)
    }

    @Test
    fun `引擎撞见概率委托当前日程且未构建报错`() {
        val e = engine()
        e.buildDay(day = 0, charaCount = 4)
        val chance = e.encounterChance(CharaRef(0), CharaRef(1))
        assertTrue(chance in 0.0..1.0)
        val fresh = engine()
        assertFailsWith<IllegalStateException> {
            fresh.encounterChance(CharaRef(0), CharaRef(1))
        }
        assertFailsWith<IllegalStateException> {
            fresh.presentAt(places.first(), ScheduleSlot.NOON)
        }
    }

    @Test
    fun `非法构造与越界输入failClosed`() {
        assertFailsWith<IllegalArgumentException> { ScheduleEngine(emptyList()) }
        assertFailsWith<IllegalArgumentException> { ScheduleEngine(listOf(SchedulePlace("only"))) }
        assertFailsWith<IllegalArgumentException> {
            ScheduleEngine(listOf(SchedulePlace("x"), SchedulePlace("x")))
        }
        assertFailsWith<IllegalArgumentException> {
            ScheduleEngine(listOf(SchedulePlace("x"), SchedulePlace("y"))).buildDay(0, -1)
        }
        assertFailsWith<IllegalArgumentException> {
            ScheduleEngine(listOf(SchedulePlace("x"), SchedulePlace("y"))).buildDay(-1, 2)
        }
        assertFailsWith<IllegalArgumentException> { CharaRef(-1) }
        val day = engine().buildDay(0, 2)
        assertFailsWith<IllegalArgumentException> { day.placeOf(CharaRef(5), ScheduleSlot.NOON) }
        assertFailsWith<IllegalArgumentException> { day.encounterChance(CharaRef(0), CharaRef(9)) }
    }

    @Test
    fun `实现Mechanic接缝且无持久段`() {
        val e = engine()
        assertEquals("world.schedule", e.id)
        assertEquals("world.schedule.display", e.displayKey)
        assertEquals(MechanicTier.STANDARD, e.defaultTier)
        assertEquals(null, e.saveSection)
    }
}
