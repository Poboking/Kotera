/** commonMain：纯 Kotlin 声明（零 JVM-only 用法、依赖闭包全在 commonMain），由 jvmMain 同包迁入；jvmMain 可见 commonMain，调用点零改动。 */
package com.kotera.port.render.font

/**
 * 随包字体族的一条登记。
 *
 * 族名（[family]）是**唯一键**，且必须与 `render/src/main/resources/fonts/<slug>-advance.txt`
 * 里 `#family` 指令逐字相同（slug 由 `FontSidecarCatalog.slugOf` 折叠：
 * ASCII 小写、空白/`-`/`/`/反斜杠 折成单个 `-`）—— 度量侧按族名查 sidecar，
 * 渲染侧按族名查 Typeface，两处必须同一个字符串，否则会静默退化成缺字分档。
 *
 * @property asset APK assets 里的相对路径（`:render` 的 resources 由 Gradle 同步进 assets）
 * @property designPx 源字体的设计点阵尺寸（12 = 12px 点阵；16 = 16px 点阵）。
 *   轮廓族（Sarasa / 霞鹜文楷 / Maple）没有点阵档，登记 18 = 原版正文的实际像素字号
 *   （`ConfigData.cs:66`）。只作溯源信息，渲染字号仍由 [com.kotera.port.render.glyph.CellMetrics] 决定。
 * @property coverageHit 该子集对 `tools/fontsubset/required-codepoints.txt`（7963 码点，由
 *   4.981 出货语料重扫 + 7 个 UNICODE 运行时码点）的命中数
 * @property coverageTotal 闭包总码点数（= 7963）
 * @property occurrenceCoverage 按**语料实际出现次数**加权的覆盖率（0..1）。
 *   这是「读起来卡不卡」的真读数 —— 种类覆盖会骗人（见类文档），**两者是两个数**：
 *   本值必须是 `tools/fontsubset/build_font_pack.py` 的 `load_corpus_freq` × 该族 cmap
 *   实测（分母 = 4.981 语料 `ERB/` 总出现次数 108,464,789，`fonts/font-pack-manifest.txt`
 *   各族的 `occurrence-coverage` 行），不许拿 [coverage] 的比例抄进来。
 *   设置页显示的正是本值（`app/.../SettingsActivity.kt` 的 `fontNote + coverage`）。
 * @property occurrenceMissing 按出现次数算的缺字次数（越少越好）。
 *   **0 是一个实测断言（「一次都没缺过」），不是「没测过」的空白** —— 未登记的族一律先测
 *   再登记；`occurrenceCoverage < 1.0` 而本值为 0 是自相矛盾（缺字次数与字数覆盖率必须
 *   同源于同一次测量），由 `font/BundledFontOccurrenceLedgerTest` 拦。
 * @property occurrenceTotal 本次字数测量的语料总出现次数。历史族来自 261017 快照
 *   （108,464,789 次）；快照换代后新增的族可用新分母，但必须逐族登记，不能混算。
 * @property selectable 是否进设置页的「正文字体」选择列表。当前九族全部可选。
 * @property note 一行说明（来源/许可/宽度口径），进设置页副标题与日志。
 * @property displayName 设置页展示名（可带中文习惯名）；默认等于 [family]。
 *   与 [family] 分开是因为 `family` 是 Typeface / sidecar 的机器键（改名会同时打断
 *   度量与渲染两条查表），展示名只是文案。
 */
data class BundledFontFamily(
    val id: String,
    val family: String,
    val asset: String,
    val designPx: Int,
    val coverageHit: Int,
    val coverageTotal: Int,
    val occurrenceCoverage: Double,
    val occurrenceMissing: Int,
    val selectable: Boolean,
    val note: String,
    val displayName: String = family,
    val occurrenceTotal: Long = 108_464_789L,
) {

    /** 码点种类覆盖率（0..1）。 */
    val coverage: Double get() = if (coverageTotal <= 0) 0.0 else coverageHit.toDouble() / coverageTotal
}

