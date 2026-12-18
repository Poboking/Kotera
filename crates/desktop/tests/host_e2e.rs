//! 桌面宿主的端到端验收（R12 §15.4）：窗口档 vs 离屏档逐字节相同、任意比例取景一致。
//!
//! 两条用例都起**真子进程**（`eratw-desktop`），因为要验的正是「真 surface + 真 present」
//! 这条链：进程内调 `run()` 只能测到离屏。
//!
//! - 现场由本文件用 `frame_ir` 现搭（仓库里不放 `.fir` 二进制夹具，免得跟编码侧一起腐化）。
//! - 字体取仓库里唯一的真 TTF（`app/src/main/res/font/ark_pixel.ttf`）；`render` crate 里那几份
//!   是 LFS 指针（135 B），拿来会得到一片空白。
//! - 无显示环境时窗口档明确跳过并打印原因，**不伪造通过**（`ERATW_SKIP_WINDOW=1` 也可主动跳过）。

use std::ffi::c_void;
use std::path::{Path, PathBuf};
use std::process::Command;
use std::sync::atomic::{AtomicUsize, Ordering};

/// 现场：640×360 画布，底色 + 三块分数坐标的矩形 + 两条文本 run（v4 不再有帧内字形）。
const CANVAS_W: u32 = 640;
const CANVAS_H: u32 = 360;
const BG: u32 = 0xFF20_2020;

fn font_path() -> Option<PathBuf> {
    let p = Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("../../assets/fonts/eratw-gothic-subset.ttf");
    let len = std::fs::metadata(&p).ok()?.len();
    // LFS 指针只有百来字节：宁可判没有，也不要拿它当字体。
    (len > 100_000).then_some(p)
}

fn build_frame() -> Vec<u8> {
    use frame_ir::{FrameBuilder, RectInst};

    let mut b = FrameBuilder::new(CANVAS_W, CANVAS_H);
    b.generation(1).screen_key(0xDE5C_7019).background(BG);
    b.camera(0.0, 0.0, CANVAS_W as f32, CANVAS_H as f32);
    b.rect(RectInst::solid(0.0, 0.0, CANVAS_W as f32, CANVAS_H as f32, BG));
    // 故意用 .5 结尾：取景等比档下最容易在边框上出现半像素缝。
    b.rect(RectInst::solid(40.5, 40.0, 120.0, 80.0, 0xFFC0_2020));
    b.rect(RectInst::solid(200.0, 60.5, 90.0, 200.0, 0xFF20_C020));
    b.rect(RectInst::solid(420.0, 100.0, 180.0, 180.5, 0xFF20_40C0));

    b.text_style(frame_ir::TextStyle {
        font_id: frame_ir::font_id("eratw-gothic"),
        size_q: 320,
        wrap: 0,
        ..frame_ir::TextStyle::default()
    });
    let (off, len) = b.push_text("あ");
    b.text_run(frame_ir::TextRun {
        box_: [60.0, 250.0, 40.0, 28.0],
        str_off: off,
        str_len: len,
        style_id: 0,
        color_argb: 0xFFFF_FFFF,
        flags: 0,
        pad: 0,
        pad2: 0,
        clip: frame_ir::Clip::NONE,
    });
    let (off, len) = b.push_text("あ");
    b.text_run(frame_ir::TextRun {
        box_: [120.0, 250.0, 40.0, 28.0],
        str_off: off,
        str_len: len,
        style_id: 0,
        color_argb: 0xFFFF_FF80,
        flags: 0,
        pad: 0,
        pad2: 0,
        clip: frame_ir::Clip::NONE,
    });
    b.encode()
}

