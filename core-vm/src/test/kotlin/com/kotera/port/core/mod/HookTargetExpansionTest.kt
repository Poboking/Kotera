package com.kotera.port.core.mod

import com.kotera.port.core.diag.DiagnosticOutcome
import com.kotera.port.core.diag.RuntimeDiagnostics
import com.kotera.port.core.patch.DeclaredHook
import com.kotera.port.core.patch.HookDeclaration
import com.kotera.port.core.patch.HookPhase
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * HOOKGLOB1 L4 展开器的定向单测（契约第 1 节 S1–S9 逐条落地）。
 *
 * 每条断言的第三个参数写清「为什么这条断言成立」：判据来自契约哪一条，而不是现象复述。
 */
class HookTargetExpansionTest {

    /**
     * 基础声明：目标键 / 包 / 相位三项定位槽身份，其余字段取 [HookDeclaration] 缺省值。
     *
     * 参数压在 5 个以内，单点覆盖走下面几个链式扩展 —— 每个用例只改自己关心的那一维，
     * 读断言时不必回头数位置参数。
     */
    private fun decl(
        targetKey: String,
        packageId: String = PKG_A,
        phase: HookPhase = HookPhase.PREFIX,
    ): DeclaredHook = DeclaredHook(packageId, HookDeclaration(targetKey = targetKey, phase = phase))

    /** selector 专用字段（minMatches / allowEmpty）。 */
    private fun DeclaredHook.sel(minMatches: Int, allowEmpty: Boolean = false): DeclaredHook =
        copy(declaration = declaration.copy(minMatches = minMatches, allowEmpty = allowEmpty))

    /** 优先级（升序先执行）。 */
    private fun DeclaredHook.pri(priority: Int): DeclaredHook =
        copy(declaration = declaration.copy(priority = priority))

    /** 改动权限位。 */
    private fun DeclaredHook.mut(mayMutateArgs: Boolean, mayMutateReturn: Boolean): DeclaredHook =
        copy(
            declaration = declaration.copy(
                mayMutateArgs = mayMutateArgs,
                mayMutateReturn = mayMutateReturn,
            ),
        )

    /** 被 hook 函数抛错时是否仍执行本 hook。 */
    private fun DeclaredHook.onFail(runOnFailure: Boolean): DeclaredHook =
        copy(declaration = declaration.copy(runOnFailure = runOnFailure))

    /** 本槽处理器抛错后是否保持绑定。 */
    private fun DeclaredHook.handlerSurvives(continueOnHandlerFailure: Boolean): DeclaredHook =
        copy(declaration = declaration.copy(continueOnHandlerFailure = continueOnHandlerFailure))

    @Test
    fun `精确键原样产出一行 权限字段全透传 且不查 universe`() {
        val expansion = HookTargetExpansion.expand(
            declarations = listOf(
                decl(" M_KOJO_K1_A ")
                    .pri(7)
                    .mut(mayMutateArgs = true, mayMutateReturn = true)
                    .onFail(true)
                    .handlerSurvives(false),
            ),
            universe = null,
        )

        val slot = expansion.slotsByTarget.getValue("M_KOJO_K1_A").single()
        assertEquals("M_KOJO_K1_A", slot.targetKey, "S1：精确键只做 canonical 归一，原样进表")
        assertEquals("M_KOJO_K1_A", slot.declaredTargetKey, "S11：精确键的声明串 == 函数键")
        assertEquals(PKG_A, slot.packageId, "槽归属声明包")
        assertEquals(HookPhase.PREFIX, slot.phase, "相位透传")
        assertEquals(7, slot.priority, "priority 透传")
        assertEquals(0, slot.order, "声明的 order = 它在声明列表里的下标")
        assertTrue(slot.mayMutateArgs, "S1：mayMutateArgs 透传")
        assertTrue(slot.mayMutateReturn, "S1：mayMutateReturn 透传")
        assertTrue(slot.runOnFailure, "S1：runOnFailure 透传")
        assertFalse(slot.continueOnHandlerFailure, "S1：continueOnHandlerFailure 透传")
        assertEquals(1, expansion.expandedCount, "精确键恰好产出一条槽")
        assertEquals(0, expansion.wildcardDeclarationCount, "无通配符不计入 selector 声明数")
    }

