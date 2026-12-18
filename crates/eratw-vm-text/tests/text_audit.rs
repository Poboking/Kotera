//! `eratw-vm-text` 对拍测试：全部期望值来自 Kotlin/JDK 导出的向量
//! （`fixtures/kernel-vectors/text-rng/`，由 `gen/TextOracle.java` 生成；
//! `text_vectors.tsv` 另由 `core-vm` 的 `TextVectorsTest.kt` 直接调 Kotlin 活代码导出），
//! 以及 JDK17 直接探针（LowerProbe，见交付报告）。

use eratw_vm_text::case::{case_rows, lower_units, upper_units};
use eratw_vm_text::cp932::{
    decode, decode_strict, encode_replace, encode_strict, lead_bytes, table_stats,
    DecodeErrorKind, DECODE_REPLACEMENT, REPLACEMENT,
};
use eratw_vm_text::number::{
    hex_upper6, i64_to_units, is_space_separator, units_to_i64, NumberCulture, PortDecimal,
};
use eratw_vm_text::trim::{is_whitespace_unit, trim_end_units, trim_start_units, trim_units,
    whitespace_range_table};
use eratw_vm_text::width::{cell_of, display_cells, is_full_width, is_half_width, of_code_point,
    display_code_point};
use eratw_vm_text::units::{
    char_count, code_point_at, code_point_before, code_point_count, compare_units, len_units,
    substring_units,
};
use std::cmp::Ordering;

fn fixture(name: &str) -> String {
    let path = format!(
        "{}/../../fixtures/kernel-vectors/text-rng/{name}",
        env!("CARGO_MANIFEST_DIR")
    );
    std::fs::read_to_string(&path).unwrap_or_else(|e| panic!("read {path}: {e}"))
}

fn hex_units(hex: &str) -> Vec<u16> {
    assert!(hex.len() % 4 == 0, "unit hex length: {hex}");
    (0..hex.len())
        .step_by(4)
        .map(|i| u16::from_str_radix(&hex[i..i + 4], 16).unwrap())
        .collect()
}

fn hex_bytes(hex: &str) -> Vec<u8> {
    assert!(hex.len() % 2 == 0, "byte hex length: {hex}");
    (0..hex.len())
        .step_by(2)
        .map(|i| u8::from_str_radix(&hex[i..i + 2], 16).unwrap())
        .collect()
}

fn units_to_hex(units: &[u16]) -> String {
    units.iter().map(|u| format!("{u:04X}")).collect()
}

fn cp_units(cp: u32) -> Vec<u16> {
    if cp >= 0x10000 {
        let v = cp - 0x10000;
        vec![(0xD800 + (v >> 10)) as u16, (0xDC00 + (v & 0x3FF)) as u16]
    } else {
        vec![cp as u16]
    }
}

#[test]
fn units_basics() {
    let s = [0x0041, 0xD83D, 0xDE00, 0x0042];
    assert_eq!(len_units(&s), 4);
    assert_eq!(substring_units(&s, 1, 3), &[0xD83D, 0xDE00]);
    assert_eq!(compare_units(&s[..2], &s[..3]), Ordering::Less);
    assert_eq!(compare_units(&s, &s), Ordering::Equal);
    assert_eq!(code_point_at(&s, 0), 0x41);
    assert_eq!(code_point_at(&s, 1), 0x1F600);
    assert_eq!(code_point_at(&s, 2), 0xDE00); // 低代理项：按 unit 返回
    assert_eq!(char_count(0x1F600), 2);
    assert_eq!(char_count(0xD83D), 1);
    assert_eq!(code_point_before(&s, 3), (0x1F600, 1));
    assert_eq!(code_point_before(&s, 4), (0x42, 3));
    assert_eq!(code_point_count(&s, 0, 4), 3);
}

