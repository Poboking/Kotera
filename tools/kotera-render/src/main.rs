//! R1 演示宿主：开一个 2380×1326 的窗口，清成控制台底色，ESC/关窗退出。
//!
//! 契约：`docs/CONTRACT-RENDER-WGPU-1.md` §9。
//! 本棒**不**接 FlatFrame、**不**画字、**不**接 JNI —— 只证明
//! 「wgpu 初始化 → surface 配置 → 每帧 clear → present → 干净退出」这条链是通的。

use std::sync::Arc;

use winit::application::ApplicationHandler;
use winit::dpi::LogicalSize;
use winit::event::{ElementState, WindowEvent};
use winit::event_loop::{ActiveEventLoop, ControlFlow, EventLoop};
use winit::keyboard::{Key, NamedKey};

/// 控制台底色（原版 `Config.BackColor` 缺省黑，`ConfigData.cs:69`）。
const CLEAR_COLOR: wgpu::Color = wgpu::Color {
    r: 0.0,
    g: 0.0,
    b: 0.0,
    a: 1.0,
};

/// 默认画布尺寸（199 列 × 23px 字号下的桌面目标，见 DESKTOP-1 D-2 读数）。
const DEFAULT_W: u32 = 2380;
const DEFAULT_H: u32 = 1326;

fn main() {
    env_logger::init();
    let cfg = Cli::parse();
    println!(
        "[kotera-render] R1 demo canvas={}x{} v{}",
        cfg.width,
        cfg.height,
        env!("CARGO_PKG_VERSION")
    );

    let event_loop = EventLoop::new().expect("创建 EventLoop 失败（无显示环境？）");
    event_loop.set_control_flow(ControlFlow::Wait);
    let mut app = App {
        cfg,
        window: None,
        gpu: None,
        deadline: None,
        exit_requested: false,
    };
    event_loop.run_app(&mut app).expect("事件循环异常退出");
    println!("[kotera-render] exit clean");
}

#[derive(Debug, Clone)]
struct Cli {
    width: u32,
    height: u32,
    /// 只打印可用后端与适配器后退出（CI / 装机核对用）。
    probe_only: bool,
    /// >0 = 开窗后跑这么多毫秒自动退出（无人值守核对）。
    exit_after_ms: u64,
}

impl Cli {
    fn parse() -> Self {
        let mut cli = Cli {
            width: DEFAULT_W,
            height: DEFAULT_H,
            probe_only: false,
            exit_after_ms: 0,
        };
        let mut args = std::env::args().skip(1);
        while let Some(a) = args.next() {
            match a.as_str() {
                "--adapter" | "--probe" => cli.probe_only = true,
                "--exit-after-ms" => {
                    if let Some(v) = args.next() {
                        cli.exit_after_ms = v.parse().unwrap_or(0);
                    }
                }
                s if s.starts_with("--exit-after-ms=") => {
                    cli.exit_after_ms = s.trim_start_matches("--exit-after-ms=").parse().unwrap_or(0);
                }
                "--screen" => {
                    if let Some(v) = args.next()
                        && let Some((w, h)) = parse_wh(&v)
                    {
                        cli.width = w;
                        cli.height = h;
                    }
                }
                s if s.starts_with("--screen=") => {
                    if let Some((w, h)) = parse_wh(s.trim_start_matches("--screen=")) {
                        cli.width = w;
                        cli.height = h;
                    }
                }
                "--help" | "-h" => {
                    println!(
                        "kotera-render R1\n  --screen=WxH   画布尺寸（缺省 {DEFAULT_W}x{DEFAULT_H}）\n  --adapter      打印适配器与后端后退出\n  --exit-after-ms=N  开窗 N 毫秒后自动退出\n  ESC / 关窗     退出"
                    );
                    std::process::exit(0);
                }
                _ => eprintln!("[kotera-render] 忽略未知参数 {a}"),
            }
        }
        cli
    }
}

