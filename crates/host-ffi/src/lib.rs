//! 跨平台宿主 C ABI v2（`kotera_host.h`）的 Rust 实现。
//!
//! # 边界
//!
//! 桌面、Android、iOS、鸿蒙及后续平台**只**通过这一组 `kotera_host_*` 符号调渲染宿主；
//! C ABI 不含帧内容语义 —— 帧内容仍是 FrameIR v4 字节，逐帧只解码不解释。
//!
//! - 句柄 `KoteraHost` 不透明；句柄内互斥，所以全部入口可从任意线程调用。
//! - 除 `last_error` 外的成功调用清空实例错误；失败把原因写进实例错误（线程局部兜底给
//!   `last_error(NULL)`，用于 `create` 失败这种还没有句柄的路径）。
//! - 每个入口 `catch_unwind`：panic 不跨 FFI，统一映射成 `KOTERA_E_PANIC`。
//! - 输入只做透传：命中/按钮写回/焦点全在平台壳层与 VM，本层不复制任何语义。
//!
//! # 与旧 `desktop-ffi` 的关系
//!
//! 旧 crate 已删除（不留双轨）。v2 把「离屏 / 窗口」从两个构造函数收敛成一份
//! [`KoteraSurfaceDesc`]，并补齐 Android 侧所需的统计、文本几何、资源带与后处理入口，
//! 语义蓝本是旧 `desktop-ffi` 与 `android-jni` 两处的合集（两处不一致处以 `kotera_host.h` 为准）。

use std::cell::RefCell;
use std::ffi::{c_char, c_void, CString};
use std::mem::{offset_of, size_of};
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::sync::{Mutex, MutexGuard};
use std::time::Instant;

use canvas::{Canvas, CanvasConfig};

pub mod abi;

pub use abi::*;

// ---------------------------------------------------------------------------
// 错误通道
// ---------------------------------------------------------------------------

thread_local! {
    /// 线程局部的创建/静态错误：`create` 失败时还没有句柄，只能挂在这里。
    static STATIC_ERROR: RefCell<CString> = RefCell::new(CString::default());
}

fn set_static_error(msg: &str) {
    STATIC_ERROR.with(|slot| *slot.borrow_mut() = CString::new(msg).unwrap_or_default());
}

/// 返回码的符号名，只用于错误文案（调用方拿到的仍是码本身）。
pub fn code_name(code: i32) -> &'static str {
    match code {
        KOTERA_OK => "KOTERA_OK",
        KOTERA_E_INVALID_ARG => "KOTERA_E_INVALID_ARG",
        KOTERA_E_INVALID_HANDLE => "KOTERA_E_INVALID_HANDLE",
        KOTERA_E_DECODE => "KOTERA_E_DECODE",
        KOTERA_E_PANIC => "KOTERA_E_PANIC",
        KOTERA_E_UNSUPPORTED => "KOTERA_E_UNSUPPORTED",
        KOTERA_E_SURFACE => "KOTERA_E_SURFACE",
        KOTERA_E_BUSY => "KOTERA_E_BUSY",
        KOTERA_E_LIMIT => "KOTERA_E_LIMIT",
        _ => "KOTERA_E_UNKNOWN",
    }
}

/// 一次调用失败：码 + 文案（文案进实例错误或线程局部错误）。
#[derive(Debug)]
pub struct Fail {
    code: i32,
    msg: String,
}

impl Fail {
    fn new(code: i32, msg: impl Into<String>) -> Self {
        let msg = msg.into();
        Self {
            code,
            msg: format!("{}: {msg}", code_name(code)),
        }
    }
}

/// 所有入口共用的闸：`catch_unwind` + 错误通道写入/清空。
///
/// `body` 里**不许**在持锁期间调用外部回调（`dispatch_input` 因此先取回调再放锁）。
fn accomplish<T>(
    host: Option<&KoteraHost>,
    name: &str,
    body: impl FnOnce() -> Result<T, Fail>,
) -> Result<T, Fail> {
    match catch_unwind(AssertUnwindSafe(body)) {
        Ok(Ok(v)) => {
            if let Some(h) = host {
                h.clear_error();
            }
            Ok(v)
        }
        Ok(Err(f)) => {
            if let Some(h) = host {
                h.set_error(&f.msg);
            }
            Err(f)
        }
        Err(_) => {
            let f = Fail::new(KOTERA_E_PANIC, format!("panic in {name}"));
            if let Some(h) = host {
                h.set_error(&f.msg);
            }
            Err(f)
        }
    }
}

// ---------------------------------------------------------------------------
// 句柄
// ---------------------------------------------------------------------------

/// 已注册的输入回调；`user` 存成整数以免裸指针把 `KoteraHost` 拖成非 `Send`。
#[derive(Clone, Copy)]
struct InputSlot {
    cb: KoteraInputCallback,
    user: usize,
}

struct Inner {
    /// `Option` 只为 `Drop` 里能**先**丢画布再还窗口引用（字段析构顺序靠不住）。
    canvas: Option<Canvas>,
    last_error: CString,
    /// 当前表面像素尺寸（`resize_surface` 更新；`read_pixels` 的长度判据）。
    width: u32,
    height: u32,
    input: Option<InputSlot>,
    /// `adapter_summary` 的返回缓冲：指针在下次调用前有效。
    summary: CString,
    /// 最近一次 `submit_frame` 的 host 侧分段（纳秒；仅探针开启时更新）。
    probe: HostProbe,
}

/// host-ffi 侧探针分段（`canvas::probe` 之外的边界开销）。
#[derive(Clone, Copy, Default)]
struct HostProbe {
    decode_ns: u64,
    lock_ns: u64,
    submit_ns: u64,
    total_ns: u64,
}

/// 宿主句柄。除 `destroy` 外全部入口只借用它。
pub struct KoteraHost {
    kind: u32,
    inner: Mutex<Inner>,
    /// 只对 `ANDROID_NATIVE_WINDOW` 非零：`ANativeWindow*`，destroy 时 release。
    owned_window: usize,
}

impl KoteraHost {
    fn lock(&self) -> MutexGuard<'_, Inner> {
        // 中毒继续用：持锁期间的 panic 已被 accomplish 捕获，数据仍然自洽。
        self.inner.lock().unwrap_or_else(|e| e.into_inner())
    }

    fn set_error(&self, msg: &str) {
        self.lock().last_error = CString::new(msg).unwrap_or_default();
    }

    fn clear_error(&self) {
        let mut inner = self.lock();
        if !inner.last_error.as_bytes().is_empty() {
            inner.last_error = CString::default();
        }
    }
}

