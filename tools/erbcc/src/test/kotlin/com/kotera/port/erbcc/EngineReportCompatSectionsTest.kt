package com.kotera.port.erbcc

import com.kotera.port.core.compat.CapabilityEntry
import com.kotera.port.core.compat.CapabilityStatus
import com.kotera.port.core.compat.EngineCapabilities
import com.kotera.port.core.expr.OperandType
import com.kotera.port.core.fn.BuiltinMethod
import com.kotera.port.core.fn.BuiltinRegistry
import com.kotera.port.erbcc.compile.CompileFailure
import com.kotera.port.erbcc.compile.FailLineSource
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.io.path.copyTo
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

/**
 * `--engine-report` 扩展段（`unsupported` / `nativeFunctions`）与 `--engine-report-md` 的判据。
 *
 * 覆盖 lane-08 的四条验收面：
 *
 * 1. **JSON 形状**：两段逐字段（category/detail、status/basis）+ 计数与数组条数一致；
 * 2. **旧消费者兼容**：旧字段名与顺序逐字不变、扩展段只追加在尾、扩展为空时仍写空数组
 *    （消费者不必区分「缺字段」与「零缺口」）；
 * 3. **空报告**：零数据时两段为空数组而不是整段缺失；
 * 4. **markdown 渲染同步**：同一份 [EngineReport] 渲染出三组不支持面 + 原生函数表，空段写「（无）」。
 *
 * 定性口径（为什么 available/host/missing 这样分）见 [EngineReportNativeStatus] 的 KDoc；
 * 本文件只钉「代码按该口径判决」，不重复解释语义。
 */
class EngineReportCompatSectionsTest {

    // ==================================================================
    // 1) 装配单点：unsupported 三态分类 + 同位置去重
    // ==================================================================

    @Test
    fun `unsupported 分类为命令、函数、构造且同位置命令行优先`() {
        val rows = EngineReportCompat.unsupported(
            unknownCommands = listOf(EngineReportRow("SETBGIMAGE", "ERB/snake_only.erb", 2)),
            unknownFunctions = listOf(EngineReportRow("SQL_CONNECT", "", 8)),
            failures = listOf(
                // 与命令行同 file:line（0 基 1 = 1 基 2）：构造行必须被去重，否则缺口计数翻倍。
                CompileFailure(
                    "ERB/snake_only.erb",
                    1,
                    "SETBGIMAGE 切片含解析失败行（函数不可用）",
                    FailLineSource.SLICE_HEAD,
                ),
                // 独立位置的构造失败：保留，行号转 1 基展示口径（0 基 4 → 5）。
                CompileFailure("ERB/broken.erb", 4, "词法错误 未闭合字符串", FailLineSource.LEX_ERROR),
            ),
        )
        assertEquals(3, rows.size, "1 命令 + 1 函数 + 1 构造（同位置那条被去重）：$rows")
        assertEquals(EngineReportCategory.COMMAND, rows[0].category)
        assertEquals("SETBGIMAGE", rows[0].name)
        assertEquals(2, rows[0].line)
        assertEquals("", rows[0].detail, "命令类 detail 恒空串")
        assertEquals(EngineReportCategory.FUNCTION, rows[1].category)
        assertEquals("SQL_CONNECT", rows[1].name)
        assertEquals(8, rows[1].line)
        assertEquals(EngineReportCategory.CONSTRUCT, rows[2].category)
        assertEquals("词法错误 未闭合字符串", rows[2].name, "构造类 name = 失败正文")
        assertEquals(5, rows[2].line, "构造类行号 = displayLine（1 基展示口径）")
        assertEquals(FailLineSource.LEX_ERROR, rows[2].detail, "构造类 detail = 行号来源标注")
    }

    // ==================================================================
    // 2) 装配单点：nativeFunctions 三态定性（真实现 / 占位 / 不认识）
    // ==================================================================

