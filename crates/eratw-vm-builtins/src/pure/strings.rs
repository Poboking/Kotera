//! UTF-16 string builtins and TOSTR (Kotlin `PureMethods.kt` string block).

use super::{code_err, opt_int, raw_code_err, req_int, req_str};
use eratw_vm_text::{code_point_at, format_dotnet, lower_units, upper_units};
use eratw_vm_types::{ErbError, ErbStr, Value};

pub(super) fn contains(name: &str) -> bool {
    matches!(
        name,
        "STRLENSU"
            | "SUBSTRINGU"
            | "STRFINDU"
            | "TOUPPER"
            | "TOLOWER"
            | "TOSTR"
            | "UNICODE"
            | "UNICODEBYTE"
            | "ESCAPE"
            | "ENCODETOUNI"
            | "CHARATU"
    )
}

fn unit_string_unit(code: i64) -> Result<Value, ErbError> {
    if !(0..=65535).contains(&code) {
        return Err(raw_code_err(&format!(
            "UNICODE函数: 第1个参数({code})在从0到65535的范围外"
        )));
    }
    let u = code as u16;
    // Kotlin also emits a host warning for C0/C1 controls and returns "". The
    // pure layer has no host sink; the return value is preserved and the
    // warning side effect is documented as a wiring TODO.
    if (code < 31 && code != 10 && code != 13) || (127..=159).contains(&code) {
        return Ok(Value::Str(ErbStr::empty()));
    }
    Ok(Value::Str(ErbStr::from_units(&[u])))
}

fn unicode_byte(s: &ErbStr) -> i64 {
    let units = s.units();
    if units.is_empty() {
        return 0;
    }
    let c0 = units[0] as u32;
    if (0xD800..=0xDBFF).contains(&c0) && units.len() >= 2 {
        let c1 = units[1] as u32;
        if (0xDC00..=0xDFFF).contains(&c1) {
            return (0x10000 + ((c0 - 0xD800) << 10) + (c1 - 0xDC00)) as i64;
        }
    }
    if (0xD800..=0xDFFF).contains(&c0) {
        0xFFFD
    } else {
        c0 as i64
    }
}

fn escape(s: &ErbStr) -> ErbStr {
    let mut out: Vec<u16> = Vec::with_capacity(s.units().len() + 8);
    for &u in s.units() {
        let c = u as u32;
        match c {
            0x5C | 0x2A | 0x2B | 0x3F | 0x7C | 0x7B | 0x5B | 0x28 | 0x29 | 0x5E | 0x24
            | 0x2E | 0x23 => {
                out.push(b'\\' as u16);
                out.push(u);
            }
            0x20 => {
                out.push(b'\\' as u16);
                out.push(b' ' as u16);
            }
            0x09 => out.extend("\\t".encode_utf16()),
            0x0A => out.extend("\\n".encode_utf16()),
            0x0D => out.extend("\\r".encode_utf16()),
            0x0C => out.extend("\\f".encode_utf16()),
            _ => out.push(u),
        }
    }
    ErbStr::from_units(&out)
}

fn find_units(hay: &[u16], needle: &[u16], start: usize) -> i64 {
    if needle.is_empty() {
        return start as i64;
    }
    if needle.len() > hay.len() || start > hay.len() - needle.len() {
        return -1;
    }
    hay[start..]
        .windows(needle.len())
        .position(|w| w == needle)
        .map(|p| (p + start) as i64)
        .unwrap_or(-1)
}

