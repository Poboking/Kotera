//! Shift-JIS / CP932（`windows-31j`）编解码状态机，逐字节对齐 JDK17。
//!
//! 方案（见 `docs`/POC F1–F8 结论）：
//! - **解码**：不依赖 `encoding_rs` 默认策略；自写 `ms932` 状态机 + 从 JDK 全量网格
//!   `cp932_decode_grid.tsv`（65,792 行：256 单字节 + 65,536 双字节）导出的双字节映射表。
//!   单字节规则：`0x00..=0x7F` 恒等、`0xA1..=0xDF` → `0xFF61 + (b - 0xA1)`；其余走双字节
//!   状态机：首字节为导出表里出现过的 lead 字节时，后跟一个可映射 trail 才产出字符；
//!   错误按 JDK REPLACE 的长度语义（1 或 2 字节）产出 U+FFFD，严格模式（REPORT）返回 Err。
//! - **编码**：`cp932_encode.tsv`（JDK `CharsetEncoder` REPORT 可编码码点全集）反查表；
//!   REPLACE 语义下每个不可映射码点（含孤立代理项、补充码点）输出一个 `0x3F`。
//!
//! 禁止用 `encoding_rs::SHIFT_JIS` 默认策略顶替：其 0x80/0xA0/0xFD-FF 及错误长度规则与
//! JDK `windows-31j` 不同（POC F1–F8 已对拍）。

use crate::units::{char_count, code_point_at};
use std::sync::OnceLock;

const DECODE_GRID: &str = include_str!("../../../fixtures/kernel-vectors/text-rng/cp932_decode_grid.tsv");
const ENCODE_TSV: &str = include_str!("../../../fixtures/kernel-vectors/text-rng/cp932_encode.tsv");

/// JDK REPLACE 的替代字符（`CharsetDecoder` 默认 replacement = "?"）。
pub const REPLACEMENT: u16 = 0x003F;
/// U+FFFD，解码 REPLACE 的错误占位。
pub const DECODE_REPLACEMENT: u16 = 0xFFFD;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum DecodeErrorKind {
    /// 结构非法：孤立 lead、lead+非法单字节、非法首字节（JDK REPORT 的 MALFORMED）。
    Malformed,
    /// 结构合法但无映射（JDK REPORT 的 UNMAPPABLE）。
    Unmappable,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct DecodeError {
    pub offset: usize,
    pub kind: DecodeErrorKind,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct EncodeError {
    /// 出错的 UTF-16 单元下标。
    pub offset: usize,
    /// 出错的码点（补充码点合成后的值；孤立代理项为其 unit）。
    pub code_point: i32,
}

struct DecodeTable {
    pair: Vec<(u16, u16)>,
    lead: [bool; 256],
}

struct EncodeTable {
    map: Vec<(u32, [u8; 2], u8)>,
}

fn decode_table() -> &'static DecodeTable {
    static T: OnceLock<DecodeTable> = OnceLock::new();
    T.get_or_init(load_decode)
}

fn encode_table() -> &'static EncodeTable {
    static T: OnceLock<EncodeTable> = OnceLock::new();
    T.get_or_init(load_encode)
}

fn load_decode() -> DecodeTable {
    let mut pair = Vec::new();
    let mut lead = [false; 256];
    for line in DECODE_GRID.lines() {
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        let mut cols = line.split('\t');
        let seq = cols.next().expect("grid seq");
        let units = cols.next().expect("grid units");
        let ok = cols.next().expect("grid ok");
        // 只有「双字节 + 单 UTF-16 单元 + strictOk=1」才是双字节映射行；
        // 如 "4142" → "00410042"（两字节各是一个单字节字符）要排除。
        if seq.len() == 4 && units.len() == 4 && ok == "1" {
            let b0 = u16::from_str_radix(&seq[0..2], 16).expect("grid b0");
            let b1 = u16::from_str_radix(&seq[2..4], 16).expect("grid b1");
            let unit = u16::from_str_radix(units, 16).expect("grid unit");
            // JDK 映射里首字节必然不在单字节可译区（否则就是两单字节）。
            if !(b0 <= 0x7F || (0xA1..=0xDF).contains(&b0)) {
                lead[b0 as usize] = true;
                pair.push(((b0 << 8) | b1, unit));
            }
        }
    }
    pair.sort_by_key(|r| r.0);
    pair.dedup_by_key(|r| r.0);
    assert!(pair.windows(2).all(|w| w[0].0 != w[1].0), "duplicate decode pair");
    DecodeTable { pair, lead }
}

