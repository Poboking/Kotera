//! C ABI v2 的规范布局：常量、枚举值与 `repr(C)` 结构体。
//!
//! 唯一权威是 `include/kotera_host.h`（C11）。本文件的每个字节偏移都由头文件的
//! `_Static_assert` 与 `tests/abi_layout.rs` 双向钉住 —— 三处任一漂移都会立刻红。
//!
//! 约定：带 `struct_size` 的结构由调用方填自身 `sizeof`；调用方给的 `struct_size`
//! 小于「已知前缀」时返回 `KOTERA_E_INVALID_ARG`，更大的尾字节忽略。

use std::ffi::c_void;

/// 破坏性变更位（major 不符即拒收）。
pub const KOTERA_HOST_ABI_MAJOR: u32 = 2;
/// 只增不改布局位。
pub const KOTERA_HOST_ABI_MINOR: u32 = 0;
/// `(major << 16) | minor`；`kotera_host_abi_version()` 的返回值。
pub const KOTERA_HOST_ABI_VERSION: u32 = (KOTERA_HOST_ABI_MAJOR << 16) | KOTERA_HOST_ABI_MINOR;
/// 一个 `TEXT` 事件内联的 UTF-8 字节上限（不含 NUL）。
pub const KOTERA_INPUT_TEXT_CAP: usize = 32;

// ---------------------------------------------------------------------------
// 返回码（`int32_t`）
// ---------------------------------------------------------------------------

pub const KOTERA_OK: i32 = 0;
pub const KOTERA_E_INVALID_ARG: i32 = -1;
pub const KOTERA_E_INVALID_HANDLE: i32 = -2;
/// FrameIR / 字体 / 资源带 / KTX2 解码失败。
pub const KOTERA_E_DECODE: i32 = -3;
/// Rust panic 已被 `catch_unwind` 捕获。
pub const KOTERA_E_PANIC: i32 = -4;
/// 该平台/表面不支持（如 Android surface 的 read_pixels）。
pub const KOTERA_E_UNSUPPORTED: i32 = -5;
/// surface 创建或尺寸失败（含读回尺寸与表面不一致）。
pub const KOTERA_E_SURFACE: i32 = -6;
pub const KOTERA_E_BUSY: i32 = -7;
/// 容量/长度上限（如 `text_len > 32`、`text_geometry` 缓冲区不足）。
pub const KOTERA_E_LIMIT: i32 = -8;

// ---------------------------------------------------------------------------
// 表面
// ---------------------------------------------------------------------------

pub const KOTERA_SURFACE_OFFSCREEN: u32 = 0;
pub const KOTERA_SURFACE_WIN32: u32 = 1;
pub const KOTERA_SURFACE_ANDROID_NATIVE_WINDOW: u32 = 2;
/// 预留 iOS。
pub const KOTERA_SURFACE_METAL_LAYER: u32 = 3;
/// 预留鸿蒙。
pub const KOTERA_SURFACE_OHOS_NATIVE_WINDOW: u32 = 4;
pub const KOTERA_SURFACE_X11: u32 = 5;
pub const KOTERA_SURFACE_WAYLAND: u32 = 6;

/// 已知前缀：`struct_size` 小于它即拒收（`scale` 之前的 28 B）。
pub const KOTERA_SURFACE_DESC_PREFIX: usize = 28;

/// 表面描述。`window` / `display` 只在调用方 `struct_size` 覆盖它们时才被读取。
#[repr(C)]
#[derive(Clone, Copy, Debug)]
pub struct KoteraSurfaceDesc {
    /// `sizeof(KoteraSurfaceDesc)`。
    pub struct_size: u32,
    /// `0x00020000`。
    pub abi_version: u32,
    /// [`KOTERA_SURFACE_OFFSCREEN`] 等。
    pub kind: u32,
    pub reserved: u32,
    /// 所有 kind 均须 > 0；窗口档只作初始尺寸。
    pub width_px: u32,
    pub height_px: u32,
    /// dpi/96；未知填 1.0。当前仅诊断，不参与 FrameIR v4 布局。
    pub scale: f32,
    /// WIN32=HWND；ANDROID=ANativeWindow*；METAL_LAYER=CAMetalLayer*；OHOS=OHNativeWindow*。
    pub window: *mut c_void,
    /// WIN32=HINSTANCE；其余平台按需，可 NULL。
    pub display: *mut c_void,
}

