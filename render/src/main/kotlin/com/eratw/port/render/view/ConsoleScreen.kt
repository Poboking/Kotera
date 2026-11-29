package com.eratw.port.render.view

import com.eratw.port.core.host.DisplayDivBlock
import com.eratw.port.core.host.FontDisplayWidth
import com.eratw.port.core.host.StaticFontDisplayWidth
import com.eratw.port.render.DisplayRow
import com.eratw.port.render.DirtyRect
import com.eratw.port.render.Grid
import com.eratw.port.render.HitTarget
import com.eratw.port.render.RenderLine
import com.eratw.port.render.RunKind
import com.eratw.port.render.TextRun
import com.eratw.port.render.adapter.ConsoleAdapter
import com.eratw.port.render.adapter.ConsoleLogSync
import com.eratw.port.render.adapter.DivOverlayFrame
import com.eratw.port.render.adapter.DivOverlayPlanner
import com.eratw.port.render.button.ButtonLayer
import com.eratw.port.render.button.ButtonAcceptance
import com.eratw.port.render.displaylist.DisplayList
import com.eratw.port.render.glyph.CellMetrics
import com.eratw.port.render.grid.LineFolder
import com.eratw.port.render.scroll.LogBuffer
import com.eratw.port.render.scroll.Viewport

