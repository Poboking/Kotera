//! Arithmetic, bit and grouping builtins (Kotlin `PureMethods.kt` math block).

use super::{as_real, code_err, req_int};
use eratw_vm_types::{ErbError, ErbReal, Value};

const I64_BOUND: f64 = 9_223_372_036_854_776_000.0f64;

/// Java/Kotlin `Double.toString` notation, needed because Kotlin error texts
/// interpolate the raw double (for example `9.223372036854776E18`).
fn java_double(d: f64) -> String {
    if d.is_nan() {
        return "NaN".into();
    }
    if d.is_infinite() {
        return if d.is_sign_negative() { "-Infinity".into() } else { "Infinity".into() };
    }
    let abs = d.abs();
    if abs == 0.0 {
        return if d.is_sign_negative() { "-0.0".into() } else { "0.0".into() };
    }
    if (1e-3..1e7).contains(&abs) {
        let mut s = format!("{d}");
        if !s.contains('.') {
            s.push_str(".0");
        }
        return s;
    }
    let s = format!("{d:e}");
    let (mant, exp) = s.split_once('e').unwrap_or((&s, "0"));
    let mant = if mant.contains('.') {
        mant.to_string()
    } else {
        format!("{mant}.0")
    };
    let exp: i32 = exp.parse().unwrap_or(0);
    format!("{mant}E{exp}")
}

pub(super) fn contains(name: &str) -> bool {
    matches!(
        name,
        "MIN"
            | "MAX"
            | "ABS"
            | "POWER"
            | "ROUND"
            | "SQRT"
            | "CBRT"
            | "LOG"
            | "LOG10"
            | "EXPONENT"
            | "SIGN"
            | "UNCHECKED_ADD"
            | "UNCHECKED_MUL"
            | "GETPLATFORM"
            | "LIMIT"
            | "GETBIT"
            | "GROUPMATCH"
            | "NOSAMES"
            | "INRANGE"
            | "COLOR_FROMRGB"
    )
}

fn same_as_first_int(name: &str, args: &[Option<Value>], i: usize) -> Result<i64, ErbError> {
    match args.get(i).and_then(|v| v.as_ref()) {
        Some(Value::Int(x)) => Ok(*x),
        _ => Err(super::raw_code_err(&format!(
            "{name}函数: 第{}个参数不是整数",
            i + 1
        ))),
    }
}

fn same_as_first_str<'a>(
    name: &str,
    args: &'a [Option<Value>],
    i: usize,
) -> Result<&'a eratw_vm_types::ErbStr, ErbError> {
    match args.get(i).and_then(|v| v.as_ref()) {
        Some(Value::Str(s)) => Ok(s),
        _ => Err(super::raw_code_err(&format!(
            "{name}函数: 第{}个参数不是字符串",
            i + 1
        ))),
    }
}

fn checked_int_result(name: &str, d: f64) -> Result<Value, ErbError> {
    if d >= I64_BOUND || d <= -I64_BOUND {
        return Err(code_err(
            name,
            &format!("结果 {} 超出 Int64 范围", java_double(d)),
        ));
    }
    Ok(Value::Int(d as i64))
}

