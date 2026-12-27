package com.kotera.port.freshness

import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest

/**
 * erbc 新鲜度五重验判据单源（CONTRACT-ERBCGATE1）。
 *
 * 判据语义逐分支复刻 buildSrc `ErbcFreshness.verifyErbcFreshness()`（CMP-66），但把
 * 「GradleException / logger.warn」换成结构化结论（[FreshCode] + detail + note），让三处
 * 消费面共享同一份判定：
 *
 * - buildSrc `verifyErbcFreshness`：把 [FreshJudgment] 翻译回 GradleException / warn /
 *   `package.report` 的 verified 字符串（detail 文案逐字不动 —— detail 是判据面）；
 * - parity 套件（本模块测试 + buildSrc 的 ScenarioMirrorTest）：以 [FreshCode] 与
 *   erbcc `FreshnessIssueKind` 做 code-kind 对拍（`code-kind-mapping.tsv`）；
 * - 场景基线：`scenarios.tsv` 的 23 行由 kernel 与 erbcc 两侧同跑，runtime 集逐行钉死。
 *
 * 不在本内核的判据（职责边界，勿在消费面复制）：
 * - `expectedErbccVersion` / `compilerDigestOf` / `corpusPatchesDigest` 的**计算**留在
 *   buildSrc（成员清单口径：内核只判 manifest × 磁盘 × 调用方给的指纹，不算指纹）；
 * - `MappedErbc.open` 段表深检与 `program.meta` / `program.stmt.idx` 侧车配对判据归
 *   erbcc `ArtifactFreshness`（内核无 core-vm 依赖，主源集零依赖是硬约束）。
 *
 * 判定顺序与 detail 文案 = buildSrc 逐字（改动任何一句都要两侧同波改，并以
 * FreshnessKernelNailTest 的逐字钉子为准）。detekt 口径说明：manifest 行/补丁链/
 * 容器头的字面解析助手拆在同包的 ManifestLines 文件里（HashLine / splitHashLine /
 * parsePatchTrace / corpusPatchesOf / walkPatchChain / readHead / rejectInto / escape），
 * 判定语义仍是同一份。
 */

/**
 * 五重验的结论码。命名纪律：与 erbcc `FreshnessIssueKind` 同形的结论**逐字同名**
 * （parity 绊线「表外 code 两侧逐字相同」），名字不同的对应关系登记进
 * `code-kind-mapping.tsv`（表内每行两侧都有实现）。
 */
enum class FreshCode {
    /** 缺 `manifest.txt`：无从判断产物属于哪一版语料。 */
    MANIFEST_MISSING,

    /** `manifest-format` 比打包脚本认识的新：未来字段不可猜，拒绝。 */
    MANIFEST_FORMAT,

    /** manifest 的 `erbcc` 版本与调用方给的当前版本不符：改过编译器没重编。 */
    VERSION_STALE,

    /** `build-mode` 非 `full`：受限产物不得随包。 */
    BUILD_MODE,

    /** `compiler-digest` 缺行或与当前编译器源码树指纹不符。 */
    COMPILER_STALE,

    /** `corpus-patches-digest` 缺行或与当前补丁资产指纹不符。 */
    PATCHES_STALE,

    /** `program.erbc` 磁盘上不存在。 */
    ARTIFACT_MISSING,

    /** 容器头读不出 6 字节：写一半 / 被截断。 */
    CONTAINER_INVALID,

    /** 容器头 magic 不是 `ERBC`。 */
    CONTAINER_MAGIC,

    /** manifest 的 `container-version` 与容器头里的真实版本不一致：清单与产物不同源。 */
    CONTAINER_VERSION,

    /** manifest 没有可解析的 `artifact ... program.erbc` 条目。 */
    ARTIFACT_ENTRY,

    /** `program.erbc` 摘要与清单登记不符：内容被改过。 */
    ARTIFACT_SHA,

    /** `program.erbc` 字节数与清单登记不符。 */
    ARTIFACT_SIZE,

    /** `source` 行条数与 `source-files` 不一致（含坏行被丢的形态）。 */
    SOURCE_COUNT,

