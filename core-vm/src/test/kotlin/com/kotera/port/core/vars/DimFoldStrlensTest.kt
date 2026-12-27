package com.kotera.port.core.vars

import com.kotera.port.core.frontend.DimKeyword
import com.kotera.port.core.frontend.DimSpec
import com.kotera.port.core.frontend.labelTableSizeConsts
import com.kotera.port.core.proc.SystemVariableBootstrap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `STRLENS` 的装载期折叠面（本波兼容性修复的必红夹具）。
 *
 * ## 现场（eratk 魔改版 11.06 / eraFGOK / eraFL 三款同形）
 *
 * ```
 * ERB/VARIABLE.ERH:145  #DIM CONST MAX_CHARANAME_LENGTH = STRLENS("スターサファイア") + 1
 * ```
 *
 * 原版 `StrlenMethod` 的构造器写着 `CanRestructure = true`
 * （spec: `FunctionMethodCreator.cs:5260-5266`），所以 `ReduceArguments(...).Restructure`
 * 能把 `STRLENS("…") + 1` 折成 `SingleLongTerm`，装载期就注册成常量
 * （`UserDefinedVariableData.cs:375-417`）。移植侧折叠面缺这一支 ⇒ 初值折不出 ⇒
 * `#DIM CONST` 整条不注册 ⇒ 安卓端运行到名字显示处报
 * 「脚本错误中止本回合: 未定义的变量 MAX_CHARANAME_LENGTH」。
 *
 * ## 语义锚
 *
 * `STRLENS` 的返回值是**界面语言码页的字节数**，不是字符数
 * （spec: `LangManager.cs:15-22`：纯 ASCII 走 `str.Length` 快路径，否则 `lang.GetByteCount`）。
 * 与 `STRLENSU`（UTF-16 码元数）是两个数：`STRLENS("あいう") = 6` 而 `STRLENSU("あいう") = 3`。
 * 折叠值必须与运行期 `STRLENS` 逐值相等 —— 两侧共用
 * [com.kotera.port.core.expr.LangCodec.strlen]。
 */
class DimFoldStrlensTest {

    private val defaultFolder = DimFunctionFolders.pureStatic()

    private fun strlens(s: String, folder: DimFunctionFolder = defaultFolder): Long? =
        folder.foldInt("STRLENS", listOf(DimFoldArg.StrArg(s)))

    @Test
    fun `缺省码页 932 下按字节数折叠`() {
        // 纯 ASCII 走 str.Length 快路径（LangManager.cs:17-20）
        assertEquals(3L, strlens("abc"), "ASCII = 字符数")
        assertEquals(0L, strlens(""), "空串 = 0")
        // CP932 全角假名 = 2 字节/字
        assertEquals(6L, strlens("あいう"), "STRLENS 是字节数，不是字符数")
        // 语料实形：eratk 的 MAX_CHARANAME_LENGTH = 16 + 1 = 17
        assertEquals(16L, strlens("スターサファイア"), "eratk 语料实形（8 假名 × 2 字节）")
        // 语料实形：eraFL 的 MAX_CHARANAME_LENGTH = 24 + 1 = 25
        assertEquals(24L, strlens("１２３４５６７８９０１２"), "eraFL 语料实形（12 全角数字 × 2 字节）")
        // 代理对：原版逐 UTF-16 码元 GetByteCount（LangManager.cs:39 同款逐码元口径），
        // 两半各自不可映射 ⇒ 各 1 字节，合计 2（不是 4，也不是 1）
        assertEquals(2L, strlens("😀"), "代理对逐码元计 1 字节")
    }

    @Test
    fun `STRLENS 与 STRLENSU 是两个数`() {
        val s = "あいう"
        assertEquals(6L, strlens(s), "STRLENS = 码页字节数")
        assertEquals(3L, defaultFolder.foldInt("STRLENSU", listOf(DimFoldArg.StrArg(s))), "STRLENSU = 码元数")
    }

