//! S0 桌面 PoC：1000 字单 draw call + p99 + 离屏 PNG。
//!
//! 子命令：
//!   gen     生成一份 1000 字的 FrameIR（SDF 源；无 Kotlin 依赖）
//!   assets  把一张 PNG（或合成艺术图）打成 R13 资源带：RGBA8/BC7/ETC2/ASTC 全套变体 + mip
//!   render  离屏渲染 .fir → PNG（可 `--assets <bundle> --asset-format <档>`）
//!   diff    两张 PNG 的逐像素差（均值 / 最大 / 超阈值计数）
//!   bench   离屏循环渲染，输出 p50/p95/p99 与 draw call 数
//!   window  委派到 `eratw-desktop`（M2 桌面宿主），可 `--shot <png>` 抓上屏帧
//!
//! 用法示例：
//!   cargo run -p demo --release -- gen --font ..\..\render\src\main\resources\fonts\saitamaar-subset.ttf --out s0.fir
//!   cargo run -p demo --release -- assets --synthetic 1024x1400 --out shots --name 立绘A
//!   cargo run -p demo --release -- render --fir shots/立绘A.fir --assets shots/立绘A.watb --asset-format bc7 --out shots/bc7.png
//!   cargo run -p demo --release -- diff --a shots/rgba8.png --b shots/bc7.png --tol 12
//!   cargo run -p demo --release -- bench --fir s0.fir --frames 600

use std::path::PathBuf;
use std::time::Instant;

use canvas::{Canvas, CanvasConfig, images::FormatPolicy};
use frame_ir::{
    font_id, glyph_flags, glyph_id, AssetEntry, Frame, FrameBuilder, GlyphInst, GlyphSpec, QuadInst,
    RectInst, TexFormat,
};

fn main() {
    env_logger::init();
    let args: Vec<String> = std::env::args().skip(1).collect();
    let cmd = args.first().map(String::as_str).unwrap_or("help");
    let opts = Opts::parse(&args[1..]);
    let result = match cmd {
        "gen" => cmd_gen(&opts),
        "assets" => cmd_assets(&opts),
        "render" => cmd_render(&opts),
        "diff" => cmd_diff(&opts),
        "bench" => cmd_bench(&opts),
        "window" => cmd_window(&opts),
        _ => {
            eprintln!("用法: demo <gen|assets|render|diff|bench|window> [--key value]");
            std::process::exit(2);
        }
    };
    if let Err(e) = result {
        eprintln!("demo: {e}");
        std::process::exit(1);
    }
}

struct Opts {
    map: std::collections::HashMap<String, String>,
}

impl Opts {
    fn parse(args: &[String]) -> Self {
        let mut map = std::collections::HashMap::new();
        let mut i = 0;
        while i < args.len() {
            let k = args[i].trim_start_matches("--").to_string();
            let v = args.get(i + 1).cloned().unwrap_or_default();
            map.insert(k, v);
            i += 2;
        }
        Self { map }
    }

    fn get(&self, k: &str) -> Option<&str> {
        self.map.get(k).map(String::as_str)
    }

    fn get_or(&self, k: &str, d: &str) -> String {
        self.get(k).unwrap_or(d).to_string()
    }

    fn num(&self, k: &str, d: u32) -> u32 {
        self.get(k).and_then(|v| v.parse().ok()).unwrap_or(d)
    }

