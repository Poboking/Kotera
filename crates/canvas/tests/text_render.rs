//! v4 文本路径的替换验收：cosmic-text 整形 → swash R8 光栅 → 覆盖图集 → wgpu。
//!
//! 这里不依赖 Android、不注入任何位图字形，帧里只有字符串与样式。
use canvas::{Canvas, CanvasConfig};
use frame_ir::{Clip, Frame, FrameBuilder, TextRun, TextStyle};

fn headless() -> Option<Canvas> {
    let mut cfg = CanvasConfig::new(128, 48);
    cfg.atlas_size = 256;
    cfg.atlas_pages = 2;
    match Canvas::headless(cfg) {
        Ok(c) => Some(c),
        Err(e) => {
            eprintln!("跳过：本机无 headless adapter（{e}）");
            None
        }
    }
}

#[test]
fn renders_text_run_from_string_only() {
    let Some(mut c) = headless() else { return };
    let font = std::fs::read(concat!(
        env!("CARGO_MANIFEST_DIR"),
        "/../../render/src/main/resources/fonts/sarasa-mono-sc-subset.ttf"
    ))
    .expect("字体子集必须随仓库");
    c.register_font("kotera-gothic", font);

    let mut b = FrameBuilder::new(128, 48);
    b.background(0xFF00_0000);
    b.text_style(TextStyle {
        size_q: 320,
        weight: 400,
        wrap: 1,
        ..TextStyle::default()
    });
    let (off, len) = b.push_text("Hello 世界");
    b.text_run(TextRun {
        box_: [4.0, 8.0, 120.0, 28.0],
        str_off: off,
        str_len: len,
        style_id: 0,
        color_argb: 0xFFFF_FFFF,
        flags: 0,
        pad: 0,
        pad2: 0,
        clip: Default::default(),
    });
    let bytes = b.encode();
    let f = Frame::decode(&bytes).unwrap();
    let stats = c.submit_and_wait(&f);
    assert_eq!(stats.text_runs, 1);
    assert_eq!(stats.text_no_font, 0);

    let buf = c.read_pixels();
    let lit = buf.chunks_exact(4).filter(|p| p[0] > 8).count();
    assert!(lit > 50, "文本必须真的上屏，实际亮像素 {lit}");
    assert_eq!(c.last_text_geometry.len(), 1, "每条 run 回传一份几何");
    let g = c.last_text_geometry[0];
    assert!(g.bounds[2] > 0.0 && g.bounds[3] > 0.0);
    assert_eq!(g.run_index, 0);
}

/// FIT_BOX（旧 `textScaleX` 等价）：单字形覆盖图横向贴到 box.w，高度不变。
#[test]
fn fit_box_scales_single_glyph_to_target_advance() {
    let Some(mut plain) = headless() else { return };
    let Some(mut fit) = headless() else { return };
    let font = std::fs::read(concat!(
        env!("CARGO_MANIFEST_DIR"),
        "/../../render/src/main/resources/fonts/sarasa-mono-sc-subset.ttf"
    ))
    .expect("字体子集必须随仓库");
    plain.register_font("kotera-gothic", font.clone());
    fit.register_font("kotera-gothic", font);
    let render = |c: &mut Canvas, extra: u32| {
        let mut b = FrameBuilder::new(128, 48);
        b.background(0xFF00_0000);
        b.text_style(TextStyle {
            size_q: 320,
            weight: 400,
            wrap: 0,
            extra,
            ..TextStyle::default()
        });
        let (off, len) = b.push_text("A");
        b.text_run(TextRun {
            box_: [8.0, 8.0, 60.0, 28.0],
            str_off: off,
            str_len: len,
            style_id: 0,
            color_argb: 0xFFFF_FFFF,
            flags: 0,
            pad: 0,
            pad2: 0,
            clip: Default::default(),
        });
        let bytes = b.encode();
        let f = Frame::decode(&bytes).unwrap();
        c.submit_and_wait(&f);
        c.read_pixels()
    };
    let width_of_ink = |pixels: &[u8]| -> usize {
        let (mut lo, mut hi) = (usize::MAX, 0usize);
        for y in 0..48 {
            for x in 0..128 {
                if pixels[(y * 128 + x) * 4] > 8 {
                    lo = lo.min(x);
                    hi = hi.max(x);
                }
            }
        }
        if lo == usize::MAX { 0 } else { hi - lo + 1 }
    };
    let plain_px = render(&mut plain, 0);
    let fit_px = render(&mut fit, frame_ir::text_style_extra::FIT_BOX);
    let w_plain = width_of_ink(&plain_px);
    let w_fit = width_of_ink(&fit_px);
    assert!(w_plain > 0 && w_fit > 0, "普通/贴合都必须真的有墨迹");
    assert!(
        w_fit >= w_plain * 2,
        "FIT_BOX 必须把单字形横向拉到目标宽：plain={w_plain}, fit={w_fit}"
    );
    assert!(w_fit <= 64, "贴合宽度不得超过盒宽太多：fit={w_fit}");
}

