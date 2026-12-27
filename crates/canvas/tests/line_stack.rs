//! 多行堆叠垂直排布回归：相邻行 ink 不相交，基线按行盒居中、溢出裁在行盒内。
//!
//! 判据：给定字号 `size`、行高 `pitch`，逐行发射 CJK 文本；读回离屏像素，每条行盒内的
//! 亮像素必须落在本行盒纵向区间内（不越到上一行顶、不越到下一行底）。18/18 是本作配置，
//! 20/28、24/28 是非本作字号的不回归口径。

use canvas::{Canvas, CanvasConfig};
use frame_ir::{Frame, FrameBuilder, TextRun, TextStyle};

const ROWS: &[&str] = &[
    "捕虫列表", "能力卡牌", "固有料理", "战斗履历", "实绩解除", "农家设定",
    "重置委托", "重置服装", "采集列表", "出现场所", "单独指导", "档案操作",
];

const X0: f32 = 8.0;
const X1: f32 = 308.0;

fn headless(w: u32, h: u32) -> Option<Canvas> {
    let mut cfg = CanvasConfig::new(w, h);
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

fn font_bytes() -> Vec<u8> {
    std::fs::read(concat!(
        env!("CARGO_MANIFEST_DIR"),
        "/../../render/src/main/resources/fonts/sarasa-mono-sc-subset.ttf"
    ))
    .expect("Sarasa 子集必须随仓库")
}

/// 单组堆叠：发射 `size` 号 / `pitch` 行高的 12 行，返回每条行盒内亮像素的纵向 `(top, bottom)`。
fn stack_rows(c: &mut Canvas, w: u32, h: u32, size: f32, pitch: f32, debug: bool) -> Vec<(f32, f32)> {
    let mut b = FrameBuilder::new(w, h);
    b.background(0xFF00_0000);
    b.text_style(TextStyle {
        size_q: (size * 16.0).round() as u16,
        weight: 400,
        line_height_q: (pitch * 16.0).round() as u16,
        wrap: 0,
        ..TextStyle::default()
    });
    for (i, text) in ROWS.iter().enumerate() {
        let (off, len) = b.push_text(text);
        b.text_run(TextRun {
            box_: [X0, i as f32 * pitch, X1 - X0, pitch],
            str_off: off,
            str_len: len,
            style_id: 0,
            color_argb: 0xFFFF_FFFF,
            flags: 0,
            pad: 0,
            pad2: 0,
            clip: Default::default(),
        });
    }
    let bytes = b.encode();
    let f = Frame::decode(&bytes).expect("decode");
    c.submit_and_wait(&f);

    let buf = c.read_pixels();
    let mut out = Vec::with_capacity(ROWS.len());
    for (i, _) in ROWS.iter().enumerate() {
        let top = i as f32 * pitch;
        let bottom = top + pitch;
        let mut lit_top = f32::MAX;
        let mut lit_bottom = f32::MIN;
        for y in (top as u32)..(bottom.min(h as f32) as u32) {
            let lit_row = (X0 as u32..X1 as u32).any(|x| {
                let o = ((y * w + x) * 4) as usize;
                buf[o] > 40 || buf[o + 3] > 40
            });
            if lit_row {
                lit_top = lit_top.min(y as f32);
                lit_bottom = lit_bottom.max(y as f32);
            }
        }
        out.push((lit_top, lit_bottom));
        if debug {
            println!(
                "size={size} pitch={pitch} row={i}: lit=[{lit_top:.2},{lit_bottom:.2}] box=[{top:.2},{bottom:.2})",
            );
        }
    }
    out
}

#[test]
fn stacked_rows_do_not_overlap() {
    let debug = std::env::var("KOTERA_LINE_DEBUG").is_ok();
    for (w, h, label) in [(960u32, 540u32, "960x540"), (1280, 720, "1280x720")] {
        let Some(mut c) = headless(w, h) else { return };
        c.register_font("Sarasa Mono SC", font_bytes());
        for (size, pitch) in [(18.0f32, 18.0f32), (20.0, 28.0), (24.0, 28.0)] {
            let lit = stack_rows(&mut c, w, h, size, pitch, debug);
            assert_eq!(lit.len(), ROWS.len(), "run 数必须与行数一致");
            for (i, &(top, bottom)) in lit.iter().enumerate() {
                let box_top = i as f32 * pitch;
                let box_bottom = box_top + pitch;
                assert!(
                    top >= box_top - 1e-3,
                    "{label} size={size} pitch={pitch} row={i}: 亮像素顶 {top:.2} 越出盒顶 {box_top:.2}（侵入上一行）",
                );
                assert!(
                    bottom <= box_bottom + 1e-3,
                    "{label} size={size} pitch={pitch} row={i}: 亮像素底 {bottom:.2} 越出盒底 {box_bottom:.2}（侵入下一行）",
                );
            }
            // 相邻行：上行亮像素底 ≤ 下行亮像素顶（不叠字）。
            for win in lit.windows(2) {
                assert!(
                    win[0].1 <= win[1].0 + 1e-3,
                    "{label} size={size} pitch={pitch}: 上行底 {:.2} 越过下行顶 {:.2}（叠字）",
                    win[0].1,
                    win[1].0,
                );
            }
        }
    }
}
