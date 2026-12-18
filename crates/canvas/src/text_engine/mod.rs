//! v4 文本引擎：cosmic-text 整形/断行 + swash R8 光栅。
//!
//! 边界（CONTRACT-CONVERGE-S1 §3）：
//! - **只做横排**；ruby / 竖排 / 富文本编辑 / 可访问性树不在本轮。
//! - 字体只认注册进来的随包字体，**不枚举系统字体**；缺省字体未注册 ⇒ 会话 fail-closed。
//! - DPR 属渲染器内部：排版在逻辑 px，栅格按 `scale` 到设备像素。
//! - 字体字节与缓存留在 Rust；Kotlin 只发字符串 + 样式。

use std::collections::HashMap;
use std::sync::Arc;

use cosmic_text::{Attrs, Buffer, Family, FontSystem, Metrics, Shaping, Style, SwashCache, Weight, Wrap};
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
    /// true = 渲染侧断行；false = 编码侧已断好（强制单行、不二次折行）。
    pub wrap: bool,
    pub align: u8,
    /// 0=start 1=center 2=end（本轮不做 justify）。
    pub max_lines: Option<u32>,
    /// true = 竖排（§17.6 `STYLE_VERTICAL`）：纵列推进，CJK/全角直立，拉丁/半角顺时针旋转 90°。
    pub vertical: bool,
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
#[derive(Clone, Debug, Default)]
pub struct TextLayout {
    pub glyphs: Vec<GlyphPlacement>,
    /// 实际排版盒（逻辑坐标）。
    pub bounds: [f32; 4],
    pub lines: u32,
}

/// 一张 R8 覆盖位图（swash 输出，已按设备像素栅格）。
#[derive(Clone, Debug)]
pub struct RasterGlyph {
    pub width: u32,
    pub height: u32,
    /// 相对笔位的左上角偏移（设备像素）。
    pub left: i32,
    pub top: i32,
    /// 单通道覆盖度，`width * height` 字节。
    pub data: Vec<u8>,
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
}

impl RasterKey {
    fn from_cache_key(cache_key: cosmic_text::CacheKey, vertical: bool) -> Self {
        Self {
            font: cache_key.font_id,
            glyph: cache_key.glyph_id,
            size_bits: cache_key.font_size_bits,
            weight: cache_key.font_weight.0,
            x_bin: cache_key.x_bin,
            y_bin: cache_key.y_bin,
            flags: cache_key.flags,
            vertical,
        }
    }
}

struct CachedLayout {
    layout: Arc<TextLayout>,
}

pub struct TextEngine {
    font_system: FontSystem,
    swash: SwashCache,
    /// FrameIR `font_id` → fontdb family 名。
    frame_fonts: HashMap<u32, String>,
    /// fontdb face → FrameIR `font_id`（排版结果回填）。
    face_to_frame: HashMap<fontdb::ID, u32>,
    default_font: Option<u32>,
    layouts: HashMap<u64, CachedLayout>,
    rasters: HashMap<RasterKey, Arc<RasterGlyph>>,
    /// 效果层外扩掩码：`(源光栅键, 外扩半径 px)` → 共享 Arc（描边/发光层复用同一膨胀掩码）。
    effect_rasters: HashMap<(RasterKey, u16), Arc<RasterGlyph>>,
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

impl TextEngine {
    pub fn new() -> Self {
        // 空 Database：不扫系统字体，五端只认随包字体。
        let db = fontdb::Database::new();
        let mut font_system = FontSystem::new_with_locale_and_db("ja-JP".to_owned(), db);
        font_system.db_mut().set_sans_serif_family("MS Gothic");
        font_system.db_mut().set_serif_family("MS Gothic");
        font_system.db_mut().set_monospace_family("MS Gothic");
        Self {
            font_system,
            swash: SwashCache::new(),
            frame_fonts: HashMap::new(),
            face_to_frame: HashMap::new(),
            default_font: None,
            layouts: HashMap::new(),
            rasters: HashMap::new(),
            effect_rasters: HashMap::new(),
            effect_fallbacks: 0,
            effect_runs: 0,
        }
    }

    /// 注册随包字体。`family` 必须与 FrameIR `font_id` 的哈希输入一致。
    /// 返回注册后的 FrameIR `font_id`；同 id 重复注册覆盖字节。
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

    fn family_for(&self, font_id: u32) -> Option<&str> {
        self.frame_fonts
            .get(&font_id)
            .or_else(|| self.default_font.and_then(|id| self.frame_fonts.get(&id)))
            .map(String::as_str)
    }