#[test]
fn missing_glyph_falls_back_to_third_of_three_fonts() {
    let Some(mut c) = headless() else { return };
    let Some(mut only) = headless() else { return };
    let base = std::fs::read(concat!(
        env!("CARGO_MANIFEST_DIR"),
        "/../../render/src/main/resources/fonts/umeplus-gothic-subset.ttf"
    ))
    .expect("字体子集必须随仓库");
    let han = std::fs::read(concat!(
        env!("CARGO_MANIFEST_DIR"),
        "/../../render/src/main/resources/fonts/sarasa-mono-sc-subset.ttf"
    ))
    .expect("中文回退子集必须随仓库");
    only.register_font("kotera-gothic", base.clone());
    c.register_font("kotera-gothic", base);
    c.register_font("Noto Sans SC", han);

    let mut b = FrameBuilder::new(128, 48);
    b.background(0xFF00_0000);
    b.text_style(TextStyle {
        size_q: 320,
        weight: 400,
        wrap: 0,
        ..TextStyle::default()
    });
    // 日文字体没有这些简体字；第三条字体必须逐字回退，而不是 tofu。
    let (off, len) = b.push_text("汉仅为习语");
    b.text_run(TextRun {
        box_: [4.0, 8.0, 120.0, 28.0],
        str_off: off,
        str_len: len,
        style_id: 0,
        color_argb: 0xFFFF_FFFF,
        flags: 0,
        pad: 0,
        pad2: 0,
        clip: Default::default(),
    });
    let bytes = b.encode();
    let f = Frame::decode(&bytes).unwrap();
    let without = only.submit_and_wait(&f);
    let stats = c.submit_and_wait(&f);
    assert_eq!(without.text_no_font, 0);
    assert_eq!(stats.text_runs, 1);
    assert_eq!(stats.text_no_font, 0);
    let only_pixels = only.read_pixels();
    let pixels = c.read_pixels();
    let lit = pixels.chunks_exact(4).filter(|p| p[0] > 8).count();
    assert!(lit > 30, "第三款字体必须真的上屏，实际亮像素 {lit}");
    assert_ne!(
        only_pixels, pixels,
        "有无第三款字体的像素必须不同：相同说明仍在画 tofu 或根本没走回退"
    );
}

#[test]
fn effect_fields_render_real_effects() {
    let Some(mut c) = headless() else { return };
    let font = std::fs::read(concat!(
        env!("CARGO_MANIFEST_DIR"),
        "/../../render/src/main/resources/fonts/sarasa-mono-sc-subset.ttf"
    ))
    .expect("字体子集必须随仓库");
    c.register_font("kotera-gothic", font);

    let mut b = FrameBuilder::new(64, 32);
    b.background(0xFF00_0000);
    b.text_style(TextStyle {
        size_q: 320,
        outline_px: 2,
        glow_px: 3,
        wrap: 0,
        ..TextStyle::default()
    });
    let (off, len) = b.push_text("A");
    b.text_run(TextRun {
        box_: [4.0, 4.0, 40.0, 24.0],
        str_off: off,
        str_len: len,
        style_id: 0,
        color_argb: 0xFFFF_FFFF,
        flags: 0,
        pad: 0,
        pad2: 0,
        clip: Default::default(),
    });
    let bytes = b.encode();
    let f = Frame::decode(&bytes).unwrap();
    let stats = c.submit_and_wait(&f);
    assert_eq!(stats.effect_runs, 1, "带效果字段的 run 应计入 effect_runs");
    assert_eq!(stats.effect_fallbacks, 0, "正常渲染的效果不得计为退化");
    assert!(
        stats.instances > 1,
        "描边/发光层必须真实发射，实例数={}",
        stats.instances
    );
    let lit = c.read_pixels().chunks_exact(4).filter(|p| p[0] > 8).count();
    assert!(lit > 10, "效果文字仍须画出本体，实际 {lit}");
}

/// 同一帧、两个新画布（等价于两次进程启动）：逐字节必须相同。
///
/// 失败模式是文本引擎按 (font, glyph, size, weight) 回查光栅，把同一字形的不同亚像素
/// 分箱混在一起；HashMap 的随机序会让每次启动选到不同的分箱，sha 就漂。
#[test]
fn same_text_frame_on_two_fresh_canvases_is_byte_identical() {
    let Some(mut a) = headless() else { return };
    let Some(mut b) = headless() else { return };
    let font = std::fs::read(concat!(
        env!("CARGO_MANIFEST_DIR"),
        "/../../render/src/main/resources/fonts/sarasa-mono-sc-subset.ttf"
    ))
    .expect("字体子集必须随仓库");
    a.register_font("kotera-gothic", font.clone());
    b.register_font("kotera-gothic", font);

    let mut fb = FrameBuilder::new(128, 48);
    fb.background(0xFF00_0000);
    fb.text_style(TextStyle {
        size_q: 320,
        weight: 400,
        wrap: 0,
        ..TextStyle::default()
    });
    // AVAV 这种交替字宽会把字形推到多个亚像素分箱，最容易暴露随机回查。
    let (off, len) = fb.push_text("AVAV eraTW 中文");
    fb.text_run(TextRun {
        box_: [3.0, 6.0, 0.0, 30.0],
        str_off: off,
        str_len: len,
        style_id: 0,
        color_argb: 0xFFFF_FFFF,
        flags: 0,
        pad: 0,
        pad2: 0,
        clip: Default::default(),
    });
    let bytes = fb.encode();
    let frame = Frame::decode(&bytes).unwrap();
    let sa = a.submit_and_wait(&frame);
    let sb = b.submit_and_wait(&frame);
    assert_eq!(sa.text_runs, 1);
    assert_eq!(sb.text_runs, 1);
    assert_eq!(
        a.read_pixels(),
        b.read_pixels(),
        "同一文本帧在两个新画布上的像素必须逐字节相同"
    );
}