    @Test
    fun `精确键声明 minMatches 非缺省即装配期失败`() {
        val error = assertThrows<HookDeclarationException> {
            HookTargetExpansion.expand(
                declarations = listOf(decl("M_KOJO_K1_A").sel(minMatches = 2)),
                universe = setOf("M_KOJO_K1_A"),
            )
        }
        val message = error.message.orEmpty()
        assertTrue(
            message.contains(PKG_A) && message.contains("M_KOJO_K1_A") &&
                message.contains("PREFIX") && message.contains("minMatches=2"),
            "S1+S8：精确键不支持 minMatches，文案必须点名包 / 原声明 / 相位 / 实际值；实际=$message",
        )
        assertTrue(
            message.contains("精确键"),
            "S8：提示要说明「精确键」而非笼统「声明非法」；实际=$message",
        )
        // S8：赋值给 IllegalArgumentException 静态类型即编译期验继承关系，且不篡改消息
        val asIae: IllegalArgumentException = error
        assertEquals(message, asIae.message, "S8：统一继承 IllegalArgumentException 且消息原样")
    }

    @Test
    fun `精确键声明 allowEmpty 即装配期失败`() {
        val error = assertThrows<HookDeclarationException> {
            HookTargetExpansion.expand(
                declarations = listOf(decl("M_KOJO_K1_A").sel(minMatches = 0, allowEmpty = true)),
                universe = null,
            )
        }
        assertTrue(
            error.message.orEmpty().contains("allowEmpty"),
            "S1：精确键不允许 allowEmpty（要求逐位不变的旧行为）；实际=${error.message}",
        )
    }

    @Test
    fun `selector 命中键按字典序展开 且 declaredTargetKey 保留原声明串`() {
        val expansion = HookTargetExpansion.expand(
            declarations = listOf(decl("M_KOJO_K1_*")),
            universe = setOf("m_kojo_k1_b", "M_KOJO_K1_B", "M_KOJO_K1_A", "OTHER"),
        )

        assertEquals(
            listOf("M_KOJO_K1_A", "M_KOJO_K1_B"),
            expansion.slotsByTarget.keys.toList(),
            "S5：命中键字典序 + universe 两侧归一去重（重复的 B 只留一个）",
        )
        for (slot in expansion.slotsByTarget.values.flatten()) {
            assertEquals(
                "M_KOJO_K1_*",
                slot.declaredTargetKey,
                "S11：展开槽记住原声明串（不是命中键）",
            )
            assertEquals(0, slot.order, "S5：同一声明的全部展开槽共享声明序")
        }
        assertEquals(2, expansion.expandedCount, "S6 计数口径 = 实际产出的槽行数")
        assertEquals(1, expansion.wildcardDeclarationCount, "含通配符的声明计 1 条")
    }

    @Test
    fun `minMatches 满足时不报错`() {
        val expansion = HookTargetExpansion.expand(
            declarations = listOf(decl("A_*").sel(minMatches = 2)),
            universe = setOf("A_1", "A_2", "A_3"),
        )
        assertEquals(1, expansion.slotsByTarget.getValue("A_1").size, "每个命中键一行")
        assertEquals(3, expansion.expandedCount, "S3：命中数 3 >= minMatches 2 即合法（不按 minMatches 截断）")
    }

    @Test
    fun `minMatches 不足即失败 且文案带候选键`() {
        val error = assertThrows<HookDeclarationException> {
            HookTargetExpansion.expand(
                declarations = listOf(decl("M_KOJO_K9_*")),
                universe = setOf("M_KOJO_K1_A", "M_KOJO_K1_B", "M_KOJO_K2_A"),
            )
        }
        val message = error.message.orEmpty()
        assertTrue(
            message.contains("M_KOJO_K9_*") && message.contains("minMatches=1") &&
                message.contains("0 个键"),
            "S3+S8：文案点名 selector / 下限 / 实得命中数；实际=$message",
        )
        assertTrue(
            message.contains("候选") && message.contains("M_KOJO_K1_A"),
            "S8：零命中必须给「最长字面前缀相近」的候选（此处是 K1 组）；实际=$message",
        )
    }

