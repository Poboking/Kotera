package com.kotera.port.core.mod

import com.kotera.port.core.entity.ComponentFieldSpec
import com.kotera.port.core.entity.ComponentFieldType
import com.kotera.port.core.entity.ComponentSchema
import com.kotera.port.core.entity.EntityArchetype
import com.kotera.port.core.entity.EntityKernel
import com.kotera.port.core.entity.RelationshipSchema
import com.kotera.port.core.fn.NativeMethodRegistry
import com.kotera.port.core.patch.DeclaredHook
import com.kotera.port.core.patch.DeclarationRegistry
import com.kotera.port.core.patch.HookDeclaration
import com.kotera.port.core.patch.HookPhase
import com.kotera.port.modapi.HookDecl
import com.kotera.port.modapi.HookResult
import com.kotera.port.modapi.ModCallArg
import com.kotera.port.modapi.ModManifest
import com.kotera.port.modapi.ModValue
import com.kotera.port.modapi.Registration
import com.kotera.port.modapi.RuntimeScheduler
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import com.kotera.port.modapi.HookPhase as ModHookPhase

/**
 * author-api 的 selector 绑定面（CONTRACT-HOOKGLOB1 L6 / 契约 S10 / S11）。
 *
 * 钉住六件事：① selector 注册按**装配期同一 universe** 展开成逐个精确键绑定，派发全命中且同一声明
 * 的多键共享同一处理器不串目标；② **原子性**——半槽表时整次注册抛、且已绑键无残留（派发走原函数，
 * 槽仍可重新绑定）；③ `unregister()` 撤销全部展开键（幂等）；④ 零命中按 `allowEmpty` 分档
 * （声明过 ⇒ no-op Registration；未声明 ⇒ IAE 点名 selector / 相位 / 包）；⑤ 精确键路径回归
 * （拼错闸与「槽未声明」两串文案逐字不变，走 facade 真路径）；⑥ `registrations()` 投影：
 * selector 展开的每行 `declaredTargetKey` = 作者原文，精确键行 = 归一后的函数键。
 */
class HookSelectorRegisterTest {

    /** 目录刻意含 K12：`M_KOJO_K1_*` 因 `_` 边界不得命中它（S1「不是裸前缀」判据的活证据）。 */
    private fun universe(): Set<String> =
        setOf("M_KOJO_K1_A", "M_KOJO_K1_B", "M_KOJO_K12_C", "COM300")

    private fun decl(
        target: String,
        phase: HookPhase = HookPhase.PREFIX,
        pkg: String = "modA",
        priority: Int = 0,
    ): DeclaredHook = DeclaredHook(
        packageId = pkg,
        declaration = HookDeclaration(
            targetKey = target,
            phase = phase,
            priority = priority,
        ),
    )

    /** 零命中合法的声明：`minMatches = 0` 必须同时 `allowEmpty = true`（S3/S4）。 */
    private fun emptyAllowedDecl(target: String, phase: HookPhase = HookPhase.PREFIX): DeclaredHook =
        DeclaredHook(
            packageId = "modA",
            declaration = HookDeclaration(
                targetKey = target,
                phase = phase,
                minMatches = 0,
                allowEmpty = true,
            ),
        )

    private fun newKernel(): EntityKernel = EntityKernel(
        schemas = listOf(
            ComponentSchema(
                packageId = "demo",
                name = "Stats",
                fields = listOf(ComponentFieldSpec("hp", ComponentFieldType.INT)),
            ),
        ),
        relationshipSchemas = listOf(RelationshipSchema(name = "PARENT")),
        archetypes = listOf(EntityArchetype("Child", listOf("Stats"))),
    )

    private class FakeRuntime : RuntimeScheduler {
        override val isOnMainThread: Boolean get() = true
        override fun submit(action: () -> Unit) {
            action()
        }
    }

    /**
     * facade 真路径（[ModContextImpl.hooks]）：selector 声明必须在**构造期**就拿到目录
     * （`hookUniverse` 构造参，S9 的 fail-closed 面），与生产装配同口径。
     */
    private fun newContext(hooks: List<HookDecl>, knownKeys: Set<String> = universe()): ModContextImpl {
        val registry = DeclarationRegistry()
        registry.addPackage(
            ModDeclarationAdapter.toDescriptor(
                ModManifest(packageId = "modA", hooks = hooks),
            ),
        )
        val ctx = ModContextImpl(
            packageId = "modA",
            snapshot = registry.freeze(),
            entityKernel = newKernel(),
            pkgShortId = 1,
            nativeMethods = NativeMethodRegistry(),
            logSink = {},
            runtime = FakeRuntime(),
            intVarView = { 0L },
            strVarView = { "" },
            registrationSink = { _: Registration -> },
            hookUniverse = universe(),
        )
        ctx.knownFunctionKeys = knownKeys
        return ctx
    }

