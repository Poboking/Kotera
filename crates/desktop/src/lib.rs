//! eratw 桌面呈现宿主（R12：从「能开窗」到「能当玩家端」）。
//!
//! 职责：把一份 **FrameIR** 上到一个真实 winit 窗口，并把「真正上屏的那一帧」抓成 PNG，
//! 供 `Java2D oracle` 逐像素对拍。边界（`CONTRACT-WGPU-RENDER` §0/§12.2/§15）：
//!
//! - 本 crate 只做 winit 壳层（surface、尺寸/生命周期、输入翻译、present 循环）；
//!   **不重算 Era 语义**，不读 `DrawCmd`，不碰命中判定（命中归 JVM 宿主，输入缝见 [`input`]）。
//! - 平台差异只允许出现在这里（surface 创建 / 事件循环）；`canvas` crate 全程零平台分支。
//! - 截图取的是 **surface 后缓冲**（`COPY_SRC`），不是离屏目标：只有抓住上屏那一帧，
//!   「格式 / 通道序 / 视口 / present」这些只在窗口路径上出现的差异才可能被抓到。
//!   机器不支持 `COPY_SRC` 时**明确报错**，不许拿离屏帧冒充上屏帧（那是对拍造假）。
//!
//! ## 缩放（R12 的核心变化）
//!
//! 窗口像素尺寸与逻辑画布由 [`Framing`] 换算：内容等比缩放、居中留边、**零额外 pass**。
//! 帧在提交前由 [`Retarget`] 改写成设备空间（几何等比 + 字形按设备像素重栅格），
//! 于是 `device_size == surface`，`canvas` 走直画路径 —— R7 的 blit 拉伸在窗口档不再发生。
//!
//! ## 帧源
//!
//! 现在只有 `.fir` 文件一种（`Scene`）；帧泵（KMP `FrameIrPump`）经 `desktop-ffi`（R14）
//! 接进来时，替换的是「取字节」这一处，缩放/输入/截图三条链路不动。

use std::path::{Path, PathBuf};
use std::sync::Arc;

use canvas::{Canvas, CanvasConfig, FrameStats};
use frame_ir::Frame;

pub mod framing;
pub mod input;
pub mod pngio;
pub mod report;
pub mod resources;
pub mod retarget;

pub use framing::{Framing, Rect};
pub use input::{HostInput, InputSink, NullSink, PointerButton, TraceSink};
pub use report::ReportConfig;
pub use resources::Resources;
pub use retarget::Retarget;

/// 一份待呈现的现场：帧字节 + 带外字体 + 画布几何（都来自 `.fir` 与它的 sidecar）。
pub struct Scene {
    pub bytes: Vec<u8>,
    pub family: String,
    pub size_px: u32,
    pub width: u32,
    pub height: u32,
    /// 字体字节（走带外 `registerFont`；SDF 源需要，位图源可以为 `None`）。
    pub font: Option<Vec<u8>>,
    pub path: PathBuf,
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
        let size_px = lines
            .next()
            .and_then(|v| v.trim().parse().ok())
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
            size_px,
            width: width.max(1),
            height: height.max(1),
            font,
            path: fir.to_path_buf(),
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

    /// 缺省目标尺寸：画布 × 显示器缩放（高 DPI 下按物理像素开窗，避免系统位图拉伸）。
    fn default_surface(&self, dpr: f32) -> (u32, u32) {
        let s = if dpr > 0.0 { dpr } else { 1.0 };
        (
            ((self.width as f32) * s).round().max(1.0) as u32,
            ((self.height as f32) * s).round().max(1.0) as u32,
        )
    }