    @Test
    fun `nativeFunctions 按注册表定性为可用、宿主、缺失`() {
        // 三态用**可注入的独立注册表**造：全局注册表的占位名单随能力面实装演进而变空
        // （实测 2026-12-01：331 个名字 / 0 个占位），不能当恒真夹具；registry 参数本就
        // 为「定向单测不依赖全局注册表偶然内容」而开，这里正好把三态解耦。
        val registry = BuiltinRegistry()
        registry.register(BuiltinMethod("REAL_IMPL_PROBE", OperandType.INT, 0, 1))
        registry.registerUnimplemented("PLACEHOLDER_PROBE", OperandType.INT, 0, 4)

        val rows = EngineReportCompat.nativeFunctions(
            listOf(
                EngineReportRow("real_impl_probe", "", 8),
                EngineReportRow("placeholder_probe", "", 9),
                EngineReportRow("TR_NOT_A_BUILTIN", "", 10),
            ),
            registry,
        )
        assertEquals(
            listOf(
                EngineReportNativeStatus.AVAILABLE,
                EngineReportNativeStatus.HOST,
                EngineReportNativeStatus.MISSING,
            ),
            rows.map { it.status },
            "状态必须严格按「真实现 → 占位 → 未注册」三档判定：$rows",
        )
        assertEquals(
            listOf(
                EngineReportNativeBasis.IMPLEMENTED,
                EngineReportNativeBasis.PLACEHOLDER,
                EngineReportNativeBasis.UNREGISTERED,
            ),
            rows.map { it.basis },
            "依据与状态必须一一对应：$rows",
        )
        assertEquals("REAL_IMPL_PROBE", rows[0].name, "名字必须大写归一到注册表口径")
        assertEquals("", rows[0].file, "函数缺口无源文件维度，file 恒空串")
    }

    // ==================================================================
    // 2b) 能力面四轴（SCHEMA-CONTRACT §5 的报告侧过滤约定）
    // ==================================================================

    @Test
    fun `能力面 MISSING 与 TODO 进 unsupported 且 HOST 进 nativeFunctions`() {
        val caps = EngineCapabilities(
            commands = mapOf(
                "STOPBGM" to CapabilityEntry(CapabilityStatus.MISSING, "reference/v24/FunctionIdentifier.cs（零命中）"),
                "PLAYBGM" to CapabilityEntry(CapabilityStatus.SUPPORTED, "reference/snake/FunctionIdentifier.cs:429"),
            ),
            syntaxExtensions = mapOf(
                "IM" to CapabilityEntry(CapabilityStatus.TODO, "reference/四树（待取证）"),
            ),
            variableReservations = mapOf(
                "LOCALF" to CapabilityEntry(CapabilityStatus.RESERVED, "reference/snake/VariableDescriptor.cs:154"),
                "ARGF" to CapabilityEntry(CapabilityStatus.FREE, "reference/v24（零命中）"),
            ),
            nativeFunctions = mapOf(
                "TR_HOST" to CapabilityEntry(CapabilityStatus.HOST, "reference/anchor-host.cs:7"),
                "TR_MISSING" to CapabilityEntry(CapabilityStatus.MISSING, "reference/anchor-missing.cs:9"),
            ),
        )
        val rows = EngineReportCompat.unsupported(
            unknownCommands = emptyList(),
            unknownFunctions = emptyList(),
            failures = emptyList(),
            capabilities = caps,
        )
        // 轴序 commands → syntax_extensions → native_functions，轴内按名字排序；
        // SUPPORTED（PLAYBGM）与变量保留名轴（RESERVED/FREE）都不是缺口，不进报告。
        assertEquals(
            listOf("STOPBGM", "IM", "TR_MISSING"),
            rows.map { it.name },
            "只收 MISSING/TODO 且按轴序/名字排序：$rows",
        )
        assertEquals(
            listOf(EngineReportCategory.COMMAND, EngineReportCategory.SYNTAX, EngineReportCategory.NATIVE),
            rows.map { it.category },
        )
        assertEquals(EngineReportCompat.NO_SOURCE_LINE, rows[0].line, "能力面行无源位置：line = -1")
        assertEquals("", rows[0].file, "能力面行无源文件：file = 空串")
        assertEquals("reference/v24/FunctionIdentifier.cs（零命中）", rows[0].detail, "detail = 证据锚原文")

        val nativeRows = EngineReportCompat.nativeFunctions(emptyList(), capabilities = caps)
        assertEquals(1, nativeRows.size, "只有 HOST 进 nativeFunctions：$nativeRows")
        val host = nativeRows.single()
        assertEquals("TR_HOST", host.name)
        assertEquals(EngineReportNativeStatus.HOST, host.status)
        assertEquals(EngineReportNativeBasis.CAPABILITY_HOST, host.basis)
        assertEquals("reference/anchor-host.cs:7", host.anchor, "anchor 原文透传做证据")
        assertEquals(EngineReportCompat.NO_SOURCE_LINE, host.line)
    }