/// §17.6 run 裁剪像素级证明：run 自带 clip 必须把字形墨迹裁到盒内，盒外不得漏亮。
#[test]
fn text_run_clip_cuts_glyph_pixels_outside_the_box() {
    let Some(mut c) = headless() else { return };
    let font = std::fs::read(concat!(
        env!("CARGO_MANIFEST_DIR"),
        "/../../render/src/main/resources/fonts/sarasa-mono-sc-subset.ttf"
    ))
    .expect("字体子集必须随仓库");
    c.register_font("kotera-gothic", font);

    let mut b = FrameBuilder::new(128, 48);
    b.background(0xFF00_0000);
    b.text_style(TextStyle {
        size_q: 320,
        weight: 400,
        wrap: 1,
        ..TextStyle::default()
    });
    // 裁剪盒只覆盖左半段；右侧字形必须被裁掉。
    let clip = Clip::new(4.0, 8.0, 34.0, 28.0, 0.0);
    let (off, len) = b.push_text("Hello 世界");
    b.text_run(TextRun {
        box_: [4.0, 8.0, 120.0, 28.0],
        str_off: off,
        str_len: len,
        style_id: 0,
        color_argb: 0xFFFF_FFFF,
        flags: 0,
        pad: 0,
        pad2: 0,
        clip,
    });
    let bytes = b.encode();
    let f = Frame::decode(&bytes).unwrap();
    c.submit_and_wait(&f);

    let buf = c.read_pixels();
    let w = 128usize;
    let mut inside = 0usize;
    let mut outside = 0usize;
    for (i, px) in buf.chunks_exact(4).enumerate() {
        let x = (i % w) as f32;
        let y = (i / w) as f32;
        let lit = px[0] > 8;
        if clip.contains(x, y) {
            inside += lit as usize;
        } else {
            outside += lit as usize;
        }
    }
    assert!(inside > 20, "裁剪盒内必须有文本墨迹，实际 {inside}");
    assert_eq!(outside, 0, "裁剪盒外不得漏亮像素，实际 {outside}");
}

/// z 序交错：命令流按画笔序携带 TEXT；矩形 → 文本 → 矩形 的下发顺序在解码帧里保持。
#[test]
fn text_command_travels_in_paint_order_between_rects() {
    let mut b = FrameBuilder::new(128, 48);
    b.background(0xFF00_0000);
    b.rect(frame_ir::RectInst::solid(0.0, 0.0, 10.0, 10.0, 0x80FF_0000));
    b.text_style(TextStyle {
        size_q: 320,
        weight: 400,
        wrap: 0,
        ..TextStyle::default()
    });
    let (off, len) = b.push_text("A");
    b.text_run(TextRun {
        box_: [4.0, 4.0, 40.0, 24.0],
        str_off: off,
        str_len: len,
        style_id: 0,
        color_argb: 0xFFFF_FFFF,
        flags: 0,
        pad: 0,
        pad2: 0,
        clip: Default::default(),
    });
    b.rect(frame_ir::RectInst::solid(20.0, 20.0, 10.0, 10.0, 0xFF00_FF00));

    let bytes = b.encode();
    let f = Frame::decode(&bytes).unwrap();
    let ops: Vec<u8> = (0..f.cmd_count()).map(|i| f.cmd(i).op).collect();
    assert_eq!(
        ops,
        vec![
            frame_ir::cmd_op::RECT,
            frame_ir::cmd_op::TEXT,
            frame_ir::cmd_op::RECT,
        ],
        "TEXT 命令必须落在两条矩形命令之间的画笔序位置"
    );
    assert_eq!(f.cmd(1).index, 0, "TEXT 命令引用 run 0");
}

