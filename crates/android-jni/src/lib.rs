//! kotera wgpu 的 Android 出口（cdylib，产物 `libkotera_wgpu.so`）。
//!
//! # 边界
//!
//! W2 降薄后本 crate **不再持有渲染语义**：`Canvas`、FrameIR 解码、资源带、统计、选档全在
//! `host-ffi`（宿主 C ABI v2，见 `crates/host-ffi/include/kotera_host.h`）。这里只剩两件事：
//!
//! 1. **调用约定换算**：`android.view.Surface` → `ANativeWindow*`、JNI 字符串/字节数组/float
//!    数组的解码与回传、host 返回码按 Kotlin 面旧码回投；
//! 2. **所有权交接**：`create` 成功把窗口引用交给 host，失败自己 `release` 并留文案。
//!
//! 全部 JNI 解码（`CString` / `JByteArray` / `JFloatArray`）都在拿 host 之前完成：host 内部
//! 有互斥量，本层不持任何锁去等 JNI（反过来正是旧的耦合来源）。
//!
//! # ABI
//!
//! 唯一真源是 Kotlin 侧 `com.kotera.port.render.wgpu.WgpuNative`（`render-wgpu` 模块）。
//! 符号名按 JNI 约定逐字符对应，改一侧必须同时改另一侧：
//!
//! | Kotlin | 返回语义 |
//! |---|---|
//! | `create(surface, w, h): Long` | `0` = 失败（读 `lastError(0)`），否则不透明句柄 |
//! | `destroy(handle)` | `handle == 0` 是 no-op；同一非零句柄重复调用 = 双重释放（UB） |
//! | `registerFont(handle, family, ttf): Int` | `font_id >= 0`，`-1` 失败，`-2` 句柄无效 |
//! | `submitFrame(handle, frameIr): Int` | `0` 成功，`-1` FrameIR 解码失败，`-2` 句柄无效 |
//! | `readPixels(handle): ByteArray` | RGBA8 行主序；Android surface 档恒返回空（host 报不支持） |
//! | `resize(handle, w, h)` | 幂等 |
//! | `setPost(handle, fx): Int` | 后处理 7 float；`0` 成功，`-1` 参数被拒，`-2` 句柄无效 |
//! | `uploadAssets(handle, bundle): IntArray` | 恒 3 项 `[uploaded, skipped, rejected]`，失败全 `-1` |
//! | `setTexturePolicy(handle, format): Int` | `0` 成功，`-1` 档位非法，`-2` 句柄无效 |
//! | `uploadKtx2(handle, id, gen, ktx2): Int` | 带外 KTX2 贴图；`0` 成功，`-1` 字节/参数错，`-2` 句柄无效 |
//! | `lastStats(handle): LongArray` | 旧 15 项前缀（[`STATS_LEN`]）+ 2 项淘汰回执头 + 32 项缺纹理 id + 2 项文字效果尾（[`STATS_WIRE_LEN`]） |
//! | `lastTextGeometry(handle): FloatArray` | 每条文本 run 5 项 `runIndex,x0,y0,x1,y1`；无帧 = 空 |
//! | `lastError(handle): String` | 句柄无效时回落到「最近一次 create 失败原因」 |
//! | `adapterSummary(handle): String` | 后端 / 适配器 / 驱动 |
//!
//! 返回码是 Kotlin 面 ABI：host 的 `KOTERA_E_*` 语义更细（`-3` 解码 / `-5` 不支持 / …），
//! 进 `kotlin_code` 后压回旧的 `0 / -1 / -2` 三档，不许在 Kotlin 侧看到新码。
//!
//! # 线程
//!
//! 十四个方法都是 **static native**（`WgpuNative` 逐帧 11 个 + `WgpuNativeAssets` 资产 3 个；
//! Rust 第二参是 `JClass`，Kotlin 侧必须 `@JvmStatic`），因此可以从任意线程进入。同一句柄的
//! 并发访问由 host 内部的互斥量串行化 + 本层 [`Session::last_error`] 自己的小锁；本层**不**再
//! 套一层渲染态互斥（那是 host 的责任）。

use std::ffi::{c_char, c_void, CStr};
use std::mem::size_of;
use std::sync::{Mutex, MutexGuard};

// 依赖包名 `host-ffi`，但 crate 标识来自 `[lib] name = "kotera_host_ffi"`（与 C 库名同源）。
use kotera_host_ffi::{
    kotera_host_adapter_summary, kotera_host_create, kotera_host_destroy, kotera_host_last_error,
    kotera_host_last_stats, kotera_host_presented_source_size, kotera_host_read_pixels,
    kotera_host_read_presented_source_rgba, kotera_host_register_font,
    kotera_host_resize_surface, kotera_host_set_post_fx, kotera_host_set_texture_policy,
    kotera_host_submit_frame, kotera_host_text_geometry, kotera_host_upload_assets,
    kotera_host_upload_ktx2, KoteraFrameStats, KoteraHost, KoteraSurfaceDesc, KOTERA_E_INVALID_HANDLE,
    KOTERA_E_LIMIT, KOTERA_E_UNSUPPORTED, KOTERA_HOST_ABI_VERSION, KOTERA_MISSING_TEXTURE_IDS_CAP,
    KOTERA_OK, KOTERA_SURFACE_ANDROID_NATIVE_WINDOW,
};
use jni::errors::{Result as JniResult, ThrowRuntimeExAndDefault};
use jni::objects::{JByteArray, JClass, JFloatArray, JObject, JString};
use jni::sys::{jbyteArray, jfloatArray, jint, jintArray, jlong, jlongArray, jstring};
use jni::{Env, EnvUnowned};

/// `lastStats` 的固定长度：`[instances, draw_calls, instance_bytes, cpu_prepare_us,
/// gpu_frame_us, glyph_uploads, atlas_fill_bits, image_bytes, image_base_bytes,
/// image_peak_bytes, image_fallbacks, fmt_rgba8, fmt_etc2, fmt_astc, fmt_bc7]`。
///
/// 顺序必须与 `KoteraFrameStats` 的 15 个 u64 字段逐位对应（ABI 合同 §1.2）：前七项与旧版
/// 逐位相同（老调用方按前缀读仍然正确），新增项只追加。
const STATS_LEN: usize = 15;

/// 淘汰回执尾：[missing_texture_count, missing_texture_ids_truncated]。
const STATS_TAIL_COUNT: usize = 2;

/// 文字效果尾：[effect_runs, effect_fallbacks]。
const STATS_EFFECT_TAIL_COUNT: usize = 2;

/// `lastStats` 的完整线长：旧 15 项 + 回执头 2 项 + 32 项 id + 文字效果尾 2 项（总 51）。
/// 前缀 15 项与旧版逐位相同，只追加；老 Kotlin 读前缀、新 Kotlin 读全量都兼容。
const STATS_WIRE_LEN: usize =
    STATS_LEN + STATS_TAIL_COUNT + KOTERA_MISSING_TEXTURE_IDS_CAP + STATS_EFFECT_TAIL_COUNT;

/// `uploadAssets` 的返回三元组：`[uploaded, skipped, rejected]`；失败时三项全 `-1`。
const ASSET_UPLOAD_LEN: usize = 3;

/// `setPost` 的参数个数（= `canvas::post::PostFx::SLICE_LEN`，host 侧仍做长度与 NaN 校验）。
const POST_FX_LEN: usize = 7;

