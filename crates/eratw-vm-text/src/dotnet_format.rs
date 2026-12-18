//! `.NET` 风格数字格式：core-vm `PureMethods.kt` 的 `formatDotNet` 逐函数移植。
//!
//! 语义权威（Kotlin/JVM 活代码，`core-vm/src/jvmMain/kotlin/com/eratw/port/core/fn/PureMethods.kt`）：
//! - `formatDotNet(value: Long, format: String, fn: String): String`（:106-110）
//! - 标准格式 C/D/E/F/G/N/P/X（:129-294）
//! - 自定义格式（:300-798）
//! - C# 锚：`FunctionMethodCreator.cs:5491`（ToStrMethod 调 `intValue.ToString(strValue)`）、
//!   `FunctionMethodCreator.cs:3908`（MoneyStrMethod 调 `intValue.ToString(strValue)`）
//!
//! 输入/输出都是 UTF-16 code unit（`&[u16]` / `Vec<u16>`）：格式串与字面量段可以携带任意
//! UTF-16 单元（含孤立代理项），与 Kotlin `String` 同口径。非法标准格式在 Kotlin 侧抛
//! `CodeEE("函数 $fn：第 2 个参数的数字格式串 \"$format\" 非法")`，Rust 侧以
//! `Err(DotNetFormatError)` 表示，文案原文由 [`DotNetFormatError::message_units`] 给出。
//!
//! 文化符号按源码固定为 Invariant：货币符号 `¤`（U+00A4）、分组 `,`、小数点 `.`、
//! 负号 `-`、百分号后缀 `" %"`（KDoc 的 `TODO(verify)` 保留：Emuera 未显式设置
//! CurrentCulture，ja-JP 机器上的 C/P 符号会不同）。

use crate::number::{i64_to_units, PortDecimal};
use core::cmp::Ordering;

/// 标准格式精度上限（`PureMethods.kt:112-113`：.NET 允许到 999999999，这里收紧到一百万）。
const MAX_STANDARD_PRECISION: i64 = 1_000_000;

/// `formatDotNet` 非法格式错误（Kotlin 侧为 `CodeEE`）。
///
/// `fn_name` 即 TOSTR / MONEYSTR 等函数名，`format` 是第 2 个参数的原始格式串（UTF-16）。
/// [`Self::message_units`] 给出与 Kotlin `codeEE(fn, "第 2 个参数的数字格式串 \"$format\" 非法")`
/// 逐单元一致的文案。
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct DotNetFormatError {
    pub fn_name: Vec<u16>,
    pub format: Vec<u16>,
}

impl DotNetFormatError {
    /// Kotlin `CodeEE.message` 的 UTF-16 单元形态：
    /// `函数 {fn}：第 2 个参数的数字格式串 "{format}" 非法`。
    pub fn message_units(&self) -> Vec<u16> {
        let mut out = Vec::new();
        out.extend("函数 ".encode_utf16());
        out.extend_from_slice(&self.fn_name);
        out.extend("：第 2 个参数的数字格式串 \"".encode_utf16());
        out.extend_from_slice(&self.format);
        out.extend("\" 非法".encode_utf16());
        out
    }
}

/// Kotlin `formatDotNet(value, format, fn)` 的 Rust 等价实现。
///
/// - `value`：i64（无 `-0`；负数由符号与 `unsigned_abs` 处理，`i64::MIN` 不溢出）。
/// - `format`：UTF-16 code unit 格式串；空串 → `value.toString()`。
/// - `fn_name`：仅用于错误文案（TOSTR / MONEYSTR）。
///
/// 返回 UTF-16 code unit 输出；非法标准格式返回 [`DotNetFormatError`]。
pub fn format_dotnet(
    value: i64,
    format: &[u16],
    fn_name: &[u16],
) -> Result<Vec<u16>, DotNetFormatError> {
    if format.is_empty() {
        return Ok(i64_to_units(value));
    }
    if looks_like_standard_number_format(format) {
        return format_standard_number(value, format, fn_name);
    }
    Ok(format_custom_number(value, format))
}

fn illegal_number_format(fn_name: &[u16], format: &[u16]) -> DotNetFormatError {
    DotNetFormatError {
        fn_name: fn_name.to_vec(),
        format: format.to_vec(),
    }
}