/**
 * 一屏控制台的装配体（M4-SCREEN）：把已合流的 `scroll` / `grid` / `displaylist` / `button`
 * 四路串成原版 `EmueraConsole` 的那个「日志缓冲 + 折行 + 显示列表 + 滚动条 + 按钮命中」整体，
 * 并额外产出**确定性文本快照**（M4 出口判据「三处截图与 PC 版行列位置一致」在纯 JVM 里的尺子，
 * `docs/eratw-项目实施方案.md` 的 M4 节；本机没有 Android SDK，截图级验收只能等真机）。
 *
 * ## 数据流（单向、无锁、无静态可变状态）
 *
 * ```
 * RenderLine ──ConsoleAdapter.fold（LineFolder + ALIGNMENT 偏移）──> DisplayRow
 *      ──ConsoleAdapter.appendMerged（临时行先删 + PRINTN 并入）──> LogBuffer
 *                                                                        │
 *                            Viewport + ConsoleAdapter 的取行入口 <───────┘
 *                                 │                              │
 *              topRowForDraw / rowsForDraw（DRAW_EXTRA_ABOVE）    topRowForHit / rowsForHit（HIT_EXTRA_ABOVE）
 *                                 │                              │
 *                       DisplayList.submit               ButtonLayer.attach
 *                                 │                              │
 *                           DirtyRect 列表                 HitTarget 查询
 * ```
 *
 * 各段职责与出处（本类只负责**接线与顺序**，不复算任何一段的语义）：
 * - 折行：[LineFolder] 是 `PrintStringBuffer.ButtonsToDisplayLines`（PrintStringBuffer.cs:196-266）
 *   的直译，宽度用 [Grid.cells] 的等宽字符网格（契约 §0.5 的两条口径之一）；本类经
 *   `ConsoleAdapter.fold` 调用它，顺带把 `align`/`indentCells`/`temporary` 落到 [DisplayRow]
 *   （EmueraConsole.cs:2937-2944 逐行 `SetAlignment`；偏移换算 `ConsoleDisplayLine.cs:50-90`）；
 * - 存储：[LogBuffer] 的淘汰与行号口径见其类文档（EmueraConsole.cs:2988-2996 丢最旧、
 *   :2945 + :2970 先行号后自增）；
 * - 并入：REUSELASTLINE 的临时行先删与 PRINTN 的「删尾行 + 拼成新行再入列」**都不在本类**，
 *   唯一一份在 `ConsoleAdapter.appendMerged`（EmueraConsole.cs:2891-2893 与 :2947-2968，
 *   被删行由 `deleteLine` 负责 :2999-3051；标志位全部取新行，见 `mergedRow` 的证据）；
 *   本类的两条入口（增量批 [submit]、整屏快照 [submitSnapshot]）都经
 *   `ConsoleLogSync` 走到那条，快照侧还多一层「最长相同前缀」差分（EmueraConsole.cs:238 的
 *   `displayLineList` 是整屏形态）；
 * - 视口：[Viewport] 把 WinForms 滚动条的 `Value`/`Maximum` 换成 `offsetFromEnd`
 *   （EmueraConsole.cs:2543-2567、:1786-1795）；
 * - 脏区：[DisplayList.submit] 的幂等不变量对应原版 `lastDrawnLineNo` 那对读写
 *   （EmueraConsole.cs:1758 早退、:1942-1949 收尾写水位）；
 * - 命中：[ButtonLayer] 吃显示行、产 [HitTarget]（EmueraConsole.cs:2361、:2439 + :2448）。
 *
 * ## 取行窗口：绘制与命中的**起行公式恒等**
 *
 * C# 两处写法不同、`num3` 逐值相同（恒等式 `(H - L) / L + 1 == H / L`，`H = MainPicBox.Height`、
 * `L = LineHeight`）：
 * - 绘制 `num3 = num2 - ((H - L) / L + 1)`（EmueraConsole.cs:1805-1807）；
 * - 命中 `num3 = num2 - H / L`（EmueraConsole.cs:2328-2331）。
 *
 * 本仓保留两条入口与两个常量，但它们**不是两套口径**：`ConsoleAdapter.HIT_EXTRA_ABOVE`
 * （0）给出与 C# 逐值相同的窗口 [hitRows]，`ConsoleAdapter.DRAW_EXTRA_ABOVE`（1）在同一个窗口
 * 之上多要一排**被画布完全裁掉**的行 —— 于是 `visibleRows().drop(1) == hitRows()`
 * （行数不足一屏、顶行夹到 0 时两支整体相同；屏幕即可见的行逐行相同）。
 * 逐值读数钉在 `adapter/ConsoleAdapterTest` 与 `scroll/ViewportAuditTest`。
 *
 * 两个窗口的下标基准分别是 [visibleRowBase] 与 [hitRowBase]（都相对保留区，0 起），
 * 换算入口 [hitRowToSnapshotRow]。**快照 [snapshotText] 走绘制口径** —— 它要对的是屏上的
 * 行列位置，而屏上画出来的正是绘制口径那几行。
 *
 * ## 行号权威（写死）
 *
 * [LogBuffer.firstIndex] 起的**绝对行号**是唯一权威序号。[DisplayList] 与 [ButtonLayer]
 * 里的行下标都只是「本次提交窗口内的位置下标」，换算式固定为：
 * `绝对行号 = log.firstIndex + 窗口基准下标 + 窗口内下标`，反向式同理；
 * 这两步的**实现**在适配层（`ConsoleAdapter.positionOf` / `lineNoAt`），本类的
 * [lineNumberToSnapshotRow] 与 [snapshotRowToLineNumber] 只是在它外面套一层「是否在绘制窗口内」。
 * 原版同一件事写作 `lineNo - shift`，`shift = (GetLineNo > MaxLog) ? GetLineNo - MaxLog : 0`
 * （EmueraConsole.cs:1865-1868、:2402），与 [LogBuffer.firstIndex] 逐项相等。
 *
 * ## 本类**不做**的事（各有归属，别在这里补）
 * - PRINTN 并入与临时行先删：唯一一份在 `ConsoleAdapter.appendMerged`（EmueraConsole.cs:2891-2893、
 *   :2947-2968），快照差分在 `ConsoleLogSync.submit`；本类两条入口都只按顺序调用它们。
 *   （ADAPT-CONSUME：装配层曾自带一份，两份的标志位口径已经分叉过，故本波收掉。）
 * - 取行多要的那一排：`extraAbove` 的 1 与 0 只在 `ConsoleAdapter.DRAW_EXTRA_ABOVE` /
 *   `HIT_EXTRA_ABOVE` 上（EmueraConsole.cs:1805-1807 对 :2328-2331，两式逐值恒等），本类不写死。
 * - 空行补空格：原版在 `PrintFlush` 缓冲区为空时先 `Append(" ", Style)`
 *   （EmueraConsole.cs:3379-3382），归适配层 `ConsoleAdapter.adapt`；本类收到零内容 `RenderLine`
 *   就一行都不追加（LineFolder 的 PrintStringBuffer.cs:198-201 口径）。
 * - 列偏移的**换算**：ALIGNMENT CENTER/RIGHT 的整行平移由 `ConsoleAdapter.alignmentShift` 算，
 *   经 `ConsoleAdapter.fold` 落到 [DisplayRow.indentCells]/[DisplayRow.align]（EmueraConsole.cs:2937-2944
 *   逐行 `SetAlignment` + ConsoleDisplayLine.cs:50-90）；本类只负责让这两个字段活着到日志里，
 *   **绘制与命中怎么消费它**归 DLIST-ALIGN（displaylist 目录与 button 目录，本波 d-align 在改）。
 *   PRINTC 的定宽补齐与之无关 —— 它在核心层就被补成空格，夹具里以**前导空格 run** 的形式出现
 *   （`CreateTypeCString`，EmueraConsole.cs:3246-3291，右对齐补前导空格见 :3267-3275，
 *   实测基准 `pc-golden-root.txt:431` 每格 25 半角格、5 格一行）。
 * - 样式重解析、颜色换算：段的 `fore`/`back`/`styleMask` 从 [RenderLine] 原样透传。
 * - 像素级排版：那是 [ScreenComposer] 与本包之外字形度量路（真实字体度量口径）的事。
 *
 * ## 页首对齐（PAGE-ANCHOR；2026-11-28 真机反馈）
 *
 * 「打开背包（道具菜单）一片黑、物品行看不见，但只是查看物品又能显示」（2026-11-28 玩家反馈）。
 *
 * 物品页是**整页重印**的排版：页头 2 行 + `DRAWLINE` → 列表区用
 * `CALL EQUATE_LINE, LOCAL:7 + nPageSize` 恒定垫到 40 行（`QoL_COM490_ITEMMENU.ERB:6,77`）
 * → 翻页行 + 7 个筛选项 + 若干可选按钮（`:79-108`），整页约 53 行，且每页都在
 * 「让出边界」上**一次落尾**。PC 窗口 54 行（`DEFAULT_HEIGHT_LINES`）恰好一屏装完，
 * 所以这条排版在 PC 上从不出事；手机窗口 28~34 行装不下，贴底跟随就只取到**页尾**：
 * 40 行里绝大多数是空的垫行（`対象 != MASTER` 时列表只有「使用可能道具 == 2」的那几条，
 * `COMF490 アイテム.ERB:856-896`），于是首屏 = 空白尾巴 + 底部指令区，道具行全在窗口上方。
 *
 * 处置：**不改语料版面**（那是 PC 原版的正式排版，属平台差异），由视口代偿 ——
 * 本帧落尾的行数 ≥ 窗口行数（= 一次整页重印）且提交前是贴底态时，把窗口顶行对准这一页的
 * 首行（[Viewport.showPageHead]）。几何判据只有两条、收在 `shouldAnchorPageHead`：
 * 增量不足一屏仍贴底跟随；上翻中的读者（提交前不贴底）不被拽回，见
 * `adapter/MapRedrawScrollAnchorTest` 的 2026-10-29 纪律。换页（`CLEARLINE` 撤上一页 + 重印）
 * 同样按新页首行锚 —— 真机上翻页键/点击提交前一定先 `Value = Maximum`
 * （`MainWindow.cs:799-805`、`:1402-1406`，手机侧 `CanvasConsoleView.snapToBottomForSubmit`），
 * 所以提交前贴底；锚点按 `log.size - 本帧落尾行数` 现算，不吃上一页的偏移。
 *
 * **首帧豁免（装载历史 ≠ 新页）**：这块屏的第一次提交装的是 sink 保留的**既有历史**
 * （换屏 `ConsoleFeed.swapScreen` 新建本类后整段交进来、开局第一屏也一样），那正是
 * 原版「贴底看最新」的场景，锚到页首会把玩家丢回日志最老一行 —— 所以判据只在
 * 首帧之后生效（[hasSubmitted]）。
 *
 * **与原版的差（明写取舍）**：原版对「比窗口还高的块」是 `Value = Maximum` 贴底 ⇒ 看**尾**；
 * 本移植改成看**首**。PC 的块几乎都是一页 54 行装得下，所以这条差在原版上没有可观测面；
 * 手机上「看尾」等于看不见页头（本条反馈），而「看首」至少从阅读顺序的第一行开始、
 * 页尾下滑一屏可达。规则对**所有**首帧之后的整页落尾一律适用，不给单页开白名单 ——
 * 版面判断属于语料，视口只认「一屏行数」这一个几何量。
 *
 * 已知的瞬态（不算缺陷，记录在此）：页首态下玩家点任意一行，`CanvasConsoleView.tap` 仍按
 * 原版 `MainWindow.cs:799-805` 先 `snapToBottomForTap` 再取命中 —— 页装得下时贴底与页首
 * 逐行等价（PC 无观感），页装不下时这一拍会闪到页尾，下一帧整页重印又回到页首。
 *
 * 读数钉在 `view/PageHeadAnchorTest`（真 `LineBufferConsoleSink` → `ConsoleFeed` → 本类三件套）。
 *
 * @param clientWidth 一行的**窗口**宽度（半角格，不是像素；黄金基准 1800px 在 9px 半角步进下
 *   = 200 格，步进 9px 由基准 `pc-golden-root.txt:253` 的 199 字符分隔条反推，
 *   见 `sprite/DrawLineBar.kt` 的类文档）。**画布裁剪与按钮占格标尺**用这个宽；
 *   折行与对齐读的是 [drawableWidthCells]，两者在原版就不是同一个数（见下）
 * @param maxLog 配置口径的日志上限，交 [LogBuffer.fromConfig] 解析（`Config.cs:451-455` 的
 *   500 下限与 `ConfigData.cs:62` 的 5000 默认都在**配置层**夹，裸构造不再夹取——LOG-FLOOR）；
 *   实际生效容量读 [log] 的 `maxLog`
 * @param drawableWidthCells 折行与 ALIGNMENT 对齐用的**可绘制宽度**（半角格），对应原版
 *   `Config.DrawableWidth = WindowX - max(2, FontSize/6)`（spec: `Config.cs:461-466`）——
 *   折行判据 `buttonList[i].PointX + buttonList[i].Width <= num` 的 `num` 取的是它而不是窗口宽
 *   （spec: `PrintStringBuffer.cs:205`），`SetAlignment` 的 CENTER/RIGHT 也读它
 *   （spec: `ConsoleDisplayLine.cs:80,83`）。黄金基准下它是 199 格而窗口是 200 格：
 *   3px 形状位移吃掉第 200 格（1797px ÷ 9px，见 [GOLDEN_DRAWABLE_WIDTH]）；默认等于
 *   [clientWidth]，黄金装配必须显式传 [GOLDEN_DRAWABLE_WIDTH]
 * @param heightLines 命中窗口的行数，默认 54 = 基准 `CLIENTHEIGHT=955`（:688）／
 *   语料 `emuera.config:23` 的 LINE HEIGHT 18 再按 EmueraConsole.cs:2328 取 `Height / LineHeight + 1`；
 *   绘制窗口在此之上多一排被画布裁掉的行（`ConsoleAdapter.DRAW_EXTRA_ABOVE`）
 * @param stats 帧统计（W8-RENDERPERF）；null（默认）时零开销。要 `render.frame ms=…` 的 `ms`
 *   覆盖「提交 + 绘制」整帧，把同一个实例交给 `view/ConsoleFrame`；只有 debug 构建才注入
 * @param fontWidth **字体感知排版尺**（AA 画/老虎机字符画错位修复）：折行（[LineFolder]）、
 *   列区间（[DisplayList]）与命中列（[ButtonLayer]）共用的宽度来源。
 *   装配层（真机 `CanvasConsoleView.fontDisplayWidth`、`GameHost`）把与 core 折行
 *   （`LineBufferConsoleSink.fontWidth`）**同一只**实例递进来；缺省
 *   [StaticFontDisplayWidth] = 接线前的静态 CP932 网格，headless 与既有装置逐值不变。
 *   「必须同一只实例」的语义证据见 `FontWidthRuler.asDisplayWidth` 与
 *   `FontDisplayWidth` 的类文档（`ConsoleStyledString.cs:25,82`）。
 */