    /** 语料文件集与清单不一致（磁盘缺 / 清单缺）。 */
    SOURCE_SET,

    /** 清单登记的源文件在磁盘缺失，或行结构坏到没有字节数。 */
    SOURCE_MISSING,

    /** 语料文件大小变了：语料改过但没重编。 */
    SOURCE_SIZE,

    /** 语料文件 sha256 变了：语料改过但没重编。 */
    SOURCE_CHANGED,

    /** 全部判据通过（summary = `verified(...)`）。 */
    VERIFIED,

    /** 只验到版本/容器层：找不到语料根，源 sha 未对账（非拒绝形态）。 */
    VERSION_ONLY,
}

/** 一条五重验结论。[detail] 与 buildSrc 的 reject 文案逐字同源（判据面，一字不许漂）。 */
data class FreshIssue(val code: FreshCode, val detail: String) {
    override fun toString(): String = "$code: $detail"
}

/**
 * 调用方算好的「当前编译器指纹」：manifest 的 `erbcc` / `compiler-digest` /
 * `compiler-sources` 三行分别与 [version] / [digest] / [fileCount] 对账。
 *
 * 语义（both-or-neither）：[digest] 与 [fileCount] 必须同给同缺 —— 它们是
 * `compilerDigestOf` 一次调用的返回对，只给一半是调用方拼装 bug（测试面把它钉死）。
 * [version] 独立可空：三件全缺 = 内核跳过编译器指纹判据（只测 kernel 自身时用）。
 */
data class FreshExpectation(
    val version: String?,
    val digest: String?,
    val fileCount: Int?,
) {
    init {
        require((digest == null) == (fileCount == null)) {
            "FreshExpectation 的 digest 与 fileCount 必须同给同缺（compilerDigestOf 的返回对），" +
                "实际 digest=${digest != null} fileCount=${fileCount != null}"
        }
    }
}

/**
 * manifest 里一条 `corpus-patch` 留痕行（编译期语料补丁的应用记录）。
 * 解析助手在 ManifestLines 文件（detekt 文件函数数口径）。
 */
data class CorpusPatchTrace(
    val id: String,
    val rel: String,
    val badSha: String,
    val fixedSha: String,
)

/** 非致命告警（buildSrc 侧映射为 `logger.warn` / `logger.lifecycle`，前缀由消费面加）。 */
data class FreshNote(
    /** true = buildSrc 侧走 `logger.lifecycle`（补丁留痕放行这类正向留痕）。 */
    val lifecycle: Boolean,
    val text: String,
)

/**
 * 一次五重验判定。
 *
 * - [issues]：拒绝结论。与 buildSrc 同形**短路**：非空时恰一条（首条致命即停），
 *   [summary] 为 null；
 * - [notes]：走到致命点为止积累的非致命告警/留痕（buildSrc 侧按 [FreshNote.lifecycle]
 *   分流 warn / lifecycle，正文统一加 `stageGameAssets: ` 前缀）；
 * - [summary]：成功形态的两条返回串（`verified(...)` / `version-only(...)`），
 *   与 buildSrc 写进 `package.report` 的 `erbc-freshness` 值逐字同源；
 * - [outcome]：判定结局码（拒绝 = 首条码；非拒绝 = [FreshCode.VERIFIED] /
 *   [FreshCode.VERSION_ONLY]，parity 表用它做结局分类）。
 */
class FreshJudgment(
    val erbcDir: File,
    val issues: List<FreshIssue>,
    val notes: List<FreshNote>,
    val summary: String?,
    val outcome: FreshCode,
) {
    /** 无拒绝结论。 */
    val ok: Boolean get() = issues.isEmpty()

    /** 首条（也是唯一一条）拒绝结论；ok 时 null。 */
    val first: FreshIssue? get() = issues.firstOrNull()

    /** 首条拒绝结论的码（ok 时 [FreshCode.VERIFIED]）。 */
    val firstCode: FreshCode get() = first?.code ?: FreshCode.VERIFIED
}