/// `setTexturePolicy` 的「自动选档」哨兵值（旧 JNI 面，与 host 的 `0` 对应）。
const TEXTURE_POLICY_AUTO: jint = -1;

/// `setTexturePolicy` 的最高强制档（旧 JNI 面 `0..=3` → host `1..=4`）。
const TEXTURE_POLICY_MAX: jint = 3;

/// 文本几何「先问长度、再取内容」的最大重试次数（帧在两次调用间变化时重来）。
const GEOMETRY_ATTEMPTS: usize = 3;

/// `ANativeWindow_fromSurface` 返回空时的文案（旧行为逐字保留）。
const CREATE_WINDOW_ERROR: &str =
    "ANativeWindow_fromSurface 返回空：Surface 已失效或不是 SurfaceView 的 surface";

/// Android surface 档 `readPixels` 的文案（旧行为逐字保留；host 侧文案不同，由本层覆盖）。
const READ_PIXELS_SURFACE_ERROR: &str =
    "readPixels 仅离屏画布可用：surface 档没有 CPU 可读目标（S2 走 GPU readback）";

/// 最近一次 `create` 失败的原因。`create` 失败时没有句柄可用，只能挂在这里让
/// `lastError(0)` 取到 —— 否则 Kotlin 侧只看到一个 0，无从判断是 Surface 失效还是适配器缺失。
static LAST_CREATE_ERROR: Mutex<String> = Mutex::new(String::new());

// ---------------------------------------------------------------------------
// ANativeWindow（libandroid.so，仅 android target）
// ---------------------------------------------------------------------------

// JNI 侧只需要「从 Surface 取窗口」与「失败时还引用」两项：窗口建画布的活归 host-ffi，
// 它自己按 cfg(target_os = "android") 链 libandroid。声明成 *mut c_void 以免绑定
// ndk-sys 版本细节：参数按值传指针，类型名不影响调用约定。
#[cfg(target_os = "android")]
#[link(name = "android")]
extern "C" {
    // 返回**已 +1 引用计数**的窗口指针，调用方负责 `ANativeWindow_release`。
    fn ANativeWindow_fromSurface(env: *mut c_void, surface: *mut c_void) -> *mut c_void;
    fn ANativeWindow_release(window: *mut c_void);
}

/// 非 android target 只为了让 `cargo check` / `cargo test` 能在桌面上跑通，永远返回空。
#[cfg(not(target_os = "android"))]
#[allow(non_snake_case)]
unsafe fn ANativeWindow_fromSurface(_env: *mut c_void, _surface: *mut c_void) -> *mut c_void {
    std::ptr::null_mut()
}

#[cfg(not(target_os = "android"))]
#[allow(non_snake_case)]
unsafe fn ANativeWindow_release(_window: *mut c_void) {}

// ---------------------------------------------------------------------------
// 句柄
// ---------------------------------------------------------------------------

/// 一个 Surface 的生命周期。`jlong` 句柄 = `Box::into_raw` 出的指针。
///
/// 只存两样东西：host 句柄（渲染态全在它里面）与本层自己的错误串。错误串是必需的：
/// host 的实例错误会被下一次成功调用清空，而 `lastError` 在 Kotlin 侧是**错误通道**
/// （不是日志），读别的读数不该把它擦掉，所以进 Session 一份。
struct Session {
    host: *mut KoteraHost,
    last_error: Mutex<String>,
}

impl Session {
    fn new(host: *mut KoteraHost) -> Self {
        Self {
            host,
            last_error: Mutex::new(String::new()),
        }
    }

    fn lock(&self) -> MutexGuard<'_, String> {
        // 中毒继续用：持锁期间的 panic 已由 guard_jni / host accomplish 截住。
        self.last_error.lock().unwrap_or_else(|e| e.into_inner())
    }

    fn set_error(&self, msg: impl Into<String>) {
        *self.lock() = msg.into();
    }

    fn clear_error(&self) {
        let mut slot = self.lock();
        if !slot.is_empty() {
            slot.clear();
        }
    }

    fn error(&self) -> String {
        self.lock().clone()
    }
}

impl Drop for Session {
    fn drop(&mut self) {
        // 窗口引用已随 create 成功移交 host：host 在 Canvas drop 之后才 release ANativeWindow
        // （顺序由 host 保证）。本层**不许**再 release 一次，否则是重复减引用。
        unsafe { kotera_host_destroy(self.host) };
    }
}

/// # Safety
/// `handle` 必须是本模块 `create` 返回、且尚未 `destroy` 的指针。
unsafe fn session<'a>(handle: jlong) -> Option<&'a Session> {
    if handle == 0 {
        return None;
    }
    unsafe { (handle as *const Session).as_ref() }
}

fn set_create_error(msg: impl Into<String>) {
    *LAST_CREATE_ERROR.lock().unwrap_or_else(|e| e.into_inner()) = msg.into();
}

fn create_error() -> String {
    LAST_CREATE_ERROR
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .clone()
}

fn panic_detail(payload: &(dyn std::any::Any + Send)) -> String {
    if let Some(s) = payload.downcast_ref::<&str>() {
        (*s).to_owned()
    } else if let Some(s) = payload.downcast_ref::<String>() {
        s.clone()
    } else {
        "（非字符串 panic 负载）".to_owned()
    }
}

/// JNI `extern "system"` 边界的 panic 闸。
///
/// 上层 `host-ffi` 的 C ABI 内部虽有 `catch_unwind`，但本层在调用 host **前后**做的 JNI 解码、
/// `Vec`/`Box` 分配与句柄转换不在 host 闸内；本层 panic 一旦逃出 `extern "system"` 就会直接
/// abort 进程。这里统一截住并映射回 Kotlin 面既有失败哨兵（不改 `0/-1/-2` 返回码契约）。
fn guard_jni<T>(body: impl FnOnce() -> T, on_panic: impl FnOnce(String) -> T) -> T {
    match std::panic::catch_unwind(std::panic::AssertUnwindSafe(body)) {
        Ok(v) => v,
        Err(payload) => on_panic(panic_detail(payload.as_ref())),
    }
}

/// 需要在 panic 兜底分支重新借用 `&mut Env` 写非空返回值（如非空 `jstring`、
/// `[-1,-1,-1]` 数组）的 JNI 导出版本。
///
/// 内层 `catch_unwind` 按值消耗闭包并在 `let` 语句结束时 drop，主体闭包对 `env` 的可变
/// 借用随之释放，`on_panic` 可安全重借；兜底分支自身若再 panic 也由第二层闸截住回 `T::default()`。
fn guard_jni_env<'local, T>(
    mut env: EnvUnowned<'local>,
    body: impl FnOnce(&mut Env<'_>) -> T,
    on_panic: impl FnOnce(&mut Env<'_>, String) -> T,
) -> T
where
    T: Default,
{
    let first = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        env.with_env(|e| -> JniResult<T> { Ok(body(e)) })
            .resolve::<ThrowRuntimeExAndDefault>()
    }));
    match first {
        Ok(v) => v,
        Err(payload) => {
            let detail = panic_detail(payload.as_ref());
            let second = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                env.with_env(|e| -> JniResult<T> { Ok(on_panic(e, detail)) })
                    .resolve::<ThrowRuntimeExAndDefault>()
            }));
            second.unwrap_or_default()
        }
    }
}

fn set_session_panic_error(handle: jlong, msg: String) {
    if let Some(s) = unsafe { session(handle) } {
        s.set_error(msg);
    }
}

// ---------------------------------------------------------------------------
// 纯映射（可脱离 Android 单测）
// ---------------------------------------------------------------------------

