//! 富文本与变换能力的端到端回归：省略号、对齐、缩进、RTL、OpenType feature、竖排装饰线、
//! 上划线、ruby、旋转四边形、RectInst 渐变字段。
use canvas::text_engine::{RunSpec, TextEngine};
use canvas::{Canvas, CanvasConfig};
use frame_ir::{
    quad_flags, text_style_flags, Clip, Frame, FrameBuilder, GradientStop, QuadInst, RectInst,
    Ruby, TextRun, TextStyle,
};

fn font_bytes() -> Vec<u8> {
    std::fs::read(concat!(
        env!("CARGO_MANIFEST_DIR"),
        "/../../render/src/main/resources/fonts/sarasa-mono-sc-subset.ttf"
    ))
    .expect("gothic 字体子集必须随仓库")
}

fn engine() -> (TextEngine, u32) {
    let mut e = TextEngine::new();
    let id = e.register_font("MS Gothic", font_bytes());
    (e, id)
}

fn spec<'a>(text: &'a str, box_: [f32; 4], id: u32, size: f32) -> RunSpec<'a> {
    RunSpec {
        text,
        box_,
        font_id: id,
        size_px: size,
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
    }
}

fn headless(w: u32, h: u32) -> Option<Canvas> {
    let mut cfg = CanvasConfig::new(w, h);
    cfg.atlas_size = 256;
    cfg.atlas_pages = 2;
    Canvas::headless(cfg).ok()
}

#[test]
fn ellipsis_limits_lines_and_emits_ellipsis_glyph() {
    let (mut e, id) = engine();
    let size = 24.0f32;
    let mut s = spec("ああああああああああ", [0.0, 0.0, size * 2.0, size * 5.0], id, size);
    s.wrap = 0;
    s.max_lines = Some(2);
    s.ellipsis = true;
    let layout = e.layout(&s).expect("ellipsis layout");
    assert!(layout.lines <= 2, "省略号布局不得超过 max_lines: {}", layout.lines);
    assert!(layout.lines >= 1);

    let mut ell = spec("…", [0.0, 0.0, 100.0, 40.0], id, size);
    ell.align = 0;
    let ell_layout = e.layout(&ell).expect("ellipsis glyph");
    let ell_ids: Vec<u16> = ell_layout.glyphs.iter().map(|g| g.glyph_id).collect();
    assert!(
        layout.glyphs.iter().any(|g| ell_ids.contains(&g.glyph_id)),
        "截断末行必须真的画出 U+2026 字形"
    );
}

#[test]
fn justify_spreads_line_to_box_edge() {
    let (mut e, id) = engine();
    let size = 24.0f32;
    let box_ = [0.0, 0.0, size * 4.0 + 12.0, size * 3.0];
    let mut plain = spec("あいうえおかきく", box_, id, size);
    plain.wrap = 0;
    let mut just = plain.clone();
    just.align = 3;
    let p = e.layout(&plain).expect("plain");
    let j = e.layout(&just).expect("justify");
    assert!(p.lines >= 2 && j.lines >= 2, "样本必须折成多行");
    let p_right = p.line_rules[0].right;
    let j_right = j.line_rules[0].right;
    assert!(
        j_right > p_right + 2.0,
        "justify 非末行应铺到盒右缘：plain={p_right}, justify={j_right}"
    );
}

#[test]
fn first_and_hanging_indent_shift_lines() {
    let (mut e, id) = engine();
    let size = 24.0f32;
    let box_ = [10.0, 0.0, size * 3.0, size * 3.0];
    let mut s = spec("あいうえおかきく", box_, id, size);
    s.wrap = 0;
    s.first_indent = 20.0;
    s.hanging_indent = 8.0;
    let layout = e.layout(&s).expect("indent");
    assert!(layout.lines >= 2);
    let gx = |y: f32| {
        layout
            .glyphs
            .iter()
            .filter(|g| (g.y - y).abs() < 1.0)
            .map(|g| g.x)
            .fold(f32::INFINITY, f32::min)
    };
    let first = layout.line_rules[0].baseline;
    let second = layout.line_rules[1].baseline;
    let _ = (gx(first), gx(second));
    // CAP-50：排版/装饰线坐标相对盒左上角（不再含 box_[0]）。
    assert!(
        (layout.line_rules[0].left - 20.0).abs() < 1.0,
        "首行左缘应吃 first_indent（相对盒左）: {}",
        layout.line_rules[0].left
    );
    assert!(
        (layout.line_rules[1].left - 8.0).abs() < 1.0,
        "后续行左缘应吃 hanging_indent（相对盒左）: {}",
        layout.line_rules[1].left
    );
}

