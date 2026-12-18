//! C ABI 1.0 导出符号（`#[no_mangle] extern "C"`），与 `include/eratw_kernel.h` 声明一一对应。
//!
//! 约定（契约 §2.5.2 / 双跑设计 §7.5–7.7）：
//!
//! - 每个导出入口 `catch_unwind`，panic → `ERATW_STATUS_PANIC`（11）+ `last_error` `panic: …`。
//! - 入参 null / 越界 → `ERATW_STATUS_INVALID_ARG`（1），不解引用；坏 magic 句柄 →
//!   `ERATW_STATUS_INVALID_HANDLE`（3）；非所有者线程 → `ERATW_STATUS_WRONG_THREAD`（12）。
//! - `call` 成功后 `out` 是 `ReplyEnvelope`（wire crate 编码），调用方 `buf_free` 释放；
//!   业务错误码同时写回错误信封（`ReplyEnvelope::error(status)`）。
//! - `abort` 是唯一允许跨线程的导出（只写 `AtomicBool`，不解引用其他会话字段）。
//! - `open` 失败时 `*out` 保持 null；`close` 非所有者线程调用直接 no-op（不释放）。

use core::ffi::c_char;
use core::ptr;
use core::slice;
use core::sync::atomic::Ordering;
use std::panic::AssertUnwindSafe;
use std::thread::ThreadId;

use eratw_kernel_wire as w;

use crate::error::*;
use crate::handle::{dispatch, envelope_for, EratwKernel, KERNEL_MAGIC};

/// `out` 缓冲（`EratwByteBuf`）：`ptr` 由内核分配（Vec），调用方用 [`eratw_kernel_buf_free`] 释放。
#[repr(C)]
#[derive(Clone, Copy, Debug)]
pub struct EratwByteBuf {
    pub ptr: *mut u8,
    pub len: u32,
    pub cap: u32,
}

impl EratwByteBuf {
    /// 空缓冲（`ptr = null, len = cap = 0`）。
    pub const fn empty() -> Self {
        EratwByteBuf {
            ptr: ptr::null_mut(),
            len: 0,
            cap: 0,
        }
    }
}

/// 导出符号清单（与 `include/eratw_kernel.h` 的声明一一对应；头一致性测试对拍）。
pub const EXPORTED_FUNCTIONS: &[&str] = &[
    "eratw_kernel_abi_version",
    "eratw_kernel_abi_version_string",
    "eratw_kernel_open",
    "eratw_kernel_call",
    "eratw_kernel_drain",
    "eratw_kernel_abort",
    "eratw_kernel_buf_free",
    "eratw_kernel_close",
    "eratw_kernel_last_error",
];

// ---------------------------------------------------------------------------
// 内部辅助
// ---------------------------------------------------------------------------

fn current_thread() -> ThreadId {
    std::thread::current().id()
}

unsafe fn check_handle_mut(k: *mut EratwKernel) -> Result<(), i32> {
    if k.is_null() {
        return Err(STATUS_INVALID_ARG);
    }
    let h = unsafe { &*k };
    if h.magic != KERNEL_MAGIC {
        return Err(STATUS_INVALID_HANDLE);
    }
    if h.owner != current_thread() {
        return Err(STATUS_WRONG_THREAD);
    }
    Ok(())
}

unsafe fn check_handle_const<'a>(k: *const EratwKernel) -> Result<&'a EratwKernel, i32> {
    if k.is_null() {
        return Err(STATUS_INVALID_ARG);
    }
    let h = unsafe { &*k };
    if h.magic != KERNEL_MAGIC {
        return Err(STATUS_INVALID_HANDLE);
    }
    if h.owner != current_thread() {
        return Err(STATUS_WRONG_THREAD);
    }
    Ok(h)
}

fn panic_text(payload: &(dyn core::any::Any + Send)) -> String {
    if let Some(s) = payload.downcast_ref::<&'static str>() {
        (*s).to_string()
    } else if let Some(s) = payload.downcast_ref::<String>() {
        s.clone()
    } else {
        "unknown panic".to_string()
    }
}