/// 旧 v4 兼容兜底：帧里有 text_runs 但命令流没有 TEXT（旧帧），渲染侧仍按 run 序补画。
#[test]
fn legacy_frame_without_text_commands_still_runs_text() {
    let Some(mut c) = headless() else { return };
    let font = std::fs::read(concat!(
        env!("CARGO_MANIFEST_DIR"),
        "/../../render/src/main/resources/fonts/sarasa-mono-sc-subset.ttf"
    ))
    .expect("字体子集必须随仓库");
    c.register_font("kotera-gothic", font);

    let mut b = FrameBuilder::new(128, 48);
    b.background(0xFF00_0000);
    b.text_style(TextStyle {
        size_q: 320,
        weight: 400,
        wrap: 1,
        ..TextStyle::default()
    });
    let (off, len) = b.push_text("Hello 世界");
    b.text_run(TextRun {
        box_: [4.0, 8.0, 120.0, 28.0],
        str_off: off,
        str_len: len,
        style_id: 0,
        color_argb: 0xFFFF_FFFF,
        flags: 0,
        pad: 0,
        pad2: 0,
        clip: Default::default(),
    });

    // 模拟旧帧：剥掉命令流里的 TEXT 条目，只保留矩形/组命令。
    let old_bytes = strip_text_commands(&b.encode());
    let f = Frame::decode(&old_bytes).expect("旧帧必须可解码");
    assert_eq!(f.text_run_count(), 1);
    assert!(!(0..f.cmd_count()).any(|i| f.cmd(i).op == frame_ir::cmd_op::TEXT));

    let stats = c.submit_and_wait(&f);
    assert_eq!(stats.text_runs, 1, "兜底路径仍须发射该 run");
    assert_eq!(stats.text_no_font, 0);
    let lit = c.read_pixels().chunks_exact(4).filter(|p| p[0] > 8).count();
    assert!(lit > 30, "旧帧文本必须照样上屏，实际 {lit}");
}

/// 从帧字节里剥除 TEXT 命令（模拟旧 v4 帧），重写 n_cmds；其余段不动。
fn strip_text_commands(bytes: &[u8]) -> Vec<u8> {
    let n_cmds = u32::from_le_bytes([bytes[120], bytes[121], bytes[122], bytes[123]]) as usize;
    let cmd_off = 128;
    let kept: Vec<u8> = (0..n_cmds)
        .filter(|&i| bytes[cmd_off + i * 16] != frame_ir::cmd_op::TEXT)
        .flat_map(|i| bytes[cmd_off + i * 16..cmd_off + (i + 1) * 16].iter().copied())
        .collect();
    let mut out = bytes.to_vec();
    out[120..124].copy_from_slice(&(kept.len() as u32 / 16).to_le_bytes());
    out.splice(cmd_off..cmd_off + n_cmds * 16, kept);
    out
}

/// 字形图集命中：同一帧提交第二遍时，字形已按 (font,glyph,size,weight,rotated,italic,
/// x_bin,y_bin,flags) 落在图集里，`Atlas::insert` 只刷新 last_used 不再上传；
/// `glyph_uploads` 只在真正新插入时计数，第二遍必须是 0。
#[test]
fn repeated_text_frame_uploads_no_new_glyphs() {
    let Some(mut c) = headless() else { return };
    let font = std::fs::read(concat!(
        env!("CARGO_MANIFEST_DIR"),
        "/../../render/src/main/resources/fonts/sarasa-mono-sc-subset.ttf"
    ))
    .expect("字体子集必须随仓库");
    c.register_font("kotera-gothic", font);

    let mut b = FrameBuilder::new(128, 48);
    b.background(0xFF00_0000);
    b.text_style(TextStyle {
        size_q: 320,
        weight: 400,
        wrap: 1,
        ..TextStyle::default()
    });
    let (off, len) = b.push_text("Hello 世界");
    b.text_run(TextRun {
        box_: [4.0, 8.0, 120.0, 28.0],
        str_off: off,
        str_len: len,
        style_id: 0,
        color_argb: 0xFFFF_FFFF,
        flags: 0,
        pad: 0,
        pad2: 0,
        clip: Default::default(),
    });
    let bytes = b.encode();
    let f = Frame::decode(&bytes).unwrap();

    let first = c.submit_and_wait(&f);
    assert_eq!(first.text_runs, 1);
    assert!(
        first.glyph_uploads > 0,
        "首帧必须真的把新字形上传进图集，实际 {}",
        first.glyph_uploads
    );
    let first_pixels = c.read_pixels();

    let second = c.submit_and_wait(&f);
    assert_eq!(second.text_runs, 1);
    assert_eq!(
        second.glyph_uploads, 0,
        "同一帧第二遍字形全命中图集，不得再计上传"
    );
    assert!(second.draw_calls >= 1, "命中图集后仍须照常绘制");
    assert_eq!(
        c.read_pixels(),
        first_pixels,
        "第二遍走缓存后的像素必须与首帧逐字节相同"
    );
}

fn headless_sized(w: u32, h: u32) -> Option<Canvas> {
    let mut cfg = CanvasConfig::new(w, h);
    cfg.atlas_size = 256;
    cfg.atlas_pages = 2;
    Canvas::headless(cfg).ok()
}

