package com.kotera.port.erbcc

import com.kotera.port.core.code.Program
import com.kotera.port.core.expr.IntLiteral
import com.kotera.port.core.loader.ProgramLoader
import com.kotera.port.core.stmt.ExpressionsArgument
import com.kotera.port.core.stmt.FunctionCode
import com.kotera.port.erbcc.compile.CorpusCompile
import com.kotera.port.erbcc.compile.ErbcArtifacts
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.copyTo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

/**
 * C 组回归（EA-C）：`ExpressionsArgument` 的「类型表长度 != 项表长度」不得让**编码期**崩溃。
 *
 * ## 缺陷现场
 *
 * eraAWT 全量编译 2394 文件 / 5606 切片、**0 解析失败**，落盘时抛
 * `ErbcEncodeException: ExpressionsArgument 的类型表与项表长度不一致`
 * （`ErbcWriter.kt:900` ← `record:732` ← `writeArgument:897` ← `stmtHead:1274`）。
 * 触发语句是**裸参** `INPUTMOUSEKEY`（eraAWT 三处，如
 * `ERB/05_SHOP_主要/05_SHOP_04_PCACT_01_QV_メイン.ERB:65`）。
 *
 * ## 为什么两个长度不一致形态都是上游合法 AST，不能靠解析期拒载掩盖
 *
 * - `ArgumentParser.cs:2277`：`INPUTMOUSEKEY_Instruction` 用 `GetNormalArgumentBuilder("I", 0)`
 *   ⇒ `minArg = 0`，空实参合法；
 * - `ArgumentBuilder.cs:60-73`：空实参通过；实参多于类型槽只 level-1 告警「参数过多」，
 *   且只把**类型检查**长度截到 `argumentTypeArray.Length`，实参列表原样保留；
 * - `ArgumentParser.cs:2512-2519`：`Expressions_ArgumentBuilder.CreateArgument` 直接
 *   `new ExpressionsArgument(argumentTypeArray, list)`；
 * - `ExpressionsArgument.cs:13-17`：构造器不校验两表长度；
 * - `Instraction.Child.cs:2283-2296`：执行侧显式判 `ArgumentArray.Count > 0`
 *   ⇒ 空实参是有意支持形态（默认不限时），拒载会让 eraAWT 直接掉这几条输入语句。
 *
 * ## 夹具
 *
 * `test/resources/erbc-encode/ERB/inputmousekey.erb`：三个函数覆盖 terms 数 0 / 1 / 2
 * 对 types 长度 1（见夹具头注释）。判据只钉**语义**：
 * - 落盘不再抛（[ErbcArtifacts.write] 成功、产物存在）；
 * - 真装载链读回后，三条 `INPUTMOUSEKEY` 的**非空表达式**保真（裸参无表达式 /
 *   一个实参 = 100 / 两个实参 = 0,1，不被截断）；
 * - 读回后 `types.size == terms.size`（`ErbcReader.kt:1180-1187` 按同一 count 读两表，
 *   自洽由解码器兜底，这里显式钉成机器事实）。
 *
 * 不断言 `types` 的具体长度/取值：类型槽只服务编码期，执行侧只消费 terms
 * （`StatementExecutor.kt:5428`），修复方在「按 terms 逐项取声明类型 / 缺位补 null」
 * 之间可自由选择，只要两表自洽且 terms 不丢。
 */
class ErbcEncodeInvariantTest {

    /** 把 resources 夹具复制到临时语料根（`ERB/` 子树，与真语料同形）。 */
    private fun copyFixture(corpus: Path) {
        val src = ErbcEncodeInvariantTest::class.java.getResource("/erbc-encode/ERB")
            ?: error("夹具缺失 /erbc-encode/ERB")
        val root = Path.of(src.toURI())
        val erbDir = corpus.resolve("ERB")
        Files.createDirectories(erbDir)
        Files.walk(root).use { s ->
            s.filter { Files.isRegularFile(it) }.forEach { f ->
                f.copyTo(erbDir.resolve(root.relativize(f)), overwrite = true)
            }
        }
    }

