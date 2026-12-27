//! `fir-render` —— 静态 FrameIR（`.fir`）离屏渲染 / PNG 截图 / 文本几何导出工具。
//!
//! K11 退役旧 `crates/desktop`（package `desktop`）后，本 bin 承接其**离屏宿主臂**：
//! `.fir` 静态档 → `canvas` wgpu 离屏目标 → PNG，并可把最后一帧的文本几何写 TSV
//! （`--geom-out`，供 `tools/wgpu-parity` 文本几何闸门）。
//!
//! 仅 headless 离屏（`Canvas::headless`，无窗口）。旧 crate 的 winit 窗口档
//! （`fixtures/text-g/run-window.ps1` 的 surface 与 offscreen 逐字节对照）随旧 crate 退役；
//! 窗口渲染由 Kotlin `:desktop` 壳与新 `kotera-desktop-native` 主链承担。
//!
//! 用法（cwd = crates/）：
//!   cargo run -p kotera-tools --bin fir-render -- --fir <path> [--frames N] [--shot <png>]
//!       [--size WxH] [--dpr S] [--assets <字体目录>] [--geom-out <tsv>] [--atlas N] [--offscreen]
//!
//! - `--frames N`：呈现 N 帧后退出（截图且未给 frames 时强制 3）。
//! - `--shot <png>`：抓最后一帧离屏目标写 PNG。
//! - `--size WxH`：目标表面物理像素；缺省 = 画布 × dpr。
//! - `--assets <dir>`：注册目录内（或其 `fonts/` 子目录）的 `.ttf/.otf`；v4 文本段只带字符串。
//! - `--geom-out <tsv>`：每 run 一行 `run_index x0 y0 x1 y1 lines`（逻辑画布坐标）。
//! - 退出码：0 成功 / 1 运行期失败 / 2 参数错误。

use std::path::{Path, PathBuf};

use canvas::{Canvas, CanvasConfig, FrameStats};
use frame_ir::Frame;

// bin target 根是 src/fir_render.rs（非标准 main.rs/lib.rs），子模块用 #[path] 显式指到同名目录。
#[path = "fir_render/framing.rs"]
mod framing;
#[path = "fir_render/pngio.rs"]
mod pngio;
#[path = "fir_render/retarget.rs"]
mod retarget;

use framing::{Framing, Rect};
use pngio::write_png;
use retarget::Retarget;

/// 一份待呈现的现场：帧字节 + 带外字体 + 画布几何（都来自 `.fir` 与它的 sidecar）。
pub struct Scene {
    pub bytes: Vec<u8>,
    pub family: String,
    pub width: u32,
    pub height: u32,
    /// 字体字节（走带外 `registerFont`；SDF 源需要，位图源可以为 `None`）。
    pub font: Option<Vec<u8>>,
}

impl Scene {
    /// 读 `.fir` + `<fir>.meta`（四行：family / size / width / height）+ `<fir>.font`。
    /// sidecar 缺失时按帧头兜底（几何仍以帧头为准，不会比帧头更可信）。
    pub fn load(fir: impl AsRef<Path>) -> Result<Self, String> {
        let fir = fir.as_ref();
        let bytes = std::fs::read(fir).map_err(|e| format!("读 {} 失败: {e}", fir.display()))?;
        let frame = Frame::decode(&bytes).map_err(|e| format!("FrameIR 解码失败: {e}"))?;
        let meta = std::fs::read_to_string(format!("{}.meta", fir.display())).unwrap_or_default();
        let mut lines = meta.lines();
        let family = lines.next().unwrap_or("Saitamaar").trim().to_string();
        // 第二行是字号（family/size/width/height）；离屏渲染的字形尺寸以帧内 text style 为准，
        // 这里只消费该行以对齐后续 width/height 行序。
        let _size_px = lines
            .next()
            .and_then(|v| v.trim().parse::<u32>().ok())
            .unwrap_or(24);
        let width = lines
            .next()
            .and_then(|v| v.trim().parse().ok())
            .unwrap_or(frame.header.canvas_w);
        let height = lines
            .next()
            .and_then(|v| v.trim().parse().ok())
            .unwrap_or(frame.header.canvas_h);
        let font = std::fs::read(format!("{}.font", fir.display())).ok();
        Ok(Self {
            bytes,
            family,
            width: width.max(1),
            height: height.max(1),
            font,
        })
    }

