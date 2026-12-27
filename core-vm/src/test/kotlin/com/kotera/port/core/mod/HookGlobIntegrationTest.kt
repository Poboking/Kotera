package com.kotera.port.core.mod

import com.kotera.port.core.diag.DiagnosticDomain
import com.kotera.port.core.diag.DiagnosticOutcome
import com.kotera.port.core.diag.RuntimeDiagnostics
import com.kotera.port.core.patch.DeclarationRegistry
import com.kotera.port.core.patch.DeclarationSnapshot
import com.kotera.port.core.patch.DeclaredHook
import com.kotera.port.core.patch.HookDeclaration
import com.kotera.port.core.patch.HookPhase as PatchPhase
import com.kotera.port.core.vars.VariableStore
import com.kotera.port.modapi.HookDecl
import com.kotera.port.modapi.HookHandler
import com.kotera.port.modapi.HookPhase
import com.kotera.port.modapi.HookResult
import com.kotera.port.modapi.ModManifest
import com.kotera.port.modapi.ModValue
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * HOOKGLOB1 L8：selector 的**装配 → 派发整链**集成面（契约 §1 A/E/F/G 条）。
 *
 * 与 L4/L5 的单元面分工：
 * - [HookTargetExpansionTest] 断言展开算法本身（逐键、诊断、错误文案）；
 * - [HookPipelineSelectorTest] 断言槽表投影与绑定闸；
 * - **本文件**把作者面 [ModManifest] 一路喂到 [HookPipeline]/[FunctionHookWiring]，验证
 *   「manifest → 声明事务 → 槽表 → 派发」这条生产装配链上的语义没有在接缝处走样，
 *   并补 S12 的「无 selector 逐位不变」回归（多个精确键 + 空声明两例）。
 *
 * 语料根为空也能跑：全部用例是纯 JVM 装配，不依赖 ERB 语料 / 侧车产物。
 */
class HookGlobIntegrationTest {

    /** 精确键 / selector 的统一声明入口（缺省 = 精确键 PREFIX，与老 manifest 同形）。 */
    private fun decl(
        packageId: String,
        targetKey: String,
        phase: PatchPhase = PatchPhase.PREFIX,
        priority: Int = 0,
    ): DeclaredHook = DeclaredHook(
        packageId = packageId,
        declaration = HookDeclaration(targetKey = targetKey, phase = phase, priority = priority),
    )

    /** 作者面 manifest → 适配器 → 声明事务 → 冻结快照（生产装配的前半段）。 */
    private fun snapshotOf(vararg manifests: ModManifest): DeclarationSnapshot {
        val registry = DeclarationRegistry()
        for (manifest in manifests) {
            registry.addPackage(ModDeclarationAdapter.toDescriptor(manifest))
        }
        return registry.freeze()
    }

    // ---------------------------------------------------------------- A：边界

    /**
     * A 条（下划线边界）：星号匹配任意长（含 0），但**不跨越**未匹配的字面量，
     * 故 M_KOJO_K1_* 命中 K1_A / K1_ / K1_A_EXTRA，独独不命中 K12_B。
     */
    @Test
    fun `A 星号不跨字面边界_命中K1不命中K12`() {
        val universe = setOf("M_KOJO_K1_A", "M_KOJO_K1_", "M_KOJO_K1_A_EXTRA", "M_KOJO_K12_B")
        val pipeline = HookPipeline.of(
            listOf(decl("pkg.glob", "M_KOJO_K1_*")),
            universe = universe,
        )

        assertEquals(listOf("M_KOJO_K1_A"), pipeline.slotsOf("M_KOJO_K1_A").map { it.targetKey })
        assertEquals(listOf("M_KOJO_K1_"), pipeline.slotsOf("M_KOJO_K1_").map { it.targetKey }, "星号必须匹配空尾")
        assertEquals(
            listOf("M_KOJO_K1_A_EXTRA"),
            pipeline.slotsOf("M_KOJO_K1_A_EXTRA").map { it.targetKey },
            "星号必须匹配「下划线之后的任意长尾巴」",
        )
        assertTrue(pipeline.slotsOf("M_KOJO_K12_B").isEmpty(), "K12_B 不在 K1_* 的边界内")
        assertFalse(pipeline.hasHooks("M_KOJO_K12_B"))
    }

