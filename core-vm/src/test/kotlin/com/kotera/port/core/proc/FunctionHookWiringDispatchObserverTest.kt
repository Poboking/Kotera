package com.kotera.port.core.proc

import com.kotera.port.core.debug.KojoDispatchEvent
import com.kotera.port.core.debug.KojoDispatchObserver
import com.kotera.port.core.debug.KojoDispatchOutcome
import com.kotera.port.core.mod.FunctionHookWiring
import com.kotera.port.modapi.HookPhase as ModHookPhase
import com.kotera.port.modapi.HookResult
import com.kotera.port.modapi.ModValue
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * DEBUG-API v1 P2 第 9 项：Kojo 派发只读观察口（[FunctionHookWiring.installDispatchObserver]）。
 *
 * 钉六件事：
 * 1. 去向如实上报（旁路 / 原函数 / hook 三条；接管那档与之一条 `observed` 收尾，见
 *    `KojoRouteWiringTest` 的接管面）；
 * 2. 事件里带的是**真正交回调用位**的返回值，不是裁决前的输入；
 * 3. 事件里的双桶实参是拷贝（观察口就地改写不回灌引擎）；
 * 4. 观察口抛错一律吞掉，玩家指令与返回值零变化；
 * 5. 口上键上报解析出的角色号（`M_KOJO…_K<n>`），非口上键为 null；
 * 6. 观察口按会话存放：两个 store 各装一个互不覆盖，卸载一个不影响另一个。
 */
class FunctionHookWiringDispatchObserverTest {

    private val events = ArrayList<KojoDispatchEvent>()
    private val harnesses = ArrayList<HookHarness>()

    @AfterTest
    fun tearDown() {
        // 观察口挂在各会话 store 的 Handle 上，用例间必须逐会话复位，避免污染同包其它测试。
        for (h in harnesses) FunctionHookWiring.installDispatchObserver(h.store, null)
        harnesses.clear()
    }

    private fun harness(): HookHarness = HookHarness().also { harnesses += it }

    private fun observe(h: HookHarness, observer: KojoDispatchObserver) {
        FunctionHookWiring.installDispatchObserver(h.store, observer)
    }

    @Test
    fun `未装接线时上报旁路去向并带原函数返回值`() {
        val h = harness()
        observe(h) { events += it }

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
        assertNull(ev.charaNo, "非口上键没有角色号")
    }

    @Test
    fun `接线在别处时上报原函数去向`() {
        val h = harness()
        h.attach(h.pipeline(HookDecls.prefix("mod.a", targetKey = "OTHER")))
        observe(h) { events += it }

        assertEquals(HookHarness.ARG_VALUE, h.callF())
        assertEquals(KojoDispatchOutcome.ORIGINAL, events.single().outcome, "整条链装着但该键无槽 = 原函数")
    }

    @Test
    fun `hook 链命中上报 hook 去向与替换值`() {
        val h = harness()
        val pipeline = h.pipeline(HookDecls.prefix("mod.replace"))
        pipeline.bind(HookHarness.FUNCTION_KEY, ModHookPhase.PREFIX, "mod.replace") {
            HookResult.Replace(ModValue.IntValue(REPLACED))
        }
        h.attach(pipeline)
        observe(h) { events += it }

        assertEquals(REPLACED, h.callF(), "替换值必须真的生效")
        val ev = events.single()
        assertEquals(KojoDispatchOutcome.HOOK, ev.outcome)
        assertEquals(ModValue.IntValue(REPLACED), ev.ret, "上报的是替换后的值，不是原函数值")
    }

    @Test
    fun `观察口改写实参数组不回灌引擎`() {
        val h = harness()
        observe(h) { ev -> ev.intArgs[0] = 999L }

        assertEquals(HookHarness.ARG_VALUE, h.callF(), "事件里的数组是拷贝，改它不许影响本次/后续调用")
        assertEquals("orig\n", h.output)
    }

    @Test
    fun `观察口抛错不影响调用与返回值`() {
        val h = harness()
        observe(h) { error("观测口炸了也不许掐玩家指令") }

        assertEquals(HookHarness.ARG_VALUE, h.callF())
        assertEquals("orig\n", h.output)
    }

    @Test
    fun `口上键上报角色号非口上键为 null`() {
        val h = harness()
        h.attach(h.pipeline())
        val got = ArrayList<KojoDispatchEvent>()
        observe(h) { got += it }

        FunctionHookWiring.dispatchCall(
            h.store,
            "M_KOJO_K1_MESSAGE_COM_K16_413",
            longArrayOf(),
            emptyArray(),
            false,
        ) { _, _ -> ModValue.IntValue(0L) }
        // 角色段由 `KojoRouteRegistry.charaNoOf` 解析：真语料键
        // `M_KOJO_色情特化_MESSAGE_COM_K16_413` 的角色号是 16（`KojoRouteRegistryTest` 同口径）。
        assertEquals(16, got.single().charaNo, "角色段 _K16_… 解析为 16")

        got.clear()
        FunctionHookWiring.dispatchCall(h.store, "M_KOJO_K1_MESSAGE_COM_K413", longArrayOf(), emptyArray(), false) {
            _, _ -> ModValue.IntValue(0L)
        }
        assertEquals(413, got.single().charaNo, "最后一个 _K413 段解析为 413")

        got.clear()
        FunctionHookWiring.dispatchCall(h.store, "SOME_OTHER_KEY", longArrayOf(), emptyArray(), false) { _, _ ->
            ModValue.IntValue(0L)
        }
        assertNull(got.single().charaNo, "非 M_KOJO 键没有角色号")
    }

    @Test
    fun `多会话观察口互不覆盖且卸载互不影响`() {
        val a = harness()
        val b = harness()
        a.attach(a.pipeline())
        b.attach(b.pipeline())
        val eventsA = ArrayList<KojoDispatchEvent>()
        val eventsB = ArrayList<KojoDispatchEvent>()
        val observerA = KojoDispatchObserver { eventsA += it }
        val observerB = KojoDispatchObserver { eventsB += it }
        observe(a, observerA)
        observe(b, observerB)

        a.callF()
        b.callF()
        assertEquals(1, eventsA.size, "a 的调用只落到 a 的观察口")
        assertEquals(1, eventsB.size, "b 的调用只落到 b 的观察口")

        FunctionHookWiring.uninstallDispatchObserver(a.store, observerA)
        a.callF()
        b.callF()
        assertEquals(1, eventsA.size, "卸载后 a 不再上报")
        assertEquals(2, eventsB.size, "卸载 a 不影响 b 的观察口")
    }

    private companion object {
        const val REPLACED: Long = 77L
    }
}
