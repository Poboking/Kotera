package com.kotera.port.core.vars

import com.kotera.port.core.err.CodeEE
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 「函数内私有声明 **遮蔽** 已禁用（IsForbid）的系统变量」的语义钉子。
 *
 * ## 病象
 *
 * eraFL 的 `CSV/VariableSize.csv:109-133` 把单字母全局 `A..Y` 全标成 `-1`（禁用 ⇒
 * 存储层落成 dims 含 0），其中 `:119 I,-1`。语料里却有 14 处 `VARI I` 的**函数内私有**
 * 声明（例 `ERB/SYSTEM/SLG/SLG_FUNCTION.ERB:926`，随后 `:929 FOR I, 0, RESULT`）。
 * 原版这两件事**不冲突**：解析先查私有表，命中就返回，永远走不到全局那条 IsForbid 抛错。
 *
 * 移植侧旧形态在 `declareUserVar` 第一行按「与系统变量重名」拒掉私有声明，于是
 * `privateVars[funcKey]` 里没有 `I`，名字解析落到那条 0 长全局 —— 真机红字：
 * `变量 I 的尺寸为 0（IsForbid），不可使用（CHARA_RELATION_DELETE_INVALID_RECORD 行929）`。
 *
 * ## 语义锚（emuera 1.824，reference/emuera-cs）
 *
 * - `IdentifierDictionary.GetVariableToken`：私有优先在 `:432-447`，早于局部 `:448`
 *   与系统/全局 `:474`；全局的 `IsForbid` 抛错在 `:476-483`，被遮蔽时**不可达**；
 * - `UserDefinedVariableToken.cs:29-34`：私有 token 的 `IsForbid` 只由**它自己的**
 *   尺寸算（`totalSize == 0`），`VARI I` 默认尺寸 `[1]`（`LogicalLineParser.cs:440-446`）；
 * - `FunctionLabelLine.AddPrivateVariable`（`FunctionLabelLine.cs:98-111`）只查**同函数内**
 *   重名，全局表不参与 —— 原版**没有**「私有声明撞系统变量名」这条拒绝。
 *
 * ## 本文件的三个面
 *
 * 1. 四条声明形态（`VARI` / 带尺寸 `VARI` / `VARS` / 私有 `#DIM`）放行后
 *    `isForbid == false` 且函数内可读写；
 * 2. **不放宽全局**：同一份 `registry` 里的 `I` 仍是 `isForbid == true`，函数外访问照旧红；
 * 3. 负例：没有私有声明时照旧按禁用报错；撞上**未禁用**的系统变量照旧按重名报错。
 */
class VarShadowForbiddenGlobalTest {

    private companion object {
        /** 语料里的那个函数：`SLG_FUNCTION.ERB:923`。 */
        const val FUNC = "CHARA_RELATION_DELETE_INVALID_RECORD"

        const val FORBID_MESSAGE = "IsForbid"
    }

    /**
     * `CSV/VariableSize.csv:119 I,-1` 的等价尺寸表：`I` 列长 0（`I` 的 code 带
     * `CAN_FORBID`，负值在 `ChangeVariableSizeData` 被改写成 0，spec:
     * `ConstantData.cs:347-356`）。
     */
    private fun sizesWithForbiddenI(): VariableSizes = VariableSizes().also {
        it.int1D[VariableCode.lowIndex(VariableCode.I)] = 0
    }

    /** 同形夹具：`VARS` 那条用字符串列（`SAVESTR` 的 code 也带 `CAN_FORBID`）。 */
    private fun sizesWithForbiddenSavestr(): VariableSizes = VariableSizes().also {
        it.str1D[VariableCode.lowIndex(VariableCode.SAVESTR)] = 0
    }

    /** `VARI I` 的 `DimSpec` 原样：无尺寸段 ⇒ `[1]`，动态（`Static=false`），私有。 */
    private fun vari(name: String, vararg lengths: Int) = DimSpec(
        name = name,
        isStr = false,
        dims = if (lengths.isEmpty()) intArrayOf(1) else lengths.copyOf(),
        isStatic = false,
        isPrivate = true,
    )

    private fun vars(name: String, vararg lengths: Int) = DimSpec(
        name = name,
        isStr = true,
        dims = if (lengths.isEmpty()) intArrayOf(1) else lengths.copyOf(),
        isStatic = false,
        isPrivate = true,
    )

    @Test
    fun `夹具自检——I被禁用时全局解析到0长形态`() {
        val store = VariableStore(VariableRegistry(sizesWithForbiddenI()))
        val def = assertNotNull(store.registry.def("I"), "I 必须是系统变量（SystemLayout.int1D 单字母段）")
        assertTrue(def.isForbid, "夹具自检：I,-1 必须落成 IsForbid")
        val e = assertFailsWith<CodeEE> { store.readInt("I", longArrayOf(0)) }
        assertTrue(e.message!!.contains(FORBID_MESSAGE), "无任何私有声明时必须按禁用报错：${e.message}")
    }