    /// 后处理参数：缺省全关（Canvas 走原路径）。`--post off` 显式关；
    /// 否则按 `--bloom/--grade/--vignette/--threshold/--tint r,g,b` 逐项覆盖。
    fn post(&self) -> Result<canvas::post::PostFx, String> {
        if self.get("post") == Some("off") {
            return Ok(canvas::post::PostFx::default());
        }
        let mut fx = canvas::post::PostFx::default();
        if let Some(v) = self.get("bloom") {
            fx.bloom = v.parse().map_err(|_| format!("--bloom 不是数字：{v}"))?;
        }
        if let Some(v) = self.get("grade") {
            fx.grade = v.parse().map_err(|_| format!("--grade 不是数字：{v}"))?;
        }
        if let Some(v) = self.get("vignette") {
            fx.vignette = v.parse().map_err(|_| format!("--vignette 不是数字：{v}"))?;
        }
        if let Some(v) = self.get("threshold") {
            fx.threshold = v.parse().map_err(|_| format!("--threshold 不是数字：{v}"))?;
        }
        if let Some(v) = self.get("tint") {
            let parts: Vec<f32> = v.split(',').map(|s| s.parse().unwrap_or(1.0)).collect();
            if parts.len() == 3 {
                fx.tint = [parts[0], parts[1], parts[2]];
            }
        }
        Ok(fx)
    }
}
const SAMPLE: &str = "永世娘移植计划渲染层替换验收样本性能至上适配多平台为二游级画面打基础\
あいうえおかきくけこさしすせそたちつてとなにぬねのはひふへほまみむめもやゆよらりるれろわをん\
一二三四五六七八九十百千万円年月日時分秒曜火水木金土天空海山川森林宮殿城砦騎士魔法剣盾薬草毒\
ＡＢＣＤＥＦＧＨＩＪＫＬＭＮＯＰＱＲＳＴＵＶＷＸＹＺ0123456789";

fn cmd_gen(opts: &Opts) -> Result<(), String> {
    let font_path = opts
        .get("font")
        .map(PathBuf::from)
        .ok_or("gen 需要 --font <ttf>")?;
    let family = opts.get_or("family", "Saitamaar");
    let size = opts.num("size", 24);
    let cols = opts.num("cols", 40);
    let rows = opts.num("rows", 25);
    let out = opts.get_or("out", "s0.fir");
    let width = opts.num("width", 1280);
    let height = opts.num("height", 720);

    let bytes = std::fs::read(&font_path).map_err(|e| format!("读字体失败: {e}"))?;
    let fid = font_id(&family);
    let mut b = FrameBuilder::new(width, height);
    b.generation(1).screen_key(0x5330_0001).background(0xFF10_1218);
    b.camera(0.0, 0.0, width as f32, height as f32);
    let mut bg = RectInst::solid(0.0, 0.0, width as f32, height as f32, 0xFF10_1218);
    bg.z = -100;
    b.rect(bg);

    let chars: Vec<char> = SAMPLE.chars().collect();
    let cell_w = (size as f32) * 0.95;
    let cell_h = (size as f32) * 1.35;
    let margin = 12.0f32;
    let mut n = 0u32;
    'outer: for row in 0..rows {
        for col in 0..cols {
            let ch = chars[(n as usize) % chars.len()];
            let cp = ch as u32;
            let id = glyph_id(&family, 0, cp, size);
            let mut spec = GlyphSpec::new(fid, 0, cp, size);
            spec.id = id;
            b.spec(spec);
            let x = margin + col as f32 * cell_w;
            let baseline = margin + row as f32 * cell_h + size as f32;
            let mut g = GlyphInst::new(id, x, baseline, size as f32, size as f32, 0xFFE8_E8E8);
            g.flags = glyph_flags::BASELINE | glyph_flags::SDF;
            b.glyph(g);
            n += 1;
            if n >= cols * rows {
                break 'outer;
            }
        }
    }
    let data = b.encode();
    std::fs::write(&out, &data).map_err(|e| format!("写 {out} 失败: {e}"))?;
    // 字体字节带外传给渲染核心（demo 直接把路径记在 sidecar 里）
    std::fs::write(format!("{out}.font"), &bytes).map_err(|e| e.to_string())?;
    std::fs::write(format!("{out}.meta"), format!("{family}\n{size}\n{width}\n{height}\n"))
        .map_err(|e| e.to_string())?;
    println!(
        "gen: {n} glyphs, {} bytes → {out}（字体 {} B）",
        data.len(),
        bytes.len()
    );
    Ok(())
}