class ConsoleScreen(
    val clientWidth: Int,
    val maxLog: Int,
    val heightLines: Int = DEFAULT_HEIGHT_LINES,
    val drawableWidthCells: Int = clientWidth,
    val stats: FrameStats? = null,
    val fontWidth: FontDisplayWidth = StaticFontDisplayWidth,
) {

    init {
        require(clientWidth >= 1) { "clientWidth 必须至少 1 半角格，实到 $clientWidth" }
        require(drawableWidthCells >= 1) { "drawableWidthCells 必须至少 1 半角格，实到 $drawableWidthCells" }
    }

    /** 历史存储：折行后的显示行全部落在这里（保留区容量由 [LogBuffer] 决定）。 */
    val log: LogBuffer = LogBuffer.fromConfig(maxLog)

    /**
     * 折行器：等宽字符网格口径（契约 §0.5 的第一条）。宽度是 [drawableWidthCells] ——
     * 原版折行判据读 `Config.DrawableWidth`（PrintStringBuffer.cs:205），不是窗口宽；
     * `ConsoleLogSync` 的对齐偏移也从这个折行器取宽（`ConsoleDisplayLine.cs:80,83` 同读
     * `DrawableWidth`）。
     */
    val folder: LineFolder = LineFolder(drawableWidthCells, fontWidth = fontWidth)

    /**
     * 日志提交器（适配层件）：本类的两条入口都从它走 —— 增量批用
     * `ConsoleLogSync.appendBatch`、整屏快照用 `ConsoleLogSync.submit`，
     * 二者最终都落到 `ConsoleAdapter.appendMerged` 那**唯一一份**入列规则上
     * （EmueraConsole.cs:2891-2893 临时行先删、:2947-2968 PRINTN 并入）。
     * 声明顺序在 [log] 与 [folder] 之后：它俩就是它绑定的缓冲与折行器。
     */
    val logSync: ConsoleLogSync = ConsoleLogSync(log, folder)

    /** 保留显示列表：只装「本次提交窗口」的行，行数上限正好是绘制口径的行数。 */
    val list: DisplayList = DisplayList(clientWidth, maxRows = heightLines + ConsoleAdapter.DRAW_EXTRA_ABOVE, fontWidth = fontWidth)

    /** 滚动视口：唯一的滚动状态是 `offsetFromEnd`。 */
    val viewport: Viewport = Viewport(heightLines)

    /** 按钮命中层：行坐标是 [hitRows] 的下标；命中列与折行/列区间同一把尺。 */
    val buttons: ButtonLayer = ButtonLayer(fontWidth)

    private var visibleRowsCached: List<DisplayRow> = emptyList()
    private var hitRowsCached: List<DisplayRow> = emptyList()
    private var visibleRowBaseCached: Int = 0
    private var hitRowBaseCached: Int = 0

    /**
     * 提交一批逻辑行（**增量批**喂法）：折行 + 入列全部交 [logSync]（内部即
     * `ConsoleAdapter.fold` 与 `ConsoleAdapter.appendMerged`）→ 视口对齐 → 重建命中表 → 提交显示列表。
     *
     * 与 [submitSnapshot] 二选一，别在同一个实例上混着用（差分口径不同，理由见
     * `ConsoleLogSync.appendBatch` 的 KDoc）。
     *
     * @return 本次相对上次提交变化的行级脏区（绘制口径的行下标）；内容无变化时返回空列表
     *   （幂等不变量，对应 EmueraConsole.cs:1758 的「没有新行就不重绘」）
     */
    fun submit(lines: List<RenderLine>): List<DirtyRect> {
        val atBottomBefore = viewport.atBottom
        val isFirstFrame = !hasSubmitted
        val appended = logSync.appendBatch(lines)
        if (appended.isNotEmpty()) hasSubmitted = true
        return refreshAfterSubmit(atBottomBefore, appended.size, isFirstFrame)
    }

    /**
     * 提交一次**整屏快照**（生产喂法：核心层 `LineBufferConsoleSink.snapshot()` 经
     * `ConsoleAdapter.adapt` 的产物，最旧在前；对应原版 `displayLineList` 的形态，
     * EmueraConsole.cs:238）。差分、回撤旧尾部、并入全部在 `ConsoleLogSync.submit` 里
     * （PRINTN 就地改写末行 ⇒ 快照条数不增，:2947-2970；快照变短 ⇒ 尾部按行回撤，:2999-3051），
     * 本方法只负责其后的视口／命中／显示列表那一段。
     *
     * @return 脏区，口径与 [submit] 相同；同一个快照重复提交返回**空列表**（幂等）
     */
    fun submitSnapshot(snapshot: List<RenderLine>): List<DirtyRect> {
        val atBottomBefore = viewport.atBottom
        val isFirstFrame = !hasSubmitted
        val appended = logSync.submit(snapshot)
        if (appended.isNotEmpty()) hasSubmitted = true
        return refreshAfterSubmit(atBottomBefore, appended.size, isFirstFrame)
    }

    /**
     * 只重算视口之后的环节（滚动、改窗口高度、清空后调用）；不追加任何行。
     *
     * 原版滚动条变化后走的是同一趟：`verticalScrollBarUpdate`（EmueraConsole.cs:2543-2567）
     * 之后由 `RefreshStrings` 触发重绘，取行区间按新 `Value` 现算（:1805-1812）。
     * 两条取行入口（绘制 / 命中）与行号基准都出自适配层（`ConsoleAdapter.rowsForDraw` /
     * `rowsForHit` 与 `topRowForDraw` / `topRowForHit`），`extraAbove` 的 1 与 0 不在本类。
     * 两支窗口的可见行逐行相同：`visibleRows().drop(1) == hitRows()`。
     */
    /**
     * 供右侧「大按钮」栏枚举的**更宽窗口**：日志尾部最多 [limit] 行，含屏幕外的行。
     *
     * 为什么不用 [hitRows]：命中层只装**可见窗口**。存档/读档页一页约 49 行
     * （`隨時操作存檔.ERB:153-156` 的 40 槽位循环 + 槽位 1000 + 翻页行 + EXIT），
     * 屏幕只显示得下 44~45 行时，顶部 8~9 个槽位的按钮**不在命中层**，右侧栏就少列了它们
     * （主人实测：39 个存档只认到 31 个）。
     * 栏里的按钮点下去提交的是按钮**值**，不依赖可见性，所以这里取宽窗口是对的。
     *
     * 实现：临时建一个高度 = [limit] 的 [Viewport] 贴底取行（不触碰真实视口状态）。
     */
    /**
     * HTML 浮岛原文（HTML_PRINT_ISLAND / HTML_PRINT_ISLAND_CLEAR）。
     *
     * 渲染层目前不画浮岛（原版把它们贴在窗口固定位置），但右侧栏要枚举浮岛里的
     * `button value=N`：那类页面（div + button 画的面板）的按钮只在浮岛里，
     * 不在普通显示行里，漏了它们右侧栏就少一整屏按钮。
     *
     * 浮岛变化不自增 sink.revision（core 侧口径见 LineBufferConsoleSink KDoc），
     * 所以由 ConsoleFeed.pump 每帧单独搬一次。
     */
    @Volatile
    private var islands: List<String> = emptyList()

    /** 当前浮岛原文快照（只读）。 */
    fun islandHtml(): List<String> = islands

    /** 装配层 / ConsoleFeed 更新浮岛快照。 */
    fun updateIslands(list: List<String>) {
        islands = if (list.isEmpty()) emptyList() else list.toList()
    }

    /**
     * 整屏底色（ARGB，不透明）。`SETBGCOLOR` / `RESETBGCOLOR` 的**活值**落点，由
     * `ConsoleFeed` 每帧对账发布（[updateBackground]）——它不参与行 revision：
     * 值变了、行内容没变，也要整幅重铺。绘制侧把它当 `graph.Clear` 的清屏色用，
     * 并按它判整幅（`ScreenSurfacePlanner` 的 bg 指纹）。
     *
     * 原版是控制台级字段 `bgColor`（EmueraConsole.cs:200，初值 `Config.BackColor` 黑，
     * ConfigData.cs:69），每帧 `graph.Clear(bgColor)` 清**整张**画布（`:1816`）。
     * 时停（`COMF355 時間停止.ERB:16` 的 `SETBGCOLOR C_THE_WORLD`）「整个界面变色」
     * 就落在这一层，而不是某几行文字的底色——2026-11 玩家反馈的修复。
     */
    @Volatile
    var backgroundArgb: Int = ScreenScene.DEFAULT_BACKGROUND
        private set

    /** 装配层 / ConsoleFeed 发布整屏底色（幂等：同值重复发布零效果）。 */
    fun updateBackground(argb: Int) {
        require(argb ushr 24 == 255) { "整屏底色必须不透明：0x${argb.toUInt().toString(16)}" }
        backgroundArgb = argb
    }

    fun chipRows(limit: Int = CHIP_WINDOW_ROWS): List<DisplayRow> {
        val n = minOf(limit.coerceIn(1, CHIP_WINDOW_MAX), log.size)
        if (n <= 0) return emptyList()
        return log.rowsAt((log.size - n).toLong(), n)
    }

    /**
     * div 覆盖绘制的**扫描行**（CONTRACT-DIV-WIRE W1/W2）：绘制窗口上下各加 [marginRows]
     * 行的范围内，逐行挑出「携带 div 块的锚行」，交给覆盖绘制规划器
     * （`adapter/DivOverlayPlanner.planFrame`）。
     *
     * 为什么窗口外还要扫 margin：原版对**相对块**的取景按登记行区间与可见行区间相交判
     * （ConsoleEscapedParts.cs:127-129），落点公式 `num6 + (LineNo - num3) * LineHeight`
     * 按行号算、不按「锚行在不在窗口里」算（EmueraConsole.cs:1870）—— 锚行滚出窗口、
     * 块体仍压着窗口的高块照样画（语料 TITLE.ERB:79 的 `ypos=-CLIENTHEIGHT+行高` 就是
     * 一个 ~52 行的块）。margin 取「约一屏」（调用方按画布高折行数喂）即可全覆盖语料；
     * 更高的块仍会漏，登记在 planFrame 的 KDoc（TODO(verify)）。
     *
     * 无块返回空表（绝大多数帧；本函数只多一趟窗口行的字段检查，不分配）。
     * absolute 块锚在**画布**上、与滚动无关（ConsoleEscapedParts.cs:77 的 type==3 恒进），
     * 同样只随锚行进扫描窗 —— 锚行被淘汰出保留区后块随之消失，与原版
     * `ConsoleEscapedParts.Remove`（行出列表时撤登记）同口径。
     */
    fun divOverlayScan(marginRows: Int): List<DivOverlayScanRow> {
        if (log.size <= 0 || visibleRowsCached.isEmpty() || marginRows < 0) {
            return emptyList()
        }
        val base = visibleRowBaseCached
        val start = (base - marginRows).coerceAtLeast(0)
        val rows = log.rowsAt(log.firstIndex + start, base + visibleRowsCached.size + marginRows - start)
        if (rows.isEmpty()) return emptyList()
        var out: ArrayList<DivOverlayScanRow>? = null
        for ((offset, row) in rows.withIndex()) {
            if (row.divBlocks.isEmpty()) continue
            val retained = start + offset
            if (out == null) out = ArrayList(2)
            out.add(DivOverlayScanRow(retained, log.firstIndex + retained, row.divBlocks))
        }
        return out ?: emptyList()
    }

    fun refresh(): List<DirtyRect> =
        refreshAfterSubmit(atBottomBefore = false, appendedRows = 0, isFirstFrame = false)

    /**
     * 这块屏是否已经交过**有内容**的一帧。
     *
     * **首帧不是「新页」而是「装载既有历史」**：换屏（`ConsoleFeed.swapScreen` 新建 [ConsoleScreen]
     * 后把 sink 保留的整段历史一次交进来）与开局的第一次落屏都是这种形态 —— 那时玩家要看的是
     * **最新**的尾部（原版 `Value = Maximum`），锚到页首会把他丢回日志最老一行。
     * 页首对齐因此只在**首帧之后**的整页落尾上生效；写入点是 [submit] / [submitSnapshot]。
     *
     * 空的提交（`appended` 为空 = 内容没变，`ConsoleLogSync` 的幂等路径）**不消耗**这条豁免：
     * 开局空帧 / 空快照不算装载历史，否则真正的第一屏会被当成「第二帧」而锚到页首。
     */
    private var hasSubmitted: Boolean = false

    /**
     * [refresh] 的**提交后**形态：多一条「本帧是否该把窗口回到页首」的判据
     * （类文档「页首对齐」）。
     *
     * 判据读的是**提交前**的贴底态（[submit] / [submitSnapshot] 在调 `logSync` **之前**抓好），
     * 不是提交后的 —— 提交后的偏移可能已被 `sync(buffer)` 的逻辑收缩规则归零，
     * 那会把「玩家本来上翻在看旧内容」误判成贴底、进而拽回页首
     * （`adapter/MapRedrawScrollAnchorTest` 的 2026-10-29 纪律）。
     *
     * @param isFirstFrame 本帧是这块屏的**首帧**（装载历史，见 [hasSubmitted]）⇒ 一律不锚
     */
    private fun refreshAfterSubmit(atBottomBefore: Boolean, appendedRows: Int, isFirstFrame: Boolean): List<DirtyRect> {
        stats?.beginFrame()
        viewport.sync(log)
        if (!isFirstFrame && shouldAnchorPageHead(atBottomBefore, appendedRows)) {
            viewport.showPageHead((log.size - appendedRows).coerceAtLeast(0))
        }
        visibleRowBaseCached = ConsoleAdapter.topRowForDraw(viewport)
        hitRowBaseCached = ConsoleAdapter.topRowForHit(viewport)
        visibleRowsCached = ConsoleAdapter.rowsForDraw(viewport, log)
        hitRowsCached = ConsoleAdapter.rowsForHit(viewport, log)
        buttons.attach(hitRowsCached)
        return list.submit(visibleRowsCached)
    }

    /**
     * 页首对齐的判据（**两条**）：提交前贴底 ∧ 本帧落尾的显示行数 ≥ 窗口行数。
     *
     * 页比窗口矮时不锚（照旧贴底跟随），页恰好一屏时锚与贴底逐行等价（偏移都夹到 0），
     * 所以这里不必再判「保留区有多少行」：`showPageHead` 的夹取本身把这两种情形吃掉了。
     */
    private fun shouldAnchorPageHead(atBottomBefore: Boolean, appendedRows: Int): Boolean =
        atBottomBefore && viewport.heightLines > 0 && appendedRows >= viewport.heightLines

    /**
     * 屏上要画出来的行（绘制入口：`extraAbove = ConsoleAdapter.DRAW_EXTRA_ABOVE`，
     * EmueraConsole.cs:1805-1807）。行下标 0 对应绝对行号 [visibleRowBase] + `log.firstIndex`；
     * 下标 0 那一排在画布上完全被裁掉，故 `visibleRows().drop(1) == [hitRows]`。
     */
    fun visibleRows(): List<DisplayRow> = visibleRowsCached

    /**
     * 参与命中检测的行（命中入口：`extraAbove = ConsoleAdapter.HIT_EXTRA_ABOVE`，
     * EmueraConsole.cs:2328-2331）—— 与 C# 的 `num3 = num2 - Height / LineHeight` 逐值相同。
     */
    fun hitRows(): List<DisplayRow> = hitRowsCached

    /** 绘制口径顶行的保留区下标（0 基；空视口时与 [hitRowBase] 一样为 0）。与 [visibleRows] 同批快照。 */
    val visibleRowBase: Int
        get() = visibleRowBaseCached

    /** 命中口径顶行的保留区下标。与 [hitRows] 同批快照。 */
    val hitRowBase: Int
        get() = hitRowBaseCached

    /**
     * 命中行下标 → 快照／[visibleRows] 行下标；不在绘制窗口内返回 null。
     * 绘制窗口的顶行下标比命中窗口**更靠前**（那一排被画布裁掉的溢出行在它前面），
     * 所以偏移是 `hitRowBase - visibleRowBase`：窗口够长、顶行没被夹到 0 时正好是
     * `ConsoleAdapter.DRAW_EXTRA_ABOVE - ConsoleAdapter.HIT_EXTRA_ABOVE`（见类文档「取行窗口」），
     * 行数不足一屏时两者同为 0、偏移归 0。
     */
    fun hitRowToSnapshotRow(hitRow: Int): Int? {
        if (hitRow < 0 || hitRow >= hitRowsCached.size) {
            return null
        }
        val snapshot = hitRow + (hitRowBase - visibleRowBase)
        return if (snapshot in visibleRowsCached.indices) snapshot else null
    }

    /**
     * 命中口径的 [HitTarget] → 绘制口径（行下标经 [hitRowToSnapshotRow] 换算，
     * 列区间原样保留）；不在绘制窗口内返回 null。
     * 脏矩形与绘制命令的行坐标是**绘制口径**，命中表是**命中口径**，
     * 绘制侧要用焦点态就必须先过这一步（不许把两个口径混成一个）。
     */
    fun mapToSnapshotRow(target: HitTarget?): HitTarget? {
        if (target == null) {
            return null
        }
        val row = hitRowToSnapshotRow(target.row) ?: return null
        return HitTarget(row, target.colStart, target.colEnd, target.value)
    }

    /** 绘制侧指（按）位置（命中口径行列）→ 绘制口径的焦点按钮；未命中／不在屏上返回 null。 */
    fun focusedTarget(pointing: Pair<Int, Int>?): HitTarget? =
        mapToSnapshotRow(pointing?.let { buttons.hit(it.first, it.second) })

    /**
     * 把本帧的 div 覆盖规划交给命中层（CONTRACT-DIV-HIT2）。
     *
     * 帧入口在算出 [DivOverlayFrame] 之后调一次；`blockIndex` 口径与绘制侧一致
     * （`Plan.all = behind + front` 的下标），所以本方法与
     * `ScreenComposer.composeInto(..., overlay = 同一份 frame)` 必须吃**同一帧**的产物。
     *
     * @param overlay 本帧覆盖帧（`view/ConsoleFrame.divOverlayFrame` 的输出）
     * @param metrics 像素 ↔ 半角格换算器（与绘制侧同一份）
     * @param canvasHeightPx 画布高（行顶公式基准，绘制侧同值）
     */
    fun updateDivOverlay(overlay: DivOverlayFrame, metrics: CellMetrics, canvasHeightPx: Int) {
        if (overlay.isEmpty) {
            buttons.clearDiv()
            return
        }
        // 覆盖帧的 behind/front 就是 Plan 的两个字段（planFrame 的产物即已排好序的 Plan 内容），
        // 这里只是补上画布高把 Plan 还原出来 —— blockIndex 因此与绘制侧逐个相同。
        val plan = DivOverlayPlanner.Plan(overlay.behind, overlay.front, canvasHeightPx)
        buttons.attachDiv(
            plan = plan,
            geometry = ButtonLayer.DivHitGeometry(
                metrics = metrics,
                rowCount = visibleRowsCached.size,
                canvasHeightPx = canvasHeightPx,
                // 绘制行下标 → 命中行下标：绘制窗口比命中窗口多一排被画布裁掉的溢出行。
                hitRowOffset = visibleRowBaseCached - hitRowBaseCached,
            ),
        )
    }

    /**
     * 本帧 div 子行按钮表（像素几何；顺序 = 原版命中扫描序）。
     * 帧入口未调 [updateDivOverlay] 时为空表。
     */
    fun divTargets(): List<ButtonLayer.DivHit> = buttons.divTargets()

    /** div 子行按钮的焦点（像素指针赢下命中链时才有值；绘制侧取它换色）。 */
    fun focusedDiv(): ButtonLayer.DivFocus? = buttons.focusedDiv()

    /** div 子行按钮的按下态（抬起即灭）。 */
    fun pressedDiv(): ButtonLayer.DivFocus? = buttons.pressedDiv()

    /** 像素命中的 div 子行按钮（null = 没有 div 命中，或被正文行按钮按原版优先级盖住）。 */
    fun divHitAt(xPx: Int, yPx: Int): ButtonLayer.DivHit? = buttons.hitAt(xPx, yPx)

    /** 像素长按提示（div 与正文行同一优先级链；null = 该像素没有提示）。 */
    fun divTooltipAt(xPx: Int, yPx: Int): String? = buttons.tooltipAt(xPx, yPx)

    /**
     * 记录**像素**指针（div 子行按钮的焦点/按下用）：与 [ButtonLayer.setPointer] 的格坐标
     * 指针各自独立 —— div 子行按钮不在行列表里，没有「行下标 × 列」这组坐标。
     */
    fun setDivPointer(xPx: Int, yPx: Int, pressed: Boolean) = buttons.setPointerPx(xPx, yPx, pressed)

    /** 清空像素指针（指针离开客户区 / 刷新后）。 */
    fun clearDivPointer() = buttons.clearPointerPx()

    /**
     * 绝对行号（[LogBuffer] 的权威序号）→ 快照行下标；不在绘制窗口内返回 null。
     * 「行号 → 保留区下标」这一步本身是 `ConsoleAdapter.positionOf`（原版 `lineNo - shift`，
     * EmueraConsole.cs:1865-1868、:2402）；已被淘汰或还没生成的号由它返回 null，
     * 本方法只再判「在不在绘制窗口内」。
     */
    fun lineNumberToSnapshotRow(lineNumber: Long): Int? {
        val ring = ConsoleAdapter.positionOf(log, lineNumber) ?: return null
        return if (ring in visibleRowBase until visibleRowBase + visibleRowsCached.size) {
            ring - visibleRowBase
        } else {
            null
        }
    }

    /**
     * 快照行下标（绘制口径，[visibleRows] 的下标）→ 绝对行号；不在绘制窗口内返回 null。
     * [lineNumberToSnapshotRow] 的逆运算，「保留区下标 → 行号」这一步用
     * `ConsoleAdapter.lineNoAt`（跨淘汰稳定的比较与寻址都用它取到的绝对行号）。
     */
    fun snapshotRowToLineNumber(row: Int): Long? {
        if (row < 0 || row >= visibleRowsCached.size) {
            return null
        }
        return ConsoleAdapter.lineNoAt(log, visibleRowBase + row)
    }

    /**
     * 命中查询：[row] 是 [hitRows] 的下标（命中口径，不是快照行下标），[col] 是半角格列。
     * 不做类型筛选（`ButtonAcceptance.ANY`）。
     */
    fun hit(row: Int, col: Int): HitTarget? = buttons.hit(row, col)

    /** 带类型筛选的命中查询（数值等待期字符串按钮不算命中，EmueraConsole.cs:2439、:2456）。 */
    fun hit(row: Int, col: Int, acceptance: ButtonAcceptance): HitTarget? = buttons.hit(row, col, acceptance)

    /**
     * 长按提示：该格上 `title` 的原文（null = 无提示）。
     *
     * 原版 PC 用鼠标悬停取这份文本做 ToolTip（spec: `EmueraConsole.cs:1891-1917`）；
     * 安卓没有 hover，壳层改由长按调用本方法（见 `CanvasConsoleView.tooltipAt`）。
     * 查询走 [ButtonLayer.tooltip]：`<nonbutton title>` 这种不可点文本也带提示。
     */
    fun tooltip(row: Int, col: Int): String? = buttons.tooltip(row, col)

    /**
     * **行内口径**的长按提示（[tooltip] 的加严面，`ButtonLayer.tooltipInline` 的屏幕级入口）。
     *
     * 与 [hitInline] 的分工：点击/高亮那条路要的是「有没有**可点**目标」，而提示这条路
     * 要的是「该点有没有**节点**」—— 原版 ToolTip 读 `pointingString.Title`
     * （`EmueraConsole.cs:1891-1895`），而 `pointingString` 在节点判通过后**非按钮也落**
     * （`:2373-2379`），所以不可点文本（`<nonbutton title='…'>`）同样要能查。拿
     * [hitInline] 当纵门会把这类提示整行判空（素质 / 种族的长按提示即此）。
     *
     * 纵盒按提示自己所属的节点算（`EmueraConsole.cs:2368` 的 `Top/Bottom` 判）；
     * 参数据 [hitInline] 同一套行几何，缺省 ⇒ k = 1。
     */
    @Suppress("LongParameterList")
    fun tooltipInline(
        row: Int,
        col: Int,
        yInRowPx: Float,
        fontSizePx: Int,
        rowHeightPx: Float = 0f,
        lineHeightPx: Float = 0f,
        pureArtRow: Boolean = true,
    ): String? = buttons.tooltipInline(
        row, col, yInRowPx, fontSizePx, rowHeightPx, lineHeightPx, pureArtRow,
    )

    /** 点击回环：命中则返回喂给 VM 的字符串（口径见 `button/ButtonLayer.kt` 的类文档）。 */
    fun click(row: Int, col: Int, acceptance: ButtonAcceptance = ButtonAcceptance.ANY): String? =
        buttons.hit(row, col, acceptance)?.let { buttons.selectedString(it, acceptance) }

    /**
     * 行内矩形命中（`ButtonLayer.hitInline` 的屏幕级入口）：在 [hit] 的列门之上再按图元
     * **节点纵盒**判 `yInRowPx`（原版 `EmueraConsole.cs:2368` 的 `num4 < Top || num4 > Bottom`）。
     *
     * 与 [hit] 的分工：[hit] 是「没有行内纵坐标」的旧口径（整行可点）；本方法是真机点击/
     * 悬停路径应当用的加严面 —— 图形段列上点在节点盒外不算命中。
     *
     * 行几何（[rowHeightPx] / [lineHeightPx] / [pureArtRow]）从调用方同一份
     * `RowLayout.Plan` 来，压缩行按绘制侧同一个 k 收窄纵盒（`GraphicGeometry.rowScaleOf`）；
     * 缺省参数 ⇒ k = 1（= 接线前口径），既有调用方零行为。
     */
    @Suppress("LongParameterList")
    fun hitInline(
        row: Int,
        col: Int,
        yInRowPx: Float,
        fontSizePx: Int,
        acceptance: ButtonAcceptance = ButtonAcceptance.ANY,
        rowHeightPx: Float = 0f,
        lineHeightPx: Float = 0f,
        pureArtRow: Boolean = true,
    ): HitTarget? = buttons.hitInline(
        row, col, yInRowPx, fontSizePx, acceptance, rowHeightPx, lineHeightPx, pureArtRow,
    )

    /**
     * 行内矩形口径的点击回环：与 [click] 同一回环串，但命中门是 [hitInline]。
     *
     * 真机点击必须走这条：否则压缩行/带 `ypos` 的图按钮，点在节点盒外（行内空白）也会
     * 触发 —— 屏幕上没有像素的位置不该可点（原版 `:2368` 的 y 判式）。
     */
    @Suppress("LongParameterList")
    fun clickInline(
        row: Int,
        col: Int,
        yInRowPx: Float,
        fontSizePx: Int,
        acceptance: ButtonAcceptance = ButtonAcceptance.ANY,
        rowHeightPx: Float = 0f,
        lineHeightPx: Float = 0f,
        pureArtRow: Boolean = true,
    ): String? = hitInline(
        row, col, yInRowPx, fontSizePx, acceptance, rowHeightPx, lineHeightPx, pureArtRow,
    )?.let { buttons.selectedString(it, acceptance) }

    /**
     * **文本快照**：逐显示行（绘制口径，[visibleRows]）把该行的段文本按序拼起来。
     *
     * 确定性保证（单测 `快照字节级可复现` 断言同输入两次逐字节相同）：
     * - 行的来源是 [LogBuffer] 环形槽位的**追加序**（无 HashMap 迭代序参与）；
     * - 段的来源是 `DisplayRow.runs`，由 [LineFolder] 按输入段序原样落成，顺序即打印序；
     * - TAB 已在折行时展开成 8 空格（StringMeasure.cs:57-60），这里不再做任何二次处理；
     * - 不裁剪、不 trim、不排序：`cells` 超出 `clientWidth` 的溢出行原样出文本
     *   （列裁剪是 DisplayList 提交期的绘制侧行为，快照要的是「逻辑列位置」）。
     *
     * 列位置可读性：文本里的空格 run 就是列游标本身（半角 1 格、全角 2 格，
     * [Grid.cells]），所以「第几格开始」用 `Grid.cells(line.substring(0, i))` 数即可；
     * 要直接读按钮占的格子，用 [snapshotButtonCells]。
     */
    fun snapshotText(): List<String> = visibleRowsCached.map { row -> rowText(row) }

    /**
     * 按钮占格快照：与 [hitRows] 同口径、同行序，每行一条长度 [clientWidth] 的标尺串 ——
     * 按钮覆盖的半角格写 `B`，其余写 `.`（全角段在串里同样占两格）。
     *
     * 串上的下标是**屏上绝对列**：按钮区间来自 `ButtonLayer` 的 [HitTarget]，其列号在
     * `ButtonLayer.attach` 里已经以 [DisplayRow.indentCells] 为起点
     * （spec: `ConsoleDisplayLine.cs:86-90` + `ConsoleButtonString.cs:307-315`），
     * 所以标尺长度必须恒为 [clientWidth]，不能用 `row.cells` —— CENTER/RIGHT 行有按钮时
     * 按钮落在 `indentCells` 之后，按内容宽度截断会把 `B` 全部截掉（宽 20、CENTER、
     * 内容 "BTN" 时按钮在 9..12，内容宽只有 3）。
     *
     * 行内区间是**左闭右开**的半开区间（`button/ButtonLayer.kt` 类文档，
     * 换成整数网格后避免相邻按钮共用一格；原版像素口径两端都算命中，EmueraConsole.cs:2361）。
     */
    fun snapshotButtonCells(): List<String> {
        val out = ArrayList<String>(hitRowsCached.size)
        for (rowIndex in hitRowsCached.indices) {
            val marks = CharArray(clientWidth) { '.' }
            for (target in buttons.all()) {
                if (target.row != rowIndex) {
                    continue
                }
                val from = maxOf(target.colStart, 0)
                val until = minOf(target.colEnd, marks.size)
                for (cell in from until until) {
                    marks[cell] = 'B'
                }
            }
            out.add(String(marks))
        }
        return out
    }

    /** 快照的单一字符串形态：行间用 LF 连接（供夹具比对），行尾空格原样保留。 */
    fun snapshotTextJoined(): String = snapshotText().joinToString("\n")

    /**
     * 清空整屏（原版 `ClearDisplay`：列表清空、`logicalLineCount = 0`、`deletedLines = 0`、
     * `lineNo = 0`，EmueraConsole.cs:2801-2813），并把显示列表交一份空快照、滚动条回初始态、
     * 快照提交器的「上次快照」记忆一起丢掉（`ConsoleLogSync.reset`）。
     *
     * @return 清空产生的脏区（原版此处 `lastDrawnLineNo = -1` 强制整屏重绘，:2813 之后刷新）
     */
    fun clear(): List<DirtyRect> {
        log.clear()
        logSync.reset()
        viewport.onCleared()
        return refresh()
    }

    /** 一行的快照文本：段按打印序原样拼接，无分隔符、不 trim（TAB 已在折行时展开）。 */
    private fun rowText(row: DisplayRow): String {
        val sb = StringBuilder(row.cells.coerceAtLeast(0))
        for (run in row.runs) {
            sb.append(run.text)
        }
        return sb.toString()
    }

    companion object {

        /** 右侧栏枚举窗口的默认行数（够覆盖一整个长页面的按钮）。 */
        const val CHIP_WINDOW_ROWS: Int = 64

        /** 右侧栏枚举窗口上限（防极端配置把整本日志扫一遍）。 */
        const val CHIP_WINDOW_MAX: Int = 256

        /**
         * 绘制入口比命中入口多要的行数 —— 适配层两个常量之差
         * （`ConsoleAdapter.DRAW_EXTRA_ABOVE` 对 `HIT_EXTRA_ABOVE`）。
         * 这一排**在画布上完全被裁掉**（C# 两式的 `num3` 逐值恒等，EmueraConsole.cs:1805-1807
         * 对 :2328-2331），所以它是「同一窗口多取一排」，不是第二套可见口径。
         * 本类不再自己写 1 与 0；要读那两个数请用适配层常量本身。
         */
        const val EXTRA_ABOVE_ROWS: Int = ConsoleAdapter.DRAW_EXTRA_ABOVE - ConsoleAdapter.HIT_EXTRA_ABOVE

        /**
         * 基准窗口高 955（`pc-golden-root.txt:688`）／行高 18（`emuera.config:23`）的命中口径行数。
         * 黄金窗口尺寸在本仓只有这一处字面量，`ScreenComposer` 的同名常量引用它。
         */
        const val DEFAULT_HEIGHT_LINES: Int = 955 / 18 + 1

        /**
         * 黄金基准的可用宽度（半角格）：1800px（基准 `:689`）／9px 半角步进
         * （步进由基准 `:253` 的 199 字符分隔条反推，见 `sprite/DrawLineBar.kt`）。
         * 只作**窗口宽**（画布裁剪、按钮标尺），不进折行器 —— 折行读 [GOLDEN_DRAWABLE_WIDTH]。
         */
        const val GOLDEN_CLIENT_WIDTH: Int = Grid.DEFAULT_CLIENT_WIDTH / 9

        /**
         * 黄金基准的折行／对齐宽度（半角格）：`Config.DrawableWidth = WindowX - max(2, FontSize/6)`
         * = 1800px - 3px = 1797px（spec: `Config.cs:461-466`），9px 半角步进下 = 199 格。
         * 原版折行判据 `PointX + Width <= num` 的 `num` 就是它（spec: `PrintStringBuffer.cs:205`），
         * CENTER/RIGHT 的整行平移也读它（spec: `ConsoleDisplayLine.cs:80,83`）；
         * 与核心层黄金管线的 `GoldenPipeline.PC_DRAWABLE_WIDTH`（199）同一口径。
         * 差的那 1 格：窗口 200 格里最后 3px 被形状位移吃掉，第 200 格装不进 DrawableWidth。
         */
        const val GOLDEN_DRAWABLE_WIDTH: Int = 1797 / 9
    }
}