impl Drop for KoteraHost {
    fn drop(&mut self) {
        // 画布必须先于 ANativeWindow 消失：wgpu 只存句柄值、不接管引用计数。
        if let Ok(inner) = self.inner.get_mut() {
            drop(inner.canvas.take());
        }
        if self.owned_window != 0 {
            unsafe { android_window_release(self.owned_window as *mut c_void) };
        }
    }
}

// ---------------------------------------------------------------------------
// ANativeWindow（libandroid.so；非 android target 给空实现，只为主机侧 check）
// ---------------------------------------------------------------------------

#[cfg(target_os = "android")]
#[link(name = "android")]
extern "C" {
    #[allow(non_snake_case)]
    fn ANativeWindow_release(window: *mut c_void);
}

#[cfg(target_os = "android")]
unsafe fn android_window_release(window: *mut c_void) {
    unsafe { ANativeWindow_release(window) };
}

#[cfg(not(target_os = "android"))]
unsafe fn android_window_release(_window: *mut c_void) {}

// ---------------------------------------------------------------------------
// 创建 / 销毁
// ---------------------------------------------------------------------------

/// 建宿主。失败返回 NULL，原因取 `kotera_host_last_error(NULL)`（线程局部）。
///
/// # Safety
/// `desc` 必须是调用方填好的 [`KoteraSurfaceDesc`]，且 `struct_size` 声明的字节数可读。
#[no_mangle]
pub unsafe extern "C" fn kotera_host_create(desc: *const KoteraSurfaceDesc) -> *mut KoteraHost {
    match catch_unwind(AssertUnwindSafe(|| create_inner(desc))) {
        Ok(Ok(p)) => p,
        Ok(Err(f)) => {
            set_static_error(&f.msg);
            std::ptr::null_mut()
        }
        Err(_) => {
            set_static_error(&format!("{}: panic in kotera_host_create", code_name(KOTERA_E_PANIC)));
            std::ptr::null_mut()
        }
    }
}

unsafe fn create_inner(desc: *const KoteraSurfaceDesc) -> Result<*mut KoteraHost, Fail> {
    let Some(d) = desc.as_ref() else {
        return Err(Fail::new(KOTERA_E_INVALID_ARG, "surface desc 为空"));
    };
    let struct_size = d.struct_size as usize;
    if struct_size < KOTERA_SURFACE_DESC_PREFIX {
        return Err(Fail::new(
            KOTERA_E_INVALID_ARG,
            format!("struct_size {struct_size} 小于已知前缀 {KOTERA_SURFACE_DESC_PREFIX}"),
        ));
    }
    if d.abi_version >> 16 != KOTERA_HOST_ABI_MAJOR {
        return Err(Fail::new(
            KOTERA_E_INVALID_ARG,
            format!("abi_version 0x{:08X} 的 major 不是 {KOTERA_HOST_ABI_MAJOR}", d.abi_version),
        ));
    }
    if d.width_px == 0 || d.height_px == 0 {
        return Err(Fail::new(
            KOTERA_E_INVALID_ARG,
            format!("surface 尺寸非法：{}x{}", d.width_px, d.height_px),
        ));
    }
    // 尾部字段只在调用方声明覆盖它们时才读（更小的 struct_size 视为 NULL）。
    let has_tail = struct_size >= size_of::<KoteraSurfaceDesc>();
    let (window, display) = if has_tail {
        (d.window, d.display)
    } else {
        (std::ptr::null_mut(), std::ptr::null_mut())
    };
    let (w, h) = (d.width_px, d.height_px);
    let (canvas, owned_window) = match d.kind {
        KOTERA_SURFACE_OFFSCREEN => (Canvas::headless(CanvasConfig::new(w, h)), 0usize),
        KOTERA_SURFACE_WIN32 => build_win32(window, display, w, h)?,
        KOTERA_SURFACE_ANDROID_NATIVE_WINDOW => build_android(window, w, h)?,
        other => {
            return Err(Fail::new(
                KOTERA_E_UNSUPPORTED,
                format!("不支持的 surface kind {other}（本轮只有 OFFSCREEN / WIN32 / ANDROID）"),
            ))
        }
    };
    let canvas = canvas.map_err(|e| Fail::new(KOTERA_E_SURFACE, format!("建 surface 画布失败: {e}")))?;
    let host = Box::new(KoteraHost {
        kind: d.kind,
        inner: Mutex::new(Inner {
            canvas: Some(canvas),
            last_error: CString::default(),
            width: w,
            height: h,
            input: None,
            summary: CString::default(),
            probe: HostProbe::default(),
        }),
        owned_window,
    });
    Ok(Box::into_raw(host))
}

#[cfg(target_os = "windows")]
fn build_win32(
    window: *mut c_void,
    display: *mut c_void,
    w: u32,
    h: u32,
) -> Result<(Result<Canvas, String>, usize), Fail> {
    use std::num::NonZeroIsize;
    use wgpu::rwh::{RawDisplayHandle, RawWindowHandle, Win32WindowHandle, WindowsDisplayHandle};

    let hwnd = NonZeroIsize::new(window as isize)
        .ok_or_else(|| Fail::new(KOTERA_E_INVALID_ARG, "WIN32 surface 的 window 句柄为空"))?;
    let mut wh = Win32WindowHandle::new(hwnd);
    if !display.is_null() {
        // HWND / HINSTANCE 不转移所有权，宿主只借用。
        wh.hinstance = NonZeroIsize::new(display as isize);
    }
    let canvas = Canvas::from_raw_handle(
        CanvasConfig::new(w, h),
        RawWindowHandle::Win32(wh),
        RawDisplayHandle::Windows(WindowsDisplayHandle::new()),
    );
    Ok((canvas, 0))
}

#[cfg(not(target_os = "windows"))]
fn build_win32(
    _window: *mut c_void,
    _display: *mut c_void,
    _w: u32,
    _h: u32,
) -> Result<(Result<Canvas, String>, usize), Fail> {
    Err(Fail::new(KOTERA_E_UNSUPPORTED, "WIN32 surface 仅 Windows 可用"))
}

#[cfg(target_os = "android")]
fn build_android(
    window: *mut c_void,
    w: u32,
    h: u32,
) -> Result<(Result<Canvas, String>, usize), Fail> {
    use wgpu::rwh::{
        AndroidDisplayHandle, AndroidNdkWindowHandle, RawDisplayHandle, RawWindowHandle,
    };

    let non_null = std::ptr::NonNull::new(window)
        .ok_or_else(|| Fail::new(KOTERA_E_INVALID_ARG, "ANDROID_NATIVE_WINDOW 的 window 为空"))?;
    let canvas = Canvas::from_raw_handle(
        CanvasConfig::new(w, h),
        RawWindowHandle::AndroidNdk(AndroidNdkWindowHandle::new(non_null.cast())),
        RawDisplayHandle::Android(AndroidDisplayHandle::new()),
    );
    // 创建成功后引用计数移交宿主：destroy 时在画布之后 release。
    Ok((canvas, window as usize))
}

