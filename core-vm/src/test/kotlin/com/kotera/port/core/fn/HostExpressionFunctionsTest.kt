package com.kotera.port.core.fn

import com.kotera.port.core.err.CodeEE
import com.kotera.port.core.expr.EvalContext
import com.kotera.port.core.expr.OperandType
import com.kotera.port.core.expr.Value
import com.kotera.port.core.expr.VariableReader
import com.kotera.port.core.vars.VariableStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 宿主表达式函数通道（lane-07b）的定向测试。
 *
 * 钉的语义：
 * 1. 注册 → 派发 → 返回值（INT/STR/FLOAT），实参数与 arity 文案同内建（复用 [BuiltinMethod]）；
 * 2. 未注册 / 空表 → **原「未定义的函数」错误类型与文案逐字不变**（反向测试）；
 * 3. 重复注册 / 撞内建名 / 引用形参（evalRef）→ fail-closed；
 * 4. 撤销 / 清理 / 重载 + 派发记忆（dispatchMemo）按 generation 失效；
 * 5. 优先级：用户 #FUNCTION > 内建 > 宿主 > Undefined；
 * 6. 解析期 resolveFunctionType 与 STRFORM 运行时表单解析都能看到宿主函数；
 * 7. 空表零成本：派发不创建宿主槽（hostExpressionFunctionsOrNull 保持 null）。
 */
class HostExpressionFunctionsTest {

    private class BaseCtx : EvalContext {
        override lateinit var variables: VariableReader
        override fun callFunction(name: String, args: List<Value?>): Value =
            throw CodeEE("HostExpressionFunctionsTest 不应被直接调用：$name")
        override fun printSystemLine(message: String) = Unit
    }

    private fun ctx(
        store: VariableStore = VariableStore(),
        userFns: Map<String, (List<Value?>) -> Value> = emptyMap(),
        userTypes: Map<String, OperandType> = emptyMap(),
    ): BuiltinEvalContext {
        val base = BaseCtx()
        base.variables = store
        return BuiltinEvalContext(base, store, userFunctions = userFns, userFunctionTypes = userTypes)
    }

    private fun reg(c: BuiltinEvalContext): HostExpressionFunctionRegistry =
        hostExpressionFunctions(c.store.aux)

    private fun iv(v: Value): Long = (v as Value.IntV).v

    /** 取第 i 个实参的 INT 值；空位/类型错会自然抛（测试只喂确定实参）。 */
    private fun longArg(args: List<Value?>, i: Int): Long = (args[i] as Value.IntV).v

    private fun sv(v: Value): String = (v as Value.StrV).v

    // ------------------------------------------------------------------
    // 1. 注册 → 调用 → 返回值
    // ------------------------------------------------------------------

    @Test
    fun `注册后调用返回 INT STR FLOAT`() {
        val c = ctx()
        reg(c).register("TR_INT", OperandType.INT, 0, 0) { Value.IntV(42) }
        reg(c).register("TR_STR", OperandType.STR, 0, 0) { Value.StrV("ok") }
        reg(c).register("TR_FLOAT", OperandType.FLOAT, 0, 0) { Value.FloatV(1.5) }

        assertEquals(42L, iv(c.callFunction("TR_INT", emptyList())))
        assertEquals("ok", sv(c.callFunction("TR_STR", emptyList())))
        assertEquals(1.5, (c.callFunction("TR_FLOAT", emptyList()) as Value.FloatV).v)
        // 名字大小写不敏感（与内建注册表同口径）
        assertEquals(42L, iv(c.callFunction("tr_int", emptyList())))
    }

    @Test
    fun `实参传入且 arity 文案与内建逐字相同`() {
        val c = ctx()
        reg(c).register("TR_ADD", OperandType.INT, 2, 2) { a ->
            Value.IntV(longArg(a, 0) + longArg(a, 1))
        }
        assertEquals(7L, iv(c.callFunction("TR_ADD", listOf(Value.IntV(3), Value.IntV(4)))))

        // 同一 arity 描述符直接调 checkArity 的文案 = 宿主派发路径的文案（只换函数名）
        val expected = assertFailsWith<CodeEE> {
            BuiltinMethod("SAME", OperandType.INT, 2, 2) { _, _ -> Value.IntV(0) }.checkArity(1)
        }.message.orEmpty()
        val actual = assertFailsWith<CodeEE> {
            c.callFunction("TR_ADD", listOf(Value.IntV(1)))
        }.message.orEmpty()
        assertEquals(expected.replace("SAME", "TR_ADD"), actual)
    }