/**
 * [ConsoleScreen.divOverlayScan] 的一行：保留区下标 + 绝对行号 + 该行锚定的块
 * （块几何/子行全量，见 [DisplayDivBlock]）。
 */
class DivOverlayScanRow(
    val retainedIndex: Int,
    val lineNo: Long,
    val blocks: List<DisplayDivBlock>,
)

/**
 * 构造一行的便捷工厂（夹具与真机绑定层共用）。
 *
 * 样式一律**入队时固定**，不在渲染期回看当前样式 —— 原版 `ConsoleStyledString` 在构造时就
 * 抄下 Color／FontStyle／Fontname（ConsoleStyledString.cs:26-43），所以 SETCOLOR 只影响后续段。
 */
object ScreenRows {

    /** 默认前景色 `0xC0C0C0`：基准实测 `DEF=` 读数（`pc-golden-root.txt:269`，GETDEFCOLOR）。 */
    const val DEFAULT_FORE: Int = 0xC0C0C0

    /** 默认背景色 `0x000000`：基准实测 `BGRESET=` 读数（`pc-golden-root.txt:271`，GETDEFBGCOLOR 见 :270）。 */
    const val DEFAULT_BACK: Int = 0x000000

    /** 基准默认字体名：`pc-golden-root.txt:279-280` 的 `FONT=`／`FONT_DEFAULT=`。 */
    const val DEFAULT_FONT: String = "黑体"