#[test]
fn case_table_every_row_matches_kotlin_export() {
    let text = fixture("case_table.tsv");
    let mut lower_rows = 0usize;
    let mut upper_rows = 0usize;
    for line in text.lines() {
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        let mut cols = line.split('\t');
        let kind = cols.next().unwrap();
        let cp = u32::from_str_radix(cols.next().unwrap(), 16).unwrap();
        let want = hex_units(cols.next().unwrap());
        let input = cp_units(cp);
        match kind {
            "L" => {
                let got = lower_units(&input);
                assert_eq!(units_to_hex(&got), units_to_hex(&want), "lower U+{cp:04X}");
                lower_rows += 1;
            }
            "U" => {
                let got = upper_units(&input);
                assert_eq!(units_to_hex(&got), units_to_hex(&want), "upper U+{cp:04X}");
                upper_rows += 1;
            }
            other => panic!("unknown kind {other}"),
        }
    }
    let (l, u) = case_rows();
    assert_eq!(lower_rows, l);
    assert_eq!(upper_rows, u);
    assert!(lower_rows > 100 && upper_rows > 100, "table looks too small");
}

#[test]
fn case_identity_and_lone_surrogates() {
    assert_eq!(upper_units(&[b'1' as u16, 0x4E00, 0xFFFF]), vec![b'1' as u16, 0x4E00, 0xFFFF]);
    // 孤立代理项原样保留。
    assert_eq!(upper_units(&[0xD800]), vec![0xD800]);
    assert_eq!(lower_units(&[0xDC00]), vec![0xDC00]);
    // 非代理补充码点经表外恒等。
    let emoji = [0xD83D, 0xDE00];
    assert_eq!(upper_units(&emoji), emoji);
    assert_eq!(lower_units(&emoji), emoji);
}

#[test]
fn case_context_final_sigma_matches_jdk17_probe() {
    // JDK17 `toLowerCase(Locale.ROOT)` 探针（LowerProbe.java），输入 → 输出。
    let cases: &[(&[u16], &[u16])] = &[
        (&[0x03A3], &[0x03C3]),
        (&[0x0391, 0x03A3], &[0x03B1, 0x03C2]),
        (&[0x0391, 0x03A3, 0x0391], &[0x03B1, 0x03C3, 0x03B1]),
        (&[0x0391, 0x03A3, 0x002E], &[0x03B1, 0x03C2, 0x002E]),
        (&[0x0391, 0x03A3, 0x0027], &[0x03B1, 0x03C2, 0x0027]),
        (&[0x0391, 0x03A3, 0x2019], &[0x03B1, 0x03C2, 0x2019]),
        (&[0x0391, 0x03A3, 0x0301], &[0x03B1, 0x03C2, 0x0301]),
        (&[0x0391, 0x03A3, 0x0301, 0x0391], &[0x03B1, 0x03C3, 0x0301, 0x03B1]),
        (&[0x0391, 0x03A3, 0x0020, 0x0031], &[0x03B1, 0x03C2, 0x0020, 0x0031]),
        (&[0x0391, 0x03A3, 0x0020, 0x0391], &[0x03B1, 0x03C2, 0x0020, 0x03B1]),
        (&[0x0027, 0x03A3], &[0x0027, 0x03C3]),
        (&[0x0041, 0x03A3], &[0x0061, 0x03C2]),
        (&[0x03A3, 0x03A3], &[0x03C3, 0x03C2]),
        (&[0x0391, 0x03A3, 0x0301, 0x002E], &[0x03B1, 0x03C2, 0x0301, 0x002E]),
        (&[0x0391, 0x03A3, 0x0301, 0x0301], &[0x03B1, 0x03C2, 0x0301, 0x0301]),
        (&[0x0391, 0x03A3, 0xFF21], &[0x03B1, 0x03C3, 0xFF41]),
        (&[0x03A3, 0x0391], &[0x03C3, 0x03B1]),
        (&[0x03A3, 0x0301], &[0x03C3, 0x0301]),
        (&[0x0391, 0x03A3, 0x0301, 0x0301, 0x0391], &[0x03B1, 0x03C3, 0x0301, 0x0301, 0x03B1]),
    ];
    for (input, want) in cases {
        let got = lower_units(input);
        assert_eq!(units_to_hex(&got), units_to_hex(want), "lower {input:?}");
    }
    // uppercase 的上下文无关性探针。
    assert_eq!(upper_units(&[0x03A3, 0x03A3]), vec![0x03A3, 0x03A3]);
    assert_eq!(upper_units(&[0x03A3, 0x0391]), vec![0x03A3, 0x0391]);
}

