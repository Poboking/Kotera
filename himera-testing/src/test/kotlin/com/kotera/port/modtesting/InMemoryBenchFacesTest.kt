package com.kotera.port.modtesting

import com.kotera.port.modapi.ActionCandidate
import com.kotera.port.modapi.ActionConstraintContext
import com.kotera.port.modapi.ActionHandler
import com.kotera.port.modapi.ActionSelectionContext
import com.kotera.port.modapi.EntityId
import com.kotera.port.modapi.GameTime
import com.kotera.port.modapi.ModCallArg
import com.kotera.port.modapi.ModFunction
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * 台架内存三面的收口用例：`BenchFaces.inMemory()` 装出来的 roster / actions / functions 要能跑通
 * 「注册 ⇒ 查询/驱动 ⇒ 撤销」的完整闭环，且缺省桩口径不被顺手改掉（负控仍由 [ModDx4BenchInjectTest]
 * 断言三面抛 UOE，本文件只positive path + 失败闸）。
 */
class InMemoryBenchFacesTest {

    @Test
    fun `inMemory 工厂把三面都换成内存实现`() {
        val faces = BenchFaces.inMemory()
        assertIs<InMemoryActions>(faces.actions)
        assertIs<InMemoryRoster>(faces.roster)
        assertIs<InMemoryFunctions>(faces.functions)
    }

    @Test
    fun `roster 尾部追加不递增世代且重复投射幂等`() {
        val roster = InMemoryRoster()
        val first = EntityId(1L)
        val second = EntityId(2L)
        assertEquals(0, roster.project(first))
        assertEquals(0L, roster.rosterGeneration, "尾部追加不动世代")
        assertEquals(1, roster.project(second))
        assertEquals(0, roster.project(first), "已投射幂等返回当前行号")
        assertEquals(listOf(first, second), roster.projectedEntities())
    }

    @Test
    fun `roster 删行后剩余左移并递增世代`() {
        val roster = InMemoryRoster()
        val first = EntityId(1L)
        val second = EntityId(2L)
        val third = EntityId(3L)
        roster.project(first)
        roster.project(second)
        roster.project(third)
        assertTrue(roster.unproject(first))
        assertEquals(1L, roster.rosterGeneration)
        assertEquals(0, roster.charIndexOf(second), "剩余行必须左移压缩")
        assertEquals(1, roster.charIndexOf(third))
        assertFalse(roster.unproject(first), "未投射再删=false")
    }

    @Test
    fun `roster 世代过期与未投射一律返回 -1`() {
        val roster = InMemoryRoster()
        val id = EntityId(7L)
        roster.project(id)
        val generation = roster.rosterGeneration
        assertEquals(0, roster.charIndexOfChecked(id, generation), "同世代且已投射 = 当前行号")
        roster.unproject(id)
        assertEquals(-1, roster.charIndexOfChecked(id, generation), "世代过期返回 -1，与契约面同口径（不抛）")
        assertEquals(-1, roster.charIndexOfChecked(id, roster.rosterGeneration), "新世代但未投射返回 -1")
        assertEquals(-1, roster.charIndexOfChecked(EntityId(9L), roster.rosterGeneration), "未投射返回 -1")
    }

    @Test
    fun `actions 候选按 domain 拼接且撤销后不再出现`() {
        val actions = InMemoryActions()
        val selection = ActionSelectionContext(domain = DOMAIN, time = GameTime(1L))
        val registration = actions.provide(DOMAIN) { listOf(candidate("a")) }
        actions.provide(DOMAIN) { listOf(candidate("b")) }
        assertEquals(listOf("a", "b"), actions.candidatesFor(selection).map { it.candidateKey })
        registration.unregister()
        assertEquals(listOf("b"), actions.candidatesFor(selection).map { it.candidateKey })
    }

    @Test
    fun `actions handler 与约束可注册可撤销`() {
        val actions = InMemoryActions()
        val handler = actions.on("act.core") { }
        val constraint = actions.constraint("night-only") { it.time.day > 0L }
        assertTrue(actions.hasHandler("act.core"))
        assertTrue(actions.hasConstraint("night-only"))
        val context = ActionConstraintContext(TEST_PACKAGE_ID, candidate("a"), GameTime(3L))
        assertTrue(actions.evaluateConstraint("night-only", context))
        handler.unregister()
        constraint.unregister()
        assertFalse(actions.hasHandler("act.core"))
        assertFalse(actions.hasConstraint("night-only"))
        assertNull(actions.handlerOf("act.core"))
    }

