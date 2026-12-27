package com.kotera.port.boot

import com.kotera.port.core.screen.ScreenKey
import com.kotera.port.core.screen.ScreenKeyBuilder
import com.kotera.port.core.sql.RealSqlDriver
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue

/** 角色定制屏的函数键（语料 @CUSTOM_TERMINAL，引擎侧归一化为大写键）。 */
private const val FUNCTION_KEY_CT = "CUSTOM_TERMINAL"

/** 开局链目标往返数：与 W1 探针同口径，够跑到角色定制屏并连续提交加号。 */
private const val CT_ROUNDS = 80

/** 单次探测最多保留的采样帧数（防止长跑把内存吃完）。 */
private const val CT_MAX_SAMPLES = 2000

/** 输入脚本：四个前置 INT、完成开局设定页，再连续三次加号（1001 = 1000 + 1）。 */
private const val CT_INPUTS = "0,0,0,0,999,1001,1001,1001,999"

/** 体力行的标签文本（BASE_BAR 的 BASE_NAME）。 */
private const val HP_LABEL = "体力"

/** 默认体力上限：Chara0.csv 的「基礎,体力,2000」落到 MASTER 的 MAXBASE。 */
private const val HP_BASE = 2000

/** 一次加号后的体力：CUSTOM_BASE 的 CASE 1 给 MAXBASE 加 100。 */
private const val HP_BUMPED = 2100

/** SQL 沙盒根：libsql 的 plugins 镜像落在这里，语料目录一个字节不写。 */
private const val CT_SQL_ROOT = "w2-custom-terminal-sql"

/** 结构片段数下限：非空屏至少一段。 */
private const val MIN_FRAGMENTS = 1

/** 失败信息里行预览截取的字符数。 */
private const val PREVIEW_CHARS = 48

/** 失败信息里最多列出的条目数（指纹/读数）。 */
private const val MAX_ITEMS_IN_MESSAGE = 8

/** 体力读数抽取的正则：三位到五位的 ASCII 数字串。 */
private const val HP_DIGITS_PATTERN = "[0-9]{3,5}"

/** 一行里能当 (当前值, 上限值) 的最少数字个数。 */
private const val MIN_NUMBERS_IN_HP_ROW = 2

/** 体力行里当前值的下标。 */
private const val HP_CURRENT_INDEX = 0

/** 体力行里上限值的下标。 */
private const val HP_MAX_INDEX = 1

/** 体力读数抽取器：容忍体力行前后的方块/按钮噪声。 */
private val HP_NUMBERS = Regex(HP_DIGITS_PATTERN)

/**
 * W2 端到端用例：真实 4.981 语料驱动 CUSTOM_TERMINAL 屏（角色定制面板），证三件事。
 *
 * 判据与语料锚点（全部来自 4.981 语料本体，不是装置自造）：
 * 1. 真实帧里出现 functionKey 为 CUSTOM_TERMINAL 的采样，且「体力」行读出 2000 / 2000。
 *    默认值来自 Chara0.csv 的「基礎,体力,2000」（同源断言在 CsvLoaderTest 的 Chara0 段），
 *    正文格式由 COMMON.ERB 的 BASE_BAR 决定：标签 + 色条 + 五格右对齐的 (当前/上限)，
 *    即 '( 2000/ 2000)'；
 * 2. 连续提交 1001（加号按钮 = 1000 + 1）后出现体力 2100 的采样。CUSTOM_BASE 的 CASE 1
 *    给 MAXBASE 加 100，收尾又把 BASE 对齐 MAXBASE（NEWGAME_CUSTOM.ERB 的两段），
 *    所以 2000 变 2100；屏结构指纹只对数字脱敏，故这两帧的 ScreenKey.stableId 必须完全相同；
 * 3. 每帧用 ScreenKeyBuilder.buildTexts 重建：函数键等于采样 functionKey、行数等于采样行数、
 *    结构片段数不小于 1，且所有 CUSTOM_TERMINAL 采样共用唯一一个 stableId
 *    （这是第 2 条「两帧同指纹」的强化口径：整屏身份在整个定制阶段不变）。
 *
 * 采样只拷行文本，不持有 sink、不写状态（BootPlayChain 的只读旁路原则）。语料缺失时用
 * JUnit 假设跳过（assumeTrue），不静默全绿。
 */
class HybridW2CustomTerminalE2ETest {

    @Test
    fun realCorpusCustomTerminalKeepsScreenKeyAcrossHpGrowth() {
        val probe = runCustomTerminalProbe()
        val frames = probe.samples.filter { it.functionKey == FUNCTION_KEY_CT }
        assertTrue(
            frames.isNotEmpty(),
            "真实语料开局链必须采到 functionKey=${FUNCTION_KEY_CT} 的帧；实际函数键=" +
                "${probe.samples.mapNotNull { it.functionKey }.distinct().take(MAX_ITEMS_IN_MESSAGE)}" +
                "；收口=${probe.outcome.stoppedBy}；CodeEE=${probe.outcome.codeEe}",
        )
        val base = verifyBaseHpFrame(frames)
        verifyHpGrowth(frames, base)
        verifyStructuralContract(frames)
        println(
            "[W2-CT] frames=${probe.samples.size} ctFrames=${frames.size} " +
                "keys=${frames.map { screenKeyOf(it).stableId }.distinct().size} " +
                "hp0=${HP_BASE} hp1=${HP_BUMPED}",
        )
    }