    /** 一段普通文本。 */
    fun run(
        text: String,
        fore: Int = DEFAULT_FORE,
        back: Int? = null,
        styleMask: Int = 0,
        fontName: String = DEFAULT_FONT,
        kind: RunKind = RunKind.TEXT,
        buttonValue: Any? = null,
        focusFore: Int = TextRun.DEFAULT_FOCUS_COLOR,
    ): TextRun = TextRun(
        text = text,
        fore = fore,
        back = back,
        styleMask = styleMask,
        fontName = fontName,
        kind = kind,
        buttonValue = buttonValue,
        focusFore = focusFore,
    )

    /**
     * 前导空白段：占 [cells] 个半角格（不足一格的那个半角位会被舍掉，
     * 因为空白本身按半角计，1 格 = 1 个空格）。
     *
     * 这是本波表达「列偏移」的唯一手段 —— `DisplayRow` 还没有列偏移／对齐字段（Kernel.kt 归
     * c-adapt 独占），而原版 PRINTC 居中／右对齐本来就是把空格写进段文本里
     * （EmueraConsole.cs:3267-3279，实测基准 `:431` 每格 25 半角格、`:259` 的 23 个前导空格）。
     */
    fun pad(cells: Int, fontName: String = DEFAULT_FONT): TextRun =
        run(text = " ".repeat(if (cells < 0) 0 else cells), fontName = fontName)

