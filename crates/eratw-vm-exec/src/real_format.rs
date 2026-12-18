//! `.NET` 双精度默认字符串化（等价 C# `double.ToString()`，Invariant 数字规则）→ UTF-16。
//!
//! 语义锚（4.981 参考）：
//! - `Emuera/Runtime/Script/Statements/Expression/Term.cs:139`：`SingleFloatTerm.ToString()` 即
//!   `return fValue.ToString();`（PRINT / PRINTV 的浮点项走这里）。
//! - `Emuera/Runtime/Script/Statements/StrForm.cs:237-239`：`FormatCurlyBrace.GetStrValue` 对
//!   `EraType.Float` 用 `arguments[0].GetFloatValue(exm).ToString()`（PRINTFORM 的 `{}`）。
//!
//! C# 无参 `double.ToString()` 用线程 `CurrentCulture`。实测 .NET 9（ICU）en-US / ja-JP / zh-CN
//! 的无穷符号是 `∞`，Invariant 才是 `Infinity`；而端口要求跨平台确定输出，且 JVM
//! `Double.toString()` 的符号名也是 `Infinity` / `NaN`，因此这里固定 Invariant 数字规则：
//! 小数点 `.`、负号 `-`、`NaN`、`Infinity` / `-Infinity`。CurrentCulture 差异记 TODO(verify)。
//!
//! 算法（.NET Core 3.0+ / net8 默认 G，最短回环）：
//! 1. 非有限值与 ±0 单独处理（`-0.0` → `-0`）。
//! 2. Rust `{:e}` 给出最短回环有效数字串与十进制指数（等价 .NET `FormatDouble` 的
//!    shortest-roundtrip 数字；差异由 `tests/m3c.rs` 的 C# oracle 向量表对拍看守）。
//! 3. 有效数字串（≤17 位，可容纳于 i64）经 `eratw-vm-text::format_dotnet` 空格式渲染成
//!    数字字符（与整数 ToString 同一套 .NET 数字约定），再按 .NET G 的布局规则摆放：
//!    `exponent < -4 || exponent >= 17` 走科学计数法（`E+17` / `E-05` / `E-324`），
//!    否则定点（`0.3333333333333333`、`12345678901234568`、`0.0001`）。
#![forbid(unsafe_code)]

use eratw_vm_text::{format_dotnet, DotNetFormatError};

/// 双精度默认最短回环格式的精度上界（也是定点/科学计数法的分界指数）。
const DEFAULT_PRECISION: i32 = 17;
/// 定点与科学计数法的下界指数：`exponent < -4` 走科学计数法。
const FIXED_MIN_EXPONENT: i32 = -4;

/// 把 `f64` 按 C# `double.ToString()`（Invariant 数字规则）渲染为 UTF-16 追加到 `out`。
pub fn format_real_units(value: f64, out: &mut Vec<u16>) -> Result<(), DotNetFormatError> {
    if value.is_nan() {
        out.extend("NaN".encode_utf16());
        return Ok(());
    }
    if value.is_infinite() {
        if value.is_sign_negative() {
            out.extend("-Infinity".encode_utf16());
        } else {
            out.extend("Infinity".encode_utf16());
        }
        return Ok(());
    }
    if value == 0.0 {
        if value.is_sign_negative() {
            out.push(u16::from(b'-'));
        }
        out.push(u16::from(b'0'));
        return Ok(());
    }

    let negative = value.is_sign_negative();
    // Rust 的 LowerExp 输出最短回环有效数字，如 "3.333333333333333e-1"、"1e15"、"5e-324"。
    let scientific = format!("{:e}", value.abs());
    let (mantissa, exp_text) = scientific
        .split_once('e')
        .expect("LowerExp always prints an exponent");
    let exponent: i32 = exp_text
        .parse()
        .expect("LowerExp exponent is a decimal integer");
    let mut digit_value: i64 = 0;
    let mut digit_count: usize = 0;
    for b in mantissa.bytes() {
        if b != b'.' {
            digit_value = digit_value * 10 + i64::from(b - b'0');
            digit_count += 1;
        }
    }
    debug_assert!((1..=17).contains(&digit_count));
    // 有效数字串走 .NET 数字格式化（空格式 = Int64.ToString()）：与整数输出同一套约定。
    let digits = format_dotnet(digit_value, &[], &[])?;
    debug_assert_eq!(digits.len(), digit_count);
    let count = digits.len();
    debug_assert!(count > 0);

    if negative {
        out.push(u16::from(b'-'));
    }

    if exponent < FIXED_MIN_EXPONENT || exponent >= DEFAULT_PRECISION {
        out.push(digits[0]);
        if count > 1 {
            out.push(u16::from(b'.'));
            out.extend_from_slice(&digits[1..]);
        }
        out.push(u16::from(b'E'));
        out.push(u16::from(if exponent < 0 { b'-' } else { b'+' }));
        let magnitude = exponent.unsigned_abs();
        if magnitude < 10 {
            out.push(u16::from(b'0'));
        }
        for b in magnitude.to_string().bytes() {
            out.push(u16::from(b));
        }
    } else if exponent >= 0 {
        let int_len = exponent as usize + 1;
        if count <= int_len {
            out.extend_from_slice(&digits);
            out.extend(std::iter::repeat(u16::from(b'0')).take(int_len - count));
        } else {
            out.extend_from_slice(&digits[..int_len]);
            out.push(u16::from(b'.'));
            out.extend_from_slice(&digits[int_len..]);
        }
    } else {
        out.extend("0.".encode_utf16());
        out.extend(std::iter::repeat(u16::from(b'0')).take((-exponent - 1) as usize));
        out.extend_from_slice(&digits);
    }
    Ok(())
}

/// `format_real_units` 的分配版：返回 UTF-16 code unit 串（测试与上层适配用）。
pub fn format_real(value: f64) -> Result<Vec<u16>, DotNetFormatError> {
    let mut out = Vec::new();
    format_real_units(value, &mut out)?;
    Ok(out)
}
