package com.kotera.port.core.mod

import com.kotera.port.core.patch.DeclaredHook
import com.kotera.port.core.patch.HookDeclaration
import com.kotera.port.core.patch.HookPhase
import com.kotera.port.modapi.HookHandler
import com.kotera.port.modapi.HookResult
import com.kotera.port.modapi.ModCallArg
import com.kotera.port.modapi.ModValue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import com.kotera.port.modapi.HookPhase as ModHookPhase

/**
 * HookPipeline 的 selector 接线闸（CONTRACT-HOOKGLOB1 L5）。
 *
 * 钉住三件事：① [HookPipeline.of] 把展开**全权委托** [HookTargetExpansion]（键字典序、键内
 * `priority` 升序 → 声明序、逐行带 `declaredTargetKey`，本类不重排不丢字段）；② S9 fail-closed
 * （selector 声明 + universe 缺席 ⇒ 装配期 [HookDeclarationException]，精确键不受影响）；③ 无 selector
 * 的路径**逐字段回归**——同一组精确键声明的派发序与 `registrations()` 投影与引入 selector 前一致
 * （回归断言口径取自既有 `HookPipelineTest` / `HookConflictOrderTest`，不另造）。
 */
class HookPipelineSelectorTest {

    /** 本文件的声明构造点只关心「包 / 键 / 相位 / 优先级」，其余字段留契约缺省值（断言它们在展开后不变）。 */
    private fun decl(
        pkg: String,
        target: String,
        phase: HookPhase = HookPhase.PREFIX,
        priority: Int = 0,
    ): DeclaredHook = DeclaredHook(
        packageId = pkg,
        declaration = HookDeclaration(
            targetKey = target,
            phase = phase,
            priority = priority,
        ),
    )

    @Test
    fun `精确键与selector混合_每个展开键都有槽且声明来源与槽序正确`() {
        val universe = setOf("COM300", "M_KOJO_K1_A", "M_KOJO_K1_B", "M_KOJO_K12_C")
        val pipeline = HookPipeline.of(
            listOf(
                decl("mod.exact", "COM300", priority = 5),
                decl("mod.k1", "m_kojo_k1_*", priority = 0),
                decl("mod.all", "M_KOJO_*", priority = 3),
            ),
            universe = universe,
        )

        for (key in universe) {
            assertTrue(pipeline.hasHooks(key), "展开键 $key 必须有槽：$key")
        }
        // 精确键：一条声明一行，declaredTargetKey == 归一后的函数键。
        val exact = pipeline.slotsOf("com300")
        assertEquals(1, exact.size)
        assertEquals("mod.exact", exact.single().packageId)
        assertEquals("COM300", exact.single().targetKey)
        assertEquals("COM300", exact.single().declaredTargetKey)
        assertEquals(HookPhase.PREFIX, exact.single().phase)
        assertEquals(5, exact.single().priority)

        // K1_A 同时被两条 selector 命中：槽序 = priority 升序（mod.k1 的 0 先于 mod.all 的 3），
        // 每行各自带自己那条声明的原文（大小写不归一，故是小写那条原文）。
        val k1a = pipeline.slotsOf("M_KOJO_K1_A")
        assertEquals(listOf("mod.k1", "mod.all"), k1a.map { it.packageId })
        assertEquals(listOf("m_kojo_k1_*", "M_KOJO_*"), k1a.map { it.declaredTargetKey })
        assertEquals(listOf(0, 3), k1a.map { it.priority })
        // S5：同一条声明的全部展开槽共享同一 order（= 声明下标）。
        assertEquals(listOf(1, 2), k1a.map { it.order })
        assertEquals(
            listOf("mod.k1", "mod.k12").filter { it == "mod.k1" },
            pipeline.slotsOf("M_KOJO_K1_B").map { it.packageId }.take(1),
        )
        assertEquals(listOf("mod.k1", "mod.all"), pipeline.slotsOf("M_KOJO_K1_B").map { it.packageId })
        assertEquals(listOf("mod.all"), pipeline.slotsOf("M_KOJO_K12_C").map { it.packageId })
        assertEquals("M_KOJO_*", pipeline.slotsOf("M_KOJO_K12_C").single().declaredTargetKey)
        // 槽内权限位逐行透传同一条声明（selector 展开不串味）。
        assertFalse(k1a.first().mayMutateArgs)
        assertTrue(k1a.first().continueOnHandlerFailure)
    }

