package com.kotera.port.core.mod

import com.kotera.port.core.patch.HookDeclaration
import com.kotera.port.core.patch.HookPhase as CoreHookPhase
import com.kotera.port.modapi.FunctionKey
import com.kotera.port.modapi.HookDecl
import com.kotera.port.modapi.HookOptions
import com.kotera.port.modapi.HookPhase
import com.kotera.port.modapi.ModManifest
import com.kotera.port.modapi.modDeclarations
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * HOOKGLOB1 §1：hook 目标键 selector 面的**声明模型**落点闸。
 *
 * 本用例只钉声明侧的三个不变量，展开/建槽/失败上屏在 L3/L5 的装配期实现里：
 *
 * 1. 缺省 = 精确键语义：`minMatches = 1` + `allowEmpty = false`，与引入字段前逐位一致；
 * 2. S3 组合校验：负下限、`minMatches = 0` 缺 `allowEmpty`、`allowEmpty` 与正下限共存三者都在
 *    构造期抛 IAE（装载/编译相位拦住，不进装配期）；
 * 3. 透传链：作者面 `HookDecl` / DSL `HookOptions` 的两个字段必须原样送到 core 的
 *    `HookDeclaration` —— 少一环就是「作者声明了、引擎看不到」的静默降级。
 *
 * 反向证明：把 [ModDeclarationAdapter.toHookDeclaration] 的两行透传删掉，`适配器透传` 与
 * `DSL 经适配器透传` 两条会红（字段回落到缺省 1 / false）；把两个 data class 的 `init` 校验删掉，
 * 四条非法组合用例会红。
 */
class HookSelectorDeclarationFieldsTest {

    @Test
    fun `HookDecl 缺省命中下限与 allowEmpty 保持精确键语义`() {
        val decl = HookDecl(targetKey = "COM300", phase = HookPhase.PREFIX)
        assertEquals(1, decl.minMatches, "缺省命中下限必须是 1（S3）：精确键命中恒 1")
        assertFalse(decl.allowEmpty, "缺省不得放行零命中")
        assertEquals("COM300", decl.targetKey, "缺省字段不得改动既有 key 语义")
    }

    @Test
    fun `HookDeclaration 缺省命中下限与 allowEmpty 保持精确键语义`() {
        val decl = HookDeclaration(targetKey = "COM300", phase = CoreHookPhase.PREFIX)
        assertEquals(1, decl.minMatches)
        assertFalse(decl.allowEmpty)
        assertEquals("COM300", decl.normalizedTargetKey())
    }

    @Test
    fun `HookDecl 三组非法组合构造期抛 IAE`() {
        val negative = assertThrows<IllegalArgumentException> {
            HookDecl(targetKey = "COM300", phase = HookPhase.PREFIX, minMatches = -1)
        }
        assertTrue(negative.message!!.contains("minMatches"), negative.message)

        val zeroWithoutAllowEmpty = assertThrows<IllegalArgumentException> {
            HookDecl(targetKey = "COM300", phase = HookPhase.PREFIX, minMatches = 0)
        }
        assertTrue(
            zeroWithoutAllowEmpty.message!!.contains("allowEmpty"),
            zeroWithoutAllowEmpty.message,
        )

        assertThrows<IllegalArgumentException> {
            HookDecl(targetKey = "COM300", phase = HookPhase.PREFIX, minMatches = 2, allowEmpty = true)
        }
    }

    @Test
    fun `HookDeclaration 三组非法组合构造期抛 IAE`() {
        assertThrows<IllegalArgumentException> {
            HookDeclaration(
                targetKey = "COM300",
                phase = CoreHookPhase.PREFIX,
                minMatches = -1,
            )
        }
        val zeroWithoutAllowEmpty = assertThrows<IllegalArgumentException> {
            HookDeclaration(
                targetKey = "COM300",
                phase = CoreHookPhase.PREFIX,
                minMatches = 0,
            )
        }
        assertTrue(
            zeroWithoutAllowEmpty.message!!.contains("allowEmpty"),
            zeroWithoutAllowEmpty.message,
        )
        assertThrows<IllegalArgumentException> {
            HookDeclaration(
                targetKey = "COM300",
                phase = CoreHookPhase.PREFIX,
                minMatches = 2,
                allowEmpty = true,
            )
        }
    }

    @Test
    fun `minMatches 0 配 allowEmpty 合法且 selector 键仍按大写归一定型`() {
        val author = HookDecl(
            targetKey = " m_kojo_message_com_* ",
            phase = HookPhase.PREFIX,
            minMatches = 0,
            allowEmpty = true,
        )
        assertEquals(0, author.minMatches)
        assertTrue(author.allowEmpty)

        val core = HookDeclaration(
            targetKey = " m_kojo_message_com_* ",
            phase = CoreHookPhase.PREFIX,
            minMatches = 0,
            allowEmpty = true,
        )
        assertEquals(0, core.minMatches)
        assertTrue(core.allowEmpty)
        assertEquals(
            "M_KOJO_MESSAGE_COM_*",
            core.normalizedTargetKey(),
            "selector 不跳过 trim + 大写归一（通配符本身不进归一语义）",
        )
    }

    @Test
    fun `适配器透传 minMatches 与 allowEmpty`() {
        val descriptor = ModDeclarationAdapter.toDescriptor(
            ModManifest(
                packageId = "modA",
                hooks = listOf(
                    HookDecl(
                        targetKey = "M_KOJO_MESSAGE_COM_*",
                        phase = HookPhase.PREFIX,
                        minMatches = 0,
                        allowEmpty = true,
                    ),
                ),
            ),
        )
        val core = descriptor.hookDeclarations.single()
        assertEquals("M_KOJO_MESSAGE_COM_*", core.targetKey)
        assertEquals(0, core.minMatches, "适配器必须透传 minMatches（删掉透传此处回落到 1）")
        assertTrue(core.allowEmpty, "适配器必须透传 allowEmpty（删掉透传此处回落到 false）")
    }

    @Test
    fun `DSL HookOptions 经适配器透传到 core 声明`() {
        val manifest = modDeclarations("modA") {
            hook(
                target = FunctionKey("M_KOJO_MESSAGE_COM_*"),
                phase = HookPhase.PREFIX,
                options = HookOptions(minMatches = 0, allowEmpty = true),
            )
        }
        val author = manifest.hooks.single()
        assertEquals(0, author.minMatches, "DSL 必须透传 HookOptions.minMatches")
        assertTrue(author.allowEmpty, "DSL 必须透传 HookOptions.allowEmpty")

        val core = ModDeclarationAdapter.toDescriptor(manifest).hookDeclarations.single()
        assertEquals(0, core.minMatches)
        assertTrue(core.allowEmpty)
    }
}
