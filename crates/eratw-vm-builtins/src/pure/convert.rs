//! Numeric conversion builtins (Kotlin `PureMethods.kt` TOINT/TOFLOAT/ISNUMERIC/CONVERT).

use super::{raw_code_err, req_int, req_str};
use eratw_vm_types::{ErbError, ErbReal, ErbStr, Value};

pub(super) fn contains(name: &str) -> bool {
    matches!(
        name,
        "TOINT"
            | "TOFLOAT"
            | "ISNUMERIC"
            | "CONVERT"
    )
}

fn long_from_scaled_double(d: f64) -> i64 {
    if d.is_nan() || d >= 9_223_372_036_854_776_000.0 {
        i64::MIN
    } else {
        d as i64
    }
}

fn is_digit_ascii(b: u8) -> bool {
    b.is_ascii_digit()
}

fn digit_value(b: u8, base: u32) -> Option<u32> {
    let d = match b {
        b'0'..=b'9' => (b - b'0') as u32,
        b'a'..=b'f' => (b - b'a' + 10) as u32,
        b'A'..=b'F' => (b - b'A' + 10) as u32,
        _ => return None,
    };
    (d < base).then_some(d)
}

/// ASCII subset of `ErbLexer.readInt64(retZero = true)` used by TOINT.
/// Returns the parsed value and the cursor after the integer prefix.
fn parse_to_int(bytes: &[u8]) -> Result<(i64, usize), ErbError> {
    let mut i = 0usize;
    let mut neg = false;
    if bytes.get(i) == Some(&b'+') {
        i += 1;
    } else if bytes.get(i) == Some(&b'-') {
        neg = true;
        i += 1;
    }
    let mut base = 10u32;
    if bytes.get(i) == Some(&b'0') {
        match bytes.get(i + 1) {
            Some(b'x') | Some(b'X') => {
                base = 16;
                i += 2;
            }
            Some(b'b') | Some(b'B') => {
                base = 2;
                i += 2;
            }
            _ => {}
        }
    }
    let start = i;
    let mut acc: i128 = 0;
    while i < bytes.len() {
        let Some(d) = digit_value(bytes[i], base) else {
            break;
        };
        acc = acc * base as i128 + d as i128;
        if acc > (i64::MAX as i128) + 1 {
            return Err(raw_code_err("TOINT 解析失败"));
        }
        i += 1;
    }
    if i == start {
        return Ok((0, i));
    }
    let signed = if neg { -acc } else { acc };
    if signed < i64::MIN as i128 || signed > i64::MAX as i128 {
        return Err(raw_code_err("TOINT 解析失败"));
    }
    Ok((signed as i64, i))
}

fn to_int(s: &ErbStr) -> Result<i64, ErbError> {
    if s.is_empty() {
        return Ok(0);
    }
    // Any non-ASCII unit is multi-byte in the default code page and takes the
    // Kotlin `s.length < strlen(s)` zero path.
    if s.units().iter().any(|&u| u > 0x7F) {
        return Ok(0);
    }
    let bytes: Vec<u8> = s.units().iter().map(|&u| u as u8).collect();
    let mut i = 0usize;
    if bytes[i] == b'+' || bytes[i] == b'-' {
        i += 1;
        if i >= bytes.len() || !is_digit_ascii(bytes[i]) {
            return Ok(0);
        }
    } else if !is_digit_ascii(bytes[i]) {
        return Ok(0);
    }
    let (value, mut j) = parse_to_int(&bytes)?;
    // The lexer consumed the integer prefix; the remainder must be a decimal
    // point followed only by digits.
    if j < bytes.len() {
        if bytes[j] != b'.' {
            return Ok(0);
        }
        j += 1;
        while j < bytes.len() {
            if !is_digit_ascii(bytes[j]) {
                return Ok(0);
            }
            j += 1;
        }
    }
    Ok(value)
}

fn read_digits(bytes: &[u8], i: &mut usize, base: u32) {
    if matches!(bytes.get(*i), Some(b'+') | Some(b'-')) {
        *i += 1;
    }
    while *i < bytes.len() && digit_value(bytes[*i], base).is_some() {
        *i += 1;
    }
}

