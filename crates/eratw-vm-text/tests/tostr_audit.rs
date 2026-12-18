//! `eratw-vm-text` TOSTR / MONEYSTR 对拍测试（lane k1-tostr-m1）。
//!
//! 期望值来自 Kotlin/JVM 活注册实现 oracle：
//! `fixtures/kernel-vectors/text-rng/tostr_vectors.tsv`，由
//! `core-vm/src/jvmTest/kotlin/com/eratw/port/kernel/TostrVectorsTest.kt` 直接调用
//! `BuiltinRegistry` 里注册的 TOSTR / MONEYSTR（`PureMethods.kt:1623-1628`、`:1836-1847`）导出；
//! 离线入口是 `fixtures/kernel-vectors/text-rng/gen/TostrVectorsRun.kt`。
//!
//! 每行 13 列（\t 分隔）：
//! `name fn argc arg0_kind arg0_int arg0_hex arg1_kind arg1_int arg1_hex label_hex label_first result output_hex`
//! 所有串字段都是 UTF-16LE 字节的小写十六进制（每个 code unit 4 个 hex 字符）；float 字段是
//! IEEE-754 64 位 `doubleToRawLongBits` 的 16 位小写 hex。`result = ok` 时 `output_hex` 是返回
//! 字符串，`result = err` 时是 Kotlin `CodeEE.message` 原文。

use std::collections::BTreeSet;

use eratw_vm_text::tostr::{moneystr, moneystr_args, tostr, tostr_args, TextArg, TostrError};

fn fixture(name: &str) -> String {
    let path = format!(
        "{}/../../fixtures/kernel-vectors/text-rng/{name}",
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

/// IEEE-754 64 位原始位的小写 hex → f64。
fn f64_from_bits_hex(hex: &str) -> f64 {
    assert_eq!(hex.len(), 16, "float bits hex length: {hex}");
    assert!(
        hex.bytes().all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b)),
        "float bits hex must be lowercase: {hex}"
    );
    f64::from_bits(u64::from_str_radix(hex, 16).unwrap())
}

/// ASCII/Unicode 文本 → UTF-16 code units（测试手写期望值用）。
fn u16s(s: &str) -> Vec<u16> {
    s.encode_utf16().collect()
}

fn message_text(err: &TostrError) -> String {
    String::from_utf16(&err.message_units()).expect("error message must be valid UTF-16")
}

/// 反查 `name` 列：向量名是 ASCII。`parse_arg` 校验 `kind` 与数值列的配套关系。
#[derive(Debug)]
enum Col {
    Absent,
    Null,
    Int(i64),
    Str(Vec<u16>),
    Float(f64),
}

fn parse_arg(kind: &str, int_text: &str, hex_text: &str, lineno: usize, name: &str) -> Col {
    match kind {
        "absent" => {
            assert_eq!(int_text, "-", "line {} {name}: absent slot int must be '-'", lineno + 1);
            assert_eq!(hex_text, "-", "line {} {name}: absent slot hex must be '-'", lineno + 1);
            Col::Absent
        }
        "null" => {
            assert_eq!(int_text, "-", "line {} {name}: null slot int must be '-'", lineno + 1);
            assert_eq!(hex_text, "-", "line {} {name}: null slot hex must be '-'", lineno + 1);
            Col::Null
        }
        "int" => {
            assert_eq!(hex_text, "-", "line {} {name}: int slot hex must be '-'", lineno + 1);
            Col::Int(
                int_text
                    .parse()
                    .unwrap_or_else(|e| panic!("line {} {name}: bad int {int_text:?}: {e}", lineno + 1)),
            )
        }
        "str" => {
            assert_eq!(int_text, "-", "line {} {name}: str slot int must be '-'", lineno + 1);
            assert_eq!(
                units_hex_le(&hex_le_units(hex_text)),
                hex_text,
                "line {} {name}: str hex must be canonical utf16le hex",
                lineno + 1
            );
            Col::Str(hex_le_units(hex_text))
        }
        "float" => {
            assert_eq!(int_text, "-", "line {} {name}: float slot int must be '-'", lineno + 1);
            Col::Float(f64_from_bits_hex(hex_text))
        }
        other => panic!("line {} {name}: unknown arg kind {other:?}", lineno + 1),
    }
}

