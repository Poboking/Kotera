//! UTF-16 code-unit 基础操作：长度、切片、比较、码点步进。
//!
//! 对齐 `LangCodec.strlen` / `LangCodec.subString` 与 Kotlin `String.length` /
//! `substring` / `compareTo`：下标与长度一律按 UTF-16 code unit。
//! 一个孤立代理项（lone surrogate）按单个 unit 计，`codePointAt` 返回该 unit 本身。

use core::cmp::Ordering;

/// `LangCodec.strlen` / Kotlin `String.length`：UTF-16 code unit 数。
#[inline]
pub fn len_units(units: &[u16]) -> usize {
    units.len()
}

/// Kotlin `String.substring(start, end)` 的切片版。越界/冲突时 panic（对齐 JVM
/// `StringIndexOutOfBoundsException` 的语义：调用方不传非法区间）。
pub fn substring_units(units: &[u16], start: usize, end: usize) -> &[u16] {
    assert!(start <= end, "substring start {start} > end {end}");
    assert!(end <= units.len(), "substring end {end} > length {}", units.len());
    &units[start..end]
}

/// Kotlin `String.compareTo`：按 UTF-16 code unit 字典序比较。
pub fn compare_units(a: &[u16], b: &[u16]) -> Ordering {
    a.cmp(b)
}

#[inline]
pub fn is_high_surrogate(u: u16) -> bool {
    (0xD800..=0xDBFF).contains(&u)
}

#[inline]
pub fn is_low_surrogate(u: u16) -> bool {
    (0xDC00..=0xDFFF).contains(&u)
}

/// Kotlin `String.codePointAt(index)`：成对代理项合成补充码点，否则返回该 unit。
/// 越界时 panic（对齐 Kotlin/JVM 行为）。
pub fn code_point_at(units: &[u16], index: usize) -> i32 {
    let high = units[index];
    if is_high_surrogate(high) && index + 1 < units.len() {
        let low = units[index + 1];
        if is_low_surrogate(low) {
            return 0x10000 + (((high - 0xD800) as i32) << 10) + (low - 0xDC00) as i32;
        }
    }
    high as i32
}

/// Kotlin `String.codePointBefore(index)`：index 必须是 1..=len。
/// 返回 (码点, 该码点在 units 里的起始下标)。
pub fn code_point_before(units: &[u16], index: usize) -> (i32, usize) {
    assert!(index >= 1 && index <= units.len(), "code_point_before index {index} out of 1..={}", units.len());
    let last = units[index - 1];
    if is_low_surrogate(last) && index >= 2 {
        let prev = units[index - 2];
        if is_high_surrogate(prev) {
            let cp = 0x10000 + (((prev - 0xD800) as i32) << 10) + (last - 0xDC00) as i32;
            return (cp, index - 2);
        }
    }
    (last as i32, index - 1)
}

/// Kotlin `Character.charCount(cp)`：补充码点占 2 个 UTF-16 unit，其余 1 个。
#[inline]
pub fn char_count(cp: i32) -> usize {
    if cp >= 0x10000 {
        2
    } else {
        1
    }
}

/// 从 `start` 起步进码点序列，产出 (码点, 单元长度)。
pub fn next_code_point(units: &[u16], start: usize) -> (i32, usize) {
    let cp = code_point_at(units, start);
    (cp, char_count(cp))
}

/// `[begin, end)` 区间内的码点数（对照 `LenCodePoints` 一类的 codePointCount）。
pub fn code_point_count(units: &[u16], begin: usize, end: usize) -> usize {
    let slice = substring_units(units, begin, end);
    let mut i = 0;
    let mut n = 0;
    while i < slice.len() {
        let cp = code_point_at(slice, i);
        i += char_count(cp);
        n += 1;
    }
    n
}

/// UTF-16 code unit 序列的轻量视图（Copy，不拥有数据）。
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Hash)]
pub struct Units<'a>(pub &'a [u16]);

impl<'a> Units<'a> {
    #[inline]
    pub fn new(u: &'a [u16]) -> Self {
        Units(u)
    }

    #[inline]
    pub fn as_slice(self) -> &'a [u16] {
        self.0
    }

    #[inline]
    pub fn len(self) -> usize {
        self.0.len()
    }

    #[inline]
    pub fn is_empty(self) -> bool {
        self.0.is_empty()
    }

    #[inline]
    pub fn get(self, index: usize) -> Option<u16> {
        self.0.get(index).copied()
    }

    /// 切片（越界 panic，对齐 Kotlin substring）。
    #[inline]
    pub fn substring(self, start: usize, end: usize) -> Units<'a> {
        Units(substring_units(self.0, start, end))
    }

    #[inline]
    pub fn compare(self, other: Units<'_>) -> Ordering {
        compare_units(self.0, other.0)
    }

    #[inline]
    pub fn code_point_at(self, index: usize) -> i32 {
        code_point_at(self.0, index)
    }

    #[inline]
    pub fn code_point_count(self) -> usize {
        code_point_count(self.0, 0, self.0.len())
    }

    #[inline]
    pub fn upper(self) -> Vec<u16> {
        crate::case::upper_units(self.0)
    }

    #[inline]
    pub fn lower(self) -> Vec<u16> {
        crate::case::lower_units(self.0)
    }

    #[inline]
    pub fn trim(self) -> Units<'a> {
        Units(crate::trim::trim_units(self.0))
    }

    #[inline]
    pub fn trim_start(self) -> Units<'a> {
        Units(crate::trim::trim_start_units(self.0))
    }

    #[inline]
    pub fn trim_end(self) -> Units<'a> {
        Units(crate::trim::trim_end_units(self.0))
    }

    /// `CellWidth.of`：显示列宽（不含 TAB 展开）。
    #[inline]
    pub fn cell_width(self) -> usize {
        crate::width::cell_of(self.0)
    }

    /// `CellWidth.displayCells`：显示列宽（TAB=8，补充码点=4）。
    #[inline]
    pub fn display_cells(self) -> usize {
        crate::width::display_cells(self.0)
    }
}
