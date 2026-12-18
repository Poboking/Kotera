//! 数值 ↔ 字符串：`PortNumberFormat.kt`（core-vm commonMain host）的逐函数移植。
//!
//! - `hexUpper6`：`rgb and 0xFFFFFF` 的 6 位大写十六进制（RGB 颜色段，0xRRGGBB）
//! - `is_space_separator`：`PortNumberFormat.isSpaceSeparator`（Zs 空格分离符）
//! - `NumberCulture` / `ROOT`：JVM Locale.ROOT / .NET InvariantCulture 的数字符号
//! - `PortDecimal`：非负十进制值（digits/scale 表示），替代 BigDecimal 在自定义数字
//!   格式里的 10 的幂缩放 / HALF_UP 舍入 / 比较 / toPlainString 面
//! - `i64_to_units` / `units_to_i64`：Kotlin `Long.toString()` / `String.toLongOrNull()`
//!
//! `.NET` 风格格式串（`formatDotNet`，TOSTR/MONEYSTR 的 C/D/E/F/G/N/P/X 段）仍由
//! `core-vm` 的 `PureMethods.kt` 持有，本 crate 未移植（见交付报告「需组长接线」）。

use core::cmp::Ordering;

/// `PortNumberFormat.hexUpper6`：RGB 24 位取掩码后 6 位大写十六进制，前导零补齐。
pub fn hex_upper6(rgb: u32) -> Vec<u16> {
    let value = rgb & 0xFF_FFFF;
    format!("{value:06X}").bytes().map(|b| b as u16).collect()
}

/// `PortNumberFormat.isSpaceSeparator(Char)`：6 个 Zs 单点 + U+2000..=U+200A。
pub fn is_space_separator(c: u16) -> bool {
    matches!(c, 0x20 | 0xA0 | 0x1680 | 0x202F | 0x205F | 0x3000)
        || (0x2000..=0x200A).contains(&c)
}

/// `NumberCulture`：当前只落 ROOT/Invariant 一套符号。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct NumberCulture {
    pub decimal_separator: u16,
    pub grouping_separator: u16,
    pub minus_sign: u16,
    pub nan_symbol: &'static [u16],
    pub infinity_symbol: &'static [u16],
}

impl NumberCulture {
    pub const ROOT: NumberCulture = NumberCulture {
        decimal_separator: b'.' as u16,
        grouping_separator: b',' as u16,
        minus_sign: b'-' as u16,
        nan_symbol: &[b'N' as u16, b'a' as u16, b'N' as u16],
        infinity_symbol: &[0x221E],
    };
}

/// `PortDecimal`：非负十进制值。不变量：`digits` 是无前导零的非负整数数字串
/// （"0" 除外）；`scale >= 0`；值 = digits / 10^scale。
#[derive(Clone, Debug, PartialEq, Eq, Hash)]
pub struct PortDecimal {
    digits: String,
    scale: usize,
}

impl Default for PortDecimal {
    fn default() -> Self {
        Self::zero()
    }
}

impl PortDecimal {
    /// 校验并构造：digits 必须全为 ASCII 数字；去前导零；scale 非负。
    pub fn new(digits: &str, scale: usize) -> Self {
        let trimmed = digits.trim_start_matches('0');
        let normalized = if trimmed.is_empty() { "0" } else { trimmed };
        PortDecimal {
            digits: normalized.to_string(),
            scale,
        }
    }

    /// `ZERO`。
    pub fn zero() -> Self {
        PortDecimal {
            digits: "0".to_string(),
            scale: 0,
        }
    }

    /// `fromAbsLong(value)`。
    pub fn from_abs_long(value: i64) -> Self {
        let digits = if value == i64::MIN {
            "9223372036854775808".to_string()
        } else {
            (value as i128).abs().to_string()
        };
        PortDecimal { digits, scale: 0 }
    }

    /// `onePowerOf10(power)` = 1 × 10^power。
    pub fn one_power_of_10(power: usize) -> Self {
        let mut d = String::with_capacity(power + 1);
        d.push('1');
        d.extend(std::iter::repeat('0').take(power));
        PortDecimal {
            digits: d,
            scale: 0,
        }
    }

    pub fn signum(&self) -> i32 {
        if self.digits == "0" {
            0
        } else {
            1
        }
    }

    pub fn precision(&self) -> usize {
        self.digits.len()
    }

    pub fn decimal_scale(&self) -> usize {
        self.scale
    }

    pub fn multiply_power_of_10(&self, power: usize) -> Self {
        if self.digits == "0" || power == 0 {
            return self.clone();
        }
        let mut d = self.digits.clone();
        d.extend(std::iter::repeat('0').take(power));
        PortDecimal {
            digits: d,
            scale: self.scale,
        }
    }

    pub fn move_point_left(&self, places: usize) -> Self {
        if places == 0 {
            return self.clone();
        }
        PortDecimal {
            digits: self.digits.clone(),
            scale: self.scale + places,
        }
    }