/// 把编码好的信封锁进调用方提供的 `EratwByteBuf`（`Vec` 转裸指针，调用方 `buf_free`）。
unsafe fn store_envelope(out: *mut EratwByteBuf, env: w::ReplyEnvelope) -> i32 {
    match env.encode() {
        Ok(bytes) => {
            let mut bytes = bytes;
            let len = bytes.len();
            let cap = bytes.capacity();
            let ptr = bytes.as_mut_ptr();
            std::mem::forget(bytes);
            if len > u32::MAX as usize || cap > u32::MAX as usize {
                let v = unsafe { Vec::from_raw_parts(ptr, len, cap) };
                drop(v);
                return STATUS_INVALID_ARG;
            }
            unsafe {
                *out = EratwByteBuf {
                    ptr,
                    len: len as u32,
                    cap: cap as u32,
                };
            }
            STATUS_OK
        }
        Err(_) => STATUS_INVALID_ARG,
    }
}

/// 写一个错误信封（`status` 进 `ReplyEnvelope.status`，无 reply/events）。
unsafe fn write_error_env(out: *mut EratwByteBuf, status: i32) {
    if out.is_null() {
        return;
    }
    let env = w::ReplyEnvelope::error(status);
    let _ = unsafe { store_envelope(out, env) };
}

/// 写 `last_error`（仅在句柄有效且为当前线程时；失败静默）。
unsafe fn set_last_error_str(k: *mut EratwKernel, msg: &str) {
    if k.is_null() {
        return;
    }
    let h = unsafe { &mut *k };
    if h.magic != KERNEL_MAGIC || h.owner != current_thread() {
        return;
    }
    h.set_error_fmt(format_args!("{}", msg));
}

/// panic 兜底：写 `last_error`（`panic: …`）并尽力写 `STATUS_PANIC` 错误信封。
unsafe fn record_panic(k: *mut EratwKernel, msg: &str, out: Option<*mut EratwByteBuf>) {
    if k.is_null() {
        return;
    }
    let h = unsafe { &mut *k };
    if h.magic != KERNEL_MAGIC || h.owner != current_thread() {
        return;
    }
    h.set_error_fmt(format_args!("panic: {}", msg));
    if let Some(o) = out {
        unsafe { write_error_env(o, STATUS_PANIC) };
    }
}

// ---------------------------------------------------------------------------
// 导出：版本
// ---------------------------------------------------------------------------

/// `ERATW_KERNEL_ABI_VERSION`（`0x0001_0000`）。
#[no_mangle]
pub extern "C" fn eratw_kernel_abi_version() -> u32 {
    w::ABI_VERSION
}

/// 静态版本字符串 `"1.0"`（NUL 结尾，生命周期 = 进程）。
#[no_mangle]
pub extern "C" fn eratw_kernel_abi_version_string() -> *const c_char {
    w::ABI_VERSION_STRING.as_ptr() as *const c_char
}

// ---------------------------------------------------------------------------
// 导出：open / close
// ---------------------------------------------------------------------------

/// 打开一个内核会话句柄。`cfg` 是 wire 编码的 `KernelConfig`；失败返回非 OK 且 `*out = null`。
///
/// # Safety
/// `out` 必须是指向可写 `*mut EratwKernel` 的有效指针；`cfg` 为 null 时 `cfg_len` 被忽略并报
/// `INVALID_ARG`；非 null 时 `cfg[0..cfg_len]` 必须可读。
#[no_mangle]
pub unsafe extern "C" fn eratw_kernel_open(
    cfg: *const u8,
    cfg_len: u32,
    out: *mut *mut EratwKernel,
) -> i32 {
    if out.is_null() {
        return STATUS_INVALID_ARG;
    }
    unsafe {
        *out = ptr::null_mut();
    }
    let res = std::panic::catch_unwind(AssertUnwindSafe(|| unsafe {
        if cfg.is_null() {
            return STATUS_INVALID_ARG;
        }
        let bytes = slice::from_raw_parts(cfg, cfg_len as usize);
        let config = match w::KernelConfig::decode(bytes) {
            Ok(c) => c,
            Err(e) => return e.status_code(),
        };
        let h = Box::new(EratwKernel::new(&config));
        *out = Box::into_raw(h);
        STATUS_OK
    }));
    match res {
        Ok(s) => s,
        Err(_) => STATUS_PANIC,
    }
}

