//! `eratw-kernel-wire` —— Rust 内核 C ABI 1.0 的 wire 编解码（M0 冻结面；零业务、零第三方依赖）。
//!
//! 契约：`docs/CONTRACT-RUST-KERNEL.md` §2.5.3（编码规则 / M0 op / KernelConfig）、
//! §4.3（M0 硬签名 / tag 表）、§2.5.2（`eratw_kernel.h` 状态码）、§2.6.1（`KernelStats`）。
//!
//! # 编码规则（全部小端）
//!
//! - 标量：定长小端（`u8`/`u16`/`u32`/`u64`/`i32`/`i64`）。
//! - `Text`：`u32 units_len` + `units_len × 2` 字节 UTF-16LE 代码元。
//!   **不做 UTF-16 合法性校验**：孤立代理、反向代理对等任意 `u16` 序列原样存储、原样往返；
//!   编解码路径上绝不把 unit 流转成 Rust `String`（会丢孤立代理）。
//! - `Bytes`：`u32 len` + 原始字节。
//! - `Seq<T>`：`u32 count` + 重复 T。
//!
//! # 信封
//!
//! 请求（`eratw_kernel_call` 的 `in`）：[`Request`]，见 [`envelope`] 模块文档。
//! 回复（`call` 的 `out` 与 `drain` 的 `out`）：[`ReplyEnvelope`]。
//! `drain` 信封 = [`ReplyEnvelope::drain`]（`status=OK, reply_tag=0, reply_len=0, events_count=n`）。
//!
//! # C ABI 入口与 wire 面（`eratw_kernel.h` ABI 1.0，合同 §2.5.2）
//!
//! | 入口 | wire 面 |
//! |---|---|
//! | `eratw_kernel_open(cfg, cfg_len, &out)` | `cfg` = [`KernelConfig`] 的 wire 编码（[`KernelConfig::encode`] / [`KernelConfig::decode`]） |
//! | `eratw_kernel_call(k, in, in_len, out)` | `in` = [`Request`] / [`Cmd::decode_request`]；`out` = [`ReplyEnvelope`]，成功时 `reply` 为 [`Reply`] 载荷 |
//! | `eratw_kernel_drain(k, out)` | `out` = [`ReplyEnvelope::drain`] |
//! | `eratw_kernel_abort(k)` / `eratw_kernel_close(k)` / `eratw_kernel_buf_free(buf)` | 无 wire 载荷（`void`；置 abort 标志 / 释放句柄 / 释放 `EratwByteBuf`） |
//! | `eratw_kernel_last_error(k, out, cap, len)` | C 缓冲拷贝的 UTF-8 诊断文本（非 wire）；状态名用 [`status_name`] |
//! | `eratw_kernel_abi_version()` | 返回 [`ABI_VERSION`]（`0x0001_0000`）；字符串用 [`ABI_VERSION_STRING`] |
//!
//! # M0 op / 回复 tag 表（常量在本文件）
//!
//! | op | 常量 | 载荷 | 回复 tag | 回复载荷 |
//! |---|---|---|---|---|
//! | 1 | [`OP_LOAD_ARTIFACT`] | [`LoadArtifact`] `{ erbc, meta, stmt_idx: Text }` | [`REPLY_LOAD`] | [`LoadReply`] `{ program_id: u64 }` |
//! | 2 | [`OP_CALL_FUNCTION`] | [`CallFunction`] `{ name: Text, max_instructions: u64, now_ms: u64 }` | [`REPLY_STEP`] | [`StepReport`] |
//! | 3 | [`OP_STEP`] | [`Step`] `{ max_instructions: u64, now_ms: u64 }` | [`REPLY_STEP`] | [`StepReport`] |
//! | 4 | [`OP_GET_CONSOLE`] | [`GetConsole`] `{ since_seq: u64 }` | [`REPLY_CONSOLE`] | [`ConsoleDelta`] |
//! | 5 | [`OP_SET_HEAP_LIMIT`] | [`SetHeapLimit`] `{ bytes: u64 }` | [`REPLY_EMPTY`] | 空 |
//! | 6 | [`OP_STATS`] | 空 | [`REPLY_STATS`] | [`KernelStats`]（170 字节） |
//!
//! M0 事件：无（`events_count = 0`；`ev_tag = 0` 预留未知事件忽略）。
//!
//! # 典型用法
//!
//! ```
//! use eratw_kernel_wire::{Cmd, Reply, ReplyEnvelope, Request, StepReport, STATUS_OK};
//!
//! // 壳：构造 OP_STEP 请求
//! let cmd = Cmd::Step(Default::default());
//! let in_bytes = cmd.request().unwrap().encode().unwrap();
//!
//! // 内核 ffI：解请求 → 组回复
//! let decoded = Cmd::decode_request(&in_bytes).unwrap();
//! assert_eq!(decoded, cmd);
//! let reply = Reply::Step(StepReport::returned(true, 42, 3, 3));
//! let out_bytes = reply.envelope().unwrap().encode().unwrap();
//!
//! // 壳：解回复
//! let env = ReplyEnvelope::decode(&out_bytes).unwrap();
//! assert_eq!(env.status, STATUS_OK);
//! assert_eq!(Reply::decode(env.reply_tag, &env.reply).unwrap(), reply);
//! ```

