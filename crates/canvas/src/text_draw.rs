//! CONVERGE S1：FrameIR v4 文本段 → cosmic-text 整形/断行 + swash R8 光栅 → 既有图集与实例缓冲。
//!
//! 边界：
//! - 字形光栅只此一份（Rust）；Kotlin 只发字符串与样式。
//! - 文本段是内容语义：盒、颜色、对齐、断行标志、圆角裁剪都从帧里读。
//! - 效果（描边/发光/投影）真实渲染：复用字形图集 R8 覆盖层，按「投影 → 发光层（外→内，
//!   alpha 递减）→ 外扩描边 → 填充」顺序发射；外扩掩码来自 `TextEngine::dilated_raster`，
//!   半径上界饱和到 [`MAX_EFFECT_RADIUS`]（64 px）。
//! - `effect_runs` 统计带效果字段的文本 run 数；`effect_fallbacks` 只统计真实退化
//!   （半径超限截断、效果掩码零尺寸、效果图集耗尽被跳过），正常效果渲染不计退化。
//! - 文本几何（每 run 的 bounds）回传给 Kotlin 做自由排版命中；控制台半角格列命中不在此处。

use frame_ir::{mode as gmode, text_style_flags, AtlasFormat, Frame, TextRun, TextStyle};
use crate::text_engine::MAX_EFFECT_RADIUS;
use crate::{push_inst, Canvas, InstSpec, Run, Slot};

const STYLE_ITALIC: u32 = 1 << 0;
const STYLE_WRAP: u16 = 1 << 0;

/// 一条文本 run 的几何回传（逻辑画布坐标）。
#[derive(Clone, Copy, Debug, Default, PartialEq)]
pub struct TextRunGeometry {
    pub run_index: u32,
    pub bounds: [f32; 4],
    pub lines: u32,
}

/// 一次 v4 文本提交的诊断读数。
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub(crate) struct TextDrawReport {
    pub runs: u32,
    pub glyphs: u32,
    pub uploaded: u32,
    pub no_font: bool,
    pub effect_fallbacks: u32,
    /// 带效果字段（描边/发光/投影）的 run 次数。
    pub effect_runs: u32,
}

fn glyph_atlas_id(
    font_id: u32,
    glyph_id: u16,
    size_px: f32,
    weight: u16,
    rotated: bool,
    italic: bool,
    x_bin: u8,
    y_bin: u8,
    flags: u32,
) -> u64 {
    use std::collections::hash_map::DefaultHasher;
    use std::hash::{Hash, Hasher};
    let mut h = DefaultHasher::new();
    font_id.hash(&mut h);
    glyph_id.hash(&mut h);
    size_px.to_bits().hash(&mut h);
    weight.hash(&mut h);
    rotated.hash(&mut h);
    italic.hash(&mut h);
    x_bin.hash(&mut h);
    y_bin.hash(&mut h);
    flags.hash(&mut h);
    h.finish()
}

fn style_has_effects(s: &TextStyle) -> bool {
    s.outline_px > 0 || s.glow_px > 0 || s.shadow_dx != 0 || s.shadow_dy != 0
}

/// 记录一次真实退化的效果层（不是「带效果字段的 run」计数）。
fn note_effect_fallback(report: &mut TextDrawReport) {
    report.effect_fallbacks = report.effect_fallbacks.saturating_add(1);
}

/// 发光多层近似：`(半径分子 / 3, 该层不透明度)`，从外到内（半径递减、alpha 递增）。
/// 发光半径 `G` 时三层半径 = `ceil(G*3/3) = G`、`ceil(G*2/3)`、`ceil(G*1/3)`。
const GLOW_LAYERS: [(u32, f32); 3] = [(3, 0.15), (2, 0.30), (1, 0.50)];

/// 效果掩码的图集键：在同一字形的基础键上混入外扩半径，与基础填充/阴影槽位分开。
fn effect_atlas_id(base_gid: u64, radius: u16) -> u64 {
    use std::collections::hash_map::DefaultHasher;
    use std::hash::{Hash, Hasher};
    let mut h = DefaultHasher::new();
    base_gid.hash(&mut h);
    radius.hash(&mut h);
    h.finish()
}

/// 按比例缩放颜色 alpha（ARGB 直通 alpha），用于发光层的多层递减。
fn scale_color_alpha(color: u32, factor: f32) -> u32 {
    let a = ((color >> 24) & 0xFF) as f32;
    let scaled = (a * factor).round().clamp(0.0, 255.0) as u32;
    (color & 0x00FF_FFFF) | (scaled << 24)
}