/// `.NET` 判定标准格式的口径：首字符是 ASCII 字母且其余字符全是 ASCII 数字（也可以是单个字母）。
/// 因此 `"abc"`、`"Qx"`、`"C2X"`、`"D-2"` 都走自定义格式，而 `"Q9"`、`"Q"` 走标准格式并抛错。
fn looks_like_standard_number_format(format: &[u16]) -> bool {
    let head = format[0];
    let is_letter =
        (b'A' as u16..=b'Z' as u16).contains(&head) || (b'a' as u16..=b'z' as u16).contains(&head);
    if !is_letter {
        return false;
    }
    format[1..]
        .iter()
        .all(|&u| (b'0' as u16..=b'9' as u16).contains(&u))
}

fn ascii_upper(unit: u16) -> u16 {
    if (b'a' as u16..=b'z' as u16).contains(&unit) {
        unit - (b'a' - b'A') as u16
    } else {
        unit
    }
}

/// Kotlin `String.toIntOrNull()`：仅 ASCII 数字串（本路径由标准格式判定保证），
/// 溢出 `Int` 返回 `None`。
fn kotlin_to_int_or_null(digits: &[u16]) -> Option<i64> {
    if digits.is_empty() {
        return None;
    }
    let mut acc: i64 = 0;
    for &u in digits {
        if !(b'0' as u16..=b'9' as u16).contains(&u) {
            return None;
        }
        acc = acc * 10 + (u - b'0' as u16) as i64;
        if acc > i32::MAX as i64 {
            return None;
        }
    }
    Some(acc)
}

fn ascii_units(s: &str) -> Vec<u16> {
    s.bytes().map(|b| b as u16).collect()
}

fn push_ascii(out: &mut Vec<u16>, s: &str) {
    out.extend(s.bytes().map(|b| b as u16));
}

fn format_standard_number(
    value: i64,
    format: &[u16],
    fn_name: &[u16],
) -> Result<Vec<u16>, DotNetFormatError> {
    let spec = ascii_upper(format[0]);
    // .NET Framework 对 Int64 的合法标准数字格式说明符只有 C D E F G N P X；
    // B / R 等一律走非法格式分支（PureMethods.kt:131-134）。
    if spec > 0x7F {
        return Err(illegal_number_format(fn_name, format));
    }
    let spec_byte = spec as u8;
    if !matches!(
        spec_byte,
        b'C' | b'D' | b'E' | b'F' | b'G' | b'N' | b'P' | b'X'
    ) {
        return Err(illegal_number_format(fn_name, format));
    }
    let precision: Option<usize> = if format.len() == 1 {
        None
    } else {
        let p = kotlin_to_int_or_null(&format[1..])
            .ok_or_else(|| illegal_number_format(fn_name, format))?;
        if p > MAX_STANDARD_PRECISION {
            return Err(illegal_number_format(fn_name, format));
        }
        Some(p as usize)
    };
    let lower = (b'a' as u16..=b'z' as u16).contains(&format[0]);
    let out = match spec_byte {
        b'C' => format_currency_number(value, precision.unwrap_or(2)),
        b'D' => format_decimal_number(value, precision.unwrap_or(0)),
        b'E' => format_exponential_number(value, precision.unwrap_or(6), lower),
        b'F' => {
            let mut out = number_sign(value);
            out.extend(format_fixed_magnitude(value, precision.unwrap_or(2), false));
            out
        }
        b'G' => format_general_number(value, precision, lower),
        b'N' => {
            let mut out = number_sign(value);
            out.extend(format_fixed_magnitude(value, precision.unwrap_or(2), true));
            out
        }
        b'P' => format_percent_number(value, precision.unwrap_or(2)),
        b'X' => format_hex_number(value, precision.unwrap_or(0), lower),
        _ => return Err(illegal_number_format(fn_name, format)),
    };
    Ok(out)
}

fn number_sign(value: i64) -> Vec<u16> {
    if value < 0 {
        vec![b'-' as u16]
    } else {
        Vec::new()
    }
}

/// `absDigits`：`i64::MIN` 也不经取负，直接给 19 位无符号十进制。
fn abs_digits(value: i64) -> String {
    value.unsigned_abs().to_string()
}

fn format_decimal_number(value: i64, precision: usize) -> Vec<u16> {
    let digits = abs_digits(value);
    let body = if digits.len() >= precision {
        digits
    } else {
        let mut b = "0".repeat(precision - digits.len());
        b.push_str(&digits);
        b
    };
    let mut out = number_sign(value);
    push_ascii(&mut out, &body);
    out
}

