package com.kotera.port.erbcc.compile

import com.kotera.port.core.expr.IntLiteral
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

/**
 * erafgok「未定义的变量 指定カラー」缺陷的回归夹具（私有 #DIM 初值 + 日文形参默认值）。
 *
 * ## 缺陷原型（eraFGOK 真机首事件冒烟，2026-12-10）
 *
 * `SYSTEM/_FUNCTION_DESIGN.ERB:466-495` 的 `@COLOR_LINE(ARG:0, 指定カラー = カラー_ダークグレー)`
 * 函数体第一条就是 `#DIM 指定カラー = GETDEFCOLOR()`。进正片即弹
 * 「游戏出错 / 脚本错误中止本回合：未定义的变量 指定カラー」——app 进程没崩，是引擎主动中止。
 *
 * ## 原版语义（本夹具钉的两条）
 *
 * 1. **`#DIM 名 = 初值` 是合法声明**（私有无 CONST 也可以带初值）：
 *    `UserDefinedVariableData.cs:344-427` —— 初值段逐项 `ReduceArguments` +
 *    `Restructure(exm)`，结果必须是 `SingleTerm`（:405-409 `InitialValueOnlyConst`），
 *    折出来存进 `DefaultInt`（:420），**声明照常注册**。
 * 2. **`GETDEFCOLOR()` 在装载期可折**：`FunctionMethodCreator.cs:9068`
 *    `new GetColorMethod(isDef: true)`，构造器 :3656 `base.CanRestructure = isDef` ⇒ true；
 *    `GetIntValue` :3660-3663 = `Config.ForeColor.ToArgb() & 0xFFFFFF`。
 *    于是 `#DIM 指定カラー = GETDEFCOLOR()` 在装载期折成 `SingleLongTerm`，与
 *    `#DIM X = 1` 走同一条路。**GETCOLOR / GETBGCOLOR 不可折**（isDef=false ⇒
 *    CanRestructure=false），它们读的是控制台当前态，不属于装载期常量。
 *
 * 缺陷根因：本侧 `PureStaticDimFunctionFolder` 只认 VARSIZE/POWER/COLOR_FROMNAME/
 * UNICODE/GETNUM/STRLENSU/GETLINESTR，`GETDEFCOLOR` 落到「初值含函数调用，不是编译期常量」
 * 的失败分支 ⇒ 整条 `#DIM` 被丢（`CorpusCompile.collectPrivateDims` 的 level 2 告警）⇒
 * 运行期 `VariableStore.userVar("指定カラー", "COLOR_LINE")` 查不到 ⇒ 「未定义的变量」。
 *
 * ## 与形参默认值的关系（第 3 条断言）
 *
 * `@COLOR_LINE(ARG:0, 指定カラー = カラー_ダークグレー)` 的第二位是**私有变量形参**
 * （`ErbLoader.cs:714` 要求「ARG/ARGS 或私有变量」，:729-741 只对这三类给默认值），
 * 形参名本身不是新变量 —— 它必须解析到同名私有变量上。故「私有变量表里有 指定カラー」
 * 是形参默认值能落地的**前提**，两条一起钉。
 */
class PrivateDimInitializerTest {

    /** 合成语料：①纯字面量初值 ②形参默认值 + GETDEFCOLOR 初值（erafgok 原样切片）。 */
    private fun writeCorpus(root: Path) {
        Files.createDirectories(root)
        // ERH 侧提供 #DEFINE 宏（形参默认值 カラー_ダークグレー 要在装载期折出 0x333333）。
        Files.write(
            root.resolve("A.ERH"),
            """
            ; 合成小语料：形参默认值用的颜色宏
            #DEFINE カラー_ダークグレー 0x333333
            #DEFINE カラー_グレー 0x808080
            #DEFINE 色_既定 0x404040
            """.trimIndent().toByteArray(Charsets.UTF_8) + "\n".toByteArray(),
        )
        Files.write(
            root.resolve("01_dim.ERB"),
            """
            @LITERAL_INIT
            #DIM 初期値あり = 1
            #DIM 複数初期値 = 3, 4, 5
            #DIM 定数式初期値 = (上限 + 1) * 2
            #DIM Ｈ = 0
            PRINTL LITERAL_OK
            RETURN 0

            @COLOR_LINE(ARG:0, 指定カラー = カラー_ダークグレー)
            #DIM 指定カラー = GETDEFCOLOR()
            #DIM Ｈ = 0
            PRINTL COLOR_OK
            RETURN 0

            @FOCUS_LINE(ARG:0, 指定カラー = カラー_グレー)
            #DIM 指定カラー = GETFOCUSCOLOR()
            PRINTL FOCUS_OK
            RETURN 0

            @BG_LINE(ARG:0, 指定カラー = 色_既定)
            #DIM 指定カラー = GETDEFBGCOLOR()
            PRINTL BG_OK
            RETURN 0
            """.trimIndent().toByteArray(Charsets.UTF_8) + "\n".toByteArray(),
        )
        Files.write(
            root.resolve("B.ERH"),
            """
            #DIM CONST 上限 = 5
            """.trimIndent().toByteArray(Charsets.UTF_8) + "\n".toByteArray(),
        )
    }

    private fun privateDim(result: CompileResult, key: String, name: String) =
        result.bootMetadata.privateDims
            .filter { it.functionKey.equals(key, ignoreCase = true) && it.spec.name == name }
            .map { it.spec }

    // ------------------------------------------------------------------