/**
 * 随包字体族注册表（GFX-12 换字体波）。
 *
 * ## 为什么要有这张表
 *
 * 换字体之前，`:render-canvas` 与 `:platform` 两处都把「字体名 → Typeface」硬编码成
 * **单一**随包字体 `fonts/saitamaar-subset.ttf`，`GlyphKey.fontName` / `GlyphRequest.fontName`
 * 完全不参与选族。而 Saitamaar 是**字符画用的比例字体**，正文观感与覆盖率都不理想
 * （upem 1280 的比例 advance，闭包只覆盖 64.97%）。
 *
 * 于是本表把随包字体做成**多族**，由 `Config.FontName`
 * （`ConfigKey.FontName`，`ConfigSpec.kt:122` 默认 `ＭＳ ゴシック`）经
 * `GameSession` → `LineBufferConsoleSink.defaultFontName` 一路传下来的族名选族。
 *
 * ## 原版字体（黑体 / SimHei）为什么不随包
 *
 * 原版 PC 的 `emuera.config` 写的是 `FONT NAME:黑体`（SimHei，18px，微软专有字体），
 * **不可随包分发**（中易/微软授权；仓内 `tools/fontsubset/guard_source` 也直接拒绝）。
 * 因此「用原版字体」落地为**最接近的合法替身**：**Sarasa Mono SC**
 * （思源黑体同源、OFL-1.1、严格 1:2、18px），它比原版黑体多了完整的日文/符号覆盖面，
 * 中文简体字形与黑体同类（无衬线、等宽），是本仓的默认正文族。
 * `Config.FontName` 里的 `黑体` / `SimHei` / `ＭＳ ゴシック` 一族全部经别名表折到它。
 *
 * ## 候选是怎么筛出来的（读数见 `fonts/font-pack-manifest.txt`；美咲不在那份 manifest 里 ——
 * 它不是 `build_font_pack.py` 的候选族，两个口径的实测出处写在 [MISAKI] 的文档里）
 *
 * 判据是**三条**：语料码点闭包的**种类**覆盖、按语料**实际出现次数**加权的覆盖
 * （后者才是「读起来卡不卡」）、以及 **advance 是否严格 1:2**（布局侧 `Grid` 的格数口径，
 * PC 基准 199 列 = `EmueraConsole.cs:3255` 的 `GetByteCount`）。逐字体实测
 * （2026-11-05，4.981 出货语料；闭包随后补入 7 个 `UNICODE()` 运行时码点，7956 -> 7963，
 * 种类覆盖按新分母 7963 重算；字数覆盖仍按各族登记的快照分母）：
 *
 * | 字体 | 许可 | upem | 种类覆盖 | 字数覆盖 | advance 主体 | 结论 |
 * |---|---|---|---|---|---|---|
 * | **Sarasa Mono SC** | OFL-1.1 | 1000 | 7887/7963 = 99.05% | **99.999%** | 500 : 1000 | **默认**（原版黑体替身） |
 * | **霞鹜文楷等宽** | OFL-1.1（RFN，子集已改名） | 1000 | 7651/7963 = 96.08% | 99.961% | 500 : 1000 | 备选（楷体观感） |
 * | **Maple Mono CN** | OFL-1.1 | 1000 | 7213/7963 = 90.58% | 99.182% | 600 : 1200 | 备选（圆润等宽） |
 * | **小赖字体等宽** | OFL-1.1（RFN，子集已改名） | 1000 | 7637/7963 = 95.91% | 99.994% | 500 : 1000 | 备选（手写圆润） |
 * | **Unifont 15.0.01** | OFL-1.1 / GPLv2+FE | 1024 | 7916/7963 = 99.41% | **100.000%** | 512 : 1024 | **兜底族**（只差 47 个码点） |
 * | **Fusion Pixel 12px** | OFL-1.1 | 1200 | 7136/7963 = 89.61% | 99.917% | 600 : 1200 | 备选（像素） |
 * | Ark Pixel 12px | OFL-1.1 | 1200 | 7146/7963 = 89.74% | 99.515% | 600 : 1200 | 备选（像素，点字更全） |
 * | **Saitamaar** | 公有领域 | 1280 | 5169/7963 = 64.91% | 95.300% | 比例 | 字符画族（`SETFONT "Saitamaar"`） |
 * | **MisakiGothic** | 自由使用（門真なむ） | 2048 | 4977/7963 = 62.50% | 95.031% | 严格 1:2 | 观感档 |
 * | **UmePlus Gothic** | 梅フォント / M+ 许可（可再配布） | 4096 | 5781/7963 = 72.56% | 96.550%※ | 2048 : 4096 | `ＭＳ ゴシック` 同格宽替身（eratk 默认） |
 *
 * ※ UmePlus Gothic 的字段数覆盖是在本机 4.981-261017 语料树（`KOTERA_GAMEDIR/ERB`，
 * 102,356,589 次 / 7,929 种）实测的，按 `BundledFontFamily.occurrenceTotal` 逐族登记新分母
 * （Sarasa 与 Unifont 按 261220 语料重测，分母 121,312,899；其余族仍按各自登记的快照分母），不混算。
 *
 * ## 每游戏的默认族（SHELL-PROFILE `defaultFont`）
 *
 * 原版 `FONT NAME:ＭＳ ゴシック` 的语料（eratk 等）按 MS Gothic 的全角=2×半角格宽画地图 /
 * 字符画；MS Gothic 是微软专有字体（name ID 13 禁止再分发，`tools/fontsubset/guard_source`
 * 硬拒），因此随包给的是**同格宽替身 UmePlus Gothic**（自由许可、严格 1:2）。
 * 壳层 `profile.json` 的 `defaultFont` 经 Gradle `resValue` → [setDefaultFamilyOverride]
 * 在 `Application.onCreate` 落定，把「空名 / 未知字体名 / PC 原版字体别名」的落点从
 * [SARASA] 换成该族；未配的包（eraTW 线）逐字不变。
 *
 * Cubic 11 与 DotGothic16 仍**淘汰**：前者 169 个码点 advance = 1300（upem 1200），
 * 超出一个全角格、屏上会压到下一格；后者是 JIS X 0208 口径，中文简体字大面积缺失。
 *
 * ## 缺字回落（逐字形，确定性）
 *
 * 原版缺字时靠 GDI 的 font linking 挂到系统字体，结果随机器安装的字体变化。
 * 移植侧改成**固定的随包链**（全链由 [GlyphFallback.chainFor] 组装，本表只给兜底段
 * [fallbacksFor]）：
 *
 * ```
 * 选中族 -> Sarasa（除自身）-> Unifont -> .notdef（方框）
 * ```
 *
 * 判据是 `Paint.hasGlyph`（API 23+；minSdk 21 时整链退化为选中族 + 系统回退）。
 * 整链只含随包族 ⇒ 同一份 APK 在任何机器上缺字表现一致；Unifont 覆盖 7916/7963，
 * 链尾只剩 47 个码点（9 个私用区 + 38 个增补平面 emoji/音乐符号），屏上是最后一个方框。
 * 补入 7 个 `UNICODE()` 运行时码点后（▄ U+2584 等，见 `tools/fontsubset/scan_codepoints.py`），
 * 回退链前两档 Sarasa / Unifont 已按新闭包重出子集；其余族子集未重出，缺的 7 个码点由这两档兜。
 *
 * ## 名称解析
 *
 * ```
 * resolve(requested):  requested 空/未登记 -> default（缺省 Sarasa Mono SC；壳层可配置覆盖）
 *                      requested 命中登记族名 -> 该族
 *                      PC 原版系统字体名（黑体 / SimHei / ＭＳ ゴシック …）-> default
 *                      登记族别名（sarasa mono / lxgw-wenkai-mono …）-> 该族
 * ```
 *
 * **永不抛、永不返回 null** —— 与 `FontFactory.GetFont` 的 try/catch → null 同向
 * （spec: `FontFactory.cs:52-54`），只是移植侧把 null 提前折成默认族，省掉每个调用点的空判。
 */
