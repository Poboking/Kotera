package com.kotera.port.core.screen

/**
 * 一套命名的状态词表档案（P1-4 词表外置）。
 *
 * 词表与判定逻辑分离：判定口径只有 [ScreenVocabulary] 一份，档案只负责「用哪批词」。
 * 内置三套语言档案（[ScreenVocabulary.CHINESE_PROFILE] / [ScreenVocabulary.JAPANESE_PROFILE] /
 * [ScreenVocabulary.ENGLISH_PROFILE]）与合并档 [ScreenVocabulary.DEFAULT_PROFILE]；
 * 第三方语料可以自带一份档案，经 [ScreenVocabulary.isStatusLine] 的 extraMarkers 扩展。
 *
 * @property name 档案名（诊断与报告用，不参与判定）。
 * @property statusMarkers 本档案的状态字段词（非空；大小写不敏感匹配）。
 */
data class ScreenVocabularyProfile(
    val name: String,
    val statusMarkers: Set<String>,
) {
    /** 按本档案的纯词表判定一行是否是状态行（不含数值语法，口径见 [ScreenVocabulary.containsStatusMarker]）。 */
    fun containsStatusMarker(text: String): Boolean = ScreenVocabulary.containsStatusMarker(text, statusMarkers)

    /** 按本档案判定状态行（词表命中或数值读数语法命中，口径见 [ScreenVocabulary.isStatusLine]）。 */
    fun isStatusLine(text: String): Boolean = ScreenVocabulary.isStatusLine(text, statusMarkers)
}

/**
 * 状态行的多语词表与判定口径（P1-4「词表外置」）。
 *
 * 以前这套词表硬编码在渲染层的片段提取器里，语料一换语言就要改渲染代码。现在收敛到纯 JVM 的
 * core 屏指纹邻域：核心层只认「这一行像不像状态读数」，渲染层只负责把状态行聚成片段。
 *
 * 判定分两档：
 * 1. **词命中**：行里出现任意状态字段词（[containsStatusMarker]；中/日/英三套合并，ASCII 词按词边界、
 *    大小写不敏感，中/日文按子串）；
 * 2. **数值语法**：行里出现 `当前/上限` 数字对，或至少两个 `标签(数值)` 紧凑读数（[isStatusLine]）。
 *
 * 两档都只看文本，不读时钟、不读随机源，纯函数。
 */
object ScreenVocabulary {

    /** 中文（含本仓中文版语料）的状态字段词。 */
    val CHINESE_STATUS_MARKERS: Set<String> = linkedSetOf(
        "所持金",
        "体力",
        "气力",
        "精力",
        "时间",
        "时刻",
        "清洁度",
        "时间停止",
        "TSP",
        "HP",
        "MP",
        "LV",
    )

    /** 日文（蛇版 4.981 原版语料）的状态字段词。 */
    val JAPANESE_STATUS_MARKERS: Set<String> = linkedSetOf(
        "所持金",
        "体力",
        "気力",
        "精力",
        "時間",
        "時刻",
        "刻",
        "残り",
        "日目",
        "曜日",
        "春之月",
        "夏之月",
        "秋之月",
        "冬之月",
        "時間停止",
        "TSP",
        "HP",
        "MP",
        "LV",
    )

    /**
     * 英文状态字段词。
     *
     * 只收**明确的读数标签**，不收 Time / Day / Date 这类裸词：它们当正文出现的概率远高于当状态标签，
     * 收进来会让英文正文行被误聚成状态带。
     */
    val ENGLISH_STATUS_MARKERS: Set<String> = linkedSetOf(
        "HP",
        "MP",
        "LV",
        "TSP",
        "EXP",
        "Money",
        "Gold",
        "Status",
        "Stamina",
        "Energy",
        "Cleanliness",
        "Weather",
    )

    /** 合并后的缺省词表（中/日/英三套的并集，保持插入顺序去重）。 */
    val DEFAULT_STATUS_MARKERS: Set<String> = linkedSetOf<String>().apply {
        addAll(CHINESE_STATUS_MARKERS)
        addAll(JAPANESE_STATUS_MARKERS)
        addAll(ENGLISH_STATUS_MARKERS)
    }

    /** 缺省档案。 */
    val DEFAULT_PROFILE: ScreenVocabularyProfile = ScreenVocabularyProfile("default", DEFAULT_STATUS_MARKERS)

    /** 中文档案。 */
    val CHINESE_PROFILE: ScreenVocabularyProfile = ScreenVocabularyProfile("zh", CHINESE_STATUS_MARKERS)

    /** 日文档案。 */
    val JAPANESE_PROFILE: ScreenVocabularyProfile = ScreenVocabularyProfile("ja", JAPANESE_STATUS_MARKERS)

    /** 英文档案。 */
    val ENGLISH_PROFILE: ScreenVocabularyProfile = ScreenVocabularyProfile("en", ENGLISH_STATUS_MARKERS)

    /**
     * 数值读数语法：`当前/上限` 数字对（ASCII 与全角数字、空白与全角空白、半角与全角斜杠都收）。
     *
     * 片段层的读数解析复用同一份语法，避免「识别用一套、解析用另一套」的漂移。
     */
    val GAUGE_PAIR_PATTERN: Regex = Regex("([0-9]+)[\\s　]*[/／][\\s　]*([0-9]+)")

