package com.kotera.port.core.fn

import com.kotera.port.core.code.FunctionInfo
import com.kotera.port.core.err.CodeEE
import com.kotera.port.core.expr.EvalContext
import com.kotera.port.core.expr.Value
import com.kotera.port.core.expr.VariableReader
import com.kotera.port.core.vars.CharacterTemplate
import com.kotera.port.core.vars.VariableCode
import com.kotera.port.core.vars.VariableStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Kotlin 内核审计修复的定向回归（2026-12-25）：
 * - REPLACE 替换语言：命名组未命中 / 不存在、`$+` 最大编号组、前导零组号、超 Int32 组号；
 * - 正则缓存复用同一 Regex 实例；
 * - REGEXPMATCH 计数与 RESULT/RESULTS 写出；
 * - FunctionInfo 大表标签 O(1) 索引与小表线性同口径；
 * - PICKUPCHARA 去重/交换回写/指针重绑；
 * - isSystemVarCode 按 VarDef.code 判定。
 */
class KernelAuditFixTest {
    private class BaseCtx : EvalContext {
        override lateinit var variables: VariableReader
        override fun callFunction(name: String, args: List<Value?>): Value =
            throw CodeEE("KernelAuditFixTest 不应调用用户函数：$name")
        override fun printSystemLine(message: String) = Unit
    }

    private fun newCtx(): Pair<BuiltinEvalContext, VariableStore> {
        val store = VariableStore()
        val base = BaseCtx()
        base.variables = store
        return BuiltinEvalContext(base, store) to store
    }

    private fun replace(
        ctx: BuiltinEvalContext,
        s: String,
        from: String,
        to: String,
        mode: Int? = null,
    ): String {
        val args = if (mode == null) {
            listOf<Value?>(Value.StrV(s), Value.StrV(from), Value.StrV(to))
        } else {
            listOf<Value?>(Value.StrV(s), Value.StrV(from), Value.StrV(to), Value.IntV(mode.toLong()))
        }
        return (ctx.callFunction("REPLACE", args) as Value.StrV).v
    }

    @Test
    fun dotNetRegexIsCached() {
        val a = dotNetRegex("a+b")
        val b = dotNetRegex("a+b")
        assertSame(a, b)
    }

    @Test
    fun replacementDollarAmpAndAnchors() {
        val (ctx, _) = newCtx()
        assertEquals("[ab] c", replace(ctx, "ab c", "ab", "[$&]"))
        assertEquals("x\$y", replace(ctx, "x y", " ", "$$"))
        assertEquals("pre[ab]post", replace(ctx, "ab", "ab", "pre[$&]post"))
        // $` = 左侧原文 "X"，$' = 右侧原文 "Y"，再叠加匹配外的原文复制 ⇒ "X"+"XY"+"Y"
        assertEquals("XXYY", replace(ctx, "XabY", "ab", "$`$'"))
        assertEquals("ab", replace(ctx, "ab", "ab", "${'$'}_"))
        assertEquals("ab", replace(ctx, "ab", "ab", "${'$'}{0}"))
    }

    @Test
    fun replacementPlusUsesHighestNumberedGroup() {
        val (ctx, _) = newCtx()
        // (a)(b)? 匹配 "a" 时组 2 未参与 → 空串（不是整个匹配，也不是组 1）
        assertEquals("[]", replace(ctx, "a", "(a)(b)?", "[$+]"))
        // 组 2 参与 → 取组 2
        assertEquals("[b]", replace(ctx, "ab", "(a)(b)?", "[$+]"))
        // 无捕获组 → 整个匹配
        assertEquals("[b]", replace(ctx, "b", "b", "[$+]"))
        // 命名组编号在未命名组之后：group 1 = (b)，group 2 = (?<x>a)；"b" 上组 2 未命中 ⇒ 空串
        assertEquals("[]", replace(ctx, "b", "(?<x>a)?(b)", "[$+]"))
    }

