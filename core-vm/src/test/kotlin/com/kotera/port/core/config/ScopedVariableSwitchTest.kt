package com.kotera.port.core.config

import com.kotera.port.core.code.CodeBuilder
import com.kotera.port.core.code.Opcode
import com.kotera.port.core.code.Program
import com.kotera.port.core.code.SlotAddr
import com.kotera.port.core.stmt.FunctionCode
import com.kotera.port.core.stmt.InstructionStmt
import com.kotera.port.core.stmt.IntAsignArgument
import com.kotera.port.core.stmt.SharpStmt
import com.kotera.port.core.stmt.Statement
import com.kotera.port.core.stmt.StrAsignArgument
import com.kotera.port.core.stmt.VoidArgument
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * VARI/VARS 开关的**取值裁决**（2026-12-10 eraFL 首事件阻断的回归闸）。
 *
 * 守四件事：
 *
 * 1. `setting.json` 有该键 ⇒ 一律按文件值（显式 `false` 也必须尊重，不许代填）；
 * 2. 缺键 **且** 产物含 VARI/VARS ⇒ 代填开启，并给出一条带条数/行号的留痕；
 * 3. 缺键且产物零 VARI/VARS ⇒ 回落原版缺省 false（值不可观测），**留痕为空**；
 * 4. 探测只看**指令名**：`VARSET` 这种前缀相同的指令、`#DIMS VARS` 这种预处理行
 *    （产物里是 `__NULL__`）都不许命中 —— 后者是 eraSQC / eraAkumaMaid 的保留名冲突面，
 *    它们的结局是 `parse-allowlist` 降级（`ports/erasqc/NOTES.md` §3），与本开关无关。
 */
class ScopedVariableSwitchTest {

    // ------------------------------------------------------------------
    // 夹具
    // ------------------------------------------------------------------

    /** 最小可扫产物：statements 全部登记进语句池，指令面给一条 `_HALT`。 */
    private fun programOf(vararg stmts: Statement): Program {
        val b = CodeBuilder()
        b.declareFunction("main", 0, 0, stmts.size + 1)
        for (s in stmts) b.emit(Opcode.INPUTMOUSEKEY, b.statement(s), 0, SlotAddr.NONE, s.line)
        b.emit(Opcode._HALT, 0, 0, 0, 1)
        return b.build(0)
    }

    private fun vari(name: String, line: Int): Statement =
        InstructionStmt(FunctionCode.VARI, IntAsignArgument(name, intArrayOf(1), null), line, "VARI $name")

    private fun vars(name: String, line: Int): Statement =
        InstructionStmt(FunctionCode.VARS, StrAsignArgument(name, intArrayOf(1), null), line, "VARS $name")

    private fun setting(value: Boolean, declared: Boolean) =
        JsonSetting(useScopedVariableInstruction = value, useScopedVariableInstructionDeclared = declared)

    // ------------------------------------------------------------------
    // 1. 探测：只认 VARI / VARS 两条指令
    // ------------------------------------------------------------------

    @Test
    fun `产物零VARI时探测为空`() {
        val p = programOf(
            InstructionStmt(FunctionCode.PRINT, VoidArgument(), 3, "PRINTL"),
            // 前缀相同的另一条指令：不许命中
            InstructionStmt(FunctionCode.VARSET, VoidArgument(), 4, "VARSET"),
        )
        assertNull(ScopedVariableCorpusProbe.scan(p), "只有 VARSET/PRINT ⇒ 语料没用作用域变量")
    }

    @Test
    fun `产物含VARI时给出条数与首见行号`() {
        val p = programOf(
            InstructionStmt(FunctionCode.PRINT, VoidArgument(), 1, "PRINTL"),
            vari("CSV_NO", 42),
            vari("ITER_I", 50),
            vars("SCHOOL", 77),
        )
        val usage = assertNotNull(ScopedVariableCorpusProbe.scan(p), "三条声明必须被探测到")
        assertEquals(3, usage.count)
        assertEquals(42, usage.firstLine, "首见行号按语句池序的第一条")
        assertEquals("VARI", usage.firstName)
        assertTrue(usage.summary.contains("42"), "留痕文案带首见行号：${usage.summary}")
    }