fn load_gothic(c: &mut Canvas) {
    let font = std::fs::read(concat!(
        env!("CARGO_MANIFEST_DIR"),
        "/../../render/src/main/resources/fonts/sarasa-mono-sc-subset.ttf"
    ))
    .expect("字体子集必须随仓库");
    c.register_font("kotera-gothic", font);
}

fn render_text(
    c: &mut Canvas,
    w: u32,
    h: u32,
    text: &str,
    style: TextStyle,
    box_: [f32; 4],
) -> Vec<u8> {
    let mut b = FrameBuilder::new(w, h);
    b.background(0xFF00_0000);
    b.text_style(style);
    let (off, len) = b.push_text(text);
    b.text_run(TextRun {
        box_,
        str_off: off,
        str_len: len,
        style_id: 0,
        color_argb: 0xFFFF_FFFF,
        flags: 0,
        pad: 0,
        pad2: 0,
        clip: Default::default(),
    });
    let bytes = b.encode();
    let f = Frame::decode(&bytes).unwrap();
    c.submit_and_wait(&f);
    c.read_pixels()
}

fn rightmost_ink(pixels: &[u8], w: u32, h: u32) -> usize {
    let mut hi = 0usize;
    for y in 0..h {
        for x in 0..w {
            if pixels[((y * w + x) * 4) as usize] > 8 {
                hi = hi.max(x as usize);
            }
        }
    }
    hi
}

/// FIT_BOX 下粗体第二层的横向偏移也必须吃 `fit_scale`：未缩放时只多 1px，
/// 横向拉宽后笔画偏移应按比例放大，否则与旧 Canvas `isFakeBoldText + textScaleX` 错位。
#[test]
fn fit_box_scales_bold_offset() {
    let Some(mut plain_reg) = headless() else { return };
    let Some(mut plain_bold) = headless() else { return };
    let Some(mut fit_reg) = headless() else { return };
    let Some(mut fit_bold) = headless() else { return };
    for c in [&mut plain_reg, &mut plain_bold, &mut fit_reg, &mut fit_bold] {
        load_gothic(c);
    }
    let style = |weight: u16, extra: u32| TextStyle {
        size_q: 320,
        weight,
        wrap: 0,
        extra,
        ..TextStyle::default()
    };
    let plain_box = [8.0, 8.0, 20.0, 28.0];
    let fit_box = [8.0, 8.0, 80.0, 28.0];
    let box_plain_reg = plain_box;
    let dr = rightmost_ink(
        &render_text(&mut plain_reg, 128, 48, "II", style(400, 0), box_plain_reg),
        128,
        48,
    );
    let db = rightmost_ink(
        &render_text(&mut plain_bold, 128, 48, "II", style(700, 0), box_plain_reg),
        128,
        48,
    );
    let fit = frame_ir::text_style_extra::FIT_BOX;
    let fr = rightmost_ink(
        &render_text(&mut fit_reg, 128, 48, "II", style(400, fit), fit_box),
        128,
        48,
    );
    let fb = rightmost_ink(
        &render_text(&mut fit_bold, 128, 48, "II", style(700, fit), fit_box),
        128,
        48,
    );
    let plain_delta = db.saturating_sub(dr);
    let fit_delta = fb.saturating_sub(fr);
    assert!(plain_delta >= 1, "普通粗体应右扩至少 1px：{dr}→{db}");
    assert!(
        fit_delta >= plain_delta * 2,
        "FIT_BOX 粗体偏移应按 fit_scale 放大：plain +{plain_delta}px，fit +{fit_delta}px"
    );
}

/// 多行 run 的下划线/删除线必须逐行绘制（每行落在各自基线），不能在整盒底部只画一条。
#[test]
fn multiline_underline_draws_one_rule_per_line() {
    let Some(mut c) = headless_sized(128, 96) else { return };
    load_gothic(&mut c);
    let style = TextStyle {
        size_q: 320,
        weight: 400,
        wrap: 0,
        flags: frame_ir::text_style_flags::UNDERLINE,
        ..TextStyle::default()
    };
    let pixels = render_text(&mut c, 128, 96, "ll\nll", style, [8.0, 4.0, 80.0, 88.0]);
    // 字符 "l" 的竖笔每行只有 1~2px 连续墨迹；下划线是跨整段 advance 的实心横线。
    // 统计「连续墨迹 >= 6px」的行，按 y 聚成带，应当看到两条分离的横线带。
    let mut bands: Vec<(u32, u32)> = Vec::new();
    for y in 0..96u32 {
        let mut run = 0u32;
        let mut longest = 0u32;
        for x in 0..128u32 {
            if pixels[((y * 128 + x) * 4) as usize] > 8 {
                run += 1;
                longest = longest.max(run);
            } else {
                run = 0;
            }
        }
        if longest >= 6 {
            match bands.last_mut() {
                Some((_, y1)) if *y1 + 1 == y => *y1 = y,
                _ => bands.push((y, y)),
            }
        }
    }
    assert!(
        bands.len() >= 2,
        "两行文本应有两条下划线带，实际 {bands:?}"
    );
    assert!(
        bands[1].0 > bands[0].1 + 8,
        "两条下划线应在各自行的基线下方分离：{bands:?}"
    );
}