    @Test
    fun `下划线边界的selector不跨角色号误伤_K1不命中K12_K21`() {
        // 契约 §0「为什么不是裸前缀」的实证：裸前缀 M_KOJO_K1_ 会误伤 K12，glob 因 `_` 边界不命中。
        val pipeline = HookPipeline.of(
            listOf(decl("mod.k1", "M_KOJO_K1_*")),
            universe = setOf("M_KOJO_K1_A", "M_KOJO_K1_AB", "M_KOJO_K12_A", "M_KOJO_K21_A"),
        )
        assertTrue(pipeline.hasHooks("M_KOJO_K1_A"))
        assertTrue(pipeline.hasHooks("M_KOJO_K1_AB"))
        assertFalse(pipeline.hasHooks("M_KOJO_K12_A"))
        assertFalse(pipeline.hasHooks("M_KOJO_K21_A"))
        // 两条命中键各一行槽，声明原文逐行带回（不因键多而复制/丢字段）。
        assertEquals(1, pipeline.slotsOf("M_KOJO_K1_A").size)
        assertEquals(1, pipeline.slotsOf("M_KOJO_K1_AB").size)
        assertEquals("M_KOJO_K1_*", pipeline.slotsOf("M_KOJO_K1_AB").single().declaredTargetKey)
    }

    @Test
    fun `同一条声明展开的多个键_各自派发到同一处理器且不串味`() {
        val pipeline = HookPipeline.of(
            listOf(decl("mod.k1", "M_KOJO_K1_*", priority = 7)),
            universe = setOf("M_KOJO_K1_A", "M_KOJO_K1_B"),
        )
        val seen = mutableListOf<String>()
        // 同一个 handler 实例绑到两个展开键（契约 S10 的「全部有槽才绑」在 L6；本 lane 只验槽面）。
        val handler = HookHandler { ctx ->
            seen += ctx.targetKey
            HookResult.Continue
        }
        pipeline.bind("M_KOJO_K1_A", ModHookPhase.PREFIX, "mod.k1", handler)
        pipeline.bind("M_KOJO_K1_B", ModHookPhase.PREFIX, "mod.k1", handler)

        pipeline.dispatch("M_KOJO_K1_A", emptyArray()) { ModValue.of(1L) }
        assertEquals(listOf("M_KOJO_K1_A"), seen)
        pipeline.dispatch("M_KOJO_K1_B", emptyArray()) { ModValue.of(2L) }
        assertEquals(listOf("M_KOJO_K1_A", "M_KOJO_K1_B"), seen)
        // 两个键各自一行槽、declaredTargetKey 同一条原文；解绑其中一个不影响另一个。
        assertEquals("M_KOJO_K1_*", pipeline.slotsOf("M_KOJO_K1_A").single().declaredTargetKey)
        assertEquals("M_KOJO_K1_*", pipeline.slotsOf("M_KOJO_K1_B").single().declaredTargetKey)
    }

    @Test
    fun `selector声明_缺universe_装配期抛HookDeclarationException`() {
        val declarations = listOf(decl("mod.k1", "M_KOJO_K1_*"))
        // null 与空集两形都是 S9 的「未注入目录」：一律装配期抛，不许静默变成「没有 hook」。
        for (absent in listOf<Set<String>?>(null, emptySet())) {
            val failure = assertThrows<HookDeclarationException> {
                HookPipeline.of(declarations, universe = absent)
            }
            val message = failure.message.orEmpty()
            assertTrue(message.contains("mod.k1"), "失败文案必须点名包：$message")
            assertTrue(message.contains("M_KOJO_K1_*"), "失败文案必须点名原声明：$message")
            assertTrue(message.contains("universe") || message.contains("宇宙"), "失败文案必须点名缺目录：$message")
        }
    }

