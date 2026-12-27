package com.kotera.port.boot

import com.kotera.port.core.host.LineBufferConsoleSink
import com.kotera.port.core.screen.RowShape
import com.kotera.port.core.screen.ScreenKey
import com.kotera.port.core.screen.ScreenKeyBuilder
import com.kotera.port.core.screen.ScreenRow
import com.kotera.port.core.screen.ScreenRowControl
import com.kotera.port.core.sql.RealSqlDriver
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 单次探测最多保留的采样帧数。 */
private const val MAX_SAMPLES = 2000

/** 开局链的目标往返数。 */
private const val PROBE_ROUNDS = 80

/** 契约要求覆盖的最少不同画面数。 */
private const val MIN_DISTINCT_KEYS = 5

/** 可复现指纹占比的下限。 */
private const val MIN_REPEAT_SHARE = 0.8

/** 「同指纹但行文本变了」采样对的最少数量。 */
private const val MIN_SAME_KEY_CHANGED_PAIRS = 1

/** 高频指纹榜与预览的条数上限。 */
private const val MAX_TOP_KEYS = 12

/** 报告里同屏变更对比最多列出的对数。 */
private const val MAX_CHANGE_PAIRS = 3

/** 每行预览截取的字符数。 */
private const val PREVIEW_CHARS = 48

/** 稳定标识与高频榜的十六进制基数。 */
private const val HEX_RADIX = 16

/**
 * HYBRID-UI-1 / W1 探测：屏结构指纹的稳定性 + 真实 4.981 语料屏覆盖。
 *
 * 两类用例：
 * 1. **合成屏**（任何时候可跑）：数值/角色名/颜色/时间变化不得改变指纹；函数键不同必须改变指纹；
 *    结构类别判定与片段上界估计符合契约；生产帧重载（frameSnapshot + publishedOptions）可用。
 * 2. **真实语料**（KOTERA_GAMEDIR 就绪时跑）：复用 [BootPlayChain] 的开局链，逐帧采样函数键与
 *    行文本，量化同屏变更稳定性、跨屏误判/碰撞、片段数与坐标合法性，并把读数写到
 *    build/w1-hybrid-probe.md（仓库文档由组内按该读数落盘）。
 *
 * 真实语料部分用 JUnit 假设跳过：语料缺失时报告 skipped，而不是静默全绿。
 */
class HybridW1CorpusProbeTest {

    @Test
    fun syntheticKeyIgnoresDynamicValues() {
        val names = setOf("太郎", "花子")
        val before = ScreenKeyBuilder.buildTexts(
            "MAIN",
            listOf("【状态】", "所持金：100 金", "時間：12:34", "名前：太郎", "体力：50"),
            names,
        )
        val after = ScreenKeyBuilder.buildTexts(
            "MAIN",
            listOf("【状态】", "所持金：250 金", "時間：23:59", "名前：花子", "体力：3"),
            names,
        )
        assertEquals(before.shapeHash, after.shapeHash, "同屏数值/角色名/时间变化不得改变指纹")
        assertEquals(before.rows, after.rows)
        assertEquals(before.stableId, after.stableId)

        val otherFunction = ScreenKeyBuilder.buildTexts(
            "OTHER",
            listOf("【状态】", "所持金：100 金", "時間：12:34", "名前：太郎", "体力：50"),
            names,
        )
        assertNotEquals(before.shapeHash, otherFunction.shapeHash, "函数键必须参与指纹")
    }

    @Test
    fun syntheticRowShapesAndFragmentBound() {
        val rows = listOf(
            ScreenRow(""),
            ScreenRow("【菜单】"),
            ScreenRow("体力：100"),
            ScreenRow(
                "[－] [＋]",
                listOf(
                    ScreenRowControl("－", "-1", 0, 3),
                    ScreenRowControl("＋", "+1", 4, 7),
                ),
            ),
            ScreenRow("攻击", listOf(ScreenRowControl("攻击", "1", 0, 4))),
            ScreenRow("说明文字"),
        )
        val key = ScreenKeyBuilder.build("TEST_FUNC", rows)
        assertEquals(
            listOf(
                RowShape.EMPTY,
                RowShape.HEADER,
                RowShape.KEY_VALUE,
                RowShape.STEPPER,
                RowShape.BUTTON_ROW,
                RowShape.TEXT,
            ),
            key.rows,
        )
        assertEquals(5, key.structuralFragments, "空行不产生片段；其余五个结构各算一段")
        assertEquals(key, ScreenKeyBuilder.build("TEST_FUNC", rows), "同一输入必须得到同一指纹")
    }