    /// 帧头里的内容矩形（`cam_*`）；不可用时交给 [`Framing::fit`] 回落到整画布。
    fn content_rect(&self) -> Rect {
        match Frame::decode(&self.bytes) {
            Ok(f) => Rect::new(
                f.header.cam_l,
                f.header.cam_t,
                f.header.cam_r,
                f.header.cam_b,
            ),
            Err(_) => Rect::new(0.0, 0.0, self.width as f32, self.height as f32),
        }
    }

    /// 缺省目标尺寸：画布 × 缩放（高 DPI 下按物理像素）。
    fn default_surface(&self, dpr: f32) -> (u32, u32) {
        let s = if dpr > 0.0 { dpr } else { 1.0 };
        (
            ((self.width as f32) * s).round().max(1.0) as u32,
            ((self.height as f32) * s).round().max(1.0) as u32,
        )
    }

    /// 字体字节：优先带外 sidecar（`.fir.font`）。`--assets` 目录字体在 [`register_fonts`] 另注册。
    pub fn font_bytes(&self) -> Option<Vec<u8>> {
        self.font.clone()
    }
}

#[derive(Clone, Debug)]
pub struct HostOptions {
    /// 呈现多少帧后退出；0 = 一直跑到截图收摊（截图时 main 会强制 3）。
    pub frames: u32,
    /// 抓最后一帧写到这里（PNG）。
    pub shot: Option<PathBuf>,
    /// 图集边长（2 的幂）。
    pub atlas_size: u32,
    /// 目标表面**物理像素**尺寸；None = 画布 × dpr。
    pub size: Option<(u32, u32)>,
    /// 缩放覆盖（`--dpr`）：只影响缺省目标尺寸，真实取景按实际表面像素算。
    pub dpr: Option<f32>,
    /// 随包字体目录（`--assets`）：目录内（或其 `fonts/` 子目录）每个 `.ttf/.otf` 都注册一次。
    pub assets: Option<PathBuf>,
    /// 文本几何落盘（`--geom-out`）：最后一帧 `Canvas::last_text_geometry` 写 TSV。
    pub geom_out: Option<PathBuf>,
}

impl Default for HostOptions {
    fn default() -> Self {
        Self {
            frames: 0,
            shot: None,
            atlas_size: 2048,
            size: None,
            dpr: None,
            assets: None,
            geom_out: None,
        }
    }
}

#[derive(Clone, Debug, Default)]
pub struct Report {
    pub adapter: String,
    pub canvas: (u32, u32),
    pub surface: Option<(u32, u32)>,
    pub frames: u32,
    pub draw_calls: u32,
    pub instances: u32,
    pub cpu_p50_us: f64,
    pub cpu_p99_us: f64,
    pub shot: Option<PathBuf>,
    pub capture_from_surface: bool,
    pub scale: f32,
    pub letterbox: (f32, f32),
    pub retargeted: bool,
    pub fonts: usize,
}

impl Report {
    pub fn line(&self) -> String {
        let surface = match self.surface {
            Some((w, h)) => format!("{w}x{h}"),
            None => "none".to_string(),
        };
        let capture = if self.shot.is_none() {
            "none"
        } else if self.capture_from_surface {
            "surface"
        } else {
            "offscreen"
        };
        format!(
            "fir-render: adapter={} canvas={}x{} surface={} frames={} draw_calls={} instances={} \
             cpu_p50={:.0}us cpu_p99={:.0}us capture={} shot={} scale={:.4} \
             letterbox={:.1}x{:.1} retargeted={} fonts={}",
            self.adapter,
            self.canvas.0,
            self.canvas.1,
            surface,
            self.frames,
            self.draw_calls,
            self.instances,
            self.cpu_p50_us,
            self.cpu_p99_us,
            capture,
            self.shot
                .as_ref()
                .map(|p| p.display().to_string())
                .unwrap_or_else(|| "-".into()),
            self.scale,
            self.letterbox.0,
            self.letterbox.1,
            self.retargeted,
            self.fonts,
        )
    }
}