    @Test
    fun replacementNamedGroupMatchedAndUnmatchedAndMissing() {
        val (ctx, _) = newCtx()
        val pat = "(?<x>a)?(b)"
        // 组存在但未命中 ⇒ 空串
        assertEquals("", replace(ctx, "b", pat, "${'$'}{x}"))
        // 组不存在 ⇒ 原样字面量
        assertEquals("${'$'}{missing}", replace(ctx, "b", pat, "${'$'}{missing}"))
        // 组命中：.NET 组 2 = 命名组 x（"a"），组 1 = (b)（"b"）
        assertEquals("a-b", replace(ctx, "ab", pat, "${'$'}{x}-$1"))
        // ${+0} 非纯数字 ⇒ 字面量（旧实现按 toIntOrNull 误取组 0）
        assertEquals("${'$'}{+0}", replace(ctx, "b", pat, "${'$'}{+0}"))
        // 空名 / 未闭合 ⇒ 字面量
        assertEquals("${'$'}{}", replace(ctx, "b", pat, "${'$'}{}"))
        assertEquals("${'$'}{x", replace(ctx, "b", pat, "${'$'}{x"))
    }

    @Test
    fun replacementGroupNumbersLeadingZerosAndOutOfRange() {
        val (ctx, _) = newCtx()
        val pat = "(?<x>a)?(b)"
        assertEquals("b", replace(ctx, "b", pat, "${'$'}{01}"))
        assertEquals("b", replace(ctx, "b", pat, "$01"))
        // 组号整段解析、不逐位回退
        assertEquals("$10", replace(ctx, "b", pat, "$10"))
        assertEquals("bx", replace(ctx, "b", pat, "$1x"))
        assertEquals("$3", replace(ctx, "b", pat, "$3"))
        assertEquals("${'$'}{3}", replace(ctx, "b", pat, "${'$'}{3}"))
        // 尾部孤立 $ / 其他字符原样
        assertEquals("tail$", replace(ctx, "b", "b", "tail$"))
        assertEquals("\$z", replace(ctx, "b", "b", "\$z"))
    }

    @Test
    fun replacementGroupNumberOverflowFailsEvenWithoutMatch() {
        val (ctx, _) = newCtx()
        assertFailsWith<CodeEE> {
            replace(ctx, "abc", "zzz", "${'$'}{999999999999}")
        }
        assertFailsWith<CodeEE> {
            replace(ctx, "abc", "zzz", "$999999999999")
        }
    }

    @Test
    fun dotNetGroupNumberingMapsUnnamedBeforeNamed() {
        val (ctx, store) = newCtx()
        // .NET：1 = (y)（未命名先编号），2 = (?<b>x)（命名其后）；Java 里 1=b、2=(y)
        val pat = "(?<b>x)(y)"
        assertEquals("y", replace(ctx, "xy", pat, "$1"))
        assertEquals("x", replace(ctx, "xy", pat, "$2"))
        assertEquals("x", replace(ctx, "xy", pat, "${'$'}{b}"))
        assertEquals("x", replace(ctx, "xy", pat, "$+"))
        // REGEXPMATCH 写组序同样按 .NET 编号：组 0、组 1=(y)、组 2=b
        val count = (ctx.callFunction(
            "REGEXPMATCH",
            listOf<Value?>(Value.StrV("xy"), Value.StrV(pat), Value.IntV(1)),
        ) as Value.IntV).v
        assertEquals(1L, count)
        assertEquals(3L, store.readInt("RESULT", longArrayOf(1)))
        assertEquals("xy", store.readStr("RESULTS", longArrayOf(0)))
        assertEquals("y", store.readStr("RESULTS", longArrayOf(1)))
        assertEquals("x", store.readStr("RESULTS", longArrayOf(2)))
    }

    @Test
    fun replaceLiteralModeVersusRegexMode() {
        val (ctx, _) = newCtx()
        assertEquals("a-b", replace(ctx, "a.b", ".", "-", mode = 2))
        assertEquals("---", replace(ctx, "a.b", ".", "-"))
    }