object BundledFontFamilies {

    /** 内建默认正文族 —— 原版黑体的合法替身；未配 `defaultFont` 的包一直用它。 */
    const val DEFAULT_FAMILY: String = "Sarasa Mono SC"

    /** 字符画族（`SETFONT "Saitamaar"` 的落点，语料里 14 处）。 */
    const val ASCII_ART_FAMILY: String = "Saitamaar"

    /** 兜底族：缺字链的最后一档（覆盖 7916/7963，剩下的才是真方框）。 */
    const val FALLBACK_FAMILY: String = "Unifont"

    /** 闭包总码点数（`tools/fontsubset/required-codepoints.txt` 的行数，4.981 语料重扫 + 7 个运行时码点）。 */
    const val REQUIRED_CODEPOINTS: Int = 7963

    /**
     * Sarasa Mono SC（**默认正文族**）：原版黑体（SimHei）的合法替身。
     *
     * 来源：npm `@be5invis/sarasa-gothic-sc` 0.36.0 的 `sarasa-mono-sc-regular.ttf`
     * （OFL-1.1，无 Reserved Font Name）。字形同源思源黑体（Source Han Sans），
     * 半角 500 / 全角 1000（upem 1000），严格 1:2，与布局侧 `Grid` 的格数口径一致。
     *
     * 读数：种类覆盖 7887/7963 = 99.05%，按出现次数加权 99.999%（121,311,586 / 121,312,899 次），
     * 只缺 1313 次 —— 字数覆盖最高、缺字最少的一档，且缺的码点由 [UNIFONT] 兜。
     * 本次字数覆盖按 261220 语料重测（分母 121,312,899），故 [occurrenceTotal] 单独登记。
     * 原版 18px 正文在这里按 [designPx] 登记为 18（轮廓族无点阵档）。
     */
    val SARASA: BundledFontFamily = BundledFontFamily(
        id = "sarasa",
        family = DEFAULT_FAMILY,
        asset = "fonts/sarasa-mono-sc-subset.ttf",
        designPx = 18,
        coverageHit = 7887,
        coverageTotal = REQUIRED_CODEPOINTS,
        occurrenceCoverage = 0.9999892,
        occurrenceMissing = 1313,
        selectable = true,
        note = "思源黑体同源 · OFL-1.1 · 原版黑体替身 · 严格 1:2",
        displayName = "更纱黑体等宽（Sarasa Mono SC）",
        occurrenceTotal = 121_312_899L,
    )