#![forbid(unsafe_code)]
#![warn(missing_docs)]

/// 分页输出缓冲 [`PageBuf`]。
pub mod buf;
/// 命令载荷（`Cmd`）与 `KernelConfig`。
pub mod cmd;
/// 基本编解码原语（[`WireOut`] / [`Reader`] / `Text`）。
pub mod codec;
/// 请求/回复信封与事件批。
pub mod envelope;
/// 状态码与 [`WireError`]。
pub mod error;
/// 回复载荷（[`Reply`] / [`StepReport`] / [`ConsoleDelta`]）。
pub mod reply;
/// `KernelStats` 与 `BudgetClass` 序号。
pub mod stats;

pub use buf::PageBuf;
pub use cmd::{
    op_name, CallFunction, Cmd, GetConsole, KernelConfig, LoadArtifact, SetHeapLimit, Step, Text,
    KERNEL_CONFIG_FIXED_LEN, KERNEL_CONFIG_LOG_PATH_NONE, KERNEL_CONFIG_LOG_PATH_PRESENT,
    KERNEL_FLAGS_NONE,
};
pub use codec::{get_text, put_blob, put_seq_len, put_text, Reader, WireOut};
pub use envelope::{
    Event, ReplyEnvelope, Request, EVENT_HEADER_LEN, REPLY_HEADER_LEN, REQUEST_HEADER_LEN,
};
pub use error::{
    status_name, WireError, ERATW_STATUS_ABORTED, ERATW_STATUS_BAD_ABI, ERATW_STATUS_INVALID_ARG,
    ERATW_STATUS_INVALID_HANDLE, ERATW_STATUS_LOAD_ERROR, ERATW_STATUS_NOT_OPEN,
    ERATW_STATUS_OK, ERATW_STATUS_OOM, ERATW_STATUS_PANIC, ERATW_STATUS_POISONED,
    ERATW_STATUS_REENTRANT, ERATW_STATUS_SCRIPT_ERROR, STATUS_ABORTED, STATUS_BAD_ABI,
    STATUS_INVALID_ARG, STATUS_INVALID_HANDLE, STATUS_LOAD_ERROR, STATUS_NOT_OPEN, STATUS_OK,
    STATUS_OOM, STATUS_PANIC, STATUS_POISONED, STATUS_REENTRANT, STATUS_SCRIPT_ERROR,
};
pub use reply::{
    reply_tag_for_op, reply_tag_name, ConsoleChunk, ConsoleDelta, LoadReply, PrintKind, Reply,
    StepReport, ValueKind, YieldKind, PRINT_KIND_NEWLINE, PRINT_KIND_TEXT, STEP_REPORT_WIRE_LEN,
    VALUE_INT, VALUE_NONE, YIELD_ABORTED, YIELD_BUDGET_EXHAUSTED, YIELD_RESERVED, YIELD_RETURNED,
};
pub use stats::{
    budget_class_name, KernelStats, BUDGET_CLASS_BLOCK_WINDOW, BUDGET_CLASS_CONSOLE,
    BUDGET_CLASS_COUNT, BUDGET_CLASS_MEDIA, BUDGET_CLASS_MODULES, BUDGET_CLASS_NAMES,
    BUDGET_CLASS_PROGRAM_RESIDENT, BUDGET_CLASS_SAVES, BUDGET_CLASS_STRINGS,
    BUDGET_CLASS_VARIABLES, STATS_WIRE_LEN,
};