    @Test
    fun `能力面与语料同名的缺口不重复出条目`() {
        val caps = EngineCapabilities(
            commands = mapOf(
                "SETBGIMAGE" to CapabilityEntry(CapabilityStatus.MISSING, "reference/anchor.cs:3"),
            ),
            nativeFunctions = mapOf(
                "SQL_CONNECT" to CapabilityEntry(CapabilityStatus.HOST, "reference/host.cs:5"),
            ),
        )
        val rows = EngineReportCompat.unsupported(
            unknownCommands = listOf(EngineReportRow("SETBGIMAGE", "ERB/snake_only.erb", 2)),
            unknownFunctions = listOf(EngineReportRow("SQL_CONNECT", "", 8)),
            failures = emptyList(),
            capabilities = caps,
        )
        assertEquals(2, rows.size, "语料行已覆盖同名能力面缺口，不重复出（避免缺口计数翻倍）：$rows")
        assertEquals(listOf("SETBGIMAGE", "SQL_CONNECT"), rows.map { it.name })
        // nativeFunctions：能力面 HOST 行优先（带锚），同名的语料驱动行不再重复出。
        val nativeRows = EngineReportCompat.nativeFunctions(
            listOf(EngineReportRow("SQL_CONNECT", "", 8)),
            capabilities = caps,
        )
        assertEquals(1, nativeRows.size, "能力面已覆盖的名字不重复出语料行：$nativeRows")
        assertEquals(EngineReportNativeBasis.CAPABILITY_HOST, nativeRows.single().basis)
        assertEquals("reference/host.cs:5", nativeRows.single().anchor)
    }

    // ==================================================================
    // 3) JSON 形状：两段逐字段 + 计数一致
    // ==================================================================

    @Test
    fun `报告 JSON 扩展段逐字段与计数一致`(@TempDir dir: Path) {
        val report = EngineReport(
            profile = "v24_1824",
            engine = "v24",
            version = "1824+v24",
            corpusRoot = Path("C:/game/root").toAbsolutePath().normalize(),
            files = 2,
            compiled = 2,
            parseFailures = 1,
            unknownCommands = listOf(EngineReportRow("SETBGIMAGE", "ERB/snake_only.erb", 2)),
            unknownFunctions = listOf(EngineReportRow("SQL_CONNECT", "", 8)),
            unsupported = EngineReportCompat.unsupported(
                unknownCommands = listOf(EngineReportRow("SETBGIMAGE", "ERB/snake_only.erb", 2)),
                unknownFunctions = listOf(EngineReportRow("SQL_CONNECT", "", 8)),
                failures = listOf(
                    CompileFailure("ERB/broken.erb", 0, "坏构造", FailLineSource.PARSE_EXCEPTION),
                ),
            ),
            nativeFunctions = EngineReportCompat.nativeFunctions(
                listOf(EngineReportRow("SQL_CONNECT", "", 8), EngineReportRow("TR_MISSING", "", 3)),
            ),
        )
        val out = dir.resolve("report.json")
        report.writeJson(out)
        val json = out.readText()
        assertTrue(
            "\"unsupported\": 3, \"nativeFunctions\": 2}" in json,
            "counts 扩展两项必须与数组实际条数一致：\n$json",
        )
        assertTrue(
            "{\"name\": \"SETBGIMAGE\", \"file\": \"ERB/snake_only.erb\", \"line\": 2, " +
                "\"category\": \"command\", \"detail\": \"\"}" in json,
            "unsupported 命令行形状 name/file/line/category/detail：\n$json",
        )
        assertTrue(
            "{\"name\": \"坏构造\", \"file\": \"ERB/broken.erb\", \"line\": 1, " +
                "\"category\": \"construct\", \"detail\": \"解析异常.line(0基)\"}" in json,
            "unsupported 构造行形状（行号 1 基、detail 带行号来源）：\n$json",
        )
        assertTrue(
            "{\"name\": \"SQL_CONNECT\", \"file\": \"\", \"line\": 8, " +
                "\"status\": \"available\", \"basis\": \"registry-implemented\", " +
                "\"anchor\": \"\"}" in json,
            "nativeFunctions available 行形状（语料驱动行 anchor 空）：\n$json",
        )
        assertTrue(
            "{\"name\": \"TR_MISSING\", \"file\": \"\", \"line\": 3, " +
                "\"status\": \"missing\", \"basis\": \"registry-unregistered\", " +
                "\"anchor\": \"\"}" in json,
            "nativeFunctions missing 行形状：\n$json",
        )
    }