#[test]
fn width_ranges_full_sweep() {
    let text = fixture("width_ranges.tsv");
    let mut checked = 0usize;
    for line in text.lines() {
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        let cols: Vec<&str> = line.split('\t').collect();
        assert_eq!(cols.len(), 4, "width_ranges row: {line}");
        let kind = cols[0];
        let lo = u32::from_str_radix(cols[1], 16).unwrap();
        let hi = u32::from_str_radix(cols[2], 16).unwrap();
        let width: usize = cols[3].parse().unwrap();
        for cp in lo..=hi {
            let units = cp_units(cp);
            let got = match kind {
                "OF" => cell_of(&units),
                "DISP" => display_cells(&units),
                other => panic!("unknown width kind {other}"),
            };
            assert_eq!(got, width, "{kind} U+{cp:04X}");
            if cp < 0x10000 {
                let expect_half = width == 1 && kind == "OF";
                if kind == "OF" {
                    assert_eq!(is_half_width(cp as i32), expect_half, "is_half_width U+{cp:04X}");
                    assert_eq!(is_full_width(cp as i32), !expect_half, "is_full_width U+{cp:04X}");
                }
            }
            checked += 1;
        }
    }
    assert!(checked > 2_000_000, "sweep should cover OF+DISP over full range, got {checked}");
    // 逐码点函数直测。
    assert_eq!(of_code_point(0x09), 1);
    assert_eq!(display_code_point(0x09), 8);
    assert_eq!(of_code_point(0x1F600), 2);
    assert_eq!(display_code_point(0x1F600), 4);
    assert_eq!(of_code_point(0xD800), 2);
    assert_eq!(display_code_point(0xD800), 2);
    assert_eq!(is_half_width(0x7F), true);
    assert_eq!(is_half_width(0x80), true);
    assert_eq!(is_half_width(0xA5), true);
    assert_eq!(is_half_width(0x203E), true);
    assert_eq!(is_half_width(0x203F), false);
    assert_eq!(is_full_width(0x3000), true);
}

#[test]
fn width_named_vectors_match_kotlin() {
    let inputs = fixture("width_inputs.tsv");
    let vectors = fixture("width_vectors.tsv");
    let mut map = std::collections::HashMap::new();
    for line in inputs.lines() {
        if line.is_empty() {
            continue;
        }
        let mut cols = line.split('\t');
        let name = cols.next().unwrap().to_string();
        let units = hex_units(cols.next().unwrap_or(""));
        map.insert(name, units);
    }
    let mut n = 0usize;
    for line in vectors.lines() {
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        let cols: Vec<&str> = line.split('\t').collect();
        assert_eq!(cols.len(), 3);
        let units = map.get(cols[0]).unwrap_or_else(|| panic!("missing input {}", cols[0]));
        let want_of: usize = cols[1].parse().unwrap();
        let want_disp: usize = cols[2].parse().unwrap();
        assert_eq!(cell_of(units), want_of, "of {}", cols[0]);
        assert_eq!(display_cells(units), want_disp, "displayCells {}", cols[0]);
        n += 1;
    }
    assert!(n >= 30, "only {n} width vectors");
}