impl KoteraSurfaceDesc {
    /// 离屏档描述符（测试与 FIR 离屏渲染对拍用例共用，避免手写偏移）。
    pub fn offscreen(width_px: u32, height_px: u32) -> Self {
        Self {
            struct_size: std::mem::size_of::<Self>() as u32,
            abi_version: KOTERA_HOST_ABI_VERSION,
            kind: KOTERA_SURFACE_OFFSCREEN,
            reserved: 0,
            width_px,
            height_px,
            scale: 1.0,
            window: std::ptr::null_mut(),
            display: std::ptr::null_mut(),
        }
    }
}

// ---------------------------------------------------------------------------
// 输入
// ---------------------------------------------------------------------------

pub const KOTERA_INPUT_POINTER_MOVE: u32 = 0;
pub const KOTERA_INPUT_POINTER_DOWN: u32 = 1;
pub const KOTERA_INPUT_POINTER_UP: u32 = 2;
pub const KOTERA_INPUT_POINTER_CANCEL: u32 = 3;
pub const KOTERA_INPUT_WHEEL: u32 = 4;
pub const KOTERA_INPUT_KEY_DOWN: u32 = 5;
pub const KOTERA_INPUT_KEY_UP: u32 = 6;
/// 字符输入唯一通道（UTF-8）。
pub const KOTERA_INPUT_TEXT: u32 = 7;
pub const KOTERA_INPUT_FOCUS: u32 = 8;
pub const KOTERA_INPUT_BACK: u32 = 9;
/// 合法 `kind` 上界（含）。
pub const KOTERA_INPUT_KIND_MAX: u32 = KOTERA_INPUT_BACK;

/// 已知前缀：`struct_size` 小于它即拒收（`struct_size + kind + x + y` = 16 B）。
pub const KOTERA_INPUT_PREFIX: usize = 16;

/// `KoteraKey`：`KEY_*` 只用于非文本键与快捷键，适配层不得伪造字符键。
pub const KOTERA_KEY_UNKNOWN: u32 = 0;
pub const KOTERA_KEY_BACK: u32 = 1;
pub const KOTERA_KEY_ENTER: u32 = 2;
pub const KOTERA_KEY_ESCAPE: u32 = 3;
pub const KOTERA_KEY_TAB: u32 = 4;
pub const KOTERA_KEY_SPACE: u32 = 5;
pub const KOTERA_KEY_BACKSPACE: u32 = 6;
pub const KOTERA_KEY_DELETE: u32 = 7;
pub const KOTERA_KEY_UP: u32 = 8;
pub const KOTERA_KEY_DOWN: u32 = 9;
pub const KOTERA_KEY_LEFT: u32 = 10;
pub const KOTERA_KEY_RIGHT: u32 = 11;
pub const KOTERA_KEY_HOME: u32 = 12;
pub const KOTERA_KEY_END: u32 = 13;
pub const KOTERA_KEY_PAGE_UP: u32 = 14;
pub const KOTERA_KEY_PAGE_DOWN: u32 = 15;
pub const KOTERA_KEY_INSERT: u32 = 16;
pub const KOTERA_KEY_F1: u32 = 17;

/// 一次输入事件。host 只原样透传给已注册回调，不做命中/坐标语义。
///
/// `buttons`：bit0=左, bit1=右, bit2=中；`modifiers`：bit0=shift, bit1=ctrl, bit2=alt, bit3=meta。
#[repr(C)]
#[derive(Clone, Copy, Debug)]
pub struct KoteraInputEvent {
    /// `sizeof(KoteraInputEvent)`。
    pub struct_size: u32,
    /// [`KOTERA_INPUT_POINTER_DOWN`] 等。
    pub kind: u32,
    /// 画布逻辑坐标（px）；POINTER_* / WHEEL 有效。
    pub x: f32,
    pub y: f32,
    /// WHEEL 滚动量（逻辑像素；正 = 右/下）。
    pub delta_x: f32,
    pub delta_y: f32,
    pub buttons: u32,
    pub modifiers: u32,
    /// `KoteraKey`；KEY_DOWN / KEY_UP / BACK 有效。
    pub keycode: u32,
    /// FOCUS：1 = 获得焦点，0 = 失焦。
    pub focused: u32,
    /// TEXT：`text` 内 UTF-8 字节数（<= 32，不含 NUL）。
    pub text_len: u32,
    /// TEXT：UTF-8，不保证 NUL 结尾。
    pub text: [u8; KOTERA_INPUT_TEXT_CAP],
}