    @Test
    fun `函数内 DIM 带初值声明进局部变量表且初值被折出`(@TempDir dir: Path) {
        writeCorpus(dir)
        val result = CorpusCompile.compile(dir)
        assertTrue(result.ok, "合成语料必须编译通过: ${result.failures.take(5)}")

        // ① 裸字面量初值：变量表在册 + 初值 1（缺陷面前：若整行被丢，这里就是空表）
        val lit = privateDim(result, "LITERAL_INIT", "初期値あり")
        assertEquals(1, lit.size, "「初期値あり」必须进局部变量表: ${result.bootMetadata.privateDims}")
        assertEquals(listOf(1L), lit[0].defaultsInt?.toList(), "初值表达式必须被发射（DefaultInt）")

        // ② 多值初值：维数 = 初值个数（UserDefinedVariableData.cs:423-426）
        val multi = privateDim(result, "LITERAL_INIT", "複数初期値")
        assertEquals(1, multi.size, "「複数初期値」必须进局部变量表")
        assertEquals(listOf(3), multi[0].dims.toList(), "数组长度 = 初值个数")
        assertEquals(listOf(3L, 4L, 5L), multi[0].defaultsInt?.toList(), "逐元素初值")

        // ③ 常量式初值：可折叠表达式照旧（宏 + #DIM CONST 上限）
        val expr = privateDim(result, "LITERAL_INIT", "定数式初期値")
        assertEquals(1, expr.size, "「定数式初期値」必须进局部变量表")
        assertEquals(listOf(12L), expr[0].defaultsInt?.toList(), "(上限+1)*2 = 12")
    }

    @Test
    fun `装载期可折函数作初值时不丢声明`(@TempDir dir: Path) {
        writeCorpus(dir)
        val result = CorpusCompile.compile(dir)
        assertTrue(result.ok, "合成语料必须编译通过: ${result.failures.take(5)}")

        // GETDEFCOLOR（FunctionMethodCreator.cs:3656 CanRestructure=true，值 = Config.ForeColor）
        val fg = privateDim(result, "COLOR_LINE", "指定カラー")
        assertEquals(1, fg.size, "GETDEFCOLOR 初值必须折得出、声明不得被丢: ${result.bootMetadata.privateDims}")
        assertEquals(listOf(0xC0C0C0L), fg[0].defaultsInt?.toList(), "Config.ForeColor 出厂 192,192,192")

        // GETFOCUSCOLOR（:3672 CanRestructure=true，Config.FocusColor = 255,255,0）
        val focus = privateDim(result, "FOCUS_LINE", "指定カラー")
        assertEquals(1, focus.size, "GETFOCUSCOLOR 初值必须折得出")
        assertEquals(listOf(0xFFFF00L), focus[0].defaultsInt?.toList(), "Config.FocusColor 出厂 255,255,0")

        // GETDEFBGCOLOR（:3689 CanRestructure=isDef，Config.BackColor = 0,0,0）
        val bg = privateDim(result, "BG_LINE", "指定カラー")
        assertEquals(1, bg.size, "GETDEFBGCOLOR 初值必须折得出")
        assertEquals(listOf(0L), bg[0].defaultsInt?.toList(), "Config.BackColor 出厂 0,0,0")

        // 反证：不可折的 GETCOLOR 仍按原版失败方向（CanRestructure=false）——不静默变成功
        val rejects = Files.createDirectories(dir.resolve("neg"))
        Files.write(
            rejects.resolve("C.ERB"),
            """
            @CUR_LINE
            #DIM 当前色 = GETCOLOR()
            PRINTL CUR_OK
            RETURN 0
            """.trimIndent().toByteArray(Charsets.UTF_8) + "\n".toByteArray(),
        )
        val neg = CorpusCompile.compile(rejects)
        assertTrue(neg.ok, "失败方向是 level 2 告警，不翻转成败: ${neg.failures.take(5)}")
        assertTrue(
            privateDim(neg, "CUR_LINE", "当前色").isEmpty(),
            "GETCOLOR 不可装载期折叠 ⇒ 声明按原版失败方向丢弃（不许当 0 猜）",
        )
        assertTrue(
            neg.dimWarnings.any { it.message.contains("GETCOLOR") || it.message.contains("不是编译期常量") },
            "声明被丢必须留 level 2 告警（dimWarnings 通道）: ${neg.dimWarnings.map { it.message }}",
        )
    }

    @Test
    fun `日文形参默认值折进 param-defaults 且形参名落私有变量`(@TempDir dir: Path) {
        writeCorpus(dir)
        val result = CorpusCompile.compile(dir)
        assertTrue(result.ok, "合成语料必须编译通过: ${result.failures.take(5)}")

        val defs = result.bootMetadata.paramDefaults["COLOR_LINE"]
        assertNotNull(defs, "COLOR_LINE 的缺省实参表必须在侧车: ${result.bootMetadata.paramDefaults.keys}")
        assertEquals(2, defs.size, "两位形参（ARG:0 无默认值 ⇒ null；指定カラー 有默认值）")
        assertEquals(null, defs[0], "ARG:0 没有默认值")
        val second = defs[1]
        assertNotNull(second, "第二位 指定カラー 的默认值必须折出（#DEFINE 宏 0x333333）")
        assertTrue(second is IntLiteral && second.value == 0x333333L, "默认值 = 0x333333: $second")

        // 形参名必须能解析到同名私有变量（ErbLoader.cs:714 的 ArgCanOnlyPrivVar 语义）
        assertTrue(
            privateDim(result, "COLOR_LINE", "指定カラー").isNotEmpty(),
            "私有变量表里必须有日文形参名 指定カラー",
        )
    }
}