    @Test
    fun `minMatches 为零且 allowEmpty 时零命中不建槽 但记一条 WARN 诊断`() {
        val diagnostics = RuntimeDiagnostics(capacity = 8)
        val expansion = HookTargetExpansion.expand(
            declarations = listOf(decl("nope_*").sel(minMatches = 0, allowEmpty = true)),
            universe = setOf("OTHER_1"),
            diagnostics = diagnostics,
        )

        assertTrue(expansion.slotsByTarget.isEmpty(), "S4：零命中放行不建槽")
        assertEquals(0, expansion.expandedCount, "S4：不建槽就不计入 expandedCount")
        assertEquals(1, expansion.wildcardDeclarationCount, "放行的 selector 声明仍计入声明数")

        val record = diagnostics.snapshot().single()
        assertEquals(
            HookTargetExpansion.REASON_SELECTOR_EMPTY,
            record.reasonCode,
            "S4：原因码必须是 HOOK_SELECTOR_EMPTY（判读靠它筛）",
        )
        assertEquals(DiagnosticOutcome.SKIPPED, record.outcome, "S4：声明合法但本次跳过，不是 FAILED")
        assertEquals(PKG_A, record.packageId, "诊断归属声明包")
        assertEquals("NOPE_*", record.key, "诊断键 = 归一后的 selector")
        assertTrue(
            record.detail.orEmpty().contains("nope_*") &&
                record.detail.orEmpty().contains("allowEmpty"),
            "S4：诊断细节要写明原声明与放行理由；实际=${record.detail}",
        )
    }

    @Test
    fun `零命中放行且 diagnostics 为 null 时静默合法`() {
        val expansion = HookTargetExpansion.expand(
            declarations = listOf(decl("nope_*").sel(minMatches = 0, allowEmpty = true)),
            universe = setOf("OTHER_1"),
            diagnostics = null,
        )
        assertTrue(expansion.slotsByTarget.isEmpty(), "S4：诊断面缺席不影响放行语义")
        assertEquals(0, expansion.expandedCount, "S4：零槽")
    }

    @Test
    fun `命中数超 maxMatches 即失败 报实际数而不截断`() {
        val error = assertThrows<HookDeclarationException> {
            HookTargetExpansion.expand(
                declarations = listOf(decl("A_*")),
                universe = setOf("A_1", "A_2", "A_3", "A_4", "A_5"),
                maxMatches = 4,
            )
        }
        val message = error.message.orEmpty()
        assertTrue(
            message.contains("5") && message.contains("上限 4"),
            "S6：文案带实际命中共数与上限，禁止静默截断；实际=$message",
        )
    }

    @Test
    fun `同包两条 selector 展开到同一键同一相位即冲突`() {
        val error = assertThrows<HookDeclarationException> {
            HookTargetExpansion.expand(
                declarations = listOf(decl("*_A"), decl("X_*")),
                universe = setOf("X_A", "Y_A"),
            )
        }
        val message = error.message.orEmpty()
        assertTrue(
            message.contains("*_A") && message.contains("X_*") && message.contains("X_A"),
            "S7+S8：必须点名两条原声明与撞车的展开键；实际=$message",
        )
        assertTrue(message.contains("同包"), "S7：跨包同键合法，冲突判据限定同包；实际=$message")
    }

    @Test
    fun `同包的精确键与 selector 撞同一槽同样冲突`() {
        val error = assertThrows<HookDeclarationException> {
            HookTargetExpansion.expand(
                declarations = listOf(decl("X_A"), decl("X_*")),
                universe = setOf("X_A"),
            )
        }
        assertTrue(
            error.message.orEmpty().contains("X_A"),
            "S7：精确键与展开键同属一个 (包, 键, 相位) 空间，二次判幂等；实际=${error.message}",
        )
    }

    @Test
    fun `跨包同键同相位合法`() {
        val expansion = HookTargetExpansion.expand(
            declarations = listOf(
                decl("X_*", packageId = PKG_A),
                decl("*_A", packageId = PKG_B),
            ),
            universe = setOf("X_A"),
        )
        val slots = expansion.slotsByTarget.getValue("X_A")
        assertEquals(2, slots.size, "S7：跨包同键同相位合法，两包各占一槽")
        assertEquals(setOf(PKG_A, PKG_B), slots.map { it.packageId }.toSet(), "槽归属各自包")
        assertEquals(2, expansion.expandedCount, "两包各展开一行")
    }

