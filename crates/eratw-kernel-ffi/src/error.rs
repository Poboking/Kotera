//! 状态码（与 `eratw_kernel.h` 的 `ERATW_STATUS_*` 一一对应）与错误映射辅助。
//!
//! `eratw-kernel-wire` 的 `STATUS_*` 覆盖 0..11；本 crate 追加
//! [`STATUS_WRONG_THREAD`] = 12（单线程会话约束：非所有者线程调用）。

pub use eratw_kernel_wire::{
    ERATW_STATUS_ABORTED, ERATW_STATUS_BAD_ABI, ERATW_STATUS_INVALID_ARG,
    ERATW_STATUS_INVALID_HANDLE, ERATW_STATUS_LOAD_ERROR, ERATW_STATUS_NOT_OPEN, ERATW_STATUS_OK,
    ERATW_STATUS_OOM, ERATW_STATUS_PANIC, ERATW_STATUS_POISONED, ERATW_STATUS_REENTRANT,
    ERATW_STATUS_SCRIPT_ERROR, STATUS_ABORTED, STATUS_BAD_ABI, STATUS_INVALID_ARG,
    STATUS_INVALID_HANDLE, STATUS_LOAD_ERROR, STATUS_NOT_OPEN, STATUS_OK, STATUS_OOM, STATUS_PANIC,
    STATUS_POISONED, STATUS_REENTRANT, STATUS_SCRIPT_ERROR,
};

/// 非所有者线程调用句柄（`eratw_kernel.h` 扩展项；双跑契约 §7.7 F3）。
pub const STATUS_WRONG_THREAD: i32 = 12;

/// 状态码的稳定小写名（`status_name` + 本 crate 的 `wrong_thread`）。
pub fn status_name_ext(code: i32) -> &'static str {
    if code == STATUS_WRONG_THREAD {
        "wrong_thread"
    } else {
        eratw_kernel_wire::status_name(code)
    }
}
