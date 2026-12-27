package com.kotera.port.core.mod

import com.kotera.port.core.patch.DeclaredHook
import com.kotera.port.core.patch.HookDeclaration
import com.kotera.port.core.patch.HookPhase as PatchPhase
import com.kotera.port.core.vars.VariableStore
import com.kotera.port.modapi.HookPhase
import com.kotera.port.modapi.HookResult
import com.kotera.port.modapi.KojoRouteDecision
import com.kotera.port.modapi.ModValue
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith

/**
 * HOOKGLOB1 L8：selector 展开后的**口上/多包执行序**与旁路面（契约 §1 B/C/D 条）。
 *
 * 这里只碰两条真正跨模块的接缝：
 * 1. 多包声明 → 槽表 → 派发执行序（B：priority 升序 → 声明序；同包撞键 = 装配期失败）；
 * 2. [KojoRouteRegistry] 的 TakeOver 裁决 → [FunctionHookWiring.dispatchCall] 的短路点
 *    （C：接管时整段 hook 链含 POSTFIX 都被跳过，Yield 回落照常跑链）；
 * 3. hook 处理器里再次调用被 hook 的函数（D：嵌套派发深度 > 1 仍进链，深度守卫不误炸）。
 *
 * 语料根为空也能跑：纯 JVM 装配，键形状取自语料真实口上键（角色号 16）。
 */
class HookGlobKojoOrderingTest {

    private fun decl(
        packageId: String,
        targetKey: String,
        phase: PatchPhase = PatchPhase.PREFIX,
        priority: Int = 0,
    ): DeclaredHook = DeclaredHook(
        packageId = packageId,
        declaration = HookDeclaration(targetKey = targetKey, phase = phase, priority = priority),
    )

    // ------------------------------------------------------------ B：多包序

    /**
     * B 条：两个包各声明同一 selector（跨包合法），槽序 = priority 升序 → 声明序。
     * 用真实派发断言**执行序**，而不只是槽表投影。
     */
    @Test
    fun `B 跨包同selector_槽序按priority升序再按声明序`() {
        val universe = setOf("M_KOJO_K1_A", "M_KOJO_K1_B")
        // 声明序：late(0) → first(1) → mid(2)；priority：first=0 < mid=5 < late=10。
        val pipeline = HookPipeline.of(
            listOf(
                decl("pkg.late", "m_kojo_k1_*", priority = 10),
                decl("pkg.first", "M_KOJO_K1_*", priority = 0),
                decl("pkg.mid", "M_KOJO_K1_*", priority = 5),
            ),
            universe = universe,
        )

        assertEquals(
            listOf("pkg.first", "pkg.mid", "pkg.late"),
            pipeline.slotsOf("M_KOJO_K1_A").map { it.packageId },
        )
        assertEquals(
            listOf("pkg.first", "pkg.mid", "pkg.late"),
            pipeline.slotsOf("M_KOJO_K1_B").map { it.packageId },
            "同一批展开键必须共享同一序",
        )
        // 原文透传：priority 最小的 pkg.first 声明的是大写 selector，pkg.late 的小写原文必须原样保留。
        assertEquals(
            listOf("M_KOJO_K1_*", "M_KOJO_K1_*", "m_kojo_k1_*"),
            pipeline.slotsOf("M_KOJO_K1_A").map { it.declaredTargetKey },
        )
        assertEquals(
            listOf(0, 5, 10),
            pipeline.slotsOf("M_KOJO_K1_A").map { it.priority },
        )

        val store = VariableStore()
        FunctionHookWiring.install(store, pipeline)
        val calls = mutableListOf<String>()
        for (pkg in listOf("pkg.first", "pkg.mid", "pkg.late")) {
            pipeline.bind("M_KOJO_K1_A", HookPhase.PREFIX, pkg) {
                calls += pkg
                HookResult.Continue
            }
        }
        FunctionHookWiring.dispatchCall(store, "M_KOJO_K1_A", LongArray(0), emptyArray(), false) { _, _ ->
            calls += "ORIGINAL"
            ModValue.IntValue(1L)
        }

        assertEquals(listOf("pkg.first", "pkg.mid", "pkg.late", "ORIGINAL"), calls)
    }