pub(super) fn invoke(
    code: &str,
    args: &[Option<Value>],
) -> Result<Value, ErbError> {
    let name = code;
    match code {
        "STRLENSU" => {
            let s = req_str(args, 0, name)?;
            Ok(Value::Int(s.len_units() as i64))
        }
        "SUBSTRINGU" => {
            let s = req_str(args, 0, name)?;
            let units = s.units();
            let len_units = units.len() as i64;
            let mut start = opt_int(args, 1, 0)? as i32 as i64;
            let mut len = opt_int(args, 2, -1)? as i32 as i64;
            if start >= len_units || len == 0 {
                return Ok(Value::Str(ErbStr::empty()));
            }
            if len < 0 || len > len_units {
                len = len_units;
            }
            if start <= 0 {
                if len == len_units {
                    return Ok(Value::Str(s.clone()));
                }
                start = 0;
            }
            if start + len > len_units {
                len = len_units - start;
            }
            if start < 0 || len < 0 {
                return Ok(Value::Str(ErbStr::empty()));
            }
            let a = start as usize;
            let b = (start + len) as usize;
            Ok(Value::Str(ErbStr::from_units(&units[a..b])))
        }
        "STRFINDU" => {
            let s = req_str(args, 0, name)?;
            let search = req_str(args, 1, name)?;
            let start = opt_int(args, 2, 0)? as i32 as i64;
            let units = s.units();
            if start < 0 || start >= units.len() as i64 {
                return Ok(Value::Int(-1));
            }
            Ok(Value::Int(find_units(
                units,
                search.units(),
                start as usize,
            )))
        }
        "TOUPPER" => {
            let s = req_str(args, 0, name)?;
            Ok(Value::Str(if s.is_empty() {
                ErbStr::empty()
            } else {
                ErbStr::from_units(&upper_units(s.units()))
            }))
        }
        "TOLOWER" => {
            let s = req_str(args, 0, name)?;
            Ok(Value::Str(if s.is_empty() {
                ErbStr::empty()
            } else {
                ErbStr::from_units(&lower_units(s.units()))
            }))
        }
        "TOSTR" => {
            let v = req_int(args, 0, name)?;
            let fmt = match args.get(1).and_then(|v| v.as_ref()) {
                None => {
                    return Ok(Value::Str(ErbStr::from_units(
                        v.to_string().encode_utf16().collect::<Vec<_>>().as_slice(),
                    )))
                }
                Some(Value::Str(s)) => s,
                Some(_) => return Err(raw_code_err("函数参数类型错误：需要字符串")),
            };
            match format_dotnet(v, fmt.units(), &"TOSTR".encode_utf16().collect::<Vec<_>>()) {
                Ok(units) => Ok(Value::Str(ErbStr::from_units(&units))),
                Err(e) => Err(ErbError::Code {
                    kind: eratw_vm_types::CodeErrorKind::Other,
                    message: ErbStr::from_units(&e.message_units()),
                    line: 0,
                }),
            }
        }
        "UNICODE" => unit_string_unit(req_int(args, 0, name)?),
        "UNICODEBYTE" => {
            let s = req_str(args, 0, name)?;
            Ok(Value::Int(unicode_byte(s)))
        }
        "ESCAPE" => {
            let s = req_str(args, 0, name)?;
            Ok(Value::Str(escape(s)))
        }
        "ENCODETOUNI" => {
            let s = req_str(args, 0, name)?;
            if s.is_empty() {
                return Ok(Value::Int(-1));
            }
            let idx = opt_int(args, 1, 0)?;
            if idx < 0 {
                return Err(code_err(name, &format!("第 2 个参数 {idx} 为负数")));
            }
            if idx >= s.units().len() as i64 {
                return Err(code_err(
                    name,
                    &format!("第 2 个参数 {idx} 超出字符串 \"{s}\" 的长度"),
                ));
            }
            Ok(Value::Int(code_point_at(s.units(), idx as usize) as i64))
        }
        "CHARATU" => {
            let s = req_str(args, 0, name)?;
            let idx = req_int(args, 1, name)?;
            if idx < 0 || idx >= s.units().len() as i64 {
                Ok(Value::Str(ErbStr::empty()))
            } else {
                Ok(Value::Str(ErbStr::from_units(&[s.units()[idx as usize]])))
            }
        }
        _ => unreachable!("strings::contains and invoke must agree"),
    }
}
