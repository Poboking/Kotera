//! `eratw-vm-text` — eratw VM 文本面（UTF-16 code unit 语义）。
//!
//! 语义权威（Kotlin/JVM）：
//! - `core-vm/src/commonMain/kotlin/com/eratw/port/core/host/CellWidth.kt`（列宽）
//! - `core-vm/src/commonMain/kotlin/com/eratw/port/core/host/TextCase.kt`（大小写）
//! - `core-vm/src/commonMain/kotlin/com/eratw/port/core/host/PortNumberFormat.kt`（数字格式化）
//! - `core-vm/src/commonMain/kotlin/com/eratw/port/core/vm/PureMethods.kt`（字符串/数值转换）
//!
//! 所有字符串接口只吃 `&[u16]`（UTF-16 code units），不暴露 UTF-8 索引路径。
//! 大小写、列宽、编码映射表从 `fixtures/kernel-vectors/text-rng/` 导出的向量内嵌
//! （由 `gen/TextOracle.java` 从 Kotlin/JVM 活代码生成），禁止用 Rust `char::to_uppercase`
//! 近似顶替（Rust 与 JDK 的 case mapping 版本不同，逐位不等）。

pub mod case;
pub mod cp932;
pub mod dotnet_format;
pub mod number;
pub mod tostr;
pub mod trim;
pub mod units;
pub mod width;

pub use case::{lower_units, upper_units};
pub use dotnet_format::{format_dotnet, DotNetFormatError};
pub use tostr::{
    moneystr, moneystr_args, tostr, tostr_args, TextArg, TostrError,
};
pub use trim::{trim_end_units, trim_start_units, trim_units};
pub use units::{
    char_count, code_point_at, code_point_before, compare_units, len_units, substring_units,
    Units,
};
pub use width::{
    cell_of, display_cells, display_code_point, is_full_width, is_half_width, of_code_point,
};
