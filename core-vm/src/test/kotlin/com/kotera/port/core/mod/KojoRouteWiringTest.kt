package com.kotera.port.core.mod

import com.kotera.port.core.patch.DeclaredHook
import com.kotera.port.core.patch.HookDeclaration
import com.kotera.port.core.vars.VariableStore
import com.kotera.port.modapi.HookHandler
import com.kotera.port.modapi.KojoRouteDecision
import com.kotera.port.modapi.KojoRouteHandler
import com.kotera.port.modapi.ModValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 口上路由 × 派发漏斗接线测试（FAMILY-READY M2）：路由查表在 hook 槽**之前**的执行序钉死。
 *
 * 钉四件事：① 关态零成本零漂移（不装 route / route 空表 = 原函数直调，hook 不受影响）；
 * ② 接管 = 跳过 hook 槽与原函数（路由是「谁来讲」的裁决面）；③ 让位 = 放行到 hook 链与
 * 原函数；④ 返回值投影与失败隔离（handler 异常 = 让位 + WARN，与 KojoRouteRegistry 侧同口径）。
 * 反向证明：摘掉 route 接线 → 接管降级为直通（「能红的反向证明才算证明」）。
 */
class KojoRouteWiringTest {

    private class Harness(val withRoute: Boolean = true) {
        val store = VariableStore()
        val pipeline = HookPipeline.of(
            listOf(
                DeclaredHook(
                    packageId = "pkg.hook",
                    declaration = HookDeclaration(
                        targetKey = TARGET_KEY,
                        phase = com.kotera.port.core.patch.HookPhase.PREFIX,
                    ),
                ),
            ),
        )
        val route = if (withRoute) KojoRouteRegistry().also { it.logSink = { logs += it } } else null
        val logs = mutableListOf<String>()
        val originalCalls = mutableListOf<String>()
        val hookCalls = mutableListOf<String>()

        init {
            FunctionHookWiring.install(store, pipeline, { logs += it }, route)
        }

        fun claimChara(charaNo: Int, decision: KojoRouteDecision = decisionProvider) {
            route!!.claimCharacter(charaNo, "pkg.route") { context ->
                decisionCalls += context.functionKey
                decision
            }
        }

        val decisionCalls = mutableListOf<String>()
        var decisionProvider: KojoRouteDecision = KojoRouteDecision.Yield

        fun bindHook() {
            pipeline.bind(TARGET_KEY, com.kotera.port.modapi.HookPhase.PREFIX, "pkg.hook", HookHandler {
                hookCalls += TARGET_KEY
                com.kotera.port.modapi.HookResult.Continue
            })
        }

        fun dispatch(strRet: Boolean = false, originalValue: () -> ModValue = { ModValue.IntValue(7L) }): ModValue =
            FunctionHookWiring.dispatchCall(
                store,
                TARGET_KEY,
                LongArray(0),
                emptyArray(),
                strRet,
            ) { _, _ -> originalCalls += TARGET_KEY; originalValue() }
    }

    @Test
    fun `关态 不装 route 原函数直调`() {
        val harness = Harness(withRoute = false)
        val value = harness.dispatch()
        assertEquals(ModValue.IntValue(7L), value)
        assertEquals(listOf(TARGET_KEY), harness.originalCalls)
        assertTrue(harness.logs.isEmpty())
    }

    @Test
    fun `route 空表 原函数直调 零漂移`() {
        val harness = Harness()
        val value = harness.dispatch()
        assertEquals(ModValue.IntValue(7L), value)
        assertEquals(listOf(TARGET_KEY), harness.originalCalls)
        assertTrue(harness.decisionCalls.isEmpty())
    }

    @Test
    fun `接管 跳过 hook 槽与原函数 返回 handler 值`() {
        val harness = Harness()
        harness.decisionProvider = KojoRouteDecision.TakeOver(ModValue.IntValue(42L))
        harness.claimChara(16)
        harness.bindHook()

        val value = harness.dispatch()

        assertEquals(ModValue.IntValue(42L), value)
        assertEquals(0, harness.originalCalls.size, "接管 = 原函数不执行")
        assertEquals(0, harness.hookCalls.size, "接管 = hook 槽不执行（路由在 hook 之前）")
        assertEquals(listOf(TARGET_KEY), harness.decisionCalls)
    }

    @Test
    fun `接管 null 值按返回通道折零值`() {
        val harnessInt = Harness()
        harnessInt.decisionProvider = KojoRouteDecision.TakeOver(null)
        harnessInt.claimChara(16)
        assertEquals(ModValue.IntValue(0L), harnessInt.dispatch())

        val harnessStr = Harness()
        harnessStr.decisionProvider = KojoRouteDecision.TakeOver(null)
        harnessStr.claimChara(16)
        assertEquals(ModValue.StrValue(""), harnessStr.dispatch(strRet = true))
    }

    @Test
    fun `接管字符串值走字符串返回通道直通`() {
        val harness = Harness()
        harness.decisionProvider = KojoRouteDecision.TakeOver(ModValue.StrValue(" routed "))
        harness.claimChara(16)
        val value = harness.dispatch(strRet = true)
        assertEquals(ModValue.StrValue(" routed "), value)
    }

    @Test
    fun `让位放行到 hook 链与原函数`() {
        val harness = Harness()
        harness.decisionProvider = KojoRouteDecision.Yield
        harness.claimChara(16)
        harness.bindHook()

        val value = harness.dispatch()

        assertEquals(ModValue.IntValue(7L), value)
        assertEquals(listOf(TARGET_KEY), harness.hookCalls, "让位后 hooks 照常走")
        assertEquals(listOf(TARGET_KEY), harness.originalCalls, "让位后原函数照常执行")
    }

    @Test
    fun `handler 异常按让位放行 记 WARN 原函数继续`() {
        val harness = Harness()
        harness.route!!.claimCharacter(16, "pkg.route", KojoRouteHandler { error("route-boom") })
        harness.bindHook()

        val value = harness.dispatch()

        assertEquals(ModValue.IntValue(7L), value, "失败隔离 = 让位放行")
        assertEquals(listOf(TARGET_KEY), harness.originalCalls)
        assertEquals(1, harness.logs.size)
        assertTrue(harness.logs.single().contains("pkg.route"))
        assertTrue(harness.logs.single().contains("route-boom"))
    }

    @Test
    fun `反向证明 摘 route 接线 接管降级为直通`() {
        val harness = Harness()
        harness.decisionProvider = KojoRouteDecision.TakeOver(ModValue.IntValue(42L))
        harness.claimChara(16)

        FunctionHookWiring.uninstall(harness.store, harness.pipeline, harness.route!!)

        val value = harness.dispatch()
        assertEquals(ModValue.IntValue(7L), value, "摘接线后接管必须消失（反向证明：本断言在接回时必红）")
        assertEquals(listOf(TARGET_KEY), harness.originalCalls)
    }

    private companion object {
        /** 语料真实键形状（KOJO_MESSAGE.ERB 派发模板族）。 */
        const val TARGET_KEY = "M_KOJO_色情特化_MESSAGE_COM_K16_413"
    }
}