fn format_hex_number(value: i64, precision: usize, lower: bool) -> Vec<u16> {
    let raw = format!("{:x}", value as u64);
    let padded = if raw.len() >= precision {
        raw
    } else {
        let mut p = "0".repeat(precision - raw.len());
        p.push_str(&raw);
        p
    };
    let s = if lower {
        padded
    } else {
        padded.to_ascii_uppercase()
    };
    ascii_units(&s)
}

fn group_digits(digits: &str) -> String {
    if digits.len() <= 3 {
        return digits.to_string();
    }
    let mut out = String::with_capacity(digits.len() + digits.len() / 3);
    for (i, ch) in digits.chars().enumerate() {
        if i > 0 && (digits.len() - i) % 3 == 0 {
            out.push(',');
        }
        out.push(ch);
    }
    out
}

fn format_fixed_magnitude(value: i64, decimals: usize, group: bool) -> Vec<u16> {
    let digits = abs_digits(value);
    let int_part = if group { group_digits(&digits) } else { digits };
    let mut s = int_part;
    if decimals > 0 {
        s.push('.');
        s.extend(std::iter::repeat('0').take(decimals));
    }
    ascii_units(&s)
}

fn format_currency_number(value: i64, decimals: usize) -> Vec<u16> {
    let body = format_fixed_magnitude(value, decimals, true);
    let mut out = Vec::new();
    if value < 0 {
        out.push(b'(' as u16);
        out.push(0x00A4);
        out.extend(body);
        out.push(b')' as u16);
    } else {
        out.push(0x00A4);
        out.extend(body);
    }
    out
}

fn format_percent_number(value: i64, decimals: usize) -> Vec<u16> {
    let digits = if value == 0 {
        "0".to_string()
    } else {
        let mut d = abs_digits(value);
        d.push_str("00");
        d
    };
    let int_part = group_digits(&digits);
    let mut body = int_part;
    if decimals > 0 {
        body.push('.');
        body.extend(std::iter::repeat('0').take(decimals));
    }
    let mut out = number_sign(value);
    push_ascii(&mut out, &body);
    out.push(b' ' as u16);
    out.push(b'%' as u16);
    out
}

/// 标准 E 格式：尾数 1 位整数 + [decimals] 位小数，指数至少 3 位且总带符号。
/// 舍入按十进制有效数字做，远离零；不经过 double，Long 的 19 位数字可原样参与。
fn format_exponential_number(value: i64, decimals: usize, lower: bool) -> Vec<u16> {
    let digits = abs_digits(value);
    let (mantissa, exponent) = round_to_significant_digits(&digits, decimals + 1);
    let mut out = Vec::new();
    if value < 0 {
        out.push(b'-' as u16);
    }
    out.push(mantissa.as_bytes()[0] as u16);
    if decimals > 0 {
        out.push(b'.' as u16);
        out.extend(mantissa[1..].bytes().map(|b| b as u16));
    }
    out.push(if lower { b'e' } else { b'E' } as u16);
    out.push(b'+' as u16);
    let exp = exponent.to_string();
    if exp.len() < 3 {
        out.extend(std::iter::repeat(b'0' as u16).take(3 - exp.len()));
    }
    push_ascii(&mut out, &exp);
    out
}

/// 把十进制数字串舍入到 `sig` 位有效数字（0.5 远离零进位），返回尾数与十进制指数。
/// 尾数固定补齐到 `sig` 位；进位导致长度增加时指数加一。
fn round_to_significant_digits(digits: &str, sig: usize) -> (String, i64) {
    if digits == "0" {
        let mut m = String::from("0");
        m.extend(std::iter::repeat('0').take(sig - 1));
        return (m, 0);
    }
    if digits.len() <= sig {
        let mut m = String::from(digits);
        m.extend(std::iter::repeat('0').take(sig - digits.len()));
        return (m, (digits.len() - 1) as i64);
    }
    let mut prefix = digits[..sig].to_string();
    let mut exponent = (digits.len() - 1) as i64;
    if digits.as_bytes()[sig] >= b'5' {
        prefix = increment_digits(&prefix);
        if prefix.len() > sig {
            prefix.truncate(sig);
            exponent += 1;
        }
    }
    (prefix, exponent)
}