    @Test
    fun syntheticProductionFrameOverloadSeesButtons() {
        val sink = LineBufferConsoleSink(clientWidth = 24)
        sink.printLine("【菜单】")
        sink.printButton("开始", 1L)
        sink.print(" ")
        sink.printButton("退出", 2L)
        sink.newLine()
        val key = ScreenKeyBuilder.build("TITLE_LIKE", sink.frameSnapshot(), sink.publishedOptions())
        assertEquals(2, key.rows.size)
        assertEquals(RowShape.HEADER, key.rows[0])
        assertEquals(RowShape.BUTTON_ROW, key.rows[1], "生产帧的按钮行必须被识别")
        assertTrue(key.structuralFragments >= 2)
    }

    @Test
    fun realCorpusScreenIdentityProbe() {
        val probe = runCorpusProbe()
        assertNull(probe.outcome.codeEe, "真实语料屏探测不得出 CodeEE：${probe.outcome.codeEe}")
        assertNull(probe.outcome.error, "真实语料屏探测不得抛异常：${probe.outcome.error}")

        val nonBlank = probe.samples.map(::toObservation).filter { observation ->
            observation.key.rows.any { shape -> shape != RowShape.EMPTY }
        }
        assertTrue(nonBlank.isNotEmpty(), "真语料必须至少采到一屏非空内容")

        val metrics = computeMetrics(nonBlank)
        val reportPath = Path.of("build", "w1-hybrid-probe.md").toAbsolutePath()
        Files.createDirectories(reportPath.parent)
        Files.writeString(reportPath, renderReport(probe, nonBlank, metrics))

        println(
            "[W1-METRIC] functions=${metrics.distinctFunctions.size} keys=${metrics.distinctKeys.size} " +
                "stability=${metrics.stability} unstableFunctions=${metrics.unstableCount} " +
                "fragments=${metrics.fragmentsPerKey.sum()} illegal=${metrics.illegal.size}",
        )
        assertTrue(
            metrics.distinctKeys.size >= MIN_DISTINCT_KEYS,
            "契约要求覆盖至少 5 个不同画面，实际 ScreenKey：${metrics.distinctKeys}",
        )
        assertTrue(metrics.illegal.isEmpty(), "片段上界估计必须落在 1..行数：${metrics.illegal}")
        assertTrue(
            metrics.repeatShare >= MIN_REPEAT_SHARE,
            "可复现指纹占比必须不低于 0.8，实际 ${metrics.repeatShare}",
        )
        assertTrue(
            metrics.sameKeyChangedPairs >= MIN_SAME_KEY_CHANGED_PAIRS,
            "真语料必须至少有一对「同指纹但行文本变了」的采样，用于证明数值变更不污染指纹",
        )
    }

    /** 载入 4.981 语料根并跑一次开局链；语料缺失时按 JUnit 假设跳过。 */
    private fun runCorpusProbe(): ProbeRun {
        val gameRoot = GameRoot981.load()
        assumeTrue(gameRoot != null, "KOTERA_GAMEDIR 未就绪：跳过真实 4.981 语料屏探测")
        val root = requireNotNull(gameRoot) { "KOTERA_GAMEDIR 未就绪" }
        val sqlRoot = Path.of("build", "w1-probe-sql").toAbsolutePath().normalize()
        Files.createDirectories(sqlRoot)
        stagePluginAssets(root, sqlRoot)
        val sqlDriver = RealSqlDriver(sqlRoot)
        val samples = mutableListOf<BootPlayChain.Sample>()
        val outcome = BootPlayChain.run(
            observer = BootPlayChain.SampleObserver { sample ->
                if (samples.size < MAX_SAMPLES) samples += sample
            },
            inputs = "0,0,0,0,999,1001,1001,1001,999",
            rounds = PROBE_ROUNDS,
            sqlDriver = sqlDriver,
        )
        return ProbeRun(outcome, samples)
    }

    /** 一帧采样 → 屏身份观察值（函数键缺失时按非函数屏记）。 */
    private fun toObservation(sample: BootPlayChain.Sample): Observation {
        val function = sample.functionKey ?: "(none)"
        return Observation(function, ScreenKeyBuilder.buildTexts(function, sample.rows), sample.rows)
    }