    @Test
    fun `精确键声明_缺universe_不抛且派发与既有行为一致`() {
        val pipeline = HookPipeline.of(
            listOf(
                decl("pkgA", "COM300", priority = 10),
                decl("pkgB", "COM300", priority = 0),
                decl("pkgC", "COM300", priority = 0),
            ),
            // universe 缺席：精确键声明不消费它（S2/S9），与引入 selector 前逐位一致。
            universe = null,
        )
        val order = mutableListOf<String>()
        for (pkg in listOf("pkgA", "pkgB", "pkgC")) {
            pipeline.bind("COM300", ModHookPhase.PREFIX, pkg) {
                order += pkg
                HookResult.Continue
            }
        }
        pipeline.dispatch("COM300", emptyArray()) {
            order += "ORIGINAL"
            ModValue.of(1L)
        }
        assertEquals(listOf("pkgB", "pkgC", "pkgA", "ORIGINAL"), order)
    }

    @Test
    fun `空声明列表_空pipeline且hasHooks全false`() {
        // 零分配旁路：仍要给出可用对象，且任何键都没有槽。
        for (pipeline in listOf(
            HookPipeline.of(emptyList()),
            HookPipeline.of(emptyList(), universe = emptySet()),
            HookPipeline.of(emptyList(), universe = setOf("COM300")),
        )) {
            assertFalse(pipeline.hasHooks("COM300"))
            assertTrue(pipeline.slotsOf("ANY_KEY").isEmpty())
            assertTrue(pipeline.registrations().isEmpty())
        }
        var calls = 0
        val outcome = HookPipeline.of(emptyList()).dispatch("COM300", emptyArray()) {
            calls++
            ModValue.of(7L)
        }
        assertEquals(1, calls)
        assertEquals(ModValue.of(7L), outcome.returnValue)
        assertTrue(outcome.originalRan)
    }

    @Test
    fun `bind在展开键上成功_未声明键照旧IllegalArgumentException`() {
        val pipeline = HookPipeline.of(
            listOf(decl("mod.k1", "M_KOJO_K1_*")),
            universe = setOf("M_KOJO_K1_A", "M_KOJO_K12_A"),
        )
        pipeline.bind("M_KOJO_K1_A", ModHookPhase.PREFIX, "mod.k1") { HookResult.Continue }
        // 「目录里有但本条 selector 没展开到」与「目录里没有」都照旧走既有未声明槽闸。
        assertThrows<IllegalArgumentException> {
            pipeline.bind("M_KOJO_K12_A", ModHookPhase.PREFIX, "mod.k1") { HookResult.Continue }
        }
        assertThrows<IllegalArgumentException> {
            pipeline.bind("M_KOJO_K1_Z", ModHookPhase.PREFIX, "mod.k1") { HookResult.Continue }
        }
        // 相位不同也是未声明槽（槽身份 = 键 × 相位 × 包）。
        assertThrows<IllegalArgumentException> {
            pipeline.bind("M_KOJO_K1_A", ModHookPhase.POSTFIX, "mod.k1") { HookResult.Continue }
        }
    }