#[cfg(not(target_os = "android"))]
fn build_android(
    _window: *mut c_void,
    _w: u32,
    _h: u32,
) -> Result<(Result<Canvas, String>, usize), Fail> {
    Err(Fail::new(
        KOTERA_E_UNSUPPORTED,
        "ANDROID_NATIVE_WINDOW surface 仅 android target 可用",
    ))
}

/// 释放宿主。NULL 空操作；同句柄二次 destroy 是 UB（调用方只释放一次）。
#[no_mangle]
pub unsafe extern "C" fn kotera_host_destroy(host: *mut KoteraHost) {
    if host.is_null() {
        return;
    }
    let _ = catch_unwind(AssertUnwindSafe(|| unsafe { drop(Box::from_raw(host)) }));
}

// ---------------------------------------------------------------------------
// 版本与错误字符串
// ---------------------------------------------------------------------------

/// `(major << 16) | minor` — 当前 `0x00020000`。
#[no_mangle]
pub extern "C" fn kotera_host_abi_version() -> u32 {
    KOTERA_HOST_ABI_VERSION
}

static VERSION_STRING: &[u8] = b"2.0\0";

/// `"2.0"`（NUL 结尾的静态字节，不需释放）。
#[no_mangle]
pub extern "C" fn kotera_host_abi_version_string() -> *const c_char {
    VERSION_STRING.as_ptr().cast()
}

/// 最近一次错误（UTF-8、NUL 结尾）。`host == NULL` 读线程局部的创建/静态错误。
#[no_mangle]
pub unsafe extern "C" fn kotera_host_last_error(host: *const KoteraHost) -> *const c_char {
    match host.as_ref() {
        Some(h) => h.lock().last_error.as_ptr(),
        None => STATIC_ERROR.with(|slot| slot.borrow().as_ptr()),
    }
}

/// 最近一次错误的字节长度（不含 NUL）。0 = 无错误。
#[no_mangle]
pub unsafe extern "C" fn kotera_host_last_error_len(host: *const KoteraHost) -> u32 {
    match host.as_ref() {
        Some(h) => h.lock().last_error.as_bytes().len() as u32,
        None => STATIC_ERROR.with(|slot| slot.borrow().as_bytes().len() as u32),
    }
}

// ---------------------------------------------------------------------------
// 资源：字体 / 资源带 / KTX2
// ---------------------------------------------------------------------------

/// 注册随包字体（`family` 是帧内 `TextStyle.font_id` 的原名）。成功返回非负 id。
///
/// # 为什么 id 要抹掉最高位
///
/// 族名 id 是 `frame_ir::font_id` 的 32 位 FNV-1a 哈希（如 `Saitamaar` 的哈希最高位为 1）。
/// 错误码占用负半轴，若原样回传就会出现「成功返回负数」的自相矛盾。本 ABI 因此统一返回
/// `id & 0x7FFF_FFFF`：它只作**成功判据/不透明标识**；帧内寻址用的仍是族名派生出的
/// `frame_ir::font_id`（Kotlin 侧 `FrameIrIds.fontId` 同源），不经本入口回传。
///
/// # Safety
/// `family` / `ttf` 必须各自指向声明长度的可读内存。
#[no_mangle]
pub unsafe extern "C" fn kotera_host_register_font(
    host: *mut KoteraHost,
    family: *const u8,
    family_len: usize,
    ttf: *const u8,
    ttf_len: usize,
) -> i32 {
    let Some(h) = host.as_ref() else {
        return KOTERA_E_INVALID_HANDLE;
    };
    let r = accomplish(Some(h), "kotera_host_register_font", || {
        if family.is_null() || (ttf.is_null() && ttf_len != 0) {
            return Err(Fail::new(KOTERA_E_INVALID_ARG, "family/ttf 入参为空"));
        }
        if ttf_len == 0 {
            return Err(Fail::new(KOTERA_E_INVALID_ARG, "字体字节为空"));
        }
        // 解码在锁外：family 是 UTF-8 文本，ttf 是大块载荷，都不该压着渲染线程。
        let family = std::str::from_utf8(unsafe { std::slice::from_raw_parts(family, family_len) })
            .map_err(|e| Fail::new(KOTERA_E_INVALID_ARG, format!("字体 family 不是 UTF-8: {e}")))?
            .to_owned();
        let bytes = unsafe { std::slice::from_raw_parts(ttf, ttf_len) }.to_vec();
        let mut inner = h.lock();
        let canvas = inner
            .canvas
            .as_mut()
            .ok_or_else(|| Fail::new(KOTERA_E_INVALID_HANDLE, "画布已销毁"))?;
        Ok((canvas.register_font(&family, bytes) & 0x7fff_ffff) as i32)
    });
    match r {
        Ok(id) => id,
        Err(f) => f.code,
    }
}

/// 加载期一次性投递资源带（`frame_ir::AssetBundle` 字节），回填 `[uploaded, skipped, rejected]`。
/// `out_counts` 可空；解码失败不改已有资源。
///
/// # Safety
/// `bundle` 必须指向 `len` 字节可读内存；`out_counts` 非空时必须可写 3 个 `u32`。
#[no_mangle]
pub unsafe extern "C" fn kotera_host_upload_assets(
    host: *mut KoteraHost,
    bundle: *const u8,
    len: usize,
    out_counts: *mut u32,
) -> i32 {
    let Some(h) = host.as_ref() else {
        return KOTERA_E_INVALID_HANDLE;
    };
    let r = accomplish(Some(h), "kotera_host_upload_assets", || {
        if bundle.is_null() {
            return Err(Fail::new(KOTERA_E_INVALID_ARG, "资源带指针为空"));
        }
        let raw = unsafe { std::slice::from_raw_parts(bundle, len) };
        let decoded = frame_ir::AssetBundle::decode(raw)
            .map_err(|e| Fail::new(KOTERA_E_DECODE, format!("AssetBundle 解码失败: {e}")))?;
        let (uploaded, skipped, rejected) = {
            let mut inner = h.lock();
            let canvas = inner
                .canvas
                .as_mut()
                .ok_or_else(|| Fail::new(KOTERA_E_INVALID_HANDLE, "画布已销毁"))?;
            canvas.upload_assets(&decoded)
        };
        if !out_counts.is_null() {
            unsafe {
                out_counts.write(uploaded);
                out_counts.add(1).write(skipped);
                out_counts.add(2).write(rejected);
            }
        }
        Ok(())
    });
    match r {
        Ok(()) => KOTERA_OK,
        Err(f) => f.code,
    }
}