fn parse_wh(s: &str) -> Option<(u32, u32)> {
    let (w, h) = s.split_once(['x', 'X'])?;
    Some((w.trim().parse().ok()?, h.trim().parse().ok()?))
}

struct App {
    cfg: Cli,
    window: Option<Arc<winit::window::Window>>,
    gpu: Option<Gpu>,
    /// 自动退出的到点时刻（`--exit-after-ms`，0 = 不设）。
    deadline: Option<std::time::Instant>,
    /// 已请求退出（`about_to_wait` 会被多次调用，避免重复打日志/重复 exit）。
    exit_requested: bool,
}

impl ApplicationHandler for App {
    fn resumed(&mut self, el: &ActiveEventLoop) {
        if self.window.is_some() {
            return;
        }
        let attrs = winit::window::Window::default_attributes()
            .with_title("kotera-render R1")
            .with_inner_size(LogicalSize::new(self.cfg.width, self.cfg.height));
        let window = Arc::new(el.create_window(attrs).expect("创建窗口失败"));
        match pollster::block_on(Gpu::new(window.clone())) {
            Ok(mut gpu) => {
                if self.cfg.probe_only {
                    gpu.report();
                    el.exit();
                    return;
                }
                println!(
                    "[kotera-render] surface={}x{} format={:?} present={:?} dpiScale={} logical={}x{}",
                    gpu.config.width,
                    gpu.config.height,
                    gpu.config.format,
                    gpu.config.present_mode,
                    window.scale_factor(),
                    self.cfg.width,
                    self.cfg.height
                );
                gpu.render();
                self.gpu = Some(gpu);
                if self.cfg.exit_after_ms > 0 {
                    let at = std::time::Instant::now()
                        + std::time::Duration::from_millis(self.cfg.exit_after_ms);
                    self.deadline = Some(at);
                    el.set_control_flow(ControlFlow::WaitUntil(at));
                    println!("[kotera-render] exit-after={}ms", self.cfg.exit_after_ms);
                }
                self.window = Some(window);
            }
            Err(e) => {
                eprintln!("[kotera-render] GPU 初始化失败：{e}");
                el.exit();
            }
        }
    }

    fn window_event(&mut self, el: &ActiveEventLoop, _id: winit::window::WindowId, event: WindowEvent) {
        match event {
            WindowEvent::CloseRequested => el.exit(),
            WindowEvent::KeyboardInput { event, .. } => {
                if event.state == ElementState::Pressed
                    && matches!(event.logical_key, Key::Named(NamedKey::Escape))
                {
                    el.exit();
                }
            }
            WindowEvent::Resized(size) => {
                if let Some(gpu) = self.gpu.as_mut() {
                    gpu.resize(size.width.max(1), size.height.max(1));
                }
            }
            WindowEvent::RedrawRequested => {
                if let Some(gpu) = self.gpu.as_mut() {
                    gpu.render();
                }
            }
            _ => {}
        }
    }

    fn about_to_wait(&mut self, el: &ActiveEventLoop) {
        // 契约 §5：空闲不得空转重绘。清屏是静态的，只在 resize/expose 后重画一次。
        if self.exit_requested {
            return;
        }
        if let Some(at) = self.deadline
            && std::time::Instant::now() >= at
        {
            self.exit_requested = true;
            println!("[kotera-render] deadline reached, exit");
            el.exit();
        }
    }
}

struct Gpu {
    device: wgpu::Device,
    queue: wgpu::Queue,
    surface: wgpu::Surface<'static>,
    config: wgpu::SurfaceConfiguration,
    adapter_info: wgpu::AdapterInfo,
    first_frame_logged: bool,
}

