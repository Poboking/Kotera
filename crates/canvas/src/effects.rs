//! 文本效果层（契约 §16.2 E/G、§17.3）：描边 / 外发光 / 投影 / 装饰线的 **CPU 侧合成**。
//!
//! 边界（本 lane 独占面只有本文件 + `lib.rs` 一行 `pub mod effects;`）：
//! - canvas 不依赖 `text-raster`（依赖方向 `text ← text-raster ← text-atlas ← canvas`），
//!   故这里定义与 §17.3 `text_styles` 同口径的 POD（[`TextEffectStyle`]）与层掩码输入
//!   （[`EffectMasks`]）；text-raster 产出的 `EffectRaster` 由后续 text-atlas/接线层转换。
//! - **不新增 pipeline、不新增 shader**：本模块只产出合成好的 RGBA8 帧，调用方走既有
//!   [`crate::atlas::Atlas::insert`] 上传与既有 glyph 实例绘制路径。
//! - 零效果（描边/发光/投影偏移全 0、无装饰）时 [`composite_glyph_effects`] 直接返回
//!   纯色化结果，与无效果路径逐字节一致（硬判据，见 `zero_effects_byte_identical`）。
//!
//! 文字沿路径（§16.2 E「接口预留，排期最后」）只留 [`TextPath`] trait 与 [`UnimplementedTextPath`]
//! 桩，本 lane 不实现。

/// §17.3 `text_styles` 中效果相关字段的 POD（64 B 记录偏移见 [`TextEffectStyle::parse_record`]）。
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct TextEffectStyle {
    /// 描边宽 px（offset 40，u8）。
    pub outline_px: u8,
    /// 发光半径 px（offset 41，u8）。
    pub glow_px: u8,
    /// 投影 x 偏移 px（offset 42，i8，正向右）。
    pub shadow_dx: i8,
    /// 投影 y 偏移 px（offset 43，i8，正向下）。
    pub shadow_dy: i8,
    /// 描边颜色 0xAARRGGBB（offset 44）。
    pub outline_color: u32,
    /// 投影颜色 0xAARRGGBB（offset 48）。
    pub shadow_color: u32,
    /// 原始 flags（offset 28）；bit1 下划线 / bit2 删除线 / bit3 上划线。
    pub flags: u32,
}

impl TextEffectStyle {
    /// flags bit1：下划线。
    pub const FLAG_UNDERLINE: u32 = 1 << 1;
    /// flags bit2：删除线。
    pub const FLAG_STRIKEOUT: u32 = 1 << 2;
    /// flags bit3：上划线。
    pub const FLAG_OVERLINE: u32 = 1 << 3;

    /// 从 §17.3 的 64 B `text_styles` 记录解析效果字段（小端；越界/长度不足返回 `None`）。
    pub fn parse_record(rec: &[u8]) -> Option<Self> {
        if rec.len() < 52 {
            return None;
        }
        let u32le = |off: usize| u32::from_le_bytes([rec[off], rec[off + 1], rec[off + 2], rec[off + 3]]);
        Some(Self {
            outline_px: rec[40],
            glow_px: rec[41],
            shadow_dx: rec[42] as i8,
            shadow_dy: rec[43] as i8,
            outline_color: u32le(44),
            shadow_color: u32le(48),
            flags: u32le(28),
        })
    }

    pub fn has_underline(self) -> bool {
        self.flags & Self::FLAG_UNDERLINE != 0
    }
    pub fn has_strikeout(self) -> bool {
        self.flags & Self::FLAG_STRIKEOUT != 0
    }
    pub fn has_overline(self) -> bool {
        self.flags & Self::FLAG_OVERLINE != 0
    }

    /// 零效果判据：描边/发光/投影偏移全 0（颜色不参与；零偏移投影不可见）。
    pub fn is_empty(self) -> bool {
        self.outline_px == 0
            && self.glow_px == 0
            && self.shadow_dx == 0
            && self.shadow_dy == 0
    }
}

/// 装饰线形态（canvas 侧合成口径；几何由 text-raster coverage 装饰层产出后转换）。
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum DecorKind {
    #[default]
    Solid,
    Dashed,
    Dotted,
    Wavy,
    /// CJK 着重号圆点（`x,y` = 圆心，`thickness` = 直径）。
    EmphasisDot,
}

/// 一条装饰带（合成帧像素坐标，y 向下；`x,y` 为左缘/中心，`w` 为沿 x 长度）。
#[derive(Clone, Copy, Debug, Default, PartialEq)]
pub struct DecorBand {
    pub x: f32,
    pub y: f32,
    pub w: f32,
    pub thickness: f32,
    pub kind: DecorKind,
    pub color: u32,
    pub dash_on: f32,
    pub dash_off: f32,
    pub wave_amp: f32,
    pub wave_len: f32,
}

