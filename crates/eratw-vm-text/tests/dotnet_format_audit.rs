//! `eratw-vm-text` `.NET` 数字格式对拍测试（`formatDotNet`，lane k1-number-format）。
//!
//! 期望值来自 Kotlin/JVM 活代码 oracle：
//! `fixtures/kernel-vectors/number-format/number_format_vectors.tsv`，由
//! `core-vm/src/jvmTest/kotlin/com/eratw/port/kernel/NumberFormatVectorsTest.kt` 直接调用
//! `formatDotNet`（PureMethods.kt）导出；离线入口是 `fixtures/kernel-vectors/number-format/gen/NumberFormatVectorsRun.kt`。
//!
//! 每行 6 列：`name value format_hex fn_hex result output_hex`；所有字符串字段都是
//! UTF-16LE 字节的小写十六进制（每个 code unit 4 个 hex 字符）。`result = ok` 时
//! `output_hex` 是返回值，`result = err` 时是 Kotlin `CodeEE.message` 原文。

use eratw_vm_text::dotnet_format::{format_dotnet, DotNetFormatError};

fn fixture(name: &str) -> String {
    let path = format!(
        "{}/../../fixtures/kernel-vectors/number-format/{name}",
        env!("CARGO_MANIFEST_DIR")
    );
    std::fs::read_to_string(&path).unwrap_or_else(|e| panic!("read {path}: {e}"))
}

/// UTF-16LE 字节的小写 hex → UTF-16 code unit 序列。
fn hex_le_units(hex: &str) -> Vec<u16> {
    assert!(hex.len() % 4 == 0, "unit hex length: {hex}");
    (0..hex.len() / 4)
        .map(|i| {
            let lo = u8::from_str_radix(&hex[i * 4..i * 4 + 2], 16).unwrap() as u16;
            let hi = u8::from_str_radix(&hex[i * 4 + 2..i * 4 + 4], 16).unwrap() as u16;
            lo | (hi << 8)
        })
        .collect()
}

/// UTF-16 code unit 序列 → UTF-16LE 字节的小写 hex（与 Kotlin `hexLe` 同口径）。
fn units_hex_le(units: &[u16]) -> String {
    let mut out = String::with_capacity(units.len() * 4);
    for &u in units {
        out.push_str(&format!("{:02x}{:02x}", u & 0xFF, u >> 8));
    }
    out
}

#[test]
fn vectors_match_kotlin_oracle() {
    let text = fixture("number_format_vectors.tsv");
    let mut total = 0usize;
    let mut ok_count = 0usize;
    let mut err_count = 0usize;
    for (lineno, line) in text.lines().enumerate() {
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        let cols: Vec<&str> = line.split('\t').collect();
        assert_eq!(
            cols.len(),
            6,
            "line {}: expected 6 columns, got {} ({line:?})",
            lineno + 1,
            cols.len()
        );
        let name = cols[0];
        let value: i64 = cols[1]
            .parse()
            .unwrap_or_else(|e| panic!("line {} {name}: bad value: {e}", lineno + 1));
        let format = hex_le_units(cols[2]);
        let fn_name = hex_le_units(cols[3]);
        let kind = cols[4];
        // 先自检 hex 列是合法 UTF-16LE 小写 hex（可逆）。
        let expected = hex_le_units(cols[5]);
        assert_eq!(
            units_hex_le(&expected),
            cols[5],
            "line {} {name}: output_hex is not canonical utf16le hex",
            lineno + 1
        );
        match format_dotnet(value, &format, &fn_name) {
            Ok(actual) => {
                assert_eq!(
                    kind, "ok",
                    "line {} {name}: Kotlin threw CodeEE but Rust returned Ok; value={value} format_hex={} fn_hex={}",
                    lineno + 1, cols[2], cols[3]
                );
                assert_eq!(
                    units_hex_le(&actual),
                    cols[5],
                    "line {} {name}: output mismatch; value={value} format_hex={} fn_hex={}",
                    lineno + 1,
                    cols[2],
                    cols[3]
                );
                ok_count += 1;
            }
            Err(DotNetFormatError { .. }) => {
                assert_eq!(
                    kind, "err",
                    "line {} {name}: Kotlin returned Ok but Rust returned Err; value={value} format_hex={} fn_hex={}",
                    lineno + 1, cols[2], cols[3]
                );
                let err = format_dotnet(value, &format, &fn_name).unwrap_err();
                let msg = err.message_units();
                assert_eq!(
                    units_hex_le(&msg),
                    cols[5],
                    "line {} {name}: error message mismatch; value={value} format_hex={} fn_hex={}",
                    lineno + 1,
                    cols[2],
                    cols[3]
                );
                err_count += 1;
            }
        }
        total += 1;
    }
    assert!(total >= 300, "expected >= 300 vectors, got {total}");
    assert!(
        ok_count > 0 && err_count > 0,
        "vector mix must include ok and err, got ok={ok_count} err={err_count}"
    );
}

#[test]
fn empty_format_is_i64_decimal() {
    assert_eq!(format_dotnet(0, &[], &[]).unwrap(), vec![b'0' as u16]);
    assert_eq!(
        format_dotnet(-1, &[], &[]).unwrap(),
        vec![b'-' as u16, b'1' as u16]
    );
    let expected: Vec<u16> = i64::MIN.to_string().bytes().map(|b| b as u16).collect();
    assert_eq!(format_dotnet(i64::MIN, &[], &[]).unwrap(), expected);
}

#[test]
fn lone_surrogate_and_astral_literals_preserved() {
    let mut fmt = vec![b'0' as u16, 0xD800, b'x' as u16];
    let out = format_dotnet(7, &fmt, &[]).unwrap();
    assert_eq!(out, vec![b'7' as u16, 0xD800, b'x' as u16]);
    fmt = vec![b'0' as u16, 0xD83D, 0xDE00];
    let out = format_dotnet(7, &fmt, &[]).unwrap();
    assert_eq!(out, vec![b'7' as u16, 0xD83D, 0xDE00]);
}

#[test]
fn illegal_standard_error_message_matches_kotlin_codeee() {
    let format: Vec<u16> = "Q9".bytes().map(|b| b as u16).collect();
    let fn_name: Vec<u16> = "MONEYSTR".bytes().map(|b| b as u16).collect();
    let err = format_dotnet(1, &format, &fn_name).unwrap_err();
    let msg: String = String::from_utf16(&err.message_units()).unwrap();
    assert_eq!(msg, "函数 MONEYSTR：第 2 个参数的数字格式串 \"Q9\" 非法");
}