    /** 汇总屏身份读数：稳定性、误判、碰撞、片段上界与可复现占比。 */
    private fun computeMetrics(nonBlank: List<Observation>): Metrics {
        val distinctFunctions = nonBlank.map { it.function }.distinct()
        val distinctKeys = nonBlank.map { it.key }.distinct()
        val byFunction = nonBlank.groupBy { it.function }
        val unstable = byFunction.filterValues { list ->
            list.map { it.key.shapeHash }.distinct().size > 1
        }
        val unstableExtra = unstable.values.sumOf { list -> list.map { it.key.shapeHash }.distinct().size - 1 }
        val stableHits = byFunction.values.sumOf { list ->
            list.groupingBy { it.key }.eachCount().values.maxOrNull() ?: 0
        }
        val stability = stableHits.toDouble() / nonBlank.size
        val shapeGroups = distinctKeys.groupBy { it.rows }
        val shapeCollisionGroups = shapeGroups.values.filter { keys ->
            keys.size > 1 && keys.map { it.function }.distinct().size > 1
        }
        val fragmentsPerKey = distinctKeys.map { it.structuralFragments }
        val illegal = distinctKeys.filter { key ->
            key.structuralFragments < 1 || key.structuralFragments > key.rows.size
        }
        val changedButStable = byFunction.values.count { list ->
            list.map { it.key.shapeHash }.distinct().size == 1 &&
                list.map { it.rows }.distinct().size > 1
        }
        // 相邻采样对：指纹不变但行文本变了 = 同屏数值/角色名等动态内容变更未污染指纹（契约 H3 的前后对比证据）。
        val sameKeyChangedPairs = nonBlank.zipWithNext().count { (a, b) ->
            a.key == b.key && a.rows != b.rows
        }
        val changePairs = nonBlank.zipWithNext()
            .filter { (a, b) -> a.key == b.key && a.rows != b.rows }
            .take(MAX_CHANGE_PAIRS)
        val keyHits = nonBlank.groupingBy { it.key }.eachCount()
        val repeatableKeys = keyHits.filterValues { it >= 2 }.keys
        val repeatShare = repeatableKeys.sumOf { keyHits.getValue(it) }.toDouble() / nonBlank.size
        val functionHits = distinctFunctions.associateWith { fn -> nonBlank.count { it.function == fn } }
        val topKeys = keyHits.entries.sortedByDescending { it.value }.take(MAX_TOP_KEYS).map { (key, hits) ->
            "${key.function}#${key.shapeHash.toString(HEX_RADIX)}×$hits"
        }
        return Metrics(
            distinctFunctions = distinctFunctions,
            distinctKeys = distinctKeys,
            unstableCount = unstable.size,
            unstableExtra = unstableExtra,
            stableHits = stableHits,
            stability = stability,
            shapeCollisionGroupCount = shapeCollisionGroups.size,
            fragmentsPerKey = fragmentsPerKey,
            illegal = illegal,
            changedButStable = changedButStable,
            sameKeyChangedPairs = sameKeyChangedPairs,
            changePairs = changePairs,
            keyHits = keyHits,
            repeatableKeys = repeatableKeys,
            repeatShare = repeatShare,
            functionHits = functionHits,
            topKeys = topKeys,
        )
    }

