/** C 档：依赖 core.host 尚未上移 commonMain */
package com.kotera.port.render.adapter

import com.kotera.port.core.fn.ColorNames
import com.kotera.port.core.host.Alignment
import com.kotera.port.core.host.CellWidth
import com.kotera.port.render.Grid
import com.kotera.port.render.RenderLine
import com.kotera.port.render.RunKind
import com.kotera.port.render.TextRun
import com.kotera.port.render.displaylist.InlineGraphic
import com.kotera.port.render.glyph.CellMetrics

/** 百分比尺寸的分母（`<img height='50%'>` 一类的百分比形态）。 */
private const val PERCENT_DENOMINATOR: Int = 100
private const val CHAR_CACHE_SIZE: Int = 32
private const val INITIAL_FONT_FRAME_SLOTS: Int = 8
private const val INITIAL_RUN_CAPACITY: Int = 16
private const val FAST_ATTR_SLOTS: Int = 8
private const val RECT_PARAM_COUNT: Int = 4
private const val ASCII_LIMIT: Int = 0x7F
private const val PACK_SHIFT: Int = 32
private const val PACK_LOW_MASK: Long = 0xFFFFFFFFL
private const val HEX_COLOR_TEXT_LENGTH: Int = 7
private const val HEX_NIBBLE_SHIFT: Int = 4
private const val ASCII_LOWER_DELTA: Int = 32
private const val ASCII_ZERO: Char = '0'
private const val ASCII_LOWER_A: Char = 'a'
private const val ASCII_UPPER_A: Char = 'A'
private const val HEX_DIGIT_BASE: Int = 10
private const val DECIMAL_DIGIT_LIMIT: Int = 9
private const val DECIMAL_BASE: Long = 10L
private const val INT_MAX_LONG: Long = Int.MAX_VALUE.toLong()
private const val INT_MIN_ABS: Long = 2147483648L
private const val OPAQUE_ARGB: Int = 0xFF000000.toInt()
private const val RGB_MASK: Int = 0xFFFFFF

/**
 * HTML 段的**宽容**展平（M10-GFX）：把 `HTML_PRINT` 原文里内联的 `<img>` / `<shape>`
 * 变成显示列表的图形段，同时把标签标记从可见文本里剥掉。
 *
 * ## 为什么这一层必须存在
 *
 * 本作的立绘与标题图**不是** `PRINT_IMG` 画的，是 `HTML_PRINT` 画的：
 * `ERB/TITLE.ERB:59` 的标题图 `HTML_PRINT "<p align='center'><img src='TW_title001'>"`、
 * `ERB/BODY_INFO/GET_BODY_SETS.ERB:117` 的角色图 `<img src='bodyGraph_X' width=... height=...>`
 * （语料里 `<img` 共 51 处）。core 的 `LineBufferConsoleSink.printHtml` 明确不解析标签、
 * 只把原文存成一个 [com.kotera.port.core.host.LineBufferConsoleSink.Kind.HTML] 段
 * （其 KDoc：「行体 HTML 的排版归 M4」），适配层又约定「原样搬运、不做任何再解析」
 * （见 `ConsoleAdapter` 类文档）。于是真机上屏的是**整串 HTML 源码**，图一张都没有。
 * 本类就是「M4 那一步」里**只关乎图形**的最小落点。
 *
 * ## 与 `html/MiniHtml` 的分工
 *
 * `MiniHtml` 是原版 `HtmlManager.tagAnalyze`（spec: `HtmlManager.cs:951-1678`）的严格复刻，
 * 契约明确不覆盖 `button` / `nonbutton` / `div` / `shape`（命中即抛 UNSUPPORTED_TAG，
 * 见其类文档），而本作语料里 `<button` 196 处、`<div>` / `<shape>` 44 处 ——
 * 直接拿它做生产排版会在绝大多数含按钮的行上抛异常。所以这里用**宽容**口径：
 * 认识的标签照语义处理，不认识的一律「丢掉标记本身、保留其间文本」，绝不抛。
 * 脚本可见行为不受影响（`HTML_STRINGLEN` / `HTML_ESCAPE` 等仍走 core 与 `MiniHtml` 那两条），
 * 变的只有用户可见的屏上内容。
 *
 * ## 语义出处（逐条）
 *
 * - 图形段是**与文本同游标的一段**，不是覆盖层（spec: `EmueraConsole.cs:3192-3200`）；
 * - `<img>` 尺寸：`height` 缺省 = `Config.FontSize`；带 `px` 直接用像素，否则是
 *   `FontSize * num / 100`；`width` 缺省时按基图纵横比 `DestBaseSize.Width * height /
 *   DestBaseSize.Height`（spec: `ConsoleImagePart.cs:66-80`）；`ypos` 同口径（`:81`）；
 * - sprite 查不到时原版把重建出来的 `<img ...>` 标签当文本画（spec: `ConsoleImagePart.cs:60-64`
 *   的 `base.Text = base.AltText`）—— 本类的「解析不出尺寸」同样退化成原文文本；
 * - `<shape type='space' param='w'>` 与 `<shape type='rect' param='...'>` 的
 *   1 参 / 4 参分支与百分比换算（spec: `ConsoleShapePart.cs:50-69`），
 *   色 = `color` 属性、缺省 `userStyle.Color`（spec: `ConsoleShapePart.cs:12` 的入参）；
 *   落不成图形段的 shape 接回重建标签文案当文本（`ConsoleErrorShapePart`，
 *   spec: `ConsoleShapePart.cs:71-74` + `ConsoleErrorShapePart.cs:12-26`）；
 * - 样式位是异或/状态机语义，本类只做宽容近似：`<b>` 置位、`</b>` 清位；
 * - `<font bcolor=...>` 改的是**焦点态字色**（[TextRun.focusFore]，原文 `ButtonColor`）：
 *   `HtmlManager.cs:131-149` 的 `GetSS` 把帧里的 `BColor` 交给 `StringStyle.ButtonColor`，
 *   `ConsoleStyledString.cs:105-111` 在 `isFocus` 时用它画字；它**不是**背景色，
 *   所以不写进 [TextRun.back]（div 的块底色走 `RenderLine.divBlocks` 覆盖块，
 *   CONTRACT-HTMLDIV-B1 D4）；
 * - `</font>` 整帧出栈还原 fore/focusFore/fontName（原版帧是
 *   `HtmlAnalzeStateFontTag { Color, BColor, FontName }` 的整体出栈
 *   （`HtmlManager.cs:1655-1670` 缺属性继承外层、`:998-1004` 的 `RemoveAt(Count - 1)`）；
 *   **styleMask 不归 font 管**：原版 FontStyle 是独立异或字段，font 标签从不动它
 *   （HtmlManager.cs:964-980）——`</font>` 不得把 `<font>` 里开的 `<b>` 一起清掉。
 * - `&nbsp;` 还原成半角空格 U+0020（spec: `HtmlManager.cs:783-785`，`MiniHtml.unescape` 同口径）；
 * - 颜色名/十六进制：命名色（core 的 [ColorNames]）、`color='#RRGGBB'`（含 `#0x` 前缀）、
 *   `color='N'`（数值 = RGB 整数）都吃，解析不出就保持外层色
 *   （spec: `HtmlManager.cs:1680-1725` 的三条分支，本类不抛；逐条口径见 [colorOf]）。
 *   **注意**：原版对不带 `#` 的值走 `Color.FromName`，「能按十六进制解析」的一律抛
 *   InvalidColorName2（`HtmlManager.cs:1701-1721`）—— 纯数字（如 16711680）原版**必报**
 *   CodeEE，宽容层留十进制支只为不中断显示；语料 0 处（2026-10-26 复核审查 render-C2
 *   更正本注释此前「数值都吃 = 官方口径」的误述；严格路 MiniHtml.stringToColor 与原版一致）。
 * - `<p align>` / `<nobr>`：解析进行级状态（HtmlManager.cs:1096-1141）。
 *   **只对直印 HTML 行生效**（段快照 `htmlOption == false`，即 `HTML_PRINT` 未带 toPrintBuffer
 *   参数的形态）：原版 `html2DisplayLine` 每串 HTML 新建一份状态、默认 LEFT
 *   （HtmlManager.cs:536 的 `new HtmlAnalzeState()`），产出线逐条 `SetAlignment(state.Alignment)`
 *   （HtmlManager.cs:702-710），而 `SetAlignment` 的一次性守卫（ConsoleDisplayLine.cs:52-56）
 *   让 `addDisplayLine` 里的控制台 ALIGNMENT（EmueraConsole.cs:2937-2944）对这类行**失效** ——
 *   直印 HTML 行永远按自己的 `<p align>`（缺省 LEFT）对齐，不吃 ALIGNMENT 语句的活状态。
 *   toPrintBuffer 形态走 `Html2ButtonList`，在 `buttonsOutput != null` 处提前返回
 *   （HtmlManager.cs:679-682），对齐与 nobr 都**不生效**（按钮并入打印缓冲、随普通 Flush 折行），
 *   本类对 `htmlOption == true` 的段同样两者都不应用。
 *
 * ## 占宽
 *
 * 图形段的文本负载填**等量半角空格**（不是空串）：`grid/LineFolder` 与 `ConsoleAdapter`
 * 的宽度权威是 `Grid.cells(run.text)`，填空格才能让折行、`<p align>` 居中、脏矩形
 * 都按图的实际占宽走；绘制侧走 [InlineGraphic] 分支，不会把这些空格铺出来。
 * 原版对应的口径是「节点自带 `Width`、`SetWidth` 不再测量」（spec: `ConsoleImagePart.cs:104-115`）。
 *
 * @property metrics 像素 ↔ 半角格换算器（必须与 `CanvasConsoleView` 同一份，
 *   否则占宽与实际绘制的列位置会分叉）
 * @property sizeSource 基图尺寸来源（`<img>` 没写 `width` 时要按纵横比推宽，
 *   spec: `ConsoleImagePart.cs:67-71`）；null 时缺宽的图片按 `height` 见方占位
 * @property scriptFontPixelSize **脚本 `px` 的基准字号**（= 引擎生效 `Config.FontSize`）。
 *   `px` 形态一律经 [CellMetrics.scriptPixels] 折算成设备像素，与百分比形态共用一把尺；
 *   缺省 0 = 不折算（恒等），headless 与既有用例逐值不变。口径与踩坑见该函数的 KDoc
 */
