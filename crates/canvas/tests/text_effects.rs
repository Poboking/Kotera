//! WAVE-18 文本效果（描边 / 发光 / 投影）定向像素与统计验收。
//!
//! 口径：
//! - 纯文字路径（效果字段全 0）不进入效果层、`effect_runs`/`effect_fallbacks` 为 0；
//!   正常效果计 `effect_runs`、不计 `effect_fallbacks`，只有真实退化才计 fallback。
//! - 描边：外扩掩码垫在填充下，外侧可见 `outline_color`，内部保持填充色。
//! - 投影：偏移副本先画，正/负偏移都合法且像素不同。
//! - 发光：多层外扩 + alpha 递减，存在介于背景与本体之间的柔和光晕。
//! - 图集复用：同帧二次提交 `glyph_uploads == 0`，像素逐字节一致。
//! - 极端半径/负位移/空文本不 panic。
use canvas::{Canvas, CanvasConfig, FrameStats};
use frame_ir::{Frame, FrameBuilder, TextRun, TextStyle};

fn headless() -> Option<Canvas> {
    let mut cfg = CanvasConfig::new(128, 64);
    cfg.atlas_size = 256;
    cfg.atlas_pages = 4;
    match Canvas::headless(cfg) {
        Ok(c) => Some(c),
        Err(e) => {
            eprintln!("跳过：本机无 headless adapter（{e}）");
            None
        }
    }
}

fn register(c: &mut Canvas) {
    let font = std::fs::read(concat!(
        env!("CARGO_MANIFEST_DIR"),
        "/../../render/src/main/resources/fonts/sarasa-mono-sc-subset.ttf"
    ))
    .expect("Sarasa 子集必须随仓库");
    c.register_font("Sarasa Mono SC", font);
}

fn encode_frame(style: TextStyle, text: &str) -> Vec<u8> {
    let mut b = FrameBuilder::new(128, 64);
    b.background(0xFF00_0000);
    b.text_style(style);
    let (off, len) = b.push_text(text);
    b.text_run(TextRun {
        box_: [8.0, 8.0, 112.0, 48.0],
        str_off: off,
        str_len: len,
        style_id: 0,
        color_argb: 0xFFFF_FFFF,
        flags: 0,
        pad: 0,
        pad2: 0,
        clip: Default::default(),
    });
    b.encode()
}

fn base_style() -> TextStyle {
    TextStyle {
        size_q: 384, // 24 px
        weight: 400,
        wrap: 0,
        ..TextStyle::default()
    }
}

fn render_once(style: TextStyle, text: &str) -> Option<(FrameStats, Vec<u8>)> {
    let mut c = headless()?;
    register(&mut c);
    let bytes = encode_frame(style, text);
    let f = Frame::decode(&bytes).unwrap();
    let stats = c.submit_and_wait(&f);
    let px = c.read_pixels();
    Some((stats, px))
}

#[test]
fn plain_text_has_no_effect_fallback_and_draws_single_layer() {
    let Some((stats, px)) = render_once(base_style(), "A") else { return };
    assert_eq!(stats.text_runs, 1);
    assert_eq!(stats.text_no_font, 0);
    assert_eq!(stats.effect_runs, 0, "零效果字段不计带效果 run");
    assert_eq!(stats.effect_fallbacks, 0, "零效果字段不得计入退化计数");
    assert_eq!(stats.instances, 1, "纯文字只发一条覆盖层实例");
    let lit = px.chunks_exact(4).filter(|p| p[0] > 16).count();
    assert!(lit > 20, "纯文字必须上屏，实际亮像素 {lit}");
}