impl Gpu {
    async fn new(window: Arc<winit::window::Window>) -> Result<Self, String> {
        let size = window.inner_size();
        // 契约 §5：只开 PRIMARY（Vulkan | Metal | DX12）。GL 是兜底，不进首选档。
        let mut desc = wgpu::InstanceDescriptor::new_without_display_handle_from_env();
        desc.backends = wgpu::Backends::PRIMARY;
        let instance = wgpu::Instance::new(desc);
        let surface = instance
            .create_surface(window.clone())
            .map_err(|e| format!("create_surface: {e}"))?;

        let adapter = instance
            .request_adapter(&wgpu::RequestAdapterOptions {
                power_preference: wgpu::PowerPreference::HighPerformance,
                compatible_surface: Some(&surface),
                ..Default::default()
            })
            .await
            .map_err(|e| format!("request_adapter: {e}"))?;

        let info = adapter.get_info();
        println!(
            "[kotera-render] adapter={} backend={:?} device_type={:?} driver={} {}",
            info.name, info.backend, info.device_type, info.driver, info.driver_info
        );

        let (device, queue) = adapter
            .request_device(&wgpu::DeviceDescriptor {
                label: Some("kotera-render"),
                ..Default::default()
            })
            .await
            .map_err(|e| format!("request_device: {e}"))?;

        let caps = surface.get_capabilities(&adapter);
        let mut config = surface
            .get_default_config(&adapter, size.width.max(1), size.height.max(1))
            .ok_or_else(|| "surface 不支持任何格式".to_string())?;
        // sRGB 优先：控制台的配色是按 sRGB 给的，走 Unorm 会整体发灰。
        if let Some(f) = caps.formats.iter().copied().find(|f| f.has_srgb_suffix()) {
            config.format = f;
        }
        config.present_mode = wgpu::PresentMode::Fifo;
        surface.configure(&device, &config);

        Ok(Gpu {
            device,
            queue,
            surface,
            config,
            adapter_info: info,
            first_frame_logged: false,
        })
    }

    fn report(&self) {
        println!(
            "[kotera-render] probe adapter={} backend={:?} format={:?} max_texture_2d={}",
            self.adapter_info.name,
            self.adapter_info.backend,
            self.config.format,
            self.device.limits().max_texture_dimension_2d
        );
    }

    fn resize(&mut self, w: u32, h: u32) {
        if w == self.config.width && h == self.config.height {
            return;
        }
        self.config.width = w;
        self.config.height = h;
        self.surface.configure(&self.device, &self.config);
        self.render();
    }

    fn render(&mut self) {
        let frame = match self.surface.get_current_texture() {
            wgpu::CurrentSurfaceTexture::Success(f)
            | wgpu::CurrentSurfaceTexture::Suboptimal(f) => f,
            wgpu::CurrentSurfaceTexture::Outdated | wgpu::CurrentSurfaceTexture::Lost => {
                self.surface.configure(&self.device, &self.config);
                return;
            }
            // Timeout / Occluded / Validation：本帧丢弃，等下一拍（契约 §5：不空转重绘）。
            _ => return,
        };
        let view = frame
            .texture
            .create_view(&wgpu::TextureViewDescriptor::default());
        let mut encoder = self
            .device
            .create_command_encoder(&wgpu::CommandEncoderDescriptor {
                label: Some("clear"),
            });
        {
            let _pass = encoder.begin_render_pass(&wgpu::RenderPassDescriptor {
                label: Some("clear-pass"),
                multiview_mask: None,
                color_attachments: &[Some(wgpu::RenderPassColorAttachment {
                    view: &view,
                    resolve_target: None,
                    depth_slice: None,
                    ops: wgpu::Operations {
                        load: wgpu::LoadOp::Clear(CLEAR_COLOR),
                        store: wgpu::StoreOp::Store,
                    },
                })],
                depth_stencil_attachment: None,
                timestamp_writes: None,
                occlusion_query_set: None,
            });
        }
        self.queue.submit(Some(encoder.finish()));
        self.queue.present(frame);
        if !self.first_frame_logged {
            self.first_frame_logged = true;
            println!(
                "[kotera-render] first frame presented {}x{} (clear)",
                self.config.width, self.config.height
            );
        }
    }
}
