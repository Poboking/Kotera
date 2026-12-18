//! 状态码（与 `eratw_kernel.h` 的 `ERATW_STATUS_*` 一值一号）与 wire 解码错误。
//!
//! 状态码是 [`i32`]（合同 §2.5.2 `enum`）；wire 解码错误 [`WireError`] 只描述
//! 字节流层面的问题，[`WireError::status_code`] 给出调用方默认映射到的状态码。

use core::fmt;

/// 成功。
pub const STATUS_OK: i32 = 0;
/// 空指针 / 越界 / 长度或载荷解码错。
pub const STATUS_INVALID_ARG: i32 = 1;
/// 信封 `abi_major` 不匹配当前实现。
pub const STATUS_BAD_ABI: i32 = 2;
/// 句柄无效（magic/指针校验失败）。
pub const STATUS_INVALID_HANDLE: i32 = 3;
/// 同线程重入同一句柄。
pub const STATUS_REENTRANT: i32 = 4;
/// 尚未 `OP_LOAD_ARTIFACT` 等前置状态不满足。
pub const STATUS_NOT_OPEN: i32 = 5;
/// 产物/装载拒收；细节见 `last_error`。
pub const STATUS_LOAD_ERROR: i32 = 6;
/// 脚本 Code/Exec 错（已记控制台后）；M0 不产生。
pub const STATUS_SCRIPT_ERROR: i32 = 7;
/// 会话 OOM 并 Poisoned。
pub const STATUS_OOM: i32 = 8;
/// 会话已 Poisoned（OOM 之后除 `OP_STATS`/`last_error`/`close` 外的调用）。
pub const STATUS_POISONED: i32 = 9;
/// 当前 step 在检查点被 abort 标志终止。
pub const STATUS_ABORTED: i32 = 10;
/// `catch_unwind` 兜底；细节见 `last_error`。
pub const STATUS_PANIC: i32 = 11;

/// 与 `eratw_kernel.h` 同名宏一致的别名：`ERATW_STATUS_OK == STATUS_OK`。
pub const ERATW_STATUS_OK: i32 = STATUS_OK;
/// 见 [`STATUS_INVALID_ARG`]。
pub const ERATW_STATUS_INVALID_ARG: i32 = STATUS_INVALID_ARG;
/// 见 [`STATUS_BAD_ABI`]。
pub const ERATW_STATUS_BAD_ABI: i32 = STATUS_BAD_ABI;
/// 见 [`STATUS_INVALID_HANDLE`]。
pub const ERATW_STATUS_INVALID_HANDLE: i32 = STATUS_INVALID_HANDLE;
/// 见 [`STATUS_REENTRANT`]。
pub const ERATW_STATUS_REENTRANT: i32 = STATUS_REENTRANT;
/// 见 [`STATUS_NOT_OPEN`]。
pub const ERATW_STATUS_NOT_OPEN: i32 = STATUS_NOT_OPEN;
/// 见 [`STATUS_LOAD_ERROR`]。
pub const ERATW_STATUS_LOAD_ERROR: i32 = STATUS_LOAD_ERROR;
/// 见 [`STATUS_SCRIPT_ERROR`]。
pub const ERATW_STATUS_SCRIPT_ERROR: i32 = STATUS_SCRIPT_ERROR;
/// 见 [`STATUS_OOM`]。
pub const ERATW_STATUS_OOM: i32 = STATUS_OOM;
/// 见 [`STATUS_POISONED`]。
pub const ERATW_STATUS_POISONED: i32 = STATUS_POISONED;
/// 见 [`STATUS_ABORTED`]。
pub const ERATW_STATUS_ABORTED: i32 = STATUS_ABORTED;
/// 见 [`STATUS_PANIC`]。
pub const ERATW_STATUS_PANIC: i32 = STATUS_PANIC;

/// 状态码的符号名（稳定文本，供 `last_error` / 诊断日志）；未知码给 `"ERATW_STATUS_UNKNOWN"`。
///
/// 名字与 `eratw_kernel.h` 的枚举行一致（`ERATW_STATUS_OK` … `ERATW_STATUS_PANIC`）。
pub fn status_name(code: i32) -> &'static str {
    match code {
        STATUS_OK => "ERATW_STATUS_OK",
        STATUS_INVALID_ARG => "ERATW_STATUS_INVALID_ARG",
        STATUS_BAD_ABI => "ERATW_STATUS_BAD_ABI",
        STATUS_INVALID_HANDLE => "ERATW_STATUS_INVALID_HANDLE",
        STATUS_REENTRANT => "ERATW_STATUS_REENTRANT",
        STATUS_NOT_OPEN => "ERATW_STATUS_NOT_OPEN",
        STATUS_LOAD_ERROR => "ERATW_STATUS_LOAD_ERROR",
        STATUS_SCRIPT_ERROR => "ERATW_STATUS_SCRIPT_ERROR",
        STATUS_OOM => "ERATW_STATUS_OOM",
        STATUS_POISONED => "ERATW_STATUS_POISONED",
        STATUS_ABORTED => "ERATW_STATUS_ABORTED",
        STATUS_PANIC => "ERATW_STATUS_PANIC",
        _ => "ERATW_STATUS_UNKNOWN",
    }
}

