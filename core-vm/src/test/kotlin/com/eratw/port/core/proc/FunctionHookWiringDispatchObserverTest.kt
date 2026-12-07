package com.eratw.port.core.proc

import com.eratw.port.core.debug.KojoDispatchEvent
import com.eratw.port.core.debug.KojoDispatchOutcome
import com.eratw.port.core.mod.FunctionHookWiring
import com.eratw.port.modapi.HookPhase as ModHookPhase
import com.eratw.port.modapi.HookResult
import com.eratw.port.modapi.ModValue
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * DEBUG-API v1 P2 第 9 项：Kojo 派发只读观察口（[FunctionHookWiring.installDispatchObserver]）。
 *
 * 钉四件事：
 * 1. 去向如实上报（旁路 / 原函数 / hook 三条；接管那档与之一条 `observed` 收尾，见
 *    `KojoRouteWiringTest` 的接管面）；
 * 2. 事件里带的是**真正交回调用位**的返回值，不是裁决前的输入；
 * 3. 事件里的双桶实参是拷贝（观察口就地改写不回灌引擎）；
 * 4. 观察口抛错一律吞掉，玩家指令与返回值零变化。
 */
class FunctionHookWiringDispatchObserverTest {

    private val events = ArrayList<KojoDispatchEvent>()

    @AfterTest
    fun tearDown() {
        // 观察口挂在 object 上（全局单槽），用例间必须复位，避免污染同包其它测试。
        FunctionHookWiring.installDispatchObserver(null)
    }

    @Test
    fun `未装接线时上报旁路去向并带原函数返回值`() {
        val h = HookHarness()
        FunctionHookWiring.installDispatchObserver { events += it }

        assertEquals(HookHarness.ARG_VALUE, h.callF(), "装了观察口不许改变返回值")
        assertEquals("orig\n", h.output, "装了观察口不许改变执行面")
        assertEquals(1, events.size, "一条 CALL 只发一条事件")
        val ev = events[0]
        assertEquals(KojoDispatchOutcome.BYPASS, ev.outcome)
        assertEquals(HookHarness.FUNCTION_KEY, ev.key)
        assertTrue(ev.intArgs.contentEquals(longArrayOf(HookHarness.ARG_VALUE)), "整数桶实参原样上报")
        assertTrue(ev.strArgs.isEmpty(), "没有字符串实参")
        assertFalse(ev.strRet, "宿主按名调用恒整数通道")
        assertEquals(ModValue.IntValue(HookHarness.ARG_VALUE), ev.ret, "返回值 = 真正交回调用位的值")
    }

    @Test
    fun `接线在别处时上报原函数去向`() {
        val h = HookHarness()
        h.attach(h.pipeline(HookDecls.prefix("mod.a", targetKey = "OTHER")))
        FunctionHookWiring.installDispatchObserver { events += it }

        assertEquals(HookHarness.ARG_VALUE, h.callF())
        assertEquals(KojoDispatchOutcome.ORIGINAL, events.single().outcome, "整条链装着但该键无槽 = 原函数")
    }

    @Test
    fun `hook 链命中上报 hook 去向与替换值`() {
        val h = HookHarness()
        val pipeline = h.pipeline(HookDecls.prefix("mod.replace"))
        pipeline.bind(HookHarness.FUNCTION_KEY, ModHookPhase.PREFIX, "mod.replace") {
            HookResult.Replace(ModValue.IntValue(REPLACED))
        }
        h.attach(pipeline)
        FunctionHookWiring.installDispatchObserver { events += it }

        assertEquals(REPLACED, h.callF(), "替换值必须真的生效")
        val ev = events.single()
        assertEquals(KojoDispatchOutcome.HOOK, ev.outcome)
        assertEquals(ModValue.IntValue(REPLACED), ev.ret, "上报的是替换后的值，不是原函数值")
    }

    @Test
    fun `观察口改写实参数组不回灌引擎`() {
        val h = HookHarness()
        FunctionHookWiring.installDispatchObserver { ev -> ev.intArgs[0] = 999L }

        assertEquals(HookHarness.ARG_VALUE, h.callF(), "事件里的数组是拷贝，改它不许影响本次/后续调用")
        assertEquals("orig\n", h.output)
    }

    @Test
    fun `观察口抛错不影响调用与返回值`() {
        val h = HookHarness()
        FunctionHookWiring.installDispatchObserver { error("观测口炸了也不许掐玩家指令") }

        assertEquals(HookHarness.ARG_VALUE, h.callF())
        assertEquals("orig\n", h.output)
    }

    private companion object {
        const val REPLACED: Long = 77L
    }
}