#[test]
fn rtl_flag_reverses_cluster_order() {
    let (mut e, id) = engine();
    let size = 24.0f32;
    let box_ = [0.0, 0.0, 200.0, 40.0];
    let ltr = spec("abc", box_, id, size);
    let mut rtl = ltr.clone();
    rtl.rtl = true;
    let a = e.layout(&ltr).expect("ltr");
    let b = e.layout(&rtl).expect("rtl");
    let ax0 = a.cluster_spans.iter().map(|s| s.x0).fold(f32::INFINITY, f32::min);
    let bx0 = b.cluster_spans.iter().map(|s| s.x0).fold(f32::INFINITY, f32::min);
    assert!(
        bx0 > ax0 + 10.0,
        "RTL 段应整体靠右/反转方向：ltr x0={ax0}, rtl x0={bx0}"
    );
}

#[test]
fn feature_bits_reach_shaping_cache_key() {
    let (mut e, id) = engine();
    let size = 24.0f32;
    let box_ = [0.0, 0.0, 200.0, 40.0];
    let mut off = spec("fi", box_, id, size);
    let mut on = off.clone();
    on.features_on = 1 << 0; // liga
    off.features_off = 1 << 0;
    let _ = e.layout(&off).expect("liga off");
    let _ = e.layout(&on).expect("liga on");
    let (n_layout, _) = e.cache_len();
    assert_eq!(n_layout, 2, "feature 开关必须分缓存槽，不能复用同一布局");
}

#[test]
fn vertical_wrapped_columns_emit_per_column_decorations() {
    let (mut e, id) = engine();
    let size = 24.0f32;
    let mut s = spec("あいうえお", [0.0, 0.0, 40.0, size * 2.5], id, size);
    s.vertical = true;
    s.wrap = 0;
    let layout = e.layout(&s).expect("vertical");
    assert!(layout.lines >= 2, "竖排超出盒高必须分列");
    assert_eq!(layout.vertical_rules.len(), layout.lines as usize);
    assert!(layout.vertical_rules.iter().all(|r| r.bottom > r.top));
    assert!(layout.line_rules.is_empty());
}