    /**
     * 霞鹜文楷等宽（LXGW WenKai Mono）：楷体观感档。
     *
     * 来源：`lxgw/LxgwWenKai` v1.530 的 `LXGWWenKaiMono-Regular.ttf`（OFL-1.1）。
     * **该字体声明了 Reserved Font Name**，所以子集在 `build_font_pack.py` 里用
     * `name` 表改名成 `Kotera WenKai Mono` 后再分发（OFL-1.1 §3 要求）；
     * [family] 就是改名后的机器键，展示名仍是原名（[displayName]）。
     *
     * 读数：种类覆盖 7651/7963 = 96.08%，字数覆盖 99.961%（缺 42,354 次）。
     */
    val LXGW_WENKAI: BundledFontFamily = BundledFontFamily(
        id = "lxgw",
        family = "Kotera WenKai Mono",
        asset = "fonts/lxgw-wenkai-mono-subset.ttf",
        designPx = 18,
        coverageHit = 7651,
        coverageTotal = REQUIRED_CODEPOINTS,
        occurrenceCoverage = 0.9996095,
        occurrenceMissing = 42354,
        selectable = true,
        note = "霞鹜文楷等宽 · OFL-1.1 · 楷体观感 · 严格 1:2",
        displayName = "霞鹜文楷等宽（LXGW WenKai Mono）",
    )

    /**
     * Maple Mono CN：圆润等宽档。
     *
     * 来源：npm `maple-mono-cn` 7.0.0 的 `MapleMono-CN-Regular.ttf`（OFL-1.1，无 RFN）。
     * 半角 600 / 全角 1200（upem 1000），严格 1:2。
     *
     * 读数：种类覆盖 7213/7963 = 90.58%，字数覆盖 99.182%（缺 887,528 次 ——
     * 缺的是若干高频简体字，因此只作观感档，不作默认）。
     */
    val MAPLE_MONO: BundledFontFamily = BundledFontFamily(
        id = "maple",
        family = "Maple Mono CN",
        asset = "fonts/maple-mono-cn-subset.ttf",
        designPx = 18,
        coverageHit = 7213,
        coverageTotal = REQUIRED_CODEPOINTS,
        occurrenceCoverage = 0.9918173,
        occurrenceMissing = 887528,
        selectable = true,
        note = "Maple Mono CN · OFL-1.1 · 圆润等宽 · 严格 1:2",
        displayName = "Maple Mono CN（圆润等宽）",
    )

