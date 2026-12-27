package com.kotera.port.core.proc

import com.kotera.port.core.code.Assembler
import com.kotera.port.core.code.StmtEnv
import com.kotera.port.core.code.VmConfig
import com.kotera.port.core.err.CodeEE
import com.kotera.port.core.lexer.LangKey
import com.kotera.port.core.expr.Binary
import com.kotera.port.core.expr.FormConversion
import com.kotera.port.core.expr.FormPart
import com.kotera.port.core.expr.FormStringTerm
import com.kotera.port.core.expr.IntLiteral
import com.kotera.port.core.expr.OperandType
import com.kotera.port.core.expr.OperatorCode
import com.kotera.port.core.expr.StrLiteral
import com.kotera.port.core.stmt.ExpressionArgument
import com.kotera.port.core.stmt.FunctionCode
import com.kotera.port.core.stmt.PrintSpec
import com.kotera.port.core.stmt.PrintStmt
import com.kotera.port.core.stmt.Statement
import com.kotera.port.core.vars.VariableStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * 表达式求值错的**位置盖章**与**跳过意图单独记位**（2026-10-25 真机两红的收口测试）：
 *
 * 1. 语句层：sem 抛出的 ExprEvalException（如 `str * 负数`，原版本身就是 CodeEE ——
 *    OperatorMethodManager.cs:99-101 的 `MultiplyNegativeToStr`）在
 *    `ProcessRuntime.executeStatementRaw` 盖上函数/行/pc 再上抛。裸穿的话失败屏没有
 *    「（函数 行N）」现场 —— 真机「负数(-16)不能与字符串相乘」启动失败无定位即此因
 *    （describe 的 scriptLocation 只认 CodeEE 的 funcName/line 字段）。
 * 2. 输入侧：宿主在**无等待方**时按原版丢弃提交文本（`PressEnterKey` 的 Running 早退，
 *    EmueraConsole.cs:1374-1377），但 `MesSkip = keySkip` 在早退**之前**（:1373）——
 *    `QueueInputSink.noteSkipIntent` 就是这条「只剩跳过意图」的落点，不进队列。
 */
class ExprErrorStampTest {

    /** 与 SoundSinkInjectionTest 同款：空 MAIN 的最小运行时（`_HALT`）。 */
    private fun runtime(): ProcessRuntime = ProcessRuntime(
        Assembler.assemble("_HALT"),
        VariableStore(),
        FunctionTable(emptyList()),
        VmConfig(),
    )

    /** 带 functionName/line/pc 的只读 StmtEnv（盖章素材）。 */
    private class Env(override val line: Int) : StmtEnv {
        override val functionKey: String = "UPDATE_MAIN_DRAWLINE_SECTION"
        override val pc: Int = 12
        override val functionName: String = "UPDATE_MAIN_DRAWLINE_SECTION"
    }

    /** `PRINTFORM x%"*" * -3%` —— 内嵌字符串乘法，乘数为负。 */
    private fun badPrintForm(line: Int): Statement {
        val mult = Binary(
            OperatorCode.MULT,
            StrLiteral("*"),
            IntLiteral(-3),
            OperandType.STR,
            line,
        )
        val form = FormStringTerm(
            listOf(
                FormPart.Text("x"),
                FormPart.Embedded(mult, FormConversion.Percent()),
            ),
            line,
        )
        val spec = PrintSpec.parse(FunctionCode.PRINTFORM)
            ?: error("PRINTFORM 必须能解析出 PrintSpec")
        return PrintStmt(spec, ExpressionArgument(form), line, "PRINTFORM x")
    }

    @Test
    fun `表达式错误盖章为带位置的 CodeEE`() {
        val rt = runtime()
        val e = assertFailsWith<CodeEE> { rt.executeStatement(badPrintForm(357), Env(357)) }
        // 文案 = 官方 Error.MultiplyNegativeToStr 逐字（Lang.cs:1318 / 语料根 emuera.zhs.xml:486 /
        // reference 表 :284；抛出点 OperatorMethodManager.cs:99 MultStrInt），真源在 OperatorErrorText.kt
        assertEquals("字符串无法与负值(-3)进行相乘运算", e.message)
        // 盖章三件套：函数名 + 源码行 + pc（失败屏 scriptLocation 读的就是这几个字段）
        assertEquals("UPDATE_MAIN_DRAWLINE_SECTION", e.funcName)
        assertEquals(357, e.line)
        assertEquals(12, e.pc)
    }