/// 合成「类立绘」测试图：双色渐变 + 软圆 + 细节环 + 半透明边。
///
/// 为什么自带合成图：R13 的验收不能依赖外部美术资产（仓库里没有立绘），
/// 而平滑区（块压缩易出色带）与硬边（易出块状锯齿）都必须出现在同一张图里。
fn synthetic_art(w: u32, h: u32) -> Vec<u8> {
    let mut px = vec![0u8; (w * h * 4) as usize];
    for y in 0..h {
        for x in 0..w {
            let u = x as f32 / (w - 1).max(1) as f32;
            let v = y as f32 / (h - 1).max(1) as f32;
            let r = ((u - 0.5f32).powi(2) + (v - 0.5f32).powi(2)).sqrt();
            let ring = if (r - 0.28).abs() < 0.02 { 80.0 } else { 0.0 };
            let a = ((0.34 - r) * 10.0).clamp(0.0, 1.0);
            let i = ((y * w + x) * 4) as usize;
            px[i] = (36.0 + 190.0 * u + ring).min(255.0) as u8;
            px[i + 1] = (28.0 + 130.0 * v + ring).min(255.0) as u8;
            px[i + 2] = (210.0 - 170.0 * u * v).min(255.0) as u8;
            px[i + 3] = (a * 255.0) as u8;
        }
    }
    px
}

fn parse_tex_format(s: &str) -> Result<TexFormat, String> {
    match s {
        "rgba8" => Ok(TexFormat::Rgba8),
        "bc7" => Ok(TexFormat::Bc7),
        "etc2" => Ok(TexFormat::Etc2Rgba8),
        "astc" => Ok(TexFormat::Astc4x4),
        _ => Err(format!("未知档位 {s}（rgba8|bc7|etc2|astc）")),
    }
}

/// `assets`：一张图 → 资源带（全套变体）+ 引用它的 FrameIR 场景。
fn cmd_assets(opts: &Opts) -> Result<(), String> {
    let name = opts.get_or("name", "立绘A");
    let out_dir = PathBuf::from(opts.get_or("out", "shots"));
    std::fs::create_dir_all(&out_dir).map_err(|e| format!("建目录失败: {e}"))?;

    let (w, h, rgba) = if let Some(png) = opts.get("png") {
        let (w, h, px) = desktop::pngio::read_png(png)?;
        (w, h, px)
    } else {
        let spec = opts.get_or("synthetic", "1024x1400");
        let (ws, hs) = spec.split_once('x').ok_or("--synthetic 需要 <w>x<h>")?;
        let w: u32 = ws.parse().map_err(|_| "--synthetic 宽不是数字")?;
        let h: u32 = hs.parse().map_err(|_| "--synthetic 高不是数字")?;
        (w, h, synthetic_art(w, h))
    };
    if w % 4 != 0 || h % 4 != 0 {
        return Err(format!("{w}x{h} 不是 4 的倍数：压缩档无法整块拷贝，请先补齐"));
    }
    let quality = match opts.get_or("quality", "default").as_str() {
        "fastest" => 0,
        "default" => 2,
        "high" => 4,
        other => return Err(format!("未知 --quality {other}（fastest|default|high）")),
    };
    let surface = imgio::Surface::new(imgio::Format::Rgba8Unorm, w, h, &rgba)
        .map_err(|e| format!("建 Surface 失败: {e}"))?;
    let mut enc = imgio::basis::BasisEncodeOptions::default();
    enc.codec = imgio::basis::BasisCodec::UastcLdr4x4;
    enc.uastc_level = quality;
    enc.mipmaps = true;
    enc.threads = 1; // 资源包可重复：编码确定性与线程数无关
    enc.srgb = false;
    let t = Instant::now();
    let ktx2 = imgio::ktx2::encode_basis(&[surface], &enc, &Default::default())
        .map_err(|e| format!("KTX2/Basis 编码失败: {e}"))?;
    println!(
        "  KTX2(UASTC 4x4): {} B（{:.1} ms）",
        ktx2.len(),
        t.elapsed().as_secs_f64() * 1000.0
    );
    let handle = AssetEntry::handle_for(&name, w, h);
    let ktx2_path = out_dir.join(format!("{name}.ktx2"));
    std::fs::write(&ktx2_path, &*ktx2).map_err(|e| e.to_string())?;
    std::fs::write(
        out_dir.join(format!("{name}.ktx2.meta")),
        format!("{handle}\n1\n"),
    )
    .map_err(|e| e.to_string())?;

    // 引用该句柄的场景：1:1 铺满画布（对拍时不动采样缩放，只比编码差异）。
    let mut b = FrameBuilder::new(w, h);
    b.background(0xFF00_0000);
    b.quad(QuadInst {
        id: handle,
        dx: 0.0,
        dy: 0.0,
        dw: w as f32,
        dh: h as f32,
        u0: 0.0,
        v0: 0.0,
        u1: 1.0,
        v1: 1.0,
        color: 0xFFFF_FFFF,
        z: 0,
        flags: frame_ir::quad_flags::TEX_STANDALONE,
        blend: 0,
        clip: frame_ir::Clip::NONE,
    });
    let fir = out_dir.join(format!("{name}.fir"));
    std::fs::write(&fir, b.encode()).map_err(|e| e.to_string())?;
    std::fs::write(
        out_dir.join(format!("{name}.fir.meta")),
        format!("Saitamaar\n0\n{w}\n{h}\n"),
    )
    .map_err(|e| e.to_string())?;
    println!(
        "assets: {name} {w}x{h} handle={handle:#x} → {}（{} B）+ {}",
        ktx2_path.display(),
        ktx2.len(),
        fir.display()
    );
    Ok(())
}