impl DecorBand {
    pub fn solid(x: f32, y: f32, w: f32, thickness: f32, color: u32) -> Self {
        Self {
            x, y, w, thickness, kind: DecorKind::Solid, color,
            dash_on: 0.0, dash_off: 0.0, wave_amp: 0.0, wave_len: 0.0,
        }
    }
}

/// 已对齐到同一网格的效果层掩码（R8，行主序，长度 w*h）。
#[derive(Clone, Debug, Default)]
pub struct EffectMasks {
    pub w: u32,
    pub h: u32,
    /// 字形本体覆盖率。
    pub fill: Option<Vec<u8>>,
    /// 内侧描边覆盖率。
    pub outline: Option<Vec<u8>>,
    /// 外侧发光覆盖率。
    pub glow: Option<Vec<u8>>,
    /// 投影覆盖率（已按偏移平移）。
    pub shadow: Option<Vec<u8>>,
}

/// 合成产物：RGBA8 straight-alpha 帧（调用方上传前按需 [`premultiply_rgba`]）。
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct EffectFrame {
    pub w: u32,
    pub h: u32,
    pub rgba: Vec<u8>,
}

/// 纯色化一个 R8 mask 为 straight RGBA8（零效果基线，逐字节确定）。
pub fn colorize_mask(mask: &[u8], w: u32, h: u32, color: u32) -> Vec<u8> {
    let (cr, cg, cb, ca) = (
        (color >> 16) & 0xFF,
        (color >> 8) & 0xFF,
        color & 0xFF,
        color >> 24,
    );
    let mut out = vec![0u8; (w as usize) * (h as usize) * 4];
    for i in 0..(w as usize) * (h as usize) {
        let m = mask.get(i).copied().unwrap_or(0) as u32;
        let a = m * ca / 255;
        let b = i * 4;
        out[b] = cr as u8;
        out[b + 1] = cg as u8;
        out[b + 2] = cb as u8;
        out[b + 3] = a as u8;
    }
    out
}

/// 圆盘结构元滤波：`max == true` 取窗口最大值（膨胀），否则取最小值（腐蚀）。
/// 窗口为欧氏圆 `dx² + dy² <= r²`，越界像素不参与（与原方形滤波的边界口径一致）。
fn disk_filter(mask: &[u8], w: usize, h: usize, r: usize, max: bool) -> Vec<u8> {
    if r == 0 {
        return mask.to_vec();
    }
    let mut out = vec![if max { 0u8 } else { 255u8 }; w * h];
    if w == 0 || h == 0 {
        return out;
    }
    let rr = r as i64 * r as i64;
    for dy in -(r as i32)..=r as i32 {
        let rem = rr - dy as i64 * dy as i64;
        if rem < 0 {
            continue;
        }
        let mut hx = (rem as f64).sqrt() as i64;
        while (hx + 1) * (hx + 1) <= rem {
            hx += 1;
        }
        while hx * hx > rem {
            hx -= 1;
        }
        let hx = hx.max(0) as usize;
        for y in 0..h {
            let sy = y as i32 - dy;
            if sy < 0 || sy >= h as i32 {
                continue;
            }
            let srow = &mask[sy as usize * w..sy as usize * w + w];
            let drow = &mut out[y * w..y * w + w];
            for x in 0..w {
                let x0 = x.saturating_sub(hx);
                let x1 = (x + hx).min(w - 1);
                let mut m = if max { 0u8 } else { 255u8 };
                for &v in &srow[x0..=x1] {
                    if max {
                        m = m.max(v);
                    } else {
                        m = m.min(v);
                    }
                }
                if max {
                    if m > drow[x] {
                        drow[x] = m;
                    }
                } else if m < drow[x] {
                    drow[x] = m;
                }
            }
        }
    }
    out
}

/// 圆盘最大滤波膨胀（欧氏半径 r），用于从本体 mask 派生外发光。
pub fn dilate(mask: &[u8], w: usize, h: usize, r: usize) -> Vec<u8> {
    disk_filter(mask, w, h, r, true)
}

/// 圆盘最小滤波腐蚀（欧氏半径 r），用于从本体 mask 派生内侧描边。
pub fn erode(mask: &[u8], w: usize, h: usize, r: usize) -> Vec<u8> {
    disk_filter(mask, w, h, r, false)
}