/// 写一份现场（`.fir` + `.meta` + `.font`）到 `dir`，返回 `.fir` 路径。
fn write_scene(dir: &Path) -> PathBuf {
    std::fs::create_dir_all(dir).unwrap();
    let fir = dir.join("scene.fir");
    std::fs::write(&fir, build_frame()).unwrap();
    std::fs::write(
        dir.join("scene.fir.meta"),
        format!("eratw-gothic\n20\n{CANVAS_W}\n{CANVAS_H}\n"),
    )
    .unwrap();
    if let Some(f) = font_path() {
        std::fs::copy(f, dir.join("scene.fir.font")).unwrap();
    }
    fir
}

fn work_dir(name: &str) -> PathBuf {
    let d = std::env::temp_dir().join(format!("eratw-desktop-e2e-{name}-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&d);
    d
}

struct Run {
    ok: bool,
    stdout: String,
    stderr: String,
}

fn run_host(args: &[&str]) -> Run {
    let out = Command::new(env!("CARGO_BIN_EXE_eratw-desktop"))
        .args(args)
        .output()
        .expect("起 eratw-desktop 子进程失败");
    Run {
        ok: out.status.success(),
        stdout: String::from_utf8_lossy(&out.stdout).into_owned(),
        stderr: String::from_utf8_lossy(&out.stderr).into_owned(),
    }
}

fn read_png(path: &Path) -> (u32, u32, Vec<u8>) {
    let file = std::fs::File::open(path).unwrap();
    let mut dec = png::Decoder::new(std::io::BufReader::new(file));
    dec.set_transformations(png::Transformations::EXPAND);
    let mut reader = dec.read_info().unwrap();
    let mut buf = vec![0u8; reader.output_buffer_size().unwrap_or(0)];
    let info = reader.next_frame(&mut buf).unwrap();
    buf.truncate(info.buffer_size());
    (info.width, info.height, buf)
}

#[test]
fn window_and_offscreen_agree_byte_for_byte() {
    let dir = work_dir("parity");
    let fir = write_scene(&dir);
    let fir = fir.to_str().unwrap();
    let off = dir.join("offscreen.png");
    let win = dir.join("window.png");
    let size = format!("{CANVAS_W}x{CANVAS_H}");

    let a = run_host(&[
        "--fir",
        fir,
        "--offscreen",
        "--frames",
        "2",
        "--size",
        &size,
        "--shot",
        off.to_str().unwrap(),
    ]);
    assert!(a.ok, "离屏档失败:\n{}\n{}", a.stdout, a.stderr);
    assert!(a.stdout.contains("capture=offscreen"), "读数不对: {}", a.stdout);

    if std::env::var("ERATW_SKIP_WINDOW").is_ok() {
        println!("ERATW_SKIP_WINDOW 置位：跳过窗口档");
        return;
    }
    let b = run_host(&[
        "--fir",
        fir,
        "--frames",
        "2",
        "--size",
        &size,
        "--shot",
        win.to_str().unwrap(),
    ]);
    if !b.ok {
        let no_display = b.stderr.contains("create_window") || b.stderr.contains("EventLoop");
        println!("窗口档未跑成（{}）：{}", if no_display { "无显示环境" } else { "真失败" }, b.stderr);
        assert!(no_display, "窗口档失败且不像环境问题:\n{}\n{}", b.stdout, b.stderr);
        return;
    }
    assert!(b.stdout.contains("capture=surface"), "窗口档没抓上屏帧: {}", b.stdout);

    let (wa, ha, pa) = read_png(&off);
    let (wb, hb, pb) = read_png(&win);
    assert_eq!((wa, ha), (wb, hb), "两档尺寸不一致");
    assert_eq!(pa, pb, "窗口档与离屏档像素不一致（这是 R12 的验收硬线）");
}

#[test]
fn reframe_keeps_content_geometry_at_any_ratio() {
    let dir = work_dir("reframe");
    let fir = write_scene(&dir);
    let fir_s = fir.to_str().unwrap();

    let content = desktop::Rect::new(0.0, 0.0, CANVAS_W as f32, CANVAS_H as f32);
    // 1:1 / 整数倍 / 横向留边 / 纵向留边 / 分数比例。
    for (sw, sh) in [(640u32, 360u32), (1280, 720), (1000, 360), (800, 600), (997, 561)] {
        let shot = dir.join(format!("s-{sw}x{sh}.png"));
        let size = format!("{sw}x{sh}");
        let r = run_host(&[
            "--fir",
            fir_s,
            "--offscreen",
            "--frames",
            "1",
            "--size",
            &size,
            "--shot",
            shot.to_str().unwrap(),
        ]);
        assert!(r.ok, "{size} 失败:\n{}\n{}", r.stdout, r.stderr);

        let (w, h, px) = read_png(&shot);
        assert_eq!((w, h), (sw, sh));

        let f = desktop::Framing::fit(content, (sw, sh));
        // 非底色像素的包围盒（内容底色与留边同为帧头底色，所以只框到图形本身）。
        let (mut min_x, mut min_y, mut max_x, mut max_y) = (u32::MAX, u32::MAX, 0u32, 0u32);
        for y in 0..h {
            for x in 0..w {
                let i = ((y * w + x) * 4) as usize;
                let is_bg =
                    px[i] == (BG >> 16) as u8 && px[i + 1] == (BG >> 8) as u8 && px[i + 2] == BG as u8;
                if !is_bg {
                    min_x = min_x.min(x);
                    min_y = min_y.min(y);
                    max_x = max_x.max(x);
                    max_y = max_y.max(y);
                }
            }
        }
        assert!(
            max_x > min_x && max_y > min_y,
            "{size} 全屏都是底色：内容没画出来"
        );
        // 内容底色与留边同为帧头底色，所以包围盒按**已知图形**的特征矩形判：
        // 三块矩形 + 两个字形都落在 (40.5, 40.0) - (600.0, 280.5) 里。
        let (el, et) = f.to_device(40.5, 40.0);
        let (er, eb) = f.to_device(600.0, 280.5);
        // 1 px 容差：留边中心取整 + 半像素边界的舍入。
        let near = |a: f32, b: f32| (a - b).abs() <= 1.5;
        assert!(near(min_x as f32, el), "{size} 左边界 {} vs {el}", min_x);
        assert!(near(min_y as f32, et), "{size} 上边界 {} vs {et}", min_y);
        assert!(near(max_x as f32 + 1.0, er), "{size} 右边界 {} vs {er}", max_x);
        assert!(near(max_y as f32 + 1.0, eb), "{size} 下边界 {} vs {eb}", max_y);
        // 取景比例与留边：内容等比、居中。
        let d = f.device_content();
        assert!(near(d.l, f.pad.0) && near(d.t, f.pad.1), "{size} 内容没居中: {d:?}");
        // 留边像素就是帧头底色（不需要任何额外实例来铺黑边）。
        if d.t > 0.0 {
            let i = 0usize;
            assert_eq!((px[i], px[i + 1], px[i + 2]), (0x20, 0x20, 0x20), "{size} 上留边不是底色");
        }
    }
}

/// 进程内 C ABI v2（`host-ffi`）：同一帧走 `eratw-desktop --offscreen` 与离屏宿主，
/// 读回 RGBA 必须逐字节相同 —— C ABI 只换「帧怎么进 Rust」，不许改像素。
#[test]
fn ffi_offscreen_matches_static_frame_byte_for_byte() {
    let dir = work_dir("ffi");
    let fir = write_scene(&dir);
    let bytes = std::fs::read(&fir).unwrap();
    let size = format!("{CANVAS_W}x{CANVAS_H}");
    let static_png = dir.join("static.png");
    let a = run_host(&[
        "--fir",
        fir.to_str().unwrap(),
        "--offscreen",
        "--frames",
        "2",
        "--size",
        &size,
        "--shot",
        static_png.to_str().unwrap(),
    ]);
    assert!(a.ok, "静态档失败:\n{}\n{}", a.stdout, a.stderr);

    let desc = eratw_host_ffi::EratwSurfaceDesc::offscreen(CANVAS_W, CANVAS_H);
    let host = unsafe { eratw_host_ffi::eratw_host_create(&desc) };
    assert!(!host.is_null(), "C ABI 建离屏宿主失败");
    if let Ok(font) = std::fs::read(dir.join("scene.fir.font")) {
        let family = b"eratw-gothic";
        let id = unsafe {
            eratw_host_ffi::eratw_host_register_font(
                host,
                family.as_ptr(),
                family.len(),
                font.as_ptr(),
                font.len(),
            )
        };
        assert!(id >= 0, "C ABI 注册字体失败 rc={id}");
    }
    let rc = unsafe { eratw_host_ffi::eratw_host_submit_frame(host, bytes.as_ptr(), bytes.len()) };
    assert_eq!(rc, 0, "C ABI 渲染失败 rc={rc}");
    let mut rgba = vec![0u8; (CANVAS_W * CANVAS_H * 4) as usize];
    let rc = unsafe { eratw_host_ffi::eratw_host_read_pixels(host, rgba.as_mut_ptr(), rgba.len()) };
    assert_eq!(rc, 0, "C ABI 读回失败 rc={rc}");
    unsafe { eratw_host_ffi::eratw_host_destroy(host) };

    let (w, h, px) = read_png(&static_png);
    assert_eq!((w, h), (CANVAS_W, CANVAS_H));
    let static_rgba = match px.len() {
        n if n == rgba.len() => px,
        n if n == (CANVAS_W * CANVAS_H * 3) as usize => px
            .chunks_exact(3)
            .flat_map(|p| [p[0], p[1], p[2], 0xFF])
            .collect(),
        n => panic!("PNG 像素字节 {n} 既不是 RGB 也不是 RGBA"),
    };
    assert_eq!(static_rgba, rgba, "C ABI 离屏与静态档像素不一致");
}

// ---------------------------------------------------------------------------
// S4 §2 P4-5 5f：窗口关闭后的输入 / 释放健壮性
// ---------------------------------------------------------------------------

/// 回调被打了几次（`window_close_then_input_is_rejected_without_panic` 专用）。
static DISPATCHED: AtomicUsize = AtomicUsize::new(0);

unsafe extern "C" fn count_input(_user: *mut c_void, _ev: *const eratw_host_ffi::EratwInputEvent) {
    DISPATCHED.fetch_add(1, Ordering::SeqCst);
}

/// 5f：关窗（= 壳层释放宿主并把句柄置 NULL）之后，输入与其余入口只许
/// 返回合同错误码，**不许 panic / 不许碰已释放内存**。
///
/// ## 判据来自合同（CONTRACT-MULTIPLATFORM-ABI §0）
///
/// - 失效句柄上除 `eratw_host_abi_version*` / `last_error(NULL)` 外一律 `ERATW_E_INVALID_HANDLE`；
/// - `eratw_host_destroy(NULL)` 是**空操作**；同一非 NULL 句柄二次 destroy 是 UB（合同明令调用方只释放一次）。
///
/// 所以本用例把「关窗」落成**调用方真实会做的两件事**：先 `destroy`，再把句柄置 NULL，
/// 然后继续用它走一遍事件循环尾部还可能触发的入口。**不能**拿已释放的非 NULL 指针去试
/// 二次 destroy —— 那是合同禁止的 UB，测它只会测出未定义行为而不是缺陷。
/// 真窗口的关闭时序（winit `CloseRequested` → 宿主存活期内的降级）留给 Wave3 真机（5g）。
#[test]
fn window_close_then_input_is_rejected_without_panic() {
    use eratw_host_ffi::{EratwInputEvent, EratwSurfaceDesc};

    let desc = EratwSurfaceDesc::offscreen(64, 36);
    let host = unsafe { eratw_host_ffi::eratw_host_create(&desc) };
    assert!(!host.is_null(), "C ABI 建离屏宿主失败");

    // 生前：回调在位时输入必须真的送到宿主命中链。
    DISPATCHED.store(0, Ordering::SeqCst);
    let rc = unsafe { eratw_host_ffi::eratw_host_set_input_callback(host, Some(count_input), std::ptr::null_mut()) };
    assert_eq!(rc, eratw_host_ffi::ERATW_OK, "注册输入回调失败 rc={rc}");
    let ev = EratwInputEvent::pointer_down(8.0, 9.0, 1);
    let rc = unsafe { eratw_host_ffi::eratw_host_dispatch_input(host, &ev) };
    assert_eq!(rc, eratw_host_ffi::ERATW_OK, "派发输入失败 rc={rc}");
    assert_eq!(DISPATCHED.load(Ordering::SeqCst), 1, "回调没收到这一条输入");

    // 清回调后仍是成功码，但是空操作（合同：`cb == NULL` 清除）。
    let rc = unsafe { eratw_host_ffi::eratw_host_set_input_callback(host, None, std::ptr::null_mut()) };
    assert_eq!(rc, eratw_host_ffi::ERATW_OK, "清输入回调失败 rc={rc}");
    let rc = unsafe { eratw_host_ffi::eratw_host_dispatch_input(host, &ev) };
    assert_eq!(rc, eratw_host_ffi::ERATW_OK, "无回调时派发应成功空操作 rc={rc}");
    assert_eq!(DISPATCHED.load(Ordering::SeqCst), 1, "清回调后仍投递了输入");

    // 关窗：释放 + 句柄置 NULL（适配层在窗口销毁时的唯一正确收尾）。
    unsafe { eratw_host_ffi::eratw_host_destroy(host) };
    let closed: *mut eratw_host_ffi::EratwHost = std::ptr::null_mut();

    // 尾部事件循环 / 迟到的输入：全部只许回合同错误码，且一次都不许 panic。
    let mut rgba = vec![0u8; 4 * 4 * 4];
    let mut stats = eratw_host_ffi::EratwFrameStats::default();
    let calls: Vec<(&str, i32)> = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        vec![
            (
                "dispatch_input",
                unsafe { eratw_host_ffi::eratw_host_dispatch_input(closed, &ev) },
            ),
            (
                "submit_frame",
                unsafe { eratw_host_ffi::eratw_host_submit_frame(closed, std::ptr::null(), 0) },
            ),
            (
                "read_pixels",
                unsafe { eratw_host_ffi::eratw_host_read_pixels(closed, rgba.as_mut_ptr(), rgba.len()) },
            ),
            (
                "resize_surface",
                unsafe { eratw_host_ffi::eratw_host_resize_surface(closed, 8, 8) },
            ),
            (
                "set_input_callback",
                unsafe { eratw_host_ffi::eratw_host_set_input_callback(closed, Some(count_input), std::ptr::null_mut()) },
            ),
            (
                "last_stats",
                unsafe { eratw_host_ffi::eratw_host_last_stats(closed, &mut stats) },
            ),
        ]
    }))
    .expect("关窗后的宿主入口 panic 了（合同要求只回错误码）");
    for (name, rc) in calls {
        assert_eq!(
            rc,
            eratw_host_ffi::ERATW_E_INVALID_HANDLE,
            "{name} 在关窗后应回 ERATW_E_INVALID_HANDLE，实到 {rc}"
        );
    }

    // 合同明列的静态出口仍可用（它们不看句柄）。
    assert!(
        !unsafe { eratw_host_ffi::eratw_host_last_error(closed) }.is_null(),
        "last_error(NULL) 读线程局部错误时返回了空指针"
    );

    // destroy 幂等：NULL 上再来一次是空操作，不是双重释放。
    let again = std::panic::catch_unwind(|| unsafe { eratw_host_ffi::eratw_host_destroy(closed) });
    assert!(again.is_ok(), "destroy(NULL) panic 了（要求空操作）");
    unsafe { eratw_host_ffi::eratw_host_destroy(closed) };

    // 堆仍然可用：再建再毁一轮，证明上一轮没有把分配器踩坏 / 没有重复释放。
    let host = unsafe { eratw_host_ffi::eratw_host_create(&desc) };
    assert!(!host.is_null(), "释放后重建宿主失败（堆可能已被双重释放踩坏）");
    unsafe { eratw_host_ffi::eratw_host_destroy(host) };
}