class HtmlRunFlatten(
    private val metrics: CellMetrics,
    private val sizeSource: ImageSizeSource? = null,
    private val scriptFontPixelSize: Int = 0,
) {

    /** 资源基图的目标尺寸（`ASprite.DestBaseSize`，spec: `ASpriteSingle.cs` / `AppContents.cs:80-88`）。 */
    fun interface ImageSizeSource {
        /** 返回 `width * 1 shl 16 or height` 的打包整数；查不到返回 null。 */
        fun destSize(resource: String): Int?

        /**
         * 该资源的**绘制帧此刻拿不拿得到**（MODERN-R12-DIVW2）：尺寸表命中而帧不可用时，
         * [HtmlRunFlatten.emitImage] 落原版单出口（AltText 当文本接回行内、宽度按文本量，
         * 显式 `width`/`height` 不生效 —— 与绘制侧缺帧回落 R9-B 同一把尺，判据见 core
         * `CellWidth.imgWidthPxOrNull` 的唯一名下文档）。
         *
         * 缺省 true = 本来源**不接帧判定**：展平按「有帧」处理，宽度照旧按图宽入表
         * （接线前旧读数；绘制侧的缺帧回落照旧在绘制时自行发生）。生产形状 =
         * `SpriteBitmapSource`（platform）：它同时是尺寸源与帧源（`frameOf`），两边同源。
         */
        fun frameAvailable(resource: String): Boolean = true
    }

    /** 当前这一笔展平的输出槽：单 run 接口指向 [scratch]，[flattenAll] 直接指向整行结果。 */
    private var out: MutableList<TextRun> = ArrayList()

    /** 当前 run 在 [out] 里的起始下标：`flattenAll` 复用整行结果时，前序 run 已占的格只走
     * [cursorSeed] 计一次，[padForPos] 的本地游标必须从本 run 的第一条输出起算，避免双算。 */
    private var runStartIndex: Int = 0
    private val scratch = ArrayList<TextRun>()
    private val text = StringBuilder()
    private val fastAttrs = FastAttrs()
    private val scanner = Scanner()

    /**
     * 单字符文本的小缓存（固定 32 槽、按 `Char` 查、不装箱）：一格字形在整屏反复出现，
     * 同一不可变 String 可安全给多条 [TextRun] 共享 —— 省掉每个 run 一次 `toString()`。
     * 长度不是 1 的文本（实体解出、合并段）仍各造一份，严格按原文。
     */
    private val charKeys = CharArray(CHAR_CACHE_SIZE)
    private val charValues = arrayOfNulls<String>(CHAR_CACHE_SIZE)
    private var charCursor = 0

    /** 本行是否**切出过图形段**：决定收尾那条文字段的 kind（见 [flush]）。 */
    private var graphicEmitted = false

    private var fore = DEFAULT_FORE
    private var back: Int? = null
    private var focusFore = TextRun.DEFAULT_FOCUS_COLOR
    private var styleMask = 0
    private var fontName = DEFAULT_FONT

    /**
     * 当前处在哪个 HTML `<button value=N>` 之内：null = 普通文本。
     *
     * 原版 HTML 按钮是可点节点（`HtmlManager.cs` 的 `<button>` 分支把文本装进
     * `ConsoleButtonString`，命中判定走 `EmueraConsole.cs:2358-2361`）；本轮补的是
     * **生产链里缺失的那一半** —— 展平器过去把标签丢掉、文本降级成 TEXT，于是
     * `DisplayRow.runs` 里没有 `kind=BUTTON` 的段，`ButtonLayer.attach` 自然建不出
     * 命中区，真机上 `<button>` 选项只能在右侧栏点。
     *
     * 这里只记「按钮内文本」这一件事：标签本身的样式（按下态描边）仍由绘制侧按
     * [RunKind.BUTTON] 决定；值原样保留为字符串（`value` 属性是字符串域，
     * 回车提交时再按等待类型解析，见 `ButtonLayer.selectedString`）。
     */
    private var buttonValue: Any? = null

    /** 当前按钮的世代号（[TextRun.buttonId]）：同一个 `<button>` 拆出的多段会并成一条命中区。 */
    private var buttonId = -1

    /**
     * 当前是否处在 `<clearbutton>` 区间（原版 `HtmlAnalzeState.FlagClearButton`，
     * `HtmlManager.cs:1549-1551`）：区间内的 `<button>` 一律降级成**非按钮** ——
     * 正文照画、`IsButton = false`，`ConsoleButtonString` 不进可点命中。
     *
     * eraTW 的 CLEARLINE 重绘靠它作废上一屏的按钮：地图页的 `<button value='34'>34`
     * 在移动后重印为 `<clearbutton>…<button value='34'>34…</clearbutton>`。
     * 本仓 `LineBufferConsoleSink.splitHtmlLines` 已让这个区间逐行自含（闭合/重放），
     * 所以这里按串复位即可。
     */
    private var clearButton = false

    /**
     * 当前标签的 `title` 原文（[TextRun.tooltip]）：`<button>` / `<nonbutton>` 开标签时取值，
     * 对应闭标签与每串 HTML 收尾时清空。
     *
     * 原版对两种标签建的是**同一份**状态 `HtmlAnalzeStateButtonTag.ButtonTitle`
     * （`HtmlManager.cs:1514-1520` 取值，`:147` 的 `IsButton` 只管可点性），
     * 收尾时把 `Title` 一并赋给 `ConsoleButtonString`（`HtmlManager.cs:841-847`）——
     * 所以不可点的 `<nonbutton title='…'>`（本作 `qol_update.ERB:145` 的过滤提示）
     * 在 PC 上悬停同样弹提示。本类只把原文挂到 run 上，可点身份仍由 [buttonValue] 决定。
     * PC 的 ToolTip 取值见 `EmueraConsole.cs:1891-1917`（`:1909` 把 `<br>` 换成换行）。
     */
    private var tagTitle: String? = null

    /**
     * 当前按钮组标签的 `pos` 值（`<button pos='N'>` / `<nonbutton pos='N'>` 的 N，
     * 原版 `HtmlAnalzeStateButtonTag.PointX` + `PointXisLocked`，HM :1533-1534）。
     *
     * 原版语义（POS-WIRE 落地的三条，全部在 cssToButton / 布局面收口）：
     * - `cssToButton` 对带锁标签整组 `LockPointX(state.LastButtonTag.PointX)`
     *   （HM :848-851）；`LockPointX` 落 `PointX = rel_px * Config.FontSize / 100`
     *   （ConsoleButtonString.cs:157-163）—— **行左缘起算的绝对像素**，与 Alignment 无关
     *   （`SetAlignment` 的 `ShiftPositionX` 对锁定按钮照移不误，ConsoleDisplayLine.cs:62-90、
     *   ConsoleButtonString.cs:307-315），且原版要求 nobr + 左对齐否则串尾抛 CodeEE
     *   （HM :683-697；严格路 `HtmlStrictParser` 已复刻该校验，到本层的一律已合法）。
     * - 游标接力：`setWidthToButtonList` 逐组 `CalcPointX(pointx); pointx = PointX + Width`
     *   （PrintStringBuffer.cs:393-411）—— 锁定组**之后**的内容从「锁定落点 + 组宽」继续，
     *   组前的内容照常从 0 推进；锁定点在游标之前（重叠）也**不夹取**，后者原样画上去。
     * - 折行判 `PointX + Width <= DrawableWidth`（PrintStringBuffer.cs:217）里的 PointX
     *   就是这个锁定值。
     *
     * 本层把锁定值落成**组首段之前的带号间隔段**（[padForPos]）：目标列 =
     * `graphicSize(N, isPx=false).second`（与 img 尺寸同一把「字号百分比 → 半角格」的尺），
     * 正 gap 交空白推进、负 gap 走 `InlineGraphic.Space` 的负宽回退（XRAY 同款机制，
     * `DisplayList.prepare` 对负 space 只回退列游标不产命令）—— 原版允许锁定点落在当前
     * 游标之后或之前（语料 `カラム機能.ERB:169` 一行的三个列块 pos 就是 2050/2050/0 非单调），
     * 网格模型靠负 space 才能两向都表达。
     */
    private var tagPos: Int? = null

    /**
     * pos 组还没落过**任何内容段**（[padForPos] 只在组首段前插一次间隔段）。
     *
     * 置位时机 = 开标签处（此刻 [rectBands] 必为空：`openTag` 的 `button` / `nonbutton`
     * 分支都先 `flushCurrentText` 把条带清空）⇒ padForPos 时缓冲里的条带只可能是本组自己的
     * 首段内容，间隔段必须落在它们之前，所以 padForPos **不** flush 条带。
     */
    private var posPending = false

    /**
     * 行级列游标种子：本串 HTML 之前、**同一显示行**上其他 run 已占的格数。
     *
     * 直印 HTML 行（`htmlOption == false`）的段恒是行首段，种子恒 0；toPrintBuffer 形态
     * （`htmlOption == true`）的 HTML 段可以排在 PRINT 缓冲行的中段，原版那里 pos 锁定的是
     * **整条缓冲行**的绝对点位（锁定值随 `ConsoleButtonString` 进打印缓冲、随普通 Flush
     * 一起排游标，PrintStringBuffer.cs:393-411 不区分段来源），所以 gap 要从行首算起。
     * 种子由 [flattenAll] 按行内前序 run 累加（与 `DisplayList.prepare` 同一宽度式）。
     */
    private var cursorSeed = 0

    /** 4 参 `<shape type='rect'>` 的像素级条带缓冲（见 [appendRectBand] / [flushRectBands]）。 */
    private val rectBands = ArrayList<RectBand>()

    /** 按钮世代号发号器（每遇到一个开标签 +1）。 */
    private var buttonSeq = 0

    /**
     * `<font>` 帧：开标签时压栈、闭标签整帧还原 fore/focusFore/fontName。
     *
     * 对应原版 `HtmlAnalzeStateFontTag`（`Color` / `BColor` / `FontName` 三字段，
     * `HtmlManager.cs:1655-1670` 的缺属性继承外层）+ `FonttagList.RemoveAt` 整体出栈
     * （`:998-1004`）。**styleMask 不入栈**：原版 FontStyle 是独立异或字段、font 标签
     * 从不动它（HtmlManager.cs:964-980），`<font>` 里开的 `<b>` 要活到自己的 `</b>`。
     */
    private class FontFrame {
        var fore: Int = 0
        var back: Int? = null
        var focusFore: Int = 0
        var fontName: String = ""
    }

    /**
     * `<font>` 帧的复栈（B 相）：槽位按深度复用，热路径不再每标签 new [FontFrame]。
     * 深度随嵌套回退自动回落，每个展平串开头归零；槽位数最多等于历史最大嵌套深度。
     */
    private var fontFrames = arrayOfNulls<FontFrame>(INITIAL_FONT_FRAME_SLOTS)
    private var fontDepth = 0

    private fun pushFontFrame() {
        if (fontDepth == fontFrames.size) {
            fontFrames = fontFrames.copyOf(fontDepth * 2)
        }
        var frame = fontFrames[fontDepth]
        if (frame == null) {
            frame = FontFrame()
            fontFrames[fontDepth] = frame
        }
        frame.fore = fore
        frame.back = back
        frame.focusFore = focusFore
        frame.fontName = fontName
        fontDepth++
    }

    private fun popFontFrame(): Boolean {
        if (fontDepth <= 0) return false
        fontDepth--
        val frame = fontFrames[fontDepth]
        if (frame != null) {
            fore = frame.fore
            back = frame.back
            focusFore = frame.focusFore
            fontName = frame.fontName
            frame.fontName = ""
            frame.back = null
        }
        return frame != null
    }

    /**
     * 最近一次 [flatten] 解析出的 `<p align>`（无 `<p>` 或属性不认时 null）。
     * 仅当被展平的段是直印 HTML（`htmlOption == false`）时才被 [flattenLine] 采纳
     * —— 语义出处见类文档「`<p align>` / `<nobr>`」条。
     */
    private var parsedAlign: Alignment? = null

    /** 最近一次 [flatten] 是否见到 `<nobr>`（HtmlManager.cs:1100-1104 置位；闭合不解）。 */
    private var parsedNobr = false

    /**
     * [flattenAll] 对**直印 HTML 段**（`htmlOption == false`）收集到的行级状态：
     * [directAlign] 取自该段解析出的 `<p align>`（没写就是 null，消费侧落成 LEFT）；
     * [directNobr] 是该段是否见到 `<nobr>`。toPrintBuffer 段不参与收集
     * （HtmlManager.cs:679-682 的提前返回，见类文档）。
     */
    private var directAlign: Alignment? = null
    private var directNobr = false

    /** 展平一条 run；非 HTML 段原样返回（一条都不动）。 */
    fun flatten(run: TextRun): List<TextRun> = flatten(run, 0)

    /**
     * 展平一条 run，行级列游标从 [lineCursorCells] 起算（[flattenAll] 对混排行传前序占宽，
     * 直印行恒 0；语义见 [cursorSeed]）。
     */
    private fun flatten(run: TextRun, lineCursorCells: Int): List<TextRun> {
        if (run.kind != RunKind.HTML || run.text.indexOf('<') < 0 && run.text.indexOf('&') < 0) {
            return listOf(run)
        }
        scratch.clear()
        flattenCore(run, lineCursorCells, scratch)
        return ArrayList(scratch)
    }

    /**
     * 把一个 HTML run 展平追加进 [target]（不造中间输出表；全串纯标签时也补一条空段，
     * 与单 run 接口的约定一致）。调用前 [out] 指向 [target]。
     */
    private fun flattenCore(run: TextRun, lineCursorCells: Int, target: MutableList<TextRun>) {
        out = target
        val before = target.size
        runStartIndex = before
        text.setLength(0)
        graphicEmitted = false
        fore = run.fore
        back = run.back
        focusFore = run.focusFore
        styleMask = run.styleMask
        fontName = run.fontName
        fontDepth = 0
        parsedAlign = null
        parsedNobr = false
        // 按钮态逐串 HTML 复位：原版每串 HTML 都新建一份 `HtmlAnalzeState`
        // （spec: `HtmlManager.cs:536`），串尾未闭合的 `<button>` 不影响下一串。
        // 不复位则上一行漏下来的 `buttonValue` 会把下一行**按钮区间外**的
        // 文本/图形段折成可点（违背「只有源按钮区间才带可点身份」，
        // 该身份是 `ButtonLayer` 入表的唯一凭据）。[buttonSeq] 不重置：
        // 世代号只需逐开标签唯一，跨串单调递增不影响同源合并判定。
        buttonValue = null
        buttonId = -1
        tagTitle = null
        tagPos = null
        posPending = false
        cursorSeed = lineCursorCells
        clearButton = false
        scanner.src = run.text
        scanner.pos = 0
        scanner.scan()
        flush(run)
        if (target.size == before) {
            // 全串都是标签、剥完一个字符都不剩：交一条同列宽的空段，
            // 免得整条显示行变成「没有任何命令」而躲过脏矩形（残影）。
            target.add(run.copy(text = ""))
        }
    }

    /**
     * 展平一整条显示行：逐 run 展平之外，还把**直印 HTML 段**（`htmlOption == false`）
     * 解析出的 `<p align>` / `<nobr>` 落到行的 `align` / `noBreak` 上。
     *
     * 直印行的对齐**无条件**按解析结果取（没写 `<p align>` 就是 LEFT）：
     * 原版对这类行逐条 `SetAlignment(state.Alignment)`（HtmlManager.cs:702-710，
     * state 缺省 LEFT），一次守卫（ConsoleDisplayLine.cs:52-56）让它吃掉
     * `addDisplayLine` 的控制台 ALIGNMENT（EmueraConsole.cs:2937-2944）。
     * 行没有任何直印 HTML 段、或解析没带来任何变化时原行实例原样返回
     * （调用方靠实例同一性省掉重挂）。
     */
    fun flattenLine(line: RenderLine): RenderLine {
        val runs = flattenAll(line.runs)
        val direct = line.runs.any { it.kind == RunKind.HTML && !it.htmlOption }
        val align = if (direct) (directAlign ?: Alignment.LEFT) else line.align
        val noBreak = if (direct && directNobr) true else line.noBreak
        if (runs === line.runs && align == line.align && noBreak == line.noBreak) {
            return line
        }
        return line.copy(
            runs = if (runs === line.runs) line.runs else runs,
            align = align,
            noBreak = noBreak,
        )
    }

    /** 展平一批 runs（顺序保持；非 HTML 段零拷贝原样进表）。 */
    fun flattenAll(runs: List<TextRun>): List<TextRun> {
        directAlign = null
        directNobr = false
        var touched = false
        for (r in runs) {
            if (r.kind == RunKind.HTML && (r.text.indexOf('<') >= 0 || r.text.indexOf('&') >= 0)) {
                touched = true
                break
            }
        }
        if (!touched) return runs
        val result = ArrayList<TextRun>(maxOf(runs.size, INITIAL_RUN_CAPACITY))
        for (r in runs) {
            if (r.kind == RunKind.HTML && (r.text.indexOf('<') >= 0 || r.text.indexOf('&') >= 0)) {
                // 行级游标种子 = 前序 run（含已展平段，pos 间隔段也在内）的占宽和
                // —— 与 DisplayList.prepare 的逐段累加同式，pos 的绝对点位要从行首算起。
                flattenCore(r, cursorCellsOf(result), result)
                if (!r.htmlOption) {
                    // 直印段：把本轮解析出的行级状态收集上去（多段时后段覆盖前段，
                    // 与原版「一串 HTML 一份状态」的逐串产出同序）。
                    directAlign = parsedAlign
                    directNobr = parsedNobr
                }
            } else {
                result.add(r)
            }
        }
        return result
    }

    /**
     * 一批 run 的占宽和（格）—— 与 `displaylist/DisplayList.prepare` 的列游标累加
     * 同一宽度式：图形段取 `InlineGraphic.widthCells`（负 space 照回退），
     * 文本段取 `Grid.cells`（TAB 展开后逐码元累加）。
     */
    private fun cursorCellsOf(runs: List<TextRun>, fromIndex: Int = 0): Int {
        var col = 0
        for (i in fromIndex until runs.size) {
            val r = runs[i]
            col += r.graphic?.widthCells ?: Grid.cells(r.text)
        }
        return col
    }

    // ------------------------------------------------------------------
    // 扫描
    // ------------------------------------------------------------------

    private inner class Scanner {
        var src: String = ""
        var pos = 0

        fun scan() {
            while (pos < src.length) {
                val ch = src[pos]
                when {
                    ch == '<' -> tag()
                    ch == '&' -> entity()
                    else -> {
                        // 条带只在**紧邻**的四参 rect 之间合并（core 的 `CellWidth.rectBandRun`
                        // 同样在遇到任何文本时断开）。文本插在条带中间必须先落掉攒着的块，
                        // 否则渲染把 6 块并成 1 个矩形、折行预算却按 3+3 两块算 —— 两把尺分叉，
                        // 且这段文本会被挪到整条矩形之后（见 [appendRectBand] 的 KDoc）。
                        if (rectBands.isNotEmpty()) flushRectBands()
                        text.append(ch)
                        pos++
                    }
                }
            }
        }

        /** `<` 开头的一切：注释、开标签、闭标签；结构不合法时按原文吞掉这个 `<`（宽容）。 */
        @Suppress("CyclomaticComplexMethod", "ReturnCount")
        private fun tag() {
            val start = pos
            if (src.startsWith("<!--", start)) {
                // 注释同样不是条带内容（core 的扫描遇非 shape 标签即断）。
                if (rectBands.isNotEmpty()) flushRectBands()
                val end = src.indexOf("-->", start + 4)
                pos = if (end < 0) src.length else end + 3
                return
            }
            val close = start + 1 < src.length && src[start + 1] == '/'
            var i = if (close) start + 2 else start + 1
            while (i < src.length && !src[i].isWhitespace() && src[i] != '>' && src[i] != '/') i++
            if (i == start + (if (close) 2 else 1)) {
                if (rectBands.isNotEmpty()) flushRectBands()
                text.append('<')
                pos = start + 1
                return
            }
            val nameStart = if (close) start + 2 else start + 1
            val nameEnd = i
            val end = findTagEnd(src, i)
            if (end < 0) {
                if (rectBands.isNotEmpty()) flushRectBands()
                text.append('<')
                pos = start + 1
                return
            }
            if (!close) fastAttrs.parse(src, i, end)
            pos = end + 1
            if (close) {
                closeTag(src, nameStart, nameEnd)
            } else {
                openTag(src, nameStart, nameEnd)
            }
        }

        /**
         * 从 [from] 起找标签的结束 `>`：**引号内的 `>` 不算**。
         *
         * 语料剧本书选择页的真形态是 `title='初始剧本<br>内容量适中…'` —— 属性值里带
         * `<br>`。按裸 `indexOf('>')` 会在 `title` 里那个 `>` 截断，剩余属性文本
         * （`内容量适中…'>`）会被当成标签间正文画到屏上，同时污染按钮标签。
         * 原版 `HtmlManager` 的属性扫描按引号成对推进（`HtmlManager.cs:1010-1050`），
         * 这里对齐同一口径。
         */
        private fun findTagEnd(src: String, from: Int): Int {
            var i = from
            var quote = '\u0000'
            while (i < src.length) {
                val c = src[i]
                if (quote != '\u0000') {
                    if (c == quote) quote = '\u0000'
                } else if (c == '\'' || c == '"') {
                    quote = c
                } else if (c == '>') {
                    return i
                }
                i++
            }
            return -1
        }

        private fun entity() {
            // 实体解出来是可见文本，与 [scan] 的普通字符同一条「条带遇文本即断」判据。
            if (rectBands.isNotEmpty()) flushRectBands()
            val semi = src.indexOf(';', pos + 1)
            if (semi < 0 || semi <= pos + 1) {
                text.append('&')
                pos++
                return
            }
            val body = src.substring(pos + 1, semi)
            val resolved = resolveEntity(body)
            if (resolved == null) {
                // 认不出的实体按原文留着（原版是抛 CodeEE，这里宽容：屏上多几个字符
                // 比整行消失好，脚本可见的 HTML_UNESCAPE 仍归 core 那条实现）。
                text.append('&').append(body).append(';')
                pos = semi + 1
                return
            }
            text.append(resolved)
            pos = semi + 1
        }
    }

    private fun resolveEntity(body: String): String? {
        when (body.lowercase()) {
            "lt" -> return "<"
            "gt" -> return ">"
            "amp" -> return "&"
            "quot" -> return "\""
            "apos" -> return "'"
            "nbsp" -> return " " // spec: HtmlManager.cs:783-785 落 U+0020 而不是 U+00A0
        }
        if (body.isEmpty() || body[0] != '#') return null
        val hex = body.length > 1 && (body[1] == 'x' || body[1] == 'X')
        val digits = if (hex) body.substring(2) else body.substring(1)
        val code = digits.toIntOrNull(if (hex) 16 else 10) ?: return null
        if (code < 0 || code > 0xFFFF) return null
        return code.toChar().toString()
    }

    private fun parseAttrs(body: String): Map<String, String> {
        val map = HashMap<String, String>(4)
        var i = 0
        while (i < body.length) {
            while (i < body.length && (body[i].isWhitespace() || body[i] == '/')) i++
            var nameStart = i
            while (i < body.length && body[i] != '=' && !body[i].isWhitespace()) i++
            if (i == nameStart) {
                i++
                continue
            }
            val name = body.substring(nameStart, i).lowercase()
            while (i < body.length && body[i].isWhitespace()) i++
            if (i >= body.length || body[i] != '=') {
                map[name] = ""
                continue
            }
            i++
            while (i < body.length && body[i].isWhitespace()) i++
            if (i >= body.length) {
                map[name] = ""
                break
            }
            val quote = body[i]
            if (quote == '\'' || quote == '"') {
                i++
                nameStart = i
                while (i < body.length && body[i] != quote) i++
                map[name] = body.substring(nameStart, i)
                if (i < body.length) i++
            } else {
                nameStart = i
                while (i < body.length && !body[i].isWhitespace()) i++
                map[name] = body.substring(nameStart, i)
            }
        }
        return map
    }

    private fun openTag(src: String, nameStart: Int, nameEnd: Int) {
        // 条带的连续性判据：只有紧邻的 `shape` 标签才可能并入同一条带。`<br>` / `<p>` /
        // `<div>` / 未知标签这类**零宽标签**在 core 的 `CellWidth.rectBandRun` 里同样会
        // 断开扫描（它只认连续的可合并 shape），这里不 flush 就会出现「渲染跨标签合并、
        // 折行预算分段」的两把尺。`shape` 自己分支内各形态分别处理（单参/错误形态走
        // emitGraphic/flushCurrentText，本身就会 flush；四参 x==0 才继续攒条带）。
        val isShape = tagNameEquals(src, nameStart, nameEnd, "shape")
        if (!isShape) flushRectBands()
        // 改样式之前先把攒着的文字落成一段：原版扫到 `<` 就先用**当前**样式快照建一个
        // `ConsoleStyledString` 节点，之后才轮到 `tagAnalyze` 去改状态
        // （spec: `HtmlManager.cs:569-575` 的 `new ConsoleStyledString(str3, htmlAnalzeState.GetSS())`
        // 对 `:596` 的 `tagAnalyze(...)`；样式快照取自 `:128` 的 `GetSS()`）。
        // 于是样式节点各自成段：`<b>粗</b>平` 在原版是两个节点，移植侧也必须交两条 run，
        // 否则加粗与后面的平字会被并进同一段、屏上两种样式都丢（`flushCurrentText()` 在
        // 缓冲区为空时是 no-op，所以这里不需要额外的守卫）。
        // `br` / `p` / `div` / `button` 一类不改样式的标签走 `else`，不 flush（不改状态就不该断段）。
        val addedStyle = styleMaskFor(src, nameStart, nameEnd)
        if (addedStyle != 0) {
            flushCurrentText()
            styleMask = styleMask or addedStyle
            return
        }
        when {
            tagNameEquals(src, nameStart, nameEnd, "font") -> {
                // 开标签的样式位叠加与 `font` 压栈（spec: `HtmlManager.cs:1058-1090` 的
                // `state.FontStyle |= fontStyle`、`:1601-1640` 的 `FonttagList.Add(...)`）。
                // 帧里存 fore/focusFore/fontName 三件：闭标签整帧还原（原版 `:998-1004`
                // 是 `RemoveAt(Count - 1)` 整体出栈）。styleMask 不进帧 —— font 标签在
                // 原版从不动 FontStyle。
                openFontTag(fastAttrs)
            }
            tagNameEquals(src, nameStart, nameEnd, "img") -> emitImage(fastAttrs)
            isShape -> emitShape(fastAttrs)
            // HTML 按钮：开标签后其间的文本产物落成 `kind=BUTTON` 的段（带值），
            // 由 `ButtonLayer.attach` 生成真实命中区（见 [buttonValue] 的类注释）。
            tagNameEquals(src, nameStart, nameEnd, "button") -> {
                openButtonTag(fastAttrs)
            }
            // `<clearbutton>` 打开：区间内的 `<button>` 降级成不可点文本
            // （HtmlManager.cs:1549-1551 的 `IsButton = false`），标题照旧保留。
            tagNameEquals(src, nameStart, nameEnd, "clearbutton") -> clearButton = true
            // 不可点的高亮块：吃 `title` 与 `pos`（原版 `IsButton = false` 的同一份状态，
            // 提示与定位锁照样落到 `ConsoleButtonString`，HtmlManager.cs:841-851）。
            tagNameEquals(src, nameStart, nameEnd, "nonbutton") -> {
                openNonButtonTag(fastAttrs)
            }
            // p / br / div / button / nonbutton / clearbutton 与任何未知标签：
            // 标记本身丢掉，其间文本保留（见类文档「与 MiniHtml 的分工」）。
            // 唯二的例外是 `<p align>` 与 `<nobr>` 的**行级状态**（不改样式、不断段，
            // 只把值记进 [parsedAlign] / [parsedNobr]，由 [flattenLine] 落到直印行的
            // align / noBreak 上；出处见类文档「`<p align>` / `<nobr>`」条）。
            tagNameEquals(src, nameStart, nameEnd, "p") -> {
                openParagraphTag(fastAttrs)
            }
            tagNameEquals(src, nameStart, nameEnd, "nobr") -> parsedNobr = true
            else -> Unit
        }
    }

    private fun styleMaskFor(src: String, nameStart: Int, nameEnd: Int): Int = when {
        tagNameEquals(src, nameStart, nameEnd, "b") -> Grid.STYLE_BOLD
        tagNameEquals(src, nameStart, nameEnd, "i") -> Grid.STYLE_ITALIC
        tagNameEquals(src, nameStart, nameEnd, "s") -> Grid.STYLE_STRIKE
        tagNameEquals(src, nameStart, nameEnd, "u") -> Grid.STYLE_UNDERLINE
        else -> 0
    }

    private fun openFontTag(attrs: FastAttrs) {
        flushCurrentText()
        pushFontFrame()
        val fontColor = fastColor(attrs, "color")
        if (fontColor != NO_COLOR) fore = fontColor
        // `bcolor` 是焦点态字色（`StringStyle.ButtonColor`），不是背景色：
        // `HtmlManager.cs:131-149` 的 `GetSS` 直接把帧里的 `BColor` 交给 buttonColor。
        val buttonColor = fastColor(attrs, "bcolor")
        if (buttonColor != NO_COLOR) focusFore = buttonColor
        // 原版 font 标签的属性白名单只有 color/bcolor/face 三件，其余属性一律抛
        // CodeEE（HtmlManager.cs:1623-1639 的 default 分支）。曾自造过 `<font bgcolor>`
        // 往 back 槽塞底色——全语料与子模组 0 处使用、原版查无此属性（2026-11 审查
        // 时序停背景修复拆除；div 块底色现走 `RenderLine.divBlocks` 覆盖块，
        // CONTRACT-HTMLDIV-B1 D4）。
        attrs.get("face")?.takeIf { it.isNotEmpty() }?.let { fontName = it }
    }

    private fun openButtonTag(attrs: FastAttrs) {
        flushCurrentText()
        // `title` 是按钮的悬停提示（`HtmlManager.cs:1514-1520` 取值、`:847`
        // 随整条按钮打包；PC 由 `EmueraConsole.cs:1891-1917` 当 ToolTip 用）。
        // 安卓没有 hover，这份原文随 run 带下去，由长按取出显示。
        // 与 `value` 分开取：原版 `title` 的解析不受 `IsButton` 影响
        // （`HtmlManager.cs:1547` 只把 `value` 的有无写进 `IsButton`），
        // 所以没 `value` 的 `<button title>` 在 PC 上照样弹提示。
        tagTitle = attrs.get("title")?.trim()?.takeIf { it.isNotEmpty() }
        // `pos` 是同一份标签状态上的绝对定位锁（HM :1523-1535 与 title 同处解析，
        // :848-851 在 cssToButton 随整组落 LockPointX）：value 有无 / clearbutton
        // 区间都不影响它（原版 `IsButton` 与 pos 互不相干，HM :1547 与 :1533-1534）。
        tagPos = parsePos(attrs)
        posPending = tagPos != null
        val v = attrs.get("value")
        if (v != null && !clearButton) {
            // 纯数字值落成长整型：与 `PRINTBUTTON` 数值按钮同型（`ButtonLayer`
            // 的 INT 闸只放行 Long，见 `selectedString`；原版 HTML 按钮在整数等待
            // 里点得动，靠的就是这一点）。非数字值保持字符串，交给等待侧解析。
            buttonValue = v.toLongOrNull() ?: v
            buttonId = ++buttonSeq
        }
    }

    private fun openNonButtonTag(attrs: FastAttrs) {
        flushCurrentText()
        tagTitle = attrs.get("title")?.trim()?.takeIf { it.isNotEmpty() }
        tagPos = parsePos(attrs)
        posPending = tagPos != null
    }

    private fun openParagraphTag(attrs: FastAttrs) {
        val align = attrs.get("align")?.lowercase()
        if (align != null) {
            // 不认的取值原版抛 CodeEE（HtmlManager.cs:1138-1141），这里宽容为不记。
            parsedAlign = when (align) {
                "left" -> Alignment.LEFT
                "center" -> Alignment.CENTER
                "right" -> Alignment.RIGHT
                else -> null
            }
        }
    }

    private fun closeTag(src: String, nameStart: Int, nameEnd: Int) {
        // 闭标签同样是「非条带内容」：core 的扫描遇到 `</…>` 会断开，这里先落条带，
        // 避免 `</button>` 之后的内容被并进前一个条带（宽度与段序都会错位）。
        flushRectBands()
        // 与 [openTag] 同一条理由：闭标签同样先断段，才改样式
        // （spec: `HtmlManager.cs:964-980` 的 `state.FontStyle ^= fontStyle`、
        //  `:998-1004` 的 `FonttagList.RemoveAt(末尾)`）。
        when {
            tagNameEquals(src, nameStart, nameEnd, "b") -> {
                flushCurrentText(); styleMask = styleMask and Grid.STYLE_BOLD.inv()
            }
            tagNameEquals(src, nameStart, nameEnd, "i") -> {
                flushCurrentText(); styleMask = styleMask and Grid.STYLE_ITALIC.inv()
            }
            tagNameEquals(src, nameStart, nameEnd, "s") -> {
                flushCurrentText(); styleMask = styleMask and Grid.STYLE_STRIKE.inv()
            }
            tagNameEquals(src, nameStart, nameEnd, "u") -> {
                flushCurrentText(); styleMask = styleMask and Grid.STYLE_UNDERLINE.inv()
            }
            tagNameEquals(src, nameStart, nameEnd, "font") -> {
                flushCurrentText()
                // 弹栈还原 fore/back/fontName 三件（HtmlManager.cs:998-1004 的 RemoveAt；
                // `GetSS` 只读栈顶一条的 FontName/Color/BColor，HtmlManager.cs:128-155）。
                // styleMask **不还原**：原版 font 标签从不动 FontStyle，`<font>` 里开的
                // `<b>` 要活到它自己的 `</b>` 才闭。
                popFontFrame()
            }
            // 按钮结束：先把按钮内最后一截文本按 BUTTON 落段（pos 组的间隔段要在
            // 这次落段前插，见 [padForPos]），再退回普通文本态。
            tagNameEquals(src, nameStart, nameEnd, "button") -> {
                flushCurrentText()
                buttonValue = null
                buttonId = -1
                tagTitle = null
                tagPos = null
                posPending = false
            }
            // 不可点块结束：先落最后一截文本，再退回普通文本态。
            tagNameEquals(src, nameStart, nameEnd, "nonbutton") -> {
                flushCurrentText()
                tagTitle = null
                tagPos = null
                posPending = false
            }
            // 作废区间结束：后续 `<button>` 恢复可点（HtmlManager.cs:1021-1027 只清标志）。
            tagNameEquals(src, nameStart, nameEnd, "clearbutton") -> clearButton = false
            else -> Unit
        }
    }

    // ------------------------------------------------------------------
    // 图形段
    // ------------------------------------------------------------------

    /**
     * `<img>`：尺寸换算逐条照 `ConsoleImagePart.cs:66-82`，缺宽时按纵横比推。
     *
     * ## 竖向：`height` 与百分比 `ypos` 都按字号（原版 `ConsoleImagePart.cs:66,78,81`）
     *
     * `height` 两支、`ypos` 的 `px` 支与百分比支都按字号折，与原版逐式一致：
     * `top = raw_ypos.isPx ? num : num × Config.FontSize / 100`。
     *
     * **百分比 `ypos` 不能按行高折**：原版只认 `Config.FontSize`，从不认 `LINE HEIGHT`。
     * 把「行」写进 `ypos` 的语料（如 eraTW 的 `グラフィック表示.ERB:219`：
     * `100 × K × (一行の高さ / フォントサイズ)`）自己会乘 `lineHeight / fontSize` 的比值，
     * 端口按 `fontPixelSize` 折回去仍精确得到 `K × 端口行高`（端口行高 = 字号 × 语料行高比）。
     * 而没做这层换算、直接写百分比定位的语料（如 eraQueenA+ 人外扩展版的
     * `ypos='-950'` 标题图、`ypos='-200'` 人物简介立绘）在 17/20 配置下若按行高折，
     * 偏移会被放大 `20/17` 倍：标题图被顶出屏幕顶部裁掉、立绘整行上飘。
     * `height` 同理不换尺（`height='180px'` 与 `height='1000'` 必须同高，见
     * `HtmlRunFlattenTest` 的「真机档下 px 与百分比折成同一个高」）。
     *
     * **不做任何横向夹取**：原版 `destRect` 就是 `(0, top, Width, num)`（`ConsoleImagePart.cs:82`），
     * 宽度只由 `height` / `width` 两个属性与基图纵横比决定，与窗口宽无关。图比窗口宽时原版
     * 的处置是「整块排到下一行 + 右侧被绘制区裁掉」：`ConsoleImagePart.CanDivide => false`
     * （`:35`）让折行器不能切它，`PrintStringBuffer.ButtonsToDisplayLines` 见
     * `PointX + Width > DrawableWidth` 就换行（`PrintStringBuffer.cs:217-249`）。
     *
     * 移植侧曾经在这里按窗口宽夹过一次（只压宽不压高），那是为绕开「行模型等高、图片行
     * 无法自定义行高」的临时手段，代价是**画面上的横纵比与原图不一致**、且脚本给的
     * `width` 被静默改写。2026-10-26 按 ADR-005 去掉：超宽就按原版溢出裁切，需要「整块
     * 缩进屏」的场景由 `ImageBandMerge`（竖带合并，另有 `bandAvailWidthPx` 参数）负责，
     * 那是显式的合成动作，不再改写单张图的尺寸。
     *
     * `srcm` 属性 = 取色遮罩图（原版 `cImageM`，`ConsoleImagePart.cs:44,98-101`），与
     * `PRINT_IMG` 的第 3 实参同义。空串按「没有遮罩」置 null（`:51-54` 的重建守卫
     * `!string.IsNullOrEmpty(MappingGraphName)` 与 `:98` 的 `GetSprite` 同口径：空名查不到
     * 精灵）；非空时原样落到 [InlineGraphic.Image.mappingResource]，本层只填字段，
     * 命中取色的消费侧在 render-canvas 的 `CanvasConsoleView.mappingColor`。
     */
    /**
     * 显式尺寸（img 的 `width`、shape 的单参 param）→ `(物理像素, 占格)`。
     *
     * 脚本字号 > 0：script px 由 [CellWidth.graphicScriptPx] 定值（与折行同尺，
     * 2026-11-05 遗留①），物理宽 = `scriptPx(script px)`、占格 = [CellWidth.graphicCells]；
     * 百分比形态的基尺从设备字号换到脚本字号再折设备，物理差 ≤1 设备像素。
     * 脚本字号缺省（0，headless/既有测试）：逐值走改造前的设备尺 ——
     * px 形态 `scriptPx(num)`、% 形态 `fontPixelSize × num / 100`，
     * 占格 = `cellsFor(物理宽, 半角格宽)`。
     */
    private fun graphicSize(num: Int, isPx: Boolean): Pair<Int, Int> {
        if (scriptFontPixelSize > 0) {
            val spx = CellWidth.graphicScriptPx(num.toLong(), isPx, scriptFontPixelSize.toLong())
            val px = scriptPx(spx.toInt())
            return px to CellWidth.graphicCells(spx, scriptFontPixelSize.toLong())
        }
        val px = if (isPx) scriptPx(num) else scaledPx(metrics.fontPixelSize, num, PERCENT_DENOMINATOR)
        return px to InlineGraphic.cellsFor(px, metrics.cellPixelWidth)
    }

    /**
     * `value * numerator / denominator` 的 Long 中间量 + Int 夹取（审查 R1）。
     * `num` / `height.num` 是脚本可控量，Int 乘法遇 `<img height='99999999'>`
     * 会回绕成负高，尺寸/占格整条错乱。
     */
    private fun scaledPx(value: Int, numerator: Int, denominator: Int): Int =
        (value.toLong() * numerator / denominator)
            .coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong())
            .toInt()

    private fun emitImage(attrs: FastAttrs) {
        val src = attrs.get("src") ?: ""
        val source = sizeSource
        val base = if (src.isEmpty()) null else source?.destSize(src)
        val baseHeight = base?.and(0xFFFF) ?: 0
        // 原版单出口（`ConsoleImagePart.cs:60-65`）：图元取不到 ⇒ `Text = AltText`，整段
        // 尺寸计算被 `return` 跳过（**显式 width/height 都不生效**），节点按文本画、按文本
        // 量宽（`:104-115`）。移植侧的「取不到」= 宿主已接线且查表未命中 / 基图高 ≤ 0
        // （后者原版是 `:69` 整数除零，端口按 ADR-005 登记为 miss，见 HtmlStrict 同一条）。
        // 宿主未接线时判不了 miss，保持旧口径（见下方 `else` 的见方占位）。
        // 缺帧面（MODERN-R12-DIVW2）：尺寸命中而绘制时**帧拿不到**（R9-B 已把画回落到
        // AltText）⇒ 与 miss 同一条单出口：AltText 当文本接回行内、显式 width/height 不生效、
        // 宽度按文本量 —— 量与画同一把尺。判据唯一名下 = core `CellWidth.imgWidthPxOrNull`
        // 的文档表（本函数消费同一判据，不许另写一份）；`frameAvailable` 缺省 true =
        // 尺寸源未接帧判定 ⇒ 保持图宽旧读数（接线前行为，绘制侧回落照旧自行发生）。
        val unavailable = source != null && (base == null || baseHeight <= 0)
        val frameMissing = source != null && base != null && !source.frameAvailable(src)
        if (unavailable || frameMissing) {
            emitImageAltText(attrs)
            return
        }
        emitGraphic(buildImageGraphic(attrs, src, source, base, baseHeight))
    }

    private fun buildImageGraphic(
        attrs: FastAttrs,
        src: String,
        source: ImageSizeSource?,
        base: Int?,
        baseHeight: Int,
    ): InlineGraphic.Image {
        val height = mixedNum(attrs.get("height"))
        val width = mixedNum(attrs.get("width"))
        val ypos = mixedNum(attrs.get("ypos"))
        val fontPx = metrics.fontPixelSize
        val heightPx = imageHeightPx(height, fontPx)
        // 显式 width 走 [graphicSize]（脚本尺主路）；缺 width 的纵横比回落没有脚本 px
        // 可言，照旧设备尺。
        val explicit = width?.takeIf { it.num != 0 }?.let { graphicSize(it.num, it.isPx) }
        val widthPx = when {
            explicit != null -> explicit.first
            base != null -> {
                val bw = base ushr 16
                // baseHeight > 0 由上面的 miss 单出口保证（base 非空 ⇒ sizeSource 非空）。
                scaledPx(bw, heightPx, baseHeight)
            }
            // 未接线（sizeSource == null）：判不了「图元在不在」，保留「见方」占位 ——
            // 这是登记过的偏差（本类调用方的生产 HTML 路恒带尺寸源，见 ConsoleFeed）。
            else -> heightPx
        }
        // 负尺寸 = 原版的「翻转」形态：`ConsoleImagePart.cs:83-92` 先把 destRect 挪到
        // `-Width` 再令 `Width = -destRect.Width`（**布局占宽恒为正**）。布局侧取绝对值
        // 保持原样（与「宽度量」同原版），**镜像信息另落 flipX/flipY**（B2）。
        // 判据逐符号照 `:83` / `:88`：看的是**折算后**的宽/高是否 < 0 —— 所以
        // 「width 没给、由负高按纵横比派生」（`:69`）的那一支派生出负宽时同样算水平翻转，
        // 与「脚本只写了负 height」就两个轴都镜像的原版行为一致。
        // `ypos` 负值与 height 负值是两件事：前者只是往上摆（`:81`），不翻转。
        val flipX = widthPx < 0
        val flipY = heightPx < 0
        val layoutW = kotlin.math.abs(widthPx)
        val layoutH = kotlin.math.abs(heightPx)
        // 百分比 `ypos` 按字号折（原版 `ConsoleImagePart.cs:81`：`num × Config.FontSize / 100`），
        // 与 `height` 百分比、`px` 支同一把尺；按行高折会把未自带行高换算的语料整体推偏
        // （见 emitImage 的 KDoc）。Long 中间量与 [CellMetrics.scriptPixels] 同一条
        // 「不许 Int 回绕」的纪律。
        val yOffsetPx = when {
            ypos == null -> 0
            ypos.isPx -> scriptPx(ypos.num)
            else -> (ypos.num.toLong() * fontPx / PERCENT_DENOMINATOR)
                .coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong())
                .toInt()
        }
        return InlineGraphic.Image(
                resource = src,
                widthPx = layoutW,
                heightPx = layoutH,
                yOffsetPx = yOffsetPx,
                widthCells = kotlin.math.abs(
                    explicit?.second ?: InlineGraphic.cellsFor(widthPx, metrics.cellPixelWidth),
                ),
                buttonResource = attrs.get("srcb")?.takeIf { it.isNotEmpty() },
                // 取色遮罩图（原版 `cImageM`）：`<img srcm='…'>` 与 `PRINT_IMG` 的第 3 实参同义。
                // 判据照 `ConsoleImagePart.cs:51-54`（重建 AltText 时 `!string.IsNullOrEmpty` 才写
                // `srcm=`）与 `:98-101`（`cImageM = AppContents.GetSprite(MappingGraphName)`）：
                // 空串按「没有遮罩」= null，否则命中路径会去查一个名叫空串的 sprite。
                mappingResource = attrs.get("srcm")?.takeIf { it.isNotEmpty() },
                flipX = flipX,
                flipY = flipY,
                // 原版构造期**无条件**重建 AltText（`ConsoleImagePart.cs:44-59`），命中支同样
                // 带着它；绘制侧 sprite 取不到 / 未创建时按 `:168,175-182` 画这串。
                // 少了这个字段，缺帧回落（headless 的 drawChildImage、Canvas 的 drawImage /
                // drawDivImage）就没有可画的文案 —— 官方那屏有字、端口这屏全空。
                //
                // 只在尺寸源已接线（宿主能判「图元在不在」）时填：未接线是登记过的「见方
                // 占位」档，这一档连 miss 都判不了，altText 保持 null 让缺帧回落退化为接入前
                // 的静默。R12-DIVW2 起缺帧面（尺寸命中、帧拿不到）在展平期就落 TEXT
                // （[emitImageAltText] 同一条单出口）—— 帧判定已接线（frameAvailable 答 false）
                // 的标签根本走不到本命中支；未接帧判定的来源（frameAvailable 缺省 true）仍按
                // 本支展平成图，altText 供绘制侧回落用。生产 HTML 路恒带尺寸源（见 ConsoleFeed），
                // 因此线上行为不缺这一支。
                altText = if (source != null) imageAltText(attrs) else null,
        )
    }

    private fun imageHeightPx(height: Mixed?, fontPx: Int): Int = when {
        height == null || height.num == 0 -> fontPx
        height.isPx -> scriptPx(height.num)
        else -> scaledPx(fontPx, height.num, PERCENT_DENOMINATOR)
    }


    /**
     * `<img>` 的 AltText 重建（spec: `ConsoleImagePart.cs:44-59`，格式 `Utils.AddTagArg`
     * `:457-462` / `AddTagMixedNumArg` `:364-371`）。
     *
     * **单源**：[emitImage] 命中支的 [InlineGraphic.Image.altText] 与 [emitImageAltText]
     * 的 miss 回落文案是同一份重建结果 —— 同一标签在「命中但缺帧」与「图元 miss」两条
     * 链上必须逐字符同串（原版只有构造期那一次 `stringBuilder` 拼装）。
     * 属性值取展平层解析出的原文（[parseAttrs] 不解实体），百分比按脚本字号归一
     * （`Config.FontSize` 语义，见 [InlineGraphic.imgAltText] 的 KDoc）。
     */
    private fun imageAltText(attrs: FastAttrs): String {
        fun pair(raw: String?): Pair<Long, Boolean>? =
            mixedNum(raw)?.let { it.num.toLong() to it.isPx }
        return InlineGraphic.imgAltText(
            resource = attrs.get("src") ?: "",
            buttonResource = attrs.get("srcb")?.takeIf { it.isNotEmpty() },
            mappingResource = attrs.get("srcm")?.takeIf { it.isNotEmpty() },
            height = pair(attrs.get("height")),
            width = pair(attrs.get("width")),
            ypos = pair(attrs.get("ypos")),
            fontSizePx = if (scriptFontPixelSize > 0) scriptFontPixelSize else metrics.fontPixelSize,
        )
    }

    /**
     * img 图元 **miss** 的 AltText 回落：把重建的标签文案接回行内当普通文本
     * （原版 `ConsoleImagePart.cs:60-65` 的 `Text = AltText`；宽度由 `SetWidth` 的文本
     * 度量给出，`:104-115`）。
     *
     * 重建口径与 core 折行侧 [com.kotera.port.core.host.CellWidth.imgAltText] 同一条：
     * `<img src='…'>` + `srcb`（非 null）/ `srcm`（非空）/ `height`·`width`·`ypos`
     * （原始 num != 0 才写，`ConsoleImagePart.cs:44-59` + `Utils.cs:364-371`），
     * 百分比按脚本字号归一（`Config.FontSize`）。属性值用展平层解析出的原文
     * （[parseAttrs] 不解实体，core 的 `tagAttr` 同样取原文，两边同一串）。
     */
    private fun emitImageAltText(attrs: FastAttrs) {
        // miss 的 img 也是 pos 组的首段内容（与 [emitShapeAltText] 同判：标签本身入 list 即建按钮）。
        padForPos()
        flushCurrentText()
        // 重建口径是 [imageAltText] 的单源（与命中支的 altText 字段同一串）。
        out.add(
            TextRun(
                text = imageAltText(attrs),
                fore = fore,
                back = back,
                styleMask = styleMask,
                fontName = fontName,
                kind = if (buttonValue != null) RunKind.BUTTON else RunKind.TEXT,
                buttonValue = buttonValue,
                buttonId = if (buttonValue != null) buttonId else -1,
                focusFore = focusFore,
                tooltip = tagTitle,
            ),
        )
    }

    /**
     * `<shape type='rect|space' param='...'>`：分支照 `ConsoleShapePart.cs:50-69`。
     *
     * 落不成图形段的 shape **不丢弃**：原版落到 `ConsoleErrorShapePart`（ConsoleShapePart.cs:71-74），
     * 它的 `Text`/`AltText` 是重建的标签文案、`DrawTo` 按普通文本画（ConsoleErrorShapePart.cs:12-26）、
     * `SetWidth` 按文本量宽（:28-37）——即玩家屏上会看到重建出来的 `<shape ...>` 原文。
     * 本层同样把重建文案当文本接回行内（样式取当前快照，宽容近似）。
     */
    private fun emitShape(attrs: FastAttrs) {
        val type = (attrs.get("type") ?: "").lowercase()
        val params = (attrs.get("param") ?: "").split(',').map { mixedNum(it.trim()) }
        // <shape> 的 color 是 RGB 域（原版 GetColor 不带 alpha）：这里补成不透明 ARGB。
        // 少了这一句，drawRect 拿到 0x00RRGGBB 会画成**全透明** —— 真机「少女祈祷中」
        // 进度条只剩 [100%] 文本、彩色条消失就是这个 bug（2026-10-23 云真机实拍）。
        val color = OPAQUE_ARGB or ((colorOf(attrs, "color") ?: fore) and RGB_MASK)
        val lineHeight = metrics.fontPixelSize
        val emitted = when (type) {
            "space" -> emitSpaceShape(params)
            "rect" -> emitRectShape(params, color, lineHeight)
            else -> false
        }
        if (!emitted) emitShapeAltText(attrs)
    }

    private fun emitSpaceShape(params: List<Mixed?>): Boolean {
        val p = params.singleOrNull()
        if (p == null) return false
        emitGraphic(InlineGraphic.Space(graphicSize(p.num, p.isPx).second))
        return true
    }

    private fun emitRectShape(params: List<Mixed?>, color: Int, lineHeight: Int): Boolean {
        var emitted = false
        val p = params.singleOrNull()
        if (p != null && p.num > 0) {
            val (px, cells) = graphicSize(p.num, p.isPx)
            emitGraphic(
                InlineGraphic.Rect(
                    xOffsetPx = 0, yOffsetPx = 0, widthPx = px, heightPx = lineHeight,
                    colorArgb = color, widthCells = cells,
                ),
            )
            emitted = true
        } else if (params.size == RECT_PARAM_COUNT && params.all { it != null }) {
            // 4 参形态照 `Utils.MixedNum.ToPixelf`（spec: `Utils.cs:60-71`）+ `ConsoleShapePart.cs:61-68`：
            // 判定是**浮点**矩形，`X >= 0 && Width > 0 && Height > 0` 就成立。
            // 老实现走整数 `pixel()`，`1 * FontSize / 100` 被截成 0 ⇒ 1% 宽的分块全被判
            // 「不可渲染」⇒ 落到 AltText、把 `<shape ...>` 原文画到屏上（2026-10-23 真机
            // 「少女祈祷中」实拍：整屏裸标签）。
            val x = pixelF(params.component1()!!, lineHeight)
            val y = pixelF(params.component2()!!, lineHeight)
            val w = pixelF(params.component3()!!, lineHeight)
            val h = pixelF(params.component4()!!, lineHeight)
            if (x >= 0f && w > 0f && h > 0f) {
                appendRectBand(x, y, w, h, color)
                emitted = true
            }
        }
        return emitted
    }

    /**
     * 不可渲染 shape 的 AltText 回落：接回重建的标签文案（`ConsoleErrorShapePart` 的
     * `Text = AltText = 重建文案`，ConsoleShapePart.cs:71-74 + ConsoleErrorShapePart.cs:12-26）。
     * 重建口径与 core 侧 [com.kotera.port.core.fn.HtmlStrictParser] 一致：type 小写、
     * param 逐项原始 num（px 项补后缀）、`", "` 分隔（ConsoleShapePart.cs:20-31）；
     * `color` 设过就写、`bcolor` 只在 != 缺省 `Config.FocusColor`（0xFFFF00）时写
     * （ConsoleShapePart.cs:33-44）。
     */
    private fun emitShapeAltText(attrs: FastAttrs) {
        // 不可渲染 shape 也是 pos 组的首段内容：间隔段先落（[padForPos] 空组不插的守卫
        // 不适用 —— shape 标签本身就是内容，与原版「节点入 list 即建按钮」同判，HM :601-604）。
        padForPos()
        flushCurrentText()
        val sb = StringBuilder("<shape type='").append((attrs.get("type") ?: "").lowercase())
        sb.append("' param='")
        val params = (attrs.get("param") ?: "").split(',')
        params.forEachIndexed { i, raw ->
            val m = mixedNum(raw.trim())
            if (m == null) {
                sb.append(raw.trim())
            } else {
                sb.append(m.num)
                if (m.isPx) sb.append("px")
            }
            if (i < params.size - 1) sb.append(", ")
        }
        sb.append('\'')
        colorOf(attrs, "color")?.let { c -> sb.append(" color='").append(colorString(c)).append('\'') }
        colorOf(attrs, "bcolor")?.takeIf { c -> c != TextRun.DEFAULT_FOCUS_COLOR }?.let { c ->
            sb.append(" bcolor='").append(colorString(c)).append('\'')
        }
        sb.append('>')
        // 按钮内的不可渲染 shape 同样是按钮的一个节点（GFX-02 同源）：原版
        // `ConsoleErrorShapePart` 经 `tagAnalyze` 进 `list`，`</button>` 时随整体装进
        // `ConsoleButtonString`，`SetWidth` 按文本量宽（ConsoleErrorShapePart.cs:28-37）
        // ⇒ 命中区覆盖这段重建文案。因此 kind / 值 / 编号与按钮内文本同口径
        // （[flushCurrentText] 的写法）；按钮外照旧 TEXT/null/-1。
        out.add(
            TextRun(
                text = sb.toString(),
                fore = fore,
                back = back,
                styleMask = styleMask,
                fontName = fontName,
                kind = if (buttonValue != null) RunKind.BUTTON else RunKind.TEXT,
                buttonValue = buttonValue,
                buttonId = if (buttonValue != null) buttonId else -1,
                focusFore = focusFore,
                tooltip = tagTitle,
            ),
        )
    }

    /** `HtmlManager.GetColorToString`（HtmlManager.cs:856-862）：`#RRGGBB` 六位大写。 */
    private fun colorString(rgb: Int): String {
        val hex = (rgb and 0xFFFFFF).toString(16).uppercase()
        return "#" + "0".repeat(6 - hex.length) + hex
    }

    private fun pixel(m: Mixed, base: Int): Int =
        if (m.isPx) scriptPx(m.num) else base * m.num / 100

    /** `Utils.MixedNum.ToPixelf`（spec: `Utils.cs:60-71`）：`px` 折成设备像素，否则按字号百分比算**浮点**。 */
    private fun pixelF(m: Mixed, base: Int): Float =
        if (m.isPx) scriptPx(m.num).toFloat() else base.toFloat() * m.num / 100f

    /**
     * 脚本 `px` → 设备像素（[CellMetrics.scriptPixels] 的本类入口）。
     *
     * 与百分比支必须同尺：语料里 `height='180px'`（`ERB/魔改内容/QOL_IMAGE.ERB:826`）与
     * `height='1000%'`（`ERB/グラフィック表示ライブラリ/グラフィック表示.ERB:213` 算出的
     * `180*100/18`）在 PC 上是同一个 180 像素，剧本两边的空行预留也都按 `ceil(180/一行の高さ)`
     * 算；端口只换了百分比支的基准，px 支不换就会让前者画成 1/2.3、后者画成满尺，
     * 立绘下面挂出 6~7 行空白。折算是**先乘后除的整数除**，与 C# 同形。
     */
    private fun scriptPx(pixels: Int): Int = metrics.scriptPixels(pixels, scriptFontPixelSize)

    /**
     * 浮点像素 → 整型绘制尺寸，照 `ConsoleRectangleShapePart.cs:28-33`：
     * 截断，截成 0 但原值 ≥ 0.001 时抬到 1（否则细条整条不可见）。
     */
    private fun intPixel(v: Float): Int = v.toInt().let { if (it == 0 && v >= 0.001f) 1 else it }

    /**
     * 追加一段图形：先把手上攒的文本落成一条 run，再落图形段。
     * 图形段的文本负载是等量空格（占宽用，见类文档「占宽」）。
     *
     * ## 按钮区间内的图形段带源按钮身份（总账 GFX-02 供给侧，B5 L2）
     *
     * 原版 `<button>` 区间里切出的节点 —— 文本片与图片片 —— 进的是**同一条**节点列表：
     * 文本在 `HtmlManager.cs:559,573` `list.Add(new ConsoleStyledString(...))`，标签节点
     * （img 分支 `:1221` 产出 `ConsoleImagePart`）在 `:596-604` 追加进同一个 `list`；
     * `</button>` 置 `FlagButton`（`:1005-1011`）后，整张列表由 `cssToButton` 打包成
     * **一条** `ConsoleButtonString`（`:659-661`、`:836-854`：按钮值取自
     * `LastButtonTag.ButtonValueInt/ButtonValueStr`，`:1543-1545`，整条按钮共享一份）。
     * `ConsoleButtonString.cs:19` 的 `AConsoleDisplayNode[] strArray` 因此**同时**装着
     * 文本片与图片片；`CalcPointX`（`:292-303`）逐节点按 `Width` 推进像素游标 ——
     * 图片片 `Text` 为空串、字符跨度记 0（`ConsoleImagePart.cs:41`），`Width` 却是节点
     * 自带的像素宽（`ConsoleImagePart.cs:66-82`），在按钮里照样占一段命中区。
     *
     * 所以移植侧从按钮区间切出的图形段必须落 [TextRun.buttonValue] 与 [TextRun.buttonId]：
     * 编号只在开标签处递增（[buttonSeq]），同一源按钮拆出的文本段与图形段**共用同一编号**
     * —— 命中层（`ButtonLayer.attach`）按源按钮身份合并，不按「值相同」并；
     * 语料形态 `ERB/BODY_INFO/GET_BODY_SETS.ERB:115` 的部位按钮
     * （`<button value=…><img …></button>`）全靠这一份身份才有命中区。
     * 折 Long 口径沿用 [openTag] 落进 [buttonValue] 的结果（纯数字 → Long），本函数只透传，
     * 不破 `ButtonLayer.selectedString` 的 INT 闸（该闸只放行 Long）。
     * 按钮区间外（含无 `value` 属性的 `<button>` —— 原版 `IsButton = text7 != null`，
     * `HtmlManager.cs:1547`，非按钮区间不可点）保持 null/-1；kind 也**不**改成 BUTTON：
     * 接缝形态是 `TextRun(kind=IMAGE/SHAPE, graphic, buttonValue, buttonId)`，
     * 入表条件归命中层判。
     */
    private fun emitGraphic(graphic: InlineGraphic) {
        flushRectBands()
        flushCurrentText()
        emitGraphicRun(graphic)
    }

    /** 直接落一段图形（不碰条带缓冲，避免 [flushRectBands] 递归回 [emitGraphic]）。 */
    private fun emitGraphicRun(graphic: InlineGraphic) {
        // pos 组首段是图形（含条带缓冲 flush 出来的 4 参 rect）时，间隔段先落（见 [padForPos]）。
        padForPos()
        // 负 space：原版 ConsoleSpacePart 的 Width 为负，是真实回退（ConsoleSpacePart.cs:23-33），
        // XRAY 叠图靠它把后续 <img> 拉回立绘起点。文本负载为空串，只占布局游标。
        if (graphic is InlineGraphic.Space && graphic.widthCells < 0) {
            out.add(
                TextRun(
                    text = "",
                    fore = fore,
                    back = back,
                    styleMask = styleMask,
                    fontName = fontName,
                    kind = RunKind.SHAPE,
                    graphic = graphic,
                    focusFore = focusFore,
                    buttonValue = buttonValue,
                    buttonId = if (buttonValue != null) buttonId else -1,
                    tooltip = tagTitle,
                ),
            )
            return
        }
        if (graphic.widthCells <= 0) return
        graphicEmitted = true
        val bv = buttonValue
        out.add(
            TextRun(
                text = " ".repeat(graphic.widthCells),
                fore = fore,
                back = back,
                styleMask = styleMask,
                fontName = fontName,
                kind = if (graphic is InlineGraphic.Image) RunKind.IMAGE else RunKind.SHAPE,
                graphic = graphic,
                focusFore = focusFore,
                buttonValue = bv,
                buttonId = if (bv != null) buttonId else -1,
                tooltip = tagTitle,
            ),
        )
    }

    /**
     * 4 参 `<shape type='rect'>` 的像素级条带缓冲。
     *
     * 语料侧的渐变进度条把整条切成上百个 1 单位宽的小矩形（`UI_Components_&_Tables.ERB`
     * 的 `@HTML_RECT_BAR` 渐变分支；1 单位 = `FontSize / 100` 像素，spec:
     * `ConsoleShapePart.cs:61-68`）。原版按 `RectangleF` 逐块画、`SetWidth` 带**子像素进位**
     * （spec: `ConsoleRectangleShapePart.cs:50-59`），落地是连续的 1px 竖列；本层布局的宽度
     * 单位却是**半角格**，每块各占一格会把 40px 的条拉成 100 格（≈2000px）——比裸标签好不了
     * 多少。所以这里把连续同高同纵偏移的块攒成一条带，收尾时按「总宽 ÷ 半角格宽」折成整格
     * 数、逐格取区间中点颜色（保住渐变），宽度与后续文字的落位都与原版同量级。
     *
     * 单块（纯色条、`PRINT_RECT` 那种大块）不参与合并，口径与改前逐像素一致。
     */
    private fun appendRectBand(x: Float, y: Float, w: Float, h: Float, colorArgb: Int) {
        // 条带**开始**前先把前面的文本落成段：`flushRectBands` 走 `emitGraphicRun`
        // （不碰 text 缓冲），若文本还攒在手里，矩形会抢在文本之前出段，把
        // `HTML_PRINT " " + HTML_RECT_BAR(...)` 这类「文本 + 条」混排的段序颠倒
        // （语料 `UI_Components_&_Tables.ERB:1303` 等 5 处直印条）。core 的折行预算
        // 按原序累加，段序也必须按原序。放在这里覆盖 x==0 与 x!=0 两条入口。
        if (rectBands.isEmpty() && text.isNotEmpty()) flushCurrentText()
        if (x != 0f) {
            flushRectBands()
            rectBands.add(RectBand(x, y, w, h, colorArgb))
            return
        }
        if (rectBands.isNotEmpty()) {
            val last = rectBands[rectBands.size - 1]
            if (last.x != 0f || last.y != y || last.h != h || rectBands.size >= MAX_RECT_BANDS) flushRectBands()
        }
        rectBands.add(RectBand(x, y, w, h, colorArgb))
    }

    /** 落掉攒着的条带：单块/带横向偏移的逐块落，纯连续条带按格合并（见 [appendRectBand]）。 */
    private fun flushRectBands() {
        if (rectBands.isEmpty()) return
        val first = rectBands[0]
        val mergeable = rectBands.size > 1 && first.x == 0f
        if (!mergeable) {
            for (b in rectBands) {
                emitGraphicRun(
                    InlineGraphic.Rect(
                        xOffsetPx = b.x.toInt(), yOffsetPx = b.y.toInt(),
                        widthPx = maxOf(1, b.w.toInt()), heightPx = intPixel(b.h),
                        colorArgb = b.colorArgb,
                        widthCells = InlineGraphic.cellsFor(maxOf(1, b.w.toInt()), metrics.cellPixelWidth),
                    ),
                )
            }
            rectBands.clear()
            return
        }
        var total = 0f
        for (b in rectBands) total += b.w
        val cellPx = metrics.cellPixelWidth
        val cells = if (cellPx <= 0f) 1 else maxOf(1, kotlin.math.ceil(total / cellPx).toInt())
        // 渐变停点：按位置降采样（最多 16 个 —— 够平滑，又不至于每帧重建大数组）。
        val stops = minOf(cells, GRADIENT_STOPS).coerceAtLeast(2)
        val gradient = IntArray(stops) { i -> colorAt(total * (i + 0.5f) / stops) }
        emitGraphicRun(
            InlineGraphic.Rect(
                xOffsetPx = 0, yOffsetPx = first.y.toInt(),
                widthPx = maxOf(1, total.toInt()), heightPx = intPixel(first.h),
                colorArgb = gradient.first(),
                widthCells = cells,
                gradientArgb = gradient,
            ),
        )
        rectBands.clear()
    }

    /** 条带里覆盖 [centerPx] 那一块的颜色（区间中点采样，渐变按格降采样）。 */
    private fun colorAt(centerPx: Float): Int {
        var acc = 0f
        for (b in rectBands) {
            acc += b.w
            if (centerPx <= acc) return b.colorArgb
        }
        return rectBands[rectBands.size - 1].colorArgb
    }

    // ------------------------------------------------------------------
    // pos 绝对定位（POS-WIRE P1）
    // ------------------------------------------------------------------

    /**
     * `pos='N'` 的取值：原版 `int.TryParse`（HM :1529-1531），解析不出整串报 CodeEE；
     * 本宽容层不抛，解析不出（空串 / 带 `px` 后缀 / 非数字）就**不锁**、标签其余照旧
     * （屏上少一次定位好过整行消失；严格路 HtmlStrictParser 已按原版口径拦住畸形值）。
     */
    private fun parsePos(attrs: FastAttrs): Int? {
        return if (!attrs.isFast()) {
            attrs.get("pos")?.trim()?.toIntOrNull()
        } else {
            val packed = attrs.trimmedBounds("pos")
            if (packed < 0L) {
                null
            } else {
                parseIntRange(attrs.source, (packed ushr PACK_SHIFT).toInt(), packed.toInt())
            }
        }
    }

    /**
     * 读色彩属性的零分配快路：只对常见 `#RRGGBB` 六位十六进制直接按区间折值；其余
     * （`#0x…`、命名色、十进制、首尾空白）仍切出原值交 [colorOf] 的单参重载，逐值同口径。
     */
    private fun colorOf(attrs: FastAttrs, key: String): Int? {
        val value = fastColor(attrs, key)
        return if (value == NO_COLOR) null else value
    }

    /**
     * [colorOf] 的 primitive 返回版：`NO_COLOR` 代 null，避开每次 `Int?` 返回的整数装箱。
     * 热路径（`<font color>` / `<font bcolor>`）只走这一支；其余属性形态仍落原 [colorOf] 单参。
     */
    private fun fastColor(attrs: FastAttrs, key: String): Int {
        return if (!attrs.isFast()) {
            colorOf(attrs.get(key)) ?: NO_COLOR
        } else {
            val packed = attrs.trimmedBounds(key)
            if (packed < 0L) NO_COLOR else fastColorRange(attrs.source, packed)
        }
    }

    private fun fastColorRange(text: String, packed: Long): Int {
        val from = (packed ushr PACK_SHIFT).toInt()
        val to = packed.toInt()
        if (from < to && to - from == HEX_COLOR_TEXT_LENGTH && text[from] == '#') {
            val parsed = parseHexColorRange(text, from + 1, to)
            if (parsed != NO_COLOR) return parsed
        }
        return colorOf(text.substring(from, to)) ?: NO_COLOR
    }

    private fun parseHexColorRange(text: String, from: Int, to: Int): Int {
        var value = 0
        var i = from
        var valid = true
        while (valid && i < to) {
            val digit = hexDigit(text[i])
            if (digit < 0) {
                valid = false
            } else {
                value = (value shl HEX_NIBBLE_SHIFT) or digit
                i++
            }
        }
        return if (valid) value else NO_COLOR
    }

    /** 当前文本缓冲的 String 形态；单字符走固定小缓存（见 [charKeys]），其余照常复制。 */
    private fun textString(): String {
        if (text.length != 1) return text.toString()
        val ch = text[0]
        var found: String? = null
        var i = 0
        while (found == null && i < charKeys.size) {
            val cached = charValues[i]
            if (cached != null && charKeys[i] == ch) found = cached
            i++
        }
        val result = found ?: text.toString().also { created ->
            charKeys[charCursor] = ch
            charValues[charCursor] = created
            charCursor = (charCursor + 1) and (charKeys.size - 1)
        }
        return result
    }

    /**
     * pos 组首段前的**带号间隔段**（LockPointX 的网格落点）。
     *
     * 目标列 = `graphicSize(N, isPx = false).second` —— 与 img/shape 尺寸同一把
     * 「字号百分比 → 半角格」的尺（`LockPointX` 的 `rel_px * Config.FontSize / 100`，
     * ConsoleButtonString.cs:159，本层用脚本字号折算，见 [graphicSize] 的双轨 KDoc）。
     * gap = 目标列 −（行级种子 + 本段已落内容的游标），**不夹取**：
     *
     * - gap > 0：插一条正宽 [InlineGraphic.Space]（文本负载铺等量空格，与 [emitGraphicRun]
     *   的图形段同约定），后续内容从目标列起 —— `setWidthToButtonList` 的接力式
     *   `pointx = PointX + Width`（PrintStringBuffer.cs:404-405）在网格上的同构。
     * - gap < 0：插一条**负宽** Space（XRAY 同款列游标回退，`DisplayList.prepare` 对负 space
     *   只退游标不产命令）—— 原版锁定点可以落在当前游标之前（语料 `カラム機能.ERB:169`
     *   一行内 pos=2050/2050/0 非单调，后组画在前组之上），网格靠负 space 两向都表达。
     * - gap = 0：不插段。
     *
     * 间隔段不带按钮身份 / tooltip / 底色：原版的 gap 不是节点，只是按钮的 `PointX`
     * （命中区从 PointX 起、不含 gap；背景也不随 gap 铺）。
     *
     * 调用时机由四个发射入口保证：组首段（文本 [flushCurrentText] / 图形 [emitGraphicRun] /
     * 不可渲染 shape 文案 [emitShapeAltText] / 行尾 [flush]）落段之前。空组不插
     * （原版空 `list` 不建按钮、锁根本不落地，HM :659/:675 的 `list.Count > 0` 守卫）。
     */
    private fun padForPos() {
        if (!posPending) return
        posPending = false
        val rel = tagPos ?: return
        val gap = posTargetCells(rel) - (cursorSeed + cursorCellsOf(out, runStartIndex))
        if (gap == 0) return
        out.add(
            TextRun(
                text = if (gap > 0) " ".repeat(gap) else "",
                fore = fore,
                back = null,
                styleMask = 0,
                fontName = fontName,
                kind = RunKind.SHAPE,
                graphic = InlineGraphic.Space(gap),
            ),
        )
    }

    /** 锁定值 → 目标列（格）。正 `N` 向右、负 `N` 落到行左缘之外（原版由 GDI 裁，移植由左界裁）。 */
    private fun posTargetCells(rel: Int): Int = graphicSize(rel, false).second

    private fun flushCurrentText() {
        // pos 组的间隔段必须落在组首段（含条带缓冲里的 4 参 rect —— 它是本组自己的
        // 首段内容，见 [posPending] 的空缓冲不变式）之前；空组不插。
        if (text.isNotEmpty() || rectBands.isNotEmpty()) padForPos()
        flushRectBands()
        if (text.isEmpty()) return
        val bv = buttonValue
        out.add(
            TextRun(
                text = textString(),
                fore = fore,
                back = back,
                styleMask = styleMask,
                fontName = fontName,
                kind = if (bv != null) RunKind.BUTTON else RunKind.TEXT,
                buttonValue = bv,
                buttonId = if (bv != null) buttonId else -1,
                focusFore = focusFore,
                tooltip = tagTitle,
            ),
        )
        text.setLength(0)
    }

    /**
     * 收尾：余下的文本落段。
     *
     * kind 的取法只有一条规则：**本行切出过图形段**（[graphicEmitted]）时，余下的文字与
     * 段首那条一样是普通样式文字（[RunKind.TEXT]）—— 一行的文字段不许一会儿 TEXT 一会儿
     * HTML，绘制侧按 kind 选绘制路径（spec: `ConsoleDisplayLine.cs:118-125` 逐节点画时
     * 文本节点走的都是 `ConsoleStyledString.DrawToString` 那一条，与节点在行内第几个无关）。
     * 一行**没**切出任何图形段时才保留外层 kind：`ERROR` / `PLAIN` 形态的 HTML 段不该被
     * 降级成 TEXT；全标签行还要靠这条保留下来的 kind 走 [flatten] 末尾的空段分支。
     */
    private fun flush(source: TextRun) {
        // 行尾：pos 组的间隔段先落（守卫同 [flushCurrentText]，空组不插），再把攒着的
        // 矩形条带落成图形段（它们在本行文字之前），最后落余下的文字
        if (text.isNotEmpty() || rectBands.isNotEmpty()) padForPos()
        flushRectBands()
        if (text.isEmpty()) return
        // 按钮内的文字：kind 一律 BUTTON（与图形段规则互斥 —— 按钮文本不参与「本行切出
        // 过图形段就降级 TEXT」那条，否则按钮会丢命中区）。
        val bv = buttonValue
        val kind = when {
            bv != null -> RunKind.BUTTON
            graphicEmitted -> RunKind.TEXT
            else -> source.kind
        }
        out.add(
            TextRun(
                text = textString(),
                fore = fore,
                back = back,
                styleMask = styleMask,
                fontName = fontName,
                kind = kind,
                buttonValue = bv,
                buttonId = if (bv != null) buttonId else -1,
                focusFore = focusFore,
                tooltip = tagTitle,
            ),
        )
        text.setLength(0)
    }

    /**
     * 单标签属性区的可复用解析表（OOM-OFFLINE B1）。
     *
     * 裸 ASCII 标签直接在 [source] 上记 `[nameStart, nameEnd) / [valueStart, valueEnd)`，
     * 不切 name/value 串、不每标签 `HashMap`；查找按已知键（全小写）逆序比较 ASCII 大小写
     * （与 `lowercase()` 对 ASCII 的结果相等，重复键后写覆盖先写）。只有调用方真要字符串
     * 值时才 `substring`，并在本标签内缓存同一槽位。含任意非 ASCII 字符的属性区退回
     * [parseAttrs] 原实现，保留 Unicode 小写、空白与异常形态的 Kotlin 逐字节语义。
     *
     * 属性表只活在一次 `tag()` 调度内，且只在单消费线程的展平器实例上复用。
     */
    private inner class FastAttrs {
        var source: String = ""
            private set

        private var count = 0
        private var nameStarts = IntArray(FAST_ATTR_SLOTS)
        private var nameEnds = IntArray(FAST_ATTR_SLOTS)
        private var valueStarts = IntArray(FAST_ATTR_SLOTS)
        private var valueEnds = IntArray(FAST_ATTR_SLOTS)
        private var cachedValues = arrayOfNulls<String>(FAST_ATTR_SLOTS)
        private var fallback: Map<String, String>? = null

        fun isFast(): Boolean = fallback == null

        fun parse(src: String, from: Int, to: Int) {
            source = src
            count = 0
            fallback = null
            if (!attrIsAsciiRange(src, from, to)) {
                fallback = parseAttrs(src.substring(from, to))
                return
            }
            parseAscii(src, from, to)
        }

        private fun parseAscii(src: String, from: Int, to: Int) {
            var i = from
            while (i < to) {
                i = attrSkipSpace(src, i, to)
                val ns = i
                i = attrScanName(src, i, to)
                if (i == ns) {
                    i++
                } else {
                    val ne = i
                    i = attrSkipWhitespace(src, i, to)
                    if (i >= to || src[i] != '=') {
                        add(ns, ne, to, to)
                    } else {
                        i = attrSkipWhitespace(src, i + 1, to)
                        i = parseAttrValue(src, i, to, ns, ne)
                    }
                }
            }
        }

        private fun parseAttrValue(src: String, start: Int, to: Int, ns: Int, ne: Int): Int {
            if (start >= to) {
                add(ns, ne, to, to)
                return to
            }
            val quote = src[start]
            return if (quote == '\'' || quote == '"') {
                val vs = start + 1
                var i = vs
                while (i < to && src[i] != quote) i++
                add(ns, ne, vs, i)
                if (i < to) i + 1 else i
            } else {
                var i = start
                while (i < to && !src[i].isWhitespace()) i++
                add(ns, ne, start, i)
                i
            }
        }

        fun get(key: String): String? {
            val mapped = fallback
            val index = if (mapped == null) find(key) else -1
            var result = mapped?.get(key) ?: if (index >= 0) cachedValues[index] else null
            if (result == null && index >= 0) {
                val start = valueStarts[index]
                val end = valueEnds[index]
                result = if (start == end) "" else source.substring(start, end)
                cachedValues[index] = result
            }
            return result
        }

        /** 值区间去掉首尾 [Char.isWhitespace] 后的 `[from, to)`，打包为 `from shl 32 or to`；缺键为 -1。 */
        fun trimmedBounds(key: String): Long {
            val index = find(key)
            if (index < 0) return -1L
            var from = valueStarts[index]
            var to = valueEnds[index]
            while (from < to && source[from].isWhitespace()) from++
            while (to > from && source[to - 1].isWhitespace()) to--
            return (from.toLong() shl PACK_SHIFT) or (to.toLong() and PACK_LOW_MASK)
        }

        private fun find(key: String): Int {
            var i = count - 1
            while (i >= 0 && !matchesAt(i, key)) i--
            return i
        }

        private fun matchesAt(index: Int, key: String): Boolean {
            val start = nameStarts[index]
            if (nameEnds[index] - start != key.length) return false
            var j = 0
            var same = true
            while (same && j < key.length) {
                same = asciiLowerChar(source[start + j]) == key[j]
                j++
            }
            return same
        }

        private fun add(ns: Int, ne: Int, vs: Int, ve: Int) {
            if (count == nameStarts.size) {
                val capacity = count * 2
                nameStarts = nameStarts.copyOf(capacity)
                nameEnds = nameEnds.copyOf(capacity)
                valueStarts = valueStarts.copyOf(capacity)
                valueEnds = valueEnds.copyOf(capacity)
                cachedValues = cachedValues.copyOf(capacity)
            }
            nameStarts[count] = ns
            nameEnds[count] = ne
            valueStarts[count] = vs
            valueEnds[count] = ve
            cachedValues[count] = null
            count++
        }
    }

    private companion object {
        const val DEFAULT_FORE = 0xC0C0C0

        const val DEFAULT_FONT = "ＭＳ ゴシック"

        /** 一条条带最多攒多少块（语料侧自带 100 上限，这里是脏输入的防线）。 */
        const val MAX_RECT_BANDS = 4096

        /** 合并后的条带最多给多少个渐变停点（像素级平滑与数组开销之间的折中）。 */
        const val GRADIENT_STOPS = 16
    }
}