fn increment_digits(digits: &str) -> String {
    let mut bytes = digits.as_bytes().to_vec();
    let mut i = bytes.len();
    while i > 0 {
        if bytes[i - 1] != b'9' {
            bytes[i - 1] += 1;
            return String::from_utf8(bytes).expect("ascii digits");
        }
        bytes[i - 1] = b'0';
        i -= 1;
    }
    let mut out = Vec::with_capacity(bytes.len() + 1);
    out.push(b'1');
    out.extend_from_slice(&bytes);
    String::from_utf8(out).expect("ascii digits")
}

/// 标准 G 格式。无精度（或精度 0）时输出最短的精确十进制形态；有精度时按有效数字舍入：
/// 指数不小于精度走科学计数法（指数至少 2 位，尾数去尾零），否则原样输出整数位。
/// 字母大小写只影响指数标记 E/e。
fn format_general_number(value: i64, precision: Option<usize>, lower: bool) -> Vec<u16> {
    let Some(precision) = precision else {
        return ascii_units(&value.to_string());
    };
    if precision == 0 {
        return ascii_units(&value.to_string());
    }
    if value == 0 {
        return vec![b'0' as u16];
    }
    let digits = abs_digits(value);
    let mut out = Vec::new();
    if value < 0 {
        out.push(b'-' as u16);
    }
    if digits.len() <= precision {
        push_ascii(&mut out, &digits);
        return out;
    }
    let mut mantissa = digits[..precision].to_string();
    let mut exponent = (digits.len() - 1) as i64;
    if digits.as_bytes()[precision] >= b'5' {
        mantissa = increment_digits(&mantissa);
        if mantissa.len() > precision {
            mantissa.truncate(precision);
            exponent += 1;
        }
    }
    let mut end = mantissa.len();
    while end > 1 && mantissa.as_bytes()[end - 1] == b'0' {
        end -= 1;
    }
    out.push(mantissa.as_bytes()[0] as u16);
    if end > 1 {
        out.push(b'.' as u16);
        out.extend(mantissa[1..end].bytes().map(|b| b as u16));
    }
    out.push(if lower { b'e' } else { b'E' } as u16);
    out.push(b'+' as u16);
    let exp = exponent.to_string();
    if exp.len() < 2 {
        out.push(b'0' as u16);
    }
    push_ascii(&mut out, &exp);
    out
}

// ---------------------------------------------------------------------------
// .NET 自定义数字格式（PureMethods.kt:296-798）
// ---------------------------------------------------------------------------

#[derive(Clone, Debug)]
enum Token {
    Digit { mandatory: bool },
    Literal(Vec<u16>),
    DecimalPoint,
    CommaSeparator,
    PercentSign,
    PermilleSign,
}

/// 按 .NET 口径把格式串拆成最多三段（正、负、零）。第三段之后的内容被忽略。
fn split_format_sections(format: &[u16]) -> Vec<Vec<u16>> {
    let mut sections: Vec<Vec<u16>> = Vec::with_capacity(3);
    let mut start = 0usize;
    let mut i = 0usize;
    let len = format.len();
    while i < len && sections.len() < 2 {
        match format[i] {
            u if u == b'\\' as u16 => i += 2,
            u if u == b'\'' as u16 || u == b'"' as u16 => {
                let quote = u;
                i += 1;
                while i < len && format[i] != quote {
                    i += 1;
                }
                if i < len {
                    i += 1;
                }
            }
            u if u == b';' as u16 => {
                sections.push(format[start..i].to_vec());
                start = i + 1;
                i += 1;
            }
            _ => i += 1,
        }
    }
    if sections.len() < 2 {
        sections.push(format[start..].to_vec());
        return sections;
    }
    let mut end = start;
    while end < len {
        match format[end] {
            u if u == b'\\' as u16 => end += 2,
            u if u == b'\'' as u16 || u == b'"' as u16 => {
                let quote = u;
                end += 1;
                while end < len && format[end] != quote {
                    end += 1;
                }
                if end < len {
                    end += 1;
                }
            }
            u if u == b';' as u16 => break,
            _ => end += 1,
        }
    }
    sections.push(format[start..end.min(len)].to_vec());
    sections
}

fn find_unit(slice: &[u16], target: u16, from: usize) -> Option<usize> {
    if from >= slice.len() {
        return None;
    }
    slice[from..]
        .iter()
        .position(|&u| u == target)
        .map(|p| p + from)
}

