//! Pure (context-free) expression builtins for the Rust VM kernel.
//!
//! Dispatch names and argument signatures come from the generated
//! `eratw-vm-tables` registry; handlers are grouped under [`pure`].
#![forbid(unsafe_code)]

pub mod pure;

pub use pure::{
    builtin_row, check_arity, handler_group, invoke_named, invoke_pure, resolve_id,
    supported_ids, table_coverage, PureGroup, PureInvokeError,
};