/** 4 参 `<shape type='rect'>` 的一块（像素域的 x/y/宽/高 + 颜色，见 [HtmlRunFlatten.appendRectBand]）。 */
private class RectBand(val x: Float, val y: Float, val w: Float, val h: Float, val colorArgb: Int)

/** `Utils.MixedNum`（spec: `Utils.cs:342-362`）：整数 + 是否带 `px` 后缀。 */
private class Mixed(val num: Int, val isPx: Boolean)

/** 认 `12` / `12px` / `12 Px`；带符号；解析不出返回 null（原版这里是 CodeEE）。 */
private fun mixedNum(raw: String?): Mixed? {
    if (raw.isNullOrBlank()) return null
    var s = raw.trim()
    var px = false
    if (s.endsWith("px", ignoreCase = true)) {
        px = true
        s = s.substring(0, s.length - 2).trim()
    }
    val n = s.toIntOrNull() ?: return null
    return Mixed(n, px)
}

/**
 * `<font color>` / `<shape color>` 的取值解析，三条分支逐条对齐
 * `HtmlManager.stringToColorInt32`（spec: `HtmlManager.cs:1680-1725`）：
 *
 * - `#` 开头：去掉 `#` 后按十六进制解析。原版走 `Convert.ToInt32(text, 16)`，.NET 的
 *   `ParseNumbers.StringToInt` **接受 `0x` / `0X` 前缀**，所以 `color='#0x90EE90'`
 *   是浅绿（本作 `qol_update.ERB:145` 的过滤提示、`:142` 的页码都用这个写法）。
 * - 不带 `#`：先查命名色 `Color.FromName`（`:1705`）。唯一权威是 core 的
 *   [ColorNames]（140 名，逐项对齐 .NET KnownColor，见其 KDoc），`lime` / `orange`
 *   这类树行配色就靠这一支。
 * - 都认不出：原版再试十六进制、命中即报 `InvalidColorName2`（`:1712-1721`）。
 *   宽容层不抛，返回 null 让调用侧保持外层色 —— 屏上少一块颜色好过整行消失。
 *   `transparent` 原版必报 CodeEE（`:1708-1711`），这里同样按「不认」处理。
 *
 * 十进制支是宽容层自造（原版必报 CodeEE，`HtmlManager.cs:1701-1721`），语料 0 处。
 */