fn render_text_colored(
    c: &mut Canvas,
    w: u32,
    h: u32,
    text: &str,
    color_argb: u32,
    background: u32,
    extra: u32,
) -> Vec<u8> {
    let mut b = FrameBuilder::new(w, h);
    b.background(background);
    b.text_style(TextStyle {
        size_q: 320,
        weight: 400,
        wrap: 0,
        extra,
        ..TextStyle::default()
    });
    let (off, len) = b.push_text(text);
    b.text_run(TextRun {
        box_: [8.0, 8.0, 96.0, 32.0],
        str_off: off,
        str_len: len,
        style_id: 0,
        color_argb,
        flags: 0,
        pad: 0,
        pad2: 0,
        clip: Default::default(),
    });
    let bytes = b.encode();
    let f = Frame::decode(&bytes).unwrap();
    c.submit_and_wait(&f);
    c.read_pixels()
}

/// 彩色字形端到端：COLRv0 测试字体（红底 + 蓝底两层）必须保留各自 RGB 上屏，
/// 而不是被压成单色剪影。模式 7 直接采样 RGBA 图集。
#[test]
fn color_glyph_renders_rgba_layers_from_colr_font() {
    let Some(mut c) = headless_sized(64, 48) else { return };
    let font = std::fs::read(concat!(
        env!("CARGO_MANIFEST_DIR"),
        "/tests/assets/color_test.ttf"
    ))
    .expect("彩色测试字体必须存在");
    c.register_font("KoteraColorTest", font);
    let px = render_text_colored(&mut c, 64, 48, "A", 0xFFFF_FFFF, 0xFF00_0000, 0);
    let red = px
        .chunks_exact(4)
        .filter(|p| p[0] > 120 && p[1] < 80 && p[2] < 80)
        .count();
    let blue = px
        .chunks_exact(4)
        .filter(|p| p[2] > 120 && p[0] < 80 && p[1] < 80)
        .count();
    assert!(blue > 30, "蓝色层必须上屏，实际 {blue}");
    assert!(red > 5, "红色层必须从蓝层右侧透出，实际 {red}");
}

/// RGB 亚像素 LCD 字形端到端：白字黑底必须出现 R/G/B 通道不同的边缘色散，
/// 证明 swash SubpixelMask → 三通道图集 → mode 8 + blend constant 全链路生效。
#[test]
fn lcd_subpixel_glyph_renders_per_channel_coverage() {
    let Some(mut plain) = headless_sized(128, 48) else { return };
    let Some(mut lcd) = headless_sized(128, 48) else { return };
    load_gothic(&mut plain);
    load_gothic(&mut lcd);
    let normal = render_text_colored(&mut plain, 128, 48, "II", 0xFFFF_FFFF, 0xFF00_0000, 0);
    let sub = render_text_colored(
        &mut lcd,
        128,
        48,
        "II",
        0xFFFF_FFFF,
        0xFF00_0000,
        frame_ir::text_style_extra::LCD_SUBPIXEL,
    );
    let lit = |p: &[u8]| p[0] > 20 || p[1] > 20 || p[2] > 20;
    assert!(normal.chunks_exact(4).any(lit), "普通灰度文字必须有墨迹");
    assert!(sub.chunks_exact(4).any(lit), "LCD 文字必须有墨迹");
    let spread = |p: &[u8]| {
        let (r, g, b) = (p[0] as i32, p[1] as i32, p[2] as i32);
        (r - g).abs().max((g - b).abs()).max((r - b).abs())
    };
    let normal_max = normal.chunks_exact(4).map(spread).max().unwrap_or(0);
    let sub_max = sub.chunks_exact(4).map(spread).max().unwrap_or(0);
    assert!(
        normal_max <= 2,
        "普通白字不应有彩色边缘，实际最大通道差 {normal_max}"
    );
    assert!(
        sub_max >= 24,
        "LCD 白字边缘必须有 RGB 通道差，实际最大通道差 {sub_max}"
    );
}

/// LCD 文字颜色经 blend constant 进入混合：红字落在蓝色背景上，内部应成为纯红，
/// 混合边沿的绿通道始终为 0（逐通道混合不含绿）。
#[test]
fn lcd_subpixel_blend_constant_applies_text_color() {
    let Some(mut c) = headless_sized(128, 48) else { return };
    load_gothic(&mut c);
    let px = render_text_colored(
        &mut c,
        128,
        48,
        "HH",
        0xFFFF_0000,
        0xFF00_00FF,
        frame_ir::text_style_extra::LCD_SUBPIXEL,
    );
    let pure_red = px
        .chunks_exact(4)
        .filter(|p| p[0] > 220 && p[1] < 10 && p[2] < 10)
        .count();
    let pure_blue = px
        .chunks_exact(4)
        .filter(|p| p[2] > 220 && p[0] < 10 && p[1] < 10)
        .count();
    let mixed = px
        .chunks_exact(4)
        .filter(|p| p[0] > 20 && p[0] < 220 && p[2] > 20)
        .count();
    assert!(pure_red > 5, "红字内部应被混合成纯红，实际 {pure_red}");
    assert!(pure_blue > 100, "未覆盖的背景应保持蓝色，实际 {pure_blue}");
    assert!(mixed > 0, "边沿应出现红蓝按覆盖率混合的像素，实际 {mixed}");
    assert!(
        px.chunks_exact(4).all(|p| p[1] < 8),
        "红字蓝底逐通道混合不应产生绿色分量"
    );
}