    /// 排版一条 run。缓存命中直接共享同一份 `Arc<TextLayout>`（字形光栅也要是 `Arc` 共享）。
    pub fn layout(&mut self, run: &RunSpec<'_>) -> Result<Arc<TextLayout>, String> {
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

        let line_height = run.line_height.unwrap_or(run.size_px * 1.25);
        let metrics = Metrics::new(run.size_px, line_height);
        let mut buffer = Buffer::new(&mut self.font_system, metrics);
        let width = if run.box_[2] > 0.0 { Some(run.box_[2]) } else { None };
        buffer.set_size(width, None);
        buffer.set_wrap(if run.wrap { Wrap::Word } else { Wrap::None });

        let attrs = Attrs::new()
            .family(Family::Name(&family))
            .weight(Weight(run.weight))
            .style(if run.italic { Style::Italic } else { Style::Normal });
        buffer.set_text(run.text, &attrs, Shaping::Advanced, align(run.align));
        buffer.shape_until_scroll(&mut self.font_system, false);

        let mut glyphs = Vec::new();
        let mut lines = 0u32;
        let mut max_w = 0.0f32;
        let mut max_bottom = 0.0f32;
        if run.vertical {
            self.layout_vertical(
                &buffer,
                run,
                line_height,
                &mut glyphs,
                &mut lines,
                &mut max_w,
                &mut max_bottom,
            );
        } else {
            for (li, line) in buffer.layout_runs().enumerate() {
                if let Some(limit) = run.max_lines {
                    if li as u32 >= limit {
                        break;
                    }
                }
                lines += 1;
                max_w = max_w.max(line.line_w);
                // 行基线 = 盒顶 + `LayoutRun.line_y`（buffer.rs:257-281：行顶 + 行内居中偏移 + 行 ascent）。
                // `LayoutGlyph::physical` 只给**行内相对**偏移（layout.rs:99 直接截断 `glyph.y - y_offset`，
                // 不含基线），漏加它整段文字会比盒顶高出一整个 `line_y`（24 px 字号实测 22.5～23.6 px）。
                let baseline = run.box_[1] + line.line_y;
                for g in line.glyphs {
                    let physical = g.physical((0.0, 0.0), 1.0);
                    let raster = self.raster_for(physical.cache_key);
                    let frame_font = self
                        .face_to_frame
                        .get(&g.font_id)
                        .copied()
                        .unwrap_or(run.font_id);
                    let left = run.box_[0] + physical.x as f32 + raster.left as f32;
                    let top = baseline + physical.y as f32 - raster.top as f32;
                    // bounds 高按实际落墨（相对盒顶）重算：基线随 `line_y` 下移后，末行的 descent 也必须
                    // 罩进来，否则 bounds 会裁掉最后一行的下半截。
                    max_bottom = max_bottom.max(top + raster.height as f32 - run.box_[1]);
                    glyphs.push(GlyphPlacement {
                        font_id: frame_font,
                        glyph_id: g.glyph_id,
                        size_px: g.font_size,
                        weight: u16::from(g.font_weight.0),
                        x: left,
                        y: top,
                        raster,
                        rotated: false,
                        x_bin: subpixel_bin_u8(physical.cache_key.x_bin),
                        y_bin: subpixel_bin_u8(physical.cache_key.y_bin),
                        italic: run.italic,
                        flags: physical.cache_key.flags.bits(),
                        raster_key: RasterKey::from_cache_key(physical.cache_key, false),
                    });
                }
            }
        }

        let layout = Arc::new(TextLayout {
            glyphs,
            bounds: [
                run.box_[0],
                run.box_[1],
                max_w.max(1.0),
                max_bottom.max(line_height),
            ],
            lines,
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
        let mut columns: u32 = 1;

        for line in buffer.layout_runs() {
            for g in line.glyphs {
                let physical = g.physical((0.0, 0.0), 1.0);
                let upright = self.raster_for(physical.cache_key);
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
                if row_y + cell_h > box_bottom && col_x > box_left {
                    col_x += col_w;
                    row_y = box_top;
                    columns += 1;
                }
                let x = if half_width {
                    col_x + (col_w - cell_w) * 0.5
                } else {
                    col_x
                };
                let y = row_y;
                row_y += cell_h;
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
                    raster,
                    rotated,
                    x_bin: subpixel_bin_u8(physical.cache_key.x_bin),
                    y_bin: subpixel_bin_u8(physical.cache_key.y_bin),
                    italic: run.italic,
                    flags: physical.cache_key.flags.bits(),
                    raster_key: RasterKey::from_cache_key(physical.cache_key, rotated),
                });
            }
        }
        *lines = columns;
    }