#[test]
fn trim_matches_kotlin_whitespace_table() {
    let text = fixture("whitespace_ranges.tsv");
    let mut table = Vec::new();
    for line in text.lines() {
        if line.trim().is_empty() {
            continue;
        }
        let mut cols = line.split('\t');
        let lo = u16::from_str_radix(cols.next().unwrap(), 16).unwrap();
        let hi = u16::from_str_radix(cols.next().unwrap(), 16).unwrap();
        table.push((lo, hi));
    }
    assert_eq!(whitespace_range_table(), table.as_slice());
    for &(lo, hi) in &table {
        for u in lo..=hi {
            assert!(is_whitespace_unit(u), "U+{u:04X} should be whitespace");
        }
        if lo > 0 {
            assert!(!is_whitespace_unit(lo - 1), "U+{:04X} should not be whitespace", lo - 1);
        }
        if hi < u16::MAX {
            assert!(!is_whitespace_unit(hi + 1), "U+{:04X} should not be whitespace", hi + 1);
        }
    }
    let s = [0x0020, 0x3000, 0x0041, 0x0042, 0x0009, 0x00A0];
    assert_eq!(trim_start_units(&s), &s[2..]);
    assert_eq!(trim_end_units(&s), &s[..4]);
    assert_eq!(trim_units(&s), &s[2..4]);
    assert_eq!(trim_units(&[0x3000, 0x3000]), &[] as &[u16]);
    // NBSP 属于 Kotlin Char.isWhitespace 集合（umed）→ 也 trim。
    assert_eq!(trim_units(&[0x00A0, 0x0041, 0x00A0]), &[0x0041]);
    // U+200B ZWSP 不是 Kotlin whitespace。
    assert_eq!(trim_units(&[0x200B, 0x0041, 0x200B]), &[0x200B, 0x0041, 0x200B]);
}

#[test]
fn cp932_decode_grid_65792_rows_all_match_jdk() {
    let text = fixture("cp932_decode_grid.tsv");
    let mut rows = 0usize;
    let mut ok_rows = 0usize;
    for line in text.lines() {
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        let mut cols = line.split('\t');
        let seq_hex = cols.next().unwrap();
        let units_hex = cols.next().unwrap();
        let ok = cols.next().unwrap() == "1";
        let bytes = hex_bytes(seq_hex);
        let want = hex_units(units_hex);
        let got = decode(&bytes);
        assert_eq!(units_to_hex(&got), units_to_hex(&want), "decode {seq_hex} (lenient)");
        match decode_strict(&bytes) {
            Ok(strict_units) => {
                assert!(ok, "strict unexpectedly ok for {seq_hex}");
                assert_eq!(strict_units, want, "decode {seq_hex} (strict)");
            }
            Err(_) => assert!(!ok, "strict unexpectedly failed for {seq_hex}"),
        }
        rows += 1;
        if ok {
            ok_rows += 1;
        }
    }
    assert_eq!(rows, 65_792, "decode grid must be 256 single + 65536 double bytes");
    assert!(ok_rows > 7_000, "strict-ok rows: {ok_rows}");
}

#[test]
fn cp932_decode_error_offsets_and_kinds() {
    // 孤立 lead 在末尾 → malformed at offset。
    let e = decode_strict(&[0x41, 0x81]).unwrap_err();
    assert_eq!(e.offset, 1);
    assert_eq!(e.kind, DecodeErrorKind::Malformed);
    // lead + 单字节 → malformed at offset 1，单字节在 lenient 下被重新处理。
    assert_eq!(decode(&[0x81, 0x30]), vec![DECODE_REPLACEMENT, 0x30]);
    assert_eq!(decode_strict(&[0x81, 0x30]).unwrap_err().kind, DecodeErrorKind::Malformed);
    // 两个连续 lead 且组合未映射（0x81E9 非映射）→ 每个都孤立 → 两个替换符。
    assert_eq!(decode(&[0x81, 0xE9]), vec![DECODE_REPLACEMENT, DECODE_REPLACEMENT]);
    // lead + 非法单字节（0xFD 等）→ lenient 只出一个替换符（吃 2 字节）。
    assert_eq!(decode(&[0x81, 0xFD]), vec![DECODE_REPLACEMENT]);
    assert_eq!(decode(&[0xFC, 0xFC]), vec![DECODE_REPLACEMENT, DECODE_REPLACEMENT]);
    // 合法 lead 对（0x8140 → U+3000）。
    assert_eq!(decode_strict(&[0x81, 0x40]).unwrap(), vec![0x3000]);
    assert_eq!(decode_strict(&[0xA1]).unwrap(), vec![0xFF61]);
    assert_eq!(decode_strict(&[0xDF]).unwrap(), vec![0xFF9F]);
}

