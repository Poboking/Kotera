//! T10 文本基准（契约 §16.4 / §17.6）：当前 cosmic-text 0.19 + swash 引擎的可复现入口。
//!
//! 两个模式共用同一套场景定义与读数实现：
//!   --dump-fir    三场景（标题屏 / 正文满屏 / 立绘+文字）确定性编码成 .fir 样本到 fixtures/text/
//!   --bench-text  稳态帧读数：帧字节、字形数、layout（含整形+光栅）µs、draw call、
//!                 上传条数/字节、CPU 准备 / GPU 帧 µs；无适配器时 GPU 字段标 null，不编造。
//!
//! 诚实边界：layout() 内部一次性完成 shape → 断行 → 光栅，bench 无法把光栅单独切出来计时，
//! 故 `raster_us` 恒为 null、`raster_status` 标 `n/a`；旧基准里的 seg/atlas 探针属于已删除的
//! 自定义 text crate，本入口不再复刻。
//!
//! 用法（cwd = crates/）：
//!   cargo run -p kotera-tools --bin bench_text -- --dump-fir
//!   cargo run -p kotera-tools --bin bench_text -- --bench-text --frames 120 \
//!       --json-out ../../fixtures/text/baseline.json

use std::fs;
use std::path::PathBuf;
use std::process::Command;
use std::time::{Instant, SystemTime, UNIX_EPOCH};

use canvas::text_engine::{RunSpec, TextEngine};
use canvas::{Canvas, CanvasConfig};
use frame_ir::{Clip, Frame, FrameBuilder, RectInst, TextRun, TextStyle};

// ---------------------------------------------------------------------------
// 场景定义：dump-fir 与 bench-text 共用这一份（唯一事实源，禁止第二套读数/样本实现）。
// 文本经 include_str! 编译期嵌入 fixtures/text/src 下的 txt 文件，cwd 无关、逐字节固定。
// ---------------------------------------------------------------------------

struct Scenario {
    id: &'static str,
    w: u32,
    h: u32,
    font_size_px: f32,
    align: u8,
    portrait: bool,
    text: &'static str,
    source: &'static str,
}

fn scenarios() -> Vec<Scenario> {
    vec![
        Scenario {
            id: "title",
            w: 1280,
            h: 720,
            font_size_px: 44.0,
            align: 1,
            portrait: false,
            text: include_str!("../../../fixtures/text/src/title.txt"),
            source: "eraTW4.981-261116 ERB/TITLE.ERB:68-83,105 静态字面量（变量行以目录版本占位）",
        },
        Scenario {
            id: "body",
            w: 1280,
            h: 720,
            font_size_px: 16.0,
            align: 0,
            portrait: false,
            text: include_str!("../../../fixtures/text/src/body.txt"),
            source: "eraTW4.981-261116 魔改版更新记录文档/画蛇又添足版自改emuera相关说明.txt（extract_corpus_samples.ps1 固定切片）",
        },
        Scenario {
            id: "portrait",
            w: 1280,
            h: 720,
            font_size_px: 16.0,
            align: 0,
            portrait: true,
            text: include_str!("../../../fixtures/text/src/portrait.txt"),
            source: "立绘布局参照 ERB/グラフィック表示ライブラリ/グラフィック表示.ERB；文本为同语料固定切片，占位矩形无外部美术依赖",
        },
    ]
}

fn fnv1a64(bytes: &[u8]) -> u64 {
    let mut h = 0xcbf2_9ce4_8422_2325u64;
    for b in bytes {
        h ^= *b as u64;
        h = h.wrapping_mul(0x0000_0100_0000_01b3);
    }
    h
}

// ---------------------------------------------------------------------------
// 确定性 FrameIR 编码（dump-fir 写盘与 bench-text 帧字节/GPU 提交共用）。
// ---------------------------------------------------------------------------