/// 关闭并释放句柄。非所有者线程调用直接 no-op（不释放）；坏 magic 同样 no-op。
///
/// # Safety
/// `k` 必须是由 `eratw_kernel_open` 返回且尚未 close 的指针（或 null）。
#[no_mangle]
pub unsafe extern "C" fn eratw_kernel_close(k: *mut EratwKernel) {
    let _ = std::panic::catch_unwind(AssertUnwindSafe(|| unsafe {
        if k.is_null() {
            return;
        }
        let h = &mut *k;
        if h.magic != KERNEL_MAGIC || h.owner != current_thread() {
            return;
        }
        h.magic = 0;
        h.abort_ptr.store(ptr::null_mut(), Ordering::Release);
        h.loaded = None;
        drop(Box::from_raw(k));
    }));
}

// ---------------------------------------------------------------------------
// 导出：call / drain
// ---------------------------------------------------------------------------

/// 业务入口：解码一条 wire 请求、分发、写回 wire 回复信封。
///
/// # Safety
/// `k` 必须有效；`in` 非 null 时 `in[0..in_len]` 必须可读；`out` 必须可写。
#[no_mangle]
pub unsafe extern "C" fn eratw_kernel_call(
    k: *mut EratwKernel,
    input: *const u8,
    in_len: u32,
    out: *mut EratwByteBuf,
) -> i32 {
    if out.is_null() {
        return STATUS_INVALID_ARG;
    }
    unsafe {
        *out = EratwByteBuf::empty();
    }
    if let Err(code) = unsafe { check_handle_mut(k) } {
        unsafe { write_error_env(out, code) };
        return code;
    }
    let already = {
        let h = unsafe { &*k };
        h.in_call.swap(true, Ordering::AcqRel)
    };
    if already {
        unsafe { write_error_env(out, STATUS_REENTRANT) };
        return STATUS_REENTRANT;
    }
    let r = std::panic::catch_unwind(AssertUnwindSafe(|| unsafe {
        call_dispatch(k, input, in_len, out)
    }));
    // 无论正常返回还是 unwind 都清重入闸（k 在校验后仍存活；此期间无并发 close）。
    unsafe {
        (*k).in_call.store(false, Ordering::Release);
    }
    match r {
        Ok(status) => status,
        Err(payload) => {
            let msg = panic_text(&*payload);
            unsafe { record_panic(k, &msg, Some(out)) };
            STATUS_PANIC
        }
    }
}

unsafe fn call_dispatch(
    k: *mut EratwKernel,
    input: *const u8,
    in_len: u32,
    out: *mut EratwByteBuf,
) -> i32 {
    if input.is_null() {
        let msg = "request: null input";
        unsafe { set_last_error_str(k, msg) };
        unsafe { write_error_env(out, STATUS_INVALID_ARG) };
        return STATUS_INVALID_ARG;
    }
    let req = unsafe { slice::from_raw_parts(input, in_len as usize) };
    let cmd = match w::Cmd::decode_request(req) {
        Ok(c) => c,
        Err(e) => {
            let status = e.status_code();
            let msg = format!("request: {}", e);
            unsafe { set_last_error_str(k, &msg) };
            unsafe { write_error_env(out, status) };
            return status;
        }
    };
    let h = unsafe { &mut *k };
    let result = dispatch(h, cmd);
    let status = result.status;
    let env = envelope_for(result);
    let put = unsafe { store_envelope(out, env) };
    if put != STATUS_OK {
        return put;
    }
    status
}