    // ==================================================================
    // 4) 旧消费者兼容：扩展为空时旧字段与顺序逐字不变
    // ==================================================================

    @Test
    fun `扩展段为空时旧字段与顺序逐字保留`(@TempDir dir: Path) {
        val report = EngineReport(
            profile = "snake_4981",
            engine = "snake",
            version = "4.981",
            corpusRoot = Path("C:/corpus").toAbsolutePath().normalize(),
            files = 2,
            compiled = 2,
            parseFailures = 1,
            unknownCommands = listOf(EngineReportRow("FOO", "ERB\\back.erb", 7)),
            unknownFunctions = emptyList(),
        )
        val out = dir.resolve("legacy.json")
        report.writeJson(out)
        val json = out.readText()
        // schema:1 与 profile/engine/version/corpus 的字段序：老渲染器按位置读也不会错位。
        assertTrue(json.startsWith("{\n  \"schema\": 1,\n  \"profile\": \"snake_4981\",\n"), "头部字段序：\n$json")
        assertTrue(
            "\"counts\": {\"files\": 2, \"compiled\": 2, \"parseFailures\": 1, " +
                "\"unknownCommands\": 1, \"unknownFunctions\": 0," in json,
            "counts 旧五项原顺序原字段名（扩展只追加在尾）：\n$json",
        )
        assertTrue(
            "{\"name\": \"FOO\", \"file\": \"ERB/back.erb\", \"line\": 7}" in json,
            "旧 unknown 行形状与正斜杠归一逐字不变：\n$json",
        )
        assertTrue("\"unsupported\": []" in json, "扩展为空也写空数组：\n$json")
        assertTrue("\"nativeFunctions\": []" in json, "扩展为空也写空数组：\n$json")
    }

    // ==================================================================
    // 5) 空报告
    // ==================================================================

    @Test
    fun `零数据报告两段为空数组`(@TempDir dir: Path) {
        val report = EngineReport(
            profile = "snake_4981",
            engine = "snake",
            version = "4.981",
            corpusRoot = Path("C:/corpus").toAbsolutePath().normalize(),
            files = 0,
            compiled = 0,
            parseFailures = 0,
            unknownCommands = emptyList(),
            unknownFunctions = emptyList(),
        )
        val out = dir.resolve("empty.json")
        report.writeJson(out)
        val json = out.readText()
        assertTrue("\"unsupported\": 0, \"nativeFunctions\": 0}" in json, "空报告计数：\n$json")
        assertTrue("\"unsupported\": []" in json, "空 unsupported 数组：\n$json")
        assertTrue("\"nativeFunctions\": []" in json, "空 nativeFunctions 数组：\n$json")
    }

    // ==================================================================
    // 6) markdown 渲染同步：段序、空段「（无）」、状态分布
    // ==================================================================