    // ------------------------------------------------------------------
    // 2. 未注册 / 空表：原错误逐字不变（反向测试）
    // ------------------------------------------------------------------

    @Test
    fun `空表下未定义函数错误类型与文案逐字不变`() {
        val c = ctx()
        val e = assertFailsWith<CodeEE> { c.callFunction("TR_NEVER_REGISTERED", emptyList()) }
        assertEquals("未定义的函数 TR_NEVER_REGISTERED", e.message)

        // 既有内建照旧（空表路径零回归）
        assertEquals(5L, iv(c.callFunction("ABS", listOf(Value.IntV(-5)))))
        assertNull(hostExpressionFunctionsOrNull(c.store.aux), "空表路径不得创建宿主槽")
    }

    // ------------------------------------------------------------------
    // 3. fail-closed：重复 / 撞内建 / 引用形参
    // ------------------------------------------------------------------

    @Test
    fun `重复注册 撞内建 引用形参均 fail-closed`() {
        val c = ctx()
        reg(c).register("TR_DUP", OperandType.INT, 0, 0) { Value.IntV(1) }
        var e = assertFailsWith<CodeEE> {
            reg(c).register("TR_DUP", OperandType.INT, 0, 0) { Value.IntV(2) }
        }
        assertTrue(e.message.orEmpty().contains("重复注册"), e.message)

        e = assertFailsWith<CodeEE> {
            reg(c).register("ABS", OperandType.INT, 1, 1) { Value.IntV(0) }
        }
        assertTrue(e.message.orEmpty().contains("内建函数重名"), e.message)

        val refOnly = BuiltinMethod("TR_REF", OperandType.INT, 0, 0, evalRef = { _, _ -> Value.IntV(0) })
        e = assertFailsWith<CodeEE> { reg(c).register(refOnly) }
        assertTrue(e.message.orEmpty().contains("不支持引用形参"), e.message)
        assertNull(reg(c).find("TR_REF"))
    }

    @Test
    fun `validateAgainst 与脚本函数重名 fail-closed 且大小写不敏感`() {
        val c = ctx()
        reg(c).register("TR_CLASH", OperandType.INT, 0, 0) { Value.IntV(1) }
        val e = assertFailsWith<CodeEE> { reg(c).validateAgainst(listOf("OTHER", "tr_clash")) }
        assertTrue(e.message.orEmpty().contains("与脚本函数重名"), e.message.orEmpty())
        // 不冲突时不抛
        reg(c).register("TR_FREE", OperandType.INT, 0, 0) { Value.IntV(1) }
        reg(c).validateAgainst(listOf("OTHER"))
    }

    // ------------------------------------------------------------------
    // 4. 撤销 / 清理 / 重载 + 派发记忆按 generation 失效
    // ------------------------------------------------------------------

    @Test
    fun `unregister 只在身份相等时撤销 且记忆随代数失效`() {
        val c = ctx()
        val m = hostExpressionFunction("TR_UNREG", OperandType.INT, 0, 0) { Value.IntV(9) }
        reg(c).register(m)
        assertEquals(9L, iv(c.callFunction("TR_UNREG", emptyList()))) // 记忆 HostFn

        val other = hostExpressionFunction("TR_UNREG", OperandType.INT, 0, 0) { Value.IntV(8) }
        assertFalse(reg(c).unregister("TR_UNREG", other), "身份不符不得撤销")
        assertEquals(9L, iv(c.callFunction("TR_UNREG", emptyList())))

        assertTrue(reg(c).unregister("TR_UNREG", m))
        assertFailsWith<CodeEE> { c.callFunction("TR_UNREG", emptyList()) }
    }

    @Test
    fun `clear 后重载新实现生效且旧派发记忆失效`() {
        val c = ctx()
        reg(c).register("TR_RELOAD", OperandType.INT, 0, 0) { Value.IntV(1) }
        assertEquals(1L, iv(c.callFunction("TR_RELOAD", emptyList()))) // 记忆 HostFn

        reg(c).clear()
        assertFailsWith<CodeEE> { c.callFunction("TR_RELOAD", emptyList()) } // 代数变化 ⇒ 记忆作废

        reg(c).register("TR_RELOAD", OperandType.INT, 0, 0) { Value.IntV(2) }
        assertEquals(2L, iv(c.callFunction("TR_RELOAD", emptyList())))
    }