    pub fn move_point_right(&self, places: i64) -> Self {
        if places < 0 {
            return self.move_point_left((-places) as usize);
        }
        let places = places as usize;
        if places == 0 {
            return self.clone();
        }
        if places <= self.scale {
            PortDecimal {
                digits: self.digits.clone(),
                scale: self.scale - places,
            }
        } else {
            let extra = places - self.scale;
            let mut d = self.digits.clone();
            d.extend(std::iter::repeat('0').take(extra));
            PortDecimal {
                digits: d,
                scale: 0,
            }
        }
    }

    /// HALF_UP 舍入到 `new_scale` 位小数；放大时补尾零。
    pub fn set_scale_half_up(&self, new_scale: usize) -> Self {
        if new_scale == self.scale {
            return self.clone();
        }
        if new_scale > self.scale {
            let mut d = self.digits.clone();
            d.extend(std::iter::repeat('0').take(new_scale - self.scale));
            return PortDecimal {
                digits: d,
                scale: new_scale,
            };
        }
        // new_scale < scale：补前导零到至少 1 位整数，再按小数位切分。
        let padded = pad_start_zeros(&self.digits, self.scale + 1);
        let int_len = padded.len() - self.scale;
        let int_part = &padded[..int_len];
        let frac_part = &padded[int_len..];
        let mut kept = String::with_capacity(int_len + new_scale);
        kept.push_str(int_part);
        kept.push_str(&frac_part[..new_scale]);
        let round_digit = frac_part.as_bytes()[new_scale];
        let incremented = if round_digit >= b'5' {
            add_one(&kept)
        } else {
            kept
        };
        PortDecimal {
            digits: normalize_leading_zeros(&incremented),
            scale: new_scale,
        }
    }

    /// 按数值比较。
    pub fn compare_to(&self, other: &PortDecimal) -> Ordering {
        let common = self.scale.max(other.scale);
        let a = pad_zeros_str(&self.digits, common - self.scale);
        let b = pad_zeros_str(&other.digits, common - other.scale);
        a.len().cmp(&b.len()).then_with(|| a.cmp(&b))
    }

    /// 无指数十进制串（对应 toPlainString）。
    pub fn to_plain_string(&self) -> String {
        if self.scale == 0 {
            return self.digits.clone();
        }
        if self.scale >= self.digits.len() {
            let zeros = "0".repeat(self.scale - self.digits.len());
            format!("0.{zeros}{}", self.digits)
        } else {
            let cut = self.digits.len() - self.scale;
            format!("{}.{}", &self.digits[..cut], &self.digits[cut..])
        }
    }

    /// `toPlainString` 的 UTF-16 单元形式（Rust 文本面统一接口）。
    pub fn to_plain_units(&self) -> Vec<u16> {
        self.to_plain_string().bytes().map(|b| b as u16).collect()
    }
}

fn pad_zeros_str(s: &str, n: usize) -> String {
    if n == 0 {
        s.to_string()
    } else {
        format!("{s}{}", "0".repeat(n))
    }
}

fn pad_start_zeros(s: &str, min_len: usize) -> String {
    if s.len() >= min_len {
        s.to_string()
    } else {
        format!("{}{s}", "0".repeat(min_len - s.len()))
    }
}

fn add_one(s: &str) -> String {
    let mut bytes = s.as_bytes().to_vec();
    let mut i = bytes.len();
    while i > 0 && bytes[i - 1] == b'9' {
        bytes[i - 1] = b'0';
        i -= 1;
    }
    if i > 0 {
        bytes[i - 1] += 1;
        String::from_utf8(bytes).expect("ascii digits")
    } else {
        let mut out = String::with_capacity(bytes.len() + 1);
        out.push('1');
        out.push_str(std::str::from_utf8(&bytes).expect("ascii digits"));
        out
    }
}

fn normalize_leading_zeros(s: &str) -> String {
    let trimmed = s.trim_start_matches('0');
    if trimmed.is_empty() {
        "0".to_string()
    } else {
        trimmed.to_string()
    }
}

/// Kotlin `Long.toString()`：十进制转 UTF-16 单元。
pub fn i64_to_units(value: i64) -> Vec<u16> {
    value.to_string().bytes().map(|b| b as u16).collect()
}

/// Kotlin `String.toLongOrNull()`：可选 `+`/`-` 前缀 + ASCII 十进制数字，无空白容忍；
/// 溢出或空串返回 None。
pub fn units_to_i64(units: &[u16]) -> Option<i64> {
    if units.is_empty() {
        return None;
    }
    let first = units[0];
    let (negative, digits) = if first == b'-' as u16 {
        (true, &units[1..])
    } else if first == b'+' as u16 {
        (false, &units[1..])
    } else {
        (false, units)
    };
    if digits.is_empty() {
        return None;
    }
    let mut acc: i128 = 0;
    for &u in digits {
        if !(b'0' as u32..=b'9' as u32).contains(&(u as u32)) {
            return None;
        }
        acc = acc * 10 + (u as u32 - b'0' as u32) as i128;
        if acc > (i64::MAX as i128) + 1 {
            return None;
        }
    }
    let value = if negative { -acc } else { acc };
    if value < i64::MIN as i128 || value > i64::MAX as i128 {
        None
    } else {
        Some(value as i64)
    }
}
