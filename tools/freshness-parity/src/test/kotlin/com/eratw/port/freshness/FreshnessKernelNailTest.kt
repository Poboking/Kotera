package com.eratw.port.freshness

import com.eratw.port.core.Version
import com.eratw.port.freshness.ScenarioFixtures.Scenario
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * kernel 五重验的逐分支钉子（TASKBOOK §0「detail 文案是判据面，一字不许漂」的执行面）。
 *
 * parity/mirror 套件钉「两侧结论是否一致」；本套件钉 **kernel 自身的判定与文案**：
 * 每个拒绝分支构造最小破坏夹具，断言首码 + detail 全文（含路径、sha、计数的实际插值）；
 * 非致命支路（旧格式告警 / 语料根缺席 / 补丁留痕放行）断言 note 全文与 verified /
 * version-only 的 summary 逐字；FreshExpectation 的 both-or-neither require 直接抛断。
 * 夹具一律走 [ScenarioFixtures]（与基线同源），场景用内联 [Scenario]（不走
 * scenarios.tsv —— 本套件不在 23 行基线里，是它的分支级补钉）。
 */
class FreshnessKernelNailTest {

    /** 基线自洽场景（S-FRESH 同参；nail 各用例在它上面做单点破坏）。 */
    private fun freshScenario(id: String, ops: List<String>) = Scenario(id, ops, "verified", "-", emptyList())

    /**
     * 造夹具并跑 kernel judge（expectation 与 buildSrc 同形：现算版本 + 指纹对）。
     * [patches] 在夹具建成后取补丁资产指纹（默认 null = 补丁面缺席）。
     */
    private fun nail(
        scenario: Scenario,
        patches: (ScenarioFixtures.Fixture) -> Pair<String, Int>? = { null },
    ): Pair<ScenarioFixtures.Fixture, FreshJudgment> {
        val work = Files.createTempDirectory("nail-${scenario.id}")
        val fx = ScenarioFixtures.build(scenario, work.toFile(), FreshExpectation(Version.VERSION, null, null), null)
        val digest = fixtureCompilerDigest(fx.repoRoot)
        val judgment = judge(
            fx.erbcDir,
            fx.corpusRoot,
            FreshExpectation(fixtureVersionOf(fx.repoRoot), digest.first, digest.second),
            patches(fx),
        )
        return fx to judgment
    }

    /** 单 op 快捷式（补丁指纹按夹具现算）。 */
    private fun nailOp(
        id: String,
        op: String,
        patches: (ScenarioFixtures.Fixture) -> Pair<String, Int>? = { fixturePatchesDigestOf(it.repoRoot) },
    ): Pair<ScenarioFixtures.Fixture, FreshJudgment> = nail(freshScenario(id, op.split(';')), patches)

    // ---- manifest 面 ---------------------------------------------------------

    @Test
    fun `manifest 缺失即拒且文案逐字`() {
        val (fx, j) = nailOp("S-NAIL-MANIFEST-MISSING", "delete:manifest", patches = { null })
        assertEquals(FreshCode.MANIFEST_MISSING, j.firstCode)
        assertEquals(
            "erbc 目录缺 manifest.txt（${fx.erbcDir}）→ 无法证明产物出自当前编译器/当前语料；" +
                "先跑 ./gradlew :tools:erbcc:compileCorpus，或用 -PeratwErbcDir 指向最新产物目录",
            j.first!!.detail,
        )
    }

    @Test
    fun `清单格式过新即拒且文案逐字`() {
        val (_, j) = nailOp("S-NAIL-FORMAT-NEW", "set:manifest-format=3", patches = { null })
        assertEquals(FreshCode.MANIFEST_FORMAT, j.firstCode)
        assertEquals(
            "manifest 格式 3 比本打包脚本认识的 2 新：升级打包脚本后再出包（旧脚本猜新字段会把清单对账跳过）",
            j.first!!.detail,
        )
    }