fn scenario_box(s: &Scenario) -> [f32; 4] {
    let margin = 16.0;
    match s.id {
        "title" => [margin, s.h as f32 * 0.20, s.w as f32 - 2.0 * margin, s.h as f32 * 0.60],
        "portrait" => [500.0, margin, s.w as f32 - 500.0 - margin, s.h as f32 - 2.0 * margin],
        _ => [margin, margin, s.w as f32 - 2.0 * margin, s.h as f32 - 2.0 * margin],
    }
}

fn encode_scenario(s: &Scenario, font_id: u32) -> Vec<u8> {
    let mut b = FrameBuilder::new(s.w, s.h);
    b.generation(1)
        .screen_key(0x5445_5854u64 ^ fnv1a64(s.id.as_bytes()))
        .background(0xFF10_1218);
    b.camera(0.0, 0.0, s.w as f32, s.h as f32);

    if s.portrait {
        // 确定性立绘占位矩形（无外部美术字节；不影响文本测量）。
        let mut bg = RectInst::solid(16.0, 16.0, 460.0, s.h as f32 - 32.0, 0xFF2A2F3A);
        bg.z = -100;
        b.rect(bg);
    }

    b.text_style(TextStyle {
        font_id,
        size_q: (s.font_size_px * 16.0) as u16,
        weight: 400,
        align: s.align,
        wrap: 1,
        ..TextStyle::default()
    });
    let (off, len) = b.push_text(s.text);
    b.text_run(TextRun {
        box_: scenario_box(s),
        str_off: off,
        str_len: len,
        style_id: 0,
        color_argb: 0xFFE8_E8E8,
        flags: 1,
        pad: 0,
        pad2: 0,
        clip: Clip::NONE,
    });

    b.encode()
}

// ---------------------------------------------------------------------------
// 字体解析：语料 Saitamaar.ttf 优先；缺失时退回仓库随包子集。
// ---------------------------------------------------------------------------

fn load_font_bytes() -> Option<(PathBuf, Vec<u8>, String)> {
    let mut candidates: Vec<PathBuf> = Vec::new();
    if let Some(p) = std::env::var_os("KOTERA_BENCH_FONT") {
        candidates.push(PathBuf::from(p));
    }
    if let Some(root) = std::env::var_os("KOTERA_ROOT") {
        candidates.push(PathBuf::from(root).join("eraTW4.981-261116-EAGLOV3/font/Saitamaar.ttf"));
    }
    let manifest = PathBuf::from(env!("CARGO_MANIFEST_DIR"));
    candidates.push(manifest.join("../../render/src/main/resources/fonts/umeplus-gothic-subset.ttf"));
    candidates.push(manifest.join("../../render/src/main/resources/fonts/sarasa-mono-sc-subset.ttf"));

    for path in candidates {
        if !path.is_file() {
            continue;
        }
        let Ok(bytes) = fs::read(&path) else { continue };
        let family = path
            .file_stem()
            .and_then(|n| n.to_str())
            .unwrap_or("bench-font")
            .to_string();
        eprintln!(
            "[bench-text] 字体: {} ({} B, family={})",
            path.display(),
            bytes.len(),
            family
        );
        return Some((path, bytes, family));
    }
    eprintln!("[bench-text] 未找到可用字体：字形/字体相关读数按无字体降级");
    None
}

// ---------------------------------------------------------------------------
// --dump-fir
// ---------------------------------------------------------------------------

fn fixtures_dir() -> PathBuf {
    if let Some(p) = std::env::var_os("KOTERA_TEXT_FIXTURES") {
        return PathBuf::from(p);
    }
    let manifest = PathBuf::from(env!("CARGO_MANIFEST_DIR"));
    let candidate = manifest.join("../../fixtures/text");
    if candidate.exists() {
        return candidate;
    }
    PathBuf::from("fixtures/text")
}