/** 一次判定里的 manifest 元数据（字段访问 + 清单格式判定）。 */
class ManifestMeta internal constructor(
    val lines: List<String>,
    /** 清单格式过新时的拒绝结论；null = 格式可判。 */
    val formatIssue: FreshIssue?,
    /** 缺 `manifest-format` 行（旧格式 v1）时的告警正文；null = 行在。 */
    val formatNote: String?,
) {
    /** 清单字段（`key value` 行的首词到行尾，右空白已裁）。 */
    fun field(name: String): String? =
        lines.firstOrNull { it.startsWith("$name ") }?.removePrefix("$name ")?.trim()
}

/** 容器头判定通过后的事实（[headVersion] = 头里 u16 小端容器版本）。 */
class ContainerFacts internal constructor(
    val program: File,
    val headVersion: Int,
)

/**
 * 五重验判定入口。参数与判定顺序见类型 KDoc；detail 文案与 buildSrc 逐字同源。
 *
 * 编排：各相位按 buildSrc 原顺序串联（[JudgeRun] 持状态，逐相位短路）；每个相位的
 * 「拒绝」以表达式形返回 [FreshIssue]，[judge] 本身零 return 语句（detekt ReturnCount）。
 *
 * @param erbcDir 产物目录（`manifest.txt` 所在；buildSrc 的 `dir`）
 * @param corpusRoot 调用方给的随包语料根（`<gameRoot>/ERB`）；null 或不存在时退回
 *   manifest 的 `corpus-root`，两处都不可用 → `version-only` 形态
 * @param expectation 当前编译器指纹（buildSrc：`expectedErbccVersion` +
 *   `compilerDigestOf` 的返回对）
 * @param patchesDigest 当前补丁资产指纹（buildSrc：`corpusPatchesDigest` 的返回对）；
 *   null = 补丁面缺席（第三方语料根），该判据不适用
 */
fun judge(
    erbcDir: File,
    corpusRoot: File?,
    expectation: FreshExpectation,
    patchesDigest: Pair<String, Int>?,
): FreshJudgment {
    val run = JudgeRun(erbcDir, expectation)
    val fatal = run.manifestPhase() ?: run.fingerprintPhase(patchesDigest)
        ?: run.containerPhase() ?: run.artifactPhase() ?: run.sourceCountPhase()
        ?: run.corpusPhase(corpusRoot)
    return run.finish(fatal)
}

/**
 * 一次判定的运行态：行/元数据/容器/源行 + 累积告警与结论。各相位返回首条致命结论
 * （null = 通过），短路语义与 buildSrc 的 reject() 一致。
 */