    @Test
    fun `同包同键不同相位合法`() {
        val expansion = HookTargetExpansion.expand(
            declarations = listOf(
                decl("X_*", phase = HookPhase.PREFIX),
                decl("X_*", phase = HookPhase.POSTFIX),
            ),
            universe = setOf("X_A"),
        )
        assertEquals(
            listOf(HookPhase.PREFIX, HookPhase.POSTFIX),
            expansion.slotsByTarget.getValue("X_A").map { it.phase },
            "S7：槽身份含相位，同一键的两个相位是两行合法槽",
        )
    }

    @Test
    fun `有 selector 而 universe 为 null 即失败`() {
        val error = assertThrows<HookDeclarationException> {
            HookTargetExpansion.expand(
                declarations = listOf(decl("A_*")),
                universe = null,
            )
        }
        assertTrue(
            error.message.orEmpty().contains("未注入"),
            "S9：缺函数键宇宙必须 fail-closed 并点明原因；实际=${error.message}",
        )
    }

    @Test
    fun `有 selector 而 universe 为空集同样失败`() {
        assertThrows<HookDeclarationException> {
            HookTargetExpansion.expand(
                declarations = listOf(decl("A_*")),
                universe = emptySet(),
            )
        }
    }

    @Test
    fun `无 selector 时 universe 为 null 或空集都合法`() {
        val expansion = HookTargetExpansion.expand(
            declarations = listOf(decl("A")),
            universe = emptySet(),
        )
        assertEquals(1, expansion.expandedCount, "S1：精确键不消费 universe，既有行为不变")
    }

    @Test
    fun `连续星号折叠等价于单个星号`() {
        val universe = setOf("AB", "AXB", "AXYB", "AC")
        val doubled = HookTargetExpansion.expand(listOf(decl("A**B")), universe)
        val single = HookTargetExpansion.expand(listOf(decl("A*B")), universe)
        assertEquals(
            single.slotsByTarget.keys.toList(),
            doubled.slotsByTarget.keys.toList(),
            "S1：连续多个星号等价于一个星号（同 universe 同命中集同顺序）",
        )
        assertEquals(
            listOf("AB", "AXB", "AXYB"),
            doubled.slotsByTarget.keys.toList(),
            "星号吃任意长度（含 0）的字符序列",
        )
    }

    @Test
    fun `星号是通配符 键里的星号是字面量 而问号只吃一个 code unit`() {
        val literalStar = HookTargetExpansion.expand(
            declarations = listOf(decl("A*")),
            universe = setOf("A*Z", "AZ"),
        )
        assertEquals(
            listOf("A*Z", "AZ"),
            literalStar.slotsByTarget.keys.toList(),
            "S1：A* 对键 A*Z 命中 —— selector 的星号是通配符，键里的星号只是被吃掉的字面量",
        )

        val oneChar = HookTargetExpansion.expand(
            declarations = listOf(decl("A?C")),
            universe = setOf("ABC", "AXC", "AC", "ABBC", "A\uD83D\uDE00C"),
        )
        assertEquals(
            listOf("ABC", "AXC"),
            oneChar.slotsByTarget.keys.toList(),
            "S1：问号恰好一个 UTF-16 code unit —— 不命中空位 / 两位 / 代理对（emoji 是 2 个 code unit）",
        )
    }

    @Test
    fun `槽表按键字典序 每键按 priority 升序再按声明序`() {
        val expansion = HookTargetExpansion.expand(
            declarations = listOf(
                decl("Z_*", packageId = PKG_A).pri(10),
                decl("Z_*", packageId = PKG_B).pri(1),
                decl("A", packageId = PKG_A),
            ),
            universe = setOf("Z_B", "Z_A"),
        )

        assertEquals(
            listOf("A", "Z_A", "Z_B"),
            expansion.slotsByTarget.keys.toList(),
            "S5：slotsByTarget 的键按自然 String 序（字典序），装配侧直接消费不再重排",
        )
        assertEquals(
            listOf(PKG_B to 1, PKG_A to 0),
            expansion.slotsByTarget.getValue("Z_A").map { it.packageId to it.order },
            "S5：同键内 priority 升序优先，priority 相同的档再按声明序",
        )
        assertEquals(5, expansion.expandedCount, "1 个精确键 + 2 条 selector × 2 命中 = 5 行")
    }

    private companion object {
        const val PKG_A: String = "mod.test.a"
        const val PKG_B: String = "mod.test.b"
    }
}