    /** 数值读数语法：只带当前值的紧凑读数 `标签(数值)`（标签 1..10 字符、可缺省）。 */
    val GAUGE_VALUE_PATTERN: Regex = Regex("([^\\s()（）\\[\\]【】:：]{1,10})?[（(]\\s*([0-9]+)\\s*[）)]")

    /** 命中词表所需的最少紧凑读数条数：单个 `(100)` 太容易是正文，两条起才算状态带。 */
    private const val COMPACT_READING_MIN = 2

    /** HTML 标签整段（判定前剔除，避免标签名被当成读数标签）。 */
    private val HTML_TAG_PATTERN: Regex = Regex("<[^<>]*>")

    /**
     * 字段词匹配器缓存（F-J-08）：[containsStatusMarker] 在屏幕行分类热路径上被高频调用，
     * 第三方语料的非空 extraMarkers 若每次都重新 Regex.escape + 编译就是纯 CPU 浪费。
     * marker 字符串来自有限的语料档案、不可变；[Regex] 本身线程安全，
     * [java.util.concurrent.ConcurrentHashMap] 保证并发首次编译不重复。
     */
    private val markerPatternCache = java.util.concurrent.ConcurrentHashMap<String, Regex>()

    /**
     * 预编译的缺省词表匹配器：纯 ASCII 单词（HP/MP/LV/TSP/EXP 等）按**词边界**匹配，
     * 其余（中/日文）按子串匹配。
     *
     * 词边界不是洁癖：jumps 里含 mp、value 里含 lv，子串匹配会把英文正文行误判成
     * 状态读数；中/日文没有词分隔符，只能按子串。
     */
    private val MARKER_PATTERNS: List<Regex> = DEFAULT_STATUS_MARKERS.map { markerPattern(it) }

    /**
     * 只做词命中判定：行里是否出现任意状态字段词（缺省词表 ∪ [extraMarkers]，大小写不敏感）。
     *
     * 不看数值语法 —— 需要「像状态行」的整体判定用 [isStatusLine]。
     *
     * @param text 行正文。
     * @param extraMarkers 调用方追加的字段词（第三方语料扩展；按原样匹配）。
     */
    fun containsStatusMarker(text: String, extraMarkers: Set<String> = emptySet()): Boolean {
        if (text.isEmpty()) return false
        return extraMarkers.any { it.isNotEmpty() && markerPattern(it).containsMatchIn(text) } ||
            MARKER_PATTERNS.any { it.containsMatchIn(text) }
    }

    /** 这个字段词是否纯 ASCII 字母数字（决定按词边界还是按子串匹配）。 */
    private fun isWordMarker(marker: String): Boolean =
        marker.isNotEmpty() && marker.all { it.code < ASCII_MAX && it.isLetterOrDigit() }

    /** 单个字段词的匹配器（口径见缺省词表匹配器）：ASCII 词加边界，其余按子串；按 marker 缓存。 */
    private fun markerPattern(marker: String): Regex =
        markerPatternCache.computeIfAbsent(marker) { compileMarkerPattern(it) }

    private fun compileMarkerPattern(marker: String): Regex =
        if (isWordMarker(marker)) {
            Regex("(?<![A-Za-z0-9])" + Regex.escape(marker) + "(?![A-Za-z0-9])", RegexOption.IGNORE_CASE)
        } else {
            Regex(Regex.escape(marker))
        }

    /**
     * 状态行判定：空白行不算；词命中、或出现 `当前/上限` 数字对、或至少两条紧凑读数，都算。
     *
     * @param text 行正文。
     * @param extraMarkers 调用方追加的字段词（第三方语料扩展）。
     */
    fun isStatusLine(text: String, extraMarkers: Set<String> = emptySet()): Boolean {
        if (text.isBlank()) return false
        val plain = toPlainText(text)
        return containsStatusMarker(text, extraMarkers) ||
            GAUGE_PAIR_PATTERN.containsMatchIn(plain) ||
            GAUGE_VALUE_PATTERN.findAll(plain).take(COMPACT_READING_MIN).count() >= COMPACT_READING_MIN
    }

    /**
     * 全角数字（`０`..`９`）折成 ASCII，其余字符原样保留。
     *
     * 读数语法的正则只认 ASCII 数字，语料里的全角读数要先折过来才认得。
     */
    fun toPlainText(text: String): String = HTML_TAG_PATTERN.replace(toAsciiDigits(text), "")

    fun toAsciiDigits(text: String): String {
        var index = text.indexOfFirst { it in FULLWIDTH_ZERO..FULLWIDTH_NINE }
        if (index < 0) return text
        val out = StringBuilder(text.length)
        out.append(text, 0, index)
        while (index < text.length) {
            val ch = text[index]
            if (ch in FULLWIDTH_ZERO..FULLWIDTH_NINE) {
                out.append(('0' + (ch.code - FULLWIDTH_ZERO.code)))
            } else {
                out.append(ch)
            }
            index += 1
        }
        return out.toString()
    }
}

/** ASCII 上界：词表里全在此范围内的字段词按词边界匹配。 */
private const val ASCII_MAX = 0x7F

/** 全角数字 `０`。 */
private const val FULLWIDTH_ZERO = '０'

/** 全角数字 `９`。 */
private const val FULLWIDTH_NINE = '９'