private class JudgeRun(
    private val erbcDir: File,
    private val expectation: FreshExpectation,
) {
    private val warnings = ArrayList<FreshNote>()
    private val issues = ArrayList<FreshIssue>()
    private var lines: List<String> = emptyList()
    private var meta: ManifestMeta? = null
    private var container: ContainerFacts? = null
    private var programSha: String = ""
    private var sources: List<HashLine> = emptyList()
    private var summaryOverride: String? = null
    private var checked = 0
    private var reconciled = 0
    private var resolvedCorpus: String = ""
    private val patchIds = ArrayList<String>()

    /** 0. manifest 在场 + 清单格式（旧格式只告警）。 */
    fun manifestPhase(): FreshIssue? {
        val manifestLines = readManifestLines(erbcDir)
            ?: return FreshIssue(
                FreshCode.MANIFEST_MISSING,
                "erbc 目录缺 manifest.txt（$erbcDir）→ 无法证明产物出自当前编译器/当前语料；" +
                    "先跑 ./gradlew :tools:erbcc:compileCorpus，或用 -PkoteraErbcDir 指向最新产物目录",
            )
        val parsed = collectManifestMeta(manifestLines)
        lines = manifestLines
        meta = parsed
        parsed.formatNote?.let { warnings += FreshNote(lifecycle = false, text = it) }
        return parsed.formatIssue
    }

    /** 1. 编译器指纹判据（version / build-mode / digest / patches）。 */
    fun fingerprintPhase(patchesDigest: Pair<String, Int>?): FreshIssue? =
        judgeCompilerExpectation(meta!!, expectation, patchesDigest)

    /** 2. 容器头（存在性 + 6 字节头 + magic + 版本对账）。 */
    fun containerPhase(): FreshIssue? {
        container = collectContainer(erbcDir, meta!!, issues)
        return if (container == null) issues.firstOrNull() else null
    }

    /** 3. 产物自证（artifact 条目 + sha + 字节数）。 */
    fun artifactPhase(): FreshIssue? {
        programSha = checkArtifactSelf(erbcDir, meta!!, container!!, issues) ?: return issues.firstOrNull()
        return null
    }

    /** 4. source 行条数 × source-files。 */
    fun sourceCountPhase(): FreshIssue? {
        sources = collectSources(lines)
        val declaredCount = meta!!.field("source-files")?.toIntOrNull()
        return if (declaredCount == null || declaredCount != sources.size) {
            FreshIssue(
                FreshCode.SOURCE_COUNT,
                "manifest 的 source 条目数（${sources.size}）与 source-files（${declaredCount ?: "(缺)"}）不一致",
            )
        } else {
            null
        }
    }

    /** 5. 语料根 → 文件集 → 逐文件（补丁链豁免）。 */
    fun corpusPhase(corpusRoot: File?): FreshIssue? {
        val corpus = corpusRoot?.takeIf { it.isDirectory }
            ?: meta!!.field("corpus-root")?.let { File(it) }?.takeIf { it.isDirectory }
        return if (corpus == null) {
            warnings += FreshNote(
                lifecycle = false,
                text = "找不到语料根（既没给 -PkoteraGameRoot/KOTERA_GAMEDIR 的有效 ERB/，" +
                    "manifest 的 corpus-root 也不在本机）→ CMP-66 只验到 version/容器摘要，**源 sha 未对账**",
            )
            summaryOverride = "version-only(源的 sha 未对账：找不到语料根)"
            null
        } else {
            resolvedCorpus = corpus.toString()
            sourceSetIssue(corpus) ?: perFileIssue(corpus)
        }
    }

    /** 5a. 语料文件集对账。 */
    private fun sourceSetIssue(corpus: File): FreshIssue? {
        val actual = collectCorpusFiles(corpus)
        val declaredSet = sources.map { it.rel }.toSortedSet()
        val missing = declaredSet - actual.toSet()
        val extra = actual.toSet() - declaredSet
        return if (actual.toSet() != declaredSet) {
            FreshIssue(
                FreshCode.SOURCE_SET,
                "语料文件集与产物清单不一致（清单 ${declaredSet.size} / 磁盘 ${actual.size}）：" +
                    "磁盘缺 ${missing.take(SAMPLE_ITEMS)}${if (missing.size > SAMPLE_ITEMS) "…" else ""}；" +
                    "清单缺 ${extra.take(SAMPLE_ITEMS)}${if (extra.size > SAMPLE_ITEMS) "…" else ""} → " +
                    "语料改过但没重编（语料根 $corpus）",
            )
        } else {
            null
        }
    }

    /** 5b. 逐文件对账（补丁留痕豁免；放行计数累计；留痕文案与 buildSrc 原文逐字同源）。 */
    private fun perFileIssue(corpus: File): FreshIssue? {
        val traces = corpusPatchesOf(lines)
        for (source in sources) {
            when (val verdict = judgeSourceFile(corpus, source, traces)) {
                is SourceVerdict.Reconciled -> {
                    warnings += FreshNote(
                        lifecycle = true,
                        text = "CMP-66 语料补丁对账：${source.rel} 磁盘=病灶版 sha（" +
                            verdict.chain.joinToString("→") { it.id } +
                            " 已在编译期 staging 副本按序应用，manifest 登记链尾修后版）→ 按 corpus-patch 留痕放行",
                    )
                    verdict.chain.forEach { trace -> patchIds += trace.id }
                    reconciled++
                    checked++
                }
                is SourceVerdict.Fatal -> return verdict.issue
                SourceVerdict.Unchanged -> checked++
            }
        }
        return null
    }

    /** 汇总成判定：致命 → 拒绝；version-only / verified 两个非拒绝形态。 */
    fun finish(fatal: FreshIssue?): FreshJudgment {
        val override = summaryOverride
        return when {
            fatal != null -> FreshJudgment(erbcDir, listOf(fatal), warnings, null, fatal.code)
            override != null -> FreshJudgment(erbcDir, issues, warnings, override, FreshCode.VERSION_ONLY)
            else -> FreshJudgment(erbcDir, emptyList(), warnings, verifiedSummary(), FreshCode.VERIFIED)
        }
    }

    /** `verified(...)` 与 buildSrc 逐字同源（compiler 前缀 12 位、补丁注记同形）。 */
    private fun verifiedSummary(): String {
        val patchNote = if (patchIds.isEmpty()) {
            ""
        } else {
            "，补丁 " + patchIds.distinct().joinToString(",") +
                "（对账放行 $reconciled 个目标）"
        }
        return "verified(erbcc ${expectation.version ?: "(未判)"}" +
            ", compiler ${expectation.digest?.take(SUMMARY_DIGEST_CHARS) ?: "(未判)"}" +
            ", container v${container!!.headVersion}, program $programSha" +
            ", 源 $checked 个文件来自 $resolvedCorpus$patchNote)"
    }
}

