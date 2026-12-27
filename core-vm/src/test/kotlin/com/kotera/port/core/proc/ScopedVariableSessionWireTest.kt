package com.kotera.port.core.proc

import com.kotera.port.core.code.Program
import com.kotera.port.core.compile.ErbProgramCompiler
import com.kotera.port.core.compile.FuncSig
import com.kotera.port.core.config.JsonSetting
import com.kotera.port.core.config.ScopedVariableSwitch
import com.kotera.port.core.lexer.LineKind
import com.kotera.port.core.lexer.LogicalLine
import com.kotera.port.core.loader.BootMetadata
import com.kotera.port.core.stmt.LineParser
import com.kotera.port.core.stmt.SymbolTable
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

/**
 * [GameSession] 的 UseScopedVariableInstruction **接线**回归（2026-12-10 eraFL 首事件阻断）。
 *
 * 判据取的是**运行期真正消费的那一份** `runtime.execContext.config`，不是中间变量：
 * eraFL 的实测阻断是 `StatementExecutor.execVarDecl` 读 `ctx.config.useScopedVariableInstruction`
 * 抛「VARI/VARS 在当前设置中不可用（UPDATE 行42）」，所以这里必须钉到同一个字段。
 *
 * 三个方向：
 *
 * 1. 游戏目录**没有** `setting.json`（= Android 出包链现状）而语料含 `VARI` ⇒ 打开并留痕；
 * 2. 语料含 `VARI`、`setting.json` **显式 false** ⇒ 尊重作者，保持关闭、不留痕；
 * 3. 语料**零** VARI/VARS、无 `setting.json` ⇒ 原版缺省 false、不留痕（kotera/eraav 零变化）。
 */
class ScopedVariableSessionWireTest {

    private data class Fixture(val program: Program, val metadata: BootMetadata)

    /** @param body @SYSTEM_TITLE 的正文行（行号从 2 起）。 */
    private fun fixture(vararg body: String): Fixture {
        val parser = LineParser(SymbolTable())
        val lines = ArrayList<LogicalLine>()
        lines += LogicalLine(LineKind.FUNCTION_LABEL, "TEST.ERB", 1, "@SYSTEM_TITLE")
        body.forEachIndexed { i, text -> lines += LogicalLine(LineKind.CODE, "TEST.ERB", i + 2, text) }
        val statements = lines.mapNotNull { parser.parseLogicalLine(it) }
        val compiler = ErbProgramCompiler()
        val function = compiler.compileFunction(FuncSig("SYSTEM_TITLE"), statements, setOf("SYSTEM_TITLE"))
        val program = compiler.build("SYSTEM_TITLE")
        val metadata = BootMetadata(
            labels = emptyMap(),
            dataSections = emptyMap(),
            globalDims = emptyList(),
            privateDims = emptyList(),
            functions = listOf(
                FuncMeta(
                    index = function.index,
                    key = "SYSTEM_TITLE",
                    name = "SYSTEM_TITLE",
                    defIndex = 0,
                    position = "TEST.ERB:1",
                ),
            ),
            fileByKey = emptyMap(),
        )
        return Fixture(program, metadata)
    }

    private fun session(dir: Path, f: Fixture): GameSession = GameSession(
        gameRoot = dir,
        program = f.program,
        metadata = f.metadata,
        consoleWidth = 199,
        randSeed = 20260226L,
    )

    @Test
    fun `缺 setting_json 且语料用 VARI 时装配期打开并留痕`(@TempDir dir: Path) {
        val f = fixture("VARI CSV_NO", "PRINTL 1")
        val s = session(dir, f)
        try {
            assertTrue(
                s.runtime.execContext.config.useScopedVariableInstruction,
                "eraFL 形态：包里没有 setting.json 但语料用了 VARI ⇒ 不许再报「不可用」",
            )
            assertEquals(ScopedVariableSwitch.SOURCE_CORPUS, s.scopedVarSource)
            assertEquals(1, s.scopedVariableNotices.size, "代填必须有痕：${s.scopedVariableNotices}")
            assertTrue(
                s.scopedVariableNotices.single().contains("UseScopedVariableInstruction"),
                s.scopedVariableNotices.single(),
            )
        } finally {
            s.close()
        }
    }

    @Test
    fun `setting_json 显式 false 时按作者关掉且不留痕`(@TempDir dir: Path) {
        dir.resolve(JsonSetting.FILE_NAME).writeText(
            """{"UseButtonFocusBackgroundColor":false,"UseNewRandom":false,"UseScopedVariableInstruction":false}""",
        )
        val f = fixture("VARI CSV_NO", "PRINTL 1")
        val s = session(dir, f)
        try {
            assertFalse(
                s.runtime.execContext.config.useScopedVariableInstruction,
                "显式 false 是作者表态，语料自适应不许越过（原版 IdentifierDictionary.cs:624 同样会拒）",
            )
            assertEquals(ScopedVariableSwitch.SOURCE_SETTING_JSON, s.scopedVarSource)
            assertEquals(emptyList(), s.scopedVariableNotices)
        } finally {
            s.close()
        }
    }

    @Test
    fun `setting_json 显式 true 时按作者打开`(@TempDir dir: Path) {
        dir.resolve(JsonSetting.FILE_NAME).writeText(
            """{"UseButtonFocusBackgroundColor":false,"UseNewRandom":false,"UseScopedVariableInstruction":true}""",
        )
        // 语料里故意不放 VARI：取值只认文件，与语料无关。
        val s = session(dir, fixture("PRINTL 1"))
        try {
            assertTrue(s.runtime.execContext.config.useScopedVariableInstruction, "eraFL 原包 setting.json 原文")
            assertEquals(ScopedVariableSwitch.SOURCE_SETTING_JSON, s.scopedVarSource)
            assertEquals(emptyList(), s.scopedVariableNotices)
        } finally {
            s.close()
        }
    }

    @Test
    fun `零 VARI 语料与无 setting_json 时保持原版缺省`(@TempDir dir: Path) {
        val s = session(dir, fixture("PRINTL 1"))
        try {
            assertFalse(
                s.runtime.execContext.config.useScopedVariableInstruction,
                "kotera 4.980 / eraav 这类语料：值与改动前逐字相同",
            )
            assertEquals(ScopedVariableSwitch.SOURCE_DEFAULT, s.scopedVarSource)
            assertEquals(emptyList(), s.scopedVariableNotices)
        } finally {
            s.close()
        }
    }
}