    @Test
    fun `先未定义后注册 同名调用立即生效`() {
        val c = ctx()
        assertFailsWith<CodeEE> { c.callFunction("TR_LATE", emptyList()) } // Undefined 不入记忆
        reg(c).register("TR_LATE", OperandType.INT, 0, 0) { Value.IntV(3) }
        assertEquals(3L, iv(c.callFunction("TR_LATE", emptyList())))
    }

    // ------------------------------------------------------------------
    // 5. 优先级：用户 #FUNCTION > 内建 > 宿主 > Undefined
    // ------------------------------------------------------------------

    @Test
    fun `优先级 用户FUNCTION 遮蔽同名宿主函数`() {
        val c = ctx(
            userFns = mapOf<String, (List<Value?>) -> Value>("TR_SHADOW" to { Value.IntV(7) }),
            userTypes = mapOf("TR_SHADOW" to OperandType.STR),
        )
        reg(c).register("TR_SHADOW", OperandType.INT, 0, 0) { Value.IntV(1) }
        // 用户函数先于宿主派发
        assertEquals(7L, iv(c.callFunction("TR_SHADOW", emptyList())))
        // 解析期类型也按用户函数表
        assertEquals(OperandType.STR, c.resolveFunctionType("TR_SHADOW"))
    }

    @Test
    fun `优先级 宿主补 Undefined 空缺 内建名结构上不可被宿主占用`() {
        val c = ctx()
        // 宿主 > Undefined
        reg(c).register("TR_ONLY_HOST", OperandType.INT, 0, 0) { Value.IntV(5) }
        assertEquals(5L, iv(c.callFunction("TR_ONLY_HOST", emptyList())))
        // 内建 > 宿主：注册期即拒绝，故运行期不存在「宿主遮蔽内建」的态
        assertFailsWith<CodeEE> { reg(c).register("ABS", OperandType.INT, 1, 1) { Value.IntV(0) } }
        assertEquals(OperandType.INT, c.resolveFunctionType("ABS"), "内建解析类型照旧")
    }

    // ------------------------------------------------------------------
    // 6. 解析期类型 + STRFORM 运行时表单解析
    // ------------------------------------------------------------------

    @Test
    fun `resolveFunctionType 命中宿主 空表返回 null`() {
        val c = ctx()
        assertNull(c.resolveFunctionType("TR_TYPE"))
        reg(c).register("TR_TYPE", OperandType.STR, 0, 0) { Value.StrV("x") }
        assertEquals(OperandType.STR, c.resolveFunctionType("TR_TYPE"))
        assertEquals(OperandType.STR, c.resolveFunctionType("tr_type"))
    }

    @Test
    fun `STRFORM 运行时表单解析能调用宿主函数`() {
        val c = ctx()
        reg(c).register("TR_NAME", OperandType.STR, 0, 0) { Value.StrV("Alice") }
        // Skiav21 起 % % 与 { } 均接受任意标量，按值类型渲染。
        assertEquals(
            "你好 Alice",
            sv(c.callFunction("STRFORM", listOf(Value.StrV("你好 %TR_NAME()%"))))) // 走 storeResolver 解析
        assertEquals(
            "Alice",
            sv(c.callFunction("STRFORM", listOf(Value.StrV("{TR_NAME()}")))))
    }

    // ------------------------------------------------------------------
    // 7. profile / erbcc 导出面
    // ------------------------------------------------------------------

    @Test
    fun `names 与 specs 导出供 profile 接线`() {
        val c = ctx()
        reg(c).register("TR_B", OperandType.INT, 0, 0) { Value.IntV(0) }
        reg(c).register("TR_A", OperandType.INT, 1, 2) { Value.IntV(0) }
        assertEquals(listOf("TR_A", "TR_B"), reg(c).names())
        assertEquals(2, reg(c).specs().size)
        assertEquals(2, reg(c).size)
        assertFalse(reg(c).isEmpty)
    }
}