/** 清单缺/多时列前几项。 */
private const val SAMPLE_ITEMS = 3

/** `verified(...)` 摘要里 compiler-digest 只留前缀的位数（与 buildSrc 旧文案同值）。 */
private const val SUMMARY_DIGEST_CHARS = 12

/**
 * 编译器指纹四判据（version / build-mode / compiler-digest / corpus-patches-digest）。
 *
 * 表达式形（detekt ReturnCount/Cyclomatic 口径）：命中即返回首条致命结论；期望值为
 * null 的分支 = 调用方未给该指纹，跳过。两类 digest 的三种形态（缺行 / 不符）共用同一
 * kind（语义都是「产物不是当前编译器/补丁资产产出的」），detail 里区分。
 */
private fun judgeCompilerExpectation(
    meta: ManifestMeta,
    expectation: FreshExpectation,
    patchesDigest: Pair<String, Int>?,
): FreshIssue? {
    val expectedVersion = expectation.version
    val declaredVersion = meta.field("erbcc")
    val versionMismatch = expectedVersion != null && declaredVersion != expectedVersion
    val buildMode = meta.field("build-mode")
    return when {
        versionMismatch -> FreshIssue(
            FreshCode.VERSION_STALE,
            "产物版本与当前编译器不一致：manifest 记 erbcc ${declaredVersion ?: "(缺)"}，源码是 $expectedVersion → " +
                "改过编译器就必须重编产物（./gradlew :tools:erbcc:compileCorpus）",
        )
        // ---- build-mode：受限产物不得随包 ----
        buildMode != "full" -> FreshIssue(
            FreshCode.BUILD_MODE,
            "产物不是全量档（build-mode ${buildMode ?: "(缺；旧 manifest)"}）：" +
                "受限产物（--limit N）不得随包，请用 :tools:erbcc:compileCorpus 的全量产物",
        )
        else -> judgeDigestPhase(meta, expectation, patchesDigest)
    }
}

/**
 * 编译器/补丁资产指纹相位（判据面 KDoc 见各分支注释）：
 * - digest：语料没改、产物自洽，唯独编译器源码换了（红 J 的 NEXT/STEP 死循环就是这样
 *   混进包的）；version 行只认版本串，改实现不动 VERSION 时它照样放行，digest 是唯一判据；
 * - patches：只改 devtools/corpus-patches 的提交既不动 .kt 树也不动语料树
 *   （2026-11-20 CB-020/021/022 就是这样一包都没进）；目录缺席 = 判据不适用。
 */