/// 拉取尚未被 call 回复带走的事件批（M0 恒为空信封）；Poisoned → `STATUS_POISONED`。
///
/// # Safety
/// `k` 必须有效；`out` 必须可写。
#[no_mangle]
pub unsafe extern "C" fn eratw_kernel_drain(k: *mut EratwKernel, out: *mut EratwByteBuf) -> i32 {
    if out.is_null() {
        return STATUS_INVALID_ARG;
    }
    unsafe {
        *out = EratwByteBuf::empty();
    }
    let res = std::panic::catch_unwind(AssertUnwindSafe(|| unsafe {
        if let Err(code) = check_handle_mut(k) {
            write_error_env(out, code);
            return code;
        }
        let h = &mut *k;
        if h.in_call.load(Ordering::Acquire) {
            write_error_env(out, STATUS_REENTRANT);
            return STATUS_REENTRANT;
        }
        if h.is_poisoned() {
            write_error_env(out, STATUS_POISONED);
            return STATUS_POISONED;
        }
        let env = w::ReplyEnvelope::drain(Vec::new());
        let put = store_envelope(out, env);
        if put != STATUS_OK {
            return put;
        }
        STATUS_OK
    }));
    match res {
        Ok(s) => s,
        Err(payload) => {
            let msg = panic_text(&*payload);
            unsafe { record_panic(k, &msg, Some(out)) };
            STATUS_PANIC
        }
    }
}

// ---------------------------------------------------------------------------
// 导出：abort（任意线程安全）
// ---------------------------------------------------------------------------

/// 置 abort 原子标志（任意线程可调；只写 `AtomicBool`，当前 step 在下个检查点返回
/// `ERATW_STATUS_ABORTED`）。null / 坏 magic 直接返回；不读其他会话字段。
///
/// # Safety
/// `k` 必须是尚未 close 的有效句柄指针（或 null）。
#[no_mangle]
pub unsafe extern "C" fn eratw_kernel_abort(k: *mut EratwKernel) {
    let _ = std::panic::catch_unwind(AssertUnwindSafe(|| unsafe {
        if k.is_null() {
            return;
        }
        let h = &*k;
        if h.magic != KERNEL_MAGIC {
            return;
        }
        let p = h.abort_ptr.load(Ordering::Acquire);
        if !p.is_null() {
            (*p).store(true, Ordering::Relaxed);
        }
    }));
}

// ---------------------------------------------------------------------------
// 导出：buf_free / last_error
// ---------------------------------------------------------------------------

/// 释放 `call`/`drain` 写出的 `EratwByteBuf`（`Vec` 还原并 drop），并把 buf 清零。
///
/// # Safety
/// `buf` 必须由本库的 `call`/`drain` 填充且尚未释放（或 null / 已清零）。
#[no_mangle]
pub unsafe extern "C" fn eratw_kernel_buf_free(buf: *mut EratwByteBuf) {
    let _ = std::panic::catch_unwind(AssertUnwindSafe(|| unsafe {
        if buf.is_null() {
            return;
        }
        let b = &mut *buf;
        if !b.ptr.is_null() && b.len <= b.cap {
            let v = Vec::from_raw_parts(b.ptr, b.len as usize, b.cap as usize);
            drop(v);
        }
        b.ptr = ptr::null_mut();
        b.len = 0;
        b.cap = 0;
    }));
}

/// UTF-8 诊断文本拷贝进 `out`；`*len = 所需字节数`，最多拷 `min(cap, 所需)` 字节（不写 NUL）。
///
/// # Safety
/// `len` 必须可写；`out` 非 null 且 `cap > 0` 时 `out[0..cap]` 必须可写；`k` 必须有效或 null。
#[no_mangle]
pub unsafe extern "C" fn eratw_kernel_last_error(
    k: *const EratwKernel,
    out: *mut c_char,
    cap: u32,
    len: *mut u32,
) -> i32 {
    let res = std::panic::catch_unwind(AssertUnwindSafe(|| unsafe {
        if len.is_null() {
            return STATUS_INVALID_ARG;
        }
        *len = 0;
        let h = match check_handle_const(k) {
            Ok(h) => h,
            Err(code) => return code,
        };
        let bytes = h.last_error_bytes();
        let needed = bytes.len() as u32;
        if cap > 0 && out.is_null() {
            return STATUS_INVALID_ARG;
        }
        let n = needed.min(cap) as usize;
        if n > 0 {
            ptr::copy_nonoverlapping(bytes.as_ptr(), out as *mut u8, n);
        }
        *len = needed;
        STATUS_OK
    }));
    match res {
        Ok(s) => s,
        Err(_) => STATUS_PANIC,
    }
}
