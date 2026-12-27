package com.kotera.port.core.mod

import org.junit.jupiter.api.Assertions.assertTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.function.Executable
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * HookTargetSelector 契约闸（HOOKGLOB1 波次，契约第 1 节 S1 与判据 1-8）。
 *
 * 钉住：K1/K12 边界（本波存在理由）、问号 = 恰好一个 UTF-16 code unit、连续星号等价、
 * 精确键大小写归一、非通配字符按字面量（不误用正则）、10k 字符不爆栈不超时、字面前缀、
 * 零命中候选的排序与 canonical 投影。
 */
@Timeout(10)
class HookTargetSelectorTest {

    @Test
    fun `归一去空白并做大写`() {
        assertEquals("M_KOJO_K1_*", HookTargetSelector.canonical("  m_kojo_k1_*  "))
        assertEquals("FOO", HookTargetSelector.canonical("Foo"))
        // Locale.ROOT 而非默认 Locale：土耳其语环境下 i 的大写是 İ，这里必须稳定给 I。
        assertEquals("I", HookTargetSelector.canonical("i"))
    }

    @Test
    fun `通配判定只看星号与问号`() {
        assertTrue(HookTargetSelector.hasWildcard("A*B"))
        assertTrue(HookTargetSelector.hasWildcard("A?B"))
        assertFalse(HookTargetSelector.hasWildcard("A_B"))
        assertFalse(HookTargetSelector.hasWildcard(""))
    }

    @Test
    fun `K1通配命中K1不跨到K12`() {
        assertTrue(HookTargetSelector.matches("M_KOJO_K1_*", "M_KOJO_K1_XXX"))
        assertFalse(HookTargetSelector.matches("M_KOJO_K1_*", "M_KOJO_K12_XXX"))
        // 星号含 0 长度：目标键恰好等于字面前缀也命中。
        assertTrue(HookTargetSelector.matches("M_KOJO_K1_*", "M_KOJO_K1_"))
    }

    @Test
    fun `问号恰好一个code unit`() {
        assertTrue(HookTargetSelector.matches("A?C", "ABC"))
        assertFalse(HookTargetSelector.matches("A?C", "AC"))
        assertFalse(HookTargetSelector.matches("A?C", "ABBC"))
    }

    @Test
    fun `问号在短键上的单字符边界`() {
        // '?' 恰好消费一个 code unit：不能像星号那样吃 0 个或多个。
        assertTrue(HookTargetSelector.matches("?", "A"))
        assertFalse(HookTargetSelector.matches("?", "AB"))
        assertTrue(HookTargetSelector.matches("A?B", "AXB"))
        assertFalse(HookTargetSelector.matches("A?B", "AB"))
        assertFalse(HookTargetSelector.matches("A?B", "AXXB"))
    }

    @Test
    fun `键里的字面星号不被通配逻辑误吃`() {
        // 星号在 selector 里是通配、在 key 里是字面量；相等分支不得抢在星号分支之前。
        assertTrue(HookTargetSelector.matches("A*", "A*Z"))
        assertTrue(HookTargetSelector.matches("A*", "A*"))
        assertTrue(HookTargetSelector.matches("*Z", "A*Z"))
        assertFalse(HookTargetSelector.matches("A*B", "A*C"))
    }

    @Test
    fun `问号按UTF16代理对要两个`() {
        val emoji = "\uD83D\uDE00"
        assertEquals(2, emoji.length)
        assertTrue(HookTargetSelector.matches("A??C", "A" + emoji + "C"))
        assertFalse(HookTargetSelector.matches("A?C", "A" + emoji + "C"))
    }

    @Test
    fun `连续星号等价于单个星号`() {
        val keys = listOf("AB", "AXB", "AXYB", "", "A", "BAB")
        for (key in keys) {
            assertEquals(
                HookTargetSelector.matches("A*B", key),
                HookTargetSelector.matches("A**B", key),
                "A*B 与 A**B 在键 " + key + " 上必须一致",
            )
            assertEquals(
                HookTargetSelector.matches("A*B", key),
                HookTargetSelector.matches("A***B", key),
                "A*B 与 A***B 在键 " + key + " 上必须一致",
            )
        }
    }

    @Test
    fun `单个星号命中空串与任意串`() {
        assertTrue(HookTargetSelector.matches("*", ""))
        assertTrue(HookTargetSelector.matches("*", "ANY"))
        assertTrue(HookTargetSelector.matches("**", ""))
        assertFalse(HookTargetSelector.matches("A*", ""))
    }

    @Test
    fun `星号包裹的归一大写匹配`() {
        assertTrue(HookTargetSelector.matches("*ABC*", "abc"))
        assertTrue(HookTargetSelector.matches("*abc*", "XXABCYY"))
        assertFalse(HookTargetSelector.matches("*ABC*", "AB"))
        assertTrue(HookTargetSelector.matches("M_KOJO_?1_*", "m_kojo_k1_x"))
        assertFalse(HookTargetSelector.matches("M_KOJO_?1_*", "m_kojo_kk1_x"))
    }