/// JNI 的 `-1..=3` → host 的 `0..=4`（+1：`-1`=AUTO, `0`=RGBA8, `1`=BC7, `2`=ETC2, `3`=ASTC）。
///
/// 越界返回 `None`（旧 JNI 的 `-1` 档位非法），**不**把非法值甩给 host —— 旧面文案与码都在
/// 这一层定死，host 的 `0..=4` 是更窄的类型化面。
fn texture_policy(format: jint) -> Option<u32> {
    if (TEXTURE_POLICY_AUTO..=TEXTURE_POLICY_MAX).contains(&format) {
        Some((format - TEXTURE_POLICY_AUTO) as u32)
    } else {
        None
    }
}

/// host 返回码 → Kotlin 面旧码：成功 `0`，句柄无效 `-2`，其余（解码 `-3` / panic `-4` /
/// 不支持 `-5` / 表面 `-6` / 参数 `-1` / 上限 `-8`）统一压回 `-1`。
fn kotlin_code(code: i32) -> jint {
    if code == KOTERA_OK {
        0
    } else if code == KOTERA_E_INVALID_HANDLE {
        -2
    } else {
        -1
    }
}

/// `KoteraFrameStats` 按旧 `lastStats` 的顺序铺成 `long[51]`：前 15 项是旧前缀（饱和点与旧实现
/// 一致：直接 `as i64`，不做 clamp —— 旧实现也是 `st.instance_bytes as i64`），后接回执头、
/// id 表与文字效果尾（`effect_runs`, `effect_fallbacks`）。
fn stats_longs(st: &KoteraFrameStats) -> [i64; STATS_WIRE_LEN] {
    let mut out = [0i64; STATS_WIRE_LEN];
    out[..STATS_LEN].copy_from_slice(&[
        st.instances as i64,
        st.draw_calls as i64,
        st.instance_bytes as i64,
        st.cpu_prepare_us as i64,
        st.gpu_frame_us as i64,
        st.glyph_uploads as i64,
        st.atlas_fill_bits as i64,
        st.image_bytes as i64,
        st.image_base_bytes as i64,
        st.image_peak_bytes as i64,
        st.image_fallbacks as i64,
        st.fmt_rgba8 as i64,
        st.fmt_etc2 as i64,
        st.fmt_astc as i64,
        st.fmt_bc7 as i64,
    ]);
    let n = (st.missing_texture_count as usize).min(KOTERA_MISSING_TEXTURE_IDS_CAP);
    out[STATS_LEN] = st.missing_texture_count as i64;
    out[STATS_LEN + 1] = st.missing_texture_ids_truncated as i64;
    for (i, id) in st.missing_texture_ids[..n].iter().enumerate() {
        out[STATS_LEN + STATS_TAIL_COUNT + i] = *id as i64;
    }
    let effect_tail = STATS_LEN + STATS_TAIL_COUNT + KOTERA_MISSING_TEXTURE_IDS_CAP;
    out[effect_tail] = st.effect_runs as i64;
    out[effect_tail + 1] = st.effect_fallbacks as i64;
    out
}

/// `create` 往 host 递的表面描述符：`ANDROID_NATIVE_WINDOW` + 窗口指针，`display` 恒空。
///
/// 宽高在 JNI 侧 `max(1)`（保持 S3 现行为，ABI 合同 §1）：Kotlin 侧可能在 surface 还没量出
/// 尺寸时传 0，而 host 对 0 是 `KOTERA_E_INVALID_ARG`。
fn surface_desc(width_px: jint, height_px: jint, window: *mut c_void) -> KoteraSurfaceDesc {
    KoteraSurfaceDesc {
        struct_size: size_of::<KoteraSurfaceDesc>() as u32,
        abi_version: KOTERA_HOST_ABI_VERSION,
        kind: KOTERA_SURFACE_ANDROID_NATIVE_WINDOW,
        reserved: 0,
        width_px: width_px.max(1) as u32,
        height_px: height_px.max(1) as u32,
        scale: 1.0,
        window,
        display: std::ptr::null_mut(),
    }
}

/// host 实例错误的即时拷贝：`kotera_host_last_error` 的指针只到下一次同 host 调用有效，
/// 所以每次失败后立刻搬进 [`Session`]。
///
/// # Safety
/// `host` 必须是活的 host 或 NULL（NULL 读线程局部创建错误）。
unsafe fn host_error_text(host: *const KoteraHost) -> String {
    unsafe { cstr(kotera_host_last_error(host)) }
}

/// # Safety
/// `p` 必须是 NUL 结尾的可读字符串或 NULL。
unsafe fn cstr(p: *const c_char) -> String {
    if p.is_null() {
        String::new()
    } else {
        unsafe { CStr::from_ptr(p) }.to_string_lossy().into_owned()
    }
}

/// 把一次 host 调用的结果落到错误通道：成功清空，失败抄回 host 文案（空则给码本身）。
fn record(s: &Session, code: i32) {
    if code == KOTERA_OK {
        s.clear_error();
        return;
    }
    let text = unsafe { host_error_text(s.host) };
    s.set_error(if text.is_empty() {
        format!("host 返回码 {code}（无错误文本）")
    } else {
        text
    });
}

/// [`record`] 之后再按 Kotlin 旧码回投。
fn settle(s: &Session, code: i32) -> jint {
    record(s, code);
    kotlin_code(code)
}

// ---------------------------------------------------------------------------
// 内部实现（返回码在这里成形，闭包里永远 `Ok`，异常策略因此永不触发）
// ---------------------------------------------------------------------------

fn do_create(env: &mut Env<'_>, surface: JObject<'_>, w: jint, h: jint) -> jlong {
    // ANativeWindow_fromSurface 要的是 C 侧 `JNIEnv*`；`Env::get_raw` 给的正是它。
    let anw = unsafe {
        ANativeWindow_fromSurface(
            env.get_raw() as *mut c_void,
            surface.as_raw() as *mut c_void,
        )
    };
    if anw.is_null() {
        set_create_error(CREATE_WINDOW_ERROR);
        return 0;
    }
    let desc = surface_desc(w, h, anw);
    let host = unsafe { kotera_host_create(&desc) };
    if host.is_null() {
        // host 在 create 失败路径**绝不** release 窗口（ABI 合同 §0 第 23 行 / §7 裁决 1）：
        // fromSurface 那一份引用仍归本 adapter，这里自己还掉，否则每次 attach 失败都漏一个。
        unsafe { ANativeWindow_release(anw) };
        let host_error = unsafe { host_error_text(std::ptr::null()) };
        set_create_error(if host_error.is_empty() {
            "host 创建失败：kotera_host_last_error(NULL) 为空".to_owned()
        } else {
            host_error
        });
        return 0;
    }
    Box::into_raw(Box::new(Session::new(host))) as jlong
}

fn do_destroy(handle: jlong) {
    if handle != 0 {
        unsafe { drop(Box::from_raw(handle as *mut Session)) };
    }
}