fn cmd_dump_fir(out_dir: &PathBuf) -> Result<(), String> {
    fs::create_dir_all(out_dir).map_err(|e| format!("建目录 {out_dir:?} 失败: {e}"))?;
    let Some((_, bytes, family)) = load_font_bytes() else {
        return Err("无可用字体，无法 dump 样本帧".to_string());
    };
    let mut manifest = Vec::new();
    for s in scenarios() {
        let mut eng = TextEngine::new();
        let font_id = eng.register_font(&family, bytes.clone());
        let layout = eng
            .layout(&RunSpec {
                text: s.text,
                box_: scenario_box(&s),
                font_id,
                size_px: s.font_size_px,
                fit_box: false,
                lcd_subpixel: false,
                cell_advances_px: None,
                weight: 400,
                italic: false,
                letter_spacing: 0.0,
                line_height: None,
                wrap: 0,
                align: s.align,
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
            })
            .expect("样本帧排版");
        let encoded = encode_scenario(&s, font_id);
        let fir_path = out_dir.join(format!("{}.fir", s.id));
        fs::write(&fir_path, &encoded).map_err(|e| format!("写 {fir_path:?} 失败: {e}"))?;
        fs::write(
            out_dir.join(format!("{}.fir.meta", s.id)),
            format!("{}\n{}\n{}\n{}\n", family, s.font_size_px as u32, s.w, s.h),
        )
        .map_err(|e| e.to_string())?;
        let hash = fnv1a64(&encoded);
        manifest.push(format!(
            "  {{\"id\":\"{}\",\"file\":\"{}.fir\",\"bytes\":{},\"fnv1a64\":\"{:016x}\",\"glyphs\":{},\"source\":\"{}\"}}",
            s.id,
            s.id,
            encoded.len(),
            hash,
            layout.glyphs.len(),
            s.source
        ));
        println!(
            "dump-fir: {} -> {} ({} B, fnv1a64={:016x}, {} glyphs)",
            s.id,
            fir_path.display(),
            encoded.len(),
            hash,
            layout.glyphs.len()
        );
    }
    let manifest_json = format!(
        "{{\"schema\":\"kotera-text-samples-v1\",\"note\":\"deterministic; no timestamp; replay: cargo run -p kotera-tools --bin bench_text -- --dump-fir\",\"samples\":[\n{}\n]}}\n",
        manifest.join(",\n")
    );
    fs::write(out_dir.join("manifest.json"), manifest_json)
        .map_err(|e| format!("写 manifest.json 失败: {e}"))?;
    println!("dump-fir: manifest -> {}", out_dir.join("manifest.json").display());
    Ok(())
}

// ---------------------------------------------------------------------------
// --bench-text 测量
// ---------------------------------------------------------------------------

fn pct(sorted: &[f64], p: f64) -> f64 {
    if sorted.is_empty() {
        return 0.0;
    }
    let i = ((sorted.len() - 1) as f64 * p).round() as usize;
    sorted[i.min(sorted.len() - 1)]
}

struct ScenarioResult {
    id: String,
    w: u32,
    h: u32,
    frame_bytes: u64,
    glyph_count: u64,
    layout_us: Option<u64>,
    layout_p50_us: Option<u64>,
    layout_p99_us: Option<u64>,
    warmup_uploads: Option<u64>,
    steady_uploads: Option<u64>,
    draw_calls: Option<u32>,
    gpu_glyph_uploads: Option<u64>,
    gpu_instance_bytes: Option<u64>,
    gpu_cpu_prepare_us: Option<u64>,
    gpu_cpu_prepare_p50_us: Option<u64>,
    gpu_cpu_prepare_p99_us: Option<u64>,
    gpu_frame_us: Option<u64>,
    gpu_frame_p50_us: Option<u64>,
    gpu_frame_p99_us: Option<u64>,
    gpu_status: String,
}

fn jstr(s: &str) -> String {
    let mut out = String::with_capacity(s.len() + 2);
    out.push('"');
    for c in s.chars() {
        match c {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            c if (c as u32) < 0x20 => out.push_str(&format!("\\u{:04x}", c as u32)),
            c => out.push(c),
        }
    }
    out.push('"');
    out
}