fn tokenize_number_section(section: &[u16]) -> Vec<Token> {
    let mut out: Vec<Token> = Vec::with_capacity(section.len());
    let mut i = 0usize;
    let len = section.len();
    while i < len {
        let ch = section[i];
        match ch {
            u if u == b'\\' as u16 => {
                if i + 1 < len {
                    out.push(Token::Literal(vec![section[i + 1]]));
                    i += 2;
                } else {
                    i += 1;
                }
            }
            u if u == b'\'' as u16 || u == b'"' as u16 => {
                let close = find_unit(section, u, i + 1);
                let stop = close.unwrap_or(len);
                if stop > i + 1 {
                    out.push(Token::Literal(section[i + 1..stop].to_vec()));
                }
                i = match close {
                    Some(c) => c + 1,
                    None => len,
                };
            }
            u if u == b'0' as u16 => {
                out.push(Token::Digit { mandatory: true });
                i += 1;
            }
            u if u == b'#' as u16 => {
                out.push(Token::Digit { mandatory: false });
                i += 1;
            }
            u if u == b'.' as u16 => {
                out.push(Token::DecimalPoint);
                i += 1;
            }
            u if u == b',' as u16 => {
                out.push(Token::CommaSeparator);
                i += 1;
            }
            u if u == b'%' as u16 => {
                out.push(Token::PercentSign);
                i += 1;
            }
            u if u == 0x2030 => {
                out.push(Token::PermilleSign);
                i += 1;
            }
            u => {
                out.push(Token::Literal(vec![u]));
                i += 1;
            }
        }
    }
    out
}

/// 自定义格式的指数段（`"0E+0"` / `"00E0"` / `"0.##E+0"` 一族）。
/// 成立条件按 .NET 口径：E/e 之前有未转义的数字占位符（0/#），之后是可选 +/- 加至少一个 `0`。
/// 语义权威是 C# 侧 `ToStrMethod` 的 `intValue.ToString(strValue)`（FunctionMethodCreator.cs:5491），
/// 即 .NET `Int64.ToString` 本身。
#[derive(Clone, Debug)]
struct ExponentPart {
    mantissa_section: Vec<u16>,
    upper: bool,
    explicit_plus: bool,
    min_digits: usize,
    suffix: Vec<u16>,
    suffix_percent: usize,
    suffix_permille: usize,
}

/// 按 [`ExponentPart`] 的成立条件扫描格式段，命中则切出尾数段与指数段，未命中给 None。
fn split_exponent(section: &[u16]) -> Option<ExponentPart> {
    let mut has_placeholder = false;
    let mut i = 0usize;
    let len = section.len();
    while i < len {
        let ch = section[i];
        match ch {
            u if u == b'\\' as u16 => i += 2,
            u if u == b'\'' as u16 || u == b'"' as u16 => match find_unit(section, u, i + 1) {
                Some(close) => i = close + 1,
                None => i = len,
            },
            u if u == b'0' as u16 || u == b'#' as u16 => {
                has_placeholder = true;
                i += 1;
            }
            u if u == b'E' as u16 || u == b'e' as u16 => {
                let mut j = i + 1;
                let mut explicit_plus = false;
                if j < len && (section[j] == b'+' as u16 || section[j] == b'-' as u16) {
                    explicit_plus = section[j] == b'+' as u16;
                    j += 1;
                }
                let zeros_start = j;
                while j < len && section[j] == b'0' as u16 {
                    j += 1;
                }
                if j > zeros_start && has_placeholder {
                    let suffix = literalize_tail(&section[j..]);
                    let suffix_percent = suffix.iter().filter(|&&u| u == b'%' as u16).count();
                    let suffix_permille = suffix.iter().filter(|&&u| u == 0x2030).count();
                    return Some(ExponentPart {
                        mantissa_section: section[..i].to_vec(),
                        upper: ch == b'E' as u16,
                        explicit_plus,
                        min_digits: j - zeros_start,
                        suffix,
                        suffix_percent,
                        suffix_permille,
                    });
                }
                i += 1;
            }
            _ => i += 1,
        }
    }
    None
}