    /** A 条：问号恰好一个 UTF-16 code unit —— 不匹配 0 个、也不匹配 2 个字符。 */
    @Test
    fun `A 问号恰好一个code unit_零字符与两字符都不命中`() {
        val universe = setOf("M_KOJO_K1_A", "M_KOJO_K11_A", "M_KOJO_K_A")
        val pipeline = HookPipeline.of(
            listOf(decl("pkg.glob", "M_KOJO_K?_A")),
            universe = universe,
        )

        assertEquals(listOf("M_KOJO_K1_A"), pipeline.registrations().map { it.functionKey })
        assertTrue(pipeline.slotsOf("M_KOJO_K_A").isEmpty(), "问号不得匹配 0 个字符")
        assertTrue(pipeline.slotsOf("M_KOJO_K11_A").isEmpty(), "问号不得匹配 2 个字符")
    }

    /**
     * A 条（UTF-16 口径）：问号是**一个 UTF-16 code unit**，不是「一个 Unicode 码点」。
     * 星平面字符（如 U+1F600）在 UTF-16 里是 2 个 code unit（代理对），故单个问号不命中它。
     */
    @Test
    fun `A 问号按UTF16口径_不命中代理对`() {
        val emoji = "X_\uD83D\uDE00_Y"
        val universe = setOf(emoji, "X_AB_Y", "X_A_Y")
        val pipeline = HookPipeline.of(
            listOf(decl("pkg.glob", "X_?_Y")),
            universe = universe,
        )

        assertEquals(listOf("X_A_Y"), pipeline.registrations().map { it.functionKey })
        assertTrue(pipeline.slotsOf(emoji).isEmpty(), "代理对占 2 个 code unit，单个问号不得命中")
        assertTrue(pipeline.slotsOf("X_AB_Y").isEmpty())
    }

    /** A 条：连续星号折叠成一个 —— a**b 与 a*b 的命中集逐键相同。 */
    @Test
    fun `A 双星折叠后与单星同义`() {
        val universe = setOf("M_KOJO_K1_A", "M_KOJO_K1_B", "M_KOJO_K2_A")
        val doubleStar = HookPipeline.of(listOf(decl("pkg.glob", "M_KOJO_K1_**")), universe = universe)
        val singleStar = HookPipeline.of(listOf(decl("pkg.glob", "M_KOJO_K1_*")), universe = universe)

        assertEquals(
            singleStar.registrations().map { it.functionKey },
            doubleStar.registrations().map { it.functionKey },
        )
        assertEquals(listOf("M_KOJO_K1_A", "M_KOJO_K1_B"), doubleStar.registrations().map { it.functionKey })
    }

    /** A 条：声明与宇宙两侧都按 trim+uppercase 归一，小写声明命中大写键、小写宇宙项归一后也命中。 */
    @Test
    fun `A 大小写归一_小写声明命中大写键_小写宇宙项也归一`() {
        val universe = setOf("M_KOJO_K1_A", "m_kojo_k1_b")
        val pipeline = HookPipeline.of(
            listOf(decl("pkg.glob", " m_kojo_k1_* ")),
            universe = universe,
        )

        val slotA = pipeline.slotsOf("M_KOJO_K1_A").single()
        assertEquals("M_KOJO_K1_A", slotA.targetKey)
        assertEquals(" m_kojo_k1_* ", slotA.declaredTargetKey, "declaredTargetKey 保留作者原文")
        assertEquals("M_KOJO_K1_A", pipeline.slotsOf("m_kojo_k1_a").single().targetKey, "查表侧也归一")
        assertEquals(
            listOf("M_KOJO_K1_A", "M_KOJO_K1_B"),
            pipeline.registrations().map { it.functionKey },
            "宇宙里的小写项归一后必须命中",
        )
    }

    // ------------------------------------------------------------ E：事件键