    @Test
    fun `预处理行DIMS_VARS不算指令`() {
        // 预处理行在产物里是 __NULL__（SharpStmt），与内建命令 VARS 同名但不是那条指令。
        val sharp = SharpStmt(keyword = "DIMS", name = "VARS", line = 283, raw = "#DIMS VARS")
        val p = programOf(sharp)
        assertNull(
            ScopedVariableCorpusProbe.scan(p),
            "eraSQC/eraAkumaMaid 的 `#DIMS VARS` 不许把本开关翻面（那是 parse-allowlist 的结局）",
        )
    }

    @Test
    fun `指令名大小写不敏感`() {
        assertTrue(ScopedVariableCorpusProbe.isScopedVarDecl("VARI"))
        assertTrue(ScopedVariableCorpusProbe.isScopedVarDecl("vari"))
        assertTrue(ScopedVariableCorpusProbe.isScopedVarDecl("VARS"))
        assertFalse(ScopedVariableCorpusProbe.isScopedVarDecl("VARSET"))
        assertFalse(ScopedVariableCorpusProbe.isScopedVarDecl("CVARSET"))
        assertFalse(ScopedVariableCorpusProbe.isScopedVarDecl("__NULL__"))
    }

    // ------------------------------------------------------------------
    // 2. 裁决表
    // ------------------------------------------------------------------

    @Test
    fun `有该键时一律按文件值不信语料`() {
        val usage = ScopedVariableCorpusProbe.Usage(count = 1450, firstLine = 42, firstName = "VARI")
        val on = ScopedVariableSwitch.resolve(setting(value = true, declared = true), usage = null)
        assertEquals(true, on.enabled)
        assertEquals(ScopedVariableSwitch.SOURCE_SETTING_JSON, on.source)
        assertNull(on.notice, "作者自己写的值不需要留痕")

        // 显式 false + 语料在用 ⇒ 仍然尊重作者（原版在 PC 上同样会在 IdentifierDictionary.cs:624 拒绝）
        val off = ScopedVariableSwitch.resolve(setting(value = false, declared = true), usage)
        assertEquals(false, off.enabled, "显式 false 不许被语料代填越过")
        assertEquals(ScopedVariableSwitch.SOURCE_SETTING_JSON, off.source)
        assertNull(off.notice)
    }

    @Test
    fun `缺键且语料在用则代填并留痕`() {
        val usage = ScopedVariableCorpusProbe.Usage(count = 1450, firstLine = 42, firstName = "VARI")
        val r = ScopedVariableSwitch.resolve(setting(value = false, declared = false), usage)
        assertTrue(r.enabled, "eraFL 的 UPDATE.ERB:42 VARI 必须能执行")
        assertEquals(ScopedVariableSwitch.SOURCE_CORPUS, r.source)
        val notice = assertNotNull(r.notice, "代填不是静默：必须留一条痕")
        assertTrue(notice.contains("UseScopedVariableInstruction"), notice)
        assertTrue(notice.contains("1450"), "留痕带命中条数：$notice")
        assertTrue(notice.contains("42"), "留痕带首见行号：$notice")
    }

    @Test
    fun `缺键且语料不用则回落原版缺省且不留痕`() {
        val r = ScopedVariableSwitch.resolve(setting(value = false, declared = false), usage = null)
        assertFalse(r.enabled, "原版缺省 false（JSONConfigData.cs:13 无初值）")
        assertEquals(ScopedVariableSwitch.SOURCE_DEFAULT, r.source)
        assertNull(r.notice, "没翻面就不留痕（kotera 4.980 / eraav 这类零 VARI 语料逐字不变）")
    }
}