    /**
     * 小赖字体等宽（Xiaolai Mono）：手写圆润观感档。
     *
     * 来源：`lxgw/kose-font` v3.126 的 `XiaolaiMono-Regular.ttf`（OFL-1.1）。
     * 源字体声明 Reserved Font Name，子集在 `build_font_pack.py` 里改名为
     * `Kotera Xiaolai Mono` 后分发；半角 500 / 全角 1000（upem 1000），严格 1:2。
     *
     * 读数：种类覆盖 7637/7963 = 95.91%，字数覆盖 99.994%（缺 6,554 次）。
     * 本次测量使用 261111 快照（109,702,765 次），因此 [BundledFontFamily.occurrenceTotal]
     * 单独登记为新分母，不冒充历史族的 261017 测量口径。
     */
    val XIAOLAI_MONO: BundledFontFamily = BundledFontFamily(
        id = "xiaolai",
        family = "Kotera Xiaolai Mono",
        asset = "fonts/xiaolai-mono-subset.ttf",
        designPx = 18,
        coverageHit = 7637,
        coverageTotal = REQUIRED_CODEPOINTS,
        occurrenceCoverage = 0.9999402567,
        occurrenceMissing = 6554,
        selectable = true,
        note = "小赖字体等宽 · OFL-1.1 · 手写圆润 · 严格 1:2",
        displayName = "小赖字体等宽（Xiaolai Mono）",
        occurrenceTotal = 109_702_765L,
    )

    /**
     * Saitamaar 子集（公有领域）：**字符画族**，`SETFONT "Saitamaar"` 的落点（语料 14 处）。
     *
     * 它是**比例字体**（upem 1280：空格 400 / 数字 640 / 拉丁 800 / CJK 1280），
     * 1:2 网格对它不严格成立；布局侧仍按 `Grid` 的格数排、单字横向缩放进格内。
     * 种类覆盖 5169/7963 = 64.91%，字数覆盖 95.300%（缺 5,098,238 次）——
     * 2026-10-25 至 2026-11-05 曾是默认正文族，现回归字符画本职，正文默认让位 [SARASA]。
     */
    val SAITAMAAR: BundledFontFamily = BundledFontFamily(
        id = "saitamaar",
        family = ASCII_ART_FAMILY,
        asset = "fonts/saitamaar-subset.ttf",
        designPx = 16,
        coverageHit = 5169,
        coverageTotal = REQUIRED_CODEPOINTS,
        occurrenceCoverage = 0.9529964,
        occurrenceMissing = 5098238,
        selectable = true,
        note = "Saitamaar · 公有领域 · 比例字体按 1:2 兜底",
    )

    /**
     * 美咲ゴシック（kotera 早期安卓版观感）：**备选正文族**。
     *
     * 来源：`up9cloud/font-misaki` 的 `misaki_gothic.ttf`（美咲フォント，作者 門真なむ，
     * 自由使用）；advance 严格 1:2（upem 2048：半角 1024 / 全角 2048），正好符合布局侧的
     * `Grid` 格数口径。
     *
     * 读数（2026-11-05，4.981 语料实测）：种类覆盖 **4977/7963 = 62.50%**，
     * 按出现次数加权是 **95.031%**（缺 5,389,921 次 / 108,464,789 次）——
     * 两个数必须分开写：种类覆盖低是因为缺的多数是冷僻字，正文读起来只缺约 5% 的出现次数。
     * 缺字走**随包回落链**（Sarasa → Unifont），不再依赖系统字体。
     * 旧登记曾把种类比 0.6287 抄进 [BundledFontFamily.occurrenceCoverage]、缺字数写 0，
     * 由 `font/BundledFontOccurrenceLedgerTest` 拦住，不许再退回去。
     */
    val MISAKI: BundledFontFamily = BundledFontFamily(
        id = "misaki",
        family = "MisakiGothic",
        asset = "fonts/misaki-gothic.ttf",
        designPx = 8,
        coverageHit = 4977,
        coverageTotal = REQUIRED_CODEPOINTS,
        occurrenceCoverage = 0.9503072,
        occurrenceMissing = 5389921,
        selectable = true,
        note = "美咲ゴシック（kotera 原版观感）· 严格 1:2 · 缺字走随包回落",
    )

    /** 缝合像素 12px：像素观感档（半角 600 / 全角 1200）。 */
    val FUSION_PIXEL: BundledFontFamily = BundledFontFamily(
        id = "fusion",
        family = "Fusion Pixel 12px",
        asset = "fonts/fusion-pixel-12px-subset.ttf",
        designPx = 12,
        coverageHit = 7136,
        coverageTotal = REQUIRED_CODEPOINTS,
        occurrenceCoverage = 0.9991703,
        occurrenceMissing = 89992,
        selectable = true,
        note = "缝合像素 12px · OFL-1.1 · 半角 600 / 全角 1200",
    )

