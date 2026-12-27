//! v4 文本引擎：cosmic-text 整形/断行 + swash R8 光栅。
//!
//! 边界（CONTRACT-CONVERGE-S1 §3）：
//! - **只做横排**；ruby / 竖排 / 富文本编辑 / 可访问性树不在本轮。
//! - 字体只认注册进来的随包字体，**不枚举系统字体**；缺省字体未注册 ⇒ 会话 fail-closed。
//! - DPR 属渲染器内部：排版在逻辑 px，栅格按 `scale` 到设备像素。
//! - 字体字节与缓存留在 Rust；Kotlin 只发字符串 + 样式。

use std::borrow::Cow;
use std::collections::HashMap;
use std::sync::Arc;

use cosmic_text::{
    Align as CosmicAlign, Attrs, Buffer, Ellipsize, EllipsizeHeightLimit, Family, Feature,
    FeatureTag, FontFeatures, FontSystem, Metrics, Shaping, Style, Weight, Wrap,
};
use cosmic_text::fontdb;

mod effects;
pub(crate) use effects::MAX_EFFECT_RADIUS;

/// 一条 run 的排版输入（已从 FrameIR v4 解码）。
#[derive(Clone, Debug)]
pub struct RunSpec<'a> {
    pub text: &'a str,
    /// 逻辑坐标盒 `[x, y, w, h]`；`w <= 0` = 不约束宽度。
    pub box_: [f32; 4],
    pub font_id: u32,
    pub size_px: f32,
    pub weight: u16,
    pub italic: bool,
    pub letter_spacing: f32,
    pub line_height: Option<f32>,
    /// 0=word 1=char 2=none（编码侧已断好或强制单行）。
    pub wrap: u8,
    /// 0=start(auto RTL) 1=center 2=end 3=justify。
    pub align: u8,
    pub max_lines: Option<u32>,
    /// 超过末行时用省略号收尾（FrameIR `ELLIPSIS`）。
    pub ellipsis: bool,
    /// 多行时等宽化行宽（`BALANCE`）；`PRETTY` 尽量消除末行孤字。
    pub balance: bool,
    pub pretty: bool,
    /// 强制 RTL 段基方向（`RTL`）。
    pub rtl: bool,
    /// 首行/其余行水平缩进（px）。挂起缩进用于后续行。
    pub first_indent: f32,
    pub hanging_indent: f32,
    /// 制表位间距（px；0 = 缺省 4 em）。
    pub tab_stop: f32,
    /// OpenType feature 位（`feature_bits`）。
    pub features_on: u32,
    pub features_off: u32,
    /// true = 竖排（§17.6 `STYLE_VERTICAL`）：纵列推进，CJK/全角直立，拉丁/半角顺时针旋转 90°。
    pub vertical: bool,
    /// true = 不做宽度约束，字形横向贴到 `box_[2]`（旧 Canvas `textScaleX` 口径）。
    pub fit_box: bool,
    /// true = 生成 LCD RGB 亚像素覆盖率（三通道分别混合）；false = 旧 Canvas 灰度覆盖度。
    pub lcd_subpixel: bool,
    /// 逐格目标前进宽（物理 px，码点序与 [`Self::text`] 一致）。
    ///
    /// `Some` 时整段在 cosmic-text 一次性整形（不拆字，保留 kerning/连字上下文），
    /// 每个字形按其覆盖码点区间对齐到累加格位；单字自然 advance 超格宽时只对该字形
    /// 局部横向压缩，不再按 `box_[2]` 整盒拉伸。`None` = 既有自然排版路径。
    pub cell_advances_px: Option<Cow<'a, [f32]>>,
}

/// 一个字形在逻辑画布上的落点（左上角，非基线）。
#[derive(Clone, Debug)]
pub struct GlyphPlacement {
    pub font_id: u32,
    pub glyph_id: u16,
    pub size_px: f32,
    pub weight: u16,
    pub x: f32,
    pub y: f32,
    /// 本字形局部横向压缩系数（≤1.0，1.0 = 自然宽）；格位模式下单字超格宽时按
    /// 格宽/自然 advance 压缩，窄字不拉宽。发射侧按它收窄覆盖图宽度。
    pub scale_x: f32,
    /// 本字形**实际用的那张光栅**（含 x/y 亚像素分箱与落点偏移）。
    ///
    /// 不能只拿 (font, glyph, size, weight) 回头再查缓存：同一字形在不同亚像素位置会有
    /// 多张光栅，缓存里按 HashMap 序取到哪张不确定，重放就会差几个像素。
    pub raster: Arc<RasterGlyph>,
    /// true = 光栅已顺时针旋转 90°（竖排拉丁/半角）；图集 key 必须与横排同字形区分。
    pub rotated: bool,
    /// 本字形所用光栅的 x 亚像素分箱（0..3，`cosmic_text::SubpixelBin` 编码）。
    pub x_bin: u8,
    /// 本字形所用光栅的 y 亚像素分箱（0..3）。
    pub y_bin: u8,
    /// 是否斜体（斜体与直立的同字形光栅不同，图集键必须区分）。
    pub italic: bool,
    /// cosmic-text `CacheKeyFlags` 位（FAKE_ITALIC / DISABLE_HINTING / PIXEL_FONT）。
    pub flags: u32,
    /// 本字形源光栅的缓存键（含竖排旋转位）；效果层外扩掩码按它 + 半径缓存共享。
    pub(crate) raster_key: RasterKey,
}

/// 排版结果：字形落点 + 文本段几何（回传 Kotlin 做自由排版命中）。
///
/// 所有坐标（`glyphs`、`bounds`、`line_rules`、`vertical_rules`、`cluster_spans`）
/// 均**相对排版盒左上角**（CAP-50）；调用方按 `run.box_[0]/box_[1]` 加回屏幕原点。
#[derive(Clone, Debug, Default)]
pub struct TextLayout {
    pub glyphs: Vec<GlyphPlacement>,
    /// 实际排版盒 `[0, 0, w, h]`（相对盒左上角）。
    pub bounds: [f32; 4],
    pub lines: u32,
    /// 逐行装饰线度量（逻辑坐标）：下划线/删除线按请求族字体度量逐行绘制。
    pub line_rules: Vec<LineRuleMetrics>,
    /// 竖排逐列装饰线度量（横排为空）。
    pub vertical_rules: Vec<VerticalRuleMetrics>,
    /// 每个字形的 cluster 字节区间与几何范围（逻辑坐标），供 ruby 等行内注音定位。
    pub cluster_spans: Vec<ClusterSpan>,
}

/// 一个 cluster 的源字节区间与画布几何（逻辑坐标）。
#[derive(Clone, Copy, Debug, Default)]
pub struct ClusterSpan {
    pub start: u32,
    pub end: u32,
    pub x0: f32,
    pub x1: f32,
    pub y0: f32,
    pub y1: f32,
    pub baseline: f32,
}

/// 竖排一列的装饰线几何：列右缘/中线 + 列纵向起止。横排用 [`LineRuleMetrics`]。
#[derive(Clone, Copy, Debug, Default, PartialEq)]
pub struct VerticalRuleMetrics {
    pub underline_x: f32,
    pub strikeout_x: f32,
    pub top: f32,
    pub bottom: f32,
    pub stroke_size: f32,
}

/// 一行的装饰线几何（逻辑坐标）：行文本范围 + 基线 + 字体自带的下划线/删除线度量。
///
/// 度量口径来自 swash `Metrics`（与 FreeType/Skia 同源）：
/// - `underline_offset`：基线到**下划线顶边**的有符号距离（基线以下为负）；
/// - `strikeout_offset`：基线到**删除线顶边**的有符号距离（基线以下为负）；
/// - `stroke_size`：推荐线宽（px）。
#[derive(Clone, Copy, Debug, Default, PartialEq)]
pub struct LineRuleMetrics {
    pub left: f32,
    pub right: f32,
    pub baseline: f32,
    /// 基线到字形上缘的 ascent（px，正数）。
    pub ascent: f32,
    pub underline_offset: f32,
    pub strikeout_offset: f32,
    pub stroke_size: f32,
}

/// 一张字形光栅（swash 输出，已按设备像素栅格）。
///
/// - `color == true`：`data` 是 `width * height * 4` 字节的 RGBA 直通 alpha（COLR/emoji）；
/// - `subpixel == true`：`data` 是 `width * height * 3` 字节的 R/G/B 亚像素覆盖率；
/// - 两者均 false：`data` 是 `width * height` 字节的单通道灰度覆盖度。
#[derive(Clone, Debug)]
pub struct RasterGlyph {
    pub width: u32,
    pub height: u32,
    /// 相对笔位的左上角偏移（设备像素）。
    pub left: i32,
    pub top: i32,
    /// 彩色字形标记（RGBA 数据）。
    pub color: bool,
    /// LCD RGB 亚像素覆盖率标记（RGB 3 B/px 数据）。
    pub subpixel: bool,
    /// R8 覆盖度（`width*height`）、RGBA（4 B/px）或 RGB 亚像素（3 B/px）。
    pub data: Vec<u8>,
}