pub(super) fn invoke(
    code: &str,
    args: &[Option<Value>],
) -> Result<Value, ErbError> {
    let name = code;
    match code {
        "MIN" => {
            let mut acc = req_int(args, 0, name)?;
            for i in 1..args.len() {
                acc = acc.min(same_as_first_int(name, args, i)?);
            }
            Ok(Value::Int(acc))
        }
        "MAX" => {
            let mut acc = req_int(args, 0, name)?;
            for i in 1..args.len() {
                acc = acc.max(same_as_first_int(name, args, i)?);
            }
            Ok(Value::Int(acc))
        }
        "ABS" => {
            let v = req_int(args, 0, name)?;
            if v == i64::MIN {
                return Err(code_err(name, "不能对 -9223372036854775808 应用 ABS"));
            }
            Ok(Value::Int(v.abs()))
        }
        "POWER" => {
            let a = super::required(args, 0, name)?;
            let b = super::required(args, 1, name)?;
            let d = as_real(a)?.powf(as_real(b)?);
            if d.is_nan() {
                return Err(code_err(name, "结果为 NaN"));
            }
            if d.is_infinite() {
                return Err(code_err(name, "结果为无穷大"));
            }
            if matches!(a, Value::Real(_)) || matches!(b, Value::Real(_)) {
                Ok(Value::Real(ErbReal(d)))
            } else {
                checked_int_result(name, d)
            }
        }
        "ROUND" => {
            let a = super::required(args, 0, name)?;
            let d = as_real(a)?;
            let rounded = if d.is_nan() || d.is_infinite() {
                d
            } else if d >= 0.0 {
                (d + 0.5).floor()
            } else {
                (d - 0.5).ceil()
            };
            if matches!(a, Value::Real(_)) {
                Ok(Value::Real(ErbReal(rounded)))
            } else {
                checked_int_result(name, rounded)
            }
        }
        "SQRT" => {
            let v = req_int(args, 0, name)?;
            if v < 0 {
                return Err(code_err(name, &format!("第 1 个参数 {v} 为负数")));
            }
            Ok(Value::Int((v as f64).sqrt() as i64))
        }
        "CBRT" => {
            let v = req_int(args, 0, name)?;
            if v < 0 {
                return Err(code_err(name, &format!("第 1 个参数 {v} 为负数")));
            }
            Ok(Value::Int((v as f64).powf(1.0 / 3.0) as i64))
        }
        "LOG" => {
            let v = req_int(args, 0, name)?;
            if v <= 0 {
                return Err(code_err(name, &format!("第 1 个参数 {v} 不大于 0")));
            }
            Ok(Value::Int((v as f64).ln() as i64))
        }
        "LOG10" => {
            let v = req_int(args, 0, name)?;
            if v <= 0 {
                return Err(code_err(name, &format!("第 1 个参数 {v} 不大于 0")));
            }
            Ok(Value::Int((v as f64).log10() as i64))
        }
        "EXPONENT" => {
            let v = req_int(args, 0, name)?;
            let d = (v as f64).exp();
            if d.is_nan() {
                return Err(code_err(name, "结果为 NaN"));
            }
            if d.is_infinite() {
                return Err(code_err(name, "结果为无穷大"));
            }
            checked_int_result(name, d)
        }
        "SIGN" => {
            let v = req_int(args, 0, name)?;
            Ok(Value::Int(if v > 0 {
                1
            } else if v < 0 {
                -1
            } else {
                0
            }))
        }
        "UNCHECKED_ADD" => {
            let a = req_int(args, 0, name)?;
            let b = req_int(args, 1, name)?;
            Ok(Value::Int(a.wrapping_add(b)))
        }
        "UNCHECKED_MUL" => {
            let a = req_int(args, 0, name)?;
            let b = req_int(args, 1, name)?;
            Ok(Value::Int(a.wrapping_mul(b)))
        }
        "GETPLATFORM" => Ok(Value::Int(1)),
        "LIMIT" => {
            let v = req_int(args, 0, name)?;
            let lo = req_int(args, 1, name)?;
            let hi = req_int(args, 2, name)?;
            Ok(Value::Int(if v < lo {
                lo
            } else if v > hi {
                hi
            } else {
                v
            }))
        }
        "GETBIT" => {
            let v = req_int(args, 0, name)?;
            let bit = req_int(args, 1, name)?;
            if !(0..=63).contains(&bit) {
                return Err(code_err(name, &format!("第 2 个参数 {bit} 越界（0-63）")));
            }
            Ok(Value::Int((v >> bit as u32) & 1))
        }
        "GROUPMATCH" => {
            let first = args[0].as_ref().expect("arity checked");
            let mut count = 0i64;
            match first {
                Value::Int(target) => {
                    for i in 1..args.len() {
                        if same_as_first_int(name, args, i)? == *target {
                            count += 1;
                        }
                    }
                }
                _ => {
                    let target = same_as_first_str(name, args, 0)?;
                    for i in 1..args.len() {
                        if same_as_first_str(name, args, i)? == target {
                            count += 1;
                        }
                    }
                }
            }
            Ok(Value::Int(count))
        }
        "NOSAMES" => {
            let first = args[0].as_ref().expect("arity checked");
            let distinct = match first {
                Value::Int(_) => {
                    let mut vs = Vec::with_capacity(args.len());
                    for i in 0..args.len() {
                        let v = same_as_first_int(name, args, i)?;
                        if vs.contains(&v) {
                            return Ok(Value::Int(0));
                        }
                        vs.push(v);
                    }
                    true
                }
                _ => {
                    let mut vs = Vec::with_capacity(args.len());
                    for i in 0..args.len() {
                        let v = same_as_first_str(name, args, i)?;
                        if vs.contains(&v) {
                            return Ok(Value::Int(0));
                        }
                        vs.push(v);
                    }
                    true
                }
            };
            Ok(Value::Int(if distinct { 1 } else { 0 }))
        }
        "INRANGE" => {
            let v = req_int(args, 0, name)?;
            let lo = req_int(args, 1, name)?;
            let hi = req_int(args, 2, name)?;
            Ok(Value::Int(if lo <= v && v <= hi { 1 } else { 0 }))
        }
        "COLOR_FROMRGB" => {
            let r = req_int(args, 0, name)?;
            let g = req_int(args, 1, name)?;
            let b = req_int(args, 2, name)?;
            for (i, v) in [r, g, b].into_iter().enumerate() {
                if !(0..=255).contains(&v) {
                    return Err(code_err(
                        name,
                        &format!("第 {} 个参数 {v} 越界（0-255）", i + 1),
                    ));
                }
            }
            Ok(Value::Int((r << 16) | (g << 8) | b))
        }
        _ => unreachable!("math::contains and invoke must agree"),
    }
}
