//! 离屏历史帧分段耗时探针（`KOTERA_BENCH=1` 才跑；默认 `cargo test` 忽略）。
//!
//! 目的：把「行数 × 单帧提交耗时」测出来，定位成本落在 canvas 上传/实例化/渲染哪一段。
//! 只观测，不改变渲染结果；分段口径见 `canvas::probe::FrameProbe`。
//!
//! 跑法（cargo test 不会自动执行忽略用例）：
//! ```sh
//! KOTERA_WGPU_PROBE=1 KOTERA_BENCH=1 cargo test --offline -p canvas --test bench_history -- --nocapture --ignored
//! ```
use canvas::{Canvas, CanvasConfig};
use frame_ir::{Clip, Frame, FrameBuilder, TextRun, TextStyle};

fn font_bytes() -> Vec<u8> {
    std::fs::read(concat!(
        env!("CARGO_MANIFEST_DIR"),
        "/../../render/src/main/resources/fonts/sarasa-mono-sc-subset.ttf"
    ))
    .expect("Sarasa 子集必须随仓库")
}

fn headless(w: u32, h: u32) -> Option<Canvas> {
    let mut cfg = CanvasConfig::new(w, h);
    cfg.atlas_size = 256;
    cfg.atlas_pages = 16;
    match Canvas::headless(cfg) {
        Ok(c) => Some(c),
        Err(e) => {
            eprintln!("跳过：本机无 headless adapter（{e}）");
            None
        }
    }
}

/// 构造 `rows` 条文本 run 的帧；`unique` 时每行文本不同（冷整形），否则全行同串（热缓存）。
fn build_bytes(w: u32, h: u32, rows: usize, unique: bool) -> Vec<u8> {
    let mut b = FrameBuilder::new(w, h);
    b.background(0xFF00_0000);
    b.text_style(TextStyle {
        size_q: 320,
        weight: 400,
        wrap: 1,
        ..TextStyle::default()
    });
    let line_h = 15.0_f32;
    for i in 0..rows {
        let text = if unique {
            format!("eraTW 中文 ABC 123 行 {i:04}")
        } else {
            "eraTW 中文 ABC 123".to_string()
        };
        let (off, len) = b.push_text(&text);
        b.text_run(TextRun {
            box_: [4.0, (i as f32) * line_h, (w as f32 - 8.0), line_h],
            str_off: off,
            str_len: len,
            style_id: 0,
            color_argb: 0xFFFF_FFFF,
            flags: 0,
            pad: 0,
            pad2: 0,
            clip: Clip::default(),
        });
    }
    b.encode()
}

fn median(v: &[u64]) -> u64 {
    let mut s = v.to_vec();
    s.sort_unstable();
    s[s.len() / 2]
}

#[test]
#[ignore = "需 KOTERA_BENCH=1 显式运行；离屏分段耗时基准"]
fn bench_history_rows_per_frame() {
    if std::env::var("KOTERA_BENCH").map(|v| v.trim() != "1").unwrap_or(true) {
        return;
    }
    std::env::set_var("KOTERA_WGPU_PROBE", "1");

    let resolutions: &[(u32, u32, &str)] = &[(960, 540, "960x540"), (1600, 900, "1600x900")];
    let rows: &[usize] = &[50, 200, 1000];
    const REPEAT: usize = 5;

    println!("resolution,rows,unique,build_us,render_us,total_us,instances,glyph_uploads");
    for &(w, h, label) in resolutions {
        let Some(mut canvas) = headless(w, h) else { return };
        canvas.register_font("Sarasa Mono SC", font_bytes());
        for &n in rows {
            for unique in [false, true] {
                let bytes = build_bytes(w, h, n, unique);
                let frame = Frame::decode(&bytes).expect("帧可解码");
                // 预热：填满布局/光栅缓存，避免首轮冷启动污染读数。
                for _ in 0..2 {
                    canvas.submit_and_wait(&frame);
                }
                let mut build = Vec::with_capacity(REPEAT);
                let mut render = Vec::with_capacity(REPEAT);
                let mut total = Vec::with_capacity(REPEAT);
                let mut inst = 0u32;
                let mut ups = 0u32;
                for _ in 0..REPEAT {
                    let stats = canvas.submit_and_wait(&frame);
                    let p = canvas.last_probe;
                    build.push(p.build_ns);
                    render.push(p.render_ns);
                    total.push(p.total_ns);
                    inst = stats.instances;
                    ups = stats.glyph_uploads;
                }
                let us = |ns: u64| (ns as f64 / 1000.0).round() as u64;
                println!(
                    "{label},{n},{unique},{},{},{},{inst},{ups}",
                    us(median(&build)),
                    us(median(&render)),
                    us(median(&total))
                );
            }
        }
    }
}
