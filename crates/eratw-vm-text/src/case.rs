//! 大小写（Kotlin `String.uppercase()/lowercase()`，即 JDK `Locale.ROOT` 全映射）。
//!
//! 逐码点映射表来自 `fixtures/kernel-vectors/text-rng/case_table.tsv`（由
//! `gen/TextOracle.java` 从 JDK17 `toUpperCase(Locale.ROOT)` / `toLowerCase(Locale.ROOT)`
//! 扫描 0..=0x10FFFF 导出，只收"结果 != 输入"的行，支持一对多，例如 ß→SS、İ→i+0307）。
//! 表里没有的码点恒等输出（孤立代理项原样保留）。
//!
//! `lowercase()` 的 `Final_Sigma` 上下文规则：JDK `ConditionalSpecialCasing.java:193-222`
//! 用 `BreakIterator` 判词边界；这里按 Unicode Final_Sigma 条件实现
//! （前一个 cased 且后一个非 cased，中间跳过 case-ignorable）。

use crate::units::{char_count, code_point_at, code_point_before};
use std::sync::OnceLock;

const CASE_TSV: &str = include_str!("../../../fixtures/kernel-vectors/text-rng/case_table.tsv");

pub const GREEK_CAPITAL_SIGMA: i32 = 0x03A3;
pub const GREEK_SMALL_SIGMA: u16 = 0x03C3;
pub const GREEK_SMALL_FINAL_SIGMA: u16 = 0x03C2;

struct CaseData {
    lower: Vec<(u32, Box<[u16]>)>,
    upper: Vec<(u32, Box<[u16]>)>,
}

fn table() -> &'static CaseData {
    static T: OnceLock<CaseData> = OnceLock::new();
    T.get_or_init(load)
}

fn load() -> CaseData {
    let mut lower = Vec::new();
    let mut upper = Vec::new();
    for line in CASE_TSV.lines() {
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        let mut cols = line.split('\t');
        let kind = cols.next().expect("case row kind");
        let cp = u32::from_str_radix(cols.next().expect("case row cp"), 16).expect("case cp hex");
        let units = parse_units_hex(cols.next().expect("case row units"));
        let row = (cp, units);
        match kind {
            "L" => lower.push(row),
            "U" => upper.push(row),
            other => panic!("unknown case row kind {other}"),
        }
    }
    lower.sort_by_key(|r| r.0);
    upper.sort_by_key(|r| r.0);
    for w in lower.windows(2) {
        assert_ne!(w[0].0, w[1].0, "duplicate lower row for U+{:04X}", w[0].0);
    }
    for w in upper.windows(2) {
        assert_ne!(w[0].0, w[1].0, "duplicate upper row for U+{:04X}", w[0].0);
    }
    CaseData { lower, upper }
}

fn parse_units_hex(hex: &str) -> Box<[u16]> {
    assert!(hex.len() % 4 == 0, "unit hex length must be multiple of 4: {hex}");
    (0..hex.len())
        .step_by(4)
        .map(|i| u16::from_str_radix(&hex[i..i + 4], 16).expect("unit hex"))
        .collect()
}

fn lookup(map: &[(u32, Box<[u16]>)], cp: u32) -> Option<&[u16]> {
    map.binary_search_by_key(&cp, |r| r.0).ok().map(|i| &*map[i].1)
}

/// Kotlin `String.uppercase()`（Locale.ROOT）。
pub fn upper_units(units: &[u16]) -> Vec<u16> {
    let t = table();
    let mut out = Vec::with_capacity(units.len());
    let mut i = 0;
    while i < units.len() {
        let cp = code_point_at(units, i);
        let n = char_count(cp);
        match lookup(&t.upper, cp as u32) {
            Some(mapped) => out.extend_from_slice(mapped),
            None => out.extend_from_slice(&units[i..i + n]),
        }
        i += n;
    }
    out
}