    @Test
    fun `无通配走相等比较且大小写归一`() {
        assertTrue(HookTargetSelector.matches("foo", "FOO"))
        assertTrue(HookTargetSelector.matches("  Foo  ", " fOO "))
        assertFalse(HookTargetSelector.matches("foo", "FOOBAR"))
        assertFalse(HookTargetSelector.matches("COM300", "COM3000"))
    }

    @Test
    fun `校验拒绝空与全空白`() {
        assertThrows<IllegalArgumentException> { HookTargetSelector.validate("") }
        assertThrows<IllegalArgumentException> { HookTargetSelector.validate("   ") }
        assertThrows<IllegalArgumentException> { HookTargetSelector.validate("\t\n") }
    }

    @Test
    fun `校验不拒绝非通配的特殊字符`() {
        val selectors = listOf(
            "[", "]", "\\", "+", "^", "$", "|", "(", ")", "{", "}", ".", "*", "?",
            "A[B]*", "a+b?", "A\\B",
        )
        for (selector in selectors) {
            HookTargetSelector.validate(selector)
        }
    }

    @Test
    fun `正则元字符按字面量匹配`() {
        // 若内部误用 Regex：'[' 会抛 PatternSyntaxException，'.' 会当任意字符，'+' 会当前一项重复。
        assertTrue(HookTargetSelector.matches("A[B]", "A[B]"))
        assertFalse(HookTargetSelector.matches("A[B]", "AB"))
        assertTrue(HookTargetSelector.matches("A.B", "A.B"))
        assertFalse(HookTargetSelector.matches("A.B", "AXB"))
        assertTrue(HookTargetSelector.matches("A+B", "A+B"))
        assertFalse(HookTargetSelector.matches("A+B", "AAB"))
        assertTrue(HookTargetSelector.matches("A\\B", "A\\B"))
        assertFalse(HookTargetSelector.matches("A\\B", "AB"))
    }

    @Test
    fun `一万字符键不爆栈不超时`() {
        val key = "A".repeat(10_000)
        assertTimeout(
            Duration.ofSeconds(5),
            Executable {
                assertFalse(HookTargetSelector.matches("*A*A*A*A*A*A*B", key))
                assertTrue(HookTargetSelector.matches("*A*A*A*A*A*A*A", key))
            },
        )
        val longSelector = "A".repeat(10_000) + "*"
        assertTimeout(
            Duration.ofSeconds(5),
            Executable {
                assertTrue(HookTargetSelector.matches(longSelector, key))
                assertFalse(HookTargetSelector.matches(longSelector, "B" + key))
            },
        )
    }

    @Test
    fun `字面前缀取到首个通配符之前`() {
        assertEquals("M_KOJO_K1_", HookTargetSelector.literalPrefix("M_KOJO_K1_*"))
        assertEquals("M_KOJO_K1_", HookTargetSelector.literalPrefix("m_kojo_k1_??"))
        assertEquals("", HookTargetSelector.literalPrefix("*X"))
        assertEquals("", HookTargetSelector.literalPrefix("?"))
        assertEquals("ABC", HookTargetSelector.literalPrefix("ABC"))
        assertEquals("ABC", HookTargetSelector.literalPrefix("  abc  "))
    }

    @Test
    fun `零命中候选按公共前缀长度降序`() {
        val universe = listOf("M_KOJO_K1_A", "M_KOJO_K12_B", "OTHER")
        val got = HookTargetSelector.suggest("M_KOJO_K1_*", universe)
        assertEquals("M_KOJO_K1_A", got.first())
        assertEquals(listOf("M_KOJO_K1_A", "M_KOJO_K12_B", "OTHER"), got)
    }

    @Test
    fun `候选返回canonical键并去重`() {
        val universe = listOf("m_kojo_k1_a", "M_KOJO_K1_A", "m_kojo_k12_b")
        assertEquals(
            listOf("M_KOJO_K1_A", "M_KOJO_K12_B"),
            HookTargetSelector.suggest("m_kojo_k1_*", universe),
        )
    }

    @Test
    fun `候选空前缀退化为字典序`() {
        assertEquals(
            listOf("A", "B"),
            HookTargetSelector.suggest("*", listOf("B", "C", "A", "D"), limit = 2),
        )
    }

    @Test
    fun `候选limit非正返回空表`() {
        assertTrue(HookTargetSelector.suggest("M_KOJO_K1_*", listOf("M_KOJO_K1_A"), limit = 0).isEmpty())
        assertEquals(1, HookTargetSelector.suggest("M_KOJO_K1_*", listOf("M_KOJO_K1_A"), limit = 1).size)
    }
}