    /// 字体字节：优先带外 sidecar（`.fir.font`），其次资源根 `fonts/` 里第一款字体。
    /// 绿色免安装包里 `.fir` 常常不带 sidecar，字体随包放在 `fonts/`，这条兜底就是为它留的。
    pub fn font_bytes(&self) -> Option<Vec<u8>> {
        if self.font.is_some() {
            return self.font.clone();
        }
        let dir = Resources::discover(None)?.resolve("fonts")?;
        let mut fonts: Vec<PathBuf> = std::fs::read_dir(dir)
            .ok()?
            .filter_map(|e| e.ok().map(|e| e.path()))
            .filter(|p| {
                matches!(
                    p.extension().and_then(|s| s.to_str()),
                    Some("ttf") | Some("otf")
                )
            })
            .collect();
        fonts.sort();
        fonts.first().and_then(|p| std::fs::read(p).ok())
    }
}

#[derive(Clone, Debug)]
pub struct HostOptions {
    /// 呈现多少帧后退出；0 = 一直跑到窗口关闭。
    pub frames: u32,
    /// 抓最后一帧写到这里（PNG）。
    pub shot: Option<PathBuf>,
    /// 不开窗口，走离屏目标（无显示环境 / CI）。
    pub offscreen: bool,
    pub title: Option<String>,
    pub atlas_size: u32,
    /// 图集页数（满页且冷则整页重置）。桌面按契约 §12.1 #8 缺省 4 页。
    pub atlas_pages: u32,
    /// 独立纹理（图片/立绘/CBG）显存预算，字节。
    pub image_budget_bytes: u64,
    /// 强制后端（`--gles` 之类）；None = 全部。
    pub backends: Option<wgpu::Backends>,
    /// 后处理参数（M4）。缺省全关 = 走原路径，与不开后处理逐字节相同。
    pub post: canvas::post::PostFx,
    /// 目标表面**物理像素**尺寸；None = 画布 × 显示器缩放。
    pub size: Option<(u32, u32)>,
    /// 缩放覆盖（`--dpr`）：只影响缺省窗口尺寸，真实缩放永远按实际表面像素算。
    pub dpr: Option<f32>,
    /// 输入脚本（表面像素坐标；无人值守验证坐标换算）。
    pub script: Option<PathBuf>,
    /// 把每条宿主输入按稳定格式打到 stdout（`--input-trace`）。
    pub trace: bool,
    /// 崩溃上报的 `local.report.properties`（缺省读 `ERATW_REPORT_*` 环境变量）。
    pub report_props: Option<PathBuf>,
    /// 随包字体目录（`--assets`）：目录内（或其 `fonts/` 子目录）每个 `.ttf/.otf` 都按
    /// 生产映射注册一次。`.fir` 的 v4 文本段只带字符串，字形由 Rust 侧按**注册字体**光栅
    /// （`eratw_host_register_font`），所以这条旁路是「`.fir` 画得出文字」的前置条件。
    pub assets: Option<PathBuf>,
    /// 文本几何落盘（`--geom-out`）：离开屏最后一帧的 `Canvas::last_text_geometry` 写 TSV，
    /// 每 run 一行 `run_index\tx0\ty0\tx1\ty1\tlines`（逻辑画布坐标）。`text` 档的结构化
    /// 对拍闸门据此判「排版落在正确位置」，不拿两个光栅器的像素差判渲染实现。
    pub geom_out: Option<PathBuf>,
}

