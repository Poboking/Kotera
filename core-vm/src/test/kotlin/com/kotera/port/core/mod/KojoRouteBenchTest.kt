package com.kotera.port.core.mod

import com.kotera.port.modapi.KojoRouteDecision
import com.kotera.port.modapi.KojoRouteHandler
import com.kotera.port.modapi.KojoRouteKind
import com.kotera.port.modapi.ModCallArg
import com.kotera.port.modtesting.TestWorld
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * 口上路由作者面的台架对拍（FAMILY-READY M2，A2 判据 4）：真 [TestWorld] 下多 mod 经
 * `context.kojoRoute` 声明接管，钉三件事——
 *
 * 1. **跨 mod 共享表**：两个 context（两个 mod）声明同角色接管，第二家必须当场 IAE（A2 判据 3
 *    「不静默遮蔽」；表是会话级一份，`TestWorldState.kojoRoutes` 与生产
 *    `ModRuntimeHost.kojoRouteRegistry` 同位）；
 * 2. **代撤链**：`TestModSession.disable()` 先代撤注册再回调 onDisable（A3 同口径）⇒ 卸载即回退，
 *    路由表恢复空表、resolve 直通（四级回退 ②→①③④ 的卸载分支）；
 * 3. **键级拼错闸与生产同构**：adoptProductionShape 灌入真语料函数目录后，接管目录外键当场红。
 */
class KojoRouteBenchTest {

    private fun yieldHandler() = KojoRouteHandler { KojoRouteDecision.Yield }

    @Test
    fun `作者面接管落进共享表 routes 投影可观测`() {
        val world = TestWorld.of()
        val ctx = world.newContext("pkg.carrier")
        ctx.kojoRoute.claimCharacter(16) { KojoRouteDecision.TakeOver(null) }

        val routes = ctx.kojoRoute.routes()
        assertEquals(1, routes.size)
        assertEquals(KojoRouteKind.CHARACTER, routes.single().kind)
        assertEquals(16, routes.single().charaNo)
        assertEquals("pkg.carrier", routes.single().packageId)

        // 台架直驱引擎路由表（dispatchCall 漏斗属引擎侧，由 KojoRouteWiringTest 另钉）：
        val decision = world.kojoRoutes.resolve("M_KOJO色情特化_COLOR_K16", emptyArray<ModCallArg>())
        assertTrue(decision is KojoRouteDecision.TakeOver)
    }

    @Test
    fun `跨 mod 重复接管同一角色 当场 IAE 不静默遮蔽`() {
        val world = TestWorld.of()
        val first = world.newContext("pkg.first")
        val second = world.newContext("pkg.second")
        first.kojoRoute.claimCharacter(16, yieldHandler())

        val error = assertFailsWith<IllegalArgumentException> {
            second.kojoRoute.claimCharacter(16, yieldHandler())
        }
        assertTrue(error.message!!.contains("pkg.first"), "错误要点名先接管者，实为：${error.message}")
    }

    @Test
    fun `session disable 代撤后路由表恢复空表 resolve 直通`() {
        val world = TestWorld.of()
        val session = com.kotera.port.modtesting.runMod(TestWorldMod(), world, "pkg.carrier")
        session.context.kojoRoute.claimCharacter(16) { KojoRouteDecision.TakeOver(null) }
        assertTrue(world.kojoRoutes.hasClaims, "接管必须在共享表上生效")

        session.disable()

        assertTrue(!world.kojoRoutes.hasClaims, "代撤后路由表必须回空（卸载即回退）")
        assertTrue(world.kojoRoutes.resolve("M_KOJO_COLOR_K16", emptyArray<ModCallArg>()) == null)
    }

    @Test
    fun `adoptProductionShape 灌源后接管目录外键当场红`() {
        val world = TestWorld.of()
        val ctx = world.newContext("pkg.carrier")
        ctx.adoptProductionShape(functionKeys = setOf("M_KOJO_MESSAGE_COM_K16_413"))

        val error = assertFailsWith<IllegalArgumentException> {
            ctx.kojoRoute.claimFunctionKey("M_KOJO_MESSAGE_COM_K16_41", yieldHandler())
        }
        assertTrue(error.message!!.contains("M_KOJO_MESSAGE_COM_K16_413"), "最近候选要在错误里")

        // 目录内的键照常接管；已知目录非空时键级接管吃同一份闸（与 hooks 同源）。
        ctx.kojoRoute.claimFunctionKey("M_KOJO_MESSAGE_COM_K16_413", yieldHandler())
        assertEquals(1, ctx.kojoRoute.routes().size)
    }

    /** 最小 EraMod：无生命周期副作用，只为给 [com.kotera.port.modtesting.runMod] 一个被装载对象。 */
    private class TestWorldMod : com.kotera.port.modapi.EraMod {
        override fun onLoad(context: com.kotera.port.modapi.ModContext) = Unit
        override fun onEnable() = Unit
        override fun onDisable() = Unit
        override fun onUnload() = Unit
    }
}
