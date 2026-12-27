package com.kotera.port.core.vars

import com.kotera.port.core.fn.ColorNames
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 装载期折叠面的**权威清单对拍**（2026-12-14 STRLENS 事故的结构性收口）。
 *
 * `specs/foldable-functions.tsv` 从原版 `FunctionMethodCreator.cs` 的
 * `CanRestructure = true` + 注册表生成，是本仓唯一一份「哪些函数该接」的清单。
 * Kotlin 侧本测试、Rust 侧 `fold_spec_coverage` 都读**同一份文件**：
 * - `supported` 行必须在本侧折叠器里真能折出值（不是只把名字写进表就算数）；
 * - `spec-gap` 行必须折不出（显式登记规范缺口，不许悄悄「碰巧支持」或漏登记）。
 *
 * 任何一侧漏接/多接一支，或有人改了清单却没同步实现，这里必红 —— 不再靠逐语料补丁发现。
 */
class FoldSpecCoverageTest {

    private fun repoRoot(): Path {
        var dir: Path = Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize()
        while (true) {
            if (Files.isRegularFile(dir.resolve("specs/foldable-functions.tsv"))) return dir
            val parent = dir.parent ?: error(
                "找不到仓库根（从 ${System.getProperty("user.dir")} 向上未发现 specs/foldable-functions.tsv）",
            )
            dir = parent
        }
    }

    private data class Entry(val name: String, val ret: String, val status: String)

    private fun spec(): List<Entry> = Files.readAllLines(repoRoot().resolve("specs/foldable-functions.tsv"))
        .filter { it.isNotBlank() && !it.startsWith('#') }
        .map { line ->
            val c = line.split('\t')
            check(c.size >= 3) { "清单行必须至少三列：$line" }
            Entry(c[0], c[1], c[2])
        }

    private fun folder(): DimFunctionFolder = DimFunctionFolders.pureStatic(
        varSizes = mapOf("CFLAG" to longArrayOf(100, 200)),
        keywordTables = mapOf("TALENT" to mapOf("人类" to 190)),
        consoleWidth = 199,
        configColors = ConfigColors(0xC0C0C0, 0x000000, 0xFFFF00),
        langCodepage = 932,
    )

    private fun probe(name: String): Pair<List<DimFoldArg>, Boolean> = when (name) {
        "VARSIZE" -> listOf(DimFoldArg.StrArg("CFLAG")) to false
        "POWER" -> listOf(DimFoldArg.IntArg(2), DimFoldArg.IntArg(10)) to false
        "COLOR_FROMNAME" -> listOf(DimFoldArg.StrArg("dimgray")) to false
        "GETNUM" -> listOf(DimFoldArg.IdentArg("TALENT"), DimFoldArg.StrArg("人类")) to false
        "STRLENS" -> listOf(DimFoldArg.StrArg("abc")) to false
        "STRLENSU" -> listOf(DimFoldArg.StrArg("abc")) to false
        "GETDEFCOLOR", "GETDEFBGCOLOR", "GETFOCUSCOLOR" -> emptyList<DimFoldArg>() to false
        "UNICODE" -> listOf(DimFoldArg.IntArg(65)) to true
        "GETLINESTR" -> listOf(DimFoldArg.StrArg("=")) to true
        else -> emptyList<DimFoldArg>() to false // spec-gap：任何实参形态都应折不出
    }

    @Test
    fun every_supported_function_folds_and_every_gap_does_not() {
        val f = folder()
        val entries = spec()
        assertTrue(entries.isNotEmpty())
        val supported = entries.filter { it.status == "supported" }
        assertEquals(11, supported.size, "移植侧当前接 9 支 int + 2 支 str；清单变动必须同步本测试")
        for (e in entries) {
            val (args, isStr) = probe(e.name)
            val got = if (isStr) f.foldStr(e.name, args) else f.foldInt(e.name, args)?.toString()
            if (e.status == "supported") {
                assertNotNull(got, "${e.name} 在清单里是 supported，但折叠器折不出")
                assertEquals(e.ret, if (isStr) "str" else "int", "${e.name} 的返回类型与清单不符")
            } else {
                assertNull(got, "${e.name} 在清单里是 spec-gap，折叠器却接了（清单漏登记）")
            }
        }
    }

    /**
     * 嵌套可折实参（`STRLENS(GETLINESTR("="))`，eramegaten 两处现场）：
     * 实参先折成 `SingleStrTerm` 再喂 STRLENS，与 Rust `IntParser::string_arg` 同值。
     * 这条原来在 Rust 腿折不出 ⇒ 私有 `#DIM L_MAX_LINE` 整条被静默丢。
     */
    @Test
    fun nested_foldable_string_arg_folds_to_199() {
        val cfg = DimParseConfig().withPureStaticDimFolders(consoleWidth = 199)
        assertEquals(199L, DimParser.evalDimExpr("STRLENS(GETLINESTR(\"=\"))", cfg))
    }

    /** 色名表同样是「一处数据、两侧读取」：Rust `include_str!` 这个文件，Kotlin 本测试对拍。 */
    @Test
    fun color_names_spec_matches_kotlin_authority() {
        val rows = Files.readAllLines(repoRoot().resolve("specs/color-names.tsv"))
            .filter { it.isNotBlank() && !it.startsWith('#') }
            .map { it.split('\t') }
        assertEquals(140, rows.size, "色名表必须是 140 项（ColorNames.SIZE）")
        assertEquals(ColorNames.BY_NAME.size, rows.size)
        // eraTW 红线重钉的依据：0x44000000 + dimgray(0x696969)。两腿共用同一张表。
        assertEquals(0x696969L, folder().foldInt("COLOR_FROMNAME", listOf(DimFoldArg.StrArg("dimgray"))))
        for (row in rows) {
            check(row.size == 2) { "色名表行必须两列：$row" }
            assertEquals(
                java.lang.Long.parseLong(row[1], 16).toInt(),
                ColorNames.BY_NAME.getValue(row[0]),
                "色名 ${row[0]} 与 ColorNames.kt 权威表不一致",
            )
        }
    }
}