private fun judgeDigestPhase(
    meta: ManifestMeta,
    expectation: FreshExpectation,
    patchesDigest: Pair<String, Int>?,
): FreshIssue? {
    val fingerprint = expectation.digest
    val declaredDigest = meta.field("compiler-digest")
    val patches = patchesDigest
    val declaredPatches = meta.field("corpus-patches-digest")
    val digestMissing = fingerprint != null && declaredDigest == null
    val digestStale = fingerprint != null && declaredDigest != null &&
        !declaredDigest.equals(fingerprint, ignoreCase = true)
    val patchesMissing = patches != null && declaredPatches == null
    val patchesStale = patches != null && declaredPatches != null &&
        !declaredPatches.equals(patches.first, ignoreCase = true)
    return when {
        digestMissing -> FreshIssue(
            FreshCode.COMPILER_STALE,
            "manifest 没有 compiler-digest 行（旧编译器/旧格式产物）→ 无法证明产物出自当前编译器；" +
                "先跑 ./gradlew :tools:erbcc:compileCorpus 再出包",
        )
        digestStale -> FreshIssue(
            FreshCode.COMPILER_STALE,
            "产物由旧编译器产出：manifest compiler-digest $declaredDigest" +
                "（compiler-sources ${meta.field("compiler-sources") ?: "(缺)"} 个），当前编译器源码树 " +
                "$fingerprint（${expectation.fileCount} 个）→ 先跑 ./gradlew :tools:erbcc:compileCorpus 再出包",
        )
        patchesMissing -> FreshIssue(
            FreshCode.PATCHES_STALE,
            "manifest 没有 corpus-patches-digest 行（旧编译器产物）→ 无法证明产物含当前语料补丁" +
                "（当前 ${patches.second} 个补丁文件）；先跑 ./gradlew :tools:erbcc:compileCorpus 再出包",
        )
        patchesStale -> FreshIssue(
            FreshCode.PATCHES_STALE,
            "产物由旧补丁资产产出：manifest corpus-patches-digest $declaredPatches，" +
                "当前 ${patches.first}（${patches.second} 个文件）→ 语料补丁改过但没重编、补丁没进包；" +
                "先跑 ./gradlew :tools:erbcc:compileCorpus 再出包",
        )
        else -> null
    }
}

/**
 * 解析清单：逐行收字段 + 判清单格式（CMP-74）。
 *
 * - 缺 `manifest-format` 行 = 旧格式 v1（只有 `artifacts 1`，侧车不在表里）：宽松放行，
 *   随包清单由消费面补 package 段（[ManifestMeta.formatNote] 带告警正文）；
 * - 比打包脚本认识的新的格式则拒绝（[ManifestMeta.formatIssue]）—— 未来字段不可猜。
 */
fun collectManifestMeta(lines: List<String>): ManifestMeta {
    val manifestFormat = ManifestMeta(lines, null, null).field("manifest-format")?.toIntOrNull()
    val formatIssue = if (manifestFormat != null && manifestFormat > KOTERA_MANIFEST_FORMAT) {
        FreshIssue(
            FreshCode.MANIFEST_FORMAT,
            "manifest 格式 $manifestFormat 比本打包脚本认识的 $KOTERA_MANIFEST_FORMAT 新：" +
                "升级打包脚本后再出包（旧脚本猜新字段会把清单对账跳过）",
        )
    } else {
        null
    }
    val formatNote = if (manifestFormat == null) {
        "manifest 无 manifest-format 行（旧格式 v1，artifacts 只登记 program.erbc）：" +
            "随包清单会按实际文件补 package 段；建议重跑 ./gradlew :tools:erbcc:compileCorpus 拿新格式"
    } else {
        null
    }
    return ManifestMeta(lines, formatIssue, formatNote)
}

/**
 * 容器头判定：`program.erbc` 在场 + 6 字节头 + magic + manifest 的 `container-version`
 * 对账。表达式形：命中往 [issues] 追加结论并返回 null；通过返回 [ContainerFacts]。
 */
fun collectContainer(
    erbcDir: File,
    meta: ManifestMeta,
    issues: MutableList<FreshIssue>,
): ContainerFacts? {
    val program = File(erbcDir, ERBC_PROGRAM_FILE_NAME)
    val head = if (program.isFile) readHead(program, issues) else null
    val magic = head?.let { String(it, 0, ERBC_MAGIC_BYTES, Charsets.US_ASCII) }
    val headVersion = head?.let {
        (it[HEAD_VERSION_LSB].toInt() and BYTE_MASK) or
            ((it[HEAD_VERSION_MSB].toInt() and BYTE_MASK) shl VERSION_MSB_SHIFT)
    }
    val declaredVersion = meta.field("container-version")?.toIntOrNull()
    return when {
        !program.isFile -> rejectInto(issues, FreshCode.ARTIFACT_MISSING, "erbc 目录缺 program.erbc：$erbcDir")
        head == null -> null
        magic != ERBC_MAGIC -> rejectInto(
            issues,
            FreshCode.CONTAINER_MAGIC,
            "program.erbc 头 magic 不是 $ERBC_MAGIC（实际 '${magic!!.escape()}')：$program",
        )
        declaredVersion == null || declaredVersion != headVersion -> rejectInto(
            issues,
            FreshCode.CONTAINER_VERSION,
            "manifest 的 container-version（${declaredVersion ?: "(缺)"}）与 program.erbc 头里的版本" +
                "（$headVersion）不一致：清单与产物不同源",
        )
        else -> ContainerFacts(program, headVersion!!)
    }
}

