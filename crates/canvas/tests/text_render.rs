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
        "/../../assets/fonts/eratw-gothic-subset.ttf"
    ))
    .expect("字体子集必须随仓库");
    c.register_font("eratw-gothic", font);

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

#[test]
fn missing_glyph_falls_back_to_third_of_three_fonts() {
    let Some(mut c) = headless() else { return };
    let Some(mut only) = headless() else { return };
    let base = std::fs::read(concat!(
        env!("CARGO_MANIFEST_DIR"),
        "/../../assets/fonts/eratw-gothic-subset.ttf"
    ))
    .expect("字体子集必须随仓库");
    let han = std::fs::read(concat!(
        env!("CARGO_MANIFEST_DIR"),
        "/../../assets/fonts/eratw-han-subset.otf"
    ))
    .expect("中文回退子集必须随仓库");
    only.register_font("eratw-gothic", base.clone());
    c.register_font("eratw-gothic", base);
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
        "/../../assets/fonts/eratw-gothic-subset.ttf"
    ))
    .expect("字体子集必须随仓库");
    c.register_font("eratw-gothic", font);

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
        "/../../assets/fonts/eratw-gothic-subset.ttf"
    ))
    .expect("字体子集必须随仓库");
    a.register_font("eratw-gothic", font.clone());
    b.register_font("eratw-gothic", font);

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
        "/../../assets/fonts/eratw-gothic-subset.ttf"
    ))
    .expect("字体子集必须随仓库");
    c.register_font("eratw-gothic", font);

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
        "/../../assets/fonts/eratw-gothic-subset.ttf"
    ))
    .expect("字体子集必须随仓库");
    c.register_font("eratw-gothic", font);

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
        "/../../assets/fonts/eratw-gothic-subset.ttf"
    ))
    .expect("字体子集必须随仓库");
    c.register_font("eratw-gothic", font);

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
