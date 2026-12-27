package com.kotera.port.freshness

import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest

/**
 * parity/镜像套件共用的合成夹具（TASKBOOK-ERBCGATE3 §0 的场景基线装置）。
 *
 * 主源集落位的原因：buildSrc 的 ScenarioMirrorTest（经源码目录挂载）与
 * :tools:freshness-parity 自己的 parity/nail 测试要跑**同一份**场景定义
 * （`scenarios.tsv`）与同一套 op 语义 —— 放测试源集会让 buildSrc 拿不到。
 *
 * 夹具形状（与 buildSrc ErbcFreshnessTest 的最小自洽夹具同源）：
 * - repo：双根编译器源码树（core-vm 的 Version.kt + Extra.kt、tools/erbcc 的 Main.kt）
 *   —— [fixtureCompilerDigest] 与 erbcc `ErbcCompilerDigest.compute` / buildSrc
 *   `compilerDigestOf` 同口径，parity 套件用 erbcc 侧重算互钉；
 * - corpus：三个源文件，含带空格路径与子目录；
 * - erbc-out/erbc.v1：manifest + program.erbc（自洽；最小可解头容器，见
 *   [selfConsistentProgram]）。
 *
 * object 纪律（detekt 消法定稿）：对外只留 [parseScenarios] 与 [build]；op 语义按作用面
 * 拆在同包的 ScenarioOps 文件（manifest/corpus/repo/container 四类 + 补丁三件套）。
 */
object ScenarioFixtures {

    /** `scenarios.tsv` 一行（5 列，tab 分隔）。 */
    data class Scenario(
        val id: String,
        val ops: List<String>,
        /** verified / version-only / reject / caller-stale（TASKBOOK §3 的逐行分类）。 */
        val expectMirror: String,
        /** reject/caller-stale 行的 kernel 首条 [FreshCode] 名；verified 行为 `-`。 */
        val expectKernelFirst: String,
        /** erbcc 侧 runtime 集（`FreshnessIssueKind` 名，空格分隔；`-` = 无问题）。 */
        val expectErbcc: List<String>,
    )

    /** [build] 产出的自洽夹具。digest/fileCount 由测试面按需现算（[fixtureCompilerDigest]）。 */
    data class Fixture(
        val repoRoot: File,
        val corpusRoot: File,
        /** `<workRoot>/<id>/erbc-out/erbc.v1`（erbcc `check` 的 outDir 是它的父目录）。 */
        val erbcDir: File,
        val outDir: File,
        val manifest: File,
    )

    /**
     * 解析 `scenarios.tsv` 文本（跳过表头与空行/注释行）。
     *
     * 绊线（TASKBOOK §5）：`reject`/`caller-stale` 行的 [Scenario.expectKernelFirst] 必须是
     * 真实 [FreshCode] 名，[Scenario.expectErbcc] 的每一项必须能在 erbcc
     * `FreshnessIssueKind` 里对上位 —— 由 FreshnessParityMappingTest 钉死。
     */
    fun parseScenarios(text: String): List<Scenario> =
        text.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .drop(1)
            .map { line -> parseScenarioRow(line) }
            .toList()

    /** 解析一行数据（5 列；`-` 表示空 ops / 空 runtime 集）。 */
    private fun parseScenarioRow(line: String): Scenario {
        val cols = line.split('\t')
        val ops = cols[1].takeIf { it.isNotEmpty() && it != EMPTY_CELL }
        return Scenario(
            id = cols[0],
            ops = if (ops == null) emptyList() else ops.split(';'),
            expectMirror = cols[2],
            expectKernelFirst = cols[3],
            expectErbcc = cols.getOrNull(ERBCC_COL)?.takeIf { it != EMPTY_CELL }
                ?.split(' ')?.filter { it.isNotEmpty() }.orEmpty(),
        )
    }