/// 把指数段之后的剩余文本按字面量解出（反斜杠转义与单/双引号包裹，与
/// [`tokenize_number_section`] 同口径）。
fn literalize_tail(tail: &[u16]) -> Vec<u16> {
    let has_special = tail
        .iter()
        .any(|&u| u == b'\\' as u16 || u == b'\'' as u16 || u == b'"' as u16);
    if !has_special {
        return tail.to_vec();
    }
    let mut out: Vec<u16> = Vec::with_capacity(tail.len());
    let mut i = 0usize;
    let len = tail.len();
    while i < len {
        let ch = tail[i];
        match ch {
            u if u == b'\\' as u16 => {
                if i + 1 < len {
                    out.push(tail[i + 1]);
                    i += 2;
                } else {
                    i += 1;
                }
            }
            u if u == b'\'' as u16 || u == b'"' as u16 => {
                let close = find_unit(tail, u, i + 1);
                let stop = close.unwrap_or(len);
                if stop > i + 1 {
                    out.extend_from_slice(&tail[i + 1..stop]);
                }
                i = match close {
                    Some(c) => c + 1,
                    None => len,
                };
            }
            u => {
                out.push(u);
                i += 1;
            }
        }
    }
    out
}

/// 自定义格式的单段解析结果。分节选择要先按候选段试算「舍入后是否为零」，
/// 因此把解析、缩放舍入与渲染拆开。
#[derive(Clone, Debug)]
struct CustomSection {
    tokens: Vec<Token>,
    point_index: Option<usize>,
    int_placeholders: Vec<bool>,
    scaling_commas: usize,
    grouping: bool,
    frac_start: usize,
    frac_placeholder_count: usize,
    percent_count: usize,
    permille_count: usize,
    exp: Option<ExponentPart>,
    int_token_count: usize,
    has_digit_placeholder: bool,
}

impl CustomSection {
    /// 按本段的口径做百分/千分放大、千分缩放，再舍入到本段小数位数。
    fn scaled_rounded(&self, magnitude: &PortDecimal) -> PortDecimal {
        let mut scaled = magnitude.clone();
        if self.percent_count > 0 {
            scaled = scaled.multiply_power_of_10(2 * self.percent_count);
        }
        if self.permille_count > 0 {
            scaled = scaled.multiply_power_of_10(3 * self.permille_count);
        }
        if self.scaling_commas > 0 {
            scaled = scaled.move_point_left(3 * self.scaling_commas);
        }
        scaled.set_scale_half_up(self.frac_placeholder_count)
    }

    /// .NET 用本段格式把非零值舍入成零时，会改走零段（或回退到第一段）。
    fn rounds_to_zero(&self, magnitude: &PortDecimal) -> bool {
        if magnitude.signum() == 0 {
            true
        } else if !self.has_digit_placeholder {
            false
        } else {
            self.scaled_rounded(magnitude).signum() == 0
        }
    }
}

fn parse_custom_section(section: &[u16], exp: Option<&ExponentPart>) -> CustomSection {
    let source: &[u16] = match exp {
        Some(e) => &e.mantissa_section,
        None => section,
    };
    let tokens = tokenize_number_section(source);
    let point_index = tokens.iter().position(|t| matches!(t, Token::DecimalPoint));
    let int_token_count = point_index.unwrap_or(tokens.len());
    let frac_start = point_index.map(|p| p + 1).unwrap_or(tokens.len());

    let mut int_placeholders: Vec<bool> = Vec::new();
    let mut first_digit_token: Option<usize> = None;
    let mut last_digit_token: Option<usize> = None;
    for (i, token) in tokens.iter().enumerate().take(int_token_count) {
        if let Token::Digit { mandatory } = token {
            if first_digit_token.is_none() {
                first_digit_token = Some(i);
            }
            last_digit_token = Some(i);
            int_placeholders.push(*mandatory);
        }
    }

    let mut scaling_commas = 0usize;
    let mut grouping = false;
    for (i, token) in tokens.iter().enumerate().take(int_token_count) {
        if !matches!(token, Token::CommaSeparator) {
            continue;
        }
        let has_digit_before = first_digit_token.map_or(false, |f| f < i);
        let has_digit_after = last_digit_token.map_or(false, |l| l > i);
        if !has_digit_before {
            // 开头逗号忽略
        } else if !has_digit_after {
            scaling_commas += 1;
        } else {
            grouping = true;
        }
    }

    let mut frac_placeholder_count = 0usize;
    for token in &tokens[frac_start..] {
        if matches!(token, Token::Digit { .. }) {
            frac_placeholder_count += 1;
        }
    }
    let mut percent_count = 0usize;
    let mut permille_count = 0usize;
    for token in &tokens {
        match token {
            Token::PercentSign => percent_count += 1,
            Token::PermilleSign => permille_count += 1,
            _ => {}
        }
    }
    // 指数段之后的字面量 %/‰ 同样参与缩放（.NET 实测 "0E+0%" 7 → "7E+2%"）。
    if let Some(e) = exp {
        percent_count += e.suffix_percent;
        permille_count += e.suffix_permille;
    }
    let has_digit_placeholder = !int_placeholders.is_empty() || frac_placeholder_count > 0;
    CustomSection {
        tokens,
        point_index,
        int_placeholders,
        scaling_commas,
        grouping,
        frac_start,
        frac_placeholder_count,
        percent_count,
        permille_count,
        exp: exp.cloned(),
        int_token_count,
        has_digit_placeholder,
    }
}