// ---------------------------------------------------------------------------
// ABI 版本（与 `eratw_kernel.h` 的 ERATW_KERNEL_ABI_* 宏一致）
// ---------------------------------------------------------------------------

/// ABI major（`ERATW_KERNEL_ABI_MAJOR`）。
pub const ABI_MAJOR: u16 = 1;
/// ABI minor（`ERATW_KERNEL_ABI_MINOR`）。
pub const ABI_MINOR: u16 = 0;
/// 版本字：`(major << 16) | minor` == `0x0001_0000`（`ERATW_KERNEL_ABI_VERSION`）。
pub const ABI_VERSION: u32 = ((ABI_MAJOR as u32) << 16) | (ABI_MINOR as u32);
/// 版本字符串（`eratw_kernel_abi_version_string` 的返回内容）。
pub const ABI_VERSION_STRING: &str = "1.0\0";

// ---------------------------------------------------------------------------
// M0 op tag（`OP_*`）
// ---------------------------------------------------------------------------

/// `OP_LOAD_ARTIFACT`：`{ erbc: Text, meta: Text, stmt_idx: Text }` → `REPLY_LOAD`。
pub const OP_LOAD_ARTIFACT: u32 = 1;
/// `OP_CALL_FUNCTION`：`{ name: Text, max_instructions: u64, now_ms: u64 }` → `REPLY_STEP`。
pub const OP_CALL_FUNCTION: u32 = 2;
/// `OP_STEP`：`{ max_instructions: u64, now_ms: u64 }` → `REPLY_STEP`。
pub const OP_STEP: u32 = 3;
/// `OP_GET_CONSOLE`：`{ since_seq: u64 }` → `REPLY_CONSOLE`。
pub const OP_GET_CONSOLE: u32 = 4;
/// `OP_SET_HEAP_LIMIT`：`{ bytes: u64 }` → `REPLY_EMPTY`。
pub const OP_SET_HEAP_LIMIT: u32 = 5;
/// `OP_STATS`：空载荷 → `REPLY_STATS`。
pub const OP_STATS: u32 = 6;

// ---------------------------------------------------------------------------
// M0 回复 tag（`REPLY_*`）
// ---------------------------------------------------------------------------

/// `REPLY_EMPTY`：空载荷（`OP_SET_HEAP_LIMIT` 的回复，也用于 `drain` 信封的 `reply_tag`）。
pub const REPLY_EMPTY: u32 = 0;
/// `REPLY_LOAD`：`LoadReply { program_id: u64 }`。
pub const REPLY_LOAD: u32 = 1;
/// `REPLY_STEP`：`StepReport`（26 字节）。
pub const REPLY_STEP: u32 = 2;
/// `REPLY_CONSOLE`：`ConsoleDelta`。
pub const REPLY_CONSOLE: u32 = 3;
/// `REPLY_STATS`：`KernelStats`（170 字节）。
pub const REPLY_STATS: u32 = 4;