fn do_register_font(
    env: &mut Env<'_>,
    handle: jlong,
    family: JString<'_>,
    ttf: JByteArray<'_>,
) -> jint {
    let Some(s) = (unsafe { session(handle) }) else {
        return -2;
    };
    // 先在 host 之外做完 JNI 解码（会分配、可能阻塞），host 的锁只包住真正的注册。
    #[allow(deprecated)] // 0.22 想把 get_string 换成 JString::to_string，后者在 0.22.4 还没铺满
    let family = match env.get_string(&family) {
        Ok(v) => v.to_string(),
        Err(e) => {
            s.set_error(format!("字体 family 解码失败: {e}"));
            return -1;
        }
    };
    let bytes = match env.convert_byte_array(&ttf) {
        Ok(v) => v,
        Err(e) => {
            s.set_error(format!("字体字节解码失败: {e}"));
            return -1;
        }
    };
    if bytes.is_empty() {
        s.set_error(format!("字体 `{family}` 的字节为空"));
        return -1;
    }
    let id = unsafe {
        kotera_host_register_font(
            s.host,
            family.as_ptr(),
            family.len(),
            bytes.as_ptr(),
            bytes.len(),
        )
    };
    // host 侧 id 已抹掉最高位（ABI 合同 §7 裁决 3），所以 `>= 0` 就是成功判据。
    if id >= 0 {
        s.clear_error();
        id
    } else {
        settle(s, id)
    }
}

fn do_submit(env: &mut Env<'_>, handle: jlong, frame: JByteArray<'_>) -> jint {
    let Some(s) = (unsafe { session(handle) }) else {
        return -2;
    };
    // 字节拷贝在 host 之外：FrameIR 是几十 KB 级载荷，不能让 JNI 解码压着渲染线程。
    let bytes = match env.convert_byte_array(&frame) {
        Ok(v) => v,
        Err(e) => {
            s.set_error(format!("FrameIR 字节解码失败: {e}"));
            return -1;
        }
    };
    let rc = unsafe { kotera_host_submit_frame(s.host, bytes.as_ptr(), bytes.len()) };
    settle(s, rc)
}

fn do_read_pixels(handle: jlong) -> jbyteArray {
    let Some(s) = (unsafe { session(handle) }) else {
        return std::ptr::null_mut();
    };
    // Android surface 档没有 CPU 可读目标：host 在「缓冲长度校验」**之前**按 kind 返回
    // KOTERA_E_UNSUPPORTED，因此本层不必知道表面尺寸就能问出结论（传 NULL/0 安全）。
    let rc = unsafe { kotera_host_read_pixels(s.host, std::ptr::null_mut(), 0) };
    if rc == KOTERA_E_UNSUPPORTED {
        // 文案沿用旧 JNI 面：Kotlin 侧与诊断报告按这句原文取证。
        s.set_error(READ_PIXELS_SURFACE_ERROR);
    } else {
        record(s, rc);
    }
    // 旧语义：本档恒无像素可回 → null（Kotlin 再 `takeIf { it.isNotEmpty() }`）。
    std::ptr::null_mut()
}

fn do_last_stats(env: &mut Env<'_>, handle: jlong) -> jlongArray {
    let Some(s) = (unsafe { session(handle) }) else {
        return std::ptr::null_mut();
    };
    let mut st = KoteraFrameStats {
        struct_size: size_of::<KoteraFrameStats>() as u32,
        ..KoteraFrameStats::default()
    };
    let rc = unsafe { kotera_host_last_stats(s.host, &mut st) };
    if rc != KOTERA_OK {
        record(s, rc);
        return std::ptr::null_mut();
    }
    s.clear_error();
    match write_longs(env, &stats_longs(&st)) {
        Ok(a) => a,
        Err(e) => {
            s.set_error(format!("lastStats 回传失败: {e}"));
            std::ptr::null_mut()
        }
    }
}

fn do_last_text_geometry(env: &mut Env<'_>, handle: jlong) -> jfloatArray {
    let Some(s) = (unsafe { session(handle) }) else {
        return std::ptr::null_mut();
    };
    let Some(vals) = fetch_geometry(s) else {
        return std::ptr::null_mut();
    };
    match env.new_float_array(vals.len()) {
        Ok(arr) => {
            #[allow(deprecated)]
            if env.set_float_array_region(&arr, 0, &vals).is_err() {
                return std::ptr::null_mut();
            }
            arr.into_raw()
        }
        Err(_) => std::ptr::null_mut(),
    }
}

/// 两级取几何：先用 1 个 float 的探针问「需要多少 float」（host 容量不足时把所需数写进
/// `out_floats_written` 并返回 `KOTERA_E_LIMIT`；恰好 1 个 float 的帧这一步就直接成功），
/// 再按该容量取内容。帧在两次调用之间变了（run 变多）就按新长度重来，最多
/// [`GEOMETRY_ATTEMPTS`] 轮；仍不足则按 host 的最后一次错误走失败路径。
fn fetch_geometry(s: &Session) -> Option<Vec<f32>> {
    let mut probe = [0f32; 1];
    let mut written: u32 = 0;
    let rc = unsafe { kotera_host_text_geometry(s.host, probe.as_mut_ptr(), 1, &mut written) };
    if rc == KOTERA_OK {
        // 无文本 run 时 written = 0（旧语义是空数组，不是 null）。
        s.clear_error();
        let n = (written as usize).min(probe.len());
        return Some(probe[..n].to_vec());
    }
    if rc != KOTERA_E_LIMIT {
        record(s, rc);
        return None;
    }
    let mut need = written as usize;
    for _ in 0..GEOMETRY_ATTEMPTS {
        if need == 0 {
            break;
        }
        let mut buf = vec![0f32; need];
        let mut got: u32 = 0;
        let rc =
            unsafe { kotera_host_text_geometry(s.host, buf.as_mut_ptr(), need as u32, &mut got) };
        if rc == KOTERA_OK {
            s.clear_error();
            buf.truncate(got as usize);
            return Some(buf);
        }
        if rc != KOTERA_E_LIMIT || (got as usize) <= need {
            record(s, rc);
            return None;
        }
        need = got as usize;
    }
    record(s, KOTERA_E_LIMIT);
    None
}

fn write_longs(env: &mut Env<'_>, vals: &[i64]) -> jni::errors::Result<jlongArray> {
    let arr = env.new_long_array(vals.len())?;
    #[allow(deprecated)] // 0.22 迁往 JLongArray::set_region，本版仍可直接用 env 版
    env.set_long_array_region(&arr, 0, vals)?;
    Ok(arr.into_raw())
}

