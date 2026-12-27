package com.kotera.port.core.mod

import com.kotera.port.modapi.KojoRouteDecision
import com.kotera.port.modapi.KojoRouteHandler
import com.kotera.port.modapi.KojoRouteKind
import com.kotera.port.modapi.ModCallArg
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 口上路由表单测（FAMILY-READY M2 = CONTRACT-A2-KOJO-ROUTING 实现波）。
 *
 * 钉三件事：① 角色号解析与语料 `KOJO_MESSAGE.ERB:17` 派发模板族的真实键形状逐一对上
 * （`_K{no}` 收尾 / `_K{no}_{消息号}` / 无角色段 / 口上包名中缀含 `K16_5` 形段）；
 * ② fail-closed 闸逐条（重复接管 / 负角色号 / 非 `M_KOJO` 前缀 / 拼错键）；
 * ③ 解析序（键级 > 角色级）与失败隔离（handler 异常 = 让位 + WARN）。
 */
class KojoRouteRegistryTest {

    private fun noArgs(): Array<ModCallArg> = emptyArray()

    private fun handlerOf(
        record: MutableList<String>,
        decision: KojoRouteDecision = KojoRouteDecision.Yield,
    ): KojoRouteHandler =
        KojoRouteHandler {
            record += it.functionKey
            decision
        }

    // ------------------------------------------------------------------
    // 角色号解析：与语料派发模板族的真实键形状逐一钉死
    // ------------------------------------------------------------------

    @Test
    fun `角色号解析 _K{no} 收尾`() {
        assertEquals(16, KojoRouteRegistry.charaNoOf("M_KOJO色情特化_COLOR_K16"))
        assertEquals(16, KojoRouteRegistry.charaNoOf("M_KOJO_MESSAGE_COM_K16"))
    }

    @Test
    fun `角色号解析 _K{no}_{消息号} 双段形`() {
        assertEquals(16, KojoRouteRegistry.charaNoOf("M_KOJO_色情特化_MESSAGE_COM_K16_413"))
        assertEquals(3, KojoRouteRegistry.charaNoOf("M_KOJO色情特化_SPEVENT_K3_7"))
    }

    @Test
    fun `角色号解析 口上包名中缀含 K16_5 形段不干扰`() {
        // 中缀（口上包名）出现在角色段之前；最后一个 _K<数字> 段才是角色号。
        assertEquals(16, KojoRouteRegistry.charaNoOf("M_KOJOK16_5_MESSAGE_COM_K16_413"))
        assertEquals(16, KojoRouteRegistry.charaNoOf("M_KOJO_K16_5_EVENT_X_K16"))
    }

    @Test
    fun `角色号解析 无角色段或非 M_KOJO 前缀返回 null`() {
        assertNull(KojoRouteRegistry.charaNoOf("M_KOJO_EVENT_DINNER"))
        assertNull(KojoRouteRegistry.charaNoOf("SPEVENT_MESSAGE_42"))
        assertNull(KojoRouteRegistry.charaNoOf("USERSHOP"))
        assertNull(KojoRouteRegistry.charaNoOf("M_KOJO_EVENT_"))
    }

    @Test
    fun `角色号解析 键归一不敏感 由 resolve 内部归一兜住`() {
        // resolve 侧归一：小写键同样命中角色级接管。
        val registry = KojoRouteRegistry()
        val seen = mutableListOf<String>()
        registry.claimCharacter(16, "pkgA", handlerOf(seen, KojoRouteDecision.TakeOver(null)))
        val decision = registry.resolve("m_kojo色情特化_color_k16", noArgs())
        assertTrue(decision is KojoRouteDecision.TakeOver)
        assertEquals("M_KOJO色情特化_COLOR_K16", seen.single())
    }

    // ------------------------------------------------------------------
    // 接管 / 让位 / 解析序
    // ------------------------------------------------------------------

    @Test
    fun `无接管时 resolve 返回 null 直通`() {
        val registry = KojoRouteRegistry()
        assertNull(registry.resolve("M_KOJO_MESSAGE_COM_K16_413", noArgs()))
        assertFalse(registry.hasClaims)
    }