#[test]
fn overline_renders_pixels_above_glyph() {
    let Some(mut c) = headless(128, 64) else { return };
    c.register_font("kotera-gothic", font_bytes());
    let render = |c: &mut Canvas, flags: u32| {
        let mut b = FrameBuilder::new(128, 64);
        b.background(0xFF00_0000);
        b.text_style(TextStyle {
            size_q: 320,
            weight: 400,
            wrap: 2,
            flags,
            ..TextStyle::default()
        });
        let (off, len) = b.push_text("あ");
        b.text_run(TextRun {
            box_: [8.0, 20.0, 100.0, 32.0],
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
        c.submit_and_wait(&Frame::decode(&bytes).unwrap());
        c.read_pixels()
    };
    let plain = render(&mut c, 0);
    let over = render(&mut c, text_style_flags::OVERLINE);
    let top_of_ink = |px: &[u8]| -> usize {
        (0..64)
            .find(|&y| (0..128).any(|x| px[(y * 128 + x) * 4] > 8))
            .unwrap_or(usize::MAX)
    };
    let p = top_of_ink(&plain);
    let o = top_of_ink(&over);
    assert!(
        o + 2 < p,
        "上划线必须在字形顶之上另起一行：plain top={p}, overline top={o}"
    );
}

#[test]
fn ruby_draws_annotation_above_base_glyphs() {
    let Some(mut c) = headless(160, 88) else { return };
    c.register_font("kotera-gothic", font_bytes());
    let render = |c: &mut Canvas, with_ruby: bool| {
        let mut b = FrameBuilder::new(160, 88);
        b.background(0xFF00_0000);
        b.text_style(TextStyle {
            size_q: 320,
            weight: 400,
            wrap: 2,
            ..TextStyle::default()
        });
        let (off, len) = b.push_text("世界");
        b.text_run(TextRun {
            box_: [16.0, 40.0, 120.0, 36.0],
            str_off: off,
            str_len: len,
            style_id: 0,
            color_argb: 0xFFFF_FFFF,
            flags: 0,
            pad: 0,
            pad2: 0,
            clip: Default::default(),
        });
        if with_ruby {
            let (anno_off, anno_len) = b.push_text("abc");
            b.ruby(Ruby {
                run_index: 0,
                base_off: 0,
                base_len: "世".len() as u32,
                anno_off,
                anno_len,
                size_permille: 500,
                pad: 0,
            });
        }
        let bytes = b.encode();
        c.submit_and_wait(&Frame::decode(&bytes).unwrap());
        c.read_pixels()
    };
    let plain = render(&mut c, false);
    let ruby = render(&mut c, true);
    let top_region_lit = |px: &[u8]| -> usize {
        (24..38)
            .flat_map(|y| (0..160).map(move |x| (y * 160 + x) * 4))
            .filter(|&i| px[i] > 8)
            .count()
    };
    let a = top_region_lit(&plain);
    let b = top_region_lit(&ruby);
    assert!(
        b > a + 20,
        "ruby 注音必须真的画在基字上方：plain={a}, ruby={b}"
    );
}

#[test]
fn rotated_rounded_quad_draws_outside_original_rect() {
    let Some(mut c) = headless(120, 100) else { return };
    let mut b = FrameBuilder::new(120, 100);
    b.background(0xFF00_0000);
    b.quad(QuadInst {
        id: 0,
        dx: 50.0,
        dy: 30.0,
        dw: 20.0,
        dh: 20.0,
        u0: 0.0,
        v0: 0.0,
        u1: 0.0,
        v1: 0.0,
        color: 0xFFFF_FFFF,
        z: 0,
        flags: quad_flags::ROUNDED | quad_flags::ROTATE,
        blend: 32, // ≈45°
        clip: Clip::NONE,
    });
    let bytes = b.encode();
    c.submit_and_wait(&Frame::decode(&bytes).unwrap());
    let px = c.read_pixels();
    let lit = |x: usize, y: usize| px[(y * 120 + x) * 4] > 8;
    assert!(lit(60, 40), "旋转正方形中心必须亮");
    assert!(!lit(52, 32), "旋转后原左上角应落到形外");
    assert!(lit(60, 27), "45° 旋转后上尖角应越出原矩形顶边（y<30）");
}

#[test]
fn rect_gradient_stop_segment_renders_piecewise_gradient() {
    let Some(mut c) = headless(120, 40) else { return };
    let mut b = FrameBuilder::new(120, 40);
    b.background(0xFF00_0000);
    let off = 0u32;
    b.gradient(GradientStop { pos: 0.0, color: 0xFFFF_0000 });
    b.gradient(GradientStop { pos: 0.5, color: 0xFF00_FF00 });
    b.gradient(GradientStop { pos: 1.0, color: 0xFF00_00FF });
    let mut r = RectInst::solid(0.0, 0.0, 120.0, 40.0, 0xFFFF_0000);
    r.gradient_off = off;
    r.gradient_count = 3;
    b.rect(r);
    let bytes = b.encode();
    c.submit_and_wait(&Frame::decode(&bytes).unwrap());
    let px = c.read_pixels();
    let at = |x: usize, y: usize| -> [u8; 4] {
        let i = (y * 120 + x) * 4;
        [px[i], px[i + 1], px[i + 2], px[i + 3]]
    };
    let left = at(6, 20);
    let mid = at(60, 20);
    let right = at(114, 20);
    assert!(left[0] > left[1] && left[0] > left[2], "左段应以红为主: {left:?}");
    assert!(mid[1] > mid[0] && mid[1] > mid[2], "中点应绿: {mid:?}");
    assert!(right[2] > right[0] && right[2] > right[1], "右段应以蓝为主: {right:?}");
}