fn text_arg(c: &Col) -> TextArg<'_> {
    match c {
        Col::Absent => panic!("absent slot must not be converted to a TextArg"),
        Col::Null => TextArg::Missing,
        Col::Int(v) => TextArg::Int(*v),
        Col::Str(v) => TextArg::Str(v),
        Col::Float(d) => TextArg::Float(*d),
    }
}

#[test]
fn vectors_match_kotlin_oracle() {
    let text = fixture("tostr_vectors.tsv");
    let mut total = 0usize;
    let mut ok_count = 0usize;
    let mut err_count = 0usize;
    let mut tostr_rows = 0usize;
    let mut moneystr_rows = 0usize;
    let mut str_rows = 0usize;
    let mut float_rows = 0usize;
    let mut null_rows = 0usize;
    let mut names: BTreeSet<String> = BTreeSet::new();

    for (lineno, line) in text.lines().enumerate() {
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        let cols: Vec<&str> = line.split('\t').collect();
        assert_eq!(
            cols.len(),
            13,
            "line {}: expected 13 columns, got {} ({line:?})",
            lineno + 1,
            cols.len()
        );
        let name = cols[0];
        assert!(
            names.insert(name.to_string()),
            "line {}: duplicate vector name {name:?}",
            lineno + 1
        );
        let fn_name = cols[1];
        let argc: usize = cols[2]
            .parse()
            .unwrap_or_else(|e| panic!("line {} {name}: bad argc: {e}", lineno + 1));
        assert!(
            argc == 1 || argc == 2,
            "line {} {name}: argc must be 1 or 2, got {argc}",
            lineno + 1
        );

        let a0 = parse_arg(cols[3], cols[4], cols[5], lineno, name);
        let a1 = parse_arg(cols[6], cols[7], cols[8], lineno, name);
        assert!(
            !matches!(a0, Col::Absent),
            "line {} {name}: arg0 must never be absent",
            lineno + 1
        );
        assert_eq!(
            argc == 2,
            !matches!(a1, Col::Absent),
            "line {} {name}: argc/arg1 presence mismatch",
            lineno + 1
        );

        let result = cols[11];
        assert!(
            result == "ok" || result == "err",
            "line {} {name}: result must be ok|err, got {result:?}",
            lineno + 1
        );
        let expected = hex_le_units(cols[12]);
        assert_eq!(
            units_hex_le(&expected),
            cols[12],
            "line {} {name}: output_hex is not canonical utf16le hex",
            lineno + 1
        );

        // 统计字段形态（按槽位，arg0/arg1 任一命中即计）。
        for col in [&a0, &a1] {
            match col {
                Col::Str(_) => str_rows += 1,
                Col::Float(_) => float_rows += 1,
                Col::Null => null_rows += 1,
                _ => {}
            }
        }

        let arg0 = text_arg(&a0);
        let arg1 = if argc == 2 { Some(text_arg(&a1)) } else { None };
        let mut args: Vec<TextArg<'_>> = Vec::with_capacity(argc);
        args.push(arg0);
        if let Some(arg) = arg1 {
            args.push(arg);
        }

        let outcome: Result<Vec<u16>, TostrError> = match fn_name {
            "TOSTR" => {
                assert_eq!(cols[9], "-", "line {} {name}: TOSTR label_hex must be '-'", lineno + 1);
                assert_eq!(cols[10], "-", "line {} {name}: TOSTR label_first must be '-'", lineno + 1);
                tostr_args(&args)
            }
            "MONEYSTR" => {
                let label = hex_le_units(cols[9]);
                assert_eq!(
                    units_hex_le(&label),
                    cols[9],
                    "line {} {name}: label_hex is not canonical utf16le hex",
                    lineno + 1
                );
                let first = match cols[10] {
                    "1" => true,
                    "0" => false,
                    other => panic!("line {} {name}: label_first must be 0|1, got {other:?}", lineno + 1),
                };
                moneystr_args(&args, &label, first)
            }
            other => panic!("line {} {name}: unknown fn {other:?}", lineno + 1),
        };

        match outcome {
            Ok(actual) => {
                assert_eq!(
                    result, "ok",
                    "line {} {name}: Kotlin threw CodeEE but Rust returned Ok; output_hex={}",
                    lineno + 1,
                    cols[12]
                );
                assert_eq!(
                    units_hex_le(&actual),
                    cols[12],
                    "line {} {name}: output mismatch; fn={fn_name} argc={argc}",
                    lineno + 1
                );
                ok_count += 1;
            }
            Err(err) => {
                assert_eq!(
                    result,
                    "err",
                    "line {} {name}: Kotlin returned ok but Rust returned Err {err:?}; expected_hex={}",
                    lineno + 1,
                    cols[12]
                );
                let msg = err.message_units();
                assert_eq!(
                    units_hex_le(&msg),
                    cols[12],
                    "line {} {name}: error message mismatch; fn={fn_name} argc={argc}",
                    lineno + 1
                );
                err_count += 1;
            }
        }

        match fn_name {
            "TOSTR" => tostr_rows += 1,
            "MONEYSTR" => moneystr_rows += 1,
            _ => {}
        }
        total += 1;
    }

    assert!(total >= 600, "expected >= 600 vectors, got {total}");
    assert!(
        ok_count > 0 && err_count > 0,
        "vector mix must include ok and err, got ok={ok_count} err={err_count}"
    );
    assert!(tostr_rows > 0 && moneystr_rows > 0, "both TOSTR and MONEYSTR rows required");
    assert!(str_rows > 0 && float_rows > 0 && null_rows > 0, "arg kind coverage incomplete: str={str_rows} float={float_rows} null={null_rows}");
    assert!(
        text.contains("00d8") || text.contains("00dc"),
        "fixture must cover lone UTF-16 surrogate code units"
    );
}