fn percentile(sorted: &[f64], p: f64) -> f64 {
    if sorted.is_empty() {
        return 0.0;
    }
    let idx = ((sorted.len() as f64 - 1.0) * p).round() as usize;
    sorted[idx.min(sorted.len() - 1)]
}

fn summarize(cpus: &[f64]) -> (f64, f64) {
    let mut s = cpus.to_vec();
    s.sort_by(|a, b| a.partial_cmp(b).unwrap());
    (percentile(&s, 0.50), percentile(&s, 0.99))
}

/// 呈现一份静态帧：本 bin 恒走离屏目标（无窗口）。
pub fn run(scene: Scene, opt: HostOptions) -> Result<Report, String> {
    run_offscreen(scene, opt)
}

fn canvas_config(width: u32, height: u32, opt: &HostOptions) -> CanvasConfig {
    let mut cfg = CanvasConfig::new(width.max(1), height.max(1));
    cfg.atlas_size = opt.atlas_size;
    cfg.atlas_pages = 4;
    cfg
}

/// 注册本次会话的字体，返回成功条数。
///
/// 两条来源都走，缺一不可：
/// - `--assets <dir>`：目录里（或其 `fonts/` 子目录）的每个 `.ttf/.otf`；族名按
///   [`BUNDLED_FONTS`] 的文件名映射，未登记的字体退回文件名（去扩展名）。
/// - `.fir` 的 `<fir>.font` sidecar：单字体场景的最小旁路，族名取 `.meta` 第一行。
///
/// 为什么必须有这条：v4 帧的文本段只带字符串，字形由 Rust `text_engine` 用**注册进来的**
/// 字体光栅；一款都没注册时 `layout()` 直接返回 `no_font`，整帧只剩底色。
fn register_fonts(canvas: &mut Canvas, scene: &Scene, opt: &HostOptions) -> usize {
    let mut registered = 0usize;
    if let Some(dir) = &opt.assets {
        for (path, family) in font_files(dir) {
            match std::fs::read(&path) {
                Ok(bytes) => {
                    canvas.register_font(&family, bytes);
                    registered += 1;
                }
                Err(e) => eprintln!("fir-render: 读字体 {} 失败（{e}）", path.display()),
            }
        }
    }
    if let Some(font) = scene.font_bytes() {
        canvas.register_font(&scene.family, font);
        registered += 1;
    }
    if registered == 0 {
        eprintln!("fir-render: 未注册任何字体，v4 文本段将不落字形（补 --assets <dir> 或 <fir>.font）");
    }
    registered
}

/// `dir` 内（及 `dir/fonts`）的字体文件与族名。目录不存在 = 空表（不报错：`--assets` 是可选项）。
fn font_files(dir: &Path) -> Vec<(PathBuf, String)> {
    let mut out = Vec::new();
    for root in [dir.to_path_buf(), dir.join("fonts")] {
        let Ok(entries) = std::fs::read_dir(&root) else {
            continue;
        };
        let mut paths: Vec<PathBuf> = entries
            .flatten()
            .map(|e| e.path())
            .filter(|p| {
                matches!(
                    p.extension().and_then(|s| s.to_str()),
                    Some("ttf") | Some("otf")
                )
            })
            .collect();
        paths.sort();
        for path in paths {
            let stem = path
                .file_stem()
                .and_then(|s| s.to_str())
                .unwrap_or("font")
                .to_string();
            let family = BUNDLED_FONTS
                .iter()
                .find(|(_, file)| path.file_name().and_then(|s| s.to_str()) == Some(*file))
                .map(|(family, _)| (*family).to_string())
                .unwrap_or(stem);
            out.push((path, family));
        }
    }
    out
}

/// 随包字体：族名是 `GlyphKey.fontName` 的原名，必须与绘制侧一致
/// （公开仓唯一权威 = Kotlin `DesktopWgpuWindow.registerBundledFonts` 的 9 族表；
/// 前三条同时兼容旧三族资产命名）。
const BUNDLED_FONTS: [(&str, &str); 6] = [
    ("Saitamaar", "saitamaar-subset.ttf"),
    ("Saitamaar", "kotera-aa-subset.ttf"),
    ("MS Gothic", "misaki-gothic.ttf"),
    ("MS Gothic", "kotera-gothic-subset.ttf"),
    ("Noto Sans SC", "sarasa-mono-sc-subset.ttf"),
    ("Noto Sans SC", "kotera-han-subset.otf"),
];