#[test]
fn cp932_encode_matches_jdk_report_table() {
    let text = fixture("cp932_encode.tsv");
    let mut rows = 0usize;
    for line in text.lines() {
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        let mut cols = line.split('\t');
        let cp = u32::from_str_radix(cols.next().unwrap(), 16).unwrap();
        let want = hex_bytes(cols.next().unwrap());
        let units = cp_units(cp);
        let got = encode_strict(&units).unwrap_or_else(|e| panic!("encode U+{cp:04X}: {e:?}"));
        assert_eq!(got, want, "encode U+{cp:04X}");
        assert_eq!(encode_replace(&units), want, "encode_replace U+{cp:04X}");
        rows += 1;
    }
    assert!(rows > 9_000, "encode table rows: {rows}");
    let (pairs, leads, encodes) = table_stats();
    assert!(pairs > 7_000, "decode pairs {pairs}");
    assert_eq!(leads, lead_bytes().len());
    assert!(leads >= 50, "lead bytes {leads}");
    assert_eq!(encodes, rows);
}

#[test]
fn cp932_replace_probes_match_jdk() {
    let text = fixture("cp932_replace_probes.tsv");
    for line in text.lines() {
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        let mut cols = line.split('\t');
        let seq = cols.next().unwrap();
        let want = hex_bytes(cols.next().unwrap());
        // 输入串是 UTF-16 单元十六进制（如 D83DDE00 → 代理对）。
        let units = hex_units(seq);
        let got = encode_replace(&units);
        assert_eq!(got, want, "replace probe {seq}");
        // 只要能整串编码，strict 必与 replace 一致；否则 strict 报错。
        if want.iter().any(|&b| b == REPLACEMENT as u8) {
            assert!(encode_strict(&units).is_err(), "strict should reject {seq}");
        } else {
            assert_eq!(encode_strict(&units).unwrap(), got, "strict probe {seq}");
        }
    }
    // 单独验证两个不可映射码点的 REPLACE 输出各占一个 '?'。
    assert_eq!(encode_replace(&[0xD83D, 0xDE00]), vec![0x3F]);
    assert_eq!(encode_replace(&[0xD800]), vec![0x3F]);
    assert_eq!(encode_replace(&[0x41, 0xD83D, 0x42]), vec![0x41, 0x3F, 0x42]);
    // 0x80 / 0xA0 / 0x130 / 0x2212 / 0xDF 均不可映射。
    for cp in [0x80u16, 0xA0, 0x130, 0x2212, 0xDF] {
        assert_eq!(encode_replace(&[cp]), vec![0x3F], "U+{cp:04X}");
        assert!(encode_strict(&[cp]).is_err(), "U+{cp:04X} strict");
    }
    // 编码-解码可逆性抽查（RFC 有效对）：日文假名、汉字、半角片假名。
    for s in ["こんにちは", "漢字", "ｶﾀｶﾅ", "ABC123", "～"] {
        let units: Vec<u16> = s.encode_utf16().collect();
        let bytes = encode_strict(&units).unwrap();
        assert_eq!(decode_strict(&bytes).unwrap(), units, "roundtrip {s}");
    }
    // JDK windows-31j 的非对称点：U+203E（‾）编码成 0x7E，但 0x7E 解码回 ASCII '~'（U+007E）。
    assert_eq!(encode_strict(&[0x203E]).unwrap(), vec![0x7E]);
    assert_eq!(decode_strict(&[0x7E]).unwrap(), vec![0x007E]);
}

#[test]
fn number_hex_and_space_separator() {
    assert_eq!(units_to_hex(&hex_upper6(0x123)), "003000300030003100320033"); // "000123"
    assert_eq!(String::from_utf16(&hex_upper6(0xFF123456)).unwrap(), "123456");
    assert_eq!(String::from_utf16(&hex_upper6(0xFFFFFF)).unwrap(), "FFFFFF");
    assert_eq!(String::from_utf16(&hex_upper6(0)).unwrap(), "000000");
    for c in [0x20u16, 0xA0, 0x1680, 0x2000, 0x200A, 0x202F, 0x205F, 0x3000] {
        assert!(is_space_separator(c), "U+{c:04X}");
    }
    for c in [0x09u16, 0x1F, 0x21, 0x200B, 0x2028, 0x3001] {
        assert!(!is_space_separator(c), "U+{c:04X}");
    }
    let root = NumberCulture::ROOT;
    assert_eq!(root.decimal_separator, b'.' as u16);
    assert_eq!(root.grouping_separator, b',' as u16);
    assert_eq!(root.minus_sign, b'-' as u16);
    assert_eq!(root.nan_symbol, &[b'N' as u16, b'a' as u16, b'N' as u16]);
    assert_eq!(root.infinity_symbol, &[0x221E]);
}

