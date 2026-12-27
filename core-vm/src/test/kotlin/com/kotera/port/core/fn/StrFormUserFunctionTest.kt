package com.kotera.port.core.fn

import com.kotera.port.core.expr.EvalContext
import com.kotera.port.core.expr.IdentifierResolver
import com.kotera.port.core.expr.OperandType
import com.kotera.port.core.expr.Value
import com.kotera.port.core.expr.VariableReader
import com.kotera.port.core.stmt.BuiltinSymbols
import com.kotera.port.core.vars.VariableStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** BuiltinHost 的最小实现：只提供用户函数目录（生产链路 = ProcessRuntime 的函数表投影）。 */
private class DirectoryHost(
    override val floatUserFunctions: Set<String>? = setOf("POWER_FN"),
) : BuiltinHost {
    override fun clockMillis(): Long = 0L

    override val userFunctions: Map<String, UserFunctionKind> = mapOf(
        "PENIS" to UserFunctionKind.INT_METHOD,
        "V_SEX" to UserFunctionKind.INT_METHOD,
        "NAME_OF" to UserFunctionKind.STRING_METHOD,
        "EVENT_ONLY" to UserFunctionKind.PLAIN,
        "POWER_FN" to UserFunctionKind.INT_METHOD,
    )
}

/** 用户 `#FUNCTION` 与内建 `POWER` 同名遮蔽用的宿主。 */
private class ShadowPoweHost : BuiltinHost {
    override fun clockMillis(): Long = 0L

    override val userFunctions: Map<String, UserFunctionKind> = mapOf(
        "POWER" to UserFunctionKind.INT_METHOD,
    )
}

private class BareBase : EvalContext {
    override lateinit var variables: VariableReader
    override fun callFunction(name: String, args: List<Value?>): Value = throw IllegalStateException(name)
    override fun printSystemLine(message: String) {}
}

/**
 * STRFORM 运行期 resolver 的用户函数可见性（2026-12-14 真机回归）。
 *
 * 证据链：eratohoЯeverse R9A 的 `CSV/Str.csv:1303` 是
 * `1A___让\@ PENIS(MASTER) ? 阴茎 # 阴蒂 \@感受到快感___快Ｃ超过1000`；`@PENIS` 在该语料里
 * 是用户 `#FUNCTION`（`FUNCTION/GETTER/COMMON_GETTER_CHARA.ERB:99`）。`STRFORM()` 走
 * [storeResolver]，此前只认内建 + 宿主表达式函数，用户 `#FUNCTION/#FUNCTIONS` 被解析成
 * “未定义函数” ⇒ 被 [storeResolver] 的调用方包成「STRFORM函数: 字符串…展开时发生错误」。
 * 原版 STRFORM 的 FunctionIdentifier 表同时含内建与用户函数
 * （FunctionMethodCreator.cs:5914-5967 → IdentifierDictionary.GetFunctionMethod:538-586）。
 */
class StrFormUserFunctionTest {

    private fun ctx(host: BuiltinHost = DirectoryHost()): BuiltinEvalContext {
        val store = VariableStore()
        val base = BareBase().also { it.variables = store }
        return BuiltinEvalContext(base, store, host)
    }

    private fun resolver(host: BuiltinHost = DirectoryHost()): IdentifierResolver =
        storeResolver(ctx(host))

    private fun sv(v: Value): String = (v as Value.StrV).v

    @Test
    fun `用户式中函数在 STRFORM 路径可见`() {
        val r = resolver()
        assertEquals(OperandType.INT, r.resolveFunction("PENIS"))
        // 目录键统一大写：小写调用同样命中（ExpressionParser.cs 侧大小写不敏感）
        assertEquals(OperandType.INT, r.resolveFunction("penis"))
        assertEquals(OperandType.INT, r.resolveFunction("V_SEX"))
        assertEquals(OperandType.STR, r.resolveFunction("NAME_OF"))
    }

    @Test
    fun `普通 CALL 标签不进式中函数面`() {
        assertNull(resolver().resolveFunction("EVENT_ONLY"))
    }

    @Test
    fun `内建函数口径不变`() {
        assertEquals(OperandType.INT, resolver().resolveFunction("ABS"))
        assertNull(resolver().resolveFunction("NO_SUCH_FN"))
    }

    // ------------------------------------------------------------------
    // #FUNCTIONF（4.981 浮点方法）：式中解析按声明面返回 FLOAT
    // ------------------------------------------------------------------

    @Test
    fun `FUNCTIONF 在式中解析成浮点`() {
        val r = resolver()
        assertEquals(OperandType.FLOAT, r.resolveFunction("POWER_FN"))
        // 大小写不敏感
        assertEquals(OperandType.FLOAT, r.resolveFunction("power_fn"))
        // 宿主未投影浮点集合时退回 INT（旧宿主/单测装置的行为不变）
        assertEquals(OperandType.INT, resolver(DirectoryHost(floatUserFunctions = null)).resolveFunction("POWER_FN"))
        // 浮点方法不参与实参晋升（fork 只给内建设 CanReturnFloat）
        assertFalse(r.canReturnFloat("POWER_FN"))
    }

    @Test
    fun `用户函数遮蔽内建时不参与浮点晋升`() {
        assertTrue(BuiltinSymbols.canReturnFloat("POWER"), "前提：内建 POWER 本身可返回浮点")
        val r = resolver(ShadowPoweHost())
        // 用户 #FUNCTION 同名遮蔽内建 ⇒ 按声明面 INT，不再走浮点通道
        assertEquals(OperandType.INT, r.resolveFunction("POWER"))
        assertFalse(r.canReturnFloat("POWER"))
        // 未被遮蔽的内建照旧
        assertTrue(BuiltinSymbols.canReturnFloat("POWER"))
    }

    // ------------------------------------------------------------------
    // STRFORM 解析缓存：结构复用、求值不缓存
    // ------------------------------------------------------------------

    @Test
    fun `同一形式串复用解析结果 求值仍读当前值`() {
        val c = ctx()
        var n = 1L
        hostExpressionFunctions(c.store.aux).register("TR_N", OperandType.INT, 0, 0) { Value.IntV(n) }
        val text = "{TR_N()}"
        // 解析发生在注册之后：宿主表达式函数已在表里，形式串可解析
        assertSame(formStringFor(c, text), formStringFor(c, text), "同 (作用域, 原文) 应命中缓存")
        assertEquals("1", sv(c.callFunction("STRFORM", listOf(Value.StrV(text)))))
        // AST 被复用，但 getStrValue 每次都按当前上下文求值 ⇒ 读到新值（不求值缓存）
        n = 2L
        assertEquals("2", sv(c.callFunction("STRFORM", listOf(Value.StrV(text)))))
    }

    @Test
    fun `超长形式串不进缓存`() {
        val c = ctx()
        val long = "x".repeat(2100) + "{1+1}"
        assertTrue(long.length > 2048)
        assertNotSame(formStringFor(c, long), formStringFor(c, long), "超长串应按一次性解析处理")
        // 短串照常命中
        assertSame(formStringFor(c, "a{1+1}b"), formStringFor(c, "a{1+1}b"))
    }

    @Test
    fun `缓存键带作用域时不同上下文不串解析结果`() {
        // 两个独立会话（各自 aux）互不影响；同会话内同一作用域复用。
        val a = ctx()
        val b = ctx()
        assertNotSame(formStringFor(a, "{1+1}"), formStringFor(b, "{1+1}"))
        assertSame(formStringFor(a, "{1+1}"), formStringFor(a, "{1+1}"))
    }
}