    @Test
    fun `缺 manifest-format 行走旧格式告警但仍 verified`() {
        val (_, j) = nailOp("S-NAIL-FORMAT-OLD", "remove:manifest-format")
        assertTrue(j.ok, "旧格式 v1 宽松放行：${j.issues}")
        val note = j.notes.single()
        assertFalse(note.lifecycle, "旧格式告警走 warn 级")
        assertEquals(
            "manifest 无 manifest-format 行（旧格式 v1，artifacts 只登记 program.erbc）：" +
                "随包清单会按实际文件补 package 段；建议重跑 ./gradlew :tools:erbcc:compileCorpus 拿新格式",
            note.text,
        )
    }

    @Test
    fun `版本不符即拒且文案逐字`() {
        val (_, j) = nailOp("S-NAIL-VERSION", "set:erbcc=0.0.1-stale")
        assertEquals(FreshCode.VERSION_STALE, j.firstCode)
        assertEquals(
            "产物版本与当前编译器不一致：manifest 记 erbcc 0.0.1-stale，源码是 ${Version.VERSION} → " +
                "改过编译器就必须重编产物（./gradlew :tools:erbcc:compileCorpus）",
            j.first!!.detail,
        )
    }

    @Test
    fun `build-mode 非全量档即拒且文案逐字`() {
        val (_, j) = nailOp("S-NAIL-BUILDMODE", "set:build-mode=limited")
        assertEquals(FreshCode.BUILD_MODE, j.firstCode)
        assertEquals(
            "产物不是全量档（build-mode limited）：受限产物（--limit N）不得随包，" +
                "请用 :tools:erbcc:compileCorpus 的全量产物",
            j.first!!.detail,
        )
    }

    // ---- 编译器指纹面 ---------------------------------------------------------

    @Test
    fun `compiler-digest 缺行即拒且文案逐字`() {
        val (_, j) = nailOp("S-NAIL-DIGEST-MISSING", "remove:compiler-digest")
        assertEquals(FreshCode.COMPILER_STALE, j.firstCode)
        assertEquals(
            "manifest 没有 compiler-digest 行（旧编译器/旧格式产物）→ 无法证明产物出自当前编译器；" +
                "先跑 ./gradlew :tools:erbcc:compileCorpus 再出包",
            j.first!!.detail,
        )
    }

    @Test
    fun `compiler-digest 不符即拒且文案逐字`() {
        val fake = "e".repeat(DIGEST_HEX_LEN)
        val (fx, j) = nailOp("S-NAIL-DIGEST-STALE", "set:compiler-digest=$fake")
        val current = fixtureCompilerDigest(fx.repoRoot)
        assertEquals(FreshCode.COMPILER_STALE, j.firstCode)
        assertEquals(
            "产物由旧编译器产出：manifest compiler-digest $fake（compiler-sources ${current.second} 个），" +
                "当前编译器源码树 ${current.first}（${current.second} 个）→ " +
                "先跑 ./gradlew :tools:erbcc:compileCorpus 再出包",
            j.first!!.detail,
        )
    }

    @Test
    fun `补丁指纹缺行即拒且文案逐字`() {
        val (_, j) = nailOp("S-NAIL-PATCHES-MISSING", "patches-assets")
        assertEquals(FreshCode.PATCHES_STALE, j.firstCode)
        assertEquals(
            "manifest 没有 corpus-patches-digest 行（旧编译器产物）→ 无法证明产物含当前语料补丁" +
                "（当前 2 个补丁文件）；先跑 ./gradlew :tools:erbcc:compileCorpus 再出包",
            j.first!!.detail,
        )
    }

    @Test
    fun `补丁指纹不符即拒且文案逐字`() {
        val fake = "e".repeat(DIGEST_HEX_LEN)
        val (fx, j) = nailOp("S-NAIL-PATCHES-STALE", "patches-assets;set:corpus-patches-digest=$fake")
        val current = fixturePatchesDigestOf(fx.repoRoot)!!
        assertEquals(FreshCode.PATCHES_STALE, j.firstCode)
        assertEquals(
            "产物由旧补丁资产产出：manifest corpus-patches-digest $fake，" +
                "当前 ${current.first}（${current.second} 个文件）→ 语料补丁改过但没重编、补丁没进包；" +
                "先跑 ./gradlew :tools:erbcc:compileCorpus 再出包",
            j.first!!.detail,
        )
    }