#[test]
fn port_decimal_ops() {
    let z = PortDecimal::zero();
    assert_eq!(z.to_plain_string(), "0");
    assert_eq!(z.signum(), 0);
    assert_eq!(z.precision(), 1);

    let p = PortDecimal::from_abs_long(12345);
    assert_eq!(p.to_plain_string(), "12345");
    assert_eq!(p.signum(), 1);
    assert_eq!(p.precision(), 5);
    assert_eq!(PortDecimal::from_abs_long(i64::MIN).to_plain_string(), "9223372036854775808");

    // multiplyPowerOf10 / 零特判。
    assert_eq!(p.multiply_power_of_10(2).to_plain_string(), "1234500");
    assert_eq!(z.multiply_power_of_10(5).to_plain_string(), "0");

    // movePointLeft / Right。
    let d = PortDecimal::new("123", 2); // 1.23
    assert_eq!(d.to_plain_string(), "1.23");
    assert_eq!(d.move_point_left(2).to_plain_string(), "0.0123");
    assert_eq!(d.move_point_right(1).to_plain_string(), "12.3");
    assert_eq!(d.move_point_right(7).to_plain_string(), "12300000");
    assert_eq!(d.move_point_right(-3).to_plain_string(), "0.00123");
    assert_eq!(PortDecimal::new("5", 0).move_point_left(4).to_plain_string(), "0.0005");

    // setScaleHalfUp：0.125 → 0.13（HALF_UP）；0.124 → 0.12；尾部零补齐。
    let r = PortDecimal::new("125", 3);
    assert_eq!(r.set_scale_half_up(2).to_plain_string(), "0.13");
    assert_eq!(PortDecimal::new("124", 3).set_scale_half_up(2).to_plain_string(), "0.12");
    assert_eq!(PortDecimal::new("999", 2).set_scale_half_up(0).to_plain_string(), "10");
    assert_eq!(PortDecimal::new("9999", 2).set_scale_half_up(1).to_plain_string(), "100.0");
    assert_eq!(PortDecimal::new("5", 0).set_scale_half_up(3).to_plain_string(), "5.000");
    assert_eq!(PortDecimal::new("5", 1).set_scale_half_up(2).to_plain_string(), "0.50");

    // compareTo：对齐 scale 后数值比较。
    let a = PortDecimal::new("10", 1); // 1.0
    let b = PortDecimal::new("100", 2); // 1.00
    assert_eq!(a.compare_to(&b), Ordering::Equal);
    assert_eq!(a.compare_to(&PortDecimal::new("11", 1)), Ordering::Less);
    assert_eq!(PortDecimal::new("2", 0).compare_to(&PortDecimal::new("199", 2)), Ordering::Greater);
    assert_eq!(PortDecimal::new("0", 0).compare_to(&PortDecimal::new("1", 0)), Ordering::Less);
    assert_eq!(PortDecimal::new("0", 0).signum(), 0);

    assert_eq!(PortDecimal::one_power_of_10(3).to_plain_string(), "1000");
    assert_eq!(PortDecimal::one_power_of_10(0).to_plain_string(), "1");
}