fn do_last_error(env: &mut Env<'_>, handle: jlong) -> jstring {
    let msg = match unsafe { session(handle) } {
        Some(s) => s.error(),
        // 句柄无效（含 create 失败后的 0）：本层记的创建期文案优先（含 Surface 失效这种
        // host 看不到的路径），其次回落到 host 的线程局部创建错误。
        None => {
            let local = create_error();
            if local.is_empty() {
                unsafe { host_error_text(std::ptr::null()) }
            } else {
                local
            }
        }
    };
    match env.new_string(msg) {
        Ok(s) => s.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

fn do_adapter_summary(env: &mut Env<'_>, handle: jlong) -> jstring {
    let msg = match unsafe { session(handle) } {
        Some(s) => {
            // host 的指针在下次同 host 调用前有效，所以立刻拷成 String。
            let p = unsafe { kotera_host_adapter_summary(s.host) };
            if p.is_null() {
                "（无画布）".to_owned()
            } else {
                unsafe { cstr(p) }
            }
        }
        None => "（句柄无效）".to_owned(),
    };
    match env.new_string(msg) {
        Ok(s) => s.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

/// 后处理参数下发（会话级，不是逐帧）：长度必须正好 [`POST_FX_LEN`]。
///
/// 返回 0 成功；-1 参数被拒（长度/NaN/负强度，原因进 lastError）；-2 句柄无效。
/// 读 `setPost` 的 7 个 float：长度不符或读数组失败都算「参数被拒」（旧面 `-1`，不写 lastError）。
#[allow(deprecated)] // 0.22 的 get_array_length / get_float_array_region 仍是本文件既有用法
fn read_post_fx(env: &mut Env<'_>, fx: &JFloatArray<'_>, buf: &mut [f32; POST_FX_LEN]) -> bool {
    let len = env.get_array_length(fx).unwrap_or(0);
    len as usize == buf.len() && env.get_float_array_region(fx, 0, buf).is_ok()
}

fn do_set_post(env: &mut Env<'_>, handle: jlong, fx: &JFloatArray<'_>) -> jint {
    let Some(s) = (unsafe { session(handle) }) else {
        return -2;
    };
    let mut buf = [0f32; POST_FX_LEN];
    if !read_post_fx(env, fx, &mut buf) {
        return -1;
    }
    let rc = unsafe { kotera_host_set_post_fx(s.host, buf.as_ptr(), buf.len()) };
    settle(s, rc)
}

fn do_resize(handle: jlong, w: jint, h: jint) {
    let Some(s) = (unsafe { session(handle) }) else {
        return;
    };
    // 只改表面尺寸：画布逻辑尺寸的唯一来源是帧头（host 内部按 kind 分流），
    // 两者不等时渲染核心自己做等比映射（R7），这里不许把画布尺寸也一起改掉。
    let rc = unsafe { kotera_host_resize_surface(s.host, w.max(1) as u32, h.max(1) as u32) };
    // 旧面 resize 是永不报错的 void：成功**不**清错误串（不占错误通道），失败才留痕。
    if rc != KOTERA_OK {
        record(s, rc);
    }
}

/// 加载期一次性投递资源带（`frame_ir::AssetBundle` 字节）。
///
/// 资源是**带外载荷**：一局只投一次，逐帧 `submitFrame` 只带句柄（quad 实例里的 `id`），
/// 不再每帧驮字节。同句柄同 `generation` 是幂等的 —— 重复投同一份 bundle 不会重复占显存，
/// 只会进 `skipped` 计数。
///
/// 返回恒 3 项 `[uploaded, skipped, rejected]`；解码失败 / 句柄无效时三项全 `-1`，
/// 原因进 `lastError`。`rejected` 非 0 表示该 bundle 有变体与本端能力不符（上层应换档重编）。
fn do_upload_assets(env: &mut Env<'_>, handle: jlong, bytes: JByteArray<'_>) -> jintArray {
    let Some(s) = (unsafe { session(handle) }) else {
        // 句柄无效时错误无处可挂，只能靠返回码本身表达（旧行为）。
        return write_failed_assets(env);
    };
    // 字节拷贝在 host 之外：bundle 是大块载荷（几十 MB 级），不该压着渲染线程。
    let raw = match env.convert_byte_array(&bytes) {
        Ok(v) => v,
        Err(e) => {
            s.set_error(format!("资源带字节解码失败: {e}"));
            return write_failed_assets(env);
        }
    };
    if raw.is_empty() {
        s.set_error("uploadAssets: 资源带字节为空");
        return write_failed_assets(env);
    }
    let mut counts = [0u32; ASSET_UPLOAD_LEN];
    let rc =
        unsafe { kotera_host_upload_assets(s.host, raw.as_ptr(), raw.len(), counts.as_mut_ptr()) };
    if rc != KOTERA_OK {
        record(s, rc);
        return write_failed_assets(env);
    }
    s.clear_error();
    let vals: [jint; ASSET_UPLOAD_LEN] = [counts[0] as jint, counts[1] as jint, counts[2] as jint];
    match write_ints(env, &vals) {
        Ok(a) => a,
        Err(_) => std::ptr::null_mut(),
    }
}

/// 上传一张 KTX2 贴图（Basis UASTC 4×4 → 本端原生格式）：带外纹理载荷，同 `texture_id` 幂等。
///
/// `texture_id` 是 Kotlin 编码器算出的纹理代换号（`FrameIrIds.textureId`），帧里 quad 的 `id`
/// 与之一致；上传成功后该 id 的图片 quad 可只带 `tex`（像素为 `None`，Rust 侧按 id 查已传纹理）。
/// 返回 `0` 成功；`-1` 字节/参数错；`-2` 句柄无效（失败原因进 `lastError`）。
fn do_upload_ktx2(
    env: &mut Env<'_>,
    handle: jlong,
    texture_id: jlong,
    generation: jint,
    ktx2: &JByteArray<'_>,
) -> jint {
    let Some(s) = (unsafe { session(handle) }) else {
        return -2;
    };
    let raw = match env.convert_byte_array(ktx2) {
        Ok(v) => v,
        Err(e) => {
            s.set_error(format!("KTX2 字节解码失败: {e}"));
            return -1;
        }
    };
    if raw.is_empty() {
        s.set_error("uploadKtx2: KTX2 字节为空");
        return -1;
    }
    let rc = unsafe {
        kotera_host_upload_ktx2(
            s.host,
            texture_id as u64,
            generation as u32,
            raw.as_ptr(),
            raw.len(),
        )
    };
    settle(s, rc)
}

fn write_failed_assets(env: &mut Env<'_>) -> jintArray {
    match write_ints(env, &[-1; ASSET_UPLOAD_LEN]) {
        Ok(a) => a,
        Err(_) => std::ptr::null_mut(),
    }
}

fn write_ints(env: &mut Env<'_>, vals: &[jint]) -> jni::errors::Result<jintArray> {
    let arr = env.new_int_array(vals.len())?;
    #[allow(deprecated)] // 0.22 迁往 JIntArray::set_region，本版仍可直接用 env 版
    env.set_int_array_region(&arr, 0, vals)?;
    Ok(arr.into_raw())
}

/// 选档策略：`-1` 自动（按端能力走阶梯首项），`0..=3` 强制 `[Rgba8, Bc7, Etc2Rgba8, Astc4x4]`。
///
/// 强制档在本端不支持时不报错：`ImageStore` 会回落解码成 RGBA8 并计入 `image_fallbacks`
/// （会话累计），让「端不支持」变成可读的读数而不是崩溃。
///
/// 返回 `0` 成功；`-1` 档位非法；`-2` 句柄无效。
fn do_set_texture_policy(handle: jlong, format: jint) -> jint {
    let Some(s) = (unsafe { session(handle) }) else {
        return -2;
    };
    let Some(policy) = texture_policy(format) else {
        return -1;
    };
    let rc = unsafe { kotera_host_set_texture_policy(s.host, policy) };
    settle(s, rc)
}

// ---------------------------------------------------------------------------
// JNI 导出名单（契约测试 `jni_exports_match_kotlin_external_funs` 与
// render-wgpu jvmMain 的 `JniWgpuNative.kt` 逐方法核对；改符号必须双端同改）
// ---------------------------------------------------------------------------

/// 本 crate 导出的 14 个 JNI 符号（`WgpuNative` 逐帧 11 个 + `WgpuNativeAssets` 资产 3 个）。
///
/// 符号名按 JNI 约定逐字符对应 Kotlin `com.kotera.port.render.wgpu.WgpuNative` /
/// `WgpuNativeAssets`（render-wgpu KMP 模块 jvmMain 源集，Android/JVM 共用）。
pub const JNI_EXPORTS: &[&str] = &[
    "Java_com_kotera_port_render_wgpu_WgpuNative_create",
    "Java_com_kotera_port_render_wgpu_WgpuNative_destroy",
    "Java_com_kotera_port_render_wgpu_WgpuNative_registerFont",
    "Java_com_kotera_port_render_wgpu_WgpuNative_submitFrame",
    "Java_com_kotera_port_render_wgpu_WgpuNative_readPixels",
    "Java_com_kotera_port_render_wgpu_WgpuNative_readPresentedSourceRgba",
    "Java_com_kotera_port_render_wgpu_WgpuNative_resize",
    "Java_com_kotera_port_render_wgpu_WgpuNative_setPost",
    "Java_com_kotera_port_render_wgpu_WgpuNative_lastStats",
    "Java_com_kotera_port_render_wgpu_WgpuNative_lastTextGeometry",
    "Java_com_kotera_port_render_wgpu_WgpuNative_lastError",
    "Java_com_kotera_port_render_wgpu_WgpuNative_adapterSummary",
    "Java_com_kotera_port_render_wgpu_WgpuNativeAssets_uploadAssets",
    "Java_com_kotera_port_render_wgpu_WgpuNativeAssets_setTexturePolicy",
    "Java_com_kotera_port_render_wgpu_WgpuNativeAssets_uploadKtx2",
];

// ---------------------------------------------------------------------------
// 导出的 JNI 符号
// ---------------------------------------------------------------------------
#[no_mangle]
pub extern "system" fn Java_com_kotera_port_render_wgpu_WgpuNative_create<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    surface: JObject<'local>,
    width_px: jint,
    height_px: jint,
) -> jlong {
    guard_jni(
        || {
            env.with_env(|env| -> JniResult<jlong> {
                Ok(do_create(env, surface, width_px, height_px))
            })
            .resolve::<ThrowRuntimeExAndDefault>()
        },
        |msg| {
            set_create_error(format!("create JNI 层 Rust panic：{msg}"));
            0
        },
    )
}

#[no_mangle]
pub extern "system" fn Java_com_kotera_port_render_wgpu_WgpuNative_destroy<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    handle: jlong,
) {
    guard_jni(
        || {
            let _ = env
                .with_env(|_env| -> JniResult<()> {
                    do_destroy(handle);
                    Ok(())
                })
                .resolve::<ThrowRuntimeExAndDefault>();
        },
        |_msg| {},
    )
}

#[no_mangle]
pub extern "system" fn Java_com_kotera_port_render_wgpu_WgpuNative_registerFont<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    handle: jlong,
    family: JString<'local>,
    ttf: JByteArray<'local>,
) -> jint {
    guard_jni(
        || {
            env.with_env(|env| -> JniResult<jint> {
                Ok(do_register_font(env, handle, family, ttf))
            })
            .resolve::<ThrowRuntimeExAndDefault>()
        },
        |msg| {
            set_session_panic_error(handle, format!("registerFont JNI 层 Rust panic：{msg}"));
            -1
        },
    )
}

#[no_mangle]
pub extern "system" fn Java_com_kotera_port_render_wgpu_WgpuNative_submitFrame<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    handle: jlong,
    frame_ir: JByteArray<'local>,
) -> jint {
    guard_jni(
        || {
            env.with_env(|env| -> JniResult<jint> { Ok(do_submit(env, handle, frame_ir)) })
                .resolve::<ThrowRuntimeExAndDefault>()
        },
        |msg| {
            set_session_panic_error(handle, format!("submitFrame JNI 层 Rust panic：{msg}"));
            -1
        },
    )
}