impl RasterGlyph {
    /// 把三通道亚像素覆盖率压成单通道覆盖度（效果层/不支持 LCD 的组退回灰度用）。
    fn to_coverage(&self) -> RasterGlyph {
        if !self.subpixel {
            return self.clone();
        }
        let data = self
            .data
            .chunks_exact(3)
            .map(|px| {
                ((u16::from(px[0]) + u16::from(px[1]) + u16::from(px[2])) / 3) as u8
            })
            .collect();
        RasterGlyph {
            width: self.width,
            height: self.height,
            left: self.left,
            top: self.top,
            color: false,
            subpixel: false,
            data,
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub(crate) struct RasterKey {
    font: fontdb::ID,
    glyph: u16,
    size_bits: u32,
    weight: u16,
    x_bin: cosmic_text::SubpixelBin,
    y_bin: cosmic_text::SubpixelBin,
    flags: cosmic_text::CacheKeyFlags,
    /// true = 竖排旋转 90° 后的位图（与横排同字形分槽，禁止复用未旋转位图）。
    vertical: bool,
    /// true = LCD RGB 亚像素光栅（与同字形的灰度光栅分槽，禁止互用）。
    lcd: bool,
}

impl RasterKey {
    fn from_cache_key(cache_key: cosmic_text::CacheKey, vertical: bool, lcd: bool) -> Self {
        Self {
            font: cache_key.font_id,
            glyph: cache_key.glyph_id,
            size_bits: cache_key.font_size_bits,
            weight: cache_key.font_weight.0,
            x_bin: cache_key.x_bin,
            y_bin: cache_key.y_bin,
            flags: cache_key.flags,
            vertical,
            lcd,
        }
    }
}

struct CachedLayout {
    layout: Arc<TextLayout>,
}

/// 有界 LRU 表（CAP-50）：`map` 存值，`used` 记每键最近一次访问的逻辑时钟。
///
/// 排版缓存键去掉平移坐标后条目数已与滚动位置无关，但长局大量不同字串仍可能积累；
/// 超预算时按最久未用淘汰到 `budget * 7 / 8`（摊还 O(1) 量级，避免每次插入全表扫描）。
struct BoundedMap<K, V> {
    map: HashMap<K, V>,
    used: HashMap<K, u64>,
    clock: u64,
    budget: usize,
}

impl<K: Eq + std::hash::Hash + Clone, V> BoundedMap<K, V> {
    fn new(budget: usize) -> Self {
        Self {
            map: HashMap::new(),
            used: HashMap::new(),
            clock: 0,
            budget: budget.max(1),
        }
    }

    fn touch(&mut self, k: &K) {
        self.clock = self.clock.wrapping_add(1);
        self.used.insert(k.clone(), self.clock);
    }

    fn get(&mut self, k: &K) -> Option<&V> {
        if self.map.contains_key(k) {
            self.touch(k);
            self.map.get(k)
        } else {
            None
        }
    }

    fn insert(&mut self, k: K, v: V) {
        self.touch(&k);
        self.map.insert(k, v);
        if self.map.len() > self.budget {
            let target = (self.budget * 7 / 8).max(1);
            while self.map.len() > target {
                let Some(oldest) = self
                    .used
                    .iter()
                    .min_by_key(|(_, t)| **t)
                    .map(|(k, _)| k.clone())
                else {
                    break;
                };
                self.used.remove(&oldest);
                self.map.remove(&oldest);
            }
        }
    }

    fn len(&self) -> usize {
        self.map.len()
    }

    fn entries(&self) -> impl Iterator<Item = (&K, &V)> {
        self.map.iter()
    }
}

/// 缺字回落链（与 `render` 的 `BundledFontFamilies.fallbacksFor` / `GlyphFallback.chainFor`
/// 同源）：请求族 → `Sarasa Mono SC`（除自身外）→ `Unifont` → `.notdef`。
///
/// 其余七个随包族只允许被显式请求，禁止作为其他族的兜底进入 `other_i` 迭代：旧 Canvas
/// 的固定链只有两跳，多出来的族会在 Unifont 也缺的 47 个码点上画出旧路径不会画的字形。
pub(crate) const FALLBACK_FAMILIES: &[&str] = &["Sarasa Mono SC", "Unifont"];
const FALLBACK_FORBIDDEN: &[&str] = &[
    "Kotera WenKai Mono",
    "Maple Mono CN",
    "Kotera Xiaolai Mono",
    "Saitamaar",
    "MisakiGothic",
    "美咲ゴシック",
    // 字体内部登记名与业务 canonical 名不一致：fontdb 按 TTF name 表建 face，
    // cosmic 的 forbidden 比对也用内部名，两个名字都列上防漏（有守卫单测）。
    "Fusion Pixel",
    "Fusion Pixel 12px",
    "Ark Pixel 12px Mono zh-Hans",
    "Ark Pixel 12px",
];

struct BundledFallback;

impl cosmic_text::Fallback for BundledFallback {
    fn common_fallback(&self) -> &[&'static str] {
        FALLBACK_FAMILIES
    }

    fn forbidden_fallback(&self) -> &[&'static str] {
        FALLBACK_FORBIDDEN
    }

    fn script_fallback(
        &self,
        _script: unicode_script::Script,
        _locale: &str,
    ) -> &[&'static str] {
        &[]
    }
}

pub struct TextEngine {
    font_system: FontSystem,
    /// 自有 swash 缩放上下文：cosmic 内部 `SwashCache` 把合成斜体硬编码为 14°（tan≈0.2493），
    /// 旧 Skia 是 `textSkewX = -0.25`；这里用精确 0.25 水平剪切，其余参数逐项对齐 cosmic。
    scale_ctx: swash::scale::ScaleContext,
    /// FrameIR `font_id` → fontdb family 名。
    frame_fonts: HashMap<u32, String>,
    /// fontdb face → FrameIR `font_id`（排版结果回填）。
    face_to_frame: HashMap<fontdb::ID, u32>,
    default_font: Option<u32>,
    layouts: BoundedMap<u64, CachedLayout>,
    rasters: BoundedMap<RasterKey, Arc<RasterGlyph>>,
    /// 效果层外扩掩码：`(源光栅键, 外扩半径 px)` → 共享 Arc（描边/发光层复用同一膨胀掩码）。
    effect_rasters: BoundedMap<(RasterKey, u16), Arc<RasterGlyph>>,
    /// 真实退化的效果次数（半径超限截断、掩码零尺寸、效果图集耗尽被跳过）。
    pub effect_fallbacks: u32,
    /// 带效果字段（描边/发光/投影）的 run 次数。
    pub effect_runs: u32,
}

impl Default for TextEngine {
    fn default() -> Self {
        Self::new()
    }
}

/// 三张缓存的缺省条目预算（CAP-50；`CanvasConfig` 可调）。
pub(crate) const DEFAULT_LAYOUT_BUDGET: usize = 512;
pub(crate) const DEFAULT_RASTER_BUDGET: usize = 4096;
pub(crate) const DEFAULT_EFFECT_RASTER_BUDGET: usize = 2048;

impl TextEngine {
    /// 调整三张排版/光栅缓存的有界 LRU 预算（`0` 视为 1）。
    pub fn set_cache_budgets(&mut self, layouts: usize, rasters: usize, effect_rasters: usize) {
        self.layouts.budget = layouts.max(1);
        self.rasters.budget = rasters.max(1);
        self.effect_rasters.budget = effect_rasters.max(1);
    }

    pub fn new() -> Self {
        // 空 Database：不扫系统字体，五端只认随包字体。
        let db = fontdb::Database::new();
        let mut font_system =
            FontSystem::new_with_locale_and_db_and_fallback("ja-JP".to_owned(), db, BundledFallback);
        // 系统别名（SansSerif/Serif/Monospace）只指向随包默认族 Sarasa；库内其余族是
        // 展示族，禁止从别名通道插队（与 FALLBACK_FORBIDDEN 口径一致）。
        font_system.db_mut().set_sans_serif_family("Sarasa Mono SC");
        font_system.db_mut().set_serif_family("Sarasa Mono SC");
        font_system.db_mut().set_monospace_family("Sarasa Mono SC");
        Self {
            font_system,
            scale_ctx: swash::scale::ScaleContext::new(),
            frame_fonts: HashMap::new(),
            face_to_frame: HashMap::new(),
            default_font: None,
            layouts: BoundedMap::new(DEFAULT_LAYOUT_BUDGET),
            rasters: BoundedMap::new(DEFAULT_RASTER_BUDGET),
            effect_rasters: BoundedMap::new(DEFAULT_EFFECT_RASTER_BUDGET),
            effect_fallbacks: 0,
            effect_runs: 0,
        }
    }

    /// 注册随包字体。`family` 必须与 FrameIR `font_id` 的哈希输入一致。
    /// 返回注册后的 FrameIR `font_id`；同 id 重复注册覆盖字节。
    ///
    /// 字节被 fontdb 拒收（零 face）时不登记死 id：`frame_fonts` / `default_font`
    /// 都不落它，后续整形按「缺族」确定性回退到默认族，而不是让 cosmic-text 在空库
    /// 上 `expect("no default font found")` 直接 panic。
    pub fn register_font(&mut self, family: &str, bytes: Vec<u8>) -> u32 {
        let id = frame_ir::font_id(family);
        let new_faces: Vec<(fontdb::ID, String)> = {
            let db = self.font_system.db_mut();
            let before: Vec<fontdb::ID> = db.faces().map(|f| f.id).collect();
            db.load_font_data(bytes);
            db.faces()
                .filter(|f| !before.contains(&f.id))
                .filter_map(|f| f.families.first().map(|(name, _)| (f.id, name.clone())))
                .collect()
        };
        if new_faces.is_empty() {
            // 零可用 face：登记哈希 id 仅为查询口径，不进族名表，也不当默认族。
            return id;
        }
        for (face, name) in new_faces {
            self.face_to_frame.insert(face, id);
            self.frame_fonts.insert(id, name);
        }
        // fontdb 认不出 family 名时退回注册名。
        self.frame_fonts
            .entry(id)
            .or_insert_with(|| family.to_owned());
        if self.default_font.is_none() {
            self.default_font = Some(id);
        }
        id
    }

    pub fn has_font(&self, font_id: u32) -> bool {
        self.frame_fonts.contains_key(&font_id)
    }

    /// 库里是否已有任一可用 face（空库直接 fail-closed，不进 cosmic-text 整形）。
    fn has_live_face(&self) -> bool {
        self.font_system.db().faces().next().is_some()
    }

    fn family_for(&self, font_id: u32) -> Option<&str> {
        self.frame_fonts
            .get(&font_id)
            .or_else(|| self.default_font.and_then(|id| self.frame_fonts.get(&id)))
            .map(String::as_str)
    }

    /// 请求族字体度量：基线位置 + 下划线/删除线度量（全部按 `size_px` 缩放）。
    ///
    /// 基线口径同旧 Canvas `CanvasConsoleView.baselineOffsetOf`：
    /// `(lineHeight - (ascent + descent)) / 2 + ascent`（swash 的 ascent/descent 均为正）。
    /// 只取**请求族**的字体度量，不取行内回落族 run 的 `max_ascent/max_descent`。
    fn primary_line_metrics(
        &mut self,
        family: &str,
        size_px: f32,
        weight: u16,
        italic: bool,
        line_height: f32,
    ) -> Option<(f32, swash::Metrics)> {
        let face_id = {
            let db = self.font_system.db();
            let mut best: Option<(u32, fontdb::ID)> = None;
            for face in db.faces() {
                if !face.families.iter().any(|(name, _)| name == family) {
                    continue;
                }
                let weight_diff = (face.weight.0 as i32 - weight as i32).unsigned_abs();
                let style_diff = match (face.style, italic) {
                    (fontdb::Style::Normal, false) | (fontdb::Style::Italic, true) => 0,
                    _ => 1,
                };
                let score = style_diff * 10_000 + weight_diff;
                if best.is_none_or(|(s, _)| score < s) {
                    best = Some((score, face.id));
                }
            }
            best.map(|(_, id)| id)
        }?;
        let font = self.font_system.get_font(face_id, fontdb::Weight(weight))?;
        let metrics = font.as_swash().metrics(&[]).scale(size_px);
        if metrics.ascent <= 0.0 && metrics.descent <= 0.0 {
            return None;
        }
        let body = metrics.ascent + metrics.descent;
        // 字形总高 ≤ 行高：基线在行盒内垂直居中；> 行高时基线贴行顶兜底 —— 不允许负上伸
        // 把字形顶顶出行盒（侵入上一行），底部溢出交给行盒裁剪 / 后行覆盖兜住。
        let line_y = if body > line_height {
            metrics.ascent
        } else {
            (line_height - body) / 2.0 + metrics.ascent
        };
        Some((line_y, metrics))
    }

    /// 排版一条 run。缓存命中直接共享同一份 `Arc<TextLayout>`（字形光栅也要是 `Arc` 共享）。
    pub fn layout(&mut self, run: &RunSpec<'_>) -> Result<Arc<TextLayout>, String> {
        if !self.has_live_face() {
            return Err("文本引擎没有注册缺省字体（会话 fail-closed）".to_owned());
        }
        let key = match self.family_for(run.font_id) {
            Some(family) => layout_key(run, family),
            None => return Err("文本引擎没有注册缺省字体（会话 fail-closed）".to_owned()),
        };
        if let Some(hit) = self.layouts.get(&key) {
            return Ok(Arc::clone(&hit.layout));
        }
        // 命中路径只借 family 名做键，不分配；只有真要整形时才拷一份名字出来，
        // 因为后续 `shape_until_scroll` 要可变借用 `font_system`。
        let family = match self.family_for(run.font_id) {
            Some(family) => family.to_owned(),
            None => return Err("文本引擎没有注册缺省字体（会话 fail-closed）".to_owned()),
        };

        // CAP-50：排版在「相对盒左上角」的坐标空间里做（原点置 0），输出的字形/装饰线/
        // cluster 几何全部相对 `box_[0]/box_[1]`；调用方（`text_draw.rs`）发射时统一加回
        // 原点。这样缓存命中与落点无关，同字串同尺寸滚动复用同一份排版。
        let rel = RunSpec {
            box_: [0.0, 0.0, run.box_[2], run.box_[3]],
            ..run.clone()
        };
        let run = &rel;
        let line_height = run.line_height.unwrap_or(run.size_px * 1.25);
        // CAP-72 裁决：整行基线固定取**请求族**（`run.font_id`）的 swash 度量，不随同行
        // 混入回落族（Sarasa/Unifont）而漂移。蛇版 4.981
        // `ConsoleStyledString.cs:521-525` 用回落后字体的 `Font.Metrics.Ascent` 定位基线；
        // 但本项目旧 Canvas 路径（`baselineOffsetOf`）整行按请求族基线对齐，wgpu 必须与
        // 旧 Canvas 像素对拍一致，否则混排行逐段基线高低不齐。故裁定以旧 Canvas 口径为准，
        // 本行为裁决锚点；回归锁在 `baseline_uses_requested_family_metrics_not_fallback_run_metrics`。
        let face_metrics =
            self.primary_line_metrics(&family, run.size_px, run.weight, run.italic, line_height);
        let primary_line_y = face_metrics.map(|(y, _)| y);
        let ascent_px = face_metrics
            .map(|(_, m)| m.ascent)
            .unwrap_or(run.size_px * 0.88);
        let (underline_offset, strikeout_offset, stroke_size) = match face_metrics {
            Some((_, m)) => (
                m.underline_offset,
                m.strikeout_offset,
                m.stroke_size.max(1.0),
            ),
            None => (
                run.size_px * 0.12,
                -run.size_px * 0.32,
                (run.size_px / 18.0).max(1.0),
            ),
        };
        // cosmic-text 在空库 / 无 eligible face 时会 `expect("no default font found")` 直接
        // panic；注意 `Buffer::new` 构造时就对空文本做了一次整形，不在后面的
        // `set_text`/`shape_until_scroll` 里。本层把整段构造+整形折成确定性 Err：
        // 缺族回退到默认族，空库 fail-closed，不让 panic 逃出引擎边界。
        let shaped = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let metrics = Metrics::new(run.size_px, line_height);
        let mut buffer = Buffer::new(&mut self.font_system, metrics);
        let width = if run.fit_box {
            None
        } else if run.box_[2] > 0.0 {
            Some(run.box_[2])
        } else {
            None
        };
        let line_cap = run.max_lines;
        buffer.set_size(
            width,
            if run.ellipsis && width.is_some() {
                Some(line_cap.unwrap_or(1).max(1) as f32 * line_height)
            } else {
                None
            },
        );
        buffer.set_wrap(match run.wrap {
            1 => Wrap::Glyph,
            2 => Wrap::None,
            _ => Wrap::Word,
        });
        // 制表位按 px 指定；cosmic 的 tab_width 是「空格数」，按 0.5 em 一个空格折算。
        let tab_px = if run.tab_stop > 0.0 {
            run.tab_stop
        } else {
            run.size_px * 4.0
        };
        let tab_spaces = (tab_px / (run.size_px * 0.5).max(1.0))
            .round()
            .clamp(1.0, u16::MAX as f32) as u16;
        buffer.set_tab_width(tab_spaces);
        if run.ellipsis && width.is_some() {
            buffer.set_ellipsize(Ellipsize::End(EllipsizeHeightLimit::Lines(
                line_cap.unwrap_or(1).max(1) as usize,
            )));
        }
        // RTL 显式标志：段首补一个零宽 RLM 固定基方向，避免标点/数字开头被自动判成 LTR。
        let shape_text: Cow<'_, str> = if run.rtl && !run.text.starts_with('\u{200F}') {
            Cow::Owned(format!("\u{200F}{}", run.text))
        } else {
            Cow::Borrowed(run.text)
        };
        let byte_shift = (shape_text.len() - run.text.len()) as u32;

        let attrs = Attrs::new()
            .family(Family::Name(&family))
            .weight(Weight(run.weight))
            .style(if run.italic { Style::Italic } else { Style::Normal })
            .font_features(feature_bits_to_font_features(
                run.features_on,
                run.features_off,
            ));
        buffer.set_text(
            shape_text.as_ref(),
            &attrs,
            Shaping::Advanced,
            align(run.align, run.balance, run.pretty),
        );
        buffer.shape_until_scroll(&mut self.font_system, false);

        // BALANCE / PRETTY：初次整形后按自然行宽再收窄一次，避免末行过短或孤字。
        if width.is_some() && !run.fit_box && !run.vertical && !run.ellipsis
            && (run.balance || run.pretty)
        {
            let (count, total_w, last_w) = {
                let mut c = 0usize;
                let mut total = 0.0f32;
                let mut last = 0.0f32;
                for line in buffer.layout_runs() {
                    c += 1;
                    total += line.line_w;
                    last = line.line_w;
                }
                (c, total, last)
            };
            if count > 1 {
                let avail = width.unwrap_or(0.0).max(1.0);
                if run.balance {
                    let target = (total_w / count as f32).ceil().max(1.0).min(avail);
                    buffer.set_size(Some(target), None);
                    buffer.shape_until_scroll(&mut self.font_system, false);
                } else if last_w < avail * 0.35 {
                    let mut target = avail * 0.9;
                    for _ in 0..3 {
                        buffer.set_size(Some(target), None);
                        buffer.shape_until_scroll(&mut self.font_system, false);
                        let now = buffer.layout_runs().count();
                        if now > count {
                            break;
                        }
                        let new_last = buffer
                            .layout_runs()
                            .last()
                            .map(|l| l.line_w)
                            .unwrap_or(0.0);
                        if new_last > last_w * 1.25 {
                            break;
                        }
                        target *= 0.9;
                    }
                }
            }
        }
        (buffer, width, byte_shift)
        }));
        let (buffer, width, byte_shift) = match shaped {
            Ok(b) => b,
            Err(_) => return Err("文本整形失败：无可用字体（fail-closed）".to_owned()),
        };