/// Exact port of `PureMethods.kt numericCheck(CharStream)`: it consumes only
/// the numeric prefix and reports whether that prefix is well formed.
fn numeric_check_at(bytes: &[u8], i: &mut usize) -> bool {
    let mut base = 10u32;
    if bytes.get(*i) == Some(&b'0') {
        match bytes.get(*i + 1) {
            Some(b'x') | Some(b'X') => {
                base = 16;
                *i += 2;
            }
            Some(b'b') | Some(b'B') => {
                base = 2;
                *i += 2;
            }
            _ => {}
        }
    }
    let cur = bytes.get(*i).copied();
    if !cur.is_some_and(is_digit_ascii) && cur != Some(b'+') && cur != Some(b'-') {
        if base != 16 {
            return false;
        }
        if !cur.is_some_and(|b| b.is_ascii_hexdigit()) {
            return false;
        }
    }
    read_digits(bytes, i, base);
    let mut exp_base = 0u32;
    if matches!(bytes.get(*i), Some(b'p') | Some(b'P')) {
        exp_base = 2;
    } else if matches!(bytes.get(*i), Some(b'e') | Some(b'E')) {
        exp_base = 10;
    }
    if exp_base != 0 {
        *i += 1;
        if *i >= bytes.len() || !is_digit_ascii(bytes[*i]) {
            return false;
        }
        read_digits(bytes, i, base);
    }
    true
}

fn is_numeric(s: &ErbStr) -> i64 {
    if s.units().iter().any(|&u| u > 0x7F) {
        return 0;
    }
    let bytes: Vec<u8> = s.units().iter().map(|&u| u as u8).collect();
    if bytes.is_empty() {
        return 0;
    }
    let mut i = 0usize;
    if !numeric_check_at(&bytes, &mut i) {
        return 0;
    }
    if i < bytes.len() {
        if bytes[i] != b'.' {
            return 0;
        }
        i += 1;
        while i < bytes.len() && bytes[i].is_ascii_digit() {
            i += 1;
        }
    }
    if i == bytes.len() {
        1
    } else {
        0
    }
}

fn to_float(s: &ErbStr) -> f64 {
    if s.is_empty() || s.units().iter().any(|&u| u > 0x7F) {
        return 0.0;
    }
    let text: String = s.units().iter().map(|&u| u as u8 as char).collect();
    text.trim().parse::<f64>().unwrap_or(0.0)
}

pub(super) fn invoke(
    code: &str,
    args: &[Option<Value>],
) -> Result<Value, ErbError> {
    let name = code;
    match code {
        "TOINT" => {
            let v = super::required(args, 0, name)?;
            match v {
                Value::Int(x) => Ok(Value::Int(*x)),
                Value::Real(x) => Ok(Value::Int(long_from_scaled_double(x.0))),
                Value::Str(s) => Ok(Value::Int(to_int(s)?)),
            }
        }
        "TOFLOAT" => {
            let v = super::required(args, 0, name)?;
            let d = match v {
                Value::Real(x) => x.0,
                Value::Int(x) => *x as f64,
                Value::Str(s) => to_float(s),
            };
            Ok(Value::Real(ErbReal(d)))
        }
        "ISNUMERIC" => {
            let s = req_str(args, 0, name)?;
            Ok(Value::Int(is_numeric(s)))
        }
        "CONVERT" => {
            let v = req_int(args, 0, name)?;
            let radix = req_int(args, 1, name)?;
            if !matches!(radix, 2 | 8 | 10 | 16) {
                return Err(raw_code_err(&format!(
                    "{name}函数: 传入第2个参数必须是2, 8, 10, 16的其中一个"
                )));
            }
            let text = match radix {
                2 => format!("{:b}", v as u64),
                8 => format!("{:o}", v as u64),
                16 => format!("{:x}", v as u64),
                _ => v.to_string(),
            };
            Ok(Value::Str(ErbStr::from_str(&text)))
        }
        _ => unreachable!("convert::contains and invoke must agree"),
    }
}
