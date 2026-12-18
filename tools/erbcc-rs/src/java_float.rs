//! Java `Double.toString` 的等价实现（CONTRACT-RUSTFULL §6.2 K18）。
//!
//! 为什么需要它：语料里的浮点常量/折叠结果若要写成文本（`FormStringTerm.kt:98-109` 已记录
//! .NET 与 JVM 的文案差），Rust 的 `{}` 与 Java 的规则不同：Java 恒带小数点（`1.0`），
//! 且远离 1 的量级改用大写 `E` 记法（`1.0E-5`）；Rust 的 `{}` 是 `1`、`0.00001`。
//!
//! 本模块按 Java 规范复刻「最短可回环数字 + Java 展示规则」：
//! - `10^-3 <= |v| < 10^7`：定点，且小数部分至少一位（`1.0`、`0.001`、`123456.789`）；
//! - 其余量级：科学记数，一位整数位 + 至少一位小数 + 大写 `E`，指数不带 `+`（`1.0E7`、`1.0E-4`）；
//! - 特殊值：`NaN`、`Infinity`、`-Infinity`、`-0.0`。
//!
//! 已知边界（F-A-03，P1 待立项）：本函数直接把 Rust `format!("{:e}")` 的最短尾数重排为
//! Java 展示形，**未实现** Java `FloatingDecimal` 的候选选择；次正规区间、以及同一最短长度
//! 存在多个可回环十进制候选（tie-breaking）时，与 `Double.toString` 不等价。JDK17 实测锚：
//! `Double.toString(Double.MIN_VALUE)` = `"4.9E-324"`、`Double.toString(5e-324)` = `"4.9E-324"`；
//! Rust 侧 `format!("{:e}", 5e-324_f64)` 实测 = `"5e-324"`（rustc 1.99 复跑），经本函数尾数
//! 重排得到 `"5.0E-324"`，与 Java 的 `"4.9E-324"` 不等价。
//!
//! 影响面：`meta_build.rs` 五处浮点字面量元数据（约 :1300/:1319/:2773/:2975/:3004）与
//! `cmd/semdiff.rs` 的 float 子命令；当前 261116 干净语料的浮点常量多为常规量级，不触发。
//!
//! 处置授权（2026-12-10 lane fix-rustfront）：本轮**不移植** `FloatingDecimal`，仅诚实标注 +
//! 记待立项；后续要么引入与 Java 同算法的最短表示（或经 JVM/等价库），要么在次正规区间按
//! Java 规则特判并补全空间对拍（`devtools/erbcc_semantics_diff.py float`）。差异清单由该脚本固化。

const MAX_PLAIN_EXP10: i32 = 6; // |v| < 10^7 用定点
const MIN_PLAIN_EXP10: i32 = -3; // |v| >= 10^-3 用定点

/// 按 Java 规则把 f64 转成字符串。
pub fn java_double_to_string(v: f64) -> String {
    if v.is_nan() {
        return "NaN".to_string();
    }
    if v.is_infinite() {
        return if v > 0.0 { "Infinity" } else { "-Infinity" }.to_string();
    }
    if v == 0.0 {
        return if v.is_sign_negative() { "-0.0" } else { "0.0" }.to_string();
    }

    let neg = v.is_sign_negative();
    let abs = v.abs();

    // Rust 的 `{:e}` 给出最短尾数 + 十进制指数：如 "1.2345e-7"、"1e0"。
    // 注意：最短尾数选择不等价 Java FloatingDecimal（次正规 / tie 候选），见模块 KDoc
    // 「F-A-03 待立项」；本轮授权不移植，勿在此处临时特判冒充等价。
    let sci = format!("{:e}", abs);
    let (mant, exp) = sci.split_once('e').expect("LowerExp 形如 <mant>e<exp>");
    let exp: i32 = exp.parse().expect("十进制指数");
    let digits: String = mant.chars().filter(|c| *c != '.').collect();
    debug_assert!(!digits.is_empty() && !digits.starts_with('0'));
    // mant 已是 d.ddd 规格化尾数 ⇒ 首位数字的权重就是 10^exp
    let exp10 = exp;

    let mut out = String::new();
    if neg {
        out.push('-');
    }

    if (MIN_PLAIN_EXP10..=MAX_PLAIN_EXP10).contains(&exp10) {
        if exp10 >= 0 {
            let int_len = (exp10 + 1) as usize;
            if digits.len() <= int_len {
                out.push_str(&digits);
                for _ in 0..(int_len - digits.len()) {
                    out.push('0');
                }
                out.push_str(".0");
            } else {
                out.push_str(&digits[..int_len]);
                out.push('.');
                out.push_str(&digits[int_len..]);
            }
        } else {
            let zeros = (-exp10 - 1) as usize;
            out.push_str("0.");
            for _ in 0..zeros {
                out.push('0');
            }
            out.push_str(&digits);
        }
    } else {
        out.push_str(&digits[..1]);
        out.push('.');
        if digits.len() > 1 {
            out.push_str(&digits[1..]);
        } else {
            out.push('0');
        }
        out.push('E');
        out.push_str(&exp10.to_string());
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn integer_keeps_one_fraction_digit() {
        assert_eq!(java_double_to_string(1.0), "1.0");
        assert_eq!(java_double_to_string(0.0), "0.0");
        assert_eq!(java_double_to_string(-0.0), "-0.0");
        assert_eq!(java_double_to_string(100.0), "100.0");
    }

    #[test]
    fn plain_band_boundaries() {
        assert_eq!(java_double_to_string(0.001), "0.001");
        assert_eq!(java_double_to_string(0.0001), "1.0E-4");
        assert_eq!(java_double_to_string(1_000_000.0), "1000000.0");
        assert_eq!(java_double_to_string(10_000_000.0), "1.0E7");
    }

    #[test]
    fn fractions() {
        assert_eq!(java_double_to_string(0.1), "0.1");
        assert_eq!(java_double_to_string(1.5), "1.5");
        assert_eq!(java_double_to_string(123456.789), "123456.789");
    }

    #[test]
    fn specials() {
        assert_eq!(java_double_to_string(f64::NAN), "NaN");
        assert_eq!(java_double_to_string(f64::INFINITY), "Infinity");
        assert_eq!(java_double_to_string(f64::NEG_INFINITY), "-Infinity");
    }
}