        let mut glyphs = Vec::new();
        let mut lines = 0u32;
        let mut max_w = 0.0f32;
        let mut max_bottom = 0.0f32;
        let mut line_rules: Vec<LineRuleMetrics> = Vec::new();
        let mut vertical_rules: Vec<VerticalRuleMetrics> = Vec::new();
        let mut cluster_spans: Vec<ClusterSpan> = Vec::new();
        if run.vertical {
            self.layout_vertical(
                &buffer,
                run,
                line_height,
                &mut glyphs,
                &mut lines,
                &mut max_w,
                &mut max_bottom,
                &mut vertical_rules,
                &mut cluster_spans,
                byte_shift,
                stroke_size,
            );
        } else {
            // 格位模式：advances 个数必须等于码点数，否则整段退回自然排版（fail-closed，
            // 不半截落格）。码点序 = 整形输入文本的 `char_indices` 序；连字/cluster 覆盖
            // k 个码点时取首码点目标 x，前进宽取覆盖 k 格之和。
            let cell_advances: Option<&[f32]> = run
                .cell_advances_px
                .as_deref()
                .filter(|a| a.len() == run.text.chars().count());
            let char_byte_off: Vec<u32> = run
                .text
                .char_indices()
                .map(|(off, _)| off as u32)
                .collect();
            let mut runs = buffer.layout_runs().peekable();
            let mut li = 0usize;
            while let Some(line) = runs.next() {
                let is_last_line = runs.peek().is_none();
                if let Some(limit) = run.max_lines {
                    if li as u32 >= limit {
                        break;
                    }
                }
                lines += 1;
                let shift = if li == 0 {
                    run.first_indent
                } else {
                    run.hanging_indent
                };
                let glyph_start = glyphs.len();
                let span_start = cluster_spans.len();
                // 行基线 = 盒顶 + 行顶 + 请求族基线；请求族度量缺失才退回 cosmic `line_y`。
                let baseline = run.box_[1] + line.line_top + primary_line_y.unwrap_or(line.line_y - line.line_top);
                let mut line_left = f32::INFINITY;
                let mut line_right = f32::NEG_INFINITY;
                for g in line.glyphs {
                    let physical = g.physical((0.0, 0.0), 1.0);
                    // 格位落格：pen_x_rel = 首码点目标起点（相对盒左上角）；scale_x 只压不扩。
                    let (pen_x_rel, scale_x, target_advance) = match cell_advances {
                        Some(adv) => {
                            let src_start = g.start.saturating_sub(byte_shift as usize) as u32;
                            let src_end = g.end.saturating_sub(byte_shift as usize) as u32;
                            let ci = char_byte_off.partition_point(|&o| o < src_start);
                            let ck = char_byte_off.partition_point(|&o| o < src_end);
                            let lo = ci.min(adv.len());
                            let hi = ck.min(adv.len());
                            let target_advance = adv[lo..hi].iter().sum::<f32>();
                            let prefix: f32 = adv[..lo].iter().sum();
                            let natural = g.w;
                            let scale = if natural > 0.0 && target_advance < natural {
                                target_advance / natural
                            } else {
                                1.0
                            };
                            (prefix, scale, target_advance)
                        }
                        None => (physical.x as f32, 1.0, g.w),
                    };
                    let glyph_x = run.box_[0] + shift + pen_x_rel;
                    let target_right = glyph_x + target_advance;
                    line_left = line_left.min(glyph_x);
                    line_right = line_right.max(target_right);
                    let raster = self.raster_for(physical.cache_key, run.lcd_subpixel);
                    let frame_font = self
                        .face_to_frame
                        .get(&g.font_id)
                        .copied()
                        .unwrap_or(run.font_id);
                    let left = glyph_x + raster.left as f32;
                    let top = baseline + physical.y as f32 - raster.top as f32;
                    // bounds 高按实际落墨（相对盒顶）重算：基线随 `line_y` 下移后，末行的 descent 也必须
                    // 罩进来，否则 bounds 会裁掉最后一行的下半截。
                    max_bottom = max_bottom.max(top + raster.height as f32 - run.box_[1]);
                    let c_start = g.start as u32;
                    let c_end = g.end as u32;
                    let ink_right = left + (raster.width as f32) * scale_x;
                    if c_end > byte_shift {
                        cluster_spans.push(ClusterSpan {
                            start: c_start.saturating_sub(byte_shift),
                            end: c_end.saturating_sub(byte_shift),
                            x0: left,
                            x1: ink_right.max(target_right),
                            y0: top,
                            y1: top + raster.height as f32,
                            baseline,
                        });
                    }
                    glyphs.push(GlyphPlacement {
                        font_id: frame_font,
                        glyph_id: g.glyph_id,
                        size_px: g.font_size,
                        weight: u16::from(g.font_weight.0),
                        x: left,
                        y: top,
                        scale_x,
                        raster,
                        rotated: false,
                        x_bin: subpixel_bin_u8(physical.cache_key.x_bin),
                        y_bin: subpixel_bin_u8(physical.cache_key.y_bin),
                        italic: run.italic,
                        flags: physical.cache_key.flags.bits(),
                        raster_key: RasterKey::from_cache_key(
                            physical.cache_key,
                            false,
                            run.lcd_subpixel,
                        ),
                    });
                }
                if !line_left.is_finite() {
                    line_left = run.box_[0] + shift;
                    line_right = run.box_[0] + shift + line.line_w;
                }
                // 格位模式宽按目标落格右缘计（局部压缩不整盒拉伸）；自然模式沿用 cosmic 行宽。
                let layout_w = match cell_advances {
                    Some(_) if line_right.is_finite() => line_right - run.box_[0],
                    _ => line.line_w + shift,
                };
                max_w = max_w.max(layout_w.max(0.0));
                // JUSTIFY：cosmic 只在词间空白拉伸，CJK 无空格时不会动；这里按字形均摊剩余空间，
                // 末行不拉伸。簇跨度与装饰线边界同步平移，ruby/下划线不会错位。
                if run.align == 3 && !is_last_line {
                    if let Some(w) = width {
                        let avail = (w - shift).max(0.0);
                        let count = glyphs.len() - glyph_start;
                        if count > 1 && line.line_w > 0.0 && avail > line.line_w {
                            let extra = avail - line.line_w;
                            for k in 0..count {
                                let dx = extra * k as f32 / (count - 1) as f32;
                                glyphs[glyph_start + k].x += dx;
                            }
                            for span in &mut cluster_spans[span_start..] {
                                let k = if glyphs.len() > 1 {
                                    let approx = ((span.x0 - run.box_[0] - shift)
                                        / (line.line_w / count as f32).max(1.0))
                                        .round()
                                        .clamp(0.0, (count - 1) as f32);
                                    approx / (count - 1) as f32
                                } else {
                                    0.0
                                };
                                let dx = extra * k;
                                span.x0 += dx;
                                span.x1 += dx;
                            }
                            line_right += extra;
                            max_w = max_w.max(line.line_w + shift + extra);
                        }
                    }
                }
                line_rules.push(LineRuleMetrics {
                    left: line_left,
                    right: line_right,
                    baseline,
                    ascent: ascent_px,
                    underline_offset,
                    strikeout_offset,
                    stroke_size,
                });
                li += 1;
            }
        }