/// 平移 mask（屏幕坐标 y 向下；越界丢弃）。
pub fn shift_mask(mask: &[u8], w: usize, h: usize, dx: i32, dy: i32) -> Vec<u8> {
    let mut out = vec![0u8; w * h];
    for y in 0..h {
        for x in 0..w {
            let nx = x as i32 + dx;
            let ny = y as i32 + dy;
            if nx >= 0 && nx < w as i32 && ny >= 0 && ny < h as i32 {
                out[ny as usize * w + nx as usize] = mask[y * w + x];
            }
        }
    }
    out
}

/// straight-alpha source-over 混合一个 mask 层到帧缓冲。
fn blend_mask_layer(frame: &mut [u8], w: usize, h: usize, mask: &[u8], color: u32) {
    let cr = (color >> 16) & 0xFF;
    let cg = (color >> 8) & 0xFF;
    let cb = color & 0xFF;
    let ca = color >> 24;
    for i in 0..w * h {
        let src_a = mask.get(i).copied().unwrap_or(0) as u32 * ca / 255;
        if src_a == 0 {
            continue;
        }
        let b = i * 4;
        let dst_a = frame[b + 3] as u32;
        let out_a = src_a + dst_a * (255 - src_a) / 255;
        if out_a == 0 {
            continue;
        }
        let blend = |sc: u32, dc: u8| -> u8 {
            let v = (sc * src_a + dc as u32 * dst_a * (255 - src_a) / 255) / out_a;
            v.clamp(0, 255) as u8
        };
        frame[b] = blend(cr, frame[b]);
        frame[b + 1] = blend(cg, frame[b + 1]);
        frame[b + 2] = blend(cb, frame[b + 2]);
        frame[b + 3] = out_a as u8;
    }
}

/// 把已对齐的效果层按 CSS 顺序合成：投影 → 发光 → 描边 → 本体 → 装饰。
///
/// 颜色取 [`TextEffectStyle`]：投影用 `shadow_color`（alpha 为 0 时退化为黑），
/// 发光优先 `outline_color`（§17.3 无独立 glow_color），描边用 `outline_color`，本体用 `fill_color`。
pub fn composite_effect_frame(
    masks: &EffectMasks,
    fill_color: u32,
    style: &TextEffectStyle,
    decor: &[DecorBand],
) -> EffectFrame {
    let w = masks.w as usize;
    let h = masks.h as usize;
    let mut rgba = vec![0u8; w * h * 4];

    if let Some(shadow) = &masks.shadow {
        let shadow_color = if style.shadow_color >> 24 != 0 {
            style.shadow_color
        } else {
            0xFF00_0000
        };
        blend_mask_layer(&mut rgba, w, h, shadow, shadow_color);
    }
    if let Some(glow) = &masks.glow {
        let glow_color = if style.outline_color >> 24 != 0 { style.outline_color } else { fill_color };
        blend_mask_layer(&mut rgba, w, h, glow, glow_color);
    }
    if let Some(outline) = &masks.outline {
        blend_mask_layer(&mut rgba, w, h, outline, style.outline_color);
    }
    if let Some(fill) = &masks.fill {
        blend_mask_layer(&mut rgba, w, h, fill, fill_color);
    }
    for band in decor {
        draw_decor_band(&mut rgba, w, h, band);
    }
    EffectFrame { w: masks.w, h: masks.h, rgba }
}

/// 单字形 mask + §17.3 样式 → 合成 RGBA8 帧（canvas 侧兜底入口，不依赖 text-raster）。
///
/// 零效果且无装饰时直接返回 [`colorize_mask`]（逐字节一致）；否则在 mask 外扩
/// `max(描边, 发光, |dx|, |dy|)+1` 像素边距后派生各层并合成。
pub fn composite_glyph_effects(
    mask: &[u8],
    mw: u32,
    mh: u32,
    style: &TextEffectStyle,
    fill_color: u32,
    decor: &[DecorBand],
) -> EffectFrame {
    let w = mw as usize;
    let h = mh as usize;
    if style.is_empty() && decor.is_empty() {
        return EffectFrame { w: mw, h: mh, rgba: colorize_mask(mask, mw, mh, fill_color) };
    }

    let pad = (style.outline_px.max(style.glow_px) as i32)
        .max(style.shadow_dx.abs() as i32)
        .max(style.shadow_dy.abs() as i32)
        + 1;
    let pw = (w as i32 + pad * 2).max(1) as usize;
    let ph = (h as i32 + pad * 2).max(1) as usize;
    let mut placed = vec![0u8; pw * ph];
    for y in 0..h {
        for x in 0..w {
            placed[(y + pad as usize) * pw + (x + pad as usize)] = mask[y * w + x];
        }
    }

    let mut masks = EffectMasks { w: pw as u32, h: ph as u32, fill: Some(placed.clone()), ..Default::default() };

    if style.shadow_dx != 0 || style.shadow_dy != 0 {
        let shifted = shift_mask(&placed, pw, ph, style.shadow_dx as i32, style.shadow_dy as i32);
        masks.shadow = Some(shifted);
    }
    if style.glow_px > 0 {
        masks.glow = Some(dilate(&placed, pw, ph, style.glow_px as usize));
    }
    if style.outline_px > 0 {
        let eroded = erode(&placed, pw, ph, style.outline_px as usize);
        let mut inner = vec![0u8; pw * ph];
        for i in 0..pw * ph {
            inner[i] = placed[i].saturating_sub(eroded[i]);
        }
        masks.outline = Some(inner);
    }

    // 装饰坐标从 mask 原点平移到外扩画布（pad, pad）。
    let shifted_decor: Vec<DecorBand> = decor
        .iter()
        .map(|d| DecorBand { x: d.x + pad as f32, y: d.y + pad as f32, ..*d })
        .collect();

    composite_effect_frame(&masks, fill_color, style, &shifted_decor)
}

