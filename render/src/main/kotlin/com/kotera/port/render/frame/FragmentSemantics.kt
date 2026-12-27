/** C 档：依赖 core.screen 尚未上移 commonMain */
package com.kotera.port.render.frame

import com.kotera.port.core.screen.RowShape
import com.kotera.port.core.screen.ScreenVocabulary

/**
 * 片段提取的**语义判定**职责（P1-4 拆分之二，纯函数）。
 *
 * 三块内容：
 * 1. 行窗归类：分隔线围出的短面板（判定在 [FragmentRowClassifier.panelSpans]）、无控件的状态读数
 *    行（词表与数值语法在核心层 [ScreenVocabulary]，本类只做「哪几行连成带」的版面判定）；
 * 2. 读数取用：把状态/步进行里的数值读数交给 [FragmentGauges] 解析；
 * 3. 控件与文案：步进控件极性、标题截断、按钮组的分区名。
 *
 * 不构造片段、不分配身份、不碰像素 —— 那些在 [FragmentWindowAggregator]。
 */
internal object FragmentSemantics {

    /** 状态带最多覆盖的行数：再长就不是状态盘，而是整屏信息区，避免把正文吞成状态栏。 */
    private const val MAX_STATUS_ROWS = 12

    /** 片段标题的最大字符数（诊断面展示用，不参与匹配）。 */
    private const val MAX_TITLE_CHARS = 48

    /** 不能进状态带的形状：空行、分隔线、标题、按钮行、步进条各有归属，状态带只收纯文本读数。 */
    private val NON_STATUS_SHAPES = setOf(
        RowShape.EMPTY,
        RowShape.DIVIDER,
        RowShape.HEADER,
        RowShape.BUTTON_ROW,
        RowShape.STEPPER,
    )

    /** 标题归一化时剥掉的装饰符（框符/项目符），只留文字用于按钮组的分区名。 */
    private const val HEADER_DECOR = "【】□◆■◇●○▲★☆◎※"

    /**
     * 按优先级给每行归类别：面板 → 状态栏 → 形状映射；已被占用的行不再参与。
     *
     * @param shapes 逐行形状。
     * @param texts 本帧行文本。
     * @param controlsByRow 逐行控件表（有控件的行不进状态带）。
     * @param extraStatusMarkers 调用方追加的状态字段词（第三方语料扩展）。
     * @return 与 [shapes] 等长的类别表，空位表示不属于任何片段（空行/分隔线）。
     */
    fun buckets(
        shapes: Array<RowShape>,
        texts: List<String>,
        controlsByRow: Array<MutableList<FragmentControl>>,
        extraStatusMarkers: Set<String>,
    ): Array<FragmentCategory?> {
        val scan = RowScan(shapes, texts, controlsByRow, arrayOfNulls(shapes.size), extraStatusMarkers)
        markPanels(scan)
        markStatus(scan)
        for (index in shapes.indices) {
            if (scan.buckets[index] == null) scan.buckets[index] = categoryOf(shapes[index])
        }
        return scan.buckets
    }

    /** 单行形状到提取类别的映射（空行与分隔线不归属任何片段）。 */
    fun categoryOf(shape: RowShape): FragmentCategory? = when (shape) {
        RowShape.HEADER -> FragmentCategory.HEADER
        RowShape.STEPPER -> FragmentCategory.STEPPER
        RowShape.BUTTON_ROW -> FragmentCategory.BUTTONS
        RowShape.KEY_VALUE, RowShape.TEXT -> FragmentCategory.TEXT
        RowShape.EMPTY, RowShape.DIVIDER -> null
    }

    /**
     * 行窗内的数值读数：步进行只取首行（一行一条读数），状态带逐行累积，其余类别不解析。
     *
     * @param category 行窗类别。
     * @param texts 本帧行文本。
     * @param start 行窗首行（含）。
     * @param end 行窗末行（含）。
     * @return 按出现序排列的读数；无可解析读数时为空表。
     */
    fun gauges(
        category: FragmentCategory,
        texts: List<String>,
        start: Int,
        end: Int,
    ): List<FragmentGauge> = when (category) {
        FragmentCategory.STEPPER -> FragmentGauges.parseAll(texts[start])
        FragmentCategory.STATUS -> (start..end).flatMap { FragmentGauges.parseAll(texts[it]) }
        else -> emptyList()
    }