/// Kotlin `String.lowercase()`（Locale.ROOT），含 Final_Sigma 上下文规则。
pub fn lower_units(units: &[u16]) -> Vec<u16> {
    let t = table();
    let mut out = Vec::with_capacity(units.len());
    let mut i = 0;
    while i < units.len() {
        let cp = code_point_at(units, i);
        let n = char_count(cp);
        if cp == GREEK_CAPITAL_SIGMA {
            let sigma = if is_final_sigma(units, i, n) {
                GREEK_SMALL_FINAL_SIGMA
            } else {
                GREEK_SMALL_SIGMA
            };
            out.push(sigma);
        } else {
            match lookup(&t.lower, cp as u32) {
                Some(mapped) => out.extend_from_slice(mapped),
                None => out.extend_from_slice(&units[i..i + n]),
            }
        }
        i += n;
    }
    out
}

/// Unicode Final_Sigma：位于 `idx..idx+n` 的 'Σ'。
fn is_final_sigma(units: &[u16], idx: usize, n: usize) -> bool {
    // 前一个非 case-ignorable 码点是否 cased。
    let mut j = idx;
    let mut preceded_cased = false;
    while j > 0 {
        let (cp, start) = code_point_before(units, j);
        if is_case_ignorable(cp) {
            j = start;
            continue;
        }
        preceded_cased = is_cased(cp);
        break;
    }
    if !preceded_cased {
        return false;
    }
    // 后一个非 case-ignorable 码点是否 cased（遇尽头视为非 cased）。
    let mut k = idx + n;
    while k < units.len() {
        let cp = code_point_at(units, k);
        if is_case_ignorable(cp) {
            k += char_count(cp);
            continue;
        }
        return !is_cased(cp);
    }
    true
}

/// JDK `ConditionalSpecialCasing.isCased`（:363-402）：General_Category 为
/// Lu/Ll/Lt 或 JDK 显式列出的 Other_Uppercase/Lowercase 区间。
/// 这里用「在 case_table.tsv 里两侧任一有映射」近似 Lu/Ll/Lt（有大小写映射的
/// 字母必然属于这三类；少数无映射的 Lu/Ll 字符按非 cased 处理，已在报告中记
/// 为近似），并补上 JDK 显式区间。
fn is_cased(cp: i32) -> bool {
    let c = cp as u32;
    if table()
        .lower
        .binary_search_by_key(&c, |r| r.0)
        .is_ok()
        || table().upper.binary_search_by_key(&c, |r| r.0).is_ok()
    {
        return true;
    }
    matches!(
        c,
        0x02B0..=0x02B8
            | 0x02C0..=0x02C1
            | 0x02E0..=0x02E4
            | 0x0345
            | 0x037A
            | 0x1D2C..=0x1D61
            | 0x2160..=0x217F
            | 0x24B6..=0x24E9
    )
}

/// Unicode Case_Ignorable 的近似集合（Mn/Me/Cf/Lm/Sk + 0027/00AD/2019/变体选择符）。
/// JDK 用 BreakIterator 判词边界；本近似覆盖常见的组合记号、变体选择符、格式字符、
/// 修饰字母、撇号，已在报告中说明与 JDK 的差异范围。
fn is_case_ignorable(cp: i32) -> bool {
    let c = cp as u32;
    matches!(
        c,
        0x0027
            | 0x00AD
            | 0x2019
            | 0x0300..=0x036F
            | 0x1AB0..=0x1AFF
            | 0x1DC0..=0x1DFF
            | 0x20D0..=0x20FF
            | 0xFE20..=0xFE2F
            | 0x200B..=0x200F
            | 0x202A..=0x202E
            | 0x2060..=0x206F
            | 0xFEFF
            | 0x02B0..=0x02C1
            | 0x02E0..=0x02E4
            | 0xFE00..=0xFE0F
            | 0xE0100..=0xE01EF
    )
}

/// 表内行数（测试用）。
pub fn case_rows() -> (usize, usize) {
    let t = table();
    (t.lower.len(), t.upper.len())
}