#[test]
fn tostr_plain_and_formatted_anchor_cases() {
    assert_eq!(tostr(0, None).unwrap(), u16s("0"));
    assert_eq!(tostr(-1, None).unwrap(), u16s("-1"));
    assert_eq!(tostr(i64::MAX, None).unwrap(), u16s("9223372036854775807"));
    assert_eq!(tostr(i64::MIN, None).unwrap(), u16s("-9223372036854775808"));
    // 空格式串与 Kotlin formatDotNet 的空格式分支同退十进制（PureMethods.kt:106-110）。
    assert_eq!(tostr(7, Some(&u16s(""))).unwrap(), u16s("7"));
    assert_eq!(tostr(7, Some(&u16s("-0"))).unwrap(), u16s("-7"));
    assert_eq!(tostr(255, Some(&u16s("X"))).unwrap(), u16s("FF"));
    assert_eq!(tostr(-7, Some(&u16s("D5"))).unwrap(), u16s("-00007"));
}

#[test]
fn moneystr_label_side_and_format_anchor_cases() {
    assert_eq!(moneystr(1234, None, &u16s("$"), true).unwrap(), u16s("$1234"));
    assert_eq!(moneystr(1234, None, &u16s("$"), false).unwrap(), u16s("1234$"));
    assert_eq!(moneystr(-7, None, &u16s(""), true).unwrap(), u16s("-7"));
    assert_eq!(moneystr(-7, None, &u16s(""), false).unwrap(), u16s("-7"));
    // 带格式：文本来自 formatDotNet("MONEYSTR" 的错误函数名)，标签按前置/后置包裹。
    assert_eq!(moneystr(12, Some(&u16s("D4")), &u16s("\u{00A5}"), false).unwrap(), u16s("0012\u{00A5}"));
    assert_eq!(moneystr(12, Some(&u16s("D4")), &u16s("\u{00A5}"), true).unwrap(), u16s("\u{00A5}0012"));
    assert_eq!(moneystr(1234, Some(&u16s("N0")), &u16s("$"), true).unwrap(), u16s("$1,234"));
}