    /** 数值按钮段（PRINTBUTTON 的 long 重载，EmueraConsole.cs:3301-3307）。 */
    fun button(text: String, value: Long): TextRun = run(text = text, kind = RunKind.BUTTON, buttonValue = value)

    /** 字符串按钮段（PRINTBUTTON 的 string 重载，EmueraConsole.cs:3293-3299）。 */
    fun button(text: String, value: String): TextRun = run(text = text, kind = RunKind.BUTTON, buttonValue = value)

    /**
     * 一条完整逻辑行。[isLogicalLine] 默认 true；PRINTN 续接行传 false
     * （`isLogicalLine` 只有逻辑行首行为 true，PrintStringBuffer.cs:193、:206）。
     */
    fun line(
        vararg runs: TextRun,
        isLogicalLine: Boolean = true,
        isLineEnd: Boolean = true,
    ): RenderLine = RenderLine(runs = runs.toList(), isLogicalLine = isLogicalLine, isLineEnd = isLineEnd)

    /**
     * 一条文本行（单个段）。空串原样交下去 —— 折行器对零内容行返回空列表
     * （PrintStringBuffer.cs:198-201），原版靠调用侧先塞一个空格（EmueraConsole.cs:3379-3382），
     * 那是适配层的活，本函数**不代做**；要复刻屏上空行请传 `" "`（基准 `:65` 实测就是一个空格）。
     */
    fun textLine(
        text: String,
        fore: Int = DEFAULT_FORE,
        back: Int? = null,
        isLogicalLine: Boolean = true,
        isLineEnd: Boolean = true,
    ): RenderLine = line(
        run(text = text, fore = fore, back = back),
        isLogicalLine = isLogicalLine,
        isLineEnd = isLineEnd,
    )
}