private fun colorOf(raw: String?): Int? {
    if (raw.isNullOrBlank()) return null
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    if (trimmed.startsWith("#")) {
        // 原版这条只走十六进制，命名色在这里不生效。
        return hexColor(stripHexPrefix(trimmed.substring(1)))
    }
    ColorNames.rgb(trimmed)?.let { return it }
    if (ColorNames.isTransparent(trimmed)) return null
    val body = stripHexPrefix(trimmed)
    if (body.isEmpty()) return null
    if (body.all { it.isDigit() } && body.length <= 7) {
        return body.toLongOrNull()?.let { if (it in 0L..0xFFFFFFL) it.toInt() else null }
    }
    return hexColor(body)
}

/** `0xRRGGBB` 里的 `0x` / `0X` 前缀（`Convert.ToInt32(str, 16)` 接受它，见 [colorOf]）。 */
private fun stripHexPrefix(s: String): String =
    if (s.length > 2 && s[0] == '0' && (s[1] == 'x' || s[1] == 'X')) s.substring(2) else s

private fun hexColor(body: String): Int? =
    body.toLongOrNull(16)?.let { if (it in 0L..0xFFFFFFL) it.toInt() else null }

/** 色彩缺失哨兵：合法 ARGB/RGB 值不会落到 `Int.MIN_VALUE`。 */
private const val NO_COLOR: Int = Int.MIN_VALUE