/**
 * 产物自证：manifest 的 `artifact ... program.erbc` 条目与磁盘字节（SHA-256 + 字节数）
 * 逐位对账。表达式形：命中往 [issues] 追加并返回 null；通过返回磁盘 program 的摘要
 * （summary 的 `program ...` 段用它，与清单登记值此时必然一致）。
 */
fun checkArtifactSelf(
    erbcDir: File,
    meta: ManifestMeta,
    container: ContainerFacts,
    issues: MutableList<FreshIssue>,
): String? {
    val manifestPath = File(erbcDir, "manifest.txt")
    val artifact = meta.lines.firstOrNull { it.startsWith("artifact ") }?.split(' ')
    val entryOk = artifact != null && artifact.size == ARTIFACT_ROW_FIELDS &&
        artifact[ARTIFACT_REL_FIELD].endsWith(ERBC_PROGRAM_FILE_NAME)
    val programSha = sha256Of(container.program)
    val declaredSha = artifact?.getOrNull(ARTIFACT_SHA_FIELD)
    val declaredBytes = artifact?.getOrNull(ARTIFACT_BYTES_FIELD)?.toLongOrNull()
    return when {
        !entryOk -> rejectInto(
            issues,
            FreshCode.ARTIFACT_ENTRY,
            "manifest 缺 `artifact ... $ERBC_PROGRAM_FILE_NAME` 条目：$manifestPath",
        )
        declaredSha == null || !declaredSha.equals(programSha, ignoreCase = true) -> rejectInto(
            issues,
            FreshCode.ARTIFACT_SHA,
            "program.erbc 与 manifest 登记的 sha256 不一致：清单 $declaredSha，实际 $programSha",
        )
        declaredBytes != container.program.length() -> rejectInto(
            issues,
            FreshCode.ARTIFACT_SIZE,
            "program.erbc 大小与 manifest 登记不一致：清单 ${declaredBytes ?: "?"}，实际 ${container.program.length()}",
        )
        else -> programSha
    }
}

/**
 * 解析 `source <相对路径> <字节数> <sha256>` 行（右切口径见 ManifestLines 的
 * [splitHashLine] KDoc：路径可含空格，必须从右往左切）。
 */
fun collectSources(lines: List<String>): List<HashLine> =
    lines.filter { it.startsWith("source ") }
        .mapNotNull { line -> splitHashLine(line.removePrefix("source ")) }

/**
 * 语料文件集（相对路径，已排序）：`.erb`/`.erh`（大小写不敏感）且非 `GOLDEN_` 前缀。
 * 与 erbcc `CorpusCompile.listCorpusFiles` / buildSrc 的 walk 同口径。
 */
fun collectCorpusFiles(corpus: File): List<String> = corpusSourcesOf(corpus)

/** 文件 SHA-256 小写十六进制（流式，328 MB 的 program.erbc 不整份进堆）。 */
fun sha256Of(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    RandomAccessFile(file, "r").use { input ->
        val buffer = ByteArray(STREAM_BUFFER_BYTES)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it.toInt() and BYTE_MASK) }
}

/**
 * 单个源文件的对账：磁盘 sha 走补丁链（ManifestLines 的 [walkPatchChain]）能走到清单
 * 登记 sha ⇒ [SourceVerdict.Reconciled]；走不到 ⇒ 大小、sha 逐位对账。表达式形。
 */