/// 带外 KTX2（Basis Universal）→ 按端能力转码进显存。帧里只出现 `handle`
/// （= `frame_ir::texture_id`），同 `generation` 幂等。
///
/// # Safety
/// `ktx2` 必须指向 `len` 字节可读内存。
#[no_mangle]
pub unsafe extern "C" fn kotera_host_upload_ktx2(
    host: *mut KoteraHost,
    handle: u64,
    generation: u32,
    ktx2: *const u8,
    len: usize,
) -> i32 {
    let Some(h) = host.as_ref() else {
        return KOTERA_E_INVALID_HANDLE;
    };
    let r = accomplish(Some(h), "kotera_host_upload_ktx2", || {
        if ktx2.is_null() {
            return Err(Fail::new(KOTERA_E_INVALID_ARG, "ktx2 指针为空"));
        }
        let bytes = unsafe { std::slice::from_raw_parts(ktx2, len) };
        // 带外纹理只有句柄跨 ABI；名字用于 Canvas 内部日志，不参与寻址。
        let name = format!("ktx2#{handle}");
        let mut inner = h.lock();
        let canvas = inner
            .canvas
            .as_mut()
            .ok_or_else(|| Fail::new(KOTERA_E_INVALID_HANDLE, "画布已销毁"))?;
        canvas
            .upload_ktx2(
                &name,
                handle,
                generation,
                bytes,
                frame_ir::TexSemantic::Linear,
                frame_ir::WrapMode::Clamp,
            )
            .map(|_| ())
            .map_err(|e| Fail::new(KOTERA_E_DECODE, format!("KTX2 解码/转码失败: {e}")))
    });
    match r {
        Ok(()) => KOTERA_OK,
        Err(f) => f.code,
    }
}

// ---------------------------------------------------------------------------
// 会话级参数
// ---------------------------------------------------------------------------

/// 选档策略：`0=AUTO, 1=RGBA8, 2=BC7, 3=ETC2_RGBA8, 4=ASTC_4X4`；越界返回 `KOTERA_E_INVALID_ARG`。
#[no_mangle]
pub unsafe extern "C" fn kotera_host_set_texture_policy(host: *mut KoteraHost, policy: u32) -> i32 {
    let Some(h) = host.as_ref() else {
        return KOTERA_E_INVALID_HANDLE;
    };
    let r = accomplish(Some(h), "kotera_host_set_texture_policy", || {
        let resolved = match policy {
            0 => canvas::images::FormatPolicy::Auto,
            1 => canvas::images::FormatPolicy::Force(frame_ir::TexFormat::Rgba8),
            2 => canvas::images::FormatPolicy::Force(frame_ir::TexFormat::Bc7),
            3 => canvas::images::FormatPolicy::Force(frame_ir::TexFormat::Etc2Rgba8),
            4 => canvas::images::FormatPolicy::Force(frame_ir::TexFormat::Astc4x4),
            other => {
                return Err(Fail::new(
                    KOTERA_E_INVALID_ARG,
                    format!("texture policy {other} 越界（0..=4）"),
                ))
            }
        };
        let mut inner = h.lock();
        let canvas = inner
            .canvas
            .as_mut()
            .ok_or_else(|| Fail::new(KOTERA_E_INVALID_HANDLE, "画布已销毁"))?;
        canvas.set_texture_policy(resolved);
        Ok(())
    });
    match r {
        Ok(()) => KOTERA_OK,
        Err(f) => f.code,
    }
}

/// 后处理参数下发（会话级）：`count` 必须为 7，任一值 NaN/Inf 或强度为负即拒收。
///
/// # Safety
/// `values` 必须指向 `count` 个 `f32`。
#[no_mangle]
pub unsafe extern "C" fn kotera_host_set_post_fx(
    host: *mut KoteraHost,
    values: *const f32,
    count: usize,
) -> i32 {
    let Some(h) = host.as_ref() else {
        return KOTERA_E_INVALID_HANDLE;
    };
    let r = accomplish(Some(h), "kotera_host_set_post_fx", || {
        if values.is_null() {
            return Err(Fail::new(KOTERA_E_INVALID_ARG, "post_fx 参数为空"));
        }
        if count != canvas::post::PostFx::SLICE_LEN {
            return Err(Fail::new(
                KOTERA_E_INVALID_ARG,
                format!("post_fx 长度 {count} != {}", canvas::post::PostFx::SLICE_LEN),
            ));
        }
        let slice = unsafe { std::slice::from_raw_parts(values, count) };
        let post = canvas::post::PostFx::from_slice(slice)
            .map_err(|e| Fail::new(KOTERA_E_INVALID_ARG, format!("后处理参数被拒: {e}")))?;
        let mut inner = h.lock();
        let canvas = inner
            .canvas
            .as_mut()
            .ok_or_else(|| Fail::new(KOTERA_E_INVALID_HANDLE, "画布已销毁"))?;
        canvas.set_post(post);
        Ok(())
    });
    match r {
        Ok(()) => KOTERA_OK,
        Err(f) => f.code,
    }
}

// ---------------------------------------------------------------------------
// 帧
// ---------------------------------------------------------------------------

/// 请求在下次 `submit` 时抓取一帧 Win32 surface 上屏帧供 `read_pixels` 读取（一次有效）。
///
/// 默认提交不做 GPU 回读；只有显式截图路径需要调用本入口。离屏宿主为兼容的无操作
/// （`read_pixels` 直接读离屏目标）；Android surface 返回 [`KOTERA_E_UNSUPPORTED`]。
#[no_mangle]
pub unsafe extern "C" fn kotera_host_request_capture(host: *mut KoteraHost) -> i32 {
    let Some(h) = host.as_ref() else {
        return KOTERA_E_INVALID_HANDLE;
    };
    let r = accomplish(Some(h), "kotera_host_request_capture", || {
        if h.kind == KOTERA_SURFACE_ANDROID_NATIVE_WINDOW {
            return Err(Fail::new(
                KOTERA_E_UNSUPPORTED,
                "ANDROID surface 没有 CPU 可读目标，不支持抓帧",
            ));
        }
        let mut inner = h.lock();
        let canvas = inner
            .canvas
            .as_mut()
            .ok_or_else(|| Fail::new(KOTERA_E_INVALID_HANDLE, "画布已销毁"))?;
        if h.kind == KOTERA_SURFACE_WIN32 {
            canvas.request_capture();
        }
        Ok(())
    });
    match r {
        Ok(()) => KOTERA_OK,
        Err(f) => f.code,
    }
}

