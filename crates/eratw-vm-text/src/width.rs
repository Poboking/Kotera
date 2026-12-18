//! 列宽：逐函数复刻 `CellWidth.kt`（core-vm commonMain host）。
//!
//! 语义（C# 锚 `CellWidth.kt`）：
//! - `ofCodePoint(cp)`: 全角 2，半角 1（:138）
//! - `displayCodePoint(cp)`: TAB=8、补充码点=4，其余同 ofCodePoint（:156-160）
//! - `of(units)` / `displayCells(units)` 逐码点累加（:169-194）
//! - `isHalfWidth(cp)` 的区间见 `CellWidth.kt:852-862`：0x0000..=0x001F、
//!   0x0020..=0x007E、0x007F、0x0080、0x00A5、0x203E、0xFF61..=0xFF9F；
//!   其余全是全角。
//!
//! 补充码点（代理对）在 `of` 里按一个码点计 2 列；孤立代理项经 `codePointAt` 返回
//! 该 unit 本身，按全角 2 列计。

use crate::units::{char_count, code_point_at};

pub const HALF: usize = 1;
pub const FULL: usize = 2;
pub const TAB_CELLS: usize = 8;

#[inline]
pub fn is_half_width(cp: i32) -> bool {
    matches!(cp, 0x0020..=0x007E)
        || matches!(cp, 0xFF61..=0xFF9F)
        || matches!(cp, 0x0000..=0x001F)
        || cp == 0x007F
        || cp == 0x0080
        || cp == 0x00A5
        || cp == 0x203E
}

#[inline]
pub fn is_full_width(cp: i32) -> bool {
    !is_half_width(cp)
}

/// `CellWidth.ofCodePoint`。
#[inline]
pub fn of_code_point(cp: i32) -> usize {
    if is_full_width(cp) {
        FULL
    } else {
        HALF
    }
}

/// `CellWidth.displayCodePoint`。
#[inline]
pub fn display_code_point(cp: i32) -> usize {
    if cp == 0x09 {
        TAB_CELLS
    } else if cp > 0xFFFF {
        2 * FULL
    } else {
        of_code_point(cp)
    }
}

/// `CellWidth.of(units)`。
pub fn cell_of(units: &[u16]) -> usize {
    let mut total = 0;
    let mut i = 0;
    while i < units.len() {
        let cp = code_point_at(units, i);
        total += of_code_point(cp);
        i += char_count(cp);
    }
    total
}

/// `CellWidth.displayCells(units)`。
pub fn display_cells(units: &[u16]) -> usize {
    let mut total = 0;
    let mut i = 0;
    while i < units.len() {
        let cp = code_point_at(units, i);
        total += display_code_point(cp);
        i += char_count(cp);
    }
    total
}
