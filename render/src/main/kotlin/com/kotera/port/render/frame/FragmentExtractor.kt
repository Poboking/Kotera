/** C 档：依赖 core.screen 尚未上移 commonMain */
package com.kotera.port.render.frame

import com.kotera.port.core.screen.ScreenKey
import com.kotera.port.render.view.ConsoleScreen

/**
 * 从一帧屏幕提取片段（HYBRID-UI-1 / W2；HYBRID-UI-W3B 起收敛为**薄编排入口**，纯函数）。
 *
 * 输入：活屏 [ConsoleScreen]（只读行快照、可见行基址、按钮命中表）+ 该屏的 [ScreenKey]。
 * 输出：[FragmentExtractionResult]（片段表 + 覆盖率读数）。矩形全部归一化到引擎半角格
 * （不变量 §4.10）。
 *
 * 本对象只剩编排，三块职责各有归属（P1-4 拆分）：
 * 1. [FragmentRowClassifier]：按钮命中表摊行、逐行形状（复用屏指纹或现算）与形状签名；
 * 2. [FragmentSemantics]：面板/状态带归类（状态词表与数值语法在核心层 [com.kotera.port.core.screen.ScreenVocabulary]）、
 *    读数解析、步进极性、标题与分区名；
 * 3. [FragmentWindowAggregator]：折窗、几何、稳定 (role, instance) 编号、浮岛感知与读数统计。
 *
 * 提取规则（按优先级，先占先得，后到的类别跳过已占行）：
 * 1. PANEL：一对分隔线围出的纯信息短块（段内没有任何步进/按钮行，总行数不超过 12 行）整段算一块
 *    面板；大块与含可交互行的段不整体吞并，交给内部行按各自形态提取；
 * 2. STATUS_BAR：可见行里无控件的状态行（词表命中或数值读数语法命中），连续状态行（中间只隔着
 *    空行）归并成一条状态带，遇到标题/按钮行/步进条/分隔线或超过 12 行就断开；
 * 3. HEADER：标题形状的行；
 * 4. STEPPER：步进形状的行逐行独立成片（体力行紧接気力行也不合并），并从行正文解析数值读数；
 * 5. BUTTON_GROUP：按钮形状的行，连续合并；`section` 取最近上方标题的归一化文本；
 * 6. TEXT_BLOCK：其余正文/键值行，连续合并。
 *
 * 身份（P1-1）：role 只由语义类别决定，**不带行号**；同屏同 role 按出现序编 instance = 0, 1, 2…；
 * 身份前缀是 [ScreenKey.stableId]（只由结构决定，正文刷新不换宿主）。
 *
 * 列范围：步进与状态带取整行（标签与数值条一并归片段），按钮/面板取片段内控件的最小起点到最大
 * 终点（夹到 0..clientWidth），其余取整行。控件极性只对步进行标注（dec/inc/dec_big/inc_big）；
 * 控件同时带片段内行号（[FragmentControl.rowInFragment]，120 格折行时区分第几行）。
 * 函数无副作用、不读时钟、不依赖哈希表迭代顺序。
 */
object FragmentExtractor {

    /**
     * 提取一屏的片段。
     *
     * @param screen 活屏（只读）。
     * @param screenKey 该屏的结构指纹；行形状与当前行数一致时直接复用，避免二次判定分叉。
     * @return 按行序排列的片段快照。
     */
    fun extract(screen: ConsoleScreen, screenKey: ScreenKey): List<FragmentSnapshot> =
        extract(screen, screenKey, screen.snapshotText())

    /**
     * 同上，行文本由调用方交来（HYBRID-REFACTOR-1 P1-3：一帧只取一次快照）。
     *
     * 覆盖层在同一帧里既要行文本又要片段，而 [ConsoleScreen.snapshotText] 每次都新建一份行串表：
     * 两条路各取一次就白抄一遍整屏。本重载**只读** [texts]，绝不回屏再取快照 —— 所以调用方
     * 传进来的表必须就是这一帧要用的那一份（长度即行数），否则形状判定会与屏错位。
     *
     * @param texts 该屏此刻的可见行文本（调用方从 [ConsoleScreen.snapshotText] 取一次）
     * @return 按行序排列的片段快照（与二参形态对同一屏、同一份文本逐项相同）
     */
    fun extract(
        screen: ConsoleScreen,
        screenKey: ScreenKey,
        texts: List<String>,
    ): List<FragmentSnapshot> = extractWithStats(screen, screenKey, texts).fragments

    /**
     * 提取 + 覆盖率读数（P1-4 的「未识别行统计」入口）。
     *
     * @param screen 活屏（只读）。
     * @param screenKey 该屏的结构指纹。
     * @param texts 本帧可见行文本；空表表示没有可见内容，直接返回空结果（不 touch 活屏）。
     * @param extraStatusMarkers 调用方追加的状态字段词（第三方语料扩展，交给核心层词表）。
     * @return 片段表 + 覆盖率读数。
     */
    fun extractWithStats(
        screen: ConsoleScreen,
        screenKey: ScreenKey,
        texts: List<String> = screen.snapshotText(),
        extraStatusMarkers: Set<String> = emptySet(),
    ): FragmentExtractionResult {
        if (texts.isEmpty()) {
            return FragmentExtractionResult(emptyList(), ExtractionStats(0, 0, 0, 0, ""))
        }
        val controlsByRow = FragmentRowClassifier.controlsByRow(screen, texts.size)
        val shapes = FragmentRowClassifier.shapesOf(screenKey, texts, controlsByRow)
        val buckets = FragmentSemantics.buckets(shapes, texts, controlsByRow, extraStatusMarkers)
        val frame = FragmentFrameView(screen, screenKey, screen.visibleRows())
        val tables = FragmentRowTables(texts, controlsByRow, shapes, buckets)
        return FragmentWindowAggregator.aggregate(frame, tables)
    }
}