/// 提交一帧 FrameIR v4 字节；解码后可提交即返回 0，不等 GPU 完成。
///
/// 默认不抓帧；Win32 窗口档仅有先前显式 `kotera_host_request_capture` 请求时才会在
/// 本次提交中抓取一帧（供随后的 `read_pixels` 读取）。
///
/// # Safety
/// `frame_ir` 必须指向 `len` 字节可读内存。
#[no_mangle]
pub unsafe extern "C" fn kotera_host_submit_frame(
    host: *mut KoteraHost,
    frame_ir: *const u8,
    len: usize,
) -> i32 {
    let Some(h) = host.as_ref() else {
        return KOTERA_E_INVALID_HANDLE;
    };
    let r = accomplish(Some(h), "kotera_host_submit_frame", || {
        if frame_ir.is_null() {
            return Err(Fail::new(KOTERA_E_INVALID_ARG, "frame_ir 指针为空"));
        }
        let bytes = unsafe { std::slice::from_raw_parts(frame_ir, len) };
        let probe_on = canvas::probe::enabled();
        let t_all = if probe_on { Some(Instant::now()) } else { None };
        let t_decode = if probe_on { Some(Instant::now()) } else { None };
        // 解码在锁外：帧是几十 KB 级载荷，解码失败不许影响已有状态。
        let frame = frame_ir::Frame::decode(bytes)
            .map_err(|e| Fail::new(KOTERA_E_DECODE, format!("FrameIR 解码失败: {e}")))?;
        let decode_ns = t_decode.map(|t| t.elapsed().as_nanos() as u64).unwrap_or(0);
        let t_lock = if probe_on { Some(Instant::now()) } else { None };
        let mut inner = h.lock();
        let lock_ns = t_lock.map(|t| t.elapsed().as_nanos() as u64).unwrap_or(0);
        let canvas = inner
            .canvas
            .as_mut()
            .ok_or_else(|| Fail::new(KOTERA_E_INVALID_HANDLE, "画布已销毁"))?;
        let t_submit = if probe_on { Some(Instant::now()) } else { None };
        canvas.submit(&frame);
        if probe_on {
            let submit_ns = t_submit.map(|t| t.elapsed().as_nanos() as u64).unwrap_or(0);
            let total_ns = t_all.map(|t| t.elapsed().as_nanos() as u64).unwrap_or(0);
            inner.probe = HostProbe {
                decode_ns,
                lock_ns,
                submit_ns,
                total_ns,
            };
        }
        Ok(())
    });
    match r {
        Ok(()) => KOTERA_OK,
        Err(f) => f.code,
    }
}

/// 读回当前帧 RGBA8 行主序。`out_len` 必须等于当前表面 `width*height*4`。
///
/// 离屏档读离屏目标；Win32 档读最近一次显式请求所抓的上屏帧（未请求或已取走返回
/// [`KOTERA_E_SURFACE`]）；Android surface 无 CPU 可读目标。
///
/// # Safety
/// `out` 必须指向 `out_len` 字节可写内存。
#[no_mangle]
pub unsafe extern "C" fn kotera_host_read_pixels(
    host: *mut KoteraHost,
    out: *mut u8,
    out_len: usize,
) -> i32 {
    let Some(h) = host.as_ref() else {
        return KOTERA_E_INVALID_HANDLE;
    };
    let r = accomplish(Some(h), "kotera_host_read_pixels", || {
        if h.kind == KOTERA_SURFACE_ANDROID_NATIVE_WINDOW {
            return Err(Fail::new(
                KOTERA_E_UNSUPPORTED,
                "ANDROID surface 没有 CPU 可读目标（read_pixels 仅离屏与 Win32 窗口可用）",
            ));
        }
        if out.is_null() {
            return Err(Fail::new(KOTERA_E_INVALID_ARG, "读回缓冲为空"));
        }
        let (width, height, pixels) = {
            let mut inner = h.lock();
            let (width, height) = (inner.width, inner.height);
            let canvas = inner
                .canvas
                .as_mut()
                .ok_or_else(|| Fail::new(KOTERA_E_INVALID_HANDLE, "画布已销毁"))?;
            let pixels = if h.kind == KOTERA_SURFACE_WIN32 {
                canvas.take_capture().map(|c| c.rgba).unwrap_or_default()
            } else {
                canvas.read_pixels()
            };
            (width, height, pixels)
        };
        let want = width as usize * height as usize * 4;
        if out_len != want {
            return Err(Fail::new(
                KOTERA_E_INVALID_ARG,
                format!("out_len {out_len} != 表面 {width}x{height} 的 {want}"),
            ));
        }
        if pixels.len() != want {
            return Err(Fail::new(
                KOTERA_E_SURFACE,
                format!("读回字节 {} != {want}（帧头画布尺寸与表面尺寸不一致？）", pixels.len()),
            ));
        }
        unsafe { std::ptr::copy_nonoverlapping(pixels.as_ptr(), out, want) };
        Ok(())
    });
    match r {
        Ok(()) => KOTERA_OK,
        Err(f) => f.code,
    }
}

/// CAP-00 诊断：presenter 源纹理当前尺寸（`read_presented_source_rgba` 的长度判据）。
///
/// # Safety
/// `out_w` / `out_h` 必须指向可写 `u32`。
#[no_mangle]
pub unsafe extern "C" fn kotera_host_presented_source_size(
    host: *mut KoteraHost,
    out_w: *mut u32,
    out_h: *mut u32,
) -> i32 {
    let Some(h) = host.as_ref() else {
        return KOTERA_E_INVALID_HANDLE;
    };
    let r = accomplish(Some(h), "kotera_host_presented_source_size", || {
        if out_w.is_null() || out_h.is_null() {
            return Err(Fail::new(KOTERA_E_INVALID_ARG, "尺寸输出指针为空"));
        }
        let inner = h.lock();
        let canvas = inner
            .canvas
            .as_ref()
            .ok_or_else(|| Fail::new(KOTERA_E_INVALID_HANDLE, "画布已销毁"))?;
        let (w, hgt) = canvas.presented_source_size().ok_or_else(|| {
            Fail::new(KOTERA_E_SURFACE, "presenter 源纹理尚未建立（先提交一帧）")
        })?;
        unsafe {
            *out_w = w;
            *out_h = hgt;
        }
        Ok(())
    });
    match r {
        Ok(()) => KOTERA_OK,
        Err(f) => f.code,
    }
}