    /** 拼装报告正文（build/w1-hybrid-probe.md）：字段与文案沿用探测首发口径。 */
    private fun renderReport(probe: ProbeRun, nonBlank: List<Observation>, metrics: Metrics): String {
        val outcome = probe.outcome
        return buildString {
            appendLine("# W1 真实语料屏探测读数")
            appendLine()
            appendLine("- 语料：${outcome.corpus}")
            appendLine("- 编译文件数：${outcome.compiledFiles}（OOM 降级=${outcome.degradedByOom}）")
            appendLine("- 往返/回合/步数：${outcome.roundTrips} / ${outcome.turnsEnded} / ${outcome.steps}")
            appendLine("- 收口原因：${outcome.stoppedBy}；状态序列：${outcome.statesVisited}")
            appendLine("- 采样帧数：${probe.samples.size}（非空白 ${nonBlank.size}）")
            appendLine(
                "- 不同函数键：${metrics.distinctFunctions.size}；不同 ScreenKey：${metrics.distinctKeys.size}",
            )
            appendLine(
                "- 同屏稳定性：${"%.4f".format(metrics.stability)}（${metrics.stableHits}/${nonBlank.size}）",
            )
            appendLine(
                "- 同函数多指纹（误判）函数数：${metrics.unstableCount}，多出指纹数：${metrics.unstableExtra}",
            )
            appendLine("- 跨屏同形状组：${metrics.shapeCollisionGroupCount}")
            appendLine("- 同函数文本变更但指纹不变：${metrics.changedButStable} 个函数")
            appendLine("- 相邻采样指纹不变而行文本变化：${metrics.sameKeyChangedPairs} 对")
            appendLine(
                "- 可复现指纹占比（采样次数≥2 的指纹）：${"%.4f".format(metrics.repeatShare)}" +
                    "（${metrics.repeatableKeys.size}/${metrics.keyHits.size} 个指纹）",
            )
            appendLine(
                "- 函数键采样分布：" +
                    metrics.functionHits.entries.joinToString { "${it.key}=${it.value}" },
            )
            appendLine("- 高频指纹 Top：${metrics.topKeys.joinToString("、")}")
            metrics.keyHits.entries.sortedByDescending { it.value }.take(MAX_TOP_KEYS).forEach { (key, hits) ->
                val preview = nonBlank.first { it.key == key }.rows.filter { it.isNotBlank() }.takeLast(2)
                    .joinToString("｜") { it.take(PREVIEW_CHARS) }
                appendLine("- 画面「${key.function}」×${hits}：${preview.ifBlank { "(空行屏)" }}")
            }
            metrics.changePairs.forEach { (a, b) ->
                val diff = a.rows.indices.filter { a.rows[it] != b.rows.getOrElse(it) { "" } }
                    .joinToString("；") { idx -> "行$idx [${a.rows[idx]}]→[${b.rows.getOrElse(idx) { "" }}]" }
                appendLine("- 同屏变更对比（${a.function}）：$diff")
            }
            appendLine(
                "- 片段上界：合计 ${metrics.fragmentsPerKey.sum()}，不同屏均值 " +
                    "${"%.2f".format(metrics.fragmentsPerKey.average())}，最大 " +
                    "${metrics.fragmentsPerKey.maxOrNull() ?: 0}",
            )
            appendLine("- 坐标/片段合法性违例：${metrics.illegal.size}")
            appendLine("- 函数键清单：${metrics.distinctFunctions}")
        }
    }

    /** 把语料 plugins 下的库/XML 镜像进沙盒：SQL_CONNECT 的相对路径按驱动根解析，语料目录只读。 */
    private fun stagePluginAssets(gameRoot: Path, sqlRoot: Path) {
        val source = gameRoot.resolve("plugins")
        if (!Files.isDirectory(source)) return
        val target = sqlRoot.resolve("plugins")
        Files.createDirectories(target)
        Files.list(source).use { stream ->
            stream.forEach { file ->
                val name = file.fileName.toString()
                if (name.endsWith(".db") || name.endsWith(".xml")) {
                    Files.copy(file, target.resolve(name), StandardCopyOption.REPLACE_EXISTING)
                }
            }
        }
    }

    /** 一次探测的驱动结果与采样帧（报告与断言的输入）。 */
    private data class ProbeRun(
        val outcome: BootPlayChain.Outcome,
        val samples: List<BootPlayChain.Sample>,
    )

    /** 屏身份读数汇总：稳定性、误判、碰撞、片段上界与可复现占比。 */
    private data class Metrics(
        val distinctFunctions: List<String>,
        val distinctKeys: List<ScreenKey>,
        val unstableCount: Int,
        val unstableExtra: Int,
        val stableHits: Int,
        val stability: Double,
        val shapeCollisionGroupCount: Int,
        val fragmentsPerKey: List<Int>,
        val illegal: List<ScreenKey>,
        val changedButStable: Int,
        val sameKeyChangedPairs: Int,
        val changePairs: List<Pair<Observation, Observation>>,
        val keyHits: Map<ScreenKey, Int>,
        val repeatableKeys: Set<ScreenKey>,
        val repeatShare: Double,
        val functionHits: Map<String, Int>,
        val topKeys: List<String>,
    )

    private data class Observation(
        val function: String,
        val key: ScreenKey,
        val rows: List<String>,
    )
}