    @Test
    fun `补丁面缺席不做补丁指纹判据`() {
        // patchesDigest=null（第三方语料根无 devtools/corpus-patches）⇒ 该判据不适用。
        val (_, j) = nail(freshScenario("S-NAIL-PATCHES-ABSENT", emptyList()))
        assertTrue(j.ok, "补丁面缺席 = 判据不适用：${j.issues}")
    }

    // ---- 容器面 -------------------------------------------------------------

    @Test
    fun `缺 program_erbc 即拒且文案逐字`() {
        val (fx, j) = nailOp("S-NAIL-PROGRAM-MISSING", "delete:program")
        assertEquals(FreshCode.ARTIFACT_MISSING, j.firstCode)
        assertEquals("erbc 目录缺 program.erbc：${fx.erbcDir}", j.first!!.detail)
    }

    @Test
    fun `容器头不足 6 字节即拒`() {
        val (fx, j) = nailOp("S-NAIL-SHORT-HEAD", "short-head")
        assertEquals(FreshCode.CONTAINER_INVALID, j.firstCode)
        assertTrue(
            j.first!!.detail.startsWith("program.erbc 读不出 6 字节头（") &&
                j.first!!.detail.endsWith("：${File(fx.erbcDir, ERBC_PROGRAM_FILE_NAME)}"),
            "文案形状：${j.first!!.detail}",
        )
    }

    @Test
    fun `magic 不对即拒且文案逐字（含 escape）`() {
        val (fx, j) = nailOp("S-NAIL-BADMAGIC", "fake-container")
        assertEquals(FreshCode.CONTAINER_MAGIC, j.firstCode)
        assertEquals(
            "program.erbc 头 magic 不是 ERBC（实际 'XRAY')：${File(fx.erbcDir, ERBC_PROGRAM_FILE_NAME)}",
            j.first!!.detail,
        )
    }

    @Test
    fun `container-version 与头不符即拒且文案逐字`() {
        val (_, j) = nailOp("S-NAIL-CONTAINER-VERSION", "set:container-version=3")
        assertEquals(FreshCode.CONTAINER_VERSION, j.firstCode)
        assertEquals(
            "manifest 的 container-version（3）与 program.erbc 头里的版本（1）不一致：清单与产物不同源",
            j.first!!.detail,
        )
    }

    // ---- 产物自证面 ---------------------------------------------------------

    @Test
    fun `artifact 条目缺失即拒且文案逐字`() {
        val (fx, j) = nailOp("S-NAIL-ARTIFACT-ENTRY", "remove:artifact")
        assertEquals(FreshCode.ARTIFACT_ENTRY, j.firstCode)
        assertEquals(
            "manifest 缺 `artifact ... ${ERBC_PROGRAM_FILE_NAME}` 条目：${fx.manifest}",
            j.first!!.detail,
        )
    }

    @Test
    fun `artifact sha 不符即拒且文案逐字`() {
        val (fx, j) = nailOp("S-NAIL-ARTIFACT-SHA", "artifact-sha")
        assertEquals(FreshCode.ARTIFACT_SHA, j.firstCode)
        val program = File(fx.erbcDir, ERBC_PROGRAM_FILE_NAME)
        val declaredSha = fx.manifest.readLines()
            .first { it.startsWith("artifact ") }.split(' ')[3]
        assertEquals(
            "program.erbc 与 manifest 登记的 sha256 不一致：清单 $declaredSha，实际 ${shaOf(program)}",
            j.first!!.detail,
        )
    }

    @Test
    fun `artifact 字节数不符即拒且文案逐字`() {
        val (fx, j) = nailOp("S-NAIL-ARTIFACT-SIZE", "artifact-size")
        assertEquals(FreshCode.ARTIFACT_SIZE, j.firstCode)
        val program = File(fx.erbcDir, ERBC_PROGRAM_FILE_NAME)
        assertEquals(
            "program.erbc 大小与 manifest 登记不一致：清单 999，实际 ${program.length()}",
            j.first!!.detail,
        )
    }

    // ---- 语料面 -------------------------------------------------------------

    @Test
    fun `source 计数不符即拒且文案逐字`() {
        val (_, j) = nailOp("S-NAIL-SOURCE-COUNT", "set:source-files=2")
        assertEquals(FreshCode.SOURCE_COUNT, j.firstCode)
        assertEquals(
            "manifest 的 source 条目数（3）与 source-files（2）不一致",
            j.first!!.detail,
        )
    }