    /** B 条：priority 相同的跨包声明按**链接序**稳定，不按包名/字典序重排（正反两向对照）。 */
    @Test
    fun `B 同priority跨包_按链接序稳定而非包名字典序`() {
        val universe = setOf("M_KOJO_K1_A")
        val forward = HookPipeline.of(
            listOf(decl("pkg.z", "M_KOJO_K1_*"), decl("pkg.a", "M_KOJO_K1_*")),
            universe = universe,
        )
        val reversed = HookPipeline.of(
            listOf(decl("pkg.a", "M_KOJO_K1_*"), decl("pkg.z", "M_KOJO_K1_*")),
            universe = universe,
        )

        assertEquals(
            listOf("pkg.z", "pkg.a"),
            forward.slotsOf("M_KOJO_K1_A").map { it.packageId },
            "同 priority 必须保持声明（链接）序",
        )
        assertEquals(listOf("pkg.a", "pkg.z"), reversed.slotsOf("M_KOJO_K1_A").map { it.packageId })
    }

    /** B 条：同包两条 selector 展开到同一键同相位 ⇒ 装配期冲突（S7），跨包同键仍合法。 */
    @Test
    fun `B 同包两条selector撞同键_装配期冲突`() {
        val error = assertFailsWith<HookDeclarationException> {
            HookPipeline.of(
                listOf(
                    decl("pkg.dup", "M_KOJO_K1_*"),
                    decl("pkg.dup", "M_KOJO_*"),
                ),
                universe = setOf("M_KOJO_K1_A", "M_KOJO_K2_A"),
            )
        }
        val message = error.message.orEmpty()
        assertTrue("槽冲突" in message, "文案必须点明冲突：$message")
        assertTrue("pkg.dup" in message, "文案必须点名包：$message")
        assertTrue("M_KOJO_K1_*" in message && "M_KOJO_*" in message, "文案必须点名两条原声明：$message")
        assertTrue("M_KOJO_K1_A" in message, "文案必须点名撞上的展开键：$message")

        // 同一声明跨包重复是合法的（S7 只约束「同包内」）。
        val crossPackage = HookPipeline.of(
            listOf(decl("pkg.one", "M_KOJO_K1_*"), decl("pkg.two", "M_KOJO_K1_*")),
            universe = setOf("M_KOJO_K1_A"),
        )
        assertEquals(
            listOf("pkg.one", "pkg.two"),
            crossPackage.slotsOf("M_KOJO_K1_A").map { it.packageId },
        )
    }

    // ------------------------------------------------------- C：TakeOver 旁路

    /**
     * C 条：口上路由 TakeOver 抢到键时，hook 链（含 POSTFIX）整段被跳过、原函数不被调用；
     * 同一实例切到 Yield 后回落原函数并照常跑 hook 链。装配口径照 [KojoRouteWiringTest]。
     */
    @Test
    fun `C TakeOver跳过整段hook链与原函数_Yield回落后照常跑链`() {
        val store = VariableStore()
        val pipeline = HookPipeline.of(
            listOf(
                decl("pkg.hook", KOJO_KEY, PatchPhase.PREFIX),
                decl("pkg.hook", KOJO_KEY, PatchPhase.POSTFIX),
            ),
        )
        FunctionHookWiring.install(store, pipeline)
        val calls = mutableListOf<String>()
        pipeline.bind(KOJO_KEY, HookPhase.PREFIX, "pkg.hook") {
            calls += "PREFIX"
            HookResult.Continue
        }
        pipeline.bind(KOJO_KEY, HookPhase.POSTFIX, "pkg.hook") {
            calls += "POSTFIX"
            HookResult.Continue
        }

        val route = KojoRouteRegistry()
        var decision: KojoRouteDecision = KojoRouteDecision.TakeOver(ModValue.IntValue(4242L))
        route.claimCharacter(16, "pkg.route") {
            calls += "ROUTE"
            decision
        }
        FunctionHookWiring.install(store, pipeline, kojoRoute = route)

        var originalRuns = 0
        fun call(): ModValue = FunctionHookWiring.dispatchCall(
            store,
            KOJO_KEY,
            LongArray(0),
            emptyArray(),
            false,
        ) { _, _ ->
            originalRuns++
            ModValue.IntValue(7L)
        }

        val taken = call() as ModValue.IntValue
        assertEquals(4242L, taken.value, "接管返回值 = 路由处理器给的值")
        assertEquals(0, originalRuns, "接管后原函数不许被调用")
        assertEquals(listOf("ROUTE"), calls, "接管后 hook 链（含 PREFIX/POSTFIX）整段跳过")

        decision = KojoRouteDecision.Yield
        calls.clear()
        val yielded = call() as ModValue.IntValue
        assertEquals(7L, yielded.value, "让位后返回值回落到原函数")
        assertEquals(1, originalRuns, "让位后原函数照常执行")
        assertEquals(listOf("ROUTE", "PREFIX", "POSTFIX"), calls, "让位后 hook 链照常跑")
    }