#[no_mangle]
pub extern "system" fn Java_com_kotera_port_render_wgpu_WgpuNative_readPixels<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> jbyteArray {
    guard_jni(
        || {
            env.with_env(|_env| -> JniResult<jbyteArray> { Ok(do_read_pixels(handle)) })
                .resolve::<ThrowRuntimeExAndDefault>()
        },
        |msg| {
            set_session_panic_error(handle, format!("readPixels JNI 层 Rust panic：{msg}"));
            std::ptr::null_mut()
        },
    )
}

/// CAP-00 诊断：会话无关地显式回读 presenter 源纹理 RGBA8（Android surface 档可用）。
fn do_read_presented_source_rgba(env: &mut Env<'_>, handle: jlong) -> jbyteArray {
    let Some(s) = (unsafe { session(handle) }) else {
        return std::ptr::null_mut();
    };
    let mut w: u32 = 0;
    let mut h: u32 = 0;
    let rc = unsafe { kotera_host_presented_source_size(s.host, &mut w, &mut h) };
    if rc != KOTERA_OK {
        record(s, rc);
        return std::ptr::null_mut();
    }
    let need = (w as usize).saturating_mul(h as usize).saturating_mul(4);
    let mut buf = vec![0u8; need];
    let rc =
        unsafe { kotera_host_read_presented_source_rgba(s.host, buf.as_mut_ptr(), buf.len()) };
    if rc != KOTERA_OK {
        record(s, rc);
        return std::ptr::null_mut();
    }
    s.clear_error();
    let signed: Vec<i8> = buf.iter().map(|&b| b as i8).collect();
    let arr = match env.new_byte_array(need) {
        Ok(a) => a,
        Err(e) => {
            s.set_error(format!("readPresentedSourceRgba 分配失败: {e}"));
            return std::ptr::null_mut();
        }
    };
    #[allow(deprecated)]
    if let Err(e) = env.set_byte_array_region(&arr, 0, &signed) {
        s.set_error(format!("readPresentedSourceRgba 回传失败: {e}"));
        return std::ptr::null_mut();
    }
    arr.into_raw()
}

#[no_mangle]
pub extern "system" fn Java_com_kotera_port_render_wgpu_WgpuNative_readPresentedSourceRgba<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> jbyteArray {
    guard_jni(
        || {
            env.with_env(|env| -> JniResult<jbyteArray> {
                Ok(do_read_presented_source_rgba(env, handle))
            })
            .resolve::<ThrowRuntimeExAndDefault>()
        },
        |msg| {
            set_session_panic_error(
                handle,
                format!("readPresentedSourceRgba JNI 层 Rust panic：{msg}"),
            );
            std::ptr::null_mut()
        },
    )
}

#[no_mangle]
pub extern "system" fn Java_com_kotera_port_render_wgpu_WgpuNative_resize<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    handle: jlong,
    width_px: jint,
    height_px: jint,
) {
    guard_jni(
        || {
            let _ = env
                .with_env(|_env| -> JniResult<()> {
                    do_resize(handle, width_px, height_px);
                    Ok(())
                })
                .resolve::<ThrowRuntimeExAndDefault>();
        },
        |msg| {
            set_session_panic_error(handle, format!("resize JNI 层 Rust panic：{msg}"));
        },
    )
}

#[no_mangle]
pub extern "system" fn Java_com_kotera_port_render_wgpu_WgpuNative_setPost<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    handle: jlong,
    fx: JFloatArray<'local>,
) -> jint {
    guard_jni(
        || {
            env.with_env(|env| -> JniResult<jint> { Ok(do_set_post(env, handle, &fx)) })
                .resolve::<ThrowRuntimeExAndDefault>()
        },
        |msg| {
            set_session_panic_error(handle, format!("setPost JNI 层 Rust panic：{msg}"));
            -1
        },
    )
}