/// wire 编解码错误（小端字节流层面的全部失败形态）。
///
/// 所有变体都只描述「输入字节从哪一偏移起不合法」，不带业务语义；
/// 默认状态映射见 [`WireError::status_code`]。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[non_exhaustive]
pub enum WireError {
    /// 固定长度读取时缓冲区提前结束：`at` 起 `need` 字节，只剩 `have` 字节。
    Truncated {
        /// 出错时读取游标（字节偏移）。
        at: usize,
        /// 这次读取需要的字节数。
        need: usize,
        /// 实际剩余字节数。
        have: usize,
    },
    /// 长度前缀声明的字节数超过缓冲区剩余字节（`at` 为长度字段自身的偏移）。
    ///
    /// 用于 `Text`（`units_len × 2`）、`Bytes`、信封的 `payload_len` / `reply_len`、
    /// 事件 `ev_len`：解码端在分配之前先做此检查，不被恶意长度拖入大分配。
    LengthOverflow {
        /// 长度字段的字节偏移。
        at: usize,
        /// 长度字段声明的字节数（`Text` 已乘 2）。
        declared: u64,
        /// 长度字段之后实际剩余字节数。
        available: u64,
    },
    /// 一个完整结构解码完后仍有未消费字节：`at` 为第一个多余字节，`extra` 为多余字节数。
    TrailingBytes {
        /// 第一个多余字节的偏移。
        at: usize,
        /// 多余字节数。
        extra: usize,
    },
    /// 请求信封 `abi_major` 与当前实现不匹配（`abi_minor` 只做记录，不参与拒绝）。
    AbiMismatch {
        /// 信封携带的 major。
        got_major: u16,
        /// 信封携带的 minor。
        got_minor: u16,
        /// 当前实现的 major。
        expected_major: u16,
        /// 当前实现的 minor。
        expected_minor: u16,
    },
    /// 枚举/标签字段出现 M0 未定义的值（`field` 为稳定字段名，`value` 为读到的值）。
    InvalidTag {
        /// 稳定字段名（例如 `"StepReport.yield_kind"`、`"reply_tag"`）。
        field: &'static str,
        /// 读到的原始值。
        value: u32,
    },
    /// 命令 `op` 不在 M0 tag 表里。
    UnknownOp {
        /// 读到的 op 值。
        op: u32,
    },
    /// 编码时字段长度超过 wire 上限（`u32` 计数/长度）。
    EncodeTooLong {
        /// 稳定字段名（例如 `"text.units"`）。
        field: &'static str,
        /// 试图编码的长度。
        len: usize,
        /// 该字段能表示的最大长度。
        max: usize,
    },
}

impl WireError {
    /// 默认映射到 `eratw_kernel.h` 状态码：ABI 不匹配 → [`STATUS_BAD_ABI`]，其余 → [`STATUS_INVALID_ARG`]。
    pub fn status_code(&self) -> i32 {
        match self {
            WireError::AbiMismatch { .. } => STATUS_BAD_ABI,
            _ => STATUS_INVALID_ARG,
        }
    }
}

impl fmt::Display for WireError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            WireError::Truncated { at, need, have } => {
                write!(f, "wire: truncated at {at} (need {need}, have {have})")
            }
            WireError::LengthOverflow { at, declared, available } => {
                write!(f, "wire: length overflow at {at} (declared {declared}, available {available})")
            }
            WireError::TrailingBytes { at, extra } => {
                write!(f, "wire: trailing bytes at {at} (extra {extra})")
            }
            WireError::AbiMismatch { got_major, got_minor, expected_major, expected_minor } => {
                write!(
                    f,
                    "wire: abi mismatch (got {got_major}.{got_minor}, want {expected_major}.{expected_minor})"
                )
            }
            WireError::InvalidTag { field, value } => {
                write!(f, "wire: invalid tag {value} for {field}")
            }
            WireError::UnknownOp { op } => write!(f, "wire: unknown op {op}"),
            WireError::EncodeTooLong { field, len, max } => {
                write!(f, "wire: field {field} too long to encode (len {len}, max {max})")
            }
        }
    }
}

impl std::error::Error for WireError {}