    /** 方舟像素 12px：像素观感档里点字（盲文）覆盖最全的一档。 */
    val ARK_PIXEL: BundledFontFamily = BundledFontFamily(
        id = "ark",
        family = "Ark Pixel 12px",
        asset = "fonts/ark-pixel-12px-subset.ttf",
        designPx = 12,
        coverageHit = 7146,
        coverageTotal = REQUIRED_CODEPOINTS,
        occurrenceCoverage = 0.9951502,
        occurrenceMissing = 526038,
        selectable = true,
        note = "方舟像素 12px · OFL-1.1 · 点字（盲文）覆盖更全",
    )

    /**
     * GNU Unifont 16px：**兜底族**（[FALLBACK_FAMILY]），也是「零方框」档。
     *
     * 种类覆盖 7916/7963 = 99.41%，字数覆盖 100.000%（只缺 527 次），
     * 剩下的 47 个码点（9 个私用区 + 38 个增补平面 emoji/音乐符号）才是真方框。
     * 本次字数覆盖按 261220 语料重测（分母 121,312,899），故 [occurrenceTotal] 单独登记。
     */
    val UNIFONT: BundledFontFamily = BundledFontFamily(
        id = "unifont",
        family = FALLBACK_FAMILY,
        asset = "fonts/unifont-subset.ttf",
        designPx = 16,
        coverageHit = 7916,
        coverageTotal = REQUIRED_CODEPOINTS,
        occurrenceCoverage = 0.9999957,
        occurrenceMissing = 527,
        selectable = true,
        note = "GNU Unifont 16px · OFL-1.1 · 兜底族（只差 emoji/私用区）",
        occurrenceTotal = 121_312_899L,
    )

    /**
     * UmePlus Gothic（梅フォント＋，`ＭＳ ゴシック` 的**同格宽合法替身**）：eratk 的默认族。
     *
     * 来源：Debian `fonts-umeplus` 20180604 的 `umeplus-gothic.ttf`（梅フォント 汉字 + M+ 假名/拉丁，
     * 两个许可都允许商用/复制/再配布/修改，原文见 `fonts/LICENSE-UmePlus.txt`）。
     * 源包说明它按 MS Gothic 的格宽设计；实测 upem 4096 下 advance 只有 4096（全角）与 2048（半角）
     * 两种 —— **严格 1:2**，`ＭＳ ゴシック` 语料的地图 / 字符画按它排不会错格。
     *
     * MS Gothic 本身不能随包（微软 name ID 13 禁止子集再分发，`guard_source` 硬拒），
     * 所以 eratk 的 `profile.json` 把 `defaultFont` 配到本族：语料 `emuera.config` 里的
     * `フォント名:ＭＳ ゴシック` 经 [DEFAULT_ALIASES] 折到本游戏的默认族 = 本族。
     *
     * 读数：种类覆盖 5781/7963 = 72.56%（日文字体缺大量简体字，缺字走随包回落链
     * `UmePlus Gothic → Sarasa → Unifont`），字数覆盖 96.550%（缺 3,531,387 次 / 102,356,589 次，
     * 实测语料树 = 本机 4.981-261017；[occurrenceTotal] 按族单独登记，不冒充历史族的旧分母）。
     */
    val UMEPLUS_GOTHIC: BundledFontFamily = BundledFontFamily(
        id = "umeplus",
        family = "UmePlus Gothic",
        asset = "fonts/umeplus-gothic-subset.ttf",
        designPx = 18,
        coverageHit = 5781,
        coverageTotal = REQUIRED_CODEPOINTS,
        occurrenceCoverage = 0.9654991727,
        occurrenceMissing = 3531387,
        selectable = true,
        note = "梅フォント＋ · 梅/M+ 许可 · MS Gothic 同格宽替身 · 严格 1:2",
        displayName = "UmePlus Gothic（MS Gothic 同格宽替身）",
        occurrenceTotal = 102_356_589L,
    )

    /** 全部登记族（顺序即设置页展示顺序；默认族由 [SELECTABLE] 提到首位）。 */
    val ALL: List<BundledFontFamily> = listOf(
        SARASA, UMEPLUS_GOTHIC, LXGW_WENKAI, MAPLE_MONO, XIAOLAI_MONO, SAITAMAAR, MISAKI,
        FUSION_PIXEL, ARK_PIXEL, UNIFONT,
    )