    /**
     * E 条：selector 命中**事件键**同样建槽（S2 universe 是 bindings ∪ events，展开器不区分来源），
     * 且 registrations 行的 declaredTargetKey 保持作者原文。
     */
    @Test
    fun `E selector命中事件键_建槽且declaredTargetKey为作者原文`() {
        val universe = setOf("EVENTTURNEND", "EVENTCOM", "M_KOJO_K1_A")
        val pipeline = HookPipeline.of(
            listOf(decl("pkg.event", "event*")),
            universe = universe,
        )

        assertEquals(listOf("EVENTCOM", "EVENTTURNEND"), pipeline.registrations().map { it.functionKey })
        assertTrue(pipeline.registrations().all { it.declaredTargetKey == "event*" })
        val slot = pipeline.slotsOf("EVENTTURNEND").single()
        assertEquals("EVENTTURNEND", slot.targetKey)
        assertEquals("event*", slot.declaredTargetKey)
        assertEquals("event*", pipeline.declaredTargetKeyOf("EVENTTURNEND", PatchPhase.PREFIX, "pkg.event"))
    }

    /** E 条：事件键走 [FunctionHookWiring.dispatchEvent] 真派发 —— PREFIX 放行时原事件照常执行。 */
    @Test
    fun `E 事件键派发_PREFIX放行后原事件照常执行`() {
        val pipeline = HookPipeline.of(
            listOf(decl("pkg.event", "EVENT*")),
            universe = setOf("EVENTTURNEND"),
        )
        val store = VariableStore()
        FunctionHookWiring.install(store, pipeline)
        val seen = mutableListOf<String>()
        pipeline.bind("EVENTTURNEND", HookPhase.PREFIX, "pkg.event") { context ->
            seen += context.targetKey
            HookResult.Continue
        }

        var originalRuns = 0
        val handled = FunctionHookWiring.dispatchEvent(store, "EVENTTURNEND") {
            originalRuns++
            true
        }

        assertTrue(handled)
        assertEquals(1, originalRuns)
        assertEquals(listOf("EVENTTURNEND"), seen)
    }

    /** E 条：事件键上 PREFIX 用 Replace(0) 短路 ⇒ 原事件不执行、派发结果按「未执行」折 false。 */
    @Test
    fun `E 事件键派发_Replace零短路原事件`() {
        val pipeline = HookPipeline.of(
            listOf(decl("pkg.event", "EVENT*")),
            universe = setOf("EVENTTURNEND"),
        )
        val store = VariableStore()
        FunctionHookWiring.install(store, pipeline)
        pipeline.bind("EVENTTURNEND", HookPhase.PREFIX, "pkg.event") {
            HookResult.Replace(ModValue.IntValue(0L))
        }

        var originalRuns = 0
        val handled = FunctionHookWiring.dispatchEvent(store, "EVENTTURNEND") {
            originalRuns++
            true
        }

        assertFalse(handled, "Replace(0) = 事件未执行")
        assertEquals(0, originalRuns, "短路后原事件体不许执行")
    }

    // ------------------------------------------------- F：零命中 fail-closed / allowEmpty

    /**
     * F 条：同一 selector 从作者面 manifest 一路走到装配，宇宙无命中且缺省 minMatches=1 ⇒
     * [HookDeclarationException]（整链 fail-closed，不是只测 expander）。
     */
    @Test
    fun `F manifest到管线_零命中fail-closed抛HookDeclarationException`() {
        val snapshot = snapshotOf(
            ModManifest(
                packageId = "pkg.glob",
                hooks = listOf(HookDecl("M_KOJO_K9_*", HookPhase.PREFIX)),
            ),
        )

        val error = assertFailsWith<HookDeclarationException> {
            HookPipeline.of(snapshot.hookDeclarations, universe = setOf("M_KOJO_K1_A"))
        }
        val message = error.message.orEmpty()
        assertTrue("pkg.glob" in message, "文案必须点名包：$message")
        assertTrue("M_KOJO_K9_*" in message, "文案必须点名原声明：$message")
        assertTrue("命中不足" in message, "文案必须点明命中下限：$message")
    }