/// 同一张画布先画灰度字形再画同字形的 LCD 版本：图集键必须分槽，
/// 不能命中灰度的 R8 条目把 LCD 退化成单通道。
#[test]
fn lcd_and_grayscale_glyphs_coexist_on_same_canvas() {
    let Some(mut c) = headless_sized(128, 48) else { return };
    load_gothic(&mut c);
    let spread = |p: &[u8]| {
        let (r, g, b) = (p[0] as i32, p[1] as i32, p[2] as i32);
        (r - g).abs().max((g - b).abs()).max((r - b).abs())
    };
    let gray = render_text_colored(&mut c, 128, 48, "HH", 0xFFFF_FFFF, 0xFF00_0000, 0);
    assert!(gray.chunks_exact(4).map(spread).max().unwrap_or(0) <= 2);
    let lcd = render_text_colored(
        &mut c,
        128,
        48,
        "HH",
        0xFFFF_FFFF,
        0xFF00_0000,
        frame_ir::text_style_extra::LCD_SUBPIXEL,
    );
    assert!(
        lcd.chunks_exact(4).map(spread).max().unwrap_or(0) >= 24,
        "同一画布上的 LCD 字形必须仍使用三通道覆盖率"
    );
    // 再画回灰度：也不能误命中 LCD 条目。
    let gray_again = render_text_colored(&mut c, 128, 48, "HH", 0xFFFF_FFFF, 0xFF00_0000, 0);
    assert_eq!(gray_again, gray, "灰度路径重画必须与首次逐字节一致");
}

/// LCD 文字叠加投影/描边/发光/下划线：效果层必须自动退回灰度覆盖度，
/// 实心装饰线另起普通管线 run，整体不得计为退化。
#[test]
fn lcd_text_with_effects_and_underline_uses_coverage_layers() {
    let Some(mut c) = headless_sized(128, 64) else { return };
    load_gothic(&mut c);
    let mut b = FrameBuilder::new(128, 64);
    b.background(0xFF00_0000);
    b.text_style(TextStyle {
        size_q: 320,
        weight: 400,
        wrap: 0,
        extra: frame_ir::text_style_extra::LCD_SUBPIXEL,
        flags: frame_ir::text_style_flags::UNDERLINE,
        outline_px: 1,
        outline_color: 0xFF00_0000,
        glow_px: 2,
        shadow_dx: 2,
        shadow_dy: 2,
        shadow_color: 0x8000_0000,
        ..TextStyle::default()
    });
    let (off, len) = b.push_text("HH");
    b.text_run(TextRun {
        box_: [8.0, 8.0, 96.0, 32.0],
        str_off: off,
        str_len: len,
        style_id: 0,
        color_argb: 0xFFFF_FFFF,
        flags: 0,
        pad: 0,
        pad2: 0,
        clip: Default::default(),
    });
    let bytes = b.encode();
    let f = Frame::decode(&bytes).unwrap();
    let stats = c.submit_and_wait(&f);
    assert_eq!(stats.text_runs, 1);
    assert_eq!(stats.effect_fallbacks, 0, "LCD 效果路径不得退化");
    assert!(
        stats.instances > 8,
        "投影/发光/描边/本体/下划线必须都发射，实际实例 {}",
        stats.instances
    );
    let lit = c
        .read_pixels()
        .chunks_exact(4)
        .filter(|p| p[0] > 8 || p[1] > 8 || p[2] > 8)
        .count();
    assert!(lit > 50, "效果文字必须上屏，实际 {lit}");
}

fn bundled_bytes(name: &str) -> Vec<u8> {
    std::fs::read(format!(
        "{}/../../render/src/main/resources/fonts/{name}",
        env!("CARGO_MANIFEST_DIR")
    ))
    .expect("随包字体必须入库")
}

/// 随包九族（与产品装载口径一致：同一画布装齐全部族）都能注册成活 face，提交路径整形
/// 出字形；缺族时由引擎 fail-closed，不得 panic。
const NINE_FAMILIES: &[(&str, &str)] = &[
    ("Sarasa Mono SC", "sarasa-mono-sc-subset.ttf"),
    ("Unifont", "unifont-subset.ttf"),
    ("Kotera WenKai Mono", "lxgw-wenkai-mono-subset.ttf"),
    ("Maple Mono CN", "maple-mono-cn-subset.ttf"),
    ("Kotera Xiaolai Mono", "xiaolai-mono-subset.ttf"),
    ("Saitamaar", "saitamaar-subset.ttf"),
    ("MisakiGothic", "misaki-gothic.ttf"),
    ("Fusion Pixel 12px", "fusion-pixel-12px-subset.ttf"),
    ("Ark Pixel 12px", "ark-pixel-12px-subset.ttf"),
];