    @Test
    fun `markdown 渲染三段俱全且空段写无`() {
        val report = EngineReport(
            profile = "v24_1824",
            engine = "v24",
            version = "1824+v24",
            corpusRoot = Path("C:/corpus").toAbsolutePath().normalize(),
            files = 3,
            compiled = 2,
            parseFailures = 1,
            unknownCommands = listOf(EngineReportRow("SETBGIMAGE", "ERB/snake_only.erb", 2)),
            unknownFunctions = listOf(EngineReportRow("TR_MISSING", "", 8)),
            unsupported = EngineReportCompat.unsupported(
                unknownCommands = listOf(EngineReportRow("SETBGIMAGE", "ERB/snake_only.erb", 2)),
                unknownFunctions = listOf(EngineReportRow("TR_MISSING", "", 8)),
                failures = emptyList(),
            ),
            nativeFunctions = EngineReportCompat.nativeFunctions(listOf(EngineReportRow("TR_MISSING", "", 8))),
        )
        val md = EngineReportMarkdown.render(report)
        assertTrue(md.startsWith("# 引擎兼容性报告\n"), "标题在最前：\n$md")
        assertTrue("# 引擎兼容性报告" in md && "## 编译读数" in md, "总览段：\n$md")
        assertTrue("## 不支持面（unsupported）" in md, "不支持面段：\n$md")
        assertTrue("命令 1 条 / 函数 1 条 / 构造 0 条。" in md, "类别汇总行：\n$md")
        assertTrue("### 命令（command）：1 条" in md, "命令组：\n$md")
        assertTrue("| SETBGIMAGE | ERB/snake_only.erb:2 | — |" in md, "命令行表格（末列证据/行号来源）：\n$md")
        assertTrue("### 函数面（function）：1 条" in md, "函数组：\n$md")
        assertTrue("### 构造/解析（construct）：0 条" in md, "构造组恒在：\n$md")
        assertTrue("（无）" in md, "空组必须写（无）而不是省略整节：\n$md")
        assertTrue("## 原生函数（nativeFunctions）：1 条" in md, "原生函数段：\n$md")
        assertTrue(
            "| TR_MISSING | missing | registry-unregistered | 行 8 | — |" in md,
            "原生函数表行（无源文件维度时位置退化成 行 N；语料驱动行证据空）：\n$md",
        )
        assertTrue("状态分布：available 0 / host 0 / missing 1。" in md, "状态分布行：\n$md")
        assertTrue(md.endsWith("\n"), "渲染文本以换行结尾：\n$md")

        // 空报告：三段标题都在、表格处给（无）——「零缺口」不能和「渲染器漏段」混同。
        val empty = EngineReportMarkdown.render(
            EngineReport(
                profile = "snake_4981", engine = "snake", version = "4.981",
                corpusRoot = Path("C:/corpus").toAbsolutePath().normalize(),
                files = 0, compiled = 0, parseFailures = 0,
                unknownCommands = emptyList(), unknownFunctions = emptyList(),
            ),
        )
        assertTrue("## 不支持面（unsupported）" in empty, "空报告也有不支持面段：\n$empty")
        assertTrue("### 命令（command）：0 条" in empty, "空报告命令组：\n$empty")
        assertTrue("## 原生函数（nativeFunctions）：0 条" in empty, "空报告原生函数段：\n$empty")
        assertTrue("（无）" in empty, "空报告写（无）：\n$empty")
    }

    // ==================================================================
    // 7) CLI 端到端：--engine-report-md 与 JSON 同源（v24 档 × 表达式位被裁内建）
    // ==================================================================

    private fun copyFixture(corpus: Path) {
        val src = EngineReportCompatSectionsTest::class.java
            .getResource("/minicorpus-engine-expr/ERB")
            ?: error("夹具缺失 /minicorpus-engine-expr/ERB")
        val root = Path.of(src.toURI())
        val erbDir = corpus.resolve("ERB")
        Files.createDirectories(erbDir)
        Files.walk(root).use { s ->
            s.filter { Files.isRegularFile(it) }.forEach { f ->
                f.copyTo(erbDir.resolve(root.relativize(f)), overwrite = true)
            }
        }
    }