/// 自定义格式主流程：分节选择、缩放舍入、整数位分配、分组与小数字符渲染。
/// 细节见 `PureMethods.kt:601-652` 的 KDoc（含「负值优先第二段」「舍入成零改走第三段」
/// 「使用了第二段后不再自动补负号」等条目）。
fn format_custom_number(value: i64, format: &[u16]) -> Vec<u16> {
    let raw_sections = split_format_sections(format);
    let exp_parts: Vec<Option<ExponentPart>> =
        raw_sections.iter().map(|s| split_exponent(s)).collect();
    let sections: Vec<CustomSection> = raw_sections
        .iter()
        .enumerate()
        .map(|(i, raw)| parse_custom_section(raw, exp_parts[i].as_ref()))
        .collect();
    let magnitude = PortDecimal::from_abs_long(value);
    let has_zero_section = raw_sections.len() >= 3 && !raw_sections[2].is_empty();

    let mut section_index = 0usize;
    let mut numeric = magnitude.clone();
    let mut auto_minus = false;
    if value < 0 {
        if raw_sections.len() >= 2 && !raw_sections[1].is_empty() {
            section_index = 1;
            if sections[1].rounds_to_zero(&magnitude) {
                numeric = PortDecimal::zero();
                section_index = if has_zero_section { 2 } else { 0 };
            }
        } else {
            auto_minus = true;
            if has_zero_section && sections[0].rounds_to_zero(&magnitude) {
                numeric = PortDecimal::zero();
                section_index = 2;
                auto_minus = false;
            }
        }
    } else if has_zero_section && sections[0].rounds_to_zero(&magnitude) {
        numeric = PortDecimal::zero();
        section_index = 2;
    }
    let chosen = &sections[section_index];
    match &chosen.exp {
        None => render_custom_section(chosen, &numeric, auto_minus, None),
        Some(exp) => render_exponential_section(chosen, exp, &numeric, auto_minus),
    }
}

/// 自定义指数段渲染（`"0E+0"` / `"00E0"` / `"0.##E+0"` 一族），口径见
/// `PureMethods.kt:654-705`：缩放先于指数折算；零值指数固定为 0；显式 `+` 总输出符号。
fn render_exponential_section(
    section: &CustomSection,
    exp: &ExponentPart,
    magnitude: &PortDecimal,
    auto_minus: bool,
) -> Vec<u16> {
    let int_digits = section.int_placeholders.len();
    let frac_digits = section.frac_placeholder_count;
    let mut scaled = magnitude.clone();
    if section.percent_count > 0 {
        scaled = scaled.multiply_power_of_10(2 * section.percent_count);
    }
    if section.permille_count > 0 {
        scaled = scaled.multiply_power_of_10(3 * section.permille_count);
    }
    if section.scaling_commas > 0 {
        scaled = scaled.move_point_left(3 * section.scaling_commas);
    }
    let (exp10, mantissa) = if magnitude.signum() == 0 {
        (0i64, PortDecimal::zero().set_scale_half_up(frac_digits))
    } else {
        let point = scaled.precision() as i64 - scaled.decimal_scale() as i64;
        let mut e = point - int_digits as i64;
        let mut m = scaled
            .move_point_right(int_digits as i64 - point)
            .set_scale_half_up(frac_digits);
        let carry_limit = PortDecimal::one_power_of_10(int_digits);
        while m.compare_to(&carry_limit) != Ordering::Less {
            m = m.move_point_left(1).set_scale_half_up(frac_digits);
            e += 1;
        }
        (e, m)
    };
    let mut out = render_custom_section(section, magnitude, auto_minus, Some(&mantissa));
    out.push(if exp.upper { b'E' } else { b'e' } as u16);
    if exp10 < 0 {
        out.push(b'-' as u16);
    } else if exp.explicit_plus {
        out.push(b'+' as u16);
    }
    let digits = exp10.unsigned_abs().to_string();
    if digits.len() < exp.min_digits {
        out.extend(std::iter::repeat(b'0' as u16).take(exp.min_digits - digits.len()));
    }
    push_ascii(&mut out, &digits);
    out.extend_from_slice(&exp.suffix);
    out
}

