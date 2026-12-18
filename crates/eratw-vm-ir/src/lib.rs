//! `eratw-vm-ir`：内核装载面（K0 / M0）。
//!
//! - erbc v1/v2 只读容器校验与段读取（`container`，判据同 Kotlin `ErbcFormat.kt`
//!   与 erbcc-rs 解码器）；
//! - `ProgramStrings`：段 0 UTF-8 串池 → UTF-16 扁平 arena；
//! - `StmtIdx`：`program.stmt.idx` 侧车（ERSTMT01 v1/v2，偏移/recordBytes/CRC32）；
//! - `BootMeta`：`program.meta` text v3 严格表解码（未知段拒绝）；
//! - `ProgramImage`：四件套只读句柄（函数表/指令流/常量/行号/按块解语句）；
//! - `Block` + `FlatStmt` + `FlatStmtSource`：块内扁平 SoA，`FlatStmt` 为 `Copy`
//!   小记录，pc 恒为全局 32 位语句下标；
//! - `BlockWindow`：按 `max_blocks` 的 LRU 块窗 + `WindowBudget` 预算门（逐出/重建）。
//!
//! M0 边界（写进交付报告的欠账）：`Block.ops` 的 OpCode 槽位表（k3-tables 导出）
//! 与 `Block.nodes` 表达式 arena 物化留待后续接线；语句池解码按块进行，整程序
//! 语义校验（`validate_stmt_refs`）在 M1 对接 `exec` 时补。

#![forbid(unsafe_code)]

pub mod block;
pub mod builder;
pub mod container;
pub mod error;
mod fxhash;
mod image;
mod java_unicode_upper;
pub mod meta;
mod pipeline;
pub mod program;
pub mod stmtidx;
pub mod strings;
mod timing;
mod types;
pub mod window;

pub use block::{
    arg_body_kind, body_kind, jump_kind, Block, ExprRec, FlatStmt, FlatStmtSource, JumpEntry,
    StmtPc, WindowBudget, NO_TARGET,
};
pub use builder::BlockBuilder;
pub use error::{LoadError, Lookup};
pub use image::{
    FuncId, FuncMeta, LoadOptions, ProgramImage, ProgramStats, StmtSummary, BLOCK_STMTS,
    DEFAULT_MAX_BLOCKS,
};
pub use meta::{
    BootMeta, DimParseConfig, FunctionMeta, GlobalDim, LabelSet, LoadWarning, PrivateDim,
    PrivateDimSpec,
};
pub use stmtidx::StmtIdx;
pub use strings::ProgramStrings;
pub use window::BlockWindow;

/// 展开到 FFI/exec 的 `StmtIdx` 别名：全局 32 位语句下标（pc）。
pub type StmtIndex = u32;