impl Default for KoteraInputEvent {
    fn default() -> Self {
        Self {
            struct_size: std::mem::size_of::<Self>() as u32,
            kind: KOTERA_INPUT_POINTER_MOVE,
            x: 0.0,
            y: 0.0,
            delta_x: 0.0,
            delta_y: 0.0,
            buttons: 0,
            modifiers: 0,
            keycode: KOTERA_KEY_UNKNOWN,
            focused: 0,
            text_len: 0,
            text: [0; KOTERA_INPUT_TEXT_CAP],
        }
    }
}

impl KoteraInputEvent {
    /// 指针按下（桌面壳与测试共用的构造口，等价于 `buttons` 带左键）。
    pub fn pointer_down(x: f32, y: f32, buttons: u32) -> Self {
        Self {
            kind: KOTERA_INPUT_POINTER_DOWN,
            x,
            y,
            buttons,
            ..Self::default()
        }
    }

    /// `TEXT` 事件：UTF-8 超过 32 字节时按 32 字节截断（分片是适配层职责）。
    pub fn text_utf8(s: &str) -> Self {
        let mut ev = Self {
            kind: KOTERA_INPUT_TEXT,
            ..Self::default()
        };
        let bytes = s.as_bytes();
        let n = bytes.len().min(KOTERA_INPUT_TEXT_CAP);
        ev.text[..n].copy_from_slice(&bytes[..n]);
        ev.text_len = n as u32;
        ev
    }
}

/// 输入回调：在 `kotera_host_dispatch_input` 的调用线程同步执行，期间不持宿主内部锁。
///
/// 回调内禁止再调任何 host API 之外的假定顺序；`user` 原样透传。
pub type KoteraInputCallback = unsafe extern "C" fn(user: *mut c_void, ev: *const KoteraInputEvent);

// ---------------------------------------------------------------------------
// 帧读数
// ---------------------------------------------------------------------------

/// 已知前缀：`struct_size + abi_version`（16 B）。
pub const KOTERA_FRAME_STATS_PREFIX: usize = 16;

/// 帧读数里 `missing_texture_ids` 的固定容量（与 `canvas::MISSING_TEXTURE_IDS_CAP` 同值）。
pub const KOTERA_MISSING_TEXTURE_IDS_CAP: usize = 32;

/// 一帧读数。15 项顺序与旧 JNI `lastStats` 的 `long[15]` 完全一致（只追加，不改前缀）。
/// 中部是上传淘汰回执（`missing_texture_count` + 定长 id 表 + `missing_texture_ids_truncated`），
/// 尾部追加文字效果读数，旧调用方按 `struct_size` 前缀读取仍兼容。
#[repr(C)]
#[derive(Clone, Copy, Debug, Default)]
pub struct KoteraFrameStats {
    /// `sizeof(KoteraFrameStats)`。
    pub struct_size: u32,
    /// `0x00020000`。
    pub abi_version: u32,
    pub instances: u64,
    pub draw_calls: u64,
    pub instance_bytes: u64,
    pub cpu_prepare_us: u64,
    pub gpu_frame_us: u64,
    pub glyph_uploads: u64,
    /// `round(atlas_fill * 10000)`。
    pub atlas_fill_bits: u64,
    pub image_bytes: u64,
    pub image_base_bytes: u64,
    pub image_peak_bytes: u64,
    pub image_fallbacks: u64,
    pub fmt_rgba8: u64,
    pub fmt_etc2: u64,
    pub fmt_astc: u64,
    pub fmt_bc7: u64,
    /// 本帧 `ImageStore::touch` 失败的独立纹理个数（`missing_texture_ids` 的有效前缀长度）。
    pub missing_texture_count: u64,
    /// 本帧淘汰回执：按首次出现序、去重的缺纹理 id 表（有效项见 count）。
    pub missing_texture_ids: [u64; KOTERA_MISSING_TEXTURE_IDS_CAP],
    /// 1 = 回执超过容量，编码侧应保守清空全部 sent/gidSent。
    pub missing_texture_ids_truncated: u64,
    /// 本帧带效果字段（描边/发光/投影）的文本 run 数。
    pub effect_runs: u64,
    /// 本帧真实退化的效果次数（半径超限截断、掩码零尺寸、图集耗尽被跳过）。
    pub effect_fallbacks: u64,
}