    /** 步进片段给每个控件标极性；其余片段保持空串。 */
    fun controlRoles(controls: List<FragmentControl>, stepper: Boolean): List<FragmentControl> =
        if (stepper) controls.map { it.copy(role = FragmentGauges.polarity(it.label)) } else controls

    /** 标题正文归一化成分区名：去掉装饰符与所有空白。 */
    fun sectionOf(headerText: String): String =
        headerText.filterNot { it in HEADER_DECOR || it.isWhitespace() }

    /** 片段标题：首个非空行截断到 [MAX_TITLE_CHARS]，空则用类别默认标题。 */
    fun titleOf(fullText: String, category: FragmentCategory): String =
        fullText.take(MAX_TITLE_CHARS).ifEmpty { category.defaultTitle }

    /**
     * 标记分隔线围出的纯信息短面板；含可交互行（步进/按钮）或过长的段让位给内部行。
     *
     * 哪些行窗算面板由 [FragmentRowClassifier.panelSpans] 判定（结构分类职责），本函数只落到类别表。
     */
    private fun markPanels(scan: RowScan) {
        for (span in FragmentRowClassifier.panelSpans(scan.shapes)) {
            for (row in span) scan.buckets[row] = FragmentCategory.PANEL
        }
    }

    /**
     * 标记可见行里的状态带。
     *
     * 主循环屏的状态区一行一条读数（847 所持金/日期、849 体力、850 气力、851 TSP+精力），中间还
     * 夹着空白行，只看最后一个非空行会漏掉绝大部分读数（末行常是「售罄」这类非状态文案）。连续
     * 状态行之间只允许跨过空行；遇到标题/按钮行/步进条/分隔线或超过 [MAX_STATUS_ROWS] 行即断开，
     * 避免把整屏正文吞成一条状态栏。
     */
    private fun markStatus(scan: RowScan) {
        var index = 0
        while (index < scan.shapes.size) {
            if (!isStatusCandidate(scan, index)) {
                index += 1
                continue
            }
            var end = index
            var scanned = index + 1
            while (scanned < scan.shapes.size && scanned - index < MAX_STATUS_ROWS) {
                if (isStatusCandidate(scan, scanned)) {
                    end = scanned
                } else if (scan.shapes[scanned] != RowShape.EMPTY) {
                    break
                }
                scanned += 1
            }
            for (row in index..end) scan.buckets[row] = FragmentCategory.STATUS
            index = end + 1
        }
    }

    /** 状态带候选行：还没归类、没有控件、不是可交互/标题/分隔线形状，且正文像状态读数。 */
    private fun isStatusCandidate(scan: RowScan, index: Int): Boolean = scan.buckets[index] == null &&
        scan.controlsByRow[index].isEmpty() &&
        scan.shapes[index] !in NON_STATUS_SHAPES &&
        ScreenVocabulary.isStatusLine(scan.texts[index], scan.extraStatusMarkers)
}

/**
 * 一次行窗扫描的输入：逐行形状、正文、控件、类别表与追加词表。
 *
 * 收成一个对象是为了让状态带扫描与候选判定只带「这个对象 + 行号」，避免同一组表在多层里反复排列。
 */
private class RowScan(
    val shapes: Array<RowShape>,
    val texts: List<String>,
    val controlsByRow: Array<MutableList<FragmentControl>>,
    val buckets: Array<FragmentCategory?>,
    val extraStatusMarkers: Set<String>,
)

/**
 * 数值读数解析（P1-4 拆分后的读数子职责）。
 *
 * 先认 current/max 数字对（体力条一类）；再认只有当前值的紧凑形式（869 的
 * 体( 2300)气( 2000)酒( 0)精( 1000) 一串迷你条），跳过与数字对重叠的匹配；两种结果按出现
 * 位置合并。紧凑形式屏上不给上限，max 暂填当前值（0 会让比例条分母为零）。
 *
 * 语法正则与「干净正文」都在核心层 [ScreenVocabulary]，识别与解析共用同一份口径。
 */
internal object FragmentGauges {