    @Test
    fun `CLI 同时落 json 与 md 且两段同源`(@TempDir dir: Path) {
        val corpus = dir.resolve("corpus")
        copyFixture(corpus)
        val jsonPath = dir.resolve("engine-report.json")
        val mdPath = dir.resolve("engine-report.md")
        val code = cmdCompile(
            listOf(
                "--corpus", corpus.toString(), "--out", dir.resolve("out").toString(),
                "--engine-profile", "v24_1824",
                "--engine-report", jsonPath.toString(),
                "--engine-report-md", mdPath.toString(),
            ),
        )
        assertEquals(0, code, "表达式位被裁名不拒编，v24 档本夹具必须退出 0")
        assertTrue(Files.isRegularFile(jsonPath), "JSON 报告必须落盘")
        assertTrue(Files.isRegularFile(mdPath), "Markdown 报告必须落盘")
        val json = jsonPath.readText()
        val md = mdPath.readText()
        // 同一份命中在两条出口上必须一致（名字/行号/定性），不许各算各的。
        assertTrue(
            "{\"name\": \"SQL_CONNECT\", \"file\": \"\", \"line\": 8, " +
                "\"status\": \"available\", \"basis\": \"registry-implemented\", " +
                "\"anchor\": \"\"}" in json,
            "JSON nativeFunctions 必须把 SQL_CONNECT 定性为 available：\n$json",
        )
        assertTrue(
            "{\"name\": \"SQL_CONNECT\", \"file\": \"\", \"line\": 8, " +
                "\"category\": \"function\", \"detail\": \"\"}" in json,
            "JSON unsupported 必须同位置列出函数缺口：\n$json",
        )
        assertTrue("| SQL_CONNECT | available | registry-implemented | 行 8 | — |" in md, "md 行与 JSON 同源：\n$md")
        assertTrue("函数 1 条" in md, "md 函数缺口计数与数组一致：\n$md")
        // 能力面四轴遍历（契约 §5）：v24 档 commands 轴 STOPBGM/PLAYBGM = MISSING、
        // syntax_extensions 三条 MISSING ⇒ 进 unsupported 且 anchor 原文透传；
        // 变量保留名轴（RESERVED/FREE）不是缺口，不得进报告。
        assertTrue(
            "{\"name\": \"STOPBGM\", \"file\": \"\", \"line\": -1, \"category\": \"command\", " +
                "\"detail\": \"reference/Emuera1824+v24/src1824/Emuera/GameProc/Function/" +
                "FunctionIdentifier.cs（全文件零命中）\"}" in json,
            "能力面命令轴缺口必须带锚进 unsupported：\n$json",
        )
        assertTrue("\"category\": \"syntax\"" in json, "能力面方言轴缺口进 unsupported：\n$json")
        // 注意不能用裸 "LOCALF" 判：syntax 轴的 LOCALFSIZE 含该子串，会假红。
        assertTrue("\"name\": \"LOCALF\"" !in json, "变量保留名轴 FREE/RESERVED 不是缺口，不得进报告：\n$json")
        assertTrue("\"name\": \"ARGF\"" !in json, "变量保留名轴 FREE 不是缺口，不得进报告：\n$json")
        assertTrue("| STOPBGM | （无源行） | reference/" in md, "md 能力面行：位置=无源行、证据=anchor：\n$md")
    }

    // ==================================================================
    // 8) CLI 端到端：构造缺口段（语法失败也先写报告）
    // ==================================================================

    @Test
    fun `CLI 编译失败也落报告且列出构造缺口`(@TempDir dir: Path) {
        val erb = dir.resolve("corpus").resolve("ERB")
        Files.createDirectories(erb)
        // 第 2 行：v24 档不认的 snake-only 命令（命令缺口 + 同位置解析失败被去重）；
        // 第 3 行：未闭合字符串（词法失败 ⇒ 独立构造缺口行）。
        erb.resolve("broken.erb").writeText(
            "@BROKEN\n\tSETBGIMAGE 0, 0, \"bg.png\"\n\tPRINTL \"unterminated\n\tRETURN 0\n",
        )
        val jsonPath = dir.resolve("engine-report.json")
        val mdPath = dir.resolve("engine-report.md")
        val code = cmdCompile(
            listOf(
                "--corpus", dir.resolve("corpus").toString(), "--out", dir.resolve("out").toString(),
                "--engine-profile", "v24_1824",
                "--engine-report", jsonPath.toString(),
                "--engine-report-md", mdPath.toString(),
            ),
        )
        assertEquals(1, code, "strict 档解析失败必须退出 1")
        assertTrue(Files.isRegularFile(jsonPath), "即使退出 1，报告也必须完整落盘（先写报告、后取退出码）")
        val json = jsonPath.readText()
        assertTrue("\"category\": \"command\"" in json, "命令缺口段：\n$json")
        assertTrue("\"category\": \"construct\"" in json, "构造缺口段：\n$json")
        assertTrue("\"detail\": \"" in json, "构造行必须带行号来源标注：\n$json")
        val md = mdPath.readText()
        assertTrue("### 构造/解析（construct）" in md, "md 构造组：\n$md")
        assertTrue("SETBGIMAGE" in md, "md 同源命中命令缺口：\n$md")
    }
}