impl Canvas {
    /// 发射一个 R8 覆盖层实例（字形填充 / 投影副本 / 描边 / 发光层共用）：
    /// 图集按 `gid` 缓存（首帧新条目计入 `report.uploaded`），同页实例续写当前纹理 run。
    /// 返回是否真的发射（图集满导致 insert 失败时为 false）。
    #[allow(clippy::too_many_arguments)]
    fn emit_coverage_layer(
        &mut self,
        gid: u64,
        rect: [f32; 4],
        width: u32,
        height: u32,
        data: &[u8],
        color: u32,
        run: &TextRun,
        alpha: f32,
        additive: bool,
        premul: bool,
        inst_idx: &mut u32,
        cur_slot: &mut Option<Slot>,
        report: &mut TextDrawReport,
    ) -> bool {
        let fresh = !self.atlas.contains(gid);
        let Some((page, atlas_rect)) = self.atlas.insert(
            &self.device,
            &self.queue,
            gid,
            width,
            height,
            AtlasFormat::R8,
            data,
        ) else {
            return false;
        };
        let (u0, v0, u1, v1) = self.atlas.uv(&atlas_rect);
        let inst = InstSpec::new(rect, [u0, v0, u1, v1], color, gmode::COVERAGE)
            .clip(&run.clip)
            .group(alpha, additive, premul);
        push_inst(&mut self.scratch, inst);
        let slot = Slot::Atlas { page, linear: false };
        if *cur_slot == Some(slot) {
            if let Some(last) = self.runs.last_mut() {
                last.end = *inst_idx + 1;
            }
        } else {
            self.runs.push(Run {
                slot,
                start: *inst_idx,
                end: *inst_idx + 1,
            });
            *cur_slot = Some(slot);
        }
        *inst_idx += 1;
        if fresh {
            report.uploaded += 1;
        }
        true
    }

    /// 命令流未引用的旧 v4 run 兜底：命令流之后按 run 序补画（行为与兼容旧帧一致）。
    ///
    /// 返回诊断读数与按 run 序排列的几何；被命令流 TEXT 引用的 run 由 [`Self::emit_text_run`]
    /// 在画笔序位置发射，不在这里重复。
    pub(crate) fn emit_v4_text(
        &mut self,
        frame: &Frame,
        referenced: &[bool],
    ) -> (TextDrawReport, Vec<TextRunGeometry>) {
        let mut report = TextDrawReport::default();
        let n_runs = frame.text_run_count();
        let mut inst_idx = u32::try_from(self.scratch.len() / 24).unwrap_or(u32::MAX);
        let mut cur_slot: Option<Slot> = self.runs.last().map(|r| r.slot);
        let mut geometries = Vec::with_capacity(n_runs);

        for ri in 0..n_runs {
            if referenced.get(ri).copied().unwrap_or(false) {
                continue;
            }
            let geom = self.emit_text_run(
                frame,
                ri,
                1.0,
                false,
                false,
                &mut inst_idx,
                &mut cur_slot,
                &mut report,
            );
            geometries.push(geom);
        }

        self.last_text_geometry = geometries.clone();
        (report, geometries)
    }