    /**
     * 编译夹具并落盘；返回内存 Program 与 `program.erbc` 路径。
     *
     * 落盘这一步正是缺陷现场（`ErbcArtifacts.kt:170` 调 `ErbcWriter.encodeIndexed`），
     * 修复前本函数直接抛 `ErbcEncodeException`，用例红。
     */
    private fun compileAndWrite(dir: Path): Pair<Program, Path> {
        val corpus = dir.resolve("corpus")
        copyFixture(corpus)
        val result = CorpusCompile.compile(corpus)
        assertTrue(result.ok, "合成夹具必须编译通过；失败 ${result.failures.size} 条: ${result.failures.take(5)}")
        val program = assertNotNull(result.program, "编译成功必须有内存 Program")
        val out = dir.resolve("out")
        ErbcArtifacts.write(
            outDir = out,
            program = program,
            corpusRoot = corpus,
            sourceFiles = result.sourceFiles,
            stats = result.stats,
            bootMetadata = result.bootMetadata,
        )
        return program to out.resolve("erbc.v1/program.erbc")
    }

    /** 池内全部 `INPUTMOUSEKEY` 语句的实参（`ArgType.EXPRESSIONS`）。 */
    private fun inputMouseKeyArgs(program: Program): List<ExpressionsArgument> =
        (0 until program.statementCount)
            .map { program.statement(it) }
            .filter { it.code == FunctionCode.INPUTMOUSEKEY }
            .map { it.args as ExpressionsArgument }

    // ------------------------------------------------------------------
    // 1) 编码期不再崩：缺陷现场直钉
    // ------------------------------------------------------------------

    @Test
    fun `类型表项表长度不一致的 INPUTMOUSEKEY 可以落盘`(@TempDir dir: Path) {
        val (program, artifact) = compileAndWrite(dir)
        assertTrue(Files.isRegularFile(artifact), "落盘产物缺失: $artifact")

        // 缺陷前提确实进了内存 AST：三个形态的 terms 数 = 0 / 1 / 2（types 恒为 1 槽）
        val termsSizes = inputMouseKeyArgs(program).map { it.terms.size }.sorted()
        assertEquals(
            listOf(0, 1, 2),
            termsSizes,
            "夹具应产生 terms 数 0/1/2 三条 INPUTMOUSEKEY（裸参形态是 eraAWT 真实触发点）",
        )
    }

    // ------------------------------------------------------------------
    // 2) 真装载链读回：实参保真 + 两表自洽
    // ------------------------------------------------------------------

    @Test
    fun `装载链读回后 INPUTMOUSEKEY 实参保真且两表自洽`(@TempDir dir: Path) {
        val (_, artifact) = compileAndWrite(dir)
        val loaded = ProgramLoader.loadFile(artifact)
        val args = inputMouseKeyArgs(loaded)
        assertEquals(3, args.size, "读回后应有三条 INPUTMOUSEKEY，实为 ${args.size}")

        // 两表自洽：读侧按同一 count 读两表，成功解码即等价；显式断言让契约成机器事实。
        for (a in args) {
            assertEquals(
                a.terms.size,
                a.types.size,
                "读回后 types/terms 长度必须一致（terms 数 ${a.terms.size}）",
            )
        }

        // 非空表达式保真：裸参 0 条 / 一个实参 [100] / 两个实参 [0, 1]，不允许被截断。
        val nonNullByIdx = args
            .sortedBy { it.terms.size }
            .map { a -> a.terms.filterNotNull().map { (it as IntLiteral).value } }
        assertEquals(
            listOf(emptyList<Long>(), listOf(100L), listOf(0L, 1L)),
            nonNullByIdx,
            "读回后的实参值必须与源语句一致（裸参无表达式、一个实参 100、两个实参 0,1）",
        )
    }
}
