package com.kotera.port.core.debug

import com.kotera.port.core.code.Assembler
import com.kotera.port.core.code.Program
import com.kotera.port.core.code.VmConfig
import com.kotera.port.core.err.CodeEE
import com.kotera.port.core.expr.StrLiteral
import com.kotera.port.core.proc.FuncMeta
import com.kotera.port.core.proc.FunctionTable
import com.kotera.port.core.proc.ProcessRuntime
import com.kotera.port.core.stmt.ExpressionArgument
import com.kotera.port.core.stmt.FunctionCode
import com.kotera.port.core.stmt.InstructionStmt
import com.kotera.port.core.stmt.Statement
import com.kotera.port.core.vars.VariableStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `ErrorSnapshot.site.file` 不该恒 null（DEBUG-API v1 P2）。
 *
 * 三条通道：① 运行期 CodeEE 自带的 `scriptFile`（抛点帧已盖章）；② 无异常离栈镜像时用
 * CodeEE 自身的 `funcName` / `line` / `pc` / `scriptFile` 构造 site；③ 什么位置都没有时 site = null，
 * 且不抛。
 */
class ErrorSnapshotFileTest {

    private fun runtime(
        program: Program,
        metas: List<FuncMeta> = listOf(FuncMeta(index = 0, key = "MAIN", name = "MAIN")),
        sourceFileOf: ((String) -> String?)? = null,
    ): ProcessRuntime = ProcessRuntime(
        program,
        VariableStore(),
        FunctionTable(metas),
        VmConfig(),
        sourceFileOf = sourceFileOf,
    )

    private fun throwStmt(text: String): Statement =
        InstructionStmt(FunctionCode.THROW, ExpressionArgument(StrLiteral(text)), 1, "THROW")

    @Test
    fun `运行期 CodeEE 的源文件进入快照 site`() {
        val rt = runtime(
            Assembler.assemble(
                """
                .func MAIN slots=1
                  THROW stmt#0
                  _HALT
                """.trimIndent(),
                statements = listOf(throwStmt("boom")),
            ),
            metas = listOf(FuncMeta(index = 0, key = "MAIN", name = "MAIN", position = "ERB/MAIN.ERB:2")),
        )
        val e = assertFailsWith<CodeEE> { rt.execute() }
        // 前置：语句层盖章后异常自带文件维度。
        assertEquals("ERB/MAIN.ERB", e.scriptFile)

        val snapshot = rt.errorSnapshot(e)
        assertEquals("ERB/MAIN.ERB", snapshot.site?.file, "site.file 不许恒 null")
        assertEquals("boom", snapshot.message)
    }

    @Test
    fun `无帧时用 CodeEE 自带位置构造 site`() {
        val rt = runtime(Assembler.assemble("_HALT"))
        val e = CodeEE("x", funcName = "F", line = 3, pc = 7, scriptFile = "ERB/X.ERB")

        val snapshot = rt.errorSnapshot(e)
        val site = assertNotNull(snapshot.site, "无异常离栈镜像也不许丢掉 CodeEE 自带的位置")
        assertEquals("ERB/X.ERB", site.file)
        assertEquals(3, site.line)
        assertEquals("F", site.function)
        assertEquals(7, site.pc)
        assertTrue(snapshot.frames.isEmpty(), "无帧时位置链为空，但 site 仍有值")
    }

    @Test
    fun `无任何位置时 site 为 null 且不抛`() {
        val rt = runtime(Assembler.assemble("_HALT"))

        assertNull(rt.errorSnapshot(CodeEE("x")).site, "CodeEE 无位置 ⇒ site = null")
        assertNull(rt.errorSnapshot(IllegalStateException("boom")).site, "非 CodeEE 且无帧 ⇒ site = null")
    }
}