#[no_mangle]
pub extern "system" fn Java_com_kotera_port_render_wgpu_WgpuNativeAssets_uploadAssets<'local>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    handle: jlong,
    bundle: JByteArray<'local>,
) -> jintArray {
    guard_jni_env(
        env,
        |env| do_upload_assets(env, handle, bundle),
        |env, msg| {
            set_session_panic_error(handle, format!("uploadAssets JNI 层 Rust panic：{msg}"));
            write_failed_assets(env)
        },
    )
}

#[no_mangle]
pub extern "system" fn Java_com_kotera_port_render_wgpu_WgpuNativeAssets_setTexturePolicy<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    handle: jlong,
    format: jint,
) -> jint {
    guard_jni(
        || {
            env.with_env(|_env| -> JniResult<jint> { Ok(do_set_texture_policy(handle, format)) })
                .resolve::<ThrowRuntimeExAndDefault>()
        },
        |msg| {
            set_session_panic_error(handle, format!("setTexturePolicy JNI 层 Rust panic：{msg}"));
            -1
        },
    )
}

#[no_mangle]
pub extern "system" fn Java_com_kotera_port_render_wgpu_WgpuNativeAssets_uploadKtx2<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    handle: jlong,
    texture_id: jlong,
    generation: jint,
    ktx2: JByteArray<'local>,
) -> jint {
    guard_jni(
        || {
            env.with_env(|env| -> JniResult<jint> {
                Ok(do_upload_ktx2(env, handle, texture_id, generation, &ktx2))
            })
            .resolve::<ThrowRuntimeExAndDefault>()
        },
        |msg| {
            set_session_panic_error(handle, format!("uploadKtx2 JNI 层 Rust panic：{msg}"));
            -1
        },
    )
}

#[no_mangle]
pub extern "system" fn Java_com_kotera_port_render_wgpu_WgpuNative_lastStats<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> jlongArray {
    guard_jni(
        || {
            env.with_env(|env| -> JniResult<jlongArray> { Ok(do_last_stats(env, handle)) })
                .resolve::<ThrowRuntimeExAndDefault>()
        },
        |msg| {
            set_session_panic_error(handle, format!("lastStats JNI 层 Rust panic：{msg}"));
            std::ptr::null_mut()
        },
    )
}

#[no_mangle]
pub extern "system" fn Java_com_kotera_port_render_wgpu_WgpuNative_lastTextGeometry<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> jfloatArray {
    guard_jni(
        || {
            env.with_env(|env| -> JniResult<jfloatArray> { Ok(do_last_text_geometry(env, handle)) })
                .resolve::<ThrowRuntimeExAndDefault>()
        },
        |msg| {
            set_session_panic_error(handle, format!("lastTextGeometry JNI 层 Rust panic：{msg}"));
            std::ptr::null_mut()
        },
    )
}

#[no_mangle]
pub extern "system" fn Java_com_kotera_port_render_wgpu_WgpuNative_lastError<'local>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> jstring {
    guard_jni_env(
        env,
        |env| do_last_error(env, handle),
        |env, msg| {
            let text = format!("lastError JNI 层 Rust panic：{msg}");
            set_session_panic_error(handle, text.clone());
            match env.new_string(text) {
                Ok(s) => s.into_raw(),
                Err(_) => std::ptr::null_mut(),
            }
        },
    )
}

#[no_mangle]
pub extern "system" fn Java_com_kotera_port_render_wgpu_WgpuNative_adapterSummary<'local>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> jstring {
    guard_jni_env(
        env,
        |env| do_adapter_summary(env, handle),
        |env, msg| {
            let text = format!("（adapterSummary JNI 层 Rust panic：{msg}）");
            set_session_panic_error(handle, format!("adapterSummary JNI 层 Rust panic：{msg}"));
            match env.new_string(text) {
                Ok(s) => s.into_raw(),
                Err(_) => std::ptr::null_mut(),
            }
        },
    )
}