// ---------------------------------------------------------------------------
// S4 §9 裁决 4 / P4-3：字体旁路（`.fir` 只带字符串，字形由注册字体光栅）
// ---------------------------------------------------------------------------

/// 场景：整屏底色 + 一条 24 px 的日文文本 run，**没有** `.fir.font` sidecar。
fn write_fontless_scene(dir: &Path) -> PathBuf {
    std::fs::create_dir_all(dir).unwrap();
    let fir = dir.join("fontless.fir");
    std::fs::write(&fir, build_frame()).unwrap();
    std::fs::write(
        dir.join("fontless.fir.meta"),
        format!("eratw-gothic\n20\n{CANVAS_W}\n{CANVAS_H}\n"),
    )
    .unwrap();
    fir
}

/// 没有字体 ⇒ 文本段整段落空（`fonts=0`，帧里只剩底色与矩形）；给 `--assets`（或
/// `.fir.font` sidecar）⇒ 字形真的落进图集（`fonts>=1`，像素与无字体档不同）。
///
/// 这是 P4-3 判红的**根因**用例：`uploads=0` 不是「atlas 没上传」，而是 v4 帧里**没有**
/// 字形位图 —— 字形由 Rust 按注册字体自己光栅。谁把字体旁路弄丢，这条用例先红。
#[test]
fn assets_fonts_make_v4_text_render() {
    let dir = work_dir("fonts");
    let fir = write_fontless_scene(&dir);
    let fir = fir.to_str().unwrap();
    let size = format!("{CANVAS_W}x{CANVAS_H}");
    let bare = dir.join("bare.png");
    let with_fonts = dir.join("fonts.png");

    let a = run_host(&[
        "--fir", fir, "--offscreen", "--frames", "2", "--size", &size,
        "--shot", bare.to_str().unwrap(),
    ]);
    assert!(a.ok, "无字体档失败:\n{}\n{}", a.stdout, a.stderr);
    assert!(a.stdout.contains("fonts=0"), "无字体档不该注册字体: {}", a.stdout);

    // 字号取自仓库随包字体（与生产 `registerBundledFonts` 同一批文件）。
    let fonts_dir = Path::new(env!("CARGO_MANIFEST_DIR")).join("../../assets/fonts");
    if !fonts_dir.is_dir() {
        println!("缺随包字体目录 {}：跳过（判据不可达）", fonts_dir.display());
        return;
    }
    let b = run_host(&[
        "--fir", fir, "--offscreen", "--frames", "2", "--size", &size,
        "--shot", with_fonts.to_str().unwrap(),
        "--assets", fonts_dir.to_str().unwrap(),
    ]);
    assert!(b.ok, "字体旁路档失败:\n{}\n{}", b.stdout, b.stderr);
    assert!(!b.stdout.contains("fonts=0"), "字体旁路没注册任何字体: {}", b.stdout);

    let (wa, ha, pa) = read_png(&bare);
    let (wb, hb, pb) = read_png(&with_fonts);
    assert_eq!((wa, ha), (wb, hb), "两档尺寸不一致");
    assert_ne!(pa, pb, "给了字体旁路，文本 run 仍然一个字都没画（字体没进文本引擎）");
}