#[test]
fn i64_units_conversions() {
    for v in [0i64, 1, -1, 42, -42, i64::MAX, i64::MIN] {
        assert_eq!(units_to_i64(&i64_to_units(v)), Some(v), "{v}");
    }
    let u = |s: &str| s.encode_utf16().collect::<Vec<u16>>();
    assert_eq!(units_to_i64(&u("+5")), Some(5));
    assert_eq!(units_to_i64(&u("-0")), Some(0));
    assert_eq!(units_to_i64(&u("")), None);
    assert_eq!(units_to_i64(&u("+")), None);
    assert_eq!(units_to_i64(&u("-")), None);
    assert_eq!(units_to_i64(&u(" 5")), None);
    assert_eq!(units_to_i64(&u("5 ")), None);
    assert_eq!(units_to_i64(&u("1_000")), None);
    assert_eq!(units_to_i64(&u("9223372036854775808")), None);
    assert_eq!(units_to_i64(&u("-9223372036854775808")), Some(i64::MIN));
    assert_eq!(units_to_i64(&u("9223372036854775807")), Some(i64::MAX));
}

/// 合同 :658 / :660：`text_vectors.tsv` 由 `core-vm` 的 `TextVectorsTest.kt` 直接调
/// Kotlin/JVM `String` + `TextCase` + `CellWidth` 导出（UTF-16LE 字节小写 hex），
/// 本测试逐字段验证 Rust 实现的 `len/upper/lower/trim/substring/of/disp/cmp`。
#[test]
fn kotlin_text_vectors_match() {
    fn hex_le_units(hex: &str) -> Vec<u16> {
        assert!(hex.len() % 4 == 0, "utf16le hex length: {hex}");
        (0..hex.len())
            .step_by(4)
            .map(|i| {
                let b0 = u8::from_str_radix(&hex[i..i + 2], 16).unwrap();
                let b1 = u8::from_str_radix(&hex[i + 2..i + 4], 16).unwrap();
                u16::from_le_bytes([b0, b1])
            })
            .collect()
    }
    fn units_hex_le(units: &[u16]) -> String {
        use std::fmt::Write as _;
        let mut s = String::with_capacity(units.len() * 4);
        for u in units {
            for b in u.to_le_bytes() {
                write!(s, "{b:02x}").unwrap();
            }
        }
        s
    }

    let text = fixture("text_vectors.tsv");
    let mut rows = 0usize;
    for line in text.lines() {
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        rows += 1;
        let f: Vec<&str> = line.split('\t').collect();
        assert_eq!(f.len(), 16, "row {f:?}");
        let name = f[0];
        let input = hex_le_units(f[1]);
        assert_eq!(len_units(&input).to_string(), f[2], "{name}: len");
        assert_eq!(units_hex_le(&input), f[1], "{name}: input hex");
        assert_eq!(units_hex_le(&upper_units(&input)), f[3], "{name}: upper");
        assert_eq!(units_hex_le(&lower_units(&input)), f[4], "{name}: lower");
        assert_eq!(units_hex_le(trim_units(&input)), f[5], "{name}: trim");
        let (s1, e1): (usize, usize) = (f[6].parse().unwrap(), f[7].parse().unwrap());
        let sub1 = substring_units(&input, s1, e1);
        assert_eq!(sub1, &input[s1..e1], "{name}: sub1 slice");
        assert_eq!(units_hex_le(sub1), f[8], "{name}: sub1");
        let (s2, e2): (usize, usize) = (f[9].parse().unwrap(), f[10].parse().unwrap());
        let sub2 = substring_units(&input, s2, e2);
        assert_eq!(sub2, &input[s2..e2], "{name}: sub2 slice");
        assert_eq!(units_hex_le(sub2), f[11], "{name}: sub2");
        assert_eq!(cell_of(&input).to_string(), f[12], "{name}: of");
        assert_eq!(display_cells(&input).to_string(), f[13], "{name}: disp");
        let right = hex_le_units(f[14]);
        assert_eq!(units_hex_le(&right), f[14], "{name}: right hex");
        let expected_cmp: i32 = f[15].parse().unwrap();
        let actual_cmp = match compare_units(&input, &right) {
            Ordering::Less => -1,
            Ordering::Equal => 0,
            Ordering::Greater => 1,
        };
        assert_eq!(actual_cmp, expected_cmp, "{name}: cmp");
    }
    assert_eq!(rows, 20, "text_vectors.tsv row count");
}