/// CAP-00 诊断：显式回读 presenter 源纹理为紧凑 RGBA8（`out_len` 必须等于 `w*h*4`）。
///
/// 与 `read_pixels` 不同：Android surface 档同样可用（读的是画进 `presenter.source` 的离屏
/// 场景纹理，不依赖交换链后缓冲）；调用会做一次 GPU 同步等待，生产帧路径不调用它。
///
/// # Safety
/// `out` 必须指向 `out_len` 字节可写内存。
#[no_mangle]
pub unsafe extern "C" fn kotera_host_read_presented_source_rgba(
    host: *mut KoteraHost,
    out: *mut u8,
    out_len: usize,
) -> i32 {
    let Some(h) = host.as_ref() else {
        return KOTERA_E_INVALID_HANDLE;
    };
    let r = accomplish(Some(h), "kotera_host_read_presented_source_rgba", || {
        if out.is_null() {
            return Err(Fail::new(KOTERA_E_INVALID_ARG, "读回缓冲为空"));
        }
        let (size, pixels) = {
            let mut inner = h.lock();
            let canvas = inner
                .canvas
                .as_mut()
                .ok_or_else(|| Fail::new(KOTERA_E_INVALID_HANDLE, "画布已销毁"))?;
            let Some(size) = canvas.presented_source_size() else {
                return Err(Fail::new(
                    KOTERA_E_SURFACE,
                    "presenter 源纹理尚未建立（先提交一帧）",
                ));
            };
            let pixels = canvas.read_presented_source_rgba();
            (size, pixels)
        };
        let (width, height) = size;
        let want = width as usize * height as usize * 4;
        if out_len != want {
            return Err(Fail::new(
                KOTERA_E_INVALID_ARG,
                format!("out_len {out_len} != presenter 源 {width}x{height} 的 {want}"),
            ));
        }
        if pixels.len() != want {
            return Err(Fail::new(
                KOTERA_E_SURFACE,
                format!("回读字节 {} != {want}", pixels.len()),
            ));
        }
        unsafe { std::ptr::copy_nonoverlapping(pixels.as_ptr(), out, want) };
        Ok(())
    });
    match r {
        Ok(()) => KOTERA_OK,
        Err(f) => f.code,
    }
}

/// 只改表面像素尺寸（画布逻辑尺寸的唯一来源是 FrameIR 帧头）。
#[no_mangle]
pub unsafe extern "C" fn kotera_host_resize_surface(
    host: *mut KoteraHost,
    width: u32,
    height: u32,
) -> i32 {
    let Some(h) = host.as_ref() else {
        return KOTERA_E_INVALID_HANDLE;
    };
    let r = accomplish(Some(h), "kotera_host_resize_surface", || {
        if width == 0 || height == 0 {
            return Err(Fail::new(
                KOTERA_E_INVALID_ARG,
                format!("resize 尺寸非法：{width}x{height}"),
            ));
        }
        let mut inner = h.lock();
        let canvas = inner
            .canvas
            .as_mut()
            .ok_or_else(|| Fail::new(KOTERA_E_INVALID_HANDLE, "画布已销毁"))?;
        if h.kind == KOTERA_SURFACE_OFFSCREEN {
            // 离屏档的渲染目标就是画布本身，改尺寸即重建目标。
            canvas.resize(width, height);
        } else {
            canvas.resize_surface(width, height);
        }
        inner.width = width;
        inner.height = height;
        Ok(())
    });
    match r {
        Ok(()) => KOTERA_OK,
        Err(f) => f.code,
    }
}

// ---------------------------------------------------------------------------
// 输入
// ---------------------------------------------------------------------------

/// 注册输入回调；`cb == NULL` 清除（此后 `dispatch_input` 是空操作）。
///
/// # Safety
/// `user` 原样透传，生命周期由调用方保证。
#[no_mangle]
pub unsafe extern "C" fn kotera_host_set_input_callback(
    host: *mut KoteraHost,
    cb: Option<KoteraInputCallback>,
    user: *mut c_void,
) -> i32 {
    let Some(h) = host.as_ref() else {
        return KOTERA_E_INVALID_HANDLE;
    };
    let r = accomplish(Some(h), "kotera_host_set_input_callback", || {
        h.lock().input = cb.map(|cb| InputSlot {
            cb,
            user: user as usize,
        });
        Ok(())
    });
    match r {
        Ok(()) => KOTERA_OK,
        Err(f) => f.code,
    }
}

/// 把一次输入事件原样交给已注册回调（在调用线程同步执行，**不持**宿主锁）。
///
/// 事件先归一成完整结构再交给回调：调用方给的是短前缀时，回调也只会看到 0 值尾巴。
///
/// # Safety
/// `ev` 必须指向至少 `struct_size` 字节可读内存。
#[no_mangle]
pub unsafe extern "C" fn kotera_host_dispatch_input(
    host: *mut KoteraHost,
    ev: *const KoteraInputEvent,
) -> i32 {
    let Some(h) = host.as_ref() else {
        return KOTERA_E_INVALID_HANDLE;
    };
    let r = accomplish(Some(h), "kotera_host_dispatch_input", || {
        let normalized = unsafe { read_input_event(ev)? };
        // 先取回调再放锁：回调内允许再调 host API（新的调用点自己抢锁）。
        let slot = h.lock().input;
        if let Some(slot) = slot {
            unsafe { (slot.cb)(slot.user as *mut c_void, &normalized) };
        }
        Ok(())
    });
    match r {
        Ok(()) => KOTERA_OK,
        Err(f) => f.code,
    }
}

unsafe fn field_u32(ev: *const KoteraInputEvent, off: usize) -> u32 {
    unsafe { std::ptr::read_unaligned((ev as *const u8).add(off).cast::<u32>()) }
}

unsafe fn field_f32(ev: *const KoteraInputEvent, off: usize) -> f32 {
    unsafe { std::ptr::read_unaligned((ev as *const u8).add(off).cast::<f32>()) }
}