        let layout = Arc::new(TextLayout {
            glyphs,
            // 相对盒左上角：宽 = 排版实测宽（≥1），高 = 实际落墨高（≥行高）。
            bounds: [run.box_[0], run.box_[1], max_w.max(1.0), max_bottom.max(line_height)],
            lines,
            line_rules,
            vertical_rules,
            cluster_spans,
        });
        self.layouts.insert(
            key,
            CachedLayout {
                layout: Arc::clone(&layout),
            },
        );
        Ok(layout)
    }

    /// 竖排排版：字形沿纵列推进；CJK/全角直立，拉丁/半角光栅顺时针旋转 90° 后入竖格。
    ///
    /// TODO(verify) 列推进方向：原版反编译（`reference/emuera-cs` 1.824、`reference/emuera-skia-4.981`
    /// 4.981）均无縦書き/竖排写作模式实现；C# 里的 `VerticalAlign` 只是上/中/下垂直对齐，
    /// 不存在右→左列推进的锚点代码。本路径按**左→右**列推进是自研口径，卡点：待真实竖排语料或
    /// 上游竖排布局锚点落地后，再对拍列向与换列语义；当前无 C# 文件:行号可引，不按日文惯例猜测改向。
    #[allow(clippy::too_many_arguments)]
    fn layout_vertical(
        &mut self,
        buffer: &cosmic_text::Buffer,
        run: &RunSpec<'_>,
        line_height: f32,
        glyphs: &mut Vec<GlyphPlacement>,
        lines: &mut u32,
        max_w: &mut f32,
        max_bottom: &mut f32,
        vertical_rules: &mut Vec<VerticalRuleMetrics>,
        cluster_spans: &mut Vec<ClusterSpan>,
        byte_shift: u32,
        stroke_size: f32,
    ) {
        let box_left = run.box_[0];
        let box_top = run.box_[1];
        let box_bottom = box_top + run.box_[3];
        let col_w = if run.box_[2] > 0.0 {
            run.box_[2]
        } else {
            line_height * 1.5
        };
        let mut col_x = box_left;
        let mut row_y = box_top;
        let mut col_top = box_top;
        let mut columns: u32 = 1;

        for line in buffer.layout_runs() {
            for g in line.glyphs {
                let physical = g.physical((0.0, 0.0), 1.0);
                let upright = self.raster_for(physical.cache_key, false);
                let half_width = char_at(run.text, g.start as u32).map(|c| !is_fullwidth(c)).unwrap_or(true);
                let (raster, rotated, cell_w, cell_h) = if half_width {
                    let rotated = self.raster_rotated(physical.cache_key, &upright);
                    let cell_h = rotated.height as f32;
                    let cell_w = rotated.width as f32;
                    (rotated, true, cell_w, cell_h)
                } else {
                    let cell_h = line_height;
                    let cell_w = upright.height as f32;
                    (upright, false, cell_w, cell_h)
                };
                // 换列：超出盒高且已有列 ⇒ 列右移、行顶复位。
                if row_y + cell_h > box_bottom && (col_x > box_left || row_y > col_top) {
                    vertical_rules.push(VerticalRuleMetrics {
                        underline_x: col_x + col_w,
                        strikeout_x: col_x + col_w * 0.5,
                        top: col_top,
                        bottom: row_y,
                        stroke_size,
                    });
                    col_x += col_w;
                    row_y = box_top;
                    col_top = box_top;
                    columns += 1;
                }
                let x = if half_width {
                    col_x + (col_w - cell_w) * 0.5
                } else {
                    col_x
                };
                let y = row_y;
                row_y += cell_h;
                let c_end = g.end as u32;
                if c_end > byte_shift {
                    cluster_spans.push(ClusterSpan {
                        start: (g.start as u32).saturating_sub(byte_shift),
                        end: c_end.saturating_sub(byte_shift),
                        x0: x,
                        x1: x + raster.width as f32,
                        y0: y,
                        y1: y + raster.height as f32,
                        baseline: x + raster.width as f32,
                    });
                }
                *max_bottom = (*max_bottom).max(row_y - box_top);
                *max_w = (*max_w).max(col_x + cell_w - box_left);
                let frame_font = self
                    .face_to_frame
                    .get(&g.font_id)
                    .copied()
                    .unwrap_or(run.font_id);
                glyphs.push(GlyphPlacement {
                    font_id: frame_font,
                    glyph_id: g.glyph_id,
                    size_px: g.font_size,
                    weight: u16::from(g.font_weight.0),
                    x,
                    y,
                    scale_x: 1.0,
                    raster,
                    rotated,
                    x_bin: subpixel_bin_u8(physical.cache_key.x_bin),
                    y_bin: subpixel_bin_u8(physical.cache_key.y_bin),
                    italic: run.italic,
                    flags: physical.cache_key.flags.bits(),
                    raster_key: RasterKey::from_cache_key(physical.cache_key, rotated, false),
                });
            }
        }
        if row_y > col_top {
            vertical_rules.push(VerticalRuleMetrics {
                underline_x: col_x + col_w,
                strikeout_x: col_x + col_w * 0.5,
                top: col_top,
                bottom: row_y,
                stroke_size,
            });
        }
        *lines = columns;
    }

    /// 合成斜体的精确水平剪切系数（旧 Skia `textSkewX = -0.25` 的 y-up 等价）。
    const ITALIC_SKEW: f32 = 0.25;

    /// 与 cosmic `SwashCache::get_image` 同流程的 swash 光栅，只把合成斜体从 14° 换成精确 0.25。
    ///
    /// `lcd == false` 时用 `Format::Alpha`（旧 Canvas 灰度抗锯齿口径）；`lcd == true` 时用
    /// `Format::Subpixel` 生成 R/G/B 三通道覆盖率（COLR/emoji 仍由 swash 输出 RGBA，不受影响）。
    fn swash_image_exact(
        &mut self,
        cache_key: cosmic_text::CacheKey,
        lcd: bool,
    ) -> Option<cosmic_text::SwashImage> {
        use cosmic_text::CacheKeyFlags as F;
        use swash::scale::{Render, Source, StrikeWith};
        use swash::zeno::{Format, Transform, Vector};
        let font = self.font_system.get_font(cache_key.font_id, cache_key.font_weight)?;
        let variable_width = font
            .as_swash()
            .variations()
            .find_by_tag(swash::Tag::from_be_bytes(*b"wght"));
        let mut scaler = self
            .scale_ctx
            .builder(font.as_swash())
            .size(f32::from_bits(cache_key.font_size_bits))
            .hint(!cache_key.flags.contains(F::DISABLE_HINTING));
        if let Some(variation) = variable_width {
            scaler = scaler.normalized_coords(font.as_swash().variations().normalized_coords([(
                swash::Tag::from_be_bytes(*b"wght"),
                f32::from(cache_key.font_weight.0).clamp(variation.min_value(), variation.max_value()),
            )]));
        }
        let mut scaler = scaler.build();
        let offset = if cache_key.flags.contains(F::PIXEL_FONT) {
            Vector::new(
                cache_key.x_bin.as_float().round(),
                cache_key.y_bin.as_float().round(),
            )
        } else {
            Vector::new(cache_key.x_bin.as_float(), cache_key.y_bin.as_float())
        };
        Render::new(&[
            Source::ColorOutline(0),
            Source::ColorBitmap(StrikeWith::BestFit),
            Source::Outline,
        ])
        .format(if lcd {
            Format::Subpixel
        } else {
            Format::Alpha
        })
        .offset(offset)
        .transform(if cache_key.flags.contains(F::FAKE_ITALIC) {
            Some(Transform::new(1.0, 0.0, Self::ITALIC_SKEW, 1.0, 0.0, 0.0))
        } else {
            None
        })
        .render(&mut scaler, cache_key.glyph_id)
    }

    fn raster_for(
        &mut self,
        cache_key: cosmic_text::CacheKey,
        lcd: bool,
    ) -> Arc<RasterGlyph> {
        let key = RasterKey::from_cache_key(cache_key, false, lcd);
        if let Some(r) = self.rasters.get(&key) {
            return Arc::clone(r);
        }
        let image = self
            .swash_image_exact(cache_key, lcd)
            .as_ref()
            .map(|img| {
                // 彩色字形（COLR/emoji）：保留原始 RGBA（直通 alpha），由 shader mode COLOR_GLYPH
                // 直接渲染；LCD 请求下单色轮廓得到三通道亚像素覆盖率，直接保留 RGB；
                // 未请求 LCD 时若字体仍给 SubpixelMask，才压成灰度覆盖度。
                let (color, subpixel, data) = match img.content {
                    cosmic_text::SwashContent::Mask => (false, false, img.data.clone()),
                    cosmic_text::SwashContent::Color => (true, false, img.data.clone()),
                    cosmic_text::SwashContent::SubpixelMask => {
                        // swash/zeno 的 SubpixelMask 是 4 B/px（R,G,B,A；A 未用），这里统一压成
                        // 3 B/px 的 R/G/B 亚像素覆盖率；灰度请求取三通道均值。
                        if lcd {
                            (
                                false,
                                true,
                                img.data
                                    .chunks_exact(4)
                                    .flat_map(|px| [px[0], px[1], px[2]])
                                    .collect::<Vec<u8>>(),
                            )
                        } else {
                            (
                                false,
                                false,
                                img.data
                                    .chunks_exact(4)
                                    .map(|px| {
                                        ((u16::from(px[0])
                                            + u16::from(px[1])
                                            + u16::from(px[2]))
                                            / 3) as u8
                                    })
                                    .collect::<Vec<u8>>(),
                            )
                        }
                    }
                };
                RasterGlyph {
                    width: img.placement.width,
                    height: img.placement.height,
                    left: img.placement.left,
                    top: img.placement.top,
                    color,
                    subpixel,
                    data,
                }
            })
            .unwrap_or(RasterGlyph {
                width: 0,
                height: 0,
                left: 0,
                top: 0,
                color: false,
                subpixel: false,
                data: Vec::new(),
            });
        let image = Arc::new(image);
        self.rasters.insert(key, Arc::clone(&image));
        image
    }

    /// LCD 亚像素字形的灰度覆盖度版本（效果层/加色/预乘组退回用），按源键缓存共享。
    pub(crate) fn coverage_for(&mut self, g: &GlyphPlacement) -> Arc<RasterGlyph> {
        if !g.raster.subpixel {
            return Arc::clone(&g.raster);
        }
        let key = RasterKey {
            lcd: false,
            ..g.raster_key
        };
        if let Some(hit) = self.rasters.get(&key) {
            return Arc::clone(hit);
        }
        let coverage = Arc::new(g.raster.to_coverage());
        self.rasters.insert(key, Arc::clone(&coverage));
        coverage
    }

    /// 竖排拉丁/半角：把横排光栅顺时针旋转 90° 入缓存；key 带 `vertical=true`，
    /// 与横排同字形分槽，禁止复用未旋转位图。
    fn raster_rotated(
        &mut self,
        cache_key: cosmic_text::CacheKey,
        upright: &RasterGlyph,
    ) -> Arc<RasterGlyph> {
        let key = RasterKey::from_cache_key(cache_key, true, false);
        if let Some(r) = self.rasters.get(&key) {
            return Arc::clone(r);
        }
        let rotated = Arc::new(rotate_clockwise(upright));
        self.rasters.insert(key, Arc::clone(&rotated));
        rotated
    }

    /// 取本字形按 `radius` 设备像素外扩（盒式可分离膨胀）后的 R8 掩码。
    ///
    /// 缓存键 = 源光栅缓存键 + 半径，命中直接共享同一 `Arc<RasterGlyph>`（零分配）；
    /// 半径超过 [`MAX_EFFECT_RADIUS`] 在调用侧/此处饱和，`radius == 0` 原样返回源光栅。
    /// 返回的画布四边各扩 `r` 像素，`left -= r`、`top += r`。
    pub(crate) fn dilated_raster(&mut self, g: &GlyphPlacement, radius: u32) -> Arc<RasterGlyph> {
        if radius == 0 {
            return self.coverage_for(g);
        }
        let r = radius.min(MAX_EFFECT_RADIUS) as u16;
        // 外扩掩码始终基于灰度覆盖度（LCD/彩色光栅也必须先降成 R8），缓存键归一到非 LCD，
        // 让 LCD 与灰度 run 的同一字形共享效果掩码。
        let mut effect_key = g.raster_key;
        effect_key.lcd = false;
        let key = (effect_key, r);
        if let Some(hit) = self.effect_rasters.get(&key) {
            return Arc::clone(hit);
        }
        let source = self.coverage_for(g);
        let dilated = Arc::new(effects::dilate_glyph(&source, u32::from(r)));
        self.effect_rasters.insert(key, Arc::clone(&dilated));
        dilated
    }

    pub fn cache_len(&self) -> (usize, usize) {
        (self.layouts.len(), self.rasters.len())
    }

    /// 效果层外扩掩码缓存条目数（诊断/测试用）。
    pub fn effect_cache_len(&self) -> usize {
        self.effect_rasters.len()
    }

    /// 取一张已由 `layout` 填热的 R8 光栅（同 font/glyph/size/weight 最近一次缓存）。
    pub fn raster_glyph(
        &self,
        font_id: u32,
        glyph_id: u16,
        size_px: f32,
        weight: u16,
    ) -> Option<&RasterGlyph> {
        let size_bits = size_px.to_bits();
        self.rasters.entries().find_map(|(k, v)| {
            let frame = self.face_to_frame.get(&k.font).copied()?;
            (frame == font_id
                && k.glyph == glyph_id
                && k.size_bits == size_bits
                && k.weight == weight)
                .then_some(v.as_ref())
        })
    }
}