impl Default for HostOptions {
    fn default() -> Self {
        Self {
            frames: 0,
            shot: None,
            offscreen: false,
            title: None,
            atlas_size: 2048,
            atlas_pages: 4,
            image_budget_bytes: 64 * 1024 * 1024,
            backends: None,
            post: canvas::post::PostFx::default(),
            size: None,
            dpr: None,
            script: None,
            trace: false,
            report_props: None,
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
    /// 逻辑 → 设备等比（1.0 = 没缩放）。
    pub scale: f32,
    /// 居中留边（设备像素）。
    pub letterbox: (f32, f32),
    /// 是否走了宿主改写（false = 源帧原样上屏）。
    pub retargeted: bool,
    /// 本次会话注册进文本引擎的随包字体数（0 = v4 文本段会在 Rust 侧 `no_font` 直接失败）。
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
            "desktop: adapter={} canvas={}x{} surface={} frames={} draw_calls={} instances={} \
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

/// 呈现一份帧：`offscreen` 走离屏，否则开 winit 窗口。返回本次读数（含截图落点）。
pub fn run(scene: Scene, opt: HostOptions) -> Result<Report, String> {
    run_with(scene, opt, Box::new(NullSink))
}

/// 同上，但把输入接到宿主命中链（[`InputSink`]）。
pub fn run_with(
    scene: Scene,
    opt: HostOptions,
    sink: Box<dyn InputSink>,
) -> Result<Report, String> {
    if opt.offscreen {
        run_offscreen(scene, opt, sink)
    } else {
        run_window(scene, opt, sink)
    }
}

fn canvas_config(width: u32, height: u32, opt: &HostOptions) -> CanvasConfig {
    CanvasConfig {
        width: width.max(1),
        height: height.max(1),
        atlas_size: opt.atlas_size,
        atlas_pages: opt.atlas_pages,
        image_budget_bytes: opt.image_budget_bytes,
        texture_policy: canvas::images::FormatPolicy::Auto,
        backends: opt.backends,
    }
}

/// 把 [HostOptions::post] 下发到已建好的画布。两处建画布的路径（离屏/窗口）共用，
/// 免得「新加一条宿主路径忘了带后处理」这种要看每个调用点记得做 X 的泄漏。
fn apply_post(canvas: &mut Canvas, opt: &HostOptions) {
    canvas.set_post(opt.post);
}

/// 随包字体：族名是 `GlyphKey.fontName` 的原名，必须与绘制侧一致
/// （唯一权威 = `desktop/src/main/kotlin/.../DesktopWgpuWindow.kt:212-223` 的 `registerBundledFonts`）。
const BUNDLED_FONTS: [(&str, &str); 3] = [
    ("Saitamaar", "eratw-aa-subset.ttf"),
    ("MS Gothic", "eratw-gothic-subset.ttf"),
    ("Noto Sans SC", "eratw-han-subset.otf"),
];

/// 注册本次会话的字体，返回成功条数。
///
/// 两条来源都走，缺一不可：
/// - `--assets <dir>`：目录里（或其 `fonts/` 子目录）的每个 `.ttf/.otf`；族名按
///   [BUNDLED_FONTS] 的文件名映射，未登记的字体退回文件名（去扩展名）。
/// - `.fir` 的 `<fir>.font` sidecar（或资源根 `fonts/` 的第一款）：单字体场景的最小旁路，
///   族名取 `.meta` 第一行。
///
/// 为什么必须有这条：v4 帧的文本段只带字符串，字形由 Rust `text_engine` 用**注册进来的**
/// 字体光栅（`crates/canvas/src/text_engine/mod.rs:104-149`）；一款都没注册时
/// `layout()` 直接返回 `no_font`，整帧只剩底色 —— 这不是合成器缺陷，是旁路缺失。
fn register_fonts(canvas: &mut Canvas, scene: &Scene, opt: &HostOptions) -> usize {
    let mut registered = 0usize;
    if let Some(dir) = &opt.assets {
        for (path, family) in font_files(dir) {
            match std::fs::read(&path) {
                Ok(bytes) => {
                    canvas.register_font(&family, bytes);
                    registered += 1;
                }
                Err(e) => eprintln!("eratw-desktop: 读字体 {} 失败（{e}）", path.display()),
            }
        }
    }
    if let Some(font) = scene.font_bytes() {
        canvas.register_font(&scene.family, font);
        registered += 1;
    }
    if registered == 0 {
        eprintln!("eratw-desktop: 未注册任何字体，v4 文本段将不落字形（补 --assets <dir> 或 <fir>.font）");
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

/// 装崩溃上报钩子：端点与令牌与 Android **同一套**（同一份 properties / 同一组头）。
/// 两处建画布后都调它 —— 上报是「进程级」职责，不该由某条呈现路径记得单独接。
fn attach_report(opt: &HostOptions, adapter: &str) {
    let cfg = match &opt.report_props {
        Some(p) => match ReportConfig::from_properties(p) {
            Ok(c) => c,
            Err(e) => {
                eprintln!("eratw-desktop: 读上报配置 {} 失败（{e}），改用环境变量", p.display());
                ReportConfig::from_env()
            }
        },
        None => ReportConfig::from_env(),
    };
    if cfg.is_enabled() {
        report::install_panic_hook(cfg, adapter.to_string());
    }
}

/// 改写结果缓存（键 = 帧代号 + 表面尺寸）。窗口每帧重画都复用同一份。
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

fn run_offscreen(
    scene: Scene,
    opt: HostOptions,
    mut sink: Box<dyn InputSink>,
) -> Result<Report, String> {
    let (sw, sh) = opt
        .size
        .unwrap_or_else(|| scene.default_surface(opt.dpr.unwrap_or(1.0)));
    let mut canvas = Canvas::headless(canvas_config(sw, sh, &opt))?;
    apply_post(&mut canvas, &opt);
    let fonts = register_fonts(&mut canvas, &scene, &opt);
    attach_report(&opt, &canvas.adapter_summary());
    let framing = Framing::fit(scene.content_rect(), (sw, sh));
    let mut cache: Option<Prepared> = None;
    replay_script(&opt, &framing, sink.as_mut())?;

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
        pngio::write_png(p, cap.width, cap.height, &cap.rgba)?;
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

/// 回放输入脚本（若有）：坐标按当前取景逆映射，事件进宿主 sink。
fn replay_script(
    opt: &HostOptions,
    framing: &Framing,
    sink: &mut dyn InputSink,
) -> Result<(), String> {
    let Some(path) = &opt.script else {
        return Ok(());
    };
    let text = std::fs::read_to_string(path)
        .map_err(|e| format!("读输入脚本 {} 失败: {e}", path.display()))?;
    let script = input::parse_script(&text)?;
    for ev in input::resolve(&script, framing)? {
        if opt.trace {
            println!("input: {}", ev.line());
        }
        sink.on_input(ev);
    }
    Ok(())
}

// ---------------------------------------------------------------------------
// winit 窗口
// ---------------------------------------------------------------------------

/// 静态档：帧来自 `scene`（`.fir` 读进来的那一份）；进程内 C ABI 由 `desktop-ffi` 承担。
fn run_window(scene: Scene, opt: HostOptions, sink: Box<dyn InputSink>) -> Result<Report, String> {
    run_host(scene, opt, sink)
}

/// 窗口档：同一份 `scene` 上屏，输入/截图链路不变。
fn run_host(
    scene: Scene,
    opt: HostOptions,
    sink: Box<dyn InputSink>,
) -> Result<Report, String> {
    use winit::application::ApplicationHandler;
    use winit::event::WindowEvent;
    use winit::event_loop::{ActiveEventLoop, EventLoop};
    use winit::window::WindowId;

    struct App {
        scene: Scene,
        opt: HostOptions,
        sink: Box<dyn InputSink>,
        translator: input::Translator,
        canvas: Option<Canvas>,
        window: Option<Arc<winit::window::Window>>,
        adapter: String,
        presented: u32,
        cpus: Vec<f64>,
        last: FrameStats,
        surface: (u32, u32),
        framing: Framing,
        cache: Option<Prepared>,
        replayed: bool,
        retargeted: bool,
        fonts: usize,
        report: Option<Report>,
        error: Option<String>,
    }

    impl App {
        fn build_report(&self, from_surface: bool) -> Report {
            let (p50, p99) = summarize(&self.cpus);
            Report {
                adapter: self.adapter.clone(),
                canvas: (self.scene.width, self.scene.height),
                surface: Some(self.surface),
                frames: self.presented,
                draw_calls: self.last.draw_calls,
                instances: self.last.instances,
                cpu_p50_us: p50,
                cpu_p99_us: p99,
                shot: self.opt.shot.clone(),
                capture_from_surface: from_surface,
                scale: self.framing.scale,
                letterbox: self.framing.pad,
                retargeted: self.retargeted,
                fonts: self.fonts,
            }
        }

        /// 表面尺寸变化：重新取景（取景变 → 改写缓存作废）。
        fn reframe(&mut self) {
            self.framing = Framing::fit(self.scene.content_rect(), self.surface);
            self.cache = None;
        }

        /// 提交一帧；到了该截图的帧就抓一次并收尾。
        fn tick(&mut self, el: &ActiveEventLoop) {
            let total = self.opt.frames.max(1);
            let capture_now = self.opt.shot.is_some() && self.presented + 1 >= total;
            self.submit(el, capture_now);
        }

        /// 提交当前现场一次；`force_capture` 给活帧收尾用（关流时必须抓最后一帧）。
        fn submit(&mut self, el: &ActiveEventLoop, force_capture: bool) {
            let capture_now = force_capture;

            let prepared = match prepare(&self.scene, &self.framing, &mut self.cache) {
                Ok(p) => p,
                Err(e) => {
                    self.error = Some(e);
                    el.exit();
                    return;
                }
            };
            let bytes: &[u8] = prepared
                .as_ref()
                .map(|p| p.bytes.as_slice())
                .unwrap_or(self.scene.bytes.as_slice());
            let frame = match Frame::decode(bytes) {
                Ok(f) => f,
                Err(e) => {
                    self.error = Some(format!("FrameIR 解码失败: {e}"));
                    el.exit();
                    return;
                }
            };
            let Some(canvas) = self.canvas.as_mut() else {
                return;
            };
            if capture_now {
                canvas.request_capture();
            }
            let stats = canvas.submit(&frame);
            let cap = if capture_now {
                canvas.take_capture()
            } else {
                None
            };
            self.retargeted = prepared.is_some();
            if let Some(p) = prepared {
                self.cache = Some(p);
            }
            self.last = stats.clone();
            self.cpus.push(stats.cpu_prepare_us as f64);
            self.presented += 1;

            if capture_now {
                let Some(cap) = cap else {
                    self.error = Some(
                        "surface 能力位不含 COPY_SRC：抓不到上屏帧（无显示环境请用 --offscreen）"
                            .into(),
                    );
                    el.exit();
                    return;
                };
                if let Some(p) = &self.opt.shot {
                    if let Err(e) = pngio::write_png(p, cap.width, cap.height, &cap.rgba) {
                        self.error = Some(e);
                        el.exit();
                        return;
                    }
                }
                if (cap.width, cap.height) != self.surface {
                    self.error = Some(format!(
                        "上屏尺寸 {}x{} != 目标表面 {}x{}：surface 被系统缩放，逐像素对拍不成立",
                        cap.width, cap.height, self.surface.0, self.surface.1
                    ));
                    el.exit();
                    return;
                }
                self.report = Some(self.build_report(true));
                el.exit();
            } else if self.opt.frames > 0 && self.presented >= self.opt.frames {
                self.report = Some(self.build_report(false));
                el.exit();
            }
        }
    }

    impl ApplicationHandler<()> for App {
        fn resumed(&mut self, el: &ActiveEventLoop) {
            let title = self.opt.title.clone().unwrap_or_else(|| {
                format!(
                    "eratw wgpu — {} ({}x{})",
                    self.scene
                        .path
                        .file_name()
                        .map(|s| s.to_string_lossy().to_string())
                        .unwrap_or_else(|| "frame".into()),
                    self.scene.width,
                    self.scene.height
                )
            });
            // 高 DPI：缺省按显示器缩放开物理像素窗口 —— 交给系统做位图拉伸才是真糊。
            let dpr = self.opt.dpr.unwrap_or_else(|| {
                el.primary_monitor()
                    .map(|m| m.scale_factor() as f32)
                    .unwrap_or(1.0)
            });
            let (sw, sh) = self
                .opt
                .size
                .unwrap_or_else(|| self.scene.default_surface(dpr));
            let attrs = winit::window::Window::default_attributes()
                .with_title(title)
                .with_inner_size(winit::dpi::PhysicalSize::new(sw, sh));
            let window = match el.create_window(attrs) {
                Ok(w) => Arc::new(w),
                Err(e) => {
                    self.error = Some(format!(
                        "create_window 失败: {e}（无显示环境请用 --offscreen）"
                    ));
                    el.exit();
                    return;
                }
            };
            let mut canvas = match Canvas::from_window(
                canvas_config(sw, sh, &self.opt),
                window.clone().into(),
            ) {
                Ok(c) => c,
                Err(e) => {
                    self.error = Some(format!("建 surface 失败: {e}"));
                    el.exit();
                    return;
                }
            };
            self.fonts = register_fonts(&mut canvas, &self.scene, &self.opt);
            apply_post(&mut canvas, &self.opt);
            self.adapter = canvas.adapter_summary();
            attach_report(&self.opt, &self.adapter);
            self.canvas = Some(canvas);
            self.window = Some(window);
            self.surface = (sw.max(1), sh.max(1));
            self.reframe();
            if !self.replayed {
                self.replayed = true;
                let script_opt = self.opt.clone();
                if let Err(e) = replay_script(&script_opt, &self.framing, self.sink.as_mut()) {
                    self.error = Some(e);
                    el.exit();
                }
            }
        }

        fn window_event(&mut self, el: &ActiveEventLoop, _id: WindowId, event: WindowEvent) {
            // 输入先过翻译器：坐标按**当前**取景逆映射（窗口刚改过大小时用新取景）。
            if let Some(ev) = self.translator.on_event(&event, &self.framing) {
                if self.opt.trace {
                    println!("input: {}", ev.line());
                }
                self.sink.on_input(ev);
            }
            match event {
                WindowEvent::CloseRequested => {
                    self.report = Some(self.build_report(false));
                    el.exit();
                }
                WindowEvent::Resized(size) => {
                    let (w, h) = (size.width.max(1), size.height.max(1));
                    if let Some(c) = self.canvas.as_mut() {
                        c.resize_surface(w, h);
                    }
                    self.surface = (w, h);
                    self.reframe();
                }
                WindowEvent::RedrawRequested => self.tick(el),
                _ => {}
            }
        }

        fn about_to_wait(&mut self, _el: &ActiveEventLoop) {
            if self.report.is_some() || self.error.is_some() {
                return;
            }
            // 静态档每轮都重画（帧源不变，present 由 frames 上限收摊）。
            if let Some(w) = &self.window {
                w.request_redraw();
            }
        }
    }

    let event_loop = EventLoop::<()>::with_user_event()
        .build()
        .map_err(|e| format!("EventLoop::new 失败: {e}"))?;
    let initial = opt
        .size
        .unwrap_or_else(|| scene.default_surface(opt.dpr.unwrap_or(1.0)));
    let mut app = App {
        framing: Framing::identity(initial),
        surface: initial,
        scene,
        opt,
        sink,
        translator: input::Translator::new(),
        canvas: None,
        window: None,
        adapter: String::new(),
        presented: 0,
        cpus: Vec::new(),
        last: FrameStats::default(),
        cache: None,
        replayed: false,
        retargeted: false,
        fonts: 0,
        report: None,
        error: None,
    };
    event_loop
        .run_app(&mut app)
        .map_err(|e| format!("事件循环异常: {e}"))?;
    if let Some(e) = app.error {
        return Err(e);
    }
    app.report
        .ok_or_else(|| "窗口未产出读数（没有提交任何帧就退出了）".into())
}