    @Test
    fun `无selector回归_精确键派发序与registrations投影逐字段不变`() {
        // 口径同既有 HookConflictOrderTest「多函数投影全序」：投影 = functionKey 字典序 → priority
        // 升序 → 声明序；派发 = 相位分段 → priority 升序 → 声明序。两处都与 selector 引入前一致。
        val pipeline = HookPipeline.of(
            listOf(
                decl("zzz.late", "COM300", priority = 0),
                decl("aaa.early", "COM300", priority = 0),
                decl("mmm.mid", "COM100", priority = 0),
                decl("nnn.post", "COM300", phase = HookPhase.POSTFIX, priority = 0),
            ),
        )
        val order = mutableListOf<String>()
        for (pkg in listOf("zzz.late", "aaa.early")) {
            pipeline.bind("COM300", ModHookPhase.PREFIX, pkg) {
                order += "pre:" + pkg
                HookResult.Continue
            }
        }
        pipeline.bind("COM300", ModHookPhase.POSTFIX, "nnn.post") {
            order += "post:nnn.post"
            HookResult.Continue
        }
        pipeline.dispatch("COM300", emptyArray()) {
            order += "ORIGINAL"
            ModValue.of(1L)
        }
        assertEquals(
            listOf("pre:zzz.late", "pre:aaa.early", "ORIGINAL", "post:nnn.post"),
            order,
        )
        val projected = pipeline.registrations().map {
            Triple(it.functionKey, it.priority, it.packageId)
        }
        assertEquals(
            listOf(
                Triple("COM100", 0, "mmm.mid"),
                Triple("COM300", 0, "zzz.late"),
                Triple("COM300", 0, "aaa.early"),
                Triple("COM300", 0, "nnn.post"),
            ),
            projected,
        )
        // 精确键声明的 declaredTargetKey 恒等于 functionKey（S11 的退化形）。
        val declaredFromProjection = pipeline.registrations().map { registration ->
            pipeline.declaredTargetKeyOf(
                registration.functionKey,
                enginePhase(registration.kind),
                registration.packageId,
            )
        }
        assertEquals(projected.map { it.first }, declaredFromProjection)
    }

    @Test
    fun `declaredTargetKeyOf_精确键返归一键_selector返原文_未知与错相位返null`() {
        val pipeline = HookPipeline.of(
            listOf(
                decl("mod.exact", " com300 ", priority = 5),
                decl("mod.k1", "M_KOJO_K1_*", priority = 0),
            ),
            universe = setOf("M_KOJO_K1_A"),
        )
        assertEquals("COM300", pipeline.declaredTargetKeyOf("com300", HookPhase.PREFIX, "mod.exact"))
        assertEquals("M_KOJO_K1_*", pipeline.declaredTargetKeyOf("M_KOJO_K1_A", HookPhase.PREFIX, "mod.k1"))
        // 未声明：键不在槽表 / 包不符 / 相位不符，三种都答 null（不抛、不伪造）。
        assertNull(pipeline.declaredTargetKeyOf("M_KOJO_K1_Z", HookPhase.PREFIX, "mod.k1"))
        assertNull(pipeline.declaredTargetKeyOf("M_KOJO_K1_A", HookPhase.PREFIX, "mod.exact"))
        assertNull(pipeline.declaredTargetKeyOf("M_KOJO_K1_A", HookPhase.POSTFIX, "mod.k1"))
    }

    @Test
    fun `HookSlot缺省declaredTargetKey等于targetKey`() {
        // 缺省值放在参数表末尾 = 既有构造点（本仓只有 HookPipeline.of 一处）零连锁改，语义不变。
        val slot = HookPipeline.HookSlot(
            targetKey = "COM300",
            packageId = "mod.exact",
            phase = HookPhase.PREFIX,
            priority = 0,
            order = 0,
            mayMutateArgs = false,
            mayMutateReturn = false,
            runOnFailure = false,
            continueOnHandlerFailure = true,
        )
        assertEquals("COM300", slot.declaredTargetKey)
    }

    private fun enginePhase(phase: ModHookPhase): HookPhase = when (phase) {
        ModHookPhase.PREFIX -> HookPhase.PREFIX
        ModHookPhase.POSTFIX -> HookPhase.POSTFIX
    }
}