/// 改写结果缓存（键 = 帧代号 + 表面尺寸）。多帧重画复用同一份。
struct Prepared {
    key: (u64, u64, (u32, u32)),
    bytes: Vec<u8>,
}

/// 帧 → 提交用的字节：源帧 1:1 可上屏就返回 `None`（零拷贝原样用），否则给改写成设备空间的副本。
fn prepare(
    scene: &Scene,
    framing: &Framing,
    cache: &mut Option<Prepared>,
) -> Result<Option<Prepared>, String> {
    let frame = Frame::decode(&scene.bytes).map_err(|e| format!("FrameIR 解码失败: {e}"))?;
    let h = &frame.header;
    let exact = framing.is_pixel_exact()
        && h.content_scale_x == 1.0
        && h.content_scale_y == 1.0
        && h.device_size() == framing.surface;
    if exact {
        return Ok(None);
    }
    let key = (h.generation, h.screen_key, framing.surface);
    if let Some(c) = cache.as_ref() {
        if c.key == key {
            return Ok(cache.take());
        }
    }
    let rt = Retarget::for_framing(framing);
    let bytes = rt.apply(&scene.bytes)?;
    Ok(Some(Prepared { key, bytes }))
}

fn run_offscreen(scene: Scene, opt: HostOptions) -> Result<Report, String> {
    let (sw, sh) = opt
        .size
        .unwrap_or_else(|| scene.default_surface(opt.dpr.unwrap_or(1.0)));
    let mut canvas = Canvas::headless(canvas_config(sw, sh, &opt))?;
    let fonts = register_fonts(&mut canvas, &scene, &opt);
    let framing = Framing::fit(scene.content_rect(), (sw, sh));
    let mut cache: Option<Prepared> = None;

    let total = opt.frames.max(1);
    let mut cpus = Vec::with_capacity(total as usize);
    let mut last = FrameStats::default();
    let mut retargeted = false;
    for i in 0..total {
        let prepared = prepare(&scene, &framing, &mut cache)?;
        let bytes: &[u8] = prepared
            .as_ref()
            .map(|p| p.bytes.as_slice())
            .unwrap_or(scene.bytes.as_slice());
        retargeted = prepared.is_some();
        let frame = Frame::decode(bytes).map_err(|e| format!("FrameIR 解码失败: {e}"))?;
        if opt.shot.is_some() && i + 1 == total {
            canvas.request_capture();
        }
        last = canvas.submit_and_wait(&frame);
        cpus.push(last.cpu_prepare_us as f64);
        if let Some(p) = prepared {
            cache = Some(p);
        }
    }
    let cap = canvas
        .take_capture()
        .ok_or("离屏目标未抓到帧（capture 请求丢失）")?;
    if let Some(p) = &opt.shot {
        write_png(p, cap.width, cap.height, &cap.rgba)?;
    }
    if let Some(p) = &opt.geom_out {
        write_text_geometry(p, &canvas)?;
    }
    let (p50, p99) = summarize(&cpus);
    Ok(Report {
        adapter: canvas.adapter_summary(),
        canvas: (scene.width, scene.height),
        surface: Some((cap.width, cap.height)),
        frames: total,
        draw_calls: last.draw_calls,
        instances: last.instances,
        cpu_p50_us: p50,
        cpu_p99_us: p99,
        shot: opt.shot,
        capture_from_surface: false,
        scale: framing.scale,
        letterbox: framing.pad,
        retargeted,
        fonts,
    })
}

/// 文本几何 TSV：每 run 一行 `run_index x0 y0 x1 y1 lines`（逻辑画布坐标）。
/// `Canvas::last_text_geometry.bounds` 是 `[x, y, w, h]`，这里折算成左上/右下。
fn write_text_geometry(path: &Path, canvas: &Canvas) -> Result<(), String> {
    let mut out = String::new();
    for g in &canvas.last_text_geometry {
        out.push_str(&format!(
            "{}\t{:.3}\t{:.3}\t{:.3}\t{:.3}\t{}\n",
            g.run_index,
            g.bounds[0],
            g.bounds[1],
            g.bounds[0] + g.bounds[2],
            g.bounds[1] + g.bounds[3],
            g.lines
        ));
    }
    std::fs::write(path, out).map_err(|e| format!("写文本几何 {} 失败: {e}", path.display()))
}