    @Test
    fun `selector注册展开到全部命中键_共享同一处理器且不串目标`() {
        val pipeline = HookPipeline.of(listOf(decl("m_kojo_k1_*")), universe = universe())
        val seen = mutableListOf<String>()
        val registration = pipeline.bindSelector("m_kojo_k1_*", ModHookPhase.PREFIX, "modA") { context ->
            seen += context.targetKey + "/" + context.phase.name + "/" + context.packageId
            HookResult.Continue
        }
        // 展开命中 = 字典序的 K1_A / K1_B；K12_C 不命中（S1 边界），故它根本没有槽。
        assertTrue(pipeline.hasHooks("M_KOJO_K1_A"))
        assertTrue(pipeline.hasHooks("M_KOJO_K1_B"))
        assertFalse(pipeline.hasHooks("M_KOJO_K12_C"), "M_KOJO_K1_* 不得命中 M_KOJO_K12_C（裸前缀就过界）")
        pipeline.dispatch("M_KOJO_K1_A", emptyArray<ModCallArg>()) { ModValue.IntValue(0L) }
        assertEquals(1, seen.size, "A 命中一次")
        pipeline.dispatch("M_KOJO_K1_B", emptyArray<ModCallArg>()) { ModValue.IntValue(0L) }
        assertEquals(2, seen.size, "B 命中第二次（同一个 handler 又被调用）")
        assertEquals(
            listOf("M_KOJO_K1_A/PREFIX/modA", "M_KOJO_K1_B/PREFIX/modA"),
            seen,
            "同一 handler 被两个展开键共享，每次拿到**自己的**目标键，不串味",
        )
        val bypass = pipeline.dispatch("M_KOJO_K12_C", emptyArray<ModCallArg>()) { ModValue.IntValue(7L) }
        assertTrue(bypass.originalRan, "未命中的键无槽 = 直通原函数")
        assertEquals(2, seen.size, "旁路键不进任何处理器")
        registration.unregister()
    }

    @Test
    fun `selector注册原子性_半槽表整次抛且已绑键无残留`() {
        // K1_A 有 PREFIX 槽、K1_B 只有 POSTFIX 槽 ⇒ selector 的 PREFIX 展开键缺一个槽。
        val pipeline = HookPipeline.of(
            listOf(
                decl("M_KOJO_K1_A", HookPhase.PREFIX),
                decl("M_KOJO_K1_B", HookPhase.POSTFIX),
            ),
            universe = universe(),
        )
        var hits = 0
        val failure = assertThrows<IllegalArgumentException> {
            pipeline.bindSelector("M_KOJO_K1_*", ModHookPhase.PREFIX, "modA") {
                hits++
                HookResult.Continue
            }
        }
        assertTrue(failure.message!!.contains("M_KOJO_K1_B"), "首个缺失键必须点名：$failure")
        assertTrue(failure.message!!.contains("槽未声明"), "缺失键沿用「槽未声明」口径：$failure")

        // 原子性：整次失败 ⇒ 已存在的 K1_A 槽没有留下本次注册的处理器（派发走原函数）。
        val outcome = pipeline.dispatch("M_KOJO_K1_A", emptyArray<ModCallArg>()) { ModValue.IntValue(11L) }
        assertEquals(0, hits, "失败的注册不得留下任何已绑键")
        assertTrue(outcome.originalRan)
        assertFalse(outcome.replaced)
        assertEquals(ModValue.IntValue(11L), outcome.returnValue, "回滚后派发 = 原函数结果")

        // 槽本身没有被「退槽」污染：K1_A 单独绑定仍成功（回滚只撤绑定，不改槽表）。
        val single = pipeline.bind("M_KOJO_K1_A", ModHookPhase.PREFIX, "modA") {
            hits++
            HookResult.Continue
        }
        pipeline.dispatch("M_KOJO_K1_A", emptyArray<ModCallArg>()) { ModValue.IntValue(0L) }
        assertEquals(1, hits, "回滚不残留退槽态，槽可重新绑定")
        single.unregister()
    }

