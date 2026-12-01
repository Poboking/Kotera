package com.eratw.port.freshness

import com.eratw.port.core.Version
import com.eratw.port.freshness.FreshCode
import com.eratw.port.freshness.ScenarioFixtures.Scenario
import com.eratw.port.erbcc.compile.ArtifactFreshness
import com.eratw.port.erbcc.compile.ErbcCompilerDigest
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory

/**
 * erbc 新鲜度两侧对拍（CONTRACT-ERBCGATE1 的 parity 闸）。
 *
 * 基线 = `scenarios.tsv` 的 23 行（buildSrc 的 ScenarioMirrorTest 同表同口径）：每行两侧
 * 同跑 —— kernel [judge] 与 erbcc [ArtifactFreshness.check] —— 断言：
 * 1. kernel 首码 == 行的 `expect_kernel_first`（reject/caller-stale），verified 行 ok，
 *    version-only 行 summary 逐字；
 * 2. erbcc runtime 集 == 行的 `expect_erbcc`（**逐条逐序**，含 META_MISSING 这类装置面
 *    预期，见表头注释）；
 * 3. kernel 首码经 [ArtifactFreshness.parityKinds] 的对应集在 erbcc runtime 集里至少落
 *    一条（verified 行对应集为空，跳过）—— 表内对应必须真的在 runtime 落地。
 *
 * `version-only` 行的调用形与 buildSrc 一致：调用方给不出语料根（null），manifest 的
 * `corpus-root` 指向不存在的路径；erbcc 侧没有 version-only 形态（corpusRoot 是必传参），
 * 按实参语料根正常走完，runtime 集如实钉。
 */
class FreshnessParityTest {

    /** parity 独有的补充场景（不进 23 行基线，只为把表内 mapped 对应在两侧跑实）。 */
    private val extraScenarios = listOf(
        Scenario(
            id = "S-PARITY-SET-REMOVE",
            ops = listOf("corpus-remove:sub/b.erh"),
            expectMirror = "reject",
            expectKernelFirst = "SOURCE_SET",
            expectErbcc = listOf("META_MISSING", "SOURCE_MISSING"),
        ),
        Scenario(
            id = "S-PARITY-SOURCE-SIZE",
            ops = listOf("corpus-grow:a.ERB"),
            expectMirror = "reject",
            expectKernelFirst = "SOURCE_SIZE",
            expectErbcc = listOf("META_MISSING", "SOURCE_CHANGED"),
        ),
    )

    private fun scenarios(): List<Scenario> = ScenarioFixtures.parseScenarios(
        FreshnessParityTest::class.java.getResourceAsStream(SCENARIOS_RESOURCE)!!
            .readBytes().toString(Charsets.UTF_8),
    )

    @TestFactory
    fun `基线场景两侧逐行对拍`(): List<DynamicTest> =
        (scenarios() + extraScenarios).map { s ->
            DynamicTest.dynamicTest(s.id) { runScenario(s) }
        }

    /** fixture 现算指纹与 erbcc 编译器指纹口径互钉（CONTRACT §2 的「不新造第三份口径」）。 */
    @Test
    fun `fixture 现算指纹与 erbcc ErbcCompilerDigest 同口径`() {
        val work = Files.createTempDirectory("parity-pin")
        val fx = ScenarioFixtures.build(
            Scenario("S-PARITY-PIN", emptyList(), "verified", "-", emptyList()),
            work.toFile(),
            FreshExpectation(Version.VERSION, null, null),
            null,
        )
        val (digest, count) = fixtureCompilerDigest(fx.repoRoot)
        val erbccSide = ErbcCompilerDigest.compute(fx.repoRoot.toPath())
        assertEquals(erbccSide.digest, digest, "fixture 指纹口径与 erbcc 现算必须逐字节同源")
        assertEquals(erbccSide.fileCount, count, "参与计算的 .kt 文件数必须一致")
        val manifestText = fx.manifest.readText()
        assertTrue(manifestText.contains("compiler-digest $digest"), "manifest 登记值 = 现算值")
        assertTrue(manifestText.contains("compiler-sources $count"), "compiler-sources = 现算文件数")
        work.toFile().deleteRecursively()
    }

    /** 单场景两侧对拍（断言 1/2/3 见类 KDoc）。 */
    private fun runScenario(s: Scenario) {
        val work = Files.createTempDirectory("parity-${s.id}")
        val fx = ScenarioFixtures.build(
            s,
            work.toFile(),
            FreshExpectation(Version.VERSION, null, null),
            null,
        )
        val digest = fixtureCompilerDigest(fx.repoRoot)
        val expectation = FreshExpectation(
            fixtureVersionOf(fx.repoRoot),
            digest.first,
            digest.second,
        )
        val corpusArg = if (s.expectMirror == "version-only") null else fx.corpusRoot
        val judgment = judge(fx.erbcDir, corpusArg, expectation, fixturePatchesDigestOf(fx.repoRoot))

        // ---- kernel 侧（断言 1）----
        when (s.expectMirror) {
            "verified" -> {
                assertTrue(judgment.ok, "${s.id} kernel 应判过：${judgment.issues}")
                assertTrue(
                    judgment.summary!!.startsWith("verified("),
                    "${s.id} verified summary 形状：${judgment.summary}",
                )
            }
            "version-only" -> {
                assertEquals(FreshCode.VERSION_ONLY, judgment.outcome, "${s.id} outcome")
                assertEquals(
                    "version-only(源的 sha 未对账：找不到语料根)",
                    judgment.summary,
                    "${s.id} version-only 串逐字",
                )
            }
            else -> {
                assertFalse(judgment.ok, "${s.id} kernel 应判红")
                assertEquals(
                    s.expectKernelFirst,
                    judgment.firstCode.name,
                    "${s.id} kernel 首码漂移：${judgment.issues}",
                )
            }
        }

        // ---- erbcc 侧（断言 2：runtime 集逐条逐序）----
        val report = ArtifactFreshness.check(fx.outDir.toPath(), fx.corpusRoot.toPath(), fx.repoRoot.toPath())
        val kinds = report.issues.map { it.kind.name }
        assertEquals(s.expectErbcc, kinds, "${s.id} erbcc runtime 集漂移：${report.issues}")

        // ---- 对应闸（断言 3：表内对应在 runtime 至少落一条）----
        if (!judgment.ok) {
            val mapped = ArtifactFreshness.parityKinds(judgment.firstCode.name)
            assertTrue(
                mapped.isEmpty() || mapped.any { it.name in kinds },
                "${s.id} kernel 首码 ${judgment.firstCode.name} 的对应集 $mapped 在 erbcc runtime 集里一条都没落",
            )
        }
        work.toFile().deleteRecursively()
    }

    /** `scenarios.tsv` 的 classpath 资源名。 */
    private companion object {
        const val SCENARIOS_RESOURCE = "/com/eratw/port/freshness/scenarios.tsv"
    }
}
