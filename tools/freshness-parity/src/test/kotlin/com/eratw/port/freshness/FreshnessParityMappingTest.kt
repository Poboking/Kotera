package com.eratw.port.freshness

import com.eratw.port.erbcc.compile.ArtifactFreshness
import com.eratw.port.freshness.ScenarioFixtures.Scenario
import com.eratw.port.erbcc.compile.FreshnessIssueKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable

/**
 * code-kind 映射闸（TASKBOOK §5 绊线 2/3 的落点）。
 *
 * 三道判据：
 * 1. **表内每行两侧都有实现**：`code-kind-mapping.tsv` 的每一行，kernel 侧能在
 *    [FreshCode] 枚举里点到位、erbcc 侧能在 [FreshnessIssueKind] 里点到位、且
 *    [ArtifactFreshness.parityKinds]（KIND_MAP）里真有这条落点；
 * 2. **表外 code 两侧逐字相同**：KIND_MAP 里名字不同（mapped）的对应必须全部进表 ——
 *    表外不允许存在「名字不同却没登记」的对应；同名（same）对应两侧枚举名逐字相等；
 * 3. **无同名撞车**：单侧独有的码位（kernel 独有 = KIND_MAP 空表；erbcc 独有 = 表内
 *    erbcc 列没出现的 kind）不得在另一侧存在同名码位 —— 防止「名字撞了但语义没对齐」
 *    的静默误配。
 *
 * 另钉：KIND_MAP 的键集必须与 [FreshCode] 枚举完全相等（防枚举改名后字符串键漂移）、
 * scenarios.tsv 的 expect 列必须落在两侧枚举与四类 expect_mirror 之内。
 */
class FreshnessParityMappingTest {

    private val mappingRows: List<Triple<String, String, String>> = tsvLines(CODE_KIND_RESOURCE)
        .map { line ->
            val cols = line.split('\t')
            Triple(cols[0], cols[1], cols[2])
        }
        .toList()

    private val scenarios: List<Scenario> = ScenarioFixtures.parseScenarios(
        // parseScenarios 自己吞注释行与表头（tsvLines 已跳过表头，不能再经它）。
        FreshnessParityMappingTest::class.java.getResourceAsStream(SCENARIOS_RESOURCE)!!
            .readBytes().toString(Charsets.UTF_8),
    )

    /** 绊线 3（表内每行两侧都有实现）：枚举位 + KIND_MAP 落点 + relation=same 逐字同名。 */
    @Test
    fun `映射表每行两侧都有实现`() {
        assertTrue(mappingRows.isNotEmpty(), "映射表不能是空的")
        for ((kernel, erbcc, relation) in mappingRows) {
            val code = FreshCode.valueOf(kernel)
            val kind = FreshnessIssueKind.valueOf(erbcc)
            assertTrue(
                ArtifactFreshness.parityKinds(kernel).contains(kind),
                "$kernel → $erbcc 必须是 KIND_MAP 的真实落点",
            )
            if (relation == "same") {
                assertEquals(code.name, kind.name, "relation=same 的行两侧必须逐字同名：$kernel")
            }
        }
    }

    /** 绊线 2（表外 code 两侧逐字相同）＋ KIND_MAP ↔ 表逐条一致。 */
    @Test
    fun `KIND_MAP 与映射表逐条一致且表外对应逐字同名`() {
        val tablePairs = mappingRows.map { it.first to it.second }.toSet()
        // KIND_MAP 的全量非空对应：key 走 FreshCode 枚举（不是字符串清单），value 走 KIND_MAP。
        val mapPairs = FreshCode.entries
            .flatMap { code -> ArtifactFreshness.parityKinds(code.name).map { code.name to it.name } }
            .toSet()
        assertEquals(mapPairs, tablePairs, "KIND_MAP 的非空对应与映射表必须逐条一致（双向）")
        // mapped（名字不同）的对应必须全部在表内 = 表外不存在「名字不同却没登记」的对应；
        // same（同名）的对应 = 表外同形，两侧逐字相同（表内 relation=same 行已在绊线 3 钉过）。
        for ((kernel, erbcc) in mapPairs) {
            if (kernel != erbcc) {
                assertTrue(
                    mappingRows.any { it.first == kernel && it.second == erbcc && it.third == "mapped" },
                    "$kernel → $erbcc 名字不同，必须以 relation=mapped 登记进映射表",
                )
            }
        }
    }

    /** KIND_MAP 键集 = FreshCode 枚举全集（防枚举改名后字符串键漂移/缺键）。 */
    @Test
    fun `KIND_MAP 键集与 FreshCode 枚举完全相等`() {
        assertEquals(
            FreshCode.entries.map { it.name }.toSet(),
            ArtifactFreshness.parityCodeNames(),
            "KIND_MAP 的键必须恰好是 FreshCode 全集（空表形态也算键）",
        )
    }