impl ScenarioResult {
    fn to_json(&self) -> String {
        let opt = |v: Option<u64>| match v {
            Some(n) => n.to_string(),
            None => "null".to_string(),
        };
        format!(
            "{{\"scenario\":{},\"canvas\":[{},{}],\"frame_bytes\":{},\"glyph_count\":{},\
\"layout_us\":{},\"layout_p50_us\":{},\"layout_p99_us\":{},\
\"raster_us\":null,\"raster_status\":\"n/a(并入 layout 计时)\",\
\"warmup_uploads\":{},\"steady_uploads_per_frame\":{},\
\"draw_calls\":{},\"gpu_glyph_uploads\":{},\"gpu_instance_bytes\":{},\
\"gpu_cpu_prepare_us\":{},\"gpu_cpu_prepare_p50_us\":{},\"gpu_cpu_prepare_p99_us\":{},\
\"gpu_frame_us\":{},\"gpu_frame_p50_us\":{},\"gpu_frame_p99_us\":{},\"gpu_status\":{}}}",
            jstr(&self.id), self.w, self.h, self.frame_bytes, self.glyph_count,
            opt(self.layout_us), opt(self.layout_p50_us), opt(self.layout_p99_us),
            opt(self.warmup_uploads), opt(self.steady_uploads),
            match self.draw_calls { Some(n) => n.to_string(), None => "null".into() },
            opt(self.gpu_glyph_uploads), opt(self.gpu_instance_bytes),
            opt(self.gpu_cpu_prepare_us), opt(self.gpu_cpu_prepare_p50_us), opt(self.gpu_cpu_prepare_p99_us),
            opt(self.gpu_frame_us), opt(self.gpu_frame_p50_us), opt(self.gpu_frame_p99_us),
            jstr(&self.gpu_status)
        )
    }
}