    @Test
    fun `实参不是单个字符串字面量时不折叠`() {
        // 原版 FunctionMethodTerm.cs:35-56 要求实参全为 SingleTerm；标识符形态折不动
        assertNull(defaultFolder.foldInt("STRLENS", listOf(DimFoldArg.IdentArg("TSTR"))), "标识符实参")
        assertNull(defaultFolder.foldInt("STRLENS", emptyList()), "缺实参")
        assertNull(
            defaultFolder.foldInt("STRLENS", listOf(DimFoldArg.StrArg("a"), DimFoldArg.StrArg("b"))),
            "多实参",
        )
    }

    @Test
    fun `码页可注入且与运行期 LangCodec 同源`() {
        // 汉字在 932/936 都是 2 字节 ⇒ 两种码页同值（语料实形的等价类）
        val cp932 = DimFunctionFolders.pureStatic(langCodepage = 932)
        val cp936 = DimFunctionFolders.pureStatic(langCodepage = 936)
        assertEquals(4L, cp932.foldInt("STRLENS", listOf(DimFoldArg.StrArg("漢字"))), "CP932 汉字")
        assertEquals(4L, cp936.foldInt("STRLENS", listOf(DimFoldArg.StrArg("漢字"))), "CP936 汉字")
        // 未知码页回落 932（与 LangCodec.fromConfig 的「无法识别 ⇒ 保留默认」同向）
        val bogus = DimFunctionFolders.pureStatic(langCodepage = 65001)
        assertEquals(16L, bogus.foldInt("STRLENS", listOf(DimFoldArg.StrArg("スターサファイア"))), "未知码页回落 932")
    }

    /**
     * 端到端：`#DIM CONST X = STRLENS("…") + 1` 必须进**解析面**常量表。
     *
     * 这条钉住 `labelTableSizeConsts(…, folder)` 的接线 —— 侧车 `constants` 段走的是
     * 无折叠面口径（Rust 腿同解），但私有 `#DIM` 的尺寸/初值与生产布局走这条。
     */
    @Test
    fun `解析面常量表折出 STRLENS 常量`() {
        val decls = listOf(
            dimConst("MAX_CHARANAME_LENGTH", "STRLENS(\"スターサファイア\") + 1"),
            dimConst("MAX_CHARANAME_LENGTH_FL", "STRLENS(\"１２３４５６７８９０１２\") + 1"),
        )
        // 无折叠面（= 侧车 constants 段口径）：折不出，两条件都不在表里
        val plain = labelTableSizeConsts(emptyMap(), decls)
        assertNull(plain["MAX_CHARANAME_LENGTH"], "无折叠面时 STRLENS 折不出（保持原失败方向）")
        // 挂上折叠面（= 解析面口径）：逐条折出
        val folded = labelTableSizeConsts(emptyMap(), decls, defaultFolder)
        assertEquals(17L, folded["MAX_CHARANAME_LENGTH"], "eratk：16 + 1")
        assertEquals(25L, folded["MAX_CHARANAME_LENGTH_FL"], "eraFL：24 + 1")
    }