    /** 形⑵：`VARI I`（无尺寸）压过被禁用的全局 `I`；函数内可读写，函数外仍禁用。 */
    @Test
    fun `函数内VARI_I遮蔽被禁用的全局I`() {
        val store = VariableStore(VariableRegistry(sizesWithForbiddenI()))
        val v = store.declareUserVar(vari("I"), functionKey = FUNC)
        assertEquals(
            false,
            v.def.isForbid,
            "私有 VARI I 的 IsForbid 只由它自己的尺寸 [1] 决定（UserDefinedVariableToken.cs:29-34）",
        )

        // 函数内：名字解析命中私有实例（IdentifierDictionary.cs:432-447 的优先级）。
        store.enterFunction(FUNC)
        store.writeInt("I", longArrayOf(0), 7L)
        assertEquals(7L, store.readInt("I", longArrayOf(0)), "函数内 I 必须解析到私有实例")
        store.leaveFunction()

        // 函数外：全局那一份**没有被放宽**，照旧 0 长。
        assertTrue(store.registry.def("I")!!.isForbid, "遮蔽不得改动全局 IsForbid")
        val e = assertFailsWith<CodeEE> { store.readInt("I", longArrayOf(0)) }
        assertTrue(e.message!!.contains(FORBID_MESSAGE), "函数外仍按禁用报错：${e.message}")
    }

    /** 形⑵：`VARI I, 10000` 带尺寸段（`LogicalLineParser.cs:450-457` 逐项 int.Parse）。 */
    @Test
    fun `带尺寸的VARI_I同样遮蔽且按声明长度可用`() {
        val store = VariableStore(VariableRegistry(sizesWithForbiddenI()))
        val v = store.declareUserVar(vari("I", 10000), functionKey = FUNC)
        assertFalse(v.def.isForbid, "带尺寸段时私有尺寸 = 10000，与全局的 0 无关")
        assertEquals(10000, v.def.dims[0], "长度取声明头，不取全局")

        store.enterFunction(FUNC)
        store.writeInt("I", longArrayOf(9999), 42L)
        assertEquals(42L, store.readInt("I", longArrayOf(9999)), "声明长度内的末位可读写")
        store.leaveFunction()
    }

    /** 形⑶：`VARS SAVESTR` —— 字符串侧同一条登记路径、同一张私有表。 */
    @Test
    fun `函数内VARS遮蔽被禁用的全局SAVESTR`() {
        val store = VariableStore(VariableRegistry(sizesWithForbiddenSavestr()))
        assertTrue(store.registry.def("SAVESTR")!!.isForbid, "夹具自检：SAVESTR 列长 0 ⇒ 禁用")
        val v = store.declareUserVar(vars("SAVESTR"), functionKey = FUNC)
        assertFalse(v.def.isForbid, "私有 VARS 的尺寸自决（[1]）")

        store.enterFunction(FUNC)
        store.writeStr("SAVESTR", longArrayOf(0), "x")
        assertEquals("x", store.readStr("SAVESTR", longArrayOf(0)))
        store.leaveFunction()
    }

    /** 形⑷：私有 `#DIM I` —— 与 `VARI` 同形（都进 `FunctionLabelLine.AddPrivateVariable`）。 */
    @Test
    fun `函数内私有DIM_I与VARI_I同形放行`() {
        val store = VariableStore(VariableRegistry(sizesWithForbiddenI()))
        val v = store.declareUserVar(DimParser.parse("#DIM", "I", isPrivate = true), functionKey = FUNC)
        assertFalse(v.def.isForbid, "私有 #DIM I 与 VARI I 走同一条登记路径，同样遮蔽")
        assertTrue(store.registry.def("I")!!.isForbid, "全局仍禁用")
    }

    /** 负例 1：**没有**函数内声明时，全局禁用照旧生效（不得被上面的放行连坐放宽）。 */
    @Test
    fun `无函数内声明时全局I仍按禁用报错`() {
        val store = VariableStore(VariableRegistry(sizesWithForbiddenI()))
        assertEquals(null, store.userVar("I", FUNC), "该函数没有声明过私有 I ⇒ 解析落到全局")
        val e = assertFailsWith<CodeEE> { store.writeInt("I", longArrayOf(0), 1L) }
        assertTrue(e.message!!.contains(FORBID_MESSAGE), "写侧同样按禁用报错：${e.message}")
    }

    /** 负例 2：撞上**未禁用**的系统变量仍按重名拒绝（放宽面只有 IsForbid 那一条）。 */
    @Test
    fun `私有声明撞上未禁用的系统变量仍拒绝`() {
        val store = VariableStore()
        val ints = assertFailsWith<CodeEE> { store.declareUserVar(vari("RESULT"), functionKey = FUNC) }
        assertTrue(ints.message!!.contains("重名"), "RESULT 未被禁用 ⇒ 照旧重名：${ints.message}")

        val strs = assertFailsWith<CodeEE> { store.declareUserVar(vars("SAVESTR"), functionKey = FUNC) }
        assertTrue(strs.message!!.contains("重名"), "SAVESTR 未被禁用 ⇒ 照旧重名：${strs.message}")
    }
}