fn load_canvas_for(fir: &str) -> Result<(Canvas, Vec<u8>, String, u32, u32), String> {
    let data = std::fs::read(fir).map_err(|e| format!("读 {fir} 失败: {e}"))?;
    let frame = Frame::decode(&data).map_err(|e| format!("FrameIR 解码失败: {e}"))?;
    let meta = std::fs::read_to_string(format!("{fir}.meta")).unwrap_or_default();
    let mut lines = meta.lines();
    let family = lines.next().unwrap_or("Saitamaar").to_string();
    let size: u32 = lines.next().and_then(|v| v.parse().ok()).unwrap_or(24);
    let w = lines.next().and_then(|v| v.parse().ok()).unwrap_or(frame.header.canvas_w);
    let h = lines.next().and_then(|v| v.parse().ok()).unwrap_or(frame.header.canvas_h);
    let _ = size;

    let cfg = CanvasConfig {
        width: w,
        height: h,
        atlas_size: 2048,
        atlas_pages: 2,
        image_budget_bytes: 64 * 1024 * 1024,
        texture_policy: FormatPolicy::Auto,
        backends: None,
    };
    let mut canvas = Canvas::headless(cfg)?;
    if let Ok(font) = std::fs::read(format!("{fir}.font")) {
        canvas.register_font(&family, font);
    }
    println!("GPU: {}", canvas.adapter_summary());
    println!("纹理能力: {}", canvas.texture_caps().describe());
    Ok((canvas, data, family, w, h))
}

fn cmd_render(opts: &Opts) -> Result<(), String> {
    let fir = opts.get("fir").ok_or("render 需要 --fir")?;
    let out = opts.get_or("out", "out.png");
    let (mut canvas, data, _family, w, h) = load_canvas_for(fir)?;
    let frame = Frame::decode(&data).map_err(|e| e.to_string())?;
    // R13：资源是带外通道（加载期一次），帧里只带句柄。
    if let Some(path) = opts.get("assets") {
        let bytes = std::fs::read(path).map_err(|e| format!("读 KTX2 失败: {e}"))?;
        let handle = match opts.get("asset-handle") {
            Some(v) => v.parse::<u64>().map_err(|_| "--asset-handle 不是 u64")?,
            None if frame.quad_count() > 0 => frame.quad(0).id,
            None => return Err("没有 --asset-handle，且帧里没有 quad".into()),
        };
        if let Some(fmt) = opts.get("asset-format").filter(|s| *s != "auto") {
            canvas.set_texture_policy(FormatPolicy::Force(parse_tex_format(fmt)?));
        }
        let up = canvas.upload_ktx2(
            path,
            handle,
            1,
            &bytes,
            frame_ir::TexSemantic::Linear,
            frame_ir::WrapMode::Clamp,
        )?;
        println!("KTX2: {} 条，{}", path, if up { "上传" } else { "跳过" });
        println!("显存账: {}", canvas.image_summary());
    }
    let stats = canvas.submit_and_wait(&frame);
    println!(
        "render: instances={} draw_calls={} uploads={} cpu={}us gpu={}us atlas={:.1}%",
        stats.instances,
        stats.draw_calls,
        stats.glyph_uploads,
        stats.cpu_prepare_us,
        stats.gpu_frame_us,
        stats.atlas_fill * 100.0
    );
    println!(
        "显存: used={} B peak={} B base={} B 档位[rgba8,et2,astc,bc7]={:?} 回落={}",
        stats.image_bytes,
        stats.image_peak_bytes,
        stats.image_base_bytes,
        stats.image_formats,
        stats.image_fallbacks
    );
    let px = canvas.read_pixels();
    write_png(&out, w, h, &px)?;
    println!("写出 {out}（{w}x{h}）");
    Ok(())
}