    @Test
    fun `noteSkipIntent 只记跳过意图不落队列`() {
        val sink = QueueInputSink()
        assertFalse(sink.isAwaiting, "未在等待时 isAwaiting 为假（宿主据此丢弃文本）")
        sink.noteSkipIntent()
        assertEquals(0, sink.pendingCount, "跳过意图不占队列位（原版文本被丢弃）")
        assertTrue(sink.consumeMesSkip(), "下一次等待消费时读到跳过意图（MesSkip = keySkip 先行）")
        assertFalse(sink.consumeMesSkip(), "读一次即清")
    }

    // ------------------------------------------------------------------
    // 盖章重建的元数据搬运（2026-11-27 上报端点扫荡 · wave/rptstamp）
    //
    // 现场读数（端点 2026-11-25~27 窗口 253 份报告正文）：带「--- 第1 层：」因果链的 0 份、
    // 带「根因：」行的 0 份、带「算术现场：」行的 0 份 —— 三族取证与诊断面在盖章重建时
    // 被整批丢掉。根因 = 重建只搬 message 与位置；修复 = 搬运收敛到
    // [rebuildCodeEEWithPosition] 一处。下面四条分别钉住搬迁的四族字段。
    // ------------------------------------------------------------------

    @Test
    fun `盖章重建保留三语文案键与实参`() {
        val src = CodeEE.keyed(LangKey.TooManyFuncArgs, "GET_MONTH")
        val rebuilt = rebuildCodeEEWithPosition(src, "UPDATE_MAIN", 12, 34, "TITLE.ERB")
        assertEquals(src.message, rebuilt.message, "定型 zhs 串逐字不变（取证面不进 i18n）")
        assertSame(src.langKey, rebuilt.langKey, "语言键必须跟着走，否则 EN/JA 上屏退回中文")
        assertEquals(src.langArgs, rebuilt.langArgs, "键的实参表必须跟着走（个数 = argCount）")
        assertEquals("UPDATE_MAIN", rebuilt.funcName)
        assertEquals(12, rebuilt.line)
        assertEquals(34, rebuilt.pc)
    }

    @Test
    fun `盖章重建保留因果链`() {
        val root = IllegalStateException("journal 半截字节")
        val inner = RuntimeException("目标文件已双替换", root)
        val src = CodeEE("读取文件时发生意料之外的错误").apply { initCause(inner) }
        val rebuilt = rebuildCodeEEWithPosition(src, "HANDLE_SAVE_SLOT_ACTION", 294, 5097492, "qol/隨時操作存檔.ERB")
        assertSame(inner, rebuilt.cause, "第一层根因必须跟着走（报告的 [异常栈（含因果链）] 只走 Throwable.cause）")
        assertSame(root, rebuilt.cause?.cause, "更深一层同样要在链上（报告取最深层判根因）")
        assertEquals("读取文件时发生意料之外的错误", rebuilt.message)
    }

    @Test
    fun `盖章重建保留算术取证字段`() {
        val src = CodeEE(
            "除数为0的除法运算",
            operandA = 7L,
            operandB = 0L,
            exprText = "MAXBASE:情緒 / 0",
        )
        val rebuilt = rebuildCodeEEWithPosition(src, "催眠発動", 764, 901, "CMN.ERB")
        assertEquals(7L, rebuilt.operandA, "被除数（报告「算术现场」行左项）")
        assertEquals(0L, rebuilt.operandB, "除数")
        assertEquals("MAXBASE:情緒 / 0", rebuilt.exprText, "抛点表达式形态重建")
    }

    @Test
    fun `已带位置的错误原样返回不重建`() {
        val root = IllegalArgumentException("根因")
        val src = CodeEE("参数过多", "GET_MONTH", 0, 5).apply { initCause(root) }
        val same = rebuildCodeEEWithPosition(src, "OUTER", 99, 100, "OUTER.ERB")
        // 重建函数本身只负责「搬家」；「首写为准」的守卫在 stampPosition，这里钉的是搬家不丢链。
        assertSame(root, same.cause, "搬运语义恒定：cause 不因重建而丢")
    }
}