/// 按调用方声明的 `struct_size` 逐字段取值；短前缀只读它覆盖到的部分。
unsafe fn read_input_event(ev: *const KoteraInputEvent) -> Result<KoteraInputEvent, Fail> {
    if ev.is_null() {
        return Err(Fail::new(KOTERA_E_INVALID_ARG, "输入事件为空"));
    }
    let struct_size = unsafe { field_u32(ev, offset_of!(KoteraInputEvent, struct_size)) } as usize;
    if struct_size < KOTERA_INPUT_PREFIX {
        return Err(Fail::new(
            KOTERA_E_INVALID_ARG,
            format!("输入事件 struct_size {struct_size} 小于已知前缀 {KOTERA_INPUT_PREFIX}"),
        ));
    }
    let mut out = KoteraInputEvent::default();
    out.kind = unsafe { field_u32(ev, offset_of!(KoteraInputEvent, kind)) };
    out.x = unsafe { field_f32(ev, offset_of!(KoteraInputEvent, x)) };
    out.y = unsafe { field_f32(ev, offset_of!(KoteraInputEvent, y)) };
    if out.kind > KOTERA_INPUT_KIND_MAX {
        return Err(Fail::new(
            KOTERA_E_INVALID_ARG,
            format!("输入事件 kind {} 越界（0..={KOTERA_INPUT_KIND_MAX}）", out.kind),
        ));
    }
    let covers = |off: usize, size: usize| struct_size >= off + size;
    if covers(offset_of!(KoteraInputEvent, delta_x), 4) {
        out.delta_x = unsafe { field_f32(ev, offset_of!(KoteraInputEvent, delta_x)) };
    }
    if covers(offset_of!(KoteraInputEvent, delta_y), 4) {
        out.delta_y = unsafe { field_f32(ev, offset_of!(KoteraInputEvent, delta_y)) };
    }
    if covers(offset_of!(KoteraInputEvent, buttons), 4) {
        out.buttons = unsafe { field_u32(ev, offset_of!(KoteraInputEvent, buttons)) };
    }
    if covers(offset_of!(KoteraInputEvent, modifiers), 4) {
        out.modifiers = unsafe { field_u32(ev, offset_of!(KoteraInputEvent, modifiers)) };
    }
    if covers(offset_of!(KoteraInputEvent, keycode), 4) {
        out.keycode = unsafe { field_u32(ev, offset_of!(KoteraInputEvent, keycode)) };
    }
    if covers(offset_of!(KoteraInputEvent, focused), 4) {
        out.focused = unsafe { field_u32(ev, offset_of!(KoteraInputEvent, focused)) };
    }
    if covers(offset_of!(KoteraInputEvent, text_len), 4) {
        out.text_len = unsafe { field_u32(ev, offset_of!(KoteraInputEvent, text_len)) };
        if out.text_len as usize > KOTERA_INPUT_TEXT_CAP {
            return Err(Fail::new(
                KOTERA_E_LIMIT,
                format!("TEXT 文本 {} 字节超过上限 {KOTERA_INPUT_TEXT_CAP}（适配层须分片）", out.text_len),
            ));
        }
        if out.text_len > 0 {
            let off = offset_of!(KoteraInputEvent, text);
            if !covers(off, out.text_len as usize) {
                return Err(Fail::new(
                    KOTERA_E_INVALID_ARG,
                    "struct_size 未覆盖声明的 text_len",
                ));
            }
            let src = unsafe { (ev as *const u8).add(off) };
            unsafe { std::ptr::copy_nonoverlapping(src, out.text.as_mut_ptr(), out.text_len as usize) };
        }
    }
    Ok(out)
}

// ---------------------------------------------------------------------------
// 读数
// ---------------------------------------------------------------------------

/// 最近一帧读数。`out.struct_size` 小于 16 返回 `KOTERA_E_INVALID_ARG`；
/// 调用方声明多少字节就只写多少（更小的前缀只收到前缀）。
///
/// # Safety
/// `out` 必须指向至少 `out.struct_size` 字节可写内存。
#[no_mangle]
pub unsafe extern "C" fn kotera_host_last_stats(host: *mut KoteraHost, out: *mut KoteraFrameStats) -> i32 {
    let Some(h) = host.as_ref() else {
        return KOTERA_E_INVALID_HANDLE;
    };
    let r = accomplish(Some(h), "kotera_host_last_stats", || {
        if out.is_null() {
            return Err(Fail::new(KOTERA_E_INVALID_ARG, "stats 输出为空"));
        }
        let wanted = unsafe { (*out).struct_size } as usize;
        if wanted < KOTERA_FRAME_STATS_PREFIX {
            return Err(Fail::new(
                KOTERA_E_INVALID_ARG,
                format!("stats struct_size {wanted} 小于已知前缀 {KOTERA_FRAME_STATS_PREFIX}"),
            ));
        }
        let stats = {
            let inner = h.lock();
            let canvas = inner
                .canvas
                .as_ref()
                .ok_or_else(|| Fail::new(KOTERA_E_INVALID_HANDLE, "画布已销毁"))?;
            canvas.last_stats.clone()
        };
        let mut missing_texture_ids = [0u64; KOTERA_MISSING_TEXTURE_IDS_CAP];
        let missing_n = stats.missing_texture_ids.len().min(KOTERA_MISSING_TEXTURE_IDS_CAP);
        missing_texture_ids[..missing_n]
            .copy_from_slice(&stats.missing_texture_ids[..missing_n]);
        let full = KoteraFrameStats {
            struct_size: size_of::<KoteraFrameStats>() as u32,
            abi_version: KOTERA_HOST_ABI_VERSION,
            instances: u64::from(stats.instances),
            draw_calls: u64::from(stats.draw_calls),
            instance_bytes: stats.instance_bytes,
            cpu_prepare_us: stats.cpu_prepare_us,
            gpu_frame_us: stats.gpu_frame_us,
            glyph_uploads: u64::from(stats.glyph_uploads),
            // 定点化：f32 → 万分之一，避免为一个读数多开一个 float 通道。
            atlas_fill_bits: (f64::from(stats.atlas_fill) * 10_000.0).round() as u64,
            image_bytes: stats.image_bytes,
            image_base_bytes: stats.image_base_bytes,
            image_peak_bytes: stats.image_peak_bytes,
            image_fallbacks: u64::from(stats.image_fallbacks),
            fmt_rgba8: u64::from(stats.image_formats[0]),
            fmt_etc2: u64::from(stats.image_formats[1]),
            fmt_astc: u64::from(stats.image_formats[2]),
            fmt_bc7: u64::from(stats.image_formats[3]),
            missing_texture_count: stats.missing_texture_ids.len() as u64,
            missing_texture_ids,
            missing_texture_ids_truncated: u64::from(stats.missing_texture_ids_truncated),
            effect_runs: u64::from(stats.effect_runs),
            effect_fallbacks: u64::from(stats.effect_fallbacks),
        };
        let n = wanted.min(size_of::<KoteraFrameStats>());
        unsafe {
            std::ptr::copy_nonoverlapping(
                (&full as *const KoteraFrameStats).cast::<u8>(),
                out.cast::<u8>(),
                n,
            )
        };
        Ok(())
    });
    match r {
        Ok(()) => KOTERA_OK,
        Err(f) => f.code,
    }
}