fn load_encode() -> EncodeTable {
    let mut map = Vec::new();
    for line in ENCODE_TSV.lines() {
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        let mut cols = line.split('\t');
        let cp = u32::from_str_radix(cols.next().expect("enc cp"), 16).expect("enc cp hex");
        let hex = cols.next().expect("enc bytes");
        assert!(hex.len() == 2 || hex.len() == 4, "unexpected encode byte length: {hex}");
        let mut bytes = [0u8; 2];
        for (i, byte) in hex.as_bytes().chunks(2).enumerate() {
            bytes[i] = u8::from_str_radix(std::str::from_utf8(byte).unwrap(), 16).expect("enc byte");
        }
        map.push((cp, bytes, (hex.len() / 2) as u8));
    }
    map.sort_by_key(|r| r.0);
    map.dedup_by_key(|r| r.0);
    EncodeTable { map }
}

fn decode_pair(b0: u8, b1: u8) -> Option<u16> {
    let t = decode_table();
    let key = ((b0 as u16) << 8) | b1 as u16;
    t.pair.binary_search_by_key(&key, |r| r.0).ok().map(|i| t.pair[i].1)
}

fn encode_lookup(cp: u32) -> Option<&'static [u8]> {
    let t = encode_table();
    t.map
        .binary_search_by_key(&cp, |r| r.0)
        .ok()
        .map(|i| &t.map[i].1[..t.map[i].2 as usize])
}

#[inline]
fn is_valid_single(b: u8) -> bool {
    b <= 0x7F || (0xA1..=0xDF).contains(&b)
}

#[inline]
fn is_lead(b: u8) -> bool {
    decode_table().lead[b as usize]
}

/// 解码（JDK `CodingErrorAction.REPLACE` 语义）：错误产出 U+FFFD。
pub fn decode(bytes: &[u8]) -> Vec<u16> {
    decode_with(bytes, false).expect("lenient decode never fails")
}

/// 解码（JDK `CodingErrorAction.REPORT` 语义）：第一个错误返回 Err。
pub fn decode_strict(bytes: &[u8]) -> Result<Vec<u16>, DecodeError> {
    decode_with(bytes, true)
}

/// `replace_errors=false` 时按 REPORT 提前失败；true 时按 REPLACE 产 U+FFFD。
pub fn decode_with(bytes: &[u8], strict: bool) -> Result<Vec<u16>, DecodeError> {
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        let b = bytes[i];
        if b <= 0x7F {
            out.push(b as u16);
            i += 1;
            continue;
        }
        if (0xA1..=0xDF).contains(&b) {
            out.push(0xFF61 + (b - 0xA1) as u16);
            i += 1;
            continue;
        }
        if is_lead(b) {
            if i + 1 < bytes.len() {
                let b2 = bytes[i + 1];
                if let Some(unit) = decode_pair(b, b2) {
                    out.push(unit);
                    i += 2;
                    continue;
                }
                // 错误路径：下一字节本身可单独作为字符（单字节有效或 lead）时按长度 1
                // 报告（JDK 行为），否则按长度 2 吃掉。
                if is_valid_single(b2) || is_lead(b2) {
                    if strict {
                        return Err(DecodeError {
                            offset: i,
                            kind: DecodeErrorKind::Malformed,
                        });
                    }
                    out.push(DECODE_REPLACEMENT);
                    i += 1;
                    continue;
                }
                if strict {
                    return Err(DecodeError {
                        offset: i,
                        kind: DecodeErrorKind::Unmappable,
                    });
                }
                out.push(DECODE_REPLACEMENT);
                i += 2;
                continue;
            }
            if strict {
                return Err(DecodeError {
                    offset: i,
                    kind: DecodeErrorKind::Malformed,
                });
            }
            out.push(DECODE_REPLACEMENT);
            i += 1;
            continue;
        }
        // 非法单字节（0x80/0x85/0xA0/0xFD/0xFE/0xFF）
        if strict {
            return Err(DecodeError {
                offset: i,
                kind: DecodeErrorKind::Malformed,
            });
        }
        out.push(DECODE_REPLACEMENT);
        i += 1;
    }
    Ok(out)
}

