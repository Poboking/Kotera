package com.eratw.port.render.frame

/**
 * 片段身份：屏指纹 + 角色 + 同角色实例号（HYBRID-UI-1 / W2）。
 *
 * 身份是**仲裁与死手开关的匹配键**：同一次交付里，只有身份完全相同的两个声明才算冲突。
 * 跨包的同身份片段必然冲突（同一块屏同一块角色只能有一个画的人），不同身份即使矩形重叠
 * 也各自生效（设计 §4 的「每块矩形独立决策」）。
 *
 * @property screenKey 所属屏的稳定标识（通常取 core 侧 ScreenKey.stableId）。
 * @property role 片段角色（状态栏、步进条、按钮组……），由提取器给定，包内稳定。
 * @property instance 同角色多实例的区分号；单实例恒 0。
 */
data class FragmentId(
    val screenKey: String,
    val role: String,
    val instance: Int = 0,
)

/**
 * 片段矩形：**引擎半角格坐标**，绝不含像素（不变量 §4.10）。
 *
 * 四个边界都是半角格下标，行列区间一律**半开**（含起点、不含终点）。渲染方要像素时
 * 自己乘度量源（CellMetrics），不要在片段模型里存像素，否则「适应屏幕」改字号后矩形立刻失真。
 *
 * 构造即校验：负坐标或倒置区间直接拒绝，把坐标错误挡在提取期而不是绘制期。
 *
 * @property rowStart 起始行（半角格行，含）。
 * @property rowEnd 结束行（半角格行，不含）。
 * @property colStart 起始列（半角格列，含）。
 * @property colEnd 结束列（半角格列，不含）。
 */
data class FragmentRect(
    val rowStart: Int,
    val rowEnd: Int,
    val colStart: Int,
    val colEnd: Int,
) {
    init {
        require(rowStart >= 0 && colStart >= 0) {
            "片段矩形坐标不得为负：rows=[$rowStart,$rowEnd) cols=[$colStart,$colEnd)"
        }
        require(rowEnd >= rowStart && colEnd >= colStart) {
            "片段矩形区间必须非倒置：rows=[$rowStart,$rowEnd) cols=[$colStart,$colEnd)"
        }
    }

    /** 空矩形：零行或零列（合法但不会被任何命中判定接受）。 */
    val isEmpty: Boolean get() = rowEnd <= rowStart || colEnd <= colStart

    /**
     * 点命中判定（半角格）。
     *
     * @param row 行下标。
     * @param col 列下标。
     * @return 点落在半开区间内且矩形非空。
     */
    fun contains(row: Int, col: Int): Boolean =
        !isEmpty && row >= rowStart && row < rowEnd && col >= colStart && col < colEnd

    /**
     * 矩形相交判定（半开区间）。
     *
     * @param other 另一个片段矩形。
     * @return 两个非空矩形在行列上都有正面积交集。
     */
    fun intersects(other: FragmentRect): Boolean =
        !isEmpty && !other.isEmpty &&
            rowStart < other.rowEnd && other.rowStart < rowEnd &&
            colStart < other.colEnd && other.colStart < colEnd
}

/** 片段种类：提取器给渲染方的语义标签，不参与仲裁（仲裁只看身份与四键）。 */
enum class FragmentKind {
    /** 状态栏（时间、金钱、体力一类的常驻读数带）。 */
    STATUS_BAR,

    /** 步进条（加减/箭头按钮成组）。 */
    STEPPER,

    /** 按钮组（一排可点选项）。 */
    BUTTON_GROUP,

    /** 标题行。 */
    HEADER,

    /** 面板（分隔线围出的整块区域）。 */
    PANEL,

    /** 普通正文块。 */
    TEXT_BLOCK,
}

/**
 * 步进条的数值读数（HYBRID-UI-1 / W2 的 G2 缺口补位）。
 *
 * 步进行正文形如 [label] + 进度条 + [current]/[max]（例如体力行的 [体力]…[2000/2000]）。
 * 提取器把这三个值解出来交给接管方，接管方据此画比例条与禁用态，不必再回头解析原版文本。
 *
 * @property label 读数标签（如「体力」「気力」）；解析不出时为空串。
 * @property current 当前值。
 * @property max 上限值（进度条分母）。
 */