    @Test
    fun `磁盘多出语料文件即拒且文案逐字`() {
        val (fx, j) = nailOp("S-NAIL-SET-ADD", "corpus-extra:extra/D.ERB")
        assertEquals(FreshCode.SOURCE_SET, j.firstCode)
        assertEquals(
            "语料文件集与产物清单不一致（清单 3 / 磁盘 4）：磁盘缺 []；" +
                "清单缺 [extra/D.ERB] → 语料改过但没重编（语料根 ${fx.corpusRoot}）",
            j.first!!.detail,
        )
    }

    @Test
    fun `磁盘缺语料文件即拒且文案逐字`() {
        val (fx, j) = nailOp("S-NAIL-SET-REMOVE", "corpus-remove:sub/b.erh")
        assertEquals(FreshCode.SOURCE_SET, j.firstCode)
        assertEquals(
            "语料文件集与产物清单不一致（清单 3 / 磁盘 2）：磁盘缺 [sub/b.erh]；" +
                "清单缺 [] → 语料改过但没重编（语料根 ${fx.corpusRoot}）",
            j.first!!.detail,
        )
    }

    @Test
    fun `语料文件大小变了即拒且文案逐字`() {
        val (fx, j) = nailOp("S-NAIL-SOURCE-SIZE", "corpus-grow:a.ERB")
        assertEquals(FreshCode.SOURCE_SIZE, j.firstCode)
        val f = File(fx.corpusRoot, "a.ERB")
        assertEquals(
            "语料文件大小变了：a.ERB（清单 ${BASE_A_BYTES}，实际 ${f.length()}）→ 语料改过但没重编",
            j.first!!.detail,
        )
    }

    @Test
    fun `语料文件内容变了即拒且文案逐字`() {
        val (fx, j) = nailOp("S-NAIL-SOURCE-SHA", "corpus-edit:a.ERB")
        assertEquals(FreshCode.SOURCE_CHANGED, j.firstCode)
        val actual = shaOf(File(fx.corpusRoot, "a.ERB"))
        val declared = shaOf("println A\n".toByteArray())
        assertEquals(
            "语料文件 sha256 变了：a.ERB（清单 $declared，实际 $actual）→ 语料改过但没重编",
            j.first!!.detail,
        )
    }

    @Test
    fun `GOLDEN_ 前缀文件不进文件集对账`() {
        val (_, j) = nailOp("S-NAIL-GOLDEN", "corpus-extra:GOLDEN_baseline.ERB")
        assertTrue(j.ok, "GOLDEN_ 采集文件不进对账：${j.issues}")
        assertTrue(j.summary!!.contains("源 3 个文件来自"), "verified 计数仍按 3 个：${j.summary}")
    }

    // ---- 语料根缺席 / version-only -------------------------------------------

    @Test
    fun `语料根找不到时报 version-only 且告警逐字`() {
        val (fx, _) = nailOp("S-NAIL-CORPUS-ROOT", "set:corpus-root=Z:/missing-corpus-root")
        // 调用方给不出语料根（null）⇒ 退回 manifest corpus-root（不存在）⇒ version-only。
        val j = judge(fx.erbcDir, null, expectationOf(fx), null)
        assertTrue(j.ok, "version-only 不是拒绝形态：${j.issues}")
        assertEquals(FreshCode.VERSION_ONLY, j.outcome)
        assertEquals("version-only(源的 sha 未对账：找不到语料根)", j.summary)
        val note = j.notes.single()
        assertFalse(note.lifecycle)
        assertEquals(
            "找不到语料根（既没给 -PeratwGameRoot/ERATW_GAMEDIR 的有效 ERB/，" +
                "manifest 的 corpus-root 也不在本机）→ CMP-66 只验到 version/容器摘要，**源 sha 未对账**",
            note.text,
        )
    }

    // ---- 语料补丁对账 -------------------------------------------------------