fn subpixel_bin_u8(bin: cosmic_text::SubpixelBin) -> u8 {
    match bin {
        cosmic_text::SubpixelBin::Zero => 0,
        cosmic_text::SubpixelBin::One => 1,
        cosmic_text::SubpixelBin::Two => 2,
        cosmic_text::SubpixelBin::Three => 3,
    }
}

fn align(a: u8, balance: bool, pretty: bool) -> Option<CosmicAlign> {
    if a == 3 {
        return Some(CosmicAlign::Justified);
    }
    match a {
        1 => Some(CosmicAlign::Center),
        2 => Some(CosmicAlign::End),
        _ => {
            // BALANCE/PRETTY 未在 cosmic 内建，用居中作为平衡块的稳定起点（行内仍保留原方向）。
            let _ = (balance, pretty);
            None
        }
    }
}

/// FrameIR `feature_bits` → cosmic OpenType feature 列表；off 优先于 on。
///
/// 位序与 CONTRACT §17.3 一致：0 liga / 1 kern / 2 calt / 3 tnum / 4 frac / 5 palt / 6 locl /
/// 7 JSTF / 9 dlig。
fn feature_bits_to_font_features(on: u32, off: u32) -> FontFeatures {
    const BITS: [(u32, &[u8; 4]); 9] = [
        (0, b"liga"),
        (1, b"kern"),
        (2, b"calt"),
        (3, b"tnum"),
        (4, b"frac"),
        (5, b"palt"),
        (6, b"locl"),
        (7, b"JSTF"),
        (9, b"dlig"),
    ];
    let mut features = Vec::new();
    for (bit, tag) in BITS {
        let mask = 1u32 << bit;
        if off & mask != 0 {
            features.push(Feature {
                tag: FeatureTag::new(tag),
                value: 0,
            });
        } else if on & mask != 0 {
            features.push(Feature {
                tag: FeatureTag::new(tag),
                value: 1,
            });
        }
    }
    FontFeatures { features }
}

/// 按 cluster 字节偏移取首字符（cluster 是 run 文本内的字节偏移）。
fn char_at(text: &str, cluster: u32) -> Option<char> {
    text.get(cluster as usize..).and_then(|s| s.chars().next())
}

/// CJK/全角字符：竖排直立；其余（拉丁/数字/半角标点）旋转 90°。
fn is_fullwidth(ch: char) -> bool {
    matches!(
        ch as u32,
        0x2E80..=0x2EFF
            | 0x3000..=0x303F
            | 0x3040..=0x30FF
            | 0x3400..=0x4DBF
            | 0x4E00..=0x9FFF
            | 0xAC00..=0xD7AF
            | 0xFF00..=0xFFEF
            | 0x1F300..=0x1FAFF
    )
}

/// 字形光栅顺时针旋转 90°：原 `(px, py)` → 新 `(H-1-py, px)`，宽高互换。
/// 单色覆盖 1 B/px、LCD 亚像素 3 B/px、彩色字形 RGBA 4 B/px 均按整像素搬运。
fn rotate_clockwise(src: &RasterGlyph) -> RasterGlyph {
    let w = src.width as usize;
    let h = src.height as usize;
    let bpp = if src.color {
        4
    } else if src.subpixel {
        3
    } else {
        1
    };
    if w == 0 || h == 0 || src.data.len() < w * h * bpp {
        return src.clone();
    }
    let mut data = vec![0u8; w * h * bpp];
    for py in 0..h {
        for px in 0..w {
            let nx = h - 1 - py;
            let ny = px;
            let so = (py * w + px) * bpp;
            let doff = (ny * h + nx) * bpp;
            data[doff..doff + bpp].copy_from_slice(&src.data[so..so + bpp]);
        }
    }
    RasterGlyph {
        width: h as u32,
        height: w as u32,
        left: src.top,
        top: src.left,
        color: src.color,
        subpixel: src.subpixel,
        data,
    }
}