/// 探针已知前缀：`struct_size + abi_version`（16 B）。
pub const KOTERA_HOST_PROBE_PREFIX: usize = 16;

/// 最近一帧的分段探针（纳秒；`KOTERA_WGPU_PROBE` 未开启时全 0）。
///
/// 前 4 项由 host-ffi 填（跨语言边界 + `canvas.submit` 整体），其余由 canvas 帧内探针填。
#[repr(C)]
#[derive(Clone, Copy, Debug, Default)]
pub struct KoteraHostProbe {
    /// `sizeof(KoteraHostProbe)`。
    pub struct_size: u32,
    /// `0x00020000`。
    pub abi_version: u32,
    /// `Frame::decode` 耗时。
    pub decode_ns: u64,
    /// 取宿主互斥锁耗时。
    pub lock_ns: u64,
    /// `canvas.submit` 整体耗时。
    pub submit_ns: u64,
    /// `kotera_host_submit_frame` 全程（含解码、加锁、提交）。
    pub total_ns: u64,
    /// 上传段（帧首 + 图集/纹理上传 + 预算淘汰）。
    pub upload_ns: u64,
    /// 实例化 + 实例缓冲写入 + 相机。
    pub build_ns: u64,
    /// 目标获取（离屏 / surface acquire / 等比源重建）。
    pub target_ns: u64,
    /// 渲染编码 + `queue.submit`。
    pub render_ns: u64,
    /// `queue.present` 调用本身。
    pub present_ns: u64,
    /// `grab_target` 整体（含读回）。
    pub capture_ns: u64,
    /// 读回：缓冲 + 编码 + submit。
    pub capture_copy_ns: u64,
    /// 读回：map 回调 + `device.poll(Wait)` + recv（等 GPU 画完）。
    pub capture_wait_ns: u64,
    /// 读回：行拷贝 + BGRA→RGBA 归一。
    pub capture_swizzle_ns: u64,
    /// `finish_frame` 的 `device.poll(Wait)`（仅 `submit_and_wait`）。
    pub gpu_wait_ns: u64,
}

#[cfg(test)]
mod layout_tests {
    use super::*;
    use std::mem::{offset_of, size_of};

    #[test]
    fn surface_desc_layout_matches_header() {
        assert_eq!(KOTERA_SURFACE_DESC_PREFIX, 28);
        assert_eq!(size_of::<KoteraSurfaceDesc>(), 48);
        assert_eq!(offset_of!(KoteraSurfaceDesc, struct_size), 0);
        assert_eq!(offset_of!(KoteraSurfaceDesc, abi_version), 4);
        assert_eq!(offset_of!(KoteraSurfaceDesc, kind), 8);
        assert_eq!(offset_of!(KoteraSurfaceDesc, reserved), 12);
        assert_eq!(offset_of!(KoteraSurfaceDesc, width_px), 16);
        assert_eq!(offset_of!(KoteraSurfaceDesc, height_px), 20);
        assert_eq!(offset_of!(KoteraSurfaceDesc, scale), 24);
        assert_eq!(offset_of!(KoteraSurfaceDesc, window), 32);
        assert_eq!(offset_of!(KoteraSurfaceDesc, display), 40);
    }

    #[test]
    fn input_event_layout_matches_header() {
        assert_eq!(KOTERA_INPUT_PREFIX, 16);
        assert_eq!(size_of::<KoteraInputEvent>(), 76);
        assert_eq!(KoteraInputEvent::default().struct_size, 76);
        assert_eq!(offset_of!(KoteraInputEvent, kind), 4);
        assert_eq!(offset_of!(KoteraInputEvent, x), 8);
        assert_eq!(offset_of!(KoteraInputEvent, y), 12);
        assert_eq!(offset_of!(KoteraInputEvent, delta_x), 16);
        assert_eq!(offset_of!(KoteraInputEvent, delta_y), 20);
        assert_eq!(offset_of!(KoteraInputEvent, buttons), 24);
        assert_eq!(offset_of!(KoteraInputEvent, modifiers), 28);
        assert_eq!(offset_of!(KoteraInputEvent, keycode), 32);
        assert_eq!(offset_of!(KoteraInputEvent, focused), 36);
        assert_eq!(offset_of!(KoteraInputEvent, text_len), 40);
        assert_eq!(offset_of!(KoteraInputEvent, text), 44);
    }