    /**
     * 造一份自洽夹具，再按 [Scenario.ops] 逐条破坏。
     *
     * @param workRoot 本场景的工作目录（测试面给独立目录，用例间零共享）
     * @param expectation 只取 [FreshExpectation.version] 作夹具的 `erbcc` 行与 Version.kt
     *   内容（caller-stale 场景由 `version-bump` op 事后改动 repo，测试面用
     *   [fixtureVersionOf] 现算当前值）；digest/fileCount 两字段本函数不消费
     *   （manifest 的 compiler-digest / compiler-sources 由 repo 现算写入，见
     *   [writeManifest]）——它们在类型上是必填对，测试面传 null 对即可
     * @param patchesDigest 调用方钉死的 `corpus-patches-digest` 行值；null = 由 repo
     *   现算（repo 无 devtools/corpus-patches 目录则不写该行）
     */
    fun build(
        scenario: Scenario,
        workRoot: File,
        expectation: FreshExpectation,
        patchesDigest: String?,
    ): Fixture {
        val root = File(workRoot, scenario.id)
        val repo = File(root, "repo")
        val version = expectation.version ?: DEFAULT_FIXTURE_VERSION
        File(repo, "core-vm/src/commonMain/kotlin/com/kotera/port/core/Version.kt").apply {
            parentFile.mkdirs()
        }.writeText(versionSource(version))
        File(repo, "core-vm/src/commonMain/kotlin/com/kotera/port/core/Extra.kt").apply {
            parentFile.mkdirs()
        }.writeText("package com.kotera.port.core\n\nobject Extra\n")
        File(repo, "tools/erbcc/src/main/kotlin/com/kotera/port/erbcc/Main.kt").apply {
            parentFile.mkdirs()
        }.writeText("package com.kotera.port.erbcc\n\nfun erbccEntry()\n")

        val corpus = File(root, "corpus")
        BASE_SOURCES.forEach { (rel, text) ->
            File(corpus, rel).apply { parentFile.mkdirs() }.writeText(text)
        }

        val out = File(root, "erbc-out")
        val erbc = File(out, "erbc.v1")
        erbc.mkdirs()
        File(erbc, ERBC_PROGRAM_FILE_NAME).writeBytes(selfConsistentProgram())
        val manifest = File(erbc, "manifest.txt")
        writeManifest(manifest, repo, corpus, version, patchesDigest)

        val parts = ScenarioParts(manifest = manifest, corpus = corpus, repo = repo, erbc = erbc)
        scenario.ops.forEach { op -> applyScenarioOp(op, parts) }
        return Fixture(repo, corpus, erbc, out, manifest)
    }

    /** 写自洽 manifest：compiler-digest / compiler-sources / corpus-patches-digest 现算。 */
    private fun writeManifest(
        manifest: File,
        repo: File,
        corpus: File,
        version: String,
        patchesDigest: String?,
    ) {
        val (digest, fileCount) = fixtureCompilerDigest(repo)
        val patches = patchesDigest ?: fixturePatchesDigestOf(repo)?.first
        val program = File(manifest.parentFile, ERBC_PROGRAM_FILE_NAME)
        val sources = collectCorpusFiles(corpus)
        val lines = mutableListOf(
            "# erbc compile manifest —— parity 基线夹具",
            "manifest-format $KOTERA_MANIFEST_FORMAT",
            "container-version $FIXTURE_CONTAINER_VERSION",
            "erbcc $version",
            "build-mode full",
            "compiler-digest $digest",
            "compiler-sources $fileCount",
        )
        if (patches != null) lines += "corpus-patches-digest $patches"
        lines += "artifact erbc.v1/${ERBC_PROGRAM_FILE_NAME} ${program.length()} ${sha256Of(program)}"
        lines += "corpus-root ${corpus.absolutePath}"
        lines += "source-files ${sources.size}"
        sources.forEach { rel ->
            val bytes = File(corpus, rel).readBytes()
            lines += "source $rel ${bytes.size} ${shaOfBytes(bytes)}"
        }
        manifest.writeText(lines.joinToString("\n", postfix = "\n"))
    }
}

/** op 应用面的共享上下文（见 ScenarioOps）。 */
internal class ScenarioParts(
    val manifest: File,
    val corpus: File,
    val repo: File,
    val erbc: File,
)

/**
 * fixture repo 的编译器指纹现算（`<digest> to <fileCount>`）。
 *
 * 口径与 buildSrc `compilerDigestOf` / erbcc `ErbcCompilerDigest.compute` /
 * devtools/erbc_freshness_probe.py 逐字同源：三棵源码树（core-vm commonMain + jvmMain +
 * erbcc 驱动）全部 .kt，相对仓库根路径 `\`→`/` 合流后全局字典序，逐文件
 * `u32be(路径字节数) ‖ 路径 UTF-8 ‖ u32be(文件字节数) ‖ 文件字节` 喂 SHA-256。
 */
fun fixtureCompilerDigest(repoRoot: File): Pair<String, Int> {
    val roots = listOf(
        "core-vm/src/commonMain/kotlin",
        "core-vm/src/jvmMain/kotlin",
        "tools/erbcc/src/main/kotlin",
    )
    val files = roots.flatMap { rel ->
        File(repoRoot, rel).walkTopDown()
            .filter { it.isFile && it.name.endsWith(".kt") }
            .map { it.toRelativeString(repoRoot).replace('\\', '/') to it }
            .toList()
    }.sortedBy { it.first }
    return framedDigest(files.map { (rel, f) -> rel to f.readBytes() }) to files.size
}