/// straight RGBA8 → 预乘 RGBA8（canvas 预乘混合方程上传前调用）。
pub fn premultiply_rgba(rgba: &mut [u8]) {
    let (chunks, _rem) = rgba.as_chunks_mut::<4>();
    for px in chunks.iter_mut() {
        let a = px[3] as u32;
        px[0] = (px[0] as u32 * a / 255) as u8;
        px[1] = (px[1] as u32 * a / 255) as u8;
        px[2] = (px[2] as u32 * a / 255) as u8;
    }
}

// ── 装饰带 CPU 光栅（轴对齐矩形 / 虚线 / 波浪 / 圆点）─────────────────────────

fn draw_decor_band(frame: &mut [u8], w: usize, h: usize, band: &DecorBand) {
    match band.kind {
        DecorKind::Solid => {
            let y0 = band.y - band.thickness * 0.5;
            let y1 = band.y + band.thickness * 0.5;
            draw_rect(frame, w, h, band.x, y0, band.x + band.w, y1, band.color);
        }
        DecorKind::Dashed | DecorKind::Dotted => {
            let y0 = band.y - band.thickness * 0.5;
            let y1 = band.y + band.thickness * 0.5;
            let period = (band.dash_on + band.dash_off).max(1e-6);
            let mut x = band.x;
            let end = band.x + band.w;
            while x < end {
                let x1 = (x + band.dash_on).min(end);
                if x1 > x {
                    draw_rect(frame, w, h, x, y0, x1, y1, band.color);
                }
                x += period;
            }
        }
        DecorKind::Wavy => {
            let steps = ((band.w / band.wave_len.max(1.0)) * 8.0).ceil().max(2.0) as usize;
            let mut pts = Vec::with_capacity(steps + 1);
            for i in 0..=steps {
                let t = i as f32 / steps as f32;
                let x = band.x + band.w * t;
                let y = band.y + band.wave_amp * (2.0 * std::f32::consts::PI * (x - band.x) / band.wave_len.max(1.0)).sin();
                pts.push((x, y));
            }
            draw_polyline(frame, w, h, &pts, band.thickness, band.color);
        }
        DecorKind::EmphasisDot => {
            draw_circle(frame, w, h, band.x, band.y, band.thickness * 0.5, band.color);
        }
    }
}

fn blend_pixel(frame: &mut [u8], w: usize, h: usize, x: usize, y: usize, cov: f32, color: u32) {
    if cov <= 0.0 || x >= w || y >= h {
        return;
    }
    let src_a = (cov.clamp(0.0, 1.0) * ((color >> 24) & 0xFF) as f32).round() as u32;
    if src_a == 0 {
        return;
    }
    let b = (y * w + x) * 4;
    let cr = (color >> 16) & 0xFF;
    let cg = (color >> 8) & 0xFF;
    let cb = color & 0xFF;
    let dst_a = frame[b + 3] as u32;
    let out_a = src_a + dst_a * (255 - src_a) / 255;
    if out_a == 0 {
        return;
    }
    let blend = |sc: u32, dc: u8| -> u8 {
        let v = (sc * src_a + dc as u32 * dst_a * (255 - src_a) / 255) / out_a;
        v.clamp(0, 255) as u8
    };
    frame[b] = blend(cr, frame[b]);
    frame[b + 1] = blend(cg, frame[b + 1]);
    frame[b + 2] = blend(cb, frame[b + 2]);
    frame[b + 3] = out_a as u8;
}

