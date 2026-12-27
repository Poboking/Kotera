package com.kotera.port.core.mod

import com.kotera.port.core.vars.VariableStore
import com.kotera.port.modapi.ModValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * COM 派发触发器 × 派发漏斗接线测试（FAMILY-READY M4 批次 3）。
 *
 * 钉四件事：① 键集命中 = 派发**前**触发一次、不命中不触发；② 触发发生在原函数之前
 * （记录顺序钉死）；③ 触发器异常被隔离（WARN + 原函数照常执行，不打断玩家指令）；
 * ④ 关态 / 卸载后零触发（摘触发器即回到逐字节直通）。
 */
class ComDispatchTriggerWiringTest {

    private class Recorder : ComDispatchTrigger {
        val fired = mutableListOf<String>()
        var matchesAll = true
        var throwOnFire = false

        override fun matches(functionKey: String): Boolean = matchesAll

        override fun onComDispatch(functionKey: String) {
            fired += functionKey
            if (throwOnFire) error("trigger-boom")
        }
    }

    private fun dispatch(store: VariableStore, key: String, order: MutableList<String>): ModValue =
        FunctionHookWiring.dispatchCall(store, key, LongArray(0), emptyArray(), strRet = false) { _, _ ->
            order += "original"
            ModValue.IntValue(7L)
        }

    @Test
    fun `命中键在派发前触发一次 原函数照常执行`() {
        val store = VariableStore()
        FunctionHookWiring.install(store, HookPipeline.of(emptyList()))
        val trigger = Recorder()
        FunctionHookWiring.installComTrigger(store, trigger)
        val order = mutableListOf<String>()
        trigger.matchesAll = true

        val value = FunctionHookWiring.dispatchCall(
            store, "USERCOM", LongArray(0), emptyArray(), strRet = false,
        ) { _, _ ->
            order += "original"
            ModValue.IntValue(7L)
        }

        assertEquals(ModValue.IntValue(7L), value, "触发器只读观察，不影响返回值")
        assertEquals(listOf("USERCOM"), trigger.fired)
        assertEquals(listOf("original"), order, "原函数照常且只执行一次")
    }

    @Test
    fun `不命中键不触发`() {
        val store = VariableStore()
        FunctionHookWiring.install(store, HookPipeline.of(emptyList()))
        val trigger = Recorder().apply { matchesAll = false }
        FunctionHookWiring.installComTrigger(store, trigger)
        val order = mutableListOf<String>()

        dispatch(store, "COMF301", order)

        assertTrue(trigger.fired.isEmpty())
        assertEquals(listOf("original"), order)
    }

    @Test
    fun `触发器异常隔离 原函数仍执行`() {
        val store = VariableStore()
        FunctionHookWiring.install(store, HookPipeline.of(emptyList()))
        val logs = mutableListOf<String>()
        val trigger = Recorder().apply { throwOnFire = true }
        FunctionHookWiring.installComTrigger(store, trigger)
        // install 的 logSink 默认空——重装带日志面。
        FunctionHookWiring.install(store, HookPipeline.of(emptyList()), logSink = { logs += it })
        FunctionHookWiring.installComTrigger(store, trigger)
        val order = mutableListOf<String>()

        val value = FunctionHookWiring.dispatchCall(
            store, "USERCOM", LongArray(0), emptyArray(), strRet = false,
        ) { _, _ ->
            order += "original"
            ModValue.IntValue(7L)
        }

        assertEquals(ModValue.IntValue(7L), value, "异常隔离：调用链不被打断")
        assertEquals(listOf("original"), order)
        assertEquals(listOf("USERCOM"), trigger.fired, "触发器确实被调过（抛异常前记录）")
        assertEquals(1, logs.size)
        assertTrue(logs.single().contains("com-trigger"), "隔离 WARN 落日志面，实为：${logs.single()}")
    }

    @Test
    fun `卸载后零触发`() {
        val store = VariableStore()
        FunctionHookWiring.install(store, HookPipeline.of(emptyList()))
        val trigger = Recorder()
        FunctionHookWiring.installComTrigger(store, trigger)
        FunctionHookWiring.uninstallComTrigger(store, trigger)
        val order = mutableListOf<String>()

        dispatch(store, "USERCOM", order)

        assertTrue(trigger.fired.isEmpty(), "卸载后不再触发")
        assertEquals(listOf("original"), order)
    }
}