fn main() {
    let args: Vec<String> = std::env::args().skip(1).collect();
    if args.iter().any(|a| a == "--version" || a == "-V") {
        println!("fir-render {}", env!("CARGO_PKG_VERSION"));
        return;
    }
    match parse(args) {
        Ok((path, mut opt)) => {
            if opt.shot.is_some() && opt.frames == 0 {
                // 截图必须有终点，否则会一直跑不产出文件。
                opt.frames = 3;
            }
            let outcome = match Scene::load(&path) {
                Ok(scene) => run(scene, opt),
                Err(e) => Err(e),
            };
            match outcome {
                Ok(rep) => println!("{}", rep.line()),
                Err(e) => {
                    eprintln!("fir-render: {e}");
                    std::process::exit(1);
                }
            }
        }
        Err(e) => {
            eprintln!("fir-render: {e}");
            eprintln!(
                "用法: fir-render --fir <path> [--frames N] [--shot <png>] [--size WxH] \
                 [--dpr S] [--assets <字体目录>] [--geom-out <tsv>] [--atlas N] [--offscreen]"
            );
            std::process::exit(2);
        }
    }
}

fn parse(args: Vec<String>) -> Result<(PathBuf, HostOptions), String> {
    let mut fir: Option<PathBuf> = None;
    let mut opt = HostOptions::default();
    let mut i = 0;
    while i < args.len() {
        let take = |i: usize| -> Result<String, String> {
            args.get(i + 1)
                .cloned()
                .ok_or_else(|| format!("{} 缺少取值", args[i]))
        };
        match args[i].as_str() {
            "--fir" => {
                fir = Some(PathBuf::from(take(i)?));
                i += 2;
            }
            "--frames" => {
                opt.frames = take(i)?
                    .parse()
                    .map_err(|_| "--frames 需要整数".to_string())?;
                i += 2;
            }
            "--shot" => {
                opt.shot = Some(PathBuf::from(take(i)?));
                i += 2;
            }
            "--atlas" => {
                opt.atlas_size = take(i)?
                    .parse()
                    .map_err(|_| "--atlas 需要整数".to_string())?;
                i += 2;
            }
            "--size" => {
                let v = take(i)?;
                opt.size = Some(parse_size(&v)?);
                i += 2;
            }
            "--dpr" => {
                opt.dpr = Some(
                    take(i)?
                        .parse()
                        .map_err(|_| "--dpr 需要数字".to_string())?,
                );
                i += 2;
            }
            "--assets" => {
                // 随包字体目录（`--assets <dir>` / `<dir>/fonts`）：v4 帧只带字符串，
                // 字形由 Rust 侧按注册字体光栅，没有字体就画不出字。
                opt.assets = Some(PathBuf::from(take(i)?));
                i += 2;
            }
            "--geom-out" => {
                // 文本几何落盘（text 档结构化对拍的闸门输入）。
                opt.geom_out = Some(PathBuf::from(take(i)?));
                i += 2;
            }
            "--offscreen" => {
                // 本 bin 恒为离屏 headless 路径；该旗标仅为兼容旧脚本显式传入。
                i += 1;
            }
            other => return Err(format!("未知参数 {other}")),
        }
    }
    fir.map(|p| (p, opt))
        .ok_or_else(|| "必须给 --fir <path>".to_string())
}

/// `WxH`（也接受 `W,H`）。
fn parse_size(v: &str) -> Result<(u32, u32), String> {
    let (w, h) = v
        .split_once(['x', 'X', ','])
        .ok_or_else(|| format!("--size 需要 <宽>x<高>：{v}"))?;
    let w: u32 = w.trim().parse().map_err(|_| "--size 宽不是整数".to_string())?;
    let h: u32 = h.trim().parse().map_err(|_| "--size 高不是整数".to_string())?;
    if w == 0 || h == 0 {
        return Err("--size 宽高必须 > 0".into());
    }
    Ok((w, h))
}