/// 排版缓存键（CAP-50）：只哈希**盒尺寸** `box_[2]/box_[3]` 与样式字段，不再哈希
/// 平移坐标 `box_[0]/box_[1]` —— 排版输出已相对盒左上角，同字串同尺寸不同落点共享同一
/// 份 `Arc<TextLayout>`，滚动不再无界制造缓存条目。
fn layout_key(run: &RunSpec<'_>, family: &str) -> u64 {
    use std::hash::{Hash, Hasher};
    let mut h = std::collections::hash_map::DefaultHasher::new();
    run.text.hash(&mut h);
    family.hash(&mut h);
    run.box_[2].to_bits().hash(&mut h);
    run.box_[3].to_bits().hash(&mut h);
    run.font_id.hash(&mut h);
    run.size_px.to_bits().hash(&mut h);
    run.weight.hash(&mut h);
    run.letter_spacing.to_bits().hash(&mut h);
    run.line_height.map(f32::to_bits).hash(&mut h);
    run.wrap.hash(&mut h);
    run.align.hash(&mut h);
    run.max_lines.hash(&mut h);
    run.ellipsis.hash(&mut h);
    run.balance.hash(&mut h);
    run.pretty.hash(&mut h);
    run.rtl.hash(&mut h);
    run.first_indent.to_bits().hash(&mut h);
    run.hanging_indent.to_bits().hash(&mut h);
    run.tab_stop.to_bits().hash(&mut h);
    run.features_on.hash(&mut h);
    run.features_off.hash(&mut h);
    run.vertical.hash(&mut h);
    run.italic.hash(&mut h);
    run.fit_box.hash(&mut h);
    run.lcd_subpixel.hash(&mut h);
    // 格位 advances 是相对几何（不含盒原点），必须进键：不同 advances 不能互串缓存；
    // 盒平移 `box_[0]/box_[1]` 仍不进键（既有 CAP-50 性质保持）。
    match &run.cell_advances_px {
        Some(adv) => {
            true.hash(&mut h);
            adv.len().hash(&mut h);
            for v in adv.as_ref() {
                v.to_bits().hash(&mut h);
            }
        }
        None => false.hash(&mut h),
    }
    h.finish()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn font_bytes() -> Vec<u8> {
        std::fs::read(
            std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
                .join("../../render/src/main/resources/fonts/sarasa-mono-sc-subset.ttf"),
        )
        .expect("gothic 子集必须入库（CONVERGE S1）")
    }

    /// 独立 oracle：**不经** `TextEngine`，直接用 cosmic-text 取每行 `line_y`（基线相对 buffer 顶）。
    ///
    /// 这是本组用例的判据来源：`line_y` 由 buffer.rs:257-281 定义，落点公式漏加它就会整体上移。
    fn oracle_line_ys(size_px: f32, text: &str, wrap: bool, width: Option<f32>) -> Vec<f32> {
        let mut fs = FontSystem::new_with_locale_and_db(
            "ja-JP".to_owned(),
            fontdb::Database::new(),
        );
        fs.db_mut().load_font_data(font_bytes());
        // 独立 oracle 用字体的实际内部族名（公开仓 umeplus 子集不是上游改名的
        // "MS Gothic" 族，硬编码族名会让 oracle 自身找不到 default font）。
        let face_family = fs
            .db()
            .faces()
            .next()
            .and_then(|f| f.families.first().map(|(name, _)| name.clone()))
            .expect("oracle 字体必须含一个 face");
        fs.db_mut().set_sans_serif_family(&face_family);
        let mut buf = Buffer::new(&mut fs, Metrics::new(size_px, size_px * 1.25));
        buf.set_size(width, None);
        buf.set_wrap(if wrap { Wrap::Word } else { Wrap::None });
        let attrs = Attrs::new().family(Family::SansSerif);
        buf.set_text(text, &attrs, Shaping::Advanced, None);
        buf.shape_until_scroll(&mut fs, false);
        buf.layout_runs().map(|l| l.line_y).collect()
    }

    fn spec<'a>(text: &'a str, box_: [f32; 4], font_id: u32, size_px: f32, wrap: bool) -> RunSpec<'a> {
        RunSpec {
            text,
            box_,
            font_id,
            size_px,
            weight: 400,
            italic: false,
            letter_spacing: 0.0,
            line_height: None,
            wrap: if wrap { 0 } else { 2 },
            align: 0,
            max_lines: None,
            ellipsis: false,
            balance: false,
            pretty: false,
            rtl: false,
            first_indent: 0.0,
            hanging_indent: 0.0,
            tab_stop: 0.0,
            features_on: 0,
            features_off: 0,
            vertical: false,
            fit_box: false,
            lcd_subpixel: false,
            cell_advances_px: None,
        }
    }

    /// 首行落点 = 盒顶 + `line_y` - 光栅上沿；两种字号都要成立。
    ///
    /// 判据来自 oracle 的 `line_y`，不是引擎自己的中间量 —— 漏加 `line_y` 的老公式
    /// （`box_[1] + physical.y - raster.top`）会在这里少掉 `line_y` 个 px。
    #[test]
    fn first_line_top_follows_line_y_at_two_sizes() {
        for size in [24.0f32, 20.0] {
            let mut engine = TextEngine::new();
            let id = engine.register_font("MS Gothic", font_bytes());
            let box_ = [0.0, 0.0, 400.0, size * 1.25];
            let layout = engine
                .layout(&spec("あ", box_, id, size, false))
                .expect("layout");
            let ys = oracle_line_ys(size, "あ", false, None);
            assert_eq!(ys.len(), 1, "size={size}: 单字必须只有一行");
            let g = &layout.glyphs[0];
            let want = box_[1] + ys[0] - g.raster.top as f32;
            assert!(
                (g.y - want).abs() < 1e-3,
                "size={size}: 首行 top={} 应为 box_y+line_y-raster.top={}（line_y={}）",
                g.y,
                want,
                ys[0],
            );
            // 老公式少了整整一个 line_y，用它算出来的值必须与实测明显不同，缺陷不可能「碰巧」通过。
            assert!(
                ys[0] > size * 0.6,
                "size={size}: line_y={} 应含一行 ascent",
                ys[0],
            );
            // bounds 覆盖本行落墨（不裁切），且单行不越出行高盒。
            let ink_bottom = g.y + g.raster.height as f32;
            assert!(
                layout.bounds[3] + 1e-3 >= ink_bottom,
                "size={size}: bounds 高 {} 裁掉了落墨底 {}",
                layout.bounds[3],
                ink_bottom,
            );
            assert!(
                layout.bounds[3] <= box_[3] + 1e-3,
                "size={size}: bounds 高 {} 越出行盒 {}",
                layout.bounds[3],
                box_[3],
            );
        }
    }

    /// 多行 run（编码侧已断行）：每行首字各自吃自己的 `line_y`，行距 = 行高。
    ///
    /// 三行用**同一字形**，才可以把「行距」直接断言成 `line_y` 差 —— 不同字形各有自己的
    /// 光栅上沿（`raster.top`），混在一起就只能比单字落点，比不出行距。
    #[test]
    fn multiline_run_stacks_each_line_on_its_own_baseline() {
        let size = 24.0f32;
        let box_ = [0.0, 10.0, 400.0, size * 1.25 * 3.0];
        let mut engine = TextEngine::new();
        let id = engine.register_font("MS Gothic", font_bytes());
        let layout = engine
            .layout(&spec("あ\nあ\nあ", box_, id, size, false))
            .expect("layout");
        let ys = oracle_line_ys(size, "あ\nあ\nあ", false, None);
        assert_eq!(layout.lines as usize, ys.len(), "行数必须与 oracle 一致");
        assert_eq!(layout.glyphs.len(), ys.len(), "每行一个字");
        for (i, (g, line_y)) in layout.glyphs.iter().zip(ys.iter()).enumerate() {
            // CAP-50：排版坐标相对盒左上角（不再含 box_[1]）。
            let want = line_y - g.raster.top as f32;
            assert!(
                (g.y - want).abs() < 1e-3,
                "第 {i} 行 top={} 应为 box_y+line_y-raster.top={}（line_y={line_y}）",
                g.y,
                want,
            );
        }
        let step = layout.glyphs[1].y - layout.glyphs[0].y;
        assert!(
            (step - (ys[1] - ys[0])).abs() < 1e-3 && (step - size * 1.25).abs() < 1e-3,
            "行距应等于行高（实测 {step}，line_y 差 {}）",
            ys[1] - ys[0],
        );
    }

    /// 渲染侧断行（一个 run 折成多行）：末行落点更低，bounds 必须罩住全部落墨。
    #[test]
    fn wrapped_run_bounds_cover_every_line() {
        let size = 24.0f32;
        let box_ = [0.0, 0.0, size * 2.0, size * 1.25];
        let text = "ああああああ";
        let mut engine = TextEngine::new();
        let id = engine.register_font("MS Gothic", font_bytes());
        let layout = engine
            .layout(&spec(text, box_, id, size, true))
            .expect("layout");
        let ys = oracle_line_ys(size, text, true, Some(box_[2]));
        assert!(ys.len() >= 2, "盒宽 2 字必须折出多行，实际 {}", ys.len());
        assert_eq!(layout.lines as usize, ys.len());
        assert!(
            ys.windows(2).all(|w| w[1] > w[0]),
            "各行基线必须递增：{ys:?}",
        );
        // 每行都有字落在自己的基线上（首字不必是同字形，按「最靠上的一笔」判行内存在）。
        let mut per_line_first = vec![f32::INFINITY; ys.len()];
        for g in &layout.glyphs {
            let line = ys
                .iter()
                .position(|y| (g.y - (box_[1] + y - g.raster.top as f32)).abs() < 1e-3)
                .unwrap_or_else(|| panic!("字形 top={} 不落在任何一行的基线上：{ys:?}", g.y));
            per_line_first[line] = per_line_first[line].min(g.y);
        }
        assert!(
            per_line_first.iter().all(|y| y.is_finite()),
            "每行都必须有字形落到基线上：{per_line_first:?}",
        );
        // 不裁切：bounds 底罩住所有落墨。
        let ink_bottom = layout
            .glyphs
            .iter()
            .map(|g| g.y + g.raster.height as f32)
            .fold(0.0f32, f32::max);
        assert!(
            layout.bounds[3] - box_[1] + 1e-3 >= ink_bottom,
            "bounds 高 {} 裁掉了落墨底 {ink_bottom}",
            layout.bounds[3],
        );
        // 多行必然高过单行盒，但不许高到把行高重复计一遍（末行基线 + 行高是上界）。
        assert!(
            layout.bounds[3] > box_[3] && layout.bounds[3] <= ys[ys.len() - 1] + size * 1.25,
            "bounds 高 {} 与 {} 行布局不符",
            layout.bounds[3],
            ys.len(),
        );
    }

    #[test]
    fn shapes_cjk_and_rasters_r8_coverage() {
        let mut engine = TextEngine::new();
        let id = engine.register_font("MS Gothic", font_bytes());
        let layout = engine
            .layout(&RunSpec {
                text: "Hello 世界",
                box_: [0.0, 0.0, 400.0, 40.0],
                font_id: id,
                size_px: 24.0,
                weight: 400,
                italic: false,
                letter_spacing: 0.0,
                line_height: None,
                wrap: 0,
                align: 0,
                max_lines: None,
            ellipsis: false,
            balance: false,
            pretty: false,
            rtl: false,
            first_indent: 0.0,
            hanging_indent: 0.0,
            tab_stop: 0.0,
            features_on: 0,
            features_off: 0,
                vertical: false,
                fit_box: false,
            lcd_subpixel: false,
            cell_advances_px: None,
            })
            .expect("layout");
        assert_eq!(layout.glyphs.len(), 8);
        assert!(layout.bounds[2] > 0.0);
        let g = layout.glyphs[0].clone();
        let r = engine
            .raster_glyph(g.font_id, g.glyph_id, g.size_px, g.weight)
            .expect("raster");
        assert!(r.width > 0 && r.height > 0 && !r.data.is_empty());
    }

    #[test]
    fn prebroken_run_does_not_wrap() {
        let mut engine = TextEngine::new();
        let id = engine.register_font("MS Gothic", font_bytes());
        let layout = engine
            .layout(&RunSpec {
                text: "很长的控制台行必须保持单行",
                box_: [0.0, 0.0, 80.0, 24.0],
                font_id: id,
                size_px: 24.0,
                weight: 400,
                italic: false,
                letter_spacing: 0.0,
                line_height: None,
                wrap: 2,
                align: 0,
                max_lines: None,
            ellipsis: false,
            balance: false,
            pretty: false,
            rtl: false,
            first_indent: 0.0,
            hanging_indent: 0.0,
            tab_stop: 0.0,
            features_on: 0,
            features_off: 0,
                vertical: false,
                fit_box: false,
            lcd_subpixel: false,
            cell_advances_px: None,
            })
            .expect("layout");
        assert_eq!(layout.lines, 1, "预断行 run 不得二次折行");
        assert!(layout.glyphs.len() > 1);
    }

    #[test]
    fn vertical_cjk_runs_down_one_column_upright() {
        let mut engine = TextEngine::new();
        let id = engine.register_font("MS Gothic", font_bytes());
        let layout = engine
            .layout(&RunSpec {
                text: "世界",
                box_: [8.0, 8.0, 40.0, 120.0],
                font_id: id,
                size_px: 24.0,
                weight: 400,
                italic: false,
                letter_spacing: 0.0,
                line_height: None,
                wrap: 0,
                align: 0,
                max_lines: None,
            ellipsis: false,
            balance: false,
            pretty: false,
            rtl: false,
            first_indent: 0.0,
            hanging_indent: 0.0,
            tab_stop: 0.0,
            features_on: 0,
            features_off: 0,
                vertical: true,
                fit_box: false,
            lcd_subpixel: false,
            cell_advances_px: None,
            })
            .expect("竖排布局");
        assert_eq!(layout.glyphs.len(), 2, "两字两槽");
        let a = &layout.glyphs[0];
        let b = &layout.glyphs[1];
        assert!(b.y > a.y, "纵排推进：后一字 y 更大");
        assert_eq!(a.x, b.x, "同列 x 稳定");
        assert!(!a.rotated && !b.rotated, "CJK/全角直立不旋转");
        assert!(layout.bounds[3] > layout.bounds[2], "竖排盒高 > 宽");
    }

    #[test]
    fn vertical_latin_glyphs_are_rotated_with_swapped_dims() {
        let mut engine = TextEngine::new();
        let id = engine.register_font("MS Gothic", font_bytes());
        let vertical = engine
            .layout(&RunSpec {
                text: "AB",
                box_: [8.0, 8.0, 40.0, 120.0],
                font_id: id,
                size_px: 24.0,
                weight: 400,
                italic: false,
                letter_spacing: 0.0,
                line_height: None,
                wrap: 0,
                align: 0,
                max_lines: None,
            ellipsis: false,
            balance: false,
            pretty: false,
            rtl: false,
            first_indent: 0.0,
            hanging_indent: 0.0,
            tab_stop: 0.0,
            features_on: 0,
            features_off: 0,
                vertical: true,
                fit_box: false,
            lcd_subpixel: false,
            cell_advances_px: None,
            })
            .expect("竖排布局");
        assert_eq!(vertical.glyphs.len(), 2);
        for g in &vertical.glyphs {
            assert!(g.rotated, "拉丁/半角必须顺时针旋转 90°");
            assert!(g.raster.data.iter().any(|&a| a > 8), "旋转后仍有墨迹");
        }
        assert!(vertical.glyphs[1].y > vertical.glyphs[0].y, "拉丁竖排同样纵列推进");
    }

    #[test]
    fn horizontal_raster_key_is_distinct_from_vertical() {
        let mut engine = TextEngine::new();
        let id = engine.register_font("MS Gothic", font_bytes());
        let h = engine
            .layout(&RunSpec {
                text: "A",
                box_: [0.0, 0.0, 40.0, 28.0],
                font_id: id,
                size_px: 24.0,
                weight: 400,
                italic: false,
                letter_spacing: 0.0,
                line_height: None,
                wrap: 2,
                align: 0,
                max_lines: None,
            ellipsis: false,
            balance: false,
            pretty: false,
            rtl: false,
            first_indent: 0.0,
            hanging_indent: 0.0,
            tab_stop: 0.0,
            features_on: 0,
            features_off: 0,
                vertical: false,
                fit_box: false,
            lcd_subpixel: false,
            cell_advances_px: None,
            })
            .expect("横排");
        let v = engine
            .layout(&RunSpec {
                text: "A",
                box_: [8.0, 8.0, 40.0, 120.0],
                font_id: id,
                size_px: 24.0,
                weight: 400,
                italic: false,
                letter_spacing: 0.0,
                line_height: None,
                wrap: 0,
                align: 0,
                max_lines: None,
            ellipsis: false,
            balance: false,
            pretty: false,
            rtl: false,
            first_indent: 0.0,
            hanging_indent: 0.0,
            tab_stop: 0.0,
            features_on: 0,
            features_off: 0,
                vertical: true,
                fit_box: false,
            lcd_subpixel: false,
            cell_advances_px: None,
            })
            .expect("竖排");
        assert!(!h.glyphs[0].rotated);
        assert!(v.glyphs[0].rotated);
        // 横排光栅不得被竖排旋转位图覆盖：二者缓存键分槽。
        let (n_layout, n_raster) = engine.cache_len();
        assert!(n_raster >= 2, "横排 + 竖排各一张光栅，实际 {n_raster}");
        let _ = n_layout;
    }

    /// 纯旋转几何：2×3 位图顺时针 90° 后宽高互换，像素按 `(px,py)→(H-1-py,px)` 落位。
    #[test]
    fn rotate_clockwise_swaps_dims_and_maps_pixels() {
        let src = RasterGlyph {
            width: 2,
            height: 3,
            left: 4,
            top: 5,
            color: false,
            subpixel: false,
            data: vec![1, 2, 3, 4, 5, 6],
        };
        let dst = rotate_clockwise(&src);
        assert_eq!((dst.width, dst.height), (3, 2), "宽高互换");
        // 输出行 0：src 列 0 自下而上 [5,3,1]；行 1：src 列 1 自下而上 [6,4,2]。
        assert_eq!(dst.data, vec![5, 3, 1, 6, 4, 2]);
        assert_eq!((dst.left, dst.top), (src.top, src.left), "旋转后 left/top 互换");
    }

    /// 彩色字形（RGBA 4 B/px）旋转必须按整像素搬运，不能只搬 alpha 或按 1 B/px 错位。
    #[test]
    fn rotate_clockwise_moves_color_glyph_as_rgba() {
        let src = RasterGlyph {
            width: 1,
            height: 2,
            left: 0,
            top: 0,
            color: true,
            subpixel: false,
            data: vec![1, 2, 3, 4, 5, 6, 7, 8],
        };
        let dst = rotate_clockwise(&src);
        assert_eq!((dst.width, dst.height), (2, 1));
        assert!(dst.color);
        // 原下像素 (py=1) → 新 x=0；原上像素 (py=0) → 新 x=1。
        assert_eq!(dst.data, vec![5, 6, 7, 8, 1, 2, 3, 4]);
    }

    /// 排版缓存命中必须零拷贝：两次 `layout` 返回同一个 `Arc<TextLayout>`，
    /// 字形内的 `Arc<RasterGlyph>` 也指向同一张位图（修复前每次命中都深拷贝每个字形的 `Vec<u8>`）。
    #[test]
    fn layout_cache_hit_shares_layout_and_glyph_rasters() {
        let mut engine = TextEngine::new();
        let id = engine.register_font("MS Gothic", font_bytes());
        let box_ = [0.0, 0.0, 240.0, 40.0];
        let a = engine
            .layout(&spec("AV", box_, id, 24.0, false))
            .expect("第一次排版");
        let b = engine
            .layout(&spec("AV", box_, id, 24.0, false))
            .expect("第二次排版");
        assert!(
            Arc::ptr_eq(&a, &b),
            "缓存命中必须共享同一份 Arc<TextLayout>，不得返回 clones"
        );
        assert!(!a.glyphs.is_empty(), "样本必须有字形");
        for (ga, gb) in a.glyphs.iter().zip(b.glyphs.iter()) {
            assert!(
                Arc::ptr_eq(&ga.raster, &gb.raster),
                "同一次命中的字形光栅必须是同一 Arc<RasterGlyph>"
            );
        }
        let r = engine
            .raster_glyph(a.glyphs[0].font_id, a.glyphs[0].glyph_id, a.glyphs[0].size_px, a.glyphs[0].weight)
            .expect("raster_glyph 应能查到刚排版的光栅");
        assert_eq!(r.data, a.glyphs[0].raster.data, "raster_glyph 返回同一张光栅");
    }

    /// CAP-50：同一字串/盒尺寸在任意平移落点上共享同一份 `Arc<TextLayout>`（缓存键不含