#[test]
fn argument_errors_match_kotlin_messages() {
    // requiredValueArg: "{fn}函数: 第1个参数不能省略"（PureMethods.kt:84-85）。
    let e = tostr_args(&[]).unwrap_err();
    assert_eq!(e, TostrError::MissingArg { fn_name: "TOSTR", index: 0 });
    assert_eq!(message_text(&e), "TOSTR函数: 第1个参数不能省略");
    let label = u16s("$");
    let e = moneystr_args(&[], &label, true).unwrap_err();
    assert_eq!(e, TostrError::MissingArg { fn_name: "MONEYSTR", index: 0 });
    assert_eq!(message_text(&e), "MONEYSTR函数: 第1个参数不能省略");

    let e = tostr_args(&[TextArg::Missing]).unwrap_err();
    assert_eq!(e, TostrError::MissingArg { fn_name: "TOSTR", index: 0 });

    // iv: "函数参数类型错误：需要数值"（:48）；FloatV 与 StrV 都是它。
    let e = tostr_args(&[TextArg::Str(&u16s("abc"))]).unwrap_err();
    assert_eq!(e, TostrError::TypeNeedsNumber);
    assert_eq!(message_text(&e), "函数参数类型错误：需要数值");
    let e = tostr_args(&[TextArg::Float(f64::NAN)]).unwrap_err();
    assert_eq!(e, TostrError::TypeNeedsNumber);
    let e = tostr_args(&[TextArg::Other]).unwrap_err();
    assert_eq!(e, TostrError::TypeNeedsNumber);
    let e = moneystr_args(&[TextArg::Float(1.5)], &label, false).unwrap_err();
    assert_eq!(e, TostrError::TypeNeedsNumber);

    // sv: "函数参数类型错误：需要字符串"（:49）。
    let e = tostr_args(&[TextArg::Int(1), TextArg::Int(2)]).unwrap_err();
    assert_eq!(e, TostrError::TypeNeedsString);
    assert_eq!(message_text(&e), "函数参数类型错误：需要字符串");
    let e = tostr_args(&[TextArg::Int(1), TextArg::Float(1.5)]).unwrap_err();
    assert_eq!(e, TostrError::TypeNeedsString);
    let e = moneystr_args(&[TextArg::Int(1), TextArg::Other], &label, true).unwrap_err();
    assert_eq!(e, TostrError::TypeNeedsString);

    // 第 2 槽为空位/缺省时退 v.toString()，不读 sv。
    assert_eq!(tostr_args(&[TextArg::Int(1), TextArg::Missing]).unwrap(), u16s("1"));
    assert_eq!(tostr_args(&[TextArg::Int(1)]).unwrap(), u16s("1"));
    assert_eq!(
        moneystr_args(&[TextArg::Int(1), TextArg::Missing], &label, true).unwrap(),
        u16s("$1")
    );
}

#[test]
fn illegal_format_error_names_the_called_function() {
    let e = tostr(1, Some(&u16s("Q9"))).unwrap_err();
    assert_eq!(
        String::from_utf16(&e.message_units()).unwrap(),
        "函数 TOSTR：第 2 个参数的数字格式串 \"Q9\" 非法"
    );
    let label = u16s("$");
    let e = moneystr(1, Some(&u16s("Q9")), &label, true).unwrap_err();
    assert_eq!(
        String::from_utf16(&e.message_units()).unwrap(),
        "函数 MONEYSTR：第 2 个参数的数字格式串 \"Q9\" 非法"
    );
    // 槽位门面同样把格式错误归类到 InvalidFormat（附原 DotNetFormatError）。
    let e = tostr_args(&[TextArg::Int(1), TextArg::Str(&u16s("C1000001"))]).unwrap_err();
    assert!(matches!(e, TostrError::InvalidFormat(_)));
    assert_eq!(
        message_text(&e),
        "函数 TOSTR：第 2 个参数的数字格式串 \"C1000001\" 非法"
    );
    let e = moneystr_args(&[TextArg::Int(1), TextArg::Str(&u16s("B"))], &label, false).unwrap_err();
    assert!(matches!(e, TostrError::InvalidFormat(_)));
    assert_eq!(
        message_text(&e),
        "函数 MONEYSTR：第 2 个参数的数字格式串 \"B\" 非法"
    );
}

#[test]
fn surrogate_units_pass_through_label_and_format() {
    // 格式串里的孤立代理项字面量保留（to_string 不经 UTF-8 折叠）。
    let fmt = [b'0' as u16, 0xD800, b'x' as u16];
    assert_eq!(tostr(7, Some(&fmt)).unwrap(), vec![b'7' as u16, 0xD800, b'x' as u16]);
    // 货币标签里的代理项对/孤立代理项原样拼接。
    let label = [0xD83D, 0xDE00, 0xD800, 0x00A5];
    let mut expected = label.to_vec();
    expected.push(b'7' as u16);
    assert_eq!(moneystr(7, None, &label, true).unwrap(), expected);
    let mut expected_post = vec![b'7' as u16];
    expected_post.extend_from_slice(&label);
    assert_eq!(moneystr(7, None, &label, false).unwrap(), expected_post);
}