fn draw_rect(frame: &mut [u8], w: usize, h: usize, x0: f32, y0: f32, x1: f32, y1: f32, color: u32) {
    let cx0 = x0.floor().max(0.0) as usize;
    let cy0 = y0.floor().max(0.0) as usize;
    let cx1 = (x1.ceil() as usize).min(w);
    let cy1 = (y1.ceil() as usize).min(h);
    for y in cy0..cy1 {
        for x in cx0..cx1 {
            let wx = x as f32 + 0.5;
            let wy = y as f32 + 0.5;
            let dx = (x0 - wx).max(0.0).max(wx - x1);
            let dy = (y0 - wy).max(0.0).max(wy - y1);
            let outside = dx.hypot(dy);
            let inside = -((wx - x0).min(x1 - wx).min(wy - y0).min(y1 - wy));
            let sd = if inside < 0.0 { inside } else { outside };
            let cov = (0.5 - sd).clamp(0.0, 1.0);
            blend_pixel(frame, w, h, x, y, cov, color);
        }
    }
}

fn draw_circle(frame: &mut [u8], w: usize, h: usize, cx: f32, cy: f32, r: f32, color: u32) {
    let x0 = (cx - r - 1.0).floor().max(0.0) as usize;
    let y0 = (cy - r - 1.0).floor().max(0.0) as usize;
    let x1 = ((cx + r + 1.0).ceil() as usize).min(w);
    let y1 = ((cy + r + 1.0).ceil() as usize).min(h);
    for y in y0..y1 {
        for x in x0..x1 {
            let wx = x as f32 + 0.5;
            let wy = y as f32 + 0.5;
            let sd = (wx - cx).hypot(wy - cy) - r;
            let cov = (0.5 - sd).clamp(0.0, 1.0);
            blend_pixel(frame, w, h, x, y, cov, color);
        }
    }
}

fn draw_polyline(frame: &mut [u8], w: usize, h: usize, pts: &[(f32, f32)], thickness: f32, color: u32) {
    if pts.len() < 2 {
        return;
    }
    let r = thickness * 0.5 + 1.0;
    let min_x = pts.iter().map(|p| p.0).fold(f32::INFINITY, f32::min) - r;
    let max_x = pts.iter().map(|p| p.0).fold(f32::NEG_INFINITY, f32::max) + r;
    let min_y = pts.iter().map(|p| p.1).fold(f32::INFINITY, f32::min) - r;
    let max_y = pts.iter().map(|p| p.1).fold(f32::NEG_INFINITY, f32::max) + r;
    let x0 = min_x.floor().max(0.0) as usize;
    let y0 = min_y.floor().max(0.0) as usize;
    let x1 = (max_x.ceil() as usize).min(w);
    let y1 = (max_y.ceil() as usize).min(h);
    for y in y0..y1 {
        for x in x0..x1 {
            let wx = x as f32 + 0.5;
            let wy = y as f32 + 0.5;
            let mut best = f32::INFINITY;
            for i in 0..pts.len() - 1 {
                let (ax, ay) = pts[i];
                let (bx, by) = pts[i + 1];
                let vx = bx - ax;
                let vy = by - ay;
                let len2 = vx * vx + vy * vy;
                let t = if len2 > 1e-12 { ((wx - ax) * vx + (wy - ay) * vy) / len2 } else { 0.0 };
                let t = t.clamp(0.0, 1.0);
                let qx = ax + vx * t;
                let qy = ay + vy * t;
                best = best.min((wx - qx).hypot(wy - qy));
            }
            let sd = best - thickness * 0.5;
            let cov = (0.5 - sd).clamp(0.0, 1.0);
            blend_pixel(frame, w, h, x, y, cov, color);
        }
    }
}

// ── 文字沿路径（接口预留，契约 §16.2 E；本 lane 不实现）──────────────────────

/// 文字沿路径的采样接口（排期最后；只定形状，不提供实现）。
pub trait TextPath {
    /// 参数 t∈[0,1] 处的路径点（帧像素坐标）；越界/未实现返回 `None`。
    fn point_at(&self, t: f32) -> Option<(f32, f32)>;
    /// 参数 t∈[0,1] 处的单位切向量；越界/未实现返回 `None`。
    fn tangent_at(&self, t: f32) -> Option<(f32, f32)>;
}

/// 未实现桩：所有采样返回 `None`，保留给接线前的类型占位（新代码用下面的具体实现）。
#[derive(Clone, Copy, Debug, Default)]
pub struct UnimplementedTextPath;