private fun judgeSourceFile(
    corpus: File,
    source: HashLine,
    traces: List<CorpusPatchTrace>,
): SourceVerdict {
    val file = File(corpus, source.rel)
    val actualSha = if (file.isFile) sha256Of(file) else ""
    val chain = if (file.isFile) walkPatchChain(traces, actualSha) else emptyList<CorpusPatchTrace>() to ""
    val chained = chain.first.isNotEmpty() && source.sha != null && chain.second.equals(source.sha, ignoreCase = true)
    return when {
        !file.isFile -> SourceVerdict.Fatal(
            FreshIssue(FreshCode.SOURCE_MISSING, "语料文件缺失或 manifest 行结构不对：source ${source.rel}"),
        )
        // 编译期补丁的预期形状：磁盘仍是病灶版（语料根只读，补丁只在 staging 副本上生效）、
        // 清单登记链尾修后版，整条链的 sha 与留痕行逐字一致才豁免；豁免口只此一处。
        chained -> SourceVerdict.Reconciled(chain.first)
        file.length() != source.bytes -> SourceVerdict.Fatal(
            FreshIssue(
                FreshCode.SOURCE_SIZE,
                "语料文件大小变了：${source.rel}（清单 ${source.bytes}，实际 ${file.length()}）→ 语料改过但没重编",
            ),
        )
        !actualSha.equals(source.sha, ignoreCase = true) -> SourceVerdict.Fatal(
            FreshIssue(
                FreshCode.SOURCE_CHANGED,
                "语料文件 sha256 变了：${source.rel}（清单 ${source.sha}，实际 $actualSha）→ 语料改过但没重编",
            ),
        )
        else -> SourceVerdict.Unchanged
    }
}

/** [judgeSourceFile] 的单文件结论。 */
private sealed interface SourceVerdict {
    /** 磁盘 sha 经补丁链豁免，[chain] 是放行环（留痕文案由 [JudgeRun] 组装）。 */
    data class Reconciled(val chain: List<CorpusPatchTrace>) : SourceVerdict

    /** 大小/sha 逐位对上了（无补丁或链走不到但逐位一致）。 */
    object Unchanged : SourceVerdict

    /** 致命漂移（缺失 / 大小变 / sha 变）。 */
    data class Fatal(val issue: FreshIssue) : SourceVerdict
}



/** 随包清单认识的格式版本（CMP-74），与 erbcc `ErbcArtifacts.MANIFEST_FORMAT` 同值。 */
const val KOTERA_MANIFEST_FORMAT = 2

/** 容器文件名（与 erbcc `ArtifactFreshness.ERBC_PROGRAM_FILE_NAME` 同值同源）。 */
const val ERBC_PROGRAM_FILE_NAME = "program.erbc"

/** 容器 magic（`MappedErbc` 判据的字面值）。 */
private const val ERBC_MAGIC = "ERBC"

/** magic 段字节数。 */
private const val ERBC_MAGIC_BYTES = 4

/** 头内版本低字节偏移（u16 小端）。 */
private const val HEAD_VERSION_LSB = 4

/** 头内版本高字节偏移。 */
private const val HEAD_VERSION_MSB = 5

/** u16 高字节左移位数。 */
private const val VERSION_MSB_SHIFT = 8

/** u8 掩码。 */
private const val BYTE_MASK = 0xff

/** `artifact` 行字段数：`artifact <rel> <bytes> <sha256>`。 */
private const val ARTIFACT_ROW_FIELDS = 4

/** `artifact` 行里 rel 字段下标。 */
private const val ARTIFACT_REL_FIELD = 1

/** `artifact` 行里字节数字段下标。 */
private const val ARTIFACT_BYTES_FIELD = 2

/** `artifact` 行里 sha256 字段下标。 */
private const val ARTIFACT_SHA_FIELD = 3

/** SHA-256 流式缓冲 1 MiB（位移写法）。 */
private const val STREAM_BUFFER_SHIFT = 20

/** SHA-256 流式缓冲字节数 = 1 shl [STREAM_BUFFER_SHIFT]。 */
private val STREAM_BUFFER_BYTES = 1 shl STREAM_BUFFER_SHIFT