data class FragmentGauge(
    val label: String,
    val current: Int,
    val max: Int,
)

/**
 * 片段内的一个控件（按钮/选项）投影。
 *
 * @property label 显示标签。
 * @property submitValue 提交值。
 * @property colStart 起始列（半角格，含）。
 * @property colEnd 结束列（半角格，不含）。
 * @property role 控件极性（步进条专用）：dec/inc 为单步减/加，dec_big/inc_big 为成对/带幅度的减/加；
 *   非步进控件为空串。缺省值保证既有构造点与单测零改动。
 * @property rowInFragment 控件在片段内的行偏移（片段首行 = 0）。120 格窄屏把一排按钮折成
 *   多行后，同一片段里的按钮必须能按行区分；缺省 0 与追加前行为一致。
 */
data class FragmentControl(
    val label: String,
    val submitValue: String,
    val colStart: Int,
    val colEnd: Int,
    val role: String = "",
    val rowInFragment: Int = 0,
)

/**
 * 一个片段的只读快照：身份、矩形、种类、标题与控件。
 *
 * 快照不持有 ConsoleScreen、不缓存像素；渲染方拿它 + FragmentFrame 里的活对象自行取内容。
 *
 * @property id 片段身份。
 * @property rect 半角格矩形。
 * @property kind 语义种类。
 * @property title 片段标题（通常是首行正文，供诊断与降级显示；超长按固定字数截断）。
 * @property controls 片段内控件（无控件为空列表）。
 * @property gauge 首个数值读数（步进条与状态栏都可能给；无线索为 null）。
 * @property fullText 未截断正文（数值条与状态栏靠它保住尾部数字，标题截断不影响它）。
 * @property extraGauges 同片段内除 [gauge] 之外的读数（一行多条 / 多行状态行聚合时按出现序排列）；
 *   缺省空表保证既有构造点与单测零改动。
 * @property section 片段的分区标题（最近的 HEADER 归一化文本；按钮组用它标注属于哪个菜单区，
 *   没有上邻标题时为空串）。
 * @property hasGraphic 本片段行窗内是否携带图元（HYBRID-UI-W3B 的 §7-2 浮岛感知）：行内内联图元
 *   （InlineGraphic.Image / InlineGraphic.Rect）或零宽 div 覆盖块都算。默认面板避让据此跳过接管，
 *   否则一张图片或一块 div 浮岛会被纯色面板盖掉。
 * @property shapeSignature 本片段行窗的形状签名（逐行一个字符码，见 FragmentRowClassifier.signature）：
 *   结构一变就变、正文变不变，供上层判断「同一片段的版式是否改过」。
 */
data class FragmentSnapshot(
    val id: FragmentId,
    val rect: FragmentRect,
    val kind: FragmentKind,
    val title: String,
    val controls: List<FragmentControl> = emptyList(),
    val gauge: FragmentGauge? = null,
    val fullText: String = "",
    val extraGauges: List<FragmentGauge> = emptyList(),
    val section: String = "",
    val hasGraphic: Boolean = false,
    val shapeSignature: String = "",
)

/**
 * 一次提取的覆盖率读数（P1-4 的「未识别行统计」）。
 *
 * 存在的意义是把「提取器认不出这屏」从隐性变成可观测：整屏读数是 [totalRows]，落进任何类别的
 * 行数是 [recognizedRows]，剩下 [unrecognizedRows] 就是没人认领的行（空行与纯分隔线天然落在
 * 这一类 —— 它们不构成片段，但也不该被算成「识别成功」）。
 *
 * @property totalRows 本帧参与提取的行数。
 * @property recognizedRows 落进某个片段的类别（面板/状态/标题/步进/按钮/正文）的行数。
 * @property unrecognizedRows 没有归类的行数（含空行与分隔线）。
 * @property graphicRows 携带图元或 div 覆盖块的可见行数（浮岛感知的整屏读数）。
 * @property shapeSignature 整屏行形状签名。
 */