    /** 载入 4.981 语料根并跑一次开局链；语料缺失时按 JUnit 假设跳过。 */
    private fun runCustomTerminalProbe(): CustomTerminalProbe {
        val gameRoot = GameRoot981.load()
        assumeTrue(gameRoot != null, "KOTERA_GAMEDIR 未就绪：跳过真实 4.981 语料 CUSTOM_TERMINAL 端到端用例")
        val root = requireNotNull(gameRoot) { "KOTERA_GAMEDIR 未就绪" }
        val sqlRoot = Path.of("build", CT_SQL_ROOT).toAbsolutePath().normalize()
        Files.createDirectories(sqlRoot)
        stagePluginAssets(root, sqlRoot)
        val samples = mutableListOf<BootPlayChain.Sample>()
        val outcome = BootPlayChain.run(
            observer = BootPlayChain.SampleObserver { sample ->
                if (samples.size < CT_MAX_SAMPLES) samples += sample
            },
            inputs = CT_INPUTS,
            rounds = CT_ROUNDS,
            sqlDriver = RealSqlDriver(sqlRoot),
        )
        return CustomTerminalProbe(outcome, samples)
    }

    /** 第 1 条判据：基帧必须是体力 2000 / 2000，抽不出就带着全部读数报红。 */
    private fun verifyBaseHpFrame(frames: List<BootPlayChain.Sample>): BootPlayChain.Sample {
        val base = frames.firstOrNull { hpOf(it) == (HP_BASE to HP_BASE) }
        return assertNotNull(
            base,
            "真实 ${FUNCTION_KEY_CT} 帧里必须出现体力 ${HP_BASE}/${HP_BASE}：实际体力读数=${hpDigest(frames)}",
        )
    }

    /** 第 2 条判据：后续采样出现 2100 / 2100，且两帧行文本不同、stableId 相同。 */
    private fun verifyHpGrowth(frames: List<BootPlayChain.Sample>, base: BootPlayChain.Sample) {
        val grown = assertNotNull(
            frames.drop(frames.indexOf(base) + 1).firstOrNull { hpOf(it) == (HP_BUMPED to HP_BUMPED) },
            "连续提交 1001 后必须出现体力 ${HP_BUMPED}/${HP_BUMPED} 的采样：实际体力读数=${hpDigest(frames)}",
        )
        assertNotEquals(
            base.rows,
            grown.rows,
            "体力 ${HP_BASE} 与 ${HP_BUMPED} 必须是两帧不同的行文本（证明这条断言不是在比对同一帧）",
        )
        assertEquals(
            screenKeyOf(base).stableId,
            screenKeyOf(grown).stableId,
            "体力 ${HP_BASE} 到 ${HP_BUMPED} 只改数字：ScreenKey.stableId 必须完全相同",
        )
    }

    /** 第 3 条判据：逐帧与 ScreenKeyBuilder 的结构契约对齐，并核对唯一指纹。 */
    private fun verifyStructuralContract(frames: List<BootPlayChain.Sample>) {
        for (sample in frames) {
            val key = screenKeyOf(sample)
            assertEquals(FUNCTION_KEY_CT, key.function, "重建指纹的函数键必须等于采样 functionKey")
            assertEquals(sample.rows.size, key.rows.size, "指纹行数必须等于采样行数")
            assertTrue(
                key.structuralFragments >= MIN_FRAGMENTS,
                "指纹结构片段数必须不小于 ${MIN_FRAGMENTS}，实际 ${key.structuralFragments}",
            )
        }
        val ids = frames.map { screenKeyOf(it).stableId }.distinct()
        assertEquals(
            1,
            ids.size,
            "所有 ${FUNCTION_KEY_CT} 采样必须共用唯一一个 stableId；实际 ${ids.size} 个：" +
                "${ids.take(MAX_ITEMS_IN_MESSAGE).map { id -> id + " 来自 " + previewOf(frames, id) }}",
        )
    }

    /** 一帧采样 → 屏结构指纹（函数键 + 行文本，无控件面，与渲染层的纯文本口径同源）。 */
    private fun screenKeyOf(sample: BootPlayChain.Sample): ScreenKey =
        ScreenKeyBuilder.buildTexts(FUNCTION_KEY_CT, sample.rows)

    /** 从含「体力」标签的行里抽 (当前值, 上限值)；抽不到返回 null。 */
    private fun hpOf(sample: BootPlayChain.Sample): Pair<Int, Int>? =
        sample.rows.asSequence()
            .filter { it.contains(HP_LABEL) }
            .map { row -> HP_NUMBERS.findAll(row).map { it.value.toInt() }.toList() }
            .firstOrNull { it.size >= MIN_NUMBERS_IN_HP_ROW }
            ?.let { it[HP_CURRENT_INDEX] to it[HP_MAX_INDEX] }

    /** 失败信息用：把 CUSTOM_TERMINAL 帧的体力读数去重后拼成可读清单。 */
    private fun hpDigest(frames: List<BootPlayChain.Sample>): String =
        frames.map { sample -> hpOf(sample)?.let { it.first.toString() + "/" + it.second } ?: "无" }
            .distinct()
            .take(MAX_ITEMS_IN_MESSAGE)
            .joinToString("、")

    /** 失败信息用：指纹对应的首条非空行预览（人工核对是谁和谁撞了）。 */
    private fun previewOf(frames: List<BootPlayChain.Sample>, id: String): String =
        frames.firstOrNull { screenKeyOf(it).stableId == id }
            ?.rows
            ?.firstOrNull { it.isNotBlank() }
            ?.take(PREVIEW_CHARS)
            ?: "(空行屏)"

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

    /** 一次探针的驱动读数与采样帧（断言与读数行的唯一数据源）。 */
    private data class CustomTerminalProbe(
        val outcome: BootPlayChain.Outcome,
        val samples: List<BootPlayChain.Sample>,
    )
}