/** 标签名的零分配精确比较（与旧 `when (name)` 同为大小写敏感、整名相等）。 */
private fun tagNameEquals(src: String, from: Int, to: Int, name: String): Boolean {
    if (to - from != name.length) return false
    var i = 0
    var same = true
    while (same && i < name.length) {
        same = src[from + i] == name[i]
        i++
    }
    return same
}

private fun attrIsAsciiRange(src: String, from: Int, to: Int): Boolean {
    var k = from
    while (k < to && src[k].code <= ASCII_LIMIT) k++
    return k == to
}

private fun attrSkipSpace(src: String, start: Int, to: Int): Int {
    var i = start
    while (i < to && (src[i].isWhitespace() || src[i] == '/')) i++
    return i
}

private fun attrSkipWhitespace(src: String, start: Int, to: Int): Int {
    var i = start
    while (i < to && src[i].isWhitespace()) i++
    return i
}

private fun attrScanName(src: String, start: Int, to: Int): Int {
    var i = start
    while (i < to && src[i] != '=' && !src[i].isWhitespace()) i++
    return i
}

private fun asciiLowerChar(ch: Char): Char =
    if (ch in 'A'..'Z') (ch.code + ASCII_LOWER_DELTA).toChar() else ch

/** ASCII 十六进制位值；非 `[0-9A-Fa-f]` 返回 -1。 */
private fun hexDigit(ch: Char): Int = when (ch) {
    in '0'..'9' -> ch - ASCII_ZERO
    in 'a'..'f' -> ch - ASCII_LOWER_A + HEX_DIGIT_BASE
    in 'A'..'F' -> ch - ASCII_UPPER_A + HEX_DIGIT_BASE
    else -> -1
}

/**
 * 与 `String.toIntOrNull()` 对 ASCII 区间的结论逐值相同：可选正负号 + 十进制数字，
 * 溢出返回 null；用于 `parsePos` 不切出临时属性串。
 */
internal fun parseIntRange(src: String, from: Int, to: Int): Int? {
    if (from >= to) return null
    var i = from
    var negative = false
    val first = src[i]
    if (first == '-' || first == '+') {
        negative = first == '-'
        i++
    }
    var result: Int? = null
    if (i < to) {
        val limit = if (negative) INT_MIN_ABS else INT_MAX_LONG
        var acc = 0L
        var valid = true
        while (valid && i < to) {
            val digit = src[i] - ASCII_ZERO
            if (digit !in 0..DECIMAL_DIGIT_LIMIT) {
                valid = false
            } else if (acc > (limit - digit) / DECIMAL_BASE) {
                valid = false
            } else {
                acc = acc * DECIMAL_BASE + digit
                i++
            }
        }
        if (valid) result = (if (negative) -acc else acc).toInt()
    }
    return result
}