    fn raster_for(&mut self, cache_key: cosmic_text::CacheKey) -> Arc<RasterGlyph> {
        let key = RasterKey::from_cache_key(cache_key, false);
        if let Some(r) = self.rasters.get(&key) {
            return Arc::clone(r);
        }
        let image = self
            .swash
            .get_image(&mut self.font_system, cache_key)
            .as_ref()
            .map(|img| RasterGlyph {
                width: img.placement.width,
                height: img.placement.height,
                left: img.placement.left,
                top: img.placement.top,
                data: match img.content {
                    cosmic_text::SwashContent::Mask => img.data.clone(),
                    cosmic_text::SwashContent::Color => img
                        .data
                        .chunks_exact(4)
                        .map(|px| px[3])
                        .collect::<Vec<u8>>(),
                    cosmic_text::SwashContent::SubpixelMask => img
                        .data
                        .chunks_exact(3)
                        .map(|px| ((u16::from(px[0]) + u16::from(px[1]) + u16::from(px[2])) / 3) as u8)
                        .collect::<Vec<u8>>(),
                },
            })
            .unwrap_or(RasterGlyph {
                width: 0,
                height: 0,
                left: 0,
                top: 0,
                data: Vec::new(),
            });
        let image = Arc::new(image);
        self.rasters.insert(key, Arc::clone(&image));
        image
    }

    /// 竖排拉丁/半角：把横排光栅顺时针旋转 90° 入缓存；key 带 `vertical=true`，
    /// 与横排同字形分槽，禁止复用未旋转位图。
    fn raster_rotated(
        &mut self,
        cache_key: cosmic_text::CacheKey,
        upright: &RasterGlyph,
    ) -> Arc<RasterGlyph> {
        let key = RasterKey::from_cache_key(cache_key, true);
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
            return Arc::clone(&g.raster);
        }
        let r = radius.min(MAX_EFFECT_RADIUS) as u16;
        let key = (g.raster_key, r);
        if let Some(hit) = self.effect_rasters.get(&key) {
            return Arc::clone(hit);
        }
        let dilated = Arc::new(effects::dilate_glyph(&g.raster, u32::from(r)));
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
        self.rasters.iter().find_map(|(k, v)| {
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

fn align(a: u8) -> Option<cosmic_text::Align> {
    match a {
        1 => Some(cosmic_text::Align::Center),
        2 => Some(cosmic_text::Align::End),
        _ => None,
    }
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

/// R8 覆盖位图顺时针旋转 90°：原 `(px, py)` → 新 `(H-1-py, px)`，宽高互换。
fn rotate_clockwise(src: &RasterGlyph) -> RasterGlyph {
    let w = src.width as usize;
    let h = src.height as usize;
    if w == 0 || h == 0 {
        return src.clone();
    }
    let mut data = vec![0u8; w * h];
    for py in 0..h {
        for px in 0..w {
            let a = src.data[py * w + px];
            let nx = h - 1 - py;
            let ny = px;
            data[ny * h + nx] = a;
        }
    }
    RasterGlyph {
        width: h as u32,
        height: w as u32,
        left: src.top,
        top: src.left,
        data,
    }
}

fn layout_key(run: &RunSpec<'_>, family: &str) -> u64 {
    use std::hash::{Hash, Hasher};
    let mut h = std::collections::hash_map::DefaultHasher::new();
    run.text.hash(&mut h);
    family.hash(&mut h);
    run.box_.map(f32::to_bits).hash(&mut h);
    run.font_id.hash(&mut h);
    run.size_px.to_bits().hash(&mut h);
    run.weight.hash(&mut h);
    run.letter_spacing.to_bits().hash(&mut h);
    run.line_height.map(f32::to_bits).hash(&mut h);
    run.wrap.hash(&mut h);
    run.align.hash(&mut h);
    run.max_lines.hash(&mut h);
    run.vertical.hash(&mut h);
    run.italic.hash(&mut h);
    h.finish()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn font_bytes() -> Vec<u8> {
        std::fs::read(
            std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
                .join("../../assets/fonts/eratw-gothic-subset.ttf"),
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
        fs.db_mut().set_sans_serif_family("MS Gothic");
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
            wrap,
            align: 0,
            max_lines: None,
            vertical: false,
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
            let want = box_[1] + line_y - g.raster.top as f32;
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
                wrap: true,
                align: 0,
                max_lines: None,
                vertical: false,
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
                wrap: false,
                align: 0,
                max_lines: None,
                vertical: false,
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
                wrap: true,
                align: 0,
                max_lines: None,
                vertical: true,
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
                wrap: true,
                align: 0,
                max_lines: None,
                vertical: true,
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
                wrap: false,
                align: 0,
                max_lines: None,
                vertical: false,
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
                wrap: true,
                align: 0,
                max_lines: None,
                vertical: true,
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
            data: vec![1, 2, 3, 4, 5, 6],
        };
        let dst = rotate_clockwise(&src);
        assert_eq!((dst.width, dst.height), (3, 2), "宽高互换");
        // 输出行 0：src 列 0 自下而上 [5,3,1]；行 1：src 列 1 自下而上 [6,4,2]。
        assert_eq!(dst.data, vec![5, 3, 1, 6, 4, 2]);
        assert_eq!((dst.left, dst.top), (src.top, src.left), "旋转后 left/top 互换");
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
}