    @Test
    fun `selector注册中途重复绑定_回滚本次已绑键`() {
        // 槽都齐（预检能过），但 K1_B 已被显式绑定 ⇒ bindSelector 在第二个键上抛「重复绑定」；
        // 这时第一个键 K1_A 已经绑上，必须回滚（契约 S10「中途失败回滚再抛」）。
        val pipeline = HookPipeline.of(listOf(decl("M_KOJO_K1_*")), universe = universe())
        var hits = 0
        val explicit = pipeline.bind("M_KOJO_K1_B", ModHookPhase.PREFIX, "modA") {
            hits++
            HookResult.Continue
        }
        val failure = assertThrows<IllegalArgumentException> {
            pipeline.bindSelector("M_KOJO_K1_*", ModHookPhase.PREFIX, "modA") {
                hits++
                HookResult.Continue
            }
        }
        assertTrue(failure.message!!.contains("重复绑定"), "中途失败原样上抛：$failure")
        pipeline.dispatch("M_KOJO_K1_A", emptyArray<ModCallArg>()) { ModValue.IntValue(0L) }
        assertEquals(0, hits, "第二个键失败时，第一个键的绑定必须被撤销")
        pipeline.dispatch("M_KOJO_K1_B", emptyArray<ModCallArg>()) { ModValue.IntValue(0L) }
        assertEquals(1, hits, "失败的整次注册不影响先前那次显式绑定")
        explicit.unregister()
    }

    @Test
    fun `selector注册unregister撤销全部展开键且幂等`() {
        val pipeline = HookPipeline.of(listOf(decl("M_KOJO_K1_*")), universe = universe())
        var hits = 0
        val registration = pipeline.bindSelector("M_KOJO_K1_*", ModHookPhase.PREFIX, "modA") {
            hits++
            HookResult.Continue
        }
        pipeline.dispatch("M_KOJO_K1_A", emptyArray<ModCallArg>()) { ModValue.IntValue(0L) }
        pipeline.dispatch("M_KOJO_K1_B", emptyArray<ModCallArg>()) { ModValue.IntValue(0L) }
        assertEquals(2, hits)

        registration.unregister()
        pipeline.dispatch("M_KOJO_K1_A", emptyArray<ModCallArg>()) { ModValue.IntValue(0L) }
        pipeline.dispatch("M_KOJO_K1_B", emptyArray<ModCallArg>()) { ModValue.IntValue(0L) }
        assertEquals(2, hits, "unregister 必须撤销**全部**展开键")

        registration.unregister()
        assertEquals(2, hits, "unregister 幂等（重复调用不再改变绑定）")
    }

    @Test
    fun `零命中且声明allowEmpty_返回幂等no_op注册`() {
        val pipeline = HookPipeline.of(listOf(emptyAllowedDecl("M_KOJO_K9_*")), universe = universe())
        assertEquals(0, pipeline.registrations().size, "零命中声明不建槽（S4）")
        val registration = pipeline.bindSelector("M_KOJO_K9_*", ModHookPhase.PREFIX, "modA") {
            HookResult.Continue
        }
        registration.unregister()
        registration.unregister()
    }

    @Test
    fun `零命中且未声明allowEmpty_IAE点名selector相位与包`() {
        val pipeline = HookPipeline.of(listOf(decl("COM300")), universe = universe())
        val failure = assertThrows<IllegalArgumentException> {
            pipeline.bindSelector("M_KOJO_K9_*", ModHookPhase.POSTFIX, "modA") {
                HookResult.Continue
            }
        }
        val message = failure.message!!
        assertTrue(message.contains("M_KOJO_K9_*"), "文案必须点名 selector 原文：$message")
        assertTrue(message.contains("Manifest.hooks 未声明该 selector"), "文案必须点出声明缺失：$message")
        assertTrue(message.contains("POSTFIX"), "文案必须点名相位：$message")
        assertTrue(message.contains("modA"), "文案必须点名包：$message")
    }

    @Test
    fun `空selector语法被拒`() {
        val pipeline = HookPipeline.of(listOf(decl("COM300")), universe = universe())
        val failure = assertThrows<IllegalArgumentException> {
            pipeline.bindSelector("   ", ModHookPhase.PREFIX, "modA") { HookResult.Continue }
        }
        assertTrue(failure.message!!.contains("hook 目标选择器不能为空"), "S1：空 selector 沿用 L1 文案")
    }