/** fixture repo 的版本单源现算（Version.kt 的 `VERSION = "..."`）。 */
fun fixtureVersionOf(repoRoot: File): String {
    val candidates = listOf(
        "core-vm/src/commonMain/kotlin/com/kotera/port/core/Version.kt",
        "core-vm/src/jvmMain/kotlin/com/kotera/port/core/Version.kt",
        "core-vm/src/main/kotlin/com/kotera/port/core/Version.kt",
    )
    val src = candidates.map { File(repoRoot, it) }.firstOrNull { it.isFile }
        ?: error("找不到版本单源（候选 ${candidates.joinToString(" / ")}）")
    val m = Regex("""\bVERSION\s*:\s*String\s*=\s*"([^"]+)"""").find(src.readText())
    return m?.groupValues?.get(1) ?: error("无法从 $src 解析 Version.VERSION")
}

/** fixture repo 的补丁资产指纹现算；目录缺席返回 null（判据不适用）。 */
fun fixturePatchesDigestOf(repoRoot: File): Pair<String, Int>? {
    val base = File(repoRoot, "devtools/corpus-patches")
    val filePairs = if (base.isDirectory) {
        base.walkTopDown().filter { it.isFile }
            .map { it.toRelativeString(repoRoot).replace('\\', '/') to it.readBytes() }
            .toList()
    } else {
        null
    }
    return when {
        filePairs == null -> null
        filePairs.isEmpty() -> shaOfBytes(ByteArray(0)) to 0
        else -> framedDigest(filePairs.sortedBy { it.first }) to filePairs.size
    }
}

/** 「u32be(路径字节数) ‖ 路径 ‖ u32be(文件字节数) ‖ 字节」框架摘要（已按路径排序）。 */
private fun framedDigest(pairs: List<Pair<String, ByteArray>>): String {
    val digest = MessageDigest.getInstance("SHA-256")
    for ((rel, bytes) in pairs) {
        val relBytes = rel.toByteArray(Charsets.UTF_8)
        digest.update(ByteBuffer.allocate(FRAME_LEN_BYTES).putInt(relBytes.size).array())
        digest.update(relBytes)
        digest.update(ByteBuffer.allocate(FRAME_LEN_BYTES).putInt(bytes.size).array())
        digest.update(bytes)
    }
    return digest.digest().joinToString("") { "%02x".format(it.toInt() and BYTE_MASK) }
}

/** 字节数组的 SHA-256 小写十六进制（fixture 常量内容用）。 */
private fun shaOfBytes(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and BYTE_MASK) }

/** fixture 的 Version.kt 源文（版本串单点）。 */
private fun versionSource(version: String): String =
    "package com.kotera.port.core\n\nobject Version {\n    const val VERSION: String = \"$version\"\n}\n"

/**
 * 自洽 program.erbc：**可被 `MappedErbc.open` 真解头**的最小 v1 容器（erbcc 侧 parity 要
 * 走到容器层）：magic + u16 版本(=1) + u16 flags(0) + u16 段槽数(=v1 固定 7) + 7×u32 段
 * 偏移全 0（0 = 段缺席，open 允许）+ 尾部定长空闲区（artifact-sha op 的等长改写在尾部
 * 空闲区进行，不破坏头/段表）。
 */
private fun selfConsistentProgram(): ByteArray {
    val header = byteArrayOf(
        'E'.code.toByte(), 'R'.code.toByte(), 'B'.code.toByte(), 'C'.code.toByte(),
        FIXTURE_CONTAINER_VERSION.toByte(), ZERO_BYTE,
        ZERO_BYTE, ZERO_BYTE,
        FIXTURE_SECTION_COUNT_V1.toByte(), ZERO_BYTE,
    )
    val table = ByteArray(FIXTURE_SECTION_COUNT_V1 * SECTION_OFFSET_BYTES)
    return header + table + ByteArray(PROGRAM_PAYLOAD_BYTES)
}

/** u8 掩码（`%02x` 的取字节口径）。 */
private const val BYTE_MASK = 0xff

/** 框架摘要的长度字段字节数（u32be）。 */
private const val FRAME_LEN_BYTES = 4

/** 零字节（flags / 段表槽位 / 尾部空闲区填充）。 */
private const val ZERO_BYTE: Byte = 0

/** `scenarios.tsv` 的空单元记号。 */
private const val EMPTY_CELL = "-"

/** `scenarios.tsv` 里 expect_erbcc 的列下标。 */
private const val ERBCC_COL = 4

// fixture 常量（内容与 buildSrc ErbcFreshnessTest 同源；写死 ⇒ 指纹可跨语言 pin）。

/** 基线语料三件（路径含空格与子目录，钉右切口径）。 */
private val BASE_SOURCES = linkedMapOf(
    "a.ERB" to "println A\n",
    "DLC FUNCTION.ERB" to "println B\n",
    "sub/b.erh" to "println C\n",
)

/** build 未显式给版本时的夹具版本串。 */
private const val DEFAULT_FIXTURE_VERSION = "9.9.9-test"

/** 夹具容器版本（v1；u16 小端，与 manifest 的 container-version 行同值）。 */
private const val FIXTURE_CONTAINER_VERSION = 1

/** 夹具容器段槽数（v1 固定 7，`ErbcFormat.SECTION_COUNT_V1` 同值）。 */
private const val FIXTURE_SECTION_COUNT_V1 = 7

/** 段表每槽字节数（u32 段偏移）。 */
private const val SECTION_OFFSET_BYTES = 4

/** program.erbc 尾部空闲区字节数（头 + 段表之外的合法载荷区）。 */
private const val PROGRAM_PAYLOAD_BYTES = 16