fn render_custom_section(
    section: &CustomSection,
    magnitude: &PortDecimal,
    auto_minus: bool,
    pre_scaled: Option<&PortDecimal>,
) -> Vec<u16> {
    let tokens = &section.tokens;
    let point_index = section.point_index;
    let int_token_count = section.int_token_count;
    let frac_start = section.frac_start;
    let int_placeholders = &section.int_placeholders;

    let rounded = match pre_scaled {
        Some(p) => p.clone(),
        None => section.scaled_rounded(magnitude),
    };
    let plain = rounded.to_plain_string();
    let (int_text, frac_text) = match plain.find('.') {
        Some(dot) => (plain[..dot].to_string(), plain[dot + 1..].to_string()),
        None => (plain, String::new()),
    };

    let first_mandatory = int_placeholders.iter().position(|&b| b);
    let mut slot_texts: Vec<String> = vec![String::new(); int_placeholders.len()];
    if !slot_texts.is_empty() {
        let slot_count = slot_texts.len();
        let min_width = match first_mandatory {
            Some(first) => slot_count - first,
            None => 0,
        };
        let mut digits_for_slots = int_text.clone();
        if digits_for_slots.len() < min_width {
            let pad = "0".repeat(min_width - digits_for_slots.len());
            digits_for_slots = pad + &digits_for_slots;
        }
        if first_mandatory.is_some() || digits_for_slots != "0" {
            if digits_for_slots.len() >= slot_count {
                let extra = digits_for_slots.len() - slot_count;
                slot_texts[0] = digits_for_slots[..extra + 1].to_string();
                for i in 1..slot_count {
                    slot_texts[i] = digits_for_slots[extra + i..extra + i + 1].to_string();
                }
            } else {
                let leading = slot_count - digits_for_slots.len();
                for i in 0..leading {
                    slot_texts[i] = if int_placeholders[i] {
                        "0".to_string()
                    } else {
                        String::new()
                    };
                }
                for i in leading..slot_count {
                    slot_texts[i] = digits_for_slots[i - leading..i - leading + 1].to_string();
                }
            }
        }
    }

    let mut display_len = 0usize;
    let mut frac_index = 0usize;
    for token in &tokens[frac_start..] {
        if let Token::Digit { mandatory } = token {
            let digit = if frac_index < frac_text.len() {
                frac_text.as_bytes()[frac_index]
            } else {
                b'0'
            };
            if *mandatory || digit != b'0' {
                display_len = frac_index + 1;
            }
            frac_index += 1;
        }
    }

    let total_int_digits: usize = slot_texts.iter().map(|s| s.len()).sum();
    let mut out: Vec<u16> = Vec::new();
    let show_minus = auto_minus && (rounded.signum() != 0 || !section.has_digit_placeholder);
    if show_minus {
        out.push(b'-' as u16);
    }
    let mut slot_index = 0usize;
    let mut digit_rank = 0usize;
    let mut frac_index = 0usize;
    for (i, token) in tokens.iter().enumerate() {
        match token {
            Token::Literal(text) => out.extend_from_slice(text),
            Token::Digit { mandatory: _ } => {
                if i < int_token_count {
                    for ch in slot_texts[slot_index].bytes() {
                        if section.grouping
                            && digit_rank > 0
                            && (total_int_digits - digit_rank) % 3 == 0
                        {
                            out.push(b',' as u16);
                        }
                        out.push(ch as u16);
                        digit_rank += 1;
                    }
                    slot_index += 1;
                } else {
                    if frac_index < display_len {
                        out.push(frac_text.as_bytes()[frac_index] as u16);
                    }
                    frac_index += 1;
                }
            }
            Token::DecimalPoint => {
                if Some(i) == point_index {
                    if slot_texts.is_empty() && int_text != "0" {
                        push_ascii(&mut out, &int_text);
                    }
                    if display_len > 0 {
                        out.push(b'.' as u16);
                    }
                }
            }
            Token::CommaSeparator => {}
            Token::PercentSign => out.push(b'%' as u16),
            Token::PermilleSign => out.push(0x2030),
        }
    }
    out
}