#[test]
fn outline_renders_colored_border_under_fill() {
    let Some((_plain_stats, plain_px)) = render_once(base_style(), "A") else { return };
    let mut style = base_style();
    style.outline_px = 3;
    style.outline_color = 0xFFFF_0000; // 不透明红
    let Some((stats, px)) = render_once(style, "A") else { return };

    // 一个字形 → 描边掩码 + 填充 = 2 条实例。
    assert_eq!(stats.instances, 2, "描边层 + 填充层");
    assert_eq!(stats.effect_runs, 1, "带描边的 run 计入 effect_runs");
    assert_eq!(stats.effect_fallbacks, 0, "正常描边渲染不计退化");
    assert_ne!(px, plain_px, "描边必须改变像素");

    let red = px
        .chunks_exact(4)
        .filter(|p| p[0] > 128 && p[1] < 48 && p[2] < 48)
        .count();
    assert!(red > 5, "描边外侧必须出现红色像素，实际 {red}");
    let white = px
        .chunks_exact(4)
        .filter(|p| p[0] > 200 && p[1] > 200 && p[2] > 200)
        .count();
    assert!(white > 10, "填充本体必须仍是白色，实际 {white}");
    // 描边是“外描边”：填充像素数不应被红色顶掉。
    let plain_white = plain_px
        .chunks_exact(4)
        .filter(|p| p[0] > 200 && p[1] > 200 && p[2] > 200)
        .count();
    assert!(
        white >= plain_white,
        "填充应保持完整（white={white} plain_white={plain_white}）"
    );
}

#[test]
fn shadow_offsets_copy_and_negative_offset_is_legal() {
    let Some((_plain_stats, plain_px)) = render_once(base_style(), "A") else { return };

    let mut pos = base_style();
    pos.shadow_dx = 4;
    pos.shadow_dy = 3;
    pos.shadow_color = 0xFF00_FF00; // 不透明绿
    let Some((pos_stats, pos_px)) = render_once(pos, "A") else { return };
    assert_eq!(pos_stats.instances, 2, "投影副本 + 填充");
    assert_eq!(pos_stats.effect_runs, 1);
    assert_eq!(pos_stats.effect_fallbacks, 0, "正常投影渲染不计退化");
    assert_ne!(pos_px, plain_px);
    let green_pos = pos_px
        .chunks_exact(4)
        .filter(|p| p[1] > 60 && p[0] < 30 && p[2] < 30)
        .count();
    assert!(green_pos > 5, "正偏移投影必须可见，实际 {green_pos}");

    let mut neg = base_style();
    neg.shadow_dx = -4;
    neg.shadow_dy = -3;
    neg.shadow_color = 0xFFFF_00FF; // 不透明品红
    let Some((neg_stats, neg_px)) = render_once(neg, "A") else { return };
    assert_eq!(neg_stats.instances, 2);
    assert_ne!(neg_px, plain_px, "负偏移投影必须可见");
    assert_ne!(neg_px, pos_px, "正/负偏移像素必须不同");
    let magenta = neg_px
        .chunks_exact(4)
        .filter(|p| p[0] > 60 && p[2] > 60 && p[1] < 30)
        .count();
    assert!(magenta > 5, "负偏移投影必须可见，实际 {magenta}");
}

#[test]
fn glow_layers_produce_soft_halo_and_stack_instances() {
    let Some((_plain_stats, plain_px)) = render_once(base_style(), "A") else { return };
    let mut style = base_style();
    style.glow_px = 4;
    style.outline_color = 0xFF00_00FF; // 发光色取 outline_color（蓝）
    let Some((stats, px)) = render_once(style, "A") else { return };

    // 三层光晕 + 填充 = 4。
    assert_eq!(stats.instances, 4, "发光三层 + 填充层");
    assert_eq!(stats.effect_runs, 1);
    assert_eq!(stats.effect_fallbacks, 0, "正常发光渲染不计退化");
    assert_ne!(px, plain_px);

    // 柔和光晕：蓝通道中等亮度（被黑底混合后的中间值），不是纯本体的高亮蓝。
    let halo = px
        .chunks_exact(4)
        .filter(|p| p[2] > 15 && p[2] < 220 && p[0] < 30)
        .count();
    assert!(halo > 5, "发光必须出现半透明叠出的光晕像素，实际 {halo}");
    // 光晕层总面积应大于纯文字像素面积。
    let bright_plain = plain_px
        .chunks_exact(4)
        .filter(|p| p[0] > 16 || p[1] > 16 || p[2] > 16)
        .count();
    let bright_effect = px
        .chunks_exact(4)
        .filter(|p| p[0] > 16 || p[1] > 16 || p[2] > 16)
        .count();
    assert!(
        bright_effect > bright_plain + 5,
        "发光应扩大覆盖面积（plain={bright_plain}, effect={bright_effect}）"
    );
}

