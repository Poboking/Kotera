//! eratw-kernel-ffi —— eratw Rust 内核 C ABI 1.0 的导出面（M0 最小集）。
//!
//! 契约：`docs/CONTRACT-RUST-KERNEL.md` §2.5.2（`eratw_kernel.h`）/ §2.5.3（wire）/
//! §4.3（冻结签名）/ §4.6（M0 判据）。实现口径：
//!
//! - **单线程会话**：一个 `EratwKernel` 句柄只允许在 `open` 所在线程调用；唯一可跨线程的
//!   导出是 [`exports::eratw_kernel_abort`]（只写原子标志）。非所有者线程调用返回
//!   [`error::STATUS_WRONG_THREAD`]（12）。
//! - **无 panic 穿透**：每个导出入口统一 `catch_unwind`，panic 折叠为
//!   [`error::STATUS_PANIC`]（11）+ `last_error` 里的 `panic: ...` 稳定前缀。
//! - **零分配 OOM 诊断**：OOM 路径的 `last_error`（`class=… requested=… committed=… limit=…`）
//!   用栈上缓冲格式化，不经过堆。
//! - 句柄：`#[repr(C)] struct EratwKernel { magic: u64, owner: ThreadId, … }`，
//!   关闭时把 `magic` 清零再释放（坏句柄 → `ERATW_STATUS_INVALID_HANDLE`）。
//!
//! C 头文档见 `include/eratw_kernel.h`；头一致性测试见 `tests/abi_header.rs`。
#![deny(unsafe_op_in_unsafe_fn)]

pub mod error;
pub mod exports;
pub mod handle;

pub use exports::*;