    /// 发射单条 run 的字形实例。命令流 TEXT 引用点按画笔序调用；组不透明度/加色/预乘
    /// 随实例继承（与 quad/rect 同口径）。
    #[allow(clippy::too_many_arguments)]
    pub(crate) fn emit_text_run(
        &mut self,
        frame: &Frame,
        ri: usize,
        alpha: f32,
        additive: bool,
        premul: bool,
        inst_idx: &mut u32,
        cur_slot: &mut Option<Slot>,
        report: &mut TextDrawReport,
    ) -> TextRunGeometry {
        let run: TextRun = frame.text_run(ri);
        let style = frame.text_style(run.style_id as usize);
        let text = frame.text_string(run);
        let size_px = style.size_q as f32 / 16.0;
        let effect = style_has_effects(&style);
        if effect {
            report.effect_runs += 1;
            self.text_engine.effect_runs += 1;
        }
        let fallback_before = report.effect_fallbacks;
        let outline_r = u32::from(style.outline_px).min(MAX_EFFECT_RADIUS);
        let glow_r = u32::from(style.glow_px).min(MAX_EFFECT_RADIUS);
        let shadow_dx = style.shadow_dx as f32;
        let shadow_dy = style.shadow_dy as f32;
        let has_shadow = shadow_dx != 0.0 || shadow_dy != 0.0;

        let spec = crate::text_engine::RunSpec {
            text,
            box_: run.box_,
            font_id: style.font_id,
            size_px,
            weight: style.weight,
            italic: style.flags & STYLE_ITALIC != 0,
            letter_spacing: style.letter_spacing_q as f32 / 16.0,
            line_height: (style.line_height_q > 0)
                .then(|| style.line_height_q as f32 / 16.0),
            wrap: run.flags & STYLE_WRAP != 0,
            align: style.align,
            max_lines: (style.max_lines > 0).then_some(u32::from(style.max_lines)),
            vertical: style.flags & text_style_flags::VERTICAL != 0,
        };
        let layout = match self.text_engine.layout(&spec) {
            Ok(l) => l,
            Err(_) => {
                report.no_font = true;
                return TextRunGeometry {
                    run_index: ri as u32,
                    bounds: [0.0; 4],
                    lines: 0,
                };
            }
        };
        let has_visible_glyph = layout
            .glyphs
            .iter()
            .any(|g| g.raster.width > 0 && g.raster.height > 0);
        // 半径超限后饱和到 64 px 属于真实退化；透明描边/发光本来就不发射，不计退化。
        if has_visible_glyph
            && u32::from(style.outline_px) > MAX_EFFECT_RADIUS
            && style.outline_color >> 24 != 0
        {
            note_effect_fallback(report);
        }
        let glow_color = if style.outline_color >> 24 != 0 {
            style.outline_color
        } else {
            run.color_argb
        };
        if has_visible_glyph
            && u32::from(style.glow_px) > MAX_EFFECT_RADIUS
            && glow_color >> 24 != 0
        {
            note_effect_fallback(report);
        }

        for g in &layout.glyphs {
            // 直接用排版阶段实际取到的那张光栅。按 (font,glyph,size,weight) 回查会把
            // 同一字形的不同亚像素分箱混在一起（HashMap 序不定），重放 sha 必漂。
            let raster = &g.raster;
            if raster.width == 0 || raster.height == 0 {
                continue;
            }
            let gid = glyph_atlas_id(
                g.font_id, g.glyph_id, g.size_px, g.weight, g.rotated, g.italic, g.x_bin, g.y_bin,
                g.flags,
            );

            // 1) 投影：偏移副本先画（复用本字形覆盖掩码，不新增图集条目；负偏移合法）。
            //    颜色 alpha 为 0 时与 `effects.rs` 同口径退化为不透明黑。
            if has_shadow {
                let shadow_color = if style.shadow_color >> 24 != 0 {
                    style.shadow_color
                } else {
                    0xFF00_0000
                };
                if !self.emit_coverage_layer(
                    gid,
                    [
                        g.x + shadow_dx,
                        g.y + shadow_dy,
                        raster.width as f32,
                        raster.height as f32,
                    ],
                    raster.width,
                    raster.height,
                    &raster.data,
                    shadow_color,
                    &run,
                    alpha,
                    additive,
                    premul,
                    inst_idx,
                    cur_slot,
                    report,
                ) {
                    note_effect_fallback(report);
                }
            }

            // 2) 发光：多层外扩，从外到内半径递减、alpha 递增（≈ 柔边光晕）。
            //    颜色取 `outline_color`（FrameIR §17.3 无独立 glow_color）；其 alpha 为 0 时用本体色。
            if glow_r > 0 {
                for &(num, layer_alpha) in &GLOW_LAYERS {
                    let r = (glow_r * num + 2) / 3; // ceil(glow_r * num / 3)
                    let color = scale_color_alpha(glow_color, layer_alpha);
                    if color >> 24 == 0 {
                        continue;
                    }
                    let mask = self.text_engine.dilated_raster(g, r);
                    if mask.width == 0 || mask.height == 0 {
                        note_effect_fallback(report);
                        continue;
                    }
                    let layer_gid = effect_atlas_id(gid, r as u16);
                    if !self.emit_coverage_layer(
                        layer_gid,
                        [
                            g.x - r as f32,
                            g.y - r as f32,
                            mask.width as f32,
                            mask.height as f32,
                        ],
                        mask.width,
                        mask.height,
                        &mask.data,
                        color,
                        &run,
                        alpha,
                        additive,
                        premul,
                        inst_idx,
                        cur_slot,
                        report,
                    ) {
                        note_effect_fallback(report);
                    }
                }
            }

            // 3) 描边：外扩 outline_px 的掩码先画，填充层随后盖住内部 → 外侧描边。
            if outline_r > 0 && style.outline_color >> 24 != 0 {
                let mask = self.text_engine.dilated_raster(g, outline_r);
                if mask.width != 0 && mask.height != 0 {
                    let layer_gid = effect_atlas_id(gid, outline_r as u16);
                    if !self.emit_coverage_layer(
                        layer_gid,
                        [
                            g.x - outline_r as f32,
                            g.y - outline_r as f32,
                            mask.width as f32,
                            mask.height as f32,
                        ],
                        mask.width,
                        mask.height,
                        &mask.data,
                        style.outline_color,
                        &run,
                        alpha,
                        additive,
                        premul,
                        inst_idx,
                        cur_slot,
                        report,
                    ) {
                        note_effect_fallback(report);
                    }
                } else {
                    note_effect_fallback(report);
                }
            }

            // 4) 填充本体（垫在所有效果层之上）。
            if self.emit_coverage_layer(
                gid,
                [g.x, g.y, raster.width as f32, raster.height as f32],
                raster.width,
                raster.height,
                &raster.data,
                run.color_argb,
                &run,
                alpha,
                additive,
                premul,
                inst_idx,
                cur_slot,
                report,
            ) {
                report.glyphs += 1;
            }
        }
        report.runs += 1;
        self.text_engine.effect_fallbacks = self
            .text_engine
            .effect_fallbacks
            .saturating_add(report.effect_fallbacks.saturating_sub(fallback_before));

        TextRunGeometry {
            run_index: ri as u32,
            bounds: layout.bounds,
            lines: layout.lines,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::{effect_atlas_id, glyph_atlas_id, scale_color_alpha};

    /// 同一字形只要亚像素分箱 / 斜体 / flags 不同，图集键必须不同：
    /// 撞槽位时后到的光栅会直接命中旧条目（不上传），屏幕上就会画成别的分箱/直立体。
    #[test]
    fn glyph_atlas_id_separates_subpixel_bins_italic_and_flags() {
        let base = glyph_atlas_id(7, 42, 24.0, 400, false, false, 0, 0, 0);
        assert_eq!(
            base,
            glyph_atlas_id(7, 42, 24.0, 400, false, false, 0, 0, 0),
            "同输入必须稳定"
        );
        for (name, got) in [
            (
                "x_bin",
                glyph_atlas_id(7, 42, 24.0, 400, false, false, 2, 0, 0),
            ),
            (
                "y_bin",
                glyph_atlas_id(7, 42, 24.0, 400, false, false, 0, 3, 0),
            ),
            (
                "italic",
                glyph_atlas_id(7, 42, 24.0, 400, false, true, 0, 0, 0),
            ),
            (
                "flags",
                glyph_atlas_id(7, 42, 24.0, 400, false, false, 0, 0, 1),
            ),
            (
                "rotated",
                glyph_atlas_id(7, 42, 24.0, 400, true, false, 0, 0, 0),
            ),
            (
                "weight",
                glyph_atlas_id(7, 42, 24.0, 700, false, false, 0, 0, 0),
            ),
            (
                "glyph",
                glyph_atlas_id(7, 43, 24.0, 400, false, false, 0, 0, 0),
            ),
        ] {
        assert_ne!(base, got, "{name} 必须改变图集键");
        }
    }

    #[test]
    fn effect_atlas_id_separates_radius_from_fill_slot() {
        let base = glyph_atlas_id(7, 42, 24.0, 400, false, false, 0, 0, 0);
        assert_eq!(effect_atlas_id(base, 3), effect_atlas_id(base, 3));
        assert_ne!(effect_atlas_id(base, 3), base);
        assert_ne!(effect_atlas_id(base, 3), effect_atlas_id(base, 4));
        assert_eq!(scale_color_alpha(0xFF00_FF00, 0.5), 0x8000_FF00);
        assert_eq!(scale_color_alpha(0x0000_FF00, 0.5) >> 24, 0);
        // 0 倍 → 全透明；>1 倍饱和到 0xFF。
        assert_eq!(scale_color_alpha(0x8000_FF00, 0.0), 0x0000_FF00);
        assert_eq!(scale_color_alpha(0x8000_FF00, 4.0), 0xFF00_FF00);
    }
}