    @Test
    fun `补丁单笔_磁盘坏版清单修后版_按留痕行放行且文案逐字`() {
        val (_, j) = nail(freshScenario("S-NAIL-PATCH-SINGLE", listOf("patch-single:CB-001:K51.ERB")))
        assertTrue(j.ok, "留痕链能走到链尾 ⇒ 放行：${j.issues}")
        val note = j.notes.single()
        assertTrue(note.lifecycle, "放行留痕走 lifecycle 级")
        assertEquals(
            "CMP-66 语料补丁对账：K51.ERB 磁盘=病灶版 sha（CB-001 已在编译期 staging 副本按序应用，" +
                "manifest 登记链尾修后版）→ 按 corpus-patch 留痕放行",
            note.text,
        )
        assertTrue(j.summary!!.contains("，补丁 CB-001（对账放行 1 个目标）"), "summary 带补丁注记：${j.summary}")
    }

    @Test
    fun `补丁链式两笔_逐环对账放行`() {
        val (_, j) = nail(freshScenario("S-NAIL-PATCH-CHAIN2", listOf("patch-chain:CB-006:CB-008:K51.ERB")))
        assertTrue(j.ok, "链式放行：${j.issues}")
        assertEquals(
            "CMP-66 语料补丁对账：K51.ERB 磁盘=病灶版 sha（CB-006→CB-008 已在编译期 staging 副本按序应用，" +
                "manifest 登记链尾修后版）→ 按 corpus-patch 留痕放行",
            j.notes.single().text,
        )
        assertTrue(j.summary!!.contains("，补丁 CB-006,CB-008（对账放行 1 个目标）"), "链 id 逗号连接：${j.summary}")
    }

    @Test
    fun `补丁链式断口_照旧拒`() {
        val (fx, _) = nail(freshScenario("S-NAIL-PATCH-BROKEN", listOf("patch-chain:CB-006:CB-008:K51.ERB")))
        // 只留链尾那一环：磁盘是链头 bad，接不上任何 badSha ⇒ 不许豁免。
        rewriteManifest(fx.manifest) { it.filterNot { line -> line.startsWith("corpus-patch CB-006 ") } }
        val second = judge(fx.erbcDir, fx.corpusRoot, expectationOf(fx), null)
        assertEquals(FreshCode.SOURCE_SIZE, second.firstCode, "断链落回大小判红：${second.issues}")
    }

    @Test
    fun `补丁链尾与清单脱节_照旧拒`() {
        val (fx, _) = nail(freshScenario("S-NAIL-PATCH-DETACHED", listOf("patch-single:CB-001:K51.ERB")))
        // manifest 的 source 行登记别的 sha：链尾 fixed ≠ 清单 ⇒ 不豁免（同长内容 ⇒ sha 判红）。
        rewriteManifest(fx.manifest) { lines ->
            lines.map { line ->
                if (line.startsWith("source K51.ERB ")) {
                    "source K51.ERB $BAD_K51_BYTES ${shaOf("别的产物\n".toByteArray())}"
                } else {
                    line
                }
            }
        }
        val second = judge(fx.erbcDir, fx.corpusRoot, expectationOf(fx), null)
        assertEquals(FreshCode.SOURCE_CHANGED, second.firstCode, "链尾脱节落回 sha 判红：${second.issues}")
        assertTrue(second.first!!.detail.contains("K51.ERB"), "文案点名文件：${second.first!!.detail}")
    }

    @Test
    fun `缺留痕行_坏版磁盘配修后清单_照旧拒`() {
        val (fx, _) = nail(freshScenario("S-NAIL-PATCH-NOTRACE", listOf("patch-single:CB-001:K51.ERB")))
        rewriteManifest(fx.manifest) { it.filterNot { line -> line.startsWith("corpus-patch ") } }
        val second = judge(fx.erbcDir, fx.corpusRoot, expectationOf(fx), null)
        assertEquals(FreshCode.SOURCE_SIZE, second.firstCode, "无留痕不许豁免：${second.issues}")
    }