/// 编码（JDK REPORT 语义）：遇到不可映射码点返回 Err。
pub fn encode_strict(units: &[u16]) -> Result<Vec<u8>, EncodeError> {
    encode_with(units, true).map_err(|(e, _)| e)
}

/// 编码（JDK REPLACE 语义）：不可映射码点输出一个 `0x3F`。
pub fn encode_replace(units: &[u16]) -> Vec<u8> {
    encode_with(units, false).expect("lenient encode never fails")
}

/// `strict=true` 时返回 Err((enecode_error, partial))，false 时替换。
fn encode_with(units: &[u16], strict: bool) -> Result<Vec<u8>, (EncodeError, ())> {
    let mut out = Vec::with_capacity(units.len());
    let mut i = 0;
    while i < units.len() {
        let u = units[i];
        if (0xD800..=0xDBFF).contains(&u) && i + 1 < units.len() {
            let low = units[i + 1];
            if (0xDC00..=0xDFFF).contains(&low) {
                let cp = 0x10000 + (((u - 0xD800) as u32) << 10) + (low - 0xDC00) as u32;
                match encode_lookup(cp) {
                    Some(bytes) => out.extend_from_slice(bytes),
                    None => {
                        if strict {
                            return Err((EncodeError { offset: i, code_point: cp as i32 }, ()));
                        }
                        out.push(REPLACEMENT as u8);
                    }
                }
                i += 2;
                continue;
            }
        }
        let cp = if (0xD800..=0xDFFF).contains(&u) {
            // 孤立代理项：JDK REPORT/REPLACE 都视为 unmappable（REPLACE → 0x3F）。
            u as u32
        } else {
            u as u32
        };
        match encode_lookup(cp) {
            Some(bytes) => out.extend_from_slice(bytes),
            None => {
                if strict {
                    return Err((
                        EncodeError {
                            offset: i,
                            code_point: cp as i32,
                        },
                        (),
                    ));
                }
                out.push(REPLACEMENT as u8);
            }
        }
        i += 1;
    }
    Ok(out)
}

/// 编解码表自检（测试用）：(双字节映射数, lead 字节数, 编码码点数)。
pub fn table_stats() -> (usize, usize, usize) {
    let d = decode_table();
    let e = encode_table();
    (
        d.pair.len(),
        d.lead.iter().filter(|&&x| x).count(),
        e.map.len(),
    )
}

/// 列出所有 lead 字节（测试用，核对 JDK 的 lead 集合）。
pub fn lead_bytes() -> Vec<u8> {
    decode_table()
        .lead
        .iter()
        .enumerate()
        .filter(|(_, &v)| v)
        .map(|(i, _)| i as u8)
        .collect()
}

/// 对全部输入码点按 UTF-16 编码再查表（测试辅助：导出表逐 cp 验证用）。
#[allow(dead_code)]
pub(crate) fn code_point_units(cp: i32) -> Vec<u16> {
    if cp >= 0x10000 {
        let v = (cp - 0x10000) as u32;
        vec![(0xD800 + (v >> 10)) as u16, (0xDC00 + (v & 0x3FF)) as u16]
    } else {
        vec![cp as u16]
    }
}

#[allow(dead_code)]
pub(crate) fn units_code_point(units: &[u16], start: usize) -> (i32, usize) {
    let cp = code_point_at(units, start);
    (cp, char_count(cp))
}