    #[test]
    fn frame_stats_layout_matches_header() {
        assert_eq!(size_of::<KoteraFrameStats>(), 416);
        assert_eq!(offset_of!(KoteraFrameStats, abi_version), 4);
        assert_eq!(offset_of!(KoteraFrameStats, instances), 8);
        assert_eq!(offset_of!(KoteraFrameStats, draw_calls), 16);
        assert_eq!(offset_of!(KoteraFrameStats, instance_bytes), 24);
        assert_eq!(offset_of!(KoteraFrameStats, cpu_prepare_us), 32);
        assert_eq!(offset_of!(KoteraFrameStats, gpu_frame_us), 40);
        assert_eq!(offset_of!(KoteraFrameStats, glyph_uploads), 48);
        assert_eq!(offset_of!(KoteraFrameStats, atlas_fill_bits), 56);
        assert_eq!(offset_of!(KoteraFrameStats, image_bytes), 64);
        assert_eq!(offset_of!(KoteraFrameStats, image_base_bytes), 72);
        assert_eq!(offset_of!(KoteraFrameStats, image_peak_bytes), 80);
        assert_eq!(offset_of!(KoteraFrameStats, image_fallbacks), 88);
        assert_eq!(offset_of!(KoteraFrameStats, fmt_rgba8), 96);
        assert_eq!(offset_of!(KoteraFrameStats, fmt_etc2), 104);
        assert_eq!(offset_of!(KoteraFrameStats, fmt_astc), 112);
        assert_eq!(offset_of!(KoteraFrameStats, fmt_bc7), 120);
        assert_eq!(offset_of!(KoteraFrameStats, missing_texture_count), 128);
        assert_eq!(offset_of!(KoteraFrameStats, missing_texture_ids), 136);
        assert_eq!(offset_of!(KoteraFrameStats, missing_texture_ids_truncated), 392);
        assert_eq!(offset_of!(KoteraFrameStats, effect_runs), 400);
        assert_eq!(offset_of!(KoteraFrameStats, effect_fallbacks), 408);
    }

    #[test]
    fn abi_version_is_v2_0() {
        assert_eq!(KOTERA_HOST_ABI_MAJOR, 2);
        assert_eq!(KOTERA_HOST_ABI_MINOR, 0);
        assert_eq!(KOTERA_HOST_ABI_VERSION, 0x0002_0000);
        assert_eq!(KOTERA_HOST_ABI_VERSION >> 16, KOTERA_HOST_ABI_MAJOR);
    }
    #[test]
    fn probe_layout_matches_header() {
        assert_eq!(KOTERA_HOST_PROBE_PREFIX, 16);
        assert_eq!(size_of::<KoteraHostProbe>(), 120);
        assert_eq!(offset_of!(KoteraHostProbe, struct_size), 0);
        assert_eq!(offset_of!(KoteraHostProbe, abi_version), 4);
        assert_eq!(offset_of!(KoteraHostProbe, decode_ns), 8);
        assert_eq!(offset_of!(KoteraHostProbe, lock_ns), 16);
        assert_eq!(offset_of!(KoteraHostProbe, submit_ns), 24);
        assert_eq!(offset_of!(KoteraHostProbe, total_ns), 32);
        assert_eq!(offset_of!(KoteraHostProbe, upload_ns), 40);
        assert_eq!(offset_of!(KoteraHostProbe, build_ns), 48);
        assert_eq!(offset_of!(KoteraHostProbe, target_ns), 56);
        assert_eq!(offset_of!(KoteraHostProbe, render_ns), 64);
        assert_eq!(offset_of!(KoteraHostProbe, present_ns), 72);
        assert_eq!(offset_of!(KoteraHostProbe, capture_ns), 80);
        assert_eq!(offset_of!(KoteraHostProbe, capture_copy_ns), 88);
        assert_eq!(offset_of!(KoteraHostProbe, capture_wait_ns), 96);
        assert_eq!(offset_of!(KoteraHostProbe, capture_swizzle_ns), 104);
        assert_eq!(offset_of!(KoteraHostProbe, gpu_wait_ns), 112);
    }
}