    /**
     * 壳层配置覆盖的默认族（SHELL-PROFILE `defaultFont`；由 `Application.onCreate` 装配）。
     * null = 用内建默认 [SARASA]。`@Volatile`：装配在进程入口，读取在 UI / 渲染线程。
     */
    @Volatile
    private var defaultOverride: BundledFontFamily? = null

    /**
     * 把本进程的默认族改成本包配置的族（如 eratk 的 `UmePlus Gothic`）。
     *
     * 传 null / 空白 = 取消覆盖；未登记的名字同样取消覆盖（与 [resolve] 的「永不抛」同纪律：
     * 壳层配错字体名只该退回内建默认，不该开不了机）。只认登记族名与登记 id，不认别名表。
     *
     * **调用时机**：必须在任何界面 / 渲染尺 / 宽度缓存创建之前（`KoteraApplication.onCreate`
     * 早于一切 Activity / View）；之后再改，已经建好的 `ResolvedFontFamilyCache` / 宽度缓存
     * 里可能还存着旧默认族的解算结果。
     *
     * 影响面（全部经 [default] 取值）：空名 / 未知名 / PC 原版字体别名（[DEFAULT_ALIASES]）的落点，
     * 以及 [SELECTABLE] 的首项。登记族自己的族名（`Sarasa Mono SC` / `Saitamaar` …）不受影响。
     */
    fun setDefaultFamilyOverride(requested: String?) {
        defaultOverride = if (requested.isNullOrBlank()) null else explicitOf(requested)
    }

    /** 精确查族（登记族名，或登记 id）——不查别名表；不命中返回 null。 */
    private fun explicitOf(requested: String): BundledFontFamily? {
        val key = normalize(requested)
        byNormalizedKey(key)?.let { return it }
        return ALL.firstOrNull { it.id == key }
    }

    /**
     * 可进设置页「正文字体」列表的族，**默认族恒排第一**（其余保持 [ALL] 顺序）。
     *
     * 做成 getter 而不是 `val`：默认族可经 [setDefaultFamilyOverride] 按包改
     * （eratk = UmePlus Gothic），列表首项要跟着走，否则设置页会把「默认」标回 Sarasa。
     */
    val SELECTABLE: List<BundledFontFamily>
        get() {
            val current = default
            val base = ALL.filter { it.selectable }
            if (base.none { it.id == current.id }) return base
            return listOf(current) + base.filter { it.id != current.id }
        }

    /** 默认族实体：壳层覆盖优先，缺省 [SARASA]。 */
    val default: BundledFontFamily get() = defaultOverride ?: SARASA

    /**
     * 兜底段（**不含选中族自身**，已去重）—— 只回答「选中族之后试谁」，
     * 不是全链；全链（选中族在首位）由 [GlyphFallback.chainFor] 组装，
     * 度量尺与绘制两处都只读那一条（本函数在 `render/src/main` 里只有它一个调用点）。
     *
     * 规则只有一条：选中族 → [SARASA] → [UNIFONT]，去掉重复项。
     * 因此默认族 Sarasa 的兜底段是 `[Unifont]`，Unifont 的是 `[Sarasa]`，
     * 其它族（含 UmePlus Gothic：只覆盖 72.66% 码点，缺的简体字走这里）是 `[Sarasa, Unifont]`。
     * 整段只含随包族 ⇒ 机型无关。
     */
    fun fallbacksFor(family: BundledFontFamily): List<BundledFontFamily> {
        val chain = ArrayList<BundledFontFamily>(2)
        for (candidate in listOf(SARASA, UNIFONT)) {
            if (candidate.id != family.id) chain.add(candidate)
        }
        return chain
    }

    /**
     * PC 原版系统字体名（`ＭＳ ゴシック` / `黑体` / `SimHei` …）→ **本游戏的默认替身族**。
     *
     * 语料里 `SETFONT` / `FONT NAME:` 写的是 Windows 自带字体名，安卓上没有这些字体；
     * 原版那一步是 GDI 通用替换（`FontFactory.cs:33-48`），移植侧把这些名字折到 [default]：
     * 未配 `defaultFont` 时 = Sarasa Mono SC（与引入本配置前逐字相同），
     * 配了 `defaultFont: UmePlus Gothic` 的 eratk 则折到 UmePlus Gothic（`ＭＳ ゴシック` 的同格宽替身）。
     *
     * 全键**小写去空白**后比对；登记族名自己的精确命中优先（见 [resolve]）。
     */
    private val DEFAULT_ALIASES: Set<String> = buildSet {
        for (name in listOf(
            "ｍｓ ゴシック", "ms gothic", "ｍｓ ｐゴシック", "ms p gothic",
            "ｍｓ 明朝", "ms mincho", "黑体", "simhei", "宋体", "simsun",
            "等线", "dengxian",
        )) {
            add(normalize(name))
        }
    }