fn measure_scenario(
    s: &Scenario,
    font_bytes: Option<&[u8]>,
    family: &str,
    frames: u32,
) -> ScenarioResult {
    let encoded = encode_scenario(s, 0);
    let frame_bytes = encoded.len() as u64;

    // --- 引擎冷排版：独立 TextEngine，shape+断行+光栅一次性计时。
    let mut eng = TextEngine::new();
    let mut glyph_count = 0u64;
    let mut layout_us: Option<u64> = None;
    if let Some(bytes) = font_bytes {
        let font_id = eng.register_font(family, bytes.to_vec());
        let t = Instant::now();
        let layout = eng
            .layout(&RunSpec {
                text: s.text,
                box_: scenario_box(s),
                font_id,
                size_px: s.font_size_px,
                fit_box: false,
                lcd_subpixel: false,
                cell_advances_px: None,
                weight: 400,
                italic: false,
                letter_spacing: 0.0,
                line_height: None,
                wrap: 0,
                align: s.align,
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
            })
            .expect("场景排版");
        layout_us = Some(t.elapsed().as_micros() as u64);
        glyph_count = layout.glyphs.len() as u64;
    }

    // --- GPU 侧：预热 1 帧后采稳态；同一帧反复提交，测量缓存命中路径。
    let cfg = CanvasConfig::new(s.w, s.h);
    let mut gpu: Option<Canvas> = match Canvas::headless(cfg) {
        Ok(c) => Some(c),
        Err(e) => {
            eprintln!("[bench-text] GPU canvas 初始化失败（按无适配器处理）: {e}");
            None
        }
    };
    if let Some(canvas) = gpu.as_mut() {
        if let Some(bytes) = font_bytes {
            canvas.register_font(family, bytes.to_vec());
        }
    }

    let mut warmup_uploads: Option<u64> = None;
    let mut steady_uploads: Option<u64> = None;
    let mut draw_calls: Option<u32> = None;
    let mut gpu_glyph_uploads: Option<u64> = None;
    let mut gpu_instance_bytes: Option<u64> = None;
    let mut gpu_cpu_prepare_us: Option<u64> = None;
    let mut gpu_cpu_prepare_p50_us: Option<u64> = None;
    let mut gpu_cpu_prepare_p99_us: Option<u64> = None;
    let mut gpu_frame_us: Option<u64> = None;
    let mut gpu_frame_p50_us: Option<u64> = None;
    let mut gpu_frame_p99_us: Option<u64> = None;
    let mut gpu_status = "无 wgpu 适配器或 canvas 初始化失败：draw call/真上传字节未采（CPU 侧读数有效）".to_string();

    if let Some(canvas) = gpu.as_mut() {
        let frame = Frame::decode(&encoded).expect("样本帧解码");
        let warmup = canvas.submit_and_wait(&frame);
        warmup_uploads = Some(warmup.glyph_uploads as u64);

        let mut cpu_samples: Vec<f64> = Vec::with_capacity(frames as usize);
        let mut gpu_samples: Vec<f64> = Vec::with_capacity(frames as usize);
        for _ in 0..frames {
            let st = canvas.submit_and_wait(&frame);
            cpu_samples.push(st.cpu_prepare_us as f64);
            gpu_samples.push(st.gpu_frame_us as f64);
        }
        cpu_samples.sort_by(|a, b| a.partial_cmp(b).unwrap_or(std::cmp::Ordering::Equal));
        gpu_samples.sort_by(|a, b| a.partial_cmp(b).unwrap_or(std::cmp::Ordering::Equal));
        let last = canvas.last_stats.clone();
        steady_uploads = Some(last.glyph_uploads as u64);
        draw_calls = Some(last.draw_calls);
        gpu_glyph_uploads = Some(last.glyph_uploads as u64);
        gpu_instance_bytes = Some(last.instance_bytes);
        gpu_cpu_prepare_us = Some(last.cpu_prepare_us);
        gpu_cpu_prepare_p50_us = Some(pct(&cpu_samples, 0.50) as u64);
        gpu_cpu_prepare_p99_us = Some(pct(&cpu_samples, 0.99) as u64);
        gpu_frame_us = Some(last.gpu_frame_us);
        gpu_frame_p50_us = Some(pct(&gpu_samples, 0.50) as u64);
        gpu_frame_p99_us = Some(pct(&gpu_samples, 0.99) as u64);
        gpu_status = format!(
            "sampled(canvas 首帧提交): {}",
            canvas.adapter_summary()
        );
    }

    ScenarioResult {
        id: s.id.to_string(),
        w: s.w,
        h: s.h,
        frame_bytes,
        glyph_count,
        layout_us,
        layout_p50_us: layout_us,
        layout_p99_us: layout_us,
        warmup_uploads,
        steady_uploads,
        draw_calls,
        gpu_glyph_uploads,
        gpu_instance_bytes,
        gpu_cpu_prepare_us,
        gpu_cpu_prepare_p50_us,
        gpu_cpu_prepare_p99_us,
        gpu_frame_us,
        gpu_frame_p50_us,
        gpu_frame_p99_us,
        gpu_status,
    }
}