data class ExtractionStats(
    val totalRows: Int,
    val recognizedRows: Int,
    val unrecognizedRows: Int,
    val graphicRows: Int,
    val shapeSignature: String,
)

/**
 * 一次提取的完整结果：片段表 + 覆盖率读数。
 *
 * @property fragments 按行序排列的片段快照。
 * @property stats 本帧的覆盖率读数。
 */
data class FragmentExtractionResult(
    val fragments: List<FragmentSnapshot>,
    val stats: ExtractionStats,
)
/**
 * 一次提取的「活屏」半边输入：活屏、结构指纹与当前可见行。
 *
 * @property screen 活屏（只读，取宽度与按钮命中表基址）。
 * @property screenKey 该屏的结构指纹（取稳定身份前缀）。
 * @property rows 可见行（只读，用来判定行内图元与 div 覆盖块）。
 */
internal class FragmentFrameView(
    val screen: com.eratw.port.render.view.ConsoleScreen,
    val screenKey: com.eratw.port.core.screen.ScreenKey,
    val rows: List<com.eratw.port.render.DisplayRow>,
)

/**
 * 一次提取的「纯表」半边输入：逐行文本、控件、形状与类别。
 *
 * @property texts 本帧行文本（长度即行数）。
 * @property controlsByRow 逐行控件表。
 * @property shapes 逐行形状。
 * @property buckets 逐行类别（null 表示该行不进任何片段）。
 */
internal class FragmentRowTables(
    val texts: List<String>,
    val controlsByRow: Array<MutableList<FragmentControl>>,
    val shapes: Array<com.eratw.port.core.screen.RowShape>,
    val buckets: Array<FragmentCategory?>,
)


/** 图层：同一屏上谁盖谁（渲染与命中都按 DECOR → PANEL → BASE 的覆盖序）。 */
enum class LayerKind {
    /** 底图/正文层。 */
    BASE,

    /** 面板层。 */
    PANEL,

    /** 装饰层（最上层）。 */
    DECOR,
}

/** 命中策略：拦下（所有权转移给接管方）或放行（继续走引擎按钮面）。 */
enum class HitPolicy {
    /** 拦下：该点归本片段，引擎不收到这次点击。 */
    SWALLOW,

    /** 放行：该点不归本片段，继续按层序或引擎按钮面处理。 */
    FORWARD,
}

/**
 * 一条图层声明：某包对某片段矩形主张的图层、优先级与命中策略。
 *
 * 四键冲突仲裁（设计 §4.3）：同 (layer, fragmentId) 时按
 * matchPrecision 降序 → priority 降序 → **order 升序** → packageId 字典序升序裁决。
 * order 的语义以注册表 `CLAIM_BEST_FIRST` / `DELIVERY_ORDER` 的实现为准：数值越小越先
 * （先声明、先交付），这里的 KDoc 若与代码不一致，一律以代码为准并按代码修文档。
 *
 * @property packageId 声明方包标识（也是死手开关的摘除粒度）。
 * @property fragmentId 片段身份。
 * @property layer 图层。
 * @property priority 包自定的优先级（越大越优先）。
 * @property order 加载序（越小越优先）。
 * @property matchPrecision 匹配精度（越大越优先；精确屏指纹 > 通配）。
 * @property hitPolicy 命中策略。
 */
data class LayerClaim(
    val packageId: String,
    val fragmentId: FragmentId,
    val layer: LayerKind,
    val priority: Int = 0,
    val order: Int = 0,
    val matchPrecision: Int = 0,
    val hitPolicy: HitPolicy = HitPolicy.SWALLOW,
)

/**
 * 仲裁后的生效声明：声明 + 它绑定的片段快照。
 *
 * @property claim 胜出的声明。
 * @property fragment 该声明对应的片段。
 */
data class ResolvedFragmentClaim(
    val claim: LayerClaim,
    val fragment: FragmentSnapshot,
)