#[test]
fn all_nine_bundled_families_register_and_shape_without_panic() {
    let Some(mut c) = headless() else { return };
    for (family, file) in NINE_FAMILIES {
        let id = c.register_font(family, bundled_bytes(file));
        assert!(c.has_font(id), "{family} 必须注册成活 face");
    }
    let mut b = FrameBuilder::new(128, 48);
    b.background(0xFF00_0000);
    b.text_style(TextStyle {
        size_q: 320,
        weight: 400,
        wrap: 0,
        ..TextStyle::default()
    });
    let (off, len) = b.push_text("A1 世界");
    b.text_run(TextRun {
        box_: [4.0, 8.0, 120.0, 28.0],
        str_off: off,
        str_len: len,
        style_id: 0,
        color_argb: 0xFFFF_FFFF,
        flags: 0,
        pad: 0,
        pad2: 0,
        clip: Default::default(),
    });
    let bytes = b.encode();
    let f = Frame::decode(&bytes).unwrap();
    let stats = c.submit_and_wait(&f);
    assert_eq!(stats.text_runs, 1);
    assert_eq!(stats.text_no_font, 0, "九族在库时必须整形出字形");
    let lit = c.read_pixels().chunks_exact(4).filter(|p| p[0] > 8).count();
    assert!(lit > 5, "必须有墨迹，实际 {lit}");
}

/// CAP-52：粗体走四向膨胀掩码——上下左右都增厚、重心不右移、实例数不翻倍。
#[test]
fn bold_dilates_symmetrically_without_double_draw() {
    let font = std::fs::read(concat!(
        env!("CARGO_MANIFEST_DIR"),
        "/../../render/src/main/resources/fonts/sarasa-mono-sc-subset.ttf"
    ))
    .expect("字体子集必须随仓库");
    let render = |weight: u16| -> (Vec<u8>, u32) {
        let Some(mut c) = headless() else { return (Vec::new(), 0) };
        c.register_font("kotera-gothic", font.clone());
        let mut b = FrameBuilder::new(128, 48);
        b.background(0xFF00_0000);
        b.text_style(TextStyle {
            size_q: 320,
            weight,
            wrap: 0,
            ..TextStyle::default()
        });
        let (off, len) = b.push_text("H");
        b.text_run(TextRun {
            box_: [8.0, 8.0, 120.0, 28.0],
            str_off: off,
            str_len: len,
            style_id: 0,
            color_argb: 0xFFFF_FFFF,
            flags: 0,
            pad: 0,
            pad2: 0,
            clip: Default::default(),
        });
        let bytes = b.encode();
        let f = Frame::decode(&bytes).unwrap();
        let st = c.submit_and_wait(&f);
        (c.read_pixels(), st.instances)
    };
    let (plain, plain_inst) = render(400);
    let (bold, bold_inst) = render(700);
    if plain.is_empty() { return; }
    let metrics = |p: &[u8]| -> (usize, usize, usize, f64) {
        let (mut lit, mut min_x, mut max_x, mut min_y, mut max_y) =
            (0usize, usize::MAX, 0usize, usize::MAX, 0usize);
        let mut sum_x = 0f64;
        for y in 0..48 {
            for x in 0..128 {
                if p[(y * 128 + x) * 4] > 8 {
                    lit += 1;
                    min_x = min_x.min(x);
                    max_x = max_x.max(x);
                    min_y = min_y.min(y);
                    max_y = max_y.max(y);
                    sum_x += x as f64;
                }
            }
        }
        let (w, h) = if lit == 0 { (0, 0) } else { (max_x - min_x + 1, max_y - min_y + 1) };
        (lit, w, h, if lit == 0 { 0.0 } else { sum_x / lit as f64 })
    };
    let (p_lit, p_w, p_h, p_cx) = metrics(&plain);
    let (b_lit, b_w, b_h, b_cx) = metrics(&bold);
    assert!(p_lit > 20 && b_lit > p_lit, "粗体墨迹应更多：{p_lit} → {b_lit}");
    assert!(b_h >= p_h, "粗体应在纵向也增厚：高 {p_h} → {b_h}");
    assert!(b_w >= p_w, "粗体横向不得变窄：宽 {p_w} → {b_w}");
    assert!(
        (b_cx - p_cx).abs() < 1.0,
        "粗体不得整体右移：重心 {p_cx:.2} → {b_cx:.2}"
    );
    assert_eq!(
        bold_inst, plain_inst,
        "粗体不得双画一份本体（实例数应一致）：{} vs {}",
        bold_inst, plain_inst
    );
}