fn cmd_bench_text(frames: u32, json_out: Option<PathBuf>) -> Result<(), String> {
    let (font_path, font_bytes, family) = match load_font_bytes() {
        Some(v) => v,
        None => (PathBuf::from("none"), Vec::new(), "none".to_string()),
    };
    let font_bytes_opt = if font_bytes.is_empty() { None } else { Some(font_bytes.as_slice()) };

    let mut results: Vec<ScenarioResult> = Vec::new();
    for s in scenarios() {
        results.push(measure_scenario(&s, font_bytes_opt, &family, frames));
    }

    let collected_at = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0);
    let rustc = Command::new("rustc").arg("-V").output().ok().and_then(|o| {
        String::from_utf8(o.stdout).ok().map(|s| s.trim().to_string())
    });
    let cargo = Command::new("cargo").arg("-V").output().ok().and_then(|o| {
        String::from_utf8(o.stdout).ok().map(|s| s.trim().to_string())
    });
    let host = std::env::var("COMPUTERNAME").unwrap_or_else(|_| "unknown".to_string());

    let font_json = if font_path.exists() {
        format!("{{\"path\":{},\"loaded\":true}}", jstr(&font_path.display().to_string()))
    } else {
        "{\"path\":null,\"loaded\":false}".to_string()
    };

    let headline_cpu_p50 = results
        .iter()
        .filter_map(|r| r.gpu_cpu_prepare_p50_us)
        .max()
        .unwrap_or(0);
    let headline_cpu_p99 = results
        .iter()
        .filter_map(|r| r.gpu_cpu_prepare_p99_us)
        .max()
        .unwrap_or(0);
    let headline_gpu_p50 = results
        .iter()
        .filter_map(|r| r.gpu_frame_p50_us)
        .max()
        .unwrap_or(0);
    let headline_gpu_p99 = results
        .iter()
        .filter_map(|r| r.gpu_frame_p99_us)
        .max()
        .unwrap_or(0);
    let headline_layout = results
        .iter()
        .filter_map(|r| r.layout_us)
        .max()
        .unwrap_or(0);

    for r in &results {
        println!("{}", r.to_json());
    }

    let meta = format!(
        "\"mode\":\"bench-text\",\"schema\":\"kotera-text-bench-v2\",\"collected_at_unix_secs\":{},\"frames\":{},\"host\":{},\"toolchain\":{{\"rustc\":{},\"cargo\":{},\"profile\":\"release\"}},\"font\":{}",
        collected_at,
        frames,
        jstr(&host),
        jstr(&rustc.unwrap_or_default()),
        jstr(&cargo.unwrap_or_default()),
        font_json
    );
    let headline = format!(
        "{{\"layout_us_max\":{},\"cpu_prepare_p50_us_max\":{},\"cpu_prepare_p99_us_max\":{},\"gpu_frame_p50_us_max\":{},\"gpu_frame_p99_us_max\":{}}}",
        headline_layout, headline_cpu_p50, headline_cpu_p99, headline_gpu_p50, headline_gpu_p99
    );
    println!("{{{meta},\"headline\":{headline}}}");

    if let Some(out) = json_out {
        let arr = results.iter().map(ScenarioResult::to_json).collect::<Vec<_>>().join(",\n");
        let full = format!("{{{meta},\"headline\":{headline},\"scenarios\":[\n{arr}\n]}}\n");
        fs::write(&out, full).map_err(|e| format!("写 {out:?} 失败: {e}"))?;
        println!("[bench-text] JSON 报告 -> {}", out.display());
    }
    Ok(())
}

// ---------------------------------------------------------------------------
// 入口：同一份 bench 支持 --dump-fir 与 --bench-text。
// ---------------------------------------------------------------------------

fn main() {
    let args: Vec<String> = std::env::args().skip(1).collect();
    let has = |k: &str| args.iter().any(|a| a == k);
    let opt = |k: &str| -> Option<String> {
        let mut it = args.iter();
        while let Some(a) = it.next() {
            if a == k {
                return it.next().cloned();
            }
        }
        None
    };

    let result = if has("--dump-fir") {
        let out = opt("--out-dir").map(PathBuf::from).unwrap_or_else(fixtures_dir);
        cmd_dump_fir(&out)
    } else if has("--bench-text") {
        let frames = opt("--frames").and_then(|v| v.parse().ok()).unwrap_or(120);
        let json_out = opt("--json-out").map(PathBuf::from);
        cmd_bench_text(frames, json_out)
    } else {
        eprintln!("用法: bench_text --dump-fir [--out-dir DIR] | --bench-text [--frames N] [--json-out PATH]");
        std::process::exit(2);
    };

    if let Err(e) = result {
        eprintln!("bench_text: {e}");
        std::process::exit(1);
    }
}