// ---------------------------------------------------------------------------
// 主机侧纯映射单测（不需要 Android：命令里的 JNI 面不参与这些断言）
// ---------------------------------------------------------------------------
#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn texture_policy_maps_jni_range_to_host_plus_one() {
        // 旧 JNI 面：-1=AUTO, 0=RGBA8, 1=BC7, 2=ETC2, 3=ASTC → host：0..=4
        assert_eq!(texture_policy(-1), Some(0));
        assert_eq!(texture_policy(0), Some(1));
        assert_eq!(texture_policy(1), Some(2));
        assert_eq!(texture_policy(2), Some(3));
        assert_eq!(texture_policy(3), Some(4));
        // 越界一律 None（Kotlin 面 -1 档位非法），不许甩给 host
        assert_eq!(texture_policy(4), None);
        assert_eq!(texture_policy(-2), None);
        assert_eq!(texture_policy(jint::MIN), None);
        assert_eq!(texture_policy(jint::MAX), None);
    }

    #[test]
    fn host_codes_collapse_to_legacy_kotlin_codes() {
        assert_eq!(kotlin_code(KOTERA_OK), 0);
        assert_eq!(kotlin_code(KOTERA_E_INVALID_HANDLE), -2);
        for code in [-1, -3, -4, -5, -6, -7, -8] {
            assert_eq!(kotlin_code(code), -1, "host 码 {code} 必须压回旧面 -1");
        }
    }

    #[test]
    fn stats_longs_follow_legacy_long15_order() {
        let st = KoteraFrameStats {
            struct_size: size_of::<KoteraFrameStats>() as u32,
            abi_version: KOTERA_HOST_ABI_VERSION,
            instances: 1,
            draw_calls: 2,
            instance_bytes: 3,
            cpu_prepare_us: 4,
            gpu_frame_us: 5,
            glyph_uploads: 6,
            atlas_fill_bits: 7,
            image_bytes: 8,
            image_base_bytes: 9,
            image_peak_bytes: 10,
            image_fallbacks: 11,
            fmt_rgba8: 12,
            fmt_etc2: 13,
            fmt_astc: 14,
            fmt_bc7: 15,
            ..KoteraFrameStats::default()
        };
        let vals = stats_longs(&st);
        assert_eq!(STATS_LEN, 15);
        assert_eq!(vals.len(), STATS_WIRE_LEN);
        assert_eq!(STATS_WIRE_LEN, 51);
        assert_eq!(
            vals[..STATS_LEN],
            [1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15]
        );
        assert_eq!(vals[STATS_LEN], 0, "无缺纹理时 count=0");
        assert_eq!(vals[STATS_LEN + 1], 0);
        assert_eq!(
            vals[STATS_LEN + STATS_TAIL_COUNT + KOTERA_MISSING_TEXTURE_IDS_CAP],
            0
        );
        assert_eq!(
            vals[STATS_LEN + STATS_TAIL_COUNT + KOTERA_MISSING_TEXTURE_IDS_CAP + 1],
            0
        );
    }

    #[test]
    fn stats_longs_appends_eviction_receipt_after_legacy_prefix() {
        let mut st = KoteraFrameStats {
            struct_size: size_of::<KoteraFrameStats>() as u32,
            abi_version: KOTERA_HOST_ABI_VERSION,
            missing_texture_count: 2,
            missing_texture_ids_truncated: 1,
            effect_runs: 31,
            effect_fallbacks: 32,
            ..KoteraFrameStats::default()
        };
        st.missing_texture_ids[0] = 0xDEAD_BEEF;
        st.missing_texture_ids[1] = 7;
        let vals = stats_longs(&st);
        assert_eq!(vals.len(), STATS_WIRE_LEN);
        assert_eq!(vals[STATS_LEN], 2);
        assert_eq!(vals[STATS_LEN + 1], 1);
        assert_eq!(vals[STATS_LEN + 2], 0xDEAD_BEEF_i64);
        assert_eq!(vals[STATS_LEN + 3], 7);
        assert_eq!(vals[STATS_LEN + 4], 0, "count 之后的位置必须保持 0");
        let effect_tail = STATS_LEN + STATS_TAIL_COUNT + KOTERA_MISSING_TEXTURE_IDS_CAP;
        assert_eq!(vals[effect_tail], 31, "effect_runs 追加在 wire 尾部");
        assert_eq!(
            vals[effect_tail + 1],
            32,
            "effect_fallbacks 追加在 wire 尾部"
        );
    }

    #[test]
    fn surface_desc_is_android_native_window_with_clamped_size() {
        let d = surface_desc(0, -3, 0x1234 as *mut c_void);
        assert_eq!(d.struct_size as usize, size_of::<KoteraSurfaceDesc>());
        assert_eq!(d.window as usize, 0x1234);
        assert!(d.display.is_null(), "ANDROID 档 display 必须为 NULL");
        let d = surface_desc(1080, 2400, std::ptr::null_mut());
        assert_eq!(d.abi_version, KOTERA_HOST_ABI_VERSION);
        assert_eq!(d.kind, KOTERA_SURFACE_ANDROID_NATIVE_WINDOW);
        assert_eq!(d.reserved, 0);
        assert_eq!((d.width_px, d.height_px), (1080, 2400));
        assert_eq!(d.scale, 1.0);
    }

    #[test]
    fn struct_sizes_match_host_abi_layout() {
        // 描述符/统计结构大小与 host-ffi 的 C 布局断言同值：glue 若抄错尺寸会在这里先红。
        assert_eq!(size_of::<KoteraSurfaceDesc>(), 48);
        assert_eq!(size_of::<KoteraFrameStats>(), 416);
        assert_eq!(kotera_host_ffi::kotera_host_abi_version(), 0x0002_0000);
    }

    #[test]
    fn jni_exports_match_kotlin_external_funs() {
        // Kotlin 真源在 render-wgpu 模块的 main 源集（公开仓扁平布局，Android/JVM 共用）；
        // 一个文件含 WgpuNative（逐帧）与 WgpuNativeAssets（资产）两个 object。
        const KOTLIN_SRC: &str = include_str!(concat!(
            env!("CARGO_MANIFEST_DIR"),
            "/../../render-wgpu/src/main/kotlin/com/kotera/port/render/wgpu/JniWgpuNative.kt"
        ));
        let mut kotlin: Vec<String> = KOTLIN_SRC
            .lines()
            .filter_map(|line| {
                let pos = line.find("external fun ")?;
                let tail = &line[pos + "external fun ".len()..];
                Some(
                    tail.chars()
                        .take_while(|c| c.is_ascii_alphanumeric() || *c == '_')
                        .collect(),
                )
            })
            .collect();
        kotlin.sort();

        let mut rust: Vec<String> = JNI_EXPORTS
            .iter()
            .map(|sym| {
                // 先剥长前缀 WgpuNativeAssets_，再剥 WgpuNative_；方法名在两 object 间全局唯一。
                for prefix in [
                    "Java_com_kotera_port_render_wgpu_WgpuNativeAssets_",
                    "Java_com_kotera_port_render_wgpu_WgpuNative_",
                ] {
                    if let Some(rest) = sym.strip_prefix(prefix) {
                        return rest.to_string();
                    }
                }
                panic!("导出符号 {sym} 不匹配任一 WgpuNative JNI 类前缀");
            })
            .collect();
        rust.sort();

        assert_eq!(
            rust, kotlin,
            "JniWgpuNative.kt 的 external fun 与 android-jni JNI_EXPORTS 必须逐方法一致"
        );
        assert_eq!(
            kotlin.len(),
            15,
            "WgpuNative 12 + WgpuNativeAssets 3 共 15 个 JNI 方法"
        );
        assert!(
            KOTLIN_SRC.contains("System.loadLibrary(LIBRARY_NAME)"),
            "Kotlin 必须经 LIBRARY_NAME 装载 JNI 产物"
        );
        assert!(
            KOTLIN_SRC.contains("LIBRARY_NAME = \"kotera_wgpu\""),
            "Kotlin LIBRARY_NAME 必须等于 android-jni cdylib 产物名 kotera_wgpu"
        );
        const CRATE_MANIFEST: &str =
            include_str!(concat!(env!("CARGO_MANIFEST_DIR"), "/Cargo.toml"));
        assert!(
            CRATE_MANIFEST.contains("name = \"kotera_wgpu\""),
            "android-jni [lib] name 必须为 kotera_wgpu（libkotera_wgpu.so）"
        );
    }

    #[test]
    fn guard_catches_panic_into_fallback_value() {
        let h = guard_jni(
            || -> jlong { panic!("create session alloc boom") },
            |msg| {
                set_create_error(format!("create JNI 层 Rust panic：{msg}"));
                0
            },
        );
        assert_eq!(h, 0);
        assert!(create_error().contains("create session alloc boom"));
        let ok_h = guard_jni(|| 123i64, |_| 0);
        assert_eq!(ok_h, 123);
    }

    #[test]
    fn panic_detail_handles_non_string_payload() {
        let h = guard_jni(
            || -> jlong { std::panic::panic_any(99usize) },
            |msg| {
                set_create_error(msg);
                0
            },
        );
        assert_eq!(h, 0);
        assert!(create_error().contains("非字符串"));
    }

    #[test]
    fn every_jni_export_body_has_guard_jni() {
        let src = include_str!("lib.rs");
        let parts: Vec<&str> = src.split("#[no_mangle]").collect();
        let prefix = "pub extern \"system\" fn ";
        let mut found: Vec<String> = Vec::new();
        for part in parts.iter().skip(1) {
            if let Some(pos) = part.find(prefix) {
                let rest = &part[pos + prefix.len()..];
                let name: String = rest
                    .chars()
                    .take_while(|c| c.is_alphanumeric() || *c == '_')
                    .collect();
                assert!(
                    part.contains("guard_jni(") || part.contains("guard_jni_env("),
                    "导出 {name} 未包 guard_jni / guard_jni_env"
                );
                found.push(name);
            }
        }
        let mut expected: Vec<String> = JNI_EXPORTS.iter().map(|s| (*s).to_owned()).collect();
        found.sort();
        expected.sort();
        assert_eq!(found, expected, "JNI 导出集合与 guard 检查集合不一致");
    }

    #[test]
    fn non_null_abi_exports_use_env_aware_fallbacks() {
        let src = include_str!("lib.rs");
        for (name, marker) in [
            (
                "Java_com_kotera_port_render_wgpu_WgpuNative_lastError",
                "env.new_string(text)",
            ),
            (
                "Java_com_kotera_port_render_wgpu_WgpuNative_adapterSummary",
                "env.new_string(text)",
            ),
            (
                "Java_com_kotera_port_render_wgpu_WgpuNativeAssets_uploadAssets",
                "write_failed_assets(env)",
            ),
        ] {
            let part = src
                .split("#[no_mangle]")
                .find(|p| p.contains(&format!("fn {name}<")))
                .unwrap_or_else(|| panic!("缺少导出 {name}"));
            assert!(part.contains("guard_jni_env("), "{name} 未用 guard_jni_env");
            assert!(part.contains(marker), "{name} 兜底未写非空哨兵 {marker}");
        }
    }
}