    /** 绊线 3（无同名撞车）：单侧独有码位不得在另一侧同名。 */
    @Test
    fun `单侧独有码位无同名撞车`() {
        val kernelOnly = FreshCode.entries.filter { ArtifactFreshness.parityKinds(it.name).isEmpty() }
        val mappedKinds = mappingRows.map { it.second }.toSet()
        for (code in kernelOnly) {
            assertTrue(
                FreshnessIssueKind.entries.none { it.name == code.name },
                "kernel 独有码 ${code.name} 不得与 erbcc kind 同名（误配面）",
            )
        }
        for (kind in FreshnessIssueKind.entries) {
            if (kind.name in mappedKinds) continue
            assertTrue(
                FreshCode.entries.none { it.name == kind.name },
                "erbcc 侧表外 kind ${kind.name} 若与 kernel 码同名，必须在映射表登记 same 行",
            )
        }
    }

    /** scenarios.tsv 的 expect 列落在两侧枚举与四类 expect_mirror 之内。 */
    @Test
    fun `基线场景表的 expect 列合法`() {
        assertEquals(23, scenarios.size, "基线 = 23 行（TASKBOOK §3），改行数须两侧同波改")
        val mirrors = setOf("verified", "version-only", "reject", "caller-stale")
        for (s in scenarios) {
            assertTrue(s.expectMirror in mirrors, "${s.id} expect_mirror 非法：${s.expectMirror}")
            if (s.expectKernelFirst != "-") {
                FreshCode.valueOf(s.expectKernelFirst) // 非法名直接抛
            } else {
                assertTrue(
                    s.expectMirror == "verified" || s.expectMirror == "version-only",
                    "${s.id} 首码为 `-` 的行只能是 verified / version-only",
                )
            }
            for (kind in s.expectErbcc) {
                FreshnessIssueKind.valueOf(kind) // 非法名直接抛
            }
            if (s.expectErbcc.isEmpty() && s.expectMirror != "verified") {
                assertTrue(
                    s.expectMirror == "version-only",
                    "${s.id} 非 verified 行的 erbcc runtime 集不能为空（version-only 例外：erbcc 无该形态）",
                )
            }
        }
        assertEquals(
            scenarios.map { it.id }.distinct().size,
            scenarios.size,
            "场景 id 不得重复",
        )
    }

    /**
     * 语料 env 闸（TASKBOOK §5 绊线 1）：`requires=corpus` 的用例缺 env 必须**判红不 skip**，
     * 点名缺哪个变量、期望指向 `.../ERB` 子树、出处 AGENTS §5 —— 防「宿主注入 4.980 根
     * 让 V4_981 列用例静默走错列」的假绿。
     *
     * 本用例自身要读语料 env：没有 env（公开仓自足构建）时无从判定，按仓外输入档不生成；
     * 私有仓 / 注入过 `ERATW_CORPUS` + `ERATW_GAMEDIR` 的 CI 里照常执行。
     */
    @EnabledIfEnvironmentVariable(named = "ERATW_CORPUS", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "ERATW_GAMEDIR", matches = ".+")
    @Test
    fun `语料 env 闸：缺 env 或指向非 ERB 子树必须判红不跳过`() {
        val corpus = System.getenv("ERATW_CORPUS")
        val gameDir = System.getenv("ERATW_GAMEDIR")
        val missing = listOfNotNull(
            "ERATW_CORPUS".takeIf { corpus.isNullOrBlank() },
            "ERATW_GAMEDIR".takeIf { gameDir.isNullOrBlank() },
        )
        assertTrue(
            missing.isEmpty(),
            "缺少环境变量 $missing：必须显式 export（宿主注入值可能是 4.980 根）；" +
                "ERATW_CORPUS 必须指向 <游戏根>/ERB 子树（出处 AGENTS §5）",
        )
        assertTrue(
            corpus!!.replace('\\', '/').endsWith("/ERB", ignoreCase = true),
            "ERATW_CORPUS 必须指向 .../ERB 子树（实得 $corpus；出处 AGENTS §5）",
        )
        assertTrue(
            !gameDir!!.replace('\\', '/').endsWith("/ERB", ignoreCase = true),
            "ERATW_GAMEDIR 应指游戏根而不是 ERB 子树（实得 $gameDir；出处 AGENTS §5）",
        )
    }

    /** parityKinds 对未知码缺项即抛（E5 的 getValue 口径）。 */
    @Test
    fun `parityKinds 对未知码缺项即抛`() {
        val e = assertFailsWith<IllegalStateException> {
            ArtifactFreshness.parityKinds("NOT_A_FRESH_CODE")
        }
        assertTrue(e.message!!.contains("缺项"), "缺项文案要点名口径漂移：${e.message}")
    }

    private companion object {
        const val CODE_KIND_RESOURCE = "/com/eratw/port/freshness/code-kind-mapping.tsv"
        const val SCENARIOS_RESOURCE = "/com/eratw/port/freshness/scenarios.tsv"

        /** 读 classpath TSV，去掉表头与注释行。 */
        private fun tsvLines(resource: String): Sequence<String> =
            FreshnessParityMappingTest::class.java.getResourceAsStream(resource)!!
                .readBytes().toString(Charsets.UTF_8)
                .lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("#") }
                .drop(1)
    }
}
