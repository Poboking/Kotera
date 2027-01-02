package com.kotera.port.core.host

import com.kotera.port.core.diag.LockWatch
import com.kotera.port.core.err.CodeEE
import com.kotera.port.core.fn.ColorNames
import com.kotera.port.core.fn.netParseInt64Hex
import com.kotera.port.core.fn.stripHtmlColorHexPrefix
import kotlin.concurrent.Volatile
import com.kotera.port.core.host.PortChars

/**
 * 生产用行缓冲控制台（M4 渲染层的数据源）。
 *
 * 复刻 `EmueraConsole` + `PrintStringBuffer` 的文字流语义：
 * - 打印缓冲（未 flush 的待决内容）与显示行列表分离；
 * - flush 时才按宽度折行、生成 [DisplayLine]，并维护 LINECOUNT；
 * - PRINTN 的 `lineEnd=false` 使末显示行可被下一次 flush 合并（日志不断行）。
 *
 * 折行宽度模型：原版按像素测量（`StringMeasure.GetDisplayLength`，ConsoleStyledString.cs:75-81、
 * PrintStringBuffer.cs:205-224），本类按**等宽字符网格**近似：半角 1、全角 2。
 *
 * 因此 [clientWidth] 的单位是「半角格」，不是像素；而且它对应的是**可绘制宽度**
 * `Config.DrawableWidth`，不是窗口客户区 `ClientWidth`：
 * - 折行判据原版用 `Config.DrawableWidth`（PrintStringBuffer.cs:205、:217），
 *   同一项也用于 DRAWLINE 填充（EmueraConsole.cs:3426）与对齐偏移（ConsoleDisplayLine.cs:80、:83）；
 * - `DrawableWidth = WindowX - max(2, FontSize/6)`（Config.cs:461-466），
 *   PC 基准 `WINDOW WIDTH:1800` / `FONT SIZE:18`（语料 emuera.config:12、:22）⇒ 1797px，
 *   半角步进 9px（由 `pc-golden-root.txt:253` 的 199 个 `=` 唯一确定）⇒ **199 格**；
 * - `ClientWidth` 是 `window.MainPicBox.Width`（EmueraConsole.cs:232，基准 1800px），
 *   只用于鼠标坐标换算（:1307 减 ClientHeight 等），**不参与折行**。
 *
 * 所以构造缺省的 1800 只是「与基准 CLIENTWIDTH 同值」的占位，不是正确的格数：
 * 生产装配（GameSession / GoldenPipeline）必须传入「DrawableWidth ÷ 实测半角步进」
 * 的换算结果（PC 基准 = 199，见 `GoldenPipeline.PC_DRAWABLE_WIDTH`），
 * 否则 1800 会被当成 1800 格。真机的像素→格换算走 `:render` 侧的字体度量
 * （`CellMetrics` / `GlyphCache` 量出的半角步进）；本类的**逐字格宽**仍是
 * [CellWidth] 的 CP932 格模型 —— 比例字体下逐字格数与像素宽的残差照旧在册
 * （FONT-MEASURE A3 收口后的分工见本类 KDoc 末尾「宽度换算只有一个实现」条）。
 *
 * **宽度换算只有一个实现**：[CellWidth]（折行、PRINTC 补齐、DRAWLINE 填充、按钮列区间、
 * 段起始列全部走它）。真机的像素→半角格换算以 `:render` 的 `GlyphCache.measureCells`
 * 为准（`render/.../glyph` 包），本类拿到的 [clientWidth] 就是换算后的格数；
 * 字符表只在无字体度量的 headless 路径下作为确定性兜底。
 * 与**脚本像素量宽面**的分工（FONT-MEASURE A3 收口，2026-11-06）：HTML_STRINGLEN 一族
 * 与 GETLINESTR 的逐段像素读数已接宿主真度量（`BuiltinHost.measureTextRun` →
 * `AndroidTextMeasure.measurePixels`，三段回落链见 HtmlMethods.measureText），
 * 等宽近似只是纯 JVM 无宿主时的回落；本类的格模型**不在**那条串级里 ——
 * 原版是逐字符像素测量（含比例字体/字距），格模型下的逐字残差（GDI+ vs
 * FreeType/Paint 微差、比例字体步进）仍是登记在册的平台差异，真机 A/B 对拍归组长。
 *
 * 线程模型：写侧单 VM 线程（ADR-003）；读侧 UI 线程每帧经 render 的 ConsoleFeed 并发调
 * [lines] 等快照方法。因此 [displayLines] 的**每一个**原地增删点与**每一个**快照读取点
 * 都用 `synchronized(displayLines)` 保护（锁粒度 = 单次列表操作或一整段「检查+修改」
 * 复合逻辑；VM 热路径上是无竞争锁，开销可接受）——不加锁时 UI 线程的 `toList` 迭代器
 * 会做 modCount 校验，撞上写侧并发修改直接崩 UI 线程（A2：ConcurrentModificationException）。
 * 锁内只做纯列表/排版操作，不允许调用任何外部回调。
 * **唯一例外**（FONT-MEASURE 文本宽收口，2026-11-06）：[layoutRows] 量文本像素时会经
 * [textPxOf] 问一次宿主 —— 而 [layoutRows] 在 [resize] 与 [appendGroup] 的「入列前改宽重排」
 * 两条路径上都在 `displayLines` 锁内跑，故该回调**确实会在锁内被调用**。纪律：它必须是
 * **只读、非重入、无阻塞**的纯查询（生产实现 = `AndroidTextMeasure.measurePixels`，一次
 * Paint 量宽），不得回调 sink、不得反向拿别的锁、不得阻塞等待 UI 线程；未接线（null）时
 * 它根本不进锁。除它之外，锁内仍不许有第二个外部回调。
 *
 * [islands]（HTML 浮岛：写侧 [addHtmlIsland]/[clearHtmlIslands]、读侧 [htmlIslands]）归入**同一把**
 * `displayLines` 监视器，而不是第三把锁：它是同一个「VM 单线程写、UI 侧多读」的共享行列表，
 * 缺陷形状与 displayLines 完全同类（原版无锁只是因为 PC 侧 VM 与绘制同线程消息泵，见
 * EmueraConsole.cs:166/:1880/:2869/:2874 —— 本类拆了线程就必须补锁）；而浮岛的三个读写点与显示行的
 * 临界区互不嵌套（谁都不在对方持锁时调用），单监视器因此没有锁序环，也不引入重入。
 * 浮岛变化**不**自增 [revision]：[revision] 的口径只有 [lines] 的可见变化，渲染层目前也不消费浮岛。
 *
 * ## 自动按钮（`[123]`）
 *
 * 普通文本里的 `[123]` 在原版 flush 时被 `ButtonStringCreator.SplitButton`
 * （PrintStringBuffer.cs:280-292 的 `fromCssToButton` → `:326-345` 的 `createButtons`）
 * 切成可选段，命中即喂数字 123。这条在本类落地：[splitAutoButtons] 在折行前把**一组连续的
 * cssList 节点**（纯文本段 + HTML 段）整串交给 [ButtonStringCreator]，可选片落成
 * `Kind.BUTTON` 段 + [DisplayLine.buttons] 区间。
 * 因此 [DisplayLine.buttons] 里会有**没有显式 PRINTBUTTON** 的区间 —— 这是原版行为
 * （`ConsoleDisplayLine.Buttons` 同样混着两类），不是重复记账。
 * PRINTPLAIN 不参与（`createPlainButton`，PrintStringBuffer.cs:125-134、:318-324）；
 * PRINTSINGLE / REUSELASTLINE 参与（`FlushSingleLine` 也先 `fromCssToButton`，`:170-177`）。
 *
 * **切分单位是「cssList 节点组」而不是「单条样式段」**：`fromCssToButton` 把待 flush 的
 * 全部节点交给 `createButtons`，后者**先把所有节点的 `Text` 拼成一整串**再交给
 * `ButtonStringCreator.SplitButton`（PrintStringBuffer.cs:280-292、:326-345），最后按字符区间
 * 把节点切回去（:347-377）——所以一个按钮可以横跨多个样式段（`ConsoleButtonString.StrArray`
 * 是节点数组，ConsoleButtonString.cs:19、:296-303）。本类同样跨段拼串（见 [splitAutoButtons]）。
 *
 * **非文本节点不可拆**：`createButtons` 在切点落在不可拆节点（`CanDivide == false`，
 * 如 `ConsoleImagePart` / `ConsoleDivPart`）内部时，把这**整个节点**塞进当前按钮再断
 * （PrintStringBuffer.cs:358-374）。本仓没有立绘/形状节点，唯一的非文本待决段是 HTML 段，
 * 按同一口径处理（边界落在它内部就吞到段末，见 [splitCrossNode]）。
 * TODO(verify)：原版 `HTML_PRINT` 的 `option=true` 走 `Html2ButtonList` →
 * `AppendButton(ConsoleButtonString)`（EmueraConsole.cs:3203-3216；PrintStringBuffer.cs:136-140
 * 每次都先 `fromCssToButton`），HTML 内容**不进** `m_stringList`，所以原版里 `[n]` 不会跨
 * HTML 段落成按钮；本类把 HTML 段当 m_stringList 节点是为了让「拼同一 cssList 再切」这条
 * 只有一份实现。为不改动既有语料行为，跨节点拼串**只在方括号真的跨节点时**生效
 * （纯文本子组各自已经能切出按钮时仍按子组切，见 [splitGroup]）。语料里没有跨 HTML 的
 * `[...]` 实例，卡点：无对拍读数，单测用合成段钉规则（`LineBufferConsoleSinkTest`）。
 *
 * @param clientWidth 显示宽度（半角格数）。<= 0 表示不折行。
 * @param printCWidth PRINTC 的补齐宽度。原版 = `Config.PrintCLength`，默认 25
 *   （ConfigData.cs:64）。注意单位是 **Shift-JIS 字节数**（EmueraConsole.cs:3257-3261），
 *   本类用「半角 1 / 全角 2」近似该字节数。
 * @param maxLines 显示行上限（原版 Config.MaxLog 默认 5000，ConfigData.cs:62；
 *   超出时丢最旧行，EmueraConsole.cs:2980-2990）。<= 0 表示不限制。
 * @param defaultFontName 宿主环境的 `Config.FontName`（SETFONT 传空串时恢复的就是它，
 *   RESETFONT 语义同）。ConfigData.cs:65 的**出厂缺省**是「ＭＳ ゴシック」，但真机上这一项
 *   由 emuera.config 决定，不是常量 —— PC 基准环境取游戏 emuera.config:21
 *   「FONT NAME:黑体」（基准取证 pc-golden-root.txt:280 `FONT_DEFAULT=黑体`）。
 *   因此它必须是注入项而非写死的默认值。
 * @param buttonWrap `Config.ButtonWrap`（「BUTTON WRAPPING」，ConfigData.cs:83 出厂 false）。
 *   见 [DEFAULT_BUTTON_WRAP]：true 时**可选按钮**跨折行边界不拆分、整颗移到下一行
 *   （PrintStringBuffer.cs:217-241 的条件在 :222，`Config.ButtonWrap` 为真且当前行非空时进入
 *   「不拆分」分支；放不下一整行时才在下一行按字符拆）。非按钮文本两种取值都按字符折行。
 *   **必须是注入项**：语料 `emuera.config:38` 实测 `BUTTON WRAPPING:YES` ⇒ 真机口径是 **true**，
 *   与本参数的出厂缺省相反，取缺省会把可选按钮在折行边界拆开（PC 不拆）。
 *   **接线现状**（W8 刀四复核更正，2026-11）：生产构造点 `proc/GameSession` 已从
 *   `rooted.configOverrides` 的 `BUTTON WRAPPING` 键取现值喂入（M4-N 组长接线，
 *   `GameSession.kt` init 段）；e2e 的 `GoldenPipeline.newConsoleBuffer` 仍走工厂缺省
 *   （PC 基准环境该项为 YES，翻正它需重验 e2e 十五节读数，属组长排期项）。
 *   折行口径本身已由 `core/host/HostChainAuditTest` 三条用例钉住（含「按钮比整行宽时仍拆」）。
 */
class LineBufferConsoleSink(
    clientWidth: Int = 1800,
    val printCWidth: Int = DEFAULT_PRINT_C_WIDTH,
    val maxLines: Int = DEFAULT_MAX_LINES,
    override val defaultFontName: String = DEFAULT_FONT_NAME,
    val buttonWrap: Boolean = DEFAULT_BUTTON_WRAP,
    /**
     * 「一屏一帧」（CONSOLE-FRAMEGATE）开关。
     *
     * true（缺省）= 既有行为：让出边界内冻结发布，`AWAIT` / 进入输入等待 / `REDRAW 1` 时
     * 一次性上屏；false = **永不冻结**，任何可见变更立即 bump [revision]。2026-10-23 真机
     * 「画面卡在上一帧」的逃生阀 —— 设置页可切换，宿主经 `GameHost(frameGateEnabled = …)`
     * 喂进来。
     */
    val frameGateEnabled: Boolean = true,
    /**
     * DRAWLINE 分隔线字符：`DRAWLINE文字` 条目的生效值（spec: `ConfigData.cs:163` 出厂 `"-"`）。
     * 装配层（`GameSession`）从三层链 + `_Replace.csv` 读入并合「空串回落 `"-"`」
     * （spec: `Config.cs:725-729`）。本类只在装配期消费一次 —— [stBar] 按 [clientWidth]
     * 填满成型，与原版 `Process.cs:259` 的 `console.setStBar(...)` 同为 init 期一次，
     * 运行中改配置不重算。唯一例外是 LIVE-REFLOW 的会话期改宽：[resize] 按新宽度重算
     * [stBar]（原版没有会话期改宽，这条是本波新增能力，不是配置语义）。
     */
    val barUnit: String = "-",
    /**
     * `Config.ForeColor`（「文字色 / TEXT COLOR」，ConfigData.cs:68 出厂 `192,192,192`）。
     * 原版在控制台构造期就把它写进两个 StringStyle（EmueraConsole.cs:206-208），
     * RESETCOLOR 的落点也是它（FunctionIdentifier.cs:1501）⇒ 与 [defaultFontName] 同一条规矩：
     * 必须是注入项。装配层（`GameSession`）按 `TEXT COLOR` 条目现值喂入
     * （`effective.color(ConfigKey.ForeColor)`，解析口径 = `ConfigItem.tryStringsToColor`，
     * ConfigItem.cs:252-274）；语料 `emuera.config:24` = `TEXT COLOR:192,192,192` 与出厂值
     * 同 ⇒ 基准读数不变。消费点见 [currentFore] 与 [printError]。
     */
    val defaultForeColor: Int = DEFAULT_FORE_COLOR,
    /**
     * `Config.BackColor`（「背景色 / BACKGROUND COLOR」，ConfigData.cs:69 出厂 `0,0,0`）。
     * 原版在控制台构造期把 `bgColor` 初值设为它（EmueraConsole.cs:200），RESETBGCOLOR 的
     * 回落同源（FunctionIdentifier.cs:1515），GETBGCOLOR 的缺省分支也读这条
     * （FunctionMethodCreator.cs:3695）。与 [defaultForeColor] 同一条规矩：必须是注入项，
     * 装配层（`GameSession`）按 `BACKGROUND COLOR` 条目现值喂入（`effective.color(...)`）；
     * 语料 `emuera.config:25` = `0,0,0` 与出厂同 ⇒ 基准读数不变。行模型不回落本值——
     * SETBGCOLOR/RESETBGCOLOR 是控制台级活值（`backgroundColor` 直达渲染层做整屏底色），
     * 本参数的消费点是渲染回落通道（`ConsoleFeed.sinkBackgroundArgb`：
     * `backgroundColor == null` 时取它，替代工厂常量）；渲染壳层的整体底色自 feed 链取段级值，本参数只进 core 模型（留接口）。
     */
    val defaultBackColor: Int = DEFAULT_BACK_COLOR,
    /**
     * `Config.FocusColor`（「選択中文字色 / HIGHLIGHT COLOR」，ConfigData.cs:70 出厂 `255,255,0`）。
     * 原版消费点在按钮焦点绘制（StringStyle.cs:22 / HtmlManager）与 GETFOCUSCOLOR
     * （FunctionMethodCreator.cs:3677）。core 侧目前只存值留接口（渲染壳层经 feed 链取用）；
     * 语料 `emuera.config:26` = `255,255,0` 与出厂同。
     */
    val focusColor: Int = DEFAULT_FOCUS_COLOR,
    /**
     * `Config.LogColor`（「履歴文字色 / HISTORY LOG COLOR」，ConfigData.cs:71 出厂 `192,192,192`）。
     * 原版消费点是履历（backlog）绘制：`isBackLog` 且行未显式改色时把前景换成它
     * （ConsoleStyledString.cs:115/:153）。移植侧履历渲染在壳层（render/），core 只留值：
     * 装配层（`GameSession`）喂生效条目，渲染侧经既有 feed 链自取（留接口）。
     * 语料 `emuera.config:27` = `128,128,128` ≠ 出厂 ⇒ 真机履历配色随配置走，不能落工厂常量。
     */
    val logColor: Int = DEFAULT_LOG_COLOR,
    /**
     * LIVE-REFLOW 开关：false（缺省）= 现有「构造期定宽、会话期冻结」语义逐字不变；
     * true  = 构造期保留逻辑行 journal，允许 [resize] 按新宽度重排历史。
     * 只会由 [com.kotera.port.core.proc.GameSession] 在会话开关打开时传 true。
     */
    val reflowEnabled: Boolean = false,
    /**
     * 脚本字号（生效 `Config.FontSize`，如 18）：HTML 图形段（`<img>` / `<shape>`）
     * 折行计宽的换算基尺，见 [CellWidth.visibleHtmlCells] 的图形口径节。
     *
     * 0（缺省）= 图形段计 0 格（headless/既有测试的历史行为）。生产装配点必须喂：
     * 语料 4.981 起的 foldable HTML 带图形行（`CHARALIST_DT` 的立绘行、自定义角色菜单的
     * `<shape>` 缩进），折行把图形计 0 格会让这些行攒到超宽才折、渲染右沿裁切
     * （2026-11-05 遗留①）。与渲染侧（`HtmlRunFlatten` 的图形格宽）同调同尺：
     * 两边都由 [CellWidth.graphicScriptPx] + [CellWidth.graphicCells] 从同一个
     * 脚本字号出发量化，格数逐值相同。
     *
     * div 覆盖块（[DisplayDivBlock]）的 MixedNum 折算同用本值；0 时回落出厂字号 18
     * （`ConfigData.cs:66`，PC 基准），使 headless 装置的几何读数与黄金基准同尺。
     */
    val scriptFontSize: Int = 0,
    /**
     * 图元像素尺寸查询（**宿主供给**）：`<img>` 缺 `width` 时按基图纵横比推宽用
     * （原版 `ConsoleImagePart.cs:66-70` 的 `DestBaseSize.Width * 高 / DestBaseSize.Height`）。
     *
     * 生产装配点（`GameSession`）从 `RuntimeAux` 的 `SpritePool` 现读
     * （与 `BuiltinHost.imageSizeOf` 同一份表，`Builtins.kt` 的 `AuxMacroHost` 同源）。
     * null（缺省）= 不接线：缺 width 的 `<img>` 占宽计 0，读数与接线前逐位一致
     * （headless / 纯 JVM 装置不需要真图尺寸）。
     *
     * 为什么 core 需要它：语料 `画像表示`/`神签.ERB:64` 这类「只给 height」的
     * `<img>` 在原版占宽 = 纵横比推出来的像素宽；core 若把它计 0，div 锚点/折行预算/
     * 按钮列位都会低于屏上实占（神签的 `<div xpos='25px'>` 就会压回签图上）。
     */
    val imageSizeOf: ((String) -> ImageSizePx?)? = null,
    /**
     * 绘制帧可用查询（**宿主供给**，MODERN-R12-DIVW2）：`<img>` 尺寸表**命中**而绘制时
     * **帧拿不到**（`SpriteBitmapSource.frameOf` 的各 null 支：帧表空 / 缓冲未建 / 位图解不出）
     * ⇒ 原版单出口（`ConsoleImagePart.cs:104-115` 的 `cImage == null` 支）：宽度按 AltText
     * 文本度量、显式 `width`/`height` 不生效 —— 与绘制侧的缺帧回落（R9-B）同一把尺。
     *
     * null（缺省）= 不接线：判不了缺帧面，宽度保持图宽（接线前旧读数，与 [imageSizeOf]
     * 未接线时同一纪律）。生产装配点（`GameSession`）应与 [imageSizeOf] 同源喂入
     * （`SpriteBitmapSource` 同时是尺寸源与帧源）；接线前 core 折行与行内游标读数逐位不变。
     */
    val frameAvailableOf: ((String) -> Boolean)? = null,
    /**
     * 文本像素量宽（**宿主供给**）：`(纯文本) -> 脚本像素宽`；null = 未接线。
     *
     * 唯一的消费点是 [inlineCursor] 的**文本分段**（图元段不走它）：div 锚点/按钮列位的
     * 像素游标里，文本不再一律按「格 × FontSize/2」的等宽近似推进，而是先问宿主的真字体
     * 度量 —— 原版是 GDI+ 实测（`StringMeasure.GetDisplayLength`，StringMeasure.cs:42-72），
     * 比例字体（语料 `SETFONT "Saitamaar"`）下与等宽近似的差就是锚点/列位偏的像素量。
     *
     * **像素真值优先、格为投影**：本参数只改像素那一半；同一段的格数仍由 [CellWidth.of]
     * 给出（折行预算、`anchorCol`、按钮区间全部沿用格坐标，一格都不动）。未接线（null）、
     * 或某一段宿主答 null 时，该段回落旧算式 `格 × (FontSize / 2)` —— 缺省构造点
     * （golden / headless）的读数因此与接线前**逐位一致**。
     *
     * 为什么签名只吃纯文本：锚点量的是「本行到 `<div>` 之前所有文本节点」的宽，而
     * SETFONT/FONTBOLD 的 per-segment 样式在 core 侧没有随字符区间携带 ⇒ 本通道按
     * **会话缺省字体 + 常规体**量（装配点 [com.kotera.port.core.proc.GameSession] 传
     * `TextMeasureRequest(文本, 生效 FONT NAME, 生效字号, 0)`）。样式敏感的那部分仍是
     * 登记在册的平台差异（TODO(verify)：要逐段样式就得把整段请求上抛，接口另开）。
     *
     * **调用时机与并发**：只在**排版期**（打印 flush / [resize] 重排）逐文本段现调，
     * 装配期不量；因此本回调可能在 `displayLines` 锁内被调用（见类 KDoc 的线程模型
     * 「唯一例外」），实现方必须是只读、非重入、无阻塞的纯查询。
     */
    val textPxOf: ((String) -> Int?)? = null,
    /**
     * `Config.LineHeight`（「行高 / LINE HEIGHT」，ConfigData.cs:67 出厂 19）：
     * div 覆盖块的逃逸判定基尺（`FilterEscaped`：`Top < 0 || Bottom > LineHeight`，
     * ConsoleButtonString.cs:165-185 + EmueraConsole.cs:2916-2925）。
     * 下限 = 字号（`Config.cs:436-439`），[divLineHeightPx] 已折算。
     * 真机装配点 = `GameSession` 构造喂 `effective.lineHeight`（DIV-WIRE 已接线）；缺省 19 与出厂同值。
     */
    val lineHeightPx: Int = 19,
    /**
     * **字体感知的显示宽度尺**（`SETFONT` 语义在排版侧的落点）。
     *
     * 缺省 [StaticFontDisplayWidth] = 接线前的 CP932 静态网格，headless / 黄金基准 /
     * 所有未接表的装置逐值不变。真机装配点（[com.kotera.port.core.proc.GameSession]）
     * 必须与渲染侧 `LineFolder` / `DisplayList` / `ButtonLayer` / `ConsoleAdapter`、
     * 以及 `CanvasConsoleView` 的逐字形推进注入**同一只实例**：核心层折行是整条链的
     * 第一关，它按静态表把 82 个 `▂` 折成两行之后，下游再按真实字体宽也拼不回原画。
     *
     * 消费点只有 [layoutRows] 的逐码位折行预算与 [segmentWidth] 的段宽 / 对齐量；
     * HTML 段的可见宽、div 锚点像素游标、DRAWLINE 填充等仍走 [CellWidth] 的字节数口径
     * （那些是原版 `:3255` 的字节数语义，不是屏上 advance，见 [CellWidth.isFullWidth]）。
     *
     * 线程模型同 [textPxOf]：只在排版期逐段现调，实现方必须只读、非重入、无阻塞。
     */
    val fontWidth: FontDisplayWidth = StaticFontDisplayWidth,
    /**
     * 页中保活的单调时钟（毫秒）。缺省 = `System.nanoTime()/1_000_000`，只用于比较
     * 「最近一次可见写」与「最近一次进度发布」的间隔；测试注入假时钟即可确定性覆盖
     * 静默期与节流两条判据，不需要真实睡眠。注入实现必须是只读、非阻塞的纯查询。
     */
    val progressClockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) : ConsoleSink {

    /**
     * div 几何折算的字号：[scriptFontSize]，0（headless 缺省）回落出厂 18
     * （`ConfigData.cs:66`，PC 基准读数）。
     */
    private val divFontSize: Int = if (scriptFontSize > 0) scriptFontSize else 18

    /**
     * div 逃逸判定的**生效行高**（脚本像素）：[lineHeightPx] 与字号取大
     * （`Config.cs:436-439` 的 `LineHeight < FontSize` 抬到 FontSize）。
     * 字号取 [divFontSize]（[scriptFontSize] 回落出厂 18）。
     */
    private val divLineHeightPx: Int =
        if (lineHeightPx < divFontSize) divFontSize else lineHeightPx


    /**
     * 显示宽度（半角格数；<= 0 表示不折行）。构造期取形参 `clientWidth`，
     * 会话期由 [resize]（LIVE-REFLOW）改写 —— 这是本类唯一可变宽度字段。
     *
     * `@Volatile`：写侧是 UI 线程的 [resize]，读侧是 VM 线程的折行（[layoutRows]）、
     * [printBar]、[printCustomBar] 与渲染层的 `ConsoleFeed`。折行只读**一次快照**：
     * 一次 flush 内部宽度不变，入列前若已被改宽，[appendGroup] 用 journal 记录在新宽度重排该组
     * （见 [resize] 的 KDoc），禁止新旧宽度混在同一组物理行里。
     */
    @Volatile
    var clientWidth: Int = clientWidth
        private set

    /** 文本段种类：渲染层据此区分普通文本、按钮、PRINTPLAIN、HTML、错误行。 */
    enum class Kind { TEXT, BUTTON, PLAIN, HTML, ERROR }

    /**
     * 文本段（一段连续、样式相同的字符）。
     *
     * 样式在**入缓冲时**快照，因此 SETCOLOR/FONTSTYLE/SETFONT 只影响后续段
     * （原版 ConsoleStyledString 在构造时固定 Color/FontStyle/Fontname，ConsoleStyledString.cs:21-40）。
     *
     * @property text 段文本。HTML 段保留原文（含标签）。
     * @property foreColor 前景色 `0xRRGGBB`，已按「当前值 ?: 默认值」解析。
     * @property styleMask 字体样式位：1=粗体 2=斜体 4=删除线 8=下划线（Process.cs:1508-1530）。
     * @property fontName 字体名（SETFONT；空串已在语句层恢复默认）。
     * @property kind 段种类。
     * @property htmlOption HTML_PRINT 的 toPrintBuffer 标志（仅 [Kind.HTML] 有意义）。
     */
    data class Segment(
        val text: String,
        val foreColor: Int,
        val styleMask: Int,
        val fontName: String,
        val kind: Kind = Kind.TEXT,
        val htmlOption: Boolean = false,
    )

    /**
     * 行内可点击区间，半开区间 `[startCol, endCol)`，单位与 [clientWidth] 相同（半角格）。
     *
     * 原版按钮是 `ConsoleButtonString`，折行时可用 `DivideAt` 拆到两行
     * （PrintStringBuffer.cs:222-249、ConsoleButtonString.cs）。本类同样拆分：
     * 跨行按钮在每一行各产生一条 [Button]，[value] 相同，列号是**该行内**的列。
     *
     * @property value Long（数值按钮）或 String（字符串按钮）。
     *
     * **条数口径 = 原版 `ConsoleDisplayLine.buttons` 数组长度**（ConsoleDisplayLine.cs:18,28），
     * 一条 `ConsoleButtonString` 对应本表一条：
     * - 同一按钮横跨多个样式段（`ConsoleButtonString.StrArray` 是节点数组，
     *   ConsoleButtonString.cs:19、:296-303；自动按钮的按字符切分把多个样式节点装进同一条按钮，
     *   PrintStringBuffer.cs:347-387）⇒ **一条**；
     * - 两次显式 PRINTBUTTON 即使值相同、列号相接也是**两条**（PrintStringBuffer.cs:103-123
     *   每次都 `fromCssToButton` 后再 `createButton`）。
     * 本类靠 [PendingSpan] 的源按钮编号分辨这两者（见 `RowBuilder.addButton` 的 KDoc）。
     */
    data class Button(
        val startCol: Int,
        val endCol: Int,
        val value: Any,
        /** 按钮来源（显式 PRINTBUTTON / HTML / 文本自动按钮），右侧栏按它标来源。 */
        val origin: OptionOrigin = OptionOrigin.EXPLICIT,
        /** 按钮上印的字（已按源按钮的整段文本记录，UI 可再截断/清序号）。 */
        val label: String = "",
        /**
         * 按钮对象的世代（原版 `ConsoleButtonString.Generation`，ConsoleButtonString.cs:49）。
         * 打印时取 [newButtonGeneration]；等待入口按 [lastButtonGeneration] 判可点。
         */
        val generation: Long = 0L,
        /**
         * **源按钮**编号（[PendingSpan] 侧的 `ButtonSpan.groupId`，发号器 [nextButtonGroupId]）。
         *
         * 一条 `ConsoleButtonString` 折行后在每一行各留一条本类型（见本类 KDoc 的条数口径），
         * 它们靠这个编号认出自己同属一条按钮；两次显式 `PRINTBUTTON` 即使值相同也是两个编号。
         * 右侧栏据此合并呈现（[dedupeOptions]），不再拿 `value` 当身份。
         * `-1` = 身份未知（手工构造的本类型），只会被逐条保留、不参与合并。
         */
        val groupId: Int = ID_UNKNOWN,
        /**
         * 按钮创建时的**显式前景色** `0xRRGGBB`；null = `SETCOLOR` 未设或该打印窗口
         * 不吃用户样式。颜色必须与按钮在同一时刻快照，见 [ConsoleOption.colorRgb]。
         */
        val colorRgb: Int? = null,
    ) {
        /**
         * 按钮的**语义身份 = 行内区间 + 值**，不含来源/标签/编号元数据。
         *
         * 来源/标签是 2026-10-25 给选项快照新增的旁路信息；命中几何、折行合并、条数口径
         * 仍由原版 `ConsoleButtonString` 的三元组决定。测试与诊断按原口径比较 `buttons`
         * 时不应因为多了元数据而失真。
         */
        override fun equals(other: Any?): Boolean =
            other is Button && startCol == other.startCol && endCol == other.endCol && value == other.value

        override fun hashCode(): Int {
            var result = startCol
            result = 31 * result + endCol
            result = 31 * result + value.hashCode()
            return result
        }
    }

    /**
     * 一行 HTML 里的 `<button>`（只给选项快照用，不参与命中几何）。
     *
     * 几何仍由渲染层 `HtmlRunFlatten` 从同一段 HTML 里算；核心层只抽“这行确实有一个
     * 带值的 HTML 按钮”这件事，供 [currentOptions] 使用。两边解析的是同一份原文，
     * 不读快照文本、不猜。
     *
     * @property generation 该 HTML 按钮对象打印时的世代（原版 `Html2ButtonList` 产出的
     *   `ConsoleButtonString` 同样带 `Generation`）；等待入口按它判可点。
     * @property startCol 按钮可见文本在**本行**的起始半角格；`option=true` 的缓冲 HTML 在
     *   排版时再加上所在段的列偏移。只用于行优先排序，不参与点击几何（几何仍归 render）。
     * @property endCol 行内结束半角格（半开区间）。
     * @property groupId **源按钮**编号（[extractHtmlOptions] 为每一次 `<button>` 开标签发出）。
     *   一颗按钮跨 `<br>` 时 [splitHtmlLines] 行尾补闭合、行首重放同一段开标签原文，
     *   重放行抽到的仍是同一个编号 ⇒ 右侧栏并成一枚（[dedupeOptions]）；
     *   同一屏上两颗不同的按钮即使 `value` 相同也是两个编号 ⇒ 各留一枚。
     *   `-1` = 身份未知，只会被逐条保留。
     * @property colorRgb HTML 按钮正文里第一个显式 `<font color>` / `<shape color>`
     *   的 `0xRRGGBB`；null = 正文没有显式颜色。原版 HTML 按钮的 `color/title/pos` 属性
     *   白名单里没有 `color`（`HtmlManager.cs:1476-1557`），颜色来自正文样式节点。
     */
    data class HtmlOption(
        val value: Any,
        val label: String,
        val generation: Long = 0L,
        val startCol: Int = 0,
        val endCol: Int = 0,
        val groupId: Int = ID_UNKNOWN,
        val colorRgb: Int? = null,
    )

    /**
     * 一条显示行。
     *
     * @property isLineEnd 本行是否带「行结束」标志。原版是构造缺省 true
     *   （ConsoleDisplayLine.cs:16 字段初值、:32 形参缺省、:47 赋值），一次 flush 只有**末排**
     *   被 `Flush` 改写成 `isLastLineEnd`（PrintStringBuffer.cs:183）⇒ 折行的中间排同样是 true。
     *   PRINTN（lineEnd=false）的末排为 false，下一次 flush 会把新组首排并进它
     *   （EmueraConsole.cs:2948-2977）。判定逻辑行是否结束不能只看本标志，还要看
     *   [isLogicalLine]（计数门 :2971-2977、删除门 :3014-3021 都是「首排 ∧ 行尾」）。
     * @property segments 文本段（按列顺序）。
     * @property buttons 按钮区间（按列顺序）。
     * @property isLogicalLine 本行是否为一个逻辑行的**首行**（与原版
     *   ConsoleDisplayLine.IsLogicalLine 口径一致：折行时只有首段为 true，PrintStringBuffer.cs:193,206）。
     *   逻辑行的判定不能只看本标志：PRINTN 的续行会把下一批内容并入本组。
     * @property isTemporary REUSELASTLINE 产生的临时行；下一次正常输出会先删掉它
     *   （EmueraConsole.cs:2891-2893）。
     * @property alignment 行对齐快照（ALIGNMENT，Process.cs:1536-1552）。
     * @property backColor 本行自带的底色矩形 `0xRRGGBB`；null = 无自有底色。
     *   **HTML div 不再走这里**（CONTRACT-HTMLDIV-B1 D4 撤销「染整行」近似）：div 的
     *   `color` 是覆盖块矩形底色，落在 [divBlocks] 各块的 [DisplayDivBlock.backgroundColor]
     *   上（原版 `ConsoleDivPart.DrawTo` 的 `DrawBorder` 填充，ConsoleDivPart.cs:186），
     *   染的只是块矩形、不是整行。字段保留给其它可能的行级底色语义；`SETBGCOLOR` 是
     *   控制**全局**色（EmueraConsole.cs:200 的独立字段、:2843-2846 写），不按行快照——
     *   活值经 [ConsoleSink.backgroundColor] 直达渲染层做整屏底色
     *   （原版每帧 `graph.Clear(bgColor)` 清整张画布，EmueraConsole.cs:1816）。
     * @property divBlocks 本行内嵌的**零宽覆盖块**（CONTRACT-HTMLDIV-B1 D2，原版
     *   `ConsoleDivPart` 的移植面）：块不占行宽（ConsoleDivPart.cs:217-219 的空 `SetWidth`）、
     *   与前后文本同行（HtmlManager.cs:646 把块塞进父节点列表当前位置），几何/层序/逃逸/
     *   子行全量携带，逐字段语义见 [DisplayDivBlock]。行序不含块子行 —— 子行是覆盖域
     *   （原版子行走 `ConsoleDivPart.DrawTo` :174-206，不占显示行表），LINECOUNT 因此与
     *   原版同判：div 内容不数逻辑行。
     * @property noBreak 本行**不参与折行**（原版 `nobr`）。
     *
     * 这个事实在原版是 `Flush` 的**调用参数**、不落在 `ConsoleDisplayLine` 上：
     * `FlushSingleLine` 传 `nobr: true`（PrintStringBuffer.cs:173），普通 `Flush` 传 `nobr: false`
     * （:182），折行判定读的正是它（:217 `if (nobr || PointX + Width <= num)`）——
     * 也就是说「这条显示行不会再被拆」在原版是**布局已经做完**的结果，`ConsoleDisplayLine`
     * （ConsoleDisplayLine.cs:8-48）里根本没有这个字段。
     *
     * 本仓必须显式带出：核心层排完的行还要过渲染层的 `LineFolder` **再折一次**
     * （`render/.../grid/LineFolder.kt` 的 `fold`，它同样是 `ButtonsToDisplayLines` 的直译），
     * 不把 `nobr` 带过去，PRINTSINGLE / REUSELASTLINE / 错误行这几类「一行不折」的行会被
     * 渲染层按宽度二次拆开 —— 原版从不拆（:217），超宽就画到右沿外。
     *
     * 取值为 true 的产生点（全部在 `FlushSingleLine` 路径上）：
     * PRINTSINGLE（EmueraConsole.cs:3147-3165 → `BufferToSingleLine` :3339-3353 → :173）、
     * REUSELASTLINE 临时行（:3053-3056 同一个 `PrintSingleLine(temporary:true)`）、
     * 错误行（:3098-3115 → `PrintPlainwithSingleLine` :3361-3373 → :173）。
     * 独立 HTML 行（`printHtml(option=false)`）**不**置位：原版走 `Html2DisplayLine`
     * （HtmlManager.cs:517-520）→ `ButtonsToDisplayLines(..., htmlAnalzeState.FlagNobr, ...)`
     * （:698），nobr 由 HTML 自己的 `<nobr>` 标签决定（:687-694 的 `FlagNobr`）。core 侧
     * 不把 nobr 落到本标志（GFX-03 的切行只做结构，跨行重放让 render 侧 HtmlRunFlatten
     * 对每一行各自解析出 noBreak），本类恒 false。
     */
    data class DisplayLine(
        val isLineEnd: Boolean,
        val segments: List<Segment>,
        val buttons: List<Button> = emptyList(),
        val isLogicalLine: Boolean = false,
        val isTemporary: Boolean = false,
        val alignment: Alignment = Alignment.LEFT,
        val backColor: Int? = null,
        val noBreak: Boolean = false,
        val divBlocks: List<DisplayDivBlock> = emptyList(),
        /**
         * 行的单调序号（只在 [appendGroup] 落列表时分配，不随行删除/淘汰复用）。
         *
         * 右侧选项栏用它切“当前页”：进入输入等待时只收 `serial > 上次等待水位` 的行。
         * 这是原版 `Generation`（`ConsoleButtonString.cs:49`、`EmueraConsole.cs:783-825`）
         * 在本仓的等价锚点 —— 比“扫日志尾部 N 行”精确，也不依赖 CLEARLINE 一定出现。
         */
        val serial: Long = 0L,
        /** 本行 HTML 里解析出的 `<button>`（只给 [currentOptions]；命中几何另走渲染层）。 */
        val htmlOptions: List<HtmlOption> = emptyList(),
    )

    /**
     * 行内某一段的定位视图（M4 渲染与命中检测用）。
     *
     * [startCol] 是段首字符在**本行**的起始半角格，[widthCells] 是段占格数；
     * 二者都由 [CellWidth] 算出，与 [Button] 的列号同一坐标系，因此
     * `startCol + widthCells` 与本行 `buttons` 的列可直接比较。
     * 段宽不等于 `segment.text.length`（全角 2 格、代理对占两格但只有一个码位）。
     */
    data class PlacedSegment(val startCol: Int, val widthCells: Int, val segment: Segment)

    /**
     * 按钮表的一行：按钮所在显示行下标 + 行内半开区间 `[startCol, endCol)` + 按钮值。
     *
     * 跨行按钮在每行各有一条（列号是**该行内**的列，value 相同），与原版
     * [DisplayLine.buttons] 的拆分口径一致（PrintStringBuffer.cs:222-249）。
     */
    data class PlacedButton(val lineIndex: Int, val startCol: Int, val endCol: Int, val value: Any)

    // ------------------------------------------------------------------
    // ConsoleSink：查询侧
    // ------------------------------------------------------------------

    private var logicalLineCount = 0L

    /**
     * LINECOUNT：与原版同判 —— 数的是「入列时把逻辑行结掉的组内首排」。
     * spec: EmueraConsole.cs:509 `LineCount → logicalLineCount`；计数点只有一处 ——
     * addDisplayLine 里 `if (line.IsLogicalLine) { if (displayLineList[^1].IsLineEnd) logicalLineCount++ }`
     * （`Add` 在 :2969、判定在 :2971-2977 ⇒ 表尾就是刚入列的这条），
     * 删除侧回退见 :3014-3021（同样嵌在 `IsLogicalLine` 里面）、:3032-3036。
     *
     * 两条条件各钉一种错法：
     * - **只认 isLineEnd**（旧写法）⇒ 折行续排也各计一枚：一次 `HTML_PRINT`（直印路径按
     *   `HtmlManager.cs:698` → `ButtonsToDisplayLines` 建组，`firstLine` 只在组内首排为真，
     *   PrintStringBuffer.cs:206/:212/:242/:261）折出 k 排就多 k-1 枚。语料侧的
     *   `L = LINECOUNT` … `CLEARLINE LINECOUNT - L` 页面重画环（124 个文件）因此删错行数；
     *   `ERB/fromEN/HTML_TALENTS/HTML_TALENTS.ERB:41` 的注释
     *   「br doesn't add to LINECOUNT」正是玩家侧对这条的表述。
     * - **只认 isLogicalLine**（将首排无条件计一次）⇒ 未收尾的单排 PRINTN 也被计，
     *   原版此时是 0（Flush 把 `array[^1].IsLineEnd` 写成 isLastLineEnd=false，
     *   PrintStringBuffer.cs:183）。
     *
     * 「PRINTN 折行的待决窗口里原版多计一枚」是原版的形状，**照抄不修**（ADR-005）：
     * 折行组内首排带着构造缺省的 `IsLineEnd=true`（[RowBuilder.build]），于是
     * `PRINTFORMN` 一类「未收尾但已 flush」的超宽行在原版 LINECOUNT 里就是 1；
     * 下一批并入时 `deleteLine(1)` 从末排吃到本组首排（:3007-3021），首排那次 +1 又被
     * 原样扣回，并入行重新计 1 —— 结行后的稳态两支相同，只有窗口内差一枚。
     */
    override val lineCount: Long get() = logicalLineCount

    /**
     * 打印缓冲空态（原版 PrintBuffer.IsEmpty，PrintStringBuffer.cs:39-48；flush 后 clearBuffer
     * → EmueraConsole.cs:273-278）。BINPUT 系据此决定是否先补换行（FunctionIdentifier.cs:2123-2126）。
     */
    override val printingBufferEmpty: Boolean get() = pending.isEmpty()

    /** 当前字体样式位（FONTBOLD/FONTITALIC 的 OR 语义读出侧，FunctionIdentifier.cs:1574-1606）。 */
    override val fontStyle: Int get() = styleMask

    /**
     * 当前前景色 `0xRRGGBB`；**null = 未显式设置**（SETCOLOR 之后才有值，RESETCOLOR 清回 null）。
     *
     * 读出侧存在理由（CONSOLE-2 → HOST-STYLE）：GETCOLOR 家族（ConsoleQueryMethods.kt:52-94）要的是
     * 「当前值」与「未设置时回落 Config.ForeColor」这两种状态的**区分**，
     * 而 ConsoleSink 早期只有写入侧。原版数据源 = `userStyle.Color`（EmueraConsole.cs:2820-2824，
     * 初值 = Config.ForeColor：:207），回落项 = `Config.ForeColor`
     * （[DEFAULT_FORE_COLOR]，ConfigData.cs:68）。
     * RESETCOLOR 把当前值清回默认（FunctionIdentifier.cs:1501 `SetStringStyle(Config.ForeColor)`），
     * 本类用 null 表示同一件事 —— **本属性就是这份状态的唯一存放处**，宿主快照从这里派生。
     */
    override val foregroundColor: Int? get() = foreColor

    /** 当前背景色 `0xRRGGBB`；null = 未显式设置（回落构造参数 [defaultBackColor]，ConfigData.cs:69；原版初值同，EmueraConsole.cs:200）。 */
    override val backgroundColor: Int? get() = backColor

    /** 当前字体名（GETFONT 的数据源；初始值 = 构造参数 [defaultFontName]，即 `Config.FontName`）。 */
    override val fontName: String get() = fontNameCur

    /** 当前对齐方式（CURRENTALIGN 的数据源；出厂 LEFT，Process.cs:1535-1552）。 */
    override val alignment: Alignment get() = align

    /**
     * 当前重绘状态：0=None / 1=Normal（**已折减**，只留 bit0；EmueraConsole.cs:1693-1707，
     * `ConsoleRedraw` 枚举序 None=0 / Normal=1，ConsoleRedraw.cs:6-10）。
     * 出厂态 = Normal(1)（`EmueraConsole.cs:1762` `ConsoleRedraw redraw = ConsoleRedraw.Normal`）：
     * 脚本 `PREV_REDRAW = CURRENTREDRAW()`／`REDRAW PREV_REDRAW`（`DLC/开锁系统.ERB:78/:243`）
     * 依赖它拿到 1，否则 `REDRAW 0` 之后会被「恢复」成 None 而一直冻着发布闸。
     * bit1 的「立即重绘」是副作用，不进状态，故 [setRedraw] 折减后才写进来。
     */
    override var redraw: Int = 1
        private set

    /**
     * HTML 浮岛原文列表（HTML_PRINT_ISLAND / HTML_PRINT_ISLAND_CLEAR）。
     *
     * 原版数据源是 `EmueraConsole._htmlElementList`（EmueraConsole.cs:166），
     * 写点 `PrintHTMLIsland`/`ClearHTMLIsland`（:2869、:2874）在进程侧、读点在绘制侧的
     * `OnPaint` 遍历（:1880）—— 与 [lines] 是同一组「进程写 / 绘制读」关系，只是原版
     * 两边跑在同一个消息泵线程上（无锁；本类拆线程后必须补，见类文档的线程模型）。
     *
     * 快照同样必须在 `synchronized(displayLines)` 内完成（与 [lines] 同一口径）：
     * `islands` 是普通 `ArrayList`，`toList` 对它是 `toArray` → `Arrays.copyOf(elementData, size)`，
     * 而 `elementData` 与 `size` 互不同步 ⇒ 撞上 [clearHtmlIslands] 的摘除循环、或撞上
     * [addHtmlIsland] 触发的扩容（拿到旧数组配新 size），都会拷回 null 槽。
     * 2026-10-22 在未加锁版本上以 1 写 3 读压测 2 秒实测到三个读线程全部读到过 null 槽
     * （`LineBufferSinkConcurrentTest.concurrentIslandWritesAndReadsNeverExposePartialSnapshot`）。
     * 元素是 `String`（不可变），锁内拷完即可安全跨线程读。
     */
    fun htmlIslands(): List<String> = synchronized(displayLines) { islands.toList() }

    /**
     * 浮岛内容的水位（每次 [addHtmlIsland] / [clearHtmlIslands] 真的改了内容就 +1）。
     *
     * 为什么需要（2026-10-29）：[htmlIslands] 是**加锁 + 整表拷贝**，而渲染侧的
     * `ConsoleFeed.pump()` 原本**每帧**无条件调它（浮岛不参与 [revision]，只能每帧搬）。
     * 外出/地图屏用 `HTML_PRINT_ISLAND` 画整块面板（`qol_MAP.ERB` 的地图格），浮岛里
     * 可能有几十条字符串 —— 每帧一次锁 + 一次 `toList` 纯属浪费，还会给 UI 线程制造
     * 持续分配。有了水位，消费侧只在**内容真的变了**时才拷。
     *
     * 读侧无锁：`@Volatile` 单字段发布，与 [revision] 同一口径（读到旧值最多多拷一次，
     * 不会漏更新 —— 写侧先改内容再抬水位，抬之前的读会看到旧水位但内容已新，
     * 下一次抬水位后仍会再拷一次）。
     */
    fun htmlIslandsVersion(): Long = islandsVersion

    /**
     * 显示行只读视图（最旧在前），对应原版 `displayLineList`（EmueraConsole.cs:238）。
     *
     * 这是 M4 渲染的**唯一行数据源**：返回 `ArrayList` 的浅拷贝，调用方拿到的列表
     * 不会随 sink 后续输出变化；元素 [DisplayLine]/[Segment]/[Button] 均为不可变
     * `data class`，可安全跨线程读（ADR-003 单生产单消费）。
     *
     * 含 REUSELASTLINE 的临时行（`isTemporary=true`）——它是要**画**的，
     * 只是不进日志回放；要日志文本用 [loggedLines]。
     */
    // 快照必须在锁内完成：toList 走迭代器（有 modCount 校验），锁外迭代会撞写侧并发修改；
    // `ArrayList` 本身没有安全发布，锁外拷贝还可能拷到扩容/摘除半途的 elementData（尾部 null 元素）。
    // 元素是不可变 data class，锁内拷贝完成后返回值即可安全跨线程读。
    //
    // OBS2-L2 探针（**只加探针**，锁的粒度/顺序/语义一字未动）：被观察的还是 `displayLines`
    // 这一把监视器、还是 `toList` 这一段，只是把表达式体拆成块体，好让记录点落在监视器
    // **外侧**（LockWatch 类 KDoc 的叶锁不变式）。未挂载时 watch == null ⇒ 不取时钟、
    // 不进 LockWatch、零分配；tag = 本次拷出的行数（回答「UI 线程这一次快照搬了多少行才卡住」）。
    /**
     * 外部内核帧整表注入（Rust VM 桥专用）：原子替换显示行表，同步刷新
     * [clientWidth]、[publishedLines]、[publishedOptions] 与 [revision]，并触发 [onFramePublished]。
     * 外部内核已完成折行、段切分与按钮区间落列，本方法不再做二次排版。
     */
    fun applyExternalFrame(
        newLines: List<DisplayLine>,
        newClientWidth: Int = clientWidth,
        generation: Long? = null,
    ) {
        publishGateOpen = true
        gateDirty = false
        val effectiveWidth = if (newClientWidth > 0) newClientWidth else clientWidth
        // 内核权威可点世代（lastButtonGeneration）：即使本页没印新按钮（如开局设定页只有
        // INPUT 文本），它也已前移；必须用它覆盖本地值，不能让屏上保留的旧页按钮
        // （旧世代）经 maxGen 把 lastButtonGeneration 拉回去而“复活”。
        var generationChanged = false
        if (generation != null) {
            synchronized(displayLines) {
                if (lastButtonGeneration != generation) {
                    lastButtonGeneration = generation
                    generationChanged = true
                }
            }
        }
        if (newLines == publishedLines && effectiveWidth == clientWidth && !generationChanged) {
            // 内容与列宽均未变（如 Rust 时间片停在冻结段内反复回读同一已发布快照帧）：
            // 不 bump revision、不触发整表折行重排与重绘，只保持 displayLines 与之一致。
            synchronized(displayLines) {
                if (displayLines != newLines) {
                    displayLines.clear()
                    displayLines.addAll(newLines)
                }
            }
            return
        }
        // 零临时分配求最大世代：旧实现 latMap 每帧新建整页按钮列表并 maxOfOrNull，纯浪费。
        var maxGen: Long? = null
        if (generation == null) {
            for (line in newLines) {
                for (b in line.buttons) {
                    if (maxGen == null || b.generation > maxGen) maxGen = b.generation
                }
            }
        }
        synchronized(displayLines) {
            if (newClientWidth > 0) clientWidth = newClientWidth
            displayLines.clear()
            displayLines.addAll(newLines)
            // 外部整页替换：世代随本页按钮直接更新（允许回退到更小世代，防旧世代滞留导致选项为空）。
            if (generation != null) {
                lastButtonGeneration = generation
            } else if (maxGen != null) {
                lastButtonGeneration = maxGen
            }
        }
        optionsDirty = true
        // `newLines` 由映射器每帧新建且此后只读，直接持有引用即可（旧实现 toList() 每帧整表
        // 再拷贝一份引用，纯属冗余分配）；displayLines 在锁内另做可变副本。
        publishedLines = newLines
        publishOptionsIfDirty()
        revision++
        fireFramePublished()
    }

    fun lines(): List<DisplayLine> {
        val watch = LockWatch.handleOrNull()
        val enterNs = if (watch === null) 0L else System.nanoTime()
        var acquiredNs = 0L
        var snapshotRows = 0L
        val copied = synchronized(displayLines) {
            if (watch !== null) acquiredNs = System.nanoTime()
            val copy = displayLines.toList()
            if (watch !== null) snapshotRows = copy.size.toLong()
            copy
        }
        if (watch !== null) {
            watch.noteSegment(LockWatch.ID_SINK_DISPLAY, enterNs, acquiredNs, System.nanoTime(), snapshotRows)
        }
        return copied
    }

    /**
     * 屏上尾部 [max] 行的**行文本**（报告「屏上最后的内容」与 DevTools `lines` 的口径）。
     *
     * 用 [textOf] 而不是 `DisplayLine.toString()`：后者把 data class 全貌（`serial` /
     * `foreColor` / `Button(startCol=…)`）原样打出，一行可见字被元数据挤到报告的单行裁剪
     * 之外 —— 2026-11-01 端点 100 份报告的这一节全是对象dump，玩家眼前那段话读不出来。
     * 桌面装置侧同款读数同此口径（`vmdbg` 的 `consoleTailLocked`）。
     *
     * 不剥 HTML 标签：剥标签是 E2E 对拍专用的 [htmlVisibleText]，这一节要的是「屏上原样」，
     * 留着标签反而认得出是哪张立绘、哪个按钮出的事。锁口径同 [lines]（迭代器与
     * `elementData` 发布都必须在锁内完成）。
     */
    fun tailText(max: Int): List<String> {
        if (max <= 0) return emptyList()
        return synchronized(displayLines) {
            displayLines.takeLast(max).map { textOf(it) }
        }.dropWhile { it.isBlank() }
    }

    /** [lines] 的旧名（E2E 装置既有调用点），语义完全相同。 */
    fun snapshot(): List<DisplayLine> = lines()

    /**
     * 渲染层取帧入口（一屏一帧）：返回**当前发布边界定下的整帧**，恒为一份不可变行表。
     *
     * [publishedLines] 是帧的唯一权威状态，由 VM 线程在写侧与发布边界原子维护：闸开直通的
     * 每次可见写把它同步到最新活表（流式打印），闸关冻结段保持发布时刻那一版，[flushGateOnce]
     * 解冻时整份替换。读侧永远拿到完整帧，不存在「快照为空就回落活表」的窗口 —— 那个窗口
     * 正是 2026-11-05 动态地图整屏交替、2026-11-06 超时回显每 tick 抖动共用的中间态来源
     * （料理菜单搜索环「无尽上下跳」也落在同一处）。
     *
     * 原版没有这个窗口：Await 进入即 RefreshStrings(force_Paint: true) 在脚本线程内同步画完
     * （EmueraConsole.cs:840-856），快照点恒等于发布点，冻结与绘制同线程。帧闸开关关闭时
     * 写侧仍逐笔同步 [publishedLines]，故 [frameSnapshot] 与 [snapshot] 逐字相同（逃生阀语义不变）。
     */
    fun frameSnapshot(): List<DisplayLine> = publishedLines

    /**
     * 会话期宽度变更（LIVE-REFLOW）：按 journal 把**全部保留逻辑行**在新宽度下重排一遍。
     *
     * 语义：
     * - [reflowEnabled] = false ⇒ 返回 false 且**不动任何状态**（连 journal 都不存在）；
     * - 宽度未变（`newWidth == clientWidth`）⇒ 返回 false 且**不动任何状态**
     *   （serial / lineNo / revision / options 全保持）；
     * - 宽度真的变化 ⇒ 改 [clientWidth]、重算 [stBar]、按 journal 重建行表、重发 serial、
     *   按物理行差调整 [lineNo]、置脏发布，返回 true。
     *
     * 重排的边界条件（与契约 CONTRACT-LIVE-REFLOW §3.2 逐条对应）：
     * - **不重新盖按钮世代**：组内按钮的 `generation` 取 journal 里记下的值
     *   （打印时 [stampButtonGeneration] 盖下的那个），等待中的可点按钮因此不会因重排失效；
     * - 排版复用同一份 [layoutRows]（`splitAutoButtons` 之后 → 折行），不另写一套折行；
     * - 组内首排 `isLogicalLine=true`、续排 false；末排 `isLineEnd` 取记录值（PRINTN 未结行
     *   重排后仍未结，下一次 flush 照旧并入）；
     * - [lineCount] 不变（除非重排后行数超 [maxLines] 触发淘汰，淘汰走既有记账）；
     * - [deletedLines] 只在真实淘汰时变化；
     * - [optionsDirty] = true；[publishedLines] 在闸开同步到重排后的活表（并 `revision++`），
     *   闸关保持上一帧、只置 `gateDirty`（帧的维护与 appendGroup 同一条发布链）。
     *
     * 宽度无关的行（PRINTSINGLE / REUSELASTLINE 临时行 / 错误行 / 直印 HTML / MaxLog 补行）
     * 不记 journal 的 span，按原样留在原地（它们本来就不折行）；被 MaxLog 从头部淘汰过前半截
     * 的逻辑行标 frozen，重排时原样留在头部。
     *
     * 并发：整段重排在 `synchronized(displayLines)` 内完成（与写侧 appendGroup 同一把锁，
     * 不上第二把锁）；[layoutRows] 只读 journal 里的不可变段与宽度形参，锁内不调外部回调
     * （[textPxOf] 是登记在册的唯一例外，见类 KDoc 的线程模型）。
     */
    fun resize(newWidth: Int): Boolean {
        require(newWidth > 0) { "控制台宽度必须为正：$newWidth" }
        if (!reflowEnabled) return false
        synchronized(displayLines) {
            val oldWidth = clientWidth
            if (newWidth == oldWidth) return false
            val journalRef = journal ?: return false
            val oldRowCount = displayLines.size
            clientWidth = newWidth
            stBar = barString(barUnit, newWidth)
            // 流式临时行（ASYNC-A）不进 journal，宽度变化时按新宽度单独重排；
            // 它是纯叠加层，不参与下面的 displayLines 重建与 revision 发布。
            if (liveLineText.isNotEmpty()) liveLineRows = layoutLiveLine(liveLineText)
            // 1) 逐条 record 重排：可重排的用记录里的 span/样式/世代重新排版，其余原样。
            val rebuilt = ArrayList<DisplayLine>(oldRowCount)
            for (rec in journalRef) {
                if (rec.reflowable) {
                    val spans = rec.spans ?: emptyList()
                    val rows = layoutRows(
                        spans = spans,
                        temporary = rec.temporary,
                        nobr = rec.nobr,
                        width = newWidth,
                        alignment = rec.alignment,
                        capture = null,
                        reuse = rec.buttonGenerations,
                    ).toMutableList()
                    if (rows.isNotEmpty()) rows[rows.lastIndex] = rows.last().copy(isLineEnd = rec.lineEnd)
                    rec.rows.clear()
                    rec.rows.addAll(rows)
                }
                rebuilt.addAll(rec.rows)
            }
            // 2) 重发 serial：整表按列表顺序重新发号。逻辑行身份不变，只换物理行序号
            //    （按钮世代/值不动，所以右侧栏的「当前页」仍成立）。
            displayLines.clear()
            for (row in rebuilt) displayLines.addLast(row.copy(serial = ++lineSerial))
            // 3) 行对象被 copy 过了：journal 的 rows 重新指到落列的那批对象。
            var at = 0
            for (rec in journalRef) {
                val n = rec.rows.size
                rec.rows.clear()
                for (k in 0 until n) rec.rows.add(displayLines[at + k])
                at += n
            }
            // 4) 重排可能让物理行变多而越过 MaxLog：走既有淘汰记账（含 journal 头部裁剪）。
            trimToMaxLines()
            // 5) lineNo 按「新物理行数 - 旧物理行数」调整，保持 >= 0 与既有回绕规则
            //    （deletedLines 只在第 4 步真实淘汰时变化）。
            var next = lineNo.toLong() + (displayLines.size.toLong() - oldRowCount.toLong())
            if (next < 0) next += Int.MAX_VALUE
            if (next >= Int.MAX_VALUE) next -= Int.MAX_VALUE
            lineNo = next.toInt()
            // 6) 发布协议：与 appendGroup 的收尾同款（选项快照置脏 + revision/gateDirty）。
            optionsDirty = true
            if (publishGateOpen) {
                revision++
                publishedLines = displayLines.toList()
            } else gateDirty = true
            return true
        }
    }

    /**
     * [ConsoleSink.displayedLines] 的生产实现：直接给 [lines] 的只读快照。
     *
     * 原版 `EmueraConsole.DisplayLineList`（EmueraConsole.cs:238）就是这一份列表，
     * HTML_GETPRINTEDSTR（:3546-3576）与 GETDISPLAYLINE（FunctionMethodCreator.cs:8415-8440）
     * 都直接读它；这里不复制第二份状态，快照的锁口径与线程安全见 [lines]。
     * 含 REUSELASTLINE 的临时行（原版同样在 displayLineList 里，直到下一次 addDisplayLine
     * 才被删，EmueraConsole.cs:2891-2893、:3053-3056）。
     */
    override val displayedLines: List<DisplayLine> get() = lines()

    /**
     * [ConsoleSink.popPrintingBuffer] 的生产实现：直接走 [popDisplayingLines]。
     *
     * 读取即消费：原版 `PopDisplayingLines`（EmueraConsole.cs:3578-3588）在缓冲非空时
     * `printBuffer.Flush(...)`（PrintStringBuffer.cs:179-186），`Flush` 末尾 `clearBuffer()`
     * （:273-278）⇒ 返回后 [printingBufferEmpty] 必为 true，第二次读到空表。
     * 弹出的行只排版、不落 displayLineList：不调 appendGroup、不动 LINECOUNT 与 [revision]
     * （方法体没有 addDisplayLine，见 [popDisplayingLines] 的 KDoc）。
     */
    override val popPrintingBuffer: List<DisplayLine> get() = popDisplayingLines()

    /**
     * [lines] 可见内容的版本号：初值 0，只增不减，每次可见变化 +1（CONSOLE-FEED）。
     *
     * 用途是给渲染层的快照桥（render 模块的 ConsoleFeed）一个 O(1) 的「要不要重交快照」判据：
     * 原版同一条判断是 `RefreshStrings` 在 `lastDrawnLineNo == lineNo` 时早退
     * （EmueraConsole.cs:1758），水位要等画完才写（:1942-1949）；本类没有「画」这个动作，
     * 所以把被观察的状态收敛成一个单调计数。
     *
     * 自增点就是显示行的两个中央变更点：
     * - [appendGroup] 末尾 —— flush 产行（含 PRINTN 的 `isLineEnd=false` 行）、PRINTN 并入改写末行、
     *   REUSELASTLINE 临时行先删、超出 [maxLines] 淘汰头部行（对应 `displayLineList.Add` 与
     *   `deleteLine(1)` 的并入路径，EmueraConsole.cs:2947-2970）；
     * - [deleteLine] 实际摘掉显示行时（CLEARLINE，EmueraConsole.cs:2999-3051）。
     *
     * 只追加打印缓冲而未 flush、只改样式/对齐/重绘状态时**不**自增 —— 那些都不改变 [lines]。
     * 计数允许比真实变化多（只影响桥接效率，不影响正确性），但不许漏增。
     *
     * 发布协议：两个自增点都在 `synchronized(displayLines)` 临界区内，所以读侧看到新的
     * [revision] 再去取 [lines]，拿到的快照至少同样新（不会「revision 已涨、行还是旧的」）。
     * 反方向的保证（不会读到**更新**的中间态）由 [frameSnapshot] 提供：[publishedLines]
     * 恒有一份发布帧，写侧与 [flushGateOnce] 在发布时刻整份替换，渲染层一律走
     * [frameSnapshot]，不会回落活表抓到循环体中途态。
     */
    // @Volatile：UI 线程不经锁直接读本字段（O(1) 的「要不要重交快照」判据），
    // 必须保证写侧自增对读侧立即可见，否则 UI 线程可能长期看到过期水位。
    @Volatile
    var revision: Long = 0L
        private set

    /**
     * 长页忙碌指示器（[ConsoleSink.setBusyIndicator] 的唯一状态位）：**纯显示态**。
     *
     * 只被 VM 线程写（宿主页中检查点）、UI 线程读（渲染层每帧画横带），故单字段
     * `@Volatile` 发布不可变实例即可。它与 [revision] / `publishedLines` / `frameOptions`
     * 完全无关：置/清它不打印行、不改快照、不置脏，所以金标哈希链与语料 `CLEARLINE`
     * 都看不到它。
     */
    @Volatile
    private var busy: BusyIndicator? = null

    /** [ConsoleSink.setBusyIndicator] 的写入侧；见 [busy] 的线程口径。 */
    override fun setBusyIndicator(indicator: BusyIndicator?) {
        busy = indicator
    }

    /** 当前忙碌指示器；null = 没有长页（UI 线程只读快照）。 */
    override fun busyIndicator(): BusyIndicator? = busy

    /**
     * 流式临时行的**累积原文**（ASYNC-A）。
     *
     * 只由 VM 线程写（[appendLiveLine]），UI 线程经 [liveLineSnapshot] 读发布快照；
     * `@Volatile` 保证读侧可见性。它与 [displayLines] / [revision] / [publishedLines]
     * 完全无关：不进显示列表、不置版本、不进帧快照与金标哈希链。
     */
    @Volatile
    private var liveLineText: String = ""

    /** 流式临时行按当前列宽折行后的只读快照（UI 线程每帧取）；空表 = 当前无流式行。 */
    @Volatile
    private var liveLineRows: List<DisplayLine> = emptyList()

    /**
     * [ConsoleSink.appendLiveLine] 的生产实现：把分片追加进累积缓冲，复用唯一折行实现
     * [layoutRows] 按 [clientWidth] 重排，发布不可变行表。
     *
     * 线程：VM 线程单写；与 [appendGroup] 共用 `displayLines` 锁，避免与 resize 的重排
     * 并发读到半份宽度。**不**调 appendGroup / 不动 revision / 不进 displayLines。
     */
    override fun appendLiveLine(text: String) {
        if (text.isEmpty()) return
        synchronized(displayLines) {
            // 尾部截断：流式 Chunk 无限累积时丢弃最旧段，保证内存与单次折行成本有界（F-J-07）。
            liveLineText = (liveLineText + text).takeLast(MAX_LIVE_LINE_CHARS)
            liveLineRows = layoutLiveLine(liveLineText)
        }
    }

    /** [ConsoleSink.clearLiveLine]：清空累积原文与折行快照，幂等；不动任何正式状态。 */
    override fun clearLiveLine() {
        synchronized(displayLines) {
            if (liveLineText.isEmpty() && liveLineRows.isEmpty()) return
            liveLineText = ""
            liveLineRows = emptyList()
        }
    }

    /**
     * 流式临时行的渲染只读面（render-canvas 取帧用）：返回最近一次 [appendLiveLine]
     * 折出的不可变行表；[clearLiveLine] 后为空表。**不**经过 [frameSnapshot]，
     * 渲染层应把它作为叠加层单独绘制（位置/样式由 render-canvas 决定）。
     */
    fun liveLineSnapshot(): List<DisplayLine> = liveLineRows

    /** 流式临时行的累积原文（测试与诊断用；UI 渲染请用 [liveLineSnapshot]）。 */
    fun liveLineText(): String = liveLineText

    /**
     * 把流式原文按当前 [clientWidth] 折成显示行（复用 [layoutRows]，不另写折行）。
     * 纯排版：不发按钮世代（capture/reuse 均 null）、不落列表、无副作用。
     */
    private fun layoutLiveLine(text: String): List<DisplayLine> {
        if (text.isEmpty()) return emptyList()
        val spans = listOf(
            TextSpan(text, Kind.TEXT, currentFore(), currentStyle(), currentFont()),
        )
        return layoutRows(
            spans = spans,
            temporary = true,
            nobr = false,
            width = clientWidth,
            alignment = align,
            capture = null,
            reuse = null,
        )
    }

    /** 显示行条数（含临时行与折行续行）。逻辑行数见 [lineCount]（LINECOUNT 口径）。 */
    // size 读虽然不会撕裂，但为了与写侧的增删互斥（避免读到同一次复合操作的中途态）、
    // 与其他 displayLines 读点保持同一把锁，统一走 synchronized。
    val displayLineCount: Int get() = synchronized(displayLines) { displayLines.size }

    /**
     * 按钮表：把 [lines] 里所有行的 [DisplayLine.buttons] 按（行号升序，列号升序）摊平。
     *
     * 供 M4 命中检测直接建索引；空表表示当前没有任何可点区域。
     */
    fun buttons(): List<PlacedButton> {
        val out = ArrayList<PlacedButton>()
        // 遍历期间 displayLines 可能被 VM 线程增删，整趟遍历必须持锁。
        synchronized(displayLines) {
            displayLines.forEachIndexed { index, line ->
                for (b in line.buttons) out.add(PlacedButton(index, b.startCol, b.endCol, b.value))
            }
        }
        return out
    }

    /**
     * 当前输入等待页的选项快照（右侧栏唯一数据源）。
     *
     * 返回的是 [noteInputWait] 在等待入口按**原版世代**（`Generation ==
     * lastButtonGeneration`）冻结的那一份，并按等待请求做了取值类型过滤。没有等待 /
     * 非取值等待 / 当前页没有按钮时返回空表。读侧是 UI 线程，不需要拿 [displayLines] 锁。
     */
    fun currentOptions(): List<ConsoleOption> = optionSnapshot

    /**
     * 非等待窗口（刚离开等待、脚本继续打印）的右栏选项读数。
     *
     * 不能直接回落 [publishedOptions]：`isAwaiting` 在 WAIT 页之间会短暂变假，而帧快照里
     * 仍留着上一页菜单按钮（WAIT 不动 `lastButtonGeneration`），右栏就会在「空」与「旧菜单」
     * 之间来回跳（点击指令打印口上时右侧按钮持续闪烁）。进入非取值等待后锁住兜底，直到
     * 新一页按钮打印（[stampButtonGeneration]）或进入新的取值等待才放开；QoL 的 AWAIT 轮询屏
     * 会在轮询前重印自己的按钮，因此仍能正常回落到帧快照。
     */
    fun idleOptions(): List<ConsoleOption> =
        if (idleOptionsHeld) emptyList() else publishedOptions()

    /**
     * WAIT 系页面的稳定等待态：离开等待继续打印到下一个等待之间仍保持 true，
     * 避免「继续」脚钮/提示在连续口上页之间每帧闪一下。新的按钮页或取值等待会解除。
     */
    fun awaitingAnyKeyPage(awaitingNow: Boolean): Boolean = awaitingNow || anyKeyPageHeld

    /**
     * 最近一次等待请求（[noteInputWait] 的入参原样保留）。null = 本会话还没进入过等待。
     *
     * 供语义拦截装置装配页面（HYB-1）：等待形态决定这一页收不收值、超时推不推进，
     * 界面据此决定控件可点性。**不**参与任何原版语义，也没有第二个写入点。
     */
    fun currentWait(): InputRequest? = waitRequest

    /**
     * 输入等待入口：按原版 `EmueraConsole.newGeneration()` 推进按钮世代，并冻结可点集合。
     *
     * 口径逐条对：
     * - 按钮对象在**打印时**盖 `generation = newButtonGeneration` 并 `updateGeneration()`
     *   （`ConsoleButtonString.cs:91-138` 的构造 + `EmueraConsole.cs:770-774`）。
     * - 等待入口先跑 `PrintFlush(force:false)`（`EmueraConsole.cs:1094→:1107`），再跑
     *   `newGeneration()`（`:783-823`）：脚本行身份变了且本页没印按钮 ⇒ `lastButtonGeneration`
     *   前移，旧页按钮作废；同一条脚本行重试 ⇒ 世代不动，旧按钮仍是本页。
     * - 非取值等待（WAIT/ENTER/ANY/VOID/鼠标原始键）在原版 `NeedValue == false` 时
     *   `newGeneration()` **直接返回**（`:785-788`），世代完全不动；UI 快照清空。
     *
     * 可点集合 = 全部现存显示行 + 浮岛的按钮里 `generation == lastButtonGeneration` 的那些，
     * 与 `SelectedString` 的命中判据一致（`EmueraConsole.cs:2439`、`:2456`）；不再按
     * 「上一次等待之后的新行」切页，也不再按 `[N]` 的前缀形态猜。
     */
    override fun noteInputWait(request: InputRequest) {
        // 语义页数据源：等待请求原样留档（HYB-1）。放在方法最前——本方法有早退分支
        // （非取值等待），而语义页同样需要知道「这一页在等回车」。
        waitRequest = request
        // 原版进入等待前 RunEmueraProgram 会 PrintFlush(force: false)（EmueraConsole.cs:1094→:1107）：
        // 没有以换行收尾的 PRINTN 段、以及 `HTML_PRINT …, 1`（追加到打印缓冲的按钮段）
        // 都在这一刻上屏。不补这一下，标题页那个 `<div>…<button value='4'>五子棋</button></div>`
        // 会永远留在缓冲里 —— 屏上没有、右侧栏也没有，而原版是可见可点的。
        flushPending(force = false)
        val valueWait = request.form == InputRequest.RequestForm.VALUE ||
            request.form == InputRequest.RequestForm.ANY_VALUE
        if (!valueWait) {
            // NeedValue == false：原版 newGeneration 直接返回，世代原样保留。
            anyKeyPageHeld = true
            idleOptionsHeld = true
            optionSnapshot = emptyList()
            publishOptionsIfDirty()
            fireFramePublished()
            return
        }
        anyKeyPageHeld = false
        idleOptionsHeld = false
        newGeneration(request)
        optionSnapshot = collectClickableOptions(request)
        // 上面这次 flush 可能刚落下一批按钮，而它发生在 publishFrame 之后（见
        // [publishOptionsIfDirty] 的 KDoc）：帧口径快照在这里补一次，且必须放在
        // [newGeneration] 之后 —— 世代已定，收集到的才是玩家眼前这一屏的可点集合。
        publishOptionsIfDirty()
        // 输入等待点的「DoEvents 时刻」（PLAY-INPUT-LATE）：此刻行表已 flush、按钮世代已定、
        // 帧口径选项快照已换新 —— 宿主在这里回放执行期滞留的入力，用的就是**当刻**版面
        // （原版脚本跑到 WaitInput 时消息泵取消息并命中，EmueraConsole.cs:1040-1082）。
        // 必须排在 publishFrame 之后、waitInput 阻塞之前：早一步 Option 集还是上一页的。
        fireFramePublished()
    }

    /**
     * 原版 `newGeneration()`（EmueraConsole.cs:783-823）的逐句移植。
     *
     * [request] 的 `scriptLine` 是 `process.getCurrentLine` 的身份位；`-1`（宿主未接线）
     * 时退回行水位 [lineSerial] —— 只影响「脚本没打印却换了等待语句」这一种边角。
     * 生产端自 AUD-b5-linestamp 起恒交**非负** token（函数单调 id + pc 打包，见
     * `core/proc/LineIdentityIds`）：旧打包把 `String.hashCode` 的符号位带进来，负 hash
     * 键的 token 会落进下面这个 `>= 0L` 的「已接线」判据之外，身份位静默退化成行水位。
     */
    private fun newGeneration(request: InputRequest) {
        val currentLine = if (request.scriptLine >= 0L) request.scriptLine else lineSerial
        if (!updatedGeneration && currentLine != lastInputLine) {
            moveLastButtonGeneration(newButtonGeneration)
        } else {
            updatedGeneration = false
        }
        lastInputLine = currentLine
        // 原版 switch 按 inputReq.InputType 分支：IntValue/IntButton → INT 支；
        // StrValue/AnyValue/StrButton → STR 支（EmueraConsole.cs:798-824）。
        // 本移植把裸 INPUT 构造成 type=INT + form=ANY_VALUE（交付侧按解析写 RESULT
        // 或 RESULTS，见 QueueInputSink 的 ANY_VALUE 行），世代侧必须按原版口径把
        // ANY_VALUE 归 STR 支 —— 否则每个裸 INPUT 都把 lastButtonIsInput 置 true，
        // 与原版（置 false）反向，后续失配态等待的旧页按钮生死判定随之错位。
        val intBranch = request.type == InputRequest.InputType.INT &&
            request.form != InputRequest.RequestForm.ANY_VALUE
        when {
            intBranch -> {
                if (lastButtonGeneration == newButtonGeneration) {
                    newButtonGeneration++
                } else if (!lastButtonIsInput) {
                    moveLastButtonGeneration(newButtonGeneration)
                }
                lastButtonIsInput = true
            }
            else -> {
                if (lastButtonGeneration == newButtonGeneration) {
                    newButtonGeneration++
                } else if (lastButtonIsInput) {
                    moveLastButtonGeneration(newButtonGeneration)
                }
                lastButtonIsInput = false
            }
        }
    }

    /**
     * 按钮对象的世代登记（原版 `ConsoleButtonString` 构造 + `UpdateGeneration()`）：
     * 返回本次创建应盖的世代，并把 `lastButtonGeneration` 对齐到它、置脏。
     */
    private fun stampButtonGeneration(): Long {
        // 新一页按钮已打印：解除非取值等待对右栏兜底与「继续」脚钮的锁定。
        anyKeyPageHeld = false
        idleOptionsHeld = false
        val generation = newButtonGeneration
        moveLastButtonGeneration(generation)
        updatedGeneration = true
        return generation
    }

    /**
     * [lastButtonGeneration] 的唯一写口：世代前移**同时**把帧口径选项快照置脏。
     *
     * ## 为什么必须在这里置脏（真机 0.2.45 `ABLNAME:900/1150` 簇的根因）
     *
     * 原版没有「缓存一份可点按钮表」这回事：鼠标命中当场读按钮对象的世代
     * （`EmueraConsole.cs:2724`、`:2740` 的 `Generation != lastButtonGeneration` ⇒
     * `continue` / `canSelect = false`），选中态在 `:1823` 再判一次，
     * `IntButton`/`StrButton` 提交时 `:1188`/`:1246` 第三次判。三处判的都是**当下**的
     * [lastButtonGeneration]，所以世代一前移，上一页按钮当场全部不可点，与它们是否还
     * 留在 `displayLineList` 的滚屏历史里无关。
     *
     * 移植侧把可点集合提前算成 [frameOptions] 快照（[publishedOptions]），而快照只在
     * [publishOptionsIfDirty] 里按 [optionsDirty] 重算。[publishFrame] 通常先于
     * [noteInputWait] 到达：那一帧按**旧**世代算出快照并清了脏，随后 [newGeneration]
     * 前移世代却不置脏 ⇒ [publishedOptions] 里留着整批已作废的旧按钮，壳层的世代闸
     * `GameHost.isCurrentGeneration` 于是一路放行。真机现场就是能力编辑子菜单屏上
     * 仍留着主设定菜单的 `[2000] 能力编辑` / `[2500] 种族编辑`，玩家点下去，值落进
     * 子菜单的 `INPUT`，经 `CUSTOM_ABL` 的 `(ARG-200)/2` 变成 `ABLNAME:900/1150`。
     *
     * 置脏后，[noteInputWait] 收尾那次 [publishOptionsIfDirty] 会按**新**世代重算
     * [frameOptions]，与同一入口的 [optionSnapshot] 同源同刻；[publishFrame] 边界也
     * 照常消费。不新增读侧口径、不引入跨线程读：本方法只在 VM 线程调用，
     * [optionsDirty] 的既有读点也全在 VM 线程。
     */
    private fun moveLastButtonGeneration(to: Long) {
        if (lastButtonGeneration == to) return
        lastButtonGeneration = to
        optionsDirty = true
    }

    /**
     * `console.updatedGeneration = true`（`Process.cs:2433` 等八处同款**字段直写**；
     * 字段本体 `EmueraConsole.cs:106` 公共字段）—— **只置脏，不动 [lastButtonGeneration]**。
     *
     * 与原版 `UpdateGeneration()`（`EmueraConsole.cs:770-774`，移植侧 [stampButtonGeneration]）
     * 是两个动作，不能混：后者是 `ConsoleButtonString` 构造专用的「盖新世代 + 置脏」，
     * 连 `lastButtonGeneration = newButtonGeneration` 一起做；本方法对应的是 Process 侧
     * 「非法输入 → 重显菜单但**不重印按钮**」路径的直写 —— 效果是下一次等待入口
     * [newGeneration] 的 `!updatedGeneration && 脚本行变了` 判据走 else 支
     * （`EmueraConsole.cs:793-796`），`lastButtonGeneration` 原地不动，屏上旧按钮
     * （Generation 停在上一页）不因脚本行推进而失配（`:789-796` 的真支会把它前移到
     * [newButtonGeneration]，旧页整批作废）。若在本点位误用 UpdateGeneration 语义，
     * 旧按钮照样死 —— 所以本方法**没有**前移半句。
     *
     * 原版同款直写八处（`Process.cs:2196`（标题）、`:2433`（EVENTCOMEND 分支①）、
     * `:2500`（ablupWaitInput）、`:2521`（endCallAblupXX）、`:2651`（shop）、
     * `:2852`/`:2868`/`:2930`），全部是「非法输入 → 重等/重显」形态；移植侧已接五处
     * （`:2433` W8-gen + `:2196`/`:2500`/`:2521`/`:2651` W9，落点
     * `BeginFlow` 的 stepCallEventComEnd/stepOpenning/stepAblupWait/stepAblupCall/
     * stepShopEventBuy）；`:2852`/`:2868`/`:2930` 三处属存读档 UI handler（移植侧
     * 未接管，BeginFlow.step 无对应分派），接管波次随行补（钉在
     * SystemMenuGenerationWiringTest）。
     *
     * 线程口径与既有写点（[stampButtonGeneration]、[newGeneration] 的 `:612`）一致：
     * 仅 VM 线程读写，无 UI 读点，不加锁不加 volatile。
     */
    fun markGenerationUpdated() {
        updatedGeneration = true
    }

    /**
     * 按世代 + 等待类型收集可点选项（原版 `SelectedString` 的判据）。
     *
     * 扫描**全部现存显示行**（含滚出可视区但仍在列表里的行）与浮岛按钮，只保留
     * `generation == lastButtonGeneration` 的按钮；[dedupeOptions] 只把**同一颗源按钮**的
     * 多条重放并成一枚，不同源的按钮即使同值也各占一枚（右侧栏照屏上逐颗列）。
     */
    private fun collectClickableOptions(request: InputRequest): List<ConsoleOption> {
        val out = ArrayList<ConsoleOption>()
        synchronized(displayLines) {
            out.addAll(collectGenerationOptionsLocked())
        }
        return orderOptions(dedupeOptions(out)).filter { ConsoleOptionFilter.accepts(request, it) }
    }

    /**
     * 右侧栏的**显示兜底**：当前世代里所有按钮/HTML 按钮，**不看等待类型**。
     *
     * 为什么需要它：QoL 的地图/外出屏（`qol_MAP.ERB:1033` 的 `AWAIT_UI_INPUT`）用
     * `AWAIT` + `GETKEYTRIGGERED` + `MOUSEB` 轮询，**根本不走 `INPUT`**，`noteInputWait`
     * 的那份快照会停在上一个真正 INPUT 的页面 —— 玩家看到的就是「旧场景按钮还在、
     * 本场景按钮反而没有」。宿主在没有等待方（`QueueInputSink.isAwaiting == false`）时
     * 用本方法兜底；有等待方时仍以 [currentOptions] 的等待过滤为准（WAIT/ENTER 页不放行）。
     *
     * ## 这是**活表**读数，生产消费点请用 [publishedOptions]
     *
     * 本方法直接扫 `displayLines` 的当前内容，锁只保证「单次读是原子的」，**不保证读到的是
     * 完整一帧**：脚本 `CLEARLINE` 之后、重印到一半时来读，拿到的就是残缺集合
     * （动态地图调试屏每 200 ms 整屏重印一次，2026-10-27 真机「按钮数在 9/11/29/32 之间跳」
     * 就是这个读数撞上了重印窗口）。留活表口径是因为 DevTools / `uipreview` 的
     * `/state/chips` 要的正是「引擎此刻认为有什么」，它们不在绘制路径上。
     *
     * 排序是行优先：`(lineSerial, startCol, endCol)` —— 原版按钮的阅读顺序就是显示行顺序，
     * 同一行内按列从左到右。旧实现按收集顺序（每行先 buttons 再 htmlOptions）排，跨行/
     * 混合来源的页面会串序。
     */
    fun displayOptions(): List<ConsoleOption> {
        val out = ArrayList<ConsoleOption>()
        synchronized(displayLines) {
            out.addAll(collectGenerationOptionsLocked())
        }
        return orderOptions(dedupeOptions(out))
    }

    /**
     * **帧一致的**显示兜底：与 [revision] 同一处发布，读到的一定是**当前这一帧**的完整按钮集。
     *
     * 语义是「玩家眼前那一屏有哪些可点」，与 `ConsoleFeed` 交给画布的那份快照同源同刻：
     * 发布点只有让出边界（`publishFrame` / 输入等待 / `REDRAW 1`），而 `CLEARLINE` 与逐行
     * 重印之间的中间态**不会被发布**（`gateDirty` 只记脏）。因此右侧栏的按钮集不会再跟着
     * 重印进度变化 —— 画布显示第 N 帧，栏里就是第 N 帧的按钮。
     *
     * 与 [displayOptions] 的分工：那个是活表（DevTools / 预览要「此刻」），本方法是帧口径
     * （壳层要「屏上」）。**生产壳层（`GameHost.currentOptions` / `isCurrentGeneration`）
     * 一律用本方法**，用活表会在重印窗口里读到残缺集合。
     *
     * `frameGateEnabled == false`（「一屏一帧」关掉）时退回活表：那时连画布都是逐条发布的，
     * 再给栏加一层帧口径只会让两者对不上。
     *
     * 读侧是 UI 线程，不经锁（[frameOptions] 是 `@Volatile` 的单次引用发布，发布后不再改动）。
     */
    fun publishedOptions(): List<ConsoleOption> =
        if (frameGateEnabled) frameOptions else displayOptions()

    /**
     * 一次按钮命中的世代判据：这个值是不是**当前世代**里某颗可点按钮的提交值。
     *
     * 判据落在控制台（世代字段的唯一持有者）而不是壳层，对应原版
     * `EmueraConsole.cs:2724`/`:2740` 的 `button.Generation != lastButtonGeneration`
     * ⇒ 不命中；`:1823` 的 `selectingButton` 失效；以及 `:1188`/`:1246` 在
     * `IntButton`/`StrButton` 提交时按世代反查按钮。
     *
     * **没有「当前页没有按钮就一律放行」的兜底**：原版在 `pointingStrings` 里逐颗
     * `continue`，一颗当前世代按钮都没有时 `canSelect = false`，点空白只会走到
     * `PressEnterKey` 那条路（`MainWindow.cs:806-820`），绝不会把某个旧世代按钮的值
     * 当成输入交出去。旧实现 `options.isEmpty() || ...` 的短路正是 0.2.45 那批
     * 「上一屏按钮值串进下一屏 INPUT」还能通过的最后一扇门。
     *
     * [publishedOptions] 已由 [moveLastButtonGeneration] 保证随世代前移重算，
     * 因此这里读到的快照与 `noteInputWait` 冻结的 [optionSnapshot] 同世代。
     */
    fun isCurrentGeneration(value: String): Boolean =
        publishedOptions().any { it.submitValue == value }

    /** 锁内枚举当前世代（`lastButtonGeneration`）的全部按钮与浮岛按钮。 */
    private fun collectGenerationOptionsLocked(): List<ConsoleOption> {
        val out = ArrayList<ConsoleOption>()
        val gen = lastButtonGeneration
        for (line in displayLines) {
            for (b in line.buttons) {
                if (b.generation != gen) continue
                out.add(
                    toOption(
                        rawLabel = b.label,
                        value = b.value,
                        origin = b.origin,
                        lineSerial = line.serial,
                        startCol = b.startCol,
                        endCol = b.endCol,
                        generation = b.generation,
                        groupId = b.groupId,
                        colorRgb = b.colorRgb,
                    ),
                )
            }
            for (h in line.htmlOptions) {
                if (h.generation != gen) continue
                out.add(
                    toOption(
                        rawLabel = h.label,
                        value = h.value,
                        origin = OptionOrigin.HTML,
                        lineSerial = line.serial,
                        startCol = h.startCol,
                        endCol = h.endCol,
                        generation = h.generation,
                        groupId = h.groupId,
                        colorRgb = h.colorRgb,
                    ),
                )
            }
        }
        // 浮岛是覆盖层，不在正文行序里；放在最后（同一 position 内按值稳定）。
        for (h in islandOptions) {
            if (h.generation != gen) continue
            out.add(
                toOption(
                    rawLabel = h.label,
                    value = h.value,
                    origin = OptionOrigin.HTML,
                    lineSerial = Long.MAX_VALUE,
                    startCol = 0,
                    endCol = 0,
                    generation = h.generation,
                    groupId = h.groupId,
                    colorRgb = h.colorRgb,
                ),
            )
        }
        return out
    }

    /**
     * 一颗按钮 → 右侧栏的一条候选：显示名、序号徽标与「屏上自带编号」在这里一次算完
     * （三份读数的口径见 [describeOption]）。
     */
    @Suppress("LongParameterList")
    private fun toOption(
        rawLabel: String,
        value: Any,
        origin: OptionOrigin,
        lineSerial: Long,
        startCol: Int,
        endCol: Int,
        generation: Long,
        groupId: Int,
        colorRgb: Int?,
    ): ConsoleOption {
        val shown = describeOption(rawLabel, value)
        // 颜色对两类按钮都保留：普通文字按钮也能带底色；visual 只决定它是不是色块，
        // 不能让普通彩色按钮混进调色板识别。UI/精简过滤都只读 visual。
        val swatch = colorRgb != null && isColorBlockLabel(shown.label)
        return ConsoleOption(
            value = value,
            label = shown.label,
            origin = origin,
            lineSerial = lineSerial,
            startCol = startCol,
            endCol = endCol,
            generation = generation,
            ordinal = shown.ordinal,
            groupId = groupId,
            printsOwnNumber = shown.printsOwnNumber,
            colorRgb = colorRgb,
            visual = if (swatch) OptionVisual.COLOR_SWATCH else OptionVisual.TEXT,
        )
    }

    /** 行优先排序：显示行 → 行内起始列 → 结束列 → 值（仅作稳定兜底）。 */
    private fun orderOptions(options: List<ConsoleOption>): List<ConsoleOption> = options.sortedWith(
        compareBy<ConsoleOption>({ it.lineSerial }, { it.startCol }, { it.endCol }, { it.value.toString() }),
    )

    /**
     * 右侧栏的**呈现合并**：同一颗源按钮（[ConsoleOption.groupId] 相同）折行或跨 `<br>` 重放
     * 出来的几条留一条，其余原样保留。
     *
     * 键**不是 `value`**。旧口径按 value 先到先得，把「同屏两颗编号不同、值却相同」的按钮
     * 吞掉一枚 —— 地图格子的「2」与同屏菜单的「2」就是这样丢的（2026-10-29 玩家反馈：
     * 排在最底下那枚识别不到）。原版这两条是两份 `ConsoleButtonString`
     * （`PrintStringBuffer.cs:103-123` 每次 `AppendButton` 都新建一条；`ConsoleDisplayLine.cs:18,28`
     * 的 `buttons` 数组各占一格），点哪颗提交哪颗的值，屏上也各画一处 ⇒ 栏里也该各列一枚；
     * 渲染层的命中表本来就是按源身份合并的（`ButtonLayer.attach` 的 `sameSource`），
     * 本方法只是把右侧栏对齐到同一口径。
     *
     * [ID_UNKNOWN]（手工构造、身份未知）不参与合并：宁可多列一枚，不能把两颗按钮并成一颗。
     *
     * 顺序保留打印顺序（与屏幕阅读顺序一致），不做数值排序；保留的那一条由
     * [ConsoleOptionFilter.prefer] 决定（同源的分片里挑有标签的那条）。
     */
    private fun dedupeOptions(options: List<ConsoleOption>): List<ConsoleOption> {
        val out = ArrayList<ConsoleOption>(options.size)
        val index = HashMap<Int, Int>(options.size * 2)
        for (option in options) {
            if (option.groupId == ID_UNKNOWN) {
                out.add(option)
                continue
            }
            val at = index[option.groupId]
            if (at == null) {
                index[option.groupId] = out.size
                out.add(option)
            } else {
                val existing = out[at]
                val chosen = if (ConsoleOptionFilter.prefer(existing, option)) option else existing
                // 同源重放的分片可能各自只带一半信息：有标签的那片没有颜色、有颜色的那片
                // 标签为空（HTML `<br>` / 图形按钮）。呈现层要的是合并后的那一枚，
                // 不能因为「代表」换了就把颜色丢掉。
                out[at] = chosen.copy(
                    label = chosen.label.ifEmpty { existing.label.ifEmpty { option.label } },
                    colorRgb = existing.colorRgb ?: option.colorRgb,
                    visual = if (existing.isColorSwatch || option.isColorSwatch) {
                        OptionVisual.COLOR_SWATCH
                    } else {
                        OptionVisual.TEXT
                    },
                )
            }
        }
        return out
    }

    /**
     * 一颗按钮出快照时的显示读数（右侧栏唯一取用的三份口径，同一处算完，不再各剥各的）。
     *
     * @property label 显示名：去 HTML 标签/实体、折空白。**行首 `[N]` 前缀只在它等于按钮自己的
     *   提交值、且这个值能当徽标（0..999）时剥掉**（序号由 [ordinal] 单独显示）。
     *   对不上值时必须原样保留：地图/据点列表的按钮常印 `[27]` 而提交值是 `227`
     *   （`MAIN_MAP*100+LOCAL`，`DRAW_MAP.ERB:467`），剥掉前缀再拿 value 当徽标，
     *   玩家会看到屏上是 `27`、栏里却写 `227`，误以为值被改写。前缀只用于显示，
     *   提交值始终是 `ConsoleOption.value`（`submitValue`）。
     * @property ordinal 序号徽标：仅当提交值是 0..999 且（标签前缀与它一致，或标签根本没有前缀）
     *   时非 null。标签 `[27]` + 值 `227` ⇒ null（不把 227 冒充成 27，也让标签原文的 `[27]` 留着）；
     *   `[27]` + `27` ⇒ 27；无前缀 + `27` ⇒ 27；`[2000]` + `2000` ⇒ null（徽标不显示大数值，
     *   前缀就是屏上唯一的编号，所以 [label] 里保留原文）。
     * @property printsOwnNumber **屏上这颗按钮自己印了编号**：标签开头的 `[N]` 与提交值一致
     *   （`[100] - 睁开眼睛`、`[400] - OPTION` 都是这一形）。编号超出 0..999 时不剥前缀，
     *   但这件事照样成立（`[2000] 能力编辑`）。编号印在末尾（`移动[400]`）时这里是 false ——
     *   那份信息还在 [label] 里，显示层要两种形态一起判时见
     *   `com.kotera.port.render.view.LeanOptionFilter`。
     */
    private class OptionLabel(val label: String, val ordinal: Int?, val printsOwnNumber: Boolean)

    private fun describeOption(raw: String, value: Any?): OptionLabel {
        val text = if (raw.isEmpty()) "" else collapseOptionLabel(raw)
        val prefix = ordinalPrefixOf(text)
        val badge = (value as? Long)?.takeIf { it in 0..999 }?.toInt()
        val stripped = prefix != null && badge != null && prefix == badge
        return OptionLabel(
            label = if (stripped) text.replace(ORDINAL_PREFIX_REGEX, "").trim() else text,
            ordinal = if (badge != null && (prefix == null || prefix == badge)) badge else null,
            printsOwnNumber = prefix != null && value is Long && prefix.toLong() == value,
        )
    }

    /** 标签原文的显示形态：去 HTML 标签/实体、把连续空白折成一个半角空格。 */
    private fun collapseOptionLabel(raw: String): String = htmlUnescapeEntities(raw)
        .replace(HTML_TAG_REGEX, " ")
        .replace(WHITESPACE_REGEX, " ")
        .trim()

    /** 行首 `[N]` 的数字（`[ 12]` 也认）；没有返回 null。 */
    private fun ordinalPrefixOf(text: String): Int? =
        ORDINAL_PREFIX_NUMBER_REGEX.find(text)?.groupValues?.get(1)?.toIntOrNull()

    /**
     * 单行的段定位视图：按列顺序给出每段的起始列与占格数。
     *
     * 宽度一律经 [CellWidth]（与折行、按钮列同一坐标系）；HTML 段按剥标签后的可见文本计宽，
     * 与折行时的估算同源（同一把 [CellWidth.visibleHtmlCells]，FONT-MEASURE A3 收口后
     * 脚本像素量宽另走宿主 `measureTextRun` 串级，格坐标系不与其混用）。
     */
    fun segmentsOf(line: DisplayLine): List<PlacedSegment> {
        val out = ArrayList<PlacedSegment>(line.segments.size)
        var col = 0
        for (seg in line.segments) {
            val w = segmentWidth(seg)
            out.add(PlacedSegment(col, w, seg))
            col += w
        }
        return out
    }

    /**
     * 日志回放文本行：跳过临时行，其余按段顺序拼接。
     *
     * 口径 = 原版 `GetLog` 的文本流（临时行不进日志，EmueraConsole.cs:3053-3056 的
     * temporary 行只用于屏幕显示）；未 flush 的打印缓冲不在结果里（它还没有显示行形态）。
     * 逐字节对拍 golden 时用本方法，不要用 [lines]（后者含续行标记与样式）。
     *
     * 注意 [Kind.HTML] 段在这里保留**原文**（含标签）——本方法是渲染层的行文本口径。
     * 唯一例外是被自动按钮吞掉的 HTML 段（`[...]` 跨过它时落成 [Kind.BUTTON] 的可见文本，
     * 见 [splitCrossNode] 的 TODO(verify)），那种行的本方法给出的是可见文本。
     * 需要「PC 日志里 HTML 行的可见文本」时调用方自己走 [htmlVisibleText]（CONSOLE-2
     * 的 E2E 对拍口径即如此，标签剥离规则只有一份，见该函数 KDoc）。
     */
    // filter/map 同样走迭代器遍历 displayLines，与 toList 一样要在锁内完成快照。
    fun loggedLines(): List<String> =
        synchronized(displayLines) { displayLines.filterNot { it.isTemporary }.map { textOf(it) } }

    /** 显示行的纯文本：各段文本顺序拼接（对应 ConsoleDisplayLine.ToString()，:127-140）。 */
    fun textOf(line: DisplayLine): String = line.segments.joinToString("") { it.text }

    /**
     * 打印中缓冲的弹出侧（HTML_POPPRINTINGSTR 的数据源）。
     *
     * 原版 `EmueraConsole.PopDisplayingLines`（EmueraConsole.cs:3578-3588），方法体只有四句：
     * `!Enabled` → null（:3580-3583）、`printBuffer.IsEmpty` → null（:3584-3587）、
     * `return printBuffer.Flush(stringMeasure, force_temporary)`（:3588）。逐条对拍：
     * 1. **返回哪些行** = 这一次 `Flush` 排出来的全部显示行（PrintStringBuffer.cs:179-186 →
     *    `ButtonsToDisplayLines` :196-266），即「弹出之前还没落行的全部内容」；
     *    缓冲空 → 原版返回 null、函数侧转成 ""（FunctionMethodCreator.cs:6123-6127），
     *    本方法返回空表 —— 同一件事的两种表示。
     * 2. **顺序** = 自上而下、自左而右的显示顺序（`ButtonsToDisplayLines` 按按钮表顺序填
     *    `list2`、满行才 `list.Add`（:207-251），最后追加残行 :259-262），
     *    与 [flushPending] 的 `buildRows` 同序；首行 `isLogicalLine=true`、其余折行 false
     *    （:206 `firstLine = !subDiv`、:242、:261）。
     * 3. **弹出后缓冲里剩什么** = 什么都不剩：`Flush` 末尾 `clearBuffer()`（:184 → :273-278
     *    清 builder/m_stringList/m_buttonList）⇒ [printingBufferEmpty] 变 true，
     *    且 `isLastLineEnd` **不**被清（:24 只在下次 Append 时更新，:68）。
     * 4. 返回的行**不进** displayLineList：方法体没有 `addRangeDisplayLine`
     *    （换行路径 `NewLine`→`PrintFlush` 的 :3335 → :3375-3385，**落列表那一句是 :3384**；
     *    HTML 路径 :3221-3224 同样显式进列表）⇒ 这几行不上屏、不进日志、
     *    不算 LINECOUNT，后续 GETDISPLAYLINE / CONSOLELINE 也看不到它们。
     *    M4-N n-hostconsole 落地这一条：本方法走 [flushPending] 的
     *    `commitToDisplayList = false` 分支（只排版、不落列表、不动 [revision]）。
     *    **排版口径与提交路径完全同源**（同一个 [buildRows]，折行、`isLogicalLine`、
     *    按钮拆分与 [buttonWrap] 一并生效），去掉的只有落列表那一步 ——
     *    见 `ConsolePopDisplayTest` 里钉折行的那条用例。
     *    与之配对的旧断言在 `e2e/ProductionConsoleSinkTest`（非本路文件面），见回执「需组长接线」。
     *
     * 与 [flushPending] 的 force 分支不同，这里**不补空格**：原版只在
     * `PrintFlush(force:true)`（NewLine 路径，:3375-3385）时空缓冲补一个空格，
     * PopDisplayingLines 走的是 `IsEmpty` 早退。
     *
     * 三条**账面差异**（本层不可观测，登记而不硬造实现）：
     * - 原版方法体第一句是 `if (!Enabled) return null`（:3580-3583）。移植侧没有「控制台未启用」
     *   这一态（宿主不接控制台时 `BuiltinHost.popPrintingLines` 直接 null → 函数抛 CodeEE），
     *   故不建模。TODO(verify)：`Enabled` 的写点属 UI 侧，不在 core 层。
     * - 原版把 `force_temporary` 当 Flush 的 temporary 实参传下去（:3588），弹出的行因此可能
     *   带 `IsTemporary=true`。`force_temporary` 只在 ERB 重载路径被写 true
     *   （EmueraConsole.cs:2672-2674、:2723-2725、:2775-2777），ERB 语句无法触达，
     *   故本方法恒按 temporary=false。
     * - 原版折行产出的**非末行** `IsLineEnd` 是构造函数缺省 true（ConsoleDisplayLine.cs:16、:32-48，
     *   `Flush` 只改写末行 :183），本类非末行恒 false（见 [lineCount] KDoc 的同一条已登记偏差）。
     *   弹出的行不进 `displayLineList`，而唯一消费者 `HtmlManager.DisplayLine2Html`
     *   （HtmlManager.cs:381-484）不读 IsLineEnd ⇒ 该差值在原版不可观测，这里也不改形状。
     *
     * 字段侧：本方法交出的是完整 [DisplayLine]（段文本 + 前景/样式位/字体名 + [Button] 列区间 +
     * 对齐 + 逻辑行标记），原版 `ConsoleDisplayLine` 的 `LineNo`（:10，进列表时才填）与
     * `bitmapCacheEnabled`（:24）在原版这条路径上本就是 -1/false，移植侧不存在。
     * `ConsoleButtonString.Title`（tooltip）与 `PointXisLocked`/`RelativePointX`
     * （HtmlManager.cs:414-443 会写成 `title='…'` / `pos='…'`）**不在本类落字段**：
     * 两个属性只随 HTML 段原文往返（`printHtml` 存原文、`consolePrintedLine` 只剥行级
     * p/nobr 外壳 ⇒ `title`/`pos` 逐字节保留，往返钉板 `HtmlPopTooltipPosTest`）；原版
     * `DisplayLine2Html` 对 `title`/`pos` 的写出条件（:416-442，Title 非空 / PointXisLocked）
     * 与 PRINTBUTTON 侧「两字段恒缺省」的判性同此（ConsoleButtonString 三个构造都不设）。
     * 语料 4 个调用点（`ERB/BODY_INFO/PRINT_STATE_BODYGRAPH.ERB:89`、
     * `ERB/fromEN/Custom_Commands/Add_Custom_Commands.ERB:69`、`ERB/fromEN/MISC.ERB:168`、
     * `:1323`）弹出的都是 PRINTBUTTON 内容 ⇒ PC 上同样不带这两属性。
     * 消费侧（2026-11-06 FONT-MEASURE F3 收口）：`title` 已接 Android 长按浮窗
     * （render `HtmlRunFlatten` 的 `TextRun.tooltip` → `ButtonLayer.tooltip` →
     * `CanvasConsoleView.tooltipAt` → ShellUi `ButtonTooltipOverlay`；平台对应物偏离 =
     * 长按代替 hover，ADR-005 在册）；`pos` 的显示期绝对定位（原版 `LockPointX` 的
     * `PointX = rel_px * FontSize / 100`，ConsoleButtonString.cs:157-162 + 折行游标接力
     * PrintStringBuffer.cs:393-411）**渲染层已实现**（POS-WIRE，`render/.../HtmlRunFlatten.kt`
     * 的 `padForPos` / `posTargetCells`，verify-notes §16.6 记收口）—— 本段旧文案「未消费、
     * 需组长接线」已过时（审计 2026-11-06 复核）。core 侧与它的唯一差异是
     * [DisplayLine.htmlOptions] 的绝对列不含 `pos` 偏移（行内相对序由累加 col 保持，
     * 右侧栏排序不受影响；语料活命中 1 处 = `カラム機能.ERB:169` 的
     * `<nonbutton pos='N'><img>`，该串无按钮）。
     */
    fun popDisplayingLines(): List<DisplayLine> =
        if (pending.isEmpty()) emptyList() else flushPending(force = false, commitToDisplayList = false)

    /**
     * HTML 原文的**可见文本**：去标签 + 还原实体引用。
     *
     * 为什么本类要带这一份：[Kind.HTML] 段在本类里存的是**原文**（含标签，供 M4 渲染层
     * 消费），而原版的显示行文本里根本没有标签——`HtmlManager.Html2DisplayLine`
     * （HtmlManager.cs:517-561）在打印期就把标签解析成样式片段，文本片段逐个过
     * `Unescape`（:558 与 :744-834），所以 `ConsoleDisplayLine.ToString()`
     * （ConsoleDisplayLine.cs:127-140）得到的是纯可见文本。要复刻「日志里的 HTML 行」，
     * 规则必须与 `Html2PlainText`（:714-717 = 去标签 + Unescape）同源。
     *
     * 去标签用**同款正则** `\<[^<]*\>`（:716）；实体表取原版 Unescape 的六项
     * （nbsp/amp/gt/lt/quot/apos，名字大小写不敏感，:776-799）加数字引用
     * `&#123;` / `&#x7B;`（:801-832，原版范围 0..65535）。
     *
     * TODO(verify)：原版对畸形实体（`&` 找不到 `;`、`&;`、非内置名且非 `#` 开头、
     * 超范围）在**打印期**抛 CodeEE（HtmlManager.cs:773-780、:801-831）；本方法发生在
     * **读取期**，按保守口径原样保留那段文本而不是抛错——抛错的位置与原版不一致
     * （原版是 HTML_PRINT 语句失败，这里是日志读取失败）。语料/golden 里没有畸形实体，
     * 需要时再把解析前移进 [printHtml] 并按原版抛。
     *
     * 原版 `<br>` 会断行（一次 Html2DisplayLine 产多条显示行）：直印路径的切行在
     * [splitHtmlLines] 做（GFX-03），到本函数的串都是**切后的单行原文**（br 已剥除），
     * 不需要插换行符；option=true 的缓冲段仍含 br 原文，跨节点拼串时按本口径吃掉。
     */
    fun htmlVisibleText(html: String): String = htmlUnescapeEntities(HTML_TAG_REGEX.replace(html, ""))

    /**
     * 从一段**已确认是 HTML** 的原文里抽 `<button value=…>标签</button>`。
     *
     * 这是引擎侧选项接口的 HTML 来源，不是对普通正文跑正则：
     * - 调用点只有 [printHtml]（`HTML_PRINT` / `HTML_PRINT_ISLAND`，节点种类在
     *   [DisplayLine.segments] 里已经标成 [Kind.HTML]）；
     * - 值保留原版类型分派：纯十进制落 `Long`，其余落 `String`（与
     *   `HtmlRunFlatten` 的 `toLongOrNull() ?: string` 同口径，见 HtmlRunFlatten.kt:427-437）；
     * - 标签只取按钮正文（去 HTML 标签、折空白），不把 HTML 源码当按钮名；**实体不在这里还原**
     *   （还原由 [describeOption] 在出快照时做一次，避免读取期二次还原）。
     *
     * 几何不在这里算：命中区仍由渲染层 `HtmlRunFlatten` + `ButtonLayer` 负责。本方法只回答
     * 「这一页真正存在哪些 HTML 按钮」，供 [currentOptions] 使用。
     *
     * @param sources 本行原文里**已经认识的** `<button>` 开标签（`开标签原文 → 源按钮编号`），
     *   由 [splitHtmlLines] 发出：一颗按钮跨 `<br>` 时，行尾补的闭合与下一行行首重放的**是同一段
     *   开标签原文**，靠原文认回来 ⇒ 两行抽到的 [HtmlOption.groupId] 相同，右侧栏并成一枚
     *   （口径同 `HtmlManager.cs:841-852` 的 `HtmlAnalzeState.CurrentButtonTag` 串级延续）。
     *   按原文匹配、匹配一次即摘走，所以同一段原文在一行里出现两次（两颗同值按钮）也会
     *   各拿一个编号；对不上号的（原文之外的畸形 HTML）现发一个新号 = 当作另一颗按钮，
     *   绝不误并。不传（`option=true` 缓冲段、浮岛）即每次出现都是新源。
     */
    private fun extractHtmlOptions(
        html: String,
        clear: ClearButtonScan = ClearButtonScan(false),
        sources: List<Pair<String, Int>> = emptyList(),
    ): List<HtmlOption> {
        if (html.isEmpty()) return emptyList()
        // 注释里的 `<button>` 不是按钮；先剥注释再找开闭标签，避免把注释掉的旧面板翻出来。
        val src = HTML_COMMENT_REGEX.replace(html, "")
        // `<clearbutton>` 区间要先扫（即便本行没有 button 也要把串级状态交下去）。
        val cleared = clearedRanges(src, clear)
        if (!src.contains("<button", ignoreCase = true)) return emptyList()
        val out = ArrayList<HtmlOption>()
        // 前缀字色**单趟**建表：旧实现对每颗按钮都从下标 0 重扫一遍（O(颗数 × 串长)），
        // 2026-11-20 真机 ANR 的 UI 线程栈顶就停在 `Character.isWhitespace` —— 正是这类
        // 逐字符重扫叠出来的。建表 O(串长)，查询 O(log 标签数)，每颗按钮只剩常数开销。
        val fontColors = enclosingFontColors(src)
        val pending = sources.toMutableList()
        var pos = 0
        // 列号累加：`measuredEnd` 之前的可见文本已经折进 `col`，下一个按钮只需补上
        // 「上一颗按钮闭标签之后到本颗开标签之前」这段间隔的宽度。旧实现对每颗按钮
        // 从下标 0 重算整段前缀（一屏几十颗按钮时是 O(颗数 × 串长²)），既慢又没必要。
        var measuredEnd = 0
        var col = 0
        while (pos < src.length) {
            val open = src.indexOf("<button", pos, ignoreCase = true)
            if (open < 0) break
            // `<buttonX>` 不是按钮标签；标签名后必须是空白、`>` 或 `/`。
            val nameEnd = open + "<button".length
            if (nameEnd < src.length && !isTagBoundary(src[nameEnd])) {
                pos = nameEnd
                continue
            }
            val openEnd = findTagEnd(src, nameEnd)
            if (openEnd < 0) break
            val close = src.indexOf("</button", openEnd + 1, ignoreCase = true)
            if (close < 0) break
            val closeEnd = findTagEnd(src, close + "</button".length)
            if (closeEnd < 0) break

            // 源编号先认、后筛：`<clearbutton>` 区间内的按钮与缺 `value` 的那几颗同样占掉
            // 「本行文本顺序里的一次出现」，剩下的候选才不会串到隔壁的编号上。
            val groupId = takeHtmlButtonSource(pending, src.substring(open, openEnd + 1))

            // 行内位置：按钮**可见文本**在本行已印内容之后。标签/属性不计宽；
            // `<shape space>` 的像素宽这里不算进前缀（只影响同段里像素偏移后的
            // 排序精度，不影响“同一行内按列升序”这一主判据）。同一 HTML 串里
            // 多个按钮按源序自然递增。
            //
            // 2026-11-06 起改走 [inlineCursor]（与 div 锚点/折行同一把尺）：旧实现按
            // 「可见文本格数」量，把 `<img>` / `<shape space>` 剥成 0（原版是像素宽，
            // ConsoleImagePart.cs:66-82）—— 语料 `GET_BODY_SETS.ERB:115` 的
            // 「`<button>` 包 `<img>`」与 `TITLE.ERB` 的 space 缩进都会让列号偏小。
            col += inlineCursor(src.substring(measuredEnd, open)).cellsX
            val start = col
            // 标签存**未还原实体**的原文：还原交给 [describeOption] 在
            // 出快照时做一次。这里若先还原一次，读取期就还原两次（`&amp;lt;` 会被折成 `<`），
            // 与原版 `Html2DisplayLine` 的**单次** Unescape（HtmlManager.cs:558、:744-834）不符。
            val innerTag = src.substring(openEnd + 1, close)
            val label = innerTag
                .replace(HTML_TAG_REGEX, " ")
                .replace(WHITESPACE_REGEX, " ")
                .trim()
            // 按钮占宽 = 组内节点宽的像素/格累计（原版 `ConsoleButtonString.Width`），
            // 不是「标签剥成空格后的可见文本」—— 按钮里放 `<img>` 时后者只算 1 格。
            val end = start + inlineCursor(innerTag).cellsX
            col = end
            measuredEnd = closeEnd + 1
            pos = closeEnd + 1

            // `<clearbutton>` 打开期间的按钮在原版被降级成非按钮（HtmlManager.cs:1549-1551）。
            // eraTW 的 CLEARLINE 重绘正是靠它作废上一屏格子按钮：地图页的 `<button value='34'>34`
            // 在移动后重印为 `<clearbutton>…<button value='34'>34…</clearbutton>`，正文还在屏上、
            // 但已经不可点。列宽照算（这些字仍占格子），只不登记成选项。
            if (cleared.any { open >= it[0] && open < it[1] }) continue

            val raw = htmlAttribute(src.substring(nameEnd, openEnd), "value") ?: continue
            val valueText = htmlUnescapeEntities(raw).trim()
            if (valueText.isEmpty()) continue
            val value: Any = valueText.toLongOrNull() ?: valueText
            out.add(
                HtmlOption(
                    value,
                    label,
                    startCol = start,
                    endCol = end,
                    groupId = groupId,
                    colorRgb = htmlOptionColorRgb(innerTag) ?: fontColors.at(open),
                ),
            )
        }
        return out
    }

    /**
     * 从本行已认识的开标签集合 [pending] 里按**原文**领一个源按钮编号；领不到就现发一个新编号。
     *
     * 领到一个摘走一个：同一段开标签原文在一行里出现两次，就是屏上两颗不同的按钮
     * （例如 `<button value='2'>` 画地图格子、又画菜单项），必须各拿各的编号，
     * [dedupeOptions] 才不会把它们并掉。匹配失败（属性写法不同、注释/引号造成的错位）
     * 一律当新源：宁可多列一枚，不可误并一颗。
     */
    private fun takeHtmlButtonSource(pending: MutableList<Pair<String, Int>>, openRaw: String): Int {
        val at = pending.indexOfFirst { it.first == openRaw }
        if (at < 0) return nextButtonGroupId++
        return pending.removeAt(at).second
    }

    /**
     * `<clearbutton>` 的区间扫描状态：**跨行串级**。
     *
     * [printHtml] 会把同一段 HTML 按显示行切开，开标签可能落在上一行、闭标签落在下一行
     * （真机 2026-10-27 的地图页重绘就是这样）。原版解析状态同样随行推进
     * （`HtmlManager.cs:1549-1551` 的 `state.FlagClearButton`），所以这里由调用方按行序
     * 把 [inside] 传下去，而不是每行重新开一次。
     */
    private class ClearButtonScan(var inside: Boolean)

    /**
     * 前缀字色索引：[starts] 是 `<font>` 标签**闭合之后**的下标（生效点），[colors] 是同点的当前字色
     * （-1 = 无显式色，查询方折算成 null）。
     *
     * 建一次、查多次：按钮循环按下标升序问色，二分即可。数组不可变，跨线程只读安全。
     */
    private class EnclosingFontColors(private val starts: IntArray, private val colors: IntArray) {
        fun at(before: Int): Int? {
            var lo = 0
            var hi = starts.size - 1
            var hit = -1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                if (starts[mid] <= before) {
                    hit = mid
                    lo = mid + 1
                } else {
                    hi = mid - 1
                }
            }
            if (hit < 0) return null
            return colors[hit].takeIf { it >= 0 }
        }
    }

    /**
     * 本行原文里 `<clearbutton>` 覆盖的区间（源码下标，左闭右开），并把行尾状态写回 [clear]。
     *
     * 只在选项抽取这一侧用：正文照旧绘制（eraTW 重绘的正是同一份字），但区间内的 `<button>`
     * 不算可点 —— 原版在这段里把按钮降级成非按钮（`HtmlManager.cs:1549-1551`），
     * `ButtonStringCreator` 也就不会给它生成可点对象。
     */
    private fun clearedRanges(src: String, clear: ClearButtonScan): List<IntArray> {
        val spans = ArrayList<IntArray>()
        if (clear.inside) spans.add(intArrayOf(0, src.length))
        var pos = 0
        while (true) {
            if (!clear.inside) {
                val open = src.indexOf("<clearbutton", pos, ignoreCase = true)
                if (open < 0) break
                clear.inside = true
                spans.add(intArrayOf(open, src.length))
                pos = open + 1
            } else {
                val close = src.indexOf("</clearbutton", pos, ignoreCase = true)
                if (close < 0) break
                spans[spans.size - 1][1] = close
                clear.inside = false
                pos = close + 1
            }
        }
        return spans
    }

    /** 标签名后的分隔符：`button` / `button value=…` / `button>` / `button/>`。 */
    private fun isTagBoundary(c: Char): Boolean =
        c == '>' || c == '/' || c.isWhitespace() || c == '\u3000'

    /**
     * 从 [from] 起找标签的闭合 `>`，**跳过引号内的 `>`**。
     *
     * 语料里的按钮会把 `<br>` 塞进 `title='…'`（如 `title='初始剧本<br>内容量适中…'`），
     * 早先的 `<button([^>]*)>` 正则会在 title 里的第一个 `>` 处截断，把标题文本当成
     * 按钮正文（真机剧本选择页实测 label 串位）。
     */
    private fun findTagEnd(src: String, from: Int): Int {
        var i = from
        var quote: Char? = null
        while (i < src.length) {
            val c = src[i]
            if (quote != null) {
                if (c == quote) quote = null
            } else if (c == '\'' || c == '"') {
                quote = c
            } else if (c == '>') {
                return i
            }
            i++
        }
        return -1
    }

    /**
     * 从开标签属性串里取属性值（如 [name] = `value`），支持：
     * `value='…'` / `value="…"` / `value=…`、`=` 两侧空白、属性顺序任意。
     *
     * 值内允许出现 `>`（引号包裹），因为 [findTagEnd] 已保证属性串本身在正确的 `>` 处截断。
     */
    private fun htmlAttribute(attrs: String, name: String): String? {
        var i = 0
        while (i < attrs.length) {
            while (i < attrs.length && attrs[i].isWhitespace()) i++
            val keyStart = i
            while (i < attrs.length && !attrs[i].isWhitespace() && attrs[i] != '=') i++
            val key = attrs.substring(keyStart, i)
            while (i < attrs.length && attrs[i].isWhitespace()) i++
            if (i >= attrs.length || attrs[i] != '=') continue
            i++
            while (i < attrs.length && attrs[i].isWhitespace()) i++
            val value: String = if (i < attrs.length && (attrs[i] == '\'' || attrs[i] == '"')) {
                val quote = attrs[i++]
                val start = i
                while (i < attrs.length && attrs[i] != quote) i++
                val v = attrs.substring(start, i)
                if (i < attrs.length) i++
                v
            } else {
                val start = i
                while (i < attrs.length && !attrs[i].isWhitespace()) i++
                attrs.substring(start, i)
            }
            if (key.equals(name, ignoreCase = true)) return value
        }
        return null
    }

    /**
     * HTML 按钮正文里第一个**显式**颜色：`<font color=…>` 优先，其次 `<shape color=…>`。
     *
     * 原版按钮标签本身的属性白名单只有 `value` / `title` / `pos`（`HtmlManager.cs:1476-1557`），
     * 所以按钮颜色只能来自正文样式节点。这里只为右栏的色块提示抽出「这颗按钮看起来是什么色」，
     * 不改渲染层解析：真正的绘制仍由 `HtmlRunFlatten` 按同一段原文处理。
     *
     * 识别的是 HTML 颜色写法中的两种无争议形态：`#RRGGBB`（含 `#0x` 前缀）与
     * [ColorNames] 里的命名色。`transparent` / 系统色 / 畸形值一律返回 null（保持默认外观），
     * 与渲染层的宽容口径一致，不在这里抛 CodeEE。
     */
    @Suppress("CyclomaticComplexMethod", "NestedBlockDepth", "ReturnCount", "ComplexCondition")
    private fun htmlOptionColorRgb(html: String): Int? {
        // 绝大多数按钮正文没有注释：先做一次 `contains` 短路，省掉每颗按钮一次正则替换
        // （`<!--.*?-->` 带 DOT_MATCHES_ALL，无注释时也在整串上跑一遍）。
        val src = if (html.contains("<!--")) HTML_COMMENT_REGEX.replace(html, "") else html
        var pos = 0
        while (pos < src.length) {
            val open = src.indexOf('<', pos)
            if (open < 0) return null
            if (open + 1 >= src.length) return null
            val first = src[open + 1]
            if (first == '/' || first == '!' || first == '?') {
                pos = open + 1
                continue
            }
            var i = open + 1
            while (i < src.length && !src[i].isWhitespace() && src[i] != '>' && src[i] != '/') i++
            val name = src.substring(open + 1, i)
            val end = findTagEnd(src, i)
            if (end < 0) return null
            if (name.equals("font", ignoreCase = true) || name.equals("shape", ignoreCase = true)) {
                htmlAttribute(src.substring(i, end), "color")?.let { raw ->
                    colorRgbOf(raw)?.let { return it }
                }
            }
            pos = end + 1
        }
        return null
    }

    /**
     * 单趟扫出「每个 `<font>` 标签生效点 → 当前字色」的索引，语义与旧的逐按钮前缀扫描逐点一致：
     *
     * - 只认 `<font>` 的嵌套栈，其他标签不改变字色；
     * - 标签**跨过**查询点时不算（旧实现 `end >= before` 就 break）——索引里用 `end + 1`
     *   作生效点、查询取 `<= before`，两边是同一条边界；
     * - 注释里的 `<font>` 不算（旧实现的注释分支整段跳过）；
     * - 闭合标签弹栈、无 `color` 的开标签继承当前色（`:1750-1757` 的既有语义）。
     *
     * 复杂度：建表 O(串长 + 标签数)，查询 O(log 标签数)。旧实现是每颗按钮 O(串长)，
     * 一屏几十颗按钮时是 O(颗数 × 串长)。
     */
    @Suppress("CyclomaticComplexMethod", "NestedBlockDepth", "ReturnCount", "ComplexCondition")
    private fun enclosingFontColors(src: String): EnclosingFontColors {
        // 超长段不建表：颜色只服务右栏色块，缺色不影响可玩性；20 万字符的段本就不该出现，
        // 这里只是防「坏数据把 UI 拖死」的硬闸（宁可少一块色，不许卡一帧）。
        if (src.length > FONT_COLOR_INDEX_MAX_CHARS) return EMPTY_FONT_COLORS
        val starts = ArrayList<Int>()
        val colors = ArrayList<Int>()
        val stack = ArrayList<Int?>()
        var current: Int? = null
        var pos = 0
        while (pos < src.length) {
            val open = src.indexOf('<', pos)
            if (open < 0 || open + 1 >= src.length) break
            if (src.startsWith("<!--", open)) {
                val end = src.indexOf("-->", open + 4)
                pos = if (end < 0) src.length else end + 3
                continue
            }
            val closing = src[open + 1] == '/'
            var i = open + (if (closing) 2 else 1)
            while (i < src.length && !src[i].isWhitespace() && src[i] != '>' && src[i] != '/') i++
            val name = src.substring(open + (if (closing) 2 else 1), i)
            val end = findTagEnd(src, i)
            if (end < 0) break
            if (name.equals("font", ignoreCase = true)) {
                if (closing) {
                    if (stack.isNotEmpty()) stack.removeAt(stack.lastIndex)
                    current = stack.lastOrNull()
                } else {
                    val color = htmlAttribute(src.substring(i, end), "color")?.let(::colorRgbOf)
                    stack.add(color ?: current)
                    current = stack.last()
                }
                starts.add(end + 1)
                colors.add(current ?: -1)
            }
            pos = end + 1
        }
        return EnclosingFontColors(starts.toIntArray(), colors.toIntArray())
    }

    /** HTML `color` 属性 → `0xRRGGBB`；未知色返回 null（只用于显示提示，不参与脚本语义）。 */
    private fun colorRgbOf(raw: String): Int? {
        val text = htmlUnescapeEntities(raw).trim()
        return when {
            text.isEmpty() -> null
            !text.startsWith("#") -> ColorNames.rgb(text)
            else -> {
                var body = text.substring(1)
                if (body.startsWith("0x", ignoreCase = true)) body = body.substring(2)
                body.toLongOrNull(16)?.takeIf { it in 0L..RGB_MAX_VALUE }?.toInt()
            }
        }
    }

    /**
     * 实体还原（`HtmlManager.Unescape`，HtmlManager.cs:744-834 的保守版）：
     * 六项内置名（nbsp/amp/gt/lt/quot/apos，大小写不敏感 :776-799）+ 数字引用
     * `&#123;` / `&#x7B;`（:801-832，原版范围 0..65535）。
     * 认不出的 `&...;` 原样保留（畸形实体在原版是打印期 CodeEE，见 [htmlVisibleText] 的 TODO）。
     */
    private fun htmlUnescapeEntities(s: String): String {
        if (!s.contains('&')) return s
        val out = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val amp = s.indexOf('&', i)
            if (amp < 0) { out.append(s, i, s.length); break }
            out.append(s, i, amp)
            val semi = s.indexOf(';', amp)
            val body = if (semi > amp + 1) s.substring(amp + 1, semi).lowercase() else null
            val rep = body?.let { NAMED_ENTITIES[it] ?: numericEntity(it) }
            if (rep == null) { out.append('&'); i = amp + 1 } else { out.append(rep); i = semi + 1 }
        }
        return out.toString()
    }

    /** `&#123;` / `&#x7B;`（原版范围 0..65535，HtmlManager.cs:817-831）。 */
    private fun numericEntity(ent: String): String? {
        if (!ent.startsWith("#")) return null
        val hex = ent.startsWith("#x")
        val body = if (hex) ent.substring(2) else ent.substring(1)
        val code = body.toIntOrNull(if (hex) 16 else 10) ?: return null
        return if (code in 0..65535) code.toChar().toString() else null
    }

    /**
     * 行的显示宽度（半角格）。对齐（CENTER/RIGHT）与命中检测都要用它，实现走 [CellWidth]。
     */
    fun widthOf(line: DisplayLine): Int = lineWidth(line)

    // ------------------------------------------------------------------
    // ConsoleSink：打印
    // ------------------------------------------------------------------

    /**
     * 叙事文本叠层变换（NARR-1 批次 2a；见 [NarrTextTransform]）。缺省 `null` = 关态，
     * print 入口只做一次空判即放行原串引用，输出与原版逐字节零漂移。宿主（app 壳层）
     * 装配后注入；译文是叠层，不进存档、摘除即回到原版输出。
     */
    var narrTextTransform: NarrTextTransform? = null

    /** spec: EmueraConsole.cs:3167-3189 —— 空串直接忽略。 */
    override fun print(text: String) = print(text, true)

    /**
     * 追加文本。
     *
     * 与原文一致：文本里出现 `\n` 时先 flush 前缀，再**以 lineEnd=true** 打印剩余部分
     * （EmueraConsole.cs:3172-3187 的 `Print(str3)` 忽略了外层 lineEnd）。
     *
     * 原实现对剩余部分递归调用本方法；这里改成同序循环（逐字保留原语义，避免超长多行
     * 文本撑爆栈）：首段前缀无论是否为空都以 lineEnd=true 处理（空前缀只置
     * [pendingLineEnd]），随后 `flushPending(force = true)`；末段（最后一个 `\n` 之后）
     * 仍按原递归的缺省值 lineEnd=true 入缓冲。
     *
     * NARR-1：入口处先经 [narrTextTransform] 求译文（`null` = 放行原串引用），随后的
     * `\n` 分段逻辑对译文与原文同一套语义——译文含换行时同样逐段缓冲。
     */
    override fun print(text: String, lineEnd: Boolean) {
        if (text.isEmpty()) return
        val transform = narrTextTransform
        val effective = if (transform == null) text else transform.apply(text) ?: text
        if (effective.isEmpty()) return
        var rest = effective
        var restLineEnd = lineEnd
        while (true) {
            val nl = rest.indexOf('\n')
            if (nl < 0) {
                bufferPrint(rest, restLineEnd)
                return
            }
            val head = rest.substring(0, nl)
            // 原版对空前缀同样 Append（只改 isLastLineEnd），随后 NewLine 补一个空格行。
            if (head.isEmpty()) {
                pendingLineEnd = true
            } else {
                bufferPrint(head, true)
            }
            flushPending(force = true)
            if (nl == rest.length - 1) return
            rest = rest.substring(nl + 1)
            // 原版递归调用不带实参 ⇒ 后续各段的 lineEnd 恒为 true（含最后一段）。
            restLineEnd = true
        }
    }

    /** spec: EmueraConsole.cs:3167 —— Print(str) 后由语句层的 NewLine 收尾。 */
    override fun printLine(text: String) {
        print(text)
        newLine()
    }

    /**
     * 引擎侧键入回显的打印入口（`EchoInputMode.REPLICA` 档，由 `GameSession` 装配给
     * 输入 sink 的 `onEchoInput`）。
     *
     * ## 承担的契约：回显不产生独立发布帧
     *
     * 输入交付点在 `waitInput` 返回**之前**触发，而让出边界的顺序是
     * `publishFrame`（等前整帧上屏，闸开）→ `waitInput` → `holdFrame`（返回后关闸）。
     * 回显若走普通打印路径，会在闸开窗口被当成一次直通发布单独上屏；脚本随后才
     * `CLEARLINE` 重印，删得掉活表、删不掉 UI 已抓到的那一帧（动态地图每 tick 的
     * 「地图页 / 地图页+UPDATE」交替，COMF400 移動.ERB:162/:172）。
     *
     * 故本入口先 [holdFrame] 把回显放进冻结段，再走 [printLine] 的普通打印路径：
     * 回显与脚本随后的 `CLEARLINE`／重印在**同一个发布边界**一起成帧。这不是兜底，
     * 而是把回显的发布相位对齐原版 —— `Print(str)` 只进打印缓冲、
     * `PrintFlush(force: false)` 后脚本继续同步执行（EmueraConsole.cs:1280-1282），
     * 真正上屏要等 `RunEmueraProgram("")` 跑完的 forced paint（同文件 :1068/:1080），
     * Running/Initializing 期间另有 16ms 节流（:1758）⇒ 真上屏时 `CLEARLINE` 早已跑完。
     *
     * 撤销本契约（回显直通打印）⇒ 已发布帧会含回显行，`EchoInputToggleTest` 与
     * `FrameGateFrozenSnapshotTest` 的回显用例必红。
     *
     * 原版那行真实存在、计入 LINECOUNT，是脚本 `CLEARLINE 1` 与引擎级 `deleteLine(1)/(2)`
     * （`Process.cs:2194/:2430/:2498/:2518/:2624/:2629/:2648`）的删除对象。4.981 语料
     * 276 个文件含 `CLEARLINE`，`fromEN/HTML_TALENTS/KOJO_DESC.ERB:40` 的 `CASEELSE`
     * 就是 `INPUT` 后紧跟 `CLEARLINE 1` 删它；而脚本级 `CLEARLINE` 直调
     * `ctx.console.deleteLine`，不经 `ConsoleBeginHost`，无从逐处补偿 —— 这正是抑制档
     * 也必须留一笔账的原因（见 [noteSuppressedEchoLine]）。
     */
    fun printEchoLine(text: String) {
        holdFrame()
        printLine(text)
        // 这一笔是回显-only：在后续可见写越过它之前，页中保活不得单独发布它。
        echoOnlySerial = visibleWriteSerial
    }

    /**
     * 引擎侧键入回显的记账入口（`EchoInputMode.SUPPRESSED` 档）：本轮输入按原版本该产生
     * 一行回显，现在**只有账、没有显示行**。帧闸、行表、revision 一律不动，冻结段前后
     * 两帧逐字相同 ⇒ 玩家既看不到那行编号，画面也不会多一行顶屏。
     *
     * `logicalLineCount++` 让 LINECOUNT 与原版逐字相同 —— 脚本按行数算出来的删除量
     * （`コマンド関連/COMF/日常系/COMF400 移動.ERB:193` 动态地图的
     * `CLEARLINE LINECOUNT - LINESTART`）因此不会少算一行；真正删掉这笔账时由
     * [deleteLine] 的 [consumeSuppressedEchoLocked] 折算。
     *
     * [suppressedEchoRows] 数的是**表尾连续的虚拟回显行**：每一轮输入各记一笔（不是只标最近
     * 一轮），因为原版每轮输入都落一行（`EmueraConsole.cs:2969-2977`），连续 N 轮就是 N 行，
     * 脚本的 `CLEARLINE N` 会把这 N 行逐一摘掉。打印一旦发生（[appendGroup]），深度归零、
     * 这批虚拟行不再参与折算 —— 页面重画环「记 L = LINECOUNT → 打印一屏 →
     * CLEARLINE LINECOUNT - L」的删除量只数新打印的行，不能被旧回显账再扣一次。
     *
     * 已知残量（TODO(verify)）：原版这些行仍夹在打印块**上方**，删除量越过打印块后才会
     * 碰到；本档只保证「打印前的表尾折算」这一高频形态（语料里 `CLEARLINE` 紧跟 `INPUT`
     * 与 `CLEARLINE LINECOUNT` 派生清屏两种写法都已覆盖），跨打印的深层折算按旧口径保留，
     * 需真机长会话复核。
     *
     * 线程口径：[logicalLineCount] 与 [suppressedEchoRows] 只由 VM 线程在 `displayLines`
     * 锁内写，与 [appendGroup] / [deleteLine] 同一条单生产纪律，无需额外同步。
     */
    fun noteSuppressedEchoLine() {
        synchronized(displayLines) {
            // 上界只为防溢出：LINECOUNT 的语义（每轮一笔）不因夹取改变 —— 真到这一步，
            // Long 计数本身早就不是瓶颈了。
            if (suppressedEchoRows < Int.MAX_VALUE) suppressedEchoRows++
            logicalLineCount++
        }
    }

    /**
     * PRINTC / PRINTLC 的定宽补齐（EmueraConsole.cs:3229-3235、3247-3291）。
     *
     * 原版宽度按 **Shift-JIS 字节数**（`Encoding.GetEncoding("Shift-JIS").GetByteCount`，:3257-3261），
     * 补齐/裁剪只作用于空格：右对齐补前导空格，若像素宽超过 `PrintCLength` 个空格宽则从行首删空格；
     * 左对齐补到 `PrintCLength+1` 再从行尾删空格到 `PrintCLength`。**超宽文本不截断**。
     * 本类用半角 1 / 全角 2 近似 Shift-JIS 字节数。TODO(verify)：非 Shift-JIS 可表示字符
     * （emoji 等）原版编码器会按替换字符计 1 字节，本类按 1 或 2 计。
     */
    override fun printC(text: String, alignRight: Boolean) {
        if (text.isEmpty()) return
        // 原版 Append(..., lineEnd 缺省 true) 且 force_button=true（EmueraConsole.cs:3229-3235）：
        // 本段自成一组自动按钮，见 TextSpan.forceButtonGroup。
        bufferPrint(padC(text, alignRight), true, forceButtonGroup = true)
    }

    /** spec: EmueraConsole.cs:3293-3307 —— 空串不产生按钮。 */
    override fun printButton(text: String, value: Long) = bufferButton(text, value)

    override fun printButton(text: String, value: String) = bufferButton(text, value)

    /** spec: EmueraConsole.cs:3309-3323 —— 先 CreateTypeCString 再作为按钮文本。 */
    override fun printButtonC(text: String, value: Long, alignRight: Boolean) {
        if (text.isEmpty()) return
        bufferButton(padC(text, alignRight), value)
    }

    override fun printButtonC(text: String, value: String, alignRight: Boolean) {
        if (text.isEmpty()) return
        bufferButton(padC(text, alignRight), value)
    }

    /**
     * PRINTPLAIN：按原版仍使用当前 StringStyle（Process.cs:1147-1154 `UseSetColorStyle = true`，
     * EmueraConsole.cs:3325-3331 `AppendPlainText(str, Style)`），区别在于不参与
     * `[...]` 自动按钮/HTML 解析（PrintStringBuffer.cs:125-134 的 createPlainButton）。
     * 因此本类不降级颜色，只用 [Kind.PLAIN] 让渲染层区分。
     *
     * 注意：AppendPlainText 不修改 isLastLineEnd（PrintStringBuffer.cs:125-134），故本调用
     * 不改变待决行的 lineEnd 标记。
     */
    override fun printPlain(text: String) {
        if (text.isEmpty()) return
        pending.add(TextSpan(text, Kind.PLAIN, currentFore(), currentStyle(), currentFont()))
    }

    /**
     * PRINTSINGLE：先 flush 待决缓冲，再把文本作为一条不折行的独立显示行输出
     * （EmueraConsole.cs:3147-3165 → BufferToSingleLine → FlushSingleLine(nobr)）。
     */
    override fun printSingleLine(text: String) {
        if (text.isEmpty()) return
        flushPending(force = false)
        pendingLineEnd = true // PrintSingleLine 内部 Append(str, Style) 置 true（PrintStringBuffer.cs:66-68）
        appendGroup(listOf(singleLine(text, Kind.TEXT, temporary = false)))
    }

    /**
     * REUSELASTLINE 的临时行（EmueraConsole.cs:3053-3056 → PrintSingleLine(temporary:true)）。
     *
     * 原版语义：若最后一行已是临时行，先删除再追加（EmueraConsole.cs:2891-2893），
     * 所以连续 REUSELASTLINE 表现为「替换」；若最后一行不是临时行，则**追加**一条临时行，
     * 该行会被下一次正常输出删除。单行不折行（FlushSingleLine → nobr，PrintStringBuffer.cs:170-177）。
     */
    override fun printTemporaryLine(text: String) {
        if (text.isEmpty()) return
        flushPending(force = false)
        // PrintSingleLine 内部 Append(str, Style) 会把 isLastLineEnd 置 true（PrintStringBuffer.cs:66-68）。
        pendingLineEnd = true
        appendGroup(listOf(singleLine(text, Kind.TEXT, temporary = true)))
    }

    /**
     * 开机分隔线（`Process.cs:259` `setStBar` 一次成型）：[barUnit] 按 [clientWidth] 填满。
     * [printBar]（DRAWLINE 语句）与 `DRAWLINESTR` 伪变量（原版 `VariableData.cs:976-986`
     * 经 `getDefStBar`，EmueraConsole.cs:3437-3441）读的就是这同一份。
     *
     * LIVE-REFLOW：会话期 [resize] 改宽后按新宽度重算这一串（`@Volatile var`，读侧含 UI 线程
     * 与 VM 线程；写点只有构造期与 [resize] 的锁内）。
     */
    @Volatile
    var stBar: String = barString(barUnit, clientWidth)
        private set

    /**
     * DRAWLINE：打印装配期成型的 [stBar]（原版 PrintBar 打同一字段，
     * EmueraConsole.cs:3388-3393；分隔线字符来自 `DRAWLINE文字` 条目，见 [barUnit]）。
     * 原版临时把字体样式改为 Regular（:3390-3392），本类同样只影响本条分隔线。
     * 本类令 DrawableWidth = [clientWidth]；原版还要减去字体/形状偏移
     * （Config.cs:466 `WindowX - DrawingParam_ShapePositionShift`）。TODO(verify)。
     */
    override fun printBar() {
        if (clientWidth <= 0) return
        withRegularStyle { bufferPrint(stBar, true) }
    }

    /**
     * CUSTOMDRAWLINE / DRAWLINEFORM：把参数字符串重复到 DrawableWidth（EmueraConsole.cs:3395-3413、
     * 3417-3437），同样临时使用 Regular。空串原版抛 CodeEE（:3396-3399）。
     */
    override fun printCustomBar(text: String) {
        if (text.isEmpty()) {
            throw CodeEE("DRAWLINE 的参数字符串不能为空")
        }
        withRegularStyle {
            val bar = barString(text, clientWidth)
            if (bar.isNotEmpty()) bufferPrint(bar, true)
        }
    }


    /**
     * 换行：flush 打印缓冲。
     *
     * 原版 force flush 在缓冲为空时会先 Append(" ", Style)（EmueraConsole.cs:3375-3385），
     * 因此空 NewLine 产生一个「空格行」，LINECOUNT +1。
     */
    override fun newLine() {
        flushPending(force = true)
    }

    /**
     * CLEARLINE：从尾部删除 [count] 个**逻辑行**（不是显示行），折行产生的续行随之一起删除。
     *
     * 整段照抄 `EmueraConsole.deleteLine`（EmueraConsole.cs:2999-3051），逐句对应见
     * [deleteRowsLocked]。原版**没有** `argNum <= 0` 的早退：`CLEARLINE 0` 在列表恰满
     * `MaxLog` 时仍会走收尾的 `if (Count == MaxLog) RemoveAt(0)`（:3046-3049）摘掉最旧一行，
     * 负数的 `CLEARLINE -n` 则会把 `deletedLines` 加回去（:3050 的 `-= argNum`）。
     * 这两条都是原版的实际行为（`CLEARLINE` 的实参不经任何夹取，FunctionIdentifier.cs:693），
     * 按 ADR-005 原样复刻，不做「顺手补个下界」。
     */
    override fun deleteLine(count: Int) {
        // 空表检查 + 循环摘除 + 逻辑行计数回退 + 行号回绕 + MaxLog 补行/淘汰 + revision
        // 是一条复合逻辑，必须整体持锁：循环中途若被读侧快照或写侧追加撞上，
        // 要么并发修改、要么删到不一致的中间态。
        val progressNowMs = progressClockMs()
        synchronized(displayLines) {
            // ECHO-INPUT 抑制档：先按行账本折算掉「本轮没落显示行」的那一行回显。
            // 返回 null = 这次删除整个花在虚拟行上，真实行表一行都不动、也不发布。
            val effective = consumeSuppressedEchoLocked(count) ?: return
            // 真有显示行被摘掉或补进才算可见变化（只扣 logicalLineCount 的空表删除不改变
            // lines()）。帧闸关闭（REDRAW 0 / 让出边界冻结）时只记脏：CLEARLINE 的逐行摘除
            // 中间态不发布，等解冻一次性上屏（原版 None 态 paint 早退，EmueraConsole.cs:1738-1741）。
            if (deleteRowsLocked(effective)) {
                // CLEARLINE 先删后印段标记：整帧发布前禁止页中保活外发半页残帧（见字段 KDoc）。
                clearLineDeletedInSegment = true
                // 行集变了 ⇒ 帧口径的选项快照也要重算（与 revision 同一发布点，见 [publishedOptions]）。
                optionsDirty = true
                noteVisibleWriteLocked(progressNowMs)
                if (publishGateOpen) {
                    revision++
                    publishedLines = displayLines.toList()
                    lastPublishedVisibleSerial = visibleWriteSerial
                } else gateDirty = true
            }
        }
    }

    /**
     * ECHO-INPUT 抑制档的删除折算（锁内调用）：把原版 `deleteLine(n)` 里属于「那行没打出来的
     * 回显」的一份从 n 里扣掉，返回真正要摘的显示行数；返回 null 表示整次删除都在虚拟行上。
     *
     * 开态是「打印一行（LINECOUNT +1）→ deleteLine(n) 摘掉它（LINECOUNT -1）」；抑制档是
     * 「每轮记一笔（[noteSuppressedEchoLine] 里 +1，共 [suppressedEchoRows] 笔）→ 这里按行
     * 逐笔 -1」，两档 LINECOUNT 收敛到同一读数。
     * `deletedLines--` 同理补掉原版收尾 `deletedLines -= argNum`（EmueraConsole.cs:3050）
     * 里那一份，使随后的 [deleteRowsLocked] 的 `-= effective` 与开态 `-= count` 相等。
     *
     * `count <= 0` 不折算：原版 `CLEARLINE 0` / 负数有独立的收尾行为
     * （EmueraConsole.cs:3046-3050，按 ADR-005 原样复刻），不该被账本吃掉。
     * 折算结果为 0 时也不能落进 [deleteRowsLocked] —— 那会触发 `CLEARLINE 0` 在
     * MaxLog 恰满时摘掉最旧一行的怪癖（:3046-3049），故用 null 直接收口。
     *
     * 多轮口径（B3）：账本深度是**表尾尚未被真实打印跨过的虚拟回显行数**
     * （[noteSuppressedEchoLine] 每轮 +1），原版同样的删除量会先摘掉这几行
     * （`EmueraConsole.cs:3007-3031` 从表尾逐行摘），所以这里按 `min(count, 深度)`
     * 整批折算，余量才交给真行表。旧实现只标最近一轮（Boolean），连续 N 轮输入后
     * `CLEARLINE N` 只折算 1 笔、余下 N-1 笔转去摘真显示行，屏上少内容。
     */
    private fun consumeSuppressedEchoLocked(count: Int): Int? {
        if (suppressedEchoRows <= 0 || count <= 0) return count
        val consumed = minOf(count, suppressedEchoRows)
        suppressedEchoRows -= consumed
        // 每一笔虚拟行在原版都是真行（logicalLineCount 与 deletedLines 两侧对称回退），
        // 与真行路径的 `logicalLineCount--` / 收尾 `deletedLines -= count`（:3050）同一口径。
        logicalLineCount -= consumed
        deletedLines -= consumed
        return (count - consumed).takeIf { it > 0 }
    }

    /**
     * [deleteLine] 的锁内实现 —— `EmueraConsole.deleteLine`（:2999-3051）逐句直译。
     *
     * @return 是否动了 `displayLines`（摘行或补行）
     */
    private fun deleteRowsLocked(count: Int): Boolean {
        var changed = false
        // :3005-3006 两个局部量：num 数到几个**逻辑行**，flag 只服务于 :3037 的转义片缓存清理。
        var num = 0
        // :3007 `while (num < argNum && displayLineList.Count != 0)`
        while (num < count && displayLines.isNotEmpty()) {
            val row = displayLines.removeAt(displayLines.lastIndex)
            journalRemoveTailRow()
            changed = true
            // :3013 每摘一排 lineNo--（折行的续排也各占一号，所以按排回退而不是按逻辑行）
            lineNo--
            // :3014-3021 `if (IsLogicalLine) { num++; if (IsLineEnd) logicalLineCount--; }`
            // 扣数**嵌在**逻辑行首排判定里面，不是并列的两个 if：折行的每一排都带行尾标志
            // （[RowBuilder.build] 的构造缺省，ConsoleDisplayLine.cs:16/:32），并列写法会把
            // 一个折行逻辑行扣掉 k 枚。与入列侧 [appendGroup] 的同一对条件对称。
            if (row.isLogicalLine) {
                num++
                if (row.isLineEnd) logicalLineCount--
            }
            // :3022-3025 列表降到 MaxLog - 1 时记一次淘汰（补行分支随后可能再抬回 MaxLog - 1）
            if (maxLines > 0 && displayLines.size == maxLines - 1) deletedLines++
            // :3026-3030 「补行」：已经淘汰过头部（lineNo > Count 即证）且列表掉到
            // MaxLog - 2 时，把打印缓冲排成的**单行**插回**头部**，让可见行数不再继续缩水。
            // 这一行不经 addDisplayLine ⇒ 不涨 lineNo、不涨 logicalLineCount（原版同样如此）。
            if (maxLines > 0 && displayLines.size == maxLines - 2 && lineNo > displayLines.size) {
                val filler = bufferToSingleRow()
                displayLines.add(0, filler)
                journalInsertHeadRow(filler)
                changed = true
            }
        }
        if (num < count) {
            // :3032-3036 删不够：行号直接归零，差额按逻辑行从计数里硬扣（原版不管被删的是
            // 不是逻辑行，会把 LINECOUNT 扣成负数 —— 复刻）。
            lineNo = 0
            logicalLineCount -= (count - num)
        }
        // :3037-3040 `if (flag && TextDrawingMode != WINAPI) ConsoleEscapedParts.Remove(lineNo)`
        // 无对应物：移植侧没有 EvilMask 的转义片缓存（Windows GDI 字形替换专属），行号只做记账。
        // :3041-3044 行号回绕（int 下溢 → 加回 int.MaxValue）
        if (lineNo < 0) lineNo += Int.MAX_VALUE
        // :3046-3049 收尾再夹一次容量：argNum <= 0 时循环没跑，这一步是唯一可能摘行的地方
        if (maxLines > 0 && displayLines.size == maxLines) {
            displayLines.removeAt(0)
            journalRemoveHeadRow()
            changed = true
        }
        // :3050 `deletedLines -= argNum`
        deletedLines -= count
        return changed
    }

    /**
     * 把打印缓冲排成**一条**不折行的显示行并清空缓冲
     * （原版 `BufferToSingleLine(force: true, temporary: false)` → `FlushSingleLine`，
     * EmueraConsole.cs:3339-3354、PrintStringBuffer.cs:170-177）。
     *
     * 只给 [deleteRowsLocked] 的 MaxLog 补行用（:3028）。缓冲为空时先补一个空格
     * （:3349-3352 的 `force && printBuffer.IsEmpty` 分支），与 force flush 同款。
     * 行标志按 `new ConsoleDisplayLine(buttons, isLogical: true, temporary)` 的构造缺省：
     * `IsLogicalLine = true`、`IsLineEnd = true`（ConsoleDisplayLine.cs:16）。
     */
    private fun bufferToSingleRow(): DisplayLine {
        if (pending.isEmpty()) bufferPrint(" ", true)
        val row = buildRows(pending, temporary = false, nobr = true).first()
            .copy(isLineEnd = true)
        pending.clear()
        return row
    }

    /** CLEARTEXTBOX 只清输入框，不影响文字流。spec: EmueraConsole.cs:3355-3358。 */
    override fun clearText() {}

    // ------------------------------------------------------------------
    // ConsoleSink：样式
    // ------------------------------------------------------------------

    /** spec: EmueraConsole.cs:2820-2824 SetStringStyle(Color)。 */
    override fun setForeColor(r: Int, g: Int, b: Int) {
        foreColor = rgb(r, g, b)
    }

    /**
     * 写「打印期用不用当前前景色」开关（原版 `Console.UseSetColorStyle = …`，
     * EmueraConsole.cs:469；写点全表见 [ConsoleSink.setUseSetColorStyle] 的 KDoc
     * —— 写假只有 `FunctionIdentifier.cs:180`/`:277` 两处，其余五处一律写真）。
     *
     * 只影响**此后**入缓冲的段（样式在入缓冲时快照，见 [Segment] 的 KDoc），已经排好的
     * 显示行与仍在缓冲里的段都不回溯改写。原版的机制是：`Style` 取值器在 **EmueraConsole 的
     * 打印入口处**求值并把结果当实参传下去（`printBuffer.Append(str, Style)`，
     * EmueraConsole.cs:3157、:3177、:3188、:3233），`PrintStringBuffer.Append` 再把它冻进
     * 当前样式游标：样式与上一次不同就在 :92 用**旧**样式把已缓冲的串结掉、:94-95 用**新**样式
     * 起一段（同样式则 :87 直接续在 builder 里）⇒ 「写开关的时机」恰好就是「分段边界」。
     * 本类在同一位置（[bufferPrint] 入缓冲）取 [currentFore]，故边界天然一致
     * （`ConsoleStyledString` 构造即定色，ConsoleStyledString.cs:21-40）。
     *
     * 注意它**不清空** [foreColor]：SETCOLOR 的当前值仍然是 GETCOLOR 的读数源
     * （原版 `StringStyle => userStyle`，EmueraConsole.cs:491，与 UseSetColorStyle 无关）。
     *
     * **接线状态**：语句层已接线（`core/sem/StatementExecutor.kt` 的 `execPrint`/`execPrintData`
     * 按 FunctionIdentifier.cs:180/:227 与 :277/:317 置位/复位；合流后 gfx 路的 D 系打印取色窗口全链同源）。
     */
    override fun setUseSetColorStyle(use: Boolean) {
        useSetColorStyle = use
    }

    /**
     * 写「打印期用不用用户样式」开关（原版 `Console.UseUserStyle = …`，
     * EmueraConsole.cs:467；写点全表见 [ConsoleSink.setUseUserStyle] 的 KDoc
     * —— 写真五处全在语句层，写假六处全在控制台内部流程）。
     *
     * 与 [setUseSetColorStyle] 同为**粘滞**开关：只影响此后入缓冲的段（样式在入缓冲时快照，
     * 见 [Segment] 的 KDoc），已排好的显示行不回溯改写。原版机制同样是「`Style` 取值器在
     * 打印入口处求值并冻进 `ConsoleStyledString`」（EmueraConsole.cs:3157/:3177/:3188/:3233
     * → PrintStringBuffer.cs:87-95 → ConsoleStyledString.cs:21-40），本类在同一位置取
     * [currentFore]/[currentStyle]/[currentFont]，分段边界天然一致。
     *
     * 它**不清空**三件样式字段：SETCOLOR/FONTSTYLE/SETFONT 的当前值仍是
     * GETCOLOR/GETSTYLE/GETFONT 的读数源（原版 `StringStyle => userStyle`，
     * EmueraConsole.cs:491，与本开关无关）。
     */
    override fun setUseUserStyle(use: Boolean) {
        useUserStyle = use
    }

    /** spec: EmueraConsole.cs:2844-2858 SetBgColor。 */
    override fun setBackColor(r: Int, g: Int, b: Int) {
        backColor = rgb(r, g, b)
    }

    /** RESETCOLOR → Config.ForeColor。spec: FunctionMethodCreator.cs:3662。 */
    override fun resetForeColor() {
        foreColor = null
    }

    /** RESETBGCOLOR → Config.BackColor。spec: FunctionMethodCreator.cs:3695。 */
    override fun resetBackColor() {
        backColor = null
    }

    /** FONTSTYLE 位掩码替换。spec: Process.cs:1508-1530。 */
    override fun setFontStyle(mask: Int) {
        styleMask = mask
    }

    /** SETFONT：空串恢复默认字体（EmueraConsole.cs:2826-2835）。 */
    override fun setFont(name: String) {
        fontNameCur = if (name.isEmpty()) defaultFontName else name
    }

    /** ALIGNMENT。spec: Process.cs:1535-1552。 */
    override fun setAlignment(kind: Alignment) {
        align = kind
    }

    /**
     * REDRAW：只把 bit0 存进状态（`mode and 1`）；bit1 的「立即重绘」按原版是
     * `RefreshStrings(force_Paint: true)` 的绘制副作用（EmueraConsole.cs:1693-1707），
     * 本类把它落成 [publishFrame] 口径：bit0=0（None）时冻结发布闸，bit1 在冻结态下
     * 强制发布一次（REDRAW 2 的「None + 立即重绘」）。
     * spec: EmueraConsole.cs:1693-1707；读出侧见 [redraw]。
     */
    override fun setRedraw(mode: Int) {
        redraw = mode and 1
        if (redraw != 0) {
            // Normal：解冻 + 冻结期间的内容一次性上屏（原版回 Normal 后下一次
            // RefreshStrings 会画出新状态，SetRedraw 本身只置状态）。
            publishFrame()
        } else {
            holdFrame()
            if (mode and 2 != 0) flushGateOnce() // bit1：None 态下的强制重绘（REDRAW 2）
        }
    }

    // ------------------------------------------------------------------
    // 帧发布闸（CONSOLE-FRAMEGATE · 2026-10-22 真机抖动收口）
    // ------------------------------------------------------------------

    /**
     * 发布闸开闭态：true（缺省）= 可见变更立即 bump [revision]（既有直通行为）；
     * false = 变更只记 [gateDirty]，等解冻一次性发布。
     *
     * 只被 VM 线程写（[setRedraw] / [publishFrame] / [holdFrame]，ADR-003 单生产），
     * 读点也全在 VM 线程的 appendGroup / deleteLine 里，故不需要 @Volatile。
     */
    private var publishGateOpen = true

    /** 闸关期间积攒过可见变更（解冻时据此决定是否 bump [revision]）。同 [publishGateOpen] 的线程口径。 */
    private var gateDirty = false

    /**
     * 可见写序号：appendGroup / deleteLine 每次实际改变 displayLines 时 +1。
     * 只由 VM 线程在 displayLines 锁内写（同 [publishGateOpen] 的单生产口径）。
     * resize 的写点来自 UI 线程，不参与这份页中保活记账（LIVE-REFLOW 自己走发布链）。
     */
    private var visibleWriteSerial = 0L

    /**
     * 最近一次**已发布**快照覆盖到的 [visibleWriteSerial]（闸开直通、[flushGateOnce]、
     * 页中进度发布三处同步）。页中保活据此判「上次快照之后有没有可见写」。
     * 只由 VM 线程写。
     */
    private var lastPublishedVisibleSerial = 0L

    /** 最近一次可见写的时钟读数（[progressClockMs]）；null = 本次会话还没写过。VM 线程单写。 */
    private var lastVisibleWriteAtMs: Long? = null

    /** 最近一次页中进度发布的时钟读数；null = 还没发布过。VM 线程单写。 */
    private var lastProgressPublishAtMs: Long? = null

    /**
     * 本冻结段自上次整帧发布（[flushGateOnce]）以来是否发生过 [deleteLine]（CLEARLINE）真删行。
     *
     * 根因判据：页中保活的本职是给纯追加长段（如 EVENTTRAIN 连续打印进度）推中途新日志；一旦本段
     * 已经 CLEARLINE 把上一页删掉，说明正处于「先清后印」整页重印中途，此刻把活表抓成 [publishedLines]
     * 必然发出缺后半页的残帧，紧接着的让出整帧又会把它顶回去——两帧交替上屏就是每拍上下跳
     * （动态地图 qol_MAP.ERB $MAP_LOOP：画完地图到物件データ算完之间产生 >150ms 静默）。
     * 纯打印缓冲未落盘的临时行合并不走公开 [deleteLine]，不误伤普通 PRINTN 续写。
     * 只由 VM 线程读写；整帧发布点清零。
     */
    private var clearLineDeletedInSegment: Boolean = false

    /**
     * REPLICA 档键入回显那一笔可见写的序号（null = 没有待清的回显）。页中保活不得把
     * 「只有回显、脚本随后就 CLEARLINE」的中间态单独发布出去（[printEchoLine] 的发布
     * 相位契约）；回显之后一旦有新的可见写，序号越过它，保活恢复正常。只由 VM 线程读写。
     */
    private var echoOnlySerial: Long? = null

    /**
     * 当前发布的整帧行表（一屏一帧）：**帧的唯一权威状态，恒非 null**。
     *
     * 初值为空表；闸开直通的可见写（appendGroup / deleteLine / resize）在锁内同步到最新活表，
     * 闸关冻结段保持发布时刻那一版，[flushGateOnce] 解冻时整份替换。帧是否更新只由这条
     * 发布链裁决，不再有「置空 → 读侧回落活表 → 关闸/发布边界各自补抓」的散装兜底。
     *
     * 读点 [frameSnapshot] 在 UI/泵线程 —— @Volatile，且只装**不可变**的 List 引用
     * （元素是不可变 data class，见 [lines] KDoc），整份换引用、永不原地改。
     */
    @Volatile
    private var publishedLines: List<DisplayLine> = emptyList()

    /**
     * ECHO-INPUT 抑制档的行账本深度：**表尾尚未被真实打印跨过、也尚未被 [deleteLine] 折算掉
     * 的虚拟回显行数**（每轮输入一笔，不是只标最近一轮）。见 [noteSuppressedEchoLine] 与
     * [consumeSuppressedEchoLocked]。
     *
     * 取值语义：
     * - `0` = 无欠账（原版复刻档恒为 0，那条路径零行为变化）；
     * - `n > 0` = 最近 n 轮输入各有原版一行回显，现实行表里没有对应行，尾部 [deleteLine]
     *   要先折算这 n 笔。
     *
     * 只由 VM 线程在 `displayLines` 锁内读写（同 [gateDirty] 的单生产口径），不需要
     * @Volatile。
     */
    private var suppressedEchoRows = 0

    /**
     * 帧口径的选项快照（[publishedOptions] 的载体）：**与 [revision] 同一处发布**，
     * 发布后整份替换、永不原地改，UI 线程可以无锁读。
     */
    @Volatile
    private var frameOptions: List<ConsoleOption> = emptyList()

    /**
     * 选项集待重算（行集或浮岛按钮变过）。初值 true：第一帧之前 `frameOptions` 是空表，
     * 首个发布点必须无条件建一次。
     *
     * 与 [gateDirty] **不是**同一个标志：`gateDirty` 只在闸关时置位（管 [revision] 的
     * 合并发布），而本标志在闸开时也要置位 —— 否则「闸开期间打印的标题页」永远不会有
     * 快照（[flushGateOnce] 会因 `gateDirty == false` 提前返回）。同 [publishGateOpen] 的
     * 线程口径：只被 VM 线程写。
     */
    private var optionsDirty = true

    /**
     * 可见写的发布记账（锁内调用）：推进序号、记下最近写时刻。时钟读数必须由调用方在
     * 进入 displayLines 监视器**之前**取好传进来 —— 类头的线程模型禁止在锁内调外部回调，
     * 而 [progressClockMs] 是注入项。
     */
    private fun noteVisibleWriteLocked(nowMs: Long) {
        visibleWriteSerial++
        lastVisibleWriteAtMs = nowMs
    }

    /**
     * 页中保活（[ConsoleSink.publishProgressFrame] 的宿主实现）：闸关时把当前活表抓成
     * 一份新冻结快照并推进 [revision]；**不打开 [publishGateOpen]**，也不走
     * [flushGateOnce] 的批量解冻路径。
     *
     * 三条判据（按序）：
     * 1. 闸开 / 逃生阀开 ⇒ no-op：内容已实时发布；
     * 2. [visibleWriteSerial] 不超过 [lastPublishedVisibleSerial] ⇒ no-op（上次快照之后
     *    没有可见写；重复调用幂等）；
     * 3. 最近一笔可见写仍是 [printEchoLine] 的回显行（[echoOnlySerial] 未被后续写越过）
     *    ⇒ no-op：回显必须与脚本随后的 CLEARLINE／重印在同一个发布边界成帧，不能被
     *    页中保活提前单发；
     * 4. 本冻结段发生过 [deleteLine]（CLEARLINE）删行 ⇒ no-op（[clearLineDeletedInSegment]）：
     *    先清后印的重印中途抓到的是缺后半页的半页残帧，紧接的让出整帧会把它顶回去，造成交替抖屏；
     *    150ms 静默在慢机上跨不过物件データ式计算段，挡不住重印中间态，重印原子性由本判据负责；
     * 5. 距 [lastVisibleWriteAtMs] 不足 [PROGRESS_QUIET_MS] ⇒ no-op（避开连续打印爆发段中间）。
     * 另外按 [PROGRESS_MIN_INTERVAL_MS] 节流：两次页中发布之间至少隔这么久，长链里
     * 每秒最多两帧，渲染层不会因为保活而高频重画。
     *
     * 发布顺序与 [flushGateOnce] 同一条纪律：先整份替换 [publishedLines]，再写
     * [revision]（两者皆 @Volatile），读侧看到新 revision 时快照必已就位；选项快照同刻
     * 重算（[publishOptionsIfDirty]），保持「帧与按钮集同源」。
     *
     * 线程：只在 VM 线程被调（宿主的压力检查点），与 [appendGroup] / [deleteLine] /
     * [publishFrame] 单生产一致；displayLines 的拷贝在锁内完成，锁外不触达活表。
     */
    override fun publishProgressFrame() {
        if (publishGateOpen) return
        if (clearLineDeletedInSegment) return
        val nowMs = progressClockMs()
        val serial = visibleWriteSerial
        if (serial <= lastPublishedVisibleSerial) return
        val echoSerial = echoOnlySerial
        if (echoSerial != null && serial <= echoSerial) return
        val lastWriteMs = lastVisibleWriteAtMs ?: return
        if (nowMs - lastWriteMs < PROGRESS_QUIET_MS) return
        val lastProgressMs = lastProgressPublishAtMs
        if (lastProgressMs != null && nowMs - lastProgressMs < PROGRESS_MIN_INTERVAL_MS) return

        publishedLines = synchronized(displayLines) { displayLines.toList() }
        revision++
        lastPublishedVisibleSerial = serial
        lastProgressPublishAtMs = nowMs
        publishOptionsIfDirty()
        fireFramePublished()
    }

    /**
     * 帧已上屏的宿主回调（PLAY-INPUT-LATE · 2026-11-23）：每次**真的**产出一份新发布帧
     * （[flushGateOnce] 的脏帧、[publishProgressFrame] 的页中帧）后同步调一次，VM 线程。
     *
     * 用途 = 宿主侧的「`DoEvents` 时机」：原版脚本与消息泵同线程，玩家在执行期点的那一下
     * 只是躺在消息队列里，直到脚本跑到 `WaitInput` 的 `DoEvents`（`EmueraConsole.cs:1040-1082`）
     * 才被**按当刻版面**取出去解释。移植侧宿主拿不到那个时刻，本回调就是它的落点：
     * 帧一发布（版面已定、[publishedOptions] 已同刻换新），宿主可以在这里回放
     * `LateInputQueue` 里滞留的执行期入力，并按这一帧的选项集裁决命中（见 `GameHost.replayLateInputs`）。
     *
     * 约定：
     * - null（缺省）= 无宿主观察者，零开销；
     * - 触发点 = [noteInputWait] 的收尾（每个输入等待入口恰好一次：行表已 flush、按钮世代已定、
     *   帧口径选项快照已换新 —— 即原版 `WaitInput` 里 `DoEvents` 取消息的那一刻）与
     *   [publishProgressFrame]（页中保活真的发布了一帧）；`publishFrame` 本身**不**触发，
     *   因为那时选项集还是上一页的（`noteInputWait` 才冻结当刻按钮集）；
     * - 回调**不得**在这里回写 `displayLines`（此刻闸可能刚打开，宿主若要交入力应交给输入队列，
     *   而不是直接写控制台）；回调要保持便宜（VM 线程同步调用）。
     */
    @Volatile
    var onFramePublished: (() -> Unit)? = null

    /** 读一次 @Volatile 引用再调（见 [onFramePublished]）。 */
    private fun fireFramePublished() {
        val hook = onFramePublished ?: return
        hook()
    }

    /**
     * 帧发布（让出边界）：解冻 + 一次性上屏冻结期间的内容。
     * 语句层在 `AWAIT` 与进入输入等待前调用（原版 Await 第一步的强制重绘 +
     * WaitInput 后消息循环的 paint 机会，见 [ConsoleSink.publishFrame] 的 spec 引证）。
     */
    override fun publishFrame() {
        publishGateOpen = true
        flushGateOnce()
    }

    /**
     * 帧冻结（让出边界返回之后）：后续变更积累到下一次 [publishFrame]。
     *
     * 关闸只把写侧切到「只记脏、不动 [publishedLines]」；[publishedLines] 恒有一份
     * 发布帧，冻结段 [frameSnapshot] 读到的就是发布时刻那一版，不需要在关闸入口补抓。
     * 原子定帧由 [frameSnapshot] 的单一权威状态保证（见其 KDoc），原版同样没有
     * 「冻结与绘制分处两线程」的窗口：RefreshStrings(force_Paint: true) 在脚本线程内
     * 同步画完（EmueraConsole.cs:840-856），快照点恒等于发布点。
     */
    override fun holdFrame() {
        // 一屏一帧关闭 ⇒ 永不冻结，变更立即发布（见构造参数 [frameGateEnabled] 的 KDoc）。
        if (!frameGateEnabled) return
        publishGateOpen = false
    }

    /**
     * 发布边界的一次性发布：把冻结段攒出的完整帧整份替换进 [publishedLines] 并推进
     * [revision]；闸的开闭态不动。无脏则整帧不动、也不 bump（重复发布幂等）。
     *
     * 帧的产出在**这一处**与写侧直通路径收敛成同一份状态：闸关积攒的变更在这里一次性
     * 抓表，闸开期间的变更已在写侧同步过 [publishedLines]（那时 revision 也各自自增过）。
     * 因此不需要「快照为空也补抓」的兜底 —— [publishedLines] 恒有帧，读侧
     * [frameSnapshot] 不会回落活表抓到循环体中间态。
     *
     * 一屏一帧（FRAMEGATE-ATOMIC）：行表与 revision 在发布时刻同一处抓取。只延后
     * revision 自增不够 —— 消费侧（ConsoleFeed.pump）从看到 revision 前进到取帧之间
     * 有整个轮询周期（真机 ≤16ms），期间 VM 若继续写行表，取到的就会是中间态。原版
     * 没有这个窗口：RefreshStrings(force_Paint: true) 在脚本线程内同步画完才继续
     * （EmueraConsole.cs:840-856），快照点=发布点。锁内拷贝与 [lines] 同一口径；
     * publishedLines 先写、revision 后写（两者皆 @Volatile，读侧见新 revision 时
     * 快照必已就位）。
     *
     * 选项快照与 [revision] 在这里**同一刻**发布（见 [publishedOptions]）。
     */
    private fun flushGateOnce() {
        // 每次整帧发布边界都标志一段新起点：上一段是否 CLEARLINE 过不再约束下一段。
        clearLineDeletedInSegment = false
        // 逃生阀（frameGateEnabled=false）：闸恒开、写侧每次可见写已同步 [publishedLines]，
        // [frameSnapshot] 恒等于活表 —— 这条口径逐字不变，故不在这里抓帧。
        if (!frameGateEnabled) {
            publishOptionsIfDirty()
            return
        }
        if (gateDirty) {
            gateDirty = false
            publishedLines = synchronized(displayLines) { displayLines.toList() }
            // revision 是 @Volatile 读侧判据，锁外写与 appendGroup 锁内的条件写之间
            // 只可能多发布一次空 revision（UI 多画一帧幂等快照），不会漏。
            revision++
        }
        lastPublishedVisibleSerial = visibleWriteSerial
        publishOptionsIfDirty()
    }

    /**
     * 帧口径选项快照的**唯一**发布动作：有脏才重算，整份替换 [frameOptions]。
     *
     * 两个调用点都在让出边界上：[flushGateOnce]（AWAIT / `REDRAW 1`）与 [noteInputWait]
     * 的收尾 —— 后者是补一次「刚刚 flush 上屏、但发生在 `publishFrame` 之后」的按钮
     * （标题页 `HTML_PRINT …, 1` 的 `<div><button>` 就是这种形态），不补的话
     * [publishedOptions] 会漏掉玩家眼前这一屏，`isCurrentGeneration` 会把它们判成旧世代。
     */
    private fun publishOptionsIfDirty() {
        if (!optionsDirty) return
        optionsDirty = false
        frameOptions = displayOptions()
    }

    /**
     * `EmueraConsole.ResetStyle()` 的一次性复位（spec: EmueraConsole.cs:2838-2842；
     * 复位集与「不碰背景色/重绘/缓冲」的出处见 [ConsoleSink.resetStyle] KDoc）。
     * 本类直接写字段：终态与接口缺省的逐项 setter 组合逐字段一致
     * （foregroundColor→null 即 RESETCOLOR 的「回 Config.ForeColor」形、styleMask→0 即
     * Regular、fontNameCur→[defaultFontName] 即 StringStyle.cs:20-27 对 defaultStyle
     * 空字体名的归一、align→LEFT），且与 [setForeColor]/[setFontStyle]/[setFont]/
     * [setAlignment] 写的是同一份状态，不存在第二快照。
     * 不动 [backColor]、[redraw]、待决缓冲与显示行；样式复位不改变 [lines]，
     * 故 [revision] 不自增（其 KDoc 已声明）。
     */
    override fun resetStyle() {
        foreColor = null
        styleMask = 0
        fontNameCur = defaultFontName
        align = Alignment.LEFT
    }

    // ------------------------------------------------------------------
    // ConsoleSink：HTML / 错误
    // ------------------------------------------------------------------

    /**
     * HTML_PRINTC / HTML_PRINTLC 的逐项预折（fork-src `EmueraConsole.Print.cs:521-574`）。
     *
     * fork 的 `PrintHtmlC` 在补齐/追加之前先取 `printBuffer.CurrentLineWidth`，判
     * `currentPx > 0 && currentPx + cellWidthPx > Config.DrawableWidth`（:529-539）：
     * 命中就把当前缓冲行 `Flush` + `addRangeDisplayLine` 落表，**再**写这一项。
     * 端口此前没有这一步，整张网格一直攒在 [pending] 里等 `PRINTL` 一次 [flushPending]，
     * 于是所有列共享 1 个逻辑行（组内只有首排 `isLogicalLine=true`）、1 次 flush、
     * 1 份 journal。后果是可观测的，不只是「落表时机」的内部差异：
     * - `LINECOUNT` 只 +1（fork 按显示行 +N），同一屏跨文件的
     *   `UI_STARTLINE = LINECOUNT`（INFO.ERB:25）与 `CLEARLINE LINECOUNT - UI_STARTLINE`
     *   （USERCOM.ERB:391）因此读到不同行数；
     * - `deleteLine(1)` / `CLEARLINE 1`（QOL_USERCOM.ERB:270、`BeginFlow` 的引擎级
     *   `deleteLine(1)/(2)`）按逻辑行从表尾摘到组内首排，一次把**整张网格**摘光；
     * - 整批按钮对象同时入表、同时失效，缺了逐显示行的按钮边界。
     *
     * 这里只做「判界 + 提前 flush」，不改 [printHtml] 的补齐与选项登记。[columnCells]
     * 是 `Config.PrintCLength` 的格数口径（与 `StatementExecutor.padHtmlColumn` 同一把尺），
     * [clientWidth] 是本类的 DrawableWidth 格数。`clientWidth <= 0`（不折行）或
     * [columnCells] <= 0（宿主未接配置）时退化为旧路径，headless 装置零行为变化。
     */
    override fun printHtmlC(text: String, columnCells: Int) {
        val width = clientWidth
        if (width > 0 && columnCells > 0 && pending.isNotEmpty()) {
            val current = pendingLineCellsLocked(width)
            if (current > 0 && current + columnCells > width) {
                // 非 force：缓冲非空，等价 fork 的 Flush + addRangeDisplayLine；
                // 不像 newLine() 那样在空缓冲里补一条空格行。
                flushPending(force = false)
            }
        }
        printHtml(text, true)
    }

    /**
     * fork `printBuffer.CurrentLineWidth` 的格数口径：当前待决缓冲**最后一排**已占列宽。
     *
     * 只测宽、不排版、不发号、不改状态 —— 预折判界绝不能碰按钮世代
     * （[stampButtonGeneration]）与自动按钮编号（[splitAutoButtons]），否则每写一项
     * 都会给同页按钮盖一次章。逐段沿用 [layoutRows] 的移行规则（HTML 段原子整段移行、
     * 文本逐码点、按钮段按 ButtonWrap），保证判界与真正 [flushPending] 排出的行分布同尺。
     */
    private fun pendingLineCellsLocked(width: Int): Int {
        var col = 0
        fun place(w: Int) {
            if (w <= 0) return
            if (width > 0 && col > 0 && col + w > width) col = 0
            col += w
        }
        for (span in pending) {
            when (span) {
                is HtmlSpan -> place(visibleHtmlWidth(span.text))
                is TextSpan -> {
                    var i = 0
                    while (i < span.text.length) {
                        val cp = PortChars.codePointAt(span.text, i)
                        place(fontWidth.codePointCells(cp, span.font))
                        i += PortChars.charCount(cp)
                    }
                }
                is ButtonSpan -> {
                    if (buttonWrap) {
                        place(fontWidth.cells(span.text, span.font))
                    } else {
                        var i = 0
                        while (i < span.text.length) {
                            val cp = PortChars.codePointAt(span.text, i)
                            place(fontWidth.codePointCells(cp, span.font))
                            i += PortChars.charCount(cp)
                        }
                    }
                }
            }
        }
        return col
    }

    /**
     * HTML_PRINT。
     *
     * - `option=true`（toPrintBuffer）：HTML 作为一段进入当前打印缓冲，原文与标志都保留
     *   （EmueraConsole.cs:3209-3216 走 `Html2ButtonList`：在 `buttonsOutput != null` 处
     *   提前返回、不切行，HtmlManager.cs:679-682）。div 覆盖块在这条路上**随段携带**
     *   （[HtmlSpan.divDrafts]，区间坐标 = 段原文）：原版 div 节点此时也在打印缓冲里
     *   （TEMP_CHARA_LIST_BY_DT.ERB:641 的行高亮条、TITLE.ERB:81-85 的五子棋入口都是这条），
     *   flush 落行时由 [layoutRows] 的 `HtmlSpan` 分支挂到所在显示行（整段未拆时区间有效）。
     * - `option=false`：先 flush 当前缓冲（非空时），再把 HTML **按结构切行**后逐条追加
     *   （EmueraConsole.cs:3217-3225：`addRangeDisplayLine(Html2DisplayLine(...))` 可产
     *   多条行，EmueraConsole.cs:2877-2883 逐条 addDisplayLine）。
     *
     * 切行（GFX-03）：[splitHtmlLines] 按 C# `html2DisplayLine` 的结构语义把原文切成若干
     * 「行原文」——`<br>` 与串内换行符断行（HtmlManager.cs:588-592 置 FlagBr、:650-658 追加
     * null 分段、PrintStringBuffer.cs:209-215 遇 null 落行）。`<div>` 开/闭**不是**断行边界：
     * 原版块是零宽内嵌节点（ConsoleDivPart.cs:217-219 空 `SetWidth`、HtmlManager.cs:646 塞进
     * 父节点列表当前位置），块与其前后文本**同行**——div 开/闭只在本行文本里圈出**块区间**
     * （[DisplayDivBlock.sourceRange]），区间内的 `<br>` 切的是**块子行**不是显示行
     * （HM :606-648 的递归子解析：子层自己的 FlagBr 只结子行）。
     * 跨行的样式状态（font/b/i/u/s/button 开标签栈与 p/nobr——`HtmlAnalzeState` 是串级
     * 状态机，br 不重置它，HtmlManager.cs:92-151）按「行尾补闭合、行首重放」延续：渲染
     * 结果与原版的状态延续等价（`GetSS` 只读栈顶一帧，HtmlManager.cs:128-150）。真正的
     * 标签解析（样式/图形/按钮命中）仍归 :render 的 `HtmlRunFlatten`，本类只做**结构**
     * 切分，每行仍是 [Kind.HTML] 原文段。
     *
     * ## div 覆盖块（CONTRACT-HTMLDIV-B1 D1/D2/D4，推翻旧「登记分歧（浮动块模型缺失，
     * 不硬造）」裁定 —— 主人 2026-11-05 指令：百分百复刻原版）
     *
     * 属性全量解析（HM :1225-1373 的名单：xpos/ypos/width/height/depth/color/bcolor/size/
     * rect/display/margin/padding/border/radius）→ [DivSpec] → [DisplayDivBlock]：
     * - 几何按 `Utils.MixedNum.ToPixel` 折脚本像素（`Math.Abs` 先于折算，ConsoleDivPart.cs:72-73；
     *   SubDivisionWidth 用**原值**，HM :618-635）；
     * - `altHeadTag` 按 CDP :71-101 逐字节重建（GETDISPLAYLINE 复现头尾标签用，
     *   黄金锚 `pc-golden-root.txt:71`）；
     * - 块挂进所在 [DisplayLine.divBlocks]（零宽、不占列、不数逻辑行）；
     * - 子行（区间内按 br/裸换行切出的行原文）进 [DisplayDivBlock.children]；
     * - `color` 只染**块矩形**（[DisplayDivBlock.backgroundColor]，CDP :70 + :186 的
     *   `DrawBorder` 填充），不再染整行 —— [DisplayLine.backColor] 的 div 通路拆除（D4）。
     *
     * 显示路径的**宽容**口径（严格抛错归 [com.kotera.port.core.fn.HtmlStrictParser] 量宽面）：
     * width/height 缺失或属性解析失败 → 不成块（旧行为：标签随行文剥除）；嵌套 `<div>`
     * 只认最外层（原版抛 NestedTag，HM :1227-1229；语料 4.981 的 40 处 div 全部平铺，
     * TODO(verify)：嵌套形态无语料锚）。逃逸判定（`FilterEscaped`，ConsoleButtonString.cs:165-185）
     * 用 [lineHeightPx]/[divFontSize] 折算，未逃逸的块原版没有绘制面（ConsoleButtonString.cs:361-364
     * 跳过 div + 只有逃逸块才登记，EmueraConsole.cs:2916-2925），渲染层按此过滤。
     *
     * `<p align>`/`<nobr>` 的行级语义由 render 侧 `HtmlRunFlatten` 落到行 align/noBreak
     * （跨行重放保证切出来的每一行都解析得到）；core 侧 [DisplayLine.noBreak] 恒 false。
     */
    override fun printHtml(text: String, option: Boolean) {
        if (text.isEmpty()) return
        if (option) {
            // 选项快照与绘制几何分开：这里只登记“这段 HTML 里有哪些按钮”，
            // 命中区仍由渲染层 HtmlRunFlatten 从同一份原文算。按钮对象此刻创建 ⇒ 盖当前世代。
            // 位置随段走：到 [buildRows] 排版时再加该段的行内列偏移，落到**所在显示行**
            // （旧实现把整段按钮挂在 flush 首行，跨行 HTML 的选项顺序会全部串到一起）。
            val opts = extractHtmlOptions(text)
            val htmlOptions = if (opts.isEmpty()) {
                emptyList()
            } else {
                val generation = stampButtonGeneration()
                opts.map { it.copy(generation = generation) }
            }
            // div 覆盖块随段走（区间坐标 = 段原文；flush 落行时未拆段才有效，见
            // [layoutRows] 的 HtmlSpan 分支）。
            val drafts = parseDivDrafts(text)
            pending.add(
                HtmlSpan(text, true, currentFore(), currentStyle(), currentFont(), htmlOptions, drafts),
            )
            return
        }
        flushPending(force = false)
        val chunks = splitHtmlLines(text)
        if (chunks.isEmpty()) return
        // 逐行抽取：每个 chunk 是**一条显示行**的 HTML 原文（跨行按钮由 splitHtmlLines
        // 在行尾补闭合、行首重放，value 在每行都可见）。旧实现从整段原文抽一次、全挂首行，
        // 屏上第 2 行以后的按钮就会和首行按钮挤在同一 lineSerial 上，右侧栏无法行优先排序。
        // `<clearbutton>` 的开关状态按行序串下去：开在上一行、闭在下一行的区间整段不可点。
        // chunk 自带的开标签身份（`buttonIds`）跟着一起交下去：跨行重放的那几行抽到同一个
        // 源按钮编号，右侧栏才认得出「这是一颗按钮的两行」而不是两颗。
        val clear = ClearButtonScan(false)
        val perLine = chunks.map { extractHtmlOptions(it.text, clear, it.buttonIds) }
        val generation = if (perLine.any { it.isNotEmpty() }) stampButtonGeneration() else 0L
        appendGroup(
            chunks.mapIndexed { index, chunk ->
                DisplayLine(
                    isLineEnd = true,
                    segments = listOf(
                        Segment(chunk.text, currentFore(), currentStyle(), currentFont(), Kind.HTML, false),
                    ),
                    // 组内首行 logical、其余 false（PrintStringBuffer.cs:206 firstLine=!subDiv、
                    // :212/:242 后续置 false；行 IsLineEnd 构造缺省 true，ConsoleDisplayLine.cs:32/:47）。
                    isLogicalLine = index == 0,
                    alignment = align,
                    htmlOptions = perLine[index].map { it.copy(generation = generation) },
                    divBlocks = chunk.divDrafts.mapNotNull { draft ->
                        buildDivBlock(
                            draft = draft,
                            // 锚点按**外层文本**的行内游标量（[divAnchor]）：同一行里并排的多张卡
                            // 前面那些块的子行文字不算宽度（原版块零宽，CDP:217-219/:646）。
                            anchor = divAnchor(chunk.text, chunk.divDrafts, draft.range.first),
                            sourceSegment = 0,
                        )
                    },
                )
            },
        )
    }

    /**
     * [splitHtmlLines] 切出的一行：行原文 + 该行文本里的 div 覆盖块草稿
     * + 该行文本里出现的 `<button>` 开标签身份（`开标签原文 → 源按钮编号`，按文本顺序）。
     *
     * [buttonIds] 是跨行重放的**唯一凭据**：行首重放的开标签与它在源串里的那一段逐字相同，
     * 所以同一个编号会连着出现在相邻几行的表里（见 [extractHtmlOptions] 的 `sources`）。
     * div 块子行内的按钮身份也并进本表（块子行原文在本行 [text] 的块区间里，
     * extractHtmlOptions 扫整行原文时能对上号）。
     */
    private class HtmlChunk(
        val text: String,
        val divDrafts: List<DivDraft> = emptyList(),
        val buttonIds: List<Pair<String, Int>> = emptyList(),
    )

    /**
     * 一颗 div 的**行级草稿**（[splitHtmlLines] 产出、[buildDivBlock] 成块）。
     *
     * @property spec 属性解析结果（宽容口径；[DivSpec.valid] 为假时不成块）。
     * @property range 块区间（`<div ...>` 到 `</div>` 整段，**含**两端标签）在**本行原文**
     *   里的半开区间；GETDISPLAYLINE 重建 / HTML_GETPRINTEDSTR 剔除都按它圈范围。
     * @property children 块子行原文（区间内按 br/裸换行切出的行，HM :606-648 递归子解析的
     *   `ConsoleDisplayLine[]` 对应物）。
     */
    private class DivDraft(
        val spec: DivSpec,
        val range: IntRange,
        val children: List<String>,
    )
    /**
     * [splitHtmlLines] 的开放标签栈帧：开标签原文 + 标签名 + （仅 `button`）源按钮编号。
     *
     * 编号在**开标签首次出现**时发出（[nextButtonGroupId]），闭标签出栈即失效；下一行的
     * 行首重放用的还是同一帧，因此同一颗按钮在几行里都是同一个编号。
     */
    private class OpenHtmlTag(val raw: String, val name: String, val buttonId: Int)

    private class HtmlTagInfo(val name: String, val isClose: Boolean, val raw: String, val next: Int)

    /**
     * div 子解析帧（[splitHtmlLines] 内）：一颗外层 div 的子层解析状态。
     *
     * 对应原版递归子解析的 `HtmlAnalzeState`（HM :536-544：子层只继承 SubDivisionWidth /
     * CurrentDivTag / StartingSubDivision / FlagClearButton(+Tooltip)，样式位、字体栈、
     * LineHead、对齐、p/nobr 全部重置）——这里由「行级状态原地不动、帧内一套新状态」等价实现。
     *
     * @property spec `<div>` 属性解析（宽容口径，见 [parseDivSpec]）。
     * @property srcStart `<div` 开标签在**源串**里的起点（区间原文切片的下界）。
     * @property startInRow 开块时刻「行首前缀 + 行体已写长度」——块区间在**行原文**里的起点。
     * @property nest 嵌套深度（外层开块 = 1；嵌套开/闭只增减计数，原版抛 NestedTag 的
     *   宽容替代，语料 4.981 的 40 处 div 全部平铺）。
     * @property cur 子层当前子行的体（`<br>`/裸换行结子行）。
     * @property openTags 子层自己的开放样式/按钮栈（跨子行重放，同行级机制）。
     * @property replayIds 上一子行落行时还开着的按钮（行首重放源）。
     * @property bodyIds 当前子行内新开的按钮（结子行时并入重放）。
     * @property ids 块内**全部**按钮身份（不随子行清空；收块时并进行级表，供
     *   extractHtmlOptions 按原文领号）。
     * @property replayP / replayNobr 子层的 p/nobr 串级重放源（子层重置后从 null 起）。
     * @property rowPrefix 当前子行的行首重放前缀。
     * @property children 已收的子行原文。
     */
    private class DivFrame(
        val spec: DivSpec,
        val srcStart: Int,
        val startInRow: Int,
    ) {
        var nest = 1
        val cur = StringBuilder()
        val openTags = ArrayList<OpenHtmlTag>()
        var replayIds: List<Pair<String, Int>> = emptyList()
        val bodyIds = ArrayList<Pair<String, Int>>()
        val ids = ArrayList<Pair<String, Int>>()
        var replayP: String? = null
        var replayNobr: String? = null
        var rowPrefix = ""
        val children = ArrayList<String>()
    }

    /**
     * `<div>` 开标签原文 → [DivSpec]（HM :1225-1373 的属性名单，宽容口径）。
     *
     * 名单与原版一致：xpos/ypos/width/height（MixedNum）、depth（整数）、color（HM
     * :1281-1288 的 `stringToColorInt32`）、size（= width,height，HM :1289-1309）、
     * rect（= xpos,ypos,width,height，HM :1310-1336）、bcolor（四值列表，HM :1337-1340）、
     * display（absolute/relative，HM :1341-1353，缺省 relative）、margin/padding/border/
     * radius（`Utils.TryParseStyledBoxModel`，Utils.cs:301-340）。名单外的属性整颗放弃
     * （宽容替代原版的 `CanNotInterpretAttributeName` 抛错）；width/height 缺失时
     * [DivSpec.valid] = false（原版 NotSetAttribute，HM :1360-1366），同样不成块。
     *
     * 重复属性：后写覆盖先写（原版 DuplicateAttribute 抛错的宽容替代；`seen` 语义按
     * **键名**去重 —— size/rect 与 width/height 在原版是共享槽位的重复，这里同样合并计）。
     */
    private fun parseDivSpec(raw: String): DivSpec {
        var xPos: DivMixedNum? = null
        var yPos: DivMixedNum? = null
        var width: DivMixedNum? = null
        var height: DivMixedNum? = null
        var depth = 0
        var color: Int? = null
        var margin: Pair<List<DivMixedNum>, Int>? = null
        var padding: Pair<List<DivMixedNum>, Int>? = null
        var border: Pair<List<DivMixedNum>, Int>? = null
        var radius: Pair<List<DivMixedNum>, Int>? = null
        var bcolor: Pair<List<Int>, Int>? = null
        var isRelative = true
        // 属性名单之外的键置位 → 整颗放弃（原版对未知属性抛 CodeEE，宽容为不成块）。
        var unknown = false

        /**
         * `HtmlManager.stringToColorInt32`（HM :1670-1688）的宽容版，**返回完整 ARGB**。
         *
         * 原版分两支（HM :1672-1688 逐行对照）：
         * - **十六进制位数 ≤ 6** → 按 RGB 取，再 `i |= 0xFF000000` 把 alpha 定成不透明（HM :1679）；
         * - **> 6 位（7 位以上）** → 走 `Convert.ToInt64` 按**完整 ARGB** 取，上限 `0xFFFFFFFF`（HM :1684-1687）；
         *   越界（含 16 个 F 按 ULong 回绕成负数）原版抛 `OoRColorValue`，本层宽容为 null。
         *   用 Int64 是必需的：`Convert.ToInt32("80FF0000", 16)` 在 .NET 侧溢出，只有 Int64 支装得下
         *   高位置了 alpha 的值；取回后 `unchecked((int)val)` 截成 32 位。
         *
         * 下游按 ARGB 消费（CDP :19 `Color.FromArgb(color)` → :197-199 `SKPaint` 铺底），
         * 所以**这里丢 alpha 就等于 div 失去半透明能力**：本函数此前只收 `0..0xFFFFFF`，
         * 8 位写法一律返回 null，而 null 在 :3477 落成 `backgroundColor = null`，
         * 绘制侧（DivOverlay 的 `?.let`）据此**整块底色不画** —— 既不是不透明也不是半透明，是直接没有。
         *
         * 序列化侧不受影响：`colorString` 仍按 HM :834（`R*0x10000 + G*0x100 + B`，六位）重建，
         * 与原版一致地在回写时剥掉 alpha —— 那是原版的既有不对称，不是本层的偏差。
         *
         * 已知偏差（不变，仍登记）：命名色（原版 :1705-1706 走 `Color.FromName`）本层在此**未接**，
         * 只认十进制与十六进制；`ColorNames` 在同类的其它色属性解析里已用（见 [colorRgbOf]）。
         * 语料 `<div>` 的 `color`/`bcolor` 用命名色 0 处（2026-12-11 全量扫描），今日无玩家可见影响。
         * 十进制支是宽容层自造（原版此路必报 CodeEE）。
         */
        fun parseColor(value: String): Int? {
            val s = value.trim()
            if (s.isEmpty()) return null
            val body = if (s[0] == '#') {
                // HM :1663-1667：先剥可选的 "0x"/"0X"，再按剩余位数分两支。
                // 剥离走 [stripHtmlColorHexPrefix]（与 HtmlStrict 同源，不写第二份）。
                stripHtmlColorHexPrefix(s.substring(1))
            } else {
                // 十进制支是宽容层自造（原版此路必报 CodeEE），语义按「不透明 RGB」补 alpha。
                val dec = s.toLongOrNull(DEC_RADIX)?.takeIf { it in 0..RGB_MAX_VALUE } ?: return null
                return OPAQUE or dec.toInt()
            }
            // 十六进制走与严格层**同一个**解析器（`Convert.ToInt64(base16)` 同口径：认一层 0x、
            // 认前导 +、拒负号与空白、ULong 累加回绕）。原先用 `toLongOrNull(16)` 会漏掉 0x 容错、
            // 且 Kotlin 版认十六进制负号，两个方向都与原版分叉。
            val num = netParseInt64Hex(body) ?: return null
            return if (body.length <= RGB_HEX_DIGITS) {
                // HM :1672-1680：RGB 模式，越界即不认（宽容层返回 null，原版报 CodeEE）。
                if (num !in 0..RGB_MAX_VALUE) null else OPAQUE or num.toInt()
            } else {
                // HM :1681-1688：ARGB 模式，上限 0xFFFFFFFF；截成 32 位即 unchecked((int)val)。
                if (num !in 0..ARGB_MAX_VALUE) null else num.toInt()
            }
        }

        fun parseBcolor(value: String): Pair<List<Int>, Int>? {
            val parts = value.split(',')
            val parsed = parts.map { parseColor(it.trim()) }
            if (parsed.any { it == null }) return null
            return when (parts.size) {
                1 -> {
                    val v = parsed[0]!!
                    listOf(v, v, v, v) to 1
                }
                2 -> {
                    val (v0, v1) = parsed[0]!! to parsed[1]!!
                    listOf(v0, v1, v0, v1) to 2
                }
                3 -> {
                    val (v0, v1, v2) = Triple(parsed[0]!!, parsed[1]!!, parsed[2]!!)
                    listOf(v0, v1, v2, v1) to 3
                }
                4 -> parsed.map { it!! } to 4
                else -> null
            }
        }

        val attrBody = raw.substringAfter(' ', "").trimEnd('>', '/')
        // 属性扫描：name = 'value'（单/双引号）或裸值；与 [tagAttrValue] 同一形状，但取**全部**。
        var i = 0
        val n = attrBody.length
        while (i < n) {
            while (i < n && attrBody[i].isWhitespace()) i++
            if (i >= n) break
            val nameStart = i
            while (i < n && !attrBody[i].isWhitespace() && attrBody[i] != '=' && attrBody[i] != '>') i++
            if (i == nameStart) {
                i++
                continue
            }
            val name = attrBody.substring(nameStart, i).lowercase()
            while (i < n && attrBody[i].isWhitespace()) i++
            if (i >= n || attrBody[i] != '=') {
                unknown = true
                continue
            }
            i++
            while (i < n && attrBody[i].isWhitespace()) i++
            if (i >= n) break
            val value: String
            val quote = attrBody[i]
            if (quote == '\'' || quote == '"') {
                val end = attrBody.indexOf(quote, i + 1).let { if (it < 0) n else it }
                value = attrBody.substring(i + 1, end)
                i = if (end < n) end + 1 else n
            } else {
                val v0 = i
                while (i < n && !attrBody[i].isWhitespace()) i++
                value = attrBody.substring(v0, i)
            }
            when (name) {
                "xpos" -> xPos = parseDivMixedNum(value)
                "ypos" -> yPos = parseDivMixedNum(value)
                "width" -> width = parseDivMixedNum(value)
                "height" -> height = parseDivMixedNum(value)
                "depth" -> depth = value.trim().toIntOrNull() ?: depth
                "color" -> color = parseColor(value)
                "bcolor" -> bcolor = parseBcolor(value)
                "display" -> isRelative = !value.trim().equals("absolute", ignoreCase = true)
                "margin" -> margin = parseDivBoxParam(value)
                "padding" -> padding = parseDivBoxParam(value)
                "border" -> border = parseDivBoxParam(value)
                "radius" -> radius = parseDivBoxParam(value)
                "size" -> {
                    val parts = value.split(',')
                    if (parts.size == 2) {
                        width = parseDivMixedNum(parts[0].trim())
                        height = parseDivMixedNum(parts[1].trim())
                    } else {
                        unknown = true
                    }
                }
                "rect" -> {
                    val parts = value.split(',')
                    if (parts.size == 4) {
                        xPos = parseDivMixedNum(parts[0].trim())
                        yPos = parseDivMixedNum(parts[1].trim())
                        width = parseDivMixedNum(parts[2].trim())
                        height = parseDivMixedNum(parts[3].trim())
                    } else {
                        unknown = true
                    }
                }
                else -> unknown = true
            }
        }
        if (unknown) return DivSpec(null, null, null, null, 0, null, null, true)
        val box = if (margin != null || padding != null || border != null || radius != null || bcolor != null) {
            DivBoxSpec(
                margin = margin?.first ?: emptyList(),
                marginCount = margin?.second ?: 0,
                padding = padding?.first ?: emptyList(),
                paddingCount = padding?.second ?: 0,
                border = border?.first ?: emptyList(),
                borderCount = border?.second ?: 0,
                radius = radius?.first ?: emptyList(),
                radiusCount = radius?.second ?: 0,
                color = bcolor?.first,
                colorCount = bcolor?.second ?: 0,
            )
        } else {
            null
        }
        return DivSpec(xPos, yPos, width, height, depth, color, box, isRelative)
    }

    /**
     * 一段 HTML 原文里的全部 div 块草稿（区间坐标 = **该原文**内）。
     *
     * option=true（缓冲段）的轻量版扫描：`<div ...>` 开标签起圈区间，`</div>` 收；
     * 嵌套 div 只增减计数（与 [splitHtmlLines] 同一宽容口径）；子行 = 区间体按
     * `<br>`/裸换行粗切（缓冲段原文本就随行整段保留渲染，子行只供块模型的
     * GETDISPLAYLINE 重建与几何侧使用，不走子层的标签栈/重放机制 —— 缓冲段在原版
     * 的子解析同样跑完整状态机，这里取的是**子行文本层**的等价物；
     * TODO(verify)：缓冲段里跨子行的按钮身份重放在本层不做，语料缓冲段 div 内
     * 无跨行按钮，卡点：无对拍读数）。
     */
    private fun parseDivDrafts(html: String): List<DivDraft> {
        if (!html.contains("<div", ignoreCase = true)) return emptyList()
        val drafts = ArrayList<DivDraft>()
        var openStart = -1
        var spec: DivSpec? = null
        var childCur = StringBuilder()
        var children = ArrayList<String>()
        var nest = 0
        fun flushChild() {
            val t = childCur.toString()
            childCur.setLength(0)
            if (t.isNotEmpty()) children.add(t)
        }
        var pos = 0
        val n = html.length
        while (pos < n) {
            val lt = html.indexOf('<', pos)
            if (lt < 0) {
                if (openStart >= 0) childCur.append(html, pos, n)
                break
            }
            if (openStart >= 0) childCur.append(html, pos, lt)
            val tag = parseHtmlTag(html, lt)
            if (tag == null) {
                if (openStart >= 0) childCur.append('<')
                pos = lt + 1
                continue
            }
            if (tag.name == "div") {
                if (!tag.isClose) {
                    if (openStart < 0) {
                        openStart = lt
                        spec = parseDivSpec(tag.raw)
                        childCur.setLength(0)
                        children = ArrayList()
                        nest = 1
                    } else {
                        nest++
                        childCur.append(tag.raw)
                    }
                } else if (openStart >= 0) {
                    nest--
                    if (nest == 0) {
                        flushChild()
                        val specFinal = spec
                        if (specFinal != null) {
                            drafts.add(
                                DivDraft(
                                    spec = specFinal,
                                    range = IntRange(openStart, tag.next - 1),
                                    children = children.toList(),
                                ),
                            )
                        }
                        openStart = -1
                        spec = null
                        childCur.setLength(0)
                    } else {
                        childCur.append(tag.raw)
                    }
                }
            } else if (openStart >= 0 && tag.name == "br") {
                flushChild()
            } else if (openStart >= 0) {
                childCur.append(tag.raw)
            }
            pos = tag.next
        }
        // 未闭合的块（宽容收尾，同 [splitHtmlLines]）。
        if (openStart >= 0) {
            flushChild()
            val specFinal = spec
            if (specFinal != null) {
                drafts.add(
                    DivDraft(
                        spec = specFinal,
                        range = IntRange(openStart, n - 1),
                        children = children.toList(),
                    ),
                )
            }
        }
        return drafts
    }

    /**
     * 行内锚点：**脚本像素**与**半角格**两个投影。
     *
     * 原版 `ConsoleDivPart.PointX` 是像素游标（相对块矩形 X 的加数，CDP:42-54/:178），
     * core 的折行/落排仍要格列 ⇒ 同一趟遍历同时给出两者，禁止各自再算一份。
     */
    private data class InlineAnchor(val pxX: Int, val cellsX: Int)

    /**
     * 块锚点 = **外层文本**在块之前的行内游标（像素 + 格）—— 原版 `ConsoleDivPart.PointX`。
     *
     * 原版 `<div>` 在父行里是**零宽节点**：子行不占父行宽度（`ConsoleDivPart.SetWidth`
     * 空实现，ConsoleDivPart.cs:217-219），块闭合后父行仍在同一 x 上继续排字。
     * 所以同一行里并排的 N 张卡，锚点**必须全相等**（语料 qol 侧边栏
     * `UI_Container_Framework.ERB:698-706` 每张卡 `xpos=0`、只有 `ypos` 递增）。
     *
     * 若按「源串前缀的可见文本」量，会把**前面那些块的子行文字**也算进前缀
     * （卡片 1 的按钮标签出现在卡片 2 的源串前缀里）⇒ 锚列 4/8/12 格递增，
     * 卡片整体右移成阶梯。这里先把已解析出的块区间从源串里剔除，再走 [inlineCursor]。
     *
     * ## 为什么必须是「游标」而不是「格数 × 半格」
     *
     * 原版相对块的点位是**像素游标**：`ConsoleButtonString.CalcPointX` 逐节点
     * `PointX = num; num += node.Width`（ConsoleButtonString.cs:292-299），而节点宽里
     * `<img>` 是**像素宽**（`ConsoleImagePart.cs:66-82`）、`<shape>` 是像素、`<div>` 是 0。
     * 旧实现只数可见文本、图元被去标签剥成 0，再做「格数 × FontSize/2」，于是
     * 「图 + div 并排」的写法（语料 `Toolkits.ERB:77-81` 的 `LAYOUT_IMG_TEXT`：
     * `<img width='180px' height='180px'>` 后接 `<div xpos='20px'>`）块落回行首
     * 20px，台词压在立绘上（真机截图实证）。改用游标后，纯文本读数逐值不变
     * （文本像素 = 格 × FontSize/2，与旧口径同式），图元按真实像素推进。
     *
     * @param text 该段/该行 HTML 原文
     * @param drafts 同一段/同一行里解析出的块草稿（区间互不重叠、按位置升序）
     * @param before 当前块区间起点
     * @param basePx 段首在行内的像素偏移（缓冲路径多 span 用；直印路径 0）
     * @param baseCells 段首在行内的格偏移（同上）
     */
    private fun divAnchor(
        text: String,
        drafts: List<DivDraft>,
        before: Int,
        basePx: Int = 0,
        baseCells: Int = 0,
    ): InlineAnchor {
        if (before <= 0) return InlineAnchor(basePx, baseCells)
        val sb = StringBuilder(before)
        var cursor = 0
        for (d in drafts) {
            val start = d.range.first
            if (start >= before) break
            if (start > cursor) sb.append(text, cursor, start)
            val end = d.range.last + 1
            if (end > cursor) cursor = end
        }
        if (cursor < before) sb.append(text, cursor, before)
        val a = inlineCursor(sb.toString())
        return InlineAnchor(basePx + a.pxX, baseCells + a.cellsX)
    }

    /**
     * HTML 单行的**行内游标**：按原版「节点宽串行累加」口径走到串尾，产出
     * `(脚本像素, 半角格)` 两个投影。
     *
     * 这是 core 侧唯一一趟「行内已用宽度」遍历：文本量宽与图元量宽都用 [CellWidth] 的
     * 同一套实现（图元走 [CellWidth.graphicWidthPxOrNull] / [CellWidth.graphicCells]，
     * 与折行、制表同一把尺）。后续任何需要「这一行到这儿占多少宽」的消费者
     * （div 锚点、按钮列位、PRINTC 预算…）都应走本函数，不要再按可见文本另算一份。
     *
     * - 文本/实体：先按 [htmlUnescapeEntities] 还原（与 [htmlVisibleText] 同口径），
     *   格走 [CellWidth.of]；像素走 [textWidthPx]（宿主 [textPxOf] 真度量优先，
     *   未接线/答 null 才回落「格 × FontSize/2」的等宽近似 —— 见该方法 KDoc）
     * - `<img>` / 合法 `<shape>`：像素 = [CellWidth.graphicWidthPxOrNull]（缺 width 的
     *   `<img>` 按宿主的基图纵横比推宽），格 = [CellWidth.graphicCells]
     * - **图元取不到**（宿主已接线但查表 miss，或登记的基图高 ≤ 0）：原版单出口
     *   `Text = AltText`（`ConsoleImagePart.cs:60-65`），显式 `width` 也不生效 ⇒ 重建文案
     *   按**文本**计宽（[CellWidth.imgAltText] + [CellWidth.displayCells]，像素走
     *   [textWidthPx]，与文本段同一条路）。这与折行预算 [visibleHtmlWidth] 给的是同一个
     *   答案（[CellWidth.visibleHtmlCells] 的 miss 支），不再是「行宽说 N 格、锚点说 0」
     * - 落不到图形形态的 `<shape>`（`CellWidth.isInvalidShapeTag`，与折行同一判据）：
     *   渲染画重建文案 ⇒ 按标签原文计文本（同 [CellWidth]）
     * - `<div>` / 样式标签：0 宽（原版零宽节点，CDP:217-219）
     * - 未闭合的 `<`（串尾无 `>`）：按普通文本计（原版 `Html2PlainText` 的正则不吃它）
     */
    private fun inlineCursor(html: String): InlineAnchor {
        var px = 0
        var cells = 0
        var i = 0
        while (i < html.length) {
            if (html[i] == '<') {
                val end = CellWidth.htmlTagEnd(html, i)
                val closed = end > i && html[end - 1] == '>'
                if (closed) {
                    val tag = html.substring(i, end)
                    // `<div>` 零宽且**子行不进父行宽**（见 CellWidth.visibleHtmlCells 的同一条
                    // 说明）：整块跳过，否则 div 里的台词会被算进父行游标（选项列位/锚点偏大）。
                    if (CellWidth.isDivOpenTag(tag)) {
                        i = CellWidth.divBlockEnd(html, end)
                        continue
                    }
                    // 连续四参 rect 条带：渲染侧把它们合成一个矩形，折行预算 [visibleHtmlCells]
                    // 也只在整段末尾折一次格。本游标必须与两者同走 [CellWidth.rectBandRun]，
                    // 否则同一个 sink 里「折行说 20 格、div 锚点说 180 格」—— 0.2.46 进度条
                    // 折散那条缺陷的第三把尺（命中列位与图形实占错位）。
                    val band = CellWidth.rectBandRun(html, i, scriptFontSize.toLong())
                    if (band != null) {
                        px += band.totalScriptPx.toInt()
                        cells += CellWidth.graphicCells(band.totalScriptPx, scriptFontSize.toLong())
                        i = band.endIndex
                        continue
                    }
                    // 图元占宽的基尺 = [scriptFontSize]（**只能这一把**）：`lineWidth` /
                    // `HtmlSpan` 折行预算走的 [visibleHtmlWidth] 就是 `visibleHtmlCells(s,
                    // scriptFontSize, imageSizeOf)`；本游标若改用 [divFontSize]（未接线时是 18
                    // 的兜底），同一个 sink 里就会出现「行宽说图元 0、锚点说图元 180px」两套
                    // 答案。scriptFontSize ≤ 0 = 本装置不做图形折算（headless）⇒ 图元不占宽，
                    // 与 [visibleHtmlWidth] 逐值一致（历史「只数文本」的锚点读数也由此保住）。
                    val g = CellWidth.graphicWidthPxOrNull(tag, scriptFontSize.toLong(), imageSizeOf, frameAvailableOf)
                    if (g != null) {
                        px += g.toInt()
                        cells += CellWidth.graphicCells(g, scriptFontSize.toLong())
                    } else if (scriptFontSize > 0 && CellWidth.isImgTag(tag)) {
                        // 原版单出口（`ConsoleImagePart.cs:60-65`）：查表在尺寸计算之前，
                        // 显式 width/height 一概不生效 ⇒ 节点宽 = AltText 的文本度量（`:104-115`）。
                        // 触发面 = 图元 miss（宿主已接线但查表未命中 / 基图高 <= 0）+ 缺帧
                        // （尺寸命中而 [frameAvailableOf] 答 false —— MODERN-R12-DIVW2，与画回落
                        // R9-B 同一把文本尺；判据唯一名下见 CellWidth.imgWidthPxOrNull）。
                        // 这与 [CellWidth.visibleHtmlCells] 的 miss 支同值（`displayCells(imgAltText)`），
                        // 否则同一个 sink 里「行宽说图元占 N 格、锚点说 0」。
                        // `scriptFontSize <= 0`（headless 不折算图形）时 [visibleHtmlCells] 对图形
                        // 记 0，本支也不得计入 —— 判据就是它自己的 `graphicFontPx > 0`，不另立一套。
                        // 重建文案为 null = 标签没有 `src`（解析期 CodeEE，`HtmlManager.cs:1222-1225`）
                        // ⇒ 维持 0 格，不可达。
                        val alt = CellWidth.imgAltText(tag, scriptFontSize.toLong())
                        if (alt != null) {
                            val c = CellWidth.displayCells(alt)
                            cells += c
                            px += textWidthPx(alt, c)
                        }
                    } else if (CellWidth.isInvalidShapeTag(tag)) {
                        // 错误形态 shape（ConsoleShapePart.cs:71-74 → ConsoleErrorShapePart
                        // 文本回落）：渲染按重建文案画，折行与游标都按标签原文计文本格。
                        // 判据取 CellWidth.isInvalidShapeTag（与折行 headless 支同一份），
                        // headless 下合法图形不再被误判成错误形态文本。
                        val c = CellWidth.displayCells(tag)
                        cells += c
                        px += textWidthPx(tag, c)
                    }
                    i = end
                    continue
                }
                // 未闭合的 `<`：余下整段按文本计（原版正则 `\<[^<]*\>` 不吞它）。
                val text = htmlUnescapeEntities(html.substring(i))
                val c = CellWidth.displayCells(text)
                cells += c
                px += textWidthPx(text, c)
                break
            }
            val next = html.indexOf('<', i).let { if (it < 0) html.length else it }
            val text = htmlUnescapeEntities(html.substring(i, next))
            val c = CellWidth.displayCells(text)
            cells += c
            px += textWidthPx(text, c)
            i = next
        }
        return InlineAnchor(px, cells)
    }

    /**
     * 本行**已排内容**的脚本像素宽（跨 span 的 div 锚点基址）。
     *
     * 唯一尺 = [inlineCursor]：把本行已落进 [RowBuilder.segs] 的原文拼起来走同一趟游标
     * （按钮文字也经 `put` 进 segs，所以拼出来就是这一行真的印了什么）。
     *
     * 为什么不用 `cur.col × divFontSize/2`：接了 [textPxOf]（宿主真字体度量）之后文本像素
     * 不再等于格×半格，近似式会让「前面有 span、后面 span 里才有 div」的锚点在 span 边界
     * 跳变。像素是游标的产物，基址也必须从游标来 —— 同一个量只允许一个算法。
     *
     * 成本：只在**行内出现 div 草稿**时按块调用一次，div 行的文本量有界（语料 div 块
     * 一行 1~4 个），不做缓存是刻意的（RowBuilder 是可变增量对象，缓存必然要失效逻辑）。
     */
    private fun rowContentPx(rb: RowBuilder): Int {
        if (rb.segs.isEmpty()) return 0
        var px = 0
        for (seg in rb.segs) {
            val text = seg.sb.toString()
            // **逐段**量、不拼接：非 HTML 段是已经还原过的可见文本（`print`/`printButton`
            // 的入参），拼回整串再当 HTML 解析会把文本里的 `<`/`&…;` 当标签/实体吞掉
            // （`print("A<B>C")` 会被算成 2 格的「标签」）。HTML 段才走 HTML 游标。
            px += if (seg.kind == Kind.HTML) {
                inlineCursor(text).pxX
            } else {
                textWidthPx(text, CellWidth.displayCells(text))
            }
        }
        return px
    }

    /**
     * 一个**文本段**的脚本像素宽：**像素真值优先，格只是投影**。
     *
     * 1. 接了 [textPxOf]（宿主真字体度量）且该段答得出非负像素 ⇒ 用它。原版锚点就是
     *    像素游标（`ConsoleButtonString.CalcPointX` 的 `num += node.Width`，:292-299），
     *    文本节点宽来自 GDI+ 实测（`ConsoleStyledString.cs:75-95`、StringMeasure.cs:42-72），
     *    比例字体下与等宽近似不同值 —— 这条是那半截的移植面。
     * 2. 未接线、空段、或宿主答 null / 负数（病态读数）⇒ 回落旧算式
     *    `格 × (FontSize / 2)`（[divFontSize] 的整数半格，与接线前逐位同值）。
     *
     * **回落的纪律**：格数 [cells] 恒由 [CellWidth.of] 在调用点算好再传进来，本函数只出
     * 像素、不回写格；因此「接线 = 像素变、格不变」是可逐值对拍的两条独立读数
     * （回归尺子：`InlineCursorTextPxTest`）。
     */
    private fun textWidthPx(text: String, cells: Int): Int {
        if (text.isNotEmpty()) {
            val measured = textPxOf?.invoke(text)
            if (measured != null && measured >= 0) return measured
        }
        return cells * (divFontSize / 2)
    }

    /**
     * 草稿 → 成块（[DisplayDivBlock]）。[DivSpec.valid] 为假（width/height 缺失或属性
     * 放弃）返回 null，退回「无块」的旧行为。
     *
     * @param anchor 块锚点的行内游标（像素 + 格，见 [divAnchor]）——`<div>` 开标签处该行
     *   **外层文本**的占宽（块子行不占父行宽度）。像素进 [DisplayDivBlock.anchorPointXPx]
     *   （原版 `ConsoleDivPart.PointX` 的直接对应物），格进 [DisplayDivBlock.anchorCol]
     *   （折行/落排用）。
     * @param sourceSegment 块区间所属的行内段下标。
     */
    private fun buildDivBlock(draft: DivDraft, anchor: InlineAnchor, sourceSegment: Int): DisplayDivBlock? {
        val spec = draft.spec
        if (!spec.valid) return null
        val g = spec.geometry(divFontSize)
        // 逃逸判定（ConsoleButtonString.cs:165-185）：Top < 0 || Bottom > LineHeight。
        val top = g.pointYPx
        val bottom = g.pointYPx + g.heightPx
        val escaped = top < 0 || bottom > divLineHeightPx
        return DisplayDivBlock(
            altHeadTag = spec.altHeadTag(divFontSize),
            anchorCol = anchor.cellsX,
            anchorPointXPx = anchor.pxX,
            xOffsetPx = g.xOffsetPx,
            divXOffsetPx = g.divXOffsetPx,
            pointYPx = g.pointYPx,
            yOffsetPx = g.yOffsetPx,
            widthPx = g.widthPx,
            heightPx = g.heightPx,
            subDivisionWidthPx = g.subDivisionWidthPx,
            depth = spec.depth,
            backgroundColor = spec.color,
            margin = g.marginPx,
            padding = g.paddingPx,
            border = g.borderPx,
            radius = g.radiusPx,
            borderColors = spec.box?.color ?: emptyList(),
            isRelative = spec.isRelative,
            isEscaped = escaped,
            children = draft.children.map { DisplayDivChildLine(it) },
            sourceRange = draft.range,
            sourceSegment = sourceSegment,
        )
    }

    /**
     * 直印 HTML 的结构切行（GFX-03，语义出处见 [printHtml] 的 KDoc）。
     *
     * 只认**结构标签**（br/div 的开闭、样式标签的开放栈、p/nobr 的串级记忆），
     * 其余标签原样留在行文本里交给 render 展平；属性值（引号内）不参与标签识别
     * （原版属性是 LiteralStringWord，`title='a<br>b'` 里的 br 不切行）。
     *
     * 行的形状 = 「行首重放（上一行延续的开放状态）+ 行体 + 行尾补闭合（开放栈逆序）」，
     * 行首重放在**进入该行时**定格（[rowPrefix]），行内新出现的标签改的是下一行的重放集，
     * 不会重复进本行。
     *
     * div（CONTRACT-HTMLDIV-B1 D2）：开/闭**不断行**，只圈出块区间（区间原文**逐字节保留**
     * 在行体里，渲染层过渡期按既有 HTML 路径内联画子行文本；GETDISPLAYLINE 重建与
     * HTML_GETPRINTEDSTR 剔除按 [DivDraft.range] 圈）。区间内 `<div>` 进入**子解析帧**
     * （[DivFrame]）：子层的文本、开放标签栈、p/nobr 重放、按钮编号独立成套
     * （HM :536-544 的子 `HtmlAnalzeState` 只继承 4 个 div 状态、其余重置），`<br>` 结的是
     * **子行**（进 [DivDraft.children]），不是显示行；`</div>` 收帧时把区间原文整段补回
     * 行体、子行存进草稿。嵌套 div（原版抛 NestedTag，HM :1227-1229）宽容为只认最外层：
     * 内层开/闭只增减帧内计数，不产生新块。
     */
    private fun splitHtmlLines(src: String): List<HtmlChunk> {
        val rows = ArrayList<HtmlChunk>()
        val cur = StringBuilder()
        // 未闭合样式标签栈（开标签原文, 标签名, 按钮编号），按开序——HtmlAnalzeState.FonttagList +
        // FontStyle 的跨行延续（HtmlManager.cs:92-151），br/div 都不重置。
        val openTags = ArrayList<OpenHtmlTag>()
        // 本行**行首重放**的开标签身份（= 上一行落行时还开着的那几颗按钮），按 [rowPrefix] 的拼接序。
        var replayIds = emptyList<Pair<String, Int>>()
        // 本行行体里新开的按钮身份（按遇到序）；落行后清空，与 replayIds 拼成本行的 [HtmlChunk.buttonIds]。
        val bodyIds = ArrayList<Pair<String, Int>>()
        // p/nobr 的串级重放源：C# 的 Alignment/FlagNobr 一旦设置跨整串有效（每行都
        // SetAlignment，HtmlManager.cs:702-710），`</p>`/`</nobr>` 只置闭合标志、不清值。
        var replayP: String? = null
        var replayNobr: String? = null
        // 行级落行时的 div 草稿收集点（div 一定整体落在一条显示行内：br 在 div 内结子行）。
        val drafts = ArrayList<DivDraft>()
        // div 子解析帧栈；非空 = 正在块内。嵌套只加深帧内计数（见类 KDoc 的宽容口径）。
        val divFrames = ArrayList<DivFrame>()
        // 本行行首的重放前缀（进入该行时的开放状态快照）：只在落行后为**下一行**重算，
        // 行内新开的标签改的是下一行的重放集，不会重复进本行。
        var rowPrefix = ""

        /** 文本/标签进行体的去处：块内进帧，否则进行体。 */
        fun writer(): StringBuilder = if (divFrames.isEmpty()) cur else divFrames.last().cur

        /** 当前生效的按钮身份收集点（块内进帧的 `ids`——不随子行清空；否则行级 `bodyIds`）。 */
        fun activeIds(): MutableList<Pair<String, Int>> =
            if (divFrames.isEmpty()) bodyIds else divFrames.last().ids

        /**
         * 通用落行：把 [buf] 的体 + [prefix] 前缀 + 开放栈闭合补齐收成一行原文，返回
         * (行原文, (下一行前缀, 行按钮身份))。行级与子行共用这一套（子行的前缀/闭合按
         * 帧自己的状态算，对应 HM :536-544 子状态的「行首重放」）。
         */
        fun closeOne(
            buf: StringBuilder,
            prefix: String,
            tags: List<OpenHtmlTag>,
            pReplay: String?,
            nobrReplay: String?,
            ids: List<Pair<String, Int>>,
        ): Pair<String, Pair<String, List<Pair<String, Int>>>> {
            val body = buf.toString()
            buf.setLength(0)
            val closeAll = tags.asReversed().joinToString("") { "</${it.name}>" }
            val text = prefix + body + closeAll
            val rowIds = ids + tags.filter { it.buttonId >= 0 }.map { it.raw to it.buttonId }
            val nextPrefix = buildString {
                // 外壳序必须与原版同序：`HtmlManager.cs:393-402` 先 Append `p align='…'` 再
                // Append `nobr`。反过来写会造出**我们自己产不出但玩家会回读**的非法串：原版开
                // `p` 时查的是 `FlagNobr`（`:1113-1116` 那条复制粘贴判式，ADR-005 必须复刻），
                // 于是「nobr 在前、p 在后」的行体再走一次严格解析就抛「p 标签重复使用」——
                // 端点 0.2.35 blackshark 那条 `删除立绘履历 行21` 的真实成因就是它
                // （`HTML_GETPRINTEDSTR` 回读行体 → 再解析）。护栏见 `HtmlStrictDuplicateTagTest`。
                pReplay?.let { append(it) }
                nobrReplay?.let { append(it) }
                for (tag in tags) append(tag.raw)
            }
            return text to (nextPrefix to rowIds)
        }

        fun closeRow() {
            val (text, next) = closeOne(cur, rowPrefix, openTags, replayP, replayNobr, replayIds + bodyIds)
            rows.add(HtmlChunk(text, drafts.toList(), next.second))
            rowPrefix = next.first
            // 下一行的行首重放 = 此刻还开着的按钮（行体内新开又闭的不算，它已经在本文里结掉了）。
            replayIds = openTags.filter { it.buttonId >= 0 }.map { it.raw to it.buttonId }
            bodyIds.clear()
            drafts.clear()
        }

        /**
         * 帧内落**子行**（HM :606-648 递归子解析的 FlagBr 落点，HtmlManager.cs:650-658）。
         * 子行自身的按钮身份不在此记（抽取按整行原文 + [DivFrame.ids] 走）。
         */
        fun closeChildRow(frame: DivFrame) {
            val (text, next) = closeOne(frame.cur, frame.rowPrefix, frame.openTags, frame.replayP, frame.replayNobr, frame.replayIds)
            frame.children.add(text)
            frame.rowPrefix = next.first
            frame.replayIds = frame.openTags.filter { it.buttonId >= 0 }.map { it.raw to it.buttonId }
        }

        /** 子行残留体非空才收（原版 `list.Count > 0`，HtmlManager.cs:675-678）。 */
        fun closeChildRowIfNonEmpty(frame: DivFrame) {
            if (frame.cur.isNotEmpty()) closeChildRow(frame)
        }

        var pos = 0
        val n = src.length
        while (pos < n) {
            val ch = src[pos]
            if (ch == '\n') {
                // 串内换行符同 br（HtmlManager.cs:535/:588-592 的 HasReturn→FlagBr）；
                // ERB 多行字符串字面量里的 CRLF 把 \r 留在上一行尾会画出脏字符，剥掉。
                // 块内：结的是子行（HM :606-648 的子层 FlagBr），不是显示行。
                val frame = divFrames.lastOrNull()
                if (frame != null) {
                    if (frame.cur.isNotEmpty() && frame.cur[frame.cur.length - 1] == '\r') {
                        frame.cur.setLength(frame.cur.length - 1)
                    }
                    closeChildRow(frame)
                } else {
                    if (cur.isNotEmpty() && cur[cur.length - 1] == '\r') cur.setLength(cur.length - 1)
                    closeRow()
                }
                pos++
                continue
            }
            if (ch != '<') {
                writer().append(ch)
                pos++
                continue
            }
            if (src.startsWith("<!--", pos)) {
                // HTML 注释整段跳过（spec: HtmlManager.cs:577-587）：先 `Find("-->")`，
                // 找不到照原版抛 CodeEE（:583，zhs `Error.NotFoundCloseTag`＝
                // 「找不到注释的结束标签"-->'"）；找到则游标直接越过 `-->`，
                // 注释体内的 `<br>`/`<div>`/按钮**一律不参与**分行与标签栈
                // （旧写法把 `<!` 当未知标签逐字符续扫，注释掉的 br 会把一行劈成两行）。
                val close = src.indexOf("-->", pos + 4)
                if (close < 0) throw com.kotera.port.core.err.CodeEE("找不到注释的结束标签\"-->\"")
                pos = close + 3
                continue
            }
            val tag = parseHtmlTag(src, pos)
            if (tag == null) {
                // 无 '>' 的孤立 '<'：原版抛 CodeEE（HtmlManager.cs:597-599），宽容当文本。
                writer().append('<')
                pos++
                continue
            }
            when (tag.name) {
                // br：null 分段语义——总是落行（空也落，PrintStringBuffer.cs:209-215）。
                // 标签本身剥除：null 不该出现在行文本里。块内：结子行（div 不断行）。
                "br" -> {
                    val frame = divFrames.lastOrNull()
                    if (frame != null) closeChildRow(frame) else closeRow()
                    pos = tag.next
                }
                "div" -> if (tag.isClose) {
                    val frame = divFrames.lastOrNull()
                    if (frame != null) {
                        frame.nest--
                        if (frame.nest == 0) {
                            // 收帧：块区间原文（含 `</div>`）整段补回行体；区间坐标按行体
                            // 的当前长度倒推 —— 行体 = rowPrefix + cur，rowPrefix 在行中恒定。
                            divFrames.removeAt(divFrames.lastIndex)
                            closeChildRowIfNonEmpty(frame)
                            val startInRow = frame.startInRow
                            val endInRow = rowPrefix.length + cur.length + (tag.next - frame.srcStart)
                            cur.append(src, frame.srcStart, tag.next)
                            drafts.add(
                                DivDraft(
                                    spec = frame.spec,
                                    range = IntRange(startInRow, endInRow - 1),
                                    children = frame.children.toList(),
                                ),
                            )
                            // 块子行里的按钮身份并进行级表：extractHtmlOptions 扫整行原文时
                            // 按原文领号，右侧栏才能并出「同一颗按钮」。
                            bodyIds.addAll(frame.ids)
                        }
                    }
                    // 多余的 </div>（C# 抛 UnexpectedCloseTag，HtmlManager.cs:1029-1035）：丢弃标记。
                    pos = tag.next
                } else {
                    if (divFrames.isEmpty()) {
                        // 开块：区间起点按「行体已写长度」记（rowPrefix 恒定、cur 只增）。
                        val spec = parseDivSpec(tag.raw)
                        divFrames.add(
                            DivFrame(
                                spec = spec,
                                srcStart = pos,
                                startInRow = rowPrefix.length + cur.length,
                            ),
                        )
                    } else {
                        // 嵌套开块：只加深计数（宽容口径见 [splitHtmlLines] 类 KDoc）。
                        divFrames.last().nest++
                    }
                    pos = tag.next
                }
                "p" -> {
                    if (!tag.isClose) {
                        if (divFrames.isEmpty()) replayP = tag.raw else divFrames.last().replayP = tag.raw
                    }
                    writer().append(tag.raw)
                    pos = tag.next
                }
                "nobr" -> {
                    if (!tag.isClose) {
                        if (divFrames.isEmpty()) replayNobr = tag.raw else divFrames.last().replayNobr = tag.raw
                    }
                    writer().append(tag.raw)
                    pos = tag.next
                }
                // 样式/按钮/作废区间标签：原文进行体，开放状态进栈供跨行重放（按钮跨 br 时值延续，
                // HtmlAnalzeState.CurrentButtonTag 同为串级状态，HtmlManager.cs:841-852）。
                // `clearbutton` 进重放集：它打开期间的按钮在原版全部降级成非按钮
                // （HtmlManager.cs:1549-1551），而 eraTW 的 CLEARLINE 重绘会让这个区间
                // **横跨两条显示行**（地图页 `<clearbutton>…<br>…</clearbutton>`）。
                // 补上闭合/重放后每一行都自含区间，抽取与渲染两侧都不用再记跨行状态。
                // `button` 的开标签额外领一个源按钮编号：重放行抽到的是同一个编号，
                // 右侧栏据此知道「这两行是同一颗按钮」，而不是两颗同值的按钮。
                // 块内：状态进帧（HM :536-544 子状态重置 —— 父行的开放栈不漏进块）。
                "font", "b", "i", "u", "s", "button", "nonbutton", "clearbutton" -> {
                    val frame = divFrames.lastOrNull()
                    val tags = frame?.openTags ?: openTags
                    if (tag.isClose) {
                        val idx = tags.indexOfLast { it.name == tag.name }
                        if (idx >= 0) tags.removeAt(idx)
                    } else {
                        val buttonId = if (tag.name == "button") nextButtonGroupId++ else ID_UNKNOWN
                        tags.add(OpenHtmlTag(tag.raw, tag.name, buttonId))
                        if (buttonId >= 0) activeIds().add(tag.raw to buttonId)
                    }
                    writer().append(tag.raw)
                    pos = tag.next
                }
                else -> {
                    // 其余标签（img/shape/未知名）：结构无关，原文保留。
                    writer().append(tag.raw)
                    pos = tag.next
                }
            }
        }
        // 未闭合的块（原版 :667-670 抛 TagIsNotClosed）：宽容收帧，子行与区间按现状成块。
        while (divFrames.isNotEmpty()) {
            val frame = divFrames.removeAt(divFrames.lastIndex)
            closeChildRowIfNonEmpty(frame)
            val startInRow = frame.startInRow
            val endInRow = rowPrefix.length + cur.length + (src.length - frame.srcStart)
            cur.append(src, frame.srcStart, src.length)
            drafts.add(
                DivDraft(
                    spec = frame.spec,
                    range = IntRange(startInRow, endInRow - 1),
                    children = frame.children.toList(),
                ),
            )
            bodyIds.addAll(frame.ids)
        }
        // 尾行：C# 只在还有节点时收尾（HtmlManager.cs:675-678 的 list.Count > 0）。
        // 「节点」= 可见文本非空（空白字符也是节点，ConsoleStyledString 照建）**或含图形标签**
        // （img/shape 在 HtmlManager.cs:279-280 与 br 同列特殊处理，产 ConsoleImagePart /
        // ConsoleShapePart 节点——纯图行没有可见文本也必须留行，否则屏上图整行消失）
        // **或含 div 覆盖块**（块是零宽节点但确实在父节点表里，HtmlManager.cs:646 ——
        // 只有块的行在原版照样成行，ConsoleButtonString 承载零宽 div 节点）；
        // 闭标签尾巴（如 </nobr>）剥完为空 → 丢弃，避免多出一条原版没有的空行。
        val tail = cur.toString()
        if (cur.isNotEmpty() && (drafts.isNotEmpty() || htmlVisibleText(tail).isNotEmpty() || GRAPHIC_TAG_REGEX.containsMatchIn(tail))) {
            closeRow()
        }
        return rows
    }

    /**
     * 从 `pos` 处的 `<` 起解析一个标签：名字（字母数字）、引号感知地跳到标签收尾 `>`。
     * 属性值里的 `<`/`>` 不参与（原版属性是字符串字面量）；找不到 `>` 返回 null。
     */
    private fun parseHtmlTag(src: String, start: Int): HtmlTagInfo? {
        var i = start + 1
        val isClose = i < src.length && src[i] == '/'
        if (isClose) i++
        val nameStart = i
        while (i < src.length && (src[i].isLetterOrDigit() || src[i] == '_')) i++
        if (i == nameStart) return null
        val name = src.substring(nameStart, i).lowercase()
        var quote = '\u0000'
        while (i < src.length) {
            val c = src[i]
            if (quote != '\u0000') {
                if (c == quote) quote = '\u0000'
            } else if (c == '\'' || c == '"') {
                quote = c
            } else if (c == '>') {
                break
            }
            i++
        }
        if (i >= src.length) return null
        return HtmlTagInfo(name, isClose, src.substring(start, i + 1), i + 1)
    }

    /** 开标签原文里的单个属性值（引号/裸值）；属性无值返回空串，找不到该属性返回 null。 */
    private fun tagAttrValue(raw: String, want: String): String? {
        var i = 1 // 跳 '<'（调用方保证是开标签）
        while (i < raw.length && !raw[i].isWhitespace() && raw[i] != '>') i++ // 跳标签名
        while (i < raw.length) {
            while (i < raw.length && raw[i].isWhitespace()) i++
            if (i >= raw.length || raw[i] == '>') return null
            if (raw[i] == '/') {
                i++
                continue
            }
            val nameStart = i
            while (i < raw.length && raw[i] != '=' && !raw[i].isWhitespace() && raw[i] != '>') i++
            val name = raw.substring(nameStart, i).lowercase()
            while (i < raw.length && raw[i].isWhitespace()) i++
            if (i >= raw.length || raw[i] != '=') {
                if (name == want) return ""
                continue
            }
            i++ // '='
            while (i < raw.length && raw[i].isWhitespace()) i++
            if (i >= raw.length) return if (name == want) "" else null
            val quote = raw[i]
            if (quote == '\'' || quote == '"') {
                val end = raw.indexOf(quote, i + 1).let { if (it < 0) raw.length else it }
                if (name == want) return raw.substring(i + 1, end)
                i = if (end < raw.length) end + 1 else raw.length
            } else {
                val valueStart = i
                while (i < raw.length && !raw[i].isWhitespace() && raw[i] != '>') i++
                if (name == want) return raw.substring(valueStart, i)
            }
        }
        return null
    }

    /**
     * spec: EmueraConsole.cs:2867-2869 PrintHTMLIsland → _htmlElementList.AddRange。
     *
     * 与 [htmlIslands] 同锁（`displayLines` 监视器，见类文档线程模型）。空串早退留在锁外：
     * 它不碰任何共享状态，只是少取一次无竞争的锁，可观察结果与改锁前的 `if (text.isNotEmpty())`
     * 逐字相同（原版空串走 `Html2DisplayLine` 得到零行、`AddRange` 空数组，等价于不追加：
     * HtmlManager.cs:675-677 + PrintStringBuffer.cs:198-201 + EmueraConsole.cs:2869）。
     * 临界区里只有 `ArrayList.add`，没有任何外部回调 ⇒ 不会与别的路径组成锁序环。
     */
    override fun addHtmlIsland(text: String) {
        if (text.isEmpty()) return
        synchronized(displayLines) {
            islands.add(text)
            islandsVersion++
            val opts = extractHtmlOptions(text)
            if (opts.isNotEmpty()) {
                val generation = stampButtonGeneration()
                islandOptions.addAll(opts.map { it.copy(generation = generation) })
                // 浮岛不自增 revision（见 [revision] 的 KDoc），但它的按钮要进帧口径快照：
                // 下一个让出边界重算一次即可（不清 `islandOptions` 的世代判定，收集时按世代过滤）。
                optionsDirty = true
            }
        }
    }

    /** spec: EmueraConsole.cs:2871-2874 ClearHTMLIsland。锁口径同 [addHtmlIsland]。 */
    override fun clearHtmlIslands() {
        synchronized(displayLines) {
            islands.clear()
            islandsVersion++
            islandOptions.clear()
            optionsDirty = true
            // 浮岛被清 = 那一屏按钮已经不存在；别让上一次等待的快照在 UI 上残留。
            optionSnapshot = emptyList()
        }
    }

    /**
     * PrintError：先 flush 待决缓冲，再用**默认样式**（不使用用户 SETCOLOR/FONTSTYLE/SETFONT）
     * 输出一条独立、强制左对齐、不折行的行（EmueraConsole.cs:3098-3115：
     * UseUserStyle=false + PrintPlainwithSingleLine + addDisplayLine(force_LEFT:true)）。
     */
    override fun printError(text: String) {
        if (text.isEmpty()) return
        // 错误画面必须可见：即便帧闸冻结（错误常发生在 REDRAW 0 段内 / 让出边界之间），
        // 也先解冻发布一次——原版错误行 PrintError 后 state=Error，主循环会强制画出来。
        publishFrame()
        flushPending(force = false)
        // 原版顺序（EmueraConsole.cs:3107-3110）：先 PrintFlush，**再**写 UseUserStyle=false，
        // 然后打印错误行。写在 flush 之后是必须的——已经排进缓冲的段按旧样式结掉，
        // 只有此后入缓冲的内容才回默认样式。这条写假是**粘滞**的：原版没有配对写回，
        // 下一条 PRINT 系语句才会写真（ConsoleSink.setUseUserStyle 的 KDoc）。
        useUserStyle = false
        val seg = Segment(text, defaultForeColor, 0, defaultFontName, Kind.ERROR)
        appendGroup(
            listOf(
                DisplayLine(
                    isLineEnd = true,
                    segments = listOf(seg),
                    isLogicalLine = true,
                    alignment = Alignment.LEFT,
                    // PrintPlainwithSingleLine → FlushSingleLine(nobr: true)（EmueraConsole.cs:3361-3373、
                    // PrintStringBuffer.cs:170-177）。
                    noBreak = true,
                )
            )
        )
    }

    // ------------------------------------------------------------------
    // 内部：待决缓冲与布局
    // ------------------------------------------------------------------

    private sealed interface PendingSpan

    @Suppress("LongParameterList")
    private class TextSpan(
        val text: String,
        val kind: Kind,
        val fore: Int,
        val style: Int,
        val font: String,
        /**
         * 本段是否自成一组自动按钮（PRINTC/PRINTLC 的定宽段）。
         *
         * 原版 `PrintC` 走 `Append(str, Style, force_button: true)`（EmueraConsole.cs:3229-3235），
         * `Append` 在追加**前后**各调一次 `fromCssToButton`（PrintStringBuffer.cs:73-76、:97-100）：
         * 前一次把已缓冲文本转成按钮，后一次把 PRINTC 文本单独转成按钮 ⇒ `[n]` 只在本段内
         * 找配对，不会把前面的普通文本一起吞进按钮。本类用这个标记在 [splitAutoButtons]
         * 的节点组上切一刀，行为等价且不必提前 flush。
         */
        val forceButtonGroup: Boolean = false,
        /** 本段打印时的显式前景色；null = 默认样式（见 [currentExplicitFore]）。 */
        val colorRgb: Int? = null,
    ) : PendingSpan

    @Suppress("LongParameterList")
    private class ButtonSpan(
        val text: String,
        val value: Any,
        val fore: Int,
        val style: Int,
        val font: String,
        /**
         * 本片所属的**源按钮**编号（同一 `ConsoleButtonString` 的多个样式片共用一个编号）。
         *
         * 原版一条按钮是 `ConsoleButtonString` 实例，它的 `StrArray` 可以装多个样式节点
         * （ConsoleButtonString.cs:19、:296-303），而**两次 `AppendButton` 恒是两条**
         * （PrintStringBuffer.cs:103-123 每次都 `fromCssToButton` 后再 `createButton`）。
         * 落到整数网格上：同一源按钮的相邻片列号相接且值相同，两次显式 PRINTBUTTON 即使
         * 值相同列号也相接 —— 只看「列号 + 值」分不开这两种，必须带编号。
         */
        val groupId: Int,
        /** 按钮来源：`PRINTBUTTON` 显式 vs `[N]` 自动。HTML 由 [HtmlSpan] 单独解析。 */
        val origin: OptionOrigin,
        /** 这条源按钮的完整可见文本（跨样式片/折行时保持同一份，UI 不再拼）。 */
        val label: String,
        /** 这条源按钮创建时的显式前景色；null = 默认样式。 */
        val colorRgb: Int? = null,
    ) : PendingSpan

    private class HtmlSpan(
        val text: String,
        val option: Boolean,
        val fore: Int,
        val style: Int,
        val font: String,
        /** `option=true` 时这段 HTML 里的按钮（列号相对段首；排版时再加行内偏移）。 */
        val htmlOptions: List<HtmlOption> = emptyList(),
        /**
         * `option=true` 时这段 HTML 里的 div 覆盖块草稿（区间坐标 = [text] 内）。
         * 缓冲段在 flush 落行时整段原文进一个段（[layoutRows] 的 HtmlSpan 分支），
         * 区间直接有效；被 [splitAutoButtons] 切散的残段文本对不上原文，区间作废
         * （块丢弃，与切散路径的可见文本降级同一处置）。
         */
        val divDrafts: List<DivDraft> = emptyList(),
    ) : PendingSpan

    private class SegBuilder(
        val kind: Kind,
        val fore: Int,
        val style: Int,
        val font: String,
        val htmlOption: Boolean = false,
    ) {
        val sb = StringBuilder()

        fun sameStyle(kind: Kind, fore: Int, style: Int, font: String): Boolean =
            this.kind == kind && this.fore == fore && this.style == style && this.font == font

        fun build(): Segment = Segment(sb.toString(), fore, style, font, kind, htmlOption)
    }

    private class RowBuilder(
        val alignment: Alignment,
    ) {
        var col = 0
        val segs = ArrayList<SegBuilder>()
        val buttons = ArrayList<Button>()
        /** 本行 HTML 按钮（列号已加上本行内的段偏移）。 */
        val htmlOptions = ArrayList<HtmlOption>()
        /** 本行的零宽覆盖块（div，CONTRACT-HTMLDIV-B1 D2；见 [DisplayLine.divBlocks]）。 */
        val divBlocks = ArrayList<DisplayDivBlock>()

        /**
         * 记一条按钮区间。**只有同一个源按钮**（[groupId] 相同）的相邻、同值片才并成一条：
         * 原版一条 `ConsoleButtonString` 可以横跨多个样式段（自动按钮的整串分支
         * `ButtonStringCreator.cs:63-73`，以及 `createButtons` 按字符切分后把多个样式段装进
         * 同一个按钮，PrintStringBuffer.cs:347-387），在整数网格里就是「列号相接、值相同、
         * 同一源按钮」；命中表只该有**一条**（`ConsoleDisplayLine.Buttons` 的条数口径）。
         *
         * 两次显式 `PRINTBUTTON` 即使值相同也**不并**：原版是两条 `ConsoleButtonString`
         * （PrintStringBuffer.cs:103-123），`Buttons` 数组长度 2（ConsoleDisplayLine.cs:18,28 的
         * `buttons` 字段 + ConsoleButtonString.cs:296-303 的节点列推进）。
         * 列号 + 值相同的事实只说明两条命中区间相接、回环串一样，不说明它们是同一条。
         *
         * 源身份落在 [Button.groupId] 上（旧实现另开一条 `buttonGroups` 平行表记它），
         * 折行/PRINTN 续行合并时随 `copy` 一起走，右侧栏据此认「同一条按钮的重放」。
         */
        @Suppress("LongParameterList")
        fun addButton(
            start: Int,
            end: Int,
            value: Any,
            groupId: Int,
            origin: OptionOrigin = OptionOrigin.EXPLICIT,
            label: String = "",
            generation: Long,
            colorRgb: Int? = null,
        ) {
            val last = buttons.lastOrNull()
            if (last != null && groupId != ID_UNKNOWN &&
                last.endCol == start && last.value == value && last.groupId == groupId
            ) {
                // 同一源按钮跨段/折行：标签用源按钮的完整文本，不把分片重复拼接；
                // 颜色同样取第一个非 null 的分片（同一条 ConsoleButtonString 共享样式）。
                buttons[buttons.lastIndex] = Button(
                    startCol = last.startCol,
                    endCol = end,
                    value = value,
                    origin = last.origin,
                    label = last.label.ifEmpty { label },
                    generation = last.generation,
                    groupId = groupId,
                    colorRgb = last.colorRgb ?: colorRgb,
                )
            } else {
                buttons.add(Button(start, end, value, origin, label, generation, groupId, colorRgb))
            }
        }

        fun put(text: String, width: Int, kind: Kind, fore: Int, style: Int, font: String) {
            val last = segs.lastOrNull()
            if (last != null && last.kind == kind && last.fore == fore && last.style == style && last.font == font) {
                last.sb.append(text)
            } else {
                val b = SegBuilder(kind, fore, style, font)
                b.sb.append(text)
                segs.add(b)
            }
            col += width
        }

        /** [TextSpan] 区间排版：直接 append 源串切片，排版热循环免逐码位 substring 分配。 */
        fun putRange(span: TextSpan, start: Int, end: Int, width: Int) {
            val last = segs.lastOrNull()
            if (last != null && last.sameStyle(span.kind, span.fore, span.style, span.font)) {
                last.sb.append(span.text, start, end)
            } else {
                val b = SegBuilder(span.kind, span.fore, span.style, span.font)
                b.sb.append(span.text, start, end)
                segs.add(b)
            }
            col += width
        }

        /** [ButtonSpan] 区间排版（样式 Kind 固定为 [Kind.BUTTON]），语义同 [put]。 */
        fun putRange(span: ButtonSpan, start: Int, end: Int, width: Int) {
            val last = segs.lastOrNull()
            if (last != null && last.sameStyle(Kind.BUTTON, span.fore, span.style, span.font)) {
                last.sb.append(span.text, start, end)
            } else {
                val b = SegBuilder(Kind.BUTTON, span.fore, span.style, span.font)
                b.sb.append(span.text, start, end)
                segs.add(b)
            }
            col += width
        }

        fun putRaw(
            text: String,
            width: Int,
            kind: Kind,
            fore: Int,
            style: Int,
            font: String,
            htmlOption: Boolean = false,
        ) {
            val b = SegBuilder(kind, fore, style, font, htmlOption)
            b.sb.append(text)
            segs.add(b)
            col += width
        }

        /**
         * 折行产行的行尾标志缺省 **true**，与原版构造缺省逐字一致：
         * `ConsoleDisplayLine.IsLineEnd` 字段初值为 true（ConsoleDisplayLine.cs:16），
         * 构造函数的 `lineEnd` 形参也缺省 true（:32，赋值在 :47），而
         * `ButtonsToDisplayLines` 的三处建行点（PrintStringBuffer.cs:193 → :211/:242/:261）
         * **都不传** `lineEnd` ⇒ 一次 flush 折出的每一排都带着 true。
         *
         * 「这一排不把逻辑行结掉」这件事在原版只发生在**末排**上：
         * `Flush` 建行之后单独改写 `array[^1].IsLineEnd = isLastLineEnd`（:183）。
         * 本仓同一形状由 [flushPending] 去改末排，故这里必须给 true 而不是 false ——
         * 给 false 会把「逻辑行未完」这件事抄到每一排上，计数门（[appendGroup]，
         * 对照 EmueraConsole.cs:2971-2977 只认组内首排）于是读不到组内首排的行尾，
         * PRINTN 折行的待决窗口比原版少数一枚逻辑行（AUD-h3-linecount）。
         */
        fun build(isLogical: Boolean, temporary: Boolean): DisplayLine = DisplayLine(
            isLineEnd = true,
            segments = segs.map { it.build() },
            buttons = buttons.toList(),
            htmlOptions = htmlOptions.toList(),
            isLogicalLine = isLogical,
            isTemporary = temporary,
            alignment = alignment,
            divBlocks = divBlocks.toList(),
        )
    }

    private val pending = ArrayList<PendingSpan>()

    /**
     * 显示行 + HTML 浮岛共用的**唯一监视器**（本类只有这一把锁；口径见类文档线程模型）。
     *
     * 类型是 `kotlin.collections.ArrayDeque`：热路径上 `removeAt(0)`（MaxLog 淘汰）与按下标
     * 读取均为 O(1)，而 `ArrayList.removeAt(0)` 是 O(n) 搬迁（900 行日志逐条淘汰时最坏
     * 一次搬 899 行）。`add(0, …)` 仍为 O(n)，但只出现在 `CLEARLINE` 的 MaxLog 补行分支。
     */
    private val displayLines = ArrayDeque<DisplayLine>()

    /**
     * 一条逻辑行的重排底稿（LIVE-REFLOW；仅 [reflowEnabled] 时存在）。
     *
     * 为什么不能从 [DisplayLine.segments] 反推：折行后的行里按钮区间、`HtmlOption` 列号、
     * 对齐/背景色、按钮世代、serial 都已按行切碎，跨行拼回去得不到「折行前」的段列表。
     * 所以这里存**折行前**的一手材料，[resize] 用同一套 [layoutRows] 重新排版。
     *
     * @property spans [splitAutoButtons] 之后、[layoutRows] 折行之前的段列表。自动按钮的
     *   `groupId` 因此跨重排稳定（重排不再发新号）；null = 宽度无关行（不重排）。
     * @property temporary REUSELASTLINE 临时行标记（原样保留，见 [DisplayLine.isTemporary]）。
     * @property nobr 本组原本就不折行（宽度无关）。
     * @property lineEnd 末排的行结束标志（PRINTN 未结行为 false，重排后仍未结）。
     * @property alignment 组内每排的对齐快照（排版本着记录值，不读当前值）。
     * @property buttonGenerations `groupId -> 建行时实际盖下的 generation`。重排只查这张表，
     *   **绝不**再调 [stampButtonGeneration]：等待中的可点按钮靠世代判定，重排改世代会让它失效。
     * @property logicalId 稳定的逻辑行身份（仅为后续内联图形锚点留字段，本波不消费）。
     * @property rows 当前落在 [displayLines] 里的物理行（与列表中的对象同一引用），
     *   头部被淘汰时从这里裁，重排时整段替换。
     * @property frozen true = 不再重排（头部被 MaxLog 淘汰过前半截、或合并来源不可重排，
     *   剩余行原样冻在列表头部）。
     */
    private class LineRecord(
        val spans: List<PendingSpan>?,
        val temporary: Boolean,
        val nobr: Boolean,
        val lineEnd: Boolean,
        val alignment: Alignment,
        val buttonGenerations: Map<Int, Long>,
        val logicalId: Long,
        val rows: ArrayList<DisplayLine> = ArrayList(),
        var frozen: Boolean = false,
    ) {
        /** 能否按新宽度重排：有折行前材料且没被淘汰截断。 */
        val reflowable: Boolean get() = !frozen && spans != null
    }

    /**
     * 逻辑行 journal（null = 开关关闭，零额外状态）。
     *
     * 不变式：`displayLines == journal.flatMap { it.rows }`（顺序一致），并且在
     * `synchronized(displayLines)` 内维护 —— 四个维护点：
     * [journalAppendLocked]（入列）、[journalRemoveTailRow]（尾部摘行）、
     * [journalRemoveHeadRow]（MaxLog 淘汰头部）、[journalInsertHeadRow]（MaxLog 补行）。
     */
    private val journal: ArrayDeque<LineRecord>? = if (reflowEnabled) ArrayDeque() else null

    /** 逻辑行身份发号器（只有 [journal] 存在时才会递增，见 [LineRecord.logicalId]）。 */
    private var nextLogicalId = 0L

    /** 受 [displayLines] 监视器保护：写点 [addHtmlIsland]/[clearHtmlIslands]，读点 [htmlIslands]。 */
    private val islands = ArrayList<String>()

    /** 浮岛内容水位（见 [htmlIslandsVersion]）；只在 `synchronized(displayLines)` 内递增。 */
    @Volatile
    private var islandsVersion: Long = 0L

    /** 当前浮岛里的 `<button>`（与 [islands] 同锁；浮岛清空时一起清）。 */
    private val islandOptions = ArrayList<HtmlOption>()

    /** 原版 PrintStringBuffer.isLastLineEnd 初值 true（PrintStringBuffer.cs:24）。 */
    private var pendingLineEnd = true

    /**
     * 下一条**源按钮**的编号（[ButtonSpan.groupId]、[HtmlOption.groupId] 与 HTML 开标签的
     * 跨行重放都从这里取号，见 [takeHtmlButtonSource]）。
     *
     * 只为「同一源按钮的多个样式片/重放行」与「两条相邻同值显式按钮」不给并成一条（见
     * [RowBuilder.addButton] 与 [dedupeOptions] 的 KDoc），不是原版的字段：原版是对象身份
     * （`ConsoleButtonString` 实例），本仓在整数网格上用单调编号表达同一件事。
     * 单线程单 VM（ADR-003），不自增线程安全，也不需要跨 flush 复位 —— 只比相等。
     */
    private var nextButtonGroupId = 0

    /** 显示行的单调序号发号器（写侧 VM 线程；读侧只读已落行的 [DisplayLine.serial]）。 */
    private var lineSerial = 0L

    /**
     * 已入列的显示行号计数 —— 原版 `lineNo`（EmueraConsole.cs:220，读出口 :507
     * `GetLineNo => lineNo`）。折行的每一排各占一号，与逻辑行无关。
     *
     * 递增在 [appendGroup]（:2970 的 `lineNo++`，同一处还有 `== int.MaxValue` 归零回绕
     * :2979-2983），递减在 [deleteRowsLocked]（:3013 的 `lineNo--`）。
     * 两个**控制流**用途（原版都是这样用的，不是日志）：
     * 1. [deleteRowsLocked] 的 MaxLog 补行判据 `lineNo > displayLineList.Count`（:3026）——
     *    它等价于「头部已经淘汰过行」，用 `size + deletedLines` 推不出来（CLEARLINE 的
     *    `lineNo = 0` 分支会把这层关系打断），所以必须真维护一个计数器；
     * 2. 绘制偏移 `shift = (GetLineNo > MaxLog) ? GetLineNo - MaxLog : 0`（:1865-1868、:2402）。
     *    移植侧的滚动偏移由 render 侧 `LogBuffer.totalLines` 独立建模（`render/scroll/LogBuffer.kt`），
     *    本字段不喂它 —— 两处口径同源（都是「已入列排数」），但各自持有。
     *
     * 写入全在 `synchronized(displayLines)` 内；读侧拿到的值只作诊断，不做跨线程判据。
     */
    var lineNo: Int = 0
        private set

    /**
     * 被淘汰/删除的显示行数 —— 原版 `deletedLines`（EmueraConsole.cs:224，读出口 :511
     * `DeletedLines => deletedLines`）。
     *
     * 原版三个写点：`addDisplayLine` 头部淘汰 +1（:2995）、`deleteLine` 列表降到
     * `MaxLog - 1` 时 +1（:3024）、`deleteLine` 收尾 `-= argNum`（:3050）。
     * **原版内部无消费者**（`DeletedLines` 这个 public 属性在 emuera 里一次都没被读），
     * 纯记账；本仓照抄是为了让 [deleteRowsLocked] 的 :3022-3025 那一句有落点、不出现
     * 「读到一条没有实现的语句就跳过」的静默偏差。ADR-005：原版怎么记就怎么记，
     * 包括 `CLEARLINE` 负参数会把它加上去、删不足时会把它扣成负数。
     */
    var deletedLines: Long = 0L
        private set

    /**
     * 按钮世代状态（原版 `EmueraConsole.cs:104-112` 的四个字段 + `:770-823` 两条方法）。
     *
     * 按钮对象打印时盖 [newButtonGeneration] 并调 [stampButtonGeneration]；等待入口调
     * [newGeneration] 决定「哪些世代还算当前页」。语义与原版逐句一致，只有
     * `lastInputLine` 的身份位由宿主经 [InputRequest.scriptLine] 提供（未接线时退回行水位）。
     */
    private var lastButtonIsInput = true
    private var updatedGeneration = false

    /**
     * 当前可点世代。写点在 VM 线程（打印/等待），**读点还有 UI 线程**
     * （[displayOptions] 的兜底路径）⇒ 必须 volatile，否则轮询屏的右侧栏可能长期
     * 看到旧世代（表现为“上一个场景的按钮还在”）。
     */
    @Volatile
    private var lastButtonGeneration = 0L
    private var newButtonGeneration = 0L

    /** 上一次等待的脚本行身份（原版 `LogicalLine lastInputLine`；`Long.MIN_VALUE` = 还没等待过）。 */
    private var lastInputLine = Long.MIN_VALUE

    /**
     * 当前等待页的选项快照（世代 + 等待类型过滤后）。UI 线程只读，必须可见。
     *
     * 写点只有 [noteInputWait]（VM 线程）；读点 [currentOptions]（UI 线程）。列表本身
     * 不可变，读侧拿到的是整份快照，不存在半更新态。
     */
    @Volatile
    private var optionSnapshot: List<ConsoleOption> = emptyList()

    /**
     * 最近一次等待请求（HYB-1 语义拦截装置的数据源之一）。
     *
     * 语义页必须知道「这一页在等什么」才能判定可点性与等待形态；而 [noteInputWait] 的入参
     * 是唯一的真源，此前没有对外读数。写点只有 [noteInputWait]（VM 线程），读点
     * [currentWait]（UI 线程）⇒ volatile。
     *
     * 只记**最近一次**，不按有效性出闸：等待是否还在进行由调用方用输入队列的
     * `isAwaiting` 判定（本类不知道队列状态，凭空猜会把旧页当新页发布）。
     */
    @Volatile
    private var waitRequest: InputRequest? = null

    /** 非取值等待页的稳定锁定（见 [idleOptions] / [awaitingAnyKeyPage]）。VM 写、UI 读。 */
    @Volatile
    private var anyKeyPageHeld = false

    @Volatile
    private var idleOptionsHeld = false

    private var foreColor: Int? = null
    private var backColor: Int? = null
    private var styleMask = 0
    private var fontNameCur = defaultFontName
    private var align = Alignment.LEFT

    /**
     * 原版 `EmueraConsole.UseSetColorStyle`（EmueraConsole.cs:469，取值器 :471-489）。
     * 出厂 true；PRINTD / PRINTDATAD 族在方法体开头写成 `!IsPrintDFunction()`
     * （FunctionIdentifier.cs:180、:277；D 后缀置位 :141-145 与 :244-248，判定 :4240-4243），
     * 其后共五处无条件写回 true（:227、:317、ExpressionMediator.cs:68、
     * Process.cs:1111 / :1130 / :1150）。完整口径与「为什么这里只有一轴」见
     * 接口侧 [ConsoleSink.setUseSetColorStyle] 的 KDoc。
     * 只影响 [currentFore] 的解析，[foreColor] 本体与 GETCOLOR 读数都不动
     * （原版 GETCOLOR 读的也是 userStyle.Color，FunctionMethodCreator.cs:3662）。
     */
    private var useSetColorStyle = true

    /**
     * 原版 `EmueraConsole.UseUserStyle`（EmueraConsole.cs:467，取值器 :471-489 的第一条分支）。
     *
     * 出厂 **false**：C# `bool` 字段默认值，原版进程启动即如此；第一条 PRINT 语句
     * （FunctionIdentifier.cs:179 / :276、Process.cs:1110 / :1129 / :1149）才把它写成 true。
     * 写假的六处（:764 `ThrowError`、:2575 `GotoTitle`、:2607 Ctrl+Z、:3094 `PrintSystemLine`、
     * :3108 `PrintError`、:3127 `PrintErrorButton`）全在控制台内部流程，完整表见接口侧
     * [ConsoleSink.setUseUserStyle] 的 KDoc。
     *
     * **粘滞**：写假之后只有下一条 PRINT 系语句会写回真。因此 `PrintError` 之后的
     * `PRINTSINGLE`（`ExpressionMediator.cs:68` 只复位 UseSetColorStyle）在原版也是默认样式 ——
     * 本类不擅自「打完就还原」。
     *
     * 只影响**此后入缓冲的段**：三件样式（前景 / 字型位 / 字体名）在入缓冲时快照，
     * 已排好的显示行不回溯改写；[foreColor]/[styleMask]/[fontNameCur] 三个字段本体与
     * GETCOLOR / GETSTYLE / GETFONT 的读数都不动（原版 `StringStyle => userStyle`，
     * EmueraConsole.cs:491，与 UseUserStyle 无关）。
     */
    private var useUserStyle = false

    /**
     * 打印段前景色解析 = 原版 `Style` getter 的取色支（EmueraConsole.cs:471-489）：
     *
     * - `!useUserStyle`（系统行 / 错误行）⇒ `defaultStyle.Color`，**不看** [useSetColorStyle]；
     * - 非窗口（useSetColorStyle=true）用 userStyle（[foreColor] 未设即回落默认色）；
     * - D 系窗口（false）恒为默认色 —— 原版两分支「userStyle.Color == defaultStyle.Color →
     *   userStyle」与「否则 defaultStyle.Color」的实际取值相同。
     *
     * `defaultStyle.Color` 在原版是装载期取的 `Config.ForeColor`（EmueraConsole.cs:206-208
     * 两个 StringStyle 都以它构造），本仓取构造参数 [defaultForeColor]：缺省是工厂常量
     * [DEFAULT_FORE_COLOR]（`ConfigData.cs:68` = `Color.FromArgb(192,192,192)`），
     * 装配层（`proc/GameSession`）按 `TEXT COLOR` 条目现值喂入（语料 `emuera.config:24`
     * 与工厂常量同值 ⇒ 基准读数不变）。RESETCOLOR 的落点（FunctionIdentifier.cs:1501
     * `SetStringStyle(Config.ForeColor)`）在这里同样吃 [defaultForeColor]。
     */
    private fun currentFore(): Int =
        if (!useUserStyle) defaultForeColor
        else if (useSetColorStyle) foreColor ?: defaultForeColor
        else defaultForeColor

    /**
     * 当前段落**显式**设置的前景色；null = 这条打印走默认样式。
     *
     * 与 [currentFore] 的分工：后者永远给出一个用于绘制的 RGB（缺省回落 Config.ForeColor），
     * 前者只回答「这次打印是否由脚本显式上色」，供按钮快照的 `colorRgb` 用。若直接拿
     * [currentFore] 当按钮颜色，所有未 SETCOLOR 的按钮都会被当成彩色，右栏无处不染色。
     *
     * 两个抑制条件跟 [currentFore] 同源：系统行（!useUserStyle）和 D 系窗口
     * （!useSetColorStyle）都不吃用户样式；此时即便字段里还留着旧 `SETCOLOR`，
     * 本条按钮画出来也是默认色，不能把隐藏字段当成可见颜色。
     */
    private fun currentExplicitFore(): Int? =
        if (useUserStyle && useSetColorStyle) foreColor else null

    /**
     * 打印段字体名 = `Style` getter 的 Fontname 支：`!useUserStyle` 时回 `defaultStyle`
     * 的 null（`StringStyle.cs:20-27` 把空字体名归一成 `Config.FontName` ⇒ 本类的
     * [defaultFontName]），即「系统行不吃 SETFONT」。
     */
    private fun currentFont(): String = if (useUserStyle) fontNameCur else defaultFontName

    /**
     * 打印段字型位 = `Style` getter 的 FontStyle 支：`!useUserStyle` 时回
     * `FontStyle.Regular`（0），即「系统行不吃 FONTSTYLE/FONTBOLD/...」。
     * 读出侧 [fontStyle]（GETSTYLE）仍读字段本体，不经过这里。
     */
    private fun currentStyle(): Int = if (useUserStyle) styleMask else 0

    private fun rgb(r: Int, g: Int, b: Int): Int = ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

    private fun bufferPrint(text: String, lineEnd: Boolean, forceButtonGroup: Boolean = false) {
        pending.add(
            TextSpan(
                text,
                Kind.TEXT,
                currentFore(),
                currentStyle(),
                currentFont(),
                forceButtonGroup,
                currentExplicitFore(),
            ),
        )
        pendingLineEnd = lineEnd
    }

    /** 按钮/Plain/HTML 走 AppendButton/AppendPlainText，均**不修改** isLastLineEnd。 */
    private fun bufferButton(text: String, value: Any) {
        // 原版 PRINTBUTTON 在 Process.cs:1112 / :1136 先执行 text.Replace("\n", "")。
        val clean = text.replace("\n", "")
        if (clean.isEmpty()) return
        // 每次 AppendButton 都是一条新的 ConsoleButtonString（PrintStringBuffer.cs:103-123）。
        pending.add(
            ButtonSpan(
                clean,
                value,
                currentFore(),
                currentStyle(),
                currentFont(),
                nextButtonGroupId++,
                OptionOrigin.EXPLICIT,
                clean,
                currentExplicitFore(),
            ),
        )
    }

    /**
     * 不折行的独立显示行（PRINTSINGLE / REUSELASTLINE），对应原版
     * `PrintStringBuffer.FlushSingleLine`（PrintStringBuffer.cs:170-177）。
     *
     * 原版 `FlushSingleLine` 也先过 `fromCssToButton`（`:172`），所以普通文本一行
     * 同样要吃自动按钮（[ButtonStringCreator]）；错误行（[Kind.ERROR]）按
     * `AppendAndFlushErrButton` 的口径是**显式**一条按钮（PrintStringBuffer.cs:157-168），
     * 不在本条切分范围内。
     */
    private fun singleLine(text: String, kind: Kind, temporary: Boolean): DisplayLine {
        if (kind != Kind.TEXT) {
            return DisplayLine(
                isLineEnd = true,
                segments = listOf(Segment(text, currentFore(), currentStyle(), currentFont(), kind)),
                isLogicalLine = true,
                isTemporary = temporary,
                alignment = align,
                noBreak = true,
            )
        }
        val row = RowBuilder(align)
        for (piece in ButtonStringCreator.splitButton(text)) {
            val start = row.col
            // 每个 primitive 落成一条 ConsoleButtonString（PrintStringBuffer.cs:378-386）
            val groupId = if (piece.canSelect) nextButtonGroupId++ else -1
            row.put(
                piece.text,
                CellWidth.displayCells(piece.text),
                if (piece.canSelect) Kind.BUTTON else kind,
                currentFore(),
                currentStyle(),
                currentFont(),
            )
            if (piece.canSelect) {
                row.addButton(
                    start,
                    row.col,
                    piece.input,
                    groupId,
                    OptionOrigin.AUTO_TEXT,
                    piece.text.trim(),
                    stampButtonGeneration(),
                    currentExplicitFore(),
                )
            }
        }
        return row.build(isLogical = true, temporary = temporary).copy(isLineEnd = true, noBreak = true)
    }

    private inline fun withRegularStyle(block: () -> Unit) {
        val saved = styleMask
        styleMask = 0
        try {
            block()
        } finally {
            styleMask = saved
        }
    }

    /**
     * 折行前的**自动按钮**切分：把待决缓冲按「cssList 节点组」整串拼起来再切
     * （`PrintStringBuffer.fromCssToButton` → `createButtons`，PrintStringBuffer.cs:280-292、:326-345）。
     *
     * 对应关系：
     * - 「节点组」= 连续的、会进 `m_stringList` 的非按钮段：[Kind.TEXT] 的 [TextSpan] 与 [HtmlSpan]。
     *   原版这两个位置上是 `ConsoleStyledString` 与 `Append(AConsoleDisplayNode)` 塞进来的非文本节点
     *   （PrintStringBuffer.cs:56-64、EmueraConsole.cs:3192-3201）；按钮（[ButtonSpan]）与
     *   PRINTPLAIN（`createPlainButton`，:125-134）在原文里都是「先 fromCssToButton 再单独成条」，
     *   天然断组。PRINTC/PRINTLC 同理：`force_button: true` 使它在追加前后各切一次
     *   （:73-76、:97-100），本类用 [TextSpan.forceButtonGroup] 让这一段落单成组。
     * - 「整串再切」= 拼起来的字符串交给 [ButtonStringCreator]，可选片落成 [ButtonSpan]
     *   （值 = 原版 `ConsoleButtonString` 的 long 构造 `Input`，ConsoleButtonString.cs:81-95）。
     *   于是折行/整颗按钮不拆/跨行每行一条按钮的既有逻辑（见 [buildRows] 的按钮分支）**一行都不用改**。
     *
     * 切完再按字符区间把节点切回去（[splitTextRun] / [splitCrossNode]），与 `createButtons`
     * 的 `num/num2` 游标（PrintStringBuffer.cs:347-377）同序。
     */
    private fun splitAutoButtons(spans: List<PendingSpan>): List<PendingSpan> {
        var candidate = false
        for (span in spans) {
            if (span is TextSpan && span.kind == Kind.TEXT && (span.text.contains('[') || span.text.contains(']'))) {
                candidate = true
                break
            }
        }
        if (!candidate) return spans

        val out = ArrayList<PendingSpan>(spans.size)
        var i = 0
        while (i < spans.size) {
            val span = spans[i]
            if (!isCssNode(span)) {
                out.add(span)
                i++
                continue
            }
            if (isForcedButtonGroup(span)) {
                // PRINTC 段自成一组：只在本段文本里找 `[n]`，不吞前后的普通文本。
                out.addAll(splitGroup(listOf(span)))
                i++
                continue
            }
            val group = ArrayList<PendingSpan>()
            while (i < spans.size && isCssNode(spans[i]) && !isForcedButtonGroup(spans[i])) {
                group.add(spans[i])
                i++
            }
            out.addAll(splitGroup(group))
        }
        return out
    }

    /** 会进 m_stringList 的段（原版 `ConsoleStyledString` + 非文本节点，PrintStringBuffer.cs:56-64）。 */
    private fun isCssNode(span: PendingSpan): Boolean =
        (span is TextSpan && span.kind == Kind.TEXT) || span is HtmlSpan

    /** PRINTC 定宽段：原版 force_button 的两次 fromCssToButton 使它既断前组、也自成一组。 */
    private fun isForcedButtonGroup(span: PendingSpan): Boolean =
        span is TextSpan && span.forceButtonGroup

    /**
     * 一组 cssList 节点的切分入口（两段式，见类 KDoc 的「自动按钮」节）：
     * 1. 先按**纯文本子组**各自切（HTML 段断组，与原版 `HTML_PRINT` 不进 `m_stringList`
     *    的事实一致：EmueraConsole.cs:3211-3215 → PrintStringBuffer.cs:136-140）；
     * 2. 若子组切出了可选按钮（说明方括号没有跨节点）⇒ 就用这份结果，**既有行为一字不变**；
     * 3. 否则（括号真的跨过 HTML 段）⇒ 整组拼串再切（[splitCrossNode]）。
     */
    private fun splitGroup(group: List<PendingSpan>): List<PendingSpan> {
        if (group.none { it is HtmlSpan }) {
            return splitTextRun(group.map { it as TextSpan })
        }
        val perText = ArrayList<PendingSpan>(group.size)
        var i = 0
        while (i < group.size) {
            val span = group[i]
            if (span is TextSpan) {
                val run = ArrayList<TextSpan>()
                while (i < group.size && group[i] is TextSpan) {
                    run.add(group[i] as TextSpan)
                    i++
                }
                perText.addAll(splitTextRun(run))
            } else {
                perText.add(span)
                i++
            }
        }
        if (perText.any { it is ButtonSpan }) return perText
        return splitCrossNode(group) ?: perText
    }

    /**
     * 一组相邻 [TextSpan] 的整串切分（原版 `createButtons` 的 `cssList` 全是样式段的常见情形）：
     * 拼串（PrintStringBuffer.cs:328-333）→ [ButtonStringCreator.splitButton]（:333）→
     * 按字符区间把样式段切回（:347-377）。切点落在字符边界上，样式按段回填。
     */
    private fun splitTextRun(group: List<TextSpan>): List<PendingSpan> {
        val joined = group.joinToString("") { it.text }
        if (!joined.contains('[') || !joined.contains(']')) return group
        val pieces = ButtonStringCreator.splitButton(joined)
        if (pieces.size == 1 && !pieces[0].canSelect) return group
        if (pieces.sumOf { it.text.length } != joined.length) {
            // 覆盖性兜底：切分结果必须逐字覆盖原串（原版 reduce 的写入序保证这一点），
            // 万一不成立就退回未切分的段，宁可没有自动按钮也不丢字。
            return group
        }
        val out = ArrayList<PendingSpan>(pieces.size)
        var offset = 0
        for (piece in pieces) {
            var start = offset
            val end = offset + piece.text.length
            offset = end
            val gid = if (piece.canSelect) nextButtonGroupId++ else -1
            var index = 0
            var base = 0
            while (index < group.size && base + group[index].text.length <= start) {
                base += group[index].text.length
                index++
            }
            while (start < end && index < group.size) {
                val span = group[index]
                val from = start - base
                val to = minOf(end - base, span.text.length)
                val chunk = span.text.substring(from, to)
                out.add(
                    if (gid >= 0) {
                        ButtonSpan(
                            chunk,
                            piece.input,
                            span.fore,
                            span.style,
                            span.font,
                            gid,
                            OptionOrigin.AUTO_TEXT,
                            piece.text.trim(),
                            span.colorRgb,
                        )
                    } else {
                        TextSpan(
                            chunk,
                            Kind.TEXT,
                            span.fore,
                            span.style,
                            span.font,
                            colorRgb = span.colorRgb,
                        )
                    }
                )
                start = base + to
                index++
                base += span.text.length
            }
        }
        return out
    }

    /**
     * 跨节点的整串切分：`createButtons` 先把**所有**节点的 `Text` 拼成一串再切
     * （PrintStringBuffer.cs:326-345），切完按字符游标逐个节点消费（:347-377）。
     *
     * 本类节点的「Text」口径：文本段就是原文；HTML 段取**可见文本**
     * （原版节点里的文本本来就是 `Html2DisplayLine` 解析后的可见串，HtmlManager.cs:556-561
     * 的 `Unescape` 之后才构造 `ConsoleStyledString`），所以 `[`/`]` 能否配上也按可见文本判。
     *
     * 不可拆节点（本仓 = HTML 段）按 `CanDivide == false` 处理：切点落在它内部时，
     * **整个节点**并进当前按钮（PrintStringBuffer.cs:358-374 的
     * `if (num3 > 0 && aConsoleDisplayNode.CanDivide) {...}` 无 else 分支 ⇒ 直接 `list2.Add(node)`），
     * 下一个按钮从节点之后开始。
     *
     * 可选片吞掉 HTML 段时，节点被落成 [ButtonSpan] 的**可见文本**。
     * TODO(verify)：原版那个节点仍是原来的节点类型（HTML 样式/图片照旧绘制，只是整条
     * `ConsoleButtonString` 带 Input，ConsoleButtonString.cs:19、:296-303）；本仓把 HTML 存成
     * 原文、渲染层按 [Grid] 逐字计宽，若保留 `Kind.HTML` 会让命中区按标签宽度算（画出来是
     * 可见宽度），所以这里降级成可见文本段。语料里 `[...]` 不跨 HTML 段，卡点：无对拍读数。
     *
     * @return 切好的段；整串切不出可选片时返回 null（调用方回退到纯文本子组的结果）
     */
    private fun splitCrossNode(group: List<PendingSpan>): List<PendingSpan>? {
        val visible = group.map { if (it is HtmlSpan) htmlVisibleText(it.text) else (it as TextSpan).text }
        val joined = visible.joinToString("")
        if (!joined.contains('[') || !joined.contains(']')) return null
        val pieces = ButtonStringCreator.splitButton(joined)
        if (pieces.none { it.canSelect }) return null
        if (pieces.sumOf { it.text.length } != joined.length) return null

        val starts = IntArray(group.size)
        var acc = 0
        for (k in group.indices) {
            starts[k] = acc
            acc += visible[k].length
        }
        val ends = IntArray(group.size) { starts[it] + visible[it].length }

        val out = ArrayList<PendingSpan>(pieces.size + group.size)
        var cursor = 0
        var pieceIndex = 0
        while (cursor < joined.length && pieceIndex < pieces.size) {
            val piece = pieces[pieceIndex++]
            val start = cursor
            var end = minOf(joined.length, cursor + piece.text.length)
            // 边界落在不可拆节点内部 ⇒ 吞到节点末尾（可能连锁，故循环到稳定）。
            var moved = true
            while (moved) {
                moved = false
                for (k in group.indices) {
                    if (group[k] !is HtmlSpan) continue
                    if (end > starts[k] && end < ends[k]) {
                        end = ends[k]
                        moved = true
                    }
                }
            }
            if (end <= start) {
                cursor = maxOf(cursor, end)
                continue
            }
            val gid = if (piece.canSelect) nextButtonGroupId++ else -1
            for (k in group.indices) {
                val from = maxOf(start, starts[k])
                val to = minOf(end, ends[k])
                if (from >= to) continue
                val span = group[k]
                when (span) {
                    is TextSpan -> {
                        val chunk = span.text.substring(from - starts[k], to - starts[k])
                        out.add(
                            if (gid >= 0) {
                                ButtonSpan(
                                    chunk,
                                    piece.input,
                                    span.fore,
                                    span.style,
                                    span.font,
                                    gid,
                                    OptionOrigin.AUTO_TEXT,
                                    piece.text.trim(),
                                    span.colorRgb,
                                )
                            } else {
                                TextSpan(
                                    chunk,
                                    Kind.TEXT,
                                    span.fore,
                                    span.style,
                                    span.font,
                                    colorRgb = span.colorRgb,
                                )
                            }
                        )
                    }
                    is HtmlSpan -> out.add(
                        if (gid >= 0) {
                            ButtonSpan(
                                visible[k],
                                piece.input,
                                span.fore,
                                span.style,
                                span.font,
                                gid,
                                OptionOrigin.AUTO_TEXT,
                                piece.text.trim(),
                            )
                        } else {
                            span
                        }
                    )
                    else -> out.add(span)
                }
            }
            cursor = end
        }
        return out
    }

    /**
     * 把待决内容排版为显示行（当前宽度/对齐/背景色的**一次快照**）。
     *
     * 入口先过 [splitAutoButtons]：普通文本里的 `[123]` 在这里变成可选段
     * （原版 `fromCssToButton`/`createButtons`，PrintStringBuffer.cs:280-292、:326-345），
     * 之后按钮片走 [layoutRows] 的 `is ButtonSpan` 分支，与 PRINTBUTTON 同一个折行口径。
     *
     * 只给不记 journal 的路径用（[bufferToSingleRow] 的 MaxLog 补行）。常规 flush 走
     * [flushPending]：它自己先切一次自动按钮（切分有发号副作用，journal 要存同一份结果）
     * 再调 [layoutRows]。
     *
     * @param nobr true = 整段排成**一条**显示行、不做任何折行判定。对应原版
     *   `PrintStringBuffer.FlushSingleLine` 的 `setWidthToButtonList(..., nobr: true)`
     *   （PrintStringBuffer.cs:170-177），只被 [bufferToSingleRow] 的 MaxLog 补行路径使用
     *   （EmueraConsole.cs:3028）；常规 flush 一律 false。
     */
    private fun buildRows(
        spans: List<PendingSpan>,
        temporary: Boolean,
        nobr: Boolean = false,
    ): List<DisplayLine> = layoutRows(
        spans = splitAutoButtons(spans),
        temporary = temporary,
        nobr = nobr,
        width = clientWidth,
        alignment = align,
        capture = null,
        reuse = null,
    )

    /**
     * 折行本体：把**已切好自动按钮**的段列表排成显示行。
     *
     * 折行规则：当前列 > 0 且放下该字符会超过 [width] 时换行；单字符本身超宽时
     * 独占一行（否则会死循环）。原版按像素做同样的「尽量放入」判定
     * （PrintStringBuffer.cs:217-241、getDivideIndex :414-451）。
     *
     * 它是**唯一**折行实现：常规 flush（[flushPending]）与 LIVE-REFLOW 的会话期重排
     * （[resize] 与 [appendGroup] 的「入列前宽度已变」补救）都走这里，不许另写一份。
     *
     * @param width 折行宽度（半角格）。调用方在**开头**取一次快照，组内不再重读
     *   [clientWidth] —— 否则一组物理行可能横跨两个宽度。
     * @param alignment 组内每排的对齐（重排时取 journal 记录值）。
     * @param capture 非 null ⇒ 把每个 `ButtonSpan` 实际盖下的世代记进 `groupId -> generation`
     *   （常规 flush 用它填 journal）。
     * @param reuse 非 null ⇒ **不盖新世代**，按 `groupId` 查这张表；查不到的落 0
     *   （重排只能复用原世代：等待中的可点按钮按世代判定，见 [LineRecord.buttonGenerations]）。
     *   两个参数互斥：`reuse != null` 时 [stampButtonGeneration] 一次都不会被调用。
     */
    private fun layoutRows(
        spans: List<PendingSpan>,
        temporary: Boolean,
        nobr: Boolean,
        width: Int,
        alignment: Alignment,
        capture: MutableMap<Int, Long>?,
        reuse: Map<Int, Long>?,
    ): List<DisplayLine> {
        val builders = ArrayList<RowBuilder>()
        var cur = RowBuilder(alignment)
        builders.add(cur)

        fun newRow() {
            cur = RowBuilder(alignment)
            builders.add(cur)
        }

        for (span in spans) {
            when (span) {
                is TextSpan -> {
                    var i = 0
                    while (i < span.text.length) {
                        val cp = PortChars.codePointAt(span.text, i)
                        val n = PortChars.charCount(cp)
                        // SETFONT 的宽度口径：按本段自己的字体问尺，不再一律走静态 CP932 网格。
                        val w = fontWidth.codePointCells(cp, span.font)
                        if (!nobr && width > 0 && cur.col > 0 && cur.col + w > width) newRow()
                        cur.putRange(span, i, i + n, w)
                        i += n
                    }
                }

                is ButtonSpan -> {
                    /*
                     * Config.ButtonWrap=true（「BUTTON WRAPPING」）时的「整颗按钮不拆」：
                     * PrintStringBuffer.cs:217 先判 `PointX + Width <= DrawableWidth`，放不下才进 :222 的
                     * 分支；:222 的条件是 `!Config.ButtonWrap || list2.Count == 0 ||
                     * (!buttonList[i].IsButton && !Config.CompatiLinefeedAs1739)`。语料
                     * emuera.config:38 `BUTTON WRAPPING:YES`、:55 前 1739 兼容为 NO ⇒ 可选按钮
                     * 在当前行非空时**不拆分**，而是 :242 直接结束本行、:244-249 把剩余按钮重排到新行；
                     * 新行仍放不下（按钮比整行还宽）才回到拆分路径（此时 list2 已空）。
                     * 非按钮文本（[TextSpan]）不受此开关影响，永远按字符折行。
                     */
                    if (!nobr && buttonWrap && width > 0 && cur.col > 0 &&
                        cur.col + fontWidth.cells(span.text, span.font) > width
                    ) {
                        newRow()
                    }
                    // 一条源按钮（可横跨多行/多段）共用一个世代：原版 ConsoleButtonString
                    // 在创建时取 NewButtonGeneration 并 UpdateGeneration（:91-138）。
                    // LIVE-REFLOW：重排走 reuse 支，**不**调 stampButtonGeneration（见其 KDoc）。
                    val generation = if (reuse != null) {
                        reuse[span.groupId] ?: 0L
                    } else {
                        stampButtonGeneration().also { capture?.put(span.groupId, it) }
                    }
                    var start = -1
                    var i = 0
                    while (i < span.text.length) {
                        val cp = PortChars.codePointAt(span.text, i)
                        val n = PortChars.charCount(cp)
                        val w = fontWidth.codePointCells(cp, span.font)
                        if (!nobr && width > 0 && cur.col > 0 && cur.col + w > width) {
                            if (start >= 0) {
                                cur.addButton(
                                    start,
                                    cur.col,
                                    span.value,
                                    span.groupId,
                                    span.origin,
                                    span.label,
                                    generation,
                                    span.colorRgb,
                                )
                                start = -1
                            }
                            newRow()
                        }
                        if (start < 0) start = cur.col
                        cur.putRange(span, i, i + n, w)
                        i += n
                    }
                    if (start >= 0) {
                        cur.addButton(
                            start,
                            cur.col,
                            span.value,
                            span.groupId,
                            span.origin,
                            span.label,
                            generation,
                            span.colorRgb,
                        )
                    }
                }

                is HtmlSpan -> {
                    val w = visibleHtmlWidth(span.text)
                    if (!nobr && width > 0 && cur.col > 0 && cur.col + w > width) newRow()
                    // 本段 HTML 里的按钮落到**当前行**：列号 = 段首在本行的列 + 段内可见前缀宽。
                    // 同一段里多个按钮按源序递增；跨段/跨行的按钮由各段各自登记。
                    if (span.htmlOptions.isNotEmpty()) {
                        val base = cur.col
                        for (o in span.htmlOptions) {
                            cur.htmlOptions.add(
                                o.copy(startCol = o.startCol + base, endCol = o.endCol + base),
                            )
                        }
                    }
                    // div 覆盖块随段落行（CONTRACT-HTMLDIV-B1 D2）。整段未被 [splitAutoButtons]
                    // 切散时（本分支收到的就是完整 HtmlSpan），区间坐标在段原文内直接有效；
                    // 锚列 = 段首列 + 区间起点之前的可见文本格数。切散的残段不会进本分支
                    // （它们被降级成 ButtonSpan/可见文本），草稿随原段丢弃 —— 与切散路径的
                    // 「不可拆节点整段并进按钮」同一处置粒度。
                    // putRaw 开新段建造器（builders 只追加、永不重排），段下标提前记；
                    // 后续同样式的 `put` 会并进这个建造器，段原文是它的**前缀**，区间仍有效。
                    val htmlSegIndex = cur.segs.size
                    if (span.divDrafts.isNotEmpty()) {
                        val base = cur.col
                        // 像素基址取**本行已排内容的真实像素游标**，不是 `格 × 半格`：接了
                        // [textPxOf] 之后文本像素 ≠ 格×半格（比例字体），用近似式会让「跨多个
                        // span 的 div 锚点」在 span 边界处跳一段。segs 里就是已印内容（按钮文字
                        // 也经 `put` 落进 segs），拼接后走同一把游标即精确。
                        val basePx = rowContentPx(cur)
                        for (draft in span.divDrafts) {
                            if (draft.range.first < 0 || draft.range.last >= span.text.length) continue
                            // 锚点按**外层文本**的行内游标量（[divAnchor]）：前面那些块的子行不算宽度。
                            val anchor = divAnchor(
                                span.text,
                                span.divDrafts,
                                draft.range.first,
                                basePx = basePx,
                                baseCells = base,
                            )
                            buildDivBlock(draft, anchor, sourceSegment = htmlSegIndex)?.let {
                                cur.divBlocks.add(it)
                            }
                        }
                    }
                    cur.putRaw(span.text, w, Kind.HTML, span.fore, span.style, span.font, span.option)
                }
            }
        }

        return builders.mapIndexed { index, b -> b.build(isLogical = index == 0, temporary = temporary) }
    }

    /**
     * 把待决缓冲排版成显示行并落进列表，**返回这次排版出来的行**（原版
     * `PrintStringBuffer.Flush` 的返回值就是新建的 ConsoleDisplayLine 数组，
     * PopDisplayingLines 直接把该数组交给调用方，EmueraConsole.cs:3586）。
     *
     * 返回值是 [appendGroup] **之前**的排版结果：PRINTN 未收尾时新组的第一行会被并进
     * 上一条显示行（:2948-2977），那种情况下被并入的那一行不在返回值里、返回值里的
     * 第一行也不等于列表里的那一条。调用方（[popDisplayingLines]）只需要文本与列区间，
     * 不需要「列表里的同一实例」，与原版同判（原版返回的也是 flush 的临时数组）。
     *
     * @param commitToDisplayList false ⇒ **只排版不落列表**（不调 [appendGroup]、不动
     *   [logicalLineCount] 与 [revision]）。这是原版 `PopDisplayingLines` 的形状：
     *   方法体只有 `return printBuffer.Flush(...)`（EmueraConsole.cs:3588），
     *   `Flush` 自己只 `clearBuffer()`（PrintStringBuffer.cs:184 → :273-278），
     *   把数组交给调用方而不进 `displayLineList`。
     *   调用点只有 [popDisplayingLines]；其余 flush 路径（换行 / PRINTSINGLE / HTML /
     *   错误行）都要落列表，保持缺省 true。
     */
    private fun flushPending(
        force: Boolean,
        temporary: Boolean = false,
        commitToDisplayList: Boolean = true,
    ): List<DisplayLine> {
        if (pending.isEmpty()) {
            if (!force) return emptyList()
            bufferPrint(" ", true) // 原版 force flush 空缓冲补一个空格（EmueraConsole.cs:3379-3382）
        }
        // [splitAutoButtons] 有发号副作用（[nextButtonGroupId]），一次 flush 只能切一次：
        // LIVE-REFLOW 的 journal 存的正是这份**折行前**的切分结果，重排时靠它保持 groupId 稳定。
        val split = splitAutoButtons(pending)
        // 宽度/对齐各取一次快照：组内不变（见 [layoutRows] 的 width 说明）。
        val builtWidth = clientWidth
        val builtAlign = align
        val generations = if (reflowEnabled && commitToDisplayList) HashMap<Int, Long>() else null
        // [splitAutoButtons] 在「没有 `[`/`]`」时**原样返回入参列表**（即 [pending] 本体），
        // 而下面紧接着 `pending.clear()` —— journal 必须拿一份独立拷贝，否则记录会被清空，
        // 重排时排出一批空段（2026-11 实测：变宽后整行文本变空串）。
        val journaledSpans = if (generations != null) split.toList() else null
        val rows = layoutRows(
            spans = split,
            temporary = temporary,
            nobr = false,
            width = builtWidth,
            alignment = builtAlign,
            capture = generations,
            reuse = null,
        )
        pending.clear()
        if (rows.isEmpty()) return emptyList()
        val fixed = rows.toMutableList()
        fixed[fixed.lastIndex] = fixed.last().copy(isLineEnd = pendingLineEnd)
        if (commitToDisplayList) {
            // journal 记录：封存本次折行前的段列表与按钮世代（见 [LineRecord]）。
            val record = if (journaledSpans != null) {
                LineRecord(
                    spans = journaledSpans,
                    temporary = temporary,
                    nobr = false,
                    lineEnd = pendingLineEnd,
                    alignment = builtAlign,
                    // 没有按钮的行不占一张空表（MagLog 满档 5000 行时省下 5000 个 map 头）。
                    buttonGenerations = if (generations.isNullOrEmpty()) emptyMap() else generations,
                    logicalId = nextLogicalId++,
                )
            } else {
                null
            }
            appendGroup(fixed, record, builtWidth)
        }
        // 注意：原版 clearBuffer 不重置 isLastLineEnd（PrintStringBuffer.cs:273-278），
        // 只在下次 Append 时更新。因此这里必须保留 pendingLineEnd：PRINTN 之后的
        // PRINTBUTTON/PRINTPLAIN/HTML_PRINT（AppendButton/AppendPlainText）会继续未断行。
        return fixed
    }

    /**
     * 把一次 flush 的显示行并入列表。
     *
     * 合并规则对应 EmueraConsole.addDisplayLine（:2891-2990）：
     * 1. 末行是临时行 → 先删掉 —— 走 [deleteRowsLocked]（原版 `deleteLine(1)` 本体），
     *    摘排、回退计数、`deletedLines`、MaxLog 补行全部照原版；
     * 2. 末行 `IsLineEnd=false`（PRINTN 未收尾）→ 把新组的第一行并进末行，其余行追加；
     *    旧未结行同样经 `deleteLine(1)` 出列（:2954），未结行折过排时整条逻辑行一起消失；
     * 3. 计数门是「组内首排 ∧ 该行带行尾标志」（原版 :2971-2977 的两层 if）：
     *    折行中间排虽然都带行尾标志（[RowBuilder.build] 的构造缺省），但只有首排那一次 +1 生效。
     *
     * @param record 本组的 journal 底稿（null = 宽度无关行，如 PRINTSINGLE / 直印 HTML）。
     * @param builtWidth [newRows] 排版时用的宽度快照。入列前若 [clientWidth] 已被
     *   [resize] 改过，本方法用 [record] 在新宽度重排本组再看入列 —— 契约 §3.2 的
     *   「禁止新旧宽度混在同一组」；不需要为此把整条写路径改成全局大锁。
     */
    private fun appendGroup(newRows: List<DisplayLine>, record: LineRecord? = null, builtWidth: Int = -1) {
        if (newRows.isEmpty()) return

        // 临时行先删、未结行并入、逐行追加、超限淘汰是一条复合序列，必须整体持锁：
        // 中途任何一步被读侧快照撞上都会并发修改。锁内只做纯排版/列表操作
        // （layoutRows / mergeRows / trimToMaxLines 均为纯函数；唯一的外部调用是 layoutRows
        // 里经 [textPxOf] 的一次文本量宽，登记在类 KDoc 的线程模型例外里，须只读非重入）。
        //
        // OBS2-L2 探针（**只加探针**）：写侧的「入列段」与读侧 [lines] 的「快照段」共用同一个
        // 挂载点 id（`sink.display`）——两把读数靠线程名分槽（VM 线程 `kotera-vm` / UI 线程 `main`），
        // 于是「UI 线程在锁里拷贝上千行、VM 线程在同一条监视器后面排队」这一对能直接读出来。
        // 未挂载时 watch == null ⇒ 不取时钟、不进 LockWatch、零分配；锁还是 `displayLines`
        // 这一把、段还是这一段，记录点落在监视器**外侧**（LockWatch 的叶锁不变式）。
        // `incoming.isEmpty()` 的早退（重排后本组空了）按类 KDoc「早退不记样本」跳过。
        val watch = LockWatch.handleOrNull()
        val enterNs = if (watch === null) 0L else System.nanoTime()
        var acquiredNs = 0L
        var landedRows = 0L
        val progressNowMs = progressClockMs()
        synchronized(displayLines) {
            if (watch !== null) acquiredNs = System.nanoTime()
            // ECHO-INPUT 抑制档：本组真实行一旦入列，表尾那批虚拟回显账就沉进历史，
            // 不再供后续 deleteLine 折算（见 noteSuppressedEchoLine 的 KDoc）。
            suppressedEchoRows = 0
            var incoming = newRows
            var rec = record
            if (rec != null && rec.reflowable && clientWidth != builtWidth) {
                // 组已按旧宽度排好、入列前宽度变了：用同一份 journal 底稿在新宽度重排本组。
                val rebuilt = layoutRows(
                    spans = rec.spans ?: emptyList(),
                    temporary = rec.temporary,
                    nobr = rec.nobr,
                    width = clientWidth,
                    alignment = rec.alignment,
                    capture = null,
                    reuse = rec.buttonGenerations,
                ).toMutableList()
                if (rebuilt.isNotEmpty()) rebuilt[rebuilt.lastIndex] = rebuilt.last().copy(isLineEnd = rec.lineEnd)
                incoming = rebuilt
                rec = LineRecord(
                    spans = rec.spans,
                    temporary = rec.temporary,
                    nobr = rec.nobr,
                    lineEnd = rec.lineEnd,
                    alignment = rec.alignment,
                    buttonGenerations = rec.buttonGenerations,
                    logicalId = rec.logicalId,
                )
            }
            if (incoming.isEmpty()) return

            if (displayLines.isNotEmpty() && displayLines.last().isTemporary) {
                // 原版这一步是 `deleteLine(1)` **本体**（:2891-2893），不是裸 removeAt：
                // 完整记账含 ① 循环摘排直到摘掉一个逻辑行首排（临时行折行时多排一起出列，
                // :3007-3031）、② 列表降到 MaxLog-1 时 deletedLines++（:3022-3025）、
                // ③ MaxLog-2 且已淘汰过头部时把打印缓冲补回头部（:3026-3030）、
                // ④ 收尾 deletedLines -= 1 与 lineNo 下溢回绕（:3041-3050）。
                // 旧写法只摘末排加手写 lineNo--，deletedLines 相对原版逐次漂移
                // （消费面：render/scroll/LogBuffer.kt:108 的删除侧读出口）。
                deleteRowsLocked(1)
            }

            // PRINTN 未结行：它的 journal 底稿要跟新组一起并成一条（否则重排会丢掉前半截）。
            val prevRecord = if (displayLines.isNotEmpty() && !displayLines.last().isLineEnd) journal?.lastOrNull() else null
            val rows = if (displayLines.isNotEmpty() && !displayLines.last().isLineEnd) {
                // 原版 :2947-2954：先**留住**末行引用，再走 `deleteLine(1)` 本体，
                // 最后把留住的旧行按钮接到新行前面（:2956-2966）。删除同样吃满
                // deleteRowsLocked 的全部记账；未结行折过排时，从末排一直吃到本
                // 逻辑行首排整条出列，并入只保留住的那一排内容 —— 与原版逐字同形。
                val prev = displayLines.last()
                deleteRowsLocked(1)
                listOf(mergeRows(prev, incoming.first())) + incoming.drop(1)
            } else {
                incoming
            }

            val landed = ArrayList<DisplayLine>(rows.size)
            for (row in rows) {
                // 行序号在这里统一发号：只有真正进列表的行才消耗序号，折行/并入/淘汰都不会
                // 把序号复用给后面的页，右侧栏的“当前页”水位因此不会被旧行串进来。
                val stamped = row.copy(serial = ++lineSerial)
                displayLines.add(stamped)
                landed.add(stamped)
                // 计数门两条件不可拆：原版 `if (line.IsLogicalLine)` 套 `if (displayLineList[^1].IsLineEnd)`
                // （EmueraConsole.cs:2971-2977，Add 之后表尾就是 line 自己）。只认 isLineEnd 会把
                // 折行续排各计一枚（HTML 直印一排一条，见 printHtml），LINECOUNT 比原版多。
                if (stamped.isLogicalLine && stamped.isLineEnd) logicalLineCount++
                // :2970 `lineNo++` 与 :2979-2987 两条回绕（int 行号归零、long 逻辑行计数归零）。
                lineNo++
                if (lineNo == Int.MAX_VALUE) lineNo = 0
                if (logicalLineCount == Long.MAX_VALUE) logicalLineCount = 0L
            }
            journalAppendLocked(prevRecord, rec, landed)
            trimToMaxLines()
            // tag = 本次入列的行数（`trimToMaxLines` 淘汰**前**的产出行数，即这一次 flush 到底
            // 排了多少行）：「一次 flush 排了三秒」要先知道那一次动了多少行。
            if (watch !== null) landedRows = landed.size.toLong()
            // 本函数是 flush / 并入 / 临时行先删 / MaxLog 淘汰的唯一汇合点（见 [revision] 的 KDoc）。
            // 帧闸关闭时只记脏不发布：REDRAW 0 段内 / 让出边界之间的逐行打印中间态不逐条上屏，
            // 由下一次 [publishFrame]（AWAIT / 输入等待 / REDRAW 1）一次性发布完整帧。
            // 选项快照与 revision 同一发布点，这里只置脏（见 [publishedOptions]）。
            optionsDirty = true
            noteVisibleWriteLocked(progressNowMs)
            if (publishGateOpen) {
                revision++
                publishedLines = displayLines.toList()
                lastPublishedVisibleSerial = visibleWriteSerial
            } else gateDirty = true
        }
        if (watch !== null) {
            watch.noteSegment(LockWatch.ID_SINK_DISPLAY, enterNs, acquiredNs, System.nanoTime(), landedRows)
        }
    }

    /**
     * 入列行的 journal 记账（[journal] 为空时什么都不做）。
     *
     * 三种形状：
     * - 没有前一条未结行 ⇒ 直接用本组底稿 [rec]（PRINTSINGLE/HTML/错误行传 null ⇒ 宽度无关记录）；
     * - 前一条未结行**只有一排**且两侧都可重排 ⇒ **合并**两条底稿（`spans` 顺序拼接、世代表并集，
     *   `lineEnd`/对齐/背景色取新组：与 [mergeRows] 取新行口径一致）。文本与
     *   `prev.spans + rec.spans` 逐字相同，重排后仍然一致；
     * - 其余 ⇒ 合并结果无法再按宽度重排，记成 frozen 的宽度无关记录，原样留在列表里。
     *   关键一条：并入走的是 `deleteLine(1)` **本体**，未结行折过排（多排）时**整条旧折行一起被吃掉**、
     *   只留住末排内容（ADR-005，见 `HostChainAuditTest.wrappedPrintnMergedLineAdoptsIncomingRowIdentity`）。
     *   那种并入的文本已经不等于 `prev.spans + rec.spans`（前半截被原版丢掉了），
     *   若按底稿重排就会把丢掉的字「复活」——所以只在 `prev.rows.size == 1`（无丢弃）时才合并底稿，
     *   否则标 frozen 原样保留。
     *
     * @param prev PRINTN 未结行的底稿（[appendGroup] 在摘行**之前**取下的那条）。
     * @param rec 本组底稿（可重排）；null = 本组是宽度无关行。
     */
    private fun journalAppendLocked(prev: LineRecord?, rec: LineRecord?, landed: List<DisplayLine>) {
        val book = journal ?: return
        if (landed.isEmpty()) return
        val mergeable = rec != null && prev != null && prev.reflowable && rec.reflowable && prev.rows.size == 1
        val out = if (rec != null && (prev == null || mergeable)) {
            if (prev == null) {
                rec
            } else {
                LineRecord(
                    spans = prev.spans!! + rec.spans!!,
                    temporary = rec.temporary,
                    nobr = rec.nobr,
                    lineEnd = rec.lineEnd,
                    alignment = rec.alignment,
                    buttonGenerations = prev.buttonGenerations + rec.buttonGenerations,
                    logicalId = rec.logicalId,
                )
            }
        } else {
            LineRecord(
                spans = null,
                temporary = landed.first().isTemporary,
                nobr = true,
                lineEnd = true,
                alignment = landed.first().alignment,
                buttonGenerations = emptyMap(),
                logicalId = nextLogicalId++,
                frozen = true,
            )
        }
        out.rows.clear()
        out.rows.addAll(landed)
        book.addLast(out)
    }

    /**
     * 尾部摘掉一排（[deleteRowsLocked] / 未结行并入的前置 `deleteLine(1)`）：
     * 把最后一条记录的物理行裁掉一排；整条记录被摘完就丢弃它，还剩前半截则标 frozen
     * （剩下的排已经不是一个完整逻辑行，不能再按宽度重排）。
     */
    private fun journalRemoveTailRow() {
        val book = journal ?: return
        val last = book.lastOrNull() ?: return
        if (last.rows.isNotEmpty()) last.rows.removeAt(last.rows.lastIndex)
        if (last.rows.isEmpty()) book.removeLast() else last.frozen = true
    }

    /**
     * MaxLog 从头部淘汰一排（[trimToMaxLines] / [deleteRowsLocked] 的收尾容量夹取）：
     * 第一条记录的**首排**被吃掉，剩下的排冻结在头部、不再参与重排（契约 §3.1）。
     */
    private fun journalRemoveHeadRow() {
        val book = journal ?: return
        val first = book.firstOrNull() ?: return
        if (first.rows.isNotEmpty()) first.rows.removeAt(0)
        if (first.rows.isEmpty()) book.removeFirst() else first.frozen = true
    }

    /**
     * [deleteRowsLocked] 的 MaxLog 补行（原版 :3028 的 `BufferToSingleLine`）插到头部：
     * 它是宽度无关的合成行，记成 frozen 的宽度无关记录，只为保持
     * `displayLines == journal.flatMap { it.rows }` 这条不变式。
     */
    private fun journalInsertHeadRow(row: DisplayLine) {
        val book = journal ?: return
        book.addFirst(
            LineRecord(
                spans = null,
                temporary = row.isTemporary,
                nobr = true,
                lineEnd = row.isLineEnd,
                alignment = row.alignment,
                buttonGenerations = emptyMap(),
                logicalId = nextLogicalId++,
                rows = arrayListOf(row),
                frozen = true,
            ),
        )
    }

    /**
     * 把同一逻辑行的两段拼接起来（原版 addDisplayLine 的并入分支，EmueraConsole.cs:2947-2967）。
     *
     * 原版并入时**保留的是新行**：`deleteLine(1)` 删掉旧的未结行，再
     * `line.ShiftPositionX(旧行末按钮的 PointX + Width)`（:2955）并把旧行按钮接到新行按钮**前面**
     * （:2956-2966）。所以并完之后这一行的身份（[DisplayLine.isLogicalLine]、[DisplayLine.isTemporary]、
     * 对齐、背景色、行结束标记）全部来自 [next]（新行），旧行只贡献内容与它自己的宽度位移。
     *
     * 这一条**不是**实现细节：旧行可能是同一次 flush 的续行（`isLogicalLine=false`），
     * 若把旧行的标志留下来，随后的 CLEARLINE 会把「本行未结束」误判成「整个逻辑行已删完」，
     * 连上一行一起删掉（对照 deleteLine 的 :3014-3021 只认 `IsLogicalLine && IsLineEnd`）。
     */
    private fun mergeRows(prev: DisplayLine, next: DisplayLine): DisplayLine {
        val shift = lineWidth(prev)
        return next.copy(
            segments = prev.segments + next.segments,
            buttons = prev.buttons + next.buttons.map { it.copy(startCol = it.startCol + shift, endCol = it.endCol + shift) },
            // 旧行在前、新行接在它右沿之后：新行的 HTML 按钮列号同样平移。
            htmlOptions = prev.htmlOptions + next.htmlOptions.map {
                it.copy(startCol = it.startCol + shift, endCol = it.endCol + shift)
            },
            // div 块的区间挂在段原文上：新行的段整体后移了 prev.segments.size 个下标，
            // 新行的块区间随段平移（旧行的段在前、下标不变）。
            divBlocks = prev.divBlocks + next.divBlocks.map {
                it.copy(sourceSegment = it.sourceSegment + prev.segments.size)
            },
        )
    }

    /**
     * MaxLog 淘汰：每次入列后若超过 [maxLines] 就丢最旧一行（EmueraConsole.cs:2988-2996）。
     * 原版每调一次 `addDisplayLine` 最多摘一行并 `deletedLines++`（:2995），本仓一次 flush
     * 可能入列多排，故循环 —— 与「逐排调用 addDisplayLine」等价，淘汰计数按行累加。
     *
     * LIVE-REFLOW：头部淘汰同时裁 journal；被吃掉前半截的逻辑行标 frozen
     * （剩余排不再按宽度重排，见 [journalRemoveHeadRow]）。
     */
    private fun trimToMaxLines() {
        if (maxLines <= 0) return
        while (displayLines.size > maxLines) {
            displayLines.removeAt(0)
            deletedLines++
            journalRemoveHeadRow()
        }
    }

    private fun lineWidth(line: DisplayLine): Int = line.segments.sumOf { segmentWidth(it) }

    private fun segmentWidth(seg: Segment): Int = when (seg.kind) {
        // HTML 段是原版的字节数 / 节点几何口径，不是屏上 advance，保持静态表不动。
        Kind.HTML -> visibleHtmlWidth(seg.text)
        else -> fontWidth.cells(seg.text, seg.fontName)
    }

    /**
     * PRINTC 的补齐（EmueraConsole.cs:3247-3291 的等宽模型版）。
     * 注意原版**不截断超宽文本**：只在补了空格后、像素宽仍超 `PrintCLength` 个空格宽时
     * 从行首/行尾删空格。
     */
    private fun padC(text: String, alignRight: Boolean): String {
        if (printCWidth <= 0) return text
        var s = text
        var w = CellWidth.displayCells(s)
        if (alignRight) {
            if (w < printCWidth) {
                s = " ".repeat(printCWidth - w) + s
                w = CellWidth.displayCells(s)
                // 原版的裁剪只在补齐分支内执行（EmueraConsole.cs:3263-3271）。
                while (w > printCWidth && s.isNotEmpty() && s[0] == ' ') {
                    s = s.substring(1)
                    w--
                }
            }
        } else {
            if (w < printCWidth + 1) {
                s += " ".repeat(printCWidth + 1 - w)
                w = CellWidth.displayCells(s)
                while (w > printCWidth && s.isNotEmpty() && s[s.length - 1] == ' ') {
                    s = s.substring(0, s.length - 1)
                    w--
                }
            }
        }
        return s
    }

    /** getStBar：把 [unit] 重复到至少 [widthCells]，再逐字符裁到不超过。spec: EmueraConsole.cs:3417-3437。 */
    private fun barString(unit: String, widthCells: Int): String {
        if (unit.isEmpty() || widthCells <= 0) return ""
        val sb = StringBuilder(unit)
        var w = CellWidth.displayCells(unit)
        while (w < widthCells) {
            sb.append(unit)
            w += CellWidth.displayCells(unit)
        }
        while (w > widthCells && sb.isNotEmpty()) {
            val end = sb.length
            val cp = PortChars.codePointBefore(sb, end)
            sb.setLength(end - PortChars.charCount(cp))
            w -= CellWidth.displayCodePoint(cp)
        }
        return sb.toString()
    }

    // ------------------------------------------------------------------
    // 字符宽度：唯一实现在 CellWidth（本类不再自行累加）
    // ------------------------------------------------------------------

    /**
     * 剥掉 HTML 标签后的可见宽度（含图形段，[scriptFontSize] > 0 时）——
     * 唯一实现 = [CellWidth.visibleHtmlCells]。
     *
     * HTML_PRINTC 的补齐计量（`StatementExecutor.padHtmlColumn`）与折行必须同一把尺，
     * 否则补出来的列在折行眼里不是定宽列，逐项制表网格会散。引号态标签判据
     * （`value="a>b"` 的裸 `>` 不出标签，H5 修正）、实体解析与图形段逐形口径见那边。
     */
    private fun visibleHtmlWidth(s: String): Int =
        CellWidth.visibleHtmlCells(s, scriptFontSize.toLong(), imageSizeOf, frameAvailableOf)

    companion object {
        /**
         * 源按钮编号的「身份未知」取值（[Button.groupId] / [HtmlOption.groupId] /
         * [ConsoleOption.groupId]）：与渲染层 `ButtonLayer.ID_UNKNOWN` 同一口径。
         * 真实编号由 [nextButtonGroupId] 单调发出，恒 `>= 0`。
         */
        const val ID_UNKNOWN = -1

        /** Config.PrintCLength 默认值（ConfigData.cs:64）——《ConsoleSink》KDoc 里写的「宿主按 PrintCWidth」即此项。 */
        const val DEFAULT_PRINT_C_WIDTH = 25

        /** Config.MaxLog 默认值（ConfigData.cs:62）。 */
        const val DEFAULT_MAX_LINES = 5000

        /**
         * 流式临时行（[LineBufferConsoleSink.appendLiveLine]）累积原文的字符上界。
         * 失控/恶意异步流无限 emit Chunk 时只保留尾部这么多 UTF-16 单元，避免字符串与
         * 折行行表随单次异步调用无界增长（F-J-07）。取 16k：远大于任何正常进度分片累积，
         * 又把单分片全量重排的成本封在有界区间；按帧/增量节流折行另立项。
         */
        const val MAX_LIVE_LINE_CHARS = 16_384

        /**
         * `Config.ButtonWrap` 的**出厂缺省**（ConfigData.cs:83 `new ConfigItem<bool>(ConfigCode.ButtonWrap,
         * …, t: false)`），即「按钮可以拆到两行」。语料把这一项打开了：
         * `emuera.config:38 BUTTON WRAPPING:YES`（同文件 :55
         * `REPRODUCE WRAPPING BEHAVIOR LIKE IN PRE VER1739:NO` ⇒ `Config.CompatiLinefeedAs1739=false`），
         * 所以真机/PC 基准的语义是 `true`。
         *
         * 这一项**必须由调用方按 config 注入**（与 [defaultFontName]、[printCWidth] 同一条规矩）：
         * 生产构造点 `GameSession` 已接线（M4-N，`BUTTON WRAPPING` 键）；
         * `GoldenPipeline`（e2e 基准管线）仍走本缺省，翻正需重验十五节基准读数 —— 组长排期项。
         */
        const val DEFAULT_BUTTON_WRAP = false

        /**
         * Config.ForeColor 出厂默认值 192,192,192（ConfigData.cs:68）。
         * 真机现值由构造参数 [defaultForeColor] 注入（装配层读 `TEXT COLOR` 条目），
         * 本常量只是工厂缺省与未注入实现类的回落值。
         */
        const val DEFAULT_FORE_COLOR = 0xC0C0C0

        /** HTML `color` / `shape color` 的 RGB 支上界（≤6 位十六进制，`0xRRGGBB`）。 */
        private const val RGB_MAX_VALUE = 0xFFFFFFL

        /** ARGB 支上界（HM :1685 的 `val > 0xFFFFFFFF` 判据）。 */
        private const val ARGB_MAX_VALUE = 0xFFFFFFFFL

        /** RGB 写法的十六进制位数上限：<= 此值按 RGB 取，> 此值按 ARGB 取（HM :1672）。 */
        private const val RGB_HEX_DIGITS = 6


        /** 十进制支（宽容层自造）的基数。 */
        private const val DEC_RADIX = 10

        /**
         * 不透明 alpha 段（`0xFF000000`）。
         *
         * 原版 `stringToColorInt32` 的 ≤6 位支就是这么补的（HM :1679 `i | 0xFF000000`），
         * 所以本层的 `parseColor` 对 RGB 写法返回的是「alpha 已置满的 ARGB」，不是裸 RGB。
         */
        private const val OPAQUE: Int = -0x1000000 // = 0xFF000000

        /** Config.BackColor 默认值 0,0,0（ConfigData.cs:69）。 */
        const val DEFAULT_BACK_COLOR = 0x000000

        /**
         * Config.FocusColor 出厂缺省 = `Color.FromArgb(255, 255, 0)` = 亮黄 0xFFFF00
         * （ConfigData.cs:70，条目中文名「選択中文字色」、英文名「Highlight color」）。
         * GETFOCUSCOLOR 读的就是它（FunctionMethodCreator.cs:3666-3679），
         * 基准取证 pc-golden-root.txt:266 `FOCUS=16776960` = 0xFFFF00 —— 与缺省一致，
         * 说明 PC 会话没有改过这一项。
         */
        const val DEFAULT_FOCUS_COLOR = 0xFFFF00

        /**
         * Config.LogColor 出厂缺省 = `Color.FromArgb(192, 192, 192)`（ConfigData.cs:71，
         * 条目中文名「履歴文字色」、英文名「History log color」）。原版消费点是履历绘制
         * （ConsoleStyledString.cs:115/:153，isBackLog 且未显式改色时的前景）；语料
         * `emuera.config:27` = `HISTORY LOG COLOR:128,128,128` **不等于**本出厂值，
         * 生产装配必须喂生效条目（见构造参数 [logColor]），本常量只当工厂回落。
         */
        const val DEFAULT_LOG_COLOR = 0xC0C0C0

        /** Config.FontName 出厂缺省（ConfigData.cs:65）；真机值由 emuera.config 覆盖，见构造参数 [defaultFontName]。 */
        const val DEFAULT_FONT_NAME = "ＭＳ ゴシック"

        /**
         * 页中保活的静默期（毫秒）：距最近一次可见写不足该值就不抓新快照，避开连续打印爆发段中间。
         * 先清后印（CLEARLINE）段的整页重印中间态由 [clearLineDeletedInSegment] 单独整段拦截，
         * 不再指望「静默 150ms」分辨重印是否画完（慢机上物件データ一次计算就会静默超 150ms）。
         */
        const val PROGRESS_QUIET_MS = 150L

        /**
         * 页中保活的最小发布间隔（毫秒）：长链里每秒最多两帧，避免保活本身把渲染层打成
         * 高频重画。与 [PROGRESS_QUIET_MS] 分开计，二者同时满足才发布。
         */
        const val PROGRESS_MIN_INTERVAL_MS = 500L

        /**
         * 标签匹配 = 原版 `Html2PlainText` 的 `"\\<[^<]*\\>"`（HtmlManager.cs:716）。
         * 转义 `<>` 在正则里没有意义，这里写成同样的字面量（同一张规则、同一个来源）。
         */
        private val HTML_TAG_REGEX = Regex("<[^<]*>")

        /**
         * 图形标签（GFX-03 尾行判据用）：img/shape 在 C# HtmlManager.cs:279-280 与 br
         * 同列特殊处理，产 ConsoleImagePart / ConsoleShapePart 节点——无可见文本也是节点。
         */
        private val GRAPHIC_TAG_REGEX = Regex("<(img|shape)\\b", RegexOption.IGNORE_CASE)

        /** HTML 注释：按钮抽取前先剥掉（注释里的标签不参与渲染，也不该进选项栏）。 */
        private val HTML_COMMENT_REGEX = Regex("""<!--.*?-->""", RegexOption.DOT_MATCHES_ALL)

        /**
         * 前缀字色索引的建表上限（字符数）。超过就整段不建表、颜色一律缺省。
         *
         * 颜色只服务右栏色块提示，不参与脚本语义；一段超过 20 万字符的 HTML 本就不该出现，
         * 这道闸只防「坏数据把 UI 线程拖死」——宁可少一块色，不许卡一帧（2026-11-20 ANR）。
         */
        private const val FONT_COLOR_INDEX_MAX_CHARS = 200_000

        /** 超限/空段的共享空索引（查询恒 null，无分配）。 */
        private val EMPTY_FONT_COLORS = EnclosingFontColors(IntArray(0), IntArray(0))

        /** 行首序号前缀（`[0] `、`[ 12] `），只清行首，不动 `返回 [9]` 这种行中序号。 */
        private val ORDINAL_PREFIX_REGEX = Regex("""^\[\s*\d{1,4}\s*\]\s*""")

        /** 同上，但捕获数字本身（`[ 27]` → 27），用于「前缀是否等于 value」的判定。 */
        private val ORDINAL_PREFIX_NUMBER_REGEX = Regex("""^\[\s*(\d{1,4})\s*\]""")

        private val WHITESPACE_REGEX = Regex("""\s+""")

        /** 原版 Unescape 的内置实体名分支（HtmlManager.cs:782-799），键已小写。 */
        private val NAMED_ENTITIES = mapOf(
            "nbsp" to " ",
            "amp" to "&",
            "gt" to ">",
            "lt" to "<",
            "quot" to "\"",
            "apos" to "'",
        )
    }
}