    /**
     * 登记族的习惯写法（连字符 / 空格差异）→ 登记族 id。
     * 与 [DEFAULT_ALIASES] 分开：这些指向**具体某族**，不随游戏的默认族覆盖漂移。
     */
    private val ALIASES: Map<String, String> = buildMap {
        for (name in listOf("sarasa gothic sc", "sarasa mono", "更纱黑体", "更纱黑体等宽")) {
            put(normalize(name), SARASA.id)
        }
        for (name in listOf("lxgw wenkai mono", "lxgw-wenkai-mono", "lxgw wenkai", "霞鹜文楷等宽")) {
            put(normalize(name), LXGW_WENKAI.id)
        }
        for (name in listOf("maple mono cn", "maple-mono-cn", "maple mono", "maple-mono")) {
            put(normalize(name), MAPLE_MONO.id)
        }
        for (name in listOf("xiaolai mono", "xiaolai-mono", "小赖字体等宽", "小頼フォント等幅")) {
            put(normalize(name), XIAOLAI_MONO.id)
        }
        for (name in listOf("saitamaar", "saitama ar")) {
            put(normalize(name), SAITAMAAR.id)
        }
        for (name in listOf("umeplus-gothic", "umeplus", "梅plusゴシック")) {
            put(normalize(name), UMEPLUS_GOTHIC.id)
        }
    }

    /** 族名归一：全角/半角空白一律删掉，ASCII 折小写。 */
    private fun normalize(name: String): String =
        buildString(name.length) {
            for (ch in name) {
                if (ch.isWhitespace() || ch == '　') continue
                append(if (ch in 'A'..'Z') ch + 32 else ch)
            }
        }

    /**
     * 登记族名的**预归一键**（启动期算一次）。
     *
     * 为什么要有它：热路径此前每次 [byFamily] 都对九个登记族名各建一遍 `StringBuilder`
     * 再 `toString` —— 2026-11-20 vivo ANR 的冻结栈顶
     * （`StringBuilder.toString ← normalize ← byFamily ← resolve ← FontWidthRuler.advanceCells`）
     * 正是它；折行一整屏几千码位 × 9 次归一就是秒级。预归一后 [byFamily]/[resolve]
     * 对请求名只归一一次、其余全是短串比较，**零分配**。
     * （调用侧真正的去分配靠 `ResolvedFontFamilyCache`；本表把缓存未命中的残路也变便宜。）
     */
    private val NORMALIZED_FAMILIES: List<Pair<String, BundledFontFamily>> =
        ALL.map { normalize(it.family) to it }

    /** 归一键 → 族实例；不命中返回 null（调用方按既有优先级落到别名表或默认族）。 */
    private fun byNormalizedKey(key: String): BundledFontFamily? {
        for ((normalized, entry) in NORMALIZED_FAMILIES) {
            if (normalized == key) return entry
        }
        return null
    }

    /** 按 id 查（`sarasa` / `umeplus` / `lxgw` / `maple` / `xiaolai` / `saitamaar` / `misaki` / `fusion` / `ark` / `unifont`）。 */
    fun byId(id: String): BundledFontFamily? = ALL.firstOrNull { it.id == id }

    /** 按族名精确查（大小写不敏感，空白已归一）。 */
    fun byFamily(family: String): BundledFontFamily? = byNormalizedKey(normalize(family))

    /**
     * 配置里的字体名 → 实际使用的族。**永不返回 null、永不抛。**
     *
     * 优先级：登记族名 > PC 原版字体别名（→ [default]）> 登记族别名 > [default]。
     * 请求名只归一一次（旧实现 `byFamily` 与别名表各归一一遍，白做一次）。
     */
    fun resolve(requested: String?): BundledFontFamily {
        if (requested.isNullOrBlank()) return default
        val key = normalize(requested)
        byNormalizedKey(key)?.let { return it }
        if (key in DEFAULT_ALIASES) return default
        ALIASES[key]?.let { return byId(it) ?: default }
        return default
    }
}