    /**
     * C 条补充：接管只跳过**被接管键**的链；周围键的 hook 不受影响（旁路是键级不是全局开关）。
     */
    @Test
    fun `C TakeOver只跳过被接管键_邻键hook照常`() {
        val store = VariableStore()
        val pipeline = HookPipeline.of(
            listOf(
                decl("pkg.hook", KOJO_KEY, PatchPhase.PREFIX),
                decl("pkg.hook", NEIGHBOR_KEY, PatchPhase.PREFIX),
            ),
        )
        FunctionHookWiring.install(store, pipeline)
        val calls = mutableListOf<String>()
        pipeline.bind(KOJO_KEY, HookPhase.PREFIX, "pkg.hook") {
            calls += "KOJO_PREFIX"
            HookResult.Continue
        }
        pipeline.bind(NEIGHBOR_KEY, HookPhase.PREFIX, "pkg.hook") {
            calls += "NEIGHBOR_PREFIX"
            HookResult.Continue
        }

        val route = KojoRouteRegistry()
        route.claimCharacter(16, "pkg.route") { KojoRouteDecision.TakeOver(ModValue.IntValue(1L)) }
        FunctionHookWiring.install(store, pipeline, kojoRoute = route)

        FunctionHookWiring.dispatchCall(store, NEIGHBOR_KEY, LongArray(0), emptyArray(), false) { _, _ ->
            calls += "NEIGHBOR_ORIGINAL"
            ModValue.IntValue(2L)
        }

        assertEquals(listOf("NEIGHBOR_PREFIX", "NEIGHBOR_ORIGINAL"), calls)
    }

    // -------------------------------------------------------- D：嵌套 CALL