    @Test
    fun `补丁同 target 成环不死循环`() {
        val (fx, _) = nail(freshScenario("S-NAIL-PATCH-CYCLE", listOf("patch-single:CB-001:K51.ERB")))
        // 造自指环：CB-002 的 bad=fixed=同一 sha（环），walkPatchChain 的「未用留痕」必须退出。
        val k51Line = fx.manifest.readLines().first { it.startsWith("source K51.ERB ") }
        val sha = k51Line.split(' ')[3]
        fx.manifest.appendText("corpus-patch CB-002 K51.ERB $sha $sha\n")
        val second = judge(fx.erbcDir, fx.corpusRoot, expectationOf(fx), null)
        assertTrue(second.ok, "自指环必须退出且放行不受影响：${second.issues}")
    }

    // ---- 版本串转义 / FreshExpectation require -------------------------------

    @Test
    fun `版本串控制字符原样透传（判据面不加工）`() {
        val (_, j) = nailOp("S-NAIL-ESCAPE", "set:erbcc=x\u0007y")
        assertEquals(FreshCode.VERSION_STALE, j.firstCode)
        assertTrue(
            j.first!!.detail.contains("x\u0007y"),
            "version 文案与 buildSrc 逐字同源（控制字符原样透传）：${j.first!!.detail}",
        )
    }

    @Test
    fun `容器 magic 控制字符在文案里转义`() {
        val (fx, _) = nailOp("S-NAIL-MAGIC-ESCAPE", "fake-container")
        // 假容器 magic 换成含控制字符的四字节（artifact 行同步），只测 escape 面。
        val program = File(fx.erbcDir, ERBC_PROGRAM_FILE_NAME)
        val fake = byteArrayOf(0x58, 0x07, 0x59, 0x08) + byteArrayOf(2, 0) + ByteArray(FAKE_TAIL_BYTES)
        program.writeBytes(fake)
        val sha = shaOf(fake)
        rewriteManifest(fx.manifest) { lines ->
            lines.map { line ->
                val isArtifact = line.startsWith("artifact ")
                if (isArtifact) "artifact erbc.v1/${ERBC_PROGRAM_FILE_NAME} ${fake.size} $sha" else line
            }
        }
        val second = judge(fx.erbcDir, fx.corpusRoot, expectationOf(fx), null)
        assertEquals(FreshCode.CONTAINER_MAGIC, second.firstCode)
        assertTrue(
            second.first!!.detail.contains("实际 'X\\u0007Y\\u0008'"),
            "magic 不可见字符必须转义上屏：${second.first!!.detail}",
        )
    }

    @Test
    fun `FreshExpectation 的 digest 与 fileCount 必须同给同缺`() {
        val e = assertFailsWith<IllegalArgumentException> {
            FreshExpectation(Version.VERSION, "e".repeat(DIGEST_HEX_LEN), null)
        }
        assertTrue(e.message!!.contains("同给同缺"), "require 文案点名口径：${e.message}")
        // 三件全缺 = 合法（kernel 只测自身时跳过指纹判据）；version 单独给 = 合法（build 入参形）。
        FreshExpectation(null, null, null)
        FreshExpectation(Version.VERSION, null, null)
        FreshExpectation(null, "a".repeat(DIGEST_HEX_LEN), 3)
    }

    // ---- 工具 ---------------------------------------------------------------

    private fun expectationOf(fx: ScenarioFixtures.Fixture): FreshExpectation {
        val digest = fixtureCompilerDigest(fx.repoRoot)
        return FreshExpectation(fixtureVersionOf(fx.repoRoot), digest.first, digest.second)
    }

    private fun rewriteManifest(manifest: File, transform: (List<String>) -> List<String>) {
        manifest.writeText(transform(manifest.readLines()).joinToString("\n", postfix = "\n"))
    }

    private fun shaOf(bytes: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun shaOf(file: File): String = shaOf(file.readBytes())

    private companion object {
        const val DIGEST_HEX_LEN = 64

        /** 基线 a.ERB 的字节数（"println A\n"）。 */
        const val BASE_A_BYTES = 10

        /** 假容器载荷（4 + 2 + 35 = 41B）的尾部字节数。 */
        const val FAKE_TAIL_BYTES = 35

        /** 链头病灶版内容的字节数（"病灶版内容\n" = 5×3 + 1）。 */
        const val BAD_K51_BYTES = 16

        /** 链尾修后版内容的字节数（"修后版内容更长\n" = 7×3 + 1）。 */
        const val FIXED_K51_BYTES = 22
    }
}