    /**
     * 端到端：`#DIM CONST SKILL_GENRE_NUM = VARSIZE("SKILL_GENRE_ENG")` 这类
     * 「常量 → 常量 → 变量尺寸」的链，必须在解析面折出，否则引用它的私有 `#DIM` 全被丢。
     *
     * 语料实形（eratk / eraFGOK）：`ERB/SKILLS/SKILL.ERH:12` 的 `SKILL_GENRE_NUM`，
     * 被 `R_CHARA/CHILD.ERB` 的 9 条私有 `#DIM スキルNO群, SKILL_GENRE_NUM, …` 引用。
     */
    @Test
    fun `解析面常量表折出 VARSIZE 常量`() {
        // SKILL_GENRE_ENG 是 `#DIMS CONST … = "PERSONAL", …, "MIRACLE"`（6 项，1 维）
        val varSizes = mapOf("SKILL_GENRE_ENG" to longArrayOf(6L))
        val folder = DimFunctionFolders.pureStatic(varSizes = varSizes)
        val decls = listOf(dimConst("SKILL_GENRE_NUM", "VARSIZE(\"SKILL_GENRE_ENG\")"))
        assertNull(labelTableSizeConsts(emptyMap(), decls)["SKILL_GENRE_NUM"], "无折叠面：折不出")
        val folded = labelTableSizeConsts(emptyMap(), decls, folder)
        assertEquals(6L, folded["SKILL_GENRE_NUM"], "VARSIZE 必须折出 6")
        assertNotNull(folded["SKILL_GENRE_NUM"])
    }

    /** `#DIM CONST <name> = <init>` 的合成声明（大写名归一由被测算子自己做）。 */
    private fun dimConst(name: String, init: String) = DimSpec(
        name = name,
        isStr = false,
        dims = emptyList(),
        keywords = setOf(DimKeyword.CONST),
        initializer = init,
    )

    @Test
    fun `缺省码页常量与运行期 LangCodec 缺省一致`() {
        assertEquals(
            com.kotera.port.core.expr.langCodepageOf(emptyMap()),
            DEFAULT_LANG_CODEPAGE,
            "折叠面缺省码页必须等于运行期 LangCodec.DEFAULT（原版出厂 JAPANESE = 932）",
        )
        assertTrue(DEFAULT_LANG_CODEPAGE == 932)
    }

    /**
     * 端到端（运行期注册链）：`SystemVariableBootstrap.install` 必须把这两条声明**真注册**
     * 进变量池，且 CONST 的初值就是折叠值。
     *
     * 这是玩家屏上那条报错的直接判据：install 折不出 ⇒ 不 `declareUserVar` ⇒ 运行到
     * `%…, MAX_CHARANAME_LENGTH, LEFT%` 抛 `CodeEE("未定义的变量 …")`。
     */
    @Test
    fun `运行期 install 注册 STRLENS 与 VARSIZE 常量`() {
        val store = VariableStore(VariableRegistry())
        val folder = DimFunctionFolders.pureStatic(varSizes = mapOf("SKILL_GENRE_ENG" to longArrayOf(6L)))
        val cfg = DimParseConfig().withPureStaticDimFolders(
            varSizes = mapOf("SKILL_GENRE_ENG" to longArrayOf(6L)),
        )
        val result = SystemVariableBootstrap.install(
            store,
            listOf(
                SystemVariableBootstrap.RawDeclaration(
                    "#DIM CONST MAX_CHARANAME_LENGTH = STRLENS(\"スターサファイア\") + 1",
                    "VARIABLE.ERH", 145,
                ),
                SystemVariableBootstrap.RawDeclaration(
                    "#DIM CONST SKILL_GENRE_NUM = VARSIZE(\"SKILL_GENRE_ENG\")",
                    "SKILLS/SKILL.ERH", 12,
                ),
            ),
            cfg,
        )
        assertTrue(result.failures.isEmpty(), "两条声明都必须注册成功：${result.failures}")
        assertEquals(17L, result.constants["MAX_CHARANAME_LENGTH"], "MAX_CHARANAME_LENGTH = 16 + 1")
        assertEquals(6L, result.constants["SKILL_GENRE_NUM"], "SKILL_GENRE_NUM = VARSIZE(...) = 6")
        // 变量池里读得到（= 运行期 `%MAX_CHARANAME_LENGTH%` 走的那条路）
        assertEquals(17L, store.readInt("MAX_CHARANAME_LENGTH", longArrayOf(0L)), "变量池初值")
        assertNotNull(folder.foldInt("STRLENS", listOf(DimFoldArg.StrArg("スターサファイア"))))
    }
}
