//! `eratw-desktop` —— 桌面静态帧呈现/截图工具（**不是产品路径**）。
//!
//! ```text
//! eratw-desktop --fir <path> [--frames N] [--shot <png>] [--size WxH] [--dpr S]
//!               [--offscreen] [--gles|--vulkan] [--title T]
//!               [--input-script <file>] [--input-trace]
//! ```
//!
//! 产品桌面路径是进程内 C ABI（`crates/desktop-ffi` + Kotlin 壳），帧从 `FrameIrPump` 来；
//! 本二进制只保留 `.fir` 静态档，用于窗口/离屏对拍与无头测试。stdin `EFRM` 两进程管道已删除。
//!
//! - `--frames N`：呈现 N 帧后退出（0 = 跑到关窗）。
//! - `--shot <png>`：抓**最后一帧**写 PNG。窗口档抓的是 surface 后缓冲（上屏帧），
//!   `--offscreen` 档抓离屏目标。
//! - `--size WxH`：目标表面**物理像素**（离屏与窗口同义）。缺省 = 画布 × 显示器缩放。
//! - `--dpr S`：覆盖「缺省窗口尺寸」用的缩放；不影响真实取景（取景按实际表面像素算）。
//! - `--input-script`：回放输入脚本（表面像素坐标），`--input-trace` 打印换算后的逻辑坐标。
//! - 退出码：0 成功 / 1 运行期失败 / 2 参数错误。

use std::path::PathBuf;

use desktop::{HostOptions, Scene};

fn main() {
    env_logger::init();
    let args: Vec<String> = std::env::args().skip(1).collect();
    if args.iter().any(|a| a == "--version" || a == "-V") {
        println!("eratw-desktop {}", env!("CARGO_PKG_VERSION"));
        return;
    }
    match parse(args) {
        Ok((path, mut opt)) => {
            if opt.shot.is_some() && opt.frames == 0 {
                // 截图必须有终点，否则窗口会一直跑不产出文件。
                opt.frames = 3;
            }
            let outcome = match Scene::load(&path) {
                Ok(scene) => desktop::run(scene, opt),
                Err(e) => Err(e),
            };
            match outcome {
                Ok(rep) => println!("{}", rep.line()),
                Err(e) => {
                    eprintln!("eratw-desktop: {e}");
                    std::process::exit(1);
                }
            }
        }
        Err(e) => {
            eprintln!("eratw-desktop: {e}");
            eprintln!(
                "用法: eratw-desktop --fir <path> [--frames N] [--shot <png>] [--size WxH] \
                 [--dpr S] [--offscreen] [--gles] [--atlas 2048] [--title <t>] \
                 [--assets <字体目录>] [--geom-out <tsv>] [--input-script <file>] [--input-trace]"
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
            "--title" => {
                opt.title = Some(take(i)?);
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
            "--input-script" => {
                opt.script = Some(PathBuf::from(take(i)?));
                i += 2;
            }
            "--input-trace" => {
                opt.trace = true;
                i += 1;
            }
            "--report-props" => {
                opt.report_props = Some(PathBuf::from(take(i)?));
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
            "--root" => {
                // 资源根（含 `game/`、`fonts/`、`package.report`）。启动器传进来的就是这个。
                let v = take(i)?;
                std::env::set_var("ERATW_ROOT", v);
                i += 2;
            }
            "--offscreen" => {
                opt.offscreen = true;
                i += 1;
            }
            "--gles" => {
                opt.backends = Some(wgpu::Backends::GL);
                i += 1;
            }
            "--vulkan" => {
                opt.backends = Some(wgpu::Backends::VULKAN);
                i += 1;
            }
            "--live" => {
                return Err("--live 两进程管道已删除：桌面产品路径是进程内 C ABI（desktop-ffi）".into());
            }
            other => return Err(format!("未知参数 {other}")),
        }
    }
    fir.map(|p| (p, opt))
        .ok_or_else(|| "必须给 --fir <path>（--live 已删除）".to_string())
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