    @Test
    fun regexpMatchCountsAndWritesResultArrays() {
        val (ctx, store) = newCtx()
        val count = (ctx.callFunction(
            "REGEXPMATCH",
            listOf<Value?>(Value.StrV("ab ab"), Value.StrV("a(b)")),
        ) as Value.IntV).v
        assertEquals(2L, count)

        val countWithOut = (ctx.callFunction(
            "REGEXPMATCH",
            listOf<Value?>(Value.StrV("ab ab"), Value.StrV("a(b)"), Value.IntV(1)),
        ) as Value.IntV).v
        assertEquals(2L, countWithOut)
        assertEquals(2L, store.readInt("RESULT", longArrayOf(1)))
        assertEquals("ab", store.readStr("RESULTS", longArrayOf(0)))
        assertEquals("b", store.readStr("RESULTS", longArrayOf(1)))
        assertEquals("ab", store.readStr("RESULTS", longArrayOf(2)))
        assertEquals("b", store.readStr("RESULTS", longArrayOf(3)))
    }

    @Test
    fun functionInfoLabelIndexMatchesLinearSemantics() {
        // 小表（< 8）走线性
        val small = FunctionInfo("S", 0, 0, 0)
        small.addLabel("A", 5)
        assertEquals(0, small.labelIndex("A"))
        assertEquals(-1, small.labelIndex("B"))
        assertEquals(0, small.putLabel("A", 9))
        assertEquals(9, small.labelPcs[0])

        // 大表（>= 8）建索引：重复名只记首个下标
        val big = FunctionInfo("F", 0, 0, 0)
        for (i in 0 until 20) big.addLabel("L$i", i)
        big.addLabel("L0", 99)
        assertEquals(0, big.labelIndex("L0"))
        assertEquals(19, big.labelIndex("L19"))
        assertEquals(-1, big.labelIndex("NOPE"))
        // 建索引后追加新标签 / 同名只改 pc（上面 addLabel 追加了重复 L0，表长 21）
        assertEquals(21, big.putLabel("NEW", 7))
        assertEquals(21, big.labelIndex("NEW"))
        assertEquals(0, big.putLabel("L0", 123))
        assertEquals(123, big.labelPcs[0])
    }

    @Test
    fun pickupCharactersDedupSwapAndPointerRebind() {
        val store = VariableStore()
        repeat(5) { i ->
            store.addCharacter(
                CharacterTemplate(
                    no = (i + 1).toLong(),
                    name = "C$i",
                    callname = "C$i",
                    maxbase = mapOf(0 to 10L),
                ),
            )
        }
        assertEquals(5, store.characters.count)
        store.writeInt("TARGET", longArrayOf(0), 3L)
        store.pickUpCharacters(longArrayOf(3, 1, 3, -1))
        assertEquals(2, store.characters.count)
        assertEquals(0L, store.readInt("TARGET", longArrayOf(0)))
    }

    @Test
    fun pickupCharactersDuplicateRewriteKeepsFirstIndexSemantics() {
        val store = VariableStore()
        repeat(3) { i ->
            store.addCharacter(
                CharacterTemplate(
                    no = (i + 1).toLong(),
                    name = "D$i",
                    callname = "D$i",
                    maxbase = mapOf(0 to 10L),
                ),
            )
        }
        // picked 初始 = [1, 0, 2]：j=0 交换(1,0) 后回写 picked[1] = 1，后续 j=1 的 picked[1] == 1 跳过
        store.pickUpCharacters(longArrayOf(1, 0, 2))
        assertEquals(3, store.characters.count)
    }

    @Test
    fun systemVarCodeChecksResolvedDefinition() {
        val store = VariableStore()
        assertTrue(store.isSystemVarCode("TARGET", VariableCode.TARGET))
        assertTrue(store.isSystemVarCode("ASSI", VariableCode.ASSI))
        assertTrue(store.isSystemVarCode("MASTER", VariableCode.MASTER))
        assertFalse(store.isSystemVarCode("TARGET", VariableCode.MASTER))
        assertFalse(store.isSystemVarCode("NO_SUCH_VAR_XYZ", VariableCode.TARGET))
    }
}
