//! Kotlin `String.trim()` / `trimStart()` / `trimEnd()` 的 UTF-16 语义。
//!
//! Kotlin/JVM 的 `Char.isWhitespace()` = `Character.isWhitespace(c) || Character.isSpaceChar(c)`，
//! 覆集约 25 个码点，全部在 BMP（不会出现代理对）。从 JDK17 导出的区间表见
//! `fixtures/kernel-vectors/text-rng/whitespace_ranges.tsv`（每行 `lo\thi` 十六进制）。
//! 注意与 `PortChars.isWhitespace` 的差异（后者把 NBSP/NNBSP 等特殊空格排除在
//! 空格判定外）——那是 `PortNumberFormat.isSpaceSeparator` 的独立语义，不在此处混用。

use std::sync::OnceLock;

const WS_TSV: &str = include_str!("../../../fixtures/kernel-vectors/text-rng/whitespace_ranges.tsv");

fn ranges() -> &'static [(u16, u16)] {
    static R: OnceLock<Vec<(u16, u16)>> = OnceLock::new();
    R.get_or_init(|| {
        WS_TSV
            .lines()
            .filter(|l| !l.trim().is_empty() && !l.starts_with('#'))
            .map(|l| {
                let mut c = l.split('\t');
                let lo = u16::from_str_radix(c.next().expect("ws lo"), 16).expect("ws lo hex");
                let hi = u16::from_str_radix(c.next().expect("ws hi"), 16).expect("ws hi hex");
                assert!(lo <= hi, "ws range lo>hi: {l}");
                (lo, hi)
            })
            .collect::<Vec<_>>()
    })
    .as_slice()
}

/// JDK `Character.isWhitespace(c) || Character.isSpaceChar(c)`，按导出的单元区间查。
pub fn is_whitespace_unit(u: u16) -> bool {
    ranges().iter().any(|&(lo, hi)| u >= lo && u <= hi)
}

/// Kotlin `String.trimStart()`。
pub fn trim_start_units(units: &[u16]) -> &[u16] {
    let mut i = 0;
    while i < units.len() && is_whitespace_unit(units[i]) {
        i += 1;
    }
    &units[i..]
}

/// Kotlin `String.trimEnd()`。
pub fn trim_end_units(units: &[u16]) -> &[u16] {
    let mut end = units.len();
    while end > 0 && is_whitespace_unit(units[end - 1]) {
        end -= 1;
    }
    &units[..end]
}

/// Kotlin `String.trim()`。
pub fn trim_units(units: &[u16]) -> &[u16] {
    let start = units
        .iter()
        .position(|&u| !is_whitespace_unit(u))
        .unwrap_or(units.len());
    let mut end = units.len();
    while end > start && is_whitespace_unit(units[end - 1]) {
        end -= 1;
    }
    &units[start..end]
}

/// 表内区间（测试用）。
pub fn whitespace_range_table() -> &'static [(u16, u16)] {
    ranges()
}