impl TextPath for UnimplementedTextPath {
    fn point_at(&self, _t: f32) -> Option<(f32, f32)> {
        None
    }
    fn tangent_at(&self, _t: f32) -> Option<(f32, f32)> {
        None
    }
}

/// 折线路径：按**弧长归一化**的参数 `t∈[0,1]` 采样，供曲线文字/沿路径动画使用。
/// 至少 2 个点且总长 > 0 才构造成功；重折点/零长段在累计长度里自动忽略。
#[derive(Clone, Debug)]
pub struct PolylineTextPath {
    points: Vec<(f32, f32)>,
    /// `cumulative[i]` = 从起点到 `points[i]` 的弧长；单调不减，末项 = 总长。
    cumulative: Vec<f32>,
    total: f32,
}

impl PolylineTextPath {
    pub fn new(points: &[(f32, f32)]) -> Option<Self> {
        if points.len() < 2 {
            return None;
        }
        let mut cumulative = Vec::with_capacity(points.len());
        cumulative.push(0.0f32);
        let mut acc = 0.0f32;
        for pair in points.windows(2) {
            let (x0, y0) = pair[0];
            let (x1, y1) = pair[1];
            acc += ((x1 - x0).powi(2) + (y1 - y0).powi(2)).sqrt();
            cumulative.push(acc);
        }
        if !(acc > 0.0) || !acc.is_finite() {
            return None;
        }
        Some(Self {
            points: points.to_vec(),
            cumulative,
            total: acc,
        })
    }

    pub fn total_length(&self) -> f32 {
        self.total
    }

    fn segment_at(&self, t: f32) -> Option<usize> {
        if !(0.0..=1.0).contains(&t) || !t.is_finite() {
            return None;
        }
        let target = t * self.total;
        // 二分找到 cumulative[i] <= target 的最大 i，段 = i（末点归最后一段）。
        let mut lo = 0usize;
        let mut hi = self.points.len() - 1;
        while lo + 1 < hi {
            let mid = (lo + hi) / 2;
            if self.cumulative[mid] <= target {
                lo = mid;
            } else {
                hi = mid;
            }
        }
        Some(lo)
    }
}

impl TextPath for PolylineTextPath {
    fn point_at(&self, t: f32) -> Option<(f32, f32)> {
        let i = self.segment_at(t)?;
        let (x0, y0) = self.points[i];
        let (x1, y1) = self.points[i + 1];
        let seg = self.cumulative[i + 1] - self.cumulative[i];
        if seg <= f32::EPSILON {
            return Some((x1, y1));
        }
        let u = ((t * self.total - self.cumulative[i]) / seg).clamp(0.0, 1.0);
        Some((x0 + (x1 - x0) * u, y0 + (y1 - y0) * u))
    }

    fn tangent_at(&self, t: f32) -> Option<(f32, f32)> {
        let i = self.segment_at(t)?;
        let (x0, y0) = self.points[i];
        let (x1, y1) = self.points[i + 1];
        let dx = x1 - x0;
        let dy = y1 - y0;
        let len = (dx * dx + dy * dy).sqrt();
        if len <= f32::EPSILON {
            // 零长段（重折点）：向后找第一条非零段，找不到则向前。
            for j in (i + 1)..self.points.len().saturating_sub(1) {
                let (ax, ay) = self.points[j];
                let (bx, by) = self.points[j + 1];
                let l = ((bx - ax).powi(2) + (by - ay).powi(2)).sqrt();
                if l > f32::EPSILON {
                    return Some(((bx - ax) / l, (by - ay) / l));
                }
            }
            return Some((1.0, 0.0));
        }
        Some((dx / len, dy / len))
    }
}

/// 椭圆弧路径：圆心 `(cx, cy)`、半径 `(rx, ry)`，从 `start_angle` 扫过 `sweep_angle`
///（弧度，正 = 屏幕坐标 y 向下时的顺时针）；`t∈[0,1]` 线性映射到角度。
#[derive(Clone, Copy, Debug)]
pub struct ArcTextPath {
    pub cx: f32,
    pub cy: f32,
    pub rx: f32,
    pub ry: f32,
    pub start_angle: f32,
    pub sweep_angle: f32,
}

impl ArcTextPath {
    pub fn new(cx: f32, cy: f32, rx: f32, ry: f32, start_angle: f32, sweep_angle: f32) -> Option<Self> {
        if rx.abs() <= f32::EPSILON
            || ry.abs() <= f32::EPSILON
            || sweep_angle.abs() <= f32::EPSILON
            || !sweep_angle.is_finite()
        {
            return None;
        }
        Some(Self {
            cx,
            cy,
            rx,
            ry,
            start_angle,
            sweep_angle,
        })
    }
}