/// `box_[0]/box_[1]`，输出坐标相对盒左上角）。
    #[test]
    fn layout_ignores_box_origin_and_shares_arc() {
        let mut engine = TextEngine::new();
        let id = engine.register_font("MS Gothic", font_bytes());
        let a = engine
            .layout(&spec("あいう AV", [0.0, 0.0, 240.0, 40.0], id, 24.0, false))
            .expect("原点排版");
        let b = engine
            .layout(&spec("あいう AV", [37.5, 200.0, 240.0, 40.0], id, 24.0, false))
            .expect("平移后排版");
        assert!(
            Arc::ptr_eq(&a, &b),
            "换了落点的同字串必须命中同一排版对象（CAP-50）"
        );
        assert_eq!(engine.cache_len().0, 1, "只应有一条排版缓存");
        // 相对坐标与原点的排版一致：字形全部落在相对盒内（x/y 不随平移漂移）。
        assert!(a.glyphs.iter().all(|g| g.x >= -8.0 && g.y >= -8.0 && g.x < 240.0));
    }

    /// CAP-50：三张缓存都按预算做有界 LRU，长局滚动/大量字串不会无界增长。
    #[test]
    fn text_caches_are_bounded_lru() {
        let mut engine = TextEngine::new();
        let id = engine.register_font("MS Gothic", font_bytes());
        engine.set_cache_budgets(16, 32, 8);
        for i in 0..200u32 {
            let text = format!("{i}");
            engine
                .layout(&spec(&text, [0.0, i as f32, 200.0, 32.0], id, 16.0, false))
                .expect("排版");
        }
        let (layouts, rasters) = engine.cache_len();
        assert!(layouts <= 16, "layout 缓存必须有界，实际 {layouts}");
        assert!(rasters <= 32, "raster 缓存必须有界，实际 {rasters}");
        assert!(
            engine.effect_cache_len() <= 8,
            "effect raster 缓存必须有界，实际 {}",
            engine.effect_cache_len()
        );
    }

    /// `raster_for` 同样共享 Arc：不同文本里同字形同分箱的光栅应指同一张位图，不重复拷贝。
    #[test]
    fn raster_for_shares_rcross_layouts() {
        let mut engine = TextEngine::new();
        let id = engine.register_font("MS Gothic", font_bytes());
        let box_ = [0.0, 0.0, 240.0, 40.0];
        let short = engine
            .layout(&spec("AV", box_, id, 24.0, false))
            .expect("短文本");
        let long = engine
            .layout(&spec("AVAV", box_, id, 24.0, false))
            .expect("长文本");
        assert!(!Arc::ptr_eq(&short, &long), "不同文本是不同 layout");
        assert!(
            Arc::ptr_eq(&short.glyphs[0].raster, &long.glyphs[0].raster),
            "跨 layout 的同字形光栅必须共享 Arc（raster_for 命中零拷贝）"
        );
    }

    /// `layout_key` 必须包含 italic：同一文本直立体与斜体不能互串缓存。
    #[test]
    fn italic_gets_its_own_layout_cache_entry() {
        let mut engine = TextEngine::new();
        let id = engine.register_font("MS Gothic", font_bytes());
        let box_ = [0.0, 0.0, 120.0, 40.0];
        let normal = engine
            .layout(&spec("A", box_, id, 24.0, false))
            .expect("直立体");
        let mut italic_spec = spec("A", box_, id, 24.0, false);
        italic_spec.italic = true;
        let italic = engine.layout(&italic_spec).expect("斜体");
        assert_eq!(
            engine.cache_len().0,
            2,
            "italic 必须命中独立缓存键，不能复用直立体条目"
        );
        assert!(!Arc::ptr_eq(&normal, &italic), "斜体与直立体是两份布局");
        assert!(!normal.glyphs[0].italic && italic.glyphs[0].italic);
        assert!(
            italic.glyphs[0].flags != normal.glyphs[0].flags
                || italic.glyphs[0].raster.data != normal.glyphs[0].raster.data,
            "斜体必须真正改变光栅（或至少带 FAKE_ITALIC），不能画出直立体"
        );
        let italic_again = engine.layout(&italic_spec).expect("斜体第二次");
        assert!(
            Arc::ptr_eq(&italic, &italic_again),
            "同 italic 输入再次命中应共享同一 Arc"
        );
        assert_eq!(engine.cache_len().0, 2, "重复命中不新增条目");
    }

    /// 字形落点必须把这次实际用的亚像素分箱与 flags 一起带出，供图集键区分。
    #[test]
    fn glyph_placement_carries_subpixel_bins_and_flags() {
        let mut engine = TextEngine::new();
        let id = engine.register_font("MS Gothic", font_bytes());
        let mut bins = std::collections::BTreeSet::new();
        for size in [13.0f32, 17.5, 19.3, 20.0, 23.7] {
            let layout = engine
                .layout(&spec("AVAVAV eraTW", [3.0, 6.0, 0.0, size * 1.5], id, size, false))
                .expect("排版");
            assert!(layout.glyphs.len() > 4);
            for g in &layout.glyphs {
                assert!(g.x_bin <= 3 && g.y_bin <= 3, "分箱编码必须在 0..=3");
                bins.insert((g.x_bin, g.y_bin));
            }
        }
        assert!(
            bins.len() >= 2,
            "不同字号/字宽应产生多个亚像素分箱，实际 {bins:?}"
        );
    }

    fn bundled_font_bytes(name: &str) -> Vec<u8> {
        std::fs::read(
            std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
                .join("../../render/src/main/resources/fonts")
                .join(name),
        )
        .unwrap_or_else(|e| panic!("随包字体 {name} 必须可读：{e}"))
    }

    fn font_covers(bytes: &[u8], ch: char) -> bool {
        swash::FontRef::from_index(bytes, 0)
            .map(|f| f.charmap().map(ch) != 0)
            .unwrap_or(false)
    }

    fn first_char(lo: u32, hi: u32, mut pred: impl FnMut(char) -> bool) -> char {
        (lo..=hi)
            .filter_map(char::from_u32)
            .find(|&ch| pred(ch))
            .unwrap_or_else(|| panic!("扫描 U+{lo:04X}..U+{hi:04X} 未找到满足条件的码点"))
    }

    /// 缺字回落必须严格走旧 Canvas 的固定两跳链 `请求族 → Sarasa → Unifont`，且其余登记族
    /// （即便先注册、覆盖该码点）不得插队：`Fusion` 故意注册在最前（若不禁用会先于 Sarasa 命中）。
    #[test]
    fn fallback_chain_is_requested_then_sarasa_then_unifont_only() {
        let fusion = bundled_font_bytes("fusion-pixel-12px-subset.ttf");
        let sarasa = bundled_font_bytes("sarasa-mono-sc-subset.ttf");
        let unifont = bundled_font_bytes("unifont-subset.ttf");
        let saitamaar = bundled_font_bytes("saitamaar-subset.ttf");

        let cp_to_sarasa = first_char(0x4E00, 0xA000, |ch| {
            !font_covers(&saitamaar, ch)
                && font_covers(&sarasa, ch)
                && font_covers(&fusion, ch)
        });
        let cp_to_unifont = first_char(0x20, 0xFFFF, |ch| {
            !font_covers(&fusion, ch)
                && !font_covers(&sarasa, ch)
                && font_covers(&unifont, ch)
        });
        let absent = first_char(0x20, 0xFFFF, |ch| {
            !font_covers(&fusion, ch)
                && !font_covers(&sarasa, ch)
                && !font_covers(&unifont, ch)
                && !font_covers(&saitamaar, ch)
        });

        let mut engine = TextEngine::new();
        let fusion_id = engine.register_font("Fusion Pixel 12px", fusion);
        let sarasa_id = engine.register_font("Sarasa Mono SC", sarasa);
        let unifont_id = engine.register_font("Unifont", unifont);
        let saitamaar_id = engine.register_font("Saitamaar", saitamaar);

        let mut fallback_id = |requested: u32, ch: char| {
            let text = ch.to_string();
            let layout = engine
                .layout(&spec(&text, [0.0, 0.0, 400.0, 48.0], requested, 18.0, false))
                .expect("排版");
            layout.glyphs.first().expect("至少一个字形").font_id
        };

        // Saitamaar 缺、Sarasa 有：必须落 Sarasa，不能被先注册的 Fusion 抢走。
        assert_eq!(
            fallback_id(saitamaar_id, cp_to_sarasa),
            sarasa_id,
            "U+{:04X} 应回落到 Sarasa 而非更早注册的 Fusion",
            cp_to_sarasa as u32
        );
        // Sarasa 也缺、Unifont 有：必须落 Unifont（链尾），不能落禁止族。
        assert_eq!(
            fallback_id(saitamaar_id, cp_to_unifont),
            unifont_id,
            "U+{:04X} 应回落到 Unifont",
            cp_to_unifont as u32
        );
        assert_eq!(
            fallback_id(fusion_id, cp_to_unifont),
            unifont_id,
            "请求族 Fusion 自身缺字时同样是 Sarasa→Unifont 两跳"
        );
        // 全链落空仍保留请求族（画 .notdef 方框），不能悄悄挑一个禁止族。
        assert_eq!(
            fallback_id(saitamaar_id, absent),
            saitamaar_id,
            "全链都缺 U+{:04X} 时应保留请求族(.notdef)",
            absent as u32
        );
    }

    /// 行基线只取请求族度量（旧 Canvas `baselineOffsetOf` 口径），不因同行混入回落族而漂移。
    #[test]
    fn baseline_uses_requested_family_metrics_not_fallback_run_metrics() {
        let sarasa = bundled_font_bytes("sarasa-mono-sc-subset.ttf");
        let unifont = bundled_font_bytes("unifont-subset.ttf");
        let saitamaar = bundled_font_bytes("saitamaar-subset.ttf");
        let fallback_ch = first_char(0x20, 0xFFFF, |ch| {
            !font_covers(&saitamaar, ch) && !font_covers(&sarasa, ch) && font_covers(&unifont, ch)
        });
        let text = format!("A{fallback_ch}");

        let mut engine = TextEngine::new();
        let sarasa_id = engine.register_font("Sarasa Mono SC", sarasa);
        let unifont_id = engine.register_font("Unifont", unifont);
        let saitamaar_id = engine.register_font("Saitamaar", saitamaar);
        let box_ = [4.0, 12.0, 400.0, 32.0];
        let size = 18.0f32;
        let line_height = size * 1.25;
        let layout = engine
            .layout(&spec(&text, box_, saitamaar_id, size, false))
            .expect("混合行排版");
        assert!(
            layout.glyphs.iter().any(|g| g.font_id == saitamaar_id)
                && layout.glyphs.iter().all(|g| g.font_id != sarasa_id),
            "本用例假设回落链落 Unifont，实际字体 {:?}",
            layout.glyphs.iter().map(|g| g.font_id).collect::<Vec<_>>()
        );
        assert!(
            layout.glyphs.iter().any(|g| g.font_id == unifont_id),
            "文本必须真的触发 Unifont 回落"
        );

        // 期望基线 = 盒顶 + 请求族(Saitamaar)的 swash 度量旧式基线。
        let expected_y = engine
            .primary_line_metrics("Saitamaar", size, 400, false, line_height)
            .map(|(y, _)| y)
            .expect("Saitamaar 已注册");
        for g in &layout.glyphs {
            // CAP-50：相对坐标下基线偏移不再含 box_[1]。
            let implied_y = g.y + g.raster.top as f32;
            assert!(
                (implied_y - expected_y).abs() < 1e-3,
                "字形 font_id={} 基线偏移 {implied_y} 应等于请求族度量 {expected_y}（不受回落族影响）",
                g.font_id,
            );
        }
        // 反向判据：若沿用 cosmic 的「行内最大 ascent/descent」，混入 Unifont 后基线会与
        // 请求族公式不同；断言差值确实存在，避免用例在两者碰巧相等的字体上假绿。
        let other_metrics = {
            let id = engine
                .font_system
                .db()
                .faces()
                .find(|f| f.families.iter().any(|(name, _)| name == "Unifont"))
                .map(|f| f.id)
                .expect("Unifont face");
            let font = engine
                .font_system
                .get_font(id, fontdb::Weight(400))
                .expect("Unifont font");
            let m = font.as_swash().metrics(&[]).scale(size);
            (line_height - (m.ascent + m.descent)) / 2.0 + m.ascent
        };
        assert!(
            (expected_y - other_metrics).abs() > 0.01,
            "用例字体度量差异过小，无法区分回落族是否影响基线"
        );
    }

    /// 守卫：随包 9 族每个 face 的非公共族名都必须命中 `FALLBACK_FORBIDDEN`，否则 cosmic 的
    /// `other_i` 兜底会按内部 TTF family 名把它放进来（Fusion/Ark 的 name 表名与 canonical
    /// 名不同就是实例）。
    #[test]
    fn bundled_font_families_are_all_covered_by_fallback_policy() {
        let files = [
            "sarasa-mono-sc-subset.ttf",
            "unifont-subset.ttf",
            "lxgw-wenkai-mono-subset.ttf",
            "maple-mono-cn-subset.ttf",
            "xiaolai-mono-subset.ttf",
            "saitamaar-subset.ttf",
            "misaki-gothic.ttf",
            "fusion-pixel-12px-subset.ttf",
            "ark-pixel-12px-subset.ttf",
        ];
        let mut engine = TextEngine::new();
        for file in files {
            engine.register_font(file, bundled_font_bytes(file));
        }
        let mut checked = 0usize;
        for face in engine.font_system.db().faces() {
            let any_common = face
                .families
                .iter()
                .any(|(name, _)| FALLBACK_FAMILIES.contains(&name.as_str()));
            if any_common {
                continue;
            }
            assert!(
                face.families
                    .iter()
                    .any(|(name, _)| FALLBACK_FORBIDDEN.contains(&name.as_str())),
                "字体 face {:?} 未列入 FALLBACK_FORBIDDEN，会从 other_i 泄漏为兜底族",
                face.families
            );
            checked += 1;
        }
        assert!(checked >= 7, "应至少校验 7 个禁止兜底族，实际 {checked}");
    }

    /// 禁止族即便 TTF 内部名与 canonical 名不同，也不得从 `other_i` 泄漏为缺字兜底。
    #[test]
    fn forbidden_family_with_internal_name_never_leaks_as_fallback() {
        let sarasa = bundled_font_bytes("sarasa-mono-sc-subset.ttf");
        let unifont = bundled_font_bytes("unifont-subset.ttf");
        let saitamaar = bundled_font_bytes("saitamaar-subset.ttf");
        let fusion = bundled_font_bytes("fusion-pixel-12px-subset.ttf");
        let ark = bundled_font_bytes("ark-pixel-12px-subset.ttf");

        let mut engine = TextEngine::new();
        // 先注册禁止族，确保 cosmic 会先遍历到它们（若 forbidden 名单漏名就会抢先命中）。
        let fusion_id = engine.register_font("Fusion Pixel 12px", fusion.clone());
        let ark_id = engine.register_font("Ark Pixel 12px", ark.clone());
        let sarasa_id = engine.register_font("Sarasa Mono SC", sarasa.clone());
        let unifont_id = engine.register_font("Unifont", unifont.clone());
        let saitamaar_id = engine.register_font("Saitamaar", saitamaar.clone());

        for (label, _id, bytes) in [
            ("Fusion", fusion_id, &fusion),
            ("Ark", ark_id, &ark),
        ] {
            let leak_cp = first_char(0x20, 0xFFFF, |ch| {
                font_covers(bytes, ch)
                    && !font_covers(&saitamaar, ch)
                    && !font_covers(&sarasa, ch)
                    && !font_covers(&unifont, ch)
            });
            let text = leak_cp.to_string();
            let layout = engine
                .layout(&spec(&text, [0.0, 0.0, 400.0, 48.0], saitamaar_id, 18.0, false))
                .expect("排版");
            let picked = layout.glyphs.first().expect("至少一个字形").font_id;
            assert_eq!(
                picked, saitamaar_id,
                "{label} 内部名与 canonical 名不同，U+{:04X} 不得从 other_i 泄漏为兜底（拿到 {picked}）",
                leak_cp as u32
            );
        }
        assert!(sarasa_id != unifont_id);
    }

    /// AA 颜文字（Saitamaar 子集覆盖的希腊字母 ω/α/β）在请求族下整形并出栅格；
    /// common 兜底族 Sarasa/Unifont 随包注册（与生产合成器一致），不抢 AA 码位。
    #[test]
    fn saitamaar_aa_glyphs_rasterize() {
        let mut engine = TextEngine::new();
        engine.register_font("Sarasa Mono SC", bundled_font_bytes("sarasa-mono-sc-subset.ttf"));
        engine.register_font("Unifont", bundled_font_bytes("unifont-subset.ttf"));
        let id = engine.register_font("Saitamaar", bundled_font_bytes("saitamaar-subset.ttf"));
        let layout = engine
            .layout(&spec("ωαβ", [0.0, 0.0, 400.0, 48.0], id, 18.0, false))
            .expect("AA 排版");
        assert!(!layout.glyphs.is_empty());
        for g in &layout.glyphs {
            assert_eq!(g.font_id, id, "AA 码位应落在请求族 Saitamaar，不被兜底族抢走");
            assert!(
                engine.raster_glyph(g.font_id, g.glyph_id, 18.0, 400).is_some(),
                "AA 字形应有非空栅格"
            );
        }
    }

    /// 只剩禁止族、无 common 兜底族时，引擎必须 fail-closed 返回 Err，不许把 cosmic 的
    /// `expect("no default font found")` panic 放出边界。
    #[test]
    fn forbidden_only_engine_fails_closed_without_panic() {
        let mut engine = TextEngine::new();
        engine.register_font("Saitamaar", bundled_font_bytes("saitamaar-subset.ttf"));
        let result = engine.layout(&spec("あ", [0.0, 0.0, 400.0, 48.0], 0, 18.0, false));
        assert!(result.is_err(), "无 eligible face 时应返回 Err，而不是 panic");
    }

    /// 格位模式：整段一次性整形后，每个字形按码点序累加的目标格位落点，pen x 零累计漂移。
    #[test]
    fn cell_advances_place_glyphs_on_target_grid() {
        let mut engine = TextEngine::new();
        engine.register_font("Sarasa Mono SC", bundled_font_bytes("sarasa-mono-sc-subset.ttf"));
        let id = engine.register_font("MS Gothic", font_bytes());
        let text = "AあB";
        let cell_w = 12.0f32;
        let cells = [1.0f32, 2.0, 1.0];
        let adv: Vec<f32> = cells.iter().map(|c| c * cell_w).collect();
        let box_ = [0.0f32, 0.0, adv.iter().sum::<f32>(), 40.0];
        let run = RunSpec {
            text,
            box_,
            font_id: id,
            size_px: 18.0,
            weight: 400,
            italic: false,
            letter_spacing: 0.0,
            line_height: None,
            wrap: 2,
            align: 0,
            max_lines: None,
            ellipsis: false,
            balance: false,
            pretty: false,
            rtl: false,
            first_indent: 0.0,
            hanging_indent: 0.0,
            tab_stop: 0.0,
            features_on: 0,
            features_off: 0,
            vertical: false,
            fit_box: false,
            lcd_subpixel: false,
            cell_advances_px: Some(Cow::Borrowed(&adv)),
        };
        let layout = engine.layout(&run).expect("格位排版");
        assert_eq!(layout.glyphs.len(), text.chars().count(), "每码点一个字形");
        let mut prefix = 0.0f32;
        for (ci, g) in layout.glyphs.iter().enumerate() {
            // pen x = 字形左沿 - 光栅左 bearing；盒原点 = 0，首行缩进 = 0。
            let pen = g.x - g.raster.left as f32;
            assert!(
                (pen - prefix).abs() < 1e-3,
                "字形 {ci} pen x={pen:.3} 目标格位={prefix:.3}（累计漂移超 1e-3 px）"
            );
            prefix += cells[ci] * cell_w;
        }
    }

    /// 格位模式：窄字不拉宽（scale_x 恒 1）；超格宽单字只做局部横向压缩，比例 ≈ 格宽/自然 advance。
    #[test]
    fn cell_advances_compress_only_oversized_glyph_locally() {
        let mut engine = TextEngine::new();
        engine.register_font("Sarasa Mono SC", bundled_font_bytes("sarasa-mono-sc-subset.ttf"));
        let id = engine.register_font("MS Gothic", font_bytes());
        let text = "A";
        let natural = oracle_natural_advance(text, 18.0);
        assert!(natural > 1.0, "探针取到自然 advance={natural}");
        // 目标格宽压到自然 advance 的一半左右。
        let target = natural * 0.5;
        let adv = vec![target];
        let run = RunSpec {
            text,
            box_: [0.0, 0.0, target, 40.0],
            font_id: id,
            size_px: 18.0,
            weight: 400,
            italic: false,
            letter_spacing: 0.0,
            line_height: None,
            wrap: 2,
            align: 0,
            max_lines: None,
            ellipsis: false,
            balance: false,
            pretty: false,
            rtl: false,
            first_indent: 0.0,
            hanging_indent: 0.0,
            tab_stop: 0.0,
            features_on: 0,
            features_off: 0,
            vertical: false,
            fit_box: false,
            lcd_subpixel: false,
            cell_advances_px: Some(Cow::Borrowed(&adv)),
        };
        let layout = engine.layout(&run).expect("压缩排版");
        let g = &layout.glyphs[0];
        assert!(g.scale_x <= 1.0 + 1e-3, "窄字/合字不得被拉宽，scale_x={}", g.scale_x);
        let expect = (target / natural).min(1.0);
        assert!(
            (g.scale_x - expect).abs() < 1e-3,
            "局部 scale_x={} 应 ≈ 格宽/自然 advance={expect}",
            g.scale_x
        );
        // 不整盒拉伸：bounds 宽不被拉到一个与落墨无关的参考盒宽。
        assert!(layout.bounds[2] <= target + 1.0, "格位模式不整盒拉伸 bounds[2]");
    }

    /// 格位 advances 必须进缓存键：不同 advances 不同键；盒原点平移不改变键（CAP-50 平移性质保持）。
    #[test]
    fn layout_key_separates_advances_but_not_box_translation() {
        let family = "MS Gothic";
        let base = spec("Aあ", [0.0, 0.0, 60.0, 40.0], 0, 18.0, false);
        let adv_a = vec![12.0f32, 24.0];
        let adv_b = vec![12.0f32, 12.0];
        let mut ra = base.clone();
        ra.cell_advances_px = Some(Cow::Borrowed(&adv_a));
        let mut rb = base.clone();
        rb.cell_advances_px = Some(Cow::Borrowed(&adv_b));
        assert_ne!(
            layout_key(&ra, family),
            layout_key(&rb, family),
            "不同 advances 必须落到不同缓存键"
        );
        let mut rc = base.clone();
        rc.box_ = [30.0, 40.0, 60.0, 40.0];
        rc.cell_advances_px = Some(Cow::Borrowed(&adv_a));
        assert_eq!(
            layout_key(&ra, family),
            layout_key(&rc, family),
            "盒 [0]/[1] 平移不得破坏同几何缓存命中"
        );
        // 无 advances 路径键不含 advances 内容：None 与另一 None 平移后同键。
        let mut rd = base.clone();
        rd.box_ = [30.0, 40.0, 60.0, 40.0];
        assert_eq!(layout_key(&base, family), layout_key(&rd, family));
    }

    /// 独立探针：不经 TextEngine，直接用 cosmic 取单字符自然 advance（px）。
    fn oracle_natural_advance(text: &str, size_px: f32) -> f32 {
        let mut fs = FontSystem::new_with_locale_and_db(
            "ja-JP".to_owned(),
            fontdb::Database::new(),
        );
        fs.db_mut().load_font_data(font_bytes());
        // 独立 oracle 用字体的实际内部族名（公开仓 umeplus 子集不是上游改名的
        // "MS Gothic" 族，硬编码族名会让 oracle 自身找不到 default font）。
        let face_family = fs
            .db()
            .faces()
            .next()
            .and_then(|f| f.families.first().map(|(name, _)| name.clone()))
            .expect("oracle 字体必须含一个 face");
        fs.db_mut().set_sans_serif_family(&face_family);
        let mut buf = Buffer::new(&mut fs, Metrics::new(size_px, size_px * 1.25));
        buf.set_size(Some(400.0), None);
        buf.set_wrap(Wrap::None);
        let attrs = Attrs::new().family(Family::SansSerif);
        buf.set_text(text, &attrs, Shaping::Advanced, None);
        buf.shape_until_scroll(&mut fs, false);
        buf.layout_runs()
            .next()
            .and_then(|l| l.glyphs.first())
            .map(|g| g.w)
            .unwrap_or(0.0)
    }
}