    @Test
    fun `registrations投影_selector行带作者原文_精确键行带归一函数键`() {
        val pipeline = HookPipeline.of(
            listOf(decl("com300"), decl("m_kojo_k1_*")),
            universe = universe(),
        )
        val rows = pipeline.registrations()
        assertEquals(3, rows.size, "COM300 一行 + selector 展开两行")

        val exact = rows.single { it.functionKey == "COM300" }
        assertEquals("COM300", exact.declaredTargetKey, "精确键行：declaredTargetKey = 归一后的函数键")

        val expanded = rows.filter { it.functionKey.startsWith("M_KOJO_K1_") }
        assertEquals(listOf("M_KOJO_K1_A", "M_KOJO_K1_B"), expanded.map { it.functionKey })
        assertTrue(
            expanded.all { it.declaredTargetKey == "m_kojo_k1_*" },
            "selector 行：declaredTargetKey = 作者写的原文（不归一）",
        )
        assertTrue(expanded.all { it.packageId == "modA" && it.kind == ModHookPhase.PREFIX })
        assertEquals(listOf("COM300", "M_KOJO_K1_A", "M_KOJO_K1_B"), rows.map { it.functionKey })
    }

    @Test
    fun `facade精确键拼错闸文案逐字不变`() {
        val ctx = newContext(listOf(HookDecl("COM300", ModHookPhase.PREFIX)), knownKeys = setOf("COM300"))
        val failure = assertThrows<IllegalArgumentException> {
            ctx.hooks.register("COM3O0", ModHookPhase.PREFIX) { HookResult.Continue }
        }
        assertEquals(
            "未知函数键 \"COM3O0\"（来自 modA）：链接期 SymbolCatalog 函数目录里没有这个函数，" +
                "拼错的 hook 永远不会被派发，故绑定当场拒绝（不静默失效）；最接近的候选：COM300",
            failure.message,
            "精确键拼错闸文案逐字不变（RecordingHooks 镜像对拍同一串）",
        )
    }

    @Test
    fun `facade精确键槽未声明文案不变`() {
        val ctx = newContext(
            listOf(HookDecl("COM300", ModHookPhase.PREFIX)),
            knownKeys = setOf("COM300", "EVENTTRAIN"),
        )
        val failure = assertThrows<IllegalArgumentException> {
            ctx.hooks.register("eventtrain", ModHookPhase.PREFIX) { HookResult.Continue }
        }
        assertEquals(
            "hook 槽未声明：EVENTTRAIN/PREFIX/modA（先经 Manifest 声明）",
            failure.message,
            "过拼错闸后仍由槽闸拒，文案逐字不变",
        )
    }

    @Test
    fun `facade selector注册绕过拼错闸并端到端展开`() {
        val ctx = newContext(listOf(HookDecl("m_kojo_k1_*", ModHookPhase.PREFIX)), knownKeys = universe())
        var hits = 0
        val registration = ctx.hooks.register("m_kojo_k1_*", ModHookPhase.PREFIX) {
            hits++
            HookResult.Continue
        }
        // selector 原文不在目录里：若走 known 拼错闸会当场 IAE；能到这里 = selector 分支绕闸正确。
        ctx.hookPipeline.dispatch("M_KOJO_K1_A", emptyArray<ModCallArg>()) { ModValue.IntValue(0L) }
        ctx.hookPipeline.dispatch("M_KOJO_K1_B", emptyArray<ModCallArg>()) { ModValue.IntValue(0L) }
        assertEquals(2, hits, "facade 端到端：两个展开键都绑上")
        assertEquals(2, ctx.hooks.registrations().size)
        registration.unregister()
        ctx.hookPipeline.dispatch("M_KOJO_K1_A", emptyArray<ModCallArg>()) { ModValue.IntValue(0L) }
        assertEquals(2, hits)
    }

    @Test
    fun `facade selector零命中未声明allowEmpty_IAE点名selector`() {
        val ctx = newContext(listOf(HookDecl("COM300", ModHookPhase.PREFIX)), knownKeys = universe())
        val failure = assertThrows<IllegalArgumentException> {
            ctx.hooks.register("M_KOJO_K9_*", ModHookPhase.PREFIX) { HookResult.Continue }
        }
        assertTrue(failure.message!!.contains("M_KOJO_K9_*"))
        assertTrue(failure.message!!.contains("Manifest.hooks 未声明该 selector"))
    }
}