fn cmd_bench(opts: &Opts) -> Result<(), String> {
    let fir = opts.get("fir").ok_or("bench 需要 --fir")?;
    let frames = opts.num("frames", 600);
    let (mut canvas, data, _family, _w, _h) = load_canvas_for(fir)?;
    let post = opts.post()?;
    canvas.set_post(post);
    let frame = Frame::decode(&data).map_err(|e| e.to_string())?;
    // 预热（首帧含 SDF 生成与图集上传）
    let warm = canvas.submit_and_wait(&frame);
    println!(
        "warmup: instances={} draw_calls={} uploads={} gpu={}us",
        warm.instances, warm.draw_calls, warm.glyph_uploads, warm.gpu_frame_us
    );

    let mut samples = Vec::with_capacity(frames as usize);
    for _ in 0..frames {
        let t = Instant::now();
        canvas.submit_and_wait(&frame);
        samples.push(t.elapsed().as_secs_f64() * 1000.0);
    }
    samples.sort_by(|a, b| a.partial_cmp(b).unwrap());
    let pct = |p: f64| samples[((samples.len() as f64 - 1.0) * p).round() as usize];
    let mean: f64 = samples.iter().sum::<f64>() / samples.len() as f64;
    let over16 = samples.iter().filter(|v| **v > 16.0).count();
    println!(
        "bench: frames={} mean={:.2}ms p50={:.2}ms p95={:.2}ms p99={:.2}ms max={:.2}ms over16ms={} ({:.1}%)",
        frames,
        mean,
        pct(0.50),
        pct(0.95),
        pct(0.99),
        samples.last().copied().unwrap_or(0.0),
        over16,
        over16 as f64 / samples.len() as f64 * 100.0
    );
    println!(
        "judge: draw_calls={} (target<=4) p99={:.2}ms (target<16) post_off={}",
        warm.draw_calls,
        pct(0.99),
        post.is_off()
    );
    Ok(())
}

fn cmd_diff(opts: &Opts) -> Result<(), String> {
    let a = opts.get("a").ok_or("diff 需要 --a")?;
    let b = opts.get("b").ok_or("diff 需要 --b")?;
    let tol = opts.num("tol", 12) as i32;
    let (wa, ha, pa) = desktop::pngio::read_png(a)?;
    let (wb, hb, pb) = desktop::pngio::read_png(b)?;
    if wa != wb || ha != hb {
        return Err(format!("尺寸不同: {wa}x{ha} vs {wb}x{hb}"));
    }
    let rep = desktop::pngio::diff(&pa, &pb, wa, ha, tol)?;
    println!("{}", rep.line());
    if let Some(map) = opts.get("map") {
        desktop::pngio::write_diff_map(map, wa, ha, &pa, &pb, tol)?;
        println!("差异热力图 → {map}");
    }
    Ok(())
}

fn write_png(path: &str, w: u32, h: u32, rgba: &[u8]) -> Result<(), String> {
    desktop::pngio::write_png(path, w, h, rgba)
}

// ---------------------------------------------------------------------------
// winit 窗口 —— 唯一实现已收敛到 `crates/desktop`（M2）；此分支只做参数转交。
// ---------------------------------------------------------------------------

fn cmd_window(opts: &Opts) -> Result<(), String> {
    let fir = opts.get_or("fir", "s0.fir");
    let scene = desktop::Scene::load(&fir)?;
    let host = desktop::HostOptions {
        frames: opts.num("frames", 0),
        shot: opts.get("shot").map(std::path::PathBuf::from),
        post: opts.post()?,
        ..desktop::HostOptions::default()
    };
    let rep = desktop::run(scene, host)?;
    println!("{}", rep.line());
    Ok(())
}