    @Test
    fun `角色级接管 TakeOver 命中同角色全部口上键`() {
        val registry = KojoRouteRegistry()
        val seen = mutableListOf<String>()
        registry.claimCharacter(16, "pkgA", handlerOf(seen, KojoRouteDecision.TakeOver(null)))

        assertTrue(registry.resolve("M_KOJO_色情特化_MESSAGE_COM_K16_413", noArgs()) is KojoRouteDecision.TakeOver)
        assertTrue(registry.resolve("M_KOJO色情特化_COLOR_K16", noArgs()) is KojoRouteDecision.TakeOver)
        // 别的角色不命中；非 M_KOJO 键不命中。
        assertNull(registry.resolve("M_KOJO_MESSAGE_COM_K3_100", noArgs()))
        assertNull(registry.resolve("USERSHOP", noArgs()))
    }

    @Test
    fun `让位返回 null 放行到下一级`() {
        val registry = KojoRouteRegistry()
        val seen = mutableListOf<String>()
        registry.claimCharacter(16, "pkgA", handlerOf(seen)) // Yield
        assertNull(registry.resolve("M_KOJO_MESSAGE_COM_K16_413", noArgs()))
        assertEquals(listOf("M_KOJO_MESSAGE_COM_K16_413"), seen, "让位也要把派发交给 handler 看一眼")
    }

    @Test
    fun `键级接管优先于角色级`() {
        val registry = KojoRouteRegistry()
        val charaSeen = mutableListOf<String>()
        val keySeen = mutableListOf<String>()
        registry.claimCharacter(16, "pkgA", handlerOf(charaSeen, KojoRouteDecision.TakeOver(null)))
        registry.claimFunctionKey(
            "M_KOJO_MESSAGE_COM_K16_413",
            "pkgB",
            handlerOf(keySeen, KojoRouteDecision.TakeOver(null)),
            emptySet(),
        )

        // 命中键级声明的键 → pkgB（键级）赢；其余该角色键 → pkgA（角色级）。
        val keyDecision = registry.resolve("M_KOJO_MESSAGE_COM_K16_413", noArgs())
        assertTrue(keyDecision is KojoRouteDecision.TakeOver)
        assertEquals(listOf("M_KOJO_MESSAGE_COM_K16_413"), keySeen)
        assertTrue(charaSeen.isEmpty())
        val other = registry.resolve("M_KOJO_COLOR_K16", noArgs())
        assertTrue(other is KojoRouteDecision.TakeOver)
        assertEquals(listOf("M_KOJO_COLOR_K16"), charaSeen)
    }

    @Test
    fun `unregister 撤销后恢复直通 且重放 unregister 幂等`() {
        val registry = KojoRouteRegistry()
        val reg = registry.claimCharacter(16, "pkgA", handlerOf(mutableListOf(), KojoRouteDecision.TakeOver(null)))
        assertTrue(registry.resolve("M_KOJO_COLOR_K16", noArgs()) is KojoRouteDecision.TakeOver)

        reg.unregister()
        assertNull(registry.resolve("M_KOJO_COLOR_K16", noArgs()))
        assertFalse(registry.hasClaims)

        // 同一 handler 重放 unregister = 幂等无副作用（槽仍空）。
        reg.unregister()
        assertNull(registry.resolve("M_KOJO_COLOR_K16", noArgs()))
    }

    // ------------------------------------------------------------------
    // fail-closed 闸（A2 判据 3：不静默遮蔽）
    // ------------------------------------------------------------------

    @Test
    fun `重复接管同一角色 判红不静默遮蔽`() {
        val registry = KojoRouteRegistry()
        registry.claimCharacter(16, "pkgA", handlerOf(mutableListOf()))
        val error = assertFailsWith<IllegalArgumentException> {
            registry.claimCharacter(16, "pkgB", handlerOf(mutableListOf()))
        }
        assertTrue(error.message!!.contains("pkgA"), "错误要点名先接管者，实为：${error.message}")
        assertTrue(error.message!!.contains("pkgB"))
    }