    /** 进度条/方块类字符：解析标签前先剥掉，避免混进标签文本。 */
    private const val BAR_CHARS = "▁▂▃▄▅▆▇█▀▉▊▋▌▍▎░▒▓■□●○◆◇◈▪▫▬≡=─━-_|｜"

    /** 左向（减）标记：命中即 dec。 */
    private const val DEC_MARKS = "-－◀←▼↓<＜"

    /** 右向（加）标记：命中即 inc。 */
    private const val INC_MARKS = "+＋▶→▲↑>＞"

    /** 控件标签两端的括号与空白（按钮文案通常自带方括号）。 */
    private const val CONTROL_BRACKETS = "[]【】()（） 　"

    /** 解析一段正文里的全部数值读数（按出现位置升序）。 */
    fun parseAll(text: String): List<FragmentGauge> {
        val plain = ScreenVocabulary.toPlainText(text)
        val pairs = ScreenVocabulary.GAUGE_PAIR_PATTERN.findAll(plain)
            .mapNotNull { match -> gaugeOf(plain, match)?.let { match.range to it } }
            .toList()
        val compact = ScreenVocabulary.GAUGE_VALUE_PATTERN.findAll(plain)
            .filter { match -> pairs.none { (range, _) -> overlaps(range, match.range) } }
            .mapNotNull { match -> compactGauge(match)?.let { match.range to it } }
            .toList()
        return (pairs + compact).sortedBy { (range, _) -> range.first }.map { (_, gauge) -> gauge }
    }

    /** 控件极性：首字符落在减/加标记集合里即定方向，长度大于一判为成对/带幅度。 */
    fun polarity(label: String): String {
        val core = label.trim { it in CONTROL_BRACKETS }
        if (core.isEmpty()) return ""
        val big = core.length > 1
        return when {
            core.first() in DEC_MARKS -> if (big) "dec_big" else "dec"
            core.first() in INC_MARKS -> if (big) "inc_big" else "inc"
            else -> ""
        }
    }

    /** 两个区间是否有交集（含端点）。 */
    private fun overlaps(left: IntRange, right: IntRange): Boolean =
        left.first <= right.last && right.first <= left.last

    /** 紧凑形式的一处读数：标签是括号前的文字（可为空），值只有当前值。 */
    private fun compactGauge(match: MatchResult): FragmentGauge? {
        val value = match.groupValues[2].toIntOrNull() ?: return null
        return FragmentGauge(match.groupValues[1].trim(), value, value)
    }

    /** 把一处数字对折成读数（任何一半不是整数就放弃整条读数）。 */
    private fun gaugeOf(plain: String, match: MatchResult): FragmentGauge? =
        match.groupValues[1].toIntOrNull()?.let { current ->
            match.groupValues[2].toIntOrNull()?.let { max ->
                FragmentGauge(labelBefore(plain, match.range.first), current, max)
            }
        }

    /** 数字对之前的标签：剥掉进度条字符与左括号后取最后一个含文字的切分块。 */
    private fun labelBefore(plain: String, endIndex: Int): String {
        val head = plain.substring(0, endIndex)
        val cleaned = head.filterNot { it in BAR_CHARS || it == '(' || it == '（' }
        return cleaned.split(' ', '\u3000', '\t').lastOrNull { token ->
            token.any { it.isLetter() }
        }?.trim().orEmpty()
    }
}

/**
 * 提取期的内部类别（比公开的 [FragmentKind] 多一个 STATUS 分流，其余一一对应）。
 *
 * [role] 是片段身份里的**稳定角色**（HYBRID-UI-W3B 起的口径）：不带行号、不带视口后缀，
 * 同屏同角色按出现顺序分配 instance。第三个值缺省标题只用于空文本片段的展示。
 */
internal enum class FragmentCategory(
    val role: String,
    val kind: FragmentKind,
    val defaultTitle: String,
) {
    STATUS("status", FragmentKind.STATUS_BAR, "状态栏"),
    PANEL("panel", FragmentKind.PANEL, "面板"),
    HEADER("header", FragmentKind.HEADER, "标题"),
    STEPPER("stepper", FragmentKind.STEPPER, "步进条"),
    BUTTONS("buttons", FragmentKind.BUTTON_GROUP, "按钮组"),
    TEXT("text", FragmentKind.TEXT_BLOCK, "正文"),
}