    /**
     * F 条：allowEmpty=true（配 minMatches=0）时零命中合法 —— 不抛、不建槽、registrations 为空，
     * 并在诊断面留一条 SKIPPED / HOOK_SELECTOR_EMPTY（S4；reason code 与 L4 同源常量）。
     */
    @Test
    fun `F manifest到管线_allowEmpty零命中不建槽且记一条诊断`() {
        val snapshot = snapshotOf(
            ModManifest(
                packageId = "pkg.empty",
                hooks = listOf(
                    HookDecl("m_kojo_k9_*", HookPhase.PREFIX, minMatches = 0, allowEmpty = true),
                ),
            ),
        )
        val diagnostics = RuntimeDiagnostics()

        val pipeline = HookPipeline.of(
            snapshot.hookDeclarations,
            diagnostics = diagnostics,
            universe = setOf("M_KOJO_K1_A"),
        )

        assertTrue(pipeline.registrations().isEmpty(), "零命中不得建槽")
        assertFalse(pipeline.hasHooks("M_KOJO_K9_A"))
        val records = diagnostics.snapshot().filter { it.domain == DiagnosticDomain.HOOK }
        val record = records.single()
        assertEquals("pkg.empty", record.packageId)
        assertEquals(DiagnosticOutcome.SKIPPED, record.outcome)
        assertEquals(HookTargetExpansion.REASON_SELECTOR_EMPTY, record.reasonCode)
        assertEquals("M_KOJO_K9_*", record.key, "诊断键 = 归一后的 selector")
    }

    /** F 条反向：allowEmpty 只对**零命中**放行；一旦命中仍照常建槽（不是「声明被忽略」）。 */
    @Test
    fun `F allowEmpty有命中时照常建槽`() {
        val snapshot = snapshotOf(
            ModManifest(
                packageId = "pkg.hit",
                hooks = listOf(
                    HookDecl("M_KOJO_K9_*", HookPhase.PREFIX, minMatches = 0, allowEmpty = true),
                ),
            ),
        )

        val pipeline = HookPipeline.of(snapshot.hookDeclarations, universe = setOf("M_KOJO_K9_A"))

        assertEquals(listOf("M_KOJO_K9_A"), pipeline.registrations().map { it.functionKey })
        assertEquals(listOf("M_KOJO_K9_A"), pipeline.slotsOf("M_KOJO_K9_A").map { it.targetKey })
    }

    // --------------------------------------------------- G：无 selector 逐位不变（S12）

    /** G 条：多个精确键的 registrations 投影与引入 selector 前的形状逐位一致（键字典序兜底 → priority → 声明序）。 */
    @Test
    fun `G 多精确键_registrations投影形状与旧断言一致`() {
        val pipeline = HookPipeline.of(
            listOf(
                decl("mmm.mid", "COM100"),
                decl("zzz.late", "COM300"),
                decl("aaa.early", "COM300"),
                decl("nnn.post", "COM300"),
            ),
        )

        assertEquals(
            listOf(
                Triple("COM100", 0, "mmm.mid"),
                Triple("COM300", 0, "zzz.late"),
                Triple("COM300", 0, "aaa.early"),
                Triple("COM300", 0, "nnn.post"),
            ),
            pipeline.registrations().map { Triple(it.functionKey, it.priority, it.packageId) },
        )
        assertTrue(pipeline.registrations().all { it.declaredTargetKey == it.functionKey })
        assertTrue(pipeline.slotsOf("COM300").all { it.declaredTargetKey == it.targetKey })
    }

    /** G 条：空声明列表 ⇒ 空槽表 + 空投影 + 零诊断，不因新字段多行或多一次展开。 */
    @Test
    fun `G 空声明列表_零槽零投影零诊断`() {
        val diagnostics = RuntimeDiagnostics()
        val pipeline = HookPipeline.of(emptyList(), diagnostics = diagnostics)

        assertTrue(pipeline.registrations().isEmpty())
        assertTrue(pipeline.slotsOf("COM100").isEmpty())
        assertFalse(pipeline.hasHooks("COM100"))
        assertEquals(0, pipeline.retiredSlotCount)
        assertTrue(diagnostics.snapshot().isEmpty(), "空声明不该产生诊断")
    }

    /** G 条：精确键声明在 universe 为空/未注入时行为不变（S9 只约束 selector）。 */
    @Test
    fun `G 精确键不因universe缺失而抛`() {
        val pipeline = HookPipeline.of(
            listOf(decl("pkg.exact", "COM300")),
            universe = emptySet(),
        )
        assertEquals(listOf("COM300"), pipeline.registrations().map { it.functionKey })

        val handler = HookHandler { HookResult.Continue }
        pipeline.bind("COM300", HookPhase.PREFIX, "pkg.exact", handler)
        assertEquals(1, pipeline.bindingCountsOf("pkg.exact").sum())
    }
}