/// 最近一次 `submit_frame` 的分段探针（纳秒）。默认关闭（`KOTERA_WGPU_PROBE`）时全 0。
///
/// `out.struct_size` 小于 16 返回 `KOTERA_E_INVALID_ARG`；只写 min(struct_size, sizeof)。
///
/// # Safety
/// `out` 必须指向至少 `out.struct_size` 字节可写内存。
#[no_mangle]
pub unsafe extern "C" fn kotera_host_last_probe(host: *mut KoteraHost, out: *mut KoteraHostProbe) -> i32 {
    let Some(h) = host.as_ref() else {
        return KOTERA_E_INVALID_HANDLE;
    };
    let r = accomplish(Some(h), "kotera_host_last_probe", || {
        if out.is_null() {
            return Err(Fail::new(KOTERA_E_INVALID_ARG, "probe 输出为空"));
        }
        let wanted = unsafe { (*out).struct_size } as usize;
        if wanted < KOTERA_HOST_PROBE_PREFIX {
            return Err(Fail::new(
                KOTERA_E_INVALID_ARG,
                format!("probe struct_size {wanted} 小于已知前缀 {KOTERA_HOST_PROBE_PREFIX}"),
            ));
        }
        let (host_probe, canvas_probe) = {
            let inner = h.lock();
            let canvas = inner
                .canvas
                .as_ref()
                .ok_or_else(|| Fail::new(KOTERA_E_INVALID_HANDLE, "画布已销毁"))?;
            (inner.probe, canvas.last_probe)
        };
        let full = KoteraHostProbe {
            struct_size: size_of::<KoteraHostProbe>() as u32,
            abi_version: KOTERA_HOST_ABI_VERSION,
            decode_ns: host_probe.decode_ns,
            lock_ns: host_probe.lock_ns,
            submit_ns: host_probe.submit_ns,
            total_ns: host_probe.total_ns,
            upload_ns: canvas_probe.upload_ns,
            build_ns: canvas_probe.build_ns,
            target_ns: canvas_probe.target_ns,
            render_ns: canvas_probe.render_ns,
            present_ns: canvas_probe.present_ns,
            capture_ns: canvas_probe.capture_ns,
            capture_copy_ns: canvas_probe.capture_copy_ns,
            capture_wait_ns: canvas_probe.capture_wait_ns,
            capture_swizzle_ns: canvas_probe.capture_swizzle_ns,
            gpu_wait_ns: canvas_probe.gpu_wait_ns,
        };
        let n = wanted.min(size_of::<KoteraHostProbe>());
        unsafe {
            std::ptr::copy_nonoverlapping(
                (&full as *const KoteraHostProbe).cast::<u8>(),
                out.cast::<u8>(),
                n,
            );
        }
        Ok(())
    });
    match r {
        Ok(()) => KOTERA_OK,
        Err(f) => f.code,
    }
}

/// 最近一帧每条文本 run 的几何：每个 run 5 个 float（`runIndex, x0, y0, x1, y1`）。
///
/// 容量不足写所需 float 数并返回 `KOTERA_E_LIMIT`；无帧时写 0 并返回 0。
///
/// # Safety
/// `out` 必须可写 `out_capacity` 个 `f32`；`out_floats_written` 必须可写。
#[no_mangle]
pub unsafe extern "C" fn kotera_host_text_geometry(
    host: *mut KoteraHost,
    out: *mut f32,
    out_capacity: u32,
    out_floats_written: *mut u32,
) -> i32 {
    let Some(h) = host.as_ref() else {
        return KOTERA_E_INVALID_HANDLE;
    };
    let r = accomplish(Some(h), "kotera_host_text_geometry", || {
        if out_floats_written.is_null() {
            return Err(Fail::new(KOTERA_E_INVALID_ARG, "out_floats_written 为空"));
        }
        let vals: Vec<f32> = {
            let inner = h.lock();
            let canvas = inner
                .canvas
                .as_ref()
                .ok_or_else(|| Fail::new(KOTERA_E_INVALID_HANDLE, "画布已销毁"))?;
            canvas
                .last_text_geometry
                .iter()
                .flat_map(|r| {
                    [
                        r.run_index as f32,
                        r.bounds[0],
                        r.bounds[1],
                        r.bounds[2],
                        r.bounds[3],
                    ]
                })
                .collect()
        };
        unsafe { out_floats_written.write(vals.len() as u32) };
        if vals.is_empty() {
            return Ok(());
        }
        if out.is_null() {
            return Err(Fail::new(KOTERA_E_INVALID_ARG, "几何输出为空但本帧有文本 run"));
        }
        if (out_capacity as usize) < vals.len() {
            return Err(Fail::new(
                KOTERA_E_LIMIT,
                format!("几何缓冲 {out_capacity} 个 float 不足（需 {} 个）", vals.len()),
            ));
        }
        unsafe { std::ptr::copy_nonoverlapping(vals.as_ptr(), out, vals.len()) };
        Ok(())
    });
    match r {
        Ok(()) => KOTERA_OK,
        Err(f) => f.code,
    }
}

/// 后端 / 适配器 / 驱动名（与旧 JNI `adapterSummary` 同义）。无效 host 返回 NULL。
#[no_mangle]
pub unsafe extern "C" fn kotera_host_adapter_summary(host: *const KoteraHost) -> *const c_char {
    let Some(h) = host.as_ref() else {
        return std::ptr::null();
    };
    let r = accomplish(Some(h), "kotera_host_adapter_summary", || {
        let mut inner = h.lock();
        let canvas = inner
            .canvas
            .as_ref()
            .ok_or_else(|| Fail::new(KOTERA_E_INVALID_HANDLE, "画布已销毁"))?;
        let text = canvas.adapter_summary();
        inner.summary = CString::new(text).unwrap_or_default();
        Ok(inner.summary.as_ptr())
    });
    match r {
        Ok(p) => p,
        Err(_) => std::ptr::null(),
    }
}

#[cfg(test)]
mod guard_tests {
    use super::*;

    #[test]
    fn panic_is_mapped_to_e_panic() {
        let r = accomplish(None, "probe", || -> Result<(), Fail> {
            panic!("注入 panic 验证 catch_unwind 闸");
        });
        let f = r.err().expect("panic 必须被捕获成 Err");
        assert_eq!(f.code, KOTERA_E_PANIC);
        assert!(f.msg.starts_with("KOTERA_E_PANIC: panic in probe"), "{}", f.msg);
    }

    #[test]
    fn failure_keeps_code_and_prefixed_message() {
        let f = accomplish(None, "probe", || -> Result<(), Fail> {
            Err(Fail::new(KOTERA_E_DECODE, "坏帧"))
        })
        .err()
        .expect("失败必须是 Err");
        assert_eq!(f.code, KOTERA_E_DECODE);
        assert_eq!(f.msg, "KOTERA_E_DECODE: 坏帧");
    }

    #[test]
    fn success_returns_value_and_no_error() {
        let v = accomplish(None, "probe", || Ok(7u32)).expect("必须成功");
        assert_eq!(v, 7);
    }

    #[test]
    fn abi_version_string_is_2_0() {
        let p = kotera_host_abi_version_string();
        let s = unsafe { std::ffi::CStr::from_ptr(p) };
        assert_eq!(s.to_str().unwrap(), "2.0");
        assert_eq!(kotera_host_abi_version(), 0x0002_0000);
    }
}
