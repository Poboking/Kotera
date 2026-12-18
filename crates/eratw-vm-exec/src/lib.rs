//! eratw-vm-exec —— M0 内核执行器（`KernelExec` 状态机、250 槽派发、M0 语句/表达式子集）。
//!
//! 所有权归属 WAVE-18 lane `k0-exec`；冻结面见 `docs/CONTRACT-RUST-KERNEL.md` §2.4/§4.3。
//! 单线程设计：`KernelExec` 不实现 `Sync` 共享（内部仅 `abort_flag` 是原子，供宿主跨线程置位）。
#![forbid(unsafe_code)]

mod call;
mod data;
mod dispatch;
mod error;
mod expr;
mod flow;
pub mod ledger;
mod real_format;
mod source;
mod vm;

pub use error::CallError;
pub use ledger::{ledger, ledger_summary, ledger_tsv, Coverage, LedgerRow, LedgerSummary};
pub use real_format::{format_real, format_real_units};
pub use source::{
    CallExprRec, ExprIdx, ExprRec, FnId, Form, FormIdx, FormPiece, FlatImage, FlatStmtSource,
    FuncMeta, ProgramBuilder, Site, StmtIdx, VarRef, NO_DST, NO_EXPR,
};
pub use vm::{
    Awaiting, ConsoleChunk, ConsoleDelta, ExecConfig, ExecStats, ExtendedYield, KernelExec,
    OomReport, PrintKind, StepOutcome, YieldKind, MAX_CALL_DEPTH,
};

/// 公开的 opcode 常量（测试与上层适配器使用）。
pub use source::{
    COP_ADD, COP_DIV, COP_MUL, COP_SUB, EXPR_ADD, EXPR_AND, EXPR_ARG_INT, EXPR_ARG_STR,
    EXPR_BIT_AND, EXPR_BIT_NOT, EXPR_BIT_OR, EXPR_BIT_XOR, EXPR_DIV, EXPR_EQ, EXPR_FLOAT,
    EXPR_FUNC_CALL, EXPR_GE, EXPR_GLOBAL_INT, EXPR_GLOBAL_STR, EXPR_GT, EXPR_INT, EXPR_LE, EXPR_LOCAL_INT,
    EXPR_LOCAL_STR, EXPR_LT, EXPR_MOD, EXPR_MUL, EXPR_NAND, EXPR_NE, EXPR_NEG, EXPR_NOR,
    EXPR_NOT, EXPR_OR, EXPR_SAFE_ADD, EXPR_SAFE_DIV, EXPR_SAFE_MOD, EXPR_SAFE_MUL, EXPR_SAFE_NEG,
    EXPR_SAFE_SUB, EXPR_SHL, EXPR_SHR, EXPR_STR, EXPR_STR_ADD, EXPR_STR_MUL, EXPR_SUB,
    EXPR_SYSTEM_COUNT, EXPR_TERNARY, EXPR_XOR, OP_ADD_ASSIGN, OP_ASSIGN, OP_BRANCH, OP_BREAK, OP_CALL,
    OP_CALLFORM, OP_CONTINUE, OP_COUNT, OP_DATA, OP_DATALIST, OP_DIV_ASSIGN, OP_DO, OP_FOR, OP_GOTO,
    OP_JUMP, OP_JUMP_IF_FALSE, OP_LOOP, OP_MUL_ASSIGN, OP_NEXT, OP_NOP, OP_PRINT, OP_PRINTFORM,
    OP_PRINTV, OP_RESETDATA, OP_RESTART, OP_RETURN, OP_STRDATA, OP_SUB_ASSIGN, OP_SWITCH,
    OP_WAIT_INPUT, OP_WAIT_TIME, OP_WEND, OP_WHILE, SITE_ASSIGN, SITE_BREAK, SITE_CALL, SITE_CALLFORM,
    SITE_CONTINUE, SITE_COMPOUND, SITE_DATA, SITE_DATAFORM, SITE_DATALIST, SITE_DO, SITE_ENDLIST,
    SITE_GOTO, SITE_JUMP, SITE_JUMP_IF_FALSE, SITE_LOOP, SITE_NONE, SITE_PRINT, SITE_PRINTFORM,
    SITE_PRINTV, SITE_RESETDATA, SITE_RESTART, SITE_RETURN, SITE_STRDATA,
    SWITCH_ELSE, SWITCH_EQ_INT, SWITCH_EQ_STR, SWITCH_RANGE_INT,
    VAR_ARG_INT, VAR_ARG_STR, VAR_GLOBAL_INT, VAR_GLOBAL_STR, VAR_LOCAL_INT, VAR_LOCAL_STR,
    VAR_SYSTEM_COUNT,
};