impl TextPath for ArcTextPath {
    fn point_at(&self, t: f32) -> Option<(f32, f32)> {
        if !(0.0..=1.0).contains(&t) || !t.is_finite() {
            return None;
        }
        let a = self.start_angle + self.sweep_angle * t;
        Some((self.cx + self.rx * a.cos(), self.cy + self.ry * a.sin()))
    }

    fn tangent_at(&self, t: f32) -> Option<(f32, f32)> {
        if !(0.0..=1.0).contains(&t) || !t.is_finite() {
            return None;
        }
        let a = self.start_angle + self.sweep_angle * t;
        let sign = if self.sweep_angle >= 0.0 { 1.0 } else { -1.0 };
        let dx = -self.rx * a.sin() * sign;
        let dy = self.ry * a.cos() * sign;
        let len = (dx * dx + dy * dy).sqrt();
        if len <= f32::EPSILON {
            return None;
        }
        Some((dx / len, dy / len))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parse_style_record_reads_section_17_3_offsets() {
        let mut rec = [0u8; 64];
        rec[28..32].copy_from_slice(&((1u32 << 1) | (1 << 2) | (1 << 3)).to_le_bytes());
        rec[40] = 3;
        rec[41] = 5;
        rec[42] = -2i8 as u8;
        rec[43] = 4i8 as u8;
        rec[44..48].copy_from_slice(&0x1122_3344u32.to_le_bytes());
        rec[48..52].copy_from_slice(&0x5566_7788u32.to_le_bytes());
        let s = TextEffectStyle::parse_record(&rec).expect("64B 记录");
        assert_eq!(s.outline_px, 3);
        assert_eq!(s.glow_px, 5);
        assert_eq!(s.shadow_dx, -2);
        assert_eq!(s.shadow_dy, 4);
        assert_eq!(s.outline_color, 0x1122_3344);
        assert_eq!(s.shadow_color, 0x5566_7788);
        assert!(s.has_underline() && s.has_strikeout() && s.has_overline());
        assert!(!s.is_empty());
        assert!(TextEffectStyle::parse_record(&[0u8; 40]).is_none());
    }

    #[test]
    fn zero_effects_byte_identical_to_colorize() {
        let mask = [255u8, 128, 0, 64];
        let style = TextEffectStyle::default();
        let frame = composite_glyph_effects(&mask, 4, 1, &style, 0xFF_FF_00_00, &[]);
        let baseline = colorize_mask(&mask, 4, 1, 0xFF_FF_00_00);
        assert_eq!(frame.w, 4);
        assert_eq!(frame.h, 1);
        assert_eq!(frame.rgba, baseline, "零效果必须与纯色化逐字节相同");
    }

    fn block_mask() -> Vec<u8> {
        let mut mask = vec![0u8; 100];
        for y in 2..8 {
            for x in 2..8 {
                mask[y * 10 + x] = 255;
            }
        }
        mask
    }

    #[test]
    fn outline_and_glow_produce_colored_layers() {
        let mask = block_mask();
        let style = TextEffectStyle {
            outline_px: 1,
            glow_px: 2,
            outline_color: 0xFF_00_FF_00,
            ..Default::default()
        };
        let frame = composite_glyph_effects(&mask, 10, 10, &style, 0xFF_FF_FF_FF, &[]);
        assert!(frame.w > 10 && frame.h > 10, "外扩画布");
        let has_green = frame
            .rgba
            .as_chunks::<4>()
            .0
            .iter()
            .any(|p| p[1] > 0 && p[0] == 0);
        assert!(has_green, "描边/发光色应出现");
    }

    #[test]
    fn shadow_shifts_silhouette_right_down() {
        let mask = block_mask();
        let style = TextEffectStyle {
            shadow_dx: 2,
            shadow_dy: 1,
            shadow_color: 0xFF_00_00_00,
            ..Default::default()
        };
        let frame = composite_glyph_effects(&mask, 10, 10, &style, 0xFF_FF_FF_FF, &[]);
        // 本体放置在 (3,3)，右缘约 x=10；投影 dx=2 应延伸到 x≥12。
        let max_x = frame
            .rgba
            .as_chunks::<4>()
            .0
            .iter()
            .enumerate()
            .filter(|(_, p)| p[3] > 0)
            .map(|(i, _)| (i % frame.w as usize) as i32)
            .max()
            .unwrap_or(0);
        assert!(max_x >= 12, "投影应延伸到本体右缘之外: max_x={max_x}");
        let has_dark = frame
            .rgba
            .as_chunks::<4>()
            .0
            .iter()
            .any(|p| p[3] > 0 && p[0] == 0 && p[1] == 0 && p[2] == 0);
        assert!(has_dark, "投影黑色应出现");
    }

    #[test]
    fn decor_bands_draw_solid_dash_wave_dot() {
        let mut frame = EffectFrame { w: 40, h: 20, rgba: vec![0u8; 40 * 20 * 4] };
        let bands = [
            DecorBand::solid(2.0, 4.0, 20.0, 2.0, 0xFF_FF_00_00),
            DecorBand { x: 2.0, y: 8.0, w: 30.0, thickness: 2.0, kind: DecorKind::Dashed, color: 0xFF_00_FF_00, dash_on: 3.0, dash_off: 3.0, ..Default::default() },
            DecorBand { x: 2.0, y: 14.0, w: 30.0, thickness: 2.0, kind: DecorKind::Wavy, color: 0xFF_00_00_FF, wave_amp: 2.0, wave_len: 6.0, ..Default::default() },
            DecorBand { x: 20.0, y: 18.0, w: 0.0, thickness: 4.0, kind: DecorKind::EmphasisDot, color: 0xFF_FF_FF_00, ..Default::default() },
        ];
        for b in &bands {
            draw_decor_band(&mut frame.rgba, frame.w as usize, frame.h as usize, b);
        }
        let painted = frame
            .rgba
            .as_chunks::<4>()
            .0
            .iter()
            .filter(|p| p[3] > 0)
            .count();
        assert!(painted > 20, "装饰应画出像素: {painted}");
        // 虚线间隔处存在透明列（y=8 行带内）。
        let row_y = 8usize;
        let any_gap = (2..32).any(|x| frame.rgba[(row_y * 40 + x) * 4 + 3] == 0);
        assert!(any_gap, "虚线应有间隔");
    }

    #[test]
    fn polyline_text_path_samples_by_arc_length() {
        let p = PolylineTextPath::new(&[(0.0, 0.0), (10.0, 0.0), (10.0, 10.0)]).unwrap();
        assert_eq!(p.total_length(), 20.0);
        assert_eq!(p.point_at(0.0), Some((0.0, 0.0)));
        assert_eq!(p.point_at(0.25), Some((5.0, 0.0)));
        assert_eq!(p.point_at(0.5), Some((10.0, 0.0)));
        assert_eq!(p.point_at(0.75), Some((10.0, 5.0)));
        assert_eq!(p.point_at(1.0), Some((10.0, 10.0)));
        assert_eq!(p.tangent_at(0.25), Some((1.0, 0.0)));
        assert_eq!(p.tangent_at(0.75), Some((0.0, 1.0)));
        assert!(p.point_at(-0.01).is_none());
        assert!(p.point_at(1.01).is_none());
        assert!(PolylineTextPath::new(&[(1.0, 1.0), (1.0, 1.0)]).is_none(), "零长路径无效");
    }

    #[test]
    fn arc_text_path_samples_point_and_tangent() {
        let p = ArcTextPath::new(0.0, 0.0, 10.0, 10.0, 0.0, std::f32::consts::FRAC_PI_2).unwrap();
        let (x0, y0) = p.point_at(0.0).unwrap();
        assert!((x0 - 10.0).abs() < 1e-5 && y0.abs() < 1e-5);
        let (x1, y1) = p.point_at(1.0).unwrap();
        assert!(x1.abs() < 1e-4 && (y1 - 10.0).abs() < 1e-4, "终点在 (0,10): ({x1},{y1})");
        let (tx, ty) = p.tangent_at(0.0).unwrap();
        assert!(tx.abs() < 1e-5 && (ty - 1.0).abs() < 1e-5, "起点切向 (0,1): ({tx},{ty})");
        let (tx1, ty1) = p.tangent_at(1.0).unwrap();
        assert!((tx1 + 1.0).abs() < 1e-4 && ty1.abs() < 1e-4, "终点切向 (-1,0): ({tx1},{ty1})");
        assert!(p.point_at(2.0).is_none());
        assert!(ArcTextPath::new(0.0, 0.0, 0.0, 10.0, 0.0, 1.0).is_none());
    }

    #[test]
    fn text_path_interface_only_stub() {
        let p = UnimplementedTextPath;
        assert!(p.point_at(0.5).is_none());
        assert!(p.tangent_at(0.5).is_none());
    }

    #[test]
    fn premultiply_helper() {
        let mut px = [255u8, 128, 0, 128];
        premultiply_rgba(&mut px);
        assert_eq!(px, [128, 64, 0, 128]);
    }
}
