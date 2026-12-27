package com.kotera.port.buildlogic

import com.kotera.port.freshness.FreshExpectation
import com.kotera.port.freshness.ScenarioFixtures.Scenario
import com.kotera.port.freshness.ScenarioFixtures
import com.kotera.port.freshness.judge
import org.gradle.api.GradleException
import org.gradle.api.logging.Logging
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * buildSrc 五重验 × freshness-parity kernel 的**镜像基线闸**（CONTRACT-ERBCGATE1：以
 * buildSrc 五重验为唯一单源的消费面回归钉）。
 *
 * `scenarios.tsv` 的 23 行（:tools:freshness-parity 资源，与 FreshnessParityTest 同表）
 * 逐行同跑两侧：
 * - buildSrc 侧 = [verifyErbcFreshness]（hard 形，调用形与 stageGameAssets 一致：指纹三件
 *   全部由本仓 [expectedErbccVersion] / [compilerDigestOf] / [corpusPatchesDigest] 现算）；
 * - kernel 侧 = [judge]（同一批现算值组装 [FreshExpectation]）。
 *
 * 逐行断言（TASKBOOK §3）：
 * - `expect_mirror` 分类（verified / version-only / reject / caller-stale）两侧同判；
 * - reject/caller-stale 行：**reject 文案逐字** —— GradleException.message ==
 *   [ERBC_FRESHNESS_REJECT_PREFIX] + kernel 首条 detail，且 kernel
 *   首条 `code.name == expect_kernel_first`（`:130 形`：junit4 的 fail(...) 返回 void，
 *   取值用 `?: throw AssertionError(...)`）；
 * - verified 行：buildSrc 返回串 == kernel summary（逐字），version-only 同理。
 *
 * version-only 行的调用形：调用方给不出语料根（corpusRoot=null），manifest 的
 * corpus-root 指向不存在的路径 —— 与 stageGameAssets 的兜底调用一致。
 * 夹具的版本串按 ScenarioFixtures 缺省写进 fixture repo 的 Version.kt，caller 侧一律用
 * [expectedErbccVersion] 现算 —— 与 buildSrc 真实调用形（读 repo 单源）逐字同口径。
 */
class ScenarioMirrorTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val scenarios: List<Scenario> by lazy {
        ScenarioFixtures.parseScenarios(
            ScenarioMirrorTest::class.java.getResourceAsStream(SCENARIOS_RESOURCE)!!
                .readBytes().toString(Charsets.UTF_8),
        )
    }

    @Test
    fun `基线 23 行两侧逐行镜像`() {
        assertEquals("基线行数漂移须两侧同波改", 23, scenarios.size)
        scenarios.forEach { mirror(it) }
    }

    /** 单行镜像：两侧同判 + reject 文案逐字等式。 */
    private fun mirror(s: Scenario) {
        val fx = ScenarioFixtures.build(s, tmp.root, FreshExpectation(null, null, null), null)
        val fingerprint = compilerDigestOf(fx.repoRoot)
        val expectation = FreshExpectation(
            version = expectedErbccVersion(fx.repoRoot),
            digest = fingerprint.first,
            fileCount = fingerprint.second,
        )
        val corpusArg = if (s.expectMirror == "version-only") null else fx.corpusRoot
        val judgment = judge(fx.erbcDir, corpusArg, expectation, corpusPatchesDigest(fx.repoRoot))

        // ---- buildSrc 侧（hard 形；reject 以 GradleException 形捕获）----
        val gradle = runCatching {
            verifyErbcFreshness(
                fx.erbcDir,
                corpusArg,
                hard = true,
                repoRoot = fx.repoRoot,
                logger = Logging.getLogger("ScenarioMirrorTest"),
            )
        }
        val thrown = gradle.exceptionOrNull()
        val outcome = gradle.getOrNull()

        when (s.expectMirror) {
            "verified" -> {
                assertNull("${s.id} 应 verified：$thrown issues=${judgment.issues}", thrown)
                assertTrue("${s.id} summary 形状：$outcome", outcome!!.startsWith("verified("))
                assertTrue("${s.id} kernel 侧应同判 verified：${judgment.issues}", judgment.ok)
                assertEquals(
                    "${s.id} buildSrc 返回串必须与 kernel summary 逐字一致",
                    judgment.summary,
                    outcome,
                )
            }
            "version-only" -> {
                assertNull("${s.id} version-only 不应是拒绝：$thrown", thrown)
                assertEquals("${s.id} version-only 串逐字", "version-only(源的 sha 未对账：找不到语料根)", outcome)
                assertEquals("${s.id} kernel 同判", "version-only(源的 sha 未对账：找不到语料根)", judgment.summary)
            }
            else -> {
                assertNull("${s.id} 应 reject（抛出）", outcome)
                assertNotNull("${s.id} kernel 侧应同判拒绝（首码缺失）", judgment.first)
                val first = judgment.first!!
                val strict = thrown as? GradleException
                assertNotNull("${s.id} hard 形必须抛 GradleException，实际 $thrown", strict)
                assertEquals("${s.id} kernel 首码漂移", s.expectKernelFirst, first.code.name)
                assertEquals(
                    "${s.id} reject 文案两侧逐字漂移",
                    ERBC_FRESHNESS_REJECT_PREFIX + first.detail,
                    strict!!.message,
                )
            }
        }
    }

    private companion object {
        const val SCENARIOS_RESOURCE = "/com/kotera/port/freshness/scenarios.tsv"
    }
}