    @Test
    fun `actions 撤销只摘自己那一份`() {
        val actions = InMemoryActions()
        val replacement: ActionHandler = ActionHandler { }
        val first = actions.on("act.core") { }
        actions.on("act.core", replacement)
        first.unregister()
        assertSame(replacement, actions.handlerOf("act.core"), "先注册者的撤销不许删掉覆盖它的实现")
    }

    @Test
    fun `actions 未注册约束求值当场红`() {
        val actions = InMemoryActions()
        val context = ActionConstraintContext(TEST_PACKAGE_ID, candidate("a"), GameTime(1L))
        assertFailsWith<IllegalArgumentException> { actions.evaluateConstraint("missing", context) }
    }

    @Test
    fun `functions 新增替换与大小写不敏感查询`() {
        val functions = InMemoryFunctions()
        val seen = mutableListOf<Long>()
        functions.register("Wash", modFunction(seen, 1L))
        assertTrue(functions.has("wash"), "名字按大写归一")
        functions.override("WASH", modFunction(seen, 2L))
        functions.invoke("wAsH")
        assertEquals(listOf(2L), seen, "override 自下一次调用生效")
    }

    @Test
    fun `functions 实参可读回出参`() {
        val functions = InMemoryFunctions()
        functions.register("Add") { args -> args[0].intValue = args[0].intValue + args[1].intValue }
        val args = arrayOf(ModCallArg(intValue = 2L), ModCallArg(intValue = 3L))
        functions.invoke("ADD", args)
        assertEquals(5L, args[0].intValue)
    }

    @Test
    fun `functions register 撤销后名字不再可用且幂等`() {
        val functions = InMemoryFunctions()
        val seen = mutableListOf<Long>()
        val registration = functions.registerTracked("Wash", modFunction(seen, 1L))
        assertTrue(functions.has("wash"))
        registration.unregister()
        assertFalse(functions.has("wash"), "register 撤销摘掉自己装的那一份")
        registration.unregister()
        assertFalse(functions.has("wash"), "重复 unregister 是 no-op")
        assertFailsWith<IllegalArgumentException> { functions.invoke("Wash") }
        functions.register("Wash", modFunction(seen, 2L))
        assertTrue(functions.has("wash"), "撤销后可重新新增同名")
    }

    @Test
    fun `functions override 撤销后恢复前一个实现`() {
        val functions = InMemoryFunctions()
        val seen = mutableListOf<Long>()
        functions.register("Wash", modFunction(seen, 1L))
        val registration = functions.overrideTracked("Wash", modFunction(seen, 2L))
        functions.invoke("Wash")
        registration.unregister()
        functions.invoke("Wash")
        assertEquals(listOf(2L, 1L), seen, "覆盖撤销回滚到被覆盖前的实现")
        registration.unregister()
        functions.invoke("Wash")
        assertEquals(listOf(2L, 1L, 1L), seen, "重复 unregister 是 no-op（不回滚两次）")
        assertTrue(functions.has("wash"), "回滚不是删除：名字仍在")
    }

    @Test
    fun `functions 撤销只摘自己装的那一份并可链式回滚`() {
        val functions = InMemoryFunctions()
        val seen = mutableListOf<Long>()
        val first = functions.registerTracked("Wash", modFunction(seen, 1L))
        val second = functions.overrideTracked("Wash", modFunction(seen, 2L))
        first.unregister()
        functions.invoke("Wash")
        assertEquals(listOf(2L), seen, "先注册者的撤销不许删掉覆盖它的实现")
        second.unregister()
        functions.invoke("Wash")
        assertEquals(listOf(2L, 1L), seen, "覆盖回滚后早期注册者重新生效")
        first.unregister()
        assertFalse(functions.has("wash"), "槽已回到早期注册者，此时撤销才真正摘掉")
    }

    @Test
    fun `functions 重名新增与未注册替换当场红`() {
        val functions = InMemoryFunctions()
        functions.register("Wash", modFunction(mutableListOf(), 1L))
        assertFailsWith<IllegalArgumentException> { functions.register("wash", modFunction(mutableListOf(), 2L)) }
        assertFailsWith<IllegalArgumentException> { functions.override("Unknown", modFunction(mutableListOf(), 3L)) }
        assertFailsWith<IllegalArgumentException> { functions.invoke("Missing") }
    }

    private fun modFunction(seen: MutableList<Long>, value: Long): ModFunction = ModFunction { seen += value }

    private fun candidate(key: String): ActionCandidate = ActionCandidate(
        providerPackage = TEST_PACKAGE_ID,
        candidateKey = key,
        actor = EntityId(1L),
        handlerKey = "act.$key",
    )

    private companion object {
        const val DOMAIN = "bench.test.domain"
        const val TEST_PACKAGE_ID = "kotera.mymod"
    }
}