    /**
     * D 条：被 hook 的函数在另一 hook 处理器里被再次调用（深度 2）时仍进 hook 链，
     * 嵌套路径上的 PREFIX/POSTFIX 都跑到，深度守卫不误炸（无异常、failures 为空）。
     */
    @Test
    fun `D hook处理器里嵌套调用_深度2仍进链且PREFIX_POSTFIX都跑到`() {
        val store = VariableStore()
        val pipeline = HookPipeline.of(
            listOf(
                decl("pkg.hook", OUTER_KEY, PatchPhase.PREFIX),
                decl("pkg.hook", OUTER_KEY, PatchPhase.POSTFIX),
                decl("pkg.hook", INNER_KEY, PatchPhase.PREFIX),
                decl("pkg.hook", INNER_KEY, PatchPhase.POSTFIX),
            ),
        )
        FunctionHookWiring.install(store, pipeline)
        val calls = mutableListOf<String>()
        var nestedResult: ModValue? = null
        pipeline.bind(INNER_KEY, HookPhase.PREFIX, "pkg.hook") { calls += "INNER_PREFIX"; HookResult.Continue }
        pipeline.bind(INNER_KEY, HookPhase.POSTFIX, "pkg.hook") { calls += "INNER_POSTFIX"; HookResult.Continue }
        pipeline.bind(OUTER_KEY, HookPhase.PREFIX, "pkg.hook") {
            calls += "OUTER_PREFIX"
            nestedResult = FunctionHookWiring.dispatchCall(
                store,
                INNER_KEY,
                LongArray(0),
                emptyArray(),
                false,
            ) { _, _ ->
                calls += "INNER_ORIGINAL"
                ModValue.IntValue(11L)
            }
            HookResult.Continue
        }
        pipeline.bind(OUTER_KEY, HookPhase.POSTFIX, "pkg.hook") { calls += "OUTER_POSTFIX"; HookResult.Continue }

        assertTrue(NestedHookGate.installed(store), "接线后嵌套接管点必须认到已安装")
        assertTrue(NestedHookGate.hasHooks(store, INNER_KEY))
        assertFalse(NestedHookGate.hasHooks(store, "M_KOJO_K16_NOT_DECLARED"), "无声明槽的键由 NestedHookGate 判旁路")

        val outcome = FunctionHookWiring.dispatchCall(store, OUTER_KEY, LongArray(0), emptyArray(), false) { _, _ ->
            calls += "OUTER_ORIGINAL"
            ModValue.IntValue(21L)
        }

        assertEquals(21L, (outcome as ModValue.IntValue).value)
        assertEquals(11L, (nestedResult as ModValue.IntValue).value, "嵌套调用返回值必须原样带回处理器")
        assertEquals(
            listOf(
                "OUTER_PREFIX",
                "INNER_PREFIX",
                "INNER_ORIGINAL",
                "INNER_POSTFIX",
                "OUTER_ORIGINAL",
                "OUTER_POSTFIX",
            ),
            calls,
            "嵌套路径的 PREFIX/POSTFIX 都须跑到，且不得打乱外层序",
        )
    }

    /**
     * D 条补充：同一个键在它自己的处理器里被再调一次（自嵌套深度 2）仍逐层派发，
     * 深度守卫只在达到上限时抛、不把「重入」本身当越界。
     */
    @Test
    fun `D 同键自嵌套_重入深度2逐层派发不误炸`() {
        val store = VariableStore()
        val pipeline = HookPipeline.of(
            listOf(
                decl("pkg.hook", "M_KOJO_K16_RECUR", PatchPhase.PREFIX),
                decl("pkg.hook", "M_KOJO_K16_RECUR", PatchPhase.POSTFIX),
            ),
        )
        FunctionHookWiring.install(store, pipeline)
        val calls = mutableListOf<String>()
        var nested = false
        pipeline.bind("M_KOJO_K16_RECUR", HookPhase.PREFIX, "pkg.hook") {
            calls += "PREFIX"
            if (!nested) {
                nested = true
                FunctionHookWiring.dispatchCall(store, "M_KOJO_K16_RECUR", LongArray(0), emptyArray(), false) { _, _ ->
                    calls += "INNER_ORIGINAL"
                    ModValue.IntValue(1L)
                }
            }
            HookResult.Continue
        }
        pipeline.bind("M_KOJO_K16_RECUR", HookPhase.POSTFIX, "pkg.hook") {
            calls += "POSTFIX"
            HookResult.Continue
        }

        val outcome = FunctionHookWiring.dispatchCall(
            store,
            "M_KOJO_K16_RECUR",
            LongArray(0),
            emptyArray(),
            false,
        ) { _, _ ->
            calls += "OUTER_ORIGINAL"
            ModValue.IntValue(2L)
        }

        assertEquals(
            listOf("PREFIX", "PREFIX", "INNER_ORIGINAL", "POSTFIX", "OUTER_ORIGINAL", "POSTFIX"),
            calls,
        )
        assertEquals(2L, (outcome as ModValue.IntValue).value)
    }

    private companion object {
        /** 语料真实口上键形状（角色号 16，[KojoRouteRegistry.charaNoOf] 可解析）。 */
        const val KOJO_KEY = "M_KOJO_色情特化_MESSAGE_COM_K16_413"
        const val NEIGHBOR_KEY = "M_KOJO_色情特化_MESSAGE_COM_K15_414"
        const val OUTER_KEY = "M_KOJO_K16_OUTER"
        const val INNER_KEY = "M_KOJO_K16_INNER"
    }
}