#[test]
fn effect_rasters_are_cached_across_frames() {
    let Some(mut c) = headless() else { return };
    register(&mut c);
    let mut style = base_style();
    style.outline_px = 2;
    style.glow_px = 3;
    style.outline_color = 0xFFFF_FF00;
    style.shadow_dx = -2;
    style.shadow_dy = 2;
    style.shadow_color = 0xFF00_FFFF;
    let bytes = encode_frame(style, "A");
    let f = Frame::decode(&bytes).unwrap();

    let first = c.submit_and_wait(&f);
    let px1 = c.read_pixels();
    assert!(first.glyph_uploads > 0, "首帧须上传字形 + 效果掩码");
    // 1 填充 + 3 发光层（r=3,2,1）+ 1 描边（r=2）+ 1 投影 = 6。
    // 注：发光 r=2 与描边 r=2 共用同一效果 gid，但仍各发一条实例。
    assert_eq!(first.instances, 6, "填充1 + 发光3 + 描边1 + 投影1");

    let second = c.submit_and_wait(&f);
    let px2 = c.read_pixels();
    assert_eq!(second.glyph_uploads, 0, "同帧二次提交不得再上传图集");
    assert_eq!(px1, px2, "同帧重放像素逐字节一致");
    assert_eq!(second.instances, first.instances);
}

#[test]
fn extreme_effect_values_are_saturated_without_panic() {
    let mut style = base_style();
    style.outline_px = 255;
    style.glow_px = 255;
    style.outline_color = 0xFFFF_FF00;
    style.shadow_dx = -128;
    style.shadow_dy = 127;
    style.shadow_color = 0xFFFF_00FF;
    let Some((stats, px)) = render_once(style, "A") else { return };
    assert_eq!(stats.text_runs, 1);
    assert_eq!(stats.text_no_font, 0);
    assert_eq!(stats.effect_runs, 1);
    assert_eq!(stats.effect_fallbacks, 2, "描边与发光各自超限截断各计一次");
    // 半径饱和到 64：3 发光 + 1 描边 + 1 投影 + 1 填充 = 6 条实例。
    assert_eq!(stats.instances, 6, "饱和后仍按 6 层发射");
    assert!(px.iter().any(|&b| b != 0), "必须仍然画出内容");
}

#[test]
fn empty_text_run_with_effects_does_not_panic() {
    let mut style = base_style();
    style.outline_px = 2;
    style.glow_px = 2;
    style.shadow_dx = 3;
    let Some((stats, _px)) = render_once(style, "") else { return };
    assert_eq!(stats.text_runs, 1);
    assert_eq!(stats.text_no_font, 0);
    // 无字形可画：不发射实例，也不崩。
    assert_eq!(stats.instances, 0);
}

#[test]
fn effect_counters_sum_across_runs_and_only_real_fallbacks_count() {
    let Some(mut c) = headless() else { return };
    register(&mut c);
    let mut normal = base_style();
    normal.outline_px = 2;
    normal.outline_color = 0xFFFF_0000;
    let mut clamped = base_style();
    clamped.glow_px = 255;
    clamped.outline_color = 0xFF00_00FF;

    let mut b = FrameBuilder::new(128, 64);
    b.background(0xFF00_0000);
    b.text_style(normal);
    b.text_style(clamped);
    let (off0, len0) = b.push_text("A");
    b.text_run(TextRun {
        box_: [4.0, 4.0, 52.0, 48.0],
        str_off: off0,
        str_len: len0,
        style_id: 0,
        color_argb: 0xFFFF_FFFF,
        flags: 0,
        pad: 0,
        pad2: 0,
        clip: Default::default(),
    });
    let (off1, len1) = b.push_text("B");
    b.text_run(TextRun {
        box_: [64.0, 4.0, 52.0, 48.0],
        str_off: off1,
        str_len: len1,
        style_id: 1,
        color_argb: 0xFFFF_FFFF,
        flags: 0,
        pad: 0,
        pad2: 0,
        clip: Default::default(),
    });
    let bytes = b.encode();
    let f = Frame::decode(&bytes).unwrap();
    let stats = c.submit_and_wait(&f);
    assert_eq!(stats.text_runs, 2);
    assert_eq!(stats.effect_runs, 2, "两条带效果 run 必须相加");
    assert_eq!(stats.effect_fallbacks, 1, "只有超限的发光一次计入退化");
    assert!(stats.instances > 2, "两条 run 的效果层必须真实发射");
}