    @Test
    fun `重复接管同一键 判红不静默遮蔽`() {
        val registry = KojoRouteRegistry()
        val key = "M_KOJO_MESSAGE_COM_K16_413"
        registry.claimFunctionKey(key, "pkgA", handlerOf(mutableListOf()), emptySet())
        val error = assertFailsWith<IllegalArgumentException> {
            registry.claimFunctionKey(key, "pkgB", handlerOf(mutableListOf()), emptySet())
        }
        assertTrue(error.message!!.contains("pkgA"))
    }

    @Test
    fun `负角色号拒绝`() {
        val registry = KojoRouteRegistry()
        assertFailsWith<IllegalArgumentException> {
            registry.claimCharacter(-1, "pkgA", handlerOf(mutableListOf()))
        }
    }

    @Test
    fun `非 M_KOJO 前缀的键级接管拒绝`() {
        val registry = KojoRouteRegistry()
        val error = assertFailsWith<IllegalArgumentException> {
            registry.claimFunctionKey("USERSHOP", "pkgA", handlerOf(mutableListOf()), setOf("USERSHOP"))
        }
        assertTrue(error.message!!.contains("M_KOJO"))
    }

    @Test
    fun `拼错键拒绝并给最近候选`() {
        val registry = KojoRouteRegistry()
        val known = setOf("M_KOJO_MESSAGE_COM_K16_413", "M_KOJO_MESSAGE_COM_K16_414")
        val error = assertFailsWith<IllegalArgumentException> {
            registry.claimFunctionKey("M_KOJO_MESSAGE_COM_K16_41", "pkgA", handlerOf(mutableListOf()), known)
        }
        assertTrue(error.message!!.contains("M_KOJO_MESSAGE_COM_K16_413"), "最近候选要在错误里，实为：${error.message}")
    }

    @Test
    fun `空目录不校验键存在性 台架与无链接目录会话口径`() {
        val registry = KojoRouteRegistry()
        registry.claimFunctionKey(
            "M_KOJO_MESSAGE_COM_K99_1",
            "pkgA",
            handlerOf(mutableListOf(), KojoRouteDecision.TakeOver(null)),
            emptySet(),
        )
        assertTrue(registry.resolve("M_KOJO_MESSAGE_COM_K99_1", noArgs()) is KojoRouteDecision.TakeOver)
    }

    // ------------------------------------------------------------------
    // 失败隔离与四级可观测
    // ------------------------------------------------------------------

    @Test
    fun `handler 异常按让位放行并记 WARN`() {
        val registry = KojoRouteRegistry()
        val warnings = mutableListOf<String>()
        registry.logSink = { warnings += it }
        registry.claimCharacter(16, "pkgA", KojoRouteHandler { error("route-boom") })

        assertNull(registry.resolve("M_KOJO_COLOR_K16", noArgs()))
        assertEquals(1, warnings.size)
        assertTrue(warnings.single().contains("pkgA"))
        assertTrue(warnings.single().contains("route-boom"))
        assertTrue(warnings.single().contains("让位"), "失败隔离语义要在文案里点明按让位放行")
    }

    @Test
    fun `routes 投影 角色级升序在前 键级字典序在后`() {
        val registry = KojoRouteRegistry()
        registry.claimFunctionKey("M_KOJO_MESSAGE_COM_K16_413", "pkgB", handlerOf(mutableListOf()), emptySet())
        registry.claimCharacter(3, "pkgA", handlerOf(mutableListOf()))
        registry.claimCharacter(16, "pkgC", handlerOf(mutableListOf()))
        registry.claimFunctionKey("M_KOJO_COLOR_K16", "pkgD", handlerOf(mutableListOf()), emptySet())

        val routes = registry.routes()
        assertEquals(4, routes.size)
        assertEquals(KojoRouteKind.CHARACTER to 3, routes[0].kind to routes[0].charaNo)
        assertEquals(KojoRouteKind.CHARACTER to 16, routes[1].kind to routes[1].charaNo)
        assertEquals(KojoRouteKind.FUNCTION_KEY, routes[2].kind)
        assertEquals("M_KOJO_COLOR_K16", routes[2].functionKey)
        assertEquals("M_KOJO_MESSAGE_COM_K16_413", routes[3].functionKey)
        assertEquals("pkgB", routes[3].packageId)
    }
}
