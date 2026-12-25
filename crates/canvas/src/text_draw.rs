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

use frame_ir::{mode as gmode, text_style_flags, AtlasFormat, Clip, Frame, TextRun, TextStyle};
use std::borrow::Cow;
use crate::text_engine::{LineRuleMetrics, MAX_EFFECT_RADIUS};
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
    lcd: bool,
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
    lcd.hash(&mut h);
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
        clip: &Clip,
        alpha: f32,
        additive: bool,
        premul: bool,
        inst_idx: &mut u32,
        cur_slot: &mut Option<Slot>,
        report: &mut TextDrawReport,
    ) -> bool {
        let fresh = !self.atlas.contains(gid);
        let Some((page, atlas_rect)) = self.atlas.insert(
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
            .clip(clip)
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
                lcd: None,
            });
            *cur_slot = Some(slot);
        }
        *inst_idx += 1;
        if fresh {
            report.uploaded += 1;
        }
        true
    }

    /// 发射彩色字形（RGBA 直通 alpha）实例：保留字形自带颜色，不乘 run 颜色。
    /// 仅投影/描边/发光等基于覆盖掩码的效果跳过（彩色 COLR/emoji 无单通道掩码）。
    #[allow(clippy::too_many_arguments)]
    fn emit_color_glyph_layer(
        &mut self,
        gid: u64,
        rect: [f32; 4],
        width: u32,
        height: u32,
        data: &[u8],
        clip: &Clip,
        alpha: f32,
        additive: bool,
        premul: bool,
        inst_idx: &mut u32,
        cur_slot: &mut Option<Slot>,
        report: &mut TextDrawReport,
    ) -> bool {
        let need = width as usize * height as usize * 4;
        if data.len() < need {
            return false;
        }
        let fresh = !self.atlas.contains(gid);
        let Some((page, atlas_rect)) = self.atlas.insert(
            gid,
            width,
            height,
            AtlasFormat::Rgba8,
            &data[..need],
        ) else {
            return false;
        };
        let (u0, v0, u1, v1) = self.atlas.uv(&atlas_rect);
        let inst = InstSpec::new(rect, [u0, v0, u1, v1], 0xFFFF_FFFF, gmode::COLOR_GLYPH)
            .clip(clip)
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
                lcd: None,
            });
            *cur_slot = Some(slot);
        }
        *inst_idx += 1;
        if fresh {
            report.uploaded += 1;
        }
        true
    }

    /// 发射 LCD RGB 亚像素字形实例：图集三通道是 R/G/B 子像素覆盖率。
    /// 同槽同文字 RGB 的连续字形合并为同一 run；记录文字 RGB 供管线 `set_blend_constant`。
    #[allow(clippy::too_many_arguments)]
    fn emit_lcd_glyph_layer(
        &mut self,
        gid: u64,
        rect: [f32; 4],
        width: u32,
        height: u32,
        data: &[u8],
        color: u32,
        clip: &Clip,
        alpha: f32,
        inst_idx: &mut u32,
        cur_slot: &mut Option<Slot>,
        report: &mut TextDrawReport,
    ) -> bool {
        let need = width as usize * height as usize * 3;
        if data.len() < need {
            return false;
        }
        let fresh = !self.atlas.contains(gid);
        let Some((page, atlas_rect)) =
            self.atlas
                .insert(gid, width, height, AtlasFormat::Subpixel, &data[..need])
        else {
            return false;
        };
        let (u0, v0, u1, v1) = self.atlas.uv(&atlas_rect);
        let inst = InstSpec::new(rect, [u0, v0, u1, v1], color, gmode::LCD_GLYPH)
            .clip(clip)
            .group(alpha, false, false);
        push_inst(&mut self.scratch, inst);
        let slot = Slot::Atlas { page, linear: false };
        let rgb = color & 0x00FF_FFFF;
        let merged = match self.runs.last_mut() {
            Some(last) if last.slot == slot && last.lcd == Some(rgb) => {
                last.end = *inst_idx + 1;
                true
            }
            _ => false,
        };
        if !merged {
            self.runs.push(Run {
                slot,
                start: *inst_idx,
                end: *inst_idx + 1,
                lcd: Some(rgb),
            });
        }
        // LCD 段走独立管线，后续普通/实心实例不得续写进来。
        *cur_slot = None;
        *inst_idx += 1;
        if fresh {
            report.uploaded += 1;
        }
        true
    }

    /// 发射文本实心装饰线（下划线/删除线）：始终走普通管线，必要时另起一段普通 run。
    #[allow(clippy::too_many_arguments)]
    fn emit_text_solid(
        &mut self,
        rect: [f32; 4],
        color: u32,
        clip: &Clip,
        alpha: f32,
        additive: bool,
        premul: bool,
        inst_idx: &mut u32,
        cur_slot: &mut Option<Slot>,
    ) {
        let inst = InstSpec::new(rect, [0.0, 0.0, 0.0, 0.0], color, gmode::SOLID)
            .clip(clip)
            .group(alpha, additive, premul);
        push_inst(&mut self.scratch, inst);
        let extend_normal = self
            .runs
            .last()
            .is_some_and(|r| r.lcd.is_none() && *cur_slot == Some(r.slot));
        if extend_normal {
            if let Some(last) = self.runs.last_mut() {
                last.end = *inst_idx + 1;
            }
        } else {
            let slot = self
                .runs
                .last()
                .map(|r| r.slot)
                .unwrap_or(Slot::Atlas { page: 0, linear: false });
            self.runs.push(Run {
                slot,
                start: *inst_idx,
                end: *inst_idx + 1,
                lcd: None,
            });
            *cur_slot = Some(slot);
        }
        *inst_idx += 1;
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
        // 行盒裁剪：字形/效果一旦超出本条 run 的盒（纵向溢出到下行、横向越出段盒），
        // 在片元层裁掉，不侵占下一行的命中/绘制区。盒宽/高 ≤0 时裁剪盒失活（等价不裁），
        // 再与帧显式携带的 run.clip 求交，取更紧的一侧。
        let row_box = Clip::rect(
            run.box_[0],
            run.box_[1],
            run.box_[0] + run.box_[2],
            run.box_[1] + run.box_[3],
        );
        let eff_clip = row_box.intersect(run.clip);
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
        // bit1 尾段：逐格目标前进宽（码点序与本 run 文本一致）；缺省 = 自然排版路径。
        let cell_advances = frame.text_advances(ri);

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
            wrap: if run.flags & STYLE_WRAP == 0 {
                2
            } else {
                style.wrap.min(2)
            },
            align: if style.flags & text_style_flags::JUSTIFY != 0 {
                3
            } else {
                style.align.min(3)
            },
            max_lines: (style.max_lines > 0).then_some(u32::from(style.max_lines)),
            ellipsis: style.flags & text_style_flags::ELLIPSIS != 0,
            balance: style.flags & text_style_flags::BALANCE != 0,
            pretty: style.flags & text_style_flags::PRETTY != 0,
            rtl: style.flags & text_style_flags::RTL != 0,
            first_indent: style.first_indent_q as f32 / 16.0,
            hanging_indent: style.hanging_indent_q as f32 / 16.0,
            tab_stop: style.tab_stop_q as f32 / 16.0,
            features_on: style.features_on,
            features_off: style.features_off,
            vertical: style.flags & text_style_flags::VERTICAL != 0,
            fit_box: style.extra & frame_ir::text_style_extra::FIT_BOX != 0,
            lcd_subpixel: style.extra & frame_ir::text_style_extra::LCD_SUBPIXEL != 0,
            cell_advances_px: cell_advances.map(Cow::Borrowed),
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
        // 单字形横向贴合（旧 Canvas `textScaleX = advance*halfCell / measured`）：以盒左沿为
        // 锚点把覆盖图横向缩到 `box.w`；普通 run 的 scale 恒为 1（输出逐字节不变）。
        // 格位模式（`cell_advances_px` 非空）不再整盒拉伸：压缩只发生在单字形局部 scale_x。
        // CAP-50：排版输出相对盒左上角，发射时统一加回 `run.box_[0]/box_[1]` 原点。
        let origin_x = run.box_[0];
        let origin_y = run.box_[1];
        let fit_scale = if spec.fit_box
            && cell_advances.is_none()
            && run.box_[2] > 0.0
            && layout.bounds[2] > 0.0
        {
            run.box_[2] / layout.bounds[2]
        } else {
            1.0
        };
        let sx = |x: f32| origin_x + x * fit_scale;
        let sy = |y: f32| origin_y + y;
        let sw = |w: f32| w * fit_scale;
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
                g.font_id,
                g.glyph_id,
                g.size_px,
                g.weight,
                g.rotated,
                g.italic,
                g.x_bin,
                g.y_bin,
                g.flags,
                raster.subpixel,
            );
            // 覆盖掩码（投影/描边/发光/加色/预乘组）与 LCD 三通道图集分槽：
            // 同一字形在同一帧里可能同时以两种格式入图集，共用键会导致第二次 insert 失败。
            let cov_gid = if raster.subpixel {
                glyph_atlas_id(
                    g.font_id,
                    g.glyph_id,
                    g.size_px,
                    g.weight,
                    g.rotated,
                    g.italic,
                    g.x_bin,
                    g.y_bin,
                    g.flags,
                    false,
                )
            } else {
                gid
            };

            // 彩色字形（COLR/emoji）：RGBA 直通 alpha 原样上屏；覆盖掩码类效果（投影/描边/
            // 发光/粗体叠画）对彩色图无定义，跳过。单色字形继续走下面的覆盖度路径。
            if raster.color {
                if !self.emit_color_glyph_layer(
                    gid,
                    [sx(g.x), sy(g.y), sw(raster.width as f32 * g.scale_x), raster.height as f32],
                    raster.width,
                    raster.height,
                    &raster.data,
                    &eff_clip,
                    alpha,
                    additive,
                    premul,
                    inst_idx,
                    cur_slot,
                    report,
                ) {
                    note_effect_fallback(report);
                }
                continue;
            }

            // LCD 填充走独立管线（仅普通组）；效果层/加色/预乘组仍用灰度覆盖度。
            // CAP-52：粗体（weight >= 600）改用四向膨胀掩码（对称增厚、重心不右移），
            // 不再向右偏移重画一份实例；LCD 粗体退化为灰度膨胀掩码单次填充。
            let bold_r = if style.weight >= 600 {
                ((size_px / 24.0).round() as u32).max(1)
            } else {
                0
            };
            let bold_mask = (bold_r > 0 && !raster.color)
                .then(|| self.text_engine.dilated_raster(g, bold_r));
            let use_lcd = raster.subpixel && !additive && !premul && bold_mask.is_none();
            let needs_coverage = (raster.subpixel
                && (!use_lcd
                    || has_shadow
                    || glow_r > 0
                    || (outline_r > 0 && style.outline_color >> 24 != 0)))
                || bold_mask.is_some();
            let coverage = needs_coverage.then(|| self.text_engine.coverage_for(g));
            let cov = coverage.as_deref().unwrap_or(raster);

            // 1) 投影：偏移副本先画（复用本字形覆盖掩码，不新增图集条目；负偏移合法）。
            //    颜色 alpha 为 0 时与 `effects.rs` 同口径退化为不透明黑。
            if has_shadow {
                let shadow_color = if style.shadow_color >> 24 != 0 {
                    style.shadow_color
                } else {
                    0xFF00_0000
                };
                if !self.emit_coverage_layer(
                    cov_gid,
                    [
                        sx(g.x) + shadow_dx,
                        sy(g.y) + shadow_dy,
                        sw(cov.width as f32),
                        cov.height as f32,
                    ],
                    cov.width,
                    cov.height,
                    &cov.data,
                    shadow_color,
                    &eff_clip,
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
                    let layer_gid = effect_atlas_id(cov_gid, r as u16);
                    if !self.emit_coverage_layer(
                        layer_gid,
                        [
                            sx(g.x - r as f32),
                            sy(g.y) - r as f32,
                            sw(mask.width as f32),
                            mask.height as f32,
                        ],
                        mask.width,
                        mask.height,
                        &mask.data,
                        color,
                        &eff_clip,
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
                    let layer_gid = effect_atlas_id(cov_gid, outline_r as u16);
                    if !self.emit_coverage_layer(
                        layer_gid,
                        [
                            sx(g.x - outline_r as f32),
                            sy(g.y) - outline_r as f32,
                            sw(mask.width as f32),
                            mask.height as f32,
                        ],
                        mask.width,
                        mask.height,
                        &mask.data,
                        style.outline_color,
                        &eff_clip,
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

            // 4) 填充本体（垫在所有效果层之上）：LCD 模式逐通道混合，其余走灰度覆盖度。
            //    粗体用膨胀掩码一次性填充（掩码四周各扩 bold_r，落点左上外移同量）。
            let fill_rect = if let Some(m) = bold_mask.as_deref() {
                let r = bold_r as f32;
                [sx(g.x - r), sy(g.y) - r, sw(m.width as f32), m.height as f32]
            } else {
                [sx(g.x), sy(g.y), sw(raster.width as f32 * g.scale_x), raster.height as f32]
            };
            let filled = if use_lcd {
                self.emit_lcd_glyph_layer(
                    gid,
                    fill_rect,
                    raster.width,
                    raster.height,
                    &raster.data,
                    run.color_argb,
                    &eff_clip,
                    alpha,
                    inst_idx,
                    cur_slot,
                    report,
                )
            } else if let Some(m) = bold_mask.as_deref() {
                // 与描边/发光一样走效果槽位（避免与普通填充的 `cov_gid` 撞槽）。
                let layer_gid = effect_atlas_id(cov_gid, 0x8000 | bold_r as u16);
                self.emit_coverage_layer(
                    layer_gid,
                    fill_rect,
                    m.width,
                    m.height,
                    &m.data,
                    run.color_argb,
                    &eff_clip,
                    alpha,
                    additive,
                    premul,
                    inst_idx,
                    cur_slot,
                    report,
                )
            } else {
                self.emit_coverage_layer(
                    cov_gid,
                    fill_rect,
                    cov.width,
                    cov.height,
                    &cov.data,
                    run.color_argb,
                    &eff_clip,
                    alpha,
                    additive,
                    premul,
                    inst_idx,
                    cur_slot,
                    report,
                )
            };
            if filled {
                report.glyphs += 1;
            } else {
                note_effect_fallback(report);
            }
        }
        // 5) 下划线/删除线/上划线：旧 Canvas Paint 的 underline/strike 位 + FrameIR OVERLINE。
        // 横排按请求族字体度量逐行画；竖排按列度量画纵向线，不再退回整盒单线。
        // 装饰线只用显式 run.clip，不再叠行盒裁剪：行盒是给字形/效果防纵向溢出的，
        // 上划线按字体 ascent 可合法落在行盒顶上方（尤其 body > line_height 的字体），
        // 叠行盒会把 1px 上划线整条裁掉。
        let bounds = layout.bounds;
        let line_flags = text_style_flags::UNDERLINE
            | text_style_flags::STRIKETHROUGH
            | text_style_flags::OVERLINE;
        if has_visible_glyph && style.flags & line_flags != 0 {
            if !layout.vertical_rules.is_empty() {
                for rule in &layout.vertical_rules {
                    let thickness = rule.stroke_size.max(1.0);
                    let y0 = sy(rule.top);
                    let len = rule.bottom - rule.top;
                    if len <= 0.0 {
                        continue;
                    }
                    if style.flags & text_style_flags::UNDERLINE != 0 {
                        self.emit_text_solid(
                            [sx(rule.underline_x), y0, thickness, len],
                            run.color_argb,
                            &run.clip,
                            alpha,
                            additive,
                            premul,
                            inst_idx,
                            cur_slot,
                        );
                    }
                    if style.flags & text_style_flags::STRIKETHROUGH != 0 {
                        self.emit_text_solid(
                            [sx(rule.strikeout_x), y0, thickness, len],
                            run.color_argb,
                            &run.clip,
                            alpha,
                            additive,
                            premul,
                            inst_idx,
                            cur_slot,
                        );
                    }
                    if style.flags & text_style_flags::OVERLINE != 0 {
                        self.emit_text_solid(
                            [sx(rule.underline_x) + thickness, y0, thickness, len],
                            run.color_argb,
                            &run.clip,
                            alpha,
                            additive,
                            premul,
                            inst_idx,
                            cur_slot,
                        );
                    }
                }
            } else {
                let fallback;
                let rules: &[LineRuleMetrics] = if layout.line_rules.is_empty() {
                    // 无逐行度量的兜底：整盒一条，基线用盒内 0.88 比例近似。
                    let thickness = (size_px / 18.0).max(1.0);
                    let ascent = bounds[3] * 0.88;
                    fallback = [LineRuleMetrics {
                        left: bounds[0],
                        right: bounds[0] + bounds[2],
                        baseline: bounds[1] + ascent - thickness,
                        ascent,
                        underline_offset: 0.0,
                        strikeout_offset: -bounds[3] * 0.33,
                        stroke_size: thickness,
                    }];
                    &fallback
                } else {
                    &layout.line_rules
                };
                for rule in rules {
                    let x0 = sx(rule.left);
                    let x1 = sx(rule.right);
                    let w = sw(rule.right - rule.left);
                    let thickness = rule.stroke_size.max(1.0);
                    if !(x1 > x0) || w <= 0.0 {
                        continue;
                    }
                    if style.flags & text_style_flags::UNDERLINE != 0 {
                        let y = sy(rule.baseline + rule.underline_offset);
                        self.emit_text_solid(
                            [x0, y, w, thickness],
                            run.color_argb,
                            &run.clip,
                            alpha,
                            additive,
                            premul,
                            inst_idx,
                            cur_slot,
                        );
                    }
                    if style.flags & text_style_flags::STRIKETHROUGH != 0 {
                        let y = sy(rule.baseline + rule.strikeout_offset);
                        self.emit_text_solid(
                            [x0, y, w, thickness],
                            run.color_argb,
                            &run.clip,
                            alpha,
                            additive,
                            premul,
                            inst_idx,
                            cur_slot,
                        );
                    }
                    if style.flags & text_style_flags::OVERLINE != 0 {
                        let y = sy(rule.baseline - rule.ascent - thickness - 1.0);
                        self.emit_text_solid(
                            [x0, y, w, thickness],
                            run.color_argb,
                            &run.clip,
                            alpha,
                            additive,
                            premul,
                            inst_idx,
                            cur_slot,
                        );
                    }
                }
            }
        }
        report.runs += 1;

        // 6) Ruby 注音（FrameIR v3 富文本段）：按 base 字节区间取 cluster 几何，在基线上方
        // 居中排一行小号注释。旧 Canvas 没有 ruby；这是新渲染层的富文本能力。
        if has_visible_glyph && frame.ruby_count() > 0 {
            let pool = frame.text_pool();
            for rbi in 0..frame.ruby_count() {
                let ruby = frame.ruby(rbi);
                if ruby.run_index as usize != ri || ruby.base_len == 0 || ruby.anno_len == 0 {
                    continue;
                }
                let a0 = ruby.anno_off as usize;
                let a1 = a0.saturating_add(ruby.anno_len as usize);
                let Some(anno) = pool.get(a0..a1).and_then(|b| std::str::from_utf8(b).ok())
                else {
                    continue;
                };
                let base_start = ruby.base_off;
                let base_end = ruby.base_off.saturating_add(ruby.base_len);
                let mut bx0 = f32::INFINITY;
                let mut bx1 = f32::NEG_INFINITY;
                let mut by0 = f32::INFINITY;
                let mut by1 = f32::NEG_INFINITY;
                for span in &layout.cluster_spans {
                    if span.end > base_start && span.start < base_end {
                        bx0 = bx0.min(span.x0);
                        bx1 = bx1.max(span.x1);
                        by0 = by0.min(span.y0);
                        by1 = by1.max(span.y1);
                    }
                }
                if !bx0.is_finite() || !(bx1 > bx0) {
                    bx0 = layout.bounds[0];
                    bx1 = layout.bounds[0] + layout.bounds[2];
                    by0 = layout.bounds[1];
                    by1 = layout.bounds[1] + layout.bounds[3];
                }
                // cluster 几何是相对盒左上角的（CAP-50），ruby 盒子要加回屏幕原点。
                bx0 += origin_x;
                bx1 += origin_x;
                by0 += origin_y;
                by1 += origin_y;
                let permille = if ruby.size_permille == 0 {
                    500u32
                } else {
                    u32::from(ruby.size_permille)
                };
                let anno_size = (size_px * permille as f32 / 1000.0).max(4.0);
                let anno_lh = anno_size * 1.25;
                let anno_box = if spec.vertical {
                    [bx1 + 2.0, by0, anno_lh * 2.0, (by1 - by0).max(anno_lh)]
                } else {
                    [
                        bx0,
                        by0 - anno_lh - 1.0,
                        (bx1 - bx0).max(1.0),
                        anno_lh,
                    ]
                };
                let anno_spec = crate::text_engine::RunSpec {
                    text: anno,
                    box_: anno_box,
                    font_id: style.font_id,
                    size_px: anno_size,
                    weight: style.weight,
                    italic: spec.italic,
                    letter_spacing: 0.0,
                    line_height: Some(anno_lh),
                    wrap: 2,
                    align: 1,
                    max_lines: Some(1),
                    ellipsis: false,
                    balance: false,
                    pretty: false,
                    rtl: spec.rtl,
                    first_indent: 0.0,
                    hanging_indent: 0.0,
                    tab_stop: spec.tab_stop,
                    features_on: spec.features_on,
                    features_off: spec.features_off,
                    vertical: false,
                    fit_box: false,
                    lcd_subpixel: false,
                    cell_advances_px: None,
                };
                let Ok(anno_layout) = self.text_engine.layout(&anno_spec) else {
                    continue;
                };
                // anno_layout 同样相对 `anno_box` 左上角（CAP-50），加回 `anno_box[0..2]`。
                let anno_ox = anno_box[0];
                let anno_oy = anno_box[1];
                for g in &anno_layout.glyphs {
                    let raster = &g.raster;
                    if raster.width == 0 || raster.height == 0 {
                        continue;
                    }
                    let gid = glyph_atlas_id(
                        g.font_id,
                        g.glyph_id,
                        g.size_px,
                        g.weight,
                        g.rotated,
                        g.italic,
                        g.x_bin,
                        g.y_bin,
                        g.flags,
                        raster.subpixel,
                    );
                    let rect = [anno_ox + g.x, anno_oy + g.y, raster.width as f32, raster.height as f32];
                    // ruby 注音按基线抬升到盒顶之上，不吃行盒裁剪（只受帧显式 clip 约束）。
                    if raster.color {
                        self.emit_color_glyph_layer(
                            gid,
                            rect,
                            raster.width,
                            raster.height,
                            &raster.data,
                            &run.clip,
                            alpha,
                            additive,
                            premul,
                            inst_idx,
                            cur_slot,
                            report,
                        );
                    } else {
                        self.emit_coverage_layer(
                            gid,
                            rect,
                            raster.width,
                            raster.height,
                            &raster.data,
                            run.color_argb,
                            &run.clip,
                            alpha,
                            additive,
                            premul,
                            inst_idx,
                            cur_slot,
                            report,
                        );
                    }
                }
            }
        }

        self.text_engine.effect_fallbacks = self
            .text_engine
            .effect_fallbacks
            .saturating_add(report.effect_fallbacks.saturating_sub(fallback_before));

        let lb = layout.bounds;
        TextRunGeometry {
            run_index: ri as u32,
            // 回传 Kotlin 做命中：bounds 是屏幕绝对坐标（排版输出相对盒左上角 ⇒ 加回原点）。
            bounds: [origin_x + lb[0], origin_y + lb[1], lb[2], lb[3]],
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
        let base = glyph_atlas_id(7, 42, 24.0, 400, false, false, 0, 0, 0, false);
        assert_eq!(
            base,
            glyph_atlas_id(7, 42, 24.0, 400, false, false, 0, 0, 0, false),
            "同输入必须稳定"
        );
        for (name, got) in [
            (
                "x_bin",
                glyph_atlas_id(7, 42, 24.0, 400, false, false, 2, 0, 0, false),
            ),
            (
                "y_bin",
                glyph_atlas_id(7, 42, 24.0, 400, false, false, 0, 3, 0, false),
            ),
            (
                "italic",
                glyph_atlas_id(7, 42, 24.0, 400, false, true, 0, 0, 0, false),
            ),
            (
                "flags",
                glyph_atlas_id(7, 42, 24.0, 400, false, false, 0, 0, 1, false),
            ),
            (
                "rotated",
                glyph_atlas_id(7, 42, 24.0, 400, true, false, 0, 0, 0, false),
            ),
            (
                "weight",
                glyph_atlas_id(7, 42, 24.0, 700, false, false, 0, 0, 0, false),
            ),
            (
                "glyph",
                glyph_atlas_id(7, 43, 24.0, 400, false, false, 0, 0, 0, false),
            ),
            (
                "lcd",
                glyph_atlas_id(7, 42, 24.0, 400, false, false, 0, 0, 0, true),
            ),
        ] {
        assert_ne!(base, got, "{name} 必须改变图集键");
        }
    }

    #[test]
    fn effect_atlas_id_separates_radius_from_fill_slot() {
        let base = glyph_atlas_id(7, 42, 24.0, 400, false, false, 0, 0, 0, false);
